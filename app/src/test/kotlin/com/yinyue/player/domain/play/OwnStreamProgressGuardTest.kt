package com.yinyue.player.domain.play

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「本链流是否真的在推进」判定（第 3 类「尾部剩 2s 停止 / 播一半停止」，2026-12-05 5554 实锤）。
 *
 * 实锤形态：tx 返回 60s 剪辑版被 ±5s 时长校验剔除，但这条流**已经在放**；
 * playResolved 返回 false 后整条链继续跑慢轮/兜底，`switching` 一直是 true。
 * 用户拖到 58s/60s 后自然播完 → `onTrackEnded` 被「切歌进行中」守卫吞掉 →
 * 尾部停住、车机显示下一首被停止（日志 `ENDED 信号被忽略：切歌进行中`）。
 *
 * 修复口径：终态分支若本链流仍在出声/已有进度，必须收口 switching 并交给 ENDED 续播，
 * 不能 pauseKeepItem/autoSkip。用户暂停在起点（isPlaying=false, pos=0）仍允许落终态。
 */
class OwnStreamProgressGuardTest {

    @Test
    fun `正在出声 → 视为在推进，禁止落终态`() {
        assertTrue(PlaybackCoordinator.ownStreamHasProgress(isPlaying = true, positionMs = 0L))
    }

    @Test
    fun `暂停但已有播放进度 → 视为在推进，禁止落终态`() {
        assertTrue(PlaybackCoordinator.ownStreamHasProgress(isPlaying = false, positionMs = 58_029L))
    }

    @Test
    fun `暂停在起点且无进度 → 允许落终态`() {
        assertFalse(PlaybackCoordinator.ownStreamHasProgress(isPlaying = false, positionMs = 0L))
        assertFalse(PlaybackCoordinator.ownStreamHasProgress(isPlaying = false, positionMs = 1_000L))
    }

    @Test
    fun `缓冲中但未出声未推进 → 允许落终态（交给兜底或重试）`() {
        assertFalse(PlaybackCoordinator.ownStreamHasProgress(isPlaying = false, positionMs = 0L))
    }

    @Test
    fun `切换窗口内当前曲播到尾部 → 必须按真播完处理`() {
        // 2026-12-05 5556：seek 58029/60029 后旧链被"已被取代"分支退出，
        // switching 残留 true，尾部 ENDED 被吞。
        assertTrue(
            PlaybackCoordinator.endedDuringSwitchIsRealTail(
                switching = true,
                sameTrack = true,
                blankPlaceholder = false,
                endedPosMs = 60_029L,
                durationMs = 60_029L,
            ),
        )
        assertTrue(
            PlaybackCoordinator.endedDuringSwitchIsRealTail(
                switching = true,
                sameTrack = true,
                blankPlaceholder = false,
                endedPosMs = 269_681L,
                durationMs = 269_792L,
            ),
        )
    }

    @Test
    fun `切换窗口内的占位项或提前结束 → 仍需忽略`() {
        // 解析下一首期间的占位窗口 ENDED 是回声，不能当成播完
        assertFalse(
            PlaybackCoordinator.endedDuringSwitchIsRealTail(
                switching = true,
                sameTrack = true,
                blankPlaceholder = true,
                endedPosMs = 10L,
                durationMs = 10L,
            ),
        )
        // 中途断流的 ENDED（远未到尾）交给提前结束防护/兜底，不走这里
        assertFalse(
            PlaybackCoordinator.endedDuringSwitchIsRealTail(
                switching = true,
                sameTrack = true,
                blankPlaceholder = false,
                endedPosMs = 30_000L,
                durationMs = 269_792L,
            ),
        )
        assertFalse(
            PlaybackCoordinator.endedDuringSwitchIsRealTail(
                switching = true,
                sameTrack = false,
                blankPlaceholder = false,
                endedPosMs = 269_792L,
                durationMs = 269_792L,
            ),
        )
        assertFalse(
            PlaybackCoordinator.endedDuringSwitchIsRealTail(
                switching = false,
                sameTrack = true,
                blankPlaceholder = false,
                endedPosMs = 269_792L,
                durationMs = 269_792L,
            ),
        )
    }
}
