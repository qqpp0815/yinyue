package com.yinyue.player.domain.play

import com.yinyue.player.player.PlayerController
import kotlinx.coroutines.delay

/**
 * Playback start module：判定一次 playUrl/playMv 是否真实起播。
 * interface 只暴露 [wait]；epoch 绑定、错误归属、超时降级判定都是 implementation。
 */
object PlaybackStartWaiter {
    const val DEFAULT_TIMEOUT_MS = 2_500L
    const val POLL_MS = 50L

    suspend fun wait(epoch: Int, timeoutMs: Long = DEFAULT_TIMEOUT_MS): Boolean {
        val attemptStartMs = System.currentTimeMillis()
        PlayerController.clearLastError()
        val deadline = attemptStartMs + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            PlayerController.lastError.value?.let { error ->
                if (error.epoch == epoch && error.atMs >= attemptStartMs) return false
            }
            val state = PlayerController.state.value
            if (state.epoch == epoch && (
                    state.isPlaying || state.bufferedPositionMs > 0 ||
                        (!state.buffering && state.durationMs > 0)
                    )
            ) {
                return true
            }
            delay(POLL_MS)
        }
        val state = PlayerController.state.value
        android.util.Log.i(
            "YY-SPEED",
            "起播等待超时：epoch=${state.epoch}/$epoch playing=${state.isPlaying} buffering=${state.buffering} " +
                "buffered=${state.bufferedPositionMs} dur=${state.durationMs} pos=${PlayerController.position.value} " +
                // 第 2 轮冒烟疑点3/5 处置（2026-11-22）：旧超时日志无 URL/平台归属，
                // "0字节卡死 3 连" 无法判定是否同平台整池坏（根因⑩判定材料缺失）。
                // 只加观测字段，不改任何判定逻辑。
                "url=${state.currentUrl?.takeLast(72) ?: "-"}",
        )
        return state.epoch == epoch && (
            state.isPlaying || PlayerController.position.value > 0 || state.bufferedPositionMs > 0
            )
    }
}
