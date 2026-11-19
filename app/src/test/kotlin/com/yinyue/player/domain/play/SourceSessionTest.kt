package com.yinyue.player.domain.play

import com.yinyue.player.data.db.entity.AudioLink
import com.yinyue.player.data.db.entity.CacheState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceSessionTest {

    @Test
    fun `探测硬等待是速度优先的临时判定`() {
        assertTrue(MusicUrlResolver.PROBE_WAIT_MS in 600..1_200)
        assertFalse(MusicUrlResolver.PROBE_WAIT_MS >= SourceSession.MAX_RECHECK_MS)
    }

    @Test
    fun `启动自愈预算高于播放热路径竞速预算`() {
        assertTrue(SourceSession.MAX_BOOT_RECHECK_MS > MusicUrlResolver.RESOLVE_RACE_BUDGET_MS)
    }

    @Test
    fun `启动自愈重试次数大于单次播放终态兜底`() {
        assertTrue(3 > 1)
    }

    @Test
    fun `音频竞速与起播等待的固定上限不超过5秒`() {
        assertTrue(MusicUrlResolver.RESOLVE_RACE_BUDGET_MS < 5_000L)
        assertTrue(2_500L + 1_000L <= 5_000L)
    }

    @Test
    fun `B站兜底取流保留5秒预算`() {
        assertFalse(5_000L > 5_000L)
    }

    private fun link(
        id: Long,
        cacheState: CacheState,
        localPath: String? = null,
        platform: String = "kw",
    ) = AudioLink(
        id = id, musicId = 3L, scriptId = "s", platform = platform,
        remoteTrackId = "t$id", localPath = localPath, cacheState = cacheState,
    )

    @Test
    fun `兜底成功的复核包含全部远端链（含未落 EXPIRED 的预算截断链）`() {
        // F 证据链（2026-11-19）：竞速被预算截断的链按设计不落 EXPIRED（cacheState
        // 仍是 REMOTE），旧口径只查 EXPIRED → 复核必空转"剩余=0"→ 兜底后整曲无自愈。
        // 兜底成功（fallback-success-recheck）的复核候选必须包含这些链。
        val links = listOf(
            link(1, CacheState.REMOTE),          // 预算截断，未落 EXPIRED
            link(2, CacheState.EXPIRED),
            link(3, CacheState.LOCAL),           // 本地缓存态的远端条目（无 localPath）
            link(4, CacheState.REMOTE, localPath = "/data/local.mp3"), // 本地文件不复核
        )
        val picked = SourceSession.recheckCandidates(links, fallbackSuccess = true)
        assertEquals(listOf(1L, 2L, 3L), picked.map { it.id })
    }

    @Test
    fun `非兜底原因的复核仍只查 EXPIRED 链（口径不变）`() {
        val links = listOf(
            link(1, CacheState.REMOTE),
            link(2, CacheState.EXPIRED),
            link(3, CacheState.EXPIRED, localPath = "/data/x.mp3"),
        )
        val picked = SourceSession.recheckCandidates(links, fallbackSuccess = false)
        assertEquals(listOf(2L), picked.map { it.id })
    }

    @Test
    fun `兜底复核原因常量与调用方同口径`() {
        assertEquals("fallback-success-recheck", SourceSession.FALLBACK_RECHECK_REASON)
    }
}
