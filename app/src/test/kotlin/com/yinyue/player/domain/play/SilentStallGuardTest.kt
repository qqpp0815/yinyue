package com.yinyue.player.domain.play

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 切换窗口静默停摆判定（第 3/4 类，2026-12-05 三 AVD 冒烟实锤）。
 *
 * 实锤形态（5558）：尾部 seek 267792/269792 后，用户暂停/恢复使播放器短暂
 * READY + isPlaying=false + buffering=false，而 switching 尚未收口；旧看门狗
 * 只判「switching + 非播放 + 非缓冲」→ 8s 后误判停摆 → 断点重竞速重播，
 * 位置被拉回 180ms，尾部 ENDED 永不发生（用户看到「剩 2s 停止」）。
 *
 * 修复口径：播放意图 playWhenReady=false（用户暂停）时计时器不运行、也不接管。
 */
class SilentStallGuardTest {

    @Test
    fun `切换中且仍有播放意图 → 计时运行`() {
        assertTrue(PlaybackCoordinator.silentStallClockRuns(switching = true, playWhenReady = true))
    }

    @Test
    fun `用户暂停（无播放意图）→ 计时不运行`() {
        assertFalse(PlaybackCoordinator.silentStallClockRuns(switching = true, playWhenReady = false))
    }

    @Test
    fun `未处于切换窗口 → 计时不运行`() {
        assertFalse(PlaybackCoordinator.silentStallClockRuns(switching = false, playWhenReady = true))
    }

    @Test
    fun `链路停摆满 8s 且未被取代 → 接管恢复`() {
        assertTrue(
            PlaybackCoordinator.silentStallShouldRecover(
                switching = true,
                buffering = false,
                playWhenReady = true,
                stalledMs = PlaybackCoordinator.SILENT_STALL_RECOVER_MS,
                superseded = false,
                sameTrackInQueue = true,
            ),
        )
    }

    @Test
    fun `用户暂停满 8s → 不接管（不得重播冲掉进度）`() {
        assertFalse(
            PlaybackCoordinator.silentStallShouldRecover(
                switching = true,
                buffering = false,
                playWhenReady = false,
                stalledMs = 60_000L,
                superseded = false,
                sameTrackInQueue = true,
            ),
        )
    }

    @Test
    fun `仍在缓冲 → 不接管（交给尾部慢缓冲路径）`() {
        assertFalse(
            PlaybackCoordinator.silentStallShouldRecover(
                switching = true,
                buffering = true,
                playWhenReady = true,
                stalledMs = 60_000L,
                superseded = false,
                sameTrackInQueue = true,
            ),
        )
    }

    @Test
    fun `驻留不足 8s → 不接管（慢首包自愈窗口）`() {
        assertFalse(
            PlaybackCoordinator.silentStallShouldRecover(
                switching = true,
                buffering = false,
                playWhenReady = true,
                stalledMs = PlaybackCoordinator.SILENT_STALL_RECOVER_MS - 1,
                superseded = false,
                sameTrackInQueue = true,
            ),
        )
    }

    @Test
    fun `用户已切走（新纪元）→ 不接管`() {
        assertFalse(
            PlaybackCoordinator.silentStallShouldRecover(
                switching = true,
                buffering = false,
                playWhenReady = true,
                stalledMs = 60_000L,
                superseded = true,
                sameTrackInQueue = true,
            ),
        )
    }

    @Test
    fun `队列当前项已不是本曲 → 不接管（防拉回下标）`() {
        assertFalse(
            PlaybackCoordinator.silentStallShouldRecover(
                switching = true,
                buffering = false,
                playWhenReady = true,
                stalledMs = 60_000L,
                superseded = false,
                sameTrackInQueue = false,
            ),
        )
    }
}
