package com.yinyue.player.domain.play

import com.yinyue.player.data.db.entity.AudioLink
import com.yinyue.domain.match.PriorityScorer

/**
 * 链接尝试顺序（起播 / 切源 / 音源列表三处共用同一口径，避免"列表顺序 ≠ 实际尝试顺序"）：
 *
 *  1. **外置脚本优先级**（用户可调，上移/下移）：平台由高优先级脚本提供者优先——
 *     用户把哪个源排前面，就用哪个源；
 *  2. 源分档：手动导入 > 本地缓存 > 在线自动（见 PriorityScorer.sourceTier）；
 *  3. 链接优先级分：音质×10 + 原唱×2 + 来源权重；
 *  4. 脚本优先级、响应时间、id（与 DAO 的稳定序一致）。
 */
object SourceOrdering {

    /** 链接展示名（关键词过滤依据）：优先取锁定/元数据里的歌名，其次兜底远程曲目 id */
    fun displayTitle(link: AudioLink): String {
        val json = link.musicInfoJson
        if (!json.isNullOrBlank()) {
            runCatching {
                val obj = org.json.JSONObject(json)
                val name = obj.optString("songName").takeIf { it.isNotBlank() }
                    ?: obj.optString("name").takeIf { it.isNotBlank() }
                if (name != null) return name
            }
        }
        return link.remoteTrackId
    }

    /**
     * 链接排序。
     * @param includeBlacklisted 弹层显示用：true 时被拉黑的行**保留并沉底**（带"已拉黑"标记
     * 与解除按钮）；false（默认，起播/切源候选）拉黑行直接过滤——用户报告"拉黑后再进切源
     * 界面没有发现被拉黑的源"（2026-11-08），弹层需要显示拉黑行供解除，故拆分两种口径。
     */
    fun ordered(
        links: List<AudioLink>,
        platformPriority: Map<String, Int>,
        localFileExists: (AudioLink) -> Boolean,
        includeBlacklisted: Boolean = false,
        baselineDurationMs: Long? = null,
    ): List<AudioLink> {
        // ⓪ 查找表基准时长窗口（2026-11-15 用户实测"切歌后放 1 秒左右重新改链接放"）：
        //    durationMs 缺失的链接绕过了 isShortOriginal 剔除，起播 1 秒后才被 ±5s 校验
        //    打回换链接——起播体验差。这里在候选侧就按查找表基准（官方网站精确匹配时长）
        //    做窗口过滤：|durationMs - baseline| > 5s 的链接**候选口径直接剔除**（显示口径
        //    沉底保留）；durationMs 缺失（null）的保留但排到最后（无时长信息=不可信）。
        //    基准本身同样做合理性校验（[60s,15min]，与 StandardDurationResolver 同口径）：
        //    弹层路径传来的实体历史值可能是被试听版污染的 35s，直接做窗口会把正常歌全灭。
        val baseline = baselineDurationMs?.takeIf { StandardDurationResolver.isPlausibleDuration(it) }
        // 组内"完整原唱参考时长"（isShortOriginal 相对判定的基准）：
        // **优先用查找表基准**（2026-11-17 模拟器实测根因）：组内"最长原唱"会被误标原唱的
        // DJ版/0.8x版（九张机 DJ名龙版 408s、起风了 0.8x版 462s）抬高，且抬高发生在 ±5s
        // 窗口过滤之前——真版（244s/321s）反被 isShortOriginal 的 ≤90% 比例规则判成
        // "短剪辑"剔除 → 44/52 条链接 0 候选 → 只剩 B站兜底（音轨 221s 剪辑版，与查找表
        // 差 23s）。官方精确匹配的查找表基准就是标准原版时长，直接作参考值。
        // 无基准时退化为"原唱链接中的最长时长"，但**排除版本词命中行**：同名 DJ版/剪辑版
        // 常被平台误标原唱（ DJ版 关键词可识别），不排除会同样抬高参考值误杀真版。
        val referenceMs = baseline ?: run {
            val isVersionWord = { link: AudioLink ->
                com.yinyue.domain.match.ClipNoiseDetector.isClipOrEdit(displayTitle(link))
            }
            links.filter { it.originTag > 0 && !isVersionWord(it) }.mapNotNull { it.durationMs }.maxOrNull()
                ?: links.filter { !isVersionWord(it) }.mapNotNull { it.durationMs }.maxOrNull()
                ?: links.mapNotNull { it.durationMs }.maxOrNull()
        }
        val unblocked0 = links.filterNot { it.blacklisted }
        val (durationMismatched, unblocked) = if (baseline != null) {
            unblocked0.partition { link ->
                val d = link.durationMs
                d != null && d > 0 && (maxOf(d, baseline) - minOf(d, baseline)) > 5_000L
            }
        } else {
            emptyList<AudioLink>() to unblocked0
        }
        // ① 用户拉黑：候选口径直接移出（起播/切源永远不尝试，除非手动点击解除）；
        //    显示口径保留但**沉底**（排序后附加），让用户能看到并解除
        val blacklistedRows = if (includeBlacklisted) links.filter { it.blacklisted } else emptyList()
        // ② 时长不对的剪辑版（短原唱）【2026-11-15 用户报告"都是剪辑版，时间长短都不对，
        //    优先级最高"】：**候选口径直接剔除**（原曲全失效时短剪辑顶上，听到的时长不对；
        //    宁缺毋滥，与"只认经典原唱，其他乱七八糟版本全部降级"同一原则）；
        //    显示口径**沉底保留**（排在拉黑行之前，用户可见）。
        //    词表漏网词（听歌版等）由 ClipNoiseDetector 扩词 + 这里的时长判定双保险拦截。
        val (shortSkipped, unblockedRest) = unblocked.partition {
            PriorityScorer.isShortOriginal(it.originTag, it.durationMs, referenceMs)
        }
        // ③ 剪辑/DJ/改编版识别：命中关键词的链接沉底到"完整版之后、翻唱之前"
        val (clean, clip) = unblockedRest.partition { !com.yinyue.domain.match.ClipNoiseDetector.isClipOrEdit(displayTitle(it)) }
        val ordered = clean.sortedWith(
            compareByDescending<AudioLink> { platformPriority[it.platform] ?: Int.MIN_VALUE }
                .thenByDescending { PriorityScorer.sourceTier(isManual(it), localFileExists(it)) }
                // origin tier: original links above cover/unknown
                .thenByDescending { if (it.originTag > 0) 1 else 0 }
                // within origin tier: full-length version above short clip (clip ranks lowest among originals)
                .thenByDescending { !PriorityScorer.isShortOriginal(it.originTag, it.durationMs, referenceMs) }
                .thenByDescending { it.priorityScore }
                .thenByDescending { it.scriptPriority }
                .thenBy { it.responseTimeMs ?: Long.MAX_VALUE }
                .thenBy { it.id },
        )
        val clipOrdered = clip.sortedWith(
            compareByDescending<AudioLink> { if (it.originTag > 0) 1 else 0 }
                .thenByDescending { it.priorityScore }
                .thenBy { it.id },
        )
        // 时长不对的短剪辑：仅**显示口径**（弹层 includeBlacklisted=true）沉底可见；
        // 候选口径（起播）已从 partition 剔除，不回填
        val shortOrdered = shortSkipped.sortedWith(
            compareByDescending<AudioLink> { if (it.originTag > 0) 1 else 0 }
                .thenByDescending { it.priorityScore }
                .thenBy { it.id },
        )
        // 拉黑行沉底（仅显示口径）：永远排在全部可用行之后
        val blacklistedOrdered = blacklistedRows.sortedBy { it.id }
        // 时长不对（查找表基准窗口外）的链接：仅**显示口径**沉底可见，排在剪辑版之后
        val durationMismatchedOrdered = durationMismatched.sortedBy { it.id }
        // 候选口径（起播/切源）只返回**完整版**（clean 组）——词表命中的剪辑/DJ 版、
        // 时长不对的短剪辑/时长窗口外的链接全部不参与起播（2026-11-15 用户实测"音源1
        // 非兜底，2 分多的剪辑版优先级最高"：平台脚本优先级（platformPriority 第一
        // 比较器）会让高优平台的剪辑版压过其他平台的完整原曲，仅沉底不够，必须从候选
        // 剔除）。原曲全失效时宁可走 B站兜底，也不自动播剪辑版；弹层保留全部行供手动切换。
        return if (includeBlacklisted) {
            ordered + clipOrdered + shortOrdered + durationMismatchedOrdered + blacklistedOrdered
        } else {
            ordered
        }
    }

    fun isManual(link: AudioLink): Boolean = link.platform == "local"
}
