package com.yinyue.player.domain.play

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 剔除前「基准晚到重判」（2026-12-21 真机日志《九张机》实锤）。
 *
 * 现场：旧缓存基准 220s，wy 原唱流实测 244s 被判超差 24s 剔除；117ms 后官网校准
 * 命中 244s 并写回（`校验基准更新：220s → 244s`）。正确流被误剔，还污染 wy 平台
 * 计数与 URL 拒收表 → 同一首歌后续又白烧 3 条 kw 坏流。
 * 现在剔除前短暂等待在途官方校准并重算基准：新基准下合格即放行。
 */
class LateBaselineRescueTest {

    @Test
    fun `九张机现场_244s原唱流对旧基准220s超差_新基准244s下合格必须放行`() {
        assertTrue(
            DurationGuardPolicy.lateBaselineRescuesStream(
                streamDurMs = 244_000L,
                staleBaselineMs = 220_000L,
                freshBaselineMs = 244_000L,
            ),
        )
    }

    @Test
    fun `新基准下仍超差的坏版本不得被放行`() {
        // 九张机 kw 230s 错版本：对 244s 新基准仍差 14s
        assertFalse(
            DurationGuardPolicy.lateBaselineRescuesStream(
                streamDurMs = 230_000L,
                staleBaselineMs = 220_000L,
                freshBaselineMs = 244_000L,
            ),
        )
        // 起风了 312s 相对新校准 321s 差 8s 仍超 5s
        assertFalse(
            DurationGuardPolicy.lateBaselineRescuesStream(
                streamDurMs = 312_000L,
                staleBaselineMs = 257_000L,
                freshBaselineMs = 321_000L,
            ),
        )
    }

    @Test
    fun `没有新基准或基准未变化时不得放行`() {
        assertFalse(
            DurationGuardPolicy.lateBaselineRescuesStream(244_000L, 220_000L, null),
        )
        assertFalse(
            DurationGuardPolicy.lateBaselineRescuesStream(244_000L, 220_000L, 220_000L),
        )
    }

    @Test
    fun `新基准不合理或过短时不得放行`() {
        assertFalse(
            DurationGuardPolicy.lateBaselineRescuesStream(244_000L, 220_000L, 35_000L),
        )
    }

    @Test
    fun `校准等待必须是有界的短等待_不得把剔除路径拖长`() {
        assertTrue(DurationGuardPolicy.CALIBRATION_WAIT_BEFORE_REJECT_MS > 0L)
        assertTrue(
            "等待上限不得接近校验超时（应 ≤2s）",
            DurationGuardPolicy.CALIBRATION_WAIT_BEFORE_REJECT_MS <= 2_000L,
        )
    }
}
