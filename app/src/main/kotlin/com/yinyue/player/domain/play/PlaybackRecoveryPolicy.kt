package com.yinyue.player.domain.play

import com.yinyue.domain.play.AutoSkipGuard
import com.yinyue.player.player.PlayerController

/**
 * 播放恢复、纪元守卫、停滞看门狗、尾部播完与熔断策略（从 PlaybackCoordinator 拆出的纯决策模块）。
 */
internal object PlaybackRecoveryPolicy {

    const val TAIL_DEAD_ZONE_MS = 2_000L
    const val TAIL_STALL_SKIP_MS = 8_000L
    const val SILENT_STALL_RECOVER_MS = 8_000L

    enum class MvRecovery { RETRY, GIVE_UP }

    fun mvStartRetryDecision(retryCount: Int): MvRecovery =
        if (retryCount < 2) MvRecovery.RETRY else MvRecovery.GIVE_UP

    fun mvErrorRetryDecision(retryCount: Int): MvRecovery =
        if (retryCount < 2) MvRecovery.RETRY else MvRecovery.GIVE_UP

    fun parseErrorCountsTowardPlatformReject(errorCode: Int): Boolean =
        errorCode in 3000..3999

    fun shouldSeekWithinCurrentItem(
        mvMode: Boolean,
        currentMusicId: Long,
        currentMvBvid: String?,
        currentIndex: Int,
        targetIndex: Int,
        targetMusicId: Long?,
        targetMvBvid: String?,
    ): Boolean {
        if (currentIndex != targetIndex) return false
        return if (!mvMode) {
            targetMusicId != null && targetMusicId == currentMusicId
        } else {
            targetMvBvid != null && targetMvBvid == currentMvBvid
        }
    }

    fun autoSkipAllowed(
        autoSkipEnabled: Boolean,
        consecutiveAutoSkips: Int,
        autoSkipFailCount: Int,
        queueSize: Int,
    ): Boolean =
        autoSkipEnabled &&
            consecutiveAutoSkips < AutoSkipGuard.MAX_CONSECUTIVE_FAILS &&
            AutoSkipGuard.shouldSkip(autoSkipFailCount, queueSize)

    fun autoSkipAllowedWithLatch(
        autoSkipEnabled: Boolean,
        autoSkipTripped: Boolean,
        consecutiveAutoSkips: Int,
        autoSkipFailCount: Int,
        queueSize: Int,
    ): Boolean =
        !autoSkipTripped &&
            autoSkipAllowed(autoSkipEnabled, consecutiveAutoSkips, autoSkipFailCount, queueSize)

    fun isStalePlayRequest(seq: Int, currentSeq: Int): Boolean = seq != currentSeq

    /**
     * 被时长校验剔除的错版本流是否仍被当成「已收口在线」播着。
     *
     * 剔除后播放器可能仍在出声（静音前的一瞬）或已被暂停但仍是当前 URL：此时
     * `nowPlaying.linksSummary` 若还写着脚本源、`switching=false`，UI 与真实网络冒烟
     * 都会把这条错版本当成正常起播（2026-12-19 冒烟日志实锤）。B 站兜底自身的
     * 标记不在本口径内。
     */
    fun rejectedStreamStillAdvertised(
        liveUrl: String?,
        rejectedUrl: String,
        linksSummary: String?,
    ): Boolean = liveUrl != null && liveUrl == rejectedUrl &&
        linksSummary?.contains("B站") != true

    fun ownStreamHasProgress(isPlaying: Boolean, positionMs: Long): Boolean =
        isPlaying || positionMs > 1_000L

    fun endedDuringSwitchIsRealTail(
        switching: Boolean,
        sameTrack: Boolean,
        blankPlaceholder: Boolean,
        endedPosMs: Long,
        durationMs: Long,
    ): Boolean {
        if (!switching || !sameTrack || blankPlaceholder || durationMs <= 0L) return false
        return endedPosMs >= durationMs * 90 / 100
    }

    fun autoChainSuperseded(expectedToken: Int, currentToken: Int): Boolean =
        expectedToken != currentToken

    fun endedSignalIsStale(emittedEpoch: Int, currentEpoch: Int): Boolean =
        emittedEpoch != currentEpoch

    fun silentStallClockRuns(switching: Boolean, playWhenReady: Boolean): Boolean =
        switching && playWhenReady

    fun silentStallShouldRecover(
        switching: Boolean,
        buffering: Boolean,
        playWhenReady: Boolean,
        stalledMs: Long,
        superseded: Boolean,
        sameTrackInQueue: Boolean,
    ): Boolean =
        switching && !buffering && playWhenReady &&
            stalledMs >= SILENT_STALL_RECOVER_MS && !superseded && sameTrackInQueue

    fun supersededByNewerRequest(
        myEpoch: Int,
        controllerEpoch: Int = PlayerController.lastStartEpoch,
    ): Boolean = controllerEpoch > myEpoch

    /** 联合判定：起播纪元被取代，或用户 seek 接管了当前曲的后台解析 */
    fun chainSupersededByPlayOrSeek(
        myEpoch: Int,
        mySeekSeq: Int,
        controllerEpoch: Int = PlayerController.lastStartEpoch,
        controllerSeekSeq: Int = PlayerController.seekTakeoverSeq,
    ): Boolean = controllerEpoch > myEpoch || controllerSeekSeq != mySeekSeq

    fun adoptOwnStartEpoch(
        localEpoch: Int,
        controllerEpoch: Int = PlayerController.lastStartEpoch,
    ): Int = maxOf(localEpoch, controllerEpoch)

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

    fun tailDeadZoneBase(actualDurationMs: Long, declaredDurationMs: Long): Long =
        if (actualDurationMs > 0L) actualDurationMs else declaredDurationMs
}
