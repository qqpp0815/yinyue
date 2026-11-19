package com.yinyue.player.domain.play

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.After
import org.junit.Test

/**
 * 起播路径基准获取测试（F 根因修复 2026-11-19，模拟器 6/6 复现）：
 * 旧版 playInternal 同步查官网（冷启动首曲 wy 命中 ~4s，「候选准备 3964ms（4条）」
 * 把 TOTAL_BOOT_BUDGET_MS 4.5s 吃光 → 竞速只剩 0.5s 截断成"无可播"假阴性 → 慢轮跳过
 * → B站兜底起播 → 复核只查 EXPIRED 链无自愈 → 首曲整曲停留 bilivideo）。
 * 修复后起播路径只允许 0 网络成本的 instantBaseline：会话查找表命中 → 实体持久值
 * （聚合众数 = 查找表本体，合理性校验拒收 35s 试听版类污染值）；官网精确匹配查询
 * 移至 calibrateInBackground 后台回填。
 */
class InstantBaselineTest {

    private val seeded = mutableListOf<Pair<String, String>>()

    @After
    fun cleanup() {
        seeded.forEach { (song, artist) ->
            StandardDurationResolver.table.remove(StandardDurationResolver.keyOf(song, artist))
        }
        seeded.clear()
    }

    private fun seed(song: String, artist: String, durationMs: Long) {
        seeded += song to artist
        StandardDurationResolver.table[StandardDurationResolver.keyOf(song, artist)] = durationMs
    }

    @Test
    fun `会话表命中优先于实体值（后台校准结果下一播即时可用）`() {
        seed("基准测试曲A", "歌手A", 244_000L)
        assertEquals(
            244_000L,
            StandardDurationResolver.instantBaseline("基准测试曲A", "歌手A", 111_000L),
        )
    }

    @Test
    fun `表未命中回退实体持久值（聚合众数=标准原版时长查找表本体）`() {
        assertEquals(
            276_000L,
            StandardDurationResolver.instantBaseline("基准测试曲B", "歌手B", 276_000L),
        )
    }

    @Test
    fun `实体值不可信（试听版 35s 等）返回 null 跳过窗口校验，候选不被误杀`() {
        assertNull(StandardDurationResolver.instantBaseline("基准测试曲C", "歌手C", 35_000L))
        assertNull(StandardDurationResolver.instantBaseline("基准测试曲D", "歌手D", 59_999L))
        assertNull(StandardDurationResolver.instantBaseline("基准测试曲E", "歌手E", 900_001L))
        assertNull(StandardDurationResolver.instantBaseline("基准测试曲F", "歌手F", 0L))
        assertNull(StandardDurationResolver.instantBaseline("基准测试曲G", "歌手G", null))
    }
}
