package com.yinyue.player.player

import androidx.media3.common.Player
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 空 URI 占位项决策回归（根因⑧，2026-11-21 冒烟第 16 项 K·空 URL 守卫）：
 * 车机队列同步把整个队列以空 URI 占位项塞进 delegate ExoPlayer 时间线，当前曲流尾
 * ExoPlayer 预加载"下一项"把空 URI 当媒体打开（CacheDataSource→DefaultDataSource→
 * FileDataSource.openLocalFile("")→ENOENT），被「IO错误@尾部→自动下一首」自愈掩盖。
 * 修复：空 URI 一律路由静音占位源（BlankPlaceholderMediaSource，不开数据源）+
 * live→blank 自然过渡判定为"曲目播完"（PlaceholderAdvance.isPlaceholderAdvance）。
 */
class PlaceholderAdvanceTest {

    // ---------- isBlankPlaceholderUri：空 URI 的系统性口径（与 playUrl 守卫同款） ----------

    @Test
    fun `空串占位 URI 命中`() {
        assertTrue(PlaceholderAdvance.isBlankPlaceholderUri(""))
    }

    @Test
    fun `空白占位 URI 命中`() {
        assertTrue(PlaceholderAdvance.isBlankPlaceholderUri("   "))
    }

    @Test
    fun `null 占位 URI 命中`() {
        assertTrue(PlaceholderAdvance.isBlankPlaceholderUri(null))
    }

    @Test
    fun `无路径 file scheme 占位命中`() {
        // "file://" 与空串同罪：FileDataSource.openLocalFile(File("")) 同样 ENOENT
        assertTrue(PlaceholderAdvance.isBlankPlaceholderUri("file://"))
    }

    @Test
    fun `真实 http 直链不命中`() {
        assertFalse(PlaceholderAdvance.isBlankPlaceholderUri("https://cdn.example.net/kw/song.mp3"))
    }

    @Test
    fun `本地文件直链不命中`() {
        assertFalse(PlaceholderAdvance.isBlankPlaceholderUri("file:///data/user/0/files/audio_downloads/1_kw.audio"))
    }

    // ---------- isPlaceholderAdvance：live→blank 自然过渡 = 曲目播完 ----------

    @Test
    fun `AUTO过渡 live到blank 判定为曲目播完`() {
        // 修复后曲尾的主推进信号：当前曲自然播完 → 播放器自动过渡进占位项
        assertTrue(
            PlaceholderAdvance.isPlaceholderAdvance(
                Player.DISCONTINUITY_REASON_AUTO_TRANSITION,
                "https://cdn.example.net/kw/song.mp3",
                "",
            ),
        )
    }

    @Test
    fun `AUTO过渡 blank到blank 不判定为曲目播完`() {
        // 烧穿步（解析下一首期间占位项逐个跳过）不得重复发射——防 onTrackEnded 重入连跳两首
        assertFalse(
            PlaceholderAdvance.isPlaceholderAdvance(
                Player.DISCONTINUITY_REASON_AUTO_TRANSITION,
                "",
                "",
            ),
        )
    }

    @Test
    fun `SEEK进占位项不判定为曲目播完`() {
        // 车机/用户点占位项是 seek（playQueueItemAt 另行处理），不是自然播完
        assertFalse(
            PlaceholderAdvance.isPlaceholderAdvance(
                Player.DISCONTINUITY_REASON_SEEK,
                "https://cdn.example.net/kw/song.mp3",
                "",
            ),
        )
    }

    @Test
    fun `AUTO过渡到live直链不判定为曲目播完`() {
        // 复核换链 replaceMediaItem 的 live→live 过渡不是播完
        assertFalse(
            PlaceholderAdvance.isPlaceholderAdvance(
                Player.DISCONTINUITY_REASON_AUTO_TRANSITION,
                "https://cdn.example.net/kw/song.mp3",
                "https://cdn.example.net/wy/song.flac",
            ),
        )
    }

    @Test
    fun `其它过渡原因进占位项不判定为曲目播完`() {
        // 只有 AUTO_TRANSITION（自动过渡）才代表自然播完
        assertFalse(
            PlaceholderAdvance.isPlaceholderAdvance(
                Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT,
                "https://cdn.example.net/kw/song.mp3",
                "",
            ),
        )
        assertFalse(
            PlaceholderAdvance.isPlaceholderAdvance(
                Player.DISCONTINUITY_REASON_REMOVE,
                "https://cdn.example.net/kw/song.mp3",
                "",
            ),
        )
        assertFalse(
            PlaceholderAdvance.isPlaceholderAdvance(
                Player.DISCONTINUITY_REASON_INTERNAL,
                "https://cdn.example.net/kw/song.mp3",
                "",
            ),
        )
    }

    // ---------- 时长不变量 ----------

    @Test
    fun `占位静音时长必须为正且足够小`() {
        val us = PlaceholderAdvance.PLACEHOLDER_SILENCE_DURATION_US
        // SilenceMediaSource.Factory 校验 durationUs > 0，否则 createMediaSource 直接 IllegalStateException
        assertTrue(us > 0L)
        // 兜底烧穿要快：正常路径靠 AUTO 过渡即时切歌，此值只决定拦截失效时的兜底速度
        assertTrue(us <= 10_000L)
    }

    // ---------- 占位过渡 ENDED 回声抑制（第 2 轮冒烟 item4 实锤，2026-11-22） ----------
    // 起风了→晚风双推进实锤：live→blank 过渡信号发出后，10ms 静音期播完仍触发
    // STATE_ENDED（dur=10），21ms 后重入 onTrackEnded（switching 尚未置位窗口）→
    // 二次 nextTrack 连跳两首，晚风被跳过。回声必须忽略；但烧穿兜底信号必须保留。

    @Test
    fun `item4 占位过渡后的 10ms ENDED 回声必须忽略`() {
        // 当前窗口是空占位（dur≈10ms）+ 近窗已发过占位过渡信号 = 回声
        assertTrue(
            PlaceholderAdvance.shouldIgnoreBlankEndedEcho(
                currentUriBlank = true,
                advanceWithinEchoWindow = true,
            ),
        )
    }

    @Test
    fun `空占位 ENDED 但近窗无占位过渡信号不得忽略（烧穿兜底信号保留）`() {
        // BlankPlaceholderMediaSource 设计兜底：过渡拦截链失效时烧穿到 ENDED 是唯一续播信号
        assertFalse(
            PlaceholderAdvance.shouldIgnoreBlankEndedEcho(
                currentUriBlank = true,
                advanceWithinEchoWindow = false,
            ),
        )
    }

    @Test
    fun `真实曲目的 ENDED 不受回声抑制影响`() {
        // 直链正常播完（当前窗口非占位）：无论是否近窗有过渡信号，都必须照常发播完信号
        assertFalse(
            PlaceholderAdvance.shouldIgnoreBlankEndedEcho(
                currentUriBlank = false,
                advanceWithinEchoWindow = true,
            ),
        )
        assertFalse(
            PlaceholderAdvance.shouldIgnoreBlankEndedEcho(
                currentUriBlank = false,
                advanceWithinEchoWindow = false,
            ),
        )
    }

    @Test
    fun `回声窗口必须覆盖 10ms 占位播完加调度延迟`() {
        // 实锤场景 21ms；窗口 3s 覆盖 10ms 静音期播完 + playInternal 置 switching 前的调度间隙，
        // 又不至于把"用户停在占位项很久后烧穿"的兜底信号吞掉
        val window = PlaceholderAdvance.PLACEHOLDER_ADVANCE_ECHO_WINDOW_MS
        assertTrue(window >= 1_000L)
        assertTrue(window <= 10_000L)
    }
}
