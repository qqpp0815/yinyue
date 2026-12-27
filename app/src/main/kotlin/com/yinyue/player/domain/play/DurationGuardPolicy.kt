package com.yinyue.player.domain.play

import kotlin.math.abs

/**
 * 标准原版时长校验与链接池佐证策略（从 PlaybackCoordinator 拆出的纯决策模块）。
 *
 * 负责：
 * - 起播校验基准选择（会话校准表 vs 实体快照）
 * - 链接池最大聚集簇提取与双向佐证（防止同名翻唱/剪辑污染基准）
 * - ±5s 秒级时长校验与晚到等待判定
 * - 剔除链过滤与 B 站兜底时长元数据口径
 */
internal object DurationGuardPolicy {

    /** 链接池佐证基准的最小样本数：低于此数不做纠正（弱证据不动） */
    const val BASELINE_CORROBORATE_MIN_SAMPLES = 5

    /** 池子聚集窗口跨度（8s）：合并跨平台 1~3s 误差，同时拆开不同官方版本（如 249s vs 268s） */
    const val BASELINE_CLUSTER_TOLERANCE_MS = 8_000L

    /** 基准短于池主导时长的比例阈值（百分比）：低于 90% 视为试听/剪辑污染 */
    const val BASELINE_CORROBORATE_MAX_RATIO = 90L

    /** 基准与池主导的最小差距：小于此值视为同一版本，不纠正 */
    const val BASELINE_CORROBORATE_MIN_GAP_MS = 5_000L

    /** 基准自身支持度窗口（±5s） */
    const val BASELINE_SUPPORT_TOLERANCE_MS = 5_000L

    /** 基准仅占池内少数的百分比阈值 */
    const val BASELINE_MINORITY_PERCENT = 25L

    /** 流时长等待：总预算 1.5s，150ms 步进轮询 */
    const val DURATION_WAIT_POLLS = 10
    const val DURATION_WAIT_STEP_MS = 150L

    /**
     * 流时长被判超差、刚要剔除前，等待在途官网校准的最大时长。
     * 2026-12-21 真机日志《九张机》实锤：wy 244s 原唱流在官网校准落库前 117ms
     * 被旧基准 220s 误剔；等这 1.2s 就能拿到新基准直接放行。
     */
    const val CALIBRATION_WAIT_BEFORE_REJECT_MS = 1_200L

    /** 晚到补校验窗口：30s 内每 2s 检查一次流时长 */
    const val LATE_DURATION_VERIFY_WINDOW_MS = 30_000L
    const val LATE_DURATION_VERIFY_STEP_MS = 2_000L

    /** 起播时长校验基准选择：校验时刻现读的会话表优先于启动快照 */
    fun pickCheckBaseline(captured: Long?, live: Long?): Long? = live ?: captured

    /**
     * 预热选链基准（与起播同口径）：会话表/实体值经链接池佐证后得到有效基准。
     * 预热若不带基准选链，会把起播侧 ±5s 窗口必剔的错版本（如 364s 的 kw 链）
     * 先锁定成默认源，起播时锁被窗口过滤掉只能现场重解析 → 弱网直接超时失败。
     */
    fun preflightBaseline(
        songName: String,
        artistName: String,
        entityDurationMs: Long?,
        poolDurationsMs: List<Long>,
    ): Long? {
        val raw = pickCheckBaseline(
            captured = entityDurationMs,
            live = StandardDurationResolver.instantBaseline(songName, artistName, entityDurationMs),
        )
        return corroboratedBaseline(raw, poolDurationsMs)
    }

    /**
     * 基准被链接池双向佐证：只纠正「基准明显短于池主导完整版」的方向，
     * 绝不把基准拉短（防止整池全是剪辑版时放行剪辑版）。
     */
    fun corroboratedBaseline(
        baselineMs: Long?,
        poolDurationsMs: List<Long>,
    ): Long? {
        val poolMode = poolClusterDurationMs(poolDurationsMs) ?: return baselineMs
        if (baselineMs == null) return poolMode
        if (!StandardDurationResolver.isPlausibleDuration(baselineMs)) return poolMode
        if (poolDurationsMs.size < BASELINE_CORROBORATE_MIN_SAMPLES) return baselineMs

        val gapMs = poolMode - baselineMs
        if (gapMs <= BASELINE_CORROBORATE_MIN_GAP_MS) return baselineMs

        val suspiciouslyShort = baselineMs * 100 < poolMode * BASELINE_CORROBORATE_MAX_RATIO
        val dominantSupport = poolDurationsMs.count {
            abs(it - poolMode) <= BASELINE_CLUSTER_TOLERANCE_MS
        }
        val baselineSupport = poolDurationsMs.count {
            abs(it - baselineMs) <= BASELINE_SUPPORT_TOLERANCE_MS
        }
        val dominantRatio = dominantSupport * 2 >= baselineSupport * 3
        val baselineIsMinority = baselineSupport * 100 < poolDurationsMs.size * BASELINE_MINORITY_PERCENT &&
            dominantSupport > baselineSupport
        val poolDominates = dominantSupport >= BASELINE_CORROBORATE_MIN_SAMPLES &&
            (dominantRatio || baselineIsMinority)
        return if (suspiciouslyShort || poolDominates) poolMode else baselineMs
    }

    /** 滑动窗口找出链接池内成员最多的聚集簇中位数 */
    fun poolClusterDurationMs(durationsMs: List<Long>): Long? {
        val valid = durationsMs
            .filter { StandardDurationResolver.isPlausibleDuration(it) }
            .sorted()
        if (valid.size < BASELINE_CORROBORATE_MIN_SAMPLES) return null
        val window = BASELINE_CLUSTER_TOLERANCE_MS
        var bestStart = 0
        var bestEnd = 0
        var end = 0
        for (start in valid.indices) {
            if (end < start) end = start
            while (end < valid.size && valid[end] - valid[start] <= window) end++
            if (end - start > bestEnd - bestStart) {
                bestStart = start
                bestEnd = end
            }
        }
        if (bestEnd - bestStart < BASELINE_CORROBORATE_MIN_SAMPLES) return null
        val cluster = valid.subList(bestStart, bestEnd)
        return cluster[cluster.size / 2]
    }

    /** 兜底 item 的时长元数据口径（API 时长 >0 才采用，不参与查找表裁剪） */
    fun fallbackItemDurationMs(apiDurationMs: Long?): Long? =
        apiDurationMs?.takeIf { it > 0 }

    /** 起播流时长 vs 查找表基准的 ±5s 秒级校验 */
    fun durationOffWithin(streamDurMs: Long, baselineMs: Long): Boolean {
        if (baselineMs <= 30_000L || streamDurMs <= 1_000L) return false
        val dev = if (streamDurMs > baselineMs) streamDurMs - baselineMs else baselineMs - streamDurMs
        return dev > 5_000L
    }

    /**
     * 剔除前的「基准晚到重判」（2026-12-22 真机日志《九张机》实锤）：
     *
     * 实锤现场：缓存基准还是错的 220s，wy 原唱流实测 244s 被判超差（差 24s）剔除；
     * 117ms 后官网校准命中 244s 并写回会话表（`校验基准更新 220s → 244s`）。
     * 正确版本因「校准晚到」被误剔 → 还连带污染 `platformRejects[wy]` 与 URL 拒收表，
     * 后续同一首歌时期 kw 坏池又多烧 3 条。
     *
     * 判定：流相对旧基准超差，但等待在途官方校准后的新基准（已用于重算）与旧基准
     * 不同、且流对新基准 ±5s 内合格 → 应放行（不得剔除）。
     */
    fun lateBaselineRescuesStream(
        streamDurMs: Long,
        staleBaselineMs: Long,
        freshBaselineMs: Long?,
    ): Boolean {
        if (freshBaselineMs == null) return false
        if (freshBaselineMs == staleBaselineMs) return false
        if (freshBaselineMs <= 30_000L) return false
        return !durationOffWithin(streamDurMs, freshBaselineMs)
    }

    /** 是否需要短暂等待流时长就绪（基线 >30s 且流时长 ≤1s） */
    fun durationVerifyWaitNeeded(streamDurMs: Long, baselineMs: Long?): Boolean =
        baselineMs != null && baselineMs > 30_000L && streamDurMs <= 1_000L

    /** 过滤本歌会话内已被时长校验剔除的链接 */
    fun <T> pruneDurationRejected(cands: List<T>, rejectedIds: Set<Long>, idOf: (T) -> Long): List<T> =
        if (rejectedIds.isEmpty()) cands else cands.filter { idOf(it) !in rejectedIds }

    // ── 运行期时长共识纠正基准（2026-12-20 真机日志实锤） ──

    /** 同版本判定容差：两条不同平台的真实流时长相差 ≤2s 视为同一版本 */
    const val CONSENSUS_SAME_VERSION_MS = 2_000L

    /** 共识与当前基准的最小差距：>5s 才允许纠正基准 */
    const val CONSENSUS_MIN_BASELINE_GAP_MS = 5_000L

    /**
     * 运行期时长共识：判断是否应把「多平台互相印证的实际流时长」采纳为新基准。
     *
     * 真机日志 2026-12-20 22:09:04 实锤：《相见恨晚》wy 与 kw 两条**独立平台**流在同一秒内
     * 都报 254s，而查找表/实体持久值只有 232s（单一来源，被错版本污染）。旧口径把两条真实
     * 流全剔除，最后放行一条 229s 的错版本（恰好落在 232±5s 内）——用户听感与歌词不符。
     *
     * 判据（全部满足才纠正）：
     *  - 至少 [minDistinctPlatforms] 个**不同平台**的实测流时长互相吻合（跨度 ≤
     *    [CONSENSUS_SAME_VERSION_MS]，取最小值为代表值）；
     *  - 代表值必须**长于**当前基准且差 > [CONSENSUS_MIN_BASELINE_GAP_MS]：
     *    只允许把明显偏短的基准纠正到更长的完整版，**绝不把基准拉短**（与
     *    corroboratedBaseline 同一不变量）。2026-12-21 真机日志《九张机》实锤：
     *    官网校准基准 244s 已写表，但 kw 坏池 4 条短版（220/230/205/155s）+ tx 短版 220s
     *    形成 2 平台 220s 簇 → 旧口径把基准 244s 反拉成 220s，放行 220s 错版本并持久化污染；
     *  - 代表值本身是合理歌曲时长（[StandardDurationResolver.isPlausibleDuration]）。
     *
     * @param samples 本次会话已实测到的 (平台, 流时长ms)
     * @return 采纳后的新基准；无需纠正返回 null
     */
    fun runtimeConsensusBaseline(
        samples: List<Pair<String, Long>>,
        currentBaselineMs: Long?,
        minDistinctPlatforms: Int = 2,
    ): Long? {
        val valid = samples.filter {
            it.first.isNotBlank() && StandardDurationResolver.isPlausibleDuration(it.second)
        }
        if (valid.size < minDistinctPlatforms) return null
        // 按最长聚集簇找互相印证的同一版本（窗口 = 2s 容差）
        val sorted = valid.sortedBy { it.second }
        var bestCluster: List<Pair<String, Long>> = emptyList()
        for (i in sorted.indices) {
            val cluster = sorted.drop(i).takeWhile { it.second - sorted[i].second <= CONSENSUS_SAME_VERSION_MS }
            val platforms = cluster.map { it.first }.distinct()
            if (platforms.size >= minDistinctPlatforms && cluster.size > bestCluster.size) {
                bestCluster = cluster
            }
        }
        if (bestCluster.isEmpty()) return null
        val consensus = bestCluster.minOf { it.second }
        if (currentBaselineMs != null) {
            // 只纠偏偏短，不把基准拉短：短版集群再多也不能覆盖更长基准（防剪辑版/错版本集群）。
            if (consensus <= currentBaselineMs) return null
            if (consensus - currentBaselineMs <= CONSENSUS_MIN_BASELINE_GAP_MS) return null
        }
        return consensus
    }
}
