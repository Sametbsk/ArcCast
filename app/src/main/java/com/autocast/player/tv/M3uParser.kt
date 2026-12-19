package com.autocast.player.tv

import java.security.MessageDigest

object M3uParser {

    private val GROUP_REGEX = Regex("""group-title="([^"]*)"""")
    private val TVG_NAME_REGEX = Regex("""tvg-name="([^"]*)"""")

    fun parse(content: String): List<TvChannel> {
        val result = ArrayList<TvChannel>()
        val seenUrls = HashSet<String>()

        var pendingName: String? = null
        var pendingCategory: String? = null

        content.lineSequence().forEach { rawLine ->
            val line = rawLine.trim().removePrefix("\uFEFF")
            if (line.isEmpty()) return@forEach

            when {
                line.startsWith("#EXTINF", ignoreCase = true) -> {
                    val groupMatch = GROUP_REGEX.find(line)?.groupValues?.getOrNull(1)?.trim()
                    val tvgName = TVG_NAME_REGEX.find(line)?.groupValues?.getOrNull(1)?.trim()
                    val commaIdx = line.lastIndexOf(',')
                    val displayName = if (commaIdx >= 0 && commaIdx + 1 < line.length) {
                        line.substring(commaIdx + 1).trim()
                    } else {
                        ""
                    }
                    pendingName = displayName.ifBlank { tvgName.orEmpty() }
                    pendingCategory = groupMatch?.ifBlank { null } ?: "Genel"
                }
                line.startsWith("#") -> {
                    // Ignore other M3U directives/comments.
                }
                line.startsWith("http://", ignoreCase = true) ||
                    line.startsWith("https://", ignoreCase = true) -> {
                    if (seenUrls.add(line)) {
                        val fallbackName = line.substringAfterLast('/')
                            .substringBefore('?')
                            .ifBlank { "Canlı Kanal" }
                        val finalName = pendingName?.takeIf { it.isNotBlank() } ?: fallbackName
                        val finalCategory = pendingCategory?.takeIf { it.isNotBlank() } ?: "Genel"
                        result.add(
                            TvChannel(
                                id = buildId(line),
                                name = finalName,
                                streamUrl = line,
                                category = finalCategory
                            )
                        )
                    }
                    pendingName = null
                    pendingCategory = null
                }
            }
        }
        return result
    }

    fun buildId(streamUrl: String): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(streamUrl.toByteArray(Charsets.UTF_8))
        return digest.take(8).joinToString("") { "%02x".format(it) }
    }
}
