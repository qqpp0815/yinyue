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

    /**
     * 旧 live 窗口是否属于“另一首歌”：live 项带有曲目身份（标题/歌手）且与目标队列项不一致。
     * 无元数据（空标题+空歌手）的 live 项视为旧版/测试合成流，保持兼容不判 stale。
     */
    fun isStaleLiveIdentity(
        liveTitle: String?,
        liveArtist: String?,
        targetTitle: String?,
        targetArtist: String?,
    ): Boolean {
        if (liveTitle.isNullOrBlank() && liveArtist.isNullOrBlank()) return false
        if (targetTitle.isNullOrBlank() && targetArtist.isNullOrBlank()) return false
        return liveTitle.orEmpty() != targetTitle.orEmpty() ||
            liveArtist.orEmpty() != targetArtist.orEmpty()
    }

    /**
     * live 窗口身份是否匹配队列目标项（用于识别“live 窗口下标漂移”而非旧曲残留）：
     * 占位项自动推进可能把 delegate 当前下标推到下一占位，而 live 元数据仍是用户
     * 刚要播的那一首；此时应把 live 搬回目标窗口，不能按 stale 丢掉并改播下一首。
     */
    fun liveMatchesQueueTarget(
        liveTitle: String?,
        liveArtist: String?,
        items: List<PlaybackQueue.Item>,
        targetIndex: Int,
    ): Boolean {
        val item = items.getOrNull(targetIndex) ?: return false
        val (targetTitle, targetArtist) = when (item) {
            is PlaybackQueue.Item.Audio -> item.title to item.artist
            is PlaybackQueue.Item.Mv -> item.title to item.artist
        }
        return !isStaleLiveIdentity(liveTitle, liveArtist, targetTitle, targetArtist)
    }

    /**
     * 在目标队列里寻找 live 曲目对应的真实下标（用于队列重排时 live 窗口跟随）。
     * 返回 null 表示目标队列里没有这首歌（旧曲残留，应丢弃 live）。
     */
    fun findLiveQueueIndex(
        liveTitle: String?,
        liveArtist: String?,
        items: List<PlaybackQueue.Item>,
    ): Int? {
        if (liveTitle.isNullOrBlank() && liveArtist.isNullOrBlank()) return null
        return items.indexOfFirst { item ->
            val (title, artist) = when (item) {
                is PlaybackQueue.Item.Audio -> item.title to item.artist
                is PlaybackQueue.Item.Mv -> item.title to item.artist
            }
            !isStaleLiveIdentity(liveTitle, liveArtist, title, artist)
        }.takeIf { it >= 0 }
    }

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
