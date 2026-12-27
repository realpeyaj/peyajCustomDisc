package com.peyaj.jukeboxweb.neoforge.config

import com.google.gson.GsonBuilder
import org.slf4j.LoggerFactory
import java.io.File

data class NeoForgeConfig(
    var webPort: Int = 8080,
    var publicUrl: String = "http://localhost:8080",
    var adminPassword: String = "changeme",
    var haProxySupport: Boolean = false,
    var autoReloadGeyser: Boolean = true,
    var autoUpdatePack: Boolean = true,
    var jukeboxRange: Double = 64.0,
    var sendOnJoin: Boolean = true,
    var prompt: String = "<gold>Download Custom Discs</gold>",
    var required: Boolean = false
) {
    companion object {
        private val logger = LoggerFactory.getLogger("peyajcustomdisc")
        private val gson = GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create()

        fun load(configFile: File): NeoForgeConfig {
            if (!configFile.exists()) {
                configFile.parentFile?.mkdirs()
                val defaultConfig = NeoForgeConfig()
                save(configFile, defaultConfig)
                return defaultConfig
            }
            return try {
                val loaded = configFile.bufferedReader(Charsets.UTF_8).use { reader ->
                    gson.fromJson(reader, NeoForgeConfig::class.java)
                } ?: NeoForgeConfig()
                save(configFile, loaded)
                loaded
            } catch (e: Exception) {
                logger.error("Failed to parse ${configFile.absolutePath}: ${e.message}. Falling back to defaults without overwriting the file.")
                NeoForgeConfig()
            }
        }

        fun save(configFile: File, config: NeoForgeConfig) {
            try {
                configFile.parentFile?.mkdirs()
                configFile.writeText(gson.toJson(config), Charsets.UTF_8)
            } catch (e: Exception) {
                logger.error("Failed to save ${configFile.absolutePath}: ${e.message}")
            }
        }
    }
}
