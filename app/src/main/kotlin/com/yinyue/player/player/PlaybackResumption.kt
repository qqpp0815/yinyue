package com.yinyue.player.player

import android.content.Context
import android.view.KeyEvent
import androidx.media3.common.Player
import androidx.media3.session.MediaSession
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import com.yinyue.player.data.db.AppDatabase
import com.yinyue.player.domain.play.PlaybackCoordinator
import com.yinyue.player.domain.play.PlaybackQueue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

/** 媒体键 PLAY 是否应走应用侧恢复链（无媒体项或 stopAndClear 后停在 IDLE） */
internal fun mediaKeyShouldResume(noMediaItem: Boolean, playbackState: Int): Boolean =
    noMediaItem || playbackState == Player.STATE_IDLE

/** 媒体键显式转发集合：MediaSession.Callback 默认会吞掉 NEXT/PREVIOUS */
internal fun mediaKeyNeedsExplicitForward(keyCode: Int): Boolean = when (keyCode) {
    KeyEvent.KEYCODE_MEDIA_NEXT,
    KeyEvent.KEYCODE_MEDIA_PREVIOUS,
    KeyEvent.KEYCODE_MEDIA_PLAY,
    KeyEvent.KEYCODE_MEDIA_PAUSE,
    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
    KeyEvent.KEYCODE_MEDIA_STOP,
    -> true
    else -> false
}

/**
 * 同一物理按键的重复投递去重（纯函数）：
 * - 当系统提供了真实 `downTime > 0` 时，按 `(keyCode, downTime)` 在 500ms 窗内去重，
 *   确保同一按键经接收器与会话双投递只执行一次，同时**绝不吞掉**用户 300ms 内的快速双击连切！
 * - 合成事件无 `downTime`（`<= 0`）时回退 300ms 窗去重。
 */
internal fun isDuplicateMediaKey(
    action: Int,
    keyCode: Int,
    downTime: Long,
    nowMs: Long,
    lastCode: Int,
    lastDownTime: Long,
    lastAtMs: Long,
): Boolean {
    if (action != KeyEvent.ACTION_DOWN) return false
    if (keyCode != lastCode) return false
    return if (downTime > 0L && lastDownTime > 0L) {
        downTime == lastDownTime && (nowMs - lastAtMs) < 500L
    } else {
        (nowMs - lastAtMs) < 300L
    }
}

internal fun resumptionStartIndex(itemCount: Int, currentIndex: Int): Int =
    if (itemCount <= 0) 0 else currentIndex.coerceIn(0, itemCount - 1)

internal fun resumptionNeedsQuery(itemCount: Int): Boolean = itemCount <= 0

private val resumptionInFlight = AtomicBoolean(false)

/**
 * 构造播放恢复的媒体列表：队列已有则复用，空队列则查 play_record 最近 50 首。
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun playbackResumptionFuture(
    context: Context?,
    executor: Executor,
): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
    val existing = PlaybackQueue.items.value
    if (!resumptionNeedsQuery(existing.size)) {
        val index = resumptionStartIndex(existing.size, PlaybackQueue.currentIndex.value)
        return Futures.immediateFuture(
            MediaSession.MediaItemsWithStartPosition(CarPlaylistSync.mediaItems(existing), index, 0L),
        )
    }
    val future = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
    if (!resumptionInFlight.compareAndSet(false, true)) {
        future.setException(IllegalStateException("播放恢复已在途"))
        return future
    }
    executor.execute {
        try {
            val appContext = context ?: throw IllegalStateException("播放恢复缺少 Context")
            val recent = runCatching {
                runBlocking {
                    AppDatabase.get(appContext).playRecordDao().recent(50)
                }
            }.getOrDefault(emptyList())
            if (recent.isEmpty()) {
                android.util.Log.i("YY-SPEED", "播放恢复：无最近播放记录，不接管")
                future.setException(UnsupportedOperationException("无最近播放记录"))
                return@execute
            }
            val items = recent.map {
                PlaybackQueue.Item.Audio(it.id, it.songName, it.artistName)
            }
            PlaybackQueue.playList(items, 0)
            android.util.Log.i(
                "YY-SPEED",
                "播放恢复：${recent.first().songName}（id=${recent.first().id}，队列=${items.size}）→ 应用侧播放链",
            )
            future.set(
                MediaSession.MediaItemsWithStartPosition(CarPlaylistSync.mediaItems(items), 0, 0L),
            )
        } catch (t: Throwable) {
            future.setException(t)
        } finally {
            resumptionInFlight.set(false)
        }
    }
    return future
}

private val resumeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
private val resumeInFlight = AtomicBoolean(false)

/** 空队列/停止态播放键恢复：play_record 最近 50 首 → 应用侧播放链（幂等防并发双发） */
internal fun resumeRecentPlayback(context: Context) {
    if (!resumeInFlight.compareAndSet(false, true)) return
    resumeScope.launch {
        try {
            val recent = runCatching {
                AppDatabase.get(context).playRecordDao().recent(50)
            }.getOrDefault(emptyList())
            val last = recent.firstOrNull()
            if (last == null) {
                android.util.Log.i("YY-SPEED", "播放键恢复：无最近播放记录，不接管")
                return@launch
            }
            if (PlaybackQueue.items.value.isNotEmpty()) return@launch
            android.util.Log.i(
                "YY-SPEED",
                "播放键恢复：${last.songName}（id=${last.id}，队列=${recent.size}）→ 应用侧播放链",
            )
            PlaybackQueue.playList(
                recent.map {
                    PlaybackQueue.Item.Audio(it.id, it.songName, it.artistName)
                },
                startIndex = 0,
            )
            PlaybackCoordinator.get(context).play(last.id)
        } finally {
            resumeInFlight.set(false)
        }
    }
}
