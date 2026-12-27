package com.yinyue.player.domain.play

import android.content.Context
import com.yinyue.player.data.db.entity.AudioLink
import com.yinyue.player.data.db.entity.MusicEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch


/**
 * 音源解析编排 module（候选 1 第 2 步）：
 * 把「快速竞速 / 慢速补试」的调用编排从 PlaybackCoordinator 收进来，
 * 对外只暴露两个意图接口，PlaybackCoordinator 不再直接碰 [MusicUrlResolver] 的两种竞速入口。
 *
 * interface 只回答「有没有可播源、按什么顺序试」；
 * 解析、探测、锁链、EXPIRED 写入等实现细节仍在 resolver 内部。
 */
object SourceResolution {

    /** 一次「链接 → 可播直链」的尝试结果 */
    data class Attempt(val link: AudioLink, val resolved: MusicUrlResolver.Resolved)

    /** 慢速补试结果：本轮可播列表 + 已出结论（含失败）的链接 id */
    data class SlowOutcome(val playable: List<Attempt>, val finished: Set<Long>)

    /** 快速竞速：并行解析+探测，取最先可播；无则 null */
    suspend fun fastRace(
        context: Context,
        links: List<AudioLink>,
        music: MusicEntity?,
        budgetMs: Long = PlaybackCoordinator.FAST_RACE_BUDGET_MS,
        batchSize: Int = PlaybackCoordinator.MAX_REMOTE_ATTEMPTS,
    ): Attempt? {
        val winner = MusicUrlResolver.get(context).resolveFirstPlayable(links, music, batchSize, budgetMs)
            ?: return null
        return Attempt(winner.first, winner.second)
    }

    /**
     * 快速竞速（带亚军，根因④修复 2026-11-21）：并行解析+探测，按就绪顺序返回最多
     * [maxResults] 条已解析可播链。冠军被起播时长校验剔除后，亚军**就地接播**——
     * 连切模式（用户 3s 内连续切歌）砍掉慢轮/抖动重试，没有亚军就没有任何救场路径，
     * "全部候选失败" 1 秒判死 → 兜底/autoSkip（kw 89s 片段骗过元数据、九张机跳歌实锤）。
     */
    suspend fun fastRaceRanked(
        context: Context,
        links: List<AudioLink>,
        music: MusicEntity?,
        budgetMs: Long = PlaybackCoordinator.FAST_RACE_BUDGET_MS,
        batchSize: Int = PlaybackCoordinator.MAX_REMOTE_ATTEMPTS,
        maxResults: Int = 3,
    ): List<Attempt> =
        MusicUrlResolver.get(context)
            .resolveRankedPlayable(links, music, batchSize, budgetMs, maxResults)
            .map { Attempt(it.first, it.second) }

    /** 慢速补试：并行全量检测，按就绪先后返回可播列表 */
    suspend fun slowRace(
        context: Context,
        links: List<AudioLink>,
        music: MusicEntity?,
        budgetMs: Long = PlaybackCoordinator.SLOW_RESOLVE_BUDGET_MS,
    ): SlowOutcome {
        val race = MusicUrlResolver.get(context).resolveAllPlayable(links, music, budgetMs)
        return SlowOutcome(
            playable = race.winners.map { Attempt(it.first, it.second) },
            finished = race.finished,
        )
    }

    /**
     * 慢轮「首条可播即返回」（2026-12-20 真机日志实锤：预热命中了也没省下时间）。
     *
     * `resolveAllPlayable` 的 `maxResults = Int.MAX_VALUE` 语义是「等全部候选落定或预算
     * 耗尽」——实测 23:39:18 已打印「慢轮接入提前预热」，23:39:21.558 仍等满 3420ms 才
     * 拿到 4 条可播（3 条排在后面全是超时失败），起播仍 4876ms。预热的意义是让结果**已经
     * 在那儿**，所以这里改成：按就绪顺序流式收，**第一条可播立即返回**（与
     * [awaitFirstPlayable] 同口径），后面的链仍在后台跑完并落晚到缓存，供下一轮/亚军复用。
     *
     * @param abortIfSettled 可选提前收手条件（2026-12-21 设备实锤）：慢轮等待期间
     *   本链已启动的冠军流可能已经 READY（顺序切歌#2 冠军首包 5.6s、慢轮白等 2s →
     *   起播 6573ms 超预算）。该回调返回 true 时立即返回 null，上层不再换源。
     * @return 首条可播；预算内一条都没有则 null
     */
    suspend fun slowRaceFirstPlayable(
        context: Context,
        links: List<AudioLink>,
        music: MusicEntity?,
        budgetMs: Long,
        abortIfSettled: (() -> Boolean)? = null,
    ): Attempt? {
        if (links.isEmpty() || budgetMs <= 0) return null
        val deferred = kotlinx.coroutines.CompletableDeferred<List<Pair<AudioLink, MusicUrlResolver.Resolved>>>()
        val worker = CoroutineScope(SupervisorJob() + RaceDispatch.resolveWork).launch {
            val ranked = runCatching {
                MusicUrlResolver.get(context).resolveRankedPlayable(
                    links,
                    music,
                    batchSize = links.size,
                    budgetMs = budgetMs,
                    maxResults = 1,
                    postWinnerGraceMs = 0L,
                )
            }.getOrDefault(emptyList())
            deferred.complete(ranked)
        }
        val deadline = System.currentTimeMillis() + budgetMs
        try {
            while (System.currentTimeMillis() < deadline) {
                if (deferred.isCompleted) break
                if (abortIfSettled?.invoke() == true) return null
                kotlinx.coroutines.delay(200L)
            }
            if (!deferred.isCompleted) return null
            return deferred.await().firstOrNull()?.let { Attempt(it.first, it.second) }
        } finally {
            worker.cancel()
        }
    }


    /**
     * 慢轮提前预热（2026-12-20 真机日志实锤，5s 静音里的 2.4s 串行段）：
     *
     * 旧编排是「快速竞速失败 → 才启动慢轮」两段串行。以《起风了》22:09:33 那轮为例：
     * 竞速 1.1s（冠军 kg 65s 被剔除）→ 亚军 kw 312s/325s 再剔除（各 ~1s）→ 慢轮 2.4s
     * → 起播校验 0.3s = 5.2s，其中慢轮的 2.4s 完全是白等。
     *
     * 现在在快速竞速**开始时**就把剩余候选丢进后台解析（复用 resolver 的在途去重，
     * 每链只发一次请求），慢轮真正需要时直接 join 已有结果：正常命中正确流时直接
     * 取消预热（不增加常规起播耗时），只有竞速链路被时长校验剔除时才用得上。
     *
     * 工作跑在 [RaceDispatch.resolveWork] 上（不是 orchestration 2 线程池，也不占共享
     * IO 池），保证不与竞速收集端争线程。
     *
     * @return 预热句柄；[WarmHandle.cancel] 可在不需要时提前取消
     */
    fun prewarmSlowRound(
        context: Context,
        musicId: Long,
        links: List<AudioLink>,
        music: MusicEntity?,
    ): WarmHandle {
        if (links.isEmpty()) return WarmHandle(null)
        val resolver = MusicUrlResolver.get(context)
        val scope = CoroutineScope(SupervisorJob() + RaceDispatch.resolveWork)
        // 并行启动所有候选（不是串行 for 循环）：慢轮是"并行全量检测"，预热必须与之一致，
        // 否则排在候选池尾部的正确源要等前面每条的 8s 超时跑完才会被发起。
        // resolver.resolve 内部按 linkId 做在途去重，竞速侧的同一链请求会直接 join 这里。
        val job = scope.launch {
            for (link in links) {
                launch {
                    runCatching { resolver.resolve(link, music) }
                }
            }
        }
        warmJobs.put(musicId, job)?.cancel()
        return WarmHandle(job)
    }

    /** 预热句柄：慢轮接入时不必等待，正常命中时取消即可 */
    class WarmHandle(private val job: Job?) {
        fun cancel() {
            runCatching { job?.cancel() }
        }
    }

    private val warmJobs = java.util.concurrent.ConcurrentHashMap<Long, Job>()

    /** 本歌起播成功：取消其剩余候选预热（与 cancelInFlightForMusic 同口径） */
    fun cancelWarmForMusic(musicId: Long) {
        warmJobs.remove(musicId)?.cancel()
    }

    /** 换歌/新起播请求：取消其它歌曲的预热，避免占用脚本引擎 */
    fun cancelWarmExceptMusic(keepMusicId: Long) {
        val it = warmJobs.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            if (entry.key != keepMusicId) {
                it.remove()
                entry.value.cancel()
            }
        }
    }

    /**
     * 是否仍有在途解析（第 2 类配套，2026-12-05 三 AVD 实锤）：
     * 1010 手机版脚本单次解析 4.3–4.6s，而竞速/慢轮窗口只有 1.6–2.7s。旧编排在窗口
     * 到期时直接判"无可播"→ 兜底；现在工作本身还在跑，编排侧据此再给一个有界收尾窗，
     * 把"脚本真的能出源、只是慢"的情况救回来，而不是落到 B 站。
     */
    fun hasInFlightResolves(context: Context, links: List<AudioLink>): Boolean =
        MusicUrlResolver.get(context).hasInFlightResolves(links)
    /**
     * 慢轮已无可播时，等待在途解析的**首条可播**（2026-12-05 三 AVD 第三轮实锤）：
     *
     * 5556 现场：竞速 1.65s + 慢轮 2.8s 都短于脚本单链 8s 超时，两轮都是 winners=0；
     * 随后在途收尾窗（5.5s）内 4 条链全部落定失败，才轮到零尝试救场——但救场只给
     * 1.6s 竞速窗，mg 恰好在 1.1s 才可播，其余平台仍超时，最终起播 11.9s。
     *
     * 收尾窗只需要等**第一条**可播：一旦有结果立即接播，不再等全部 4 条链落定。
     */
    suspend fun awaitFirstPlayable(
        context: Context,
        links: List<AudioLink>,
        music: MusicEntity?,
        budgetMs: Long,
    ): Attempt? {
        if (links.isEmpty() || budgetMs <= 0) return null
        val resolver = MusicUrlResolver.get(context)
        val ready = kotlinx.coroutines.CompletableDeferred<Attempt?>()
        // 工作跑在独立 scope：本函数返回/超时只停止等待，已发出的脚本请求继续跑完并落
        // lateResults，下一轮（救场竞速/重试）直接命中，不会"每轮重发再超时"。
        val workerScope = CoroutineScope(SupervisorJob() + RaceDispatch.resolveWork)
        // 全部候选都失败时也必须立刻收场（2026-12-05 严格冒烟 r20 实锤）：旧实现只在
        // 拿到可播链时 complete，全部失败时 ready 永不完成 → 收尾窗固定等满上限，
        // 把本该立即进行的兜底/救场硬拖后十几秒。现在每条候选收口都递减计数，最后一条
        // 落定时以 null 收场，窗口立即返回。
        val pending = java.util.concurrent.atomic.AtomicInteger(links.size)
        links.forEach { link ->
            workerScope.launch {
                try {
                    val resolved = runCatching { resolver.resolve(link, music) }.getOrNull()
                    if (resolved != null) {
                        val ok = resolved.probed || MusicUrlResolver.probeAlive(
                            resolved.url, link.durationMs ?: music?.durationMs, resolved.quality,
                        )
                        if (ok) ready.complete(Attempt(link, resolved))
                    }
                } finally {
                    if (pending.decrementAndGet() <= 0) ready.complete(null)
                }
            }
        }
        return try {
            kotlinx.coroutines.withTimeoutOrNull(budgetMs) { ready.await() }
        } finally {
            workerScope.coroutineContext[Job]?.cancelChildren()
        }
    }

    /** 单链解析（手动切源用） */
    suspend fun resolveOne(
        context: Context,
        link: AudioLink,
        music: MusicEntity?,
    ): MusicUrlResolver.Resolved? = MusicUrlResolver.get(context).resolve(link, music)

}
