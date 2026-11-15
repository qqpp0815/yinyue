package com.yinyue.player.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** MV 双流请求 encode/decode 往返测试（候选 5：Bundle 字符串暗号类型化，2026-11-08） */
class MvPlaybackRequestTest {

    @Test
    fun `encode-decode 往返保留 videoUrl 与 duration`() {
        val req = MvPlaybackRequest("https://example.com/video.m4s", 185_000L)
        val decoded = MvPlaybackRequest.fromMap(req.toMap())
        assertEquals("https://example.com/video.m4s", decoded!!.videoUrl)
        assertEquals(185_000L, decoded.durationMs)
    }

    @Test
    fun `无视频 url 解码为 null（纯音频降级语义）`() {
        val req = MvPlaybackRequest(null, null)
        val decoded = MvPlaybackRequest.fromMap(req.toMap())
        assertNull(decoded) // videoUrl 空白 → fromExtras 返回 null → createMediaSource 走纯音频
    }

    @Test
    fun `duration 非正数视为缺失`() {
        val req = MvPlaybackRequest("https://example.com/v.m4s", 0L)
        val decoded = MvPlaybackRequest.fromMap(req.toMap())
        assertEquals("https://example.com/v.m4s", decoded!!.videoUrl)
        assertNull(decoded.durationMs)
    }

    @Test
    fun `null extras 解码为 null`() {
        assertNull(MvPlaybackRequest.fromMap(emptyMap()))
    }
}
