package com.yinyue.player.domain.play

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import java.util.concurrent.Executors

/**
 * 竞速编排专用调度器（RC2 归因修复，第 3 轮冒烟 race#47 3772ms 实锤，2026-11-22）：
 *
 * 归因取证（step4d.log 07:22:39-43）：race#47 的收集端由 RaceCollector 硬顶约束，
 * 预算 1600ms 内已返回；但竞速结束后的续体（race#N 日志、结果投递）要回到调用方
 * PlaybackCoordinator 的 scope=Dispatchers.IO——设备级 DNS 全断窗口（res_nsend
 * terrno=110 风暴）里共享 IO 池被阻塞的脚本取链/探测/CDN 连接占满（07:22:40-41
 * app pid 5132 零日志行 = 全部 IO 线程阻塞），续体排队 ~2.2s 才落地 → race#N
 * 墙钟 3772ms 字面违规。竞速本身没超预算，是被调度器饿的。
 *
 * 结构修复：竞速编排（collectRace 调用 + race#N/slowrace#N 墙钟日志 + 结果返回）
 * 跑在独立 2 线程池上——该池不承载任何阻塞网络调用，DNS 风暴期也永远有空线程，
 * 竞速墙钟回到 ≤预算+ε。卡死的子任务仍在共享 IO（RaceCollector workerScope 不变），
 * 不与编排争抢；2 线程足以覆盖「收集端 + 一次并发的复核竞速」。
 */
object RaceDispatch {
    private val executor = Executors.newFixedThreadPool(2) { runnable ->
        Thread(runnable, "YY-RaceCtl").apply { isDaemon = true }
    }

    /** 竞速编排/收集/墙钟测量专用调度器（进程级单例，daemon 线程随进程退出） */
    val orchestration: CoroutineDispatcher = executor.asCoroutineDispatcher()

    private val resolveExecutor = Executors.newFixedThreadPool(4) { runnable ->
        Thread(runnable, "YY-ResolveWork").apply { isDaemon = true }
    }

    /**
     * 在途脚本解析专用调度器（2026-12-05 三 AVD 实锤配套）：
     *
     * 在途解析复用的工作要跑 4–8.5s（脚本 musicUrl 实测耗时），若放在共享
     * Dispatchers.IO 上，会和竞速 worker、探测、CDN 连接抢同一批线程——
     * 设备回归 `concurrentRaceOrchestrationsDoNotBlockEachOther` 实测被挤到
     * 预算内出不了结果（[null, r2]）。解析工作是"慢但必须跑完"的长任务，
     * 单独 4 线程承载，IO 池只负责短平快的探测/HTTP。
     */
    val resolveWork: CoroutineDispatcher = resolveExecutor.asCoroutineDispatcher()
}
