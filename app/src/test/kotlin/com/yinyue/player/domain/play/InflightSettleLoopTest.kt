package com.yinyue.player.domain.play

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 在途收尾循环候选闸门（2026-12-21 真机日志《九张机》实锤）。
 *
 * 现场：4 条 kw 错版本把 4.5s 预算吃光；在途收尾只取 first 一条（kw 230s），被时长
 * 校验剔除后直接放弃整个收尾窗 → 慢轮仅 1 轮被兜底门禁拦截 → 2s 抖动重试（而 tx/wy
 * 1~2s 后就解析完了）→ 首播 7.5s。现在收尾循环里：只要候选仍在途解析、或已有未被
 * 拒收的缓存结果（combo/锁直链），就必须继续等/接，不得提前放弃整窗。
 */
class InflightSettleLoopTest {

    private val noReject: (String) -> Boolean = { false }
    private val allReject: (String) -> Boolean = { true }

    @Test
    fun `仍在途解析的候选必须继续等待 不得因首条被剔就放弃收尾窗`() {
        assertTrue(CandidateBootPolicy.inflightCandidatePending(true, null, noReject))
        assertTrue(CandidateBootPolicy.inflightCandidatePending(true, "http://x/a.mp3", allReject))
    }

    @Test
    fun `已缓存且未被拒收的候选必须继续等待`() {
        assertTrue(
            CandidateBootPolicy.inflightCandidatePending(
                inFlight = false,
                cachedUrl = "http://car-er.kuwo.cn/ok.mp3",
                rejected = noReject,
            ),
        )
    }

    @Test
    fun `已缓存但被时长校验拒收的 URL 不得继续等待（否则会重新起解析）`() {
        assertFalse(
            CandidateBootPolicy.inflightCandidatePending(
                inFlight = false,
                cachedUrl = "http://car-er.kuwo.cn/rejected.mp3",
                rejected = allReject,
            ),
        )
    }

    @Test
    fun `既不在途也无缓存的候选不得算待收尾`() {
        assertFalse(CandidateBootPolicy.inflightCandidatePending(false, null, noReject))
        assertFalse(CandidateBootPolicy.inflightCandidatePending(false, "", noReject))
    }
}
