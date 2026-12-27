package com.yinyue.player.domain.play

import androidx.media3.common.Player
import com.yinyue.player.player.PlaceholderAdvance
import com.yinyue.player.player.PlayerController
import kotlinx.coroutines.delay
/**
 * Playback start module：判定一次 playUrl/playMv 是否真实起播。
 * interface 只暴露 [wait]；epoch 绑定、错误归属、超时降级判定都是 implementation。
 *
 * 起播成功判定（纯函数，2026-12-05 第 4 类"播放键变停止键"配套审计）：
 *
 * 旧口径只看 `bufferedPositionMs > 0`，不区分播放器状态——缓冲过又停止/出错的条目
 * 仍然算"起播成功"，调用方随即把 `switching=false`、写"起播 xx ms"并放弃后续候选，
 * 界面停在停止态却没有任何失败归属（用户看到的"播着播着变成停止键"）。
 * 现在：
 *  - 真正在播（isPlaying）→ 成功；这一条必须最先判：`isPlaying` 与
 *    `playbackState` 来自两次独立回调，状态字段可能短暂滞后（ENDED 回声、
 *    stop 与 play 同一帧交错），若先按滞后状态否决会把正在出声的流误判失败，
 *    调用方随后放弃候选/自动跳歌，用户看到的就是"播着播着变成停止键"；
 *  - READY 且时长已知且不处于 buffering → 成功（首帧已就绪）；
 *  - 仅"有缓冲"只有在非 IDLE/ENDED 且仍处于 buffering 时才作为慢启动成功口径
 *    （车机弱网首包慢，缓冲推进 = 流是活的）；
 *  - IDLE（stop/错误后归零）与 ENDED（已播完）一律不算起播成功。
 */
internal fun playbackStartSucceeded(
    isPlaying: Boolean,
    buffering: Boolean,
    durationMs: Long,
    bufferedPositionMs: Long,
    playbackState: Int,
    playWhenReady: Boolean = true,
): Boolean {
    if (isPlaying) return true
    if (playbackState == Player.STATE_IDLE) return false
    if (playbackState == Player.STATE_ENDED) return false
    // 播放意图被外部夺走（切歌后 20ms 的 AUDIO_FOCUS_LOSS 等）时，READY+时长已知
    // 只说明「流已就绪」，不代表「已在播」：旧口径把它当起播成功 → 链路收口
    // switching=false → 看门狗不再接管 → 15s 后才判播放停滞重竞速 → 复发 → 熔断。
    // 2026-12-21 真机日志实锤（《九张机》07:54:11、相见恨晚 08:06:09）。
    if (!playWhenReady) return false
    if (!buffering && durationMs > 0) return true
    return buffering && bufferedPositionMs > 0
}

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
            if (state.epoch == epoch &&
                !PlaceholderAdvance.isBlankPlaceholderUri(state.currentUrl) &&
                playbackStartSucceeded(
                    isPlaying = state.isPlaying,
                    buffering = state.buffering,
                    durationMs = state.durationMs,
                    bufferedPositionMs = state.bufferedPositionMs,
                    playbackState = state.playbackState,
                    playWhenReady = state.playWhenReady,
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
        return state.epoch == epoch &&
            !PlaceholderAdvance.isBlankPlaceholderUri(state.currentUrl) &&
            playbackStartSucceeded(
                isPlaying = state.isPlaying || PlayerController.position.value > 0,
                buffering = state.buffering,
                durationMs = state.durationMs,
                bufferedPositionMs = state.bufferedPositionMs,
                playbackState = state.playbackState,
                playWhenReady = state.playWhenReady,
            )
    }
}
