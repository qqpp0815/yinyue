package com.yinyue.player.domain.play

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * RC1/RC2/RC3 的设备级集成契约（第 1 轮冒烟 J 实锤，2026-11-22）：
 * 竞速墙钟受预算硬约束（卡死子任务不拖长收集）、冠军保底起播窗、预算饥饿慢轮与
 * 兜底门禁解锁的组合语义。在真机/模拟器上跑真实 Dispatchers.IO 与真实时钟。
 */
@RunWith(AndroidJUnit4::class)
class RaceBudgetHardCapDeviceTest {

    /** 模拟不可取消的阻塞调用（Thread.sleep 不响应协程取消，与线上卡死形态一致） */
    private suspend fun blockingStall(ms: Long) {
        withContext(Dispatchers.IO) { Thread.sleep(ms) }
    }

    @Test
    fun 设备端竞速预算硬闸_卡死子任务不拖长收集墙钟() {
        val t0 = System.currentTimeMillis()
        val got = runBlocking {
            RaceCollector.collectRace(
                budgetMs = 400L,
                maxResults = 3,
                postFirstGraceMs = 300L,
            ) { workerScope, sink ->
                workerScope.launch {
                    kotlinx.coroutines.delay(60)
                    sink.emit("winner")
                    sink.close()
                }
                workerScope.launch {
                    blockingStall(3_000) // 卡死：旧结构会把收集端拖到 ~3s
                    sink.emit("stuck-late")
                }
            }
        }
        val elapsed = System.currentTimeMillis() - t0
        assertEquals(listOf("winner"), got)
        assertTrue("设备端收集墙钟 $elapsed ms 必须受 400ms 预算硬约束", elapsed < 1_500)
    }

    @Test
    fun 设备端全败场景_全部出结论即收场_不吃满预算() {
        val t0 = System.currentTimeMillis()
        val got = runBlocking {
            RaceCollector.collectRace<String>(
                budgetMs = 2_000L,
            ) { workerScope, sink ->
                repeat(4) { i ->
                    workerScope.launch {
                        kotlinx.coroutines.delay(50L * (i + 1)) // 全部失败（不 emit）
                        sink.close() // 最后一个 close 生效，其余幂等失败
                    }
                }
            }
        }
        val elapsed = System.currentTimeMillis() - t0
        assertTrue(got.isEmpty())
        assertTrue("全败应在 ~200ms 内收场而非等满 2s 预算，实际 $elapsed ms", elapsed < 1_000)
    }

    @Test
    fun 设备端冠军起播窗_预算耗尽时保底本地窗() {
        val now = System.currentTimeMillis()
        val exhaustedGlobal = now + 567L // 复现现场：候选准备 2700ms + 竞速 1233ms 后的剩余
        val deadline = PlaybackCoordinator.winnerStartDeadline(exhaustedGlobal, now)
        assertEquals(now + PlaybackCoordinator.AWAIT_START_TIMEOUT_MS, deadline)
        assertTrue(deadline > exhaustedGlobal)
    }

    @Test
    fun 设备端预算饥饿慢轮与门禁组合语义() {
        // 饥饿 + 已真实尝试 → 饥饿慢轮放行；其后仍失败 → 门禁放行兜底
        assertTrue(PlaybackCoordinator.starvationSlowRoundAllowed(round = 0, attemptedAnyScript = true))
        assertFalse(PlaybackCoordinator.starvationSlowRoundAllowed(round = 0, attemptedAnyScript = false))
        assertTrue(
            PlaybackCoordinator.fallbackGateDecision(
                autoSwitch = true, hasScript = true, noCandidatesLeft = false,
                slowRoundsRun = 1, starvedButAttempted = true,
            ),
        )
        // 无饥饿轮时门禁原口径不变（F 根因保护不松动）
        assertFalse(
            PlaybackCoordinator.fallbackGateDecision(
                autoSwitch = true, hasScript = true, noCandidatesLeft = false,
                slowRoundsRun = 1, starvedButAttempted = false,
            ),
        )
    }
}
