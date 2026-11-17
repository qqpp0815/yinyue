package com.yinyue.player.script

import com.yinyue.script.LxCurrentScriptInfo
import com.yinyue.script.LxScriptEngine
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 设备端 A 类 SIGABRT 回归（2026-11-17 第 1 轮验证第 8 项）：
 * quickjs-kt 1.0.15 的 `QuickJs.create` → JNI `initGlobals` 对进程级 static `_cls_*`
 * （set_cls_unit 等）做 DeleteGlobalRef(旧)+NewGlobalRef(新)，无锁。多引擎并发
 * create×create / create×evaluate 交叉时删到 stale 句柄 → ART 报
 * "invalid global reference (stale reference with serial number)" SIGABRT（进程死亡，
 * 栈 .e2e/crash_buf.txt）。修复 = 进程级生命周期闸门（create 独占写锁，
 * evaluate/defineBinding/close 持读锁）。
 *
 * 只有真机/模拟器的 ART 会在删 stale 全局引用时带序列号校验直接 abort——桌面 JVM 单测
 * （core-script LxScriptEngineConcurrencyTest）跑同源 natives 但无该检测，故这里补设备端
 * 等价场景：纯本地脚本（无网络），多轮多引擎并发 load+resolve+close，任何一次 stale 双删
 * 都会让 instrumentation 进程 SIGABRT 而判失败。
 */
@RunWith(AndroidJUnit4::class)
class LxScriptEngineDeviceConcurrencyTest {

    private val script = """
        /**
         * @name 设备并发探测源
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

    @Test
    fun batchProbeShape_concurrentEngines_doNotAbort() = runBlocking {
        withTimeout(120_000) {
            repeat(2) { round ->
                val results = List(6) { engineIdx ->
                    async(Dispatchers.IO) {
                        LxScriptEngine().use { engine ->
                            engine.load(
                                script,
                                LxCurrentScriptInfo(name = "设备并发源$engineIdx", version = "1.0.0"),
                            )
                            val payload = engine.initedPayload
                            assertTrue("engine $engineIdx no inited payload", payload != null)
                            assertEquals("music", payload!!.sources.getValue("kw").type)
                            val url = engine.resolveMusicUrl(
                                "kw", "128k",
                                """{"songmid":"dev$round-$engineIdx","name":"并发测试"}""",
                            )
                            assertTrue(
                                "engine $engineIdx bad url: $url",
                                url.startsWith("https://example.com/") && url.endsWith(".mp3"),
                            )
                        }
                    }
                }.awaitAll()
                assertEquals(6, results.size)
            }
        }
    }
}
