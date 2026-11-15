package com.yinyue.domain.play

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * 音频魔数嗅探单测（2026-11-15 真机日志回归）：
 * kw 坏流返回 HTTP 200 错误页被旧探测当"可播"，起播 PARSING_CONTAINER_UNSUPPORTED
 * 连锁跳歌——探测层必须能识别非音频响应。
 */
class AudioSnifferTest {

    private fun bytes(vararg v: Int) = v.map { it.toByte() }.toByteArray()

    @Test
    fun `mp3 with ID3 header`() {
        val head = "ID3".toByteArray(Charsets.ISO_8859_1) + ByteArray(16) { Random.nextBytes(1)[0] }
        assertTrue(AudioSniffer.isAudioHead(head))
    }

    @Test
    fun `mp3 raw frame sync`() {
        // 0xFF 0xFB = MPEG-1 Layer3 帧同步
        assertTrue(AudioSniffer.isAudioHead(bytes(0xFF, 0xFB, 0x90, 0x00, 0x00, 0x00, 0x00, 0x00)))
        // ADTS AAC 0xFF 0xF1
        assertTrue(AudioSniffer.isAudioHead(bytes(0xFF, 0xF1, 0x50, 0x80, 0x00, 0x00, 0x00, 0x00)))
    }

    @Test
    fun `flac ogg wav m4a magic`() {
        assertTrue(AudioSniffer.isAudioHead("fLaC".toByteArray() + ByteArray(16)))
        assertTrue(AudioSniffer.isAudioHead("OggS".toByteArray() + ByteArray(16)))
        assertTrue(AudioSniffer.isAudioHead("RIFF".toByteArray() + ByteArray(4) + "WAVE".toByteArray()))
        // M4A: ftyp 在偏移 4
        assertTrue(AudioSniffer.isAudioHead(ByteArray(4) + "ftypisom".toByteArray()))
    }

    @Test
    fun `wma asf header`() {
        assertTrue(AudioSniffer.isAudioHead(bytes(0x30, 0x26, 0xB2, 0x75, 0x68, 0x6D, 0x6D, 0x4D)))
    }

    @Test
    fun `html error page rejected`() {
        val html = "<!DOCTYPE html><html><head><title>403 Forbidden</title>".toByteArray()
        assertFalse(AudioSniffer.isAudioHead(html))
        assertTrue(AudioSniffer.looksLikeErrorPage(html))
    }

    @Test
    fun `json error page rejected`() {
        val json = """{"code":-1,"msg":"unauthorized"}""".toByteArray()
        assertFalse(AudioSniffer.isAudioHead(json))
        assertTrue(AudioSniffer.looksLikeErrorPage(json))
    }

    @Test
    fun `empty and tiny payloads rejected`() {
        assertFalse(AudioSniffer.isAudioHead(ByteArray(0)))
        assertFalse(AudioSniffer.isAudioHead(ByteArray(4) { 0x00 }))
    }

    @Test
    fun `binary garbage rejected`() {
        val garbage = ByteArray(64) { Random.nextInt(1, 0x20).toByte() } // 控制字符区
        assertFalse(AudioSniffer.isAudioHead(garbage))
    }
}
