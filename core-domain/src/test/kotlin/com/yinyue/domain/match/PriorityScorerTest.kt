package com.yinyue.domain.match

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 优先级算法测试：对齐 v1.0 §5.2 公式与规则3 的四级序 */
class PriorityScorerTest {

    @Test
    fun `打分公式 原唱x100 加 音质x10 加 来源权重`() {
        // 原唱无损（音源1）：1*100 + 4*10 + 1 = 141
        assertEquals(141, PriorityScorer.score(4, PriorityScorer.ORIGINAL, "kw"))
        // 原唱320K：100 + 30 + 1 = 131
        assertEquals(131, PriorityScorer.score(3, PriorityScorer.ORIGINAL, "wy"))
        // 翻唱无损：0 + 40 + 1 = 41（低于任何原唱档位）
        assertEquals(41, PriorityScorer.score(4, PriorityScorer.COVER, "kw"))
        // 未知原唱128K：0 + 20 + 1 = 21（**未知不奖不罚**——它可能是原唱，
        //  旧实现 -1*100 = -79 把大量 UNKNOWN 链接沉到已确认翻唱之后，
        //  正是"原唱识别异常、原唱没优先"的来源，2026-10-24 修正）
        assertEquals(21, PriorityScorer.score(2, PriorityScorer.UNKNOWN_ORIGIN, "kg"))
        // MV 音轨（来源权重 0）原唱无损：100 + 40 + 0 = 140
        assertEquals(140, PriorityScorer.score(4, PriorityScorer.ORIGINAL, "bilibili"))
    }

    @Test
    fun `未知不惩罚 同音质与翻唱同分 但原唱照旧压过一切`() {
        val unknownHq = PriorityScorer.score(4, PriorityScorer.UNKNOWN_ORIGIN, "kw") // 0+40+1 = 41
        val coverHq = PriorityScorer.score(4, PriorityScorer.COVER, "kw")            // 41
        val originalHq = PriorityScorer.score(4, PriorityScorer.ORIGINAL, "kw")      // 141
        // 未知与同音质翻唱同分（不惩罚），但绝不低于翻唱
        assertEquals(coverHq, unknownHq)
        assertTrue(originalHq > unknownHq)
        // 未知高音质 必须高于 已确认翻唱低音质（旧实现 -79 < 21，违背"未知可能是原唱"）
        assertTrue(unknownHq > PriorityScorer.score(2, PriorityScorer.COVER, "kw"))
    }

    @Test
    fun `四级优先级序 原唱高音质 大于 原唱低音质 大于 翻唱高音质 大于 翻唱低音质`() {
        val originalHq = PriorityScorer.score(4, PriorityScorer.ORIGINAL, "kw")   // 100+40+1 = 141
        val originalLq = PriorityScorer.score(2, PriorityScorer.ORIGINAL, "kw")   // 100+20+1 = 121
        val coverHq = PriorityScorer.score(4, PriorityScorer.COVER, "kw")         // 0+40+1 = 41
        val coverLq = PriorityScorer.score(2, PriorityScorer.COVER, "kw")         // 0+20+1 = 21
        assertTrue(originalHq > originalLq)
        assertTrue(originalLq > coverHq)   // 关键：原唱低音质 必须高于 翻唱高音质（旧公式做不到）
        assertTrue(coverHq > coverLq)
        // 官方四级序按"先原唱后音质"，由 tier 标签体现
        assertEquals("原唱高音质", PriorityScorer.tier(PriorityScorer.ORIGINAL, 4))
        assertEquals("原唱低音质", PriorityScorer.tier(PriorityScorer.ORIGINAL, 2))
        assertEquals("翻唱高音质", PriorityScorer.tier(PriorityScorer.COVER, 4))
        assertEquals("翻唱低音质", PriorityScorer.tier(PriorityScorer.COVER, 2))
    }

    @Test
    fun `排序键 分数优先 再脚本优先级 再响应时间`() {
        data class L(val id: String, val q: Int, val o: Int, val p: String, val sp: Int, val rt: Long?)

        val cmp = PriorityScorer.comparator<L>(
            qualityOf = { it.q },
            originalOf = { it.o },
            platformOf = { it.p },
            scriptPriorityOf = { it.sp },
            responseTimeOf = { it.rt },
        )
        val list = listOf(
            L("low", q = 2, o = PriorityScorer.UNKNOWN_ORIGIN, p = "kw", sp = 9, rt = 100),
            L("hqSlow", q = 4, o = PriorityScorer.ORIGINAL, p = "kw", sp = 1, rt = 900),
            L("hqFast", q = 4, o = PriorityScorer.ORIGINAL, p = "kw", sp = 5, rt = 500),
            L("mid", q = 3, o = PriorityScorer.ORIGINAL, p = "wy", sp = 9, rt = 200),
        )
        val sorted = list.sortedWith(cmp).map { it.id }
        // 分最高的是 hqSlow/hqFast（同分），脚本优先级 5 > 1 → hqFast 在前
        assertEquals(listOf("hqFast", "hqSlow", "mid", "low"), sorted)
    }

    @Test
    fun `来源权重 音源1平台为1 其他为0`() {
        assertEquals(1, PriorityScorer.sourceWeight("kw"))
        assertEquals(1, PriorityScorer.sourceWeight("wy"))
        assertEquals(0, PriorityScorer.sourceWeight("bilibili"))
        assertEquals(0, PriorityScorer.sourceWeight("local"))
        assertEquals(0, PriorityScorer.sourceWeight("douyin_parse"))
    }

    @Test
    fun `新增平台按注册表自动获得音源1权重`() {
        // 模拟：注册表里有 kw 与新增平台 newfm，没有 bilibili
        val registered = setOf("kw", "wy", "newfm")
        val weight: (String) -> Int = { p -> PriorityScorer.audioSourceWeight(p) { it in registered } }
        assertEquals(1, weight("newfm")) // 新增平台自动按音源1 参与排序
        assertEquals(1, weight("kw"))
        assertEquals(0, weight("bilibili")) // MV 音轨仍为 0
        // 注册表判定：新平台得分 = 内置平台同规格得分（而不是被当作 0 权重）
        assertEquals(
            PriorityScorer.score(4, PriorityScorer.ORIGINAL, "kw"),
            PriorityScorer.score(4, PriorityScorer.ORIGINAL, sourceWeight = weight("newfm")),
        )
    }

    @Test
    fun `源分档遵循手动大于本地大于在线自动`() {
        // 用户规则：兜底导入（手动）优先级最高，其次本地缓存/下载，最后在线自动（脚本取链/B站匹配）
        assertEquals(
            PriorityScorer.TIER_MANUAL,
            PriorityScorer.sourceTier(isManualImport = true, hasLocalFile = true),
        )
        assertEquals(
            PriorityScorer.TIER_MANUAL,
            PriorityScorer.sourceTier(isManualImport = true, hasLocalFile = false),
        )
        assertEquals(
            PriorityScorer.TIER_LOCAL,
            PriorityScorer.sourceTier(isManualImport = false, hasLocalFile = true),
        )
        assertEquals(
            PriorityScorer.TIER_AUTO,
            PriorityScorer.sourceTier(isManualImport = false, hasLocalFile = false),
        )
        assertTrue(PriorityScorer.TIER_MANUAL > PriorityScorer.TIER_LOCAL)
        assertTrue(PriorityScorer.TIER_LOCAL > PriorityScorer.TIER_AUTO)
    }



    @Test
    fun `short original clip detection - absolute and relative`() {
        // absolute: shorter than 90s always short
        assertTrue(PriorityScorer.isShortOriginal(PriorityScorer.ORIGINAL, 60_000L))
        assertTrue(PriorityScorer.isShortOriginal(PriorityScorer.ORIGINAL, 89_999L))
        // absolute boundary: 90s exactly is not short
        assertFalse(PriorityScorer.isShortOriginal(PriorityScorer.ORIGINAL, 90_000L))
        // without reference, long durations are treated as full
        assertFalse(PriorityScorer.isShortOriginal(PriorityScorer.ORIGINAL, 300_000L))
        // missing / zero / non-original are never short
        assertFalse(PriorityScorer.isShortOriginal(PriorityScorer.ORIGINAL, null))
        assertFalse(PriorityScorer.isShortOriginal(PriorityScorer.ORIGINAL, 0L))
        assertFalse(PriorityScorer.isShortOriginal(PriorityScorer.COVER, 30_000L))
        assertFalse(PriorityScorer.isShortOriginal(PriorityScorer.UNKNOWN_ORIGIN, 30_000L))
    }

    @Test
    fun `relative short original - clip longer than 90s but clearly shorter than full version`() {
        // hongzhaoyuan scene: full ~202s (3:22), clip 173s (2:53) -> diff 29s, ratio 85.6% -> short
        assertTrue(PriorityScorer.isShortOriginal(PriorityScorer.ORIGINAL, 173_000L, 202_000L))
        // small diff is not short (Live vs studio variance)
        assertFalse(PriorityScorer.isShortOriginal(PriorityScorer.ORIGINAL, 190_000L, 202_000L))
        // longer than reference is full
        assertFalse(PriorityScorer.isShortOriginal(PriorityScorer.ORIGINAL, 205_000L, 202_000L))
        // null reference -> not short (fallback to absolute rule only)
        assertFalse(PriorityScorer.isShortOriginal(PriorityScorer.ORIGINAL, 173_000L, null))
    }

    @Test
    fun `时长排序 完整原唱优先于短版原唱 短版原唱仍高于翻唱`() {
        data class L(val id: String, val o: Int, val q: Int, val p: String, val sp: Int, val rt: Long?, val dur: Long?)
        val cmp = PriorityScorer.comparator<L>(
            qualityOf = { it.q },
            originalOf = { it.o },
            platformOf = { it.p },
            scriptPriorityOf = { it.sp },
            responseTimeOf = { it.rt },
        )
        // 同分：完整原唱(300s) 与 短版原唱(60s) 都应排在翻唱之前；两者之间靠 SourceOrdering 的时长键
        val fullOriginal = L("full", o = PriorityScorer.ORIGINAL, q = 4, p = "kw", sp = 1, rt = 100, dur = 300_000)
        val shortOriginal = L("short", o = PriorityScorer.ORIGINAL, q = 4, p = "kw", sp = 1, rt = 100, dur = 60_000)
        val cover = L("cover", o = PriorityScorer.COVER, q = 4, p = "kw", sp = 9, rt = 100, dur = 300_000)
        val sorted = listOf(cover, shortOriginal, fullOriginal).sortedWith(cmp).map { it.id }
        // comparator 只看分数：原唱两档同分（都在翻唱之前）；短版/完整版之间由 SourceOrdering 的时长键区分
        assertTrue(sorted.indexOf("full") < sorted.indexOf("cover"))
        assertTrue(sorted.indexOf("short") < sorted.indexOf("cover"))
        // 短版原唱与完整原唱之间由 SourceOrdering 的时长键区分（isShortOriginal）
        assertTrue(PriorityScorer.isShortOriginal(shortOriginal.o, shortOriginal.dur, 300_000L))
        assertFalse(PriorityScorer.isShortOriginal(fullOriginal.o, fullOriginal.dur, 300_000L))
    }
}

class ClipNoiseDetectorTest {
    @Test
    fun `DJ版剪辑Remix命中`() {
        org.junit.Assert.assertTrue(ClipNoiseDetector.isClipOrEdit("红昭愿 DJ版"))
        org.junit.Assert.assertTrue(ClipNoiseDetector.isClipOrEdit("红昭愿 (DJ版)"))
        org.junit.Assert.assertTrue(ClipNoiseDetector.isClipOrEdit("红昭愿 Remix"))
        org.junit.Assert.assertTrue(ClipNoiseDetector.isClipOrEdit("红昭愿 剪辑版"))
        org.junit.Assert.assertTrue(ClipNoiseDetector.isClipOrEdit("红昭愿 现场版"))
        org.junit.Assert.assertTrue(ClipNoiseDetector.isClipOrEdit("红昭愿 伴奏"))
        org.junit.Assert.assertTrue(ClipNoiseDetector.isClipOrEdit("红昭愿 live"))
        org.junit.Assert.assertTrue(ClipNoiseDetector.isClipOrEdit("红昭愿 DJ"))
    }

    @Test
    fun `正常完整版与纯DJ词不误伤`() {
        org.junit.Assert.assertFalse(ClipNoiseDetector.isClipOrEdit("红昭愿"))
        org.junit.Assert.assertTrue(ClipNoiseDetector.isClipOrEdit("晴天 (Live版)"))
        org.junit.Assert.assertFalse(ClipNoiseDetector.isClipOrEdit(null))
        org.junit.Assert.assertFalse(ClipNoiseDetector.isClipOrEdit(""))
        org.junit.Assert.assertTrue(ClipNoiseDetector.isClipOrEdit("晴天 Live")) // 裸 live 也命中
    }

    @Test
    fun `DJ 作为独立完整词命中`() {
        // "DJ" 单独出现在标题（如 "DJ" 单曲）也应识别为 DJ 版
        org.junit.Assert.assertTrue(ClipNoiseDetector.isClipOrEdit("DJ"))
    }

    @Test
    fun `真实酷狗标题不误伤完整版`() {
        org.junit.Assert.assertFalse(ClipNoiseDetector.isClipOrEdit("勇气"))
        org.junit.Assert.assertFalse(ClipNoiseDetector.isClipOrEdit("勇气 (CCTV音乐频道)"))
        org.junit.Assert.assertFalse(ClipNoiseDetector.isClipOrEdit("勇气 (2025 Remastered)"))
        org.junit.Assert.assertFalse(ClipNoiseDetector.isClipOrEdit("勇气 (雷鬼版)"))
        org.junit.Assert.assertTrue(ClipNoiseDetector.isClipOrEdit("勇气 (Live)"))
        org.junit.Assert.assertTrue(ClipNoiseDetector.isClipOrEdit("勇气 (2009台北新年城跨年晚会现场)"))
    }
}
