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
import com.yinyue.player.player.PlayerUiState
import com.yinyue.player.player.PlaceholderAdvance
import com.yinyue.player.player.cache.MusicCache
import com.yinyue.player.script.ScriptManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext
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
     * 本轮自动跳歌链计数（用户手势起播时清零，不随中途某首"起播成功"清零）。
     * 第 1 类用户问题"车机下一首连续切歌"：队列里部分歌能兜底起播、部分失败，
     * 旧计数被起播成功清掉 → 熔断永不触发 → 失败歌把队列反复烧穿。
     */
    @Volatile
    private var consecutiveAutoSkips: Int = 0

    /**
     * 用户手势令牌（第 1 类"连续切歌"硬约束，2026-12-05 真机冒烟）：
     * 每次用户点歌/切歌/恢复都递增；失败链在真正 autoSkip 前比对自己启动时的令牌，
     * 不一致即说明用户已经接管，旧链必须静默退出——不能靠 lastStartEpoch
     * （自动跳歌链自身也会 playUrl 推进纪元，等于自己取代自己，守卫失效）。
     */
    @Volatile
    private var userGestureToken: Int = 0

    /**
     * 熔断闩锁：本轮自动跳歌达到上限后置位，只有用户手势能解除。
     * 旧实现到上限后 `consecutiveAutoSkips = 0` 清零，下一轮又从 1 开始，
     * 全失效队列会被无限烧穿（真机冒烟 18:12 日志实锤）。
     */
    @Volatile
    private var autoSkipTripped: Boolean = false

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
     * 起播时长校验剔除的坏版本直链（按 URL 记拒，TTL 内解析层不再采用；link 本身可经
     * 其它脚本重新取得完整版，不整条封死）。平台级计数仍按本歌累计（见 platformRejectsBySong）。
     * 解析坏容器仍按链级记入本表，坏链不再进候选（见根因⑪）。
     */
    private val durationRejectedBySong = java.util.concurrent.ConcurrentHashMap<Long, MutableSet<Long>>()

    /** 晚到确认错版本后的自动换源重试计数（每个用户手势周期重置，避免错流循环重播） */
    private val lateDurationRecoveries = java.util.concurrent.ConcurrentHashMap<Long, Int>()

    /**
     * 平台级剔除计数（按歌分组，根因⑩）：同平台被时长校验剔除 ≥2 条 = 该平台对本歌的
     * 池大概率整池坏版本，亚军接播时该平台剩余候选降级到队尾，先试其他平台。
     */
    private val platformRejectsBySong =
        java.util.concurrent.ConcurrentHashMap<Long, java.util.concurrent.ConcurrentHashMap<String, Int>>()

    /**
     * 运行期实测流时长（按歌分组，2026-12-20 真机日志《相见恨晚》实锤）：wy 与 kw 两条
     * 独立平台流都报 254s，而查找表/实体持久值只有 232s（单一来源被错版本污染）→ 旧口径
     * 把两条真实流全剔除、最后放行 229s 的错版本。累积不同平台的实测值，凑够共识即把基准
     * 纠正为新值（写会话表 + 实体表），当前流直接放行，不再 pause/重播。
     */
    private val observedDurationsBySong =
        java.util.concurrent.ConcurrentHashMap<Long, MutableList<Pair<String, Long>>>()

    private fun observedDurationsFor(musicId: Long): MutableList<Pair<String, Long>> =
        observedDurationsBySong.getOrPut(musicId) {
            java.util.Collections.synchronizedList(ArrayList())
        }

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
            PlayerController.ended.collect { endedEpoch ->
                // ENDED carries the epoch captured at emission. If a user NEXT/point-play (or a
                // newer chain) advanced it before this collector ran, the completion belongs to
                // the previous track and must not auto-advance over the user selection.
                if (endedSignalIsStale(endedEpoch, PlayerController.lastStartEpoch)) {
                    android.util.Log.i(
                        "YY-END",
                        "ENDED 信号已过期（emit=" + endedEpoch + " now=" +
                            PlayerController.lastStartEpoch + "），丢弃",
                    )
                    return@collect
                }
                onTrackEnded()
            }
        }
        // 播放中错误断点恢复（2026-11-15 真机日志：红昭愿播到尾部缓存 span 被淘汰
        // → ERROR_CODE_IO_FILE_NOT_FOUND 空路径 → IDLE 停止，旧版无恢复路径，
        // 5 秒空窗后靠用户手动点播放）。起播已成功的曲子中途报错：同曲从当前位置
        // 重走解析链（断点重竞速），上限 2 次（playbackErrorRetryCount 起播成功清零）。
        scope.launch {
            PlayerController.errors.collect { err ->
                val mid = _nowPlaying.value
                val errToken = userGestureToken
                val errEpoch = PlayerController.lastStartEpoch
                if (mid.mvMode) {
                    if (mid.exhausted) return@collect
                    if (err.epoch != errEpoch) return@collect
                    val ref = currentMv ?: return@collect
                    if (mvErrorRetryDecision(midPlaybackRetryCount) == MvRecovery.RETRY) {
                        midPlaybackRetryCount++
                        android.util.Log.w(
                            "YY-END",
                            "MV 播放错误 ${err.errorCode}，「${mid.songName}」重新解析（第 $midPlaybackRetryCount 次）",
                        )
                        playMv(ref.bvid, ref.title, ref.author, ref.coverUrl, fromUser = false, expectedUserToken = errToken)
                    } else {
                        android.util.Log.w("YY-END", "MV 播放错误且重试耗尽，「${mid.songName}」保留条目暂停")
                        PlayerController.pauseKeepItem()
                        _nowPlaying.value = mid.copy(
                            switching = false,
                            exhausted = true,
                            exhaustedReason = "MV 播放中断，点播放重试",
                        )
                    }
                    return@collect
                }
                if (mid.musicId <= 0L) return@collect
                if (mid.exhausted) return@collect              // 起播链失败分支已在处理
                if (err.epoch != errEpoch) return@collect // 旧纪元错误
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
                    if (attemptAutoSkip(mid.songName, mid.musicId, errToken, "播放中断且重试已耗尽")) {
                        return@collect
                    }
                    android.util.Log.i("YY-END", "播放中断且重试已耗尽，「${mid.songName}」熔断暂停")
                    PlayerController.pauseKeepItem()
                    _nowPlaying.value = mid.copy(
                        switching = false,
                        exhausted = true,
                        exhaustedReason = "播放中断且恢复失败，点播放重试",
                    )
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
                    nextTrack(fromUser = false, expectedUserToken = errToken)
                    return@collect
                }
                android.util.Log.w(
                    "YY-END",
                    "播放中错误 ${err.errorCode} @${resumePos / 1000}s，「${mid.songName}」断点重竞速（第 $midPlaybackRetryCount 次）",
                )
                // 断点重竞速是系统自愈，不是用户手势：不能清零本轮熔断计数。
                play(mid.musicId, resumePos, fromUser = false, expectedUserToken = errToken)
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
            // 切换窗口静默停摆的驻留起点（见下方看门狗注释）
            var silentStallSince = 0L
            var silentStallMusicId = 0L
            var silentStallBvid: String? = null
            while (true) {
                kotlinx.coroutines.delay(3_000)
                val mid = _nowPlaying.value
                val watchToken = userGestureToken
                val st = PlayerController.state.value
                val pos = PlayerController.position.value
                val now = System.currentTimeMillis()
                if (mid.exhausted) {
                    tailStallSince = 0L
                    lastPos = pos
                    lastProgressAt = now
                    continue
                }
                // MV 线（第 4 类"播放一半停止、播放键变停止键"补齐，2026-12-05）：
                // 旧实现整体跳过 mvMode，理由是"MV 有自己的恢复路径"——但 MV 只有 ENDED
                // 续播，起播失败/播放中错误都没有接管（playMvInternal 失败只把 switching
                // 置 false；错误监听对 musicId<=0 直接 return）。车机播 MV 时解析超时或
                // CDN 拒绝后就是"歌名还在、进度不动、播放键是停止态"。
                // MV 没有音源候选可轮换，恢复手段是按 bvid 重走解析（≤2 次），耗尽则保留
                // 条目暂停（点播放可恢复），绝不 stop 成 STATE_NONE。
                if (mid.mvMode) {
                    tailStallSince = 0L
                    // MV 身份用 currentMv.bvid（NowPlaying 不带 bvid）；换 MV 即重置驻留计时，
                    // 否则上一支 MV 的停摆计时会带到下一支，刚起播就被判停摆并重复解析。
                    val mvKey = currentMv?.bvid
                    if (silentStallBvid != mvKey) {
                        silentStallBvid = mvKey
                        silentStallSince = 0L
                    }
                    // 用户暂停（playWhenReady=false）不是"链路停摆"：暂停后播放器就是
                    // READY + 非播放 + 非缓冲，旧口径会在 8s 后重播并把用户进度冲掉。
                    // 计时口径统一走 silentStallClockRuns（纯函数，单测钉住）。
                    val stalled = silentStallClockRuns(mid.switching, st.playWhenReady) && !st.buffering
                    silentStallSince = if (stalled) {
                        if (silentStallSince == 0L) now else silentStallSince
                    } else {
                        0L
                    }
                    if (silentStallSince != 0L && silentStallShouldRecover(
                            switching = mid.switching,
                            buffering = st.buffering,
                            playWhenReady = st.playWhenReady,
                            stalledMs = now - silentStallSince,
                            superseded = supersededByNewerRequest(lastStartEpoch),
                            sameTrackInQueue = currentMv?.bvid == mvKey,
                        ) &&
                        PlaybackQueue.items.value.getOrNull(PlaybackQueue.currentIndex.value)
                            .let { it is PlaybackQueue.Item.Mv && it.bvid == mvKey }
                    ) {
                        silentStallSince = 0L
                        if (midPlaybackRetryCount >= 2) {
                            android.util.Log.w(
                                "YY-END",
                                "MV 切换窗口静默停摆（${SILENT_STALL_RECOVER_MS / 1000}s 无起播）「${mid.songName}」" +
                                    "重试耗尽 → 保留条目暂停（点播放可恢复）",
                            )
                            PlayerController.pauseKeepItem()
                            _nowPlaying.value = mid.copy(
                                switching = false,
                                exhausted = true,
                                exhaustedReason = "MV 起播未完成，点播放重试",
                            )
                        } else {
                            midPlaybackRetryCount++
                            android.util.Log.w(
                                "YY-END",
                                "MV 切换窗口静默停摆（${SILENT_STALL_RECOVER_MS / 1000}s 无起播）「${mid.songName}」" +
                                    "→ 重新解析播放（第 $midPlaybackRetryCount 次）",
                            )
                            val ref = currentMv
                            if (ref != null) {
                                playMv(ref.bvid, ref.title, ref.author, ref.coverUrl, fromUser = false, expectedUserToken = watchToken)
                            } else {
                                PlayerController.pauseKeepItem()
                                _nowPlaying.value = mid.copy(
                                    switching = false,
                                    exhausted = true,
                                    exhaustedReason = "MV 起播未完成，点播放重试",
                                )
                            }
                        }
                        continue
                    }
                    lastPos = pos
                    lastProgressAt = now
                    continue
                }
                if (mid.musicId <= 0L) {
                    tailStallSince = 0L
                    lastPos = pos
                    lastProgressAt = now
                    continue
                }
                // 切回音频线：MV 的停摆身份作废，避免下一次进 MV 时沿用旧 bvid 的计时
                silentStallBvid = null
                // 尾部 BUFFERING 停滞直切（2026-11-19 实锤"拖动进度条到绝对末尾永久卡死"）：
                // seek 落在流声明末尾 ±300ms 内而流实际数据更短（或尾部 Range 永读不满）时，
                // 播放器停在 BUFFERING——不 ENDED、不报错、无 IO 事件；v0.13.76 的
                // 「IO错误@尾部」（要错误事件）与下方播放停滞检测（要 isPlaying）都覆盖不到
                // → 永久卡死、永不切歌。判定口径见 tailStallSkip（纯函数，单测钉住）：
                // 未播放 + 缓冲中 + 贴尾 ≤2s + 驻留 ≥8s。驻留从条件首次满足起算，
                // 任一条件中断（起播到位/暂停/离开尾区）即清零。
                // 尾部死区基准取**播放器实际时长**（第 3 类用户问题：单曲放到最后约剩 2s
                // 停止、车机已显示下一首）。声明时长常比流实际更长（B站音轨/剪辑源），
                // 用声明时长会把"正常收尾"判成尾部死区并直接切歌。实际时长缺失才回退声明。
                val tailDur = tailDeadZoneBase(
                    PlayerController.state.value.durationMs,
                    mid.durationMs ?: 0L,
                )
                val tailStallLive = !st.isPlaying && st.buffering &&
                    tailDur > 0L && (tailDur - pos) <= TAIL_DEAD_ZONE_MS
                tailStallSince = if (tailStallLive) {
                    if (tailStallSince == 0L) now else tailStallSince
                } else {
                    0L
                }
                if (tailStallLive && now - tailStallSince >= TAIL_STALL_SKIP_MS) {
                    android.util.Log.w(
                        "YY-END",
                        "尾部 BUFFERING 停滞 ${TAIL_STALL_SKIP_MS / 1000}s+（pos=${pos / 1000}s ≈ dur " +
                            "${tailDur / 1000}s，无 ENDED/无错误/seek 被忽略）" +
                            "→ 自动下一首「${mid.songName}」",
                    )
                    tailStallSince = 0L
                    lastPos = pos
                    lastProgressAt = now
                    nextTrack(fromUser = false, expectedUserToken = watchToken)
                    continue
                }
                // 静默停摆看门狗（2026-12-05 三 AVD 冒烟实锤，第 4 类"播放一半停止、
                // 手机和车机播放键都变成停止键"）：链路在切换窗口内静默退出（例如兜底
                // 起播判超时但被新纪元守卫拦下）后，switching 永久为 true、播放器停在
                // IDLE/READY 且无人恢复——用户看到歌名还在、进度不动、播放键是停止态。
                // 判定：switching 挂着 + 非播放 + 非缓冲 + 驻留 ≥8s（缓冲交给上面的
                // 尾部/慢缓冲路径）。恢复：先断点重竞速（≤2 次），耗尽则保留条目暂停并
                // 置 exhausted（点播放可 resume 重试，绝不 stop 成 STATE_NONE）。
                if (!st.isPlaying) {
                    // 计时必须按歌曲重置：旧实现只按 switching 起算，上一首切换窗口的计时
                    // 会带到下一首（5554 实测「宁夏」刚起播 1.5s 就被判 8s 停摆 → 重播
                    // 旧曲 → 队列下标 3 被拉回 2，用户连按的 NEXT 被吃掉，第 1 类回归）。
                    if (silentStallMusicId != mid.musicId) {
                        silentStallMusicId = mid.musicId
                        silentStallSince = 0L
                    }
                    // 用户暂停（playWhenReady=false）不是停摆：暂停后播放器必然是非播放/
                    // 非缓冲，旧口径 8s 后误判并重播，把用户的尾部 seek 冲回开头
                    // （5558 实测 seek 267792→180ms）。
                    if (silentStallClockRuns(mid.switching, st.playWhenReady)) {
                        silentStallSince = if (silentStallSince == 0L) now else silentStallSince
                    } else {
                        silentStallSince = 0L
                    }
                    val sameTrackInQueue = PlaybackQueue.items.value
                        .getOrNull(PlaybackQueue.currentIndex.value)
                        .let { it is PlaybackQueue.Item.Audio && it.musicId == mid.musicId }
                    if (silentStallSince != 0L && silentStallShouldRecover(
                            switching = mid.switching,
                            buffering = st.buffering,
                            playWhenReady = st.playWhenReady,
                            stalledMs = now - silentStallSince,
                            superseded = supersededByNewerRequest(lastStartEpoch),
                            sameTrackInQueue = sameTrackInQueue,
                        )
                    ) {
                        silentStallSince = 0L
                        if (midPlaybackRetryCount >= 2) {
                            android.util.Log.w(
                                "YY-END",
                                "切换窗口静默停摆（${SILENT_STALL_RECOVER_MS / 1000}s 无起播）「${mid.songName}」" +
                                    "重试耗尽 → 保留条目暂停（点播放可恢复）",
                            )
                            PlayerController.pauseKeepItem()
                            _nowPlaying.value = mid.copy(
                                switching = false,
                                exhausted = true,
                                exhaustedReason = "起播未完成，点播放重试",
                            )
                        } else {
                            midPlaybackRetryCount++
                            android.util.Log.w(
                                "YY-END",
                                "切换窗口静默停摆（${SILENT_STALL_RECOVER_MS / 1000}s 无起播）「${mid.songName}」" +
                                    "→ 断点重竞速（第 $midPlaybackRetryCount 次）",
                            )
                            play(mid.musicId, pos, fromUser = false, expectedUserToken = watchToken)
                        }
                        continue
                    }
                    lastPos = pos
                    lastProgressAt = now
                    continue
                }
                silentStallSince = 0L
                if (pos != lastPos) {
                    lastPos = pos
                    lastProgressAt = now
                    continue
                }
                if (now - lastProgressAt < 15_000) continue
                lastProgressAt = now
                if (midPlaybackRetryCount >= 2) {
                    android.util.Log.i(
                        "YY-END",
                        "播放停滞且重试已耗尽，「${mid.songName}」熔断暂停" +
                            "（isPlaying=${st.isPlaying} playWhenReady=${st.playWhenReady} " +
                            "state=${st.playbackState} dur=${st.durationMs} buffered=${st.bufferedPositionMs} " +
                            "pos=$pos url=${st.currentUrl?.takeLast(60) ?: "-"}）",
                    )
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
                    "播放停滞（15s 无推进 @${pos / 1000}s，「${mid.songName}」）断点重竞速（第 $midPlaybackRetryCount 次）" +
                        "（isPlaying=${st.isPlaying} playWhenReady=${st.playWhenReady} " +
                        "state=${st.playbackState} dur=${st.durationMs} buffered=${st.bufferedPositionMs} " +
                        "url=${st.currentUrl?.takeLast(60) ?: "-"}）",
                )
                play(mid.musicId, pos, fromUser = false, expectedUserToken = watchToken)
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

    /**
     * 起播请求序号（第 1 类"连切少切一首"硬守卫，2026-12-05 三 AVD 实锤）：
     *
     * `playJob.cancel()` 只能打断**挂起点**。旧自动续播链若已经越过 `ensureActive()`
     * 进入 `playInternal`，会在取消生效前一路跑到 `syncIndexToAudio(musicId)`——把用户
     * 刚 NEXT 推进的下标**拉回上一首**。5556 实测：ENDED 自动续播(勇气) 与用户 NEXT(晴天)
     * 同一毫秒进入，自动链随后 `队列下标对齐 0 → 1（musicId=44）`，用户那次 NEXT 被吃掉，
     * 三连 NEXT 净推进 1 而不是 2（2 首队列按模）。
     *
     * 修复：每次 `launchPlay` 递增序号并把序号带进起播函数；起播函数在任何**副作用**
     * （队列对齐/状态覆写/缓存保护解除）之前比对序号，不是最新请求就静默退出。
     */
    @Volatile
    private var playRequestSeq: Int = 0

    /** Serializes the check-token/cancel/increment sequence in [launchPlay]. */
    private val playRequestLock = Any()

    /**
     * Starts one playback request.
     *
     * @param expectedUserToken non-null = system auto chain (ENDED advance, error recovery,
     *   stall watchdog, autoSkip). If the user gesture token changed while the chain was
     *   advancing, the request is dropped AND the user's playJob is never cancelled.
     *   The old unconditional cancel let a late auto chain cancel the user's fresh request
     *   and then pull the queue index back to the previous track (issue 1: skipped NEXT).
     *   Check and cancel share one lock to close that race window.
     * @return true when the request was actually launched.
     */
    private fun launchPlay(
        expectedUserToken: Int? = null,
        block: suspend (Int) -> Unit,
    ): Boolean {
        // Reentrant: nextTrack()/previousTrack() enqueue an auto request while already holding
        // this lock, so the token check and the cancel stay atomic with respect to user input.
        synchronized(playRequestLock) {
            if (expectedUserToken != null && autoChainSuperseded(expectedUserToken, userGestureToken)) {
                android.util.Log.i(
                    "YY-END",
                    "auto chain superseded by user gesture (token=" + expectedUserToken +
                        " now=" + userGestureToken + "), drop",
                )
                return false
            }
            playJob?.cancel()
            val seq = ++playRequestSeq
            playJob = scope.launch { withTransitionWakeLock { block(seq) } }
            return true
        }
    }

    private suspend fun attemptAutoSkip(
        songName: String,
        musicId: Long?,
        expectedToken: Int,
        reasonTag: String,
    ): Boolean {
        val autoSkipEnabled = runCatching { SettingsRepository.get(context).autoSkipOnError() }.getOrDefault(true)
        val queueSize = PlaybackQueue.items.value.size
        if (autoSkipAllowedWithLatch(autoSkipEnabled, autoSkipTripped, consecutiveAutoSkips, autoSkipFailCount, queueSize)) {
            autoSkipFailCount++
            consecutiveAutoSkips++
            android.util.Log.i(
                "YY-SKIP",
                "「${songName}」$reasonTag，自动切换下一首（本轮第 $consecutiveAutoSkips 首，" +
                    "musicId=${musicId ?: 0L}，队列=$queueSize，idx=${PlaybackQueue.currentIndex.value}）",
            )
            if (nextTrack(fromUser = false, expectedUserToken = expectedToken)) return true
        } else if (autoSkipEnabled && consecutiveAutoSkips >= AutoSkipGuard.MAX_CONSECUTIVE_FAILS) {
            autoSkipTripped = true
        }
        return false
    }

    private fun isChainSuperseded(myEpoch: Int, mySeekSeq: Int): Boolean =
        PlaybackRecoveryPolicy.chainSupersededByPlayOrSeek(myEpoch, mySeekSeq)

    private fun clearSwitchingIfSeekTookOver(musicId: Long, requestSeq: Int, chainSeekSeq: Int) {
        if (PlayerController.seekTakeoverSeq != chainSeekSeq &&
            !isStalePlayRequest(requestSeq) &&
            currentMusicId == musicId &&
            _nowPlaying.value.switching
        ) {
            _nowPlaying.value = _nowPlaying.value.copy(switching = false)
        }
    }

    private suspend fun settleAudioStreamSuccess(
        music: MusicEntity,
        musicId: Long,
        link: AudioLink,
        resolved: MusicUrlResolver.Resolved,
        epoch: Int,
        bootT0: Long,
        requestSeq: Int,
        logMessage: String,
    ): Boolean {
        if (isStalePlayRequest(requestSeq)) return false
        playingLinkPlatform = link.platform
        playingLinkPlatformEpoch = epoch
        autoSkipFailCount = 0
        jitterRetryUsed = false
        cancelFallbackProbe()
        // 起播成功：取消本歌剩余候选的慢轮预热（避免残留脚本请求占用后续切歌引擎）
        SourceResolution.cancelWarmForMusic(musicId)
        recordPlayHistory(musicId)
        playingCacheUrl?.let { MusicCache.clearPlaying(it) }
        MusicCache.markPlaying(resolved.url)
        playingCacheUrl = resolved.url
        val linkState = when (link.cacheState) {
            CacheState.LOCAL -> "本地缓存"
            CacheState.EXPIRED -> "已失效"
            else -> "在线"
        }
        MusicUrlResolver.get(context).cancelInFlightForMusic(musicId)
        _nowPlaying.value = _nowPlaying.value.copy(
            linksSummary = "${link.platform}@${resolved.quality.lxName}",
            switching = false,
            exhausted = false,
            linkState = linkState,
            playingLinkId = link.id,
        )
        android.util.Log.i("YY-SPEED", logMessage)
        SourcePreflight.warmNext(context)
        prefetchMv(music)
        return true
    }

    /** 本起播请求是否已被更新的请求取代（含未挂起就被取消的迟派发链） */
    private fun isStalePlayRequest(seq: Int): Boolean = isStalePlayRequest(seq, playRequestSeq)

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
            is PlaybackQueue.Item.Audio -> {
                // 切歌瞬间先把界面标题/歌词切到目标曲（用户报告：点下一首后界面仍显示
                // 上一首、过一会儿才切过去）——起播链随后按实体数据补齐其余字段。
                _nowPlaying.value = PendingNowPlayingPolicy.pendingTrack(
                    _nowPlaying.value, item.musicId, item.title, item.artist,
                )
                play(item.musicId, 0)
            }
            // 队列 MV 项没存封面，但当前曲的 NowPlaying 里可能有（同一首从搜索页以封面起播时）——
            // 带上它，车机/通知栏大图才不会在队列内切歌后变成空白。
            is PlaybackQueue.Item.Mv -> playMv(item.bvid, item.title, item.artist, currentMvCoverFor(item.bvid))
        }
    }

    /** 队列内 MV 切歌时的封面兜底：仅当 bvid 与当前 MV 一致才复用，避免张冠李戴 */
    private fun currentMvCoverFor(bvid: String): String? =
        currentMv?.takeIf { it.bvid == bvid }?.coverUrl

    /** 自动跳歌链内部推进：不清熔断计数、不作废自身纪元 */
    private fun playQueueItemAuto(item: PlaybackQueue.Item, chainToken: Int = userGestureToken) {
        when (item) {
            is PlaybackQueue.Item.Audio -> play(item.musicId, 0, fromUser = false, expectedUserToken = chainToken)
            is PlaybackQueue.Item.Mv ->
                playMv(item.bvid, item.title, "B站 MV", null, fromUser = false, expectedUserToken = chainToken)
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
    fun nextTrack(fromUser: Boolean = true, expectedUserToken: Int? = null): Boolean {
        // Snapshot before any user-gesture bookkeeping: an auto chain that loses the race to a
        // user NEXT must not jump the queue after the user already advanced it (issue 1).
        // Callers that observed the trigger earlier (ENDED collector) pass their snapshot so a
        // user gesture landing between observation and this call also invalidates the chain.
        val chainToken = expectedUserToken ?: userGestureToken
        if (fromUser) {
            // 记录 prev->last：连切判定锚点是上上次手势（单次手势不自我激活连切）
            prevSwitchAtMs = lastSwitchAtMs
            lastSwitchAtMs = System.currentTimeMillis()
            consecutiveAutoSkips = 0
            autoSkipTripped = false
            // 手势即作废旧失败链：否则新歌还在解析时，上一首的 autoSkip 链会继续跳，
            // 把用户刚选的歌覆盖掉（第 1 类"连续切歌"）。
            userGestureToken++
            PlayerController.supersedeInFlightChains()
        }
        val next = PlayModeLogic.nextIndex(
            PlaybackQueue.currentIndex.value,
            PlaybackQueue.items.value.size,
            playMode,
        ) ?: run {
            // 第 6 轮疑点3（快按键被吞）配套：每个可能静默吞键的分支都留痕
            android.util.Log.i("YY-QUEUE", "nextTrack：队列尽头/空队列，stopAtQueueEnd（无跳转）")
            stopAtQueueEnd()
            return false
        }
        val item = synchronized(playRequestLock) {
            if (!fromUser && autoChainSuperseded(chainToken, userGestureToken)) {
                android.util.Log.i(
                    "YY-QUEUE",
                    "nextTrack: auto chain superseded by user gesture, drop (token=" + chainToken +
                        " now=" + userGestureToken + ")",
                )
                return false
            }
            // Reserve the index and enqueue the play request in one critical section, so a
            // user NEXT cannot slip between jumpTo() and launchPlay() (issue 1 race).
            // 2026-12-21 真机/设备实锤（三连 NEXT 期望 idx=5 实际=2）：fromUser=true 时
            // playQueueItem 曾在锁外调用，NEXT#1 的 playQueueItem 被主线程延迟到三连
            // 都跳完后才执行 → play(2) 拿到最新 seq（不 stale）→ syncIndexToAudio(2) 把
            // 下标从 5 拉回 4（日志「队列下标对齐 5 → 4（musicId=2）」）。
            // launchPlay 本身就在这把锁里（reentrant），锁内调用安全。
            val jumped = PlaybackQueue.jumpTo(next)
            if (jumped != null) {
                if (fromUser) playQueueItem(jumped) else playQueueItemAuto(jumped, chainToken)
            }
            jumped
        } ?: run {
            // 疑点3：jumpTo 失败=队列瞬时为空/下标越界（UI playList 重建竞态？），
            // 旧实现静默 return false——此处留痕供按键丢失对账
            android.util.Log.w(
                "YY-QUEUE",
                "nextTrack：jumpTo($next) 失败（queue=${PlaybackQueue.items.value.size} 条 idx=${PlaybackQueue.currentIndex.value}），本次手势被吞",
            )
            return false
        }
        android.util.Log.i(
            "YY-QUEUE",
            "nextTrack：→ ${item.title}（fromUser=$fromUser）",
        )
        return true
    }

    fun previousTrack(fromUser: Boolean = true, expectedUserToken: Int? = null): Boolean {
        val chainToken = expectedUserToken ?: userGestureToken
        if (fromUser) {
            // 记录 prev->last：连切判定锚点是上上次手势（单次手势不自我激活连切）
            prevSwitchAtMs = lastSwitchAtMs
            lastSwitchAtMs = System.currentTimeMillis()
            consecutiveAutoSkips = 0
            autoSkipTripped = false
            userGestureToken++
            PlayerController.supersedeInFlightChains()
        }
        val prev = PlayModeLogic.previousIndex(
            PlaybackQueue.currentIndex.value,
            PlaybackQueue.items.value.size,
            playMode,
        ) ?: run {
            android.util.Log.i("YY-QUEUE", "previousTrack：队列尽头/空队列，stopAtQueueEnd（无跳转）")
            stopAtQueueEnd()
            return false
        }
        val item = synchronized(playRequestLock) {
            if (!fromUser && autoChainSuperseded(chainToken, userGestureToken)) {
                android.util.Log.i(
                    "YY-QUEUE",
                    "previousTrack: auto chain superseded by user gesture, drop (token=" + chainToken +
                        " now=" + userGestureToken + ")",
                )
                return false
            }
            val jumped = PlaybackQueue.jumpTo(prev)
            if (jumped != null) {
                if (fromUser) playQueueItem(jumped) else playQueueItemAuto(jumped, chainToken)
            }
            jumped
        } ?: run {
            android.util.Log.w(
                "YY-QUEUE",
                "previousTrack：jumpTo($prev) 失败（queue=${PlaybackQueue.items.value.size} 条 idx=${PlaybackQueue.currentIndex.value}），本次手势被吞",
            )
            return false
        }
        android.util.Log.i(
            "YY-QUEUE",
            "previousTrack：→ ${item.title}（fromUser=$fromUser）",
        )
        return true
    }

    private suspend fun onTrackEnded() {
        val chainToken = userGestureToken
        val mv = currentMv
        if (currentMusicId == 0L && mv == null) return
        // 停止位置/时长只取一次：占位过渡捕获的 endedPos 是"读后即清"的，
        // 下面的切换窗口守卫与提前结束判定必须共用同一份快照。
        val endedPos = PlayerController.consumeAutoAdvanceEndedPosMs() ?: PlayerController.position.value
        val actualDur = PlayerController.state.value.durationMs
        // 占位过渡/烧穿重入防护（2026-11-21 空 URI 占位修复配套，根因⑧）：
        // 修复后曲尾不再报 ENOENT（旧推进靠「IO错误@尾部」自愈），"播完"信号来自
        // ①live→blank 占位过渡（PlayerController.onPositionDiscontinuity）与
        // ②既有 STATE_ENDED。若解析下一首期间占位项被用户播放键恢复而烧穿到队列尽头，
        // ②会迟到重入 → 重复 nextTrack 连跳两首。切歌流程必先 stopAndClear→IDLE
        // （switching 窗口内不会出现合法 ENDED），故 switching 进行中的播完信号一律忽略。
        if (_nowPlaying.value.switching) {
            // 切换窗口内的"真尾部播完"不能一律吞掉（2026-12-05 5556 复现）：
            // 用户 seek 会推进全局纪元，旧解析链在"已被新请求取代"分支静默退出，
            // 但 switching 还挂在 true；随后这条**正在播的当前曲**自然播完，
            // ENDED 被"切歌进行中"守卫吞掉 → 尾部停住、车机显示下一首被停止
            // （日志：seek 58029/60029 → 自然过渡 @60029 → ENDED 信号被忽略）。
            // 判据：同曲 + 非空占位 + 已知时长 + 停止点已到尾（≥90%）。
            val blank = PlaceholderAdvance.isBlankPlaceholderUri(PlayerController.state.value.currentUrl)
            if (endedDuringSwitchIsRealTail(
                    switching = true,
                    sameTrack = currentMusicId == _nowPlaying.value.musicId,
                    blankPlaceholder = blank,
                    endedPosMs = endedPos,
                    durationMs = actualDur,
                )
            ) {
                android.util.Log.i(
                    "YY-END",
                    "切换窗口内的自然播完（pos=$endedPos dur=$actualDur），收口 switching 后按播完处理",
                )
                _nowPlaying.value = _nowPlaying.value.copy(switching = false)
            } else {
                android.util.Log.i("YY-END", "ENDED 信号被忽略：切歌进行中（switching=true）")
                return
            }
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
                // 断流续播是系统自愈，不是用户手势：不能清零熔断计数/不作废自身纪元
                play(currentMusicId, endedPos, fromUser = false, expectedUserToken = chainToken)
                return
            }
        }
        when (playMode) {
            PlayMode.SINGLE_LOOP -> {
                if (mv != null) replayMv(chainToken)
                else if (currentMusicId != 0L) {
                    play(currentMusicId, 0, fromUser = false, expectedUserToken = chainToken)
                }
            }
            PlayMode.NONE -> stopAtQueueEnd()
            else -> {
                if (PlaybackQueue.items.value.isNotEmpty()) {
                    nextTrack(fromUser = false, expectedUserToken = chainToken)
                } else if (mv != null) {
                    if (playMode == PlayMode.LIST) stopAtQueueEnd() else replayMv(chainToken)
                } else {
                    stopAtQueueEnd()
                }
            }
        }
    }

    /** MV 播完续播：纯音频形态且有音轨直链则复用（免二次解析），否则重走 MV 播放 */
    private fun replayMv(chainToken: Int = userGestureToken) {
        val mv = currentMv ?: return
        val now = _nowPlaying.value
        val audioUrl = now.mvAudioUrl
        if (!now.mvMode && !audioUrl.isNullOrBlank()) {
            launchPlay(chainToken) { seq ->
                if (isStalePlayRequest(seq)) return@launchPlay
                _nowPlaying.value = _nowPlaying.value.copy(switching = true)
                // 音轨续播同样要带封面：否则车机/通知栏在续播后失去大图（只影响元数据）
                val epoch = PlayerController.playUrl(
                    audioUrl, mv.title, mv.author, now.durationMs, mv.coverUrl,
                )
                lastStartEpoch = adoptOwnStartEpoch(lastStartEpoch)
                if (PlaybackStartWaiter.wait(epoch, 2_500L) && !isStalePlayRequest(seq)) {
                    autoSkipFailCount = 0
                    _nowPlaying.value = _nowPlaying.value.copy(linksSummary = "B站音轨", switching = false, exhausted = false)
                } else if (!isStalePlayRequest(seq)) {
                    _nowPlaying.value = _nowPlaying.value.copy(switching = false)
                }
            }
        } else {
            // MV 自然续播同属系统行为，不作废纪元/不清熔断
            playMv(mv.bvid, mv.title, mv.author, mv.coverUrl, fromUser = false, expectedUserToken = chainToken)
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
        play(musicId, resumePositionMs, fromUser = true)
    }

    /**
     * @param fromUser true = 点歌/恢复等用户手势（作废旧失败链并清零本轮跳歌计数）；
     *   false = 自动跳歌链内部推进（必须保留 consecutiveAutoSkips 熔断计数）。
     */
    private fun play(
        musicId: Long,
        resumePositionMs: Long,
        fromUser: Boolean,
        expectedUserToken: Int = userGestureToken,
    ) {
        if (fromUser) {
            // 用户手势立即作废上一首仍在跑的失败链，防止旧链 autoSkip 把刚点的歌覆盖
            //（第 1 类"连续切歌"）。自动跳歌链不能走这里，否则熔断计数被打穿。
            userGestureToken++
            autoSkipTripped = false
            lateDurationRecoveries.clear()
            PlayerController.supersedeInFlightChains()
            consecutiveAutoSkips = 0
        }
        launchPlay(if (fromUser) null else expectedUserToken) { seq ->
            playInternal(musicId, resumePositionMs, fromUser, seq)
        }
    }

    fun playQueueItemAt(index: Int) {
        // 同 nextTrack：手势记录 prev→last 链
        prevSwitchAtMs = lastSwitchAtMs
        lastSwitchAtMs = System.currentTimeMillis()
        consecutiveAutoSkips = 0
        autoSkipTripped = false
        userGestureToken++
        PlayerController.supersedeInFlightChains()
        when (val item = PlaybackQueue.jumpTo(index)) {
            is PlaybackQueue.Item.Audio -> {
                _nowPlaying.value = PendingNowPlayingPolicy.pendingTrack(
                    _nowPlaying.value, item.musicId, item.title, item.artist,
                )
                play(item.musicId)
            }
            is PlaybackQueue.Item.Mv -> playMv(item.bvid, item.title, item.artist, currentMvCoverFor(item.bvid))
            null -> Unit
        }
    }
    /**
     * 车机时间轴拖拽/点选（Player.seekTo(windowIndex, positionMs)）。
     *
     * 旧实现直接把 windowIndex 转给 [playQueueItemAt]，positionMs 被丢弃：
     * 车机上把进度拖到 2:30，播放器回到 0:00 重播（用户可见的"拖进度无效"）。
     * 这里区分两种语义：
     *  - 目标就是当前曲目（含 MV）→ 纯 seek，不重建播放链、不重置熔断/手势令牌，
     *    避免"拖一下进度 = 一次换歌"，也避免把正在跑的起播链打断；
     *  - 目标换了一首 → 仍走 [playQueueItemAt] 的完整起播链（需要重新解析直链）。
     *
     * @return true 表示已按 seek 处理，false 表示调用方应走换曲路径
     */
    fun seekWithinQueueItem(index: Int, positionMs: Long): Boolean {
        val item = PlaybackQueue.items.value.getOrNull(index) ?: return false
        val isCurrent = when (item) {
            is PlaybackQueue.Item.Audio -> shouldSeekWithinCurrentItem(
                mvMode = _nowPlaying.value.mvMode,
                currentMusicId = currentMusicId,
                currentMvBvid = currentMv?.bvid,
                currentIndex = PlaybackQueue.currentIndex.value,
                targetIndex = index,
                targetMusicId = item.musicId,
                targetMvBvid = null,
            )
            is PlaybackQueue.Item.Mv -> shouldSeekWithinCurrentItem(
                mvMode = _nowPlaying.value.mvMode,
                currentMusicId = currentMusicId,
                currentMvBvid = currentMv?.bvid,
                currentIndex = PlaybackQueue.currentIndex.value,
                targetIndex = index,
                targetMusicId = null,
                targetMvBvid = item.bvid,
            )
        }
        if (!isCurrent) return false
        android.util.Log.i(
            "YY-CAR",
            "car seek 同一曲目 index=$index pos=$positionMs（原地 seek，不重走起播链）",
        )
        PlayerController.seekTo(positionMs.coerceAtLeast(0L))
        return true
    }

    fun playMv(bvid: String, title: String, author: String = "B站 MV", coverUrl: String? = null) {
        playMv(bvid, title, author, coverUrl, fromUser = true)
    }

    private fun playMv(
        bvid: String,
        title: String,
        author: String,
        coverUrl: String?,
        fromUser: Boolean,
        expectedUserToken: Int = userGestureToken,
    ) {
        if (fromUser) {
            userGestureToken++
            autoSkipTripped = false
            PlayerController.supersedeInFlightChains()
            consecutiveAutoSkips = 0
        }
        // 换 MV（含按 bvid 重试之外的用户点歌）必须重置播放中重试计数：否则上一支 MV
        // 耗尽的重试次数会带到新 MV，第一次失败就直接落终态。
        if (currentMv?.bvid != bvid) midPlaybackRetryCount = 0
        currentMv = MvRef(bvid, title, author, coverUrl)
        launchPlay(if (fromUser) null else expectedUserToken) { seq ->
            playMvInternal(bvid, title, author, coverUrl, seq)
        }
    }

    fun switchTo(linkId: Long) {
        // 用户手动换源 = 用户手势：应作废旧失败链并解除熔断
        userGestureToken++
        autoSkipTripped = false
        PlayerController.supersedeInFlightChains()
        launchPlay { seq -> switchToInternal(linkId, seq) }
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
        // 用户点击音频/MV 切换 = 用户手势
        userGestureToken++
        autoSkipTripped = false
        PlayerController.supersedeInFlightChains()
        launchPlay { seq -> toggleMvModeInternal(seq) }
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
            lastStartEpoch = adoptOwnStartEpoch(lastStartEpoch)
            if (pos > 0) PlayerController.seekToInternal(pos)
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
    private suspend fun playInternal(
        musicId: Long,
        resumePositionMs: Long,
        fromUser: Boolean = true,
        requestSeq: Int = playRequestSeq,
    ) {
        // 本链启动时的用户手势令牌与 seek 接管序号：失败分支据此判断"用户是否已经接管"
        val chainToken = userGestureToken
        val chainSeekSeq = PlayerController.seekTakeoverSeq
        // 迟派发取消守卫（第 6 轮冒烟疑点3 实锤，2026-11-28）：launchPlay 在新请求到达时
        // cancel 旧 job——但旧协程若被 IO 调度延迟（线程池忙/主线程拥堵），其**取消发生在
        // 它开始执行之前**，首个挂起点前的所有副作用照常执行：队列对齐（syncIndexToAudio
        // 把更新手势刚推进的下标拉回旧曲——设备测试实锤三连 NEXT 0→1→2→(stale sync
        // 9002 把 2 拉回 1)→净推进 2，一次手势被吃）、currentMusicId 覆写、缓存淘汰保护
        // 解除。ensureActive 取消即抛，被取代的迟派发请求零副作用。
        coroutineContext.ensureActive()
        // 迟派发/已取消但未及中断的旧链：必须在任何副作用之前退出（见 [playRequestSeq]）。
        if (isStalePlayRequest(requestSeq)) {
            android.util.Log.i(
                "YY-END",
                "旧起播请求已被取代，静默退出（seq=$requestSeq 当前=$playRequestSeq id=$musicId）",
            )
            return
        }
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
        // 把已经推进的队列下标拉回旧曲（快速三连 NEXT 少消费一次：50x 实测 5→4）。
        synchronized(playRequestLock) {
            if (isStalePlayRequest(requestSeq)) return
            // 新起播请求：旧歌剩余候选的在途解析不再需要，立即取消避免占满脚本引擎拖慢本次切歌
            MusicUrlResolver.get(context).cancelInFlightExceptMusic(musicId)
            SourceResolution.cancelWarmExceptMusic(musicId)
            currentMusicId = musicId
            val fromIdx = PlaybackQueue.currentIndex.value
            if (PlaybackQueue.syncIndexToAudio(musicId)) {
                android.util.Log.i(
                    "YY-QUEUE",
                    "队列下标对齐 ${fromIdx + 1} → ${PlaybackQueue.currentIndex.value + 1}（musicId=$musicId）",
                )
            }
        }
        val music = db.musicDao().findById(musicId) ?: return
        // 界面曲目信息在读到实体后第一时间落盘（原先排在基准计算/停播放器之后）；
        // 旧歌词同步清空，避免切歌后界面还挂着上一首歌词（用户报告）。
        _nowPlaying.value = _nowPlaying.value.copy(
            musicId = musicId,
            songName = music.songName,
            artistName = music.artistName,
            lyricText = null,
            switching = true,
            durationMs = music.durationMs,
            coverUrl = music.coverUrl,
        )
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
        var baselineDuration = StandardDurationResolver.instantBaseline(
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

        lyricsLoader.beginTrack(musicId)

        val hasScript = ScriptManager.get(context).enabledScripts().isNotEmpty()
        if (hasScript) startFallbackProbe(music)

        // 候选准备（可重入）：本地文件与远端候选的完整推导。空库补搜等待后重跑一次，
        // 让"当次起播"用上刚落库的脚本源，而不是 31ms 直进兜底（第 2 轮冒烟 item1/10 实锤）。
        suspend fun prepareCands(): PreparedCands {
            val links0 = db.audioLinkDao().listValidByMusicOrdered(musicId)
            // 候选为空诊断（2026-12-05 冒烟实锤）：搜索刚落库 28~39 条 REMOTE 链接，
            // 起播却拿到 0 条并直接落 B 站兜底。这里把"有效查询 vs 全量查询"同一时刻对照，
            // 用于区分 SQL 口径问题（EXPIRED/状态）与实体 id 不一致。
            if (links0.isEmpty()) {
                val all = db.audioLinkDao().listByMusicOrdered(musicId)
                android.util.Log.w(
                    "YY-SPEED",
                    "候选为空诊断：id=$musicId valid=0 total=${all.size} " +
                        "states=${all.groupingBy { it.cacheState }.eachCount()} " +
                        "localPaths=${all.count { !it.localPath.isNullOrBlank() }} " +
                        "platforms=${all.map { it.platform }.distinct()}",
                )
            }
            // 先提默认源：用户指定过默认音源的歌曲，优先从它开始（命中锁定直链则秒起播）
            val defKey = music.defaultSourceId
            val links1 = if (defKey != null) {
                val idx = links0.indexOfFirst { "${it.platform}:${it.remoteTrackId}" == defKey }
                if (idx > 0) listOf(links0[idx]) + links0.filterIndexed { i, _ -> i != idx } else links0
            } else {
                links0
            }
            // 基准必须被链接池佐证（2026-12-05 三 AVD 实锤）：实体聚合/官方查找表可能
            // 被同名翻唱/剪辑版污染成 87s，而池内 52 条正常链接都是 236~241s——
            // 直接按 87s 做 ±5s 窗口会把整池判成"时长不符"，候选 0 → B 站兜底。
            // 只纠正"基准明显短于池主导"的方向，反向（池全是剪辑版）仍保留基准。
            val liveBaselineAtPrep = StandardDurationResolver.instantBaseline(
                music.songName, music.artistName, music.durationMs,
            )
            val prepBaselineRaw = pickCheckBaseline(baselineDuration, liveBaselineAtPrep)
            if (liveBaselineAtPrep != null && liveBaselineAtPrep != baselineDuration) {
                android.util.Log.i(
                    "YY-END",
                    "候选基准更新（校准晚到生效）：${baselineDuration?.div(1000) ?: "-"}s → " +
                        "${liveBaselineAtPrep / 1000}s（候选准备重读会话表）「${music.songName}」",
                )
            }
            val prepDurations = links1.mapNotNull { it.durationMs }
            val effectiveBaseline = corroboratedBaseline(prepBaselineRaw, prepDurations)
            if (effectiveBaseline == prepBaselineRaw && prepBaselineRaw != null && prepDurations.size >= 5) {
                val mode = poolClusterDurationMs(prepDurations)
                if (mode != null && mode - prepBaselineRaw > BASELINE_CORROBORATE_MIN_GAP_MS) {
                    android.util.Log.i(
                        "YY-END",
                        "候选基准未纠正：baseline=${prepBaselineRaw / 1000}s poolMode=${mode / 1000}s " +
                            "gap=${(mode - prepBaselineRaw) / 1000}s modeSupport=" +
                            "${prepDurations.count { kotlin.math.abs(it - mode) <= BASELINE_CLUSTER_TOLERANCE_MS }} " +
                            "baseSupport=${prepDurations.count { kotlin.math.abs(it - prepBaselineRaw) <= BASELINE_SUPPORT_TOLERANCE_MS }} " +
                            "pool=${prepDurations.size}「${music.songName}」",
                    )
                }
            }
            if (effectiveBaseline != prepBaselineRaw) {
                android.util.Log.i(
                    "YY-END",
                    "候选基准被链接池纠正：${prepBaselineRaw?.div(1000) ?: "-"}s → " +
                        "${effectiveBaseline?.div(1000) ?: "-"}s（池 ${links1.size} 条，有耗时 ${prepDurations.size} 条，基准支持 ${prepBaselineRaw?.let { b -> prepDurations.count { kotlin.math.abs(it - b) <= BASELINE_SUPPORT_TOLERANCE_MS } } ?: 0}，主导支持 ${effectiveBaseline?.let { m -> prepDurations.count { kotlin.math.abs(it - m) <= BASELINE_CLUSTER_TOLERANCE_MS } } ?: 0}）「${music.songName}」",
                )
            }
            val ordered = SourceOrdering.ordered(
                links1,
                ScriptManager.get(context).platformPriorities(),
                { localFileOf(it) != null },
                baselineDurationMs = effectiveBaseline,
            )
            // 候选归零诊断（2026-12-05 冒烟实锤，第 2 类）：链接池明明有 28~39 条 REMOTE，
            // 起播却 0 候选直接落 B 站兜底。旧代码在这条路径上一行日志都没有，无法区分是
            // 「时长窗口全剔」还是「短剪辑/版本词全剔」。这里按同一判据复算各剔除桶，
            // 只做观测，不改挑选逻辑。
            if (ordered.isEmpty() && links1.isNotEmpty()) {
                val baseline = effectiveBaseline?.takeIf { StandardDurationResolver.isPlausibleDuration(it) }
                val blacklisted = links1.count { it.blacklisted }
                val durationMismatch = if (baseline != null) {
                    links1.count { l ->
                        val d = l.durationMs
                        !l.blacklisted && d != null && d > 0 && (maxOf(d, baseline) - minOf(d, baseline)) > 5_000L
                    }
                } else {
                    0
                }
                val referenceMs = baseline ?: links1.mapNotNull { it.durationMs }.maxOrNull()
                val shortClip = links1.count {
                    !it.blacklisted && PriorityScorer.isShortOriginal(it.originTag, it.durationMs, referenceMs)
                }
                val versionWord = links1.count {
                    !it.blacklisted && com.yinyue.domain.match.ClipNoiseDetector.isClipOrEdit(SourceOrdering.displayTitle(it))
                }
                val rawDurations = links1.mapNotNull { it.durationMs }
                val poolMode = poolClusterDurationMs(rawDurations)
                val modeSupport = poolMode?.let { m -> rawDurations.count { kotlin.math.abs(it - m) <= BASELINE_CLUSTER_TOLERANCE_MS } }
                val baseSupport = baseline?.let { b -> rawDurations.count { kotlin.math.abs(it - b) <= BASELINE_SUPPORT_TOLERANCE_MS } }
                android.util.Log.w(
                    "YY-SPEED",
                    "候选归零诊断：pool=${links1.size} baseline=${baseline?.div(1000) ?: "-"}s " +
                        "blacklisted=$blacklisted durationMismatch=$durationMismatch " +
                        "shortClip=$shortClip versionWord=$versionWord " +
                        "poolMode=${poolMode?.div(1000) ?: "-"}s modeSupport=$modeSupport " +
                        "baseSupport=$baseSupport withDur=${rawDurations.size} " +
                        "durations=${rawDurations.sorted().map { it / 1000 }}「${music.songName}」",
                )
            }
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
            return PreparedCands(localLinks, validCands, rescueLinks, poolSize = links0.size)
        }

        var cands = prepareCands()
        var attemptedAny = 0
        // audio_link 空库补搜 + 有界等待（疑点1/6 根因修复，第 2 轮冒烟 item1/item10 实锤）：
        // 候选与残留链都为空（新装/清库/换机恢复）时旧版 31ms 即进 B站兜底，脚本源永无机会；
        // 第 1 轮修复只把补搜放后台、当次起播不等待 → 复核事后缓存 REMOTE 但当次不重播
        // （九张机 R1 兜底 221s，R2/R3 才恢复 kw）。修复：仍不阻塞"候选准备"（F 根因纪律，
        // 有候选的正常路径零变化），仅在**空库特例**里有界等待补搜落库（等待与 B站兜底
        // 解析 2-5s 同量级）后重取候选走正常竞速；等待时长从全局预算中豁免（兜底本就要等）。
        if (needsMetadataSearchWait(
                poolSize = cands.poolSize,
                validCount = cands.validCands.size,
                rescueCount = cands.rescueLinks.size,
                hasScript = hasScript,
            )
        ) {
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
        // 本次起播实测到的 (平台, 流时长)：用于「运行期时长共识纠正基准」（《相见恨晚》
        // wy/kw 双平台都报 254s vs 基准 232s 实锤）。按歌累积，纠正后立即生效。
        val observedStreamDurations = observedDurationsFor(musicId)
        // URLs launched by this chain: a late-ready one must not be replaced by slow rounds.
        val launchedUrls = HashSet<String>()
        // URLs explicitly rejected by duration verification (wrong version/short clip):
        // they may keep playing to avoid silence, but must not count as "settled success"
        val durationRejectedUrls = HashSet<String>()
        /**
         * 被时长校验剔除的流仍在播放器里时，不得把 `nowPlaying` 标成「已收口在线」：
         * 旧口径下 linksSummary 仍是脚本源、switching=false、isPlaying=true，
         * 用户（与真实网络冒烟 awaitStarted）都会以为这条错版本就是正常起播。
         * 统一收口为 linkState=「时长不符」并清空 linksSummary，等换源成功再覆写。
         */
        fun markDurationRejectedLive(url: String) {
            if (!PlaybackRecoveryPolicy.rejectedStreamStillAdvertised(
                    PlayerController.state.value.currentUrl,
                    url,
                    _nowPlaying.value.linksSummary,
                )
            ) {
                return
            }
            _nowPlaying.value = _nowPlaying.value.copy(
                linksSummary = "",
                switching = false,
                exhausted = false,
                linkState = "时长不符",
            )
        }
        // 在途解析收尾命中数（兜底准入审计用）
        var inflightSettledCount = 0
        // 在途收尾是否覆盖了全部候选（finished=已出结论，含失败）
        var inflightFinishedCount = 0
        var inflightTotalCount = 0

        /**
         * 晚到补校验（第 5 轮冒烟疑点3 实锤配套，2026-11-28）：起播时流时长未就绪
         * （≤1s，±5s 校验按设计跳过）的错误版本——wy 九张机长版 325s vs 查找表 244s
         * （差 81s）——在候选池仅 1 条时反复赢得竞速并多次触发 B站兜底，直到数分钟后
         * 下一次起播恰好撞上时长就绪才被剔除。本协程在流时长就绪时按同一 ±5s 判据
         * **补记剔除**（durationRejectedBySong + 平台计数，不打断本曲），后续起播按
         * 记仇口径跳过该链。有界窗口 [LATE_DURATION_VERIFY_WINDOW_MS]（30s）；
         * currentUrl 变化（换歌/换源接管）即停，防跨歌误记。
         */
        fun scheduleLateDurationVerify(
            music: MusicEntity,
            musicId: Long,
            link: AudioLink,
            resolvedUrl: String,
            baselineMs: Long,
        ) {
            scope.launch {
                var lateDur = 0L
                val t0 = System.currentTimeMillis()
                while (System.currentTimeMillis() - t0 < LATE_DURATION_VERIFY_WINDOW_MS) {
                    kotlinx.coroutines.delay(LATE_DURATION_VERIFY_STEP_MS)
                    val st = PlayerController.state.value
                    if (st.currentUrl != resolvedUrl) return@launch
                    lateDur = st.durationMs
                    if (lateDur > 1_000L) break
                }
                if (lateDur <= 1_000L) return@launch
                if (!durationOffWithin(lateDur, baselineMs)) return@launch
                // 只拒坏版本 URL（同 link 可由另一脚本返回完整版，见 MusicUrlResolver.rejectedUrls）
                MusicUrlResolver.rejectUrl(resolvedUrl)
                platformRejectsBySong.getOrPut(musicId) {
                    java.util.concurrent.ConcurrentHashMap()
                }.merge(link.platform, 1, Int::plus)
                android.util.Log.w(
                    "YY-END",
                    "时长晚到补校验：stream=${lateDur / 1000}s vs 查找表=${baselineMs / 1000}s" +
                        "「${music.songName}」@${link.platform} 记剔除（错版本流仍在播）",
                )
                // 错版本流已经播出声且晚到补校验确认不是标准时长：不能停在错误版本上装作没事，
                // 立即重走起播链换源（URL 已记拒收不会再被选中；每轮用户手势最多自动换 2 次）。
                if (!supersededByNewerRequest(lastStartEpoch) &&
                    currentMusicId == musicId &&
                    PlayerController.state.value.currentUrl == resolvedUrl &&
                    !isStalePlayRequest(requestSeq)
                ) {
                    // 确认错版本立即静音，避免拆歌词/放错版本时用户还在听旧流
                    PlayerController.pauseKeepItem()
                    markDurationRejectedLive(resolvedUrl)
                    val tries = lateDurationRecoveries.getOrDefault(musicId, 0)
                    if (tries < 2) {
                        lateDurationRecoveries[musicId] = tries + 1
                        android.util.Log.w(
                            "YY-END",
                            "错版本流确认，立即静音并重走起播链换源（第 ${tries + 1} 次）「${music.songName}」",
                        )
                        play(musicId, 0, fromUser = false, expectedUserToken = chainToken)
                    } else {
                        android.util.Log.w(
                            "YY-END",
                            "错版本流自动换源已达上限，保持静音停止反复重试「${music.songName}」",
                        )
                    }
                }
            }
        }

        /**
         * 校验流时长是否与基准在 ±5s 误差内；偏差过大则记录剔除并返回 false。
         * 正常起播与「晚到就绪」共用同一口径，防止错版本靠晚到就绪绕过校验。
         */
        suspend fun verifyStreamDuration(
            link: AudioLink,
            resolvedUrl: String,
        ): Boolean {
            var streamDur = PlayerController.state.value.durationMs
            if (durationVerifyWaitNeeded(streamDur, baselineDuration)) {
                val waited0 = System.currentTimeMillis()
                var polls = 0
                while (polls < DURATION_WAIT_POLLS && streamDur <= 1_000L) {
                    kotlinx.coroutines.delay(DURATION_WAIT_STEP_MS)
                    streamDur = PlayerController.state.value.durationMs
                    polls++
                }
                if (streamDur > 1_000L) {
                    android.util.Log.i(
                        "YY-END",
                        "流时长等待就绪：${streamDur / 1000}s（等待 ${System.currentTimeMillis() - waited0}ms）「${music.songName}」",
                    )
                }
            }
            val liveBaseline = StandardDurationResolver.instantBaseline(
                music.songName, music.artistName, music.durationMs,
            )
            val checkBaselineRaw = pickCheckBaseline(baselineDuration, liveBaseline)
            val baseline = corroboratedBaseline(
                checkBaselineRaw,
                db.audioLinkDao().listValidByMusicOrdered(musicId).mapNotNull { it.durationMs },
            ) ?: 0L
            val capturedBaseline = baselineDuration
            if (liveBaseline != null && capturedBaseline != null && liveBaseline != capturedBaseline) {
                android.util.Log.i(
                    "YY-END",
                    "校验基准更新（校准晚到生效）：${capturedBaseline / 1000}s → ${liveBaseline / 1000}s「${music.songName}」",
                )
            }
            if (baseline > 30_000L && streamDur > 1_000L) {
                // 运行期时长共识（《相见恨晚》实锤）：先记录本次实测值，再看是否已有
                // 多平台互相印证的版本——共识成立就把基准纠正为新值并**放行当前流**，
                // 不再 pause/重播（旧口径会剔除两条真实流、放行 229s 错版本）。
                if (link.platform != "local") {
                    observedStreamDurations.add(link.platform to streamDur)
                }
                val consensus = DurationGuardPolicy.runtimeConsensusBaseline(
                    observedStreamDurations.toList(),
                    baseline,
                )
                if (consensus != null) {
                    val adopted = runCatching {
                        StandardDurationResolver.adoptRuntimeConsensus(
                            context, music.songName, music.artistName, consensus,
                        )
                    }.getOrNull()
                    android.util.Log.w(
                        "YY-END",
                        "运行期时长共识纠正基准：${baseline / 1000}s → ${consensus / 1000}s" +
                            "（实测 ${observedStreamDurations.joinToString { "${it.first}=${it.second / 1000}s" }}）" +
                            "「${music.songName}」→ 当前流放行",
                    )
                    if (adopted != null) {
                        baselineDuration = adopted
                    }
                    return true
                }
                if (durationOffWithin(streamDur, baseline)) {
                    // 基准校准晚到重判（2026-12-21 真机日志《九张机》实锤）：wy 244s 原唱流
                    // 在官网校准落库前 117ms 被判超差于旧基准 220s → 误剔并污染 wy 平台计数/
                    // URL 拒收表 → 同一首歌后续又白烧 3 条 kw 坏流。剔除前若有在途官方校准，
                    // 有界等它落地并重算基准；新基准下合格即放行（不记拒收/不清锁）。
                    val lateBaseline = StandardDurationResolver.awaitCalibrationIfInFlight(
                        music.songName, music.artistName, CALIBRATION_WAIT_BEFORE_REJECT_MS,
                    )
                    val lateLive = StandardDurationResolver.instantBaseline(
                        music.songName, music.artistName, music.durationMs,
                    )
                    val freshBaseline = corroboratedBaseline(
                        pickCheckBaseline(baselineDuration, lateLive),
                        db.audioLinkDao().listValidByMusicOrdered(musicId).mapNotNull { it.durationMs },
                    )
                    if (DurationGuardPolicy.lateBaselineRescuesStream(streamDur, baseline, freshBaseline)) {
                        android.util.Log.w(
                            "YY-END",
                            "校准晚到重判：stream=${streamDur / 1000}s 对旧基准=${baseline / 1000}s 超差，" +
                                "新基准=${freshBaseline!! / 1000}s 合格 → 放行「${music.songName}」@${link.platform}" +
                                "（不再误剔，lateBaseline=${lateBaseline?.div(1000) ?: "-"}s）",
                        )
                        baselineDuration = freshBaseline
                        return true
                    }
                    val dev = if (streamDur > baseline) streamDur - baseline else baseline - streamDur
                    android.util.Log.w(
                        "YY-END",
                        "时长偏差 stream=${streamDur / 1000}s vs 查找表=${baseline / 1000}s" +
                        "（差 ${dev / 1000}s）「${music.songName}」@${link.platform} 剔除候选重试",
                    )
                    // 三条记账缺一不可（2026-12-20 真机日志实锤，v0.14.19 回归）：
                    //  ① URL 级拒收（TTL 30min）——否则 comboCache/锁里的坏链下一轮又被复用
                    //     （《起风了》23:39:26 与 23:40:21 两轮踢掉的是同一批 312s/325s/65s/12s）；
                    //  ② 平台计数——否则「已剔平台={}」恒空，同平台坏池永远不降级
                    //     （《山水之间》kw 连踢 213s/229s 后仍排第一）；
                    //  ③ hadDurationReject——否则连切模式「有剔除就保留慢轮」的判断恒 false。
                    MusicUrlResolver.rejectUrl(resolvedUrl)
                    platformRejectsBySong.getOrPut(musicId) {
                        java.util.concurrent.ConcurrentHashMap()
                    }.merge(link.platform, 1, Int::plus)
                    hadDurationReject = true
                    durationRejectedUrls.add(resolvedUrl)
                    SourceHealth.clearLock(context, link.id)
                    if (!supersededByNewerRequest(lastStartEpoch) &&
                        PlayerController.state.value.currentUrl == resolvedUrl
                    ) {
                        val liveNow = PlayerController.state.value
                        if (liveNow.isPlaying || liveNow.buffering || liveNow.playbackState == androidx.media3.common.Player.STATE_READY) {
                            android.util.Log.w(
                                "YY-END",
                                "剔除错版本流：立即暂停静音并继续换源，防歌词与声音不符「${music.songName}」",
                            )
                            PlayerController.pauseKeepItem()
                            markDurationRejectedLive(resolvedUrl)
                        }
                    }
                    return false
                }
            } else if (baseline > 30_000L && streamDur <= 1_000L) {
                android.util.Log.i(
                    "YY-END",
                    "时长校验跳过：流时长未就绪（${streamDur}ms ≤1s），基准=${baseline / 1000}s「${music.songName}」@${link.platform}（已安排晚到补校验）",
                )
                scheduleLateDurationVerify(music, musicId, link, resolvedUrl, baseline)
            } else if (baseline <= 30_000L) {
                android.util.Log.i(
                    "YY-END",
                    "时长校验跳过：无可信基准（baseline=${baseline}ms，会话表未校准且实体时长缺失/不合理）「${music.songName}」@${link.platform}",
                )
            }
            return true
        }

        suspend fun playResolved(
            link: AudioLink,
            resolved: MusicUrlResolver.Resolved,
            startPos: Long,
            deadlineAt: Long,
        ): Boolean {
            if (isStalePlayRequest(requestSeq) || isChainSuperseded(lastStartEpoch, chainSeekSeq)) {
                clearSwitchingIfSeekTookOver(musicId, requestSeq, chainSeekSeq)
                android.util.Log.i(
                    "YY-SPEED",
                    "本链已被新请求取代，放弃接播（${link.platform}，防覆盖用户 seek）",
                )
                return false
            }
            attemptedAny = 1
            MusicCache.registerKey(musicId, resolved.url)
            val epoch = PlayerController.playUrl(resolved.url, music.songName, music.artistName, music.durationMs, music.coverUrl)
            launchedUrls.add(resolved.url)
            if (startPos > 0) PlayerController.seekToInternal(startPos)
            lastStartEpoch = epoch
            playingLinkPlatform = link.platform
            playingLinkPlatformEpoch = epoch
            val startWindowMs = budgetWithin(deadlineAt, AWAIT_START_TIMEOUT_MS, MIN_BOOT_AWAIT_MS)
            if (!awaitStartWithin(epoch, deadlineAt, AWAIT_START_TIMEOUT_MS, MIN_BOOT_AWAIT_MS)) {
                val late = PlayerController.state.value
                if (!isStalePlayRequest(requestSeq) &&
                    launchedStreamSettled(setOf(resolved.url), late) &&
                    late.currentUrl == resolved.url
                ) {
                    if (!verifyStreamDuration(link, resolved.url)) return false
                    return settleAudioStreamSuccess(
                        music = music,
                        musicId = musicId,
                        link = link,
                        resolved = resolved,
                        epoch = epoch,
                        bootT0 = bootT0,
                        requestSeq = requestSeq,
                        logMessage = "起播晚到就绪：epoch=$epoch 已 READY/出声（dur=${late.durationMs}ms），按成功处理，不再覆盖",
                    )
                }
                if (startFailureCountsTowardPlatformReject(startWindowMs, supersededByNewerRequest(lastStartEpoch))) {
                    platformRejectsBySong.getOrPut(musicId) { java.util.concurrent.ConcurrentHashMap() }
                        .merge(link.platform, 1, Int::plus)
                }
                return false
            }
            if (isStalePlayRequest(requestSeq)) return false
            // 起播身份校验：空占位项/旧流可能短暂报 isPlaying=true，必须确认媒体项
            // 真的换成了本次解析的直链，否则会把 10ms 静音占位误判成起播成功。
            val identityDeadline = System.currentTimeMillis() + 500L
            while (PlayerController.state.value.currentUrl != resolved.url &&
                System.currentTimeMillis() < identityDeadline &&
                !isStalePlayRequest(requestSeq)
            ) {
                kotlinx.coroutines.delay(30)
            }
            val startedUrl = PlayerController.state.value.currentUrl
            if (startedUrl != resolved.url) {
                android.util.Log.w(
                    "YY-SPEED",
                    "起播身份不符：expected=${resolved.url.take(60)} actual=${startedUrl?.take(60) ?: "null"}（${link.platform}）",
                )
                return false
            }
            if (!verifyStreamDuration(link, resolved.url)) return false
            return settleAudioStreamSuccess(
                music = music,
                musicId = musicId,
                link = link,
                resolved = resolved,
                epoch = epoch,
                bootT0 = bootT0,
                requestSeq = requestSeq,
                logMessage = "起播 ${System.currentTimeMillis() - bootT0}ms（脚本 ${link.platform}@${resolved.quality.lxName}）" +
                    " music=${music.songName} url=${resolved.url.take(120)}",
            )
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
            lastStartEpoch = adoptOwnStartEpoch(lastStartEpoch)
            if (startPosition > 0) PlayerController.seekToInternal(startPosition)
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
        val rapidT0 = System.currentTimeMillis()
        val rapid = rapidSwitching(rapidT0, prevSwitchAtMs)
        // 疑点2 处置（2026-11-28 第1轮冒烟）：1.2s 间隔按压未出现连切、0.5s 出现，验证员据此
        // 推断"连切触发窗<1.2s"——与实现不符（rapidSwitching 纯函数窗=3000ms，有单测钉住）。
        // 唯一自洽解释是冒烟按压的有效间隔被拉大（按压间等待起播/采集 >3s）。此处把
        // 锚点间隔实值写进每次起播的日志（以前只在触发时打一行），下一轮冒烟直接对账
        // gap 实值，触发与否不再靠推断。
        android.util.Log.i("YY-SPEED", rapidDecisionLog(rapidT0, prevSwitchAtMs))
        if (rapid) android.util.Log.i("YY-SPEED", "连切模式：竞速预算减半，跳过慢轮/宽限/抖动重试")
        val raceIdeal = if (rapid) FAST_RACE_BUDGET_MS / 2 else FAST_RACE_BUDGET_MS
        // 竞速占用 min(剩余预算, 2s)：给慢轮与起播留足余量，冷启动首播也不越过全局预算
        val raceBudget = budgetWithin(deadlineAt, raceIdeal, 400L)
        // 慢轮提前预热（2026-12-20 实锤：5s 静音里慢轮 2.4s 是纯串行白等）。竞速**开始时**
        // 就把剩余候选丢进后台解析（resolver 在途去重保证每链只发一次请求）；正常命中
        // 正确流时取消，只有竞速链路被时长校验剔除时才 join 已有结果。
        val slowWarmActive = raceBudget != null && raceLinks.isNotEmpty()
        if (slowWarmActive) {
            SourceResolution.prewarmSlowRound(context, musicId, raceLinks, music)
        }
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
            val first = ranked.first()
            val rejectCount = platformRejectsFor(musicId)[first.link.platform] ?: 0
            // 两种降级原因分开记：①平台毒池（被剔 ≥2）②原唱优先（冠军换成原唱链接）。
            // 旧文案一律写「毒池冠军降级（剔次=null）」——2026-12-21 真机日志里出现过
            // 「跳过已剔平台 tx（剔次=null）→ tx」的自相矛盾行（同平台、剔次为空）。
            if (rejectCount >= 2) {
                android.util.Log.w(
                    "YY-SPEED",
                    "毒池冠军降级：跳过已剔平台 ${first.link.platform}（剔次=$rejectCount）→ ${winner.link.platform}",
                )
            } else {
                android.util.Log.i(
                    "YY-SPEED",
                    "原唱优先换冠军：${first.link.platform}(origin=${first.link.originTag} " +
                        "score=${first.link.priorityScore}) → ${winner.link.platform}" +
                        "(origin=${winner.link.originTag} score=${winner.link.priorityScore})",
                )
            }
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
            if (isChainSuperseded(lastStartEpoch, chainSeekSeq)) {
                clearSwitchingIfSeekTookOver(musicId, requestSeq, chainSeekSeq)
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
                if (isChainSuperseded(lastStartEpoch, chainSeekSeq)) {
                    clearSwitchingIfSeekTookOver(musicId, requestSeq, chainSeekSeq)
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
            // 慢轮提前预热（2026-12-20）：竞速开始时已把候选丢进后台解析，这里直接
            // join 在途结果（resolver 在途去重），不再从零开始 2.4s 串行等待。
            if (remaining.isNotEmpty() && slowWarmActive) {
                android.util.Log.i(
                    "YY-SPEED",
                    "慢轮接入提前预热：剩余 ${remaining.size} 条候选解析已在途，直接复用结果",
                )
            }
            var round = 0
            // 预热模式每轮只试 1 条（试过即记入 tried），旧上限 3 轮在《起风了》现场是临界
            // （先剔 kw 311s + kg 65s 才拿到 257s）→ 预热模式放宽到 WARM_SLOW_MAX_ROUNDS。
            val slowRoundCap = CandidateBootPolicy.slowRoundLimit(slowWarmActive)
            while (remaining.isNotEmpty() && round < slowRoundCap) {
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
                // 预热命中时**每一轮**都只等首条可播（2026-12-21 真机日志实锤：只给第 1 轮
                // 用首条可播时，第 1 轮拿到 311s 错版本被剔除后，第 2 轮退回「等全部候选
                // 落定」白等 2117ms，起播仍 5361ms）。预热的意义是结果**已经在那儿**，
                // 因此每轮都流式取首条未试可播（与在途收尾 awaitFirstPlayable 同口径），
                // 试过即记入 tried，自然收敛；未预热时保持旧的全量慢轮语义。
                val firstOnly = slowWarmActive
                val race = if (firstOnly) {
                    val untried = remaining.filter { it.id !in tried }
                    // 平台剔除降级（2026-12-21 真机日志实锤：《起风了》kw 312s→325s→311s
                    // 三条坏链被连续接播，只因为慢轮首条可播不看平台剔除计数）。已剔 ≥2 的
                    // 平台整池可疑：先只在未降级平台里取首条可播，全被降级时才回退全量。
                    val rejects = platformRejectsFor(musicId)
                    val preferred = untried.filter { (rejects[it.platform] ?: 0) < 2 }
                    val pool = preferred.ifEmpty { untried }
                    // 慢轮等待期间本链已启动的流可能已经 READY（2026-12-21 设备实锤：
                    // 顺序切歌#2 冠军流首包 5.6s 才到，期间慢轮白等 2 秒 → 起播 6573ms
                    // 超 5000ms 预算）。慢轮取首条可播期间也按 200ms 轮询本链流是否
                    // 已就绪；已就绪则不再换源（直接交给上层收口），不再白等慢轮。
                    val settledNow = {
                        !isStalePlayRequest(requestSeq) &&
                            launchedStreamSettled(
                                launchedUrls, PlayerController.state.value, durationRejectedUrls,
                            )
                    }
                    // 原唱优先（2026-12-21 真机日志实锤：《相见恨晚》两次播放音源不同、
                    // 第一次不是原唱）：竞速冠军走 pickRaceChampion 原唱优先，但剔除后
                    // 转慢轮时旧口径「谁先可播谁接播」不看 originTag → 非原唱短版（229s
                    // 恰落错误基准 232s±5s）抢先接播。先只在原唱层取首条可播（有界宽限
                    // ORIGINAL_TIER_WAIT_MS），拿不到再回退全量池（不新增恢复路径）。
                    val originals = CandidateBootPolicy.originalTierPool(pool)
                    val first = if (originals.isNotEmpty() && originals.size < pool.size) {
                        val t0 = System.currentTimeMillis()
                        val orig = SourceResolution.slowRaceFirstPlayable(
                            context, originals, music,
                            budgetMs = minOf(slowBudget, CandidateBootPolicy.ORIGINAL_TIER_WAIT_MS),
                            abortIfSettled = settledNow,
                        )
                        if (orig != null) {
                            android.util.Log.i(
                                "YY-SPEED",
                                "慢轮原唱层命中：${orig.link.platform}@${orig.link.remoteTrackId}" +
                                    "（${System.currentTimeMillis() - t0}ms，原唱层 ${originals.size}/${pool.size} 条）",
                            )
                            orig
                        } else if (settledNow()) {
                            null
                        } else {
                            val left = slowBudget - (System.currentTimeMillis() - t0)
                            android.util.Log.i(
                                "YY-SPEED",
                                "慢轮原唱层无结果（${System.currentTimeMillis() - t0}ms）→ " +
                                    "回退全量池（剩 ${left.coerceAtLeast(0L)}ms 预算，${music.songName}）",
                            )
                            if (left > 0) {
                                SourceResolution.slowRaceFirstPlayable(
                                    context, pool, music, budgetMs = left, abortIfSettled = settledNow,
                                )
                            } else {
                                null
                            }
                        }
                    } else {
                        SourceResolution.slowRaceFirstPlayable(
                            context, pool, music, budgetMs = slowBudget, abortIfSettled = settledNow,
                        )
                    }
                    SourceResolution.SlowOutcome(
                        playable = listOfNotNull(first),
                        finished = emptySet(),
                    )
                } else {
                    SourceResolution.slowRace(context, remaining, music, budgetMs = slowBudget)
                }
                android.util.Log.i(
                    "YY-SPEED",
                    "慢轮#$round 检测 ${System.currentTimeMillis() - raceT1}ms → ${race.playable.size} 条可播" +
                        "（${remaining.size} 条候选${if (firstOnly) "，预热命中·首条可播即接播" else ""}）",
                )
                // 预热模式：这一轮没有未试可播链 → 预热池已耗尽，直接收敛，不再空转轮次
                if (firstOnly && race.playable.isEmpty()) {
                    // 若空是因为「本链流已就绪」提前收手，直接收口返回（不再白走兜底门禁）。
                    if (!isStalePlayRequest(requestSeq) &&
                        launchedStreamSettled(
                            launchedUrls, PlayerController.state.value, durationRejectedUrls,
                        )
                    ) {
                        android.util.Log.i(
                            "YY-SPEED",
                            "慢轮期间本链流已就绪，提前收口（${music.songName}）",
                        )
                        _nowPlaying.value = _nowPlaying.value.copy(switching = false, exhausted = false)
                        autoSkipFailCount = 0
                        jitterRetryUsed = false
                        cancelFallbackProbe()
                        return
                    }
                    break
                }
                // 疑点3（第 3 轮冒烟 07:14:35-40 起风了 tx,tx,tx 三连）：慢轮串行起播此前
                // 按就绪原序，同平台坏池在"探测可播但起播 0 字节"形态下连踢（起播失败
                // 现已计入平台计数，见 playResolved）。复用 pickNextRunnerUp（纯函数，已
                // 钉死）：被剔 ≥2 的平台降级到队尾，宁试可疑不判死。
                var slowPending = race.playable
                while (slowPending.isNotEmpty()) {
                    // A previously tried stream may have come ready during this round (the
                    // champion often does within ~1s of the await timeout). Continuing would
                    // replace a playing stream and lose the user tail seek.
                    if (!isStalePlayRequest(requestSeq) && launchedStreamSettled(launchedUrls, PlayerController.state.value, durationRejectedUrls)) {
                        android.util.Log.i("YY-SPEED", "慢轮已试流后来就绪，停止继续接播（" + music.songName + "）")
                        _nowPlaying.value = _nowPlaying.value.copy(switching = false, exhausted = false)
                        autoSkipFailCount = 0
                        jitterRetryUsed = false
                        cancelFallbackProbe()
                        return
                    }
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
                    if (isChainSuperseded(lastStartEpoch, chainSeekSeq)) {
                        clearSwitchingIfSeekTookOver(musicId, requestSeq, chainSeekSeq)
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
            // 在途解析收尾（2026-12-05 三 AVD 实锤，第 2 类"大部分触发 B 站兜底"）：
            // 1010 手机版脚本单次解析实测 4.3–4.6s，而快速竞速 1.6s / 慢轮 2.7s 窗口
            // 都短于它——旧编排在窗口到期就判"无可播"进兜底，日志固定是每轮 winners=0
            // + 满屏 StandaloneCoroutine cancelled。解析工作现在跑在 resolver 的独立
            // scope 里（竞速取消只停止等待），这里再给一次有界收尾窗 join 在途结果。
            // 预算独立于 4.5s 起播预算：宁可多花 3s 听到脚本源，也不要落到 B 站兜底。
            run {
                // 在途收尾循环（2026-12-21 真机日志《九张机》实锤）：
                // 旧实现只取 first 一条可播，被时长校验剔除后就放弃整个收尾窗 →
                // 慢轮仅 1 轮被兜底门禁拦 → 2s 抖动重试（而 tx/wy 1~2s 后已经解析完）→
                // 首播 7.5s。现在只要还有在途解析或未被拒收的缓存结果就继续取
                // 下一条可播，仍限制在同一有界收尾窗 INFLIGHT_SETTLE_MS 内。
                val settleDeadline = System.currentTimeMillis() + INFLIGHT_SETTLE_MS
                val settleT0 = System.currentTimeMillis()
                var inflightTriedRounds = 0
                while (System.currentTimeMillis() < settleDeadline) {
                    if (isStalePlayRequest(requestSeq)) break
                    if (launchedStreamSettled(launchedUrls, PlayerController.state.value, durationRejectedUrls)) {
                        // 晚到就绪守卫（2026-12-05 严格冒烟 5556 实锤，第 3/4 类）：
                        // 收尾窗可能比冠军起播判定更晚结束。只要本链启动的流已经真正就绪，
                        // 就按成功收口，绝不再替换。
                        android.util.Log.i(
                            "YY-SPEED",
                            "在途收尾前本链流已就绪，停止接播并收口（${music.songName}）",
                        )
                        autoSkipFailCount = 0
                        jitterRetryUsed = false
                        cancelFallbackProbe()
                        _nowPlaying.value = _nowPlaying.value.copy(switching = false, exhausted = false)
                        return
                    }
                    // 只等未试且仍在途/有可用缓存的候选：失败落定的链不得每轮重发；
                    // 已被拒收的 combo/锁 URL 不再算可用（否则 resolveOnce 会重新起解析）。
                    val pending = remoteCands.filter { c ->
                        c.id !in tried && CandidateBootPolicy.inflightCandidatePending(
                            inFlight = SourceResolution.hasInFlightResolves(context, listOf(c)),
                            cachedUrl = MusicUrlResolver.cachedCombo(c.id)?.url
                                ?: c.resolvedUrl?.takeIf { MusicUrlResolver.hasFreshLock(c) },
                            rejected = { MusicUrlResolver.isUrlRejected(it) },
                        )
                    }
                    if (pending.isEmpty()) break
                    val left = settleDeadline - System.currentTimeMillis()
                    if (left <= 0L) break
                    if (inflightTriedRounds == 0) {
                        android.util.Log.i(
                            "YY-SPEED",
                            "在途解析收尾：等待 ${pending.size} 条候选出结论（≤${INFLIGHT_SETTLE_MS}ms）",
                        )
                    }
                    val next = SourceResolution.awaitFirstPlayable(
                        context, pending, music, budgetMs = left,
                    )
                    android.util.Log.i(
                        "YY-SPEED",
                        "在途解析收尾 ${System.currentTimeMillis() - settleT0}ms → " +
                            "${if (next != null) "可播@" + next.link.platform else "0 条可播"}（${pending.size} 条候选）",
                    )
                    inflightSettledCount = inflightTriedRounds + if (next != null) 1 else 0
                    inflightFinishedCount = 0
                    inflightTotalCount = pending.size
                    if (next == null) break
                    if (next.link.id in tried) break
                    inflightTriedRounds++
                    tried.add(next.link.id)
                    _nowPlaying.value = _nowPlaying.value.copy(switching = true)
                    if (playResolved(next.link, next.resolved, startPosition, slowAttemptDeadlineAt(System.currentTimeMillis()))) {
                        android.util.Log.i("YY-SPEED", "在途解析接播成功，总耗时 ${System.currentTimeMillis() - bootT0}ms")
                        return
                    }
                    if (isChainSuperseded(lastStartEpoch, chainSeekSeq)) {
                        clearSwitchingIfSeekTookOver(musicId, requestSeq, chainSeekSeq)
                        android.util.Log.i("YY-SPEED", "本链已被新请求取代，退出（在途收尾分支）")
                        return
                    }
                    val remainMs = (settleDeadline - System.currentTimeMillis()).coerceAtLeast(0L)
                    android.util.Log.i(
                        "YY-SPEED",
                        "在途收尾尝试 ${next.link.platform} 未成，继续等待下一条可播" +
                            "（已试 ${tried.size}/${remoteCands.size}，剩 ${remainMs}ms，${music.songName}）",
                    )
                    SourceHealth.clearLock(context, next.link.id)
                }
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
        if (isChainSuperseded(lastStartEpoch, chainSeekSeq)) {
            clearSwitchingIfSeekTookOver(musicId, requestSeq, chainSeekSeq)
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
                if (isChainSuperseded(lastStartEpoch, chainSeekSeq)) {
                    clearSwitchingIfSeekTookOver(musicId, requestSeq, chainSeekSeq)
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
        // 疑点2/检查8（2026-11-28 第 2 轮冒烟实锤）：旧口径把 tried.isEmpty()（零尝试）
        // 当"候选耗尽"传给门禁——唯一候选试败后 tried={X} 非空、慢轮没有未试候选可跑
        // （slowRoundsRun 恒 0<2）→ 门禁死锁 → 『全部候选失败』→ autoSkip（九张机 5/5
        // 被跳过、RC3 回归形态 ×10『仅跑0轮慢轮』）。改用 noRetryableCandidates：
        // 零尝试（旧口径保留）或全部候选已真实尝试 → 放行兜底。
        // 在途收尾完全失败后已无「未试且仍可重试」的候选（无在途解析、无可用缓存/锁）：
        // 2026-12-20 真机日志《落日微醺》实锤，慢轮仅 1 轮（第 2 轮预算饥饿跳过）+ 在途收尾
        // 等满 15.5s 全部脚本 20s 超时 → 旧门禁仍按 slowRoundsRun<2 拦掉 B站兜底 → 全部候选失败
        // → 2s 抖动重试死循环。此时等价于候选耗尽，必须放行兜底门禁。
        val retryableLeft = CandidateBootPolicy.retryableCandidatesLeft(remoteCands, tried) { c ->
            CandidateBootPolicy.inflightCandidatePending(
                inFlight = SourceResolution.hasInFlightResolves(context, listOf(c)),
                cachedUrl = MusicUrlResolver.cachedCombo(c.id)?.url
                    ?: c.resolvedUrl?.takeIf { MusicUrlResolver.hasFreshLock(c) },
                rejected = { MusicUrlResolver.isUrlRejected(it) },
            )
        }
        val noRetryable = noRetryableCandidates(remoteCands, tried) || !retryableLeft
        if (!retryableLeft && tried.isNotEmpty() && remoteCands.isNotEmpty() && slowRoundsRun < MIN_FALLBACK_ROUNDS) {
            android.util.Log.i(
                "YY-SPEED",
                "在途收尾后已无可重试候选（已试 ${tried.size}/${remoteCands.size}，慢轮轮次=$slowRoundsRun）" +
                    " → 视同候选耗尽，放行兜底门禁",
            )
        }
        val canFallback = fallbackGateDecision(
            autoSwitch, hasScript, noRetryable, slowRoundsRun,
            starvedButAttempted = starvationRoundRan && tried.isNotEmpty(),
        )
        if (canFallback && noRetryable && tried.isNotEmpty() && remoteCands.isNotEmpty() &&
            slowRoundsRun < MIN_FALLBACK_ROUNDS && !starvationRoundRan
        ) {
            android.util.Log.i(
                "YY-SPEED",
                "候选已全部真实尝试（${tried.size}/${remoteCands.size}），放行兜底" +
                    "（旧口径 tried 非空即判候选未耗尽，唯一候选试败后死锁跳歌）",
            )
        }
        if (canFallback) {
            // 兜底准入审计（供冒烟/真机核对"是否误触发"）：tried=0 说明脚本一次都没真试过，
            // 那就是编排缺陷而非真实无源。
            lastFallbackAudit = "tried=${tried.size}/${remoteCands.size} slow=$slowRoundsRun " +
                "starved=$starvationRoundRan settle=$inflightSettledCount " +
                "finished=$inflightFinishedCount/$inflightTotalCount"
            android.util.Log.i("YY-SPEED", "兜底准入审计：$lastFallbackAudit")
            // 已在播就不要兜底（2026-12-05 三 AVD 实锤，第 3/4 类）：
            // 5554 实测脚本冠军判超时后 0.5s 就 READY 并正常出声，链路仍继续走兜底，
            // 兜底的 playUrl 把这条正常流**替换掉**，用户看到"播一半停止/尾部不续播"。
            // 只要当前还在播同一首、且不是兜底自身，兜底必须让路。
            val liveNow = PlayerController.state.value
            val playingSameSong = liveNow.isPlaying && currentMusicId == musicId &&
                liveNow.currentUrl?.startsWith("file://") != true &&
                (liveNow.currentUrl == null || liveNow.currentUrl !in durationRejectedUrls)
            if (playingSameSong && _nowPlaying.value.linksSummary?.contains("B站") != true) {
                android.util.Log.i(
                    "YY-SPEED",
                    "跳过B站兜底：当前脚本源已在播（dur=${liveNow.durationMs}ms），不覆盖",
                )
                autoSkipFailCount = 0
                _nowPlaying.value = _nowPlaying.value.copy(switching = false, exhausted = false)
                return
            }
            // 用户 seek 后的缓冲窗口（第 3/4 类，2026-12-05 三 AVD 实锤）：
            // 拖动进度会让播放器短暂 BUFFERING、isPlaying=false，但**本链启动的流仍是
            // 当前流**（currentUrl ∈ launchedUrls、同曲、非 B 站）。此时兜底的 playUrl
            // 会把它替换成 B 站音轨，尾部 ENDED 信号随之丢失——用户看到「尾部不续播 /
            // 播一半停止」。判定不看 isPlaying，只看身份，宁可让看门狗/ENDED 接管。
            if (fallbackWouldOverwriteOwnStream(
                    currentUrl = liveNow.currentUrl,
                    launchedUrls = launchedUrls - durationRejectedUrls,
                    sameSong = currentMusicId == musicId,
                    linksSummary = _nowPlaying.value.linksSummary,
                    buffering = liveNow.buffering,
                    isPlaying = liveNow.isPlaying,
                    playbackState = liveNow.playbackState,
                    positionMs = PlayerController.position.value,
                    durationMs = liveNow.durationMs,
                    bufferedPositionMs = liveNow.bufferedPositionMs,
                )
            ) {
                android.util.Log.i(
                    "YY-SPEED",
                    "跳过B站兜底：当前是本链已启动的脚本流（buffering=${liveNow.buffering} " +
                        "pos=${PlayerController.position.value}ms），不覆盖",
                )
                autoSkipFailCount = 0
                _nowPlaying.value = _nowPlaying.value.copy(switching = false, exhausted = false)
                return
            }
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
        if (isChainSuperseded(lastStartEpoch, chainSeekSeq)) {
            clearSwitchingIfSeekTookOver(musicId, requestSeq, chainSeekSeq)
            android.util.Log.i("YY-SPEED", "本链已被更新的起播请求取代，静默退出（防连切连锁）")
            return
        }
        if (userGestureToken != chainToken || isStalePlayRequest(requestSeq)) {
            android.util.Log.i("YY-SPEED", "用户手势已接管（token=$userGestureToken），旧失败链静默退出")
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

        if (jitterRetryDecision(jitterRetryUsed, autoSwitch, hasScript, rapidSwitching(System.currentTimeMillis(), prevSwitchAtMs))) {
            if (isChainSuperseded(lastStartEpoch, chainSeekSeq)) {
                clearSwitchingIfSeekTookOver(musicId, requestSeq, chainSeekSeq)
                android.util.Log.i("YY-SPEED", "本链已被新请求取代，跳过抖动重试")
                return
            }
            jitterRetryUsed = true
            android.util.Log.i(
                "YY-SPEED",
                "全部候选失败，疑似瞬时抖动：2s 后自动重试一次「${music.songName}」",
            )
            kotlinx.coroutines.delay(2_000)
            val afterDelayState = PlayerController.state.value
            val afterDelayPos = PlayerController.position.value
            val (retryPlaying, retryPos) = jitterEffectiveProgress(
                currentUrl = afterDelayState.currentUrl,
                rejectedUrls = durationRejectedUrls,
                isPlaying = afterDelayState.isPlaying,
                positionMs = afterDelayPos,
            )
            if (jitterRetryStillNeeded(
                    sameTrack = currentMusicId == musicId,
                    superseded = isChainSuperseded(lastStartEpoch, chainSeekSeq) || userGestureToken != chainToken,
                    isPlaying = retryPlaying,
                    positionMs = retryPos,
                )
            ) {
                runCatching { play(musicId, 0, fromUser = false, expectedUserToken = chainToken) }
            } else {
                if (!isStalePlayRequest(requestSeq) && currentMusicId == musicId &&
                    (retryPlaying || retryPos > 1_000L)
                ) {
                    autoSkipFailCount = 0
                    _nowPlaying.value = _nowPlaying.value.copy(switching = false, exhausted = false)
                }
                android.util.Log.i("YY-SPEED", "抖动重试已不需要：本曲已起播/已被取代，跳过重播（" + music.songName + "）")
            }
            return
        }
        run {
            val live = PlayerController.state.value
            val liveUrl = live.currentUrl
            val ownPlaying = liveUrl != null && liveUrl in launchedUrls &&
                liveUrl !in durationRejectedUrls &&
                currentMusicId == musicId &&
                !liveUrl.contains("bilibili", ignoreCase = true) &&
                !liveUrl.contains("bilivideo", ignoreCase = true) &&
                _nowPlaying.value.linksSummary?.contains("B站") != true &&
                ownStreamHasProgress(live.isPlaying, PlayerController.position.value)
            if (ownPlaying) {
                android.util.Log.i(
                    "YY-SPEED",
                    "终态守卫：本链流仍在播（pos=${PlayerController.position.value}ms），" +
                        "不暂停/不跳歌，交给 ENDED 续播「${music.songName}」",
                )
                autoSkipFailCount = 0
                _nowPlaying.value = _nowPlaying.value.copy(switching = false, exhausted = false)
                return
            }
        }
        if (userGestureToken != chainToken || isStalePlayRequest(requestSeq)) return
        if (attemptAutoSkip(music.songName, musicId, chainToken, "无可用音源")) return
        if (userGestureToken != chainToken || isStalePlayRequest(requestSeq)) return
        if (PlayerController.state.value.currentUrl in durationRejectedUrls) {
            // 绝不能让剔除的错版本流停在播放器里当“可恢复项”（点播放又放错歌）
            PlayerController.stopAndClear()
            lastStartEpoch = PlayerController.lastStartEpoch
        } else {
            PlayerController.pauseKeepItem()
        }
        autoSkipFailCount = 0
        consecutiveAutoSkips = 0
        _nowPlaying.value = _nowPlaying.value.copy(
            switching = false,
            exhausted = true,
            exhaustedReason = reason,
        )
    }
    /** MV 线：B站 DASH 双流（音轨+画面），解析成功即后台落盘缓存 */
    private suspend fun playMvInternal(
        bvid: String,
        title: String,
        author: String,
        coverUrl: String?,
        requestSeq: Int = playRequestSeq,
    ) {
        val chainToken = userGestureToken
        coroutineContext.ensureActive()
        if (isStalePlayRequest(requestSeq)) return
        val switchingFromOther = currentMusicId != 0L || (currentMv?.bvid != bvid)
        currentMusicId = 0L
        if (switchingFromOther) {
            PlayerController.stopAndClear()
            playingCacheUrl?.let { MusicCache.clearPlaying(it) }
            playingCacheUrl = null
        }
        lastStartEpoch = PlayerController.lastStartEpoch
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
            if (isStalePlayRequest(requestSeq) || userGestureToken != chainToken) return
            if (mvStartRetryDecision(midPlaybackRetryCount) == MvRecovery.RETRY) {
                midPlaybackRetryCount++
                android.util.Log.w(
                    "YY-END",
                    "MV 解析失败「$title」${e.message?.take(60)} → 重试（第 $midPlaybackRetryCount 次）",
                )
                playMv(bvid, title, author, coverUrl, fromUser = false, expectedUserToken = chainToken)
            } else {
                android.util.Log.w("YY-END", "MV 解析失败且重试耗尽「$title」→ 保留条目暂停")
                PlayerController.pauseKeepItem()
                _nowPlaying.value = _nowPlaying.value.copy(
                    switching = false,
                    exhausted = true,
                    exhaustedReason = "MV 解析失败：${e.message?.take(60)}",
                )
            }
            return
        }
        if (isStalePlayRequest(requestSeq) || userGestureToken != chainToken) return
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
            coverUrl,
        )
        lastStartEpoch = adoptOwnStartEpoch(lastStartEpoch)
        if (PlaybackStartWaiter.wait(epoch, 2_500L)) {
            if (isStalePlayRequest(requestSeq)) return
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
            if (isStalePlayRequest(requestSeq) || userGestureToken != chainToken) return
            if (mvStartRetryDecision(midPlaybackRetryCount) == MvRecovery.RETRY) {
                midPlaybackRetryCount++
                android.util.Log.w(
                    "YY-END",
                    "MV 起播失败「$title」→ 重新解析（第 $midPlaybackRetryCount 次）",
                )
                playMv(bvid, title, author, coverUrl, fromUser = false, expectedUserToken = chainToken)
            } else {
                android.util.Log.w("YY-END", "MV 起播失败且重试耗尽「$title」→ 保留条目暂停（点播放可恢复）")
                PlayerController.pauseKeepItem()
                _nowPlaying.value = _nowPlaying.value.copy(
                    switching = false,
                    exhausted = true,
                    exhaustedReason = "MV 起播失败，点播放重试",
                )
            }
        }
    }

    /** 音源列表手动切源：解析目标链接并原地续播，失败回退整曲重播 */
    private suspend fun switchToInternal(linkId: Long, requestSeq: Int = playRequestSeq) {
        val chainToken = userGestureToken
        val targetMusicId = currentMusicId
        val link = db.audioLinkDao().listValidByMusicOrdered(targetMusicId).firstOrNull { it.id == linkId } ?: return
        val music = db.musicDao().findById(targetMusicId) ?: return
        val resumeAt = PlayerController.position.value
        _nowPlaying.value = _nowPlaying.value.copy(switching = true)
        val resolved = SourceResolution.resolveOne(context, link, music)
        if (isStalePlayRequest(requestSeq) || userGestureToken != chainToken) return
        if (resolved != null) {
            val epoch = PlayerController.playUrl(resolved.url, music.songName, music.artistName, music.durationMs, music.coverUrl)
            lastStartEpoch = adoptOwnStartEpoch(lastStartEpoch)
            if (resumeAt > 0) PlayerController.seekToInternal(resumeAt)
            if (PlaybackStartWaiter.wait(epoch, 2_500L)) {
                if (isStalePlayRequest(requestSeq)) return
                _nowPlaying.value = _nowPlaying.value.copy(
                    linksSummary = "${link.platform}@${resolved.quality.lxName}",
                    switching = false,
                    playingLinkId = link.id,
                )
                return
            }
        }
        if (isStalePlayRequest(requestSeq) || userGestureToken != chainToken) return
        _nowPlaying.value = _nowPlaying.value.copy(switching = false)
        // 切源失败回退不是新的用户手势：保留本轮熔断状态
        play(targetMusicId, 0, fromUser = false, expectedUserToken = chainToken)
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
    private suspend fun toggleMvModeInternal(requestSeq: Int = playRequestSeq) {
        val chainToken = userGestureToken
        val musicId = currentMusicId
        if (musicId == 0L) return
        val position = PlayerController.position.value
        val music = db.musicDao().findById(musicId) ?: return
        val toMv = !_nowPlaying.value.mvMode
        _nowPlaying.value = _nowPlaying.value.copy(switching = true, mvMode = toMv)
        if (!toMv) {
            // 形态切换回退：同曲续播，不应清零熔断计数
            play(musicId, position, fromUser = false, expectedUserToken = chainToken)
            return
        }
        mvSourceStore.ensureLink(music)
        if (isStalePlayRequest(requestSeq) || userGestureToken != chainToken) return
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
            if (isStalePlayRequest(requestSeq) || userGestureToken != chainToken) return
            val localAudio = mvSourceStore.localAudio(mv)
            if (localAudio != null) {
                val localVideo = mvSourceStore.localVideo(mv)
                val epoch = if (localVideo != null) {
                    adoptOwnStartEpoch(
                        PlayerController.playMv(
                            "file://${localAudio.absolutePath}",
                            "file://${localVideo.absolutePath}",
                            music.songName,
                            music.artistName,
                            position,
                            music.durationMs,
                            music.coverUrl,
                        ),
                    )
                } else {
                    adoptOwnStartEpoch(
                        PlayerController.playUrl(
                            "file://${localAudio.absolutePath}",
                            music.songName,
                            music.artistName,
                            music.durationMs,
                            music.coverUrl,
                        ),
                    ).also { if (position > 0) PlayerController.seekToInternal(position) }
                }
                lastStartEpoch = adoptOwnStartEpoch(lastStartEpoch)
                if (PlaybackStartWaiter.wait(epoch, 2_500L)) {
                    if (isStalePlayRequest(requestSeq)) return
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
            if (isStalePlayRequest(requestSeq) || userGestureToken != chainToken) return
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
                mv.coverUrl ?: music.coverUrl,
            )
            lastStartEpoch = adoptOwnStartEpoch(lastStartEpoch)
            if (PlaybackStartWaiter.wait(epoch, 2_500L)) {
                if (isStalePlayRequest(requestSeq)) return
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
        if (isStalePlayRequest(requestSeq) || userGestureToken != chainToken) return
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
            lastStartEpoch = adoptOwnStartEpoch(lastStartEpoch)
            if (startPosition > 0) PlayerController.seekToInternal(startPosition)
            if (awaitFallbackStart(epoch)) {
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
        // 按查找表裁剪会把 MV 尾奏截断/冤枉兜底失败，违背兜底"有得听就行"的定位。
        // 时长元数据口径（第 7 轮冒烟疑点4 修复，2026-11-28）：传 B站 API 自带的 MV 时长
        // （fallbackItemDurationMs）——item 元数据时长从第一帧就可用，UI/seek 基准立即
        // 正确；旧版传 null → 流自身时长晚到前 UI 回退声明时长（256s），拖尾 95% 按声明
        // 换算实际落点 83%（243137ms vs 实际流 292778ms）。DASH 流自身时长就绪后照常接管。
        val epoch = PlayerController.playUrl(
            info.audioUrl,
            music.songName,
            music.artistName,
            fallbackItemDurationMs(info.durationMs),
            music.coverUrl,
        )
        lastStartEpoch = adoptOwnStartEpoch(lastStartEpoch)
        if (startPosition > 0) PlayerController.seekToInternal(startPosition)
        if (!awaitFallbackStart(epoch)) return false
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
        const val AWAIT_START_TIMEOUT_MS = CandidateBootPolicy.AWAIT_START_TIMEOUT_MS
        const val FALLBACK_START_TIMEOUT_MS = CandidateBootPolicy.FALLBACK_START_TIMEOUT_MS
        const val FALLBACK_START_GRACE_MS = CandidateBootPolicy.FALLBACK_START_GRACE_MS

        internal typealias MvRecovery = PlaybackRecoveryPolicy.MvRecovery

        internal fun mvStartRetryDecision(retryCount: Int): MvRecovery =
            PlaybackRecoveryPolicy.mvStartRetryDecision(retryCount)

        internal fun mvErrorRetryDecision(retryCount: Int): MvRecovery =
            PlaybackRecoveryPolicy.mvErrorRetryDecision(retryCount)

        internal const val BASELINE_CORROBORATE_MIN_SAMPLES = DurationGuardPolicy.BASELINE_CORROBORATE_MIN_SAMPLES
        internal const val BASELINE_CLUSTER_TOLERANCE_MS = DurationGuardPolicy.BASELINE_CLUSTER_TOLERANCE_MS
        internal const val BASELINE_CORROBORATE_MAX_RATIO = DurationGuardPolicy.BASELINE_CORROBORATE_MAX_RATIO
        internal const val BASELINE_CORROBORATE_MIN_GAP_MS = DurationGuardPolicy.BASELINE_CORROBORATE_MIN_GAP_MS
        internal const val BASELINE_SUPPORT_TOLERANCE_MS = DurationGuardPolicy.BASELINE_SUPPORT_TOLERANCE_MS
        internal const val BASELINE_MINORITY_PERCENT = DurationGuardPolicy.BASELINE_MINORITY_PERCENT

        internal fun pickCheckBaseline(captured: Long?, live: Long?): Long? =
            DurationGuardPolicy.pickCheckBaseline(captured, live)

        internal fun corroboratedBaseline(baselineMs: Long?, poolDurationsMs: List<Long>): Long? =
            DurationGuardPolicy.corroboratedBaseline(baselineMs, poolDurationsMs)

        internal fun poolClusterDurationMs(durationsMs: List<Long>): Long? =
            DurationGuardPolicy.poolClusterDurationMs(durationsMs)

        internal fun fallbackItemDurationMs(apiDurationMs: Long?): Long? =
            DurationGuardPolicy.fallbackItemDurationMs(apiDurationMs)

        internal fun durationOffWithin(streamDurMs: Long, baselineMs: Long): Boolean =
            DurationGuardPolicy.durationOffWithin(streamDurMs, baselineMs)

        internal fun slowAttemptDeadlineAt(nowMs: Long): Long =
            CandidateBootPolicy.slowAttemptDeadlineAt(nowMs)

        internal fun winnerStartDeadline(globalDeadlineAt: Long, nowMs: Long): Long =
            CandidateBootPolicy.winnerStartDeadline(globalDeadlineAt, nowMs)

        internal fun starvationSlowRoundAllowed(round: Int, attemptedAnyScript: Boolean): Boolean =
            CandidateBootPolicy.starvationSlowRoundAllowed(round, attemptedAnyScript)

        const val STARVATION_SLOW_BUDGET_MS = CandidateBootPolicy.STARVATION_SLOW_BUDGET_MS
        const val INFLIGHT_SETTLE_MS = CandidateBootPolicy.INFLIGHT_SETTLE_MS

        internal fun <T> pruneDurationRejected(cands: List<T>, rejectedIds: Set<Long>, idOf: (T) -> Long): List<T> =
            DurationGuardPolicy.pruneDurationRejected(cands, rejectedIds, idOf)

        internal fun runnerUpAttempts(ranked: List<SourceResolution.Attempt>, tried: Set<Long>): List<SourceResolution.Attempt> =
            CandidateBootPolicy.runnerUpAttempts(ranked, tried)

        internal fun pickNextRunnerUp(
            ranked: List<SourceResolution.Attempt>,
            tried: Set<Long>,
            platformRejects: Map<String, Int>,
        ): SourceResolution.Attempt? =
            CandidateBootPolicy.pickNextRunnerUp(ranked, tried, platformRejects)

        internal fun pickRaceChampion(
            ranked: List<SourceResolution.Attempt>,
            platformRejects: Map<String, Int>,
        ): SourceResolution.Attempt? =
            CandidateBootPolicy.pickRaceChampion(ranked, platformRejects)

        internal fun parseErrorCountsTowardPlatformReject(errorCode: Int): Boolean =
            PlaybackRecoveryPolicy.parseErrorCountsTowardPlatformReject(errorCode)

        internal fun shouldSeekWithinCurrentItem(
            mvMode: Boolean,
            currentMusicId: Long,
            currentMvBvid: String?,
            currentIndex: Int,
            targetIndex: Int,
            targetMusicId: Long?,
            targetMvBvid: String?,
        ): Boolean = PlaybackRecoveryPolicy.shouldSeekWithinCurrentItem(
            mvMode, currentMusicId, currentMvBvid, currentIndex, targetIndex, targetMusicId, targetMvBvid,
        )

        internal fun skipSlowRoundForRapid(rapid: Boolean, hadDurationReject: Boolean): Boolean =
            CandidateBootPolicy.skipSlowRoundForRapid(rapid, hadDurationReject)

        internal fun slowRoundLimit(warmMode: Boolean): Int =
            CandidateBootPolicy.slowRoundLimit(warmMode)

        internal fun startFailureCountsTowardPlatformReject(startWindowMs: Long?, superseded: Boolean): Boolean =
            CandidateBootPolicy.startFailureCountsTowardPlatformReject(startWindowMs, superseded)

        internal fun engineNotReadyNeedsWait(triedEmpty: Boolean, hasScript: Boolean, loaded: Int, total: Int): Boolean =
            CandidateBootPolicy.engineNotReadyNeedsWait(triedEmpty, hasScript, loaded, total)

        internal fun zeroAttemptNeedsRescue(
            triedEmpty: Boolean,
            hasScript: Boolean,
            loaded: Int,
            total: Int,
            remainingMs: Long,
        ): Boolean = CandidateBootPolicy.zeroAttemptNeedsRescue(triedEmpty, hasScript, loaded, total, remainingMs)

        const val EXPIRED_RESCUE_MAX = CandidateBootPolicy.EXPIRED_RESCUE_MAX

        internal fun expiredRescueCandidates(
            validCount: Int,
            expiredNoLocal: List<AudioLink>,
            max: Int = EXPIRED_RESCUE_MAX,
        ): List<AudioLink> = CandidateBootPolicy.expiredRescueCandidates(validCount, expiredNoLocal, max)

        internal fun needsBackgroundMetadataSearch(validCount: Int, rescueCount: Int, hasScript: Boolean): Boolean =
            CandidateBootPolicy.needsBackgroundMetadataSearch(validCount, rescueCount, hasScript)

        internal fun needsMetadataSearchWait(
            poolSize: Int,
            validCount: Int,
            rescueCount: Int,
            hasScript: Boolean,
        ): Boolean = CandidateBootPolicy.needsMetadataSearchWait(poolSize, validCount, rescueCount, hasScript)

        const val METADATA_SEARCH_WAIT_MS = CandidateBootPolicy.METADATA_SEARCH_WAIT_MS
        const val MIN_METADATA_SEARCH_WAIT_MS = CandidateBootPolicy.MIN_METADATA_SEARCH_WAIT_MS

        internal fun metadataSearchWaitMs(remainingMs: Long): Long? =
            CandidateBootPolicy.metadataSearchWaitMs(remainingMs)

        private data class PreparedCands(
            val localLinks: List<AudioLink>,
            val validCands: List<AudioLink>,
            val rescueLinks: List<AudioLink>,
            val poolSize: Int = 0,
        ) {
            val remoteCands: List<AudioLink> get() = validCands + rescueLinks
        }

        const val ENGINE_WAIT_BOUNDED_MS = CandidateBootPolicy.ENGINE_WAIT_BOUNDED_MS

        internal fun durationVerifyWaitNeeded(streamDurMs: Long, baselineMs: Long?): Boolean =
            DurationGuardPolicy.durationVerifyWaitNeeded(streamDurMs, baselineMs)

        const val DURATION_WAIT_POLLS = DurationGuardPolicy.DURATION_WAIT_POLLS
        const val DURATION_WAIT_STEP_MS = DurationGuardPolicy.DURATION_WAIT_STEP_MS
        const val CALIBRATION_WAIT_BEFORE_REJECT_MS = DurationGuardPolicy.CALIBRATION_WAIT_BEFORE_REJECT_MS
        const val AWAIT_POLL_MS = CandidateBootPolicy.AWAIT_POLL_MS
        const val FAST_RACE_BUDGET_MS = CandidateBootPolicy.FAST_RACE_BUDGET_MS
        const val SLOW_RESOLVE_BUDGET_MS = CandidateBootPolicy.SLOW_RESOLVE_BUDGET_MS
        const val SLOW_AWAIT_START_MS = CandidateBootPolicy.SLOW_AWAIT_START_MS
        const val TOTAL_BOOT_BUDGET_MS = CandidateBootPolicy.TOTAL_BOOT_BUDGET_MS
        const val FAST_RACE_MAX_MS = CandidateBootPolicy.FAST_RACE_MAX_MS
        const val MIN_BOOT_AWAIT_MS = CandidateBootPolicy.MIN_BOOT_AWAIT_MS
        const val MIN_SLOW_BUDGET_MS = CandidateBootPolicy.MIN_SLOW_BUDGET_MS
        const val MIN_FALLBACK_ROUNDS = CandidateBootPolicy.MIN_FALLBACK_ROUNDS
        const val MAX_REMOTE_ATTEMPTS = CandidateBootPolicy.MAX_REMOTE_ATTEMPTS

        @Volatile
        var lastFallbackAudit: String = ""
            private set

        const val MAX_COVER_ATTEMPTS = CandidateBootPolicy.MAX_COVER_ATTEMPTS
        const val MAX_EXPIRED_RETRY = CandidateBootPolicy.MAX_EXPIRED_RETRY

        fun remainingBootMs(deadlineAt: Long): Long = CandidateBootPolicy.remainingBootMs(deadlineAt)

        fun budgetWithin(deadlineAt: Long, idealMs: Long, minMs: Long): Long? =
            CandidateBootPolicy.budgetWithin(deadlineAt, idealMs, minMs)

        suspend fun awaitStartWithin(epoch: Int, deadlineAt: Long, idealMs: Long, minMs: Long): Boolean {
            val ms = budgetWithin(deadlineAt, idealMs, minMs) ?: return false
            if (PlaybackStartWaiter.wait(epoch, ms)) return true
            val st0 = PlayerController.state.value
            if (st0.epoch != epoch) {
                val grace0 = minOf(deadlineAt - System.currentTimeMillis(), 500L).coerceAtLeast(0L)
                if (grace0 > 0 && PlaybackStartWaiter.wait(epoch, grace0)) return true
            }
            val st = PlayerController.state.value
            if (grantSlowStartGrace(st, epoch)) {
                val grace = slowStartGraceMs(deadlineAt, System.currentTimeMillis())
                if (grace > 300) {
                    android.util.Log.i("YY-SPEED", "慢连接宽限 ${grace}ms（仍在 buffering，等首包）")
                    return PlaybackStartWaiter.wait(epoch, grace)
                }
            }
            return false
        }

        suspend fun awaitFallbackStart(epoch: Int): Boolean {
            if (PlaybackStartWaiter.wait(epoch, FALLBACK_START_TIMEOUT_MS)) return true
            val st = PlayerController.state.value
            if (!grantSlowStartGrace(st, epoch)) return false
            android.util.Log.i("YY-SPEED", "B站兜底慢启动宽限 ${FALLBACK_START_GRACE_MS}ms（仍在 buffering，等首包）")
            return PlaybackStartWaiter.wait(epoch, FALLBACK_START_GRACE_MS)
        }

        fun grantSlowStartGrace(state: PlayerUiState, epoch: Int): Boolean =
            CandidateBootPolicy.grantSlowStartGrace(state, epoch)

        fun fallbackGateDecision(
            autoSwitch: Boolean,
            hasScript: Boolean,
            noCandidatesLeft: Boolean,
            slowRoundsRun: Int,
            starvedButAttempted: Boolean = false,
        ): Boolean = CandidateBootPolicy.fallbackGateDecision(
            autoSwitch, hasScript, noCandidatesLeft, slowRoundsRun, starvedButAttempted,
        )

        fun autoSkipAllowed(
            autoSkipEnabled: Boolean,
            consecutiveAutoSkips: Int,
            autoSkipFailCount: Int,
            queueSize: Int,
        ): Boolean = PlaybackRecoveryPolicy.autoSkipAllowed(
            autoSkipEnabled, consecutiveAutoSkips, autoSkipFailCount, queueSize,
        )

        fun autoSkipAllowedWithLatch(
            autoSkipEnabled: Boolean,
            autoSkipTripped: Boolean,
            consecutiveAutoSkips: Int,
            autoSkipFailCount: Int,
            queueSize: Int,
        ): Boolean = PlaybackRecoveryPolicy.autoSkipAllowedWithLatch(
            autoSkipEnabled, autoSkipTripped, consecutiveAutoSkips, autoSkipFailCount, queueSize,
        )

        internal fun noRetryableCandidates(candidates: List<AudioLink>, tried: Set<Long>): Boolean =
            CandidateBootPolicy.noRetryableCandidates(candidates, tried)

        internal fun isStalePlayRequest(seq: Int, currentSeq: Int): Boolean =
            PlaybackRecoveryPolicy.isStalePlayRequest(seq, currentSeq)

        /** 抖动重试判定前：被时长剔除的错版本流不算“已起播”，位置归零允许重试换源 */
        internal fun jitterEffectiveProgress(
            currentUrl: String?,
            rejectedUrls: Set<String>,
            isPlaying: Boolean,
            positionMs: Long,
        ): Pair<Boolean, Long> =
            if (currentUrl != null && currentUrl in rejectedUrls) false to 0L else isPlaying to positionMs

        internal fun launchedStreamSettled(
            launchedUrls: Set<String>,
            state: PlayerUiState,
            rejectedUrls: Set<String> = emptySet(),
        ): Boolean = CandidateBootPolicy.launchedStreamSettled(launchedUrls, state, rejectedUrls)

        internal fun ownStreamHasProgress(isPlaying: Boolean, positionMs: Long): Boolean =
            PlaybackRecoveryPolicy.ownStreamHasProgress(isPlaying, positionMs)

        internal fun endedDuringSwitchIsRealTail(
            switching: Boolean,
            sameTrack: Boolean,
            blankPlaceholder: Boolean,
            endedPosMs: Long,
            durationMs: Long,
        ): Boolean = PlaybackRecoveryPolicy.endedDuringSwitchIsRealTail(
            switching, sameTrack, blankPlaceholder, endedPosMs, durationMs,
        )

        internal fun autoChainSuperseded(expectedToken: Int, currentToken: Int): Boolean =
            PlaybackRecoveryPolicy.autoChainSuperseded(expectedToken, currentToken)

        internal fun endedSignalIsStale(emittedEpoch: Int, currentEpoch: Int): Boolean =
            PlaybackRecoveryPolicy.endedSignalIsStale(emittedEpoch, currentEpoch)

        fun jitterRetryDecision(retryUsed: Boolean, autoSwitch: Boolean, hasScript: Boolean, rapidSwitching: Boolean): Boolean =
            CandidateBootPolicy.jitterRetryDecision(retryUsed, autoSwitch, hasScript, rapidSwitching)

        internal fun jitterRetryStillNeeded(
            sameTrack: Boolean,
            superseded: Boolean,
            isPlaying: Boolean,
            positionMs: Long,
        ): Boolean = CandidateBootPolicy.jitterRetryStillNeeded(sameTrack, superseded, isPlaying, positionMs)

        fun rapidSwitching(nowMs: Long, lastSwitchAtMs: Long): Boolean =
            CandidateBootPolicy.rapidSwitching(nowMs, lastSwitchAtMs)

        internal const val LATE_DURATION_VERIFY_WINDOW_MS = DurationGuardPolicy.LATE_DURATION_VERIFY_WINDOW_MS
        internal const val LATE_DURATION_VERIFY_STEP_MS = DurationGuardPolicy.LATE_DURATION_VERIFY_STEP_MS

        internal fun rapidDecisionLog(nowMs: Long, prevSwitchAtMs: Long): String =
            CandidateBootPolicy.rapidDecisionLog(nowMs, prevSwitchAtMs)

        internal fun silentStallClockRuns(switching: Boolean, playWhenReady: Boolean): Boolean =
            PlaybackRecoveryPolicy.silentStallClockRuns(switching, playWhenReady)

        internal fun silentStallShouldRecover(
            switching: Boolean,
            buffering: Boolean,
            playWhenReady: Boolean,
            stalledMs: Long,
            superseded: Boolean,
            sameTrackInQueue: Boolean,
        ): Boolean = PlaybackRecoveryPolicy.silentStallShouldRecover(
            switching, buffering, playWhenReady, stalledMs, superseded, sameTrackInQueue,
        )

        internal fun fallbackWouldOverwriteOwnStream(
            currentUrl: String?,
            launchedUrls: Set<String>,
            sameSong: Boolean,
            linksSummary: String?,
            buffering: Boolean,
            isPlaying: Boolean,
            playbackState: Int,
            positionMs: Long,
            durationMs: Long,
            bufferedPositionMs: Long = 0L,
        ): Boolean = CandidateBootPolicy.fallbackWouldOverwriteOwnStream(
            currentUrl, launchedUrls, sameSong, linksSummary, buffering, isPlaying,
            playbackState, positionMs, durationMs, bufferedPositionMs,
        )

        fun supersededByNewerRequest(
            myEpoch: Int,
            controllerEpoch: Int = PlayerController.lastStartEpoch,
        ): Boolean = PlaybackRecoveryPolicy.supersededByNewerRequest(myEpoch, controllerEpoch)

        internal fun adoptOwnStartEpoch(
            localEpoch: Int,
            controllerEpoch: Int = PlayerController.lastStartEpoch,
        ): Int = PlaybackRecoveryPolicy.adoptOwnStartEpoch(localEpoch, controllerEpoch)

        fun slowStartGraceMs(deadlineAt: Long, nowMs: Long): Long =
            CandidateBootPolicy.slowStartGraceMs(deadlineAt, nowMs)

        const val TAIL_DEAD_ZONE_MS = PlaybackRecoveryPolicy.TAIL_DEAD_ZONE_MS
        const val TAIL_STALL_SKIP_MS = PlaybackRecoveryPolicy.TAIL_STALL_SKIP_MS
        const val SILENT_STALL_RECOVER_MS = PlaybackRecoveryPolicy.SILENT_STALL_RECOVER_MS

        fun tailStallSkip(
            buffering: Boolean,
            isPlaying: Boolean,
            positionMs: Long,
            durationMs: Long,
            stallMs: Long,
        ): Boolean = PlaybackRecoveryPolicy.tailStallSkip(buffering, isPlaying, positionMs, durationMs, stallMs)

        fun tailDeadZoneBase(actualDurationMs: Long, declaredDurationMs: Long): Long =
            PlaybackRecoveryPolicy.tailDeadZoneBase(actualDurationMs, declaredDurationMs)

        @Volatile
        private var instance: PlaybackCoordinator? = null

        fun get(context: Context): PlaybackCoordinator =
            instance ?: synchronized(this) {
                instance ?: PlaybackCoordinator(context.applicationContext).also { instance = it }
            }
    }
}
