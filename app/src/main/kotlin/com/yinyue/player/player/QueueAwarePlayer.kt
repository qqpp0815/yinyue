package com.yinyue.player.player

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import com.yinyue.domain.play.PlayMode
import com.yinyue.player.domain.play.PlaybackCoordinator
import com.yinyue.player.domain.play.PlaybackQueue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 车机会话命令集合（纯函数）：无条件暴露切歌与进度命令，防止车机在空队列时
 * 连接并永久缓存「无 NEXT」快照。
 */
internal fun carSessionCommands(base: Player.Commands): Player.Commands =
    Player.Commands.Builder()
        .addAll(base)
        .add(Player.COMMAND_SEEK_TO_DEFAULT_POSITION)
        .add(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
        .add(Player.COMMAND_SEEK_TO_NEXT)
        .add(Player.COMMAND_SEEK_TO_PREVIOUS)
        .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
        .add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
        .add(Player.COMMAND_SEEK_TO_MEDIA_ITEM)
        .add(Player.COMMAND_SEEK_FORWARD)
        .add(Player.COMMAND_SEEK_BACK)
        .add(Player.COMMAND_SET_REPEAT_MODE)
        .add(Player.COMMAND_SET_SHUFFLE_MODE)
        .build()

/**
 * 车机真实歌单与命令桥接播放器。
 *
 * 将应用侧 [PlaybackQueue] 同步为 ExoPlayer 真实 playlist（其余项为空 URI 占位窗口，
 * 当前项保留真实直链 [pendingLiveUri]），并将上一首/下一首/seek/loop/shuffle
 * 路由到 [PlaybackCoordinator]。
 *
 * 注意：不得覆写 timeline 相关方法（见 QueueAwarePlayerGuardTest）。
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class QueueAwarePlayer(
    delegate: Player,
    private val appContext: Context,
) : ForwardingPlayer(delegate) {

    private val coordinator get() = PlaybackCoordinator.get(appContext)
    private val queue get() = PlaybackQueue

    private val playerListeners = CopyOnWriteArrayList<Player.Listener>()
    private val listenerWrappers = ConcurrentHashMap<Player.Listener, Player.Listener>()
    private val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @Volatile
    private var queueSyncReleased = false

    @Volatile
    private var pendingLiveUri: String? = null

    /** 当前 live 直链所属曲目的身份（媒体元数据），用于拒绝把上一首 live 搬到新歌窗口。 */
    private var pendingLiveTitle: String? = null
    private var pendingLiveArtist: String? = null

    private val rawCommandWatcher = object : Player.Listener {
        override fun onAvailableCommandsChanged(availableCommands: Player.Commands) {
            if (queueSyncReleased) return
            Handler(Looper.getMainLooper()).post {
                if (!queueSyncReleased) notifyAvailableCommandsChanged()
            }
        }
    }

    init {
        wrappedPlayer.addListener(rawCommandWatcher)
        syncScope.launch {
            combine(queue.items, queue.currentIndex) { items, index ->
                if (queueSyncReleased) emptyList<MediaItem>() to index
                else CarPlaylistSync.mediaItems(items) to index
            }.collect { (items, index) ->
                if (queueSyncReleased) return@collect
                syncDelegatePlaylist(items, index)
                notifyAvailableCommandsChanged()
            }
        }
        addListener(
            object : Player.Listener {
                override fun onPositionDiscontinuity(
                    oldPosition: Player.PositionInfo,
                    newPosition: Player.PositionInfo,
                    reason: Int,
                ) {
                    if (reason != Player.DISCONTINUITY_REASON_AUTO_TRANSITION) return
                    val fromUri = oldPosition.mediaItem?.localConfiguration?.uri?.toString()
                    val toUri = newPosition.mediaItem?.localConfiguration?.uri?.toString()
                    if (PlaceholderAdvance.isBlankPlaceholderUri(toUri)) {
                        android.util.Log.i(
                            "YY-CAR",
                            "占位过渡刹车（服务端同进程 pause，防烧穿重入）index=${newPosition.mediaItemIndex}",
                        )
                        pause()
                    }
                    if (PlaceholderAdvance.isPlaceholderAdvance(reason, fromUri, toUri)) {
                        PlayerController.onPlaceholderAdvanceFromService(oldPosition.positionMs)
                    }
                }
            },
        )
    }

    fun releaseQueueSync() {
        queueSyncReleased = true
        wrappedPlayer.removeListener(rawCommandWatcher)
        syncScope.cancel()
        playerListeners.clear()
        listenerWrappers.clear()
    }

    private fun liveUriOf(item: MediaItem?): String? =
        item?.localConfiguration?.uri?.toString()?.takeIf { it.isNotBlank() }

    private fun rememberLiveIdentity(mediaItem: MediaItem) {
        pendingLiveTitle = mediaItem.mediaMetadata.title?.toString()
        pendingLiveArtist = mediaItem.mediaMetadata.artist?.toString()
    }

    private fun clearPendingLive() {
        pendingLiveUri = null
        pendingLiveTitle = null
        pendingLiveArtist = null
    }

    private fun placeholderItem(item: MediaItem): MediaItem =
        item.buildUpon().setUri("").build()

    private fun liveItem(item: MediaItem, uri: String): MediaItem =
        item.buildUpon().setUri(uri).build()

    private fun queueItems(): MutableList<MediaItem> {
        val timeline = currentTimeline
        return (0 until timeline.windowCount).map { index ->
            timeline.getWindow(index, Timeline.Window()).mediaItem
        }.toMutableList()
    }

    private val currentIndex: Int get() = currentMediaItemIndex

    override fun setMediaItem(mediaItem: MediaItem) {
        pendingLiveUri = liveUriOf(mediaItem)
        rememberLiveIdentity(mediaItem)
        wrappedPlayer.setMediaItem(mediaItem)
        syncDelegatePlaylist(CarPlaylistSync.mediaItems(queue.items.value), queue.currentIndex.value)
    }

    override fun setMediaItem(mediaItem: MediaItem, startPositionMs: Long) {
        setMediaItem(mediaItem)
        if (startPositionMs > 0) seekTo(startPositionMs)
    }

    override fun setMediaItems(mediaItems: List<MediaItem>) {
        val live = sessionRoutedLiveItem(mediaItems)
        if (live != null) {
            pendingLiveUri = liveUriOf(live)
            rememberLiveIdentity(live)
            wrappedPlayer.setMediaItem(live)
            syncDelegatePlaylist(CarPlaylistSync.mediaItems(queue.items.value), queue.currentIndex.value)
            return
        }
        syncDelegatePlaylist(mediaItems, 0)
    }

    internal fun sessionRoutedLiveItem(items: List<MediaItem>): MediaItem? =
        items.firstOrNull { liveUriOf(it) != null }

    override fun setMediaItems(mediaItems: List<MediaItem>, resetPosition: Boolean) {
        setMediaItems(mediaItems)
    }

    override fun setMediaItems(mediaItems: List<MediaItem>, startIndex: Int, startPositionMs: Long) {
        setMediaItems(mediaItems)
        if (startIndex != 0) seekTo(startIndex, startPositionMs)
    }

    override fun replaceMediaItem(index: Int, mediaItem: MediaItem) {
        val live = liveUriOf(mediaItem)
        if (live != null) {
            pendingLiveUri = live
            rememberLiveIdentity(mediaItem)
        }
        wrappedPlayer.replaceMediaItem(index, mediaItem)
    }

    override fun replaceMediaItems(fromIndex: Int, toIndex: Int, mediaItems: List<MediaItem>) {
        mediaItems.firstOrNull { liveUriOf(it) != null }?.let {
            pendingLiveUri = liveUriOf(it)
            rememberLiveIdentity(it)
        }
        wrappedPlayer.replaceMediaItems(fromIndex, toIndex, mediaItems)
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
        if (queueSyncReleased) return
        val delegate = wrappedPlayer
        val delegateLiveIndices = (0 until delegate.mediaItemCount)
            .filter { index -> liveUriOf(delegate.getMediaItemAt(index)) != null }
        val targetItem = items.getOrNull(targetIndex)
        if (delegateLiveIndices.count() == 1 && targetItem != null) {
            val oldLiveIndex = delegateLiveIndices.single()
            val liveMedia = delegate.getMediaItemAt(oldLiveIndex)
            val liveTitle = pendingLiveTitle ?: liveMedia.mediaMetadata.title?.toString()
            val liveArtist = pendingLiveArtist ?: liveMedia.mediaMetadata.artist?.toString()
            if (CarPlaylistSync.isStaleLiveIdentity(
                    liveTitle,
                    liveArtist,
                    targetItem.mediaMetadata.title?.toString(),
                    targetItem.mediaMetadata.artist?.toString(),
                )
            ) {
                val liveUri = liveUriOf(liveMedia)
                val foundIndex = if (liveUri != null) {
                    CarPlaylistSync.findLiveQueueIndex(liveTitle, liveArtist, queue.items.value)
                } else {
                    null
                }
                if (liveUri != null && foundIndex != null && foundIndex != oldLiveIndex) {
                    android.util.Log.i(
                        "YY-CAR",
                        "live 窗口跟随队列重排：live=「${liveTitle.orEmpty()}-${liveArtist.orEmpty()}」" +
                            " $oldLiveIndex → $foundIndex（target=$targetIndex）",
                    )
                    if (delegate.mediaItemCount == items.size) {
                        if (oldLiveIndex in items.indices) {
                            delegate.replaceMediaItem(oldLiveIndex, placeholderItem(items[oldLiveIndex]))
                        }
                        if (foundIndex in items.indices) {
                            delegate.replaceMediaItem(foundIndex, liveItem(items[foundIndex], liveUri))
                        }
                        if (delegate.currentMediaItemIndex != targetIndex) {
                            delegate.seekTo(targetIndex.coerceIn(0, maxOf(0, items.lastIndex)), 0)
                        }
                        syncState("reorder", items, targetIndex)
                    } else {
                        setDelegatePlaylist(items, targetIndex, liveIndex = foundIndex)
                    }
                    return
                }
                android.util.Log.i(
                    "YY-CAR",
                    "丢弃旧曲 live 窗口：live=「${liveTitle.orEmpty()}-${liveArtist.orEmpty()}」" +
                        " → target[$targetIndex]=「${targetItem.mediaMetadata.title?.toString().orEmpty()}-" +
                        "${targetItem.mediaMetadata.artist?.toString().orEmpty()}」",
                )
                clearPendingLive()
                runCatching { delegate.pause() }
                runCatching { delegate.stop() }
                setDelegatePlaylist(items, targetIndex)
                return
            }
            syncPlaylistIncrementally(items, targetIndex, oldLiveIndex)
            return
        }
        setDelegatePlaylist(items, targetIndex)
    }

    private fun setDelegatePlaylist(
        items: List<MediaItem>,
        targetIndex: Int,
        liveIndex: Int = targetIndex,
    ) {
        val delegate = wrappedPlayer
        delegate.setMediaItems(
            items.mapIndexed { index, item ->
                if (index == liveIndex && pendingLiveUri != null) {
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
        val liveUri = pendingLiveUri
            ?: oldLiveIndex.takeIf { it in 0 until delegate.mediaItemCount }
                ?.let { liveUriOf(delegate.getMediaItemAt(it)) }
            ?: return setDelegatePlaylist(items, targetIndex)
        val liveIndex = targetIndex
        val desiredCount = items.size
        val currentCount = delegate.mediaItemCount
        repeat(desiredCount - currentCount) { delegate.addMediaItem(MediaItem.fromUri("")) }
        if (desiredCount < currentCount) delegate.removeMediaItems(desiredCount, currentCount)

        // 队列缩容后 oldLiveIndex 可能已被 removeMediaItems 删掉，必须做边界检查防越界崩溃
        if (oldLiveIndex != liveIndex &&
            oldLiveIndex in items.indices &&
            oldLiveIndex < delegate.mediaItemCount &&
            liveUriOf(delegate.getMediaItemAt(oldLiveIndex)) != null
        ) {
            delegate.replaceMediaItem(oldLiveIndex, placeholderItem(items[oldLiveIndex]))
        }
        if (liveIndex in items.indices &&
            liveIndex < delegate.mediaItemCount &&
            liveUriOf(delegate.getMediaItemAt(liveIndex)) != liveUri
        ) {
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

    override fun addListener(listener: Player.Listener) {
        if (!playerListeners.contains(listener)) playerListeners.add(listener)
        val wrapper = listenerWrappers.getOrPut(listener) { CommandRewritingListener(listener) }
        super.addListener(wrapper)
    }

    override fun removeListener(listener: Player.Listener) {
        playerListeners.remove(listener)
        val wrapper = listenerWrappers.remove(listener) ?: listener
        super.removeListener(wrapper)
    }

    private class CommandRewritingListener(
        private val target: Player.Listener,
    ) : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) = target.onEvents(player, events)
        override fun onTimelineChanged(timeline: Timeline, reason: Int) = target.onTimelineChanged(timeline, reason)
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) = target.onMediaItemTransition(mediaItem, reason)
        override fun onTracksChanged(tracks: Tracks) = target.onTracksChanged(tracks)
        override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) = target.onMediaMetadataChanged(mediaMetadata)
        override fun onPlaylistMetadataChanged(mediaMetadata: MediaMetadata) = target.onPlaylistMetadataChanged(mediaMetadata)
        override fun onIsLoadingChanged(isLoading: Boolean) = target.onIsLoadingChanged(isLoading)
        @Deprecated("Deprecated in Java")
        override fun onLoadingChanged(isLoading: Boolean) = target.onLoadingChanged(isLoading)
        override fun onTrackSelectionParametersChanged(parameters: TrackSelectionParameters) =
            target.onTrackSelectionParametersChanged(parameters)
        @Deprecated("Deprecated in Java")
        override fun onPlayerStateChanged(playWhenReady: Boolean, playbackState: Int) =
            target.onPlayerStateChanged(playWhenReady, playbackState)
        override fun onPlaybackStateChanged(playbackState: Int) = target.onPlaybackStateChanged(playbackState)
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) =
            target.onPlayWhenReadyChanged(playWhenReady, reason)
        override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) =
            target.onPlaybackSuppressionReasonChanged(playbackSuppressionReason)
        override fun onIsPlayingChanged(isPlaying: Boolean) = target.onIsPlayingChanged(isPlaying)
        override fun onRepeatModeChanged(repeatMode: Int) = target.onRepeatModeChanged(repeatMode)
        override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) =
            target.onShuffleModeEnabledChanged(shuffleModeEnabled)
        override fun onPlayerError(error: PlaybackException) = target.onPlayerError(error)
        override fun onPlayerErrorChanged(error: PlaybackException?) = target.onPlayerErrorChanged(error)
        @Deprecated("Deprecated in Java")
        override fun onPositionDiscontinuity(reason: Int) = target.onPositionDiscontinuity(reason)
        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) = target.onPositionDiscontinuity(oldPosition, newPosition, reason)
        override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) =
            target.onPlaybackParametersChanged(playbackParameters)
        override fun onSeekBackIncrementChanged(seekBackIncrementMs: Long) =
            target.onSeekBackIncrementChanged(seekBackIncrementMs)
        override fun onSeekForwardIncrementChanged(seekForwardIncrementMs: Long) =
            target.onSeekForwardIncrementChanged(seekForwardIncrementMs)
        override fun onMaxSeekToPreviousPositionChanged(maxSeekToPreviousPositionMs: Long) =
            target.onMaxSeekToPreviousPositionChanged(maxSeekToPreviousPositionMs)
        override fun onAudioSessionIdChanged(audioSessionId: Int) = target.onAudioSessionIdChanged(audioSessionId)
        override fun onAudioAttributesChanged(audioAttributes: AudioAttributes) =
            target.onAudioAttributesChanged(audioAttributes)
        override fun onVolumeChanged(volume: Float) = target.onVolumeChanged(volume)
        override fun onSkipSilenceEnabledChanged(skipSilenceEnabled: Boolean) =
            target.onSkipSilenceEnabledChanged(skipSilenceEnabled)
        override fun onDeviceInfoChanged(deviceInfo: androidx.media3.common.DeviceInfo) =
            target.onDeviceInfoChanged(deviceInfo)
        override fun onDeviceVolumeChanged(volume: Int, muted: Boolean) = target.onDeviceVolumeChanged(volume, muted)
        override fun onVideoSizeChanged(videoSize: VideoSize) = target.onVideoSizeChanged(videoSize)
        override fun onSurfaceSizeChanged(width: Int, height: Int) = target.onSurfaceSizeChanged(width, height)
        override fun onRenderedFirstFrame() = target.onRenderedFirstFrame()
        @Deprecated("Deprecated in Java")
        override fun onCues(cues: List<Cue>) = target.onCues(cues)
        override fun onCues(cueGroup: CueGroup) = target.onCues(cueGroup)
        override fun onMetadata(metadata: androidx.media3.common.Metadata) = target.onMetadata(metadata)
        override fun onAvailableCommandsChanged(availableCommands: Player.Commands) =
            target.onAvailableCommandsChanged(carSessionCommands(availableCommands))
    }

    private fun notifyAvailableCommandsChanged() {
        if (queueSyncReleased) return
        val commands = getAvailableCommands()
        playerListeners.forEach { listener ->
            runCatching { listener.onAvailableCommandsChanged(commands) }
        }
    }

    override fun seekToNext() {
        android.util.Log.i("YY-QUEUE", "seekToNext（会话媒体键/通知栏/车机）")
        coordinator.nextTrack()
    }

    override fun seekToPrevious() {
        android.util.Log.i("YY-QUEUE", "seekToPrevious（会话媒体键/通知栏/车机）")
        coordinator.previousTrack()
    }

    override fun seekToNextMediaItem() { coordinator.nextTrack() }
    override fun seekToPreviousMediaItem() { coordinator.previousTrack() }
    override fun seekForward() { PlayerController.seekForwardMs() }
    override fun seekBack() { PlayerController.seekBackMs() }
    override fun setRepeatMode(repeatMode: Int) { coordinator.cyclePlayMode() }
    override fun setShuffleModeEnabled(enabled: Boolean) {
        coordinator.setPlayMode(if (enabled) PlayMode.RANDOM else PlayMode.LIST_LOOP)
    }

    override fun hasNextMediaItem(): Boolean = queue.items.value.size > 1
    override fun hasPreviousMediaItem(): Boolean = queue.items.value.size > 1

    override fun isCommandAvailable(command: Int): Boolean =
        super.isCommandAvailable(command) || when (command) {
            Player.COMMAND_SEEK_TO_DEFAULT_POSITION,
            Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_NEXT,
            Player.COMMAND_SEEK_TO_PREVIOUS,
            Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_MEDIA_ITEM,
            Player.COMMAND_SEEK_FORWARD,
            Player.COMMAND_SEEK_BACK,
            Player.COMMAND_SET_REPEAT_MODE,
            Player.COMMAND_SET_SHUFFLE_MODE,
            -> true
            else -> false
        }

    override fun getAvailableCommands(): Player.Commands =
        carSessionCommands(super.getAvailableCommands())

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

    private fun isStaleLiveWindow(queueIndex: Int): Boolean {
        val queueItem = queue.items.value.getOrNull(queueIndex) ?: return false
        val delegateItem = wrappedPlayer.mediaItemCount
            .takeIf { queueIndex in 0 until it }
            ?.let { wrappedPlayer.getMediaItemAt(queueIndex) }
            ?: return false
        if (liveUriOf(delegateItem) == null) return false
        val isCurrent = queueIndex == wrappedPlayer.currentMediaItemIndex
        val liveTitle = if (isCurrent) {
            pendingLiveTitle ?: delegateItem.mediaMetadata.title?.toString()
        } else {
            delegateItem.mediaMetadata.title?.toString()
        }
        val liveArtist = if (isCurrent) {
            pendingLiveArtist ?: delegateItem.mediaMetadata.artist?.toString()
        } else {
            delegateItem.mediaMetadata.artist?.toString()
        }
        return CarPlaylistSync.isStaleLiveIdentity(liveTitle, liveArtist, queueItem.title, queueItem.artist)
    }

    private fun dropStaleLiveWindow(preferredIndex: Int) {
        clearPendingLive()
        runCatching { wrappedPlayer.pause() }
        runCatching { wrappedPlayer.stop() }
        val items = CarPlaylistSync.mediaItems(queue.items.value)
        if (items.isEmpty()) return
        val target = preferredIndex.takeIf { it in items.indices } ?: items.lastIndex
        setDelegatePlaylist(items, target)
    }

    override fun seekToDefaultPosition(windowIndex: Int) {
        if (isStaleLiveWindow(windowIndex)) {
            android.util.Log.i("YY-CAR", "car seek default 丢弃旧曲 live 窗口 index=$windowIndex → 应用队列起播")
            dropStaleLiveWindow(windowIndex)
            coordinator.playQueueItemAt(windowIndex)
            return
        }
        if (coordinator.seekWithinQueueItem(windowIndex, 0L)) return
        coordinator.playQueueItemAt(windowIndex)
    }

    override fun seekTo(windowIndex: Int, positionMs: Long) {
        android.util.Log.i("YY-CAR", "car seekTo item=$windowIndex pos=$positionMs")
        if (isStaleLiveWindow(windowIndex)) {
            android.util.Log.i("YY-CAR", "car seek 丢弃旧曲 live 窗口 index=$windowIndex → 应用队列起播")
            dropStaleLiveWindow(windowIndex)
            coordinator.playQueueItemAt(windowIndex)
            return
        }
        if (coordinator.seekWithinQueueItem(windowIndex, positionMs)) return
        coordinator.playQueueItemAt(windowIndex)
    }

    override fun play() {
        val qItems = queue.items.value
        if (qItems.isEmpty() && playbackState == Player.STATE_IDLE) {
            resumeRecentPlayback(appContext)
            return
        }
        val live = wrappedPlayer.currentMediaItem
        val liveIdx = wrappedPlayer.currentMediaItemIndex
        val queueItem = qItems.getOrNull(liveIdx)
        val liveItem = live?.takeIf { liveUriOf(it) != null }
        if (liveItem != null && queueItem != null) {
            val liveTitle = pendingLiveTitle ?: liveItem.mediaMetadata.title?.toString()
            val liveArtist = pendingLiveArtist ?: liveItem.mediaMetadata.artist?.toString()
            if (CarPlaylistSync.isStaleLiveIdentity(liveTitle, liveArtist, queueItem.title, queueItem.artist)) {
                val targetIdx = queue.currentIndex.value
                val liveUri = liveUriOf(liveItem)
                if (liveUri != null && CarPlaylistSync.liveMatchesQueueTarget(
                        liveTitle, liveArtist, qItems, targetIdx,
                    )
                ) {
                    android.util.Log.i(
                        "YY-CAR",
                        "car play 修正 live 窗口漂移（live=「${liveTitle.orEmpty()}-${liveArtist.orEmpty()}」" +
                            " liveIdx=$liveIdx → queue[$targetIdx]）",
                    )
                    val reseated = CarPlaylistSync.mediaItems(qItems).mapIndexed { idx, item ->
                        if (idx == targetIdx) liveItem(item, liveUri) else item
                    }
                    pendingLiveUri = liveUri
                    pendingLiveTitle = liveTitle
                    pendingLiveArtist = liveArtist
                    wrappedPlayer.setMediaItems(reseated)
                    wrappedPlayer.seekTo(targetIdx, 0)
                } else {
                    android.util.Log.i(
                        "YY-CAR",
                        "car play 丢弃旧曲 live 窗口（live=「${liveTitle.orEmpty()}-${liveArtist.orEmpty()}」" +
                            " queue[$liveIdx]=「${queueItem.title}-${queueItem.artist}」）→ 应用队列起播",
                    )
                    dropStaleLiveWindow(liveIdx)
                    coordinator.playQueueItemAt(liveIdx)
                    return
                }
            }
        }
        val currentUri = currentMediaItem?.localConfiguration?.uri?.toString()
        if (qItems.isNotEmpty() && currentUri.isNullOrBlank()) {
            if (pendingLiveUri == null) {
                val targetIdx = liveIdx.takeIf { it in qItems.indices }
                    ?: queue.currentIndex.value.coerceIn(0, qItems.lastIndex)
                android.util.Log.i("YY-CAR", "car play blank window index=$targetIdx")
                coordinator.playQueueItemAt(targetIdx)
                return
            }
        }
        super.play()
    }

    internal fun resetPendingLiveUri() {
        clearPendingLive()
    }
}
