package com.yinyue.player.script

import org.junit.Assert.assertEquals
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
}
