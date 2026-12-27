package com.yinyue.player.domain.play

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 车机时间轴拖拽判定回归（2026-12-05 用户四类问题审计）：
 *
 * 旧实现 `seekTo(windowIndex, positionMs)` 丢弃 positionMs，任何拖拽都变成
 * "从 0:00 重走起播链"。判定抽成纯函数后钉住：同一曲目内 seek 才算"原地 seek"，
 * 换曲/换形态/下标不一致都必须回到完整起播链。
 */
class CarSeekDecisionTest {

    @Test
    fun `同一音频曲目内拖进度按原地seek`() {
        assertTrue(
            PlaybackCoordinator.shouldSeekWithinCurrentItem(
                mvMode = false,
                currentMusicId = 42L,
                currentMvBvid = null,
                currentIndex = 2,
                targetIndex = 2,
                targetMusicId = 42L,
                targetMvBvid = null,
            ),
        )
    }

    @Test
    fun `换到另一首音频必须走起播链`() {
        assertFalse(
            PlaybackCoordinator.shouldSeekWithinCurrentItem(
                mvMode = false,
                currentMusicId = 42L,
                currentMvBvid = null,
                currentIndex = 2,
                targetIndex = 3,
                targetMusicId = 43L,
                targetMvBvid = null,
            ),
        )
    }

    @Test
    fun `下标相同但曲目身份不同不得误判为原地seek`() {
        assertFalse(
            PlaybackCoordinator.shouldSeekWithinCurrentItem(
                mvMode = false,
                currentMusicId = 42L,
                currentMvBvid = null,
                currentIndex = 2,
                targetIndex = 2,
                targetMusicId = 99L,
                targetMvBvid = null,
            ),
        )
    }

    @Test
    fun `MV模式下同一bvid拖进度按原地seek`() {
        assertTrue(
            PlaybackCoordinator.shouldSeekWithinCurrentItem(
                mvMode = true,
                currentMusicId = 0L,
                currentMvBvid = "BV1xx411c7mD",
                currentIndex = 1,
                targetIndex = 1,
                targetMusicId = null,
                targetMvBvid = "BV1xx411c7mD",
            ),
        )
    }

    @Test
    fun `MV模式下拖音频窗口必须走起播链`() {
        assertFalse(
            PlaybackCoordinator.shouldSeekWithinCurrentItem(
                mvMode = true,
                currentMusicId = 42L,
                currentMvBvid = "BV1xx411c7mD",
                currentIndex = 1,
                targetIndex = 1,
                targetMusicId = 42L,
                targetMvBvid = null,
            ),
        )
    }

    @Test
    fun `音频模式下拖MV窗口必须走起播链`() {
        assertFalse(
            PlaybackCoordinator.shouldSeekWithinCurrentItem(
                mvMode = false,
                currentMusicId = 42L,
                currentMvBvid = "BV1xx411c7mD",
                currentIndex = 1,
                targetIndex = 1,
                targetMusicId = null,
                targetMvBvid = "BV1xx411c7mD",
            ),
        )
    }

    @Test
    fun `不同MV之间切换必须走起播链`() {
        assertFalse(
            PlaybackCoordinator.shouldSeekWithinCurrentItem(
                mvMode = true,
                currentMusicId = 0L,
                currentMvBvid = "BV1xx411c7mD",
                currentIndex = 1,
                targetIndex = 2,
                targetMusicId = null,
                targetMvBvid = "BV1yy411c7mE",
            ),
        )
    }
}