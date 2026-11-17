package com.yinyue.player.domain.play

import com.yinyue.player.data.db.entity.AudioLink
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 链接尝试顺序：外置脚本优先级 > 手动 > 本地 > 在线 > 优先级分。
 * 用户要求"切源要按外置音源优先级来"，这条顺序就是它的落地口径。
 */
class SourceOrderingTest {

    private fun link(
        id: Long,
        platform: String,
        score: Int = 30,
        scriptPriority: Int = 0,
        localPath: String? = null,
        responseMs: Long? = 100,
        originTag: Int = -1,
        durationMs: Long? = null,
    ) = AudioLink(
        id = id,
        musicId = 1,
        scriptId = "s",
        platform = platform,
        remoteTrackId = "t$id",
        priorityScore = score,
        scriptPriority = scriptPriority,
        responseTimeMs = responseMs,
        localPath = localPath,
        originTag = originTag,
        durationMs = durationMs,
    )

    private val noLocal: (AudioLink) -> Boolean = { false }

    @Test
    fun `脚本优先级高的平台先尝试`() {
        // 用户把 kg 的脚本上移（priority 9），kw 脚本靠后（priority 1）
        val links = listOf(link(1, "kw", score = 40), link(2, "kg", score = 20))
        val ordered = SourceOrdering.ordered(links, mapOf("kg" to 9, "kw" to 1), noLocal)
        assertEquals(listOf("kg", "kw"), ordered.map { it.platform })
    }

    @Test
    fun `无脚本优先级差异时回落优先级分`() {
        val links = listOf(link(1, "kw", score = 20), link(2, "mg", score = 40))
        val ordered = SourceOrdering.ordered(links, mapOf("kw" to 0, "mg" to 0), noLocal)
        assertEquals(listOf("mg", "kw"), ordered.map { it.platform })
    }

    @Test
    fun `手动导入与本地文件优先于在线自动`() {
        val links = listOf(
            link(1, "kw", score = 43),                 // 在线自动、最高优先级分
            link(2, "kg", score = 10, localPath = "/tmp/a.mp3"), // 本地缓存
            link(3, "local", score = 1, localPath = "/tmp/b.mp3"), // 手动导入
        )
        val ordered = SourceOrdering.ordered(
            links,
            mapOf("kw" to 5, "kg" to 5, "local" to 5),
            localFileExists = { it.localPath != null },
        )
        assertEquals(listOf("local", "kg", "kw"), ordered.map { it.platform })
    }

    @Test
    fun `同一平台多条链接按优先级分与响应时间排序`() {
        val links = listOf(
            link(1, "kw", score = 20, responseMs = 500),
            link(2, "kw", score = 40, responseMs = 900),
            link(3, "kw", score = 20, responseMs = 100),
        )
        val ordered = SourceOrdering.ordered(links, mapOf("kw" to 1), noLocal)
        assertEquals(listOf(2L, 3L, 1L), ordered.map { it.id })
    }


    @Test
    fun `full original ranks above cover while short clip excluded from candidates`() {
        // 2026-11-15 新口径：时长不对的短剪辑从起播候选中剔除（宁缺毋滥），
        // 完整原唱 320K（131）+ 翻唱（41）保留
        val links = listOf(
            link(1, "kw", score = 141, originTag = 1, durationMs = 173_000), // clip
            link(2, "kg", score = 131, originTag = 1, durationMs = 202_000), // full
            link(3, "mg", score = 41, originTag = 0, durationMs = 202_000),  // cover
        )
        val prio = mapOf("kw" to 1, "kg" to 1, "mg" to 1)
        assertEquals(listOf(2L, 3L), SourceOrdering.ordered(links, prio, noLocal).map { it.id })
        // 弹层显示口径（includeBlacklisted=true）：短剪辑沉底保留可见
        val sheet = SourceOrdering.ordered(links, prio, noLocal, includeBlacklisted = true)
        assertEquals(listOf(2L, 3L, 1L), sheet.map { it.id })
    }

    @Test
    fun `sub-90s clip-only original excluded from candidates`() {
        // 2026-11-15 新口径：80s < 90s 绝对阈值 → 视为剪辑，候选剔除；翻唱保留
        val links = listOf(
            link(1, "kw", score = 121, originTag = 1, durationMs = 80_000),
            link(2, "kg", score = 41, originTag = 0, durationMs = 202_000),
        )
        assertEquals(listOf(2L), SourceOrdering.ordered(links, mapOf("kw" to 1, "kg" to 1), noLocal).map { it.id })
    }

    // ── 2026-11-17 候选误杀回归（第 1 轮验证第 2/6 项失败根因）──
    // 误标原唱的 DJ版/0.8x版 在 ±5s 窗口过滤前把 referenceMs 抬高（旧实现取"最长原唱"），
    // 真版被 isShortOriginal 的 ≤90% 比例规则判短剪辑剔除 → 44/52 条链接 0 候选 →
    // B站兜底播 221s 剪辑版（与查找表 244s 差 23s）。
    // 修复：有查找表基准时以基准为参考时长；无基准时参考时长排除版本词命中行。

    @Test
    fun `查找表基准作参考时长 误标原唱的DJ长版不再杀掉真版（九张机复现）`() {
        val links = listOf(
            link(1, "kg", score = 131, originTag = 1, durationMs = 408_000), // 九张机(DJ名龙版) 误标原唱
            link(2, "kw", score = 121, originTag = 1, durationMs = 244_000), // 真版（查找表 244s）
            link(3, "wy", score = 111, originTag = 1, durationMs = 245_500), // 真版 ±5s 内
        )
        val ordered = SourceOrdering.ordered(
            links,
            mapOf("kg" to 1, "kw" to 1, "wy" to 1),
            noLocal,
            baselineDurationMs = 244_000L,
        )
        // DJ 408s 超出 ±5s 窗口被剔除；真版以 244s 为参考不再被判短剪辑 → 0 候选不再复现
        assertEquals(listOf(2L, 3L), ordered.map { it.id })
    }

    @Test
    fun `起风了同根因 0_8x版462s 不再抬高参考时长杀掉 321s 真版`() {
        val links = listOf(
            link(1, "kw", score = 131, originTag = 1, durationMs = 462_000), // 起风了(0.8x版) 误标原唱
            link(2, "kg", score = 121, originTag = 1, durationMs = 321_000), // 真版（查找表 321s）
        )
        val ordered = SourceOrdering.ordered(
            links,
            mapOf("kw" to 1, "kg" to 1),
            noLocal,
            baselineDurationMs = 321_000L,
        )
        assertEquals(listOf(2L), ordered.map { it.id })
    }

    @Test
    fun `无基准时参考时长排除版本词误标行（DJ版不再杀掉真版）`() {
        // displayTitle 回退到 remoteTrackId，用标题触发 ClipNoiseDetector 的 DJ 词命中
        val links = listOf(
            link(1, "kg", score = 131, originTag = 1, durationMs = 408_000)
                .copy(remoteTrackId = "九张机(DJ名龙版)"),
            link(2, "kw", score = 121, originTag = 1, durationMs = 244_000),
        )
        // 候选口径：DJ 版进剪辑组剔除；参考时长=244s（DJ 行不计入 max）→ 真版保留
        assertEquals(
            listOf(2L),
            SourceOrdering.ordered(links, mapOf("kg" to 1, "kw" to 1), noLocal).map { it.id },
        )
        // 弹层显示口径：DJ 版沉底保留可见
        val sheet = SourceOrdering.ordered(
            links, mapOf("kg" to 1, "kw" to 1), noLocal, includeBlacklisted = true,
        )
        assertEquals(listOf(2L, 1L), sheet.map { it.id })
    }

    @Test
    fun `被污染的基准时长（试听版 35s 假命中）不做窗口过滤`() {
        // 弹层路径传入的实体历史值可能是 35s 试听版假命中（起风了实测污染值）；
        // 不可信基准跳过窗口校验（与 StandardDurationResolver 同口径），正常版本不被误杀
        val links = listOf(
            link(1, "kw", score = 121, originTag = 1, durationMs = 321_000),
            link(2, "kg", score = 111, originTag = 1, durationMs = 322_000),
        )
        val ordered = SourceOrdering.ordered(
            links,
            mapOf("kw" to 1, "kg" to 1),
            noLocal,
            baselineDurationMs = 35_000L,
        )
        assertEquals(listOf(1L, 2L), ordered.map { it.id })
    }
}
