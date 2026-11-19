package com.yinyue.domain.normalize

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 归一层预热测试（F 根因修复②，2026-11-20）：
 * opencc4j 繁转简（ZhConverterUtil.toSimple）首次调用要在进程内加载整本 OpenCC 词典，
 * 冷进程实测 ~3.3s（模拟器 instrumentation：keyOf 首次 3326ms，第二次 1ms）。
 * 该首载若发生在起播热路径的 keyOf（playInternal → instantBaseline → keyOf）就把
 * 4.5s 起播预算吃光 → 竞速/慢轮跳过 → B站兜底整曲（F）。修复 = 进程启动后台
 * NormalizerWarmup.warm()，一次性词典加载挪出起播路径。
 *
 * 本组测试钉住：预热幂等、预热不改变任何归一语义（繁体样本与简体样本同键口径）。
 */
class NormalizerWarmupTest {

    @Test
    fun `预热后归一键语义不变`() {
        NormalizerWarmup.warm()
        // 简体歌名+歌手：起播路径的真实输入形态
        assertEquals("九张机::叶炫清", MetadataNormalizer.normalizedKey("九张机", "叶炫清"))
        // 繁体输入与简体输入必须同键（繁转简语义不能因预热丢失）
        assertEquals(
            MetadataNormalizer.normalizedKey("九张机", "叶炫清"),
            MetadataNormalizer.normalizedKey("九張機", "葉炫清"),
        )
    }

    @Test
    fun `预热幂等：重复调用无副作用且结果稳定`() {
        NormalizerWarmup.warm()
        val key1 = MetadataNormalizer.normalizedKey("红昭愿", "音阙诗听")
        NormalizerWarmup.warm()
        NormalizerWarmup.warm()
        val key2 = MetadataNormalizer.normalizedKey("红昭愿", "音阙诗听")
        assertEquals(key1, key2)
    }

    @Test
    fun `预热后起播路径的 keyOf 快于冷首载量级（JVM 相对口径）`() {
        // 钉相对口径：第二次调用必须显著快于第一次（词典只加载一次）。
        // 桌面 JVM 上首载可能只有几十 ms（Android 冷进程才放大到 3.3s），
        // 所以这里不断言绝对阈值，只断言 warm 后的调用不慢于首次调用的 1/2，
        // 防止有人把词典加载改回每次调用都走。
        val t0 = System.nanoTime()
        MetadataNormalizer.normalizedKey("山水之间", "许嵩")
        val firstMs = (System.nanoTime() - t0) / 1_000_000
        NormalizerWarmup.warm()
        val t1 = System.nanoTime()
        repeat(100) { MetadataNormalizer.normalizedKey("山水之间", "许嵩") }
        val avgWarmMs = (System.nanoTime() - t1) / 1_000_000 / 100.0
        assertTrue(
            "warm 后单次 keyOf 均值 ${avgWarmMs}ms 不应慢于首载 ${firstMs}ms 的一半（词典应只加载一次）",
            avgWarmMs <= firstMs / 2.0 || avgWarmMs <= 5.0,
        )
    }
}
