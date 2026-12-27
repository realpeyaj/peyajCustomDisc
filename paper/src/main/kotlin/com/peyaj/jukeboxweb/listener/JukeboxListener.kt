package com.peyaj.jukeboxweb.listener

import com.peyaj.jukeboxweb.PeyajCustomDisc
import io.papermc.paper.threadedregions.scheduler.ScheduledTask
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.Particle
import org.bukkit.SoundCategory
import org.bukkit.block.BlockFace
import org.bukkit.block.Dropper
import org.bukkit.block.Hopper
import org.bukkit.block.Jukebox
import org.bukkit.block.data.Directional
import org.bukkit.block.data.type.Hopper as HopperBlockData
import org.bukkit.entity.Display
import org.bukkit.entity.EntityType
import org.bukkit.entity.Player
import org.bukkit.entity.TextDisplay
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.block.Action
import org.bukkit.event.block.BlockDispenseEvent
import org.bukkit.event.block.BlockPlaceEvent
import org.bukkit.event.inventory.InventoryMoveItemEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.world.ChunkLoadEvent
import org.bukkit.event.world.ChunkUnloadEvent
import org.bukkit.inventory.EquipmentSlot
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class JukeboxListener(private val plugin: PeyajCustomDisc) : Listener {

    companion object {
        private val FEED_FACES = arrayOf(
            BlockFace.UP,
            BlockFace.NORTH,
            BlockFace.SOUTH,
            BlockFace.EAST,
            BlockFace.WEST
        )
        private const val HOPPER_COOLDOWN_MS = 400L
        private val IS_FOLIA: Boolean = runCatching {
            Class.forName("io.papermc.paper.threadedregions.RegionizedServer")
        }.isSuccess
    }

    private data class PlayingSession(
        val task: ScheduledTask,
        val holoJavaUuid: UUID,
        val holoBedrockUuid: UUID,
        var startTime: Long,
        val durationSeconds: Int,
        val name: String,
        val author: String,
        val discId: String,
        var lastDancePulseAt: Long = 0L,
        val notifiedParrots: MutableSet<UUID> = ConcurrentHashMap.newKeySet()
    )
    private val activeJukeboxes = ConcurrentHashMap<Location, PlayingSession>()
    private val loopingJukeboxes = ConcurrentHashMap.newKeySet<Location>()
    private val interactCooldown = ConcurrentHashMap<UUID, Long>()
    private val monitoredJukeboxes = ConcurrentHashMap.newKeySet<Location>()
    private val hopperCooldownUntil = ConcurrentHashMap<Location, Long>()
    private var hopperTask: ScheduledTask? = null

    init {
        if (!IS_FOLIA) {
            Bukkit.getWorlds().forEach { world ->
                world.loadedChunks.forEach { chunk ->
                    try {
                        chunk.getTileEntities(false).forEach { state ->
                            if (state.type == Material.JUKEBOX) {
                                monitoredJukeboxes.add(state.location)
                            }
                        }
                    } catch (_: Exception) {}
                }
            }
        }
        hopperTask = plugin.server.globalRegionScheduler.runAtFixedRate(plugin, {
            pollHopperJukeboxes()
        }, 8L, 8L)
    }

    fun disable() {
        hopperTask?.cancel()
        hopperTask = null
        activeJukeboxes.keys.toList().forEach { loc ->
            val session = activeJukeboxes.remove(loc) ?: return@forEach
            session.task.cancel()
            if (!IS_FOLIA) {
                val world = loc.world
                try { world?.getEntity(session.holoJavaUuid)?.remove() } catch (_: Exception) {}
                try { world?.getEntity(session.holoBedrockUuid)?.remove() } catch (_: Exception) {}
            }
        }
        monitoredJukeboxes.clear()
        hopperCooldownUntil.clear()
    }

    @EventHandler
    fun onJoin(event: PlayerJoinEvent) {
        val player = event.player
        val bedrock = com.peyaj.jukeboxweb.geyser.GeyserHandler.isBedrockPlayer(player)
        activeJukeboxes.forEach { (loc, session) ->
            val world = loc.world ?: return@forEach
            plugin.server.regionScheduler.execute(plugin, loc) {
                val holoToHide = if (bedrock) world.getEntity(session.holoJavaUuid) else world.getEntity(session.holoBedrockUuid)
                if (holoToHide != null && holoToHide.isValid) {
                    player.scheduler.run(plugin, {
                        if (player.isOnline && holoToHide.isValid) {
                            player.hideEntity(plugin, holoToHide)
                        }
                    }, null)
                }
            }
        }
    }

    @EventHandler(priority = org.bukkit.event.EventPriority.LOW)
    fun onShiftToggleLoop(event: PlayerInteractEvent) {
        if (event.action != Action.RIGHT_CLICK_BLOCK) return
        if (!event.player.isSneaking) return 
        if (event.hand != EquipmentSlot.HAND) return
        
        val block = event.clickedBlock ?: return
        if (block.type != Material.JUKEBOX) return
        
        val loc = block.location
        if (loopingJukeboxes.contains(loc)) {
            loopingJukeboxes.remove(loc)
            event.player.sendActionBar(Component.text("Looping: DISABLED", NamedTextColor.RED))
            event.player.playSound(loc, org.bukkit.Sound.BLOCK_NOTE_BLOCK_BASS, 1f, 0.5f)
        } else {
            loopingJukeboxes.add(loc)
            event.player.sendActionBar(Component.text("Looping: ENABLED [∞]", NamedTextColor.LIGHT_PURPLE))
            event.player.playSound(loc, org.bukkit.Sound.BLOCK_NOTE_BLOCK_CHIME, 1f, 1.5f)
        }
        
        val session = activeJukeboxes[loc]
        if (session != null) {
            updateHolograms(loc, session.holoJavaUuid, session.holoBedrockUuid)
        }
        
        event.isCancelled = true 
    }

    @EventHandler(priority = org.bukkit.event.EventPriority.HIGHEST, ignoreCancelled = true)
    fun onJukeboxInteract(event: PlayerInteractEvent) {
        if (event.action != Action.RIGHT_CLICK_BLOCK) return
        if (event.player.isSneaking) return 
        
        val block = event.clickedBlock ?: return
        if (block.type != Material.JUKEBOX) return

        val now = System.currentTimeMillis()
        if (now - (interactCooldown[event.player.uniqueId] ?: 0L) < 50L) {
            return
        }

        // Ignore double trigger on OFF_HAND if main hand holds a custom disc
        if (event.hand == EquipmentSlot.OFF_HAND) {
            val mainHand = event.player.inventory.itemInMainHand
            if (plugin.discManager.isCustomDisc(mainHand)) return
        }
        
        val itemInHand = event.item 
            ?: (if (event.hand == EquipmentSlot.OFF_HAND) event.player.inventory.itemInOffHand else event.player.inventory.itemInMainHand)

        val jukebox = block.state as Jukebox
        monitoredJukeboxes.add(block.location)
        val activeSession = activeJukeboxes[block.location]
        
        var existingRecord = try {
            val item = jukebox.inventory.getItem(0)
            if (item != null && item.type != Material.AIR) item else null
        } catch (e: Exception) {
            try { if (jukebox.hasRecord()) jukebox.record else null } catch (ignored: Exception) { null }
        }
        
        // If block state is somehow empty but we have an active session, reconstruct it
        if (existingRecord == null && activeSession != null) {
            existingRecord = plugin.discManager.createDiscItem(activeSession.discId)
        }

        val existingDiscId = plugin.discManager.getDiscIdFromItem(existingRecord)
        val holdingDiscId = plugin.discManager.getDiscIdFromItem(itemInHand)

        // CASE 1: Jukebox contains a CUSTOM disc -> Eject it or swap it!
        if (existingDiscId != null) {
            interactCooldown[event.player.uniqueId] = now
            event.isCancelled = true // Cancel vanilla interaction to prevent double action bar & vanilla sounds!
            
            loopingJukeboxes.remove(block.location)
            hopperCooldownUntil[block.location] = System.currentTimeMillis() + HOPPER_COOLDOWN_MS

            // Stop existing custom session & remove holograms
            stopMusicAtLocationWithSound(block.location, existingDiscId)

            // Clear jukebox record before dropping to ensure single atomic eject
            try {
                jukebox.inventory.clear()
            } catch (e: Exception) {
                try { jukebox.setRecord(null) } catch (ignored: Exception) {}
            }
            jukebox.update(true, false)

            // Drop the custom disc item into the world
            val dropItem = existingRecord!!.clone().apply { amount = 1 }
            block.world.dropItemNaturally(block.location.clone().add(0.5, 1.0, 0.5), dropItem)

            // FIX: If the player clicked with a vanilla disc in hand, Bedrock (Geyser) might predict its insertion and play it.
            // Since we cancelled the event to pop out the custom disc, we MUST forcefully stop the vanilla disc sound client-side.
            if (itemInHand.type.isRecord) {
                val material = itemInHand.type
                val blockLoc = block.location
                plugin.server.regionScheduler.runDelayed(plugin, blockLoc, {
                    stopVanillaDiscSounds(block.world, blockLoc, material)
                }, 2L)
                plugin.server.regionScheduler.runDelayed(plugin, blockLoc, {
                    stopVanillaDiscSounds(block.world, blockLoc, material)
                }, 5L)
            }

            return
        }

        // CASE 2: Jukebox is EMPTY, and player is holding a CUSTOM disc -> Insert it!
        if (holdingDiscId != null) {
            // If the jukebox already has ANY record (vanilla), let vanilla Minecraft eject it naturally!
            if (existingRecord != null && existingRecord.type != Material.AIR) {
                return // Do not cancel the event! Vanilla will eject the vanilla disc.
            }

            interactCooldown[event.player.uniqueId] = now
            event.isCancelled = true // Cancel vanilla interaction to prevent double action bar & vanilla sounds!
            insertAndPlayCustomDisc(event.player, block, jukebox, itemInHand, holdingDiscId, event.hand ?: EquipmentSlot.HAND)
            return
        }

        // CASE 3: Vanilla disc or empty hand on vanilla jukebox -> Let Minecraft handle it 100% natively!
    }

    private fun insertAndPlayCustomDisc(
        player: Player, 
        block: org.bukkit.block.Block, 
        jukebox: Jukebox, 
        item: org.bukkit.inventory.ItemStack, 
        discId: String,
        hand: EquipmentSlot
    ) {
        // 1. Clone 1 item to put inside Jukebox
        val placedItem = item.clone().apply { amount = 1 }
        try {
            jukebox.inventory.setItem(0, placedItem)
        } catch (e: Exception) {
            try { jukebox.setRecord(placedItem) } catch (ignored: Exception) {}
        }
        jukebox.update(true, false) // applyPhysics = false prevents native Minecraft sound triggers!
        
        try {
            jukebox.stopPlaying()
        } catch (ignored: Exception) {}

        // 2. Consume 1 item from player inventory (if not Creative)
        if (player.gameMode != org.bukkit.GameMode.CREATIVE) {
            if (hand == EquipmentSlot.OFF_HAND) {
                val offHandItem = player.inventory.itemInOffHand
                offHandItem.amount = offHandItem.amount - 1
                player.inventory.setItemInOffHand(offHandItem)
            } else {
                val mainHandItem = player.inventory.itemInMainHand
                mainHandItem.amount = mainHandItem.amount - 1
                player.inventory.setItemInMainHand(mainHandItem)
            }
        }

        // 3. Stop ANY vanilla record sound by explicitly stopping the item's sound string
        // Geyser requires the explicit string to send a Bedrock StopSound packet!
        // We send it multiple times over a few ticks to account for Geyser interact latency
        val blockLoc = block.location
        val itemType = item.type
        for (delay in longArrayOf(1L, 2L, 4L)) {
            plugin.server.regionScheduler.runDelayed(plugin, blockLoc, {
                try { (blockLoc.block.state as? Jukebox)?.stopPlaying() } catch (ignored: Exception) {}
                stopVanillaDiscSounds(block.world, blockLoc, itemType)
            }, delay)
        }

        // 4. Play custom disc music 5 ticks later so the stop packets are fully processed first
        plugin.server.regionScheduler.runDelayed(plugin, blockLoc, {
            playCustomDiscSound(block.world, blockLoc, discId)
        }, 5L)

        // 5. Action bar + holograms
        val disc = plugin.discManager.getDisc(discId)
        if (disc != null) {
            val msg = Component.text("Now Playing: ${disc.name}", NamedTextColor.AQUA)
            block.world.getNearbyPlayers(block.location, getJukeboxRange()).forEach { p ->
                p.sendActionBar(msg)
            }
            player.sendMessage(Component.text("Tip: Shift-Right-Click the Jukebox to toggle Loop Mode [∞]", NamedTextColor.GRAY))
            startVisuals(block.location, disc.name, disc.author, disc.durationSeconds, discId)
        }
    }
    
    // Helper to explicitly stop Java and Bedrock vanilla record sound keys for nearby players
    private fun stopVanillaDiscSounds(world: org.bukkit.World, location: Location, mat: Material) {
        val style = when(mat) {
            Material.MUSIC_DISC_13 -> "13"
            Material.MUSIC_DISC_CAT -> "cat"
            Material.MUSIC_DISC_BLOCKS -> "blocks"
            Material.MUSIC_DISC_CHIRP -> "chirp"
            Material.MUSIC_DISC_FAR -> "far"
            Material.MUSIC_DISC_MALL -> "mall"
            Material.MUSIC_DISC_MELLOHI -> "mellohi"
            Material.MUSIC_DISC_STAL -> "stal"
            Material.MUSIC_DISC_STRAD -> "strad"
            Material.MUSIC_DISC_WARD -> "ward"
            Material.MUSIC_DISC_11 -> "11"
            Material.MUSIC_DISC_WAIT -> "wait"
            Material.MUSIC_DISC_OTHERSIDE -> "otherside"
            Material.MUSIC_DISC_5 -> "5"
            Material.MUSIC_DISC_PIGSTEP -> "pigstep"
            Material.MUSIC_DISC_RELIC -> "relic"
            Material.MUSIC_DISC_CREATOR -> "creator"
            Material.MUSIC_DISC_PRECIPICE -> "precipice"
            Material.MUSIC_DISC_CREATOR_MUSIC_BOX -> "creator_music_box"
            Material.MUSIC_DISC_TEARS -> "tears"
            Material.MUSIC_DISC_LAVA_CHICKEN -> "lava_chicken"
            else -> null
        } ?: return

        val range = getJukeboxRange()
        val soundKeys = listOf(
            "minecraft:music_disc.$style",
            "music_disc.$style",
            "minecraft:records.$style",
            "records.$style",
            "minecraft:record.$style",
            "record.$style"
        )

        world.getNearbyPlayers(location, range).forEach { p ->
            for (key in soundKeys) {
                p.stopSound(key, SoundCategory.RECORDS)
            }
        }
    }
    
    @EventHandler(priority = org.bukkit.event.EventPriority.HIGHEST, ignoreCancelled = true)
    fun onBlockBreak(event: org.bukkit.event.block.BlockBreakEvent) {
        if (event.block.type == Material.JUKEBOX) {
            handleJukeboxBreak(event.block)
        }
    }

    @EventHandler(priority = org.bukkit.event.EventPriority.HIGHEST, ignoreCancelled = true)
    fun onEntityExplode(event: org.bukkit.event.entity.EntityExplodeEvent) {
        event.blockList().toList().forEach { block ->
            if (block.type == Material.JUKEBOX) {
                handleJukeboxBreak(block)
            }
        }
    }

    @EventHandler(priority = org.bukkit.event.EventPriority.HIGHEST, ignoreCancelled = true)
    fun onBlockExplode(event: org.bukkit.event.block.BlockExplodeEvent) {
        event.blockList().toList().forEach { block ->
            if (block.type == Material.JUKEBOX) {
                handleJukeboxBreak(block)
            }
        }
    }

    private fun handleJukeboxBreak(block: org.bukkit.block.Block) {
        monitoredJukeboxes.remove(block.location)
        hopperCooldownUntil.remove(block.location)
        loopingJukeboxes.remove(block.location)
        val session = activeJukeboxes[block.location]
        if (session != null) {
            // Drop the custom disc item natively
            val discItem = plugin.discManager.createDiscItem(session.discId)
            if (discItem != null) {
                block.world.dropItemNaturally(block.location.clone().add(0.5, 0.5, 0.5), discItem)
            }
            
            // Clear the jukebox so vanilla doesn't drop anything else
            val state = block.state as? Jukebox
            if (state != null) {
                try { state.inventory.clear() } catch (ignored: Exception) {}
                try { state.setRecord(null) } catch (ignored: Exception) {}
                state.update(true, false)
            }
            
            stopMusicAtLocationWithSound(block.location, session.discId)
        }
    }
    
    private fun stopMusicAtLocationWithSound(location: Location, discId: String) {
        val world = location.world ?: return
        
        // Dual-path stop: Adventure API for Java, /stopsound for Bedrock
        stopCustomDiscSound(world, location, discId)
        stopNearbyDancing(world, location)
        
        stopVisuals(location)
    }

    private fun startVisuals(location: Location, discName: String, author: String, duration: Int, discId: String) {
        stopVisuals(location) // Safety cleanup

        val world = location.world ?: return
        if (!location.isChunkLoaded) return 

        // Spawn Java Hologram (1.2)
        val javaLoc = location.clone().add(0.5, 1.2, 0.5) 
        val holoJava = world.spawnEntity(javaLoc, EntityType.TEXT_DISPLAY) as TextDisplay
        configureHologram(holoJava, discName, author, loopingJukeboxes.contains(location))
        
        // Spawn Bedrock Hologram (1.5)
        val bedrockLoc = location.clone().add(0.5, 1.5, 0.5) 
        val holoBedrock = world.spawnEntity(bedrockLoc, EntityType.TEXT_DISPLAY) as TextDisplay
        configureHologram(holoBedrock, discName, author, loopingJukeboxes.contains(location))
        
        // Setup Visibility (entity-thread safe on Folia & Paper)
        Bukkit.getOnlinePlayers().forEach { p ->
            if (p.world == world) {
                val holoToHide = if (com.peyaj.jukeboxweb.geyser.GeyserHandler.isBedrockPlayer(p)) holoJava else holoBedrock
                p.scheduler.run(plugin, {
                    if (p.isOnline && holoToHide.isValid) {
                        p.hideEntity(plugin, holoToHide)
                    }
                }, null)
            }
        }

        val task = plugin.server.regionScheduler.runAtFixedRate(plugin, location, {
            // Kill only if block changed or explicit stop
            if (location.isChunkLoaded && location.block.type != Material.JUKEBOX) {
                val session = activeJukeboxes[location]
                if (session != null) {
                    stopMusicAtLocationWithSound(location, session.discId)
                }
                return@runAtFixedRate
            }
            
            // If chunk unloaded, just keep tracking time virtually, don't spawn particles
            if (!location.isChunkLoaded) {
                 return@runAtFixedRate
            }
                      // Check/Respawn Visuals (in case they died on unload)
            val session = activeJukeboxes[location]
            if (session != null) {
                val javaEntity = world.getEntity(session.holoJavaUuid)
                val bedrockEntity = world.getEntity(session.holoBedrockUuid)
                if (javaEntity == null || !javaEntity.isValid || bedrockEntity == null || !bedrockEntity.isValid) {
                     // Respawn logic
                     startVisuals(location, session.name, session.author, session.durationSeconds, session.discId)
                     return@runAtFixedRate // Restarted visuals, exit this tick
                }
            
                val duration = if (session.durationSeconds > 0) session.durationSeconds else 180
                val elapsed = (System.currentTimeMillis() - session.startTime) / 1000.0
                if (elapsed >= duration) {
                    if (loopingJukeboxes.contains(location)) {
                        // Loop logic - dual-path stop then play
                        stopCustomDiscSound(world, location, discId)
                        playCustomDiscSound(world, location, discId)
                        session.startTime = System.currentTimeMillis()
                    } else {
                        val autoEject = plugin.config.getBoolean("jukebox.auto-eject", true)
                        if (location.isChunkLoaded && location.block.type == Material.JUKEBOX) {
                            val jb = location.block.state as? Jukebox
                            if (jb != null) {
                                val recordToDrop = try {
                                    val item = jb.inventory.getItem(0)
                                    if (item != null && item.type != Material.AIR) item else null
                                } catch (e: Exception) {
                                    try { if (jb.hasRecord()) jb.record else null } catch (ignored: Exception) { null }
                                } ?: plugin.discManager.createDiscItem(session.discId)

                                val transferredToHopper = recordToDrop != null && tryTransferToBottomHopper(location, recordToDrop)
                                if (transferredToHopper || autoEject) {
                                    try {
                                        jb.inventory.clear()
                                    } catch (e: Exception) {
                                        try { jb.setRecord(null) } catch (ignored: Exception) {}
                                    }
                                    jb.update(true, false)

                                    if (!transferredToHopper && recordToDrop != null) {
                                        val singleDrop = recordToDrop.clone().apply { amount = 1 }
                                        world.dropItemNaturally(location.clone().add(0.5, 1.0, 0.5), singleDrop)
                                    }
                                }
                            }
                        }
                        hopperCooldownUntil[location] = System.currentTimeMillis() + HOPPER_COOLDOWN_MS
                        loopingJukeboxes.remove(location)
                        stopMusicAtLocationWithSound(location, discId)
                        return@runAtFixedRate
                    }
                }

                // Pulse dancing every 3s (matches vanilla 60-tick interval for nearby allays & parrots)
                val nowMs = System.currentTimeMillis()
                if (nowMs - session.lastDancePulseAt >= 3000L) {
                    session.lastDancePulseAt = nowMs
                    pulseNearbyDancing(world, location, session.name, session.notifiedParrots)
                }
            }
            
            // Custom Particles (only spawn if players are within viewing range)
            if (plugin.config.getBoolean("jukebox.enable-particles", true)) {
                val range = getJukeboxRange().coerceAtMost(32.0)
                if (world.getNearbyPlayers(location, range).isNotEmpty()) {
                    val session = activeJukeboxes[location]
                    val discId = session?.discId ?: ""
                    spawnJukeboxParticle(world, location, discId)
                }
            }
            
        }, 1L, 10L)

        val newSession = PlayingSession(
            task,
            holoJava.uniqueId,
            holoBedrock.uniqueId,
            System.currentTimeMillis(),
            duration,
            discName,
            author,
            discId,
            lastDancePulseAt = System.currentTimeMillis()
        )
        activeJukeboxes[location] = newSession
        pulseNearbyDancing(world, location, discName, newSession.notifiedParrots)
    }

    private fun pulseNearbyDancing(
        world: org.bukkit.World,
        location: Location,
        discName: String,
        notifiedParrots: MutableSet<UUID>
    ) {
        val center = location.clone().add(0.5, 0.5, 0.5)
        try {
            world.sendGameEvent(null, org.bukkit.GameEvent.JUKEBOX_PLAY, center.toVector())
        } catch (ignored: Exception) {}

        world.getNearbyEntities(center, 10.0, 10.0, 10.0).forEach { entity ->
            if (entity is org.bukkit.entity.Allay && !entity.isDancing) {
                try {
                    entity.startDancing(location)
                } catch (ignored: Exception) {}
            }
        }

        val nearbyNewParrots = world.getNearbyEntities(center, 3.5, 3.5, 3.5).filter { entity ->
            entity is org.bukkit.entity.Parrot && notifiedParrots.add(entity.uniqueId)
        }
        if (nearbyNewParrots.isNotEmpty()) {
            val range = getJukeboxRange()
            val msg = Component.text("Now Playing: $discName", NamedTextColor.AQUA)
            val javaPlayers = world.getNearbyPlayers(location, range).filter { p ->
                !com.peyaj.jukeboxweb.geyser.GeyserHandler.isBedrockPlayer(p)
            }
            if (javaPlayers.isEmpty()) return

            val silentSong = try {
                org.bukkit.Registry.JUKEBOX_SONG.get(org.bukkit.NamespacedKey("peyajcustomdisc", "silent"))
            } catch (_: Throwable) {
                null
            }
            if (silentSong != null) {
                javaPlayers.forEach { p ->
                    p.playEffect(location, org.bukkit.Effect.RECORD_PLAY, silentSong)
                    p.sendActionBar(msg)
                }
                return
            }

            javaPlayers.forEach { p ->
                p.playEffect(location, org.bukkit.Effect.RECORD_PLAY, Material.MUSIC_DISC_13)
                p.stopSound("minecraft:music_disc.13", SoundCategory.RECORDS)
                p.stopSound("music_disc.13", SoundCategory.RECORDS)
                p.sendActionBar(msg)
            }
            // Retry stopping the dummy vanilla disc across early ticks because client OGG stream loading is async
            for (delayTicks in longArrayOf(1L, 2L, 4L, 8L, 15L)) {
                javaPlayers.forEach { p ->
                    p.scheduler.runDelayed(plugin, {
                        if (p.isOnline) {
                            p.stopSound("minecraft:music_disc.13", SoundCategory.RECORDS)
                            p.stopSound("music_disc.13", SoundCategory.RECORDS)
                            if (delayTicks == 1L) {
                                p.sendActionBar(msg)
                            }
                        }
                    }, null, delayTicks)
                }
            }
        }
    }

    private fun stopNearbyDancing(world: org.bukkit.World, location: Location) {
        val center = location.clone().add(0.5, 0.5, 0.5)
        try {
            world.sendGameEvent(null, org.bukkit.GameEvent.JUKEBOX_STOP_PLAY, center.toVector())
        } catch (ignored: Exception) {}

        world.getNearbyEntities(center, 12.0, 12.0, 12.0).forEach { entity ->
            if (entity is org.bukkit.entity.Allay && entity.isDancing) {
                val jukeboxLoc = try { entity.jukebox } catch (ignored: Exception) { null }
                if (jukeboxLoc == null || jukeboxLoc.block.location == location.block.location) {
                    try {
                        entity.stopDancing()
                    } catch (ignored: Exception) {}
                }
            }
        }

        val hasParrots = world.getNearbyEntities(center, 4.5, 4.5, 4.5).any { it is org.bukkit.entity.Parrot }
        if (hasParrots) {
            val range = getJukeboxRange()
            world.getNearbyPlayers(location, range).forEach { p ->
                if (!com.peyaj.jukeboxweb.geyser.GeyserHandler.isBedrockPlayer(p)) {
                    p.playEffect(location, org.bukkit.Effect.SOUND_STOP_JUKEBOX_SONG, 0)
                }
            }
        }
    }
    
    private fun configureHologram(hologram: TextDisplay, discName: String, author: String, looping: Boolean) {
        updateHologramText(hologram, discName, author, looping)
        hologram.billboard = Display.Billboard.CENTER
        // Enforce non-see-through occlusion for Bedrock block clipping
        hologram.isDefaultBackground = false
        hologram.backgroundColor = org.bukkit.Color.fromARGB(0, 0, 0, 0)
        hologram.transformation = hologram.transformation.apply { scale.set(0.5f, 0.5f, 0.5f) }
        hologram.isPersistent = false
        hologram.addScoreboardTag("peyaj_jukebox_display")
    }

    private fun updateHolograms(location: Location, javaUuid: UUID, bedrockUuid: UUID) {
        val world = location.world ?: return
        val session = activeJukeboxes[location] ?: return
        val looping = loopingJukeboxes.contains(location)
        
        val javaHolo = world.getEntity(javaUuid) as? TextDisplay
        if (javaHolo != null) updateHologramText(javaHolo, session.name, session.author, looping)
        
        val bedrockHolo = world.getEntity(bedrockUuid) as? TextDisplay
        if (bedrockHolo != null) updateHologramText(bedrockHolo, session.name, session.author, looping)
    }
    
    private fun updateHologramText(hologram: TextDisplay, discName: String, author: String, looping: Boolean) {
        val loopText = if (looping) " [∞]" else ""
        val color = if (looping) NamedTextColor.LIGHT_PURPLE else NamedTextColor.GOLD
        
        hologram.text(
            Component.text("♫ Now Playing$loopText ♫\n", color)
            .append(Component.text("$discName\n", NamedTextColor.AQUA))
            .append(Component.text("by $author", NamedTextColor.YELLOW))
        )
    }

    private fun stopVisuals(location: Location) {
        val session = activeJukeboxes.remove(location) ?: return
        session.task.cancel()

        val world = location.world ?: return
        if (plugin.isEnabled) {
            plugin.server.regionScheduler.execute(plugin, location) {
                world.getEntity(session.holoJavaUuid)?.remove()
                world.getEntity(session.holoBedrockUuid)?.remove()
            }
        } else if (!IS_FOLIA) {
            world.getEntity(session.holoJavaUuid)?.remove()
            world.getEntity(session.holoBedrockUuid)?.remove()
        }
    }

    private fun getJukeboxVolume(): Float = plugin.config.getDouble("jukebox.volume", 1.0).toFloat()
    private fun getJukeboxPitch(): Float = plugin.config.getDouble("jukebox.pitch", 1.0).toFloat()
    private fun getJukeboxRange(): Double = plugin.config.getDouble("jukebox.range", 64.0)

    // Sound playback — sends colon-separated key to Java players and dot-separated key to Bedrock players
    private fun playCustomDiscSound(world: org.bukkit.World, location: Location, discId: String) {
        val range = getJukeboxRange()
        val baseVolume = getJukeboxVolume()
        val pitch = getJukeboxPitch()
        val discCleanId = com.peyaj.jukeboxweb.disc.CustomDisc.cleanId(discId)
        val javaKey = "peyajcustomdisc:disc.$discCleanId"
        val bedrockKey = "peyajcustomdisc.disc.$discCleanId"
        
        // Java relies on 'attenuation_distance' embedded in the resource pack, so volume just scales the base amplitude (usually 1.0)
        // This gives a perfect linear fade out to the configured range.
        val javaVolume = baseVolume
        
        // Bedrock uses volume to calculate falloff distance heavily (vol 1.0 = ~16 blocks)
        val bedrockVolume = baseVolume * (range / 16.0).toFloat()

        world.getNearbyPlayers(location, range).forEach { p ->
            if (com.peyaj.jukeboxweb.geyser.GeyserHandler.isBedrockPlayer(p)) {
                p.playSound(location, bedrockKey, SoundCategory.RECORDS, bedrockVolume, pitch)
                p.playSound(location, "disc.$discCleanId", SoundCategory.RECORDS, bedrockVolume, pitch)
            } else {
                p.playSound(location, javaKey, SoundCategory.RECORDS, javaVolume, pitch)
            }
        }
    }

    // Sound stop — stops both Java and Bedrock sound keys for nearby players
    private fun stopCustomDiscSound(world: org.bukkit.World, location: Location, discId: String) {
        val range = getJukeboxRange()
        val discCleanId = com.peyaj.jukeboxweb.disc.CustomDisc.cleanId(discId)
        val javaKey = "peyajcustomdisc:disc.$discCleanId"
        val bedrockKey = "peyajcustomdisc.disc.$discCleanId"

        world.getNearbyPlayers(location, range).forEach { p ->
            if (com.peyaj.jukeboxweb.geyser.GeyserHandler.isBedrockPlayer(p)) {
                p.stopSound(bedrockKey, SoundCategory.RECORDS)
                p.stopSound("disc.$discCleanId", SoundCategory.RECORDS)
            } else {
                p.stopSound(javaKey, SoundCategory.RECORDS)
            }
        }
    }

    private fun spawnJukeboxParticle(world: org.bukkit.World, location: Location, discId: String) {
        val configType = plugin.config.getString("jukebox.particle-type", "MATCH") ?: "MATCH"
        val disc = plugin.discManager.getDisc(discId)
        val style = disc?.style?.lowercase() ?: "cat"
        
        val particleType = if (configType.equals("MATCH", ignoreCase = true)) {
            when (style) {
                "pigstep", "lava_chicken", "11" -> org.bukkit.Particle.FLAME
                "otherside", "5" -> org.bukkit.Particle.SOUL
                "creator", "relic" -> {
                    try {
                        org.bukkit.Particle.valueOf("ENCHANT")
                    } catch (e: Exception) {
                        try {
                            org.bukkit.Particle.valueOf("ENCHANTING_TABLE")
                        } catch (e2: Exception) {
                            org.bukkit.Particle.NOTE
                        }
                    }
                }
                "tears" -> org.bukkit.Particle.SPLASH
                else -> org.bukkit.Particle.NOTE
            }
        } else {
            try {
                org.bukkit.Particle.valueOf(configType.uppercase())
            } catch (e: Exception) {
                org.bukkit.Particle.NOTE
            }
        }

        val spawnLoc = location.clone().add(0.5, 1.2, 0.5)
        if (particleType == org.bukkit.Particle.NOTE) {
            val note = (0..24).random() / 24.0
            world.spawnParticle(org.bukkit.Particle.NOTE, spawnLoc, 0, note, 0.0, 0.0, 1.0)
        } else {
            try {
                if (particleType.name == "ENCHANT" || particleType.name == "ENCHANTING_TABLE") {
                    world.spawnParticle(particleType, spawnLoc, 3, 0.2, 0.2, 0.2, 0.1)
                } else {
                    world.spawnParticle(particleType, spawnLoc, 2, 0.15, 0.15, 0.15, 0.02)
                }
            } catch (e: Exception) {
                // Fallback
                val note = (0..24).random() / 24.0
                world.spawnParticle(org.bukkit.Particle.NOTE, spawnLoc, 0, note, 0.0, 0.0, 1.0)
            }
        }
    }

    @EventHandler
    fun onChunkLoad(event: ChunkLoadEvent) {
        try {
            event.chunk.getTileEntities(false).forEach { state ->
                if (state.type == Material.JUKEBOX) {
                    monitoredJukeboxes.add(state.location)
                }
            }
        } catch (_: Exception) {}
    }

    @EventHandler
    fun onChunkUnload(event: ChunkUnloadEvent) {
        val world = event.world
        val cx = event.chunk.x
        val cz = event.chunk.z
        monitoredJukeboxes.removeIf { loc ->
            loc.world == world && (loc.blockX shr 4) == cx && (loc.blockZ shr 4) == cz
        }
    }

    @EventHandler(ignoreCancelled = true)
    fun onBlockPlace(event: BlockPlaceEvent) {
        val block = event.blockPlaced
        if (block.type == Material.JUKEBOX) {
            monitoredJukeboxes.add(block.location)
            return
        }
        if (block.type == Material.HOPPER) {
            val hopperData = block.blockData as? HopperBlockData ?: return
            val target = block.getRelative(hopperData.facing)
            if (target.type == Material.JUKEBOX) {
                monitoredJukeboxes.add(target.location)
            }
        }
    }

    @EventHandler(ignoreCancelled = true)
    fun onInventoryMoveItem(event: InventoryMoveItemEvent) {
        val sourceHolder = event.source.holder
        if (sourceHolder is Jukebox && activeJukeboxes.containsKey(sourceHolder.location)) {
            // Prevent hoppers underneath from pulling out a custom disc while it is still playing
            event.isCancelled = true
            return
        }

        val destHolder = event.destination.holder
        if (destHolder is Hopper) {
            val hopperData = destHolder.block.blockData as? HopperBlockData ?: return
            val target = destHolder.block.getRelative(hopperData.facing)
            if (target.type == Material.JUKEBOX) {
                monitoredJukeboxes.add(target.location)
            }
        }
    }

    @EventHandler(ignoreCancelled = true)
    fun onBlockDispense(event: BlockDispenseEvent) {
        if (event.block.type != Material.DROPPER) return
        if (!plugin.discManager.isCustomDisc(event.item)) return

        val directional = event.block.blockData as? Directional ?: return
        val targetBlock = event.block.getRelative(directional.facing)
        if (targetBlock.type != Material.JUKEBOX) return

        val targetLoc = targetBlock.location
        if (activeJukeboxes.containsKey(targetLoc)) return

        val jukebox = targetBlock.state as? Jukebox ?: return
        if (!isJukeboxEmpty(jukebox)) return

        val discId = plugin.discManager.getDiscIdFromItem(event.item) ?: return
        if (plugin.discManager.getDisc(discId) == null) return

        val dropper = event.block.state as? Dropper ?: return
        val inv = dropper.inventory
        var consumedItem: org.bukkit.inventory.ItemStack? = null
        for (slot in 0 until inv.size) {
            val stack = inv.getItem(slot) ?: continue
            if (plugin.discManager.getDiscIdFromItem(stack) == discId) {
                consumedItem = stack.clone().apply { amount = 1 }
                if (stack.amount > 1) {
                    stack.amount -= 1
                    inv.setItem(slot, stack)
                } else {
                    inv.setItem(slot, null)
                }
                break
            }
        }
        if (consumedItem == null) return

        event.isCancelled = true
        monitoredJukeboxes.add(targetLoc)
        insertAndPlayCustomDiscFromAutomation(targetBlock, jukebox, consumedItem, discId)
    }

    private fun pollHopperJukeboxes() {
        if (monitoredJukeboxes.isEmpty()) return
        val now = System.currentTimeMillis()

        for (loc in monitoredJukeboxes.toList()) {
            if (activeJukeboxes.containsKey(loc)) continue
            if (now < (hopperCooldownUntil[loc] ?: 0L)) continue
            if (loc.world == null) {
                monitoredJukeboxes.remove(loc)
                continue
            }

            plugin.server.regionScheduler.execute(plugin, loc) {
                if (activeJukeboxes.containsKey(loc)) return@execute
                if (System.currentTimeMillis() < (hopperCooldownUntil[loc] ?: 0L)) return@execute
                if (!loc.isChunkLoaded) return@execute

                val block = loc.block
                if (block.type != Material.JUKEBOX) {
                    monitoredJukeboxes.remove(loc)
                    return@execute
                }

                val jukebox = block.state as? Jukebox ?: return@execute
                if (!isJukeboxEmpty(jukebox)) return@execute

                for (face in FEED_FACES) {
                    val neighbor = block.getRelative(face)
                    if (neighbor.type != Material.HOPPER) continue
                    val hopperData = neighbor.blockData as? HopperBlockData ?: continue
                    if (!hopperData.isEnabled || hopperData.facing != face.oppositeFace) continue

                    val hopper = neighbor.state as? Hopper ?: continue
                    val inv = hopper.inventory
                    var fed = false
                    for (slot in 0 until inv.size) {
                        val stack = inv.getItem(slot) ?: continue
                        if (!plugin.discManager.isCustomDisc(stack)) continue
                        val discId = plugin.discManager.getDiscIdFromItem(stack) ?: continue
                        if (plugin.discManager.getDisc(discId) == null) continue

                        val placedItem = stack.clone().apply { amount = 1 }
                        if (stack.amount > 1) {
                            stack.amount -= 1
                            inv.setItem(slot, stack)
                        } else {
                            inv.setItem(slot, null)
                        }

                        insertAndPlayCustomDiscFromAutomation(block, jukebox, placedItem, discId)
                        fed = true
                        break
                    }
                    if (fed) break
                }
            }
        }
    }

    private fun insertAndPlayCustomDiscFromAutomation(
        block: org.bukkit.block.Block,
        jukebox: Jukebox,
        placedItem: org.bukkit.inventory.ItemStack,
        discId: String
    ) {
        try {
            jukebox.inventory.setItem(0, placedItem)
        } catch (e: Exception) {
            try { jukebox.setRecord(placedItem) } catch (_: Exception) {}
        }
        jukebox.update(true, false)
        try { jukebox.stopPlaying() } catch (_: Exception) {}

        val disc = plugin.discManager.getDisc(discId) ?: return
        playCustomDiscSound(block.world, block.location, discId)

        val msg = Component.text("Now Playing: ${disc.name}", NamedTextColor.AQUA)
        block.world.getNearbyPlayers(block.location, getJukeboxRange()).forEach { p ->
            p.sendActionBar(msg)
        }
        startVisuals(block.location, disc.name, disc.author, disc.durationSeconds, discId)
    }

    private fun tryTransferToBottomHopper(location: Location, discItem: org.bukkit.inventory.ItemStack): Boolean {
        val belowBlock = location.block.getRelative(BlockFace.DOWN)
        if (belowBlock.type != Material.HOPPER) return false
        val hopperData = belowBlock.blockData as? HopperBlockData ?: return false
        if (!hopperData.isEnabled) return false
        val hopper = belowBlock.state as? Hopper ?: return false

        val single = discItem.clone().apply { amount = 1 }
        val leftover = hopper.inventory.addItem(single)
        return leftover.isEmpty()
    }

    private fun isJukeboxEmpty(jukebox: Jukebox): Boolean {
        return try {
            val item = jukebox.inventory.getItem(0)
            item == null || item.type == Material.AIR
        } catch (e: Exception) {
            try { !jukebox.hasRecord() } catch (_: Exception) { true }
        }
    }
}
