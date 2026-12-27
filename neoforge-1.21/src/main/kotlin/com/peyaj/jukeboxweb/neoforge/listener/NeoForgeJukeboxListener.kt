package com.peyaj.jukeboxweb.neoforge.listener

import com.peyaj.jukeboxweb.disc.CustomDisc
import com.peyaj.jukeboxweb.neoforge.PeyajCustomDiscNeoForge
import net.minecraft.ChatFormatting
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.core.particles.ParticleTypes
import net.minecraft.core.registries.Registries
import net.minecraft.network.chat.Component
import net.minecraft.network.protocol.game.ClientboundStopSoundPacket
import net.minecraft.resources.ResourceKey
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.sounds.SoundEvent
import net.minecraft.sounds.SoundEvents
import net.minecraft.sounds.SoundSource
import net.minecraft.world.InteractionHand
import net.minecraft.world.InteractionResult
import net.minecraft.world.entity.animal.Parrot
import net.minecraft.world.entity.animal.allay.Allay
import net.minecraft.world.entity.item.ItemEntity
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.HopperBlock
import net.minecraft.world.level.block.JukeboxBlock
import net.minecraft.world.level.block.entity.HopperBlockEntity
import net.minecraft.world.level.block.entity.JukeboxBlockEntity
import net.minecraft.world.level.chunk.LevelChunk
import net.minecraft.world.level.gameevent.GameEvent
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.Vec3
import net.neoforged.bus.api.EventPriority
import net.neoforged.neoforge.common.NeoForge
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent
import net.neoforged.neoforge.event.level.BlockEvent
import net.neoforged.neoforge.event.level.ChunkEvent
import net.neoforged.neoforge.event.tick.ServerTickEvent
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

object NeoForgeJukeboxListener {

    private const val DANCE_EVENT_INTERVAL_TICKS = 60
    private const val HOPPER_POLL_INTERVAL_TICKS = 8
    private val SILENT_SONG_ID = ResourceLocation.fromNamespaceAndPath("peyajcustomdisc", "silent")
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
        val soundId: ResourceLocation,
        val nowPlayingMsg: Component,
        var ticksElapsed: Int = 0
    )

    private val activeJukeboxes = ConcurrentHashMap<JukeboxKey, PlayingSession>()
    private val loopingJukeboxes = ConcurrentHashMap.newKeySet<JukeboxKey>()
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
        loopingJukeboxes.clear()
        pendingVanillaStops.clear()
        trackedJukeboxes.clear()
        hopperCooldownUntilTick.clear()
    }

    fun register() {
        // Track jukeboxes across chunk load/unload so hopper auto-feed works across restarts
        NeoForge.EVENT_BUS.addListener(ChunkEvent.Load::class.java) { event ->
            val serverWorld = event.level as? ServerLevel ?: return@addListener
            val chunk = event.chunk as? LevelChunk ?: return@addListener
            val worldKey = serverWorld.dimension()
            chunk.blockEntities.values.forEach { be ->
                if (be is JukeboxBlockEntity) {
                    trackedJukeboxes.add(JukeboxKey(worldKey, be.blockPos.immutable()))
                }
            }
        }

        NeoForge.EVENT_BUS.addListener(ChunkEvent.Unload::class.java) { event ->
            val serverWorld = event.level as? ServerLevel ?: return@addListener
            val worldKey = serverWorld.dimension()
            val cx = event.chunk.pos.x
            val cz = event.chunk.pos.z
            trackedJukeboxes.removeIf { key ->
                key.worldKey == worldKey && (key.pos.x shr 4) == cx && (key.pos.z shr 4) == cz
            }
        }

        NeoForge.EVENT_BUS.addListener(EventPriority.LOWEST, false, BlockEvent.EntityPlaceEvent::class.java) { event ->
            val serverWorld = event.level as? ServerLevel ?: return@addListener
            val placed = event.placedBlock
            if (placed.`is`(Blocks.JUKEBOX)) {
                trackedJukeboxes.add(JukeboxKey(serverWorld.dimension(), event.pos.immutable()))
            } else if (placed.`is`(Blocks.HOPPER)) {
                val facing = placed.getValue(HopperBlock.FACING)
                val targetPos = event.pos.relative(facing)
                if (serverWorld.getBlockState(targetPos).`is`(Blocks.JUKEBOX)) {
                    trackedJukeboxes.add(JukeboxKey(serverWorld.dimension(), targetPos.immutable()))
                }
            }
        }

        NeoForge.EVENT_BUS.addListener(EventPriority.LOWEST, false, PlayerInteractEvent.RightClickBlock::class.java) { event ->
            val world = event.level
            val hand = event.hand
            if (world.isClientSide || hand != InteractionHand.MAIN_HAND) return@addListener

            val pos = event.pos
            val state = world.getBlockState(pos)
            if (!state.`is`(Blocks.JUKEBOX)) return@addListener

            val serverWorld = world as? ServerLevel ?: return@addListener
            val key = JukeboxKey(serverWorld.dimension(), pos.immutable())
            trackedJukeboxes.add(key)
            val discMgr = PeyajCustomDiscNeoForge.discManager
            val player = event.entity
            val heldItem = player.getItemInHand(hand)

            // 0. Shift-Right-Click toggles loop mode when playing, empty-handed, or holding a custom disc
            // (still allows sneaking with hoppers/blocks to place them against an empty jukebox)
            if (player.isShiftKeyDown && (activeJukeboxes.containsKey(key) || heldItem.isEmpty || discMgr.isCustomDisc(heldItem))) {
                val serverPlayer = player as? ServerPlayer
                if (loopingJukeboxes.remove(key)) {
                    serverPlayer?.sendSystemMessage(Component.literal("Looping: DISABLED").withStyle(ChatFormatting.RED), true)
                    serverWorld.playSound(null, pos.x + 0.5, pos.y + 0.5, pos.z + 0.5, SoundEvents.NOTE_BLOCK_BASS.value(), SoundSource.BLOCKS, 1.0f, 0.5f)
                } else {
                    loopingJukeboxes.add(key)
                    serverPlayer?.sendSystemMessage(Component.literal("Looping: ENABLED").withStyle(ChatFormatting.LIGHT_PURPLE), true)
                    serverWorld.playSound(null, pos.x + 0.5, pos.y + 0.5, pos.z + 0.5, SoundEvents.NOTE_BLOCK_CHIME.value(), SoundSource.BLOCKS, 1.0f, 1.5f)
                }
                event.isCanceled = true
                event.cancellationResult = InteractionResult.SUCCESS
                return@addListener
            }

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
                event.isCanceled = true
                event.cancellationResult = InteractionResult.SUCCESS
                return@addListener
            }

            // 2. If player is holding a custom disc -> Play
            if (discMgr.isCustomDisc(heldItem)) {
                val jb = serverWorld.getBlockEntity(pos) as? JukeboxBlockEntity
                if (jb != null && !jb.theItem.isEmpty) {
                    return@addListener
                }

                val discId = discMgr.getDiscIdFromItem(heldItem) ?: return@addListener
                val disc = discMgr.getDisc(discId) ?: return@addListener

                if (!player.abilities.instabuild) {
                    heldItem.shrink(1)
                }

                startCustomDiscPlayback(serverWorld, key, disc, player as? ServerPlayer)

                event.isCanceled = true
                event.cancellationResult = InteractionResult.SUCCESS
            }
        }

        // On block break (LOWEST so claim mods cancel first), atomically remove session and drop 1 disc
        NeoForge.EVENT_BUS.addListener(EventPriority.LOWEST, false, BlockEvent.BreakEvent::class.java) { event ->
            val serverWorld = event.level as? ServerLevel ?: return@addListener
            val pos = event.pos
            val key = JukeboxKey(serverWorld.dimension(), pos.immutable())
            trackedJukeboxes.remove(key)
            loopingJukeboxes.remove(key)
            hopperCooldownUntilTick.remove(key)
            val session = activeJukeboxes.remove(key) ?: return@addListener

            stopPlaying(serverWorld, pos, session.discId)
            stopNearbyDancing(serverWorld, pos)
            val discItem = PeyajCustomDiscNeoForge.discManager.createDiscItem(session.discId)
            if (discItem != null) {
                val drop = ItemEntity(serverWorld, pos.x + 0.5, pos.y + 0.5, pos.z + 0.5, discItem)
                serverWorld.addFreshEntity(drop)
            }
        }

        // Periodic tick update: particle emissions, mob dancing pulse, looping/expiration, and hopper auto-feed
        NeoForge.EVENT_BUS.addListener(ServerTickEvent.Post::class.java) { event ->
            val server = event.server
            serverTickCounter++
            processPendingVanillaStops(server)
            val expired = mutableListOf<JukeboxKey>()
            val broken = mutableListOf<JukeboxKey>()

            activeJukeboxes.forEach { (key, session) ->
                val world = server.getLevel(key.worldKey)
                if (world == null) {
                    broken.add(key)
                    return@forEach
                }

                session.ticksRemaining--
                session.danceTickCounter++

                val isLoaded = world.isLoaded(key.pos)
                if (isLoaded && !world.getBlockState(key.pos).`is`(Blocks.JUKEBOX)) {
                    broken.add(key)
                    return@forEach
                }

                if (session.ticksRemaining <= 0) {
                    expired.add(key)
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

            broken.forEach { key ->
                loopingJukeboxes.remove(key)
                trackedJukeboxes.remove(key)
                hopperCooldownUntilTick.remove(key)
                val session = activeJukeboxes.remove(key) ?: return@forEach
                val world = server.getLevel(key.worldKey) ?: return@forEach
                stopPlaying(world, key.pos, session.discId)
                if (world.isLoaded(key.pos)) {
                    stopNearbyDancing(world, key.pos)
                    val discItem = PeyajCustomDiscNeoForge.discManager.createDiscItem(session.discId)
                    if (discItem != null) {
                        val drop = ItemEntity(world, key.pos.x + 0.5, key.pos.y + 0.5, key.pos.z + 0.5, discItem)
                        world.addFreshEntity(drop)
                    }
                }
            }

            expired.forEach { key ->
                val session = activeJukeboxes.remove(key) ?: return@forEach
                val world = server.getLevel(key.worldKey) ?: return@forEach
                stopPlaying(world, key.pos, session.discId)
                if (world.isLoaded(key.pos) && world.getBlockState(key.pos).`is`(Blocks.JUKEBOX)) {
                    if (loopingJukeboxes.contains(key)) {
                        val disc = PeyajCustomDiscNeoForge.discManager.getDisc(session.discId)
                        if (disc != null) {
                            startCustomDiscPlayback(world, key, disc, initiator = null)
                            return@forEach
                        }
                        loopingJukeboxes.remove(key)
                    }

                    stopNearbyDancing(world, key.pos)
                    setHasRecordState(world, key.pos, false)
                    hopperCooldownUntilTick[key] = serverTickCounter + HOPPER_POLL_INTERVAL_TICKS
                    val discItem = PeyajCustomDiscNeoForge.discManager.createDiscItem(session.discId)
                    if (discItem != null && !tryInsertIntoBottomHopper(world, key.pos, discItem)) {
                        val drop = ItemEntity(world, key.pos.x + 0.5, key.pos.y + 1.0, key.pos.z + 0.5, discItem)
                        world.addFreshEntity(drop)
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

        val soundId = ResourceLocation.fromNamespaceAndPath("peyajcustomdisc", "disc.${disc.cleanId}")
        val range = PeyajCustomDiscNeoForge.config.jukeboxRange.toFloat().coerceAtLeast(16.0f)
        val soundEvent = SoundEvent.createFixedRangeEvent(soundId, range)
        serverWorld.playSound(null, pos.x + 0.5, pos.y + 0.5, pos.z + 0.5, soundEvent, SoundSource.RECORDS, 1.0f, 1.0f)

        if (initiator != null) {
            initiator.sendSystemMessage(msg, true)
        } else {
            val center = Vec3.atCenterOf(pos)
            val rangeSq = (range.toDouble() * range.toDouble())
            serverWorld.players().forEach { p ->
                if (p.distanceToSqr(center) <= rangeSq) {
                    p.sendSystemMessage(msg, true)
                }
            }
        }

        serverWorld.sendParticles(ParticleTypes.NOTE, pos.x + 0.5, pos.y + 1.2, pos.z + 0.5, 3, 0.2, 0.2, 0.2, 0.0)
    }

    private fun pollHopperJukeboxes(server: MinecraftServer) {
        if (trackedJukeboxes.isEmpty()) return
        val discMgr = PeyajCustomDiscNeoForge.discManager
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
        return Component.literal("Now Playing: ").withStyle(ChatFormatting.GOLD)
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

        val songRegistry = world.registryAccess().registryOrThrow(Registries.JUKEBOX_SONG)
        val nowPlayingMsg = buildNowPlayingText(discName, discAuthor)
        val center = Vec3.atCenterOf(pos)

        val silentSong = songRegistry.get(SILENT_SONG_ID)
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

        val firstSong = songRegistry.getHolder(0)
        if (firstSong.isPresent) {
            val vanillaSoundId = firstSong.get().value().soundEvent().value().location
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

    private fun processPendingVanillaStops(server: MinecraftServer) {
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
        val soundId = ResourceLocation.fromNamespaceAndPath("peyajcustomdisc", "disc.${CustomDisc.cleanId(discId)}")
        val packet = ClientboundStopSoundPacket(soundId, SoundSource.RECORDS)
        val center = Vec3.atCenterOf(pos)
        val stopRange = PeyajCustomDiscNeoForge.config.jukeboxRange.coerceAtLeast(64.0) + 32.0
        val stopRangeSq = stopRange * stopRange
        world.players().forEach { p ->
            if (p.distanceToSqr(center) <= stopRangeSq) {
                p.connection.send(packet)
            }
        }
    }
}
