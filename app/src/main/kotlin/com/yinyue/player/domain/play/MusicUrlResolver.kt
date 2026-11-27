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

    suspend fun resolve(link: AudioLink, music: MusicEntity? = null): Resolved? {
        comboCache[link.id]?.let { combo ->
            if (System.currentTimeMillis() - combo.atMs < COMBO_TTL_MS) {
                return Resolved(combo.url, combo.scriptId, combo.scriptPriority, 0L, combo.quality)
            }
            comboCache.remove(link.id)
        }
        if (hasFreshLock(link)) {
            val quality = QualityType.fromLx(link.resolvedQuality.orEmpty())
            return Resolved(
                url = link.resolvedUrl.orEmpty(),
                scriptId = link.resolvedScriptId.orEmpty(),
                scriptPriority = 0,
                responseTimeMs = 0L,
                quality = quality,
            )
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
            val winner = withTimeoutOrNull(minOf(RESOLVE_OVERALL_MS, remaining)) {
                coroutineScope {
                    val resultChannel = kotlinx.coroutines.channels.Channel<Resolved?>(Channel.UNLIMITED)
                    val deferreds = usable.map { (script, engine, _) ->
                        async {
                            val callStartedAt = System.currentTimeMillis()
                            val url = runCatching {
                                engine.resolveMusicUrl(
                                    source = link.platform,
                                    quality = quality.lxName,
                                    musicInfoJson = musicInfoJson,
                                    timeoutMs = 5_000,
                                )
                            }.onFailure {
                                Log.i("YY-SPEED", "resolve ${link.platform}@${script.name}: error ${it.message}")
                            }.getOrNull()
                            val result = url?.takeIf(::isPlausibleUrl)?.let {
                                Resolved(
                                    it,
                                    script.id,
                                    script.priority,
                                    System.currentTimeMillis() - callStartedAt,
                                    quality,
                                )
                            }
                            resultChannel.trySend(result)
                            result
                        }
                    }
                    var firstWinner: Resolved? = null
                    repeat(deferreds.size) {
                        if (firstWinner != null) return@repeat
                        firstWinner = resultChannel.receiveCatching().getOrNull() ?: firstWinner
                    }
                    coroutineContext.cancelChildren()
                    firstWinner
                }
            }
            if (winner != null) {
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
                Log.i("YY-SPEED", "resolve ${link.platform}: success ${System.currentTimeMillis() - startedAt}ms")
                return winner
            }
        }
        Log.i(
            "YY-SPEED",
            "resolve ${link.platform}: failed ${System.currentTimeMillis() - startedAt}ms attempted=$attempted timedOut=$timedOut",
        )
        if (attempted && !timedOut) {
            SourceHealth.markExpired(context, link.id)
        }
        return null
    }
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
                    val resolved = runCatching { resolve(link, music) }.getOrNull()
                    if (resolved == null) {
                        finishOne()
                        return@launch
                    }
                    val probeStartedAt = System.currentTimeMillis()
                    val ok = probeAlive(resolved.url)
                    val probeCost = System.currentTimeMillis() - probeStartedAt
                    if (ok || probeCost >= PROBE_WAIT_MS) {
                        sink.emit(link to resolved)
                    } else if (hasFreshLock(link)) {
                        runCatching { SourceHealth.clearLock(context, link.id) }
                    }
                    finishOne()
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
                    try {
                        val resolved = runCatching { resolve(link, music) }.getOrNull() ?: return@launch
                        val probeStartedAt = System.currentTimeMillis()
                        val ok = probeAlive(resolved.url)
                        val probeCost = System.currentTimeMillis() - probeStartedAt
                        // 探测超时不算失效（弱网/首包慢）：交给上层起播阶段验证，避免可播源被误丢
                        if (ok || probeCost >= PROBE_WAIT_MS) {
                            sink.emit(link to resolved)
                        } else if (hasFreshLock(link)) {
                            runCatching { SourceHealth.clearLock(context, link.id) }
                        }
                    } finally {
                        finished.add(link.id)
                        finishOne()
                    }
                }
            }
        }
        Log.i("YY-PROBE", "slowrace#$raceId winners=${winners.size}/${links.size}")
        return SlowRace(winners, finished)
    }

    suspend fun prewarm(link: AudioLink, music: MusicEntity?) {
        val cached = comboCache[link.id]
        if (cached != null && System.currentTimeMillis() - cached.atMs < COMBO_TTL_MS) return
        runCatching { resolve(link, music) }
    }
    private val musicInfoLookup = ConcurrentHashMap<String, String>()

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
        private const val COMBO_TTL_MS = 30L * 60 * 1000
        const val LOCK_TTL_MS = 30L * 60 * 1000
        private const val RESOLVE_OVERALL_MS = 3_500L
        private const val RESOLVE_OVERALL_BUDGET_MS = 5_000L
        private const val ENGINE_LOAD_BUDGET_MS = 3_500L
        const val PROBE_WAIT_MS = 800
        const val RESOLVE_RACE_BUDGET_MS = 3_500L
        private const val MUSIC_INFO_BUDGET_MS = 3_000L

        private val raceCounter = AtomicInteger(0)
        private val probeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val comboCache = ConcurrentHashMap<Long, Combo>()
        val rawCache = ConcurrentHashMap<String, MutableMap<String, RawTrack>>()

        @Volatile
        private var instance: MusicUrlResolver? = null

        private val probeClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(900, TimeUnit.MILLISECONDS)
                .readTimeout(1_000, TimeUnit.MILLISECONDS)
                .callTimeout(1_200, TimeUnit.MILLISECONDS)
                .followRedirects(true)
                .build()
        }

        fun isPlausibleUrl(url: String): Boolean {
            if (!url.startsWith("http://") && !url.startsWith("https://")) return false
            return !url.contains("undefined") && !url.contains("null") && !url.contains("NaN")
        }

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

        suspend fun probeAlive(url: String): Boolean {
            val done = CompletableDeferred<Boolean>()
            probeScope.launch {
                done.complete(runCatching { probeUrls(listOf(url)).isNotEmpty() }.getOrDefault(false))
            }
            return withTimeoutOrNull(PROBE_WAIT_MS.toLong()) { done.await() } == true
        }

        suspend fun probeUrls(urls: List<String>): Set<String> {
            if (urls.isEmpty()) return emptySet()
            return withContext(Dispatchers.IO) {
                coroutineScope {
                    urls.map { url ->
                        async {
                            val ok = runCatching {
                                val request = Request.Builder()
                                    .url(url)
                                    .header("Range", "bytes=0-1023")
                                    .header("User-Agent", "Mozilla/5.0")
                                    .get()
                                    .build()
                                probeClient.newCall(request).execute().use { response ->
                                    if (response.code != 206 && response.code != 200) return@use false
                                    val stream = response.body?.byteStream() ?: return@use false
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
                                    ok
                                }
                            }.getOrDefault(false)
                            url to ok
                        }
                    }.awaitAll().filter { it.second }.map { it.first }.toSet()
                }
            }
        }
    }
}
