package com.peyaj.jukeboxweb.region

import com.peyaj.jukeboxweb.PeyajCustomDisc
import com.sk89q.worldedit.bukkit.BukkitAdapter
import com.sk89q.worldguard.WorldGuard
import com.sk89q.worldguard.protection.regions.ProtectedRegion
import io.papermc.paper.threadedregions.scheduler.ScheduledTask
import net.kyori.adventure.key.Key
import net.kyori.adventure.sound.Sound
import net.kyori.adventure.sound.SoundStop
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import org.bukkit.Bukkit
import org.bukkit.SoundCategory
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerMoveEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.player.PlayerResourcePackStatusEvent
import org.bukkit.event.player.PlayerTeleportEvent
import java.io.File
import java.util.*
import java.util.concurrent.ConcurrentHashMap

data class RegionMusic(
    val discs: List<String>,
    val loop: Boolean = true,
    val stereo: Boolean = true,
    val shuffle: Boolean = false
) {
    constructor(discId: String, loop: Boolean = true, stereo: Boolean = true, shuffle: Boolean = false) :
            this(if (discId.isNotBlank()) listOf(discId) else emptyList(), loop, stereo, shuffle)

    val discId: String
        get() = discs.firstOrNull() ?: ""
}

// Manages region-based music playback using WorldGuard
class RegionMusicManager(private val plugin: PeyajCustomDisc) : Listener {

    // Tracks which region each player is currently in (for music purposes)
    private val playerCurrentRegion = ConcurrentHashMap<UUID, String>()
    
    // Tracks which disc is currently playing for each player
    private val playerCurrentDisc = ConcurrentHashMap<UUID, String>()

    // Tracks when music started playing for each player (for looping)
    private val playerMusicStartTime = ConcurrentHashMap<UUID, Long>()

    // Tracks current playlist index for each player (for sequential playback)
    private val playerPlaylistIndex = ConcurrentHashMap<UUID, Int>()

    // Tracks recently played tracks in shuffle mode to avoid repeating until all tracks in the playlist are played
    private val playerShuffleHistory = ConcurrentHashMap<UUID, MutableList<String>>()
    
    // Cache region -> RegionMusic mappings
    private var regionMusicMap: Map<String, RegionMusic> = emptyMap()
    
    // Looping task
    private var loopTask: ScheduledTask? = null
    
    // Tracks last region check timestamp per player to throttle spatial queries
    private val lastCheckTime = ConcurrentHashMap<UUID, Long>()
    
    // Tracks pending trailing region checks for throttled movement
    private val pendingChecks = ConcurrentHashMap.newKeySet<UUID>()
    
    init {
        reload()
    }
    
    fun reload() {
        val previousMap = regionMusicMap
        val section = plugin.config.getConfigurationSection("region-music")
        if (section != null) {
            val newMap = mutableMapOf<String, RegionMusic>()
            var needsPackRebuild = false

            for (key in section.getKeys(false)) {
                val region = key.lowercase()
                if (section.isConfigurationSection(key)) {
                    val sub = section.getConfigurationSection(key)
                    val discsList = if (sub?.isList("discs") == true) {
                        sub.getStringList("discs").filter { it.isNotBlank() }
                    } else {
                        val single = sub?.getString("disc") ?: ""
                        if (single.isNotBlank()) listOf(single) else emptyList()
                    }
                    val loop = sub?.getBoolean("loop", true) ?: true
                    val stereo = sub?.getBoolean("stereo", true) ?: true
                    val shuffle = sub?.getBoolean("shuffle", false) ?: false

                    if (discsList.isNotEmpty()) {
                        newMap[region] = RegionMusic(discsList, loop, stereo, shuffle)
                        if (stereo) {
                            for (dId in discsList) {
                                if (ensureStereoFileExists(dId)) {
                                    needsPackRebuild = true
                                }
                            }
                        }
                    }
                } else {
                    // Backwards-compatible flat string format: region_name: "disc_id" (defaults to loop: true, stereo: true, shuffle: false)
                    val discId = section.getString(key) ?: ""
                    if (discId.isNotBlank()) {
                        newMap[region] = RegionMusic(listOf(discId), loop = true, stereo = true, shuffle = false)
                        if (ensureStereoFileExists(discId)) {
                            needsPackRebuild = true
                        }
                    }
                }
            }
            regionMusicMap = newMap
            plugin.logger.info("Loaded ${regionMusicMap.size} region-music mappings.")

            if (needsPackRebuild) {
                plugin.server.asyncScheduler.runNow(plugin) {
                    plugin.packGenerator.buildResourcePack(plugin.discManager.getAllDiscs())
                    com.peyaj.jukeboxweb.pack.PackUpdater.updateAllPlayers(plugin)
                }
            }
        } else {
            regionMusicMap = emptyMap()
        }

        // Stop or update music for players in regions that were removed or changed
        playerCurrentRegion.forEach { (uuid, region) ->
            val player = plugin.server.getPlayer(uuid) ?: return@forEach
            val newEntry = regionMusicMap[region]
            val oldDiscId = playerCurrentDisc[uuid] ?: previousMap[region]?.discId
            if (newEntry == null) {
                player.scheduler.run(plugin, {
                    if (oldDiscId != null && player.isOnline) {
                        stopMusicForPlayer(player, oldDiscId)
                    }
                }, null)
                playerCurrentDisc.remove(uuid)
                playerCurrentRegion.remove(uuid)
                playerMusicStartTime.remove(uuid)
                playerPlaylistIndex.remove(uuid)
                playerShuffleHistory.remove(uuid)
            } else if (oldDiscId != null && !newEntry.discs.contains(oldDiscId)) {
                player.scheduler.run(plugin, {
                    if (player.isOnline) {
                        stopMusicForPlayer(player, oldDiscId)
                        playMusicForPlayer(player, newEntry, isNewRegion = true, showActionBar = true)
                    }
                }, null)
            }
        }

        // Cancel existing loop task and start new one
        loopTask?.cancel()

        // Start looping checker (every 20 ticks = 1 second)
        loopTask = plugin.server.globalRegionScheduler.runAtFixedRate(plugin, {
            checkMusicLooping()
        }, 20L, 20L)
    }

    fun removeRegion(region: String) {
        val regionLower = region.lowercase()
        val entry = regionMusicMap[regionLower]
        val configuredDiscs = entry?.discs ?: run {
            val section = plugin.config.getConfigurationSection("region-music")
            var found = listOf<String>()
            if (section != null) {
                for (key in section.getKeys(false)) {
                    if (key.equals(regionLower, ignoreCase = true)) {
                        found = if (section.isConfigurationSection(key)) {
                            if (section.isList("$key.discs")) {
                                section.getStringList("$key.discs")
                            } else {
                                listOfNotNull(section.getString("$key.disc"))
                            }
                        } else {
                            listOfNotNull(section.getString(key))
                        }
                        break
                    }
                }
            }
            found
        }

        playerCurrentRegion.forEach { (uuid, r) ->
            if (r.equals(regionLower, ignoreCase = true)) {
                val player = plugin.server.getPlayer(uuid)
                val discIdToStop = playerCurrentDisc.remove(uuid) ?: configuredDiscs.firstOrNull()
                if (player != null && discIdToStop != null) {
                    player.scheduler.run(plugin, {
                        if (player.isOnline) stopMusicForPlayer(player, discIdToStop)
                    }, null)
                }
                playerCurrentRegion.remove(uuid)
                playerMusicStartTime.remove(uuid)
                playerPlaylistIndex.remove(uuid)
                playerShuffleHistory.remove(uuid)
            }
        }

        // Also check any online players physically inside this WorldGuard region
        if (configuredDiscs.isNotEmpty()) {
            try {
                val regionContainer = WorldGuard.getInstance().platform.regionContainer
                val query = regionContainer.createQuery()
                for (player in plugin.server.onlinePlayers) {
                    player.scheduler.run(plugin, {
                        if (!player.isOnline) return@run
                        try {
                            val loc = BukkitAdapter.adapt(player.location)
                            val regions = query.getApplicableRegions(loc)
                            if (regions.regions.any { it.id.equals(regionLower, ignoreCase = true) }) {
                                val discIdToStop = playerCurrentDisc.remove(player.uniqueId) ?: configuredDiscs.firstOrNull()
                                if (discIdToStop != null) {
                                    stopMusicForPlayer(player, discIdToStop)
                                }
                                playerCurrentRegion.remove(player.uniqueId)
                                playerMusicStartTime.remove(player.uniqueId)
                                playerPlaylistIndex.remove(player.uniqueId)
                                playerShuffleHistory.remove(player.uniqueId)
                            }
                        } catch (_: Exception) {}
                    }, null)
                }
            } catch (ignored: Exception) {}
        }
    }

    fun disable() {
        loopTask?.cancel()
        loopTask = null
        playerCurrentRegion.forEach { (uuid, region) ->
            val player = plugin.server.getPlayer(uuid)
            val discId = playerCurrentDisc.remove(uuid) ?: regionMusicMap[region]?.discId
            if (player != null && discId != null) {
                try { stopMusicForPlayer(player, discId) } catch (_: Exception) {}
            }
        }
        playerCurrentRegion.clear()
        playerCurrentDisc.clear()
        playerMusicStartTime.clear()
        playerPlaylistIndex.clear()
        playerShuffleHistory.clear()
        lastCheckTime.clear()
        pendingChecks.clear()
    }

    private fun isBedrock(player: Player): Boolean {
        return com.peyaj.jukeboxweb.geyser.GeyserHandler.isBedrockPlayer(player)
    }

    // Ensures discs/<id>_stereo.ogg exists for stereo playback, converting from mp3 or ogg if necessary
    fun ensureStereoFileExists(discId: String): Boolean {
        val discCleanId = com.peyaj.jukeboxweb.disc.CustomDisc.cleanId(discId)
        val stereoOgg = File(plugin.dataFolder, "discs/${discId}_stereo.ogg")
        val cleanStereoOgg = File(plugin.dataFolder, "discs/${discCleanId}_stereo.ogg")
        if (stereoOgg.exists() || cleanStereoOgg.exists()) return false

        val mp3 = File(plugin.dataFolder, "discs/$discId.mp3")
        val ogg = File(plugin.dataFolder, "discs/$discId.ogg")
        val cleanMp3 = File(plugin.dataFolder, "discs/$discCleanId.mp3")
        val cleanOgg = File(plugin.dataFolder, "discs/$discCleanId.ogg")

        if (!com.peyaj.jukeboxweb.util.AudioConverter.isFFmpegAvailable()) {
            return false
        }

        val sourceFile = listOf(mp3, cleanMp3, ogg, cleanOgg).firstOrNull { it.exists() } ?: return false
        val (success, _) = com.peyaj.jukeboxweb.util.AudioConverter.convertToOggStereo(sourceFile, cleanStereoOgg)
        return success
    }
    
    private fun checkMusicLooping() {
        val now = System.currentTimeMillis()
        
        playerCurrentRegion.forEach { (uuid, regionName) ->
            val player = plugin.server.getPlayer(uuid) ?: return@forEach
            val entry = regionMusicMap[regionName] ?: return@forEach
            if (entry.discs.size <= 1 && !entry.loop) return@forEach

            val currentDiscId = playerCurrentDisc[uuid] ?: return@forEach
            val disc = plugin.discManager.getDisc(currentDiscId) ?: return@forEach
            
            // Check if duration is set and has elapsed
            val duration = if (disc.durationSeconds > 0) {
                disc.durationSeconds
            } else {
                val oggFile = File(plugin.dataFolder, "discs/${disc.id}.ogg")
                val detected = com.peyaj.jukeboxweb.util.AudioConverter.getAudioDuration(oggFile)
                if (detected > 0) {
                    plugin.discManager.addDisc(disc.copy(durationSeconds = detected))
                    detected
                } else {
                    180 // Fallback to 3 minutes if unable to detect
                }
            }

            val startTime = playerMusicStartTime[uuid] ?: return@forEach
            val elapsed = (now - startTime) / 1000
            
            if (elapsed >= duration) {
                player.scheduler.run(plugin, {
                    if (!player.isOnline) return@run
                    if (entry.discs.size <= 1) {
                        playDiscForPlayer(player, entry.discId, entry.stereo, showActionBar = false)
                    } else {
                        stopMusicForPlayer(player, currentDiscId)
                        playMusicForPlayer(player, entry, isNewRegion = false, showActionBar = true)
                    }
                }, null)
            }
        }
    }

    @EventHandler
    fun onPlayerMove(event: PlayerMoveEvent) {
        val from = event.from
        val to = event.to
        
        if (from.blockX == to.blockX && from.blockY == to.blockY && from.blockZ == to.blockZ) {
            return // Same block, skip
        }
        
        // Throttle WorldGuard spatial queries to at most once every 500ms per player
        val now = System.currentTimeMillis()
        val last = lastCheckTime[event.player.uniqueId] ?: 0L
        if (now - last < 500L) {
            if (pendingChecks.add(event.player.uniqueId)) {
                event.player.scheduler.runDelayed(plugin, {
                    pendingChecks.remove(event.player.uniqueId)
                    if (event.player.isOnline) {
                        lastCheckTime[event.player.uniqueId] = System.currentTimeMillis()
                        checkPlayerRegion(event.player)
                    }
                }, null, 10L)
            }
            return
        }
        lastCheckTime[event.player.uniqueId] = now
        
        checkPlayerRegion(event.player)
    }
    
    @EventHandler
    fun onPlayerTeleport(event: PlayerTeleportEvent) {
        // Check after teleport completes
        event.player.scheduler.runDelayed(plugin, {
            if (event.player.isOnline) {
                lastCheckTime[event.player.uniqueId] = System.currentTimeMillis()
                checkPlayerRegion(event.player)
            }
        }, null, 2L)
    }
    
    @EventHandler
    fun onPlayerJoin(event: PlayerJoinEvent) {
        // Check after 20 ticks (1s) to allow world loading and initial region detection
        event.player.scheduler.runDelayed(plugin, {
            if (event.player.isOnline) {
                checkPlayerRegion(event.player)
            }
        }, null, 20L)
    }

    @EventHandler
    fun onResourcePackStatus(event: PlayerResourcePackStatusEvent) {
        if (event.status == PlayerResourcePackStatusEvent.Status.SUCCESSFULLY_LOADED) {
            // Client has finished downloading and applying the resource pack
            // Delay 5 ticks to ensure client audio engine has registered sounds.json
            event.player.scheduler.runDelayed(plugin, {
                if (event.player.isOnline) {
                    // Reset current region tracking to force music playback now that pack sounds are active
                    playerCurrentRegion.remove(event.player.uniqueId)
                    playerMusicStartTime.remove(event.player.uniqueId)
                    playerPlaylistIndex.remove(event.player.uniqueId)
                    playerShuffleHistory.remove(event.player.uniqueId)
                    checkPlayerRegion(event.player)
                }
            }, null, 5L)
        }
    }

    @EventHandler
    fun onPlayerQuit(event: PlayerQuitEvent) {
        val currentRegion = playerCurrentRegion.remove(event.player.uniqueId)
        val discId = playerCurrentDisc.remove(event.player.uniqueId) ?: (if (currentRegion != null) regionMusicMap[currentRegion]?.discId else null)
        if (discId != null) {
            stopMusicForPlayer(event.player, discId)
        }
        playerMusicStartTime.remove(event.player.uniqueId)
        playerPlaylistIndex.remove(event.player.uniqueId)
        playerShuffleHistory.remove(event.player.uniqueId)
        lastCheckTime.remove(event.player.uniqueId)
        pendingChecks.remove(event.player.uniqueId)
    }
    
    private fun getRegionVolume(region: com.sk89q.worldguard.protection.regions.ProtectedRegion): Long {
        val min = region.minimumPoint
        val max = region.maximumPoint
        val dx = (max.blockX - min.blockX + 1L).coerceAtLeast(1L)
        val dy = (max.blockY - min.blockY + 1L).coerceAtLeast(1L)
        val dz = (max.blockZ - min.blockZ + 1L).coerceAtLeast(1L)
        return dx * dy * dz
    }

    private fun checkPlayerRegion(player: Player) {
        if (regionMusicMap.isEmpty()) return
        
        try {
            val regionContainer = WorldGuard.getInstance().platform.regionContainer
            val query = regionContainer.createQuery()
            val loc = BukkitAdapter.adapt(player.location)
            val regions = query.getApplicableRegions(loc)
            
            // Find the highest priority region that has music configured:
            // 1) Highest WorldGuard priority number
            // 2) Explicit child region (parent != null)
            // 3) Smaller bounding volume (nested sub-regions win if priority & parent are tied)
            val bestRegion = regions.regions
                .filter { regionMusicMap.containsKey(it.id.lowercase()) }
                .maxWithOrNull(
                    compareBy<com.sk89q.worldguard.protection.regions.ProtectedRegion> { it.priority }
                        .thenBy { it.parent != null }
                        .thenByDescending { getRegionVolume(it) }
                )

            val musicRegion = bestRegion?.id?.lowercase()
            val musicEntry = if (musicRegion != null) regionMusicMap[musicRegion] else null
            
            val currentRegion = playerCurrentRegion[player.uniqueId]
            
            if (musicRegion != currentRegion) {
                // If adjacent/nested regions share the exact same disc, transfer region tracking smoothly without restarting audio
                val currentPlayingDisc = playerCurrentDisc[player.uniqueId]
                if (musicRegion != null && musicEntry != null && currentPlayingDisc != null && musicEntry.discs.contains(currentPlayingDisc)) {
                    playerCurrentRegion[player.uniqueId] = musicRegion
                    return
                }

                // Region changed!
                if (currentRegion != null) {
                    // Stop previous music
                    val prevDiscId = playerCurrentDisc.remove(player.uniqueId) ?: regionMusicMap[currentRegion]?.discId
                    if (prevDiscId != null) {
                        stopMusicForPlayer(player, prevDiscId)
                    }
                    playerMusicStartTime.remove(player.uniqueId)
                    playerPlaylistIndex.remove(player.uniqueId)
                    playerShuffleHistory.remove(player.uniqueId)
                }
                
                if (musicRegion != null && musicEntry != null && musicEntry.discs.isNotEmpty()) {
                    // Start new music
                    playMusicForPlayer(player, musicEntry, isNewRegion = true, showActionBar = true)
                    playerCurrentRegion[player.uniqueId] = musicRegion
                } else {
                    // Left all music regions
                    playerCurrentRegion.remove(player.uniqueId)
                    playerMusicStartTime.remove(player.uniqueId)
                    playerPlaylistIndex.remove(player.uniqueId)
                    playerShuffleHistory.remove(player.uniqueId)
                    val remainingDisc = playerCurrentDisc.remove(player.uniqueId)
                    if (remainingDisc != null) {
                        stopMusicForPlayer(player, remainingDisc)
                    }
                }
            }
            
        } catch (e: Exception) {
            // WorldGuard not available or error - silently ignore
        }
    }

    private fun getNextDisc(player: Player, entry: RegionMusic, isNewRegion: Boolean): String? {
        if (entry.discs.isEmpty()) return null
        if (entry.discs.size == 1) return entry.discs[0]

        val uuid = player.uniqueId

        if (entry.shuffle) {
            val history = playerShuffleHistory.computeIfAbsent(uuid) { Collections.synchronizedList(mutableListOf()) }
            var unplayed = entry.discs.filter { it !in history }
            if (unplayed.isEmpty()) {
                if (!entry.loop && !isNewRegion) {
                    return null
                }
                history.clear()
                val lastPlayed = playerCurrentDisc[uuid]
                val candidates = if (lastPlayed != null && entry.discs.size > 1) {
                    entry.discs.filter { it != lastPlayed }
                } else {
                    entry.discs
                }
                val picked = candidates.random()
                history.add(picked)
                return picked
            }

            val picked = unplayed.random()
            history.add(picked)
            return picked
        } else {
            val currentIndex = if (isNewRegion) {
                0
            } else {
                val next = (playerPlaylistIndex[uuid] ?: -1) + 1
                if (next >= entry.discs.size) {
                    if (!entry.loop) {
                        return null
                    }
                    0
                } else {
                    next
                }
            }
            playerPlaylistIndex[uuid] = currentIndex
            return entry.discs[currentIndex]
        }
    }

    private fun playMusicForPlayer(player: Player, entry: RegionMusic, isNewRegion: Boolean = true, showActionBar: Boolean = true) {
        val nextDiscId = getNextDisc(player, entry, isNewRegion)
        if (nextDiscId == null) {
            val currentDisc = playerCurrentDisc.remove(player.uniqueId)
            if (currentDisc != null) {
                stopMusicForPlayer(player, currentDisc)
            }
            playerMusicStartTime.remove(player.uniqueId)
            return
        }

        playDiscForPlayer(player, nextDiscId, entry.stereo, showActionBar)
    }

    private fun playDiscForPlayer(player: Player, discId: String, stereo: Boolean, showActionBar: Boolean = true) {
        val disc = plugin.discManager.getDisc(discId)
        if (disc == null) {
            plugin.logger.warning("Region music disc '$discId' not found!")
            return
        }
        
        val discCleanId = disc.cleanId
        val stereoFile = File(plugin.dataFolder, "discs/${discCleanId}_stereo.ogg")
        val altStereoFile = File(plugin.dataFolder, "discs/${discId}_stereo.ogg")
        val hasStereo = stereo && (stereoFile.exists() || altStereoFile.exists())

        val soundKeyName = if (hasStereo) "peyajcustomdisc:disc.${discCleanId}_stereo" else "peyajcustomdisc:disc.$discCleanId"

        if (isBedrock(player)) {
            // Single sound packet to Bedrock matching sound_definitions.json (is3D: false handles 2D stereo)
            player.playSound(player.location, soundKeyName, SoundCategory.RECORDS, 1.0f, 1.0f)
        } else {
            // Use player coordinates for both stereo and mono.
            player.playSound(
                Sound.sound(Key.key(soundKeyName), Sound.Source.RECORD, 1.0f, 1.0f),
                player.location.x, player.location.y, player.location.z
            )
        }
        
        // Track playing disc and start time for looping
        playerCurrentDisc[player.uniqueId] = discId
        playerMusicStartTime[player.uniqueId] = System.currentTimeMillis()
        
        // Show action bar
        if (showActionBar) {
            val msg = Component.text("♫ Now Playing: ", NamedTextColor.GOLD)
                .append(Component.text(disc.name, NamedTextColor.AQUA))
                .append(Component.text(" by ", NamedTextColor.GRAY))
                .append(Component.text(disc.author, NamedTextColor.YELLOW))
            
            player.sendActionBar(msg)
        }
    }

    private fun stopMusicForPlayer(player: Player, discId: String) {
        val discCleanId = com.peyaj.jukeboxweb.disc.CustomDisc.cleanId(discId)

        // Adventure stops (both default and RECORD source)
        try {
            player.stopSound(SoundStop.named(Key.key("peyajcustomdisc:disc.$discCleanId")))
            player.stopSound(SoundStop.named(Key.key("peyajcustomdisc:disc.${discCleanId}_stereo")))
            player.stopSound(SoundStop.namedOnSource(Key.key("peyajcustomdisc:disc.$discCleanId"), Sound.Source.RECORD))
            player.stopSound(SoundStop.namedOnSource(Key.key("peyajcustomdisc:disc.${discCleanId}_stereo"), Sound.Source.RECORD))
        } catch (ignored: Exception) {}

        // Bukkit stops (Java colon namespace)
        try {
            player.stopSound("peyajcustomdisc:disc.$discCleanId", SoundCategory.RECORDS)
            player.stopSound("peyajcustomdisc:disc.${discCleanId}_stereo", SoundCategory.RECORDS)
            player.stopSound("peyajcustomdisc:disc.$discCleanId")
            player.stopSound("peyajcustomdisc:disc.${discCleanId}_stereo")
        } catch (ignored: Exception) {}

        // Bedrock / Geyser stops (dot namespace)
        try {
            player.stopSound("peyajcustomdisc.disc.$discCleanId", SoundCategory.RECORDS)
            player.stopSound("disc.$discCleanId", SoundCategory.RECORDS)
            player.stopSound("peyajcustomdisc.disc.${discCleanId}_stereo", SoundCategory.RECORDS)
            player.stopSound("disc.${discCleanId}_stereo", SoundCategory.RECORDS)
        } catch (ignored: Exception) {}
    }

    fun getRegionMusic(region: String): RegionMusic? = regionMusicMap[region.lowercase()]

    fun getAllRegionMusic(): Map<String, RegionMusic> = Collections.unmodifiableMap(regionMusicMap)
}
