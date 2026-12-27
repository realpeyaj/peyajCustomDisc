package com.peyaj.jukeboxweb.disc

data class CustomDisc(
    val id: String = "",
    val name: String = "",
    val author: String = "",
    val lore: List<String> = emptyList(),
    val durationSeconds: Int = 0,
    val customModelData: Int = 0,
    val style: String = "cat"
) {
    val cleanId: String
        get() = cleanId(id)

    val effectiveCustomModelData: Int
        get() = if (customModelData != 0) customModelData else (10000 + Math.abs(cleanId.hashCode()) % 50000)

    fun formattedDuration(): String {
        val mins = durationSeconds / 60
        val secs = durationSeconds % 60
        return String.format("%d:%02d", mins, secs)
    }

    companion object {
        fun cleanId(rawId: String): String = rawId.lowercase().replace(Regex("[^a-z0-9_]"), "_")
    }
}
