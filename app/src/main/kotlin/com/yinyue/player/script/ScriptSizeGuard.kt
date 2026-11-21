package com.yinyue.player.script

/**
 * 脚本全文大小守卫（疑点3b 根因修复，2026-11-21 冒烟空曲库环境实锤）：
 *
 * 批量探测曾把 1,822,710B 的「音乐下载器」脚本导入成功（importScriptForProbe 无长度
 * 预检），而引擎加载层（ScriptManager.MAX_SAFE_SCRIPTTEXT_BYTES=500KB，防 CursorWindow
 * 整行溢出崩溃）永远拒载 → enabledScripts 仍计数 14、引擎只有 13 → 引擎计数永久 13/14，
 * 每次播放触发「引擎未就绪（13/14）」、ensureEngines 因 loadFailedAt 冷却 ~5-16ms 返回
 * （ENGINE_WAIT_BOUNDED_MS 未实际等待）→ 播放链路被永久毒化。
 *
 * 统一口径（三处同源）：
 * ① 导入预检（importScriptForProbe）：超限直接拒绝，不让毒进库；
 * ② 加载兜底（loadEngineNow）：存量超限脚本**禁用**（enabled=false），
 *    enabledScripts 计数回归真实（可加载）引擎数——禁用项在音源列表仍可见；
 * ③ 本守卫（纯函数）：字符数判定（SQLite LENGTH(TEXT) = 字符数，与
 *    userScriptDao.scriptTextLength 同语义），JVM 单测钉死边界。
 */
internal object ScriptSizeGuard {

    /** 与 ScriptManager.MAX_SAFE_SCRIPTTEXT_BYTES 同源：整行装进 CursorWindow 的安全上限 */
    const val MAX_BYTES = 500_000L

    /** 超限判定：字符数口径（与 SQL LENGTH(TEXT) 一致）。 */
    fun isOversize(scriptText: String): Boolean = scriptText.length > MAX_BYTES

    /** 导入拒绝的报错文案（冒烟实锤：1,822,710B 超限脚本必须进不来） */
    fun rejectMessage(scriptText: String): String =
        "脚本全文 ${scriptText.length}B 超过安全上限（${MAX_BYTES}B），拒绝导入（防 CursorWindow 溢出与引擎计数毒化）"
}
