package com.yinyue.player.domain.play

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 预热模式慢轮轮次上限（2026-12-21 真机日志实锤）。
 *
 * 预热命中时每轮只取「首条可播」试一条（试过即记入 tried 自然收敛），不是旧口径
 * 「一轮里串行试完全部可播链」。旧上限 3 轮在《起风了》现场是临界：慢轮要先剔
 * kw 311s + kg 65s 两条坏链才拿到 257s 正确源。池子更大时会被截断 → 放宽到 8 轮。
 * 预热结果已在内存里，多几轮几乎零成本（每轮毫秒级）。
 */
class SlowRoundCapTest {

    @Test
    fun `预热模式轮次上限放宽到 8 非预热维持旧口径 3`() {
        assertEquals(8, PlaybackCoordinator.slowRoundLimit(warmMode = true))
        assertEquals(3, PlaybackCoordinator.slowRoundLimit(warmMode = false))
    }

    @Test
    fun `预热模式上限必须覆盖起风了现场的两条坏链再拿到正确源`() {
        // 现场：慢轮 #1 拿到 kw 311s 被剔、#2 拿到 kg 65s 被剔、#3 才拿到 257s 正确源。
        // 3 轮刚好够但无余量（再来一条坏链就截断）→ 上限必须显著大于 3。
        assertTrue(
            "预热模式轮次上限必须 > 3（现场临界值）",
            PlaybackCoordinator.slowRoundLimit(true) > 3,
        )
    }

    @Test
    fun `非预热模式轮次上限不得被放宽（预算纪律不变）`() {
        assertEquals(
            "未预热时慢轮是并行全量检测（一轮能覆盖多条），轮次上限必须维持旧口径 3",
            3,
            PlaybackCoordinator.slowRoundLimit(false),
        )
    }
}
