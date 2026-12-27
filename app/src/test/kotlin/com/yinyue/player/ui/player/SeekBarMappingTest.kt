package com.yinyue.player.ui.player

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 疑点7 回归测试（2026-11-28 第 1 轮冒烟）：拖尾 seekbar 点击映射偏差。
 *
 * 根因（material3 1.3.0 aar 字节码实证）：M3 Slider 点击/拖动值映射带拇指行程内缩——
 * SliderState.dispatchRawDelta 把 rawOffset clamp 到 [thumbWidth/2, totalWidth-thumbWidth/2]
 * 再线性映射到 valueRange，即 值 = (x-thumbR)/(w-2·thumbR)。冒烟实测：node bounds [116,964]
 * 的 95% 坐标（x=921）点击后落点 ≈99%（三曲 221-326s 一致：距曲尾 2-3s）。
 * 修复：PlayerScreen 换 LinearSeekSlider，映射走 [seekBarFraction] 全节点 bounds 线性——
 * 本测试钉住映射口径与冒烟坐标形态逐位对应。
 */
class SeekBarMappingTest {

    /** 冒烟实测形态：节点 bounds [116,964]（宽 848），点击 95% 坐标 x=921 */
    @Test
    fun `冒烟95百分比坐标x921映射为95百分比进度（不再拇指内缩偏尾部）`() {
        val nodeLeft = 116f
        val nodeWidth = 848f
        val fraction = seekBarFraction(921f - nodeLeft, nodeWidth)
        // (921-116)/848 = 0.94929...；旧 M3 内缩映射会给出 ≈0.99+（thumbWidth=20dp 时）
        assertEquals(0.94929f, fraction, 0.0005f)
    }

    /** 中点点击：50% 坐标 → 50% 进度（线性映射的中点不变量） */
    @Test
    fun `中点坐标映射中点进度`() {
        assertEquals(0.5f, seekBarFraction(424f, 848f), 1e-6f)
    }

    /** 边界：左端 → 0，右端 → 1（不因内缩把右端映射截短到 0.99） */
    @Test
    fun `两端坐标映射端点进度`() {
        assertEquals(0f, seekBarFraction(0f, 848f), 1e-6f)
        assertEquals(1f, seekBarFraction(848f, 848f), 1e-6f)
    }

    /** 越界点击 clamp 到 [0,1]（M3 也有同语义） */
    @Test
    fun `越界坐标clamp到区间内`() {
        assertEquals(0f, seekBarFraction(-20f, 848f), 1e-6f)
        assertEquals(1f, seekBarFraction(900f, 848f), 1e-6f)
    }

    /** 零宽/未布局（onSizeChanged 尚未回报）不产生 NaN */
    @Test
    fun `零宽节点安全返回0`() {
        assertEquals(0f, seekBarFraction(100f, 0f), 1e-6f)
        assertEquals(0f, seekBarFraction(100f, -1f), 1e-6f)
    }

    /**
     * 对照组（钉住旧缺陷的形状）：同一点击坐标在旧 M3 内缩映射下的值显著偏尾。
     * thumbWidth=20dp、密度 2.625（模拟器 420dpi）→ thumbR=26.25px、内容宽=848-2×8dp=806px：
     * 点击节点 95% 坐标（节点内 x=805，含 8dp padding → 内容内 x=783.75）
     * 旧映射值 = (783.75-26.25)/(806-52.5) ≈ 1.0056 → clamp 1.0。
     * 该对照保证"换映射"不是无据重构——旧口径确会走到 1.0（曲尾），与本轮冒烟实测一致。
     */
    @Test
    fun `对照旧M3内缩映射同点击会到曲尾（根因形状钉住）`() {
        val nodeWidth = 848f
        val density = 2.625f
        val padding = 8f * density
        val thumbR = 10f * density
        val contentWidth = nodeWidth - 2 * padding
        val tapLocal = 0.95f * nodeWidth // 节点内 95% 坐标 = 805.6px
        val inContent = tapLocal - padding // 内容内坐标 = 784.35px
        val oldM3Value = ((inContent - thumbR) / (contentWidth - 2 * thumbR)).coerceIn(0f, 1f)
        assertEquals(1f, oldM3Value, 0.01f) // 旧映射 → ≈曲尾（冒烟实测 ≈99%）
        val newValue = seekBarFraction(tapLocal, nodeWidth)
        assertEquals(0.95f, newValue, 0.001f) // 新映射 → 95%
    }
}
