package com.yinyue.player

import android.content.Context
import android.util.Log
import java.io.File
import kotlin.concurrent.thread

/**
 * 应用内运行日志收集器（2026-11-15）：
 * 背景——用户真机复现"自动连切/自然结束暂停"后导出日志只有早期 YY-WARM 行，
 * 试图把 logd 主缓冲从 256KB 扩到 4MB，但实测 app 域（untrusted_app）对 logd
 * setsize 完全无权限（`logcat -G` / `-b main -G` 都 exit=1，仅 adb shell 域可行）。
 *
 * 方案：启动时起一个 logcat 跟随进程（read 权限实测可用——导出功能的 `logcat -d` 一直能跑），
 * 流式把 YY- 行追加写进应用外部目录 logs/runtime_live.txt，超 2MB 轮转为 .1（共 2 份约 4MB）。
 * 导出时把 live 文件与当前 `logcat -d` 快照合并——即使 logd 256KB 被滚动覆盖，
 * 现场也在我们的文件里；app 被杀时跟随进程随之结束，下次启动继续追加。
 */
object RuntimeLogCollector {

    private const val TAG = "YinYue"
    private const val ROTATE_BYTES = 2L * 1024 * 1024

    /** 与导出相同的标签白名单（跟随模式只收这些行，避免无关日志把轮转打满） */
    val TAGS = listOf(
        "YY-SPEED", "YY-SKIP", "YY-END", "YY-PROBE", "YY-WARM",
        "YY-QUEUE", "YY-FOCUS", "YY-CAR", "YY-DL", "YY-SOURCE", "YY-DEBUG",
        "ScriptHealth", "YinYue",
    )

    private var started = false

    fun start(context: Context) {
        if (started) return
        started = true
        runCatching {
            val dir = File(context.getExternalFilesDir(null), "logs").apply { mkdirs() }
            val live = File(dir, "runtime_live.txt")
            val args = arrayOf(
                "/system/bin/logcat", "-v", "time",
                "-s", *TAGS.toTypedArray(),
            )
            val proc = Runtime.getRuntime().exec(args)
            thread(name = "runtime-log-collector", isDaemon = true) {
                try {
                    proc.inputStream.bufferedReader().forEachLine { line ->
                        try {
                            rotateIfNeeded(live)
                            live.appendText("$line\n")
                        } catch (_: Exception) {
                            // 存储满/IO 失败时停止写入，进程随 app 存活但不再落盘
                        }
                    }
                } finally {
                    proc.destroy()
                }
            }
            Log.i(TAG, "runtime log collector started → ${live.absolutePath}")
        }.onFailure { Log.w(TAG, "runtime log collector failed to start", it) }
    }

    /** live 日志当前文件 + 上一次轮转文件（存在时），按时间顺序给出 */
    fun liveFiles(context: Context): List<File> {
        val dir = File(context.getExternalFilesDir(null), "logs")
        val rotated = File(dir, "runtime_live.1.txt")
        val live = File(dir, "runtime_live.txt")
        return listOf(rotated, live).filter { it.exists() && it.length() > 0 }
    }

    private fun rotateIfNeeded(live: File) {
        if (live.length() < ROTATE_BYTES) return
        val rotated = File(live.parentFile, "runtime_live.1.txt")
        rotated.delete()
        live.renameTo(rotated)
    }
}
