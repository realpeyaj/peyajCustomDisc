package com.peyaj.jukeboxweb.fabric.listener

import com.peyaj.jukeboxweb.disc.CustomDisc
import com.peyaj.jukeboxweb.fabric.PeyajCustomDiscFabric
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents
import net.fabricmc.fabric.api.event.player.UseBlockCallback
import net.minecraft.ChatFormatting
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.core.particles.ParticleTypes
import net.minecraft.core.registries.Registries
import net.minecraft.network.chat.Component
import net.minecraft.network.protocol.game.ClientboundStopSoundPacket
import net.minecraft.resources.Identifier
import net.minecraft.resources.ResourceKey
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.sounds.SoundEvent
import net.minecraft.sounds.SoundSource
import net.minecraft.world.InteractionHand
import net.minecraft.world.InteractionResult
import net.minecraft.world.entity.animal.allay.Allay
import net.minecraft.world.entity.animal.parrot.Parrot
import net.minecraft.world.entity.item.ItemEntity
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.HopperBlock
import net.minecraft.world.level.block.JukeboxBlock
import net.minecraft.world.level.block.entity.HopperBlockEntity
import net.minecraft.world.level.block.entity.JukeboxBlockEntity
import net.minecraft.world.level.gameevent.GameEvent
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.Vec3
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

object FabricJukeboxListener {

    private const val DANCE_EVENT_INTERVAL_TICKS = 60
    private const val HOPPER_POLL_INTERVAL_TICKS = 8
    private val SILENT_SONG_ID = Identifier.fromNamespaceAndPath("peyajcustomdisc", "silent")
    private val STOP_RETRY_TICKS = intArrayOf(1, 2, 4, 8, 15)
    private val FEED_DIRECTIONS = arrayOf(
        Direction.UP,
        Direction.NORTH,
        Direction.SOUTH,
        Direction.EAST,
        Direction.WEST
    )

    private data class JukeboxKey(
        val worldKey: ResourceKey<Level>,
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
        val worldKey: ResourceKey<Level>,
        val center: Vec3,
        val soundId: Identifier,
        val nowPlayingMsg: Component,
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
                val world = server.getLevel(key.worldKey)
                if (world != null && world.isLoaded(key.pos)) {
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
        ServerChunkEvents.CHUNK_LOAD.register { world, chunk, _ ->
            val worldKey = world.dimension()
            chunk.blockEntities.values.forEach { be ->
                if (be is JukeboxBlockEntity) {
                    trackedJukeboxes.add(JukeboxKey(worldKey, be.blockPos.immutable()))
                }
            }
        }

        ServerChunkEvents.CHUNK_UNLOAD.register { world, chunk ->
            val worldKey = world.dimension()
            val cx = chunk.pos.x
            val cz = chunk.pos.z
            trackedJukeboxes.removeIf { key ->
                key.worldKey == worldKey && (key.pos.x shr 4) == cx && (key.pos.z shr 4) == cz
            }
        }

        UseBlockCallback.EVENT.register { player, world, hand, hitResult ->
            if (world.isClientSide || hand != InteractionHand.MAIN_HAND) return@register InteractionResult.PASS
            val serverWorld = world as? ServerLevel ?: return@register InteractionResult.PASS
            val pos = hitResult.blockPos
            val state = world.getBlockState(pos)
            val heldItem = player.getItemInHand(hand)

            // Track newly placed jukeboxes or hoppers placed adjacent to a jukebox
            if (heldItem.`is`(Items.JUKEBOX)) {
                trackedJukeboxes.add(JukeboxKey(serverWorld.dimension(), pos.relative(hitResult.direction).immutable()))
            } else if (heldItem.`is`(Items.HOPPER)) {
                if (state.`is`(Blocks.JUKEBOX)) {
                    trackedJukeboxes.add(JukeboxKey(serverWorld.dimension(), pos.immutable()))
                }
                val placedPos = pos.relative(hitResult.direction)
                for (dir in Direction.entries) {
                    val adj = placedPos.relative(dir)
                    if (world.getBlockState(adj).`is`(Blocks.JUKEBOX)) {
                        trackedJukeboxes.add(JukeboxKey(serverWorld.dimension(), adj.immutable()))
                    }
                }
            }

            if (!state.`is`(Blocks.JUKEBOX)) return@register InteractionResult.PASS

            val key = JukeboxKey(serverWorld.dimension(), pos.immutable())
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
                    serverWorld.addFreshEntity(drop)
                }
                return@register InteractionResult.SUCCESS
            }

            // 2. If player is holding a custom disc -> Play
            if (discMgr.isCustomDisc(heldItem)) {
                val jb = serverWorld.getBlockEntity(pos) as? JukeboxBlockEntity
                if (jb != null && !jb.theItem.isEmpty) {
                    return@register InteractionResult.PASS
                }

                val discId = discMgr.getDiscIdFromItem(heldItem) ?: return@register InteractionResult.PASS
                val disc = discMgr.getDisc(discId) ?: return@register InteractionResult.PASS

                if (!player.abilities.instabuild) {
                    heldItem.shrink(1)
                }

                startCustomDiscPlayback(serverWorld, key, disc, player as? ServerPlayer)
                return@register InteractionResult.SUCCESS
            }

            InteractionResult.PASS
        }

        // On block break, atomically remove active session and drop 1 disc
        PlayerBlockBreakEvents.AFTER.register { world, _, pos, _, _ ->
            if (world.isClientSide) return@register
            val serverWorld = world as? ServerLevel ?: return@register
            val key = JukeboxKey(serverWorld.dimension(), pos.immutable())
            trackedJukeboxes.remove(key)
            hopperCooldownUntilTick.remove(key)
            val session = activeJukeboxes.remove(key) ?: return@register
            stopPlaying(serverWorld, pos, session.discId)
            stopNearbyDancing(serverWorld, pos)
            val discItem = PeyajCustomDiscFabric.discManager.createDiscItem(session.discId)
            if (discItem != null) {
                val drop = ItemEntity(serverWorld, pos.x + 0.5, pos.y + 0.5, pos.z + 0.5, discItem)
                serverWorld.addFreshEntity(drop)
            }
        }

        // Periodic tick update: particle emissions, mob dancing pulse, session expiration, and hopper auto-feed
        ServerTickEvents.END_SERVER_TICK.register { server ->
            serverTickCounter++
            processPendingVanillaStops(server)
            val expiredOrBroken = mutableListOf<JukeboxKey>()
            activeJukeboxes.forEach { (key, session) ->
                val world = server.getLevel(key.worldKey)
                if (world == null) {
                    expiredOrBroken.add(key)
                    return@forEach
                }

                session.ticksRemaining--
                session.danceTickCounter++

                val isLoaded = world.isLoaded(key.pos)
                if (isLoaded && !world.getBlockState(key.pos).`is`(Blocks.JUKEBOX)) {
                    expiredOrBroken.add(key)
                    return@forEach
                }

                if (session.ticksRemaining <= 0) {
                    expiredOrBroken.add(key)
                } else if (isLoaded) {
                    if (session.ticksRemaining % 20 == 0) {
                        world.sendParticles(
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
                val world = server.getLevel(key.worldKey) ?: return@forEach
                stopPlaying(world, key.pos, session.discId)
                if (world.isLoaded(key.pos)) {
                    stopNearbyDancing(world, key.pos)
                    if (world.getBlockState(key.pos).`is`(Blocks.JUKEBOX)) {
                        setHasRecordState(world, key.pos, false)
                        hopperCooldownUntilTick[key] = serverTickCounter + HOPPER_POLL_INTERVAL_TICKS
                        val discItem = PeyajCustomDiscFabric.discManager.createDiscItem(session.discId)
                        if (discItem != null && !tryInsertIntoBottomHopper(world, key.pos, discItem)) {
                            val drop = ItemEntity(world, key.pos.x + 0.5, key.pos.y + 1.0, key.pos.z + 0.5, discItem)
                            world.addFreshEntity(drop)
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
        serverWorld: ServerLevel,
        key: JukeboxKey,
        disc: CustomDisc,
        initiator: ServerPlayer?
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

        val soundId = Identifier.fromNamespaceAndPath("peyajcustomdisc", "disc.${disc.cleanId}")
        val soundEvent = SoundEvent.createVariableRangeEvent(soundId)
        serverWorld.playSound(null, pos.x + 0.5, pos.y + 0.5, pos.z + 0.5, soundEvent, SoundSource.RECORDS, 1.0f, 1.0f)

        if (initiator != null) {
            initiator.sendSystemMessage(msg, true)
        } else {
            val center = Vec3.atCenterOf(pos)
            serverWorld.players().forEach { p ->
                if (p.distanceToSqr(center) <= 4096.0) {
                    p.sendSystemMessage(msg, true)
                }
            }
        }

        serverWorld.sendParticles(ParticleTypes.NOTE, pos.x + 0.5, pos.y + 1.2, pos.z + 0.5, 3, 0.2, 0.2, 0.2, 0.0)
    }

    private fun pollHopperJukeboxes(server: MinecraftServer) {
        if (trackedJukeboxes.isEmpty()) return
        val discMgr = PeyajCustomDiscFabric.discManager
        val stale = mutableListOf<JukeboxKey>()

        for (key in trackedJukeboxes) {
            if (activeJukeboxes.containsKey(key)) continue
            if (serverTickCounter < (hopperCooldownUntilTick[key] ?: 0L)) continue

            val world = server.getLevel(key.worldKey)
            if (world == null) {
                stale.add(key)
                continue
            }
            if (!world.isLoaded(key.pos)) continue

            val state = world.getBlockState(key.pos)
            if (!state.`is`(Blocks.JUKEBOX)) {
                stale.add(key)
                continue
            }

            val jb = world.getBlockEntity(key.pos) as? JukeboxBlockEntity
            if (jb != null && !jb.theItem.isEmpty) continue

            for (dir in FEED_DIRECTIONS) {
                val neighborPos = key.pos.relative(dir)
                val neighborState = world.getBlockState(neighborPos)
                if (!neighborState.`is`(Blocks.HOPPER)) continue
                if (!neighborState.getValue(HopperBlock.ENABLED)) continue
                if (neighborState.getValue(HopperBlock.FACING) != dir.opposite) continue

                val hopper = world.getBlockEntity(neighborPos) as? HopperBlockEntity ?: continue
                var fed = false
                for (slot in 0 until hopper.containerSize) {
                    val stack = hopper.getItem(slot)
                    if (stack.isEmpty || !discMgr.isCustomDisc(stack)) continue
                    val discId = discMgr.getDiscIdFromItem(stack) ?: continue
                    val disc = discMgr.getDisc(discId) ?: continue

                    stack.shrink(1)
                    hopper.setChanged()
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

    private fun tryInsertIntoBottomHopper(world: ServerLevel, pos: BlockPos, discItem: ItemStack): Boolean {
        val belowPos = pos.below()
        val belowState = world.getBlockState(belowPos)
        if (!belowState.`is`(Blocks.HOPPER)) return false
        if (!belowState.getValue(HopperBlock.ENABLED)) return false
        val hopper = world.getBlockEntity(belowPos) as? HopperBlockEntity ?: return false

        val remaining = HopperBlockEntity.addItem(null, hopper, discItem.copyWithCount(1), Direction.UP)
        if (remaining.isEmpty) {
            hopper.setChanged()
            return true
        }
        return false
    }

    private fun setHasRecordState(world: ServerLevel, pos: BlockPos, hasRecord: Boolean) {
        val state = world.getBlockState(pos)
        if (state.`is`(Blocks.JUKEBOX) && state.getValue(JukeboxBlock.HAS_RECORD) != hasRecord) {
            world.setBlock(pos, state.setValue(JukeboxBlock.HAS_RECORD, hasRecord), 3)
        }
    }

    private fun buildNowPlayingText(name: String, author: String): Component {
        return Component.literal("♫ Now Playing: ").withStyle(ChatFormatting.GOLD)
            .append(Component.literal(name).withStyle(ChatFormatting.AQUA))
            .append(Component.literal(" by ").withStyle(ChatFormatting.GRAY))
            .append(Component.literal(author).withStyle(ChatFormatting.YELLOW))
    }

    private fun startNearbyDancing(world: ServerLevel, pos: BlockPos, discName: String, discAuthor: String) {
        val state = world.getBlockState(pos)
        world.gameEvent(GameEvent.JUKEBOX_PLAY, Vec3.atCenterOf(pos), GameEvent.Context.of(state))

        val allayBox = AABB(pos).inflate(10.0)
        world.getEntitiesOfClass(Allay::class.java, allayBox).forEach { allay ->
            allay.setJukeboxPlaying(pos, true)
        }

        notifyNewNearbyParrots(world, pos, discName, discAuthor)
    }

    private fun pulseNearbyDancing(world: ServerLevel, pos: BlockPos, discName: String, discAuthor: String) {
        val state = world.getBlockState(pos)
        world.gameEvent(GameEvent.JUKEBOX_PLAY, Vec3.atCenterOf(pos), GameEvent.Context.of(state))

        val allayBox = AABB(pos).inflate(10.0)
        world.getEntitiesOfClass(Allay::class.java, allayBox).forEach { allay ->
            if (!allay.isDancing) {
                allay.setJukeboxPlaying(pos, true)
            }
        }

        notifyNewNearbyParrots(world, pos, discName, discAuthor)
    }

    /**
     * Triggers client-side parrot dance via level event 1010 using the silent datapack JukeboxSong
     * so zero vanilla disc audio starts. Falls back to multi-tick StopSound retries only if absent.
     */
    private fun notifyNewNearbyParrots(world: ServerLevel, pos: BlockPos, discName: String, discAuthor: String) {
        val parrotBox = AABB(pos).inflate(3.5)
        val parrotsToStart = world.getEntitiesOfClass(Parrot::class.java, parrotBox).filter { !it.isPartyParrot }
        if (parrotsToStart.isEmpty()) return

        parrotsToStart.forEach { it.setRecordPlayingNearby(pos, true) }

        val songRegistry = world.registryAccess().lookupOrThrow(Registries.JUKEBOX_SONG)
        val nowPlayingMsg = buildNowPlayingText(discName, discAuthor)
        val center = Vec3.atCenterOf(pos)

        val silentSong = songRegistry.getValue(SILENT_SONG_ID)
        val silentRawId = if (silentSong != null) songRegistry.getId(silentSong) else -1
        if (silentRawId >= 0) {
            world.levelEvent(null, 1010, pos, silentRawId)
            world.players().forEach { p ->
                if (p.distanceToSqr(center) <= 4096.0) {
                    p.sendSystemMessage(nowPlayingMsg, true)
                }
            }
            return
        }

        val firstSong = songRegistry.get(0)
        if (firstSong.isPresent) {
            val vanillaSoundId = firstSong.get().value().soundEvent().value().location()
            world.levelEvent(null, 1010, pos, 0)

            val stopPacket = ClientboundStopSoundPacket(vanillaSoundId, SoundSource.RECORDS)
            world.players().forEach { p ->
                if (p.distanceToSqr(center) <= 4096.0) {
                    p.connection.send(stopPacket)
                    p.sendSystemMessage(nowPlayingMsg, true)
                }
            }
            pendingVanillaStops.add(PendingVanillaStop(world.dimension(), center, vanillaSoundId, nowPlayingMsg))
        }
    }

    private fun processPendingVanillaStops(server: net.minecraft.server.MinecraftServer) {
        if (pendingVanillaStops.isEmpty()) return
        val completed = mutableListOf<PendingVanillaStop>()
        for (entry in pendingVanillaStops) {
            entry.ticksElapsed++
            if (entry.ticksElapsed in STOP_RETRY_TICKS) {
                val world = server.getLevel(entry.worldKey)
                if (world != null) {
                    val stopPacket = ClientboundStopSoundPacket(entry.soundId, SoundSource.RECORDS)
                    world.players().forEach { p ->
                        if (p.distanceToSqr(entry.center) <= 4096.0) {
                            p.connection.send(stopPacket)
                            if (entry.ticksElapsed == 1) {
                                p.sendSystemMessage(entry.nowPlayingMsg, true)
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

    private fun stopNearbyDancing(world: ServerLevel, pos: BlockPos) {
        val state = world.getBlockState(pos)
        world.gameEvent(GameEvent.JUKEBOX_STOP_PLAY, Vec3.atCenterOf(pos), GameEvent.Context.of(state))

        val allayBox = AABB(pos).inflate(12.0)
        world.getEntitiesOfClass(Allay::class.java, allayBox).forEach { allay ->
            if (allay.isDancing) {
                allay.setJukeboxPlaying(pos, false)
            }
        }

        val parrotBox = AABB(pos).inflate(4.5)
        val nearbyParrots = world.getEntitiesOfClass(Parrot::class.java, parrotBox)
        if (nearbyParrots.isNotEmpty()) {
            nearbyParrots.forEach { it.setRecordPlayingNearby(pos, false) }
            world.levelEvent(null, 1011, pos, 0)
        }
    }

    private fun stopPlaying(world: ServerLevel, pos: BlockPos, discId: String) {
        val soundId = Identifier.fromNamespaceAndPath("peyajcustomdisc", "disc.${CustomDisc.cleanId(discId)}")
        val packet = ClientboundStopSoundPacket(soundId, SoundSource.RECORDS)
        world.server.playerList.players.forEach { p ->
            p.connection.send(packet)
        }
    }
}
