package com.yinyue.player.domain.play

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 脚本直链可信度判定（第 2 类「B 站兜底被大量触发」的前置过滤，2026-12-05 三 AVD 实锤）。
 *
 * 实锤形态（5554）：1010 手机版把安装包下载地址当 musicUrl 返回：
 * `http://.../xxx_qirui.apk&type$convert_url_with_sign&user$0&loginUid$...`
 * 旧实现只判断「路径是否以 .apk 结尾」，扩展名后面还挂着 `&type$...` 参数，
 * 于是被判为可播 → 起播等待 3s 超时（buffered=0）→ 白吃一轮竞速预算并滑向兜底。
 */
class MusicUrlPlausibilityTest {

    @Test
    fun `安装包链即使扩展名后挂参数也必须拒绝`() {
        assertFalse(
            MusicUrlResolver.isPlausibleUrl(
                "http://cdn.example.com/pkg/x_qirui.apk&type\$convert_url_with_sign&user\$0",
            ),
        )
    }

    @Test
    fun `普通下载页与图片链必须拒绝`() {
        assertFalse(MusicUrlResolver.isPlausibleUrl("https://example.com/a.zip"))
        assertFalse(MusicUrlResolver.isPlausibleUrl("https://example.com/a.html?x=1"))
        assertFalse(MusicUrlResolver.isPlausibleUrl("https://example.com/cover.jpg#frag"))
        assertFalse(MusicUrlResolver.isPlausibleUrl("https://example.com/a.json"))
    }

    @Test
    fun `路径无音频扩展名而查询参数里是安装包时必须拒绝`() {
        // 2026-12-05 严格冒烟 5556 实锤：1010 手机版把下载地址放在查询参数里返回，
        // `?` 之前的 path 没有 `.apk`，旧实现只看 path 会漏过。
        assertFalse(
            MusicUrlResolver.isPlausibleUrl(
                "http://cdn.example.com/stream/abc123?source\$T1A_qirui.apk" +
                    "&type\$convert_url_with_sign&user\$0&loginUid\$123",
            ),
        )
        assertFalse(
            MusicUrlResolver.isPlausibleUrl(
                "http://cdn.example.com/stream/abc123?url=https%3A%2F%2Fx.com%2Fa.apk&x=1",
            ),
        )
    }

    @Test
    fun `无 scheme 的 base64 串必须拒绝`() {
        // 5556 日志实锤：脚本偶发返回纯 base64 串（无 http/https），旧实现直接放行，
        // 播放器按本地路径打开 → 起播等待白吃一轮预算。
        assertFalse(
            MusicUrlResolver.isPlausibleUrl(
                "U2F6h1BDO0j7DolOiEsbSRvedAD2YE8zNiY2ZOZVd3TQMMBH8Ef9srPnaavtNkUWyENT1515",
            ),
        )
    }

    @Test
    fun `脚本占位返回值必须拒绝`() {
        assertFalse(MusicUrlResolver.isPlausibleUrl("undefined"))
        assertFalse(MusicUrlResolver.isPlausibleUrl("http://x.com/a.mp3?u=undefined"))
        assertFalse(MusicUrlResolver.isPlausibleUrl("http://x.com/a.mp3?u=null"))
    }

    @Test
    fun `真实音频直链必须放行`() {
        assertTrue(
            MusicUrlResolver.isPlausibleUrl(
                "http://car-er.kuwo.cn/535675b92c89ebd3180dfa8a99bbed2b/6b13eaab/resource/30106/" +
                    "trackmedia/M500002yS1ND3iMVSt.mp3?bitrate$128k",
            ),
        )
        assertTrue(
            MusicUrlResolver.isPlausibleUrl(
                "https://freetyst.nf.migu.cn/public/product9th/product47/2025/09/0915/2009/MP3_128_16_Stero/6005470192315.mp3",
            ),
        )
        // 无扩展名的 CDN 流（B 站音轨常见 m4s / 无后缀签名链）必须继续放行
        assertTrue(
            MusicUrlResolver.isPlausibleUrl(
                "https://upos-sz-mirrorcos.bilivideo.com/upgcxcode/12/34/5678/5678-1-30280.m4s?e=abc",
            ),
        )
        assertTrue(MusicUrlResolver.isPlausibleUrl("https://cdn.example.com/stream/abc123"))
    }

    @Test
    fun `文件名里带 apk 字样但扩展名是音频时必须放行`() {
        assertTrue(MusicUrlResolver.isPlausibleUrl("https://cdn.example.com/apk_theme/song.mp3"))
    }

    @Test
    fun `正常音频直链参数里带 apk 子串时必须放行`() {
        // 5554 实锤：kw 正常 mp3 直链的 source 参数里含 `_qirui.apk&type$...`。
        // 旧正则把未转义的 '.' 当边界，导致整条好链被拒（候选被白剔、滑向兜底）。
        assertTrue(
            MusicUrlResolver.isPlausibleUrl(
                "http://car-er.kuwo.cn/c44324d196c0ca25a67b04cefb4d4eff/6b13f3e2/resource/30106/" +
                    "trackmedia/M500000bYDlc2XxKLs.mp3?bitrate\$128&format\$mp3" +
                    "&source\$kwplayerhd_ar_4.3.0.8_tianbao_T1A_qirui.apk" +
                    "&type\$convert_url_with_sign&user\$0",
            ),
        )
        // 同形态但路径无音频扩展名：source 是 kw 客户端标识（kwplayerhd_ 前缀），不是资源，
        // 也必须放行——否则 kw 的无后缀签名链会被整片误杀。
        assertTrue(
            MusicUrlResolver.isPlausibleUrl(
                "http://car-er.kuwo.cn/resource/30106/trackmedia/M500000bYDlc2XxKLs" +
                    "?source\$kwplayerhd_ar_4.3.0.8_tianbao_T1A_qirui.apk&type\$convert_url_with_sign",
            ),
        )
    }
}
