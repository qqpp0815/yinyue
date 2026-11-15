package com.yinyue.domain.match

/**
 * Detects DJ / clip / edit / live / cover variants from link titles.
 * Unicode escapes are intentional so Windows codepage changes cannot corrupt the markers.
 */
object ClipNoiseDetector {

    private val CHINESE_PHRASES = listOf(
        "dj\u7248", "dj \u7248", "dj\u73b0\u573a", "\u91cd\u6df7", "\u526a\u8f91", "\u7247\u6bb5",
        "\u8bd5\u542c", "\u62a2\u5148\u7248", "\u73b0\u573a", "\u6f14\u5531\u4f1a", "\u4f34\u594f",
        "\u7eaf\u97f3\u4e50", "\u4e50\u5668", "\u94a2\u7434\u7248", "\u5409\u4ed6\u7248",
        "\u6162\u6447", "\u70b8\u573a", "\u6d17\u8111", "\u4e32\u70e7", "\u94c3\u58f0",
        "\u6296\u97f3\u7248", "\u7f51\u7ea2\u7248", "\u7ffb\u81ea", "\u7ffb\u5531", "\u542c\u6b4c\u7248", "\u542c\u6b4c",
        "\u7a7a\u7075\u9f13", "\u7a7a\u7075\u7248",
    )

    private val CHINESE_PHRASES_SECOND_PASS = listOf(
        "\u526a\u8f91\u7248", "mix\u7248", "\u7eaf\u4eab", "\u73b0\u573a\u7248", "ktv",
    )

    private val BOUNDED_EN = Regex(
        "(?i)(^|[^a-z0-9])(dj|live|edit|cover|remix|remixes|bgm)([^a-z0-9]|$)",
    )

    private val PLAIN_EN = setOf("mix", "medley")

    fun isClipOrEdit(title: String?): Boolean {
        if (title.isNullOrBlank()) return false
        val normalized = title.trim().lowercase()
        if (BOUNDED_EN.containsMatchIn(normalized)) return true
        if (PLAIN_EN.any { normalized.contains(it) }) return true
        return CHINESE_PHRASES.any { normalized.contains(it) } ||
            CHINESE_PHRASES_SECOND_PASS.any { normalized.contains(it) }
    }
}
