package com.yinyue.player.player

import android.content.ComponentName
import android.content.Context
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * UI 侧播放状态（播放页/迷你条订阅）。
 *
 * **播放位置不在这里**：位置每 200ms 变一次，若放进本状态，任何订阅它的界面
 * （播放页整屏：黑胶动画/歌词/进度条）都会每秒重组 5 次，拖动进度条就会掉帧。
 * 位置单独走 [PlayerController.position]，由真正需要它的组件各自订阅（局部重组）。
 */
data class PlayerUiState(
    val isPlaying: Boolean = false,
    val durationMs: Long = 0,
    val currentUrl: String? = null,
    val repeatMode: Int = Player.REPEAT_MODE_OFF,
    val buffering: Boolean = false,
    /** 已缓冲位置：用于区分"慢但在下数据"与"完全没有数据"（起播失败判定） */
    val bufferedPositionMs: Long = 0,
    /**
     * 播放纪元：每次 playUrl/playMv/stopAndClear 递增。
     * 起播成功/失败判定必须绑定到"本次尝试"的纪元，否则上一首歌还在播时，
     * isPlaying 的旧值会让 awaitPlaybackStart 误判新歌已起播（切歌竞态）。
     */
    val epoch: Int = 0,
    /**
     * 播放器原始状态（Player.STATE_*，默认 0 = STATE_IDLE）。
     * 起播判定需要它区分"缓冲过又停止/播完"与"真的在起播"——
     * 旧口径只看 bufferedPositionMs > 0，停止态残留缓冲会被误判成功（第 4 类问题审计）。
     */
    val playbackState: Int = 0,
    /**
     * 播放意图（Player.playWhenReady）。
     *
     * 第 3/4 类问题（2026-12-05 三 AVD 冒烟实锤）：用户暂停后播放器停在 READY、
     * isPlaying=false、buffering=false，而切换窗口的 switching 可能还没收口；
     * 看门狗只按「非播放 + 非缓冲 + switching」判定，会把**用户主动暂停**误判成
     * 「起播链静默停摆」并断点重竞速，重播链随即把用户的尾部 seek 冲掉
     * （5558 实测：seek 267792ms 后 0.5s 被重播拉回 180ms）。
     * 看门狗必须同时要求播放意图仍为 true（playWhenReady=true）才接管。
     */
    val playWhenReady: Boolean = false,
)

/**
 * UI ↔ MediaSession 桥（Task 10）。
 * connect() 幂等；状态经 200ms 轮询 + 事件监听双通道同步
 * （200ms 是为了进度条跟手，位置走独立流，不会引发整屏重组）。
 */
object PlayerController {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val _state = MutableStateFlow(PlayerUiState())
    val state: StateFlow<PlayerUiState> = _state

    /** 播放位置（毫秒）独立流：只有进度条/歌词这类真需要位置的组件订阅它 */
    private val _position = MutableStateFlow(0L)
    val position: StateFlow<Long> = _position

    private val _errors = MutableSharedFlow<PlaybackErrorEvent>(extraBufferCapacity = 16)
    val errors: SharedFlow<PlaybackErrorEvent> = _errors

    /** 一首播完（STATE_ENDED）：供队列自动续播（此前没有任何人监听，播完就停） */
    private val _ended = MutableSharedFlow<Int>(extraBufferCapacity = 1)
    val ended: SharedFlow<Int> = _ended

    /**
     * Emits ENDED with the **installed stream epoch** at emission, not at collection time.
     *
     * Why `_state.value.epoch` instead of `lastStartEpoch`: user NEXT/point-play calls
     * [supersedeInFlightChains] immediately (to cancel old failure chains), which advances
     * `lastStartEpoch` while the old song is still installed on the player. If the old song
     * ended in that window and we tagged it with `lastStartEpoch`, the event would look like
     * the NEW request's ENDED and auto-advance over the user's selection. `_state.value.epoch`
     * changes only when playUrl/playMv/stopAndClear actually installs / clears a stream, so an
     * old stream always carries the old epoch and is dropped as stale.
     */
    private fun emitEnded() {
        _ended.tryEmit(_state.value.epoch)
    }

    /**
     * 最近一次播放错误（带重放）。
     * 起播失败判定必须能看到"订阅之前"就发生的错误（如 setMediaItem 后立刻 404），
     * 否则 SharedFlow（无重放）会漏掉，导致既不切源也不提示。每次 playUrl/playMv 前清空。
     */
    private val _lastError = MutableStateFlow<PlaybackErrorEvent?>(null)
    val lastError: StateFlow<PlaybackErrorEvent?> = _lastError

    /** 位置轮询间隔：200ms 兼顾跟手与开销（位置已独立成流，不会触发整屏重组） */
    private const val POSITION_POLL_MS = 200L

    fun clearLastError() {
        _lastError.value = null
    }

    /** 单调递增的播放纪元（见 PlayerUiState.epoch 注释） */
    private val epochCounter = java.util.concurrent.atomic.AtomicInteger(0)
    private fun nextEpoch(): Int = epochCounter.incrementAndGet()

    /**
     * 用户手势切歌/点播立即作废在途失败链（第 1 类"连续切歌"残留根因，2026-12-05 真机冒烟）：
     * 旧实现只有真正 playUrl 起播才推进 lastStartEpoch；用户按 NEXT 后新歌还在解析，
     * 上一首的"全部候选失败"链仍满足 supersededByNewerRequest=false，继续 autoSkip，
     * 把用户刚选的歌覆盖掉（日志：NEXT→曲3 后旧链仍跳曲2→曲1）。
     */
    /**
     * 用户 seek 接管序号：用户拖动进度条/车机 seek/±10s 快进退时递增，
     * 用于通知仍在后台跑的慢轮/兜底链退出（不再覆盖正在播的流）。
     * 刻意不复用 [lastStartEpoch]：用户 seek 仍在同一条播放流上，不能破坏
     * `_state.value.epoch == lastStartEpoch` 不变量（否则 seek 后的播放错误
     * 与静默停摆看门狗会被旧口径全部误杀）。
     */
    @Volatile var seekTakeoverSeq: Int = 0
        private set
    private val seekTakeoverCounter = java.util.concurrent.atomic.AtomicInteger(0)

    fun supersedeInFlightChains(): Int {
        val epoch = nextEpoch()
        lastStartEpoch = epoch
        return epoch
    }

    private var controller: MediaController? = null
    private var connected = false

    /**
     * 最近一次"自然过渡进空占位项"时旧窗口的真实停止位置（根因⑧配套）。
     * 截断流=截断点，供 PlaybackCoordinator.onTrackEnded 提前结束判定——
     * 进入占位窗口后轮询位置已≈0，不可用。读后即清（consume）；
     * playUrl/playMv/stopAndClear 一律清除，杜绝跨歌残留误判。
     */
    @Volatile
    private var lastAutoAdvanceEndedPosMs: Long? = null

    fun consumeAutoAdvanceEndedPosMs(): Long? {
        val v = lastAutoAdvanceEndedPosMs
        lastAutoAdvanceEndedPosMs = null
        return v
    }

    /**
     * 最近一次占位过渡信号（live→blank）发出的时刻（回声判定窗口用，见
     * [PlaceholderAdvance.shouldIgnoreBlankEndedEcho]）。
     */
    @Volatile
    private var lastPlaceholderAdvanceAtMs: Long = 0L

    /**
     * 服务端占位过渡回调（QueueAwarePlayer 服务 listener，同进程直调）：
     * 当前曲自然播完、播放器自动过渡进空占位项 = "曲目播完"信号。
     * [oldWindowStopPosMs] = 旧窗口真实停止位置（截断流=截断点），供 onTrackEnded
     * 提前结束判定。为什么不走应用侧 onPositionDiscontinuity：装机实测（2026-11-21
     * 15:23 会话）session IPC 会**丢弃/coalesce 连续过渡事件**——live→blank 的 advance
     * 在 controller 侧完全没送达（服务端同进程两次都收到），靠它发信号会随机漏发。
     * 服务端同进程事件可靠，由此统一发信号；应用侧仅保留既有状态同步。
     */
    fun onPlaceholderAdvanceFromService(oldWindowStopPosMs: Long) {
        lastAutoAdvanceEndedPosMs = oldWindowStopPosMs
        lastPlaceholderAdvanceAtMs = System.currentTimeMillis()
        android.util.Log.i(
            "YY-DEBUG",
            "自然过渡进占位项（live→blank，服务端捕获）= 前一曲播完 @${oldWindowStopPosMs}ms → 暂停+走续播链",
        )
        emitEnded()
    }

    /**
     * 车机 focus 乱序保护（用户报告"车机下一首后暂停，需要点播放才能恢复"，2026-11-07）：
     * NEXT 切歌瞬间，车载系统迟到的 AUDIO_FOCUS_LOSS 事件会把刚起播的新歌误暂停。
     * 切歌后 3s 窗口内的 focus-loss 自动恢复播放（每次起播最多恢复 2 次，防循环）；
     * 窗口外的 focus loss（电话/导航真抢占）不干预。
     */
    @Volatile private var playStartedAtMs = 0L
    @Volatile private var focusLossResumes = 0

    /**
     * 最近一次起播请求的纪元（playUrl/playMv 内同步写入）。
     * 供切源状态机判断"本链是否已被更新的起播请求取代"——快速连切时旧链的等待/失败分支
     * 必须静默退出，否则与新链互相打架产生连锁误判超时+autoSkip（用户报告"快速切歌异常"，2026-11-08）。
     */
    @Volatile var lastStartEpoch: Int = 0
        private set

    /**
     * 最近一次起播请求的媒体 URI（playUrl/playMv/replaceCurrentMediaItem 同步写入，
     * stopAndClear 清除）。与 [pendingOldDurationMs] 一起构成时长归属守卫（第 3 轮冒烟
     * 疑点4 实锤升级）：replaceMediaItem 会**立即**触发 onMediaItemTransition
     * （reason=PLAYLIST_CHANGED）——state.currentUrl 在新源就绪**之前**就翻到新项，
     * 第 2 轮的"过渡确认"守卫在该窗口形同虚设：轮询把上一曲流时长（九张机 B站流
     * 244512ms）继续写进 state.durationMs → 进度条 max 钉死在上一曲，切歌后 95% 点击
     * 恒落 232227ms（=244512×94.975%），长歌无法拖到真 95%。
     * 新口径：请求在途期间，与请求前快照**同值**的时长不可信（可能是旧源仍在播），
     * 一律拒收为 0；**不同值**的正时长才接受（=新源已解析出自己的时长）。请求前快照
     * 与换曲后真值相同的巧合场景被拒收 → durationMs 保持 0 → UI 回退声明时长、
     * 校验按设计跳过——数值上本就相等，无误伤面。
     */
    @Volatile
    private var pendingItemUrl: String? = null

    /**
     * 起播请求时刻的时长快照（playUrl/playMv/replaceCurrentMediaItem 写入）。
     * [acceptedDurationMs] 用它做"时长身份"判定：请求在途期间 raw == 快照 → 拒收。
     * [DURATION_NO_WINDOW]（-1）= 同 URL 重播不设窗——旧 item 就是同一首歌，时长同值
     * 属正常，重播期间照常接受（否则同曲重播的进度条基准会退化成声明时长）。
     */
    @Volatile
    private var pendingOldDurationMs: Long = 0L

    private fun maybeResumeFromFocusLoss(reason: Int) {
        if (reason != Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS) return
        val since = System.currentTimeMillis() - playStartedAtMs
        if (since in 0..3_000 && focusLossResumes < 2) {
            focusLossResumes++
            android.util.Log.w("YY-FOCUS", "切歌后 ${since}ms 的 focus loss，自动恢复播放（第 $focusLossResumes 次）")
            scope.launch {
                kotlinx.coroutines.delay(800)
                onMain {
                    controller?.takeIf {
                        it.playbackState != Player.STATE_IDLE && !it.isPlaying
                    }?.play()
                }
            }
        }
    }

    fun connect(context: Context) {
        if (connected) return
        connected = true
        val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
        val future = MediaController.Builder(context, token).buildAsync()
        future.addListener({
            val c = runCatching { future.get() }.getOrNull()
            if (c == null) {
                connected = false
                return@addListener
            }
            controller = c
            attachedView?.player = c // 连接完成时补绑（PlayerView 先于 controller 就绪的场景）
            c.addListener(object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    _state.value = _state.value.copy(isPlaying = isPlaying)
                }
                override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                    _state.value = _state.value.copy(playWhenReady = playWhenReady)
                    maybeResumeFromFocusLoss(reason)
                }
                override fun onPlaybackStateChanged(playbackState: Int) {
                    android.util.Log.i(
                        "YY-DEBUG",
                        "player state=${when (playbackState) {
                            Player.STATE_IDLE -> "IDLE"
                            Player.STATE_BUFFERING -> "BUFFERING"
                            Player.STATE_READY -> "READY"
                            Player.STATE_ENDED -> "ENDED"
                            else -> playbackState.toString()
                        }} buffered=${c.bufferedPosition}",
                    )
                    _state.value = _state.value.copy(
                        playbackState = playbackState,
                        playWhenReady = c.playWhenReady,
                        buffering = playbackState == Player.STATE_BUFFERING,
                        durationMs = acceptedDurationMs(
                            pendingItemUrl,
                            _state.value.currentUrl,
                            pendingOldDurationMs,
                            c.duration,
                        ),
                    )
                    if (playbackState == Player.STATE_ENDED) {
                        // 占位过渡 ENDED 回声抑制（第 2 轮冒烟 item4 实锤，2026-11-22）：
                        // live→blank 过渡瞬间播放器已在播 10ms 静音期，服务端 pause 常晚于
                        // 该窗口落地 → 控制器仍收到 STATE_ENDED（duration≈10ms）。"曲目播完"
                        // 已由占位过渡信号（onPlaceholderAdvanceFromService）发出，这条
                        // ENDED 只是回声——它在 playInternal 置 switching=true 之前重入
                        // onTrackEnded → 二次 nextTrack 连跳两首（起风了→晚风被 21ms 后的
                        // 占位 ENDED 抢跳成山水之间）。近窗无占位过渡信号的空占位 ENDED
                        // 不抑制：那是"过渡拦截链失效快速烧穿"的兜底信号，必须放行。
                        val curUri = c.currentMediaItem?.localConfiguration?.uri?.toString()
                        val blank = PlaceholderAdvance.isBlankPlaceholderUri(curUri)
                        val echoWindow = System.currentTimeMillis() - lastPlaceholderAdvanceAtMs <
                            PlaceholderAdvance.PLACEHOLDER_ADVANCE_ECHO_WINDOW_MS
                        if (PlaceholderAdvance.shouldIgnoreBlankEndedEcho(blank, echoWindow)) {
                            android.util.Log.i(
                                "YY-DEBUG",
                                "占位项 ENDED 回声忽略（近 ${PlaceholderAdvance.PLACEHOLDER_ADVANCE_ECHO_WINDOW_MS}ms " +
                                    "已发过占位过渡信号，播完判定以该信号为准）",
                            )
                        } else {
                            emitEnded()
                        }
                    }
                }
                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    _state.value = _state.value.copy(currentUrl = mediaItem?.localConfiguration?.uri?.toString())
                }
                // 注意：这里不监听 onPositionDiscontinuity 做"曲目播完"判定——session IPC 会
                // 丢弃/coalesce 连续过渡事件（2026-11-21 装机实测，live→blank advance 在
                // controller 侧未送达），信号统一由 QueueAwarePlayer 服务端 listener 直调
                // onPlaceholderAdvanceFromService（同进程可靠）。
                override fun onRepeatModeChanged(repeatMode: Int) {
                    _state.value = _state.value.copy(repeatMode = repeatMode)
                }
                override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                    android.util.Log.e("YY-DEBUG", "ExoPlayer error: ${error.errorCodeName} ${error.message}", error)
                    // 错误归属当前纪元：切歌/切源时旧错误不能误伤新尝试
                    val event = PlaybackErrorEvent(
                        error.errorCode,
                        error.message,
                        atMs = System.currentTimeMillis(),
                        epoch = _state.value.epoch,
                    )
                    _lastError.value = event
                    _errors.tryEmit(event)
                }
            })
            // 位置轮询：位置写独立流（只让进度条/歌词重组），其余字段写 _state（StateFlow 值相等不发射）
            scope.launch {
                while (true) {
                    val cc = controller
                    if (cc != null) {
                        // seek 回落保护：播放器到位（或超时）前，位置保持在本地 seek 目标上
                        val held = seekHold.displayPosition(cc.currentPosition, System.currentTimeMillis())
                        if (held != null) {
                            _position.value = held
                            _state.value = _state.value.copy(
                                bufferedPositionMs = cc.bufferedPosition.coerceAtLeast(0),
                            )
                        } else if (_state.value.isPlaying) {
                            _position.value = cc.currentPosition.coerceAtLeast(0)
                            _state.value = _state.value.copy(
                                durationMs = acceptedDurationMs(
                                    pendingItemUrl,
                                    _state.value.currentUrl,
                                    pendingOldDurationMs,
                                    cc.duration,
                                ),
                                bufferedPositionMs = cc.bufferedPosition.coerceAtLeast(0),
                            )
                        } else {
                            // 未起播时也要刷新缓冲进度，用于起播失败判定
                            _state.value = _state.value.copy(
                                bufferedPositionMs = cc.bufferedPosition.coerceAtLeast(0),
                            )
                        }
                    }
                    delay(POSITION_POLL_MS)
                }
            }
        }, { it.run() })
    }

    /** 起播新音频；返回本次尝试的纪元（awaitPlaybackStart 用它区分旧状态）。
     *  coverUrl：车机投屏/通知栏大图（MediaSession MediaMetadata.artworkUri）。 */
    fun playUrl(
        url: String,
        title: String? = null,
        artist: String? = null,
        durationMs: Long? = null,
        coverUrl: String? = null,
    ): Int {
        // 空路径守卫（根因⑦，2026-11-21 真机 09:36 会话实锤）：空/无 scheme 的 URI 会被
        // DefaultDataSource 当本地文件打开 → FileDataSource.openLocalFile("") → ENOENT
        // → 播放器 IDLE 死且无恢复。一律拒绝：返回当前 epoch 不动播放器，
        // awaitStartWithin 等不到该 epoch 的起播事件 → 自然失败走下一候选。
        if (url.isBlank() || url == "file://") {
            android.util.Log.e("YY-DEBUG", "playUrl 拒绝空 URL（len=${url.length}）title=$title")
            return lastStartEpoch
        }
        val epoch = nextEpoch()
        // 时长身份守卫：请求在途期间，与请求前时长同值的 raw 不可信（旧源仍在播），
        // 由 acceptedDurationMs 拒收（见 pendingItemUrl/pendingOldDurationMs 注释）。
        // 同 URL 重播不设窗：旧 item 就是同一首歌，时长同值属正常。
        val sameUrlReplay = _state.value.currentUrl == url
        pendingItemUrl = url
        pendingOldDurationMs = if (sameUrlReplay) DURATION_NO_WINDOW
        else (_state.value.durationMs.takeIf { it > 0 } ?: 0L)
        // 换歌：位置从 0 开始（否则进度条会在新歌开头短暂停在上一首的位置）；清掉 seek 回落保护
        seekHold.reset()
        _position.value = 0
        lastAutoAdvanceEndedPosMs = null
        com.yinyue.player.domain.play.PlaybackQueue.setCurrentCover(coverUrl)
        playStartedAtMs = System.currentTimeMillis()
        focusLossResumes = 0
        lastStartEpoch = epoch
        onMain {
            val c = controller ?: return@onMain
            _state.value = _state.value.copy(
                epoch = epoch, bufferedPositionMs = 0, isPlaying = false, durationMs = 0, buffering = true,
                playbackState = Player.STATE_BUFFERING,
            )
            val item = PlaybackService.buildMediaItem(url, title, artist, durationMs, coverUrl)
            // replaceMediaItem 直换当前项（2026-11-15 回滚 setMediaItem 实验）：
            // setMediaItem 会触发 PlaybackService 端队列同步的占位重建（blank 窗口），
            // 与队列同步竞态产生"blank → 播空窗口 → 重触发起播"循环 + cross-song 错位。
            // replaceMediaItem 透传不触发队列同步（车机 playlist 由 QueueAwarePlayer 的
            // combine 队列收集维护，live URI 用 pendingLiveUri）。
            // replaceMediaItem 保留播放位置——同曲重播/兜底重起必须归零：
            if (c.mediaItemCount > 0) {
                c.replaceMediaItem(c.currentMediaItemIndex, item)
                c.seekTo(0)
            } else {
                c.setMediaItem(item)
            }
            c.prepare()
            _state.value = _state.value.copy(playWhenReady = true)
            c.play()
        }
        return epoch
    }

    /** MV 双流播放（Task 18）：audio+video 合流（videoUrl 经 requestMetadata 传给服务的 MediaSourceFactory） */
    fun playMv(
        audioUrl: String,
        videoUrl: String?,
        title: String? = null,
        artist: String? = null,
        startPositionMs: Long = 0,
        durationMs: Long? = null,
        coverUrl: String? = null,
    ): Int {
        if (PlaceholderAdvance.isBlankPlaceholderUri(audioUrl)) {
            android.util.Log.e("YY-DEBUG", "playMv 拒绝空 URL（len=${audioUrl.length}）title=$title")
            return lastStartEpoch
        }
        val epoch = nextEpoch()
        // 时长身份守卫（同 playUrl）：MV 双流 item 的 URI = audioUrl
        val sameUrlReplay = _state.value.currentUrl == audioUrl
        pendingItemUrl = audioUrl
        pendingOldDurationMs = if (sameUrlReplay) DURATION_NO_WINDOW
        else (_state.value.durationMs.takeIf { it > 0 } ?: 0L)
        seekHold.reset()
        _position.value = startPositionMs.coerceAtLeast(0)
        lastAutoAdvanceEndedPosMs = null
        com.yinyue.player.domain.play.PlaybackQueue.setCurrentCover(coverUrl)
        playStartedAtMs = System.currentTimeMillis()
        focusLossResumes = 0
        lastStartEpoch = epoch
        onMain {
            val c = controller ?: return@onMain
            _state.value = _state.value.copy(
                epoch = epoch, bufferedPositionMs = 0, isPlaying = false, durationMs = 0, buffering = true,
                playbackState = Player.STATE_BUFFERING,
            )
            val extras = MvPlaybackRequest(videoUrl, durationMs).toExtras()
            val item = MediaItem.Builder()
                .setUri(audioUrl)
                .setMimeType(androidx.media3.common.MimeTypes.AUDIO_MP4)
                .setMediaMetadata(
                    androidx.media3.common.MediaMetadata.Builder()
                        .setTitle(title).setArtist(artist)
                        .setArtworkUri(coverUrl?.let { android.net.Uri.parse(it) })
                        .build(),
                )
                .setRequestMetadata(MediaItem.RequestMetadata.Builder().setExtras(extras).build())
                .build()
            if (c.mediaItemCount > 0) {
                c.replaceMediaItem(c.currentMediaItemIndex, item)
            } else if (startPositionMs > 0) {
                c.setMediaItem(item, startPositionMs)
            } else {
                c.setMediaItem(item)
            }
            c.prepare()
            _state.value = _state.value.copy(playWhenReady = true)
            c.play()
        }
        return epoch
    }

    /** 暴露 MediaController 供 PlayerView 绑定（视频画面渲染）；必须在主线程使用 */
    @Volatile
    private var attachedView: androidx.media3.ui.PlayerView? = null

    fun bindToPlayerView(playerView: androidx.media3.ui.PlayerView) = onMain {
        attachedView = playerView
        playerView.player = controller
    }

    fun unbindPlayerView(playerView: androidx.media3.ui.PlayerView) = onMain {
        if (attachedView === playerView) attachedView = null
        playerView.player = null
    }

    /** MediaController 只能在主线程调用：统一在此切换（IO 线程调用方无需关心） */
    private fun onMain(block: () -> Unit) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            block()
        } else {
            scope.launch { block() }
        }
    }

    fun togglePlayPause() = onMain {
        val c = controller ?: return@onMain
        if (c.isPlaying) c.pause() else c.play()
    }

    /** 暂停并保留当前条目（exhausted 终态用，2026-11-08 用户报告"车机显示下一首被停止"、
     *  "播放键变成停止键"）：stopAndClear 的 c.stop() 会让 PlaybackState 变 STATE_NONE，
     *  车机/手机都显示"停止"且无法 resume；pause 保留条目，点播放 = resume 当前曲重试
     *  （原 URL 可能已恢复）。与 stopAndClear 的区别：不推进纪元、不清播放意图。 */
    fun pauseKeepItem() = onMain {
        val c = controller ?: return@onMain
        // 缓冲中也要暂停：旧实现只在 isPlaying 时 pause，缓冲流会继续缓冲并稍后出声（错版本流禁音失败）
        runCatching { c.pause() }
        _state.value = _state.value.copy(playWhenReady = false)
        seekHold.reset()
    }

    /** 暂停并清空当前条目（切歌/播放失败时避免"歌名与声音不符"）；同时推进纪元，中断等待旧起播的协程 */
    fun stopAndClear() {
        val epoch = nextEpoch()
        lastStartEpoch = epoch
        seekHold.reset()
        lastAutoAdvanceEndedPosMs = null
        pendingItemUrl = null
        pendingOldDurationMs = 0L
        _position.value = 0
        onMain {
            val c = controller ?: return@onMain
            c.stop()
            _state.value = _state.value.copy(
                epoch = epoch,
                isPlaying = false,
                durationMs = 0,
                currentUrl = null,
                playbackState = Player.STATE_IDLE,
                playWhenReady = false,
                buffering = false,
                bufferedPositionMs = 0,
            )
        }
    }

    fun replaceCurrentMediaItem(
        url: String,
        title: String? = null,
        artist: String? = null,
        durationMs: Long? = null,
        coverUrl: String? = null,
    ) = onMain {
        val c = controller ?: return@onMain
        if (c.mediaItemCount == 0) return@onMain
        // 空路径守卫（与 playUrl 同款，根因⑦/⑧）：MV 复核路径的 audioUrl 来自解析，
        // 可能为空——空 URI 会被 DefaultDataSource 当本地文件打开（FileDataSource("") ENOENT）
        if (PlaceholderAdvance.isBlankPlaceholderUri(url)) {
            android.util.Log.e("YY-DEBUG", "replaceCurrentMediaItem 拒绝空 URL title=$title")
            return@onMain
        }
        val index = c.currentMediaItemIndex
        val item = PlaybackService.buildMediaItem(url, title, artist, durationMs, coverUrl)
        // 时长身份守卫（同 playUrl）：MV 复核换 URL 后，与请求前同值的时长拒收
        val sameUrlReplay = _state.value.currentUrl == url
        pendingItemUrl = url
        pendingOldDurationMs = if (sameUrlReplay) DURATION_NO_WINDOW
        else (_state.value.durationMs.takeIf { it > 0 } ?: 0L)
        runCatching { c.replaceMediaItem(index, item) }
    }

    /**
     * 本地 seek 目标（毫秒）与发起时刻。
     * seek 是异步的：松手后播放器仍会先回报**旧位置**，若直接采纳，进度条就"先弹回原处、再跳到拖动点"。
     * 这里记住目标位置，在播放器真正到位（或超时）之前一直采用本地目标值。
     */
    /** 进度条 seek 的回落保护（逻辑见 [SeekHold]） */
    private val seekHold = SeekHold()

    fun seekTo(positionMs: Long) = seekToImpl(positionMs, fromUser = true)

    /** 协调器内部断点续播定位：不触发用户 seek 接管（否则会把自己刚启动的链判为被取代） */
    internal fun seekToInternal(positionMs: Long) = seekToImpl(positionMs, fromUser = false)

    private fun seekToImpl(positionMs: Long, fromUser: Boolean) {
        if (fromUser) {
            seekTakeoverSeq = seekTakeoverCounter.incrementAndGet()
        }
        val holdTarget = positionMs.coerceAtLeast(0)
        seekHold.onSeek(holdTarget, System.currentTimeMillis())
        _position.value = holdTarget // 乐观更新：松手瞬间进度条就停在目标位置
        val c = controller ?: return
        runCatching { android.util.Log.i("YY-SPEED", "seek → ${holdTarget}ms（本地乐观更新，等待播放器到位）") }
        onMain {
            val active = controller ?: c
            val durMs = active.duration.takeIf { it > 0 }
            val target = if (durMs != null) holdTarget.coerceIn(0L, (durMs - 300).coerceAtLeast(0L)) else holdTarget
            active.seekTo(target)
        }
    }

    /**
     * 上一首/下一首：**由应用侧播放队列驱动**。
     * 注意不能再用 seekToNextMediaItem()——本应用是一次只挂一个 MediaItem（播放列表在 PlaybackQueue 里），
     * 播放器自身没有列表，那个调用一直是空操作（切歌只能靠点列表条目）。队列由 [PlaybackCoordinator] 维护。
     */
    @Volatile
    var onNext: (() -> Unit)? = null

    @Volatile
    var onPrevious: (() -> Unit)? = null

    fun seekToNext() {
        onNext?.invoke()
    }

    fun seekToPrevious() {
        onPrevious?.invoke()
    }

    fun seekForwardMs(ms: Long = 10_000L) {
        seekTakeoverSeq = seekTakeoverCounter.incrementAndGet()
        onMain {
            val c = controller ?: return@onMain
            val target = (c.currentPosition + ms.coerceAtLeast(1_000L))
                .coerceAtMost(if (c.duration > 0) c.duration else Long.MAX_VALUE)
            c.seekTo(target)
        }
    }

    fun seekBackMs(ms: Long = 10_000L) {
        seekTakeoverSeq = seekTakeoverCounter.incrementAndGet()
        onMain {
            val c = controller ?: return@onMain
            c.seekTo((c.currentPosition - ms.coerceAtLeast(1_000L)).coerceAtLeast(0))
        }
    }

    fun cycleRepeatMode() = onMain {
        val c = controller ?: return@onMain
        c.repeatMode = when (c.repeatMode) {
            Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
            Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
            else -> Player.REPEAT_MODE_OFF
        }
    }

    fun release() = onMain {
        controller?.release()
        controller = null
        connected = false
    }
}

/** 时长身份守卫的"不设窗"哨兵：同 URL 重播时旧 item 就是同一首歌，时长同值属正常 */
internal const val DURATION_NO_WINDOW = -1L

/**
 * 时长身份守卫（纯函数，第 3 轮冒烟疑点4 实锤升级）：
 * 请求在途（pendingItemUrl != null）期间，与请求前快照**同值**的时长不可信——
 * replaceMediaItem 的无缝替换窗内 c.duration 仍是上一曲的，且 PLAYLIST_CHANGED 过渡
 * 会**立即**把 state.currentUrl 翻到新项（第 2 轮的"过渡确认"信号在该窗口形同虚设：
 * 九张机 B站流 244512ms 被持续写进 state.durationMs → 进度条 max 钉死上一曲，
 * 切歌后 95% 点击恒落 232227ms）。口径：
 * ①无请求在途 → 透传（raw>0 才接受）；
 * ②确认 URL ≠ 请求 URL（首播 setMediaItem 的 playlist 更新前窗）→ 0；
 * ③raw == 请求前快照（且快照非"不设窗"哨兵）→ 0——同值可能是旧源仍在播，
 *   拒收让位给新源自己的时长；快照与真值巧合相等的场景拒收后 durationMs=0，
 *   由 V01388 有界等待跳过校验、UI 回退声明时长——数值本就相等，无误伤面；
 * ④其余正时长接受（新源已解析出自己的时长）。
 */
internal fun acceptedDurationMs(
    pendingItemUrl: String?,
    confirmedItemUrl: String?,
    pendingOldDurationMs: Long,
    rawDurationMs: Long,
): Long = when {
    pendingItemUrl == null -> rawDurationMs.takeIf { it > 0 } ?: 0L
    confirmedItemUrl != pendingItemUrl -> 0L
    rawDurationMs > 0 && pendingOldDurationMs != DURATION_NO_WINDOW && rawDurationMs == pendingOldDurationMs -> 0L
    else -> rawDurationMs.takeIf { it > 0 } ?: 0L
}








