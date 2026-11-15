package com.yinyue.player.domain.play

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 起播编排决策测试（候选 2：playInternal 编排决策抽纯函数，2026-11-08） */
class PlaybackOrchestrationDecisionTest {

    // ── 兜底门禁：什么时候允许进 B站音轨兜底 ──

    @Test
    fun `关闭自动切源 → 允许兜底（不静默跳歌）`() {
        assertTrue(PlaybackCoordinator.fallbackGateDecision(autoSwitch = false, hasScript = true, noCandidatesLeft = false, slowRoundsRun = 0))
    }

    @Test
    fun `单次切歌不是连切模式`() {
        val nowMs = 5_000L
        assertFalse(PlaybackCoordinator.rapidSwitching(nowMs, 0L))
        assertFalse(PlaybackCoordinator.rapidSwitching(nowMs, 2_000L))
        assertTrue(PlaybackCoordinator.rapidSwitching(nowMs, 3_000L))
    }

    @Test
    fun `无脚本 → 允许兜底（音源1 无从解析）`() {
        assertTrue(PlaybackCoordinator.fallbackGateDecision(autoSwitch = true, hasScript = false, noCandidatesLeft = false, slowRoundsRun = 0))
    }

    @Test
    fun `候选一条不剩 → 允许兜底（不等满慢轮，防弱网跳歌）`() {
        assertTrue(PlaybackCoordinator.fallbackGateDecision(autoSwitch = true, hasScript = true, noCandidatesLeft = true, slowRoundsRun = 0))
    }

    @Test
    fun `慢轮已跑满 → 允许兜底`() {
        assertTrue(PlaybackCoordinator.fallbackGateDecision(autoSwitch = true, hasScript = true, noCandidatesLeft = false, slowRoundsRun = 2))
    }

    @Test
    fun `自动切源且有脚本且候选未耗尽且慢轮不足 → 门禁不放行（防弱网误判跳歌）`() {
        assertFalse(PlaybackCoordinator.fallbackGateDecision(autoSwitch = true, hasScript = true, noCandidatesLeft = false, slowRoundsRun = 1))
    }

    // ── 瞬时抖动重试：每曲一次、非连切模式 ──

    @Test
    fun `未重试且自动切源且有脚本且非连切 → 允许抖动重试`() {
        assertTrue(
            PlaybackCoordinator.jitterRetryDecision(
                retryUsed = false, autoSwitch = true, hasScript = true, rapidSwitching = false,
            ),
        )
    }

    @Test
    fun `已重试过 → 不再重试（防死循环）`() {
        assertFalse(
            PlaybackCoordinator.jitterRetryDecision(
                retryUsed = true, autoSwitch = true, hasScript = true, rapidSwitching = false,
            ),
        )
    }

    @Test
    fun `连切模式 → 不重试（连续失败是系统性问题，重试拖时间）`() {
        assertFalse(
            PlaybackCoordinator.jitterRetryDecision(
                retryUsed = false, autoSwitch = true, hasScript = true, rapidSwitching = true,
            ),
        )
    }

    @Test
    fun `关闭自动切源或无脚本 → 不重试`() {
        assertFalse(
            PlaybackCoordinator.jitterRetryDecision(
                retryUsed = false, autoSwitch = false, hasScript = true, rapidSwitching = false,
            ),
        )
        assertFalse(
            PlaybackCoordinator.jitterRetryDecision(
                retryUsed = false, autoSwitch = true, hasScript = false, rapidSwitching = false,
            ),
        )
    }
}
