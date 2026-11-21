package com.yinyue.player.domain.play

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 真机 2026-11-20 实锤两缺陷的纯函数回归：
 * ① 起播时长校验基准过期——九张机命中 244s 校验却用 220s；大鱼命中 317s 校验用 295s，
 *   313s 流本应一次通过（差 4s）却被冤枉剔除 → 整轮重试。校验时刻现读会话表（live）优先。
 * ② 时长剔除的链不记仇——kw 205s 剪辑版元数据谎报骗过候选窗口，每次竞速都赢，
 *   每次起播白放 1.5-2s 再被踢 = 用户实测"链接跳几次、时长变几次"。
 */
class DurationGuardTest {

    @Test
    fun `校准晚到的 live 基准优先于捕获快照`() {
        // 大鱼真机案例：捕获 295s（过期），校准 317s 已落会话表
        val picked = PlaybackCoordinator.pickCheckBaseline(captured = 295_000L, live = 317_000L)
        assertEquals(317_000L, picked)
    }

    @Test
    fun `live 为空时回退捕获快照`() {
        assertEquals(220_000L, PlaybackCoordinator.pickCheckBaseline(captured = 220_000L, live = null))
    }

    @Test
    fun `两者皆空则跳过校验`() {
        assertNull(PlaybackCoordinator.pickCheckBaseline(captured = null, live = null))
    }

    @Test
    fun `live 与 captured 相同也稳定返回`() {
        assertEquals(244_000L, PlaybackCoordinator.pickCheckBaseline(captured = 244_000L, live = 244_000L))
    }

    @Test
    fun `时长剔除的链不再进候选`() {
        val cands = listOf(101L, 102L, 103L, 104L)
        val pruned = PlaybackCoordinator.pruneDurationRejected(cands, setOf(102L)) { it.toLong() }
        assertEquals(listOf(101L, 103L, 104L), pruned)
    }

    @Test
    fun `剔除集为空时不做任何过滤`() {
        val cands = listOf(1L, 2L, 3L)
        assertEquals(cands, PlaybackCoordinator.pruneDurationRejected(cands, emptySet()) { it.toLong() })
    }

    @Test
    fun `全部被剔除则候选清空（宁缺毋滥走慢轮与兜底）`() {
        val pruned = PlaybackCoordinator.pruneDurationRejected(listOf(7L, 8L), setOf(7L, 8L)) { it.toLong() }
        assertEquals(emptyList<Long>(), pruned)
    }
}
