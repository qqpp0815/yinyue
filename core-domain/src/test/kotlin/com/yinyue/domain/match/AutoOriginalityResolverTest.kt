package com.yinyue.domain.match

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 原唱自动裁决测试（2026-11-02 收紧）：
 * 只有跨平台投票（>=2 平台）才裁决；单平台/票数不足返回 null（调用方保持 PENDING，
 * 绝不武断判 SUSPECT_COVER——单平台组内众数往往就是翻唱者，旧实现把原唱裁掉）。
 */
class AutoOriginalityResolverTest {

    private fun sig(key: String, platform: String, q: Int = 2, dur: Long? = null) =
        AutoOriginalityResolver.Signal(key, platform, q, dur)

    @Test
    fun `主流歌手票数唯一且跨平台 直接取 不看音质`() {
        val votes = mapOf("梁静茹" to 2, "某某翻唱" to 1)
        val signals = listOf(
            sig("某某翻唱", "kw", q = 4), // 翻唱音质更高也不能翻盘
            sig("梁静茹", "wy", q = 2),
            sig("梁静茹", "kg", q = 2),
        )
        assertEquals("梁静茹", AutoOriginalityResolver.resolveOriginal(votes, signals))
    }

    @Test
    fun `单平台票数不足 返回null 保持PENDING 不武断`() {
        // 单平台：kw 返回 3 条都指向同一歌手（平台去重后 1 票），另 1 条是他人翻唱
        // 旧实现直接采信组内众数；新实现票数<2 → null（保持 PENDING，不误判）
        val votes = mapOf("周深" to 1, "路人" to 1)
        val signals = listOf(
            sig("周深", "kw", q = 4, dur = 240_000),
            sig("周深", "kw", q = 3, dur = 240_000),
            sig("路人", "kw", q = 2, dur = 30_000),
        )
        assertNull(AutoOriginalityResolver.resolveOriginal(votes, signals))
    }

    @Test
    fun `平票且各只有单平台 返回null 保持PENDING`() {
        val votes = mapOf("a" to 1, "b" to 1)
        val signals = listOf(
            sig("a", "wy", q = 4),
            sig("b", "kg", q = 2),
        )
        assertNull(AutoOriginalityResolver.resolveOriginal(votes, signals))
    }

    @Test
    fun `平票但a跨平台2票 用最高音质档决出`() {
        val votes = mapOf("a" to 2, "b" to 1)
        val signals = listOf(
            sig("a", "wy", q = 4),
            sig("a", "kw", q = 3),
            sig("b", "kg", q = 2),
        )
        assertEquals("a", AutoOriginalityResolver.resolveOriginal(votes, signals))
    }

    @Test
    fun `音质持平 用完整时长占比决出`() {
        val votes = mapOf("a" to 2, "b" to 2)
        val signals = listOf(
            sig("a", "wy", q = 2, dur = 240_000),
            sig("a", "kw", q = 2, dur = 240_000),
            sig("b", "kg", q = 2, dur = 30_000), // 试听片段不完整
            sig("b", "mg", q = 2, dur = 30_000),
        )
        assertEquals("a", AutoOriginalityResolver.resolveOriginal(votes, signals))
    }

    @Test
    fun `时长也持平 用平台权威度决出 wy 大于 kw`() {
        val votes = mapOf("a" to 2, "b" to 2)
        val signals = listOf(
            sig("a", "kw", q = 2, dur = 240_000),
            sig("a", "kg", q = 2, dur = 240_000),
            sig("b", "wy", q = 2, dur = 240_000),
            sig("b", "mg", q = 2, dur = 240_000),
        )
        assertEquals("b", AutoOriginalityResolver.resolveOriginal(votes, signals))
    }

    @Test
    fun `空票或无歌手 返回 null 保持 PENDING`() {
        assertNull(AutoOriginalityResolver.resolveOriginal(emptyMap(), listOf(sig("", "kw", 4))))
        assertNull(
            AutoOriginalityResolver.resolveOriginal(
                mapOf("" to 2),
                listOf(sig("", "kw", 4)),
            ),
        )
    }
}
