package com.yinyue.player.domain.play

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * RC2 竞速墙钟回归（第 3 轮冒烟 check 8b 实锤，2026-11-22）：
 *
 * 现场：race#47 3772ms > 3200ms（预算 1600ms×2）——发生于设备级 DNS 全断窗口。
 * 取证归因（step4d.log 07:22:39-43）：RaceCollector 收集端硬顶在预算内已返回
 * （07:22:39.394 + 1600ms ≈ 07:22:41.0），race#N 日志却落在 07:22:43.166——
 * 07:22:40-41 整个 app（pid 5132）零日志行 = 共享 Dispatchers.IO 64 线程被阻塞的
 * 脚本取链/探测/CDN 连接全部占满，竞速结束后的续体（race#N 日志 + 结果投递）
 * 排队 ~2.2s。竞速没超预算，是被调度器饿的。
 *
 * 修复：竞速编排（collectRace + race#N 墙钟日志 + 结果返回）迁到独立 2 线程池
 * [RaceDispatch.orchestration]——不承载阻塞网络调用，风暴期永远有空线程。
 * 本测试以可复现的方式钉住该性质：占满共享 IO 池后，竞速编排仍按预算返回。
 */
class RaceDispatchGuardTest {

    @Test
    fun `RC2 共享IO池被阻塞调用占满时 竞速编排仍按预算返回`() = runBlocking {
        // 占满共享 Dispatchers.IO 的全部线程（默认并行度 64；宁多勿少，多余任务排队
        // 恰好模拟风暴期"有任务在等线程"的形态）。阻塞 2.5s > 竞速预算 300ms。
        val ioPermits = 80
        coroutineScope {
            val blockers = (1..ioPermits).map {
                launch(Dispatchers.IO + kotlinx.coroutines.CoroutineName("blocker$it")) {
                    Thread.sleep(2_500L)
                }
            }
            // 给阻塞协程时间真正拿到线程
            Thread.sleep(300L)
            try {
                val t0 = System.currentTimeMillis()
                val collected = withContext(RaceDispatch.orchestration) {
                    // 竞速收集端预算 300ms：worker 在 IO 上排队（池被占满）不 emit，
                    // 收集端必须准时按预算收场——编排路径不得被共享池饿死
                    RaceCollector.collectRace(budgetMs = 300L) { workerScope, sink ->
                        workerScope.launch(Dispatchers.IO) {
                            kotlinx.coroutines.delay(50L)
                            sink.emit("w1")
                        }
                    }
                }
                val elapsed = System.currentTimeMillis() - t0
                assertTrue(
                    "竞速编排被共享 IO 池饿死（elapsed=${elapsed}ms）——race#47 3772ms 形态回归",
                    elapsed < 1_500L,
                )
                // 收集端按预算准时收场：worker 排队未 emit → 空结果即正确（不空也合法，
                // 只要在预算内）
                assertTrue(collected.size <= 1)
            } finally {
                blockers.forEach { it.cancel() }
            }
        }
        // 收尾：让被取消的 blocker 让出线程，避免污染后续测试
        Thread.sleep(100L)
    }

    @Test
    fun `竞速编排调度器独立于共享IO池（专用线程池）`() {
        // 结构钉住：编排不走 Dispatchers.IO 共享池（风暴期被占满的正是它）
        assertFalse(RaceDispatch.orchestration === Dispatchers.IO)
        assertFalse(RaceDispatch.orchestration === Dispatchers.Default)
    }

    @Test
    fun `并发两路竞速编排互不阻塞（2 线程容量覆盖收集端+复核竞速）`() = runBlocking {
        val t0 = System.currentTimeMillis()
        val results = (1..2).map { n ->
            async(RaceDispatch.orchestration) {
                RaceCollector.collectRace(budgetMs = 200L) { workerScope, sink ->
                    workerScope.launch {
                        kotlinx.coroutines.delay(30L)
                        sink.emit("r$n")
                    }
                }
            }
        }.awaitAll()
        val elapsed = System.currentTimeMillis() - t0
        assertEquals(listOf("r1", "r2"), results.map { it.firstOrNull() })
        assertTrue("两路并发竞速编排排队（elapsed=${elapsed}ms）", elapsed < 1_500L)
    }
}
