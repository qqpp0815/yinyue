package com.yinyue.script

/**
 * 不可信脚本静态预检（2026-11-17 SIGSEGV 根因，tombstone 实锤）：
 * 社区候选脚本含超深嵌套表达式（`((((…))))` 千层混淆），QuickJS 递归下降解析器
 * （js_parse_expr_binary 自递归）在进入求值前的**解析阶段**就打爆 native 线程栈——
 * `Fatal signal 11 (SIGSEGV), code 2 (SEGV_ACCERR) … likely due to stack overflow`。
 * 这是解析期崩溃，引擎层超时/锁/线程都无法拦截，必须在喂给 QuickJS 之前静态拒绝。
 *
 * 防线：① 总大小上限；② 代码嵌套深度上限（先剥离字符串字面量与注释再扫描，
 * 避免被字符串里的括号误伤；正则字面量罕见超限，接受误杀）。
 * 正常混淆脚本嵌套深度普遍 < 50；阈值取 120 留足余量。
 */
object ScriptGuard {

    /** 脚本总大小上限（字节）：正常音源脚本 < 500KB */
    const val MAX_SOURCE_BYTES: Int = 2 * 1024 * 1024

    /** 代码嵌套深度上限：`(` `[` `{` 的最大同时嵌套层数 */
    const val MAX_NESTING_DEPTH: Int = 120

    class RejectedException(message: String) : Exception(message)

    /**
     * 校验脚本源码：不合规抛 [RejectedException]（调用方按失败候选处理，
     * 不得再送入 QuickJS——解析爆栈是 native crash，无法兜底恢复）。
     */
    fun validate(script: String) {
        if (script.length > MAX_SOURCE_BYTES) {
            throw RejectedException(
                "脚本过大（${script.length} > $MAX_SOURCE_BYTES 字符），疑似混淆/恶意构造",
            )
        }
        val depth = maxCodeNestingDepth(script)
        if (depth > MAX_NESTING_DEPTH) {
            throw RejectedException(
                "脚本嵌套过深（$depth > $MAX_NESTING_DEPTH 层），会导致解析器栈溢出（SIGSEGV）",
            )
        }
    }

    /**
     * 剥离字符串/注释后的最大括号嵌套深度。
     * 显式模式栈扫描：栈顶决定当前语义——
     *  `'` 单引号串 / `"` 双引号串 / `` ` `` 模板串 / `/` 块注释 / `{` 模板串内 ${…} 表达式。
     * 模板 `${…}` 内是代码态：括号照常计层，闭合 `}` 退层并回到模板串态。
     * 行注释不入栈（扫到行尾即止）。未闭合构造统一扫到串尾（防御畸形输入）。
     */
    internal fun maxCodeNestingDepth(script: String): Int {
        var max = 0
        var depth = 0
        var i = 0
        val n = script.length
        val modes = ArrayDeque<Char>()
        while (i < n) {
            val c = script[i]
            when (modes.lastOrNull()) {
                '\'' -> when {
                    c == '\\' -> i += 2
                    c == '\'' -> { modes.removeLast(); i++ }
                    else -> i++
                }
                '"' -> when {
                    c == '\\' -> i += 2
                    c == '"' -> { modes.removeLast(); i++ }
                    else -> i++
                }
                '`' -> when {
                    c == '\\' -> i += 2
                    c == '`' -> { modes.removeLast(); i++ }
                    c == '$' && i + 1 < n && script[i + 1] == '{' -> {
                        // 模板串内 ${…}：进入代码态，与普通代码一样计层
                        modes.addLast('{')
                        depth++
                        if (depth > max) max = depth
                        i += 2
                    }
                    else -> i++
                }
                '/' -> when {
                    c == '*' && i + 1 < n && script[i + 1] == '/' -> { modes.removeLast(); i += 2 }
                    else -> i++
                }
                '{' -> when {
                    // 模板 ${ 表达式结束：退层 + 退回模板串态
                    c == '}' -> { modes.removeLast(); depth--; i++ }
                    c == '`' -> { modes.addLast('`'); i++ }
                    // 表达式内的括号照常计层
                    c == '(' || c == '[' -> { depth++; if (depth > max) max = depth; i++ }
                    c == ')' || c == ']' -> { if (depth > 0) depth--; i++ }
                    // 表达式内的对象字面量 {…}：各占一帧，'}' 逐一弹出
                    c == '{' -> { modes.addLast('{'); depth++; if (depth > max) max = depth; i++ }
                    // 表达式内的注释
                    c == '/' && i + 1 < n && script[i + 1] == '/' -> {
                        while (i < n && script[i] != '\n') i++
                    }
                    c == '/' && i + 1 < n && script[i + 1] == '*' -> { modes.addLast('/'); i += 2 }
                    else -> i++
                }
                // 代码态（栈空）
                null -> when {
                    c == '\'' -> { modes.addLast('\''); i++ }
                    c == '"' -> { modes.addLast('"'); i++ }
                    c == '`' -> { modes.addLast('`'); i++ }
                    c == '/' && i + 1 < n && script[i + 1] == '/' -> {
                        while (i < n && script[i] != '\n') i++
                    }
                    c == '/' && i + 1 < n && script[i + 1] == '*' -> { modes.addLast('/'); i += 2 }
                    c == '(' || c == '[' || c == '{' -> { depth++; if (depth > max) max = depth; i++ }
                    c == ')' || c == ']' || c == '}' -> { if (depth > 0) depth--; i++ }
                    else -> i++
                }
            }
            if (i < 0) break // 防御：转义跳越越界（i+=2 恰在末尾时下一次循环退出）
        }
        return max
    }
}
