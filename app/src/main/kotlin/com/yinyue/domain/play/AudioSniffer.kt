package com.yinyue.domain.play

/**
 * 音频流魔数嗅探（纯函数，2026-11-15）：
 * 真机日志实证 kw@flac24bit 脚本对部分曲目返回 HTTP 200 的**错误页/占位内容**——
 * 旧探测只检查"响应非空"（stream.read() >= 0），坏流在竞速层被判可播 → 起播时
 * ExoPlayer ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED（None of the available extractors
 * could read the stream）→ 整链失败连锁跳歌。
 *
 * 竞速探测层与预缓存共用此判定：响应前若干字节必须命中已知音频容器魔数，
 * HTML/JSON 错误页、空白响应一律判"不可播/不入缓存"。
 */
object AudioSniffer {

    /** 常见音频容器魔数（按字节前缀匹配；M4A/MP4 的 ftyp 在偏移 4） */
    private val PREFIX_MAGICS: List<Pair<String, Int>> = listOf(
        "ID3" to 0, // MP3 带 ID3v2 头
        "fLaC" to 0, // FLAC
        "OggS" to 0, // OGG/Opus
        "RIFF" to 0, // WAV
        "ftyp" to 4, // M4A/MP4（isom/mp42…）
        "FLV" to 0, // FLV（B站转码流兜底）
        "MAC " to 0, // Monkey's Audio
        "fyp" to 4, // 兼容某些变体 ftyp 框
    )

    /** WMA：0x30 0x26 0xB2 0x75 (ASF 头) */
    private val ASF_MAGIC = byteArrayOf(0x30, 0x26, 0xB2.toByte(), 0x75)

    /**
     * 判定响应头部是否为可解析的音频容器。
     * @param head 响应前若干字节（建议 ≥16 字节；Range: bytes=0-1023 已够）
     */
    fun isAudioHead(head: ByteArray): Boolean {
        if (head.size < 8) return false
        // MP3 裸流/AAC ADTS：帧同步字 0xFFFx（0xFF + 0xE0/0xF0 掩码）
        if (head[0] == 0xFF.toByte() && (head[1].toInt() and 0xE0) == 0xE0) return true
        if (head.size >= 4 && head[0] == ASF_MAGIC[0] && head[1] == ASF_MAGIC[1] &&
            head[2] == ASF_MAGIC[2] && head[3] == ASF_MAGIC[3]
        ) return true
        val text = String(head, Charsets.ISO_8859_1)
        return PREFIX_MAGICS.any { (magic, offset) ->
            text.length >= offset + magic.length && text.startsWith(magic, offset)
        }
    }

    /** 明确的非音频响应（HTML/JSON 错误页、重定向页）——用于日志区分"坏流"与"探测超时" */
    fun looksLikeErrorPage(head: ByteArray): Boolean {
        val text = String(head, Charsets.ISO_8859_1).trimStart()
        return text.startsWith("<") || text.startsWith("{") || text.startsWith("!")
    }
}
