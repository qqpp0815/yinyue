package com.yinyue.player.player

import androidx.media3.common.MediaItem
import com.yinyue.player.domain.play.PlaybackQueue

internal object CarPlaylistSync {

    data class SyncDecision(
        val liveIndex: Int,
        val livePositionMs: Long,
    )

    fun decideLiveWindow(
        itemCount: Int,
        requestIndex: Int,
        currentIndex: Int,
        hasCurrentUri: Boolean,
        currentPositionMs: Long,
    ): SyncDecision? {
        if (itemCount == 0 || !hasCurrentUri) return null
        val liveIndex = currentIndex.takeIf { it in 0 until itemCount } ?: requestIndex
        val positionMs = currentPositionMs.takeIf { it > 0L } ?: 0L
        return SyncDecision(liveIndex, positionMs)
    }

    fun mediaItems(items: List<PlaybackQueue.Item>): List<MediaItem> = items.mapIndexed { index, item ->
        when (item) {
            is PlaybackQueue.Item.Audio -> audioPlaceholder(item)
            is PlaybackQueue.Item.Mv -> mvPlaceholder(item, index == currentIndex())
        }
    }

    fun mediaItem(item: PlaybackQueue.Item, isActive: Boolean): MediaItem = when (item) {
        is PlaybackQueue.Item.Audio -> audioPlaceholder(item)
        is PlaybackQueue.Item.Mv -> mvPlaceholder(item, isActive)
    }

    fun currentIndex(): Int = com.yinyue.player.domain.play.PlaybackQueue.currentIndex.value

    fun replacePlaceholder(
        actualHasMedia: Boolean,
        expectedHasMedia: Boolean,
    ): Boolean = !actualHasMedia && expectedHasMedia

    private fun audioPlaceholder(item: PlaybackQueue.Item.Audio): MediaItem {
        val metadata = androidx.media3.common.MediaMetadata.Builder()
            .setTitle(item.title)
            .setArtist(item.artist)
            .build()
        return MediaItem.Builder().setUri("").setMediaMetadata(metadata).build()
    }

    private fun mvPlaceholder(
        item: PlaybackQueue.Item.Mv,
        isActive: Boolean,
    ): MediaItem {
        val builder = androidx.media3.common.MediaMetadata.Builder()
            .setTitle(item.title)
            .setArtist(item.artist)
        return MediaItem.Builder().setUri("").setMediaMetadata(builder.build()).build()
    }
}
