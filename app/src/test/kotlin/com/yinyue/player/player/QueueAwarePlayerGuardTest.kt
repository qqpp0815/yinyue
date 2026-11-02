package com.yinyue.player.player

import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * v0.13.46 事故回归守卫（2026-11-01）：
 * 当年为车机"歌曲列表"给 QueueAwarePlayer 覆写 getCurrentTimeline/getMediaItemCount/
 * getCurrentMediaItemIndex（虚拟多窗口 timeline），在 media3 三套消费通道间无法保持一致，
 * 引发三连事故：
 * ① 播放页时间停 00:00（窗口 TIME_UNSET + 合成 periodUid 使 MediaController 端
 *    position/duration 映射崩坏）；
 * ② 大量歌曲跳过（起播判定 dur/buffered 全 0 → awaitStartWithin 全超时 → autoSkip）；
 * ③ 升级后首次启动闪退一次（空 PlaylistTimeline 事件回调里 getWindow(0) 越界，主线程未捕获）。
 * 0.13.47 已整体回退，timeline 恒为 delegate 真实流。
 *
 * 本测试守住这条线：这三个方法**永远不得覆写**（含间接引入）。若未来确需车机歌曲列表，
 * 正解是 playlist 模式（setMediaItems+replaceMediaItem 动态解析）全链路改造，详见
 * QueueAwarePlayer 类头注释与 tasks/plan.md v0.13.47 节。
 */
class QueueAwarePlayerGuardTest {

    private val forbidden = listOf(
        "getCurrentTimeline",
        "getMediaItemCount",
        "getCurrentMediaItemIndex",
    )

    @Test
    fun `QueueAwarePlayer 不得覆写 timeline 相关方法`() {
        val overridden = QueueAwarePlayer::class.java.declaredMethods
            .map { it.name }
            .filter { it in forbidden }
        assertFalse(
            "QueueAwarePlayer 覆写了 timeline 方法 $overridden —— 会复发 v0.13.46 的" +
                "时间停 00:00 / 大量跳歌 / 升级闪退三连事故，详见类头注释",
            overridden.isNotEmpty(),
        )
    }
}
