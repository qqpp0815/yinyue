package com.yinyue.player.player

import android.content.ComponentName
import android.content.Context
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.util.concurrent.MoreExecutors
import com.yinyue.domain.play.PlayMode
import com.yinyue.player.domain.play.PlaybackCoordinator
import com.yinyue.player.domain.play.PlaybackQueue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit

/**
 * 会话路径连续快速 NEXT 不吞键回归（第 6 轮冒烟疑点3 配套，2026-11-28）：
 *
 * 冒烟实锤：3 次 keyevent 87（1.2s 间隔）只产生 2 条 playInternal 链，第 3 键无链无日志
 * ——按键丢弃跳点未明。本轮已给媒体键→会话→播放器→协调器逐跳留痕（YY-QUEUE），
 * 下一轮可对账到具体跳点。本测试钉住**应用侧会话路径**的契约：MediaController
 * 快速连发 seekToNext（比冒烟 1.2s 间隔更快）时，每一键都必须推进一次队列下标，
 * 三连三进、不吞键（keyevent 的系统级路由无法在进程内复现，进程内会话路径可钉）。
 */
@RunWith(AndroidJUnit4::class)
class RapidNextDeviceTest {

    private fun onMain(block: () -> Unit) {
        InstrumentationRegistry.getInstrumentation().runOnMainSync(block)
    }

    private fun waitFor(timeoutMs: Long, cond: () -> Boolean): Boolean {
        val t0 = System.currentTimeMillis()
        while (System.currentTimeMillis() - t0 < timeoutMs) {
            if (cond()) return true
            Thread.sleep(30)
        }
        return cond()
    }

    @Test
    fun 会话路径连续快速NEXT三连不吞键() {
        val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
        // 用例隔离（全量跑 expected +3 but +4）：上一用例的恢复链可能仍在后台推进队列，
        // 先停播并清空，确保三连从确定的空态/起点开始。
        PlayerController.connect(context)
        // 上一用例（播放键恢复）的查库/起播链可能比 stopAndClear 更晚落定：
        // 旧实现只等一次 currentUrl==null，恢复链随后又 playList 把队列推起来，
        // 三连就被多算一首（全量跑 expected +3 but +4）。先等队列/下标静默一段时间。
        assertTrue("前置：上一用例的恢复链必须已落定（队列/下标静默）", awaitQueueSettled())
        onMain { PlayerController.stopAndClear() }
        PlaybackQueue.clear()
        waitFor(10_000) { PlayerController.state.value.currentUrl == null }
        // ① 队列装配（纯内存态；musicId 不入 DB——本测试断言的是跳转推进，非播放成功）
        val songs = (1..5).map {
            PlaybackQueue.Item.Audio(9_000L + it, "快切测试曲$it", "测试歌手")
        }
        // ② 固定列表循环（nextIndex 语义确定：每键恰好 +1）
        PlaybackCoordinator.get(context).setPlayMode(PlayMode.LIST_LOOP)
        onMain { PlaybackQueue.playList(songs, 0) }
        PlayerController.connect(context)
        // 用例隔离：上一用例（播放键恢复）可能仍在推进队列；等起播链稳定到本用例
        // 起点后再连按，否则会把它的推进算进本次三连（全量跑 expected +3 but +4）。
        assertTrue(
            "前置：队列应稳定在本用例起点 0（实际=${PlaybackQueue.currentIndex.value}）",
            waitFor(10_000) {
                PlaybackQueue.currentIndex.value == 0 && PlaybackQueue.items.value.size == songs.size
            },
        )

        // ③ 独立 MediaController 走真实会话路径（与系统媒体键同一入口）
        val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
        val mc = MediaController.Builder(context, token)
            .buildAsync()
            .get(15, TimeUnit.SECONDS)

        val startIdx = PlaybackQueue.currentIndex.value
        val size = songs.size
        // ④ 三连 seekToNext（50ms 间隔，比冒烟 1.2s 更快）
        repeat(3) {
            onMain { mc.seekToNext() }
            Thread.sleep(50)
        }
        // ⑤ 断言：每一键都推进一次队列下标（三连三进，不吞键）
        assertTrue(
            "三连快速 NEXT 后队列下标应推进 3（start=$startIdx，实际=${PlaybackQueue.currentIndex.value}）——存在吞键",
            waitFor(10_000) {
                val advanced = (PlaybackQueue.currentIndex.value - startIdx + size) % size
                advanced == 3
            },
        )
        assertEquals(
            (startIdx + 3) % size,
            PlaybackQueue.currentIndex.value,
        )
        onMain { mc.release() }
    }

    /** 队列与下标在 [quietMs] 内都不再变化才算落定（恢复链是异步多跳推进的） */
    private fun awaitQueueSettled(quietMs: Long = 1_500, timeoutMs: Long = 15_000): Boolean {
        val t0 = System.currentTimeMillis()
        var lastSize = PlaybackQueue.items.value.size
        var lastIndex = PlaybackQueue.currentIndex.value
        var stableSince = System.currentTimeMillis()
        while (System.currentTimeMillis() - t0 < timeoutMs) {
            Thread.sleep(50)
            val size = PlaybackQueue.items.value.size
            val index = PlaybackQueue.currentIndex.value
            if (size != lastSize || index != lastIndex) {
                lastSize = size
                lastIndex = index
                stableSince = System.currentTimeMillis()
            } else if (System.currentTimeMillis() - stableSince >= quietMs) {
                return true
            }
        }
        return false
    }
}
