package com.yinyue.player.domain.play

import com.yinyue.player.data.db.entity.AudioLink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 拉黑行显示口径测试（用户报告"拉黑后再进切源界面没有发现被拉黑的源，更没有解除按键"，2026-11-08） */
class SourceOrderingBlacklistTest {

    private fun bl(id: Long, score: Int = 30) = AudioLink(
        id = id, musicId = 1, scriptId = "s", platform = "kw", remoteTrackId = "t$id",
        priorityScore = score, blacklisted = true,
    )

    private fun ok(id: Long, score: Int = 30) = AudioLink(
        id = id, musicId = 1, scriptId = "s", platform = "kw", remoteTrackId = "t$id",
        priorityScore = score,
    )

    private val noLocal: (AudioLink) -> Boolean = { false }
    private val prio = mapOf("kw" to 1)

    @Test
    fun `候选口径默认过滤拉黑行`() {
        val ordered = SourceOrdering.ordered(listOf(ok(1), bl(2)), prio, noLocal)
        assertEquals(listOf(1L), ordered.map { it.id })
    }

    @Test
    fun `显示口径保留拉黑行并沉底（全部可用行之后）`() {
        val ordered = SourceOrdering.ordered(
            listOf(bl(2), ok(1), ok(3, score = 10)),
            prio, noLocal, includeBlacklisted = true,
        )
        // 可用行在前（1 分高在前），拉黑行(2)沉底
        assertEquals(listOf(1L, 3L, 2L), ordered.map { it.id })
        assertTrue(ordered.last().blacklisted)
    }

    @Test
    fun `显示口径下拉黑行不参与剪辑分区与优先级排序（固定沉底）`() {
        val ordered = SourceOrdering.ordered(
            listOf(bl(9, score = 999), ok(1)), // 拉黑行分数极高也不该排前
            prio, noLocal, includeBlacklisted = true,
        )
        assertEquals(listOf(1L, 9L), ordered.map { it.id })
    }

    @Test
    fun `全部都是拉黑行时也正常返回（不会清空弹层）`() {
        val ordered = SourceOrdering.ordered(listOf(bl(1), bl(2)), prio, noLocal, includeBlacklisted = true)
        assertEquals(listOf(1L, 2L), ordered.map { it.id })
    }
}
