package com.yinyue.player.player

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.yinyue.player.domain.play.PlaybackCoordinator
import com.yinyue.player.domain.play.PlaybackQueue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 车机时间轴拖拽回归（2026-12-05 用户四类问题审计）：
 *
 * `Player.seekTo(windowIndex, positionMs)` 旧实现只把 windowIndex 转给
 * `playQueueItemAt`，positionMs 被丢弃——车机把进度拖到 2:30，播放器却从 0:00
 * 重新起播。设备侧这里钉住"不能误拦"的两个边界：换曲与越界必须交回起播链，
 * 否则车机点列表条目会变成静默 seek、点了没反应。
 *
 * 判定本体（同曲目才 seek）由 JVM 单测 CarSeekDecisionTest 覆盖；此处只验证
 * 协调器在真实队列上的接线没有把换曲路径吞掉。
 */
@RunWith(AndroidJUnit4::class)
class CarSeekPositionDeviceTest {

    @Test
    fun 目标换成另一首时不拦截_交给起播链() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val coordinator = PlaybackCoordinator.get(context)
        PlaybackQueue.playList(
            listOf(
                PlaybackQueue.Item.Audio(1L, "拖拽测试曲一", "测试歌手"),
                PlaybackQueue.Item.Audio(2L, "拖拽测试曲二", "测试歌手"),
            ),
            0,
        )
        val handled = coordinator.seekWithinQueueItem(1, 30_000L)
        assertFalse("换到另一首必须走完整起播链（需要重新解析直链）", handled)
        assertEquals("未拦截时队列下标不应被 seek 分支改动", 0, PlaybackQueue.currentIndex.value)

        PlaybackQueue.clear()
    }

    @Test
    fun 越界下标不拦截() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val coordinator = PlaybackCoordinator.get(context)
        PlaybackQueue.playList(listOf(PlaybackQueue.Item.Audio(1L, "拖拽测试曲一", "测试歌手")), 0)
        assertFalse(coordinator.seekWithinQueueItem(9, 1_000L))
        PlaybackQueue.clear()
    }
}