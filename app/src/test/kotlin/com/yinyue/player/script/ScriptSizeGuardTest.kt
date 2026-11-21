package com.yinyue.player.script

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 脚本全文大小守卫回归（疑点3b 根因修复，2026-11-21 冒烟空曲库环境实锤）：
 *
 * 批量探测曾把 1,822,710B 的「音乐下载器」脚本导入成功（importScriptForProbe 无长度
 * 预检），而加载层 500KB 上限永远拒载 → enabledScripts 仍计 14、引擎只有 13 → 引擎
 * 计数永久 13/14：每次播放触发「引擎未就绪（13/14）」、ensureEngines 因 loadFailedAt
 * 冷却 ~5-16ms 返回（ENGINE_WAIT_BOUNDED_MS=2500 未实际等待）→ 播放链路被永久毒化。
 *
 * 修复三处同源：导入预检拒绝（ScriptSizeGuard.isOversize）+ 存量超限禁用
 * （loadEngineNow/connectTest → setEnabled(false)）+ 本测试钉死字符口径边界。
 */
class ScriptSizeGuardTest {

    // ---------- 边界：与加载层 MAX_SAFE_SCRIPTTEXT_BYTES(500KB) 同源 ----------

    @Test
    fun `恰好 500KB 不超限（与加载层上限完全对齐）`() {
        val text = "x".repeat(500_000)
        assertFalse(ScriptSizeGuard.isOversize(text))
        assertEquals(ScriptSizeGuard.MAX_BYTES, 500_000L)
    }

    @Test
    fun `超过 500KB 一个字符即超限`() {
        assertTrue(ScriptSizeGuard.isOversize("x".repeat(500_001)))
    }

    @Test
    fun `冒烟实锤的 1_822_710B 超限脚本必须被拒`() {
        val oversized = "x".repeat(1_822_710)
        assertTrue(ScriptSizeGuard.isOversize(oversized))
        assertTrue(ScriptSizeGuard.rejectMessage(oversized).contains("1_822_710".replace("_", "")))
    }

    @Test
    fun `正常体量脚本不超限（常用洛雪脚本 10-200KB）`() {
        assertFalse(ScriptSizeGuard.isOversize("x".repeat(1)))
        assertFalse(ScriptSizeGuard.isOversize("x".repeat(10_000)))
        assertFalse(ScriptSizeGuard.isOversize("x".repeat(200_000)))
    }
}
