package com.yinyue.player.script

import com.yinyue.player.script.SourceBatchProber.CacheDecision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P2 死链缓存回归（第 3 轮冒烟 P2 不通过实锤，2026-11-22）：
 *
 * 现场：二轮探测『候选 300，可用 65，死链跳过 235，指纹未变 64，用时 323s』——
 * 活源 sha 缓存秒过（64×1.37s 省时），但 236 条死链全量重探（315s），总耗时仅比
 * 首轮 410s 快 21%，未达『≪首轮』判据。根因：probeScript 抛异常的死链（旧代码
 * `passed != null` 才写 alive=false）漏写缓存 → 死缓存条目无法累积 → SKIP_DEAD 命中≈0。
 *
 * 修复：① 异常类死链与"platforms 空"类（下载失败/引擎超时/无支持平台）同等入缓存
 * （cacheEntryAfterProbe 统一落账）；② 判死结论有时效（DEAD_CACHE_TTL_MS）——网络
 * 中断期误杀的死链必须在时效后重探自愈，alive 结论不受时效约束（sha 门控为准，
 * 用户 v0.13.90 设计：内容没变 = 结论没变）。
 */
class ProbeDeadCacheTest {

    // ---------- ① 异常类死链也落死缓存（cacheEntryAfterProbe） ----------

    @Test
    fun `P2实锤 异常类死链（probeOk=false）必须落死缓存`() {
        val entry = SourceBatchProber.cacheEntryAfterProbe(
            sha = "abc123", nowMs = 1_000L, probeOk = false,
            headerName = null, platformCount = 0, minMs = 0L,
        )
        assertTrue("异常类死链漏写缓存是 236 条全量重探的根因，必须落 alive=false", entry != null)
        assertEquals(false, entry!!.alive)
        assertEquals("abc123", entry.sha)
        assertEquals(1_000L, entry.ts)
    }

    @Test
    fun `platforms空的死链（下载失败·引擎超时）同样落死缓存`() {
        // 旧代码这类已写缓存（passed 非空但 platforms 空）——修复后口径统一，不回退
        val entry = SourceBatchProber.cacheEntryAfterProbe(
            sha = "abc123", nowMs = 1_000L, probeOk = false,
            headerName = "某源", platformCount = 0, minMs = 0L,
        )
        assertEquals(false, entry!!.alive)
    }

    @Test
    fun `判活条目落完整元数据（复用导入零下载依赖它）`() {
        val entry = SourceBatchProber.cacheEntryAfterProbe(
            sha = "abc123", nowMs = 2_000L, probeOk = true,
            headerName = "老王音源", platformCount = 5, minMs = 137L,
        )
        assertEquals(true, entry!!.alive)
        assertEquals("老王音源", entry.headerName)
        assertEquals(5, entry.platformCount)
        assertEquals(137L, entry.minMs)
        assertEquals(2_000L, entry.ts)
    }

    @Test
    fun `sha空白不写缓存（无法指纹对账）`() {
        assertNull(
            SourceBatchProber.cacheEntryAfterProbe(
                sha = "", nowMs = 1_000L, probeOk = false,
                headerName = null, platformCount = 0, minMs = 0L,
            ),
        )
        assertNull(
            SourceBatchProber.cacheEntryAfterProbe(
                sha = "  ", nowMs = 1_000L, probeOk = true,
                headerName = "x", platformCount = 1, minMs = 1L,
            ),
        )
    }

    // ---------- ② 死缓存时效（误杀自愈阀门） ----------

    @Test
    fun `时效量级 7 天（日常探测节奏内死链不再重探，误杀一周内自愈）`() {
        assertEquals(7L * 24 * 60 * 60 * 1000, SourceBatchProber.DEAD_CACHE_TTL_MS)
    }

    @Test
    fun `死缓存时效内 fresh 超时 stale`() {
        val ttl = SourceBatchProber.DEAD_CACHE_TTL_MS
        assertTrue(SourceBatchProber.deadCacheFresh(cachedTs = 1_000L, nowMs = 1_000L + ttl - 1))
        assertFalse(SourceBatchProber.deadCacheFresh(cachedTs = 1_000L, nowMs = 1_000L + ttl))
        // ts 缺失（旧版本缓存无 ts / 损坏条目）视为过期 → 重探
        assertFalse(SourceBatchProber.deadCacheFresh(cachedTs = 0L, nowMs = 1_000L))
        assertFalse(SourceBatchProber.deadCacheFresh(cachedTs = -1L, nowMs = 1_000L))
    }

    // ---------- ③ 组合裁决（sha 门控 × 死缓存时效） ----------

    @Test
    fun `指纹一致的死缓存时效内 → SKIP_DEAD（用户设计：死链直接跳过）`() {
        assertEquals(
            CacheDecision.SKIP_DEAD,
            SourceBatchProber.cacheDecisionWithTtl(
                cachedSha = "abc123", cachedAlive = false,
                cachedTs = 1_000L, treeSha = "abc123",
                nowMs = 1_000L + 60_000L,
            ),
        )
    }

    @Test
    fun `指纹一致的死缓存过期 → REPROBE（DNS全断期误杀的死链自愈）`() {
        assertEquals(
            CacheDecision.REPROBE,
            SourceBatchProber.cacheDecisionWithTtl(
                cachedSha = "abc123", cachedAlive = false,
                cachedTs = 1_000L, treeSha = "abc123",
                nowMs = 1_000L + SourceBatchProber.DEAD_CACHE_TTL_MS,
            ),
        )
    }

    @Test
    fun `判活结论不受时效约束（sha 门控为准，无 ts 也复用）`() {
        assertEquals(
            CacheDecision.REUSE_ALIVE,
            SourceBatchProber.cacheDecisionWithTtl(
                cachedSha = "abc123", cachedAlive = true,
                cachedTs = 0L, treeSha = "abc123",
                nowMs = 1_000L + 10 * SourceBatchProber.DEAD_CACHE_TTL_MS,
            ),
        )
    }

    @Test
    fun `指纹变化仍 REPROBE（源更新必须重探，时效不影响活源口径）`() {
        assertEquals(
            CacheDecision.REPROBE,
            SourceBatchProber.cacheDecisionWithTtl(
                cachedSha = "old", cachedAlive = true,
                cachedTs = 1_000L, treeSha = "new",
                nowMs = 2_000L,
            ),
        )
        assertEquals(
            CacheDecision.REPROBE,
            SourceBatchProber.cacheDecisionWithTtl(
                cachedSha = null, cachedAlive = false,
                cachedTs = 0L, treeSha = "new",
                nowMs = 2_000L,
            ),
        )
    }
}
