package com.yinyue.player.player

import androidx.media3.common.Player
import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 媒体键恢复接管口径回归（第 4 轮冒烟 check1b，2026-11-28 设备测试实锤）：
 *
 * stopAndClear() 只调 player.stop()，媒体条目仍留在 timeline——旧口径
 * `currentMediaItem == null` 会把"停止后按 PLAY"误判成正常暂停，交给播放器
 * 自身 resume，结果停在 IDLE 无反应（手机/车机播放键都变成停止键）。
 */
class MediaKeyResumeGuardTest {

    @Test
    fun `冷启动无媒体项时接管`() {
        assertTrue(mediaKeyShouldResume(noMediaItem = true, playbackState = Player.STATE_IDLE))
    }

    @Test
    fun `停止后条目仍在时接管`() {
        assertTrue(mediaKeyShouldResume(noMediaItem = false, playbackState = Player.STATE_IDLE))
    }

    @Test
    fun `正常暂停交给播放器自身恢复`() {
        assertFalse(mediaKeyShouldResume(noMediaItem = false, playbackState = Player.STATE_READY))
        assertFalse(mediaKeyShouldResume(noMediaItem = false, playbackState = Player.STATE_BUFFERING))
    }

    @Test
    fun `车机连切用的NEXT与PREVIOUS必须显式转发（super会吞键）`() {
        assertTrue(mediaKeyNeedsExplicitForward(KeyEvent.KEYCODE_MEDIA_NEXT))
        assertTrue(mediaKeyNeedsExplicitForward(KeyEvent.KEYCODE_MEDIA_PREVIOUS))
        assertTrue(mediaKeyNeedsExplicitForward(KeyEvent.KEYCODE_MEDIA_PLAY))
        assertTrue(mediaKeyNeedsExplicitForward(KeyEvent.KEYCODE_MEDIA_PAUSE))
        assertTrue(mediaKeyNeedsExplicitForward(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
        assertTrue(mediaKeyNeedsExplicitForward(KeyEvent.KEYCODE_MEDIA_STOP))
        assertFalse(mediaKeyNeedsExplicitForward(KeyEvent.KEYCODE_VOLUME_UP))
    }

    /**
     * 第 4 类问题根因（2026-12-05 三台 AVD 实锤）：无当前媒体项时按播放键，
     * media3 走 MediaSession.Callback.onPlaybackResumption 而非 player.play()；
     * 默认实现直接抛 UnsupportedOperationException（日志
     * "Make sure to implement MediaSession.Callback.onPlaybackResumption()"），
     * 恢复链永远到不了。这里钉住恢复入口返回的起始下标口径。
     */
    @Test
    fun `恢复起始下标越界时夹回队列范围`() {
        assertEquals(0, resumptionStartIndex(itemCount = 0, currentIndex = 5))
        assertEquals(0, resumptionStartIndex(itemCount = 3, currentIndex = -1))
        assertEquals(2, resumptionStartIndex(itemCount = 3, currentIndex = 9))
        assertEquals(1, resumptionStartIndex(itemCount = 3, currentIndex = 1))
    }

    @Test
    fun `队列已有内容时恢复复用队列不查库_队列为空才查最近播放`() {
        assertFalse(resumptionNeedsQuery(itemCount = 3))
        assertFalse(resumptionNeedsQuery(itemCount = 50))
        assertTrue(resumptionNeedsQuery(itemCount = 0))
    }

    @Test
    fun `同一物理按键双投递去重但不吞快速双击连切`() {
        // 相同 keyCode + 相同 downTime（同一按键经接收器与会话双投递）→ 500ms 内去重
        assertTrue(
            isDuplicateMediaKey(
                action = KeyEvent.ACTION_DOWN,
                keyCode = KeyEvent.KEYCODE_MEDIA_NEXT,
                downTime = 10_000L,
                nowMs = 10_120L,
                lastCode = KeyEvent.KEYCODE_MEDIA_NEXT,
                lastDownTime = 10_000L,
                lastAtMs = 10_005L,
            ),
        )
        // 快速双击连切（100ms 内按两次，downTime 不同）→ 绝不吞键
        assertFalse(
            isDuplicateMediaKey(
                action = KeyEvent.ACTION_DOWN,
                keyCode = KeyEvent.KEYCODE_MEDIA_NEXT,
                downTime = 10_100L,
                nowMs = 10_105L,
                lastCode = KeyEvent.KEYCODE_MEDIA_NEXT,
                lastDownTime = 10_000L,
                lastAtMs = 10_005L,
            ),
        )
        // ACTION_UP 不参与去重拦截
        assertFalse(
            isDuplicateMediaKey(
                action = KeyEvent.ACTION_UP,
                keyCode = KeyEvent.KEYCODE_MEDIA_NEXT,
                downTime = 10_000L,
                nowMs = 10_050L,
                lastCode = KeyEvent.KEYCODE_MEDIA_NEXT,
                lastDownTime = 10_000L,
                lastAtMs = 10_005L,
            ),
        )
    }
}
