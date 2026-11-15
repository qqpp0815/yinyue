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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class PlaybackService : MediaSessionService() {

    private var mediaSession: MediaSession? = null

    override fun onCreate() {
        super.onCreate()
        val cacheFactory = com.yinyue.player.player.cache.MusicCache.cacheDataSourceFactory(this)
        val player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(MvAwareSourceFactory(androidx.media3.exoplayer.source.DefaultMediaSourceFactory(cacheFactory), cacheFactory))
            .setLoadControl(
                androidx.media3.exoplayer.DefaultLoadControl.Builder()
                    .setBufferDurationsMs(
                        5_000,
                        30_000,
                        1_500,
                        3_000,
                    )
                    .build(),
            )
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                true,
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        player.repeatMode = Player.REPEAT_MODE_OFF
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
                            if (videoUrl.contains(".m4s")) setMimeType(androidx.media3.common.MimeTypes.VIDEO_MP4)
                        }
                        .build(),
                )
            androidx.media3.exoplayer.source.MergingMediaSource(audio, video)
        }
        return if (durationMs > 0 && needsDurationClip(url)) {
            androidx.media3.exoplayer.source.ClippingMediaSource(base, 0L, durationMs * 1000L + 2_000L)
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

    override fun getSupportedTypes(): IntArray = delegate.supportedTypes + C.CONTENT_TYPE_OTHER

    companion object {
        const val EXTRA_VIDEO_URL = "videoUrl"
        const val EXTRA_DURATION_MS = "durationMs"

        fun needsDurationClip(url: String): Boolean = url.contains(".m4s")
    }
}

data class MvPlaybackRequest(
    val videoUrl: String?,
    val durationMs: Long?,
) {
    fun toMap(): Map<String, String> = buildMap {
        videoUrl?.let { put(MvAwareSourceFactory.EXTRA_VIDEO_URL, it) }
        durationMs?.takeIf { it > 0 }?.let { put(MvAwareSourceFactory.EXTRA_DURATION_MS, it.toString()) }
    }

    fun toExtras(): android.os.Bundle {
        val bundle = android.os.Bundle()
        videoUrl?.let { bundle.putString(MvAwareSourceFactory.EXTRA_VIDEO_URL, it) }
        durationMs?.takeIf { it > 0 }?.let { bundle.putLong(MvAwareSourceFactory.EXTRA_DURATION_MS, it) }
        return bundle
    }

    companion object {
        fun fromMap(map: Map<String, String>): MvPlaybackRequest? {
            val videoUrl = map[MvAwareSourceFactory.EXTRA_VIDEO_URL]?.takeIf { it.isNotBlank() }
            val durationMs = map[MvAwareSourceFactory.EXTRA_DURATION_MS]?.toLongOrNull()
            return if (videoUrl == null && durationMs == null) null else MvPlaybackRequest(videoUrl, durationMs)
        }
    }
}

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

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class QueueAwarePlayer(
    delegate: Player,
    private val appContext: android.content.Context,
) : androidx.media3.common.ForwardingPlayer(delegate) {

    private val coordinator get() = com.yinyue.player.domain.play.PlaybackCoordinator.get(appContext)
    private val queue get() = com.yinyue.player.domain.play.PlaybackQueue
    private val suppressQueueSync = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile
    private var queueSyncReleased = false

    /**
     * 最近一次 playUrl 设置的真实直链 URI（"live URI"的唯一权威，2026-11-15）。
     * 旧实现：切歌时 syncPlaylistIncrementally 把 delegate 里**旧 live 项的 URI** 搬运给
     * 新 target 项——playUrl(新歌直链) 的 setMediaItem 刚建立就被队列同步用**上一首的
     * 直链**覆盖 → 播放器继续播上一首的流（用户实测"界面如愿、听到山水之间"）。
     * 旧路径（replaceMediaItem 透传）不触发队列同步所以从未暴露；改为 setMediaItem
     * （循环修复）后触发同步才暴露。live URI 一律以这里为准。
     */
    @Volatile
    private var pendingLiveUri: String? = null

    init {
        CoroutineScope(Dispatchers.Main).launch {
            combine(queue.items, queue.currentIndex) { items, index ->
                if (queueSyncReleased) emptyList<MediaItem>() to index
                else CarPlaylistSync.mediaItems(items) to index
            }
                .collect { (items, index) -> syncDelegatePlaylist(items, index) }
        }
    }

    fun releaseQueueSync() {
        queueSyncReleased = true
    }

    private fun liveUriOf(item: MediaItem?): String? =
        item?.localConfiguration?.uri?.toString()?.takeIf { it.isNotBlank() }

    private fun placeholderItem(item: MediaItem): MediaItem =
        item.buildUpon().setUri("").build()

    private fun liveItem(item: MediaItem): MediaItem =
        item.buildUpon().setUri(liveUriOf(item).orEmpty()).build()

    private fun liveItem(item: MediaItem, uri: String): MediaItem =
        item.buildUpon().setUri(uri).build()

    private fun queueItems(): MutableList<MediaItem> {
        val timeline = currentTimeline
        return (0 until timeline.windowCount).map { index ->
            timeline.getWindow(index, Timeline.Window()).mediaItem
        }.toMutableList()
    }

    private fun queueItemsMutable(): MutableList<MediaItem> = queueItems()

    private val currentIndex: Int get() = currentMediaItemIndex

    override fun setMediaItem(mediaItem: MediaItem) {
        // live URI 权威更新：playUrl 设置的真实直链，供队列同步搬运（不得用旧 live 项的 URI）
        pendingLiveUri = liveUriOf(mediaItem)
        wrappedPlayer.setMediaItem(mediaItem)
        // 不在此处 syncDelegatePlaylist（2026-11-15 修"切歌播回上一首"）：
        // wrappedPlayer 刚设置的直链 item 是权威状态；主动同步会与 wrappedPlayer 状态
        // 竞争——sync 读到的应用队列快照（CarPlaylistSync 占位/数量）可能滞后，
        // 全量重建会把刚设置的直链覆盖为 blank 占位 → blank 窗口 → play() 的
        // blank 检测触发 playQueueItemAt → 新起播链 → 无限循环（用户实测 100% 复现）。
        // 队列变化由 init 的 combine collect 触发同步（live URI 用 pendingLiveUri）。
    }

    override fun setMediaItem(mediaItem: MediaItem, startPositionMs: Long) {
        setMediaItem(mediaItem)
        if (startPositionMs > 0) seekTo(startPositionMs)
    }

    override fun setMediaItems(mediaItems: List<MediaItem>) {
        syncDelegatePlaylist(mediaItems, 0)
    }

    override fun setMediaItems(mediaItems: List<MediaItem>, resetPosition: Boolean) {
        setMediaItems(mediaItems)
    }

    override fun setMediaItems(mediaItems: List<MediaItem>, startIndex: Int, startPositionMs: Long) {
        setMediaItems(mediaItems)
        if (startIndex != 0) seekTo(startIndex, startPositionMs)
    }

    override fun addMediaItem(mediaItem: MediaItem) {
        val items = queueItems()
        items.add(mediaItem)
        syncDelegatePlaylist(items, currentIndex)
    }

    override fun addMediaItem(index: Int, mediaItem: MediaItem) {
        val items = queueItems()
        items.add(index.coerceAtMost(items.size), mediaItem)
        syncDelegatePlaylist(items, currentIndex)
    }

    override fun addMediaItems(mediaItems: List<MediaItem>) {
        val items = queueItems()
        items.addAll(mediaItems)
        syncDelegatePlaylist(items, currentIndex)
    }

    override fun addMediaItems(index: Int, mediaItems: List<MediaItem>) {
        val items = queueItems()
        items.addAll(index.coerceAtMost(items.size), mediaItems)
        syncDelegatePlaylist(items, currentIndex)
    }

    override fun removeMediaItem(index: Int) {
        val items = queueItems()
        if (index in items.indices) items.removeAt(index)
        syncDelegatePlaylist(items, currentIndex)
    }

    override fun removeMediaItems(fromIndex: Int, toIndex: Int) {
        val items = queueItems()
        if (fromIndex < toIndex) items.subList(fromIndex.coerceAtLeast(0), toIndex.coerceAtMost(items.size)).clear()
        syncDelegatePlaylist(items, currentIndex)
    }

    override fun moveMediaItem(fromIndex: Int, toIndex: Int) {
        val items = queueItems()
        if (fromIndex !in items.indices) return
        val item = items.removeAt(fromIndex)
        items.add(toIndex.coerceIn(0, items.size), item)
        syncDelegatePlaylist(items, currentIndex)
    }

    override fun moveMediaItems(fromIndex: Int, toIndex: Int, newIndex: Int) {
        val items = queueItems()
        if (fromIndex < toIndex && fromIndex in items.indices) {
            val moved = items.subList(fromIndex, toIndex.coerceAtMost(items.size)).toList()
            items.subList(fromIndex, toIndex.coerceAtMost(items.size)).clear()
            items.addAll(newIndex.coerceIn(0, items.size), moved)
        }
        syncDelegatePlaylist(items, currentIndex)
    }

    private fun syncDelegatePlaylist(items: List<MediaItem>, targetIndex: Int) {
        val delegate = wrappedPlayer
        val delegateLiveIndices = (0 until delegate.mediaItemCount)
            .filter { index -> liveUriOf(delegate.getMediaItemAt(index)) != null }
        if (delegateLiveIndices.count() != 1 || targetIndex !in items.indices) {
            setDelegatePlaylist(items, targetIndex)
            return
        }
        syncPlaylistIncrementally(items, targetIndex, delegateLiveIndices.single())
    }

    private fun setDelegatePlaylist(items: List<MediaItem>, targetIndex: Int) {
        val delegate = wrappedPlayer
        // 全量重建：targetIndex 项填 pendingLiveUri（playUrl 刚设置的真实直链），
        // 其余占位——旧实现用 items 自带 URI（CarPlaylistSync 占位为空），
        // 重建后全部空 URI，播放器播不了；更早的 live URI 搬运会把上一首直链带过来
        delegate.setMediaItems(
            items.mapIndexed { index, item ->
                if (index == targetIndex && pendingLiveUri != null) {
                    liveItem(item, pendingLiveUri!!)
                } else {
                    placeholderItem(item)
                }
            },
        )
        delegate.seekTo(targetIndex.coerceIn(0, maxOf(0, items.lastIndex)), 0)
        syncState("set", items, targetIndex)
    }

    private fun syncPlaylistIncrementally(
        items: List<MediaItem>,
        targetIndex: Int,
        oldLiveIndex: Int,
    ) {
        val delegate = wrappedPlayer
        // live URI 权威：playUrl 刚设置的直链（pendingLiveUri）；旧实现从旧 live 项读，
        // 切歌时把上一首的直链搬运给新歌的占位项 → 播错流（2026-11-15 用户实测）
        val liveUri = pendingLiveUri
            ?: liveUriOf(delegate.getMediaItemAt(oldLiveIndex)).orEmpty()
        val liveIndex = targetIndex
        val desiredCount = items.size
        val currentCount = delegate.mediaItemCount
        repeat(desiredCount - currentCount) { delegate.addMediaItem(MediaItem.fromUri("")) }
        if (desiredCount < currentCount) delegate.removeMediaItems(desiredCount, currentCount)

        if (oldLiveIndex != liveIndex && liveUriOf(delegate.getMediaItemAt(oldLiveIndex)) != null) {
            delegate.replaceMediaItem(oldLiveIndex, placeholderItem(items[oldLiveIndex]))
        }
        if (liveUriOf(delegate.getMediaItemAt(liveIndex)) != liveUri) {
            delegate.replaceMediaItem(liveIndex, liveItem(items[liveIndex], liveUri))
        }
        if (delegate.currentMediaItemIndex != targetIndex) delegate.seekTo(targetIndex, 0)
        syncState("incremental", items, targetIndex)
    }

    private fun syncState(operation: String, items: List<MediaItem>, targetIndex: Int) {
        val delegate = wrappedPlayer
        val uris = (0 until delegate.mediaItemCount).joinToString(",") { index ->
            liveUriOf(delegate.getMediaItemAt(index))?.substringAfterLast('/') ?: "<blank>"
        }
        android.util.Log.i(
            "YY-CAR",
            "syncState op=$operation size=${delegate.mediaItemCount} index=${delegate.currentMediaItemIndex} " +
                "target=$targetIndex live=${items.count { liveUriOf(it) != null }} uris=[$uris] " +
                "pwr=${delegate.playWhenReady} suppress=${delegate.playbackSuppressionReason}",
        )
    }

    override fun seekToNext() { coordinator.nextTrack() }
    override fun seekToPrevious() { coordinator.previousTrack() }
    override fun seekToNextMediaItem() { coordinator.nextTrack() }
    override fun seekToPreviousMediaItem() { coordinator.previousTrack() }
    override fun seekForward() { PlayerController.seekForwardMs() }
    override fun seekBack() { PlayerController.seekBackMs() }
    override fun setRepeatMode(repeatMode: Int) { coordinator.cyclePlayMode() }
    override fun setShuffleModeEnabled(enabled: Boolean) {
        coordinator.setPlayMode(if (enabled) com.yinyue.domain.play.PlayMode.RANDOM else com.yinyue.domain.play.PlayMode.LIST_LOOP)
    }
    override fun hasNextMediaItem(): Boolean = queue.items.value.size > 1
    override fun hasPreviousMediaItem(): Boolean = queue.items.value.size > 1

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

    override fun seekToDefaultPosition(windowIndex: Int) { coordinator.playQueueItemAt(windowIndex) }

    override fun seekTo(windowIndex: Int, positionMs: Long) {
        android.util.Log.i("YY-CAR", "car seekTo item=$windowIndex pos=$positionMs")
        coordinator.playQueueItemAt(windowIndex)
    }

    override fun play() {
        val currentUri = currentMediaItem?.localConfiguration?.uri?.toString()
        if (queue.items.value.isNotEmpty() && currentUri.isNullOrBlank()) {
            // blank 窗口两种来源（2026-11-15）：
            // ① 用户点了占位项（未起播过）→ 需要触发起播链；
            // ② playUrl 已设置真实直链（pendingLiveUri 非空）→ 起播链进行中，blank 只是
            //    队列同步的瞬态——此时再触发 playQueueItemAt 会形成
            //    "blank → 起播链 → sync blank → blank → …" 无限循环（用户实测 100% 复现）。
            if (pendingLiveUri == null) {
                android.util.Log.i("YY-CAR", "car play blank window index=${currentMediaItemIndex}")
                coordinator.playQueueItemAt(currentMediaItemIndex)
                return
            }
        }
        super.play()
    }
}
