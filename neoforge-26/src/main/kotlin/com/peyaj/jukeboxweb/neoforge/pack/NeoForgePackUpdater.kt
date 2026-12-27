package com.peyaj.jukeboxweb.neoforge.pack

import com.peyaj.jukeboxweb.neoforge.PeyajCustomDiscNeoForge
import com.peyaj.jukeboxweb.neoforge.geyser.NeoForgeGeyserHandler
import net.minecraft.ChatFormatting
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.MutableComponent
import net.minecraft.network.chat.Style
import net.minecraft.network.protocol.common.ClientboundResourcePackPushPacket
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import net.neoforged.fml.loading.FMLPaths
import net.neoforged.neoforge.common.NeoForge
import net.neoforged.neoforge.event.entity.player.PlayerEvent
import java.io.File
import java.util.Optional
import java.util.UUID

object NeoForgePackUpdater {

    private val JAVA_PACK_UUID: UUID = UUID.nameUUIDFromBytes("peyajcustomdisc:java-pack".toByteArray())
    private val TAG_REGEX = Regex("<(/?[a-z_]+)>", RegexOption.IGNORE_CASE)

    fun register() {
        NeoForge.EVENT_BUS.addListener(PlayerEvent.PlayerLoggedInEvent::class.java) { event ->
            val player = event.entity as? ServerPlayer ?: return@addListener
            val server = PeyajCustomDiscNeoForge.server ?: return@addListener
            val config = PeyajCustomDiscNeoForge.config
            if (!config.sendOnJoin) return@addListener
            if (isBedrockPlayer(player)) return@addListener

            val urlBase = config.publicUrl.trimEnd('/')
            val zipUrl = "$urlBase/download/pack"

            PeyajCustomDiscNeoForge.platform.runAsync {
                var hash = PeyajCustomDiscNeoForge.packGenerator.getPackHash()
                if (hash.isEmpty()) {
                    try {
                        PeyajCustomDiscNeoForge.packGenerator.buildResourcePack(PeyajCustomDiscNeoForge.discManager.getAllDiscs())
                        hash = PeyajCustomDiscNeoForge.packGenerator.getPackHash()
                    } catch (e: Exception) {
                        PeyajCustomDiscNeoForge.logger.warn("Failed to generate pack hash for join delivery: ${e.message}")
                    }
                }

                if (hash.isNotEmpty()) {
                    val finalHash = hash
                    server.execute {
                        if (player.hasDisconnected()) return@execute
                        try {
                            val promptText = parsePrompt(config.prompt)
                            val packet = ClientboundResourcePackPushPacket(
                                JAVA_PACK_UUID,
                                zipUrl,
                                finalHash,
                                config.required,
                                Optional.of(promptText)
                            )
                            player.connection.send(packet)
                        } catch (e: Exception) {
                            PeyajCustomDiscNeoForge.logger.warn("Failed to send resource pack to ${player.name.string}: ${e.message}")
                        }
                    }
                }
            }
        }
    }

    fun updateAllPlayers(server: MinecraftServer) {
        updateGeyserPack(forceReload = true)

        val config = PeyajCustomDiscNeoForge.config
        if (!config.autoUpdatePack) return

        val urlBase = config.publicUrl.trimEnd('/')
        val zipUrl = "$urlBase/download/pack"
        val hash = PeyajCustomDiscNeoForge.packGenerator.getPackHash()

        if (hash.isNotEmpty()) {
            val promptText = parsePrompt(config.prompt)
            val packet = ClientboundResourcePackPushPacket(
                JAVA_PACK_UUID,
                zipUrl,
                hash,
                config.required,
                Optional.of(promptText)
            )
            for (player in server.playerList.players) {
                if (!isBedrockPlayer(player)) {
                    try {
                        player.connection.send(packet)
                    } catch (e: Exception) {
                        PeyajCustomDiscNeoForge.logger.warn("Failed to send resource pack to ${player.name.string}: ${e.message}")
                    }
                }
            }
        }
    }

    fun updateGeyserPack(forceReload: Boolean = false) {
        val bedrockPackFile = PeyajCustomDiscNeoForge.packGenerator.getBedrockPackFile()
        if (!bedrockPackFile.exists()) return

        val configDir = FMLPaths.CONFIGDIR.get().toFile()
        val geyserDirs = listOf(
            File(configDir, "Geyser-NeoForge"),
            File(configDir, "Geyser")
        )

        geyserDirs.forEach { geyserDir ->
            if (geyserDir.exists()) {
                try {
                    val packsDir = File(geyserDir, "packs")
                    packsDir.mkdirs()
                    bedrockPackFile.copyTo(File(packsDir, "peyajCD-Bedrock.mcpack"), overwrite = true)
                    if (forceReload && PeyajCustomDiscNeoForge.config.autoReloadGeyser) {
                        val server = PeyajCustomDiscNeoForge.server
                        server?.execute {
                            val source = server.createCommandSourceStack()
                            if (source != null) {
                                server.commands.performPrefixedCommand(source, "geyser reload")
                            }
                        }
                    }
                } catch (e: Exception) {
                    PeyajCustomDiscNeoForge.logger.warn("Failed updating Geyser Bedrock pack: ${e.message}")
                }
            }
        }
    }

    internal fun parsePrompt(raw: String): Component {
        if (!raw.contains('<')) return Component.literal(raw)

        val root: MutableComponent = Component.empty()
        var style = Style.EMPTY
        var cursor = 0

        for (match in TAG_REGEX.findAll(raw)) {
            if (match.range.first > cursor) {
                root.append(Component.literal(raw.substring(cursor, match.range.first)).withStyle(style))
            }
            val tag = match.groupValues[1].lowercase()
            style = applyTag(style, tag)
            cursor = match.range.last + 1
        }
        if (cursor < raw.length) {
            root.append(Component.literal(raw.substring(cursor)).withStyle(style))
        }
        return root
    }

    private fun applyTag(style: Style, tag: String): Style {
        if (tag == "reset") return Style.EMPTY
        if (tag.startsWith("/")) {
            return when (tag.substring(1)) {
                "bold", "b" -> style.withBold(false)
                "italic", "i", "em" -> style.withItalic(false)
                "underlined", "u" -> style.withUnderlined(false)
                "strikethrough", "st" -> style.withStrikethrough(false)
                else -> style.withColor(null as ChatFormatting?)
            }
        }
        return when (tag) {
            "bold", "b" -> style.withBold(true)
            "italic", "i", "em" -> style.withItalic(true)
            "underlined", "u" -> style.withUnderlined(true)
            "strikethrough", "st" -> style.withStrikethrough(true)
            else -> {
                val fmt = ChatFormatting.entries.find { it.name.equals(tag, ignoreCase = true) }
                if (fmt != null && fmt.ordinal <= ChatFormatting.WHITE.ordinal) style.withColor(fmt) else style
            }
        }
    }

    private fun isBedrockPlayer(player: ServerPlayer): Boolean {
        return NeoForgeGeyserHandler.isBedrockPlayer(player.uuid)
    }
}
