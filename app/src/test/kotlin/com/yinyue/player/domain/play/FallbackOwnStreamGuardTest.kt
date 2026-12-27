package com.yinyue.player.domain.play

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B 站兜底覆盖守卫（第 3/4 类，2026-12-05 三 AVD 冒烟实锤）。
 *
 * 实锤形态：尾部 seek 后播放器短暂 BUFFERING、isPlaying=false，但当前 URL 仍是
 * 本链启动的脚本流。旧兜底准入只看 isPlaying，于是 playUrl 用 B 站音轨替换了
 * 正在收尾的脚本流 → 尾部 ENDED 信号丢失，用户看到「剩 2s 停止 / 播一半停止」。
 *
 * 修复口径：只看流的身份（是否本链启动、同曲、非 B 站），不看 isPlaying。
 */
class FallbackOwnStreamGuardTest {

    private val scriptUrl = "http://fsandroid.tx.kugou.com/v3/abc/yp/full/a.mp3"
    private val biliUrl = "https://upos-sz-mirrorcos.bilivideo.com/audio.m4s"

    private fun guard(
        currentUrl: String?,
        launchedUrls: Set<String>,
        sameSong: Boolean,
        linksSummary: String?,
        buffering: Boolean = true,
        isPlaying: Boolean = false,
        playbackState: Int = androidx.media3.common.Player.STATE_BUFFERING,
        positionMs: Long = 267_792L,
        durationMs: Long = 269_792L,
        bufferedPositionMs: Long = 0L,
    ): Boolean = PlaybackCoordinator.fallbackWouldOverwriteOwnStream(
        currentUrl = currentUrl,
        launchedUrls = launchedUrls,
        sameSong = sameSong,
        linksSummary = linksSummary,
        buffering = buffering,
        isPlaying = isPlaying,
        playbackState = playbackState,
        positionMs = positionMs,
        durationMs = durationMs,
        bufferedPositionMs = bufferedPositionMs,
    )

    @Test
    fun `当前是本链脚本流且同曲 → 禁止兜底覆盖`() {
        assertTrue(
            guard(scriptUrl, setOf(scriptUrl), sameSong = true, linksSummary = "kg@128k"),
        )
    }

    @Test
    fun `当前是本链脚本流且仍在缓冲（seek 后瞬态）→ 仍禁止覆盖`() {
        // 本判定不接收 isPlaying/buffering：缓冲与否都不允许替换本链流
        assertTrue(
            guard(scriptUrl, setOf(scriptUrl), sameSong = true, linksSummary = null),
        )
    }

    @Test
    fun `当前不是本链启动的 URL → 允许兜底`() {
        assertFalse(
            guard("http://other.example/stream.mp3", setOf(scriptUrl), sameSong = true, linksSummary = null),
        )
    }

    @Test
    fun `已经切到别的歌 → 允许兜底`() {
        assertFalse(
            guard(scriptUrl, setOf(scriptUrl), sameSong = false, linksSummary = null),
        )
    }

    @Test
    fun `当前已是 B 站音轨 → 不拦截（兜底自身的重试路径）`() {
        assertFalse(
            guard(biliUrl, setOf(biliUrl), sameSong = true, linksSummary = "B站音轨"),
        )
    }

    @Test
    fun `linksSummary 已标 B 站 → 不拦截（兜底自身）`() {
        assertFalse(
            guard(scriptUrl, setOf(scriptUrl), sameSong = true, linksSummary = "B站音轨"),
        )
    }

    @Test
    fun `本链 URL 仍在但流已死（IDLE、无进度、无时长、未缓冲）→ 允许兜底`() {
        // 5554 实测：起播失败后播放器停在 IDLE、pos=0、dur=0、未缓冲，
        // URL 仍是本链最后一次 playUrl 的地址。旧身份守卫会永久拦住兜底。
        assertFalse(
            guard(
                scriptUrl,
                setOf(scriptUrl),
                sameSong = true,
                linksSummary = null,
                buffering = false,
                isPlaying = false,
                playbackState = androidx.media3.common.Player.STATE_IDLE,
                positionMs = 0L,
                durationMs = 0L,
            ),
        )
    }

    @Test
    fun `本链 URL 仍在但 BUFFERING 零首包零进度 → 允许兜底`() {
        // 多音源压测 2026-12-19 复现：5 个音源含失效旧脚本，返回 URL 秒回但连不上，
        // 播放器卡 BUFFERING buffered=0/pos=0/dur=0；旧口径仅凭 buffering=true 就
        // 跳过 B 站兜底，界面显示在线却永久无声。零进度的假缓冲必须放行兜底。
        assertFalse(
            guard(
                scriptUrl,
                setOf(scriptUrl),
                sameSong = true,
                linksSummary = "mg@128k",
                buffering = true,
                isPlaying = false,
                playbackState = androidx.media3.common.Player.STATE_BUFFERING,
                positionMs = 0L,
                durationMs = 0L,
                bufferedPositionMs = 0L,
            ),
        )
    }

    @Test
    fun `本链 URL 且 READY 有时长（用户暂停在尾部）→ 禁止兜底`() {
        assertTrue(
            guard(
                scriptUrl,
                setOf(scriptUrl),
                sameSong = true,
                linksSummary = null,
                buffering = false,
                isPlaying = false,
                playbackState = androidx.media3.common.Player.STATE_READY,
                positionMs = 267_792L,
                durationMs = 269_792L,
            ),
        )
    }

    @Test
    fun `当前无 URL → 允许兜底（真正无流可播）`() {
        assertFalse(
            guard(null, setOf(scriptUrl), sameSong = true, linksSummary = null),
        )
    }
}
