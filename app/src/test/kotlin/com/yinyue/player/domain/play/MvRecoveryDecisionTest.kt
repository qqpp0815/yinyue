package com.yinyue.player.domain.play

import com.yinyue.player.domain.play.PlaybackCoordinator.Companion.MvRecovery
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * MV 线失败归属回归（2026-12-05 第 4 类「播放一半停止、播放键变停止键」补齐）。
 *
 * 审计发现 MV 线只有 ENDED 续播，起播失败/播放中错误都没有接管：
 *  - `playMvInternal` 起播等待失败只把 `switching` 置 false；
 *  - `BiliClient.resolvePlayUrl` 失败直接置 exhausted 返回；
 *  - 播放错误监听对 `musicId <= 0` 直接 return（注释写「MV 有自己的恢复路径」，实际没有）。
 * 三种情况下播放器都停在非播放态，看门狗又整体跳过 `mvMode`，用户看到的就是
 * 「歌名还在、进度不动、播放键是停止键」。
 *
 * 现在的口径：MV 没有候选池可轮换，恢复手段是按 bvid 重走解析；
 * 上限与音频线 `midPlaybackRetryCount` 一致（2 次），耗尽才保留条目暂停。
 */
class MvRecoveryDecisionTest {

    @Test
    fun `起播失败首次与第二次都重试`() {
        assertEquals(MvRecovery.RETRY, PlaybackCoordinator.mvStartRetryDecision(0))
        assertEquals(MvRecovery.RETRY, PlaybackCoordinator.mvStartRetryDecision(1))
    }

    @Test
    fun `起播失败达到上限后放弃并保留条目`() {
        assertEquals(MvRecovery.GIVE_UP, PlaybackCoordinator.mvStartRetryDecision(2))
        assertEquals(MvRecovery.GIVE_UP, PlaybackCoordinator.mvStartRetryDecision(9))
    }

    @Test
    fun `播放中错误与起播失败共用同一重试上限`() {
        assertEquals(MvRecovery.RETRY, PlaybackCoordinator.mvErrorRetryDecision(1))
        assertEquals(MvRecovery.GIVE_UP, PlaybackCoordinator.mvErrorRetryDecision(2))
    }

    @Test
    fun `负计数按首次失败处理`() {
        assertEquals(MvRecovery.RETRY, PlaybackCoordinator.mvStartRetryDecision(-1))
    }
}