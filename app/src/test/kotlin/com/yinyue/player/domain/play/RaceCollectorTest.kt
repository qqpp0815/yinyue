package com.yinyue.player.domain.play

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * RC2 根因回归（第 1 轮冒烟 J 实锤，2026-11-22）：
 *
 * 旧竞速实现把子任务与收集端包在同一个 `withTimeoutOrNull(budgetMs) { coroutineScope { … } }`
 * 里——超时只是"取消"子协程，而卡在不可取消阻塞调用里的子任务（withContext(IO){阻塞HTTP}）
 * 要等内部超时自然返回才算完成，coroutineScope 必须等全部子任务完成 → 竞速墙钟 =
 * 卡死子任务的完成时刻。实锤：archive1 race#44 7693ms、J 场景 race 9346ms，预算均只有
 * 1600ms → 全局预算被竞速吃光 → 慢轮跳过 → 兜底门禁死锁 → 跳歌。
 *
 * RaceCollector 的结构修复：子任务独立 scope，收集端只在预算内收结果；本组用例用
 * `withContext(Dispatchers.IO) { Thread.sleep }` 模拟"不可取消阻塞调用"（sleep 不响应
 * 中断/取消，与线上卡死形态一致），钉死三条性质：
 * ① 卡死子任务不拖长收集墙钟（预算到期即返回）；
 * ② 冠军落地 + 亚军宽限到期即收场（不等于卡死子任务）；
 * ③ 全部子任务出结论立即收场（不吃满预算）。
 */
class RaceCollectorTest {

    /** 模拟不可取消的阻塞调用：Thread.sleep 不响应协程取消，只能等它自然醒 */
    private suspend fun blockingStall(ms: Long) {
        withContext(Dispatchers.IO) { Thread.sleep(ms) }
    }

    @Test
    fun `RC2 卡死子任务不拖长收集墙钟 预算到期即带着已收结果返回`() {
        val t0 = System.currentTimeMillis()
        val got = kotlinx.coroutines.runBlocking {
            RaceCollector.collectRace(
                budgetMs = 400L,
                maxResults = 3,
                postFirstGraceMs = 300L,
            ) { workerScope, sink ->
                workerScope.launch { // 60ms 后提交冠军
                    kotlinx.coroutines.delay(60)
                    sink.emit("winner")
                    sink.close()
                }
                workerScope.launch { // 卡死 3s：旧实现会拖到 3s 才返回
                    blockingStall(3_000)
                    sink.emit("stuck-late")
                }
            }
        }
        val elapsed = System.currentTimeMillis() - t0
        assertEquals(listOf("winner"), got)
        assertTrue(
            "收集墙钟 $elapsed ms 必须受 400ms 预算硬约束（旧实现被卡死子任务拖到 ~3s）",
            elapsed < 1_500,
        )
    }

    @Test
    fun `RC2 全部子任务卡死且无结果 预算到期返回空`() {
        val t0 = System.currentTimeMillis()
        val got = kotlinx.coroutines.runBlocking {
            RaceCollector.collectRace<String>(
                budgetMs = 300L,
            ) { workerScope, _ ->
                workerScope.launch { blockingStall(2_500) }
                workerScope.launch { blockingStall(2_500) }
            }
        }
        val elapsed = System.currentTimeMillis() - t0
        assertTrue(got.isEmpty())
        assertTrue(
            "预算硬闸：$elapsed ms 必须在 300ms 预算附近返回（旧实现被卡死子任务拖到 ~2.5s）",
            elapsed < 1_500,
        )
    }

    @Test
    fun `冠军落地后亚军宽限到期即收场 不等慢子任务（archive1 race#44 7693ms 同型）`() {
        val t0 = System.currentTimeMillis()
        val got = kotlinx.coroutines.runBlocking {
            RaceCollector.collectRace(
                budgetMs = 3_000L,
                maxResults = 3,
                postFirstGraceMs = 200L,
            ) { workerScope, sink ->
                workerScope.launch {
                    kotlinx.coroutines.delay(50)
                    sink.emit("A")
                    // 冠军已落地；慢子任务 1.5s 后才有第二名 —— 宽限 200ms 内等不到就收场
                    blockingStall(1_500)
                    sink.emit("B")
                    sink.close()
                }
            }
        }
        val elapsed = System.currentTimeMillis() - t0
        assertEquals(listOf("A"), got)
        assertTrue(
            "冠军宽限到期即收场：$elapsed ms（旧实现在 collect 结束后还要 coroutineScope 等卡死子任务）",
            elapsed < 1_200,
        )
    }

    @Test
    fun `全部子任务出结论立即收场 不吃满预算`() {
        val t0 = System.currentTimeMillis()
        val got = kotlinx.coroutines.runBlocking {
            RaceCollector.collectRace<String>(
                budgetMs = 2_000L,
                maxResults = 3,
            ) { workerScope, sink ->
                val pending = AtomicInteger(3)
                val finishOne = { if (pending.decrementAndGet() <= 0) sink.close() }
                repeat(3) { i ->
                    workerScope.launch {
                        kotlinx.coroutines.delay(40L * (i + 1)) // 40/80/120ms 全部失败（不 emit）
                        finishOne()
                    }
                }
            }
        }
        val elapsed = System.currentTimeMillis() - t0
        assertTrue(got.isEmpty())
        assertTrue(
            "通道关闭即收场：$elapsed ms（不应把 2000ms 预算等满）",
            elapsed < 1_000,
        )
    }

    @Test
    fun `亚军按就绪顺序收集且受 maxResults 限制`() {
        val got = kotlinx.coroutines.runBlocking {
            RaceCollector.collectRace(
                budgetMs = 2_000L,
                maxResults = 2,
                postFirstGraceMs = 900L,
            ) { workerScope, sink ->
                workerScope.launch {
                    kotlinx.coroutines.delay(30); sink.emit("first")
                    kotlinx.coroutines.delay(30); sink.emit("second")
                    kotlinx.coroutines.delay(30); sink.emit("third") // 超出 maxResults=2，应被丢弃
                    sink.close()
                }
            }
        }
        assertEquals(listOf("first", "second"), got)
    }

    @Test
    fun `收满 maxResults 或通道关闭都会终止收集循环`() {
        val got = kotlinx.coroutines.runBlocking {
            RaceCollector.collectRace(
                budgetMs = 2_000L,
                maxResults = 5,
            ) { workerScope, sink ->
                workerScope.launch {
                    kotlinx.coroutines.delay(30); sink.emit("a")
                    kotlinx.coroutines.delay(30); sink.emit("b")
                    sink.close() // 只出 2 条就关闭 → 循环应结束而不是等满预算
                }
            }
        }
        assertEquals(listOf("a", "b"), got)
    }

    @Test
    fun `非法参数直接返回空列表`() {
        val noop: (CoroutineScope, RaceCollector.Sink<String>) -> Unit = { _, _ -> }
        val got = kotlinx.coroutines.runBlocking {
            RaceCollector.collectRace(budgetMs = 0L, spawnWorkers = noop)
        }
        val got2 = kotlinx.coroutines.runBlocking {
            RaceCollector.collectRace(budgetMs = 1_000L, maxResults = 0, spawnWorkers = noop)
        }
        assertTrue(got.isEmpty() && got2.isEmpty())
    }
}
