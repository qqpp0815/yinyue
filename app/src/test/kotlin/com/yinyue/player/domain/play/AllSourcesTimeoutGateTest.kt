package com.yinyue.player.domain.play

import com.yinyue.player.data.db.entity.AudioLink
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 在途收尾彻底失败后的兜底门禁（2026-12-20 真机日志《落日微醺》实锤）：
 *
 * 慢轮#1 跑完 0 可播、慢轮#2 因预算饥饿被跳过（slowRoundsRun=1 <2）→ 在途收尾又等了
 * 15.5s 直到全部脚本解析 20s 超时仍 0 可播 → 门禁仍按 slowRoundsRun<2 拦掉 B站兜底
 * → `全部候选失败` → 2s 抖动重试。收尾后已无「未试且仍可重试」的候选时，等价于
 * 候选耗尽，必须放行兜底。
 */
class AllSourcesTimeoutGateTest {

    private fun link(id: Long) = AudioLink(
        id = id,
        musicId = 1,
        scriptId = "-",
        platform = "kw",
        remoteTrackId = "t$id",
    )

    @Test
    fun `收尾后仍有在途或可缓存候选才允许继续等_否则算耗尽`() {
        val cands = listOf(link(1), link(2), link(3))
        assertTrue(
            "候选 2 未试且可重试 → 仍有可重试候选",
            CandidateBootPolicy.retryableCandidatesLeft(cands, setOf(1L)) { it.id == 2L },
        )
        assertFalse(
            "未试候选都不可重试（解析已失败/无缓存）→ 无剩余可重试",
            CandidateBootPolicy.retryableCandidatesLeft(cands, setOf(1L)) { false },
        )
        assertFalse(
            "可重试但已试过 → 不算剩余",
            CandidateBootPolicy.retryableCandidatesLeft(cands, setOf(2L)) { it.id == 2L },
        )
        assertFalse(
            "全部已试 → 无剩余",
            CandidateBootPolicy.retryableCandidatesLeft(cands, setOf(1L, 2L, 3L)) { true },
        )
    }

    @Test
    fun `落日微醺现场_慢轮只跑1轮_收尾耗尽后必须放行B站兜底`() {
        // 旧口径：slowRoundsRun=1<2、starved=false、noCandidatesLeft=false → 拦掉兜底
        assertFalse(
            CandidateBootPolicy.fallbackGateDecision(
                autoSwitch = true,
                hasScript = true,
                noCandidatesLeft = false,
                slowRoundsRun = 1,
                starvedButAttempted = false,
            ),
        )
        // 新口径：收尾耗尽 → noCandidatesLeft=true → 必须放行兜底
        assertTrue(
            CandidateBootPolicy.fallbackGateDecision(
                autoSwitch = true,
                hasScript = true,
                noCandidatesLeft = true,
                slowRoundsRun = 1,
                starvedButAttempted = false,
            ),
        )
    }

    @Test
    fun `没有脚本或关闭自动切源时门禁依然直接放行（原语义不变）`() {
        assertTrue(CandidateBootPolicy.fallbackGateDecision(false, true, false, 1, false))
        assertTrue(CandidateBootPolicy.fallbackGateDecision(true, false, false, 1, false))
    }
}
