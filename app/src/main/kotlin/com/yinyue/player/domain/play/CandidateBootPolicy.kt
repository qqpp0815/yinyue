package com.yinyue.player.domain.play

import com.yinyue.player.data.db.entity.AudioLink
import com.yinyue.player.player.PlayerUiState

/**
 * 起播编排、预算、候选排序与兜底门禁策略（从 PlaybackCoordinator 拆出的纯决策模块）。
 */
internal object CandidateBootPolicy {

    const val AWAIT_START_TIMEOUT_MS = 2_500L
    const val FALLBACK_START_TIMEOUT_MS = 2_500L
    const val FALLBACK_START_GRACE_MS = 2_000L
    const val STARVATION_SLOW_BUDGET_MS = 2_000L
    const val INFLIGHT_SETTLE_MS = 15_500L
    const val EXPIRED_RESCUE_MAX = 4
    const val METADATA_SEARCH_WAIT_MS = 4_000L
    const val MIN_METADATA_SEARCH_WAIT_MS = 800L
    const val ENGINE_WAIT_BOUNDED_MS = 2_500L
    const val AWAIT_POLL_MS = 50L
    const val FAST_RACE_BUDGET_MS = 1_900L
    const val SLOW_RESOLVE_BUDGET_MS = 6_000L
    const val SLOW_AWAIT_START_MS = 6_000L
    const val TOTAL_BOOT_BUDGET_MS = 4_500L
    const val FAST_RACE_MAX_MS = 2_000L
    const val MIN_BOOT_AWAIT_MS = 800L
    const val MIN_SLOW_BUDGET_MS = 800L
    const val MIN_FALLBACK_ROUNDS = 2
    const val MAX_REMOTE_ATTEMPTS = 8
    const val MAX_COVER_ATTEMPTS = 3
    const val MAX_EXPIRED_RETRY = 3

    /**
     * 预热模式慢轮的最大轮次（2026-12-21 真机日志实锤）。
     *
     * 预热命中时每轮只取「首条可播」试一条（试过即记入 tried 自然收敛），而不是旧口径
     * 「一轮里串行试完全部可播链」。旧上限 3 轮在《起风了》现场不够：慢轮要先剔
     * kw 311s + kg 65s 两条坏链才拿到 257s 正确源，3 轮已是临界；池子更大时会被截断。
     * 预热结果已在内存里，多几轮几乎零成本（每轮毫秒级），故放宽到 [WARM_SLOW_MAX_ROUNDS]。
     */
    const val WARM_SLOW_MAX_ROUNDS = 8

    /**
     * 预热慢轮的「原唱层」有界等待（2026-12-21 真机日志实锤）。
     *
     * 《相见恨晚》两次播放音源不同、第一次不是原唱：竞速冠军挑选已按 [pickRaceChampion]
     * 原唱优先，但竞速命中流被时长剔除后转慢轮，慢轮首条可播只看「谁先可播」不看
     * originTag → 非原唱短版本（229s，恰好落在错误基准 232s±5s）抢先接播。
     * 这里给原唱层一个短宽限：先在 originTag>0 的原唱候选里取首条可播，拿不到再
     * 回退全量池（宁快不慢的旧语义保底，不新增恢复路径）。
     */
    const val ORIGINAL_TIER_WAIT_MS = 600L

    /** 预热慢轮池的原唱层：仅 `originTag > 0`（ORIGINAL）；空池时由调用方回退全量 */
    fun originalTierPool(pool: List<AudioLink>): List<AudioLink> =
        pool.filter { it.originTag > 0 }

    /** 慢轮轮次上限：预热模式取 [WARM_SLOW_MAX_ROUNDS]，否则维持旧口径 3 轮 */
    fun slowRoundLimit(warmMode: Boolean): Int = if (warmMode) WARM_SLOW_MAX_ROUNDS else 3

    fun remainingBootMs(deadlineAt: Long, nowMs: Long = System.currentTimeMillis()): Long =
        deadlineAt - nowMs

    fun budgetWithin(
        deadlineAt: Long,
        idealMs: Long,
        minMs: Long,
        nowMs: Long = System.currentTimeMillis(),
    ): Long? {
        val remaining = remainingBootMs(deadlineAt, nowMs)
        if (remaining < minMs) return null
        return minOf(idealMs, remaining)
    }

    fun slowStartGraceMs(deadlineAt: Long, nowMs: Long): Long =
        minOf(deadlineAt - nowMs, 1_500L).coerceAtLeast(0L)

    fun slowAttemptDeadlineAt(nowMs: Long): Long = nowMs + AWAIT_START_TIMEOUT_MS

    fun winnerStartDeadline(globalDeadlineAt: Long, nowMs: Long): Long =
        maxOf(globalDeadlineAt, slowAttemptDeadlineAt(nowMs))

    fun starvationSlowRoundAllowed(round: Int, attemptedAnyScript: Boolean): Boolean =
        round == 0 && attemptedAnyScript

    fun grantSlowStartGrace(state: PlayerUiState, epoch: Int): Boolean =
        state.epoch == epoch && state.buffering && !state.isPlaying

    fun fallbackGateDecision(
        autoSwitch: Boolean,
        hasScript: Boolean,
        noCandidatesLeft: Boolean,
        slowRoundsRun: Int,
        starvedButAttempted: Boolean = false,
    ): Boolean =
        !autoSwitch || !hasScript || noCandidatesLeft ||
            slowRoundsRun >= MIN_FALLBACK_ROUNDS || starvedButAttempted

    fun noRetryableCandidates(candidates: List<AudioLink>, tried: Set<Long>): Boolean =
        tried.isEmpty() || candidates.all { it.id in tried }

    /**
     * 在途收尾彻底失败后，是否还有「未试且仍可重试」的候选（在途解析或可用缓存）。
     *
     * 2026-12-20 真机日志《落日微醺》实锤：慢轮#1 跑完 0 可播、慢轮#2 因预算饥饿被跳过
     * （slowRoundsRun=1 <2）→ 在途收尾又等 15.5s 直到全部脚本解析 20s 超时仍 0 可播。
     * 旧门禁仍按 slowRoundsRun<2 拦掉 B站兜底 → `全部候选失败` → 2s 抖动重试死循环。
     * 收尾后已无任何可重试候选时，等价于「候选耗尽」，应放行兜底门禁。
     */
    fun retryableCandidatesLeft(
        candidates: List<AudioLink>,
        tried: Set<Long>,
        canRetry: (AudioLink) -> Boolean,
    ): Boolean = candidates.any { it.id !in tried && canRetry(it) }

    fun runnerUpAttempts(
        ranked: List<SourceResolution.Attempt>,
        tried: Set<Long>,
    ): List<SourceResolution.Attempt> =
        ranked.drop(1).filter { it.link.id !in tried }

    fun pickNextRunnerUp(
        ranked: List<SourceResolution.Attempt>,
        tried: Set<Long>,
        platformRejects: Map<String, Int>,
    ): SourceResolution.Attempt? {
        val ok = ranked.filter { it.link.id !in tried }
        if (ok.isEmpty()) return null
        ok.firstOrNull { (platformRejects[it.link.platform] ?: 0) < 2 }?.let { return it }
        return ok.first()
    }

    /**
     * 竞速冠军挑选（原唱优先，2026-12-21 真机日志实锤）。
     *
     * 真机 00:00:56 / 00:01:02 / 00:01:09 三次播放《Lemon》命中三条不同链接
     * （kw flac / kw ogg / wy），第一次女声、第二次原唱——因为旧口径「谁先解析完谁当
     * 冠军」不看 `originTag`（原唱=1 / 翻唱=0 / 未知=-1）与 `priorityScore`。
     * 现在在**已经解析完的**结果里优先挑原唱，同层内保留竞速就绪序（速度不变，
     * 不多等一秒）；全部非原唱时退回就绪序（宁快不慢）。
     *
     * 平台剔除降级语义不变（根因⑪）：被剔 ≥2 的平台不进候选池；全部被剔时回退原序。
     */
    fun pickRaceChampion(
        ranked: List<SourceResolution.Attempt>,
        platformRejects: Map<String, Int>,
    ): SourceResolution.Attempt? {
        if (ranked.isEmpty()) return null
        val clean = ranked.filter { (platformRejects[it.link.platform] ?: 0) < 2 }
        val pool = clean.ifEmpty { ranked }
        val originals = pool.filter { it.link.originTag > 0 }
        val tier = originals.ifEmpty { pool }
        // maxByOrNull 取首个最大值 → 同 priorityScore 时保持竞速就绪序
        return tier.maxByOrNull { it.link.priorityScore }
    }

    fun skipSlowRoundForRapid(rapid: Boolean, hadDurationReject: Boolean): Boolean =
        rapid && !hadDurationReject

    fun startFailureCountsTowardPlatformReject(startWindowMs: Long?, superseded: Boolean): Boolean =
        startWindowMs != null && !superseded

    fun engineNotReadyNeedsWait(triedEmpty: Boolean, hasScript: Boolean, loaded: Int, total: Int): Boolean =
        triedEmpty && hasScript && total > 0 && loaded < total

    fun zeroAttemptNeedsRescue(
        triedEmpty: Boolean,
        hasScript: Boolean,
        loaded: Int,
        total: Int,
        remainingMs: Long,
    ): Boolean =
        triedEmpty && hasScript && total > 0 &&
            (loaded < total || remainingMs < MIN_BOOT_AWAIT_MS)

    fun expiredRescueCandidates(
        validCount: Int,
        expiredNoLocal: List<AudioLink>,
        max: Int = EXPIRED_RESCUE_MAX,
    ): List<AudioLink> = if (validCount > 0) emptyList() else expiredNoLocal.take(max)

    fun needsBackgroundMetadataSearch(validCount: Int, rescueCount: Int, hasScript: Boolean): Boolean =
        hasScript && validCount == 0 && rescueCount == 0

    fun needsMetadataSearchWait(
        poolSize: Int,
        validCount: Int,
        rescueCount: Int,
        hasScript: Boolean,
    ): Boolean = poolSize == 0 && needsBackgroundMetadataSearch(validCount, rescueCount, hasScript)

    fun metadataSearchWaitMs(remainingMs: Long): Long? =
        if (remainingMs < MIN_METADATA_SEARCH_WAIT_MS) null
        else minOf(METADATA_SEARCH_WAIT_MS, remainingMs)

    fun rapidSwitching(nowMs: Long, lastSwitchAtMs: Long): Boolean =
        lastSwitchAtMs > 0 && nowMs - lastSwitchAtMs < 3_000

    fun rapidDecisionLog(nowMs: Long, prevSwitchAtMs: Long): String =
        if (prevSwitchAtMs > 0) {
            "连切判定 rapid=${rapidSwitching(nowMs, prevSwitchAtMs)}" +
                "（距上上手势 ${nowMs - prevSwitchAtMs}ms，窗=3000ms）"
        } else {
            "连切判定 rapid=${rapidSwitching(nowMs, prevSwitchAtMs)}（无上上手势锚点）"
        }

    fun jitterRetryDecision(
        retryUsed: Boolean,
        autoSwitch: Boolean,
        hasScript: Boolean,
        rapidSwitching: Boolean,
    ): Boolean =
        !retryUsed && autoSwitch && hasScript && !rapidSwitching

    fun jitterRetryStillNeeded(
        sameTrack: Boolean,
        superseded: Boolean,
        isPlaying: Boolean,
        positionMs: Long,
    ): Boolean = sameTrack && !superseded && !isPlaying && positionMs <= 1_000L

    /**
     * 在途收尾循环：某条未试候选是否仍值得继续等（2026-12-21 真机日志《九张机》实锤）。
     *
     * 现场：竞速/慢轮预算被 4 条 kw 错版本（220s/155s/205s/230s vs 基准 244s）吃光，
     * 在途收尾用 `first` 拿到的一条（kw 230s）被时长剔除后就放弃整个收尾窗 →
     * 慢轮仅 1 轮被兑底门禁拦 → 2s 抖动重试（而 tx/wy 1~2s 后已解析完）→ 首播 7.5s。
     * 现在只要还有在途解析、或已有未被拒收的缓存结果（combo/锁），就继续等下一条可播。
     */
    fun inflightCandidatePending(
        inFlight: Boolean,
        cachedUrl: String?,
        rejected: (String) -> Boolean,
    ): Boolean {
        if (inFlight) return true
        val url = cachedUrl?.takeIf { it.isNotBlank() } ?: return false
        return !rejected(url)
    }

    fun launchedStreamSettled(
        launchedUrls: Set<String>,
        state: PlayerUiState,
        rejectedUrls: Set<String> = emptySet(),
    ): Boolean {
        val url = state.currentUrl ?: return false
        if (url in rejectedUrls) return false
        if (url !in launchedUrls) return false
        return playbackStartSucceeded(
            isPlaying = state.isPlaying,
            buffering = state.buffering,
            durationMs = state.durationMs,
            bufferedPositionMs = state.bufferedPositionMs,
            playbackState = state.playbackState,
        )
    }

    fun fallbackWouldOverwriteOwnStream(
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
    ): Boolean {
        if (currentUrl == null || !sameSong) return false
        if (currentUrl !in launchedUrls) return false
        if (currentUrl.contains("bilibili", ignoreCase = true)) return false
        if (currentUrl.contains("bilivideo", ignoreCase = true)) return false
        if (linksSummary?.contains("B站") == true) return false
        // 只有“真的在播/有进展”的本链流才值得让路；仅 BUFFERING 但零首包零进度
        // （死链/不可播源卡缓冲）不是有效流，必须放行 B 站兜底，否则界面在线却永久无声。
        return isPlaying || positionMs > 0L || bufferedPositionMs > 0L ||
            (playbackState == androidx.media3.common.Player.STATE_READY && durationMs > 0L)
    }
}
