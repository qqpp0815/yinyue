package com.yinyue.player.domain.play

import com.yinyue.player.domain.play.PlaybackCoordinator.Companion.corroboratedBaseline
import com.yinyue.player.domain.play.PlaybackCoordinator.Companion.poolClusterDurationMs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 基准被链接池佐证回归（2026-12-05 三 AVD 实锤，第 2 类"大部分触发 B 站兜底"）：
 *
 * 现象：搜索《勇气》返回 52 条链接，起播 0 候选 → 直接 B 站兜底。
 * 取证：`baseline=87000`（87s，组内翻唱/剪辑众数污染实体时长），±5s 窗口把
 * 235~241s 的正常链接全部判成"时长不符"剔除。
 *
 * 修复口径：基准明显短于链接池最大聚集簇时改用簇代表时长；反向（池全是剪辑版，
 * 基准更长）保持原基准——"宁可 B 站兜底也不自动播剪辑版"的既有规则不变。
 */
class CorroboratedBaselineTest {

    /** 8 条 235~241s 的正常池 */
    private val normalPool = listOf(
        239_000L, 236_000L, 239_293L, 239_001L, 239_826L, 241_000L, 235_000L, 238_000L,
    )

    /** 三 AVD 实测《勇气》池：52 条从 28s 到 402s，正常版集中在 235~241s */
    private val realPool = listOf(
        28_000L, 43_000L, 61_000L, 87_000L, 87_000L, 87_000L, 87_000L, 124_316L, 125_000L,
        139_000L, 151_000L, 162_000L, 162_000L, 162_000L, 167_000L, 169_000L, 177_000L,
        177_000L, 203_000L, 210_000L, 213_000L, 213_000L, 223_000L, 226_000L, 235_000L,
        235_000L, 235_000L, 236_000L, 236_000L, 237_000L, 239_000L, 239_000L, 239_000L,
        239_001L, 239_293L, 239_826L, 239_826L, 241_000L, 253_000L, 253_000L, 253_000L,
        256_000L, 294_000L, 330_000L, 330_000L, 330_000L, 330_200L, 363_000L, 363_000L,
        364_000L, 364_000L, 402_000L,
    )

    private fun assertNear(expectedMs: Long, actual: Long?, toleranceMs: Long = 1_000L) {
        assertTrue(
            "expected≈$expectedMs 实际=$actual",
            actual != null && kotlin.math.abs(actual - expectedMs) <= toleranceMs,
        )
    }

    @Test
    fun `被污染的短基准改用池代表时长`() {
        assertNear(239_000L, corroboratedBaseline(87_000L, normalPool))
    }

    @Test
    fun `真实五十二条池的短基准被纠正到正常版簇`() {
        val corrected = corroboratedBaseline(87_000L, realPool)
        assertTrue("纠正后基准必须落在正常版簇，实际=$corrected", corrected in 235_000L..242_000L)
    }

    @Test
    fun `基准与池一致时保持不变`() {
        assertEquals(239_000L, corroboratedBaseline(239_000L, normalPool))
    }

    @Test
    fun `基准更长时保留基准`() {
        // 池里全是 220s 剪辑版，基准 244s：必须保留 244s，继续走兜底而不是播剪辑版
        val clipPool = listOf(220_000L, 221_000L, 219_000L, 220_500L, 220_000L)
        assertEquals(244_000L, corroboratedBaseline(244_000L, clipPool))
    }

    @Test
    fun `晴天249s基准被269s主导池纠正（92_6percent恰好越过旧90percent阈值）`() {
        // 2026-12-05 三 AVD 冒烟实锤：查找表/实体给 249s，池内 34/39 条是 269~270s。
        // 249/269 = 92.6% > 旧阈值 90%，旧口径不纠正 → 34 条正常链接被判"时长不符"
        // → 候选 0 → 三台全部直接落 B 站兜底。
        val sunnyPool = listOf(
            269_000L, 270_000L, 268_000L, 269_500L, 270_500L, 269_000L, 268_500L, 270_000L,
            269_000L, 268_000L, 269_000L, 270_000L, 269_500L, 268_500L, 269_000L, 270_000L,
            249_000L, 333_000L, 218_000L, 136_000L,
        )
        val corrected = corroboratedBaseline(249_000L, sunnyPool)
        assertTrue("基准必须纠正到池主导簇 268~270s，实际=$corrected", corrected in 268_000L..271_000L)
    }

    @Test
    fun `真实二十八条晴天池的249s基准被纠正到268_270s`() {
        // 三 AVD 冒烟原始池：28 条，distinct 时长
        // [269,270,268,65,333,249,299,218,136,116,265,31]，durationMismatch=24
        // → 恰好 4 条落在 249s ±5s 内，其余 24 条是别的版本；其中 17 条集中在 268~270s。
        // 旧口径用「主导簇占全池 60%」，28 条池里 17 条 = 60.7%，卡在阈值边界；噪声再多
        // 两条就跌破 60% 永远不纠正。新口径按「主导簇 17 条 vs 基准支持 4 条」判，稳定成立。
        val sunnyRealPool = buildList {
            repeat(17) { add(listOf(268_000L, 269_000L, 269_500L, 270_000L)[it % 4]) }
            repeat(4) { add(249_000L) }
            addAll(listOf(65_000L, 333_000L, 299_000L, 218_000L, 136_000L, 116_000L, 31_000L))
        }
        assertEquals(28, sunnyRealPool.size)
        assertEquals(24, sunnyRealPool.count { kotlin.math.abs(it - 249_000L) > 5_000L })
        val corrected = corroboratedBaseline(249_000L, sunnyRealPool)
        assertTrue("基准必须纠正到池主导簇 268~270s，实际=$corrected", corrected in 268_000L..271_000L)
    }

    @Test
    fun `真实四十条晴天池的249s基准被纠正（基准仅占少数派）`() {
        // 2026-12-05 三 AVD 实机原始分布（withDur=40，按秒）：
        // 13,31,65,116,116,123,129,134,136,136,136,218,218,239,239,239,248,249,249,
        // 249,249,265,268,268,268,268,269,269,269,270,299,299,299,299,333,333,360,360,462,506
        // 249±5s 只有 5 条（12.5%），265~270 有 9 条（22.5%）——倍数 1.8、占比 12.5%，
        // 旧"主导簇占全池 60%"口径必然不纠正 → 35/40 条被判时长不符 → 直接 B 站兜底。
        val real40 = listOf(
            13_000L, 31_000L, 65_000L, 116_000L, 116_000L, 123_000L, 129_000L, 134_000L,
            136_000L, 136_000L, 136_000L, 218_000L, 218_000L, 239_000L, 239_000L, 239_000L,
            248_000L, 249_000L, 249_000L, 249_000L, 249_000L, 265_000L, 268_000L, 268_000L,
            268_000L, 268_000L, 269_000L, 269_000L, 269_000L, 270_000L, 299_000L, 299_000L,
            299_000L, 299_000L, 333_000L, 333_000L, 360_000L, 360_000L, 462_000L, 506_000L,
        )
        assertEquals(40, real40.size)
        val corrected = corroboratedBaseline(249_000L, real40)
        assertTrue("基准必须纠正到 265~270s，实际=$corrected", corrected in 264_000L..271_000L)
    }

    @Test
    fun `真实二十八条晴天池的249s基准被纠正到完整版簇`() {
        // 同一批数据去掉 12 条后的 28 条池（5556/5558 实测）：
        // 13,31,65,116,123,134,136,218,239,239,248,249,249,249,249,265,268,268,269,
        // 269,270,299,299,299,333,360,360,462,506
        // 249±5s 共 5 条（17.9%），265~270 共 6 条 —— 倍数仅 1.2，但基准是少数派。
        val real28 = listOf(
            13_000L, 31_000L, 65_000L, 116_000L, 123_000L, 134_000L, 136_000L, 218_000L,
            239_000L, 239_000L, 248_000L, 249_000L, 249_000L, 249_000L, 249_000L, 265_000L,
            268_000L, 268_000L, 269_000L, 269_000L, 270_000L, 299_000L, 299_000L, 299_000L,
            333_000L, 360_000L, 360_000L, 462_000L, 506_000L,
        )
        assertEquals(29, real28.size)
        val corrected = corroboratedBaseline(249_000L, real28)
        assertTrue("基准必须纠正到 265~270s，实际=$corrected", corrected in 264_000L..271_000L)
    }

    @Test
    fun `基准是池内多数派时保持不变`() {
        // 反向：249s 占 12/20，完整版簇只有 5 条 → 基准可信，不能被拉到 268s
        val pool = buildList {
            repeat(12) { add(249_000L) }
            repeat(5) { add(269_000L) }
            addAll(listOf(65_000L, 116_000L, 333_000L))
        }
        assertEquals(249_000L, corroboratedBaseline(249_000L, pool))
    }

    @Test
    fun `池主导但基准更长时仍保留基准`() {
        // 反向保护不变：池全是剪辑版时不能把基准拉到剪辑版
        val clipPool = listOf(
            220_000L, 221_000L, 219_000L, 220_500L, 220_000L, 221_000L, 219_500L, 220_000L,
        )
        assertEquals(244_000L, corroboratedBaseline(244_000L, clipPool))
    }

    @Test
    fun `样本不足不做纠正`() {
        assertEquals(87_000L, corroboratedBaseline(87_000L, listOf(239_000L, 236_000L)))
    }

    @Test
    fun `池无有效时长时保持原基准`() {
        assertEquals(87_000L, corroboratedBaseline(87_000L, emptyList()))
        assertEquals(87_000L, corroboratedBaseline(87_000L, listOf(0L, -1L, 5_000L)))
    }

    @Test
    fun `无基准时采用池代表时长`() {
        assertNear(239_000L, corroboratedBaseline(null, normalPool))
    }

    @Test
    fun `池代表时长取最大聚集簇中位数`() {
        assertNear(239_000L, poolClusterDurationMs(normalPool))
        val picked = poolClusterDurationMs(realPool)!!
        assertTrue("真实池必须识别出正常版簇，实际=$picked", picked in 235_000L..242_000L)
    }

    @Test
    fun `池子分成势均力敌两派时返回空`() {
        assertNull(poolClusterDurationMs(listOf(120_000L, 121_000L, 240_000L, 241_000L)))
    }
}