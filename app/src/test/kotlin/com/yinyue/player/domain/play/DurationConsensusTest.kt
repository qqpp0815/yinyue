package com.yinyue.player.domain.play

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 运行期时长共识纠正基准（2026-12-20 真机日志《相见恨晚》实锤）：
 *
 * wy 与 kw 两条**独立平台**流在同一秒内都实测 254s，而查找表/实体持久值只有 232s
 * （单一来源，被错版本污染）。旧口径把两条真实流全剔除，最后放行 229s 的错版本
 * （恰好落在 232±5s 内）——用户听感与歌词不符。
 *
 * 这里钉住共识判据：不同平台互相印证（≤2s）且与当前基准差 >5s 才纠正；同平台重复
 * 不算印证；与基准一致时不动；样本不合理（<60s / >15min）不参与。
 */
class DurationConsensusTest {

    @Test
    fun `wy 与 kw 双平台都报 254s 时纠正被污染的 232s 基准`() {
        val consensus = DurationGuardPolicy.runtimeConsensusBaseline(
            samples = listOf("wy" to 254_000L, "kw" to 254_000L),
            currentBaselineMs = 232_000L,
        )
        assertEquals(254_000L, consensus)
    }

    @Test
    fun `同平台两条 254s 不算跨平台印证`() {
        val consensus = DurationGuardPolicy.runtimeConsensusBaseline(
            samples = listOf("kw" to 254_000L, "kw" to 254_000L),
            currentBaselineMs = 232_000L,
        )
        assertNull("同平台重复不能当独立来源", consensus)
    }

    @Test
    fun `共识与当前基准差在 5s 内不做纠正`() {
        val consensus = DurationGuardPolicy.runtimeConsensusBaseline(
            samples = listOf("wy" to 232_000L, "kw" to 233_000L),
            currentBaselineMs = 232_000L,
        )
        assertNull(consensus)
    }

    @Test
    fun `两平台相差超过 2s 不视为同一版本`() {
        val consensus = DurationGuardPolicy.runtimeConsensusBaseline(
            samples = listOf("wy" to 254_000L, "kw" to 257_000L),
            currentBaselineMs = 232_000L,
        )
        assertNull("跨度 3s 超出同版本容差", consensus)
    }

    @Test
    fun `三平台里两条互相印证即可纠正`() {
        val consensus = DurationGuardPolicy.runtimeConsensusBaseline(
            samples = listOf("wy" to 254_000L, "kw" to 254_000L, "tx" to 60_000L),
            currentBaselineMs = 232_000L,
        )
        assertEquals(254_000L, consensus)
    }

    @Test
    fun `不合理时长样本不参与共识`() {
        val consensus = DurationGuardPolicy.runtimeConsensusBaseline(
            samples = listOf("wy" to 35_000L, "kw" to 35_000L),
            currentBaselineMs = 232_000L,
        )
        assertNull("35s 试听版不是合法歌曲时长", consensus)
    }

    @Test
    fun `共识采用聚集簇里的最短值作为代表`() {
        val consensus = DurationGuardPolicy.runtimeConsensusBaseline(
            samples = listOf("wy" to 254_000L, "kw" to 255_500L),
            currentBaselineMs = 232_000L,
        )
        assertEquals(254_000L, consensus)
    }

    @Test
    fun `无当前基准时共识直接采纳`() {
        val consensus = DurationGuardPolicy.runtimeConsensusBaseline(
            samples = listOf("wy" to 254_000L, "kw" to 254_000L),
            currentBaselineMs = null,
        )
        assertEquals(254_000L, consensus)
    }

    @Test
    fun `起风了 257s 基准不被 312s 单平台错版本拉走`() {
        // 真机日志：起风了基准 257s 是对的，kw 单平台反复返回 312s/325s/179s 错版本。
        // 只有单平台、且与基准差 >5s —— 不能因此改写基准（否则会把错版本放行）。
        val consensus = DurationGuardPolicy.runtimeConsensusBaseline(
            samples = listOf("kw" to 312_000L),
            currentBaselineMs = 257_000L,
        )
        assertNull(consensus)
    }

    @Test
    fun `同版本容差常量与判定阈值符合口径`() {
        assertTrue(
            "同版本容差必须 ≤2s，否则跨版本会被合并",
            DurationGuardPolicy.CONSENSUS_SAME_VERSION_MS <= 2_000L,
        )
        assertTrue(
            "与基准最小差距必须 >5s（与 ±5s 校验同口径）",
            DurationGuardPolicy.CONSENSUS_MIN_BASELINE_GAP_MS >= 5_000L,
        )
    }

    @Test
    fun `九张机现场_244s官方基准不得被220s短版集群拉短`() {
        // 2026-12-21 真机日志：kw 坏池 220/230/205/155s + tx 220s 形成 kw/tx 220s 簇，
        // 旧口径把官网校准的 244s 反拉成 220s 并放行 220s 错版本、持久化污染实体表。
        val consensus = DurationGuardPolicy.runtimeConsensusBaseline(
            samples = listOf(
                "kw" to 220_000L, "kw" to 230_000L, "kw" to 205_000L, "kw" to 155_000L,
                "kw" to 244_000L, "tx" to 220_000L,
            ),
            currentBaselineMs = 244_000L,
        )
        assertNull("绝不把基准拉短到错版本聚集簇", consensus)
    }

    @Test
    fun `双平台共识短于当前基准时不得采纳（方向性不变量）`() {
        assertNull(
            DurationGuardPolicy.runtimeConsensusBaseline(
                samples = listOf("wy" to 220_000L, "kw" to 221_000L),
                currentBaselineMs = 244_000L,
            ),
        )
    }

    @Test
    fun `双平台共识更长时仍按原口径纠正偏短基准`() {
        // 回归保护：相见恨晚 232s → 254s 的向上纠正必须保留
        assertEquals(
            254_000L,
            DurationGuardPolicy.runtimeConsensusBaseline(
                samples = listOf("wy" to 254_000L, "kw" to 254_000L),
                currentBaselineMs = 232_000L,
            ),
        )
    }

}
