package com.yinyue.player.domain.play

import android.content.Context
import android.os.PowerManager
import com.yinyue.domain.match.PriorityScorer
import com.yinyue.domain.normalize.NameCleaner
import com.yinyue.domain.play.AutoSkipGuard
import com.yinyue.domain.play.PlayMode
import com.yinyue.domain.play.PlayModeLogic
import com.yinyue.player.data.cache.VideoStore
import com.yinyue.player.data.db.AppDatabase
import com.yinyue.player.data.db.entity.AudioLink
import com.yinyue.player.data.db.entity.CacheState
import com.yinyue.player.data.db.entity.MusicEntity
import com.yinyue.player.data.db.entity.MvLink
import com.yinyue.player.data.db.entity.PlayRecord
import com.yinyue.player.data.prefs.SettingsRepository
import com.yinyue.player.mv.bilibili.BiliClient
import com.yinyue.player.player.PlayerController
import com.yinyue.player.player.cache.MusicCache
import com.yinyue.player.script.ScriptManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File

/** 当前播放状态（播放页 / 迷你条订阅） */
data class NowPlaying(
    val musicId: Long = 0,
    val songName: String = "",
    val artistName: String = "",
    val lyricText: String? = null,
    val linksSummary: String = "",
    val switching: Boolean = false,
    val exhausted: Boolean = false,
    val exhaustedReason: String = "",
    val mvMode: Boolean = false,
    /** 时长基准（平台元数据，毫秒）：AudioLink/DASH 分片读出的时长常不准，界面以此为准 */
    val durationMs: Long? = null,
    /** 歌词手动校准偏移（毫秒，正 = 歌词提前显示）：MV 有片头时用户可自行校准 */
    val lyricOffsetMs: Long = 0,
    /** 封面地址（平台元数据；为空时 UI 回退为黑胶/渐变占位） */
    val coverUrl: String? = null,
    /** 链接状态徽标（本地缓存 / 在线 / 已失效，v3.0 §11 播放页要求） */
    val linkState: String = "",
    /** MV 当前音轨 URL（后台自动降级为纯音频时复用，§7.1） */
    val mvAudioUrl: String? = null,
    /** 正在播放的 AudioLink id（音源列表据此标「播放中」；按平台判断会把同平台多条全部误标） */
    val playingLinkId: Long? = null,
)

/**
 * 播放协调器（v3.0 §7 切源状态机）。
 *
 * 音频线（音源1）：URL 失效 → 下一条 AudioLink（音质/脚本优先级/响应时间，无感续播）
 * → 全部失败 → 自动用音源2 的 B站音轨兜底（文档 F5「双源互为兜底」§7.2 状态机）
 * → 音轨也失败 → EXPIRED + 终态提示。
 *
 * MV 线（音源2/兜底）：独立播放 DASH 双流。
 */
class PlaybackCoordinator private constructor(private val context: Context) {

    private val db = AppDatabase.get(context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mvSourceStore = MvSourceStore(context.applicationContext)
    private val lyricsLoader = LyricsLoader(context.applicationContext, scope) { lyric ->
        _nowPlaying.value = _nowPlaying.value.copy(lyricText = lyric)
    }

    private val _nowPlaying = MutableStateFlow(NowPlaying())
    val nowPlaying: StateFlow<NowPlaying> = _nowPlaying

    private var currentMusicId: Long = 0

    /** 当前正在播的 MV（MV 没有 musicId，播完续播 / 单曲循环要靠这份引用） */
    private data class MvRef(val bvid: String, val title: String, val author: String, val coverUrl: String?)

    @Volatile
    private var currentMv: MvRef? = null

    /** 最近一次 B站风控退避提示（"B站退避中，剩余 Ns"），失败时透传到界面 */
    @Volatile
    private var lastMvRateLimitMessage: String? = null

    /**
     * 串行化播放操作：快速连续切歌 / 切源 / 切形态时取消上一轮起播协程，
     * 避免旧协程把新歌状态覆盖回去（切歌竞态）。
     */
    private var playJob: Job? = null

    /** 连续自动跳歌计数（起播成功清零；见 AutoSkipGuard） */
    @Volatile
    private var autoSkipFailCount: Int = 0

    /**
     * 断流型提前结束计数：同一首歌连续"没播完就 ENDED"的次数（换歌清零、上限 3 次）。
     * CDN 把流截断 → 播放器读到 EOF → ENDED，被当成自然播完就切下一首
     * （用户报告"部分音乐一半就下一首"，0.13.44 修掉时长裁剪后仍现，2026-10-31 归因于此）。
     */
    @Volatile
    private var prematureEndCount: Int = 0

    /**
     * 本链最近一次起播请求的纪元（playResolved 里写入）。快速连切时若已被更新的请求取代
     * （PlayerController.lastStartEpoch > 此值），旧链在关键分支前静默退出（2026-11-08）。
     */
    @Volatile
    private var lastStartEpoch: Int = 0

    /**
     * 瞬时抖动重试标记（用户报告"播放着自动下一首时概率暂停，怀疑切歌逻辑导致所有音源失效"，
     * 2026-11-07）：自动续播瞬间网络/CDN 抖动会让全部候选起播等待超时 → 误判"所有音源失效"
     * → exhaust 暂停（用户点播放重试就成功=瞬时抖动）。全部候选失败后先做**一次**延迟重试
     * （重走解析链），仍失败才走 autoSkip/exhausted。换歌与起播成功时清零，防死循环。
     */
    @Volatile
    private var jitterRetryUsed: Boolean = false

    /**
     * 最近一次用户切歌时刻（nextTrack/previousTrack/playQueueItemAt 写入）：
     * 3s 内再次切歌 = 连切模式——竞速预算减半、跳过慢轮/宽限/抖动重试，
     * 快速失败进兜底（本地缓存音轨秒起）。连切的用户在快速找歌，慢路径不可接受。
     * （仅用户手势刷新：ENDED/autoSkip 传 fromUser=false，防跳歌链自我维持连切，2026-11-15）
     */
    @Volatile
    private var lastSwitchAtMs: Long = 0L

    /**
     * 上上次用户切歌时刻：连切判定的锚点（rapidSwitching 传 prev 而不是 last）。
     * 2026-11-15 冒烟发现：单次手势自己刷新 lastSwitchAtMs 后判定 0ms<3s 恒真——
     * 单点一次「下一首」也会进连切（跳过慢轮），加重起播失败直接跳歌。
     * 连切的本意是"短时间内多手势"：判定锚点必须是上上次手势。
     */
    @Volatile
    private var prevSwitchAtMs: Long = 0L

    /**
     * 正在播放的网络直链（CacheDataSource 的 key）：起播成功时 markPlaying 纳入
     * 淘汰保护，切歌/起播新链时 clearPlaying。本地文件（file://）不经过缓存，不标记。
     */
    @Volatile
    private var playingCacheUrl: String? = null

    /**
     * 当前起播链的平台归属（根因⑪配套，2026-11-22 真机 22547 实锤）：播放中解析坏容器
     * （PARSING 族 UnrecognizedInputFormatException，mg 对山水之间/分手快乐整池返回
     * 非音频容器）要记到平台头上（platformRejectsBySong），否则断点重竞速的全新竞速
     * 不知道记仇，mg 以解析速度优势反复当选冠军（真机 race#3→#4 全 mg、分手快乐撞满
     * 2 次重试上限 →「播放中断且重试已耗尽」自动下一首跳歌）。带纪元戳：B站兜底/
     * 本地文件不经 playResolved 起播，纪元不匹配不记，防错记到脚本平台头上。
     */
    @Volatile
    private var playingLinkPlatform: String? = null

    @Volatile
    private var playingLinkPlatformEpoch: Int = Int.MIN_VALUE

    /**
     * 起播时长校验剔除的链（按歌分组，2026-11-20 真机实锤）：kw 对九张机稳定返回
     * 205s 剪辑版（查找表 244s），元数据谎报时长骗过候选侧 ±5s 窗口，每次竞速都赢
     * → 每次起播先白放 1.5-2s 错版本再被 ±5s 校验剔除 → "链接跳几次、时长变几次"。
     * 剔除过的 link.id 在本歌后续起播中不再进候选（下次点歌直接从其余候选竞速，
     * 首次起播即正确源）；换歌自然隔离（key=musicId），Map 有界（=曲库数）。
     */
    private val durationRejectedBySong = java.util.concurrent.ConcurrentHashMap<Long, MutableSet<Long>>()

    /**
     * 平台级剔除计数（按歌分组，根因⑩）：同平台被时长校验剔除 ≥2 条 = 该平台对本歌的
     * 池大概率整池坏版本，亚军接播时该平台剩余候选降级到队尾，先试其他平台。
     */
    private val platformRejectsBySong =
        java.util.concurrent.ConcurrentHashMap<Long, java.util.concurrent.ConcurrentHashMap<String, Int>>()

    private fun platformRejectsFor(musicId: Long): Map<String, Int> =
        platformRejectsBySong[musicId] ?: emptyMap()

    /**
     * 播放中错误断点重竞速计数（2026-11-15 真机日志）：起播成功后播到中途/尾部的错误
     * （缓存 span 被删 FILE_NOT_FOUND、CDN 断流等）旧版无任何恢复路径——播放器停在 IDLE
     * 直到用户手动点播放。监听错误流后同曲从当前位置重走解析链，上限 2 次防死循环。
     */
    @Volatile
    private var midPlaybackRetryCount: Int = 0

    /** 切歌模式：StateFlow 让播放页图标可重组订阅（2026-11-15 用户报告"点击切歌方式无反应，
     *  退出重进才更新"——旧版是普通 @Volatile var，Compose 感知不到变化）。 */
    private val _playMode = kotlinx.coroutines.flow.MutableStateFlow(PlayMode.DEFAULT)
    val playModeFlow: kotlinx.coroutines.flow.StateFlow<PlayMode> = _playMode

    /** 兼容既有内部读法（同步值语义不变） */
    private var playMode: PlayMode
        get() = _playMode.value
        @kotlin.jvm.JvmName("assignPlayMode") set(v) { _playMode.value = v }

    @Volatile
    private var fallbackProbeJob: Job? = null

    @Volatile
    private var fallbackProbeCandidate: MvLink? = null

    init {
        PlaybackQueue.onCurrentRemoved = {
            PlayerController.stopAndClear()
            _nowPlaying.value = _nowPlaying.value.copy(switching = false)
        }
        PlayerController.onNext = { nextTrack() }
        PlayerController.onPrevious = { previousTrack() }
        scope.launch {
            PlayerController.ended.collect { onTrackEnded() }
        }
        // 播放中错误断点恢复（2026-11-15 真机日志：红昭愿播到尾部缓存 span 被淘汰
        // → ERROR_CODE_IO_FILE_NOT_FOUND 空路径 → IDLE 停止，旧版无恢复路径，
        // 5 秒空窗后靠用户手动点播放）。起播已成功的曲子中途报错：同曲从当前位置
        // 重走解析链（断点重竞速），上限 2 次（playbackErrorRetryCount 起播成功清零）。
        scope.launch {
            PlayerController.errors.collect { err ->
                val mid = _nowPlaying.value
                if (mid.musicId <= 0L) return@collect          // MV 线有自己的恢复路径
                if (mid.exhausted) return@collect              // 起播链失败分支已在处理
                if (err.epoch != PlayerController.lastStartEpoch) return@collect // 旧纪元错误
                // 根因⑪（2026-11-22 真机 22547 实锤）：解析坏容器（3000-3999 PARSING 族，
                // UnrecognizedInputFormatException 实锤 3003）此前不计任何剔除 → 断点重竞速
                // 走全新竞速，mg 坏池以解析速度优势反复当选冠军（山水之间 race#3→#4 撞 2 次；
                // 分手快乐撞满 2 次重试上限 →「播放中断且重试已耗尽」自动下一首跳歌）。
                // 与 ±5s 时长剔除/起播失败同性质 = 该平台对本歌池子可疑：链级记仇
                // （durationRejectedBySong，坏链不再进候选）+ 平台级计数（platformRejectsBySong，
                // ≥2 降级；全新竞速冠军挑选配套 pickRaceChampion，测试钉住）。仅记脚本平台：
                // 纪元不匹配（B站兜底/本地文件起播）不记，防错记。
                val parseFailPlatform = playingLinkPlatform
                if (parseErrorCountsTowardPlatformReject(err.errorCode) &&
                    err.epoch == playingLinkPlatformEpoch &&
                    parseFailPlatform != null && parseFailPlatform != "local"
                ) {
                    platformRejectsBySong.getOrPut(mid.musicId) { java.util.concurrent.ConcurrentHashMap() }
                        .merge(parseFailPlatform, 1, Int::plus)
                    mid.playingLinkId?.let { lid ->
                        durationRejectedBySong.getOrPut(mid.musicId) { java.util.Collections.synchronizedSet(HashSet<Long>()) }
                            .add(lid)
                    }
                    android.util.Log.w(
                        "YY-END",
                        "解析坏容器计平台剔除：$parseFailPlatform（剔次=${platformRejectsFor(mid.musicId)[parseFailPlatform]}）「${mid.songName}」",
                    )
                }
                // 重试耗尽（2026-11-15 用户报告"第一首歌 seek 后半段直接暂停"）：
                // 旧版重试用尽后播放器停在 IDLE 无人恢复 = 用户看到"暂停"。
                // 播放中断且 2 次断点重试都没救回来 = 该曲已无法继续播 → 自动下一首。
                if (midPlaybackRetryCount >= 2) {
                    // 耗尽自动下一首必须走熔断（2026-11-15 次生 bug 实锤）：
                    // 队列仅 1 首（或列表循环回自己）时 nextTrack → 重播自己 → 再失败
                    // → 再 nextTrack → 无限循环。与起播失败路径共用 AutoSkipGuard 计数。
                    if (AutoSkipGuard.shouldSkip(autoSkipFailCount, PlaybackQueue.items.value.size)) {
                        autoSkipFailCount++
                        android.util.Log.i(
                            "YY-END",
                            "播放中断且重试已耗尽，「${mid.songName}」自动下一首（连续第 $autoSkipFailCount 首）",
                        )
                        nextTrack(fromUser = false)
                    } else {
                        android.util.Log.i("YY-END", "播放中断且重试已耗尽，「${mid.songName}」熔断暂停")
                        PlayerController.pauseKeepItem()
                        _nowPlaying.value = mid.copy(
                            switching = false,
                            exhausted = true,
                            exhaustedReason = "播放中断且恢复失败，点播放重试",
                        )
                    }
                    return@collect
                }
                midPlaybackRetryCount++
                val resumePos = PlayerController.position.value
                    .coerceIn(0L, (mid.durationMs ?: 0L).takeIf { it > 0L } ?: Long.MAX_VALUE)
                // 缓存损坏自愈（2026-11-15 模拟器复现真机"播到尾部 FILE_NOT_FOUND 空路径"）：
                // SimpleCache 索引与文件系统不同步时，同一坏 span 每次断点重试都在同位置复现
                // （重试只是从坏缓存再读一遍）——先删当前 URL 的缓存条目，重试走网络重取。
                val curUrl = PlayerController.state.value.currentUrl
                if (err.errorCode == androidx.media3.common.PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND &&
                    !curUrl.isNullOrBlank() && !curUrl.startsWith("file://")
                ) {
                    android.util.Log.w("YY-END", "FILE_NOT_FOUND：清除疑似损坏的缓存条目后重试 ${curUrl.take(80)}")
                    runCatching { com.yinyue.player.player.cache.MusicCache.evictKey(context, curUrl) }
                }
                // 尾部死区直切（2026-11-16 模拟器实锤"错误循环同一首"，IO 族 2005 也命中）：
                // 流声明 276s 实际数据只到 ~258s——播到数据尽头报 IO 错误，resumePos 已被
                // hold/重试推到声明末尾（276s）→ 断点重试 seek 到同位置 → 尾部 Range 依旧
                // 读不到 → 再错误 → 死循环，ENDED 永不触发。位置已贴近流声明末尾（±2s 内）
                // 时，尾部数据不可恢复 → 跳过重试直接切歌。
                val ioFamily = err.errorCode in 2000..2999
                val nearTail = (mid.durationMs ?: 0L) > 0L && (mid.durationMs!! - resumePos) <= 2_000L
                if (ioFamily && nearTail) {
                    android.util.Log.w(
                        "YY-END",
                        "IO错误@尾部（pos=${resumePos / 1000}s ≈ dur ${mid.durationMs!! / 1000}s），尾部数据不可恢复 → 自动下一首",
                    )
                    nextTrack(fromUser = false)
                    return@collect
                }
                android.util.Log.w(
                    "YY-END",
                    "播放中错误 ${err.errorCode} @${resumePos / 1000}s，「${mid.songName}」断点重竞速（第 $midPlaybackRetryCount 次）",
                )
                play(mid.musicId, resumePos)
            }
        }
        // 播放停滞检测（2026-11-15 终极实锤"快进到后段循环同一首不切歌"）：
        // B站直链 URL 带签名 deadline（~15 分钟），播放到后段时未缓存段需要网络 Range 读——
        // URL 临近过期/CDN 拒绝尾部 Range 时**读流卡死且无任何事件**（无 ENDED、无 error），
        // 播放器卡在尾部 → 永不切歌（用户感知"循环同一首"）。
        // 检测：isPlaying 中 position 连续 15s 不推进 → 视为流卡死 → 同曲断点重竞速（换 URL 重读），
        // 限 2 次（复用 midPlaybackRetryCount，换歌/起播成功清零），耗尽走熔断暂停。
        scope.launch {
            var lastPos = -1L
            var lastProgressAt = 0L
            var tailStallSince = 0L
            while (true) {
                kotlinx.coroutines.delay(3_000)
                val mid = _nowPlaying.value
                val st = PlayerController.state.value
                val pos = PlayerController.position.value
                val now = System.currentTimeMillis()
                if (mid.musicId <= 0L || mid.exhausted || mid.mvMode) {
                    tailStallSince = 0L
                    lastPos = pos
                    lastProgressAt = now
                    continue
                }
                // 尾部 BUFFERING 停滞直切（2026-11-19 实锤"拖动进度条到绝对末尾永久卡死"）：
                // seek 落在流声明末尾 ±300ms 内而流实际数据更短（或尾部 Range 永读不满）时，
                // 播放器停在 BUFFERING——不 ENDED、不报错、无 IO 事件；v0.13.76 的
                // 「IO错误@尾部」（要错误事件）与下方播放停滞检测（要 isPlaying）都覆盖不到
                // → 永久卡死、永不切歌。判定口径见 tailStallSkip（纯函数，单测钉住）：
                // 未播放 + 缓冲中 + 贴尾 ≤2s + 驻留 ≥8s。驻留从条件首次满足起算，
                // 任一条件中断（起播到位/暂停/离开尾区）即清零。
                val tailStallLive = !st.isPlaying && st.buffering &&
                    (mid.durationMs ?: 0L) > 0L && (mid.durationMs!! - pos) <= TAIL_DEAD_ZONE_MS
                tailStallSince = if (tailStallLive) {
                    if (tailStallSince == 0L) now else tailStallSince
                } else {
                    0L
                }
                if (tailStallLive && now - tailStallSince >= TAIL_STALL_SKIP_MS) {
                    android.util.Log.w(
                        "YY-END",
                        "尾部 BUFFERING 停滞 ${TAIL_STALL_SKIP_MS / 1000}s+（pos=${pos / 1000}s ≈ dur " +
                            "${(mid.durationMs ?: 0L) / 1000}s，无 ENDED/无错误/seek 被忽略）" +
                            "→ 自动下一首「${mid.songName}」",
                    )
                    tailStallSince = 0L
                    lastPos = pos
                    lastProgressAt = now
                    nextTrack(fromUser = false)
                    continue
                }
                if (!st.isPlaying) {
                    lastPos = pos
                    lastProgressAt = now
                    continue
                }
                if (pos != lastPos) {
                    lastPos = pos
                    lastProgressAt = now
                    continue
                }
                if (now - lastProgressAt < 15_000) continue
                lastProgressAt = now
                if (midPlaybackRetryCount >= 2) {
                    android.util.Log.i("YY-END", "播放停滞且重试已耗尽，「${mid.songName}」熔断暂停")
                    PlayerController.pauseKeepItem()
                    _nowPlaying.value = mid.copy(
                        switching = false,
                        exhausted = true,
                        exhaustedReason = "播放停滞恢复失败，点播放重试",
                    )
                    continue
                }
                midPlaybackRetryCount++
                android.util.Log.w(
                    "YY-END",
                    "播放停滞（15s 无推进 @${pos / 1000}s，「${mid.songName}」）断点重竞速（第 $midPlaybackRetryCount 次）",
                )
                play(mid.musicId, pos)
            }
        }
        // 最近播放：起播且 musicId 变化时落一条记录（MV 不计入）
        scope.launch {
            var recordedId: Long = -1
            PlayerController.state.collect { st ->
                val id = _nowPlaying.value.musicId
                if (st.isPlaying && id > 0 && id != recordedId) {
                    recordedId = id
                    runCatching {
                        db.playRecordDao().record(PlayRecord(0, id, System.currentTimeMillis()))
                    }
                }
            }
        }
    }

    private fun launchPlay(block: suspend () -> Unit) {
        playJob?.cancel()
        playJob = scope.launch { withTransitionWakeLock { block() } }
    }

    private suspend fun recordPlayHistory(musicId: Long) {
        runCatching {
            db.playRecordDao().record(PlayRecord(0, musicId, System.currentTimeMillis()))
        }
    }

    private fun startFallbackProbe(music: MusicEntity) {
        fallbackProbeJob?.cancel()
        fallbackProbeCandidate = null
        fallbackProbeJob = scope.launch {
            fallbackProbeCandidate = runCatching { mvSourceStore.ensureLink(music) }.getOrNull()
        }
    }

    /** 在途的后台元数据补搜（per musicId 去重；完成/失败后移除，允许后续重试） */
    private val metadataSearchJobs = java.util.concurrent.ConcurrentHashMap<Long, kotlinx.coroutines.Job>()

    /**
     * audio_link 空库时的元数据补搜（疑点3a/1 配套，见 playInternal 内注释）：
     * 结果经 SearchDispatcher.search → mergeAndPersist 落库（music_entity + audio_link，
     * 归一 key 与既有实体对齐），当次起播（空库有界等待）与本曲兜底复核、下次起播都能拿到脚本源。
     * 返回在途 Job（同曲并发调用共享同一 Job），供空库路径 join 有界等待。
     */
    private fun scheduleBackgroundMetadataSearch(music: MusicEntity): kotlinx.coroutines.Job? {
        metadataSearchJobs[music.id]?.let { if (it.isActive) return it }
        android.util.Log.i(
            "YY-SPEED",
            "audio_link 为空：后台补搜元数据「${music.songName} ${music.artistName}」",
        )
        // 自引用收尾：Job 在 launch 后才有引用，经 holder 传入协程做完成后自清
        val self = arrayOfNulls<kotlinx.coroutines.Job>(1)
        val job = scope.launch {
            runCatching {
                com.yinyue.player.domain.search.SearchDispatcher.get(context).search(
                    com.yinyue.player.domain.search.UnifiedSearchRequest(
                        keyword = "${music.songName} ${music.artistName}",
                        mode = com.yinyue.player.domain.search.SearchMode.AUDIO_ONLY,
                    ),
                )
            }.onFailure {
                android.util.Log.w("YY-SPEED", "后台补搜失败：${it.message?.take(80)}")
            }
            self[0]?.let { metadataSearchJobs.remove(music.id, it) }
        }
        self[0] = job
        metadataSearchJobs[music.id] = job
        return job
    }

    private fun cancelFallbackProbe() {
        fallbackProbeJob?.cancel()
        fallbackProbeJob = null
    }

    /**
     * 切歌期间持一段 PARTIAL_WAKE_LOCK：息屏/后台时 CPU 不被挂起，
     * 否则「后台一下午后切歌」会因调度冻结卡住十几秒。90s 上限兜底自动释放。
     */
    private suspend fun <T> withTransitionWakeLock(block: suspend () -> T): T {
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "yinyue:track-transition")
        runCatching { wl.acquire(90_000L) }
        try {
            return block()
        } finally {
            runCatching { if (wl.isHeld) wl.release() }
        }
    }

    private fun playQueueItem(item: PlaybackQueue.Item) {
        when (item) {
            is PlaybackQueue.Item.Audio -> play(item.musicId, 0)
            is PlaybackQueue.Item.Mv -> playMv(item.bvid, item.title)
        }
    }

    suspend fun reloadPlayMode() {
        playMode = PlayMode.fromName(SettingsRepository.get(context).playMode())
    }

    fun currentPlayMode(): kotlinx.coroutines.flow.StateFlow<PlayMode> = playModeFlow

    fun setPlayMode(mode: PlayMode) {
        playMode = mode
        scope.launch { SettingsRepository.get(context).setPlayMode(mode.name) }
    }

    /** 循环切换：列表循环 → 单曲循环 → 随机 → 顺序 → 列表循环（对齐落雪） */
    fun cyclePlayMode() {
        setPlayMode(
            when (playMode) {
                PlayMode.LIST_LOOP -> PlayMode.SINGLE_LOOP
                PlayMode.SINGLE_LOOP -> PlayMode.RANDOM
                PlayMode.RANDOM -> PlayMode.LIST
                else -> PlayMode.LIST_LOOP
            },
        )
    }
    /** 切下一首。fromUser=true（车机/通知栏/手势）才刷新连切窗口——
     *  自然播完（ENDED）与失败自动跳歌（autoSkip）是系统行为，2026-11-15 真机日志实证：
     *  autoSkip 链每跳都调 nextTrack 刷新 lastSwitchAtMs → 后续每跳全程"连切模式"
     *  （跳过慢轮+B站兜底）→ 坏流直接判死 → 连锁跳歌不止。 */
    fun nextTrack(fromUser: Boolean = true): Boolean {
        if (fromUser) {
            // 记录 prev->last：连切判定锚点是上上次手势（单次手势不自我激活连切）
            prevSwitchAtMs = lastSwitchAtMs
            lastSwitchAtMs = System.currentTimeMillis()
        }
        val next = PlayModeLogic.nextIndex(
            PlaybackQueue.currentIndex.value,
            PlaybackQueue.items.value.size,
            playMode,
        ) ?: run {
            stopAtQueueEnd()
            return false
        }
        val item = PlaybackQueue.jumpTo(next) ?: return false
        playQueueItem(item)
        return true
    }

    fun previousTrack(fromUser: Boolean = true): Boolean {
        if (fromUser) {
            // 记录 prev->last：连切判定锚点是上上次手势（单次手势不自我激活连切）
            prevSwitchAtMs = lastSwitchAtMs
            lastSwitchAtMs = System.currentTimeMillis()
        }
        val prev = PlayModeLogic.previousIndex(
            PlaybackQueue.currentIndex.value,
            PlaybackQueue.items.value.size,
            playMode,
        ) ?: run {
            stopAtQueueEnd()
            return false
        }
        val item = PlaybackQueue.jumpTo(prev) ?: return false
        playQueueItem(item)
        return true
    }

    private suspend fun onTrackEnded() {
        val mv = currentMv
        if (currentMusicId == 0L && mv == null) return
        // 占位过渡/烧穿重入防护（2026-11-21 空 URI 占位修复配套，根因⑧）：
        // 修复后曲尾不再报 ENOENT（旧推进靠「IO错误@尾部」自愈），"播完"信号来自
        // ①live→blank 占位过渡（PlayerController.onPositionDiscontinuity）与
        // ②既有 STATE_ENDED。若解析下一首期间占位项被用户播放键恢复而烧穿到队列尽头，
        // ②会迟到重入 → 重复 nextTrack 连跳两首。切歌流程必先 stopAndClear→IDLE
        // （switching 窗口内不会出现合法 ENDED），故 switching 进行中的播完信号一律忽略。
        if (_nowPlaying.value.switching) {
            android.util.Log.i("YY-END", "ENDED 信号被忽略：切歌进行中（switching=true）")
            return
        }
        // 决策日志（2026-11-15 定位循环续播）：ENDED 后每个分支的走向必须可见
        android.util.Log.i(
            "YY-END",
            "ENDED pos=${PlayerController.position.value} buffered=${PlayerController.state.value.bufferedPositionMs} " +
                "dur=${PlayerController.state.value.durationMs} mode=$playMode prematureEndCount=$prematureEndCount",
        )
        // 断流型提前结束防护（用户报告"部分音乐一半就下一首"，0.13.44 修掉时长裁剪后仍现——
        // CDN 把流截断 → 播放器读到 EOF → ENDED，被当成自然播完）。自然播完时 endedPos ≈ durationMs；
        // 明显提前（<92% 且丢 10s 以上）先同曲从断点续播（playInternal 带断点重竞速并 seek 到断点），
        // 续播 1 次（换直链+清坏缓存）仍提前结束则放行走正常切歌，避免死循环与"重复播放"感知。NONE 模式不介入；MV 线有自己的重播逻辑。
        if (mv == null && currentMusicId != 0L && playMode != PlayMode.NONE) {
            // 占位过渡捕获的真实停止位置优先（2026-11-21 空 URI 占位修复配套）：
            // 曲尾自然过渡进占位项时（PlayerController.onPositionDiscontinuity），轮询位置
            // 已落到占位窗口（≈0ms），直接读 position 会把"提前结束"误判成"自然播完"。
            // consumeAutoAdvanceEndedPosMs 返回旧窗口真实停止位置（截断流=截断点），
            // 无占位过渡（单曲目 ENDED 等既有路径）返回 null → 回退轮询位置，行为不变。
            val endedPos = PlayerController.consumeAutoAdvanceEndedPosMs() ?: PlayerController.position.value
            val actualDur = PlayerController.state.value.durationMs
            val declaredDur = _nowPlaying.value.durationMs ?: 0L
            val dur = if (actualDur > 0L) actualDur else declaredDur
            // 上限 1 次（旧 3 次，2026-11-15 用户报告"自动播放一直重复播放同一首"）：
            // 断流给一次"重新解析换直链+清坏缓存"的恢复机会，再断就自动下一首——
            // 用户宁可听下一首，也不想反复卡在同一段。
            if (prematureEndCount < 1 && dur > 30_000L && endedPos > 10_000L &&
                endedPos < dur * 95 / 100 && dur - endedPos > 3_000L
            ) {
                // 缓存截断自愈（2026-11-15 模拟器复现真机"seek 后半段自动切歌"）：
                // 缓存 span 到 239s 截断而声明时长 254s → 播到 span 末端数据耗尽 ENDED
                // → premature 判定续播——但同坏缓存断点每次都在同位置再 ENDED，3 次后
                // 放行切歌（用户看到的"点后半段自动切歌"）。第一次续播可能是 URL 层问题
                //（重解析换直链）；第二次起说明缓存断点持久性损坏 → 先删该 key 缓存再续播，
                // 让重试走网络重取完整流，不再原地打转。
                if (prematureEndCount >= 1) {
                    val curUrl = PlayerController.state.value.currentUrl
                    if (!curUrl.isNullOrBlank() && !curUrl.startsWith("file://")) {
                        android.util.Log.w("YY-END", "连续提前结束：清缓存断点后重试 ${curUrl.take(80)}")
                        runCatching { com.yinyue.player.player.cache.MusicCache.evictKey(context, curUrl) }
                    }
                }
                prematureEndCount++
                android.util.Log.w(
                    "YY-END",
                    "提前结束 pos=${endedPos / 1000}s / dur=${dur / 1000}s，同曲从断点续播（第 $prematureEndCount 次）",
                )
                play(currentMusicId, endedPos)
                return
            }
        }
        when (playMode) {
            PlayMode.SINGLE_LOOP -> {
                if (mv != null) replayMv() else if (currentMusicId != 0L) play(currentMusicId, 0)
            }
            PlayMode.NONE -> stopAtQueueEnd()
            else -> {
                if (PlaybackQueue.items.value.isNotEmpty()) {
                    nextTrack(fromUser = false)
                } else if (mv != null) {
                    if (playMode == PlayMode.LIST) stopAtQueueEnd() else replayMv()
                } else {
                    stopAtQueueEnd()
                }
            }
        }
    }

    /** MV 播完续播：纯音频形态且有音轨直链则复用（免二次解析），否则重走 MV 播放 */
    private fun replayMv() {
        val mv = currentMv ?: return
        val now = _nowPlaying.value
        val audioUrl = now.mvAudioUrl
        if (!now.mvMode && !audioUrl.isNullOrBlank()) {
            launchPlay {
                _nowPlaying.value = _nowPlaying.value.copy(switching = true)
                val epoch = PlayerController.playUrl(audioUrl, mv.title, mv.author, now.durationMs)
                if (PlaybackStartWaiter.wait(epoch, 2_500L)) {
                    autoSkipFailCount = 0
                    _nowPlaying.value = _nowPlaying.value.copy(linksSummary = "B站音轨", switching = false, exhausted = false)
                } else {
                    _nowPlaying.value = _nowPlaying.value.copy(switching = false)
                }
            }
        } else {
            playMv(mv.bvid, mv.title, mv.author, mv.coverUrl)
        }
    }

    private fun stopAtQueueEnd() {
        PlayerController.stopAndClear()
        _nowPlaying.value = _nowPlaying.value.copy(
            linksSummary = "",
            switching = false,
            exhausted = false,
            exhaustedReason = "",
        )
    }

    fun play(musicId: Long, resumePositionMs: Long = 0) {
        launchPlay { playInternal(musicId, resumePositionMs) }
    }

    fun playQueueItemAt(index: Int) {
        // 同 nextTrack：手势记录 prev→last 链
        prevSwitchAtMs = lastSwitchAtMs
        lastSwitchAtMs = System.currentTimeMillis()
        when (val item = PlaybackQueue.jumpTo(index)) {
            is PlaybackQueue.Item.Audio -> play(item.musicId)
            is PlaybackQueue.Item.Mv -> playMv(item.bvid, item.title, item.artist)
            null -> Unit
        }
    }

    fun playMv(bvid: String, title: String, author: String = "B站 MV", coverUrl: String? = null) {
        currentMv = MvRef(bvid, title, author, coverUrl)
        launchPlay { playMvInternal(bvid, title, author, coverUrl) }
    }

    fun switchTo(linkId: Long) {
        launchPlay { switchToInternal(linkId) }
    }

    fun setDefaultSource(musicId: Long, linkId: Long) {
        scope.launch {
            val link = db.audioLinkDao().listByMusicOrdered(musicId).firstOrNull { it.id == linkId } ?: return@launch
            val music = db.musicDao().findById(musicId) ?: return@launch
            db.musicDao().update(music.copy(defaultSourceId = "${link.platform}:${link.remoteTrackId}"))
        }
    }

    /** 一键拉黑（永久）：音源列表点「拉黑」，**立即生效**——
     *  ① 清锁定直链与组合缓存（否则 resolve 命中缓存，切歌仍会返回被拉黑的链接）；
     *  ② 被拉黑的是默认源 → 清空默认源（下次播放按常规优先级重新锁定）；
     *  ③ 若拉黑的是当前播放中的链接，自动切下一首（用户拉黑 = 不想听这个）。
     *  拉黑行仍在音源列表可见（可解除拉黑）。 */
    fun blacklistLink(linkId: Long) {
        scope.launch {
            db.audioLinkDao().setBlacklisted(linkId, true)
            SourceHealth.clearLock(context, linkId)
            MusicUrlResolver.invalidateCombo(linkId)
            // 被拉黑的是默认源 → 清空 defaultSourceId（重新锁定其他源）
            val link = db.audioLinkDao().findById(linkId)
            if (link != null) {
                val blackKey = "${link.platform}:${link.remoteTrackId}"
                val music = currentMusicId.takeIf { it != 0L }?.let { db.musicDao().findById(it) }
                if (music?.defaultSourceId == blackKey) {
                    db.musicDao().update(music.copy(defaultSourceId = null))
                }
            }
            if (_nowPlaying.value.playingLinkId == linkId && playMode != PlayMode.NONE) {
                // 系统自动切走（拉黑当前播放）：不刷新连切窗口
                if (currentMv == null && nextTrack(fromUser = false)) return@launch
            }
        }
    }

    /** 解除拉黑（音源列表长按/设置）：仅恢复该链接 */
    fun unblacklistLink(linkId: Long) {
        scope.launch { db.audioLinkDao().setBlacklisted(linkId, false) }
    }

    suspend fun isDefaultSource(musicId: Long, link: AudioLink): Boolean {
        val music = db.musicDao().findById(musicId) ?: return false
        return music.defaultSourceId == "${link.platform}:${link.remoteTrackId}"
    }

    fun toggleMvMode() {
        launchPlay { toggleMvModeInternal() }
    }

    fun adjustLyricOffset(deltaMs: Long) {
        _nowPlaying.value = _nowPlaying.value.copy(
            lyricOffsetMs = (_nowPlaying.value.lyricOffsetMs + deltaMs).coerceIn(-30_000L, 30_000L),
        )
    }

    fun resetLyricOffset() {
        _nowPlaying.value = _nowPlaying.value.copy(lyricOffsetMs = 0)
    }

    /** 后台/锁屏降级为纯音频：丢视频流，音频从当前进度续播（省流量省电） */
    fun downgradeToAudioOnly() {
        scope.launch {
            val now = _nowPlaying.value
            if (!now.mvMode) return@launch
            val audioUrl = now.mvAudioUrl ?: return@launch
            val pos = PlayerController.position.value
            android.util.Log.i("YinYue", "downgradeToAudioOnly: video dropped at ${pos}ms, audio keeps playing")
            val epoch = PlayerController.playUrl(audioUrl, now.songName, now.artistName, now.durationMs, now.coverUrl)
            if (pos > 0) PlayerController.seekTo(pos)
            if (!PlaybackStartWaiter.wait(epoch, 2_500L)) {
                android.util.Log.w("YinYue", "downgradeToAudioOnly failed; restore MV mode")
                _nowPlaying.value = now.copy(mvMode = true)
                return@launch
            }
            _nowPlaying.value = now.copy(
                linksSummary = "B站音轨（后台省流）",
                switching = false,
                mvMode = false,
                linkState = "在线",
            )
        }
    }
    /**
     * 链接演唱者是否匹配实体：以原唱为准 —— 原唱链接全保留，他人翻唱限量且不自动播放。
     * artistKey 缺失时用会话 rawCache 回填，取不到一律放行（不误杀）。
     */
    private fun linkArtistMatchesEntity(link: AudioLink, music: MusicEntity): Boolean {
        val entityKey = NameCleaner.coreKey(music.artistName)
        val linkKey = link.artistKey.takeIf { it.isNotBlank() }
            ?: MusicUrlResolver.rawCache[link.platform]?.get(link.remoteTrackId)?.artistName
                ?.let { NameCleaner.coreKey(it) }
            ?: return true
        if (entityKey.isBlank()) return true
        return linkKey == entityKey || linkKey.contains(entityKey) || entityKey.contains(linkKey)
    }

    private fun localFileOf(link: AudioLink): File? {
        val path = link.localPath?.takeIf { it.isNotBlank() } ?: return null
        val file = File(path)
        return if (file.exists() && file.length() > 0) file else null
    }

    /**
     * 起播主干：本地文件 → 快速竞速（并行解析+探测，取最先可播）→ 慢速全量补试 → B站音轨兜底。
     *
     * 性能目标：3~5s 内起播。并行检测绝不串行叠加；探测硬超时只降级放行，
     * 不当「死链」证据（弱网/证书/首包慢都可能刚好卡满预算）。
     */
    private suspend fun playInternal(musicId: Long, resumePositionMs: Long) {
        // 入口日志（2026-11-15 定位循环续播）：每次起播的曲目/断点/来源必须可见。
        // 栈取 12 帧并过滤协程机械帧（invokeSuspend/access/resumeWith 等），露出真实调用链
        // （onTrackEnded→nextTrack→play / playQueueItemAt / 错误监听等）——诊断"界面与音源错位"。
        android.util.Log.i(
            "YY-END",
            "playInternal id=$musicId resume=$resumePositionMs caller=" +
                Exception().stackTrace
                    .drop(1)
                    .filter {
                        !it.className.contains("Continuation") && !it.methodName.contains("invokeSuspend") &&
                            !it.methodName.contains("resumeWith") && !it.methodName.contains("access$") &&
                            it.className.contains("PlaybackCoordinator")
                    }
                    .take(5)
                    .joinToString("<") { "${it.methodName}:${it.lineNumber}" },
        )
        currentMv = null
        val sameSong = currentMusicId == musicId
        if (!sameSong) {
            prematureEndCount = 0 // 换歌即清"提前结束"计数（3 次上限针对同一首歌）
            // 换歌清"播放中错误重试"计数，并解除上一首的淘汰保护
            midPlaybackRetryCount = 0
            playingCacheUrl?.let { MusicCache.clearPlaying(it) }
            playingCacheUrl = null
        }
        currentMusicId = musicId
        val fromIdx = PlaybackQueue.currentIndex.value
        if (PlaybackQueue.syncIndexToAudio(musicId)) {
            android.util.Log.i(
                "YY-QUEUE",
                "队列下标对齐 ${fromIdx + 1} → ${PlaybackQueue.currentIndex.value + 1}（musicId=$musicId）",
            )
        }
        val music = db.musicDao().findById(musicId) ?: return
        val bootT0 = System.currentTimeMillis()
        // 全局预算：本地文件是 0 延迟快路径，不占用；所有在线解析/起播都必须在 deadline 内完成。
        // （var：空库补搜的有界等待会按实际等待时长豁免回预算——兜底路径本就要等 2-5s，
        //   不豁免的话等待吃光预算，重取的候选竞速/慢轮全被截断，等于白等。）
        var deadlineAt = bootT0 + TOTAL_BOOT_BUDGET_MS
        val autoSwitch = SettingsRepository.get(context).autoSwitchSource()
        // 查找表基准时长（用户方案"标准原版时长查找表"）：候选侧窗口过滤 + 起播侧
        // ±5s 校验共用同一基准；官方网站精确匹配（wy→kg→kw→tx），结果写回实体持久化。
        // F 根因修复（2026-11-19/20，模拟器 11/11 复现）：候选准备阶段不得有任何一次性
        // 高成本调用。两段实证的冷进程黑洞：①旧版在此同步查官网（wy 搜索 ~0.6s 网络）；
        // ②keyOf→normalizeSong 里 opencc4j 繁转简词典**首次调用加载 ~3.3s**（instrumentation:
        // instantBaseline.keyOf 3326ms，第二次 1ms）。两段合计把 TOTAL_BOOT_BUDGET_MS 4.5s
        // 吃光 → 竞速被截断成"无可播"假阴性 → 慢轮跳过 → B站兜底起播且复核无自愈 →
        // 首曲整曲停留 bilivideo。修复：基准获取 0 网络成本（会话表 → 实体聚合众数）、
        // 官网校准后台跑（calibrateInBackground，命中写回会话表/实体表）、OpenCC 词典由
        // App.onCreate 后台预热（NormalizerWarmup），起播路径三段全部归零。
        val baselineDuration = StandardDurationResolver.instantBaseline(
            music.songName, music.artistName, music.durationMs,
        )
        StandardDurationResolver.calibrateInBackground(
            context, music.songName, music.artistName, music.durationMs,
        )

        // startPosition 语义收紧（2026-11-15 用户实锤"快进进度条切到后段进入循环"）：
        // 旧版 sameSong 时取 position.value——列表循环队列仅 1 首（或随机选中自己）时，
        // ENDED 后 nextTrack 重播自己 → startPosition=位置残留（贴流末尾）→ 起播即 EOF
        // → ENDED → 再重播再恢复残留 → 每 250ms 一轮无限循环；seek 前半段不触发 ENDED
        // 所以"前面不会"。现在 resume=0 一律从头起播（暂停恢复走播放键 resume，
        // 断点续播由调用方显式传位置），列表循环单首歌=正常从头重播。
        val startPosition = resumePositionMs.coerceAtLeast(0L)
        if (!sameSong) {
            PlayerController.stopAndClear()
            // 换歌清掉"瞬时抖动重试"标记：抖动重试每个新曲只给一次，防死循环
            jitterRetryUsed = false
        }
        lastStartEpoch = PlayerController.lastStartEpoch

        _nowPlaying.value = _nowPlaying.value.copy(
            musicId = musicId,
            songName = music.songName,
            artistName = music.artistName,
            switching = true,
            durationMs = music.durationMs,
            coverUrl = music.coverUrl,
        )
        lyricsLoader.beginTrack(musicId)

        val hasScript = ScriptManager.get(context).enabledScripts().isNotEmpty()
        if (hasScript) startFallbackProbe(music)

        // 候选准备（可重入）：本地文件与远端候选的完整推导。空库补搜等待后重跑一次，
        // 让"当次起播"用上刚落库的脚本源，而不是 31ms 直进兜底（第 2 轮冒烟 item1/10 实锤）。
        suspend fun prepareCands(): PreparedCands {
            val links0 = db.audioLinkDao().listValidByMusicOrdered(musicId)
            // 先提默认源：用户指定过默认音源的歌曲，优先从它开始（命中锁定直链则秒起播）
            val defKey = music.defaultSourceId
            val links1 = if (defKey != null) {
                val idx = links0.indexOfFirst { "${it.platform}:${it.remoteTrackId}" == defKey }
                if (idx > 0) listOf(links0[idx]) + links0.filterIndexed { i, _ -> i != idx } else links0
            } else {
                links0
            }
            val ordered = SourceOrdering.ordered(
                links1,
                ScriptManager.get(context).platformPriorities(),
                { localFileOf(it) != null },
                baselineDurationMs = baselineDuration,
            )
            // 排序后再提一次默认源（排序会打乱原顺序，两次都做才能保证默认源真正在最前）
            val links1b = if (defKey != null) {
                val idx = ordered.indexOfFirst { "${it.platform}:${it.remoteTrackId}" == defKey }
                if (idx > 0) listOf(ordered[idx]) + ordered.filterIndexed { i, _ -> i != idx } else ordered
            } else {
                ordered
            }

            val localLinks = links1b.filter { localFileOf(it) != null }
            val remoteOriginal = links1b
                .filter { localFileOf(it) == null && linkArtistMatchesEntity(it, music) }
                .take(8)
            val remoteCovers = links1b
                .filter { localFileOf(it) == null && !linkArtistMatchesEntity(it, music) }
                .take(3)
            // 时长校验剔除过的链不再进候选（见 durationRejectedBySong 注释）：kw 205s 剪辑版
            // 元数据谎报骗过候选窗口，不剔除的话每次竞速都赢、每次都白放几秒再被踢。
            val rejectedHere = durationRejectedBySong[musicId] ?: emptySet<Long>()
            val validCands = pruneDurationRejected(remoteOriginal + remoteCovers, rejectedHere) { it.id }
            // 冷启动全链 EXPIRED 残留救援（疑点1 定案+修复，2026-11-21 冒烟 j15b 实锤）：
            // 候选为空时取该曲 EXPIRED 残留链（无本地文件）前几条进竞速重新解析——成功即
            // markPlayable 回 REMOTE 并起播，失败保持 EXPIRED 照旧进兜底；竞速预算纪律不变。
            val rescueLinks = if (validCands.isEmpty() && hasScript) {
                val rescue = expiredRescueCandidates(
                    validCount = validCands.size,
                    expiredNoLocal = db.audioLinkDao().listByMusicOrdered(musicId)
                        .filter { it.cacheState == CacheState.EXPIRED && localFileOf(it) == null && it.id !in rejectedHere },
                )
                if (rescue.isNotEmpty()) {
                    android.util.Log.i(
                        "YY-SPEED",
                        "候选为空：救援 ${rescue.size} 条 EXPIRED 残留链重新解析（${music.songName}）",
                    )
                }
                rescue
            } else {
                emptyList()
            }
            return PreparedCands(localLinks, validCands, rescueLinks)
        }

        var cands = prepareCands()
        var attemptedAny = 0
        // audio_link 空库补搜 + 有界等待（疑点1/6 根因修复，第 2 轮冒烟 item1/item10 实锤）：
        // 候选与残留链都为空（新装/清库/换机恢复）时旧版 31ms 即进 B站兜底，脚本源永无机会；
        // 第 1 轮修复只把补搜放后台、当次起播不等待 → 复核事后缓存 REMOTE 但当次不重播
        // （九张机 R1 兜底 221s，R2/R3 才恢复 kw）。修复：仍不阻塞"候选准备"（F 根因纪律，
        // 有候选的正常路径零变化），仅在**空库特例**里有界等待补搜落库（等待与 B站兜底
        // 解析 2-5s 同量级）后重取候选走正常竞速；等待时长从全局预算中豁免（兜底本就要等）。
        if (needsBackgroundMetadataSearch(validCount = cands.validCands.size, rescueCount = cands.rescueLinks.size, hasScript = hasScript)) {
            val searchJob = scheduleBackgroundMetadataSearch(music)
            val waitMs = metadataSearchWaitMs(remainingBootMs(deadlineAt))
            if (searchJob != null && waitMs != null) {
                android.util.Log.i(
                    "YY-SPEED",
                    "audio_link 空库：等待后台补搜落库（≤${waitMs}ms）后当次重取候选（${music.songName}）",
                )
                val t0 = System.currentTimeMillis()
                runCatching { kotlinx.coroutines.withTimeoutOrNull(waitMs) { searchJob.join() } }
                val waitedMs = System.currentTimeMillis() - t0
                if (waitedMs > 0) deadlineAt += waitedMs
                cands = prepareCands()
                android.util.Log.i(
                    "YY-SPEED",
                    "补搜等待 ${waitedMs}ms → 重取候选 ${cands.remoteCands.size} 条（${music.songName}）",
                )
            }
        }
        val localLinks = cands.localLinks
        val remoteCands = cands.remoteCands
        // 本歌本次起播是否发生过时长校验剔除（根因⑤，2026-11-21 真机 15:32 会话实锤）：
        // 山水之间连按 5 次，每次撞上不同的 kw 坏链（229s→200s→213s），最后一次连切+
        // 亚军烧尽+慢轮被连切砍掉 → 全部候选失败 634ms → YY-SKIP。剔除证明"元数据在
        // 说谎、正确源在慢平台"，此时连切不得再砍慢轮——慢轮是找到正确源的唯一路径。
        var hadDurationReject = false

        suspend fun playResolved(
            link: AudioLink,
            resolved: MusicUrlResolver.Resolved,
            startPos: Long,
            deadlineAt: Long,
        ): Boolean {
            attemptedAny = 1
            MusicCache.registerKey(musicId, resolved.url)
            // playUrl 的 setMediaItem 已带 coverUrl（一次到位）。旧版在其后再
            // replaceCurrentMediaItem——media3 replaceMediaItem 会**保留播放位置**：
            // 同曲重播（resume=0 意图从头）时位置被拉回流末尾残留值 → 立即 EOF ENDED
            // → 再重播 → 无限循环（用户 2026-11-15 报告"调进度后半段进入循环"）。
            val epoch = PlayerController.playUrl(resolved.url, music.songName, music.artistName, music.durationMs, music.coverUrl)
            if (startPos > 0) PlayerController.seekTo(startPos)
            lastStartEpoch = epoch
            // 根因⑪配套：记录本次起播链的平台归属（与纪元绑定，播放中解析错误据此计平台剔除）
            playingLinkPlatform = link.platform
            playingLinkPlatformEpoch = epoch
            // 疑点7 口径统一（第 3 轮冒烟实锤 07:17:32/07:23:02 亚军接播 #2@kw→#3@kw）：
            // 起播失败此前不计平台剔除计数 → 同平台坏池在"0字节卡死/起播超时"形态下
            // 可以连踢任意多条（root cause ⑩ 只覆盖 ±5s 时长剔除形态）。真实起播失败
            // （有起播窗且未被新请求取代）与时长剔除同性质 = 该平台对本歌池子可疑，
            // 计入计数 ≥2 即降级（pickNextRunnerUp 语义不变，由测试钉住）。
            val startWindowMs = budgetWithin(deadlineAt, AWAIT_START_TIMEOUT_MS, MIN_BOOT_AWAIT_MS)
            if (!awaitStartWithin(epoch, deadlineAt, AWAIT_START_TIMEOUT_MS, MIN_BOOT_AWAIT_MS)) {
                if (startFailureCountsTowardPlatformReject(startWindowMs, supersededByNewerRequest(lastStartEpoch))) {
                    platformRejectsBySong.getOrPut(musicId) { java.util.concurrent.ConcurrentHashMap() }
                        .merge(link.platform, 1, Int::plus)
                }
                return false
            }
            // 时长校验 = 用户方案"标准原版时长查找表"（2026-11-15）落地：
            // 查找表 = 实体聚合时多平台时长**众数**（SearchDispatcher.bestDurationOf，
            // 多平台一致的那个即网上可查的标准原版时长），持久化在 music.durationMs 跨会话使用。
            // 起播就绪后用播放器读到的**流实际时长**与查找表比对，超过**秒级误差（±5s）**
            // 即剔除该候选（走下一候选/兜底）——筛出来的只能是标准原版。
            // ±5s 秒级容差覆盖平台间编码/片头差异（1-3s）；B站兜底流不走本路径（MV 音轨
            // 与原曲本就有 ±15s 内容差异，兜底"有得听就行"）。
            run {
                // 流时长未就绪有界等待（2026-11-22 用户快速切换实测：6/6 次校验被 0ms
                // 跳过——mp3 流起播后 ~1-2s 才解析出时长，校验跑在前面 ±5s 判据全失效，
                // 错版本（89s/205s 片段）会整曲裸奔）。基线在 v0.13.86（时长只补缺失+
                // 官方校准唯一权威）后已可信，等待安全；超时仍 ≤1s（真无时长信息的流）
                // 才保留跳过 + 可观测日志。
                var streamDur = PlayerController.state.value.durationMs
                if (durationVerifyWaitNeeded(streamDur, baselineDuration)) {
                    val waited0 = System.currentTimeMillis()
                    repeat(DURATION_WAIT_POLLS) {
                        kotlinx.coroutines.delay(DURATION_WAIT_STEP_MS)
                        streamDur = PlayerController.state.value.durationMs
                        if (streamDur > 1_000L) return@repeat
                    }
                    if (streamDur > 1_000L) {
                        android.util.Log.i(
                            "YY-END",
                            "流时长等待就绪：${streamDur / 1000}s（等待 ${System.currentTimeMillis() - waited0}ms）「${music.songName}」",
                        )
                    }
                }
                // 校验基准现取现用（2026-11-20 真机实锤）：playInternal 开头捕获的基准可能
                // 早于后台校准回填——九张机捕获实体聚合 220s，校准 244s 在校验前已落会话表，
                // 校验却用 220s；大鱼捕获 295s、校准 317s，313s 流本应一次通过（差 4s）却被
                // 295s 冤枉剔除 → 整轮重试。校验时刻重读会话表（0 网络 0 阻塞），校准晚到即生效。
                val liveBaseline = StandardDurationResolver.instantBaseline(
                    music.songName, music.artistName, music.durationMs,
                )
                val baseline = pickCheckBaseline(baselineDuration, liveBaseline) ?: 0L
                if (liveBaseline != null && baselineDuration != null && liveBaseline != baselineDuration) {
                    android.util.Log.i(
                        "YY-END",
                        "校验基准更新（校准晚到生效）：${baselineDuration / 1000}s → ${liveBaseline / 1000}s「${music.songName}」",
                    )
                }
                if (baseline > 30_000L && streamDur > 1_000L) {
                    if (durationOffWithin(streamDur, baseline)) {
                        val dev = if (streamDur > baseline) streamDur - baseline else baseline - streamDur
                        android.util.Log.w(
                            "YY-END",
                            "时长偏差 stream=${streamDur / 1000}s vs 查找表=${baseline / 1000}s" +
                                "（差 ${dev / 1000}s）「${music.songName}」@${link.platform} 剔除候选重试",
                        )
                        // 本歌会话内记仇：该链不再进候选（元数据谎报，竞速永远会再选它）；
                        // 平台级计数（根因⑩）：同平台被剔 ≥2 条 = 该平台对这歌的池大概率
                        // 整池坏（kw 对九张机 205s 剪辑版、对山水之间 200s/229s/213s），接播
                        // 时该平台剩余候选降级到队尾（pickNextRunnerUp）
                        durationRejectedBySong.getOrPut(musicId) { java.util.Collections.synchronizedSet(HashSet<Long>()) }
                            .add(link.id)
                        platformRejectsBySong.getOrPut(musicId) { java.util.concurrent.ConcurrentHashMap() }
                            .merge(link.platform, 1, Int::plus)
                        hadDurationReject = true
                        SourceHealth.clearLock(context, link.id)
                        return false
                    }
                } else if (baseline > 30_000L && streamDur <= 1_000L) {
                    // 可观测性日志（第 3 轮冒烟疑点6 定位，2026-11-22）：流时长未就绪时
                    // ±5s 校验静默放行（旧实现无任何痕迹，"晚风 264s 两次未被 222s 基准
                    // 剔除"即此路径——起播 READY 后 durationMs 常晚一拍经 200ms 轮询到达）。
                    // 刻意不做"等待时长再判"：污染基准（搜索组覆写，已由
                    // SearchDispatcher.shouldFillDurationFromGroup 修复）在场时会冤杀正确流；
                    // 等污染根治、基准可信后再评估收紧。此处仅留痕供后续冒烟定位。
                    android.util.Log.i(
                        "YY-END",
                        "时长校验跳过：流时长未就绪（${streamDur}ms ≤1s），基准=${baseline / 1000}s「${music.songName}」@${link.platform}",
                    )
                }
            }
            autoSkipFailCount = 0
            jitterRetryUsed = false // 起播成功：抖动重试配额复位
            // 注意：midPlaybackRetryCount **不能**在这里清零（2026-11-15 用户报告"自动播放
            // 一直重复播放同一首"）——播放中断→断点重试→"起播成功"→清零→播到尾部又中断
            // →重试……计数永远 1 永不触顶 = 同曲无限循环。只在换歌时清零（上限才真实生效）。
            cancelFallbackProbe()
            recordPlayHistory(musicId)
            // 正在播放的缓存 key 纳入淘汰保护：read-through 写缓存进行中，
            // 被预缓存触发的 LRU 淘汰删掉 span 会让播到尾部报 FILE_NOT_FOUND 空路径（真机日志实证）
            playingCacheUrl?.let { MusicCache.clearPlaying(it) }
            MusicCache.markPlaying(resolved.url)
            playingCacheUrl = resolved.url
            val linkState = when (link.cacheState) {
                CacheState.LOCAL -> "本地缓存"
                CacheState.EXPIRED -> "已失效"
                else -> "在线"
            }
            _nowPlaying.value = _nowPlaying.value.copy(
                linksSummary = "${link.platform}@${resolved.quality.lxName}",
                switching = false,
                exhausted = false,
                linkState = linkState,
                playingLinkId = link.id,
            )
            android.util.Log.i(
                "YY-SPEED",
                "起播 ${System.currentTimeMillis() - bootT0}ms（脚本 ${link.platform}@${resolved.quality.lxName}）" +
                    " music=${music.songName} url=${resolved.url.take(120)}",
            )
            SourcePreflight.warmNext(context)
            prefetchMv(music)
            return true
        }
        // ① 本地文件（导入/缓存）：离线秒起播，优先级最高
        for (link in localLinks) {
            if (!autoSwitch && attemptedAny != 0) break
            attemptedAny = 1
            _nowPlaying.value = _nowPlaying.value.copy(switching = true)
            val localFile = localFileOf(link) ?: continue
            if (link.cacheState == CacheState.EXPIRED) {
                SourceHealth.restoreLocal(context, link.id, localFile.absolutePath)
            }
            android.util.Log.i("YY-DL", "播放本地文件 uri=file://${localFile.absolutePath}")
            val epoch = PlayerController.playUrl(
                "file://${localFile.absolutePath}",
                music.songName,
                music.artistName,
                music.durationMs,
                music.coverUrl,
            )
            if (startPosition > 0) PlayerController.seekTo(startPosition)
            if (!awaitStartWithin(epoch, deadlineAt, AWAIT_START_TIMEOUT_MS, MIN_BOOT_AWAIT_MS)) {
                // 本地缓存文件坏（起播超时）：自愈——缓存文件（非用户导入）删除并标 EXPIRED，
                // 让下次播放直接走网络解析，而不是每轮先卡在这条坏缓存 2.5s（真机 2026-11-15 日志）
                if (link.platform != "local") {
                    android.util.Log.i("YY-DL", "本地缓存起播失败，删除坏缓存条目：${localFile.name}")
                    runCatching { localFile.delete() }
                    runCatching {
                        db.audioLinkDao().updateLocalPath(link.id, null, CacheState.EXPIRED)
                    }
                }
                continue
            }
            autoSkipFailCount = 0
            cancelFallbackProbe()
            recordPlayHistory(musicId)
            _nowPlaying.value = _nowPlaying.value.copy(
                linksSummary = if (link.platform == "local") "本地导入文件" else "本地缓存",
                switching = false,
                exhausted = false,
                linkState = "本地缓存",
                playingLinkId = link.id,
            )
            android.util.Log.i("YY-SPEED", "起播 ${System.currentTimeMillis() - bootT0}ms（本地文件）")
            SourcePreflight.warmNext(context)
            prefetchMv(music)
            return
        }

        // ② 快速竞速：并行解析+探测取最先可播（预算 2.4s）
        android.util.Log.i(
            "YY-SPEED",
            "候选准备 ${System.currentTimeMillis() - bootT0}ms（${remoteCands.size}条 脚本=$hasScript 自动切源=$autoSwitch）",
        )
        val raceLinks = if (autoSwitch) remoteCands else remoteCands.take(1)
        val raceT0 = System.currentTimeMillis()
        // 连切模式（用户报告"连续切歌时切歌 4-5 秒不可接受"，2026-11-08）：3s 内连续切歌时
        // 竞速预算减半——连切的用户在快速找歌，慢路径（慢轮+宽限+抖动重试）全部跳过，
        // 快速失败进兜底（本地缓存音轨秒起），每首 ~1-2s 内有响应
        val rapid = rapidSwitching(System.currentTimeMillis(), prevSwitchAtMs)
        if (rapid) android.util.Log.i("YY-SPEED", "连切模式：竞速预算减半，跳过慢轮/宽限/抖动重试")
        val raceIdeal = if (rapid) FAST_RACE_BUDGET_MS / 2 else FAST_RACE_BUDGET_MS
        // 竞速占用 min(剩余预算, 2s)：给慢轮与起播留足余量，冷启动首播也不越过全局预算
        val raceBudget = budgetWithin(deadlineAt, raceIdeal, 400L)
        // 带亚军竞速（根因④，2026-11-21 模拟器复现实锤）：连切模式砍掉慢轮/抖动重试，
        // 冠军被时长校验剔除后唯一救场就是竞速时就地保留的亚军（已解析已探测，毫秒级接播）
        val ranked = if (raceBudget == null) {
            android.util.Log.i("YY-SPEED", "竞速跳过：全局预算仅剩 ${remainingBootMs(deadlineAt)}ms")
            emptyList()
        } else {
            SourceResolution.fastRaceRanked(context, raceLinks, music, budgetMs = raceBudget)
        }
        // 根因⑪（2026-11-22 真机实锤）：全新竞速（断点重竞速/2s 抖动重试）不知道平台记仇
        // ——mg 解析坏池以解析速度优势反复当选冠军（race#3→#4 全 mg）。冠军挑选走
        // pickRaceChampion（纯函数，与 pickNextRunnerUp 的 <2 语义一致）：仍有未剔平台
        // 候选时不给毒池冠军位；全部候选都被剔 ≥2 时回退原序首条（宁试可疑不判死）。
        val winner = pickRaceChampion(ranked, platformRejectsFor(musicId))
        if (winner != null && ranked.isNotEmpty() && winner !== ranked.first()) {
            android.util.Log.w(
                "YY-SPEED",
                "毒池冠军降级：跳过已剔平台 ${ranked.first().link.platform}" +
                    "（剔次=${platformRejectsFor(musicId)[ranked.first().link.platform]}）→ ${winner.link.platform}",
            )
        }
        android.util.Log.i(
            "YY-SPEED",
            "竞速解析 ${System.currentTimeMillis() - raceT0}ms → ${winner?.link?.platform ?: "无可播"}，" +
                "候选=${raceLinks.size}，亚军=${ranked.size - 1}",
        )
        val tried = HashSet<Long>()
        if (winner != null) {
            tried.add(winner.link.id)
            _nowPlaying.value = _nowPlaying.value.copy(switching = true)
            // RC1 根因修复（2026-11-22 冒烟 J/复现实锤）：冷启动候选准备 2700ms + 竞速
            // 1233ms 后全局预算仅剩 567ms < MIN_BOOT_AWAIT_MS(800ms)，已解析已探测的冠军
            // 走 awaitStartWithin → budgetWithin 返回 null → **零起播窗瞬间判死**（同轮
            // kw 源在断点重竞速给足窗口后 2662ms 正常起播——不是源坏，是没给机会）。
            // v0.13.80① 只给慢轮可播链解耦了全局 deadline，亚军/引擎重试/慢轮均是本地窗
            // （slowAttemptDeadlineAt），冠军是最后一个沿用全局 deadline 的起播点——
            // 预算纪律管"多久找到可播"，不拦"可播了却没播"。max 保底本地窗：全局预算
            // 充裕时行为与旧版完全一致（窗口仍取 min(2500, 剩余)，宽限照旧）。
            if (playResolved(winner.link, winner.resolved, startPosition, winnerStartDeadline(deadlineAt, System.currentTimeMillis()))) return
            // 快速连切竞态：本链已被更新的起播请求取代 → 整链静默退出（新链负责播放）
            if (supersededByNewerRequest(lastStartEpoch)) {
                android.util.Log.i("YY-SPEED", "本链已被新请求取代，退出（竞速失败分支）")
                return
            }
            // 起播失败 ≠ 音源失效：只丢掉这条（可能已过期的）锁定直链，让下轮重新取链；
            // 不标 EXPIRED —— 否则"慢但可用"的源会被误判为失效而切到音源2（超时只降级放行的口径）。
            SourceHealth.clearLock(context, winner.link.id)
            // 亚军接播（连切×时长剔除的唯一救场）：冠军被 ±5s 时长校验剔除（kw 89s/205s
            // 片段元数据谎报）后，按就绪顺序就地试亚军——连切砍掉了慢轮，没有这条就是
            // "全部候选失败" 1 秒判死 → 兜底/autoSkip（用户实测"链接跳几次、时长变几次"）。
            // 根因⑩（2026-11-22 真机 12:40:51 实锤）：接播序列若按原序走，同平台的其余坏链
            // 会被连续接播（kw 200s→229s→213s 三连踢，每段各白放 2-3s）——同源脚本对同
            // 歌返回的片段池整池皆坏的概率极高。连续 2 条同平台链被剔除后，该平台剩余
            // 候选降级到队尾（pickNextRunnerUp 纯函数 + 测试钉住）。
            while (true) {
                val runner = pickNextRunnerUp(ranked, tried, platformRejectsFor(musicId)) ?: break
                tried.add(runner.link.id)
                _nowPlaying.value = _nowPlaying.value.copy(switching = true)
                // 第 2 轮冒烟疑点4/5 处置（2026-11-22）：接播序列（剔除后第几条、平台、
                // 是否降级）此前只能靠推断——冒烟判据"剔除后接播不得连续 2 条同平台"
                // 需要逐条平台归属才能判定。只加观测字段，不改挑选逻辑（pickNextRunnerUp
                // 语义由 DurationGuardTest 钉死，勿动）。
                android.util.Log.i(
                    "YY-SPEED",
                    "亚军接播#${tried.size} @${runner.link.platform} " +
                        "已剔平台=${platformRejectsFor(musicId)} url=${runner.resolved.url.take(72)}",
                )
                if (playResolved(runner.link, runner.resolved, startPosition, slowAttemptDeadlineAt(System.currentTimeMillis()))) {
                    android.util.Log.i("YY-SPEED", "竞速亚军接播成功，总耗时 ${System.currentTimeMillis() - bootT0}ms")
                    return
                }
                if (supersededByNewerRequest(lastStartEpoch)) {
                    android.util.Log.i("YY-SPEED", "本链已被新请求取代，退出（亚军接播分支）")
                    return
                }
                SourceHealth.clearLock(context, runner.link.id)
            }
        }

        // ③ 慢速补试：并行全量检测，串行起播（最多 3 轮，且总时长不越过全局预算）。
        // 五平台同灭时第 1 轮往往是"探测窗口刚好撞上网络抖动"，第 2/3 轮给它们自证机会，
        // 避免预算一紧张就绕过音源1直接跳 B站兜底。
        var slowRoundsRun = 0
        // RC3 根因修复（2026-11-22 冒烟 J 实锤）：竞速/起播窗吃光全局预算 ≠ 慢轮该饿死。
        // 有过真实脚本尝试（tried 非空）时预算饥饿跳过慢轮 → slowRoundsRun=0 < 2 → 兜底
        // 门禁死锁 → "全部候选失败" → autoSkip（本轮冒烟 4×『仅跑0轮慢轮』+ 3×『慢轮跳过：
        // 全局预算仅剩-4832/-1999ms』，慢轮全程 0 次运行）。预算饥饿且还有未试候选时给
        // 一次本地预算慢轮（tried 为空的零尝试场景由下方零尝试救场闸门负责，不重叠）。
        var starvationRoundRan = false
        if (autoSwitch) {
            // 连切模式：跳过慢轮（竞速失败就进兜底，本地缓存音轨秒起——慢轮的 5s+ 不可接受）。
            // 例外（根因⑤ 2026-11-21 真机实锤）：本次起播发生过时长校验剔除 = "元数据说谎、
            // 正确源在慢平台"，连切再砍慢轮就是"剔除→全部候选失败→YY-SKIP"死亡螺旋
            // （山水之间 229s→200s→213s 三条坏 kw 链烧尽后 wy 2.2s 进不了 1.2s 减半竞速窗）。
            // 有剔除时连切保留慢轮——多花几秒换"听到正确的歌"，总好过跳歌。
            if (skipSlowRoundForRapid(rapidSwitching(System.currentTimeMillis(), prevSwitchAtMs), hadDurationReject)) {
                android.util.Log.i("YY-SPEED", "连切模式：跳过慢轮，直接兜底门禁")
            } else {
                if (hadDurationReject && rapidSwitching(System.currentTimeMillis(), prevSwitchAtMs)) {
                    android.util.Log.i("YY-SPEED", "连切模式但本次有时长剔除：保留慢轮找正确源")
                }
            var remaining = remoteCands.filter { it.id !in tried }
            var round = 0
            while (remaining.isNotEmpty() && round < 3) {
                var slowBudget = budgetWithin(deadlineAt, SLOW_RESOLVE_BUDGET_MS, MIN_SLOW_BUDGET_MS)
                if (slowBudget == null) {
                    if (starvationSlowRoundAllowed(round, tried.isNotEmpty())) {
                        slowBudget = STARVATION_SLOW_BUDGET_MS
                        starvationRoundRan = true
                        android.util.Log.i(
                            "YY-SPEED",
                            "慢轮预算饥饿救场：全局仅剩 ${remainingBootMs(deadlineAt)}ms → " +
                                "本地预算 ${STARVATION_SLOW_BUDGET_MS}ms 跑 1 轮（已试 ${tried.size} 条，剩 ${remaining.size} 条未试）",
                        )
                    } else {
                        android.util.Log.i(
                            "YY-SPEED",
                            "慢轮跳过：全局预算仅剩 ${remainingBootMs(deadlineAt)}ms（已试 ${tried.size} 条）",
                        )
                        break
                    }
                }
                round++
                val raceT1 = System.currentTimeMillis()
                val race = SourceResolution.slowRace(context, remaining, music, budgetMs = slowBudget)
                android.util.Log.i(
                    "YY-SPEED",
                    "慢轮#$round 检测 ${System.currentTimeMillis() - raceT1}ms → ${race.playable.size} 条可播（${remaining.size} 条候选）",
                )
                // 疑点3（第 3 轮冒烟 07:14:35-40 起风了 tx,tx,tx 三连）：慢轮串行起播此前
                // 按就绪原序，同平台坏池在"探测可播但起播 0 字节"形态下连踢（起播失败
                // 现已计入平台计数，见 playResolved）。复用 pickNextRunnerUp（纯函数，已
                // 钉死）：被剔 ≥2 的平台降级到队尾，宁试可疑不判死。
                var slowPending = race.playable
                while (slowPending.isNotEmpty()) {
                    val attempt = pickNextRunnerUp(slowPending, tried, platformRejectsFor(musicId)) ?: break
                    slowPending = slowPending.filter { it.link.id != attempt.link.id }
                    val link = attempt.link
                    val resolved = attempt.resolved
                    tried.add(link.id)
                    _nowPlaying.value = _nowPlaying.value.copy(switching = true)
                    // 慢轮胜者是探测层**已证可播**的链（2026-11-20 真机实锤：慢轮检测 2.9-4.2s
                    // 吃光全局预算后，3-6 条可播链的 playResolved 拿着已耗尽的 deadline 瞬间
                    // 失败 → "全部候选失败" → 2s 抖动重试整轮重来 → 九张机两轮被时长剔除后
                    // 直接 autoSkip）。可播链的起播窗口从本尝试时刻重新起算（与抖动重试同等
                    // 额度）——预算纪律管"多久找到可播"，不拦"可播了却没播"。
                    val attemptDeadline = slowAttemptDeadlineAt(System.currentTimeMillis())
                    if (playResolved(link, resolved, startPosition, attemptDeadline)) {
                        android.util.Log.i("YY-SPEED", "慢速补试成功，总耗时 ${System.currentTimeMillis() - bootT0}ms")
                        return
                    }
                    // 快速连切竞态：本链已被更新的起播请求取代 → 整链静默退出
                    if (supersededByNewerRequest(lastStartEpoch)) {
                        android.util.Log.i("YY-SPEED", "本链已被新请求取代，退出（慢轮失败分支）")
                        return
                    }
                    // 同上：起播失败只清锁定直链，不判死；解析层/探测层才是失效的唯一证据源
                    SourceHealth.clearLock(context, link.id)

                }
                remaining = remaining.filter { it.id !in race.finished }
            }
            slowRoundsRun = round
            }
        }

        // ④ 兜底：音源1 已尝试且本轮解析/起播失败，就必须先试音源2，不能直接 autoSkip。
        // 跳切防误触交给 requestEpoch：同一首歌内快速操作只保留最后一次请求；
        // 换歌时旧歌的失败分支本身不会再进入当前播放状态。
        // v0.13.56：慢轮只是"探测层筛选"，探测失败 ≠ 起播失败（超时交给起播验证）。
        // 候选真的一条都不剩，就允许进兜底——不需要等满 2 轮慢轮才放行，
        // 避免弱网下慢轮把预算吃光、起播等待不足 800ms 被判失败而跳歌。
        // 快速连切竞态守卫必须在**兜底门禁之前**：连发 NEXT 时旧链的失败分支会把
        // "本地音频 B站兜底"连环触发（实测爱你不是两三天/如果有一天连续兜底）——
        // 本链已被新请求取代就该静默退出，兜底只服务于"用户停留的当前曲"
        if (supersededByNewerRequest(lastStartEpoch)) {
            android.util.Log.i("YY-SPEED", "本链已被新请求取代，退出（兜底门禁前）")
            return
        }
        // 零尝试救场闸门（引擎未就绪 + 预算耗尽两型，第 3 轮冒烟 item15 实锤）：
        // ①引擎型（根因⑥，2026-11-21 真机 09:36 会话实锤）：冷启动引擎只加载部分，
        //   resolve 对未就绪平台 attempted=false 静默跳过 → B站兜底必现。
        // ②预算型（item15 实锤 2026-11-22）：候选准备（含空库补搜等待）5133ms 吃光 4.5s
        //   全局预算 → 「竞速跳过：全局预算仅剩 -633ms」→ 0 次尝试 → B站兜底直链 10.3s。
        //   旧闸门只判 loaded<total，引擎满载 12/12 时该组合无任何覆盖——而 B站兜底
        //   本身要等 5-10s，给脚本源一次自带的本地预算竞速（fastRaceRanked 1.6s +
        //   slowAttemptDeadlineAt 起播窗）严格更优。两型共同点：整链一次脚本都没尝试
        //   过——B站兜底只服务"真的试过而无源"，不服务"没来得及试"。
        if (zeroAttemptNeedsRescue(tried.isEmpty(), hasScript, ScriptManager.get(context).loadedEngineIds().size, ScriptManager.get(context).enabledScripts().size, remainingBootMs(deadlineAt))) {
            val mgr = ScriptManager.get(context)
            val loadedNow = mgr.loadedEngineIds().size
            val totalNow = mgr.enabledScripts().size
            val reason = if (loadedNow < totalNow) {
                "引擎未就绪（$loadedNow/$totalNow）"
            } else {
                "全局预算耗尽且一次脚本都没尝试（剩余 ${remainingBootMs(deadlineAt)}ms）"
            }
            android.util.Log.i(
                "YY-SPEED",
                "零尝试救场（$reason）：等待加载后竞速重试一次，不直接进兜底",
            )
            if (loadedNow < totalNow) {
                mgr.ensureEngines(mgr.enabledScripts().map { it.id }, ENGINE_WAIT_BOUNDED_MS)
            }
            val retryLinks = remoteCands.filter { it.id !in tried }
            val retryRace = SourceResolution.fastRaceRanked(context, retryLinks, music, budgetMs = FAST_RACE_BUDGET_MS)
            android.util.Log.i(
                "YY-SPEED",
                "引擎重试竞速 ${System.currentTimeMillis() - raceT0}ms → ${retryRace.firstOrNull()?.link?.platform ?: "无可播"}，" +
                    "候选=${retryLinks.size}，亚军=${retryRace.size - 1}",
            )
            for (attempt in retryRace) {
                if (attempt.link.id in tried) continue
                tried.add(attempt.link.id)
                _nowPlaying.value = _nowPlaying.value.copy(switching = true)
                if (playResolved(attempt.link, attempt.resolved, startPosition, slowAttemptDeadlineAt(System.currentTimeMillis()))) {
                    android.util.Log.i("YY-SPEED", "引擎重试接播成功，总耗时 ${System.currentTimeMillis() - bootT0}ms")
                    return
                }
                if (supersededByNewerRequest(lastStartEpoch)) {
                    android.util.Log.i("YY-SPEED", "本链已被新请求取代，退出（引擎重试分支）")
                    return
                }
                SourceHealth.clearLock(context, attempt.link.id)
            }
        }
        // RC3 兜底门禁解锁（2026-11-22 冒烟 J 实锤）：慢轮因预算饥饿被跳过但脚本源已被
        // 真实竞速尝试过（tried 非空）且饥饿慢轮给过一次机会仍失败 → 允许 B站兜底。
        // 旧口径死锁：门禁要求 slowRoundsRun≥2，慢轮要求剩余预算，两者在"尝试失败吃光
        // 预算"时互相锁死 → 既无慢轮也无兜底 → 只剩 autoSkip（4×『仅跑0轮慢轮』即此）。
        // 门禁的初衷是拦"兜底先于脚本机会"（F 根因）——饥饿救场慢轮跑过 = 脚本机会已给足，
        // 放行兜底不违背初衷；连切砍慢轮路径不经此（slowRoundsRun 仍为 0 且无饥饿轮）。
        val canFallback = fallbackGateDecision(
            autoSwitch, hasScript, tried.isEmpty(), slowRoundsRun,
            starvedButAttempted = starvationRoundRan && tried.isNotEmpty(),
        )
        if (canFallback) {
            if (runCatching { playMvAudioFallback(music, startPosition) }.getOrDefault(false)) {
                autoSkipFailCount = 0
                // 兜底成功也要排复核：音源1 本轮可能是被预算截断/弱网误判"未确认"，
                // 后台复核成功即恢复 REMOTE，下一首/下次点歌就能回到音源1，而不是长期停留在兜底。
                // （F 证据链 2026-11-19：复核候选不再只查 EXPIRED——预算截断的链按设计不落
                // EXPIRED，旧口径复核必空转"剩余=0"，见 SourceSession.recheckCandidates）
                SourceSession.scheduleRecheck(context, musicId, SourceSession.FALLBACK_RECHECK_REASON)
                return
            }
        }
        if (autoSwitch && !canFallback) {
            android.util.Log.i(
                "YY-SPEED",
                "兜底门禁：仅跑 $slowRoundsRun 轮慢轮（<2），跳过 B站兜底直接终态/autoSkip",
            )
        }
        if (hasScript) {
            SourceSession.scheduleRecheck(context, musicId)
            SourceSession.scheduleRecheck(context, musicId, "remote-state-recheck")
        }
        android.util.Log.i("YY-SPEED", "全部候选失败，用时 ${System.currentTimeMillis() - bootT0}ms")

        // 快速连切竞态守卫（2026-11-08）：本链已被更新的起播请求取代（新 NEXT/点歌接管）→
        // 静默退出，不 autoSkip（新链负责）、不 exhausted（不误导"全部失效"）、不 stopAndClear
        //（不清用户正在听的内容）
        if (supersededByNewerRequest(lastStartEpoch)) {
            android.util.Log.i("YY-SPEED", "本链已被更新的起播请求取代，静默退出（防连切连锁）")
            return
        }

        val reason = if (!hasScript) {
            "未导入音源脚本，请到「我的 → 音源管理」导入"
        } else {
            val mvLinks = mvSourceStore.existingLinks(musicId)
            if (mvLinks.isNotEmpty()) {
                "音源1 全部失效，但音源2 的 MV 仍可用：点右下「看MV」即可播放"
            } else {
                "全部音源已失效，请使用兜底导入"
            }
        }

        val autoSkipEnabled = runCatching { SettingsRepository.get(context).autoSkipOnError() }.getOrDefault(true)
        // 瞬时抖动重试（自动切歌链全部失败的第一次，先延迟 2s 重走整条解析链再判死）：
        // 网络瞬断/CDN 抖动常在几秒内恢复，"点播放重试就成功"（用户实测）即此场景。
        // 每首只重试一次（jitterRetryUsed），重试仍失败才 autoSkip/exhausted。
        if (jitterRetryDecision(jitterRetryUsed, autoSwitch, hasScript, rapidSwitching(System.currentTimeMillis(), prevSwitchAtMs))) {
            // 快速连切竞态：已被新请求取代 → 不重试（新链负责）
            if (supersededByNewerRequest(lastStartEpoch)) {
                android.util.Log.i("YY-SPEED", "本链已被新请求取代，跳过抖动重试")
                return
            }
            jitterRetryUsed = true
            android.util.Log.i(
                "YY-SPEED",
                "全部候选失败，疑似瞬时抖动：2s 后自动重试一次「${music.songName}」",
            )
            kotlinx.coroutines.delay(2_000)
            if (currentMusicId == musicId && !supersededByNewerRequest(lastStartEpoch)) { // 重试前没切走且未被取代
                runCatching { play(musicId) }
            }
            return
        }
        if (autoSkipEnabled && AutoSkipGuard.shouldSkip(autoSkipFailCount, PlaybackQueue.items.value.size)) {
            autoSkipFailCount++
            android.util.Log.i("YY-SKIP", "「${music.songName}」无可用音源，自动切换下一首（连续第 $autoSkipFailCount 首）")
            // 系统跳歌：不刷新连切窗口——否则跳歌链全程保持连切模式，慢轮/B站兜底永远被跳过
            if (nextTrack(fromUser = false)) return
        } else {
            // exhausted 终态：pause 保留当前 MediaItem（2026-11-08，用户报告"车机显示下一首
            // 被停止"、"播放键变成停止键"）——stopAndClear 的 c.stop() 会让 PlaybackState 变
            // STATE_NONE，车机/手机都显示"停止"且无法 resume；pause 保留条目，
            // 点播放 = resume 当前曲重试（原 URL 可能已恢复）。条目仍保留可手动切源。
            PlayerController.pauseKeepItem()
            autoSkipFailCount = 0
        }
        _nowPlaying.value = _nowPlaying.value.copy(
            switching = false,
            exhausted = true,
            exhaustedReason = reason,
        )
    }
    /** MV 线：B站 DASH 双流（音轨+画面），解析成功即后台落盘缓存 */
    private suspend fun playMvInternal(bvid: String, title: String, author: String, coverUrl: String?) {
        val fromIdx = PlaybackQueue.currentIndex.value
        if (PlaybackQueue.syncIndexToMv(bvid)) {
            android.util.Log.i(
                "YY-QUEUE",
                "队列下标对齐(MV) ${fromIdx + 1} → ${PlaybackQueue.currentIndex.value + 1}（bvid=$bvid）",
            )
        }
        _nowPlaying.value = NowPlaying(
            musicId = 0,
            songName = title,
            artistName = author,
            switching = true,
            mvMode = true,
            coverUrl = coverUrl,
        )
        val info = runCatching { BiliClient().resolvePlayUrl(bvid) }.getOrElse { e ->
            _nowPlaying.value = _nowPlaying.value.copy(
                switching = false,
                exhausted = true,
                exhaustedReason = "MV 解析失败：${e.message?.take(60)}",
            )
            return
        }
        lyricsLoader.loadForMv(title, author, info.durationMs.takeIf { it > 0 })
        _nowPlaying.value = _nowPlaying.value.copy(
            durationMs = info.durationMs.takeIf { it > 0 },
            mvAudioUrl = info.audioUrl,
        )
        val epoch = PlayerController.playMv(
            info.audioUrl,
            info.videoUrl,
            title,
            author,
            0,
            info.durationMs.takeIf { it > 0 },
        )
        PlayerController.replaceCurrentMediaItem(
            info.audioUrl,
            title,
            author,
            info.durationMs.takeIf { it > 0 },
            coverUrl,
        )
        if (PlaybackStartWaiter.wait(epoch, 2_500L)) {
            autoSkipFailCount = 0
            _nowPlaying.value = _nowPlaying.value.copy(
                linksSummary = "B站 MV",
                switching = false,
                exhausted = false,
                linkState = "在线",
            )
            scope.launch {
                val key = bvid.hashCode().toLong()
                VideoStore.writeMeta(
                    context,
                    key,
                    listOf(title, author).filter { it.isNotBlank() }.joinToString(" - "),
                )
                VideoStore.download(info.audioUrl, VideoStore.audioPath(context, key))
                val wantVideo = VideoCacheJanitor.shouldCacheVideo(
                    context,
                    SettingsRepository.get(context).cacheMvVideo(),
                )
                val videoUrl = info.videoUrl
                if (wantVideo && videoUrl != null) {
                    VideoStore.download(videoUrl, VideoStore.videoPath(context, key))
                }
                VideoCacheJanitor.enforce(context)
            }
        } else {
            _nowPlaying.value = _nowPlaying.value.copy(switching = false)
        }
    }

    /** 音源列表手动切源：解析目标链接并原地续播，失败回退整曲重播 */
    private suspend fun switchToInternal(linkId: Long) {
        val link = db.audioLinkDao().listValidByMusicOrdered(currentMusicId).firstOrNull { it.id == linkId } ?: return
        val music = db.musicDao().findById(currentMusicId) ?: return
        val resumeAt = PlayerController.position.value
        _nowPlaying.value = _nowPlaying.value.copy(switching = true)
        val resolved = SourceResolution.resolveOne(context, link, music)
        if (resolved != null) {
            val epoch = PlayerController.playUrl(resolved.url, music.songName, music.artistName, music.durationMs, music.coverUrl)
            if (resumeAt > 0) PlayerController.seekTo(resumeAt)
            if (PlaybackStartWaiter.wait(epoch, 2_500L)) {
                _nowPlaying.value = _nowPlaying.value.copy(
                    linksSummary = "${link.platform}@${resolved.quality.lxName}",
                    switching = false,
                    playingLinkId = link.id,
                )
                return
            }
        }
        _nowPlaying.value = _nowPlaying.value.copy(switching = false)
        play(currentMusicId, 0)
    }

    /** MV 预取：播放音频时顺手确保该曲有 MV 链接，用户点「看MV」时不再现搜 */
    private fun prefetchMv(music: MusicEntity) {
        scope.launch {
            if (_nowPlaying.value.mvMode) return@launch
            runCatching {
                if (mvSourceStore.existingLinks(music.id).isEmpty()) {
                    android.util.Log.i("YinYue", "MV 预取：${music.songName} - ${music.artistName}")
                    mvSourceStore.ensureLink(music)
                }
            }
        }
    }
    /**
     * 音频 ↔ MV 形态切换：按「手动 > 本地缓存 > 在线」顺序挑源，
     * 本地音轨/画面优先（离线可播），其次 B站解析（成功即落盘）。
     */
    private suspend fun toggleMvModeInternal() {
        val musicId = currentMusicId
        if (musicId == 0L) return
        val position = PlayerController.position.value
        val music = db.musicDao().findById(musicId) ?: return
        val toMv = !_nowPlaying.value.mvMode
        _nowPlaying.value = _nowPlaying.value.copy(switching = true, mvMode = toMv)
        if (!toMv) {
            play(musicId, position)
            return
        }
        mvSourceStore.ensureLink(music)
        val links = mvSourceStore.existingLinks(musicId)
        if (links.isEmpty()) {
            _nowPlaying.value = _nowPlaying.value.copy(
                switching = false,
                exhausted = true,
                exhaustedReason = lastMvRateLimitMessage
                    ?: "未找到该歌曲的 MV，可到「搜索 → MV」单独选择",
            )
            return
        }
        val ordered = links.sortedByDescending {
            PriorityScorer.sourceTier(mvSourceStore.isManual(it), mvSourceStore.localAudio(it) != null)
        }
        val cacheVideo = VideoCacheJanitor.shouldCacheVideo(
            context,
            SettingsRepository.get(context).cacheMvVideo(),
        )
        for (mv in ordered) {
            val localAudio = mvSourceStore.localAudio(mv)
            if (localAudio != null) {
                val localVideo = mvSourceStore.localVideo(mv)
                val epoch = if (localVideo != null) {
                    PlayerController.playMv(
                        "file://${localAudio.absolutePath}",
                        "file://${localVideo.absolutePath}",
                        music.songName,
                        music.artistName,
                        position,
                        music.durationMs,
                    )
                } else {
                    val e = PlayerController.playUrl(
                        "file://${localAudio.absolutePath}",
                        music.songName,
                        music.artistName,
                        music.durationMs,
                        music.coverUrl,
                    )
                    PlayerController.seekTo(position)
                    e
                }
                if (PlaybackStartWaiter.wait(epoch, 2_500L)) {
                    _nowPlaying.value = _nowPlaying.value.copy(
                        linksSummary = if (localVideo != null) "本地MV" else "本地音轨",
                        switching = false,
                        exhausted = false,
                        linkState = "本地缓存",
                        mvAudioUrl = "file://${localAudio.absolutePath}",
                    )
                    return
                }
            }
            val bvid = mv.remoteId?.takeIf { mv.sourcePlatform == "bilibili" } ?: continue
            val info = runCatching { BiliClient().resolvePlayUrl(bvid) }.getOrNull()
            if (info == null) {
                mvSourceStore.markExpired(mv)
                continue
            }
            val epoch = PlayerController.playMv(
                info.audioUrl,
                info.videoUrl,
                music.songName,
                music.artistName,
                position,
                info.durationMs.takeIf { it > 0 } ?: music.durationMs,
            )
            if (PlaybackStartWaiter.wait(epoch, 2_500L)) {
                _nowPlaying.value = _nowPlaying.value.copy(
                    linksSummary = "B站MV",
                    switching = false,
                    exhausted = false,
                    linkState = "在线",
                    mvAudioUrl = info.audioUrl,
                )
                scope.launch {
                    mvSourceStore.saveDownloadedMedia(mv, info.audioUrl, if (cacheVideo) info.videoUrl else null)
                    VideoCacheJanitor.enforce(context)
                }
                return
            }
            mvSourceStore.markExpired(mv)
        }
        _nowPlaying.value = _nowPlaying.value.copy(
            switching = false,
            exhausted = true,
            exhaustedReason = "全部 MV 源均无法播放（B站解析失败或本地文件缺失）",
        )
    }

    /**
     * 兜底：音源1 全部失效时用音源2 的 B站音轨续播（文档 F5「双源互为兜底」）。
     * 本地音轨优先；否则 5s 预算内解析 B站音频流。
     */
    private suspend fun playMvAudioFallback(music: MusicEntity, startPosition: Long): Boolean {
        android.util.Log.i("YY-SPEED", "B站兜底：开始 ${music.songName}")
        val mv: MvLink = fallbackProbeCandidate
            ?: mvSourceStore.existingLinks(music.id).firstOrNull()
            ?: mvSourceStore.ensureLink(music)
            ?: return false
        cancelFallbackProbe()
        val localAudio = mvSourceStore.localAudio(mv)
        android.util.Log.i("YY-SPEED", "B站兜底：MV=${mv.remoteId} 本地音频=${localAudio != null}")
        if (localAudio != null) {
            _nowPlaying.value = _nowPlaying.value.copy(switching = true)
            val epoch = PlayerController.playUrl(
                "file://${localAudio.absolutePath}",
                music.songName,
                music.artistName,
                music.durationMs,
                music.coverUrl,
            )
            if (startPosition > 0) PlayerController.seekTo(startPosition)
            if (PlaybackStartWaiter.wait(epoch, 2_500L)) {
                _nowPlaying.value = _nowPlaying.value.copy(
                    linksSummary = "B站音轨（本地兜底）",
                    switching = false,
                    exhausted = false,
                    linkState = "本地缓存",
                )
                return true
            }
        }
        val bvid = mv.remoteId?.takeIf { it.isNotBlank() } ?: run {
            android.util.Log.i("YY-SPEED", "B站兜底：失败 无 bvid")
            return false
        }
        android.util.Log.i("YY-SPEED", "B站兜底：解析直链 bvid=$bvid")
        val info = runCatching { BiliClient().resolvePlayUrl(bvid, 5_000L) }.getOrNull() ?: return false
        android.util.Log.i("YY-SPEED", "B站兜底：直链成功 len=${info.audioUrl.length}")
        _nowPlaying.value = _nowPlaying.value.copy(switching = true)
        // 兜底流时长不参与查找表校验，也不按查找表裁剪（疑点4 硬证据排除，2026-11-21 冒烟）：
        // 九张机兜底 MV 音轨 221s vs 查找表 244s（差 23s）、晚风中一杯酒 256s vs 264s、
        // 起风了 326s vs 321s —— B站 MV 音轨与原曲本就有片头/尾奏级内容差（设计注释见
        // playResolved 时长校验段「MV 音轨与原曲本就有 ±15s 内容差异，兜底有得听就行」）。
        // 按查找表裁剪会把 MV 尾奏截断/冤枉兜底失败，违背兜底"有得听就行"的定位；
        // UI 进度条按实际流时长绘制（PlayerScreen displayDuration 实际流时长优先），
        // 播完判定用 actualDur，不产生提前结束误判。durationMs 传 null = 刻意保留全流。
        val epoch = PlayerController.playUrl(
            info.audioUrl,
            music.songName,
            music.artistName,
            null,
            music.coverUrl,
        )
        if (startPosition > 0) PlayerController.seekTo(startPosition)
        if (!PlaybackStartWaiter.wait(epoch, 2_500L)) return false
        android.util.Log.i("YY-SPEED", "B站兜底：起播成功")
        _nowPlaying.value = _nowPlaying.value.copy(
            linksSummary = "B站音轨兜底",
            switching = false,
            exhausted = false,
            linkState = "在线",
            mvAudioUrl = info.audioUrl,
        )
        scope.launch {
            mvSourceStore.writeCacheMeta(
                mv,
                listOf(music.songName, music.artistName).filter { it.isNotBlank() }.joinToString(" - "),
            )
            VideoStore.download(info.audioUrl, VideoStore.audioPath(context, mvSourceStore.cacheKey(mv)))
        }
        return true
    }

    companion object {
        /** 起播等待上限（毫秒）：切歌 3~5s 目标；超时后按「是否已有缓冲」判定慢或死） */
        const val AWAIT_START_TIMEOUT_MS = 2_500L

        /**
         * 起播时长校验基准的选择（纯函数，2026-11-20 真机实锤配套）：
         * live = 校验时刻现读的会话表值（后台校准晚到即生效，更可信）；
         * captured = playInternal 开头捕获的快照。live 存在必优先——大鱼案例：
         * 捕获 295s（校验用它冤枉剔除 313s 流），校准 317s 落地后 313 vs 317 仅差 4s 应一次通过。
         */
        internal fun pickCheckBaseline(captured: Long?, live: Long?): Long? = live ?: captured

        /**
         * 起播流时长 vs 查找表基准的 ±5s 秒级校验（纯函数，真机 2026-11-20 实锤配套）：
         * 九张机 205s vs 244s（差 39s）→ true 剔除（正确）；大鱼 313s vs 317s（差 4s）→
         * false 放行（旧版被过期基准 295s 冤枉成 true → 整轮重试）。基准 ≤30s 或流 ≤1s
         * （未就绪/未知）不判。
         */
        internal fun durationOffWithin(streamDurMs: Long, baselineMs: Long): Boolean {
            if (baselineMs <= 30_000L || streamDurMs <= 1_000L) return false
            val dev = if (streamDurMs > baselineMs) streamDurMs - baselineMs else baselineMs - streamDurMs
            return dev > 5_000L
        }

        /**
         * 慢轮可播链的起播窗口（纯函数，真机 2026-11-20 实锤配套）：慢轮检测 2.9-4.2s
         * 常吃光全局 4.5s 预算，可播链若沿用全局 deadline 会瞬间失败——"全部候选失败"
         * → 2s 抖动重试整轮重来 → 二次剔除 → autoSkip（九张机真机实锤）。已证可播的链
         * 按本尝试时刻重新起算完整起播窗（与抖动重试同额度）。
         */
        internal fun slowAttemptDeadlineAt(nowMs: Long): Long = nowMs + AWAIT_START_TIMEOUT_MS

        /**
         * 快竞冠军的起播窗口（纯函数，RC1 配套 2026-11-22 冒烟复现实锤）：冠军已解析+探测
         * 通过 = "可播"，起播窗取 max(全局 deadline, 本地窗)——全局预算充裕时行为与旧版
         * 完全一致（deadline 不变、宽限照旧）；预算被候选准备/竞速耗尽（剩余 < 800ms 即
         * awaitStartWithin 瞬杀）时保底给完整本地窗，"可播了却没播"不因预算饥饿复现。
         * 复现现场：候选准备 2700ms + 竞速 1233ms → 剩余 567ms < 800ms → 旧版零窗口瞬杀，
         * 同源 kw 在断点重竞速给足窗口后 2662ms 正常起播。
         */
        internal fun winnerStartDeadline(globalDeadlineAt: Long, nowMs: Long): Long =
            maxOf(globalDeadlineAt, slowAttemptDeadlineAt(nowMs))

        /**
         * 预算饥饿慢轮是否放行（纯函数，RC3 配套 2026-11-22 冒烟 J 实锤）：只在「第 1 轮
         * 之前（round==0）」且「脚本源已被真实竞速尝试过（tried 非空）」时给一次本地预算
         * 慢轮——tried 为空的零尝试场景由 zeroAttemptNeedsRescue 负责（不重叠）；连切砍
         * 慢轮路径根本进不了慢轮循环；第 2/3 轮的预算跳过维持原判（救场只补一次）。
         */
        internal fun starvationSlowRoundAllowed(round: Int, attemptedAnyScript: Boolean): Boolean =
            round == 0 && attemptedAnyScript

        /** 预算饥饿慢轮的本地预算：探测本身并行，2s 足够一轮全量 resolve+probe */
        const val STARVATION_SLOW_BUDGET_MS = 2_000L

        /**
         * 时长校验剔除过的链不再进候选（纯函数； kw 205s 剪辑版元数据谎报，
         * 不剔除则每次竞速都赢、每次都白放几秒再被踢，即用户实测"链接跳几次"）。
         */
        internal fun <T> pruneDurationRejected(cands: List<T>, rejectedIds: Set<Long>, idOf: (T) -> Long): List<T> =
            if (rejectedIds.isEmpty()) cands else cands.filter { idOf(it) !in rejectedIds }

        /**
         * 竞速亚军接播序列（纯函数，根因④配套）：冠军被时长校验剔除后按就绪顺序试
         * 亚军，跳过已试过的链（冠军）——连切模式砍掉慢轮后的唯一救场路径。
         */
        internal fun runnerUpAttempts(
            ranked: List<SourceResolution.Attempt>,
            tried: Set<Long>,
        ): List<SourceResolution.Attempt> =
            ranked.drop(1).filter { it.link.id !in tried }

        /**
         * 接播下一条的挑选（纯函数，根因⑩配套）：按就绪顺序取第一条“未试过 且
         * 平台剔除次数 <2”的候选；全部候选的平台都被剔 ≥2 次时才允许回退到
         * 高剔除平台（宁试可疑平台，不直接判死）。同平台连踢 3 段坏版本的
         * 真机体验（kw 200s→229s→213s）即此规则消除。
         */
        internal fun pickNextRunnerUp(
            ranked: List<SourceResolution.Attempt>,
            tried: Set<Long>,
            platformRejects: Map<String, Int>,
        ): SourceResolution.Attempt? {
            val ok = ranked.filter { it.link.id !in tried }
            if (ok.isEmpty()) return null
            ok.firstOrNull { (platformRejects[it.link.platform] ?: 0) < 2 }?.let { return it }
            return ok.first()
        }

        /**
         * 全新竞速冠军挑选（纯函数，根因⑪配套）：平台剔除计数 ≥2 的候选不再自动获得
         * 冠军位——断点重竞速/2s 抖动重试走全新竞速，不知道链级/平台级记仇，mg 解析
         * 坏池以解析速度优势反复当选（真机 2026-11-22：山水之间 mg 撞 2 次、分手快乐
         * mg 撞满重试上限→跳歌）。仍有未剔平台候选时冠军让位；全部候选都被剔 ≥2 时
         * 回退原序首条（宁试可疑平台不判死，pickNextRunnerUp 同语义）。
         */
        internal fun pickRaceChampion(
            ranked: List<SourceResolution.Attempt>,
            platformRejects: Map<String, Int>,
        ): SourceResolution.Attempt? =
            ranked.firstOrNull { (platformRejects[it.link.platform] ?: 0) < 2 } ?: ranked.firstOrNull()

        /**
         * 播放中错误是否计入平台剔除（纯函数，根因⑪配套）：3000-3999 PARSING 族
         * （UnrecognizedInputFormatException 实锤 3003）= 容器非音频，与 ±5s 时长剔除/
         * 起播失败同性质（该平台对本歌池子可疑）。IO 族（2000-2999，缓存淘汰/尾部死区，
         * 有专属自愈路径）与播放停滞（15s 无推进，链路问题）不算——那些不是平台池子问题。
         */
        internal fun parseErrorCountsTowardPlatformReject(errorCode: Int): Boolean =
            errorCode in 3000..3999

        /**
         * 连切是否跳过慢轮（纯函数，根因⑤配套）：连切砍慢轮省时间，但本次起播发生过
         * 时长校验剔除时不得砍——剔除证明元数据说谎、正确源在慢平台，慢轮是唯一救场。
         */
        internal fun skipSlowRoundForRapid(rapid: Boolean, hadDurationReject: Boolean): Boolean =
            rapid && !hadDurationReject

        /**
         * 起播失败是否计入平台剔除计数（纯函数，疑点7 口径统一配套，2026-11-22）：
         * 真实起播失败（0字节卡死/起播超时）与 ±5s 时长剔除同性质 = 该平台对本歌的
         * 池子可疑（R3 实锤：亚军接播 #2@kw→#3@kw 两次 2 连同平台，[起播等待超时]
         * +已剔平台={}，无时长剔除 → 旧口径计数恒空 → 降级永不触发）。
         * 不计的两种情况：无起播窗判死（全局预算之过，RC1 已给冠军 fresh 窗兜底）；
         * 已被新请求取代（播放权归新链，失败归属不明）。
         */
        internal fun startFailureCountsTowardPlatformReject(startWindowMs: Long?, superseded: Boolean): Boolean =
            startWindowMs != null && !superseded

        /**
         * 引擎未就绪是否需要等待（纯函数，根因⑥配套）：整链一次脚本都没尝试过
         * （triedEmpty）+ 有脚本（hasScript）+ 引擎未满载（loaded < total）→ 等。
         */
        internal fun engineNotReadyNeedsWait(triedEmpty: Boolean, hasScript: Boolean, loaded: Int, total: Int): Boolean =
            triedEmpty && hasScript && total > 0 && loaded < total

        /**
         * 零尝试救场判定（纯函数，第 3 轮冒烟 item15 实锤配套，2026-11-22）：
         * 整链一次脚本都没尝试过（triedEmpty）且有脚本时，两类组合都必须在兜底前
         * 给脚本源一次自带本地预算的竞速——
         * ①引擎型：引擎未满载（loaded < total），resolve 会静默跳过未就绪平台；
         * ②预算型：引擎已满载但全局预算耗尽（剩余 < [MIN_BOOT_AWAIT_MS]，不足再起播
         *   一次），item15 实锤「竞速跳过：全局预算仅剩 -633ms」→ 0 次尝试 → B站兜底
         *   直链 10.3s——救场竞速用 FAST_RACE_BUDGET_MS + slowAttemptDeadlineAt 的本地
         *   窗口，严格优于白等 10s 兜底。
         */
        internal fun zeroAttemptNeedsRescue(
            triedEmpty: Boolean,
            hasScript: Boolean,
            loaded: Int,
            total: Int,
            remainingMs: Long,
        ): Boolean =
            triedEmpty && hasScript && total > 0 &&
                (loaded < total || remainingMs < MIN_BOOT_AWAIT_MS)

        /** EXPIRED 残留救援候选上限：竞速预算纪律——救援不改变 fastRaceRanked 的预算窗口 */
        const val EXPIRED_RESCUE_MAX = 4

        /**
         * 冷启动 EXPIRED 残留救援候选选择（纯函数，疑点1 配套）：
         * 起播候选为空（validCount==0）时才启用——取无本地文件的 EXPIRED 残留链前 [max] 条
         * 进竞速重新解析；正常路径（有候选）零开销返回空，绝不多试。
         */
        internal fun expiredRescueCandidates(
            validCount: Int,
            expiredNoLocal: List<AudioLink>,
            max: Int = EXPIRED_RESCUE_MAX,
        ): List<AudioLink> = if (validCount > 0) emptyList() else expiredNoLocal.take(max)

        /**
         * audio_link 空库后台补搜的触发判定（纯函数，疑点3a 配套）：候选与救援残留链都为空
         * （新装/清库/换机恢复，库里连 EXPIRED 残留都没有）且已导入脚本（脚本源有机会被用到）
         * → 后台补搜一次元数据；有任何候选/残留时不搜（起播路径零额外网络成本）。
         */
        internal fun needsBackgroundMetadataSearch(validCount: Int, rescueCount: Int, hasScript: Boolean): Boolean =
            hasScript && validCount == 0 && rescueCount == 0

        /** 空库补搜的有界等待：理想 4s（与 B站兜底解析 2-5s 同量级）；剩余预算不足 800ms 不等 */
        const val METADATA_SEARCH_WAIT_MS = 4_000L
        const val MIN_METADATA_SEARCH_WAIT_MS = 800L

        /**
         * 空库补搜的有界等待时长（纯函数，疑点1/6 配套）：剩余全局预算足够才等——
         * 返回 min(理想 4s, 剩余)；剩余 < 800ms 返回 null = 不值得等，照旧兜底。
         * 等到后按实际等待时长豁免回全局预算（deadlineAt += waitedMs）。
         */
        internal fun metadataSearchWaitMs(remainingMs: Long): Long? =
            if (remainingMs < MIN_METADATA_SEARCH_WAIT_MS) null
            else minOf(METADATA_SEARCH_WAIT_MS, remainingMs)

        /**
         * 起播候选集（playInternal.prepareCands 的产物；空库补搜等待后整体重算用）。
         */
        private data class PreparedCands(
            val localLinks: List<AudioLink>,
            val validCands: List<AudioLink>,
            val rescueLinks: List<AudioLink>,
        ) {
            val remoteCands: List<AudioLink> get() = validCands + rescueLinks
        }

        /** 引擎等待的有界预算（根因⑥：等引擎加载，不越过冷启动承诺太多） */
        const val ENGINE_WAIT_BOUNDED_MS = 2_500L

        /**
         * ±5s 时长校验是否需要等待流时长就绪（纯函数，2026-11-22 用户快切实测配套）：
         * mp3 流起播后 ~1-2s 才解析出时长，校验跑在前面 6/6 被静默跳过 = 用户"时长一致"
         * 判据失效。基线可信（>30s）且流时长未就绪（≤1s）时等待；无基线/流已就绪不等待。
         */
        internal fun durationVerifyWaitNeeded(streamDurMs: Long, baselineMs: Long?): Boolean =
            baselineMs != null && baselineMs > 30_000L && streamDurMs <= 1_000L

        /** 流时长等待：总预算 1.5s，150ms 步进轮询（起播后时长通常 1-2s 内就绪） */
        const val DURATION_WAIT_POLLS = 10
        const val DURATION_WAIT_STEP_MS = 150L
        const val AWAIT_POLL_MS = 50L
        /** 竞速预算：抢跑窗口，抢不到就让慢轮接手（压缩后慢轮有预算跑满 2-3 轮） */
        const val FAST_RACE_BUDGET_MS = 1_600L
        const val SLOW_RESOLVE_BUDGET_MS = 6_000L
        const val SLOW_AWAIT_START_MS = 6_000L

        /**
         * 单次点歌/切歌的全局预算（硬上限）：fast 竞速 + 慢速补试 + 起播等待合计不超过它。
         * 这是「3~5s 起播」的兑现口径 —— 超出即降级（进兜底/终态），而不是继续叠加白等。
         * 正常路径（预热/锁定命中）在 3s 内返回，看不到这个上限。
         */
        const val TOTAL_BOOT_BUDGET_MS = 4_500L

        /** 竞速最多占用的时长：给慢轮与起播留出剩余预算（冷启动首播也落在 5s 内） */
        const val FAST_RACE_MAX_MS = 2_000L

        /** 起播等待的保底时长：剩余预算低于它就不值得再起播，直接判失败换下一条 */
        const val MIN_BOOT_AWAIT_MS = 800L

        /** 慢速补试的保底预算：探测本身并行、单轮 1.2s 内可完成，800ms 足够开一轮 */
        const val MIN_SLOW_BUDGET_MS = 800L

        /** 兜底门禁：autoSwitch 开启时至少跑过 N 轮慢轮才允许进 B站音轨兜底（跳切不轻易跨界） */
        const val MIN_FALLBACK_ROUNDS = 2

        const val MAX_REMOTE_ATTEMPTS = 8
        const val MAX_COVER_ATTEMPTS = 3
        const val MAX_EXPIRED_RETRY = 3

        /** 距全局预算截止还剩多久（可为负，调用方据此判断"还值不值得开新一步"） */
        fun remainingBootMs(deadlineAt: Long): Long = deadlineAt - System.currentTimeMillis()

        /** 取「剩余预算」与「本步理想预算」的较小值；剩余不足 [minMs] 时返回 null = 不再开新步骤 */
        fun budgetWithin(deadlineAt: Long, idealMs: Long, minMs: Long): Long? {
            val remaining = remainingBootMs(deadlineAt)
            if (remaining < minMs) return null
            return minOf(idealMs, remaining)
        }

        /** 在全局预算内等待起播：剩余不足 [minMs] 直接判失败，避免最后一条又吃满整段超时 */
        suspend fun awaitStartWithin(epoch: Int, deadlineAt: Long, idealMs: Long, minMs: Long): Boolean {
            val ms = budgetWithin(deadlineAt, idealMs, minMs) ?: return false
            if (PlaybackStartWaiter.wait(epoch, ms)) return true
            // 空窗保护（v0.13.56）：若超时瞬间压根没有新起播尝试（epoch 不匹配），
            // 说明 wait 期间状态没来得及进入"本次尝试"，此时立即判失败会误跳下一首；
            // 给 500ms 空窗让 playUrl 的事件真正落到状态流上。
            val st0 = PlayerController.state.value
            if (st0.epoch != epoch) {
                val grace0 = minOf(deadlineAt - System.currentTimeMillis(), 500L).coerceAtLeast(0L)
                if (grace0 > 0 && PlaybackStartWaiter.wait(epoch, grace0)) return true
            }
            // 慢连接宽限（用户报告"歌单的第一首歌很容易跳到第二首"，2026-11-01）：
            // 会话内首次播放要建 TCP+TLS 冷连接，理想窗（2.5s）内常常只完成握手还没缓冲出
            // 首包 → 被判超时 → autoSkip 下一首；而下一首因连接已预热秒起——于是"第一首
            // 总是跳"。判定：超时瞬间若播放器仍在 buffering（连接活着、在拉数据），
            // 说明只是慢不是坏 → 继续等到总预算截止（4.5s），不突破用户 5s 承诺；
            // 若 buffering 已停（真死链）→ 维持原判。
            val st = PlayerController.state.value
            if (grantSlowStartGrace(st, epoch)) {
                // 宽限以剩余预算为上限，绝不越过 TOTAL_BOOT_BUDGET_MS（4.5s）。
                // 旧实现 maxOf(remaining, 1500) 在预算耗尽后仍硬等 1.5s，把切歌拖到 6s
                // （用户报告"切歌时间变长"，2026-11-02）。
                // 下限 300ms 兜住状态轮询（200ms）与事件传播延迟的边界差。
                val grace = slowStartGraceMs(deadlineAt, System.currentTimeMillis())
                if (grace > 300) {
                    android.util.Log.i(
                        "YY-SPEED",
                        "慢连接宽限 ${grace}ms（仍在 buffering，等首包）",
                    )
                    return PlaybackStartWaiter.wait(epoch, grace)
                }
            }
            return false
        }

        /** 慢连接宽限判定（纯函数，便于单测）：仅当错误纪元匹配且仍在缓冲时放行 */
        fun grantSlowStartGrace(state: com.yinyue.player.player.PlayerUiState, epoch: Int): Boolean =
            state.epoch == epoch && state.buffering && !state.isPlaying

        /**
         * 兜底门禁判定（纯函数）：什么时候允许进 B站音轨兜底——
         * 关闭自动切源 / 无脚本（音源1 无从解析）/ 候选一条不剩（不用等满 2 轮慢轮）/ 慢轮已跑满。
         * v0.13.52 起候选为空也放行：避免弱网下慢轮吃光预算、起播等待不足 800ms 被判失败而跳歌。
         * [starvedButAttempted]（RC3 配套 2026-11-22 冒烟 J 实锤）：慢轮因全局预算饥饿只跑过
         * 一次救场轮（本地预算）且脚本源已被真实竞速尝试——脚本机会已给足，继续拦兜底只会
         * 锁死成 autoSkip（4×『仅跑0轮慢轮』→『全部候选失败』→跳歌即此死锁），放行兜底。
         */
        fun fallbackGateDecision(
            autoSwitch: Boolean,
            hasScript: Boolean,
            noCandidatesLeft: Boolean,
            slowRoundsRun: Int,
            starvedButAttempted: Boolean = false,
        ): Boolean =
            !autoSwitch || !hasScript || noCandidatesLeft || slowRoundsRun >= MIN_FALLBACK_ROUNDS || starvedButAttempted

        /** 瞬时抖动重试判定（纯函数）：自动切源且有脚本、非连切模式时，每曲一次的抖动重试才放行 */
        fun jitterRetryDecision(retryUsed: Boolean, autoSwitch: Boolean, hasScript: Boolean, rapidSwitching: Boolean): Boolean =
            !retryUsed && autoSwitch && hasScript && !rapidSwitching

        /** 连切模式判定（纯函数）：3s 内连续切歌 → 竞速减半 + 跳过慢轮/宽限/抖动重试 */
        fun rapidSwitching(nowMs: Long, lastSwitchAtMs: Long): Boolean =
            lastSwitchAtMs > 0 && nowMs - lastSwitchAtMs < 3_000

        /**
         * 本链是否已被更新的起播请求取代（快速连切竞态，用户报告"快速切歌异常"，2026-11-08）：
         * 连发 NEXT 时每个 nextTrack 都会重走解析链并递增起播纪元——旧链的等待超时/失败分支
         * 与新链互相打架，产生连锁误判超时 + autoSkip 连锁。lastStartEpoch 由 playUrl/playMv
         * 同步写入（比 state 刷新更即时），旧链在任何关键分支前检查并静默退出。
         */
        fun supersededByNewerRequest(myEpoch: Int): Boolean =
            PlayerController.lastStartEpoch > myEpoch

        /** 宽限时长：剩余预算与 1.5s 取小、非负（预算耗尽即 0，绝不越过 TOTAL_BOOT_BUDGET_MS） */
        fun slowStartGraceMs(deadlineAt: Long, nowMs: Long): Long =
            minOf(deadlineAt - nowMs, 1_500L).coerceAtLeast(0L)

        /**
         * 尾部死区宽度：位置距流声明末尾 ≤2s 视为"贴尾"（与 IO错误@尾部直切同口径，
         * 允许负值——seek 落点越过声明末尾同样是尾部死区）。
         */
        const val TAIL_DEAD_ZONE_MS = 2_000L

        /**
         * 尾部 BUFFERING 停滞驻留多久判死：无事件死区需要观察期，太短会误杀尾部慢缓冲
         * （CDN 补最后一段）与 seek 后的正常到位；8s 足够尾部慢缓冲自愈，远小于"永久卡死"。
         */
        const val TAIL_STALL_SKIP_MS = 8_000L

        /**
         * 尾部 BUFFERING 停滞判定（纯函数，2026-11-19 实锤"拖动进度条到绝对末尾永久卡死"）：
         * seek 落在流声明末尾 ±300ms 内而流实际数据更短（或尾部 Range 永读不满）时，播放器
         * 停在 BUFFERING——不 ENDED、不报 IO 错误、seek 被 hold 拉回后位置纹丝不动，
         * v0.13.76 的「IO错误@尾部」（要错误事件）与本停滞检测（要 isPlaying）都覆盖不到。
         * 判定四要素：未播放（排除正常播放/暂停）+ 缓冲中（排除暂停态）+ 贴尾 ≤2s
         * （排除起播慢缓冲）+ 驻留 ≥[TAIL_STALL_SKIP_MS]（排除瞬时尾部重缓冲）。
         */
        fun tailStallSkip(
            buffering: Boolean,
            isPlaying: Boolean,
            positionMs: Long,
            durationMs: Long,
            stallMs: Long,
        ): Boolean =
            !isPlaying && buffering && durationMs > 0L &&
                durationMs - positionMs <= TAIL_DEAD_ZONE_MS &&
                stallMs >= TAIL_STALL_SKIP_MS

        @Volatile
        private var instance: PlaybackCoordinator? = null

        fun get(context: Context): PlaybackCoordinator =
            instance ?: synchronized(this) {
                instance ?: PlaybackCoordinator(context.applicationContext).also { instance = it }
            }
    }
}
