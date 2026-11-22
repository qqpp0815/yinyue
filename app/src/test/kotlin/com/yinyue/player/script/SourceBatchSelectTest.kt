package com.yinyue.player.script

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 批量探测导入选择回归（2026-11-22 用户指出"可用 66 只导入 30"缺陷）：
 * ① 硬上限 30 把 36 条已探活源白白丢弃（MAX_IMPORTS 30→60）；
 * ② 同名候选不跳过则 importScriptForProbe 原地覆盖不新增——5 个候选仓库互相搬运
 *    同名源，探测结果"导入 30"全为同名头部替换，源池零增长（真机/模拟器实锤）。
 */
class SourceBatchSelectTest {

    private fun cand(
        name: String,
        headerName: String?,
        platforms: Int,
        responseMs: Long,
    ): CandidateScript = CandidateScript(
        name = name,
        url = "https://example.com/$name",
        headerName = headerName,
        platforms = (1..platforms).map { PlatformProbe("p$it", responseMs) },
    )

    @Test
    fun `同名候选跳过 不再原地覆盖（源池净增长）`() {
        val healthy = listOf(
            cand("a.js", "老王音源", 3, 200),
            cand("b.js", "老王音源", 5, 100), // 与已导入的"老王音源"同名——跳过
            cand("c.js", "新源C", 2, 300),
        )
        val selected = SourceBatchProber.selectForImport(healthy, existingNames = setOf("老王音源"), maxImports = 60)
        assertEquals(listOf("新源C"), selected.map { it.headerName })
    }

    @Test
    fun `同名判定大小写不敏感`() {
        val healthy = listOf(cand("a.js", "LinuxMusic", 5, 100))
        val selected = SourceBatchProber.selectForImport(healthy, existingNames = setOf("linuxmusic"), maxImports = 60)
        assertTrue(selected.isEmpty())
    }

    @Test
    fun `按平台覆盖数降序再按最快响应时间升序`() {
        val healthy = listOf(
            cand("a.js", "A", 1, 50),
            cand("b.js", "B", 3, 900),
            cand("c.js", "C", 2, 100),
        )
        val selected = SourceBatchProber.selectForImport(healthy, existingNames = emptySet(), maxImports = 60)
        assertEquals(listOf("B", "C", "A"), selected.map { it.headerName })
    }

    @Test
    fun `上限截断生效（60）`() {
        val healthy = (1..66).map { cand("s$it.js", "源$it", 1, 100L + it) }
        val selected = SourceBatchProber.selectForImport(healthy, existingNames = emptySet(), maxImports = 60)
        assertEquals(60, selected.size)
    }

    @Test
    fun `全部同名则选择为空（不浪费导入名额）`() {
        val healthy = listOf(cand("a.js", "已导入", 5, 100), cand("b.js", "已导入", 3, 200))
        val selected = SourceBatchProber.selectForImport(healthy, existingNames = setOf("已导入"), maxImports = 60)
        assertTrue(selected.isEmpty())
    }

    @Test
    fun `headerName 缺失时保守放行（同名兜底由 importScriptForProbe 覆盖）`() {
        val healthy = listOf(cand("a.js", null, 5, 100))
        val selected = SourceBatchProber.selectForImport(healthy, existingNames = setOf("任意"), maxImports = 60)
        assertEquals(1, selected.size)
    }

    // ---------- 流式导入判定（2026-11-22 "导入要 15 分钟" 改造） ----------

    @Test
    fun `流式导入 配额未满且非同名 → 当场落库`() {
        assertTrue(
            SourceBatchProber.shouldStreamImport(
                headerName = "新源C", importedNames = setOf("已导入A"), imported = 3, maxImports = 60,
            ),
        )
    }

    @Test
    fun `流式导入 配额满 → 停止导入提前收工`() {
        assertFalse(
            SourceBatchProber.shouldStreamImport(
                headerName = "新源C", importedNames = emptySet(), imported = 60, maxImports = 60,
            ),
        )
    }

    @Test
    fun `流式导入 同名（存量或批内）→ 跳过不重复落库`() {
        assertFalse(
            SourceBatchProber.shouldStreamImport(
                headerName = "已导入A", importedNames = setOf("已导入a"), imported = 3, maxImports = 60,
            ),
        )
        assertFalse(
            SourceBatchProber.shouldStreamImport(
                headerName = "  批内B  ", importedNames = setOf("批内b"), imported = 3, maxImports = 60,
            ),
        )
    }

    @Test
    fun `流式导入 headerName 缺失 → 保守放行（同名兜底由 importScriptForProbe 覆盖）`() {
        assertTrue(
            SourceBatchProber.shouldStreamImport(
                headerName = null, importedNames = setOf("任意"), imported = 0, maxImports = 60,
            ),
        )
    }

    // ---------- 批内同名塌缩（第 3 轮冒烟 check0 实锤，2026-11-22） ----------
    // probe#1 弹窗『候选 300，可用 70，导入 56』但 user_script 仅落库 10 行：
    // selectForImport 只对探测前 existingNames 去重，healthy 内部 5 个候选仓库互相搬运
    // 的同名源在导入循环里彼此原地替换（importScriptForProbe 同名分支返回 entity），
    // 每条都被计入 imported → 计数虚增 56 vs 真实 10 行。修复：排序后按名键塌缩，
    // 每个名字只留排序最优一条，imported 计数=真实落库行数。

    @Test
    fun `check0 实锤 批内同名互相搬运只留最优一条（导入数=落库行数）`() {
        // 5 个仓库的同名镜像源（探测都会通过）：旧规则逐条导入=逐条原地替换=计数 5 行实为 1 行
        val healthy = listOf(
            cand("r1-x.js", "音乐下载器", 3, 400),
            cand("r2-x.js", "音乐下载器", 5, 100), // 平台最多响应最快 → 排序最优，留这条
            cand("r3-x.js", "音乐下载器", 4, 200),
            cand("r4-x.js", "音乐下载器", 3, 300),
            cand("r5-x.js", "音乐下载器", 2, 500),
        )
        val selected = SourceBatchProber.selectForImport(healthy, existingNames = emptySet(), maxImports = 60)
        assertEquals("批内同名必须塌缩为 1 条（旧规则 5 条全部导入=5 次原地替换，计数 5 落库 1）", 1, selected.size)
        assertEquals("音乐下载器", selected.single().headerName)
        assertEquals("塌缩必须保留排序最优（平台覆盖最多/响应最快）的那条", "r2-x.js", selected.single().name)
    }

    @Test
    fun `批内同名塌缩后 不同名源互不挤压（计数=不同名数）`() {
        val healthy = listOf(
            cand("a1.js", "念心音源", 5, 100),
            cand("a2.js", "念心音源", 3, 200), // 同名镜像 → 塌缩
            cand("b1.js", "西瓜聚合源", 4, 150),
            cand("b2.js", "西瓜聚合源", 2, 300), // 同名镜像 → 塌缩
            cand("c1.js", "Ciallo", 2, 250),
        )
        val selected = SourceBatchProber.selectForImport(healthy, existingNames = emptySet(), maxImports = 60)
        // 5 条健康候选 → 3 个不同名 → 导入 3 = 落库 3 行（probe#1 的 56 vs 10 修复口径）
        assertEquals(listOf("念心音源", "西瓜聚合源", "Ciallo"), selected.map { it.headerName })
    }

    @Test
    fun `头名缺失的候选不参与同名塌缩（按 url 区分，不同内容互不误杀）`() {
        val healthy = listOf(
            cand("a.js", null, 3, 100),
            cand("b.js", null, 2, 200),
        )
        val selected = SourceBatchProber.selectForImport(healthy, existingNames = emptySet(), maxImports = 60)
        assertEquals(2, selected.size)
    }

    @Test
    fun `check0 弹窗口径复算 70 可用 10 不同名 → 选择恰 10 条（导入数=落库行数）`() {
        // probe#1 现场：70 只可用中 5 个仓库互相搬运同名源，实际只有 10 个不同名——
        // 旧规则逐条导入=56 次"导入"只落库 10 行；新规则塌缩后选择恰等于不同名数，
        // 弹窗『导入 N』与 run-as sqlite count(user_script) 恒等。
        val healthy = (1..70).map { i ->
            cand("repo${(i - 1) % 7 + 1}/s${(i - 1) / 7 + 1}.js", "源${(i - 1) / 7 + 1}", (i % 5) + 1, 100L + i)
        }
        val selected = SourceBatchProber.selectForImport(healthy, existingNames = emptySet(), maxImports = 60)
        assertEquals("70 条可用塌缩后必须恰 10 个不同名（=落库行数，不再出现 56 vs 10）", 10, selected.size)
        assertEquals(10, selected.map { it.headerName }.distinct().size)
    }
}


// ---------- sha 指纹缓存裁决（2026-11-22 用户设计：未更新直接跳过） ----------

class ProbeCacheDecisionTest {

    @Test
    fun `指纹一致且上轮判活 → 复用结论零网络进可用列表`() {
        assertEquals(
            SourceBatchProber.CacheDecision.REUSE_ALIVE,
            SourceBatchProber.cacheDecision(cachedSha = "abc123", cachedAlive = true, treeSha = "abc123"),
        )
    }

    @Test
    fun `指纹一致且上轮判死 → 直接跳过（不下载不探测）`() {
        assertEquals(
            SourceBatchProber.CacheDecision.SKIP_DEAD,
            SourceBatchProber.cacheDecision(cachedSha = "abc123", cachedAlive = false, treeSha = "abc123"),
        )
    }

    @Test
    fun `指纹变化（源更新）或首次出现 → 重新探测`() {
        assertEquals(
            SourceBatchProber.CacheDecision.REPROBE,
            SourceBatchProber.cacheDecision(cachedSha = "old", cachedAlive = true, treeSha = "new"),
        )
        assertEquals(
            SourceBatchProber.CacheDecision.REPROBE,
            SourceBatchProber.cacheDecision(cachedSha = null, cachedAlive = false, treeSha = "new"),
        )
    }
}
