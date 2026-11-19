package com.yinyue.player.domain.normalize

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.yinyue.domain.normalize.MetadataNormalizer
import com.yinyue.domain.normalize.NormalizerWarmup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * F 修复②的设备级契约（2026-11-20 instrumentation 定位）：opencc4j 繁转简词典
 * 首次调用在冷 Android 进程要 ~3.3s（模拟器实测 keyOf 首次 3326ms / 第二次 1ms），
 * 而该调用在起播热路径上（playInternal → instantBaseline → keyOf）——冷启动第一首
 * 点歌吃光 4.5s 起播预算 → 竞速/慢轮跳过 → B站兜底整曲。
 * 修复 = App.onCreate 后台 NormalizerWarmup.warm()，词典加载挪出起播路径。
 *
 * 本测试在真机/模拟器验证：warm() 之后起播路径的 keyOf 必须回到毫秒级
 * （阈值 500ms：热路径实测 ~1ms，冷首载 ~3326ms，6.6 倍安全边际），
 * 且归一语义与预热前完全一致。
 */
@RunWith(AndroidJUnit4::class)
class NormalizerWarmupDeviceTest {

    @Test
    fun 预热后起播路径keyOf回到毫秒级() {
        // 预热（App.onCreate 已在后台跑过；这里幂等重入确保本测试自足）
        NormalizerWarmup.warm()
        val t0 = System.currentTimeMillis()
        val key = MetadataNormalizer.normalizedKey("九张机", "叶炫清")
        val costMs = System.currentTimeMillis() - t0
        assertEquals("九张机::叶炫清", key)
        assertTrue(
            "预热后 keyOf 耗时 ${costMs}ms 应 < 500ms（冷首载 ~3.3s 会吃光起播预算）",
            costMs < 500,
        )
    }

    @Test
    fun 预热不改变繁简归一语义() {
        NormalizerWarmup.warm()
        assertEquals(
            "繁体输入与简体输入必须同键",
            MetadataNormalizer.normalizedKey("九张机", "叶炫清"),
            MetadataNormalizer.normalizedKey("九張機", "葉炫清"),
        )
        // 起播路径真实调用形态：instantBaseline → keyOf（歌名+歌手归一键）
        assertTrue(MetadataNormalizer.normalizedKey("山水之间", "许嵩").isNotBlank())
    }
}
