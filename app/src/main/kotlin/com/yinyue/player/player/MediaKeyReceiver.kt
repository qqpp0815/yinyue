package com.yinyue.player.player

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.view.KeyEvent
import androidx.core.content.ContextCompat

/**
 * 媒体键接收器（车机/耳机/蓝牙）：替代 media3 自带接收器。
 *
 * media3 1.4.1 的 `MediaButtonReceiver` 在 API 26+ 只放行 PLAY/PAUSE/HEADSETHOOK，
 * NEXT/PREVIOUS 直接丢弃（`Ignore key event that is not a 'play' command...`）——
 * 车机连按下一首会被系统投递到这里、却在接收器层被丢掉，应用侧零日志。
 *
 * 本接收器只做一件事：把 MEDIA_BUTTON 原样转给 [PlaybackService]，由
 * `MediaSession.Callback.onMediaButtonEvent` 统一处理（恢复链 + 显式转发）。
 * 前台服务启动失败（后台限制）时静默丢弃，不崩溃。
 */
class MediaKeyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MEDIA_BUTTON) return
        val event = intent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT) ?: return
        if (event.action != KeyEvent.ACTION_DOWN) return
        val forward = Intent(context, PlaybackService::class.java).apply {
            action = Intent.ACTION_MEDIA_BUTTON
            putExtra(Intent.EXTRA_KEY_EVENT, event)
        }
        runCatching { ContextCompat.startForegroundService(context, forward) }
            .onFailure { android.util.Log.w("YY-QUEUE", "媒体键转发服务失败：${it.message}") }
    }
}
