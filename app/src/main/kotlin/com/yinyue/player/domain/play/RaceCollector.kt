package com.yinyue.player.domain.play

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 预算硬闸竞速收集器（第 1 轮冒烟 J 实锤 RC2，2026-11-22）：
 *
 * 旧实现把「子任务 launch + 结果收集」包在同一个 `withTimeoutOrNull(budgetMs) { coroutineScope { … } }`
 * 里——超时只会**取消**子协程，而取消是协作式的：卡在不可取消阻塞调用里的子任务
 * （脚本取链 `withContext(Dispatchers.IO) { LxHttp.request… }`、官方 API 搜索的阻塞 OkHttp）
 * 只有等内部超时自然返回才算"完成"，而 `coroutineScope` 必须等全部子任务完成才肯返回
 * → 竞速墙钟时间 = 卡死子任务的完成时刻（冒烟实锤 race#44 7693ms、J 场景 9346ms，
 * 都远超 1600ms 预算）→ 全局预算被竞速本身吃光 → 慢轮跳过 → 兜底门禁死锁 → 跳歌。
 *
 * 结构修复：子任务跑在**独立 scope**（SupervisorJob + IO，与收集端解耦），收集端只在
 * budgetMs 预算内收结果，超时立即带着已到手的结果返回；退出时对子任务 cancelChildren
 * （异步取消，不 join——卡死子任务由其内部超时自行了结，绝不拖住收集端）。
 *
 * 冠军/亚军语义保持旧口径：第一条结果无宽限上限（预算兜底），其后最多等
 * [postFirstGraceMs]（亚军解析通常与冠军几乎同时完成）；收满 [maxResults]、
 * 通道关闭（全部子任务出结论）或任一等待超时即收场。
 */
object RaceCollector {

    /** 子任务向收集端提交结果的入口（线程安全、非挂起；通道关闭后提交被静默丢弃） */
    class Sink<T> internal constructor(private val channel: Channel<T>) {
        /** 提交一条结果；通道已关闭（收场中）时返回 false 并丢弃 */
        fun emit(item: T): Boolean = channel.trySend(item).isSuccess

        /** 全部子任务已出结论时关闭通道：收集端立即收场，不把预算等满 */
        fun close(): Boolean = runCatching { channel.close() }.isSuccess
    }

    /**
     * 并行竞速收集：[spawnWorkers] 在独立 scope 里启动子任务（自己 launch），
     * 通过 [Sink] 提交结果；收集端受 [budgetMs] 硬约束，返回按就绪顺序排列的已收结果。
     *
     * @param postFirstGraceMs 第一条结果落地后，给后续结果的宽限（0 = 一直收到关闭/超时）
     */
    suspend fun <T> collectRace(
        budgetMs: Long,
        maxResults: Int = Int.MAX_VALUE,
        postFirstGraceMs: Long = 0L,
        spawnWorkers: (workerScope: CoroutineScope, sink: Sink<T>) -> Unit,
    ): List<T> {
        if (budgetMs <= 0L || maxResults <= 0) return emptyList()
        val channel = Channel<T>(Channel.UNLIMITED)
        // 子任务专用 scope：与收集端解耦——收集端超时不等子任务完成（见类注释）
        val workerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            spawnWorkers(workerScope, Sink(channel))
            val collected = ArrayList<T>(minOf(maxResults, 8))
            withTimeoutOrNull(budgetMs) {
                var firstAt = -1L
                while (collected.size < maxResults) {
                    val item = if (firstAt < 0L || postFirstGraceMs <= 0L) {
                        channel.receiveCatching().getOrNull()
                    } else {
                        val grace = postFirstGraceMs - (System.currentTimeMillis() - firstAt)
                        if (grace <= 0L) {
                            null
                        } else {
                            withTimeoutOrNull(grace) { channel.receiveCatching().getOrNull() } ?: break
                        }
                    }
                    if (item == null) break // 通道关闭（全部子任务出结论）或预算/宽限到期
                    if (firstAt < 0L) firstAt = System.currentTimeMillis()
                    collected.add(item)
                }
            }
            return collected
        } finally {
            // 异步取消子任务：不 join，卡死的子任务由内部超时自行了结，绝不拖住收集端
            workerScope.coroutineContext.cancelChildren()
        }
    }
}
