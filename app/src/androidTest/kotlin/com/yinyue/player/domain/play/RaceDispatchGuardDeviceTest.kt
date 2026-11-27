package com.yinyue.player.domain.play

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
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
import org.junit.runner.RunWith

/**
 * RC2 竞速编排修复的设备集成回归（第 3 轮冒烟 check 8b 实锤 race#47 3772ms，2026-11-22）：
 *
 * 在被测 app 的**真实进程**里复现风暴形态——占满共享 Dispatchers.IO（脚本取链/探测/CDN
 * 阻塞调用所在池），验证竞速编排（RaceCollector.collectRace + race#N 墙钟测量）跑在
 * [RaceDispatch.orchestration] 专用线程池上、不被共享池饿死：竞速必须在预算内收场，
 * 续体（墙钟日志/结果投递）不再排队 2.2s。这是 JVM 侧 RaceDispatchGuardTest 的
 * 设备版——验证真实 Android 运行时线程拓扑下的同一性质。
 */
@RunWith(AndroidJUnit4::class)
class RaceDispatchGuardDeviceTest {

    @Test
    fun ioPoolSaturatedRaceOrchestrationStillHonorsBudget() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue(context != null)
        coroutineScope {
            // 占满共享 IO 池（设备/模拟器默认并行度 64；宁多勿少模拟风暴期排队形态）
            val blockers = (1..80).map {
                launch(Dispatchers.IO) { Thread.sleep(2_500L) }
            }
            // 给阻塞协程时间真正拿到线程
            Thread.sleep(400L)
            try {
                val t0 = System.currentTimeMillis()
                val collected = withContext(RaceDispatch.orchestration) {
                    RaceCollector.collectRace(budgetMs = 300L) { workerScope, sink ->
                        workerScope.launch(Dispatchers.IO) {
                            kotlinx.coroutines.delay(50L)
                            sink.emit("w1")
                        }
                    }
                }
                val elapsed = System.currentTimeMillis() - t0
                assertTrue(
                    "竞速编排被共享 IO 池饿死（elapsed=${elapsed}ms）——race#47 3772ms 形态在设备上回归",
                    elapsed < 1_500L,
                )
                assertTrue(collected.size <= 1)
            } finally {
                blockers.forEach { it.cancel() }
            }
        }
    }

    @Test
    fun raceOrchestrationRunsOnDedicatedCtlThreads() = runBlocking {
        val threadName = withContext(RaceDispatch.orchestration) {
            Thread.currentThread().name
        }
        assertTrue(
            "竞速编排必须落在专用 YY-RaceCtl 线程（实际：$threadName）——独立于共享 IO 池是 RC2 修复的结构前提",
            threadName.startsWith("YY-RaceCtl"),
        )
        assertFalse(threadName.startsWith("DefaultDispatcher"))
    }

    @Test
    fun concurrentRaceOrchestrationsDoNotBlockEachOther() = runBlocking {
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
