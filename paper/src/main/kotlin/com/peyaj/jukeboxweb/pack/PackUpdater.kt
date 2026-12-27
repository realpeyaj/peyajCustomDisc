package com.peyaj.jukeboxweb.pack

import com.peyaj.jukeboxweb.PeyajCustomDisc
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerJoinEvent
import java.util.UUID
import java.util.concurrent.TimeUnit

object PackUpdater : Listener {

    private fun isBedrockPlayer(player: Player): Boolean =
        com.peyaj.jukeboxweb.geyser.GeyserHandler.isBedrockPlayer(player)

    private val JAVA_PACK_UUID: UUID = UUID.nameUUIDFromBytes("peyajcustomdisc:java-pack".toByteArray())

    fun updateAllPlayers(plugin: PeyajCustomDisc) {
        // 1. Geyser Update
        updateGeyserPack(plugin, forceReload = true)

        // 2. Java Auto-Update
        if (plugin.config.getBoolean("auto-update-pack", true)) {
            val urlBase = plugin.config.getString("public-url", "http://localhost:8080")?.trimEnd('/') ?: return
            val zipUrl = "$urlBase/download/pack"
            val hash = plugin.packGenerator.getPackHash()

            if (hash.isNotEmpty()) {
                val msg = Component.text("Resource Pack Updated. Loading...", NamedTextColor.GOLD)

                for (player in plugin.server.onlinePlayers) {
                    if (isBedrockPlayer(player)) continue

                    player.scheduler.run(plugin, {
                        if (!player.isOnline) return@run
                        player.sendMessage(msg)
                        sendPackToPlayer(plugin, player, zipUrl, hash)
                    }, null)
                }
            }
        }
    }

    fun updateGeyserPack(plugin: PeyajCustomDisc, forceReload: Boolean = false) {
        val configuredPath = plugin.config.getString("geyser-packs-path", "plugins/Geyser-Spigot/packs") ?: "plugins/Geyser-Spigot/packs"
        val serverRoot = plugin.dataFolder.parentFile.parentFile

        val candidates = listOf(
            configuredPath,
            "plugins/Geyser-Spigot/packs",
            "plugins/Geyser-Paper/packs",
            "plugins/Geyser/packs",
            "plugins/Geyser-Standalone/packs"
        )

        var targetFolder: java.io.File? = null
        for (path in candidates) {
            val file = if (java.io.File(path).isAbsolute) java.io.File(path) else java.io.File(serverRoot, path)
            if (file.exists()) {
                targetFolder = file
                break
            } else if (file.parentFile != null && file.parentFile.exists()) {
                file.mkdirs()
                targetFolder = file
                break
            }
        }

        val actualFolder = targetFolder ?: return
        if (!actualFolder.exists()) actualFolder.mkdirs()

        val source = plugin.packGenerator.getBedrockPackFile()
        if (source.exists()) {
            try {
                source.copyTo(java.io.File(actualFolder, "peyajCD-Bedrock.mcpack"), overwrite = true)
                plugin.logger.info("Bedrock Pack updated in Geyser folder: ${actualFolder.path}")

                if (forceReload && plugin.config.getBoolean("auto-reload-geyser", false)) {
                    plugin.server.globalRegionScheduler.execute(plugin) {
                        plugin.logger.info("Reloading Geyser...")
                        plugin.server.dispatchCommand(plugin.server.consoleSender, "geyser reload")
                    }
                }
            } catch (e: Exception) {
                plugin.logger.warning("Failed to copy pack to Geyser: ${e.message}")
            }
        }
    }

    @EventHandler
    fun onPlayerJoin(event: PlayerJoinEvent) {
        val plugin = PeyajCustomDisc.instance
        val player = event.player
        if (isBedrockPlayer(player)) return

        val sendOnJoin = plugin.config.getBoolean("resource-pack.send-on-join", plugin.config.getBoolean("auto-update-pack", true))
        if (!sendOnJoin) return

        val urlBase = plugin.config.getString("public-url", "http://localhost:8080")?.trimEnd('/') ?: return
        val zipUrl = "$urlBase/download/pack"

        plugin.server.asyncScheduler.runDelayed(plugin, {
            if (!player.isOnline) return@runDelayed

            var hash = plugin.packGenerator.getPackHash()
            if (hash.isEmpty()) {
                try {
                    plugin.packGenerator.buildResourcePack(plugin.discManager.getAllDiscs())
                    hash = plugin.packGenerator.getPackHash()
                } catch (e: Exception) {
                    plugin.logger.warning("Failed to generate pack hash for join delivery: ${e.message}")
                }
            }

            if (hash.isNotEmpty()) {
                val finalHash = hash
                player.scheduler.run(plugin, {
                    if (player.isOnline) {
                        sendPackToPlayer(plugin, player, zipUrl, finalHash)
                    }
                }, null)
            }
        }, 1L, TimeUnit.SECONDS)
    }

    private fun sendPackToPlayer(plugin: PeyajCustomDisc, player: Player, zipUrl: String, hash: String) {
        try {
            val packInfo = net.kyori.adventure.resource.ResourcePackInfo.resourcePackInfo()
                .id(JAVA_PACK_UUID)
                .uri(java.net.URI.create(zipUrl))
                .hash(hash)
                .build()
            val replace = plugin.config.getBoolean("resource-pack.replace-existing", false)
            val requestBuilder = net.kyori.adventure.resource.ResourcePackRequest.resourcePackRequest()
                .packs(packInfo)
                .replace(replace)

            val promptText = plugin.config.getString("resource-pack.prompt", "")?.trim()
            if (!promptText.isNullOrEmpty()) {
                requestBuilder.prompt(net.kyori.adventure.text.minimessage.MiniMessage.miniMessage().deserialize(promptText))
            }
            if (plugin.config.getBoolean("resource-pack.required", false)) {
                requestBuilder.required(true)
            }

            player.sendResourcePacks(requestBuilder.build())
        } catch (e: Throwable) {
            plugin.logger.fine("Adventure sendResourcePacks fallback triggered: ${e.message}")
            try {
                player.setResourcePack(zipUrl, hexStringToByteArray(hash))
            } catch (e2: Throwable) {
                try {
                    player.setResourcePack(zipUrl)
                } catch (e3: Throwable) {
                    plugin.logger.warning("Failed to send resource pack to ${player.name}: ${e3.message}")
                }
            }
        }
    }

    private fun hexStringToByteArray(s: String): ByteArray {
        val len = s.length
        val data = ByteArray(len / 2)
        var i = 0
        while (i < len) {
            data[i / 2] = ((Character.digit(s[i], 16) shl 4) + Character.digit(s[i + 1], 16)).toByte()
            i += 2
        }
        return data
    }
}
