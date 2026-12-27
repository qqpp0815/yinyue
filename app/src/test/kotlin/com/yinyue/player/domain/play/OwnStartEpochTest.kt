package com.yinyue.player.domain.play

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 协调器自己起播后的本地纪元同步（2026-12-05 三 AVD 冒烟实锤，第 3/4 类）。
 *
 * 现场（emulator-5554，真实网络）：
 *  - 30s 剪辑版起播后被 ±5s 时长校验剔除，走慢轮/兜底；
 *  - B站兜底自己调用 playUrl 推进了全局 lastStartEpoch，协调器本地 lastStartEpoch 仍是旧值；
 *  - 兜底 2.5s 判超时 → supersededByNewerRequest(本地旧纪元)=true → 打印
 *    「本链已被更新的起播请求取代，静默退出」→ 不 autoSkip、不置 exhausted，
 *    switching 永久为 true；随后流尾 ENDED 被 onTrackEnded 的切歌守卫吞掉。
 *  - 用户感知：单曲放到最后剩 2s 停住、车机显示下一首被停止、播放/暂停键变成停止键。
 *
 * 语义要求：链内自己起播只能把本地纪元**抬到**全局值；真正的用户新请求
 * （NEXT/点歌）会推进到更大纪元，仍必须被识别为"已取代"。
 */
class OwnStartEpochTest {

    @Test
    fun `自己起播后本地纪元跟上全局，不再误判被取代`() {
        val local = 14
        val afterOwnPlay = PlaybackCoordinator.adoptOwnStartEpoch(local, controllerEpoch = 15)
        assertEquals(15, afterOwnPlay)
        assertFalse(PlaybackCoordinator.supersededByNewerRequest(afterOwnPlay, controllerEpoch = 15))
    }

    @Test
    fun `用户后续发起的更新请求仍被识别为取代`() {
        val afterOwnPlay = PlaybackCoordinator.adoptOwnStartEpoch(14, controllerEpoch = 15)
        assertTrue(PlaybackCoordinator.supersededByNewerRequest(afterOwnPlay, controllerEpoch = 16))
    }

    @Test
    fun `本地纪元领先时不被回退`() {
        assertEquals(20, PlaybackCoordinator.adoptOwnStartEpoch(20, controllerEpoch = 15))
    }

    // ---------- 起播请求序号守卫（第 1 类"连切少切一首"） ----------
    //
    // 现场（emulator-5556，2026-12-05）：ENDED 自动续播(勇气) 与用户 NEXT(晴天) 同一毫秒
    // 进入起播。`playJob.cancel()` 只打断挂起点，旧自动链已越过 ensureActive，随后
    // `syncIndexToAudio(44)` 把用户刚推进的下标从 0 拉回 1 —— 用户那次 NEXT 被吃掉。
    // 队列 2 首时三连 NEXT 的净推进从 3%2=1 变成 0（实测 before=1 after=1）。
    //
    // 判定口径：请求序号严格相等才算"当前请求"；任何更晚的 launchPlay（用户手势或
    // 系统续播）都会让旧链失效。

    @Test
    fun `起播序号相等才是当前请求`() {
        assertFalse(PlaybackCoordinator.isStalePlayRequest(7, currentSeq = 7))
    }

    @Test
    fun `更晚的起播请求让旧链失效`() {
        assertTrue(PlaybackCoordinator.isStalePlayRequest(7, currentSeq = 8))
        assertTrue(PlaybackCoordinator.isStalePlayRequest(7, currentSeq = 9))
    }

    // ---------- 自动链令牌守卫（第 1 类"连切少切一首"第二轮） ----------
    //
    // 现场（emulator-5558，2026-12-05 04:54:52）：ENDED 自动链先 jumpTo(勇气)，用户 NEXT
    // 随后把下标推进到晴天；自动链恢复后仍调用 play(44,false)，其 launchPlay 无条件
    // cancel 掉用户请求，并把下标从 0 拉回 1（日志 1 → 2 为 1-based）。三连 NEXT 第一次
    // 就表现为 before=1 after=1。判定口径：自动链启动时快照 userGestureToken，任何
    // 用户手势都让它失效；失效链不得取消用户请求，也不得再推进队列。

    @Test
    fun `自动链令牌未变时继续有效`() {
        assertFalse(PlaybackCoordinator.autoChainSuperseded(expectedToken = 5, currentToken = 5))
    }

    @Test
    fun `用户手势后自动链立即失效`() {
        assertTrue(PlaybackCoordinator.autoChainSuperseded(expectedToken = 5, currentToken = 6))
    }

    // ---------- 过期 ENDED 守卫（第 1 类"连切少切一首"第三轮，2026-12-05） ----------
    //
    // 与上组对称：ENDED 在用户 NEXT 之前发出、collector 在之后才跑。若在 collector 里
    // 快照令牌，会把上一首的播完事件当成"当前曲播完"，自动续播盖掉用户刚选的歌。
    // 口径：ENDED 在发出时打上当时的播放纪元，collector 只接受与当前纪元相等的信号。

    @Test
    fun `ENDED 与当前纪元一致时正常续播`() {
        assertFalse(PlaybackCoordinator.endedSignalIsStale(emittedEpoch = 9, currentEpoch = 9))
    }

    @Test
    fun `用户 NEXT 后迟到的 ENDED 被丢弃`() {
        assertTrue(PlaybackCoordinator.endedSignalIsStale(emittedEpoch = 9, currentEpoch = 10))
    }

    @Test
    fun `取消后迟派发的旧链即使序号回绕也不被误判为当前`() {
        // 单调递增的序号不会回绕；这里钉住"旧值一律失效"的方向性
        assertTrue(PlaybackCoordinator.isStalePlayRequest(0, currentSeq = 1))
        assertFalse(PlaybackCoordinator.isStalePlayRequest(1, currentSeq = 1))
    }

    @Test
    fun `用户seek只推进seekTakeoverSeq而不污染播放纪元`() {
        val beforeEpoch = com.yinyue.player.player.PlayerController.lastStartEpoch
        val beforeSeek = com.yinyue.player.player.PlayerController.seekTakeoverSeq
        com.yinyue.player.player.PlayerController.seekToInternal(12_000L)
        assertEquals(beforeEpoch, com.yinyue.player.player.PlayerController.lastStartEpoch)
        assertEquals(beforeSeek, com.yinyue.player.player.PlayerController.seekTakeoverSeq)

        com.yinyue.player.player.PlayerController.seekTo(24_000L)
        assertEquals(beforeEpoch, com.yinyue.player.player.PlayerController.lastStartEpoch)
        assertTrue(com.yinyue.player.player.PlayerController.seekTakeoverSeq > beforeSeek)
        assertTrue(
            PlaybackRecoveryPolicy.chainSupersededByPlayOrSeek(
                myEpoch = beforeEpoch,
                mySeekSeq = beforeSeek,
                controllerEpoch = beforeEpoch,
                controllerSeekSeq = com.yinyue.player.player.PlayerController.seekTakeoverSeq,
            ),
        )
    }

}
