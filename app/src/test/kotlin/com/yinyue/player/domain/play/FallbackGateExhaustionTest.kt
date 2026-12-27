package com.yinyue.player.domain.play

import com.yinyue.player.data.db.entity.AudioLink
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 兜底门禁「候选耗尽」口径回归（2026-11-28 第 2 轮冒烟检查3/检查8 实锤）：
 *
 * 死锁形态——唯一候选 wy 试败后 tried={wy} 非空、慢轮没有未试候选可跑
 * （slowRoundsRun 恒 0<2），旧口径把 tried.isEmpty()（零尝试）当"候选耗尽"传给
 * fallbackGateDecision → 门禁判"候选未耗尽"要求 ≥2 轮慢轮 → 永不可满足 →
 * 『兜底门禁：仅跑 0 轮慢轮』+『全部候选失败』→ autoSkip（九张机 5/5 被跳过、
 * RC3 回归形态 ×10）。
 *
 * 修复：noRetryableCandidates = 零尝试（旧口径保留）**或全部候选已真实尝试**。
 * 相对旧口径只放宽"全部试尽"这一种形态，其余放行/拦截逐位不变。
 */
class FallbackGateExhaustionTest {

    private fun link(id: Long, platform: String): AudioLink = AudioLink(
        id = id,
        musicId = 1,
        scriptId = "s",
        platform = platform,
        remoteTrackId = "t$id",
    )

    // ---------- noRetryableCandidates 口径 ----------

    @Test
    fun `唯一候选试败后无未试候选（死锁形态：旧口径误判候选未耗尽）`() {
        val cands = listOf(link(5, "wy"))
        val tried = setOf(5L)
        assertTrue(
            "唯一候选已试败 → 无可再试候选，必须放行兜底（九张机 5/5 autoSkip 即此）",
            PlaybackCoordinator.noRetryableCandidates(cands, tried),
        )
    }

    @Test
    fun `仍有未试候选 → 不算耗尽（慢轮纪律与 F 根因保护不变）`() {
        val cands = listOf(link(1, "kw"), link(2, "tx"), link(3, "kg"))
        assertFalse(PlaybackCoordinator.noRetryableCandidates(cands, setOf(1L)))
        assertFalse(PlaybackCoordinator.noRetryableCandidates(cands, setOf(1L, 3L)))
    }

    @Test
    fun `全部候选试败 → 无可再试（多候选形态的耗尽）`() {
        val cands = listOf(link(1, "kw"), link(2, "tx"), link(3, "kg"))
        assertTrue(PlaybackCoordinator.noRetryableCandidates(cands, setOf(1L, 2L, 3L)))
    }

    @Test
    fun `零尝试口径保留（旧语义不回归：竞速拿不出可播链时仍放行兜底）`() {
        val cands = listOf(link(1, "kw"), link(2, "tx"))
        assertTrue(
            "tried 为空 = 旧口径的耗尽判定保留（item15 预算型场景不回归）",
            PlaybackCoordinator.noRetryableCandidates(cands, emptySet()),
        )
    }

    @Test
    fun `候选集为空 → 无可再试（新装清库形态，与零尝试口径一致）`() {
        assertTrue(PlaybackCoordinator.noRetryableCandidates(emptyList(), emptySet()))
    }

    // ---------- 死锁形态经 fallbackGateDecision 的端到端口径 ----------

    /** 第 2 轮冒烟检查3 原始形态：autoSwitch=有脚本、唯一 wy 候选已试败、慢轮 0 轮、无饥饿轮 */
    @Test
    fun `冒烟检查3死锁形态_唯一候选试败后必须放行兜底`() {
        val cands = listOf(link(5, "wy"))
        val tried = setOf(5L)
        val canFallback = PlaybackCoordinator.fallbackGateDecision(
            autoSwitch = true,
            hasScript = true,
            noCandidatesLeft = PlaybackCoordinator.noRetryableCandidates(cands, tried),
            slowRoundsRun = 0,
            starvedButAttempted = false,
        )
        assertTrue("唯一候选试败 → 兜底放行（B站兜底接播，不再 autoSkip）", canFallback)
    }

    /** 旧口径同形态（noCandidatesLeft 传 tried.isEmpty()）恒 false ——钉住根因对照 */
    @Test
    fun `对照旧口径同形态死锁（tried非空被当候选未耗尽）`() {
        val oldPredicate = false // tried.isEmpty() 当 tried={5}，唯一候选已试败
        assertFalse(
            PlaybackCoordinator.fallbackGateDecision(
                autoSwitch = true, hasScript = true, noCandidatesLeft = oldPredicate,
                slowRoundsRun = 0, starvedButAttempted = false,
            ),
        )
    }

    /** 仍有未试候选时门禁口径逐位不变（慢轮 ≥2 才放行） */
    @Test
    fun `仍有未试候选时门禁不放行（F 根因保护不松动）`() {
        val cands = listOf(link(1, "kw"), link(2, "tx"))
        val canFallback = PlaybackCoordinator.fallbackGateDecision(
            autoSwitch = true,
            hasScript = true,
            noCandidatesLeft = PlaybackCoordinator.noRetryableCandidates(cands, setOf(1L)),
            slowRoundsRun = 0,
            starvedButAttempted = false,
        )
        assertFalse(canFallback)
        // 慢轮跑满 2 轮后照旧放行
        assertTrue(
            PlaybackCoordinator.fallbackGateDecision(
                autoSwitch = true, hasScript = true,
                noCandidatesLeft = PlaybackCoordinator.noRetryableCandidates(cands, setOf(1L)),
                slowRoundsRun = 2, starvedButAttempted = false,
            ),
        )
    }

    /** 零尝试 + 候选未试 → 照旧放行（item15/RC3 语义不回归） */
    @Test
    fun `零尝试形态经新口径仍放行（RC3 旧语义不回归）`() {
        val cands = listOf(link(1, "kw"))
        assertTrue(
            PlaybackCoordinator.fallbackGateDecision(
                autoSwitch = true, hasScript = true,
                noCandidatesLeft = PlaybackCoordinator.noRetryableCandidates(cands, emptySet()),
                slowRoundsRun = 0, starvedButAttempted = false,
            ),
        )
    }
}
