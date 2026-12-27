package com.yinyue.player.script

import android.content.Context
import android.util.Log
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.yinyue.player.data.source.SourceRegistry
import com.yinyue.player.domain.play.MusicUrlResolver
import com.yinyue.script.LxScriptHeaderParser
import com.yinyue.script.LxCurrentScriptInfo
import com.yinyue.script.LxScriptEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

data class SourceProbeProgress(
    val phase: SourceProbePhase = SourceProbePhase.IDLE,
    val done: Int = 0,
    val total: Int = 0,
    val current: String = "",
    val healthy: Int = 0,
    val skippedDead: Int = 0,
    val skippedUnchanged: Int = 0,
    val failureSummary: String = "",
)

enum class SourceProbePhase { IDLE, FETCHING, PROBING, DONE, FAILED }

data class SourceProbeResult(
    val candidates: Int,
    val healthy: Int,
    val failed: Int,
    val skippedDead: Int,
    val skippedUnchanged: Int,
)

/**
 * 探测完成后的可用源条目：导入完全由用户勾选（2026-11-22 用户设计），不再自动全量导入。
 */
data class ProbeUsableItem(
    val url: String,
    val fileName: String,
    val headerName: String?,
    val sha: String,
    val platformCount: Int,
    val minResponseMs: Long,
    /** 新鲜探测的候选带全文；指纹未变的缓存候选导入时按 sha 读盘/下载 */
    val scriptText: String?,
)

object SourceBatchProber {
    private const val MAX_CANDIDATES = 300
    private const val PROBE_CONCURRENCY = 8
    private const val ENGINE_TIMEOUT_MS = 8_000L
    // 探测期引擎初始化单独收紧到 6s（死源大头是 engine init timeout；6s 内起不来的源
    // 播放期也一样慢，探测期直接判死不影响结论）
    private const val ENGINE_INIT_TIMEOUT_MS = 6_000L

    private val repositories = listOf(
        "Lingeng27/lx-music-1010-source" to "main",
        "Macrohard0001/lx-ikun-music-sources" to "main",
        "morenb3396/lx-music-sources" to "main",
        "fengs2021/lx-music-merged-source" to "main",
        "shiliu6924/lx-music-source" to "main",
    )

    private val progress = MutableStateFlow(SourceProbeProgress())
    val progressState: StateFlow<SourceProbeProgress> = progress

    /**
     * 整呼叫硬顶（第 5 轮冒烟疑点5 实锤，2026-11-28）：connectTimeout/readTimeout 只约束
     * 建连与相邻字节间隔——慢滴流响应（服务器持续小流量供字节）可无限绕过 readTimeout，
     * 实测『春日影 v1.js』下载挂起把探测卡死在 293/300 达 25 分钟（force-stop 才脱困）。
     * callTimeout 是整个呼叫（DNS+建连+读完全部字节）的绝对上限，慢滴流到点必断。
     */
    internal const val PROBE_CALL_TIMEOUT_MS = 30_000L

    internal val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(PROBE_CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .build()

    private val semaphore = Semaphore(PROBE_CONCURRENCY)
    private val gson = Gson()

    /** 下载过的脚本按内容 sha 落盘：指纹未变的可用源导入时零下载 */
    private fun scriptStoreFile(context: Context, sha: String): File =
        File(File(context.filesDir, "probe_scripts").apply { mkdirs() }, "$sha.js")

    private fun saveScriptBySha(context: Context, sha: String, text: String) {
        runCatching { scriptStoreFile(context, sha).writeText(text) }
    }

    private fun loadScriptBySha(context: Context, sha: String): String? =
        runCatching { scriptStoreFile(context, sha).takeIf { it.exists() }?.readText() }.getOrNull()

    // ---------- 探测结果缓存（sha 指纹：内容没变 = 结论没变，直接跳过） ----------

    internal data class ProbeCacheEntry(
        val sha: String,
        val alive: Boolean,
        val headerName: String? = null,
        val platformCount: Int = 0,
        val minMs: Long = 0L,
        val ts: Long = 0L,
    )

    /** 死缓存时效（P2 实锤配套，2026-11-22）：判死结论有时效——网络中断期（DNS 全断）
     *  误杀的死链（下载失败/解析异常都可能只是网络瞬断）必须在时效后重探自愈；
     *  alive 结论不受时效约束（sha 指纹门控：内容没变 = 结论没变，用户设计）。 */
    internal val DEAD_CACHE_TTL_MS: Long = 7L * 24 * 60 * 60 * 1000

    /** 死缓存是否仍在时效内（纯函数，测试钉住）；ts 缺失（0/负）视为过期 */
    internal fun deadCacheFresh(cachedTs: Long, nowMs: Long): Boolean =
        cachedTs > 0 && nowMs - cachedTs < DEAD_CACHE_TTL_MS

    /** 组合裁决（纯函数，测试钉住）：sha 门控之上叠加死缓存时效 */
    internal fun cacheDecisionWithTtl(
        cachedSha: String?,
        cachedAlive: Boolean,
        cachedTs: Long,
        treeSha: String,
        nowMs: Long,
    ): CacheDecision =
        when (cacheDecision(cachedSha, cachedAlive, treeSha)) {
            CacheDecision.SKIP_DEAD -> if (deadCacheFresh(cachedTs, nowMs)) CacheDecision.SKIP_DEAD else CacheDecision.REPROBE
            else -> cacheDecision(cachedSha, cachedAlive, treeSha)
        }

    /**
     * 探测结论 → 缓存条目（纯函数，P2 实锤钉住）：probeOk=false 时一律落 alive=false——
     * R3 冒烟 236 条死链全量重探（323s，仅快 21%）的根因是异常类死链（脚本抛异常路径
     * probeScript 返回 null）漏写缓存（旧条件 passed!=null 才写），死缓存无法累积；
     * 下载失败/引擎超时等"passed 非空但 platforms 空"类与异常类现同等入缓存。
     * sha 空白不写（无法指纹对账）。
     */
    internal fun cacheEntryAfterProbe(
        sha: String,
        nowMs: Long,
        probeOk: Boolean,
        headerName: String?,
        platformCount: Int,
        minMs: Long,
    ): ProbeCacheEntry? =
        when {
            sha.isBlank() -> null
            probeOk -> ProbeCacheEntry(
                sha = sha, alive = true, headerName = headerName,
                platformCount = platformCount, minMs = minMs, ts = nowMs,
            )
            else -> ProbeCacheEntry(sha = sha, alive = false, ts = nowMs)
        }

    private fun cacheFile(context: Context): File = File(context.filesDir, "probe_cache.json")

    private fun loadCache(context: Context): MutableMap<String, ProbeCacheEntry> {
        val type = object : TypeToken<MutableMap<String, ProbeCacheEntry>>() {}.type
        return runCatching {
            gson.fromJson<MutableMap<String, ProbeCacheEntry>>(cacheFile(context).readText(), type)
        }.getOrNull() ?: mutableMapOf()
    }

    private fun saveCache(context: Context, cache: Map<String, ProbeCacheEntry>) {
        runCatching { cacheFile(context).writeText(gson.toJson(cache)) }
    }

    /** 缓存裁决（纯函数，测试钉住）：指纹一致复用结论，指纹变化（源更新）才重新探测 */
    internal enum class CacheDecision { REUSE_ALIVE, SKIP_DEAD, REPROBE }

    internal fun cacheDecision(cachedSha: String?, cachedAlive: Boolean, treeSha: String): CacheDecision =
        when {
            cachedSha.isNullOrEmpty() || cachedSha != treeSha -> CacheDecision.REPROBE
            cachedAlive -> CacheDecision.REUSE_ALIVE
            else -> CacheDecision.SKIP_DEAD
        }

    // ---------- 历史自动导入口径（已被用户勾选制替代；保留 + 测试钉住，防止口径回退时无据可查） ----------

    /**
     * 自动导入选择（历史口径）：同名跳过（含**批内塌缩**——5 个候选仓库互相搬运同名源，
     * 排序后批内同名只留排序最优一条，否则"导入 N"与落库行数不等，check0 实锤 70 可用
     * 实仅 10 不同名）+ 平台覆盖降序 + 响应升序 + 上限截断。
     * 现行导入为用户勾选制（importSelected），此函数仅作口径留档与测试承载。
     */
    internal fun selectForImport(
        healthy: List<CandidateScript>,
        existingNames: Set<String>,
        maxImports: Int,
    ): List<CandidateScript> {
        val seen = existingNames.toMutableSet()
        return healthy
            .sortedWith(
                compareByDescending<CandidateScript> { it.platforms.size }
                    .thenBy { it.platforms.minOf { probe -> probe.responseTimeMs } },
            )
            .filter { candidate ->
                val n = candidate.headerName?.trim()?.lowercase()
                when {
                    n == null -> true // 无头名按 URL 口径，不塌缩
                    n in seen -> false // 批内/存量同名塌缩：只留排序最优的一条
                    else -> {
                        seen.add(n)
                        true
                    }
                }
            }
            .take(maxImports)
    }

    /** 自动导入的流式判定（历史口径，同上保留） */
    internal fun shouldStreamImport(
        headerName: String?,
        importedNames: Set<String>,
        imported: Int,
        maxImports: Int,
    ): Boolean =
        imported < maxImports && (headerName == null || headerName.trim().lowercase() !in importedNames)

    // ---------- 探测主流程（只探测+缓存；导入完全由用户勾选） ----------

    data class SourceProbeCollectResult(
        val candidates: Int,
        val healthy: Int,
        val failed: Int,
        val skippedDead: Int,
        val skippedUnchanged: Int,
        val usable: List<ProbeUsableItem>,
        val seconds: Long,
    )

    suspend fun probeCollect(context: Context): SourceProbeCollectResult = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val manager = ScriptManager.get(appContext)
        val existing = manager.allScriptsOnce()
        val importedUrls = existing.mapNotNull { it.sourceUrl }.toHashSet()

        progress.value = SourceProbeProgress(phase = SourceProbePhase.FETCHING)
        val tree = try {
            loadTree()
        } catch (e: Exception) {
            progress.value = SourceProbeProgress(
                phase = SourceProbePhase.FAILED,
                current = e.message ?: "候选源拉取失败",
            )
            return@withContext SourceProbeCollectResult(0, 0, 0, 0, 0, emptyList(), 0)
        }

        val cache = loadCache(appContext)
        // 已导入的源不再重探（更新走"检查更新"路径）；指纹未变的死链/活源由缓存裁决
        val unique = tree
            .map { (repo, branch, path, sha) ->
                CandidateScript(
                    name = path.substringAfterLast('/'),
                    url = "https://raw.githubusercontent.com/$repo/$branch/${path.urlEncodedPath()}",
                    sha = sha,
                )
            }
            .filter { it.url !in importedUrls }
            .distinctBy { it.url }
            .take(MAX_CANDIDATES)
        progress.value = progress.value.copy(phase = SourceProbePhase.PROBING, done = 0, total = unique.size)

        val platformInfos = loadPlatformInfos()
        if (platformInfos.isEmpty()) {
            progress.value = SourceProbeProgress(
                phase = SourceProbePhase.FAILED,
                current = "元数据搜索失败，无法验证脚本",
            )
            return@withContext SourceProbeCollectResult(unique.size, 0, 0, 0, 0, emptyList(), 0)
        }

        val usable = java.util.Collections.synchronizedList(ArrayList<ProbeUsableItem>())
        val probed = AtomicInteger()
        var failures = 0
        var skippedDead = 0
        var skippedUnchanged = 0
        val failureReasons = java.util.Collections.synchronizedMap(HashMap<String, Int>())
        val probeT0 = System.currentTimeMillis()

        coroutineScope {
            unique.map { candidate ->
                async {
                    semaphore.withPermit {
                        val cached = cache[candidate.url]
                        when (
                            cacheDecisionWithTtl(
                                cached?.sha, cached?.alive ?: false, cached?.ts ?: 0L,
                                candidate.sha, System.currentTimeMillis(),
                            )
                        ) {
                            CacheDecision.REUSE_ALIVE -> {
                                skippedUnchanged++
                                synchronized(usable) {
                                    usable += ProbeUsableItem(
                                        url = candidate.url,
                                        fileName = candidate.name,
                                        headerName = cached?.headerName,
                                        sha = candidate.sha,
                                        platformCount = cached?.platformCount ?: 0,
                                        minResponseMs = cached?.minMs ?: 0L,
                                        scriptText = loadScriptBySha(appContext, candidate.sha),
                                    )
                                }
                            }
                            CacheDecision.SKIP_DEAD -> skippedDead++
                            CacheDecision.REPROBE -> {
                                val passed = runCatching {
                                    probeScript(candidate, platformInfos, failureReasons, appContext)
                                }.onFailure {
                                    Log.w("SourceBatch", "probe failed ${candidate.name}: ${it.message}")
                                    failureReasons.merge(
                                        (it.message ?: it.javaClass.simpleName).take(100),
                                        1,
                                        Int::plus,
                                    )
                                }.getOrNull()
                                val nowMs = System.currentTimeMillis()
                                if (passed == null || passed.platforms.isEmpty()) {
                                    skippedDead++
                                    // P2 实锤修复（2026-11-22）：passed==null（脚本抛异常的死链）
                                    // 此前漏写缓存 → 死缓存无法累积 → 236 条死链每轮全量重探
                                    // （323s，仅快 21%，未达 ≪首轮判据）。现与"platforms 空"类
                                    // 同等入缓存（时效由 DEAD_CACHE_TTL_MS 兜底防误杀）。
                                    cacheEntryAfterProbe(
                                        sha = candidate.sha,
                                        nowMs = nowMs,
                                        probeOk = false,
                                        headerName = null,
                                        platformCount = 0,
                                        minMs = 0L,
                                    )?.let { cache[candidate.url] = it }
                                } else {
                                    usable += ProbeUsableItem(
                                        url = candidate.url,
                                        fileName = candidate.name,
                                        headerName = passed.headerName,
                                        sha = candidate.sha,
                                        platformCount = passed.platforms.size,
                                        minResponseMs = passed.platforms.minOf { it.responseTimeMs },
                                        scriptText = passed.scriptText,
                                    )
                                    cacheEntryAfterProbe(
                                        sha = candidate.sha,
                                        nowMs = nowMs,
                                        probeOk = true,
                                        headerName = passed.headerName,
                                        platformCount = passed.platforms.size,
                                        minMs = passed.platforms.minOf { it.responseTimeMs },
                                    )?.let { cache[candidate.url] = it }
                                }
                            }
                        }
                        progress.value = progress.value.copy(
                            done = probed.incrementAndGet(),
                            current = candidate.name,
                            healthy = usable.size,
                            skippedDead = skippedDead,
                            skippedUnchanged = skippedUnchanged,
                        )
                    }
                }
            }.awaitAll()
        }

        saveCache(appContext, cache)
        val seconds = (System.currentTimeMillis() - probeT0) / 1000
        val sorted = usable.sortedWith(
            compareByDescending<ProbeUsableItem> { it.platformCount }
                .thenBy { it.minResponseMs },
        )
        progress.value = SourceProbeProgress(
            phase = SourceProbePhase.DONE,
            done = unique.size,
            total = unique.size,
            current = "可用 ${usable.size}，死链跳过 $skippedDead，指纹未变 $skippedUnchanged，用时 ${seconds}s——请勾选要导入的源",
            healthy = usable.size,
            skippedDead = skippedDead,
            skippedUnchanged = skippedUnchanged,
            failureSummary = failureReasons.entries
                .sortedByDescending { it.value }
                .take(8)
                .joinToString("；") { "${it.key}×${it.value}" },
        )
        SourceProbeCollectResult(
            candidates = unique.size,
            healthy = usable.size,
            failed = failures,
            skippedDead = skippedDead,
            skippedUnchanged = skippedUnchanged,
            usable = sorted,
            seconds = seconds,
        )
    }

    // ---------- 导入所选（用户勾选制，2026-11-22 用户设计） ----------

    data class ImportSelectedResult(
        val imported: Int,
        val sameNameUpdated: Int,
        val failed: Int,
        /** 失败明细（第 4 轮冒烟疑点6：失败 3 条此前 UI/logcat 双双无因可查），供 UI 消息与取证 */
        val failureDetail: String = "",
    )

    /**
     * 导入用户勾选的源。同名 = 用户明确选择的同源更新 → 原地替换；
     * 指纹未变的缓存候选按 sha 读盘（零下载），盘上没有才按 url 下载。
     */
    suspend fun importSelected(
        context: Context,
        items: List<ProbeUsableItem>,
    ): ImportSelectedResult = withContext(Dispatchers.IO) {
        val manager = ScriptManager.get(context)
        var imported = 0
        var sameNameUpdated = 0
        var failed = 0
        val failureDetails = java.util.Collections.synchronizedList(ArrayList<String>())
        val existingNames = manager.allScriptsOnce().map { it.name.trim().lowercase() }.toHashSet()
        for (item in items) {
            val text = item.scriptText
                ?: loadScriptBySha(context, item.sha)
                ?: downloadScript(item.url)
            if (text == null) {
                failed++
                failureDetails.add("${item.fileName}: 无脚本文本（sha 读盘与下载均失败）")
                // 疑点11（第 3 轮冒烟"失败 4 个原因未深查"）：导入失败此前零痕迹——
                // 探测判活（download+engine+直链探测全过）与导入落库不等价，逐条留痕。
                Log.w("SourceBatch", "import failed (no text) ${item.fileName} sha=${item.sha.take(8)}")
                continue
            }
            saveScriptBySha(context, item.sha, text)
            val entity = runCatching {
                manager.importScriptForProbe(text, item.url, imported)
            }.onFailure {
                Log.w("SourceBatch", "import failed ${item.fileName}: ${it.message?.take(120)}")
                failureDetails.add("${item.fileName}: ${it.message?.take(80) ?: it.javaClass.simpleName}")
            }.getOrNull()
            if (entity == null) {
                failed++
                continue
            }
            val norm = entity.name.trim().lowercase()
            if (norm in existingNames) sameNameUpdated++ else existingNames += norm
            imported++
        }
        ImportSelectedResult(
            imported, sameNameUpdated, failed,
            failureDetail = failureDetails.take(5).joinToString("；"),
        )
    }

    // ---------- 探测/下载实现 ----------

    /** GitHub tree 的 (repo, branch, path, sha)：sha 是内容指纹，未变 = 结论复用 */
    private data class TreeEntry(val repo: String, val branch: String, val path: String, val sha: String)

    private suspend fun loadTree(): List<TreeEntry> = coroutineScope {
        repositories.map { (repo, branch) ->
            async {
                runCatching { treeEntries(repo, branch) }.getOrElse { emptyList() }
                    .map { (path, sha) -> TreeEntry(repo, branch, path, sha) }
            }
        }.awaitAll().flatten()
            .filter { (_, _, path, _) -> path.endsWith(".js", ignoreCase = true) }
            .groupBy { it.path }
            .flatMap { (_, entries) -> entries.sortedByDescending { it.path }.take(2) }
    }

    private suspend fun treeEntries(repo: String, branch: String): List<Pair<String, String>> {
        val request = Request.Builder()
            .url("https://api.github.com/repos/$repo/git/trees/$branch?recursive=1")
            .header("Accept", "application/vnd.github+json")
            .build()
        http.newCall(request).execute().use { response ->
            check(response.isSuccessful) { "GitHub ${response.code}" }
            val body = response.body?.string().orEmpty()
            // GitHub tree JSON 每个对象内 path 在前 sha 在后：抓 (path, sha) 对
            val regex = Regex("\"path\"\\s*:\\s*\"([^\"]+\\.js)\"[^}]*?\"sha\"\\s*:\\s*\"([0-9a-f]{7,40})\"")
            return regex.findAll(body).map { it.groupValues[1] to it.groupValues[2] }.toList()
        }
    }

    private suspend fun loadPlatformInfos(): List<PlatformInfo> = coroutineScope {
        SourceRegistry.all().map { provider ->
            async {
                runCatching {
                    provider.search("梁静茹 勇气", 1, 3).list.firstOrNull()
                }.getOrNull()?.let { track ->
                    PlatformInfo(provider.platform, track.toOldMusicInfoJson("").toString())
                }
            }
        }.awaitAll().filterNotNull()
    }

    private suspend fun probeScript(
        candidate: CandidateScript,
        infos: List<PlatformInfo>,
        failureReasons: MutableMap<String, Int>,
        appContext: Context,
    ): ProbeOutcome {
        val text = downloadScript(candidate.url)
        if (text == null) {
            failureReasons.merge("download failed", 1, Int::plus)
            return ProbeOutcome("", emptyList())
        }
        Log.i("SourceBatch", "candidate loaded ${candidate.name}")
        if (candidate.sha.isNotBlank()) saveScriptBySha(appContext, candidate.sha, text)
        val headerName = runCatching { LxScriptHeaderParser.parse(text).name }.getOrNull()
        val engine = LxScriptEngine(
            allowedHosts = emptySet(),
            defaultRequestTimeoutMs = ENGINE_TIMEOUT_MS,
            initTimeoutMs = ENGINE_INIT_TIMEOUT_MS,
        )
        return try {
            val payload = withTimeoutOrNull(ENGINE_INIT_TIMEOUT_MS) {
                engine.load(text, LxCurrentScriptInfo(env = "mobile"))
            } ?: run {
                failureReasons.merge("engine init timeout", 1, Int::plus)
                return ProbeOutcome(text, emptyList(), headerName)
            }
            Log.i("SourceBatch", "engine inited ${candidate.name}: ${payload.sources.keys}")
            val supported = infos.filter { payload.sources.containsKey(it.platform) }
            if (supported.isEmpty()) {
                Log.w("SourceBatch", "no supported platforms ${candidate.name}")
                failureReasons.merge("no supported platforms", 1, Int::plus)
                return ProbeOutcome(text, emptyList(), headerName)
            }

            coroutineScope {
                supported.take(2).map { info ->
                    async {
                        val startedAt = System.currentTimeMillis()
                        val url = withTimeoutOrNull(ENGINE_TIMEOUT_MS) {
                            engine.resolveMusicUrl(
                                info.platform,
                                "128k",
                                info.musicInfoJson,
                                ENGINE_TIMEOUT_MS,
                            )
                        }
                        if (url == null) {
                            Log.w("SourceBatch", "resolve failed ${candidate.name}@${info.platform}")
                            failureReasons.merge("resolve failed", 1, Int::plus)
                            return@async null
                        }
                        if (MusicUrlResolver.probeAlive(url)) {
                            PlatformProbe(info.platform, System.currentTimeMillis() - startedAt)
                        } else {
                            Log.w("SourceBatch", "url probe failed ${candidate.name}@${info.platform}: $url")
                            failureReasons.merge("url probe failed", 1, Int::plus)
                            null
                        }
                    }
                }.awaitAll().filterNotNull()
            }
                .let { ProbeOutcome(text, it, headerName) }
        } finally {
            engine.close()
        }
    }

    private suspend fun downloadScript(url: String): String? = coroutineScope {
        val candidates = mutableListOf(url)
        if (url.startsWith("https://raw.githubusercontent.com/")) {
            val path = url.removePrefix("https://raw.githubusercontent.com/")
            candidates += "https://gh-proxy.com/https://raw.githubusercontent.com/$path"
            candidates += "https://ghproxy.net/https://raw.githubusercontent.com/$path"
        }
        // 三镜像并行：取最先成功的非空结果，慢镜像随作用域结束自动取消
        candidates.map { u ->
            async {
                runCatching {
                    val request = Request.Builder().url(u).build()
                    http.newCall(request).execute().use { response ->
                        if (!response.isSuccessful) return@async null
                        response.body?.string()?.takeIf { bodyText ->
                            bodyText.isNotBlank() && runCatching {
                                LxScriptHeaderParser.parse(bodyText)
                            }.isSuccess
                        }
                    }
                }.getOrNull()
            }
        }.awaitAll().filterNotNull().firstOrNull()
    }
}

internal data class CandidateScript(
    val name: String,
    val url: String,
    val sha: String = "",
    val headerName: String? = null,
    val scriptText: String = "",
    val platforms: List<PlatformProbe> = emptyList(),
)

private data class PlatformInfo(
    val platform: String,
    val musicInfoJson: String,
)

internal data class PlatformProbe(
    val platform: String,
    val responseTimeMs: Long,
)

private data class ProbeOutcome(
    val scriptText: String,
    val platforms: List<PlatformProbe>,
    val headerName: String? = null,
)

private fun String.urlEncodedPath(): String =
    split('/').joinToString("/") { segment ->
        java.net.URLEncoder.encode(segment, Charsets.UTF_8.name()).replace("+", "%20")
    }
