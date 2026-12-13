package com.peyaj.jukeboxweb.fabric.listener

import com.peyaj.jukeboxweb.disc.CustomDisc
import com.peyaj.jukeboxweb.fabric.PeyajCustomDiscFabric
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents
import net.fabricmc.fabric.api.event.player.UseBlockCallback
import net.minecraft.block.Blocks
import net.minecraft.block.HopperBlock
import net.minecraft.block.JukeboxBlock
import net.minecraft.block.entity.HopperBlockEntity
import net.minecraft.block.entity.JukeboxBlockEntity
import net.minecraft.entity.ItemEntity
import net.minecraft.entity.passive.AllayEntity
import net.minecraft.entity.passive.ParrotEntity
import net.minecraft.item.ItemStack
import net.minecraft.item.Items
import net.minecraft.network.packet.s2c.play.StopSoundS2CPacket
import net.minecraft.particle.ParticleTypes
import net.minecraft.registry.RegistryKey
import net.minecraft.registry.RegistryKeys
import net.minecraft.server.MinecraftServer
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.server.world.ServerWorld
import net.minecraft.sound.SoundCategory
import net.minecraft.sound.SoundEvent
import net.minecraft.text.Text
import net.minecraft.util.ActionResult
import net.minecraft.util.Formatting
import net.minecraft.util.Hand
import net.minecraft.util.Identifier
import net.minecraft.util.math.BlockPos
import net.minecraft.util.math.Box
import net.minecraft.util.math.Direction
import net.minecraft.util.math.Vec3d
import net.minecraft.world.World
import net.minecraft.world.event.GameEvent
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

object FabricJukeboxListener {

    private const val DANCE_EVENT_INTERVAL_TICKS = 60
    private const val HOPPER_POLL_INTERVAL_TICKS = 8
    private val SILENT_SONG_ID = Identifier.of("peyajcustomdisc", "silent")
    private val STOP_RETRY_TICKS = intArrayOf(1, 2, 4, 8, 15)
    private val FEED_DIRECTIONS = arrayOf(
        Direction.UP,
        Direction.NORTH,
        Direction.SOUTH,
        Direction.EAST,
        Direction.WEST
    )

    private data class JukeboxKey(
        val worldKey: RegistryKey<World>,
        val pos: BlockPos
    )

    private data class PlayingSession(
        val discId: String,
        val discName: String,
        val discAuthor: String,
        val durationSeconds: Int,
        var ticksRemaining: Int,
        var danceTickCounter: Int = 0
    )

    private data class PendingVanillaStop(
        val worldKey: RegistryKey<World>,
        val center: Vec3d,
        val soundId: Identifier,
        val nowPlayingMsg: Text,
        var ticksElapsed: Int = 0
    )

    private val activeJukeboxes = ConcurrentHashMap<JukeboxKey, PlayingSession>()
    private val pendingVanillaStops = CopyOnWriteArrayList<PendingVanillaStop>()
    private val trackedJukeboxes = ConcurrentHashMap.newKeySet<JukeboxKey>()
    private val hopperCooldownUntilTick = ConcurrentHashMap<JukeboxKey, Long>()
    private var serverTickCounter: Long = 0L

    fun clearSessions(server: MinecraftServer? = null) {
        if (server != null) {
            activeJukeboxes.keys.forEach { key ->
                val world = server.getWorld(key.worldKey)
                if (world != null && world.isChunkLoaded(key.pos.x shr 4, key.pos.z shr 4)) {
                    setHasRecordState(world, key.pos, false)
                }
            }
        }
        activeJukeboxes.clear()
        pendingVanillaStops.clear()
        trackedJukeboxes.clear()
        hopperCooldownUntilTick.clear()
    }

    fun register() {
        // Track jukeboxes across chunk load/unload so hopper auto-feed works across restarts
        ServerChunkEvents.CHUNK_LOAD.register { world, chunk ->
            val worldKey = world.registryKey
            chunk.blockEntities.values.forEach { be ->
                if (be is JukeboxBlockEntity) {
                    trackedJukeboxes.add(JukeboxKey(worldKey, be.pos.toImmutable()))
                }
            }
        }

        ServerChunkEvents.CHUNK_UNLOAD.register { world, chunk ->
            val worldKey = world.registryKey
            val cx = chunk.pos.x
            val cz = chunk.pos.z
            trackedJukeboxes.removeIf { key ->
                key.worldKey == worldKey && (key.pos.x shr 4) == cx && (key.pos.z shr 4) == cz
            }
        }

        UseBlockCallback.EVENT.register { player, world, hand, hitResult ->
            if (world.isClient || hand != Hand.MAIN_HAND) return@register ActionResult.PASS
            val serverWorld = world as? ServerWorld ?: return@register ActionResult.PASS
            val pos = hitResult.blockPos
            val state = world.getBlockState(pos)
            val heldItem = player.getStackInHand(hand)

            // Track newly placed jukeboxes or hoppers placed adjacent to a jukebox
            if (heldItem.isOf(Items.JUKEBOX)) {
                trackedJukeboxes.add(JukeboxKey(serverWorld.registryKey, pos.offset(hitResult.side).toImmutable()))
            } else if (heldItem.isOf(Items.HOPPER)) {
                if (state.isOf(Blocks.JUKEBOX)) {
                    trackedJukeboxes.add(JukeboxKey(serverWorld.registryKey, pos.toImmutable()))
                }
                val placedPos = pos.offset(hitResult.side)
                for (dir in Direction.entries) {
                    val adj = placedPos.offset(dir)
                    if (world.getBlockState(adj).isOf(Blocks.JUKEBOX)) {
                        trackedJukeboxes.add(JukeboxKey(serverWorld.registryKey, adj.toImmutable()))
                    }
                }
            }

            if (!state.isOf(Blocks.JUKEBOX)) return@register ActionResult.PASS

            val key = JukeboxKey(serverWorld.registryKey, pos.toImmutable())
            trackedJukeboxes.add(key)
            val discMgr = PeyajCustomDiscFabric.discManager

            // 1. If jukebox is already playing a custom disc -> atomically remove session, stop & eject 1 disc
            val existing = activeJukeboxes.remove(key)
            if (existing != null) {
                setHasRecordState(serverWorld, pos, false)
                hopperCooldownUntilTick[key] = serverTickCounter + HOPPER_POLL_INTERVAL_TICKS
                stopPlaying(serverWorld, pos, existing.discId)
                stopNearbyDancing(serverWorld, pos)

                val discItem = discMgr.createDiscItem(existing.discId)
                if (discItem != null) {
                    val drop = ItemEntity(serverWorld, pos.x + 0.5, pos.y + 1.0, pos.z + 0.5, discItem)
                    serverWorld.spawnEntity(drop)
                }
                return@register ActionResult.SUCCESS
            }

            // 2. If player is holding a custom disc -> Play
            if (discMgr.isCustomDisc(heldItem)) {
                val jb = serverWorld.getBlockEntity(pos) as? JukeboxBlockEntity
                if (jb != null && !jb.stack.isEmpty) {
                    return@register ActionResult.PASS
                }

                val discId = discMgr.getDiscIdFromItem(heldItem) ?: return@register ActionResult.PASS
                val disc = discMgr.getDisc(discId) ?: return@register ActionResult.PASS

                if (!player.isCreative) {
                    heldItem.decrement(1)
                }

                startCustomDiscPlayback(serverWorld, key, disc, player as? ServerPlayerEntity)
                return@register ActionResult.SUCCESS
            }

            ActionResult.PASS
        }

        // On block break, atomically remove active session and drop 1 disc
        PlayerBlockBreakEvents.AFTER.register { world, _, pos, _, _ ->
            if (world.isClient) return@register
            val serverWorld = world as? ServerWorld ?: return@register
            val key = JukeboxKey(serverWorld.registryKey, pos.toImmutable())
            trackedJukeboxes.remove(key)
            hopperCooldownUntilTick.remove(key)
            val session = activeJukeboxes.remove(key) ?: return@register
            stopPlaying(serverWorld, pos, session.discId)
            stopNearbyDancing(serverWorld, pos)
            val discItem = PeyajCustomDiscFabric.discManager.createDiscItem(session.discId)
            if (discItem != null) {
                val drop = ItemEntity(serverWorld, pos.x + 0.5, pos.y + 0.5, pos.z + 0.5, discItem)
                serverWorld.spawnEntity(drop)
            }
        }

        // Periodic tick update: particle emissions, mob dancing pulse, session expiration, and hopper auto-feed
        ServerTickEvents.END_SERVER_TICK.register { server ->
            serverTickCounter++
            processPendingVanillaStops(server)
            val expiredOrBroken = mutableListOf<JukeboxKey>()
            activeJukeboxes.forEach { (key, session) ->
                val world = server.getWorld(key.worldKey)
                if (world == null) {
                    expiredOrBroken.add(key)
                    return@forEach
                }

                session.ticksRemaining--
                session.danceTickCounter++

                val isLoaded = world.isChunkLoaded(key.pos.x shr 4, key.pos.z shr 4)
                if (isLoaded && !world.getBlockState(key.pos).isOf(Blocks.JUKEBOX)) {
                    expiredOrBroken.add(key)
                    return@forEach
                }

                if (session.ticksRemaining <= 0) {
                    expiredOrBroken.add(key)
                } else if (isLoaded) {
                    if (session.ticksRemaining % 20 == 0) {
                        world.spawnParticles(
                            ParticleTypes.NOTE,
                            key.pos.x + 0.5,
                            key.pos.y + 1.2,
                            key.pos.z + 0.5,
                            1,
                            0.1,
                            0.1,
                            0.1,
                            0.0
                        )
                    }
                    if (session.danceTickCounter >= DANCE_EVENT_INTERVAL_TICKS) {
                        session.danceTickCounter = 0
                        pulseNearbyDancing(world, key.pos, session.discName, session.discAuthor)
                    }
                }
            }

            expiredOrBroken.forEach { key ->
                val session = activeJukeboxes.remove(key) ?: return@forEach
                val world = server.getWorld(key.worldKey) ?: return@forEach
                stopPlaying(world, key.pos, session.discId)
                if (world.isChunkLoaded(key.pos.x shr 4, key.pos.z shr 4)) {
                    stopNearbyDancing(world, key.pos)
                    if (world.getBlockState(key.pos).isOf(Blocks.JUKEBOX)) {
                        setHasRecordState(world, key.pos, false)
                        hopperCooldownUntilTick[key] = serverTickCounter + HOPPER_POLL_INTERVAL_TICKS
                        val discItem = PeyajCustomDiscFabric.discManager.createDiscItem(session.discId)
                        if (discItem != null && !tryInsertIntoBottomHopper(world, key.pos, discItem)) {
                            val drop = ItemEntity(world, key.pos.x + 0.5, key.pos.y + 1.0, key.pos.z + 0.5, discItem)
                            world.spawnEntity(drop)
                        }
                    }
                }
            }

            if (serverTickCounter % HOPPER_POLL_INTERVAL_TICKS == 0L) {
                pollHopperJukeboxes(server)
            }
        }
    }

    private fun startCustomDiscPlayback(
        serverWorld: ServerWorld,
        key: JukeboxKey,
        disc: CustomDisc,
        initiator: ServerPlayerEntity?
    ) {
        val pos = key.pos
        val duration = if (disc.durationSeconds > 0) disc.durationSeconds else 180
        activeJukeboxes[key] = PlayingSession(
            discId = disc.id,
            discName = disc.name,
            discAuthor = disc.author,
            durationSeconds = duration,
            ticksRemaining = duration * 20
        )

        setHasRecordState(serverWorld, pos, true)

        val msg = buildNowPlayingText(disc.name, disc.author)
        startNearbyDancing(serverWorld, pos, disc.name, disc.author)

        val soundId = Identifier.of("peyajcustomdisc", "disc.${disc.cleanId}")
        val soundEvent = SoundEvent.of(soundId)
        serverWorld.playSound(null, pos.x + 0.5, pos.y + 0.5, pos.z + 0.5, soundEvent, SoundCategory.RECORDS, 1.0f, 1.0f)

        if (initiator != null) {
            initiator.sendMessage(msg, true)
        } else {
            val center = Vec3d.ofCenter(pos)
            serverWorld.players.forEach { p ->
                if (p.squaredDistanceTo(center) <= 4096.0) {
                    p.sendMessage(msg, true)
                }
            }
        }

        serverWorld.spawnParticles(ParticleTypes.NOTE, pos.x + 0.5, pos.y + 1.2, pos.z + 0.5, 3, 0.2, 0.2, 0.2, 0.0)
    }

    private fun pollHopperJukeboxes(server: MinecraftServer) {
        if (trackedJukeboxes.isEmpty()) return
        val discMgr = PeyajCustomDiscFabric.discManager
        val stale = mutableListOf<JukeboxKey>()

        for (key in trackedJukeboxes) {
            if (activeJukeboxes.containsKey(key)) continue
            if (serverTickCounter < (hopperCooldownUntilTick[key] ?: 0L)) continue

            val world = server.getWorld(key.worldKey)
            if (world == null) {
                stale.add(key)
                continue
            }
            if (!world.isChunkLoaded(key.pos.x shr 4, key.pos.z shr 4)) continue

            val state = world.getBlockState(key.pos)
            if (!state.isOf(Blocks.JUKEBOX)) {
                stale.add(key)
                continue
            }

            val jb = world.getBlockEntity(key.pos) as? JukeboxBlockEntity
            if (jb != null && !jb.stack.isEmpty) continue

            for (dir in FEED_DIRECTIONS) {
                val neighborPos = key.pos.offset(dir)
                val neighborState = world.getBlockState(neighborPos)
                if (!neighborState.isOf(Blocks.HOPPER)) continue
                if (!neighborState.get(HopperBlock.ENABLED)) continue
                if (neighborState.get(HopperBlock.FACING) != dir.opposite) continue

                val hopper = world.getBlockEntity(neighborPos) as? HopperBlockEntity ?: continue
                var fed = false
                for (slot in 0 until hopper.size()) {
                    val stack = hopper.getStack(slot)
                    if (stack.isEmpty || !discMgr.isCustomDisc(stack)) continue
                    val discId = discMgr.getDiscIdFromItem(stack) ?: continue
                    val disc = discMgr.getDisc(discId) ?: continue

                    stack.decrement(1)
                    hopper.markDirty()
                    startCustomDiscPlayback(world, key, disc, initiator = null)
                    fed = true
                    break
                }
                if (fed) break
            }
        }

        if (stale.isNotEmpty()) {
            trackedJukeboxes.removeAll(stale.toSet())
        }
    }

    private fun tryInsertIntoBottomHopper(world: ServerWorld, pos: BlockPos, discItem: ItemStack): Boolean {
        val belowPos = pos.down()
        val belowState = world.getBlockState(belowPos)
        if (!belowState.isOf(Blocks.HOPPER)) return false
        if (!belowState.get(HopperBlock.ENABLED)) return false
        val hopper = world.getBlockEntity(belowPos) as? HopperBlockEntity ?: return false

        val remaining = HopperBlockEntity.transfer(null, hopper, discItem.copyWithCount(1), Direction.UP)
        if (remaining.isEmpty) {
            hopper.markDirty()
            return true
        }
        return false
    }

    private fun setHasRecordState(world: ServerWorld, pos: BlockPos, hasRecord: Boolean) {
        val state = world.getBlockState(pos)
        if (state.isOf(Blocks.JUKEBOX) && state.get(JukeboxBlock.HAS_RECORD) != hasRecord) {
            world.setBlockState(pos, state.with(JukeboxBlock.HAS_RECORD, hasRecord), 3)
        }
    }

    private fun buildNowPlayingText(name: String, author: String): Text {
        return Text.literal("♫ Now Playing: ").formatted(Formatting.GOLD)
            .append(Text.literal(name).formatted(Formatting.AQUA))
            .append(Text.literal(" by ").formatted(Formatting.GRAY))
            .append(Text.literal(author).formatted(Formatting.YELLOW))
    }

    private fun startNearbyDancing(world: ServerWorld, pos: BlockPos, discName: String, discAuthor: String) {
        val state = world.getBlockState(pos)
        world.emitGameEvent(GameEvent.JUKEBOX_PLAY, Vec3d.ofCenter(pos), GameEvent.Emitter.of(state))

        val allayBox = Box(pos).expand(10.0)
        world.getEntitiesByClass(AllayEntity::class.java, allayBox) { true }.forEach { allay ->
            allay.updateJukeboxPos(pos, true)
        }

        notifyNewNearbyParrots(world, pos, discName, discAuthor)
    }

    private fun pulseNearbyDancing(world: ServerWorld, pos: BlockPos, discName: String, discAuthor: String) {
        val state = world.getBlockState(pos)
        world.emitGameEvent(GameEvent.JUKEBOX_PLAY, Vec3d.ofCenter(pos), GameEvent.Emitter.of(state))

        val allayBox = Box(pos).expand(10.0)
        world.getEntitiesByClass(AllayEntity::class.java, allayBox) { !it.isDancing }.forEach { allay ->
            allay.updateJukeboxPos(pos, true)
        }

        notifyNewNearbyParrots(world, pos, discName, discAuthor)
    }

    /**
     * Triggers client-side parrot dance via world event 1010 using the silent datapack JukeboxSong
     * so zero vanilla disc audio starts. Falls back to multi-tick StopSound retries only if absent.
     */
    private fun notifyNewNearbyParrots(world: ServerWorld, pos: BlockPos, discName: String, discAuthor: String) {
        val parrotBox = Box(pos).expand(3.5)
        val parrotsToStart = world.getEntitiesByClass(ParrotEntity::class.java, parrotBox) { !it.isSongPlaying }
        if (parrotsToStart.isEmpty()) return

        parrotsToStart.forEach { it.setNearbySongPlaying(pos, true) }

        val songRegistry = world.registryManager.get(RegistryKeys.JUKEBOX_SONG)
        val nowPlayingMsg = buildNowPlayingText(discName, discAuthor)
        val center = Vec3d.ofCenter(pos)

        val silentSong = songRegistry.get(SILENT_SONG_ID)
        val silentRawId = if (silentSong != null) songRegistry.getRawId(silentSong) else -1
        if (silentRawId >= 0) {
            world.syncWorldEvent(null, 1010, pos, silentRawId)
            world.players.forEach { p ->
                if (p.squaredDistanceTo(center) <= 4096.0) {
                    p.sendMessage(nowPlayingMsg, true)
                }
            }
            return
        }

        val firstSong = songRegistry.getEntry(0)
        if (firstSong.isPresent) {
            val vanillaSoundId = firstSong.get().value().soundEvent().value().id
            world.syncWorldEvent(null, 1010, pos, 0)

            val stopPacket = StopSoundS2CPacket(vanillaSoundId, SoundCategory.RECORDS)
            world.players.forEach { p ->
                if (p.squaredDistanceTo(center) <= 4096.0) {
                    p.networkHandler.sendPacket(stopPacket)
                    p.sendMessage(nowPlayingMsg, true)
                }
            }
            pendingVanillaStops.add(PendingVanillaStop(world.registryKey, center, vanillaSoundId, nowPlayingMsg))
        }
    }

    private fun processPendingVanillaStops(server: net.minecraft.server.MinecraftServer) {
        if (pendingVanillaStops.isEmpty()) return
        val completed = mutableListOf<PendingVanillaStop>()
        for (entry in pendingVanillaStops) {
            entry.ticksElapsed++
            if (entry.ticksElapsed in STOP_RETRY_TICKS) {
                val world = server.getWorld(entry.worldKey)
                if (world != null) {
                    val stopPacket = StopSoundS2CPacket(entry.soundId, SoundCategory.RECORDS)
                    world.players.forEach { p ->
                        if (p.squaredDistanceTo(entry.center) <= 4096.0) {
                            p.networkHandler.sendPacket(stopPacket)
                            if (entry.ticksElapsed == 1) {
                                p.sendMessage(entry.nowPlayingMsg, true)
                            }
                        }
                    }
                }
            }
            if (entry.ticksElapsed >= 15) {
                completed.add(entry)
            }
        }
        if (completed.isNotEmpty()) {
            pendingVanillaStops.removeAll(completed.toSet())
        }
    }

    private fun stopNearbyDancing(world: ServerWorld, pos: BlockPos) {
        val state = world.getBlockState(pos)
        world.emitGameEvent(GameEvent.JUKEBOX_STOP_PLAY, Vec3d.ofCenter(pos), GameEvent.Emitter.of(state))

        val allayBox = Box(pos).expand(12.0)
        world.getEntitiesByClass(AllayEntity::class.java, allayBox) { it.isDancing }.forEach { allay ->
            allay.updateJukeboxPos(pos, false)
        }

        val parrotBox = Box(pos).expand(4.5)
        val nearbyParrots = world.getEntitiesByClass(ParrotEntity::class.java, parrotBox) { true }
        if (nearbyParrots.isNotEmpty()) {
            nearbyParrots.forEach { it.setNearbySongPlaying(pos, false) }
            world.syncWorldEvent(null, 1011, pos, 0)
        }
    }

    private fun stopPlaying(world: ServerWorld, pos: BlockPos, discId: String) {
        val soundId = Identifier.of("peyajcustomdisc", "disc.${CustomDisc.cleanId(discId)}")
        val packet = StopSoundS2CPacket(soundId, SoundCategory.RECORDS)
        world.server.playerManager.playerList.forEach { p ->
            p.networkHandler.sendPacket(packet)
        }
    }
}
