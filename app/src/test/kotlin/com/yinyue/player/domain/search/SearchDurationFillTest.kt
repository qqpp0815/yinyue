package com.yinyue.player.domain.search

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 搜索组时长写入规则回归（第 3 轮冒烟 check6 实锤配套，2026-11-22）：
 *
 * 旧规则 |entity−group|>5s 即覆写 music_entity.durationMs，把官方校准落库的标准时长
 * 冲掉——九张机 244s×2（校准+实测）被覆写成搜索组 90s（90000）、晚风中一杯酒 264s×2
 * 被覆写成 222s。下次冷启动若官网查询失败，instantBaseline 回退污染实体值 → ±5s 起播
 * 校验按 90s/222s 基准冤杀全部正确流 → 兜底/跳歌风暴（E 邻接风险）；污染值还会在起播
 * 前泄漏到播放页总时长 UI（item10 R1 起播前显示 01:30）。
 *
 * 新规则：搜索组时长**只补缺失，不覆写**——entity.durationMs 是"标准时长查找表"的
 * 持久化本体，官方精确命中由 StandardDurationResolver.lookup 每次播放写回校准（校准
 * 写回优先级 > 搜索组聚合值）。
 */
class SearchDurationFillTest {

    @Test
    fun `实体缺时长且组值存在 才允许补（新实体建链场景）`() {
        assertTrue(SearchDispatcher.shouldFillDurationFromGroup(entityDurationMs = null, groupDuration = 244_000L))
    }

    @Test
    fun `check6 实锤 官方校准值不得被搜索组覆写（九张机 244s vs 组 90s）`() {
        assertFalse(
            SearchDispatcher.shouldFillDurationFromGroup(entityDurationMs = 244_000L, groupDuration = 90_000L),
        )
    }

    @Test
    fun `check6 实锤 任意既有值一律保留（晚风 264s vs 组 222s）`() {
        assertFalse(
            SearchDispatcher.shouldFillDurationFromGroup(entityDurationMs = 264_000L, groupDuration = 222_000L),
        )
    }

    @Test
    fun `既有值与组值一致也无需写入（update 免触发）`() {
        assertFalse(
            SearchDispatcher.shouldFillDurationFromGroup(entityDurationMs = 244_000L, groupDuration = 244_000L),
        )
    }

    @Test
    fun `组值缺失时不写入（避免用 null 冲掉既有值）`() {
        assertFalse(
            SearchDispatcher.shouldFillDurationFromGroup(entityDurationMs = null, groupDuration = null),
        )
        assertFalse(
            SearchDispatcher.shouldFillDurationFromGroup(entityDurationMs = 244_000L, groupDuration = null),
        )
    }

    @Test
    fun `无效零值视为缺失 允许补（0 是平台返回的无时长而非真实时长）`() {
        assertTrue(SearchDispatcher.shouldFillDurationFromGroup(entityDurationMs = 0L, groupDuration = 244_000L))
        assertTrue(SearchDispatcher.shouldFillDurationFromGroup(entityDurationMs = -1L, groupDuration = 244_000L))
    }
}
