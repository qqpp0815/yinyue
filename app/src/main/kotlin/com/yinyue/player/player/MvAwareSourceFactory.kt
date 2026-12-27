package com.yinyue.player.player

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.source.ClippingMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MediaSourceFactory
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.datasource.DataSource

/**
 * MV 双流与占位媒体源工厂：
 * - 空 URI 占位项路由到 [BlankPlaceholderMediaSource]（不打开任何数据源，保留车机列表元数据）
 * - 带 `videoUrl` 的 MV 项合并 audio + video 双流
 * - `.m4s` 流按声明时长 +2s 裁剪，避免 B 站 DASH 分片头报错导致卡死
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class MvAwareSourceFactory(
    private val delegate: DefaultMediaSourceFactory,
    private val cacheFactory: DataSource.Factory,
) : MediaSourceFactory {

    override fun createMediaSource(mediaItem: MediaItem): MediaSource {
        val videoUrl = mediaItem.requestMetadata.extras?.getString(EXTRA_VIDEO_URL).takeUnless { it.isNullOrEmpty() }
        val durationMs = mediaItem.requestMetadata.extras?.getLong(EXTRA_DURATION_MS, 0L) ?: 0L
        val url = mediaItem.localConfiguration?.uri?.toString().orEmpty()
        if (PlaceholderAdvance.isBlankPlaceholderUri(url)) {
            return BlankPlaceholderMediaSource(mediaItem)
        }
        val base: MediaSource = if (videoUrl == null) {
            delegate.createMediaSource(mediaItem)
        } else {
            val audio = delegate.createMediaSource(
                mediaItem.buildUpon().setMimeType(androidx.media3.common.MimeTypes.AUDIO_MP4).build(),
            )
            val video = ProgressiveMediaSource.Factory(cacheFactory)
                .createMediaSource(
                    MediaItem.Builder()
                        .setUri(videoUrl)
                        .apply {
                            if (videoUrl.contains(".m4s")) setMimeType(androidx.media3.common.MimeTypes.VIDEO_MP4)
                        }
                        .build(),
                )
            MergingMediaSource(audio, video)
        }
        return if (durationMs > 0 && needsDurationClip(url)) {
            ClippingMediaSource(base, 0L, durationMs * 1000L + 2_000L)
        } else {
            base
        }
    }

    override fun setDrmSessionManagerProvider(
        drmSessionManagerProvider: androidx.media3.exoplayer.drm.DrmSessionManagerProvider,
    ): MediaSourceFactory =
        apply { delegate.setDrmSessionManagerProvider(drmSessionManagerProvider) }

    override fun setLoadErrorHandlingPolicy(
        loadErrorHandlingPolicy: androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy,
    ): MediaSourceFactory =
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
