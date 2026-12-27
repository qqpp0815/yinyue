package com.yinyue.player.domain.play

import android.content.Context
import android.util.Log
import com.yinyue.player.data.db.AppDatabase
import com.yinyue.player.data.db.entity.AudioLink
import com.yinyue.player.data.db.entity.MusicEntity
import com.yinyue.player.data.prefs.SettingsRepository
import com.yinyue.player.data.source.SourceRegistry
import com.yinyue.player.data.source.model.QualityType
import com.yinyue.player.data.source.model.RawTrack
import com.yinyue.player.data.db.entity.UserScriptEntity
import com.yinyue.player.script.ScriptManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class MusicUrlResolver private constructor(private val context: Context) {
    private val db = AppDatabase.get(context)

    data class Resolved(
        val url: String,
        val scriptId: String,
        val scriptPriority: Int,
        val responseTimeMs: Long,
        val quality: QualityType,
        /** 是否已通过首包探测（resolveOnce 内验证过；外层竞速无需再探一次） */
        val probed: Boolean = false,
    )

    data class Combo(
        val url: String,
        val scriptId: String,
        val scriptPriority: Int,
        val quality: QualityType,
        val atMs: Long,
    )

    data class SlowRace(
        val winners: List<Pair<AudioLink, Resolved>>,
        val finished: Set<Long>,
    )

    /**
     * 在途解析复用（2026-12-05 三 AVD 真实网络实锤，第 2 类"大部分触发 B 站兜底"）：
     *
     * 1010 手机版脚本单次 `musicUrl` 实测 4.3–4.6s，而编排侧是「快速竞速 1.6s → 慢轮
     * 2.7s → 引擎救场 1.6s」三轮。旧实现每轮都重新 `resolve`：第一轮 1.6s 被竞速预算
     * 取消、第二轮从零开始 2.7s 又被取消、第三轮再从头 1.6s——**没有任何一轮能跑到
     * 4.4s**，日志就是每轮 `winners=0/8` + 满屏 `StandaloneCoroutine was cancelled`，
     * 最后只能落 B 站兜底。
     *
     * 现在解析工作跑在 resolver 自己的 [resolveScope]（SupervisorJob），竞速取消只停止
     * **等待**，不中止已发出的脚本请求；下一轮（慢轮/救场/亚军接播）直接 join 同一个
     * 在途 Deferred，4.4s 一到就拿到结果。同链并发只发一次请求，也顺带省掉重复的
     * 元数据补搜。
     */
    suspend fun resolve(link: AudioLink, music: MusicEntity? = null): Resolved? {
        while (true) {
            val existing = inFlightResolves[link.id]
            if (existing == null) break
            if (existing.isCompleted) {
                inFlightResolves.remove(link.id, existing)
                continue
            }
            return awaitShared(existing)
        }
        val deferred = resolveScope.async { resolveOnce(link, music) }
        val prev = inFlightResolves.putIfAbsent(link.id, deferred)
        if (prev != null) {
            deferred.cancel()
            return awaitShared(prev)
        }
        inFlightMusic[link.id] = link.musicId
        deferred.invokeOnCompletion {
            inFlightResolves.remove(link.id, deferred)
            inFlightMusic.remove(link.id, link.musicId)
        }
        return awaitShared(deferred)
    }

    /** 取消其它歌曲的在途解析（换歌/新起播请求取代旧链时释放脚本引擎与网络） */
    fun cancelInFlightExceptMusic(keepMusicId: Long) {
        val it = inFlightMusic.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            if (entry.value != keepMusicId) {
                it.remove()
                inFlightResolves.remove(entry.key)?.cancel()
            }
        }
    }

    /** 本歌起播成功后取消其剩余候选的在途解析，避免残留请求占用后续切歌引擎 */
    fun cancelInFlightForMusic(musicId: Long) {
        val it = inFlightMusic.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            if (entry.value == musicId) {
                it.remove()
                inFlightResolves.remove(entry.key)?.cancel()
            }
        }
    }
    /** 这些链是否还有在途解析（用于编排侧决定"再等一会儿"还是直接兜底） */
    fun hasInFlightResolves(links: List<AudioLink>): Boolean =
        links.any { inFlightResolves[it.id]?.isActive == true }

    /** 等待共享解析结果：调用方被取消（竞速预算到期）时照常抛出，工作本身继续跑 */
    private suspend fun awaitShared(deferred: Deferred<Resolved?>): Resolved? = try {
        deferred.await()
    } catch (e: kotlin.coroutines.cancellation.CancellationException) {
        if (!currentCoroutineContext().isActive) throw e
        null
    } catch (_: Exception) {
        null
    }
    private suspend fun resolveOnce(link: AudioLink, music: MusicEntity? = null): Resolved? {
        comboCache[link.id]?.let { combo ->
            if (System.currentTimeMillis() - combo.atMs < COMBO_TTL_MS && !isUrlRejected(combo.url)) {
                return Resolved(combo.url, combo.scriptId, combo.scriptPriority, 0L, combo.quality, probed = true)
            }
            comboCache.remove(link.id)
        }
        if (hasFreshLock(link)) {
            val lockedUrl = link.resolvedUrl.orEmpty()
            if (!isUrlRejected(lockedUrl)) {
                val quality = QualityType.fromLx(link.resolvedQuality.orEmpty())
                return Resolved(
                    url = lockedUrl,
                    scriptId = link.resolvedScriptId.orEmpty(),
                    scriptPriority = 0,
                    responseTimeMs = 0L,
                    quality = quality,
                    // 锁只由首包探测通过的冠军写入；命中锁即已探测，不再二次 probe
                    // （二次探测超时会把可用锁误清，导致起播重跑全量解析并耗尽预算）。
                    probed = true,
                )
            }
            // 锁指向已证时长不符的坏版本 URL（如 60s 试听版）：清锁后重新走脚本解析，
            // 由其它脚本/音质给该 link 一个正确版本，不能把整条 link 永久封死。
            runCatching { SourceHealth.clearLock(context, link.id) }
        }
        val startedAt = System.currentTimeMillis()
        val preferred = SettingsRepository.get(context).preferredQuality()
        val advertised = rawCache[link.platform]?.get(link.remoteTrackId)
            ?.qualitys?.map { it.type.lxName }?.toSet().orEmpty()
        val chain = com.yinyue.domain.match.QualityPreference.chain(preferred)
        val filtered = if (advertised.isEmpty()) chain else chain.filter { it in advertised }
        val candidates = (filtered.ifEmpty { listOf(chain.last()) })
            .let { if (it.size <= 2) it else listOf(it.first(), it.last()) }
            .map(QualityType::fromLx)
        val scriptManager = ScriptManager.get(context)
        val scripts = scriptManager.enabledScripts()
            val musicInfoJson = buildMusicInfoJsonForScripts(link, music, scripts)
        var engines = scriptManager.ensureEngines(
            scripts.map { it.id },
            budgetMs = if (scriptManager.loadedEngineIds().isEmpty()) ENGINE_LOAD_BUDGET_MS else 0L,
        )
        if (engines.isEmpty() && scripts.isNotEmpty()) {
            engines = scriptManager.ensureEngines(
                scripts.map { it.id },
                budgetMs = ENGINE_LOAD_BUDGET_MS,
            )
        }
        val deadline = System.currentTimeMillis() + RESOLVE_OVERALL_BUDGET_MS
        var attempted = false
        var timedOut = false
        // 是否拿到过"脚本正常返回但结果不可用"的明确失败结论（判失效的唯一依据）
        val explicitFailure = java.util.concurrent.atomic.AtomicBoolean(false)

        for (quality in candidates) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) {
                timedOut = true
                break
            }
            val usable = scripts.mapNotNull { script ->
                val engine = engines[script.id] ?: return@mapNotNull null
                val source = engine.initedPayload?.sources?.get(link.platform) ?: return@mapNotNull null
                if ("musicUrl" !in source.actions) return@mapNotNull null
                if (source.qualitys.isNotEmpty() && quality.lxName !in source.qualitys) return@mapNotNull null
                Triple(script, engine, source)
            }
            if (usable.isEmpty()) continue
            attempted = true
            // 失败结果也必须能被收集端看到（2026-12-05 三 AVD 真实网络实锤）：
            // 旧实现用 Channel<Resolved?> 传递"每条引擎的结论"，但 null 是**通道关闭**语义，
            // trySend(null) 直接失败 → 所有引擎都失败时收集端永远收不到消息，只能等满
            // 单链解析窗口超时。日志表现：5 个平台同时
            // "error StandaloneCoroutine was cancelled"（超时取消），竞速 1.6s 判"无可播"
            // → 慢轮/引擎重试再各等一轮 → 全局预算吃光 → 大量落到 B 站兜底。
            // 现在用显式包装传递 null（非空类型），全部引擎出结论立即返回。
            val winner = withTimeoutOrNull(minOf(RESOLVE_OVERALL_BUDGET_MS, remaining)) {
                coroutineScope {
                    val resultChannel =
                        kotlinx.coroutines.channels.Channel<EngineVerdict>(Channel.UNLIMITED)
                    val deferreds = usable.map { (script, engine, _) ->
                        async {
                            val callStartedAt = System.currentTimeMillis()
                            val url = try {
                                engine.resolveMusicUrl(
                                    source = link.platform,
                                    quality = quality.lxName,
                                    musicInfoJson = musicInfoJson,
                                    timeoutMs = SCRIPT_REQUEST_TIMEOUT_MS,
                                )
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (e: Throwable) {
                                Log.i("YY-SPEED", "resolve ${link.platform}@${script.name}: error ${e.message}")
                                null
                            }
                            // 脚本正常返回（非异常）但 URL 不可用 → 明确失败；异常/超时不算
                            if (url != null && !isPlausibleUrl(url)) explicitFailure.set(true)
                            val plausible = url?.takeIf(::isPlausibleUrl)?.let {
                                Resolved(
                                    it,
                                    script.id,
                                    script.priority,
                                    System.currentTimeMillis() - callStartedAt,
                                    quality,
                                )
                            }
                            if (plausible == null || isUrlRejected(plausible.url)) {
                                resultChannel.trySend(EngineVerdict(script.id, null))
                                return@async null
                            }
                            // 多音源并存时先验首包：旧脚本/死域名往往秒回 URL 但不可播。
                            // 若直接当首冠军会让多源起播逐个撞死链并连续超时。
                            // 首包通过 → probed 冠军；时长明显是试听片段 → 直接废弃不降级为
                            // fallback（否则 60s 试听会被当冠军播放/写锁）；其余失败/超时 → 仅作
                            // fallback，等所有引擎出结论仍无可用冠军时才沿用旧口径交起播阶段验证。
                            val expectedDur = link.durationMs ?: music?.durationMs
                            when (probeCheck(plausible.url, expectedDur, quality)) {
                                PROBE_OK ->
                                    resultChannel.trySend(EngineVerdict(script.id, plausible.copy(probed = true)))
                                PROBE_WRONG_DURATION -> {
                                    Log.i(
                                        "YY-SPEED",
                                        "探测拒绝短版本（≈试听片段）：${link.platform}@${script.name} " +
                                            "expected=${(expectedDur ?: 0) / 1000}s url=${plausible.url.take(90)}",
                                    )
                                    resultChannel.trySend(EngineVerdict(script.id, null))
                                }
                                else ->
                                    resultChannel.trySend(EngineVerdict(script.id, null, plausible))
                            }
                            plausible
                        }
                    }
                    var firstWinner: Resolved? = null
                    var firstFallback: Resolved? = null
                    var received = 0
                    while (true) {
                        val next = resultChannel.receiveCatching()
                        if (next.isClosed) break
                        received++
                        val verdict = next.getOrNull() ?: break
                        if (verdict.resolved != null) {
                            firstWinner = verdict.resolved
                            break
                        }
                        if (firstFallback == null && verdict.fallback != null) {
                            firstFallback = verdict.fallback
                        }
                        if (raceCollectorDone(firstWinner != null, received, deferreds.size, channelClosed = false)) break
                    }
                    coroutineContext.cancelChildren()
                    firstWinner ?: firstFallback
                }
            }
            if (winner != null) {
                if (winner.probed) {
                    SourceHealth.markPlayable(context, link)
                    SourceHealth.lockResolved(
                        context,
                        link.id,
                        winner.url,
                        winner.quality.lxName,
                        winner.scriptId,
                    )
                    comboCache[link.id] = Combo(
                        winner.url,
                        winner.scriptId,
                        winner.scriptPriority,
                        winner.quality,
                        System.currentTimeMillis(),
                    )
                }
                Log.i("YY-SPEED", "resolve ${link.platform}: success ${System.currentTimeMillis() - startedAt}ms")
                return winner
            }
            }
        Log.i(
            "YY-SPEED",
            "resolve ${link.platform}: failed ${System.currentTimeMillis() - startedAt}ms attempted=$attempted timedOut=$timedOut",
        )
        // 失效判定收紧（2026-12-05 三 AVD 实锤，第 2 类"大部分触发 B 站兜底"的放大器）：
        // 旧口径只要 attempted 且没吃满总预算就 markExpired，但「脚本请求超时/被竞速取消」
        // 只是**慢**，不是链接失效。5554 实测：1010 源每次 8s 超时（CDN 抖动），52 条正常
        // 链接被逐轮写成 EXPIRED，链接池 52→36→…→4，最后必然"候选 0 条 → B 站兜底"。
        // 新口径：只有拿到**明确失败结论**（脚本正常返回但 URL 非法/无源）才判失效；
        // 超时、取消、预算耗尽一律只保留健康度下降，链接继续可试。
        if (attempted && explicitFailure.get()) {
            SourceHealth.markExpired(context, link.id)
        }
        return null
    }
    /** 单引擎解析结论（失败也要能被收集端看到；null 会被 Channel 当作"关闭"丢弃） */
    internal data class EngineVerdict(
        val scriptId: String,
        val resolved: Resolved?,
        val fallback: Resolved? = null,
    )

    /**
     * 竞速收集端终止条件（纯函数，2026-12-05 三 AVD 真实网络实锤配套）：
     *
     * 旧实现用 `Channel<Resolved?>` 收集每个引擎的结论，失败时 trySend(null)——
     * 但 null 在 Channel 里是"关闭/空元素"语义，trySend 直接失败：所有引擎都失败时
     * 收集端一条消息都收不到，只能等满单链窗口超时。日志表现是
     * 5 个平台同时 "error StandaloneCoroutine was cancelled"、竞速 1.6s 判"无可播"，
     * 慢轮/引擎重试各再等一轮 → 全局预算吃光 → 大量落到 B 站兜底（用户第 2 类问题）。
     *
     * 现在用非空包装 [EngineVerdict] 传结论，终止条件必须显式区分三态：
     *  - 已拿到冠军 → 立刻收场（不等其余引擎）；
     *  - 已收到全部引擎的结论（成功或失败）→ 立刻收场（失败不能拖满预算）；
     *  - 通道关闭 → 收场。
     */


    suspend fun resolveFirstPlayable(
        links: List<AudioLink>,
        music: MusicEntity?,
        batchSize: Int = 8,
        budgetMs: Long = RESOLVE_RACE_BUDGET_MS,
    ): Pair<AudioLink, Resolved>? =
        resolveRankedPlayable(links, music, batchSize, budgetMs, maxResults = 1).firstOrNull()

    /**
     * 竞速但保留亚军（根因④修复，2026-11-21 模拟器复现实锤）：连切模式（用户 3s 内连续
     * 切歌）砍掉慢轮/抖动重试，冠军被起播时长校验剔除后唯一的救场就是竞速时就地保留的
     * 已解析已探测亚军——kw 对红昭愿返回 89s 片段（元数据谎报），起播 ~1s 被 ±5s 剔除，
     * 旧版亚军在 receive 冠军后立即 cancelChildren 被杀 → "全部候选失败" 1 秒判死 →
     * 兜底/autoSkip，即用户实测"链接跳几次、时长变几次才稳定"。
     * 收集按就绪先后排序，最多 [maxResults] 条；冠军之后最多再等 [postWinnerGraceMs]
     * 宽限（亚军解析通常与冠军几乎同时完成），收满/通道关闭/宽限到期即止。
     */
    suspend fun resolveRankedPlayable(
        links: List<AudioLink>,
        music: MusicEntity?,
        batchSize: Int = 8,
        budgetMs: Long = RESOLVE_RACE_BUDGET_MS,
        maxResults: Int = 3,
        postWinnerGraceMs: Long = 900L,
    ): List<Pair<AudioLink, Resolved>> = kotlinx.coroutines.withContext(RaceDispatch.orchestration) {
        resolveRankedPlayableOnRaceCtl(links, music, batchSize, budgetMs, maxResults, postWinnerGraceMs)
    }

    private suspend fun resolveRankedPlayableOnRaceCtl(
        links: List<AudioLink>,
        music: MusicEntity?,
        batchSize: Int,
        budgetMs: Long,
        maxResults: Int,
        postWinnerGraceMs: Long,
    ): List<Pair<AudioLink, Resolved>> {
        if (links.isEmpty() || maxResults <= 0) return emptyList()
        val batch = links.take(batchSize)
        val raceId = raceCounter.incrementAndGet()
        val raceStartedAt = System.currentTimeMillis()
        // RC2 根因修复（2026-11-22 冒烟 J 实锤）：旧实现 withTimeoutOrNull{coroutineScope{…}}
        // 超时后必须等卡死在不可取消阻塞调用里的子任务完成，竞速墙钟 9346ms ≫ 1600ms
        // 预算 → 全局预算被吃光 → 慢轮跳过 → 兜底门禁死锁 → 跳歌。改用预算硬闸收集器：
        // 子任务独立 scope，收集端只在预算内收取，退出异步取消子任务（不 join）。
        val ranked = RaceCollector.collectRace<Pair<AudioLink, Resolved>>(
            budgetMs = budgetMs,
            maxResults = maxResults,
            postFirstGraceMs = postWinnerGraceMs,
        ) { workerScope, sink ->
            val pendingCount = AtomicInteger(batch.size)
            val finishOne = {
                if (pendingCount.decrementAndGet() <= 0) {
                    runCatching { sink.close() }
                }
            }
            batch.forEach { link ->
                workerScope.launch {
                    try {
                        val resolved = try {
                            resolve(link, music)
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (_: Throwable) {
                            null
                        } ?: return@launch
                        val expectedDur = link.durationMs ?: music?.durationMs
                        val ok = resolved.probed ||
                            probeAlive(resolved.url, expectedDur, resolved.quality)
                        if (ok) {
                            sink.emit(link to resolved)
                        } else if (hasFreshLock(link)) {
                            runCatching { SourceHealth.clearLock(context, link.id) }
                        }
                    } finally {
                        finishOne()
                    }
                }
            }
        }
        Log.i(
            "YY-PROBE",
            "race#$raceId ${System.currentTimeMillis() - raceStartedAt}ms " +
                "winner=${ranked.firstOrNull()?.first?.platform ?: "none"} runners=${ranked.size - 1}",
        )
        return ranked
    }

    suspend fun resolveAllPlayable(
        links: List<AudioLink>,
        music: MusicEntity?,
        budgetMs: Long,
    ): SlowRace = kotlinx.coroutines.withContext(RaceDispatch.orchestration) {
        resolveAllPlayableOnRaceCtl(links, music, budgetMs)
    }

    private suspend fun resolveAllPlayableOnRaceCtl(
        links: List<AudioLink>,
        music: MusicEntity?,
        budgetMs: Long,
    ): SlowRace {
        if (links.isEmpty()) return SlowRace(emptyList(), emptySet())
        val raceId = raceCounter.incrementAndGet()
        val raceStartedAt = System.currentTimeMillis()
        val finished = java.util.Collections.newSetFromMap(ConcurrentHashMap<Long, Boolean>())
        // RC2 同口径（2026-11-22）：慢轮检测同样不得被卡死子任务拖过预算——旧实现
        // awaitAll + coroutineScope 在超时后仍等子任务完成，"慢轮检测 2.9-4.2s 吃光预算"
        // 的过量部分即卡死尾巴。预算硬闸：到期返回已检出的可播链，未出结论的链不在
        // finished 里 → 上层下一轮慢轮自然重试。
        val winners = RaceCollector.collectRace<Pair<AudioLink, Resolved>>(
            budgetMs = budgetMs,
            maxResults = Int.MAX_VALUE,
        ) { workerScope, sink ->
            val pendingCount = AtomicInteger(links.size)
            val finishOne = {
                if (pendingCount.decrementAndGet() <= 0) {
                    runCatching { sink.close() }
                }
            }
            links.forEach { link ->
                workerScope.launch {
                    var completed = false
                    try {
                        val resolved = try {
                            resolve(link, music)
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (_: Throwable) {
                            null
                        }
                        if (resolved != null) {
                            val expectedDur = link.durationMs ?: music?.durationMs
                            val ok = resolved.probed ||
                                probeAlive(resolved.url, expectedDur, resolved.quality)
                            if (ok) {
                                sink.emit(link to resolved)
                            } else if (hasFreshLock(link)) {
                                runCatching { SourceHealth.clearLock(context, link.id) }
                            }
                        }
                        // 只有正常跑完（非预算到期被取消）的链才记入 finished；
                        // 旧实现用 runCatching 吞掉 CancellationException 后在 finally 无条件
                        // 写入 finished，导致第 1 轮慢轮超时后 remaining 变空、后续轮次跳过且兜底被锁。
                        completed = true
                    } finally {
                        if (completed) finished.add(link.id)
                        finishOne()
                    }
                }
            }
        }
        Log.i("YY-PROBE", "slowrace#$raceId winners=${winners.size}/${links.size}")
        return SlowRace(winners, finished)
    }

    suspend fun prewarm(link: AudioLink, music: MusicEntity?): Boolean {
        val cached = comboCache[link.id]
        if (cached != null && System.currentTimeMillis() - cached.atMs < COMBO_TTL_MS) return true
        if (hasFreshLock(link)) return true
        // 预热只接受“首包已验证”的结果；死链 fallback 不写默认源/不缓存。
        val resolved = kotlinx.coroutines.withTimeoutOrNull(8_500L) {
            runCatching { resolve(link, music) }.getOrNull()
        }
        if (resolved == null) {
            // 预热超时必须取消该链在途解析，否则后台 20s 解析继续占住脚本引擎/网络，
            // 多首歌并发预热时后面的歌被自己拖慢（2026-12-20 压测 60s 仅预热 6/20 实锤）。
            inFlightResolves.remove(link.id)?.cancel()
            return false
        }
        return resolved.probed
    }
    private val musicInfoLookup = ConcurrentHashMap<String, String>()

    /** 在途解析（见 [resolve] 注释）：工作独立于竞速预算，竞速取消只停止等待 */
    private val resolveScope = CoroutineScope(SupervisorJob() + RaceDispatch.resolveWork)
    private val inFlightResolves = ConcurrentHashMap<Long, Deferred<Resolved?>>()
    private val inFlightMusic = ConcurrentHashMap<Long, Long>()
    private suspend fun buildMusicInfoJsonForScripts(
        link: AudioLink,
        music: MusicEntity?,
        scripts: List<UserScriptEntity>,
    ): String {
        link.musicInfoJson?.takeIf { it.isNotBlank() }?.let { return it }
        val raw = rawCache[link.platform]?.get(link.remoteTrackId)
        if (raw != null) {
            if (link.durationMs == null && raw.durationMs != null) {
                runCatching { db.audioLinkDao().updateDuration(link.id, raw.durationMs) }
            }
            val version = scripts.firstOrNull { it.id == link.resolvedScriptId }?.version
                ?: scripts.firstOrNull()?.version
                ?: ""
            return raw.toOldMusicInfoJson(version).toString()
        }
        if (music == null) return "{}"
        val lookupKey = "${link.platform}|${music.songName}|${music.artistName}|${link.remoteTrackId}"
        musicInfoLookup[lookupKey]?.let { return it }
        val provider = SourceRegistry.get(link.platform) ?: return "{}"
        val json = withTimeoutOrNull(MUSIC_INFO_BUDGET_MS) {
            try {
                val keyword = listOf(music.songName, music.artistName)
                    .filter { it.isNotBlank() }
                    .joinToString(" ")
                val page = provider.search(keyword, 1, 10)
                // 只接受 trackId 精确匹配（2026-11-15：旧版匹配失败 fallback 到搜索第 1 条，
                // 会把别的歌的元数据（歌名/歌手）固化到本链接的 musicInfoJson——脚本
                // getPlayUrl 拿着别的歌的信息取链 → 返回别的歌的 URL → 界面 A 歌、
                // 听到的是 B 歌（用户实测"界面如愿、听到山水之间"）。匹配失败宁缺毋滥。
                page.list.firstOrNull { it.remoteTrackId == link.remoteTrackId }?.let {
                    cacheRaw(it)
                    if (link.durationMs == null && it.durationMs != null) {
                        runCatching { db.audioLinkDao().updateDuration(link.id, it.durationMs) }
                    }
                    it.toOldMusicInfoJson("").toString()
                }
            } catch (_: Exception) {
                null
            }
        }
        if (json.isNullOrBlank() || json == "{}") return "{}"
        musicInfoLookup[lookupKey] = json
        runCatching { db.audioLinkDao().updateMusicInfo(link.id, json) }
        return json
    }

    companion object {
        /**
         * 竞速收集端终止条件（纯函数）：已拿冠军 / 全部引擎都出了结论（成功或失败）/
         * 通道关闭，三者任一即收场。旧实现把失败结论 trySend(null) 进 Channel——
         * null 会被当作空元素丢弃，所有引擎都失败时收集端只能等满 3.5s 超时
         * （2026-12-05 三 AVD 实锤：5 平台同时 cancelled → 大量落 B 站兜底）。
         */
        internal fun raceCollectorDone(
            firstWinnerFound: Boolean,
            received: Int,
            expected: Int,
            channelClosed: Boolean,
        ): Boolean = firstWinnerFound || channelClosed || received >= expected
        private const val COMBO_TTL_MS = 30L * 60 * 1000
        const val LOCK_TTL_MS = 30L * 60 * 1000
        /**
         * 单引擎脚本请求上限：必须**大于**外层 [RESOLVE_OVERALL_BUDGET_MS]。
         * 窗口到期由编排层统一判定；脚本侧留出余量，才能在编排放弃等待后继续跑完，
         * 由 invokeOnCompletion 写进 lateResults，供下一轮同参数请求直接命中。
         */
        internal const val SCRIPT_REQUEST_TIMEOUT_MS = 24_000L

        /**
         * 单链解析总预算（2026-12-05 严格冒烟 r20 实锤，第 2 类「大部分触发 B 站兜底」）。
         *
         * 1010 手机版 `getUrl` 的真实最坏耗时不是"一条链 8s + 预检"：它先**并发**跑前
         * `concurrent=3` 条（每条 httpGet 8s），全部失败后再**串行**跑剩余链路（每条又是
         * 8s），最后才对成功链做 ≤4s 预检。5554 r20 现场：6 条候选在 13s 整同时
         * `Timed out waiting for 13000 ms`，`tried=0/6`，随后落 B 站兜底——而同一时刻
         * DNS 刚从 `terrno=62` 恢复（日志 13:27:18.47–31.45），串行兜底链本该在 ~13.2s
         * 出结果，恰好被 13s 窗口切掉。
         *
         * 取 20s = 8s 首批 + 8s 串行 + 4s 预检，覆盖"首批全超时后靠串行兜底救回"的形态。
         * 该值只决定「本链工作最长跑多久」，编排层等待仍由竞速/慢轮/收尾窗控制：
         * 任一条先出结果就立即接播，不会无条件让起播多等。
         */
        internal const val RESOLVE_OVERALL_BUDGET_MS = 20_000L
        private const val ENGINE_LOAD_BUDGET_MS = 3_500L
        const val PROBE_WAIT_MS = 1_100
        const val RESOLVE_RACE_BUDGET_MS = 3_500L
        private const val MUSIC_INFO_BUDGET_MS = 3_000L

        /**
         * 时长校验剔除的坏直链（URL 级，TTL 同锁）：同一 link 可由不同脚本返回不同版本
         * （实测 退后 tx link 一端返 60s 试听、另一端返完整 261s），必须只拒坏 URL，
         * 不封死整条 link。resolveOnce 命中已拒 URL 时视为该引擎失败并等待其它脚本。
         */
        const val REJECTED_URL_TTL_MS = 30L * 60 * 1000
        private val rejectedUrls = ConcurrentHashMap<String, Long>()

        fun rejectUrl(url: String) {
            if (url.isNotBlank()) rejectedUrls[rejectedUrlKey(url)] = System.currentTimeMillis()
        }

        fun isUrlRejected(url: String): Boolean {
            val at = rejectedUrls[rejectedUrlKey(url)] ?: return false
            if (System.currentTimeMillis() - at < REJECTED_URL_TTL_MS) return true
            rejectedUrls.remove(rejectedUrlKey(url), at)
            return false
        }

        /** 同一资源的 CDN 签名/有效期参数（vkey/guid 等）每次解析都会变：按 scheme+host+path 记拒 */
        private fun rejectedUrlKey(url: String): String =
            url.substringBefore('?').substringBefore('#').trim().lowercase()

        internal fun clearRejectedUrlsForTest() = rejectedUrls.clear()
        private val raceCounter = AtomicInteger(0)
        private val probeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val comboCache = ConcurrentHashMap<Long, Combo>()
        val rawCache = ConcurrentHashMap<String, MutableMap<String, RawTrack>>()

        @Volatile
        private var instance: MusicUrlResolver? = null

        private val probeClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(1_200, TimeUnit.MILLISECONDS)
                .readTimeout(1_500, TimeUnit.MILLISECONDS)
                .callTimeout(2_000, TimeUnit.MILLISECONDS)
                .followRedirects(true)
                .build()
        }

        fun isPlausibleUrl(url: String): Boolean {
            if (!url.startsWith("http://") && !url.startsWith("https://")) return false
            if (url.contains("undefined") || url.contains("null") || url.contains("NaN")) return false
            // 非音频直链拦截（2026-12-05 三 AVD 实锤）：1010 脚本偶发把下载页/安装包
            // 当 musicUrl 返回（5554 日志出现 .apk URL 被判可播 → 起播 3s 超时、
            // buffered=0 → 白吃一轮预算并触发兜底）。
            // 不能只看路径结尾：实锤脏链形如 `.../x_qirui.apk&type$convert_url_with_sign`，
            // 扩展名后面还挂着参数，路径不以 `.apk` 结尾。这里按“扩展名 token”匹配，
            // 要求扩展名后是 URL 分隔符或字符串结束，避免误伤 `foo.apk.mp3` 之类合法链。
            val lower = url.lowercase()
            val path = lower.substringBefore('?').substringBefore('#')
            // 路径本身已经是音频扩展名时直接放行：kw 正常 mp3 直链的查询参数里可能带
            // `source$kwplayerhd_..._qirui.apk&type$...`，不能因为参数里的 apk 子串误杀。
            if (AUDIO_EXTENSION_REGEX.containsMatchIn(path)) return true
            // 路径没有音频扩展名时才看查询参数：1010 脚本会把安装包下载地址放在
            // `source`/`url`/`src` 参数里返回（5556/5558 实锤），旧实现只看 `?` 之前的
            // path 会漏过，白吃一轮起播预算。
            // 注意不能对整条 URL 直接查 `.apk`：kw 的正常 mp3 直链在 source 参数里
            // 带客户端标识 `kwplayerhd_ar_4.3.0.8_tianbao_T1A_qirui.apk`，会被误杀。
            val embedded = EMBEDDED_RESOURCE_PARAM_REGEX.find(lower)?.groupValues?.getOrNull(1)
            if (embedded != null && !embedded.startsWith("kwplayerhd_")) {
                val decoded = runCatching { java.net.URLDecoder.decode(embedded, "UTF-8") }.getOrDefault(embedded)
                if (NON_AUDIO_EXTENSION_REGEX.containsMatchIn(decoded)) return false
            }
            return NON_AUDIO_EXTENSION_REGEX.find(path) == null
        }

        /** 查询参数里承载真实资源地址的字段（脚本把下载页/安装包塞进这里） */
        private val EMBEDDED_RESOURCE_PARAM_REGEX = Regex(
            """[?&](?:source|url|src|file|download)[=\$]([^&#]+)""",
        )

        /** 路径里出现这些扩展名时视为音频直链（查询参数里的同名子串不参与） */
        private val AUDIO_EXTENSION_REGEX = Regex(
            """\.(?:mp3|m4a|aac|flac|wav|ogg|opus|wma|m4s|mp4)(?=$|[?&#;,_$])""",
        )

        /** 明显不是音频流的扩展名（脚本误返回下载页/安装包/图片） */
        private val NON_AUDIO_EXTENSION_REGEX = Regex(
            """\.(?:apk|zip|rar|7z|exe|dmg|jpg|jpeg|png|gif|webp|svg|html?|json|txt|pdf)""" +
                """(?=$|[?&#;,_$/%])""",
        )

        fun hasFreshLock(link: AudioLink): Boolean {
            val resolvedAt = link.resolvedAt ?: 0L
            return !link.resolvedUrl.isNullOrBlank() && resolvedAt > 0 &&
                System.currentTimeMillis() - resolvedAt < LOCK_TTL_MS &&
                isPlausibleUrl(link.resolvedUrl.orEmpty())
        }

        fun clearComboCache() = comboCache.clear()

        /**
         * 失效驱动的会话缓存淘汰（候选 3，2026-11-08）：直链确认失效后立即从会话缓存移除，
         * 避免陈旧直链驻留——此前缓存永不淘汰，同一首歌的行为随会话历史漂移
         * （artistKey 校验冷缓存放行/热缓存拦截），且陈旧直链导致起播慢/失败。
         * 由 SourceHealth.markExpired（解析明确失败）调用。
         */
        fun evictResolved(platform: String, remoteTrackId: String, linkId: Long) {
            rawCache[platform]?.let { inner ->
                if (inner.containsKey(remoteTrackId)) {
                    rawCache[platform] = inner.toMutableMap().apply { remove(remoteTrackId) }
                }
            }
            comboCache.remove(linkId)
        }

        fun invalidateCombo(linkId: Long) {
            comboCache.remove(linkId)
        }

        fun cachedCombo(linkId: Long): Combo? = comboCache[linkId]?.takeIf {
            System.currentTimeMillis() - it.atMs < COMBO_TTL_MS
        }

        fun cacheRaw(track: RawTrack) {
            rawCache.getOrPut(track.platform) { ConcurrentHashMap() }[track.remoteTrackId] = track
        }

        fun get(context: Context): MusicUrlResolver = instance ?: synchronized(this) {
            instance ?: MusicUrlResolver(context.applicationContext).also { instance = it }
        }

        /** 首包探测在途/近期结果共享：慢网下首个等待超时不丢弃仍存活的结果，外层复位/慢轮
         *  加入同一探测可再等一个窗口，同时避免同一 URL 被并发重复抓包。 */
        private class ProbeData(val audioOk: Boolean, val totalBytes: Long?)

        private class ProbeEntry(val deferred: CompletableDeferred<ProbeData>, val atMs: Long) {
            @Volatile var result: ProbeData? = null
        }

        private val probeEntries = ConcurrentHashMap<String, ProbeEntry>()
        private const val PROBE_OK_TTL_MS = 5_000L
        private const val PROBE_FAIL_TTL_MS = 1_000L
        /** 同一探测在途共享：总等待上限 2×PROBE_WAIT_MS（首次等待超时不丢弃慢网结果） */
        internal const val PROBE_TOTAL_WAIT_MS = 2 * PROBE_WAIT_MS

        internal const val PROBE_OK = 0
        internal const val PROBE_FAILED = 1
        internal const val PROBE_WRONG_DURATION = 2

        private suspend fun probeData(url: String): ProbeData {
            val now = System.currentTimeMillis()
            val cur = probeEntries[url]
            val entry = if (cur != null && (
                    cur.deferred.isActive ||
                        (cur.result != null && now - cur.atMs <
                            if (cur.result?.audioOk == true) PROBE_OK_TTL_MS else PROBE_FAIL_TTL_MS)
                    )
            ) {
                cur
            } else {
                val fresh = ProbeEntry(CompletableDeferred(), now)
                if (probeEntries.size > 128) probeEntries.clear()
                probeEntries[url] = fresh
                probeScope.launch {
                    val data = runCatching { fetchProbe(url) }.getOrNull() ?: ProbeData(false, null)
                    fresh.result = data
                    fresh.deferred.complete(data)
                }
                fresh
            }
            val remaining = (entry.atMs + PROBE_TOTAL_WAIT_MS - System.currentTimeMillis())
                .coerceIn(1L, PROBE_TOTAL_WAIT_MS.toLong())
            return withTimeoutOrNull(remaining) { entry.deferred.await() } ?: ProbeData(false, null)
        }

        /**
         * 首包探测 + 试听片段时长预判（2026-12-20 实测 1010 tx 返 60s 试听 URL 被 prewarm
         * 锁定成默认源：首播 2s 后被时长校验踢掉、重播还需重新解析）。服务器返回的
         * Content-Range/Content-Length 总字节数在已标称码率（128k/320k）下明显撑不起
         * 目标时长 → 直接按坏版本剔除，不写锁、不降级 fallback。
         */
        suspend fun probeCheck(url: String, expectedDurationMs: Long?, quality: QualityType?): Int {
            val data = probeData(url)
            if (!data.audioOk) return PROBE_FAILED
            if (looksLikeShortPreview(data.totalBytes, expectedDurationMs, quality)) return PROBE_WRONG_DURATION
            return PROBE_OK
        }

        suspend fun probeAlive(
            url: String,
            expectedDurationMs: Long? = null,
            quality: QualityType? = null,
        ): Boolean = probeCheck(url, expectedDurationMs, quality) == PROBE_OK

        private fun looksLikeShortPreview(totalBytes: Long?, expectedMs: Long?, quality: QualityType?): Boolean {
            if (totalBytes == null || totalBytes <= 0L || expectedMs == null || expectedMs <= 60_000L || quality == null) {
                return false
            }
            val kbps = when (quality) {
                QualityType.K128 -> 128
                QualityType.K320 -> 320
                else -> return false
            }
            val expectedBytes = expectedMs / 1000.0 * kbps * 125.0
            // 阈值取 30%：60s 试听占 200~290s 全曲的 20~28%，而标称 320k 实返 100k 全曲约 31%
            return totalBytes < expectedBytes * 0.30
        }

        private fun parseTotalBytes(response: okhttp3.Response): Long? {
            response.header("Content-Range")?.let { cr ->
                val slash = cr.lastIndexOf('/')
                if (slash >= 0) {
                    cr.substring(slash + 1).trim().toLongOrNull()?.takeIf { it > 0 }?.let { return it }
                }
            }
            if (response.code == 200) {
                response.header("Content-Length")?.toLongOrNull()?.takeIf { it > 0 }?.let { return it }
            }
            return null
        }

        private fun fetchProbe(url: String): ProbeData {
            val request = Request.Builder()
                .url(url)
                .header("Range", "bytes=0-1023")
                .header("User-Agent", "Mozilla/5.0")
                .get()
                .build()
            return probeClient.newCall(request).execute().use { response ->
                if (response.code != 206 && response.code != 200) return@use ProbeData(false, parseTotalBytes(response))
                val total = parseTotalBytes(response)
                val stream = response.body?.byteStream() ?: return@use ProbeData(false, total)
                // 魔数验证（2026-11-15 真机日志）：旧口径只查"非空"，
                // HTTP 200 错误页被当可播 → 起播 PARSING_CONTAINER_UNSUPPORTED
                // → 连锁跳歌。读前 64 字节验音频容器头，坏流在探测层淘汰。
                val head = ByteArray(64)
                var n = 0
                while (n < head.size) {
                    val r = stream.read(head, n, head.size - n)
                    if (r < 0) break
                    n += r
                }
                val ok = n >= 8 && com.yinyue.domain.play.AudioSniffer.isAudioHead(head.copyOf(n))
                if (!ok && com.yinyue.domain.play.AudioSniffer.looksLikeErrorPage(head.copyOf(n))) {
                    android.util.Log.i(
                        "YY-SPEED",
                        "探测命中坏流（错误页/非音频容器）：${url.take(80)}",
                    )
                }
                ProbeData(ok, total)
            }
        }

        suspend fun probeUrls(urls: List<String>): Set<String> {
            if (urls.isEmpty()) return emptySet()
            return withContext(Dispatchers.IO) {
                coroutineScope {
                    urls.map { url ->
                        async {
                            val ok = runCatching { fetchProbe(url).audioOk }.getOrDefault(false)
                            url to ok
                        }
                    }.awaitAll().filter { it.second }.map { it.first }.toSet()
                }
            }
        }
    }
}
