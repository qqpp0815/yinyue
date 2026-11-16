package com.yinyue.player.domain.play

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 标准时长查找表的合理性校验（2026-11-17 模拟器实测"起风了命中 35s"）：
 * 官方搜索混有试听版/花絮/预告，35s 之类假命中污染查找表 → 候选窗口按 35s 过滤 →
 * 正常 4 分多版本全军覆没 → 只剩 B 站兜底（"切歌后放 1 秒重新改链接放"同族现象）。
 * 歌曲标准时长必须落在 [60s, 15min]。
 */
class StandardDurationResolverTest {

    @Test
    fun `试听版与花絮的短时长不可信`() {
        assertFalse(StandardDurationResolver.isPlausibleDuration(35_000L)) // 起风了实测污染值
        assertFalse(StandardDurationResolver.isPlausibleDuration(30_001L))
        assertFalse(StandardDurationResolver.isPlausibleDuration(59_999L))
        assertFalse(StandardDurationResolver.isPlausibleDuration(0L))
        assertFalse(StandardDurationResolver.isPlausibleDuration(-1L))
    }

    @Test
    fun `正常歌曲时长可信`() {
        assertTrue(StandardDurationResolver.isPlausibleDuration(60_000L)) // 1 分钟下限
        assertTrue(StandardDurationResolver.isPlausibleDuration(173_000L)) // 红昭愿
        assertTrue(StandardDurationResolver.isPlausibleDuration(276_000L)) // 山水之间
        assertTrue(StandardDurationResolver.isPlausibleDuration(900_000L)) // 15 分钟上限
    }

    @Test
    fun `超长条目不可信（电台混剪串烧）`() {
        assertFalse(StandardDurationResolver.isPlausibleDuration(900_001L))
        assertFalse(StandardDurationResolver.isPlausibleDuration(3_600_000L))
    }
}
