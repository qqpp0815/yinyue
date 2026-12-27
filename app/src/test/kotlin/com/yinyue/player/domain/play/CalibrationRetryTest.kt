package com.yinyue.player.domain.play

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 官方时长校准重试门回归（第 3 轮冒烟疑点2/疑点3 实锤，2026-11-28）：
 *
 * 实锤链路（设备 DB 取证）：重建歌单的搜索行自带剪辑版元数据 → music_entity
 * `九张机|叶炫清|220000`（真版 244s）。旧版 lookup 官网查询**瞬态失败**（首播时
 * 网络未就绪/限频）后把 fallback 播种进会话表（table[key]=220000）→
 * calibrateInBackground 的 containsKey 早退把官方校准**整会话封死** →
 * 候选窗口过滤（SourceOrdering ±5s）+ 起播 ±5s 校验双双用 220s 自指基准 →
 * 220s 剪辑版全曲畅行（03:40×2 实测）。
 *
 * 修复：失败只记时刻不播种（table 只收官方权威值）；冷却后每次起播后台重试，
 * 命中即把基准升级为官方值并写回实体。本测试钉住重试门口径。
 */
class CalibrationRetryTest {

    @Test
    fun `从未失败过 → 放行（首播即查官方）`() {
        assertTrue(StandardDurationResolver.calibrationRetryAllowed(null, nowMs = 10_000_000L))
    }

    @Test
    fun `冷却期内 → 拦（防每曲重复查询轰炸搜索接口）`() {
        val now = 10_000_000L
        assertFalse(StandardDurationResolver.calibrationRetryAllowed(now - 1L, now))
        assertFalse(StandardDurationResolver.calibrationRetryAllowed(now - 59_999L, now))
    }

    @Test
    fun `冷却已过 → 放行（瞬态失败可恢复，基准可升级为官方值）`() {
        val now = 10_000_000L
        assertTrue(
            StandardDurationResolver.calibrationRetryAllowed(
                now - StandardDurationResolver.RETRY_COOLDOWN_MS, now,
            ),
        )
        assertTrue(StandardDurationResolver.calibrationRetryAllowed(now - 61_000L, now))
    }

    @Test
    fun `冷却窗量级（60s：一次起播间隔内至多一次重试）`() {
        assertEquals(60_000L, StandardDurationResolver.RETRY_COOLDOWN_MS)
    }

    @Test
    fun `instantBaseline 口径不回归：表未命中时回退实体值（可信域内）`() {
        assertNull(
            "表未命中且实体缺时长 → null（无可信基准，校验整段跳过并留痕）",
            StandardDurationResolver.instantBaseline("校准重试测试曲", "歌手X", null),
        )
        assertEquals(
            "表未命中但实体有时长 → 实体值（未校准窗口的基准，仍是旧口径）",
            220_000L,
            StandardDurationResolver.instantBaseline("校准重试测试曲", "歌手X", 220_000L),
        )
        // 防御性清理（instantBaseline 回退路径不写表，此处保证测试独立性）
        StandardDurationResolver.table.remove(StandardDurationResolver.keyOf("校准重试测试曲", "歌手X"))
    }

    /**
     * 写回目标键覆盖两种建实体键模式（第 3 轮冒烟配套修复，5556 实机实证）：
     * 搜索建的实体 normalizedKey 是 SONG_ONLY 形（'九张机'，设备 DB 实测），
     * 旧版 lookup 写回只用 SONG_AND_ARTIST 键查 → 永远 miss → 官方校准写回从未落库
     * （表命中 244s 后实体仍 220000）。修复后两种键依次找。本测试钉住两键不同
     * （miss 形态真实存在）且 keyOf 口径不变。
     */
    @Test
    fun `写回查找覆盖两种键模式（SONG_ONLY 建实体 vs SONG_AND_ARTIST 查找）`() {
        val songArtist = com.yinyue.domain.normalize.MetadataNormalizer.normalizedKey(
            "九张机", "叶炫清", com.yinyue.domain.normalize.MetadataNormalizer.DedupMode.SONG_AND_ARTIST,
        )
        val songOnly = com.yinyue.domain.normalize.MetadataNormalizer.normalizedKey(
            "九张机", "叶炫清", com.yinyue.domain.normalize.MetadataNormalizer.DedupMode.SONG_ONLY,
        )
        assertTrue(
            "两种键模式必须可区分（否则旧版写回 miss 形态不成立、本修复无的放矢）",
            songArtist != songOnly,
        )
        assertEquals(
            "keyOf 对外口径不变（SONG_AND_ARTIST）",
            songArtist,
            StandardDurationResolver.keyOf("九张机", "叶炫清"),
        )
    }
}
