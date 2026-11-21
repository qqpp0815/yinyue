package com.yinyue.player.player

import androidx.media3.common.MediaItem
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.source.BaseMediaSource
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SilenceMediaSource
import androidx.media3.exoplayer.source.SinglePeriodTimeline
import androidx.media3.exoplayer.upstream.Allocator

/**
 * 空 URI 占位项的"静音占位源"（根因⑧，2026-11-21 冒烟第 16 项 K·空 URL 守卫）。
 *
 * 占位项必须在 delegate 时间线里（车机播放列表显示，QueueAwarePlayerGuardTest 钉死
 * 合成 timeline 禁令），但绝不能被当作媒体打开：空 URI 经 ProgressiveMediaSource →
 * CacheDataSource（未命中）→ DefaultDataSource（无 scheme → 本地文件分支）→
 * FileDataSource.openLocalFile("") → ENOENT，在当前曲流尾（预加载"下一项"时）
 * 稳定触发，被「IO错误@尾部→自动下一首」自愈掩盖。
 *
 * 本源是空 URI 的**系统性防线**：所有 MediaItem 都经 MvAwareSourceFactory 创建，
 * 空 URI 一律路由到这里——
 * ① getMediaItem() 返回真实占位 MediaItem（标题/歌手元数据保留，车机列表不回归；
 *    与 SilenceMediaSource 直接使用的关键差异：后者时间线只报自身 MEDIA_ID 空元数据项）；
 * ② MediaPeriod 委托 SilenceMediaSource 输出静音，**不打开任何数据源**，
 *    空 URI 永远到不了 FileDataSource；
 * ③ 时长 [PlaceholderAdvance.PLACEHOLDER_SILENCE_DURATION_US]（10ms）：正常路径下
 *    曲尾过渡（live→blank，AUTO discontinuity）被 PlayerController 拦截为"曲目播完"
 *    立即切歌；若该链路失效，快速烧穿到 ENDED 走既有续播链兜底。
 *
 * 委托说明：SilenceMediaSource 为 final 不可继承，其自身时间线只报 MEDIA_ID 占位项，
 * 故采用 BaseMediaSource + 静音期委托的组合，而非直接换用。
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class BlankPlaceholderMediaSource(mediaItem: MediaItem) : BaseMediaSource() {

    private var item: MediaItem = mediaItem

    /** 静音期：占位项被预加载/播放时输出静音，不打开任何数据源（防线本体） */
    private val silence: SilenceMediaSource =
        SilenceMediaSource.Factory().setDurationUs(PlaceholderAdvance.PLACEHOLDER_SILENCE_DURATION_US).createMediaSource()

    override fun getMediaItem(): MediaItem = item

    /**
     * 仅当新项仍是空占位（URI 仍为 blank）才允许原地更新，与 ProgressiveMediaSource 的
     * 「URI 相等才接受」语义同口径。关键教训（2026-11-21 装机实测）：若无条件返回 true，
     * playUrl 的 replaceMediaItem(blank→live 直链) 会被 media3 当作"可原地更新"——
     * 只换 MediaItem **不换 MediaSource**，播放器继续播 10ms 静音（时间线显示真 URL、
     * duration=10ms → READY→200ms 内 ENDED → 自动下一首死循环）。返回 false 时 media3
     * 回退全量 setMediaItems 重建真源——即旧 ProgressiveMediaSource 占位源的既有路径。
     */
    override fun canUpdateMediaItem(mediaItem: MediaItem): Boolean =
        PlaceholderAdvance.isBlankPlaceholderUri(mediaItem.localConfiguration?.uri?.toString())

    override fun updateMediaItem(mediaItem: MediaItem) {
        item = mediaItem
    }

    override fun prepareSourceInternal(mediaTransferListener: TransferListener?) {
        // 与 SilenceMediaSource.prepareSourceInternal 同形：单 period、seekable、非动态/直播；
        // mediaItem 必须是真实占位项（时间线窗口的标题/歌手元数据由此而来）
        refreshSourceInfo(
            SinglePeriodTimeline(
                PlaceholderAdvance.PLACEHOLDER_SILENCE_DURATION_US,
                /* isSeekable = */ true,
                /* isDynamic = */ false,
                /* isLive = */ false,
                /* manifest = */ null,
                /* mediaItem = */ getMediaItem(),
            ),
        )
    }

    override fun createPeriod(
        id: MediaSource.MediaPeriodId,
        allocator: Allocator,
        startPositionUs: Long,
    ): MediaPeriod = silence.createPeriod(id, allocator, startPositionUs)

    override fun releasePeriod(mediaPeriod: MediaPeriod) {
        silence.releasePeriod(mediaPeriod)
    }

    override fun maybeThrowSourceInfoRefreshError() = Unit

    override fun releaseSourceInternal() = Unit
}
