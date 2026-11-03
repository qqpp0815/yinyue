package com.yinyue.player.player

import android.content.Intent
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.common.util.concurrent.MoreExecutors

/**
 * 播放服务（Task 10）：单一 ExoPlayer 实例 + MediaSession。
 * 后台播放/通知栏/线控/audio focus 由 Media3 统一处理。
 * 断流重试与自动切源由 PlaybackCoordinator（Task 15）通过错误事件驱动。
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class PlaybackService : MediaSessionService() {

    private var mediaSession: MediaSession? = null

    override fun onCreate() {
        super.onCreate()
        val cacheFactory = com.yinyue.player.player.cache.MusicCache.cacheDataSourceFactory(this)
        val player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(MvAwareSourceFactory(androidx.media3.exoplayer.source.DefaultMediaSourceFactory(cacheFactory), cacheFactory))
            // 快速起播：默认 LoadControl 需缓冲 50s 才播（B站 CDN 慢时等待过久）
            .setLoadControl(
                androidx.media3.exoplayer.DefaultLoadControl.Builder()
                    .setBufferDurationsMs(
                        /* minBufferMs = */ 5_000,
                        /* maxBufferMs = */ 30_000,
                        /* bufferForPlaybackMs = */ 1_500,
                        /* bufferForPlaybackAfterRebufferMs = */ 3_000,
                    )
                    .build(),
            )
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                /* handleAudioFocus = */ true,
            )
            .setHandleAudioBecomingNoisy(true) // 拔耳机暂停
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        player.repeatMode = Player.REPEAT_MODE_OFF
        // 通知栏/耳机/车机的上一首下一首：命令走的是播放器自身。
        // 而本应用一次只挂一个 MediaItem（播放列表在应用侧队列里）→ 原生调用是空操作。
        // 这里包一层 ForwardingPlayer，把"切歌"类命令转接到应用侧播放队列（与 APP 内按钮/滑动同一路径）。
        mediaSession = MediaSession.Builder(this, QueueAwarePlayer(player, applicationContext)).build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = mediaSession?.player
        if (player == null || !player.playWhenReady || player.mediaItemCount == 0) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        mediaSession?.run {
            player.release()
            release()
            mediaSession = null
        }
        super.onDestroy()
    }

    companion object {
        /** 供 Task 18 双模式（MergingMediaSource）与 Task 11 缓存接入的自定义工厂钩子 */
        @Volatile
        var mediaSourceDecorator: ((MediaSource) -> MediaSource)? = null

        fun buildMediaItem(
            url: String,
            title: String? = null,
            artist: String? = null,
            durationMs: Long? = null,
            coverUrl: String? = null,
        ): MediaItem =
            MediaItem.Builder()
                .setUri(url)
                .apply {
                    // B站 DASH 音频分片（.m4s）需显式 mime 提示，否则提取器可能识别失败
                    if (url.contains(".m4s")) setMimeType(androidx.media3.common.MimeTypes.AUDIO_MP4)
                    if (durationMs != null && durationMs > 0) {
                        setRequestMetadata(
                            MediaItem.RequestMetadata.Builder()
                                .setExtras(android.os.Bundle().apply { putLong(MvAwareSourceFactory.EXTRA_DURATION_MS, durationMs) })
                                .build(),
                        )
                    }
                }
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setTitle(title)
                        .setArtist(artist)
                        .setArtworkUri(coverUrl?.let { android.net.Uri.parse(it) })
                        .build(),
                )
                .build()
    }
}

/**
 * MV 双流感知的 MediaSourceFactory（Task 18）：
 * MediaItem.requestMetadata.extras 携带 videoUrl 时构建 MergingMediaSource(audio+video)。
 * 否则委托默认工厂（audio-only，含 CacheDataSource 离线优先）。
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class MvAwareSourceFactory(
    private val delegate: androidx.media3.exoplayer.source.DefaultMediaSourceFactory,
    private val cacheFactory: androidx.media3.datasource.DataSource.Factory,
) : androidx.media3.exoplayer.source.MediaSourceFactory {

    override fun createMediaSource(mediaItem: MediaItem): androidx.media3.exoplayer.source.MediaSource {
        val videoUrl = mediaItem.requestMetadata.extras?.getString(EXTRA_VIDEO_URL).takeUnless { it.isNullOrEmpty() }
        val durationMs = mediaItem.requestMetadata.extras?.getLong(EXTRA_DURATION_MS, 0L) ?: 0L
        val url = mediaItem.localConfiguration?.uri?.toString().orEmpty()
        val base: androidx.media3.exoplayer.source.MediaSource = if (videoUrl == null) {
            delegate.createMediaSource(mediaItem)
        } else {
            val audio = delegate.createMediaSource(
                mediaItem.buildUpon().setMimeType(androidx.media3.common.MimeTypes.AUDIO_MP4).build(),
            )
            val video = androidx.media3.exoplayer.source.ProgressiveMediaSource.Factory(cacheFactory)
                .createMediaSource(
                    MediaItem.Builder()
                        .setUri(videoUrl)
                        .apply {
                            // B站 DASH 视频分片（.m4s）需显式 mime 提示
                            if (videoUrl.contains(".m4s")) setMimeType(androidx.media3.common.MimeTypes.VIDEO_MP4)
                        }
                        .build(),
                )
            androidx.media3.exoplayer.source.MergingMediaSource(audio, video)
        }
        // 用元数据时长裁剪的**唯一**适用场景是 DASH 分片（.m4s）：其提取器读出的时长常异常（几十分钟），
        // 以元数据为准保证进度条与 seek 正确。普通 http 音频/本地文件 ExoPlayer 自读**真实**时长，
        // 千万不要裁——元数据时长偏短（聚合了试听片段时长/平台报错时长）会把歌硬切在中间，
        // STATE_ENDED → 自动下一首（用户报告"有些歌曲没结束就下一首"，2026-10-24）。
        return if (durationMs > 0 && needsDurationClip(url)) {
            androidx.media3.exoplayer.source.ClippingMediaSource(base, 0L, durationMs * 1000L)
        } else {
            base
        }
    }

    override fun setDrmSessionManagerProvider(
        drmSessionManagerProvider: androidx.media3.exoplayer.drm.DrmSessionManagerProvider,
    ): androidx.media3.exoplayer.source.MediaSourceFactory =
        apply { delegate.setDrmSessionManagerProvider(drmSessionManagerProvider) }

    override fun setLoadErrorHandlingPolicy(
        loadErrorHandlingPolicy: androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy,
    ): androidx.media3.exoplayer.source.MediaSourceFactory =
        apply { delegate.setLoadErrorHandlingPolicy(loadErrorHandlingPolicy) }

    override fun getSupportedTypes(): IntArray =
        delegate.supportedTypes + C.CONTENT_TYPE_OTHER

    companion object {
        const val EXTRA_VIDEO_URL = "videoUrl"
        const val EXTRA_DURATION_MS = "durationMs"

        /**
         * 是否需要按元数据时长裁剪（纯函数，供单测）：
         * 仅 DASH 分片（.m4s，提取器读出异常长时长）需要；普通 http 音频/本地文件
         * ExoPlayer 自读真实时长，裁剪反而会把元数据偏短的歌提前切断。
         */
        fun needsDurationClip(url: String): Boolean = url.contains(".m4s")
    }
}

/** 播放错误类型化事件（供切源状态机消费）。atMs/epoch 用于把错误归属到"本次起播尝试"，避免旧错误误伤新尝试。 */
data class PlaybackErrorEvent(
    val errorCode: Int,
    val message: String?,
    val atMs: Long = System.currentTimeMillis(),
    val epoch: Int = 0,
)

fun PlayerListenerForErrors(block: (PlaybackErrorEvent) -> Unit): Player.Listener =
    object : Player.Listener {
        override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
            block(PlaybackErrorEvent(error.errorCode, error.message))
        }
    }

fun MoreExecutorsDirect(): java.util.concurrent.Executor = MoreExecutors.directExecutor()

/**
 * 把切歌命令转接到应用侧播放队列的播放器包装：
 * 通知栏按钮、耳机按键、车机、蓝牙遥控走的都是播放器命令（seekToNext/Previous)。
 * 而应用是一次一个 MediaItem + 队列在 PlaybackQueue，故必须在此转接，否则那些按钮全是空操作。
 *
 * 车机投屏支持（2026-11-01 v0.13.47 收口）：
 * ① 命令可用性：delegate 是单 MediaItem 的 ExoPlayer，COMMAND_SEEK_TO_NEXT/PREVIOUS 均不可用，
 *    车机把"上一首/下一首/播放暂停"按钮直接置灰——这里显式放行（切歌转接逻辑在本类）。
 * ② 点击队列项：seekTo(windowIndex,…) 转接到 playQueueItemAt。
 * ③ 当前曲封面：getCurrentMediaItem 兜底补 artworkUri（车机大屏歌曲信息/通知栏大图）。
 * 【不做】伪造多窗口 timeline（v0.13.46 事故：虚拟队列 timeline 使 MediaController 端
 * position/duration 映射崩坏 → 播放页停 00:00、起播判定全超时大量跳歌；空 PlaylistTimeline
 * 事件回调越界 → 升级后首次启动闪退一次；uid 快照窗口期不一致 → 状态随机停更。均已回退）。
 * 车机"歌曲列表"的协议内正解是 playlist 模式（setMediaItems+replaceMediaItem 动态解析），
 * 需起播/续播/MV/裁剪全链路改造，单独排期。
 * 局限：歌词不是 MediaSession/AVRCP 标准通道，协议层无歌词显示能力（车机厂商私有通道除外）。
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class QueueAwarePlayer(
    delegate: Player,
    private val appContext: android.content.Context,
) : androidx.media3.common.ForwardingPlayer(delegate) {

    private val coordinator get() = com.yinyue.player.domain.play.PlaybackCoordinator.get(appContext)

    private val queue get() = com.yinyue.player.domain.play.PlaybackQueue

    override fun seekToNext() { coordinator.nextTrack() }
    override fun seekToPrevious() { coordinator.previousTrack() }
    override fun seekToNextMediaItem() { coordinator.nextTrack() }
    override fun seekToPreviousMediaItem() { coordinator.previousTrack() }
    override fun seekForward() { com.yinyue.player.player.PlayerController.seekForwardMs() }
    override fun seekBack() { com.yinyue.player.player.PlayerController.seekBackMs() }
    override fun setRepeatMode(repeatMode: Int) { coordinator.cyclePlayMode() }
    override fun setShuffleModeEnabled(enabled: Boolean) {
        coordinator.setPlayMode(if (enabled) com.yinyue.domain.play.PlayMode.RANDOM else com.yinyue.domain.play.PlayMode.LIST_LOOP)
    }
    override fun hasNextMediaItem(): Boolean = queue.items.value.size > 1
    override fun hasPreviousMediaItem(): Boolean = queue.items.value.size > 1

    // ── ① 命令可用性放行（车机按钮置灰的根因）──

    override fun isCommandAvailable(command: Int): Boolean =
        super.isCommandAvailable(command) || when (command) {
            Player.COMMAND_SEEK_TO_NEXT,
            Player.COMMAND_SEEK_TO_PREVIOUS,
            Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_MEDIA_ITEM,
            Player.COMMAND_SEEK_FORWARD,
            Player.COMMAND_SEEK_BACK,
            Player.COMMAND_SET_REPEAT_MODE,
            Player.COMMAND_SET_SHUFFLE_MODE,
            -> queue.items.value.isNotEmpty()
            else -> false
        }

    override fun getAvailableCommands(): Player.Commands =
        Player.Commands.Builder()
            .addAll(super.getAvailableCommands())
            .addIf(Player.COMMAND_SEEK_TO_NEXT, queue.items.value.isNotEmpty())
            .addIf(Player.COMMAND_SEEK_TO_PREVIOUS, queue.items.value.isNotEmpty())
            .addIf(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM, queue.items.value.isNotEmpty())
            .addIf(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM, queue.items.value.isNotEmpty())
            .addIf(Player.COMMAND_SEEK_TO_MEDIA_ITEM, queue.items.value.isNotEmpty())
            .addIf(Player.COMMAND_SEEK_FORWARD, queue.items.value.isNotEmpty())
            .addIf(Player.COMMAND_SEEK_BACK, queue.items.value.isNotEmpty())
            .addIf(Player.COMMAND_SET_REPEAT_MODE, queue.items.value.isNotEmpty())
            .addIf(Player.COMMAND_SET_SHUFFLE_MODE, queue.items.value.isNotEmpty())
            .build()

    // ── ② timeline 保持 delegate 真实单窗口（v0.13.46/47 教训，2026-11-01）──
    // 首版曾把 getCurrentTimeline 替换为"虚拟队列 timeline"（车机歌曲列表的多窗口数据源），
    // 引发三连事故：窗口 TIME_UNSET+合成 uid 使 MediaController 端 position/duration 映射崩坏
    // （播放页停 00:00、起播判定全超时 → 大量跳歌）；空 PlaylistTimeline 事件回调里
    // getWindow(0) 越界 → 升级后首次启动主线程闪退一次；uid 快照与 MediaSessionImpl 多通道
    // 缓存的窗口期不一致 → 状态随机停更。对照实验证实后**整体回退**：
    // timeline 永远是 delegate 真实流，position/时长/暂停键全部走原生路径。
    // 车机"歌曲列表"需要 playlist 模式（setMediaItems+replaceMediaItem 动态解析）才能在
    // 协议内正确实现，单独排期改造，不在会话层伪造。

    /** 当前曲元数据兜底补封面（起播路径没传 coverUrl 的旧调用点/续播路径）。 */
    override fun getCurrentMediaItem(): MediaItem? {
        val base = super.getCurrentMediaItem() ?: return null
        val cover = queue.currentCoverUrl.value ?: return base
        if (base.mediaMetadata.artworkUri != null && base.mediaMetadata.artworkUri.toString().isNotBlank()) return base
        return base.buildUpon()
            .setMediaMetadata(
                base.mediaMetadata.buildUpon()
                    .setArtworkUri(android.net.Uri.parse(cover))
                    .build(),
            )
            .build()
    }

    // ── ③ 点击队列项转接（车机列表点哪首播哪首）──

    override fun seekToDefaultPosition(windowIndex: Int) { coordinator.playQueueItemAt(windowIndex) }

    override fun seekTo(windowIndex: Int, positionMs: Long) { coordinator.playQueueItemAt(windowIndex) }

    // ④ 事件不做参数替换（与 ② 同理）：timeline 原样转发即 delegate 真实流，
    //    任何对事件的改写都会破坏 MediaSessionImpl/Controller/compat 三方缓存的 uid 一致性。
    //    v0.13.46 升级闪退（空 PlaylistTimeline 上 getWindow(0) 越界）随虚拟 timeline 一并消失。
}

