package com.yinyue.player.domain.play

import androidx.media3.common.Player
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 起播成功判定回归（2026-12-05 第 4 类问题审计）：
 *
 * 旧口径 `bufferedPositionMs > 0` 不区分播放器状态——一首歌缓冲过之后停止/出错，
 * 残留缓冲仍会被判"起播成功"，调用方随即放弃后续候选并把 switching 置 false，
 * 界面停在停止态（手机/车机播放键都变成停止键）且没有任何失败归属。
 */
class PlaybackStartSucceededTest {

    @Test
    fun `真正在播放算起播成功`() {
        assertTrue(
            playbackStartSucceeded(
                isPlaying = true,
                buffering = false,
                durationMs = 240_000,
                bufferedPositionMs = 30_000,
                playbackState = Player.STATE_READY,
            ),
        )
    }

    @Test
    fun `READY且时长已知算起播成功`() {
        assertTrue(
            playbackStartSucceeded(
                isPlaying = false,
                buffering = false,
                durationMs = 240_000,
                bufferedPositionMs = 0,
                playbackState = Player.STATE_READY,
            ),
        )
    }

    @Test
    fun `弱网缓冲推进但尚未播放算起播成功`() {
        assertTrue(
            playbackStartSucceeded(
                isPlaying = false,
                buffering = true,
                durationMs = 0,
                bufferedPositionMs = 8_192,
                playbackState = Player.STATE_BUFFERING,
            ),
        )
    }

    @Test
    fun `停止态残留缓冲不算起播成功`() {
        assertFalse(
            playbackStartSucceeded(
                isPlaying = false,
                buffering = false,
                durationMs = 0,
                bufferedPositionMs = 120_000,
                playbackState = Player.STATE_IDLE,
            ),
        )
    }

    @Test
    fun `已播完的残留状态不算起播成功`() {
        assertFalse(
            playbackStartSucceeded(
                isPlaying = false,
                buffering = false,
                durationMs = 240_000,
                bufferedPositionMs = 240_000,
                playbackState = Player.STATE_ENDED,
            ),
        )
    }

    @Test
    fun `isPlaying为真但状态字段滞后ENDED仍算起播成功`() {
        assertTrue(
            playbackStartSucceeded(
                isPlaying = true,
                buffering = false,
                durationMs = 240_000,
                bufferedPositionMs = 240_000,
                playbackState = Player.STATE_ENDED,
            ),
        )
    }

    @Test
    fun `isPlaying为真但状态字段滞后IDLE仍算起播成功`() {
        assertTrue(
            playbackStartSucceeded(
                isPlaying = true,
                buffering = false,
                durationMs = 0,
                bufferedPositionMs = 0,
                playbackState = Player.STATE_IDLE,
            ),
        )
    }

    @Test
    fun `缓冲中但零字节仍在等待`() {
        assertFalse(
            playbackStartSucceeded(
                isPlaying = false,
                buffering = true,
                durationMs = 0,
                bufferedPositionMs = 0,
                playbackState = Player.STATE_BUFFERING,
            ),
        )
    }

    // ---------- 播放意图被外部夺走（2026-12-21 真机日志实锤） ----------
    //
    // 《九张机》07:54:11、相见恨晚 08:06:09：切歌后 15–20ms 出现 AUDIO_FOCUS_LOSS →
    // playWhenReady=false，但 READY + 时长已知仍被旧口径判成「起播成功」→ 链路收口
    // switching=false → 看门狗不再接管 → 15s 后「播放停滞」重竞速 → 复发 → 熔断暂停。

    @Test
    fun `READY且时长已知但播放意图被夺走不算起播成功`() {
        assertFalse(
            "切歌后 focus loss 暂停（playWhenReady=false）时不得判起播成功",
            playbackStartSucceeded(
                isPlaying = false,
                buffering = false,
                durationMs = 220_000,
                bufferedPositionMs = 1_959,
                playbackState = Player.STATE_READY,
                playWhenReady = false,
            ),
        )
    }

    @Test
    fun `缓冲推进但播放意图被夺走同样不算起播成功`() {
        assertFalse(
            playbackStartSucceeded(
                isPlaying = false,
                buffering = true,
                durationMs = 0,
                bufferedPositionMs = 52_401,
                playbackState = Player.STATE_BUFFERING,
                playWhenReady = false,
            ),
        )
    }

    @Test
    fun `真正出声（isPlaying=true）优先于播放意图判定`() {
        assertTrue(
            "isPlaying=true 说明真的在出声，不因 playWhenReady 字段滞后而否决",
            playbackStartSucceeded(
                isPlaying = true,
                buffering = false,
                durationMs = 220_000,
                bufferedPositionMs = 0,
                playbackState = Player.STATE_READY,
                playWhenReady = false,
            ),
        )
    }

    @Test
    fun `默认参数保持旧口径（既有调用方不受影响）`() {
        assertTrue(
            playbackStartSucceeded(
                isPlaying = false,
                buffering = false,
                durationMs = 240_000,
                bufferedPositionMs = 0,
                playbackState = Player.STATE_READY,
            ),
        )
    }
}