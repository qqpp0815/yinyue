package com.yinyue.script

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-11-17 A 类 SIGABRT 回归（第 1 轮验证第 8 项）：
 * quickjs-kt 1.0.15 的 `QuickJs.create` → JNI `initGlobals` 会对**进程级 static** `_cls_*`
 * （jni_globals_generated.c `set_cls_unit` 等）做 `DeleteGlobalRef(旧) + NewGlobalRef(新)`，
 * 库自身无锁——多引擎并发 create×create / create×evaluate 交叉时，后到者删到已被释放的
 * 句柄 → `stale reference with serial number 2 v. current 3` JNI abort（设备实测批量探测
 * PROBE_CONCURRENCY=4，1/4 会话崩，栈：set_cls_unit ← QuickJs.initGlobals，见
 * .e2e/crash_buf.txt）。此前 v0.13.77 的哨兵只封住了 close 的 count→0 clear 路径，
 * 防不住 create 交叉——即本轮残留崩溃。
 * 修复：进程级生命周期闸门（create 独占写锁；evaluate/defineBinding/close 持读锁）。
 *
 * 本模块是纯 JVM 模块，quickjs-kt 解析为 jvm 变体（自带桌面 natives）——单测跑的是与
 * 设备同源的 libquickjs JNI 代码。这里把批量探测的形态压缩到单测规模：多轮 8 引擎
 * 并发 load（create 竞态）+ 各自 resolve（evaluate 竞态）+ use 结束 close（与它引擎
 * create/evaluate 交叉）。修复后必须全部成功且无死锁；修复前该场景与设备崩溃同源
 * （同族进程级 static 双删竞态）。
 */
class LxScriptEngineConcurrencyTest {

    /** 纯本地脚本：inited 即回报，handler 直接算 md5 返回（无网络，确定性） */
    private val script = """
        /**
         * @name 并发探测源
         * @version 1.0.0
         */
        lx.on(lx.EVENT_NAMES.request, async function ({ source, action, info }) {
          if (action === 'musicUrl' && source === 'kw') {
            return 'https://example.com/' + lx.utils.crypto.md5(info.musicInfo.songmid) + '.mp3';
          }
        });
        lx.send(lx.EVENT_NAMES.inited, {
          sources: { kw: { type: 'music', actions: ['musicUrl'], qualitys: ['128k'] } }
        });
    """.trimIndent()

    private fun musicInfo(mid: String) = """{"songmid":"$mid","name":"并发测试"}"""

    @Test
    fun `多引擎并发 load+resolve+close 不崩不挂（create 竞态闸门）`() = runBlocking {
        withTimeout(180_000) {
            repeat(3) { round ->
                val loaded = List(8) { engineIdx ->
                    async(Dispatchers.IO) {
                        LxScriptEngine().use { engine ->
                            engine.load(
                                script,
                                LxCurrentScriptInfo(name = "并发源$engineIdx", version = "1.0.0"),
                            )
                            val payload = engine.initedPayload
                            assertTrue("引擎 $engineIdx 未收到 inited", payload != null)
                            assertEquals("music", payload!!.sources.getValue("kw").type)
                            // 与其它引擎的 evaluate / create 并发取链（AsyncFunctionBinding 提交 + 泵推进）
                            val url = engine.resolveMusicUrl("kw", "128k", musicInfo("e$engineIdx"))
                            assertTrue(
                                "引擎 $engineIdx 返回异常 URL: $url",
                                url.startsWith("https://example.com/") && url.endsWith(".mp3"),
                            )
                        } // use 结束触发 close，与其它引擎 create/evaluate 交叉
                    }
                }.awaitAll()
                assertEquals(8, loaded.size)
            }
        }
    }

    /**
     * 闸门语义反向验证：写锁只罩住 create 的毫秒级窗口，读读并发不受影响——
     * 多引擎同时做长求值时必须能真并发（若闸门误做成全局互斥，这里会被串行化拖超时）。
     */
    @Test
    fun `evaluate 走读锁 多引擎长求值真并发`() = runBlocking {
        withTimeout(60_000) {
            val rounds = 4
            val elapsed = List(rounds) { engineIdx ->
                async(Dispatchers.IO) {
                    LxScriptEngine().use { engine ->
                        engine.load(script, LxCurrentScriptInfo(name = "并发源$engineIdx", version = "1.0.0"))
                        val started = System.nanoTime()
                        // 50ms 纯 JS 空转：真并发下 4 引擎总耗时 ≈ 单次；全局互斥则 ≈ 累加
                        engine.evalForTest<String>(
                            "(function(){var t=Date.now();while(Date.now()-t<50);return 'ok';})()",
                        )
                        System.nanoTime() - started
                    }
                }
            }.awaitAll()
            // 4 个 50ms 求值若被闸门串行化 ≈ 200ms+；真并发（各自引擎线程持读锁并行）
            // 在毫秒级完成。给 3 倍余量防 CI 抖动，串行化实现必然超线。
            val maxNs = elapsed.max()
            assertTrue(
                "evaluate 被闸门串行化？max=${maxNs / 1_000_000}ms",
                maxNs < 150_000_000L,
            )
        }
    }
}
