package com.yinyue.player.domain.play

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 解析窗口与脚本合法耗时覆盖（第 2 类「大部分触发 B 站兜底」最后一环，2026-12-05）。
 *
 * 5554 r20 实锤：6 条候选在 13s 整同时被判超时（`Timed out waiting for 13000 ms`、
 * `tried=0/6`），随后落 B 站兜底；而同一时刻 DNS 刚从 `terrno=62` 恢复，
 * 脚本的串行兜底链本该在 ~13.2s 出结果。根因是 `resolveOnce` 窗口只覆盖了
 * "首批 3 条并发各 8s"，没覆盖"首批全失败后串行兜底再 8s"。
 *
 * 这里钉住两个不变量，防止以后再把窗口改回「与脚本内部超时同值」：
 *  - 单链解析窗口必须覆盖脚本合法耗时上限（首批 8s + 串行 8s + 预检 4s = 20s）；
 *  - 在途收尾窗必须覆盖「竞速 + 慢轮 + 单链剩余时间」，不能先于工作本身到期。
 */
class ResolveBudgetCoverageTest {

    /** 1010 手机版单链合法耗时上限：8s 首批 + 8s 串行兜底 + 4s 预检 */
    private val scriptLegalCostMs = 20_000L

    @Test
    fun `单链解析窗口必须覆盖脚本合法耗时上限`() {
        assertTrue(
            "resolveOnce 窗口 ${MusicUrlResolver.RESOLVE_OVERALL_BUDGET_MS}ms 必须 ≥ 脚本合法耗时 " +
                "${scriptLegalCostMs}ms，否则会在脚本换好链前一瞬取消整条链",
            MusicUrlResolver.RESOLVE_OVERALL_BUDGET_MS >= scriptLegalCostMs,
        )
    }

    @Test
    fun `在途收尾窗必须覆盖竞速慢轮之后的剩余脚本时间`() {
        val raceAndSlowMs = PlaybackCoordinator.FAST_RACE_BUDGET_MS +
            PlaybackCoordinator.SLOW_RESOLVE_BUDGET_MS
        val remaining = scriptLegalCostMs - raceAndSlowMs
        assertTrue(
            "收尾窗 ${PlaybackCoordinator.INFLIGHT_SETTLE_MS}ms 必须 ≥ 竞速+慢轮后剩余 " +
                "${remaining}ms（竞速 ${PlaybackCoordinator.FAST_RACE_BUDGET_MS} + " +
                "慢轮 ${PlaybackCoordinator.SLOW_RESOLVE_BUDGET_MS}）",
            PlaybackCoordinator.INFLIGHT_SETTLE_MS >= remaining,
        )
    }

    @Test
    fun `脚本请求超时必须大于单链窗口_否则晚到结果无法登记`() {
        assertTrue(
            "脚本请求上限 ${MusicUrlResolver.SCRIPT_REQUEST_TIMEOUT_MS}ms 必须 > 单链窗口 " +
                "${MusicUrlResolver.RESOLVE_OVERALL_BUDGET_MS}ms，否则编排放弃等待时脚本侧" +
                "也被同一时刻掐断，lateResults 永远拿不到晚到结果",
            MusicUrlResolver.SCRIPT_REQUEST_TIMEOUT_MS > MusicUrlResolver.RESOLVE_OVERALL_BUDGET_MS,
        )
    }
}
