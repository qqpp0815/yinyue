package com.yinyue.player.domain.play

import com.yinyue.player.player.PlayerUiState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 慢连接宽限判定测试（用户报告"歌单的第一首歌很容易跳到第二首"，2026-11-01）：
 * 会话内首次播放要建 TCP+TLS 冷连接，理想窗（2.5s）内常只完成握手还没缓冲出首包，
 * 被判超时 → autoSkip 下一首（下一首因连接预热秒起）。宽限规则：超时瞬间仍在 buffering
 * （连接活着在拉数据）→ 继续等到总预算截止；buffering 已停（真死链）→ 维持原判。
 */
class SlowStartGraceTest {

    private fun state(
        epoch: Int = 3,
        buffering: Boolean = true,
        isPlaying: Boolean = false,
    ) = PlayerUiState(epoch = epoch, buffering = buffering, isPlaying = isPlaying)

    @Test
    fun `仍在 buffering 且纪元匹配 → 宽限`() {
        assertTrue(PlaybackCoordinator.grantSlowStartGrace(state(epoch = 3, buffering = true), 3))
    }

    @Test
    fun `buffering 已停 → 不宽限（真死链照旧跳歌）`() {
        assertFalse(PlaybackCoordinator.grantSlowStartGrace(state(epoch = 3, buffering = false), 3))
    }

    @Test
    fun `纪元不匹配 → 不宽限（旧状态不得影响新尝试）`() {
        assertFalse(PlaybackCoordinator.grantSlowStartGrace(state(epoch = 2, buffering = true), 3))
        assertFalse(PlaybackCoordinator.grantSlowStartGrace(state(epoch = 4, buffering = true), 3))
    }

    @Test
    fun `已在播放 → 不宽限（已起播无需宽限）`() {
        assertFalse(
            PlaybackCoordinator.grantSlowStartGrace(
                state(epoch = 3, buffering = false, isPlaying = true),
                3,
            ),
        )
    }
    @Test
    fun `宽限时长 以剩余预算为上限 预算耗尽为0 绝不越过全局预算`() {
        // 预算剩 3s > 1.5s 上限 → 取 1.5s
        assertEquals(1_500L, PlaybackCoordinator.slowStartGraceMs(deadlineAt = 10_000L, nowMs = 7_000L))
        // 预算剩 800ms < 1.5s → 取 800ms（不越过预算）
        assertEquals(800L, PlaybackCoordinator.slowStartGraceMs(deadlineAt = 10_000L, nowMs = 9_200L))
        // 预算已耗尽 → 0（旧实现 maxOf(remaining,1500) 会硬等 1.5s，把切歌拖到 6s）
        assertEquals(0L, PlaybackCoordinator.slowStartGraceMs(deadlineAt = 10_000L, nowMs = 10_500L))
        // 极端超时 → 0
        assertEquals(0L, PlaybackCoordinator.slowStartGraceMs(deadlineAt = 10_000L, nowMs = 99_000L))
    }
}
