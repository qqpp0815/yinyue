package com.yinyue.domain.match

/**
 * 原唱自动裁决（v3.0 §4.2 的全自动收口，2026-11-01）：
 * OriginalityVoter 多平台一致（≥2 平台票）时已能自动判定；"待定确认队列"里积压的是
 * 单平台歌与平票组——此前只能人工逐条确认，用户反馈"还需要人工太麻烦，要做成自动识别"。
 *
 * 裁决链（全部无监督信号，不再要求人工）：
 * ① 组内主流歌手（平台去重票数最多者）唯一 → 直接取（单平台歌的"官方发行众数"也可信）；
 * ② 平票 → tie-break 依次：
 *    a. 各歌手链接的最高音质档（官方发行通常给到更高音质档）；
 *    b. 完整时长链接占比（试听片段 30s/60s 多为翻唱/预热，完整版更可能是原唱）；
 *    c. 平台权威度（官方曲库更可信的平台说话权大）；
 * ③ 全部链接无歌手信息 → null（确实无从判定，调用方保持 PENDING）。
 *
 * 误判代价可控：只影响排序标签（原唱优先），不影响播放可用性；人工确认仍可覆盖（权重最高）。
 * 逻辑为纯函数，便于单测。
 */
object AutoOriginalityResolver {

    /**
     * 判原唱所需的最小跨平台票数（与 OriginalityVoter.MIN_VOTES_FOR_ORIGINAL 一致）。
     * 单平台歌曲（票数=1）**绝不**自动判 SUSPECT_COVER：组内"主流众数"在单平台下
     * 可能就是翻唱者（搜索组常把同名翻唱并入），武断会把原唱裁掉
     * （用户报告"试了几首歌都不对，都不是原唱"，2026-11-02）。
     * 票数不足 → 返回 null（调用方保持 PENDING，靠 UNKNOWN 不罚分排序自然置前）。
     */
    const val MIN_PLATFORM_VOTES = 2

    /** 一条参与裁决的信号：歌手键 + 平台 + 音质档 + 时长（可空） */
    data class Signal(
        val artistKey: String,
        val platform: String,
        val qualityLevel: Int,
        val durationMs: Long?,
    )

    /** 完整时长阈值：短于该值按"试听/预热片段"处理，不给完整度加分 */
    const val FULL_DURATION_MS = 90_000L

    /** 平台权威度：跨平台平票时的说话权（官方曲库收录质量：网易云/酷狗/QQ 高于酷我/咪咕的抓取面） */
    private val PLATFORM_AUTHORITY = mapOf(
        "wy" to 5, "kg" to 4, "tx" to 4, "kw" to 3, "mg" to 3,
    )

    fun resolveOriginal(votes: Map<String, Int>, signals: List<Signal>): String? {
        val validVotes = votes.filterKeys { it.isNotBlank() }
        if (validVotes.isEmpty()) return null
        val maxVote = validVotes.values.max()
        // 单平台/票数不足：不武断。原唱与翻唱同票时宁可保持未知（调用方保持 PENDING），
        // 也绝不把"组内众数"当成原唱——单平台众数往往是翻唱者。
        if (maxVote < MIN_PLATFORM_VOTES) return null
        val top = validVotes.filterValues { it == maxVote }.keys.toList()
        if (top.size == 1) return top.first()
        // 平票：tie-break（候选信号按 artistKey 过滤）
        val candidates = signals.filter { it.artistKey.isNotBlank() && it.artistKey in top }
        if (candidates.isEmpty()) return top.first()
        // a. 最高音质档
        val bestQ = candidates.groupBy { it.artistKey }
            .mapValues { (_, l) -> l.maxOf { it.qualityLevel } }
        val qMax = bestQ.values.max()
        val qTop = bestQ.filterValues { it == qMax }.keys.toList()
        if (qTop.size == 1) return qTop.first()
        // b. 完整时长占比
        val fullRatio = candidates.groupBy { it.artistKey }.mapValues { (_, l) ->
            l.count { (it.durationMs ?: 0L) >= FULL_DURATION_MS }.toFloat() / l.size.coerceAtLeast(1)
        }
        val fMax = fullRatio.values.max()
        val fTop = fullRatio.filterValues { it == fMax }.keys.toList()
        if (fTop.size == 1) return fTop.first()
        // c. 平台权威度之和
        val wSum = candidates.groupBy { it.artistKey }.mapValues { (_, l) ->
            l.sumOf { (PLATFORM_AUTHORITY[it.platform] ?: 2).toLong() }
        }
        val wMax = wSum.values.max()
        val wTop = wSum.filterValues { it == wMax }.keys.toList()
        // 全平（理论罕见）：取主流票序里第一个，保持结果稳定
        return wTop.firstOrNull() ?: top.first()
    }
}
