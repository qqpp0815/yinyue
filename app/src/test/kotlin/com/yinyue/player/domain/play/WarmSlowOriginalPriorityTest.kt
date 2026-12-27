package com.yinyue.player.domain.play

import com.yinyue.player.data.db.entity.AudioLink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 预热慢轮「原唱优先」（2026-12-21 真机日志实锤）。
 *
 * 《相见恨晚》两次播放音源不同、第一次不是原唱：竞速冠军挑选走 pickRaceChampion
 * 原唱优先，但竞速命中流被时长剔除后转慢轮，慢轮首条可播只看「谁先可播」→
 * 非原唱短版本（229s，恰落错误基准 232s±5s）抢先接播。修复：慢轮先只在原唱层
 * （originTag > 0）取首条可播（有界宽限），拿不到再回退全量池。
 */
class WarmSlowOriginalPriorityTest {

    private fun link(id: Long, platform: String, originTag: Int) = AudioLink(
        id = id,
        musicId = 1,
        scriptId = "s",
        platform = platform,
        remoteTrackId = "t$id",
        originTag = originTag,
        durationMs = null,
        priorityScore = 0,
        scriptPriority = 0,
        responseTimeMs = null,
    )

    @Test
    fun `原唱层只保留 originTag 大于 0 的候选`() {
        val pool = listOf(
            link(1L, "kw", originTag = 0),   // 翻唱
            link(2L, "wy", originTag = 1),   // 原唱
            link(3L, "kg", originTag = -1),  // 未知
            link(4L, "tx", originTag = 1),   // 原唱
        )
        val originals = CandidateBootPolicy.originalTierPool(pool)
        assertEquals(listOf(2L, 4L), originals.map { it.id })
    }

    @Test
    fun `全非原唱时原唱层为空 调用方回退全量池（宁快不慢）`() {
        val pool = listOf(
            link(1L, "kw", originTag = 0),
            link(2L, "wy", originTag = -1),
        )
        assertTrue(CandidateBootPolicy.originalTierPool(pool).isEmpty())
    }

    @Test
    fun `原唱与翻唱混杂时原唱层严格小于全量池 才值得先跑原唱层`() {
        val pool = listOf(
            link(1L, "kw", originTag = 0),
            link(2L, "wy", originTag = 1),
        )
        val originals = CandidateBootPolicy.originalTierPool(pool)
        assertEquals(1, originals.size)
        assertTrue("原唱层等于全量池时无需两段等待", originals.size < pool.size)
    }

    @Test
    fun `原唱层等待必须有界 不得吃掉慢轮全部预算`() {
        assertTrue(CandidateBootPolicy.ORIGINAL_TIER_WAIT_MS > 0L)
        assertTrue(
            "原唱层宽限必须远小于慢轮 6s 预算（600ms 量级）",
            CandidateBootPolicy.ORIGINAL_TIER_WAIT_MS < 2_000L,
        )
    }
}
