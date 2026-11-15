package com.yinyue.domain.match

/**
 * 音源优先级算法（重点算法之一）。综合两处需求：
 *
 * v1.0 §5.2 打分：priorityScore = 音质(FLAC24BIT/FLAC=4、320K=3、128K=2、未知=1) × 10
 *                              + 原唱(原唱=1/翻唱=0/未知=-1) × 2
 *                              + 来源权重（音源1 平台=1，MV/兜底音轨=0）
 * v1.0 规则3 四级序：原唱高音质 > 原唱低音质 > 翻唱高音质 > 翻唱低音质
 * v3.0 §3.3 实体内链接排序：音质 > 脚本优先级 > 响应时间
 *
 * 因此链接排序键 = (priorityScore DESC, scriptPriority DESC, responseTimeMs ASC, id ASC)
 */
object PriorityScorer {

    /** 原唱标记（对齐 v2.0 TrackSource.originTag 语义） */
    const val ORIGINAL = 1
    const val COVER = 0
    const val UNKNOWN_ORIGIN = -1

    /**
     * 来源权重：音源1（已注册的音频平台 = 支持搜索/元数据）为 1，其余（MV 音轨/本地/抖音）为 0。
     * 通过注册表判定而非硬编码平台名——**新增平台自动按音源1 参与排序**，无需改算法。
     */
    fun audioSourceWeight(platform: String, isRegistered: (String) -> Boolean): Int =
        if (isRegistered(platform)) 1 else 0

    /** 内置平台兜底判定（未接入注册表时的默认实现，单测/离线场景用） */
    fun sourceWeight(platform: String): Int = when (platform) {
        "kw", "wy", "kg", "tx", "mg" -> 1
        else -> 0
    }

    /**
     * 源分档（用户规则：**手动 > 自动**）——决定起播/播放时先试哪一条：
     *   TIER_MANUAL(2) 兜底导入：用户手动指定的文件/链接（platform=local、抖音解析）；
     *   TIER_LOCAL(1)  本地缓存/下载：已落盘，省流量、可离线；
     *   TIER_AUTO(0)   在线自动：脚本取链 / B站自动匹配。
     * 同档内继续沿用 [score] 的排序键（调用方用稳定排序）。
     */
    const val TIER_MANUAL = 2
    const val TIER_LOCAL = 1
    const val TIER_AUTO = 0

    fun sourceTier(isManualImport: Boolean, hasLocalFile: Boolean): Int = when {
        isManualImport -> TIER_MANUAL
        hasLocalFile -> TIER_LOCAL
        else -> TIER_AUTO
    }

    /**
     * 打分（**以原唱为主**，用户裁决 + v1.0 规则3 四级序）：
     * `原唱×100 + 音质×10 + 来源权重`；**未知(-1) 不奖不罚（同翻唱档）**。
     *
     * 为什么改权重：文档两处规则原本冲突——v1.0 要求"原唱的高音质"优先（四级序：
     * 原唱高音质 > 原唱低音质 > 翻唱高音质 > 翻唱低音质），v3.0 §3.3 写的是"音质 > 脚本优先级 > 响应时间"。
     * 而旧公式 `音质×10 + 原唱×2` 实际让**音质压过原唱**（翻唱无损 41 > 原唱320K 33），两条都不满足。
     * 按用户"以原唱为主"的裁决，原唱升为主键（×100），音质次之（×10），来源权重再次。
     * 例：原唱无损 = 100+40+1 = 141；原唱320K = 131；翻唱无损 = 41 → 原唱恒在翻唱之前，与音质无关。
     * 同分时继续用「脚本优先级 → 响应时间 → id」在 SQL 侧兜底排序。
     *
     * **为什么未知不罚（2026-10-24，用户报告"原唱识别异常、原唱没优先"）**：
     * 旧实现把 UNKNOWN(-1) 直接乘 100 = -100 分，而链接的 originTag 大量停留在 UNKNOWN
     * （单平台歌凑不够 2 平台票、旧数据 artistKey 为空）——这些**可能是原唱**的链接被沉到
     * 已确认翻唱之后，正是"原唱没有最高优先级"的来源。未知只是"还没证据"，不奖也不罚；
     * 一旦投票/人工确认出原唱结论，由 SearchDispatcher.enforceLinkCapsForEntity 刷新链接标记。
     */
    fun score(qualityLevel: Int, isOriginal: Int, platform: String, songName: String? = null): Int =
        (if (isOriginal > 0) 100 else 0) + qualityLevel * 10 + sourceWeight(platform) -
            nonStandardPenalty(songName ?: "")

    /**
     * 非原版版本词惩罚（用户报告"还是有剪辑版/DJ版等各种非原版，可能时长一样但要降低优先级"，
     * 2026-11-07）：歌名含 DJ 版/剪辑版/remix/铃声/伴奏等版本词的链接，即使被投票判为原唱、
     * 时长与原版一致，也大概率不是录音室原版 → 降权。
     * 惩罚 30 分：把"原唱高音质 141"压到 111（低于原唱无版本词的同/低音质档），
     * 但仍高于翻唱（41），避免版本词误标时沉到翻唱之下。
     * 判定独立于时长——与原版等长也不能证明是录音室原版。
     */
    /**
     * 惩罚量级（用户 2026-11-08 强降级要求："只认经典原唱为最高优先级，其他乱七八糟版本
     * 全部降级"）：80 分把"原唱 DJ版/剪辑版"压到 **任何经典原唱档位之下**（原唱 128K=121），
     * 但保持略高于确认翻唱（41）——同歌手的改编版仍比他人翻唱可信。
     * 同时 SourceOrdering 会把版本词命中的链接在**尝试顺序**里沉底到完整版之后（双保险）。
     */
    const val NON_STANDARD_PENALTY = 80

    /** 非原版判定委托 [ClipNoiseDetector.isClipOrEdit]（单一词表，与 SourceOrdering 沉底同源） */
    fun nonStandardPenalty(songName: String): Int =
        if (ClipNoiseDetector.isClipOrEdit(songName)) NON_STANDARD_PENALTY else 0

    /** 打分（显式权重版，新增平台经注册表判定时用） */

    /** 绝对阈值：短于该值一律视为"剪辑/试听片段"（防平台元数据缺失） */
    const val SHORT_ORIGIN_MS = 90_000L

    /** 相对判定参数：与组内完整原唱参考时长的最小差值 / 最大比例 */
    const val SHORT_ORIGIN_MIN_DIFF_MS = 20_000L
    const val SHORT_ORIGIN_MAX_RATIO = 90L

    /**
     * 是否"短版原唱"（剪辑/试听片段）：被标原唱但时长明显短于组内完整版参考。
     * - 时长缺失/非正数/非原唱 → false
     * - 短于绝对阈值 90s → true
     * - 相对判断：duration 比 reference 短至少 20s 且不足参考的 90% → true
     */
    fun isShortOriginal(isOriginal: Int, durationMs: Long?, referenceMs: Long? = null): Boolean {
        if (isOriginal <= 0) return false
        val dur = durationMs ?: return false
        if (dur <= 0) return false
        if (dur < SHORT_ORIGIN_MS) return true
        val ref = referenceMs ?: return false
        if (ref <= 0) return false
        if (dur >= ref) return false
        return (ref - dur) >= SHORT_ORIGIN_MIN_DIFF_MS && dur * 100 < ref * SHORT_ORIGIN_MAX_RATIO
    }

    fun score(qualityLevel: Int, isOriginal: Int, sourceWeight: Int, songName: String? = null): Int =
        (if (isOriginal > 0) 100 else 0) + qualityLevel * 10 + sourceWeight - nonStandardPenalty(songName ?: "")

    /** 排序比较器键：(score, scriptPriority, responseTimeMs) 降/降/升 */
    fun <T> comparator(
        qualityOf: (T) -> Int,
        originalOf: (T) -> Int,
        platformOf: (T) -> String,
        scriptPriorityOf: (T) -> Int,
        responseTimeOf: (T) -> Long?,
    ): Comparator<T> = Comparator { a, b ->
        val sa = score(qualityOf(a), originalOf(a), platformOf(a))
        val sb = score(qualityOf(b), originalOf(b), platformOf(b))
        when {
            sa != sb -> sb - sa
            else -> {
                val pa = scriptPriorityOf(a)
                val pb = scriptPriorityOf(b)
                when {
                    pa != pb -> pb - pa
                    else -> {
                        val ra = responseTimeOf(a) ?: Long.MAX_VALUE
                        val rb = responseTimeOf(b) ?: Long.MAX_VALUE
                        ra.compareTo(rb)
                    }
                }
            }
        }
    }

    /** 四级优先级标签（供 UI 展示/调试）：ORIGINAL_HQ/ORIGINAL_LQ/COVER_HQ/COVER_LQ */
    fun tier(isOriginal: Int, qualityLevel: Int): String = when {
        isOriginal == ORIGINAL && qualityLevel >= 3 -> "原唱高音质"
        isOriginal == ORIGINAL -> "原唱低音质"
        qualityLevel >= 3 -> "翻唱高音质"
        else -> "翻唱低音质"
    }
}
