package com.yinyue.player.domain.play

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 时长校验剔除后的三条记账（2026-12-20 真机日志 v0.14.19 回归实锤）：
 *
 * 真机 23:39:26 与 23:40:21 两轮把**同一批**坏链（kw 312s / kw 325s / kg 65s / kw 12s）
 * 反复踢掉，日志同时给出「已剔平台={}」恒空——说明 `verifyStreamDuration` 的剔除分支
 * 在 v0.14.13「URL 级拒收」改造时丢了三条记账：
 *  ① `MusicUrlResolver.rejectUrl(url)`（URL 级拒收 TTL 30min，否则 comboCache/锁里的坏链
 *     下一轮又被复用）；
 *  ② `platformRejectsBySong[platform]++`（否则同平台坏池永远不降级：山水之间 kw 连踢
 *     213s/229s 后仍排第一）；
 *  ③ `hadDurationReject = true`（否则连切模式「有剔除就保留慢轮」恒 false）。
 *
 * 这里用源码级断言钉住三条记账都在剔除分支里（该分支在 suspend 协程里，直接单测需要
 * 整个 PlayerController/DB 环境；同类回归已用源码断言钉住过）。
 */
class DurationRejectAccountingTest {

    private fun coordinatorSource(): String =
        javaClass.classLoader!!.getResource("../../src/main/kotlin/com/yinyue/player/domain/play/PlaybackCoordinator.kt")
            ?.readText()
            ?: run {
                // 回退：从工程相对路径读（单元测试工作目录 = 模块目录）
                val f = java.io.File("src/main/kotlin/com/yinyue/player/domain/play/PlaybackCoordinator.kt")
                if (f.exists()) f.readText() else java.io.File("app/src/main/kotlin/com/yinyue/player/domain/play/PlaybackCoordinator.kt").readText()
            }

    @Test
    fun `剔除分支必须做 URL 级拒收与平台计数与连切标记三条记账`() {
        val src = coordinatorSource()
        val idx = src.indexOf("时长偏差 stream=")
        assertTrue("找不到剔除日志锚点", idx > 0)
        val window = src.substring(idx, minOf(src.length, idx + 2600))
        assertTrue(
            "剔除分支必须 MusicUrlResolver.rejectUrl(url)：否则 comboCache/锁里的坏链下一轮又被复用",
            window.contains("MusicUrlResolver.rejectUrl(resolvedUrl)"),
        )
        assertTrue(
            "剔除分支必须累计平台剔除计数：否则「已剔平台={}」恒空，同平台坏池永不降级",
            window.contains("platformRejectsBySong.getOrPut(musicId)"),
        )
        assertTrue(
            "剔除分支必须置 hadDurationReject = true：否则连切模式「有剔除就保留慢轮」恒 false",
            window.contains("hadDurationReject = true"),
        )
    }

    @Test
    fun `hadDurationReject 不能被声明后从不赋值`() {
        val src = coordinatorSource()
        assertFalse(
            "hadDurationReject 必须至少被赋值一次（历史缺陷：只声明从未赋值，连切保留慢轮恒不生效）",
            !src.contains("hadDurationReject = true"),
        )
    }
}
