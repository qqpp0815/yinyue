package com.yinyue.script

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 不可信脚本静态预检：社区脚本超深嵌套表达式会把 QuickJS 递归下降解析器的
 * native 线程栈打爆（2026-11-17 tombstone：js_parse_expr_binary 自递归 →
 * SEGV_ACCERR "likely due to stack overflow"）。ScriptGuard 必须在进 QuickJS
 * 之前拒收这类脚本；同时不能误伤正常脚本（字符串/注释里的括号不算层）。
 */
class ScriptGuardTest {

    @Test
    fun `正常音源脚本放行`() {
        ScriptGuard.validate(
            """
            var lx = { on: function(){}, send: function(){} };
            lx.on('request', async function (a) { return 'https://x.com/' + a.mid; });
            lx.send('inited', { sources: { kw: { type: 'music', actions: ['musicUrl'], qualitys: ['128k'] } } });
            """.trimIndent(),
        )
    }

    @Test
    fun `超深嵌套拒收`() {
        // 1000 层括号嵌套：直接进 QuickJS 会 SIGSEGV（解析期），必须被静态拒绝
        val deep = "var x = " + "(".repeat(1000) + "1" + ")".repeat(1000) + ";void 0"
        try {
            ScriptGuard.validate(deep)
            fail("深度嵌套脚本应被拒收")
        } catch (e: ScriptGuard.RejectedException) {
            assertTrue(e.message!!.contains("嵌套过深"))
        }
    }

    @Test
    fun `临界深度边界一致`() {
        // 恰好 120 层（= 上限）：放行
        val atLimit = "var x = " + "(".repeat(120) + "1" + ")".repeat(120) + ";void 0"
        ScriptGuard.validate(atLimit)
        // 121 层：拒收
        val over = "var x = " + "(".repeat(121) + "1" + ")".repeat(121) + ";void 0"
        try {
            ScriptGuard.validate(over)
            fail("121 层应拒收")
        } catch (e: ScriptGuard.RejectedException) {
        }
    }

    @Test
    fun `字符串内的括号不计层`() {
        // 字符串里塞 5000 个左括号：解析器按字面量处理，不构成递归，不应误杀
        val inString = "var s = \"" + "(".repeat(5000) + "\";void 0"
        ScriptGuard.validate(inString)
        val depth = ScriptGuard.maxCodeNestingDepth(inString)
        assertEquals(0, depth)
    }

    @Test
    fun `注释内的括号不计层`() {
        val inComment = "// ((((((((\n/* )))))))) */\nvar x = (1 + 2);void 0"
        assertEquals(1, ScriptGuard.maxCodeNestingDepth(inComment))
    }

    @Test
    fun `转义引号不破坏字符串剥离`() {
        val escaped = "var s = \"a\\\"b((((\"; void 0"
        assertEquals(0, ScriptGuard.maxCodeNestingDepth(escaped))
    }

    @Test
    fun `超大脚本拒收`() {
        val huge = "var x = 1;" + "y++;".repeat(600_000) // ~2.4MB
        try {
            ScriptGuard.validate(huge)
            fail("超大脚本应被拒收")
        } catch (e: ScriptGuard.RejectedException) {
            assertTrue(e.message!!.contains("脚本过大"))
        }
    }

    @Test
    fun `模板串内表达式计层`() {
        // `${` 计 1 层，表达式内两层括号 → 最大 3
        val tpl = "var s = \u0060\${(1 + (2))}\u0060; void 0"
        assertEquals(3, ScriptGuard.maxCodeNestingDepth(tpl))
    }
}
