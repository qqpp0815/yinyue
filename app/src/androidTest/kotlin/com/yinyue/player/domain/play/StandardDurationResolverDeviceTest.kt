package com.yinyue.player.domain.play

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * F 修复的设备级契约（2026-11-19，模拟器 6/6 复现「冷启动首曲整曲停留 B站兜底」）：
 * 起播路径的查找表基准获取必须零阻塞——官网精确匹配查询（wy→kg→kw→tx，单平台预算 6s，
 * 冷启动首曲实测 ~4s）后台化，不得占用 TOTAL_BOOT_BUDGET_MS。
 * 本测试在真机/模拟器上用真实 Context 验证：
 * 1. calibrateInBackground 立即返回（不阻塞起播线程，后台校准跑多久都不影响）；
 * 2. 调用返回瞬间 instantBaseline 就能给出基准（实体聚合众数，零网络成本）；
 * 3. 会话表已有基准时 calibrateInBackground 走快路径直接返回（无重复查询）。
 */
@RunWith(AndroidJUnit4::class)
class StandardDurationResolverDeviceTest {

    private val song = "设备测试曲·起播零阻塞"
    private val artist = "设备测试歌手"

    private fun key(): String = StandardDurationResolver.keyOf(song, artist)

    @Test
    fun 起播路径基准获取零阻塞_官网校准后台化() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        try {
            StandardDurationResolver.table.remove(key())

            val t0 = System.currentTimeMillis()
            StandardDurationResolver.calibrateInBackground(context, song, artist, 240_000L)
            val callMs = System.currentTimeMillis() - t0
            assertTrue(
                "calibrateInBackground 必须立即返回（后台校准不得阻塞起播），实际 ${callMs}ms",
                callMs < 200,
            )

            // 调用返回瞬间即可拿到基准：后台校准还在跑（或失败）都不影响本播
            val baseline = StandardDurationResolver.instantBaseline(song, artist, 240_000L)
            assertEquals("表未命中时应回退实体持久值（聚合众数）", 240_000L, baseline)
        } finally {
            StandardDurationResolver.table.remove(key())
        }
    }

    @Test
    fun 会话表已有基准时校准走快路径() {
        try {
            StandardDurationResolver.table[key()] = 244_000L
            val t0 = System.currentTimeMillis()
            StandardDurationResolver.calibrateInBackground(
                ApplicationProvider.getApplicationContext<Context>(), song, artist, 240_000L,
            )
            val callMs = System.currentTimeMillis() - t0
            assertTrue("快路径应立即返回，实际 ${callMs}ms", callMs < 200)
            assertEquals("已有校准值不被回退值覆盖", 244_000L, StandardDurationResolver.instantBaseline(song, artist, 111_000L))
        } finally {
            StandardDurationResolver.table.remove(key())
        }
    }
}
