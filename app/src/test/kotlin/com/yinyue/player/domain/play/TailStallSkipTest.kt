package com.yinyue.player.domain.play

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 尾部 BUFFERING 停滞判定测试（2026-11-19 实锤"拖动进度条到绝对末尾永久卡死"）：
 * seek 落在流声明末尾 ±300ms 内而流实际数据更短（或尾部 Range 永读不满）→ 播放器停在
 * BUFFERING——不 ENDED、不报 IO 错误、seek 被 hold 拉回后位置纹丝不动；v0.13.76 的
 * 「IO错误@尾部」（要错误事件）与播放停滞检测（要 isPlaying）都覆盖不到 → 永久卡死。
 * 判定 = 未播放 + 缓冲中 + 贴尾 ≤2s（与 IO错误@尾部同口径）+ 驻留 ≥8s。
 */
class TailStallSkipTest {

    private val dur = 276_000L // 流声明时长（以山水之间为例）

    @Test
    fun `贴尾缓冲超驻留时长 → 自动下一首`() {
        assertTrue(
            PlaybackCoordinator.tailStallSkip(
                buffering = true,
                isPlaying = false,
                positionMs = dur - 300,
                durationMs = dur,
                stallMs = PlaybackCoordinator.TAIL_STALL_SKIP_MS,
            ),
        )
    }

    @Test
    fun `仍在播放 → 不判死（正常播放与播放中重缓冲不受影响）`() {
        assertFalse(
            PlaybackCoordinator.tailStallSkip(
                buffering = true,
                isPlaying = true,
                positionMs = dur - 300,
                durationMs = dur,
                stallMs = 60_000L,
            ),
        )
    }

    @Test
    fun `暂停态（非缓冲）→ 不判死（用户暂停贴尾不得被跳歌）`() {
        assertFalse(
            PlaybackCoordinator.tailStallSkip(
                buffering = false,
                isPlaying = false,
                positionMs = dur - 300,
                durationMs = dur,
                stallMs = 60_000L,
            ),
        )
    }

    @Test
    fun `起播慢缓冲（位置离尾区远）→ 不判死（不得误杀冷启动起播）`() {
        assertFalse(
            PlaybackCoordinator.tailStallSkip(
                buffering = true,
                isPlaying = false,
                positionMs = 0L,
                durationMs = dur,
                stallMs = 60_000L,
            ),
        )
    }

    @Test
    fun `驻留不足 → 不判死（给尾部慢缓冲留自愈时间，排除瞬时尾部重缓冲）`() {
        assertFalse(
            PlaybackCoordinator.tailStallSkip(
                buffering = true,
                isPlaying = false,
                positionMs = dur - 300,
                durationMs = dur,
                stallMs = PlaybackCoordinator.TAIL_STALL_SKIP_MS - 1,
            ),
        )
    }

    @Test
    fun `声明时长未知 → 不判死（无从判定贴尾，宁可不切）`() {
        assertFalse(
            PlaybackCoordinator.tailStallSkip(
                buffering = true,
                isPlaying = false,
                positionMs = 0L,
                durationMs = 0L,
                stallMs = 60_000L,
            ),
        )
    }

    @Test
    fun `贴尾与驻留的边界口径`() {
        // 恰好距尾 2s（与 IO错误@尾部直切同口径）→ 判死
        assertTrue(
            PlaybackCoordinator.tailStallSkip(
                true, false, dur - 2_000, dur, PlaybackCoordinator.TAIL_STALL_SKIP_MS,
            ),
        )
        // seek 落点越过声明末尾（差值为负，clamp/EOC 残留位置）同样是死区 → 判死
        assertTrue(
            PlaybackCoordinator.tailStallSkip(
                true, false, dur + 1_000, dur, PlaybackCoordinator.TAIL_STALL_SKIP_MS,
            ),
        )
        // 距尾 2s+1ms → 不是贴尾 → 不判死
        assertFalse(
            PlaybackCoordinator.tailStallSkip(
                true, false, dur - 2_001, dur, PlaybackCoordinator.TAIL_STALL_SKIP_MS,
            ),
        )
        // 恰好驻留 8s → 判死
        assertTrue(
            PlaybackCoordinator.tailStallSkip(true, false, dur - 1_000, dur, 8_000L),
        )
    }

    // ---------- 第 3 类用户问题：单曲放到最后约剩 2s 停止、车机已显示下一首 ----------

    @Test
    fun `声明时长比实际流长时_以实际时长判贴尾（剩2s是正常收尾不是死区）`() {
        val actual = 220_000L          // 流实际 220s
        val declared = 244_000L        // 元数据声明 244s（B站音轨/剪辑源常见）
        val base = PlaybackCoordinator.tailDeadZoneBase(actual, declared)
        assertEquals(actual, base)
        // 播到 218s：距实际末尾 2s，但距声明末尾 26s——旧口径不判贴尾；
        // 这里断言的是基准选择正确，且实际末尾仍按 2s 死区生效
        assertTrue(PlaybackCoordinator.tailStallSkip(true, false, 218_000L, base, 8_000L))
        // 播到 200s：距实际末尾 20s，不在死区 → 不得切歌
        assertFalse(PlaybackCoordinator.tailStallSkip(true, false, 200_000L, base, 8_000L))
    }

    @Test
    fun `实际时长缺失时回退声明时长`() {
        assertEquals(244_000L, PlaybackCoordinator.tailDeadZoneBase(0L, 244_000L))
        assertEquals(0L, PlaybackCoordinator.tailDeadZoneBase(0L, 0L))
    }
}
