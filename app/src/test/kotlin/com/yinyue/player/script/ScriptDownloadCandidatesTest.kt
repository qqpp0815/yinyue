package com.yinyue.player.script

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 在线导入镜像回退回归（2026-12-05 三 AVD 实锤）：
 *
 * 旧实现首选地址返回非 2xx 时直接抛 `InvalidLxScriptException`，镜像分支
 * （jsDelivr / ghproxy）永远不可达。GitHub raw 在部分 CDN 节点会间歇性 404：
 * 同一 URL 5554 成功、5556/5558 一次 404 即整条导入失败 → 无脚本源 →
 * 起播只能落 B 站兜底（第 2 类问题放大器）。
 *
 * 这里钉住候选顺序：首选原始地址在前，镜像依次兜底。
 */
class ScriptDownloadCandidatesTest {

    @Test
    fun `GitHub raw 地址首选原始地址并按 jsDelivr 分支语法追加镜像`() {
        val url = "https://raw.githubusercontent.com/Lingeng27/lx-music-1010-source/main/1010-mobile.js"
        val candidates = ScriptManager.scriptDownloadCandidates(url)
        assertEquals(url, candidates[0])
        assertTrue(
            "jsDelivr 必须带 @branch（少了 @branch 会 404）：$candidates",
            candidates.contains(
                "https://cdn.jsdelivr.net/gh/Lingeng27/lx-music-1010-source@main/1010-mobile.js",
            ),
        )
        assertTrue(candidates.contains("https://ghproxy.net/$url"))
        assertTrue(candidates.contains("https://gh-proxy.com/$url"))
        assertEquals("候选地址不能重复", candidates.size, candidates.distinct().size)
    }

    @Test
    fun `jsDelivr 镜像不能出现缺分支的旧写法`() {
        val url = "https://raw.githubusercontent.com/a/b/main/c.js"
        val candidates = ScriptManager.scriptDownloadCandidates(url)
        assertTrue(
            "缺少 @branch 的 jsDelivr 写法必然 404，必须全部剔除：$candidates",
            candidates.none { it.contains("cdn.jsdelivr.net/gh/") && !it.substringAfter("/gh/").contains("@") },
        )
    }

    @Test
    fun `非 GitHub raw 地址只有原始候选`() {
        val url = "https://example.com/source.js"
        assertEquals(listOf(url), ScriptManager.scriptDownloadCandidates(url))
    }

    @Test
    fun `非 http 地址没有候选`() {
        assertTrue(ScriptManager.scriptDownloadCandidates("file:///tmp/a.js").isEmpty())
        assertTrue(ScriptManager.scriptDownloadCandidates("").isEmpty())
    }
}