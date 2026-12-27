package com.yinyue.player.domain.play

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 起播编排决策测试（候选 2：playInternal 编排决策抽纯函数，2026-11-08） */
class PlaybackOrchestrationDecisionTest {

    // ── 兜底门禁：什么时候允许进 B站音轨兜底 ──

    @Test
    fun `关闭自动切源 → 允许兜底（不静默跳歌）`() {
        assertTrue(PlaybackCoordinator.fallbackGateDecision(autoSwitch = false, hasScript = true, noCandidatesLeft = false, slowRoundsRun = 0))
    }

    @Test
    fun `单次切歌不是连切模式`() {
        val nowMs = 5_000L
        assertFalse(PlaybackCoordinator.rapidSwitching(nowMs, 0L))
        assertFalse(PlaybackCoordinator.rapidSwitching(nowMs, 2_000L))
        assertTrue(PlaybackCoordinator.rapidSwitching(nowMs, 3_000L))
    }

    // ── 疑点2 处置（2026-11-28 第1轮冒烟）：1.2s 间隔按压未触发连切，验证员推断
    //    "触发窗<1.2s"。这里钉住判定口径：窗=3000ms，1.2s 间隔的第二次手势必触发——
    //    与冒烟 ask 的「1.2s 快按间隔覆盖连切路径」预期逐位一致。冒烟负结果若再出现，
    //    由 rapidDecisionLog 里的 gap 实值对账（有效手势间隔被冒烟流程拉大）。

    @Test
    fun `1点2秒间隔的第二次手势是连切（ask 1_2s 快按间隔判定口径）`() {
        val press1 = 1_000_000L
        val press2 = press1 + 1_200L
        // 锚点=上上手势（prevSwitchAtMs）：第二次手势距上上手势 1200ms < 3000ms → 连切
        assertTrue(PlaybackCoordinator.rapidSwitching(press2, press1))
        // 首次手势（无上上手势锚点）不自我激活连切
        assertFalse(PlaybackCoordinator.rapidSwitching(press2, 0L))
        // ≥3s 出窗（边界：3000ms 本身已不在窗内）
        assertFalse(PlaybackCoordinator.rapidSwitching(press1 + 3_000L, press1))
        // 2999ms 仍在窗内（与 1.2s 同口径的近边界值）
        assertTrue(PlaybackCoordinator.rapidSwitching(press1 + 2_999L, press1))
    }

    @Test
    fun `连切判定日志每次起播都带锚点间隔实值（冒烟对账用）`() {
        val press1 = 1_000_000L
        val press2 = press1 + 1_200L
        // 1.2s 间隔：rapid=true 且 gap 实值可见——触发与否可对账，不再靠推断
        assertEquals(
            "连切判定 rapid=true（距上上手势 1200ms，窗=3000ms）",
            PlaybackCoordinator.rapidDecisionLog(press2, press1),
        )
        // 无锚点：如实标注，不伪造 gap
        assertEquals(
            "连切判定 rapid=false（无上上手势锚点）",
            PlaybackCoordinator.rapidDecisionLog(1_000L, 0L),
        )
        // 间隔被拉大到 3s：rapid=false 但 gap 实值仍可见（裁决"没触发"的原因）
        assertEquals(
            "连切判定 rapid=false（距上上手势 3000ms，窗=3000ms）",
            PlaybackCoordinator.rapidDecisionLog(press1 + 3_000L, press1),
        )
    }

    @Test
    fun `无脚本 → 允许兜底（音源1 无从解析）`() {
        assertTrue(PlaybackCoordinator.fallbackGateDecision(autoSwitch = true, hasScript = false, noCandidatesLeft = false, slowRoundsRun = 0))
    }

    @Test
    fun `候选一条不剩 → 允许兜底（不等满慢轮，防弱网跳歌）`() {
        assertTrue(PlaybackCoordinator.fallbackGateDecision(autoSwitch = true, hasScript = true, noCandidatesLeft = true, slowRoundsRun = 0))
    }

    @Test
    fun `慢轮已跑满 → 允许兜底`() {
        assertTrue(PlaybackCoordinator.fallbackGateDecision(autoSwitch = true, hasScript = true, noCandidatesLeft = false, slowRoundsRun = 2))
    }

    @Test
    fun `自动切源且有脚本且候选未耗尽且慢轮不足 → 门禁不放行（防弱网误判跳歌）`() {
        assertFalse(PlaybackCoordinator.fallbackGateDecision(autoSwitch = true, hasScript = true, noCandidatesLeft = false, slowRoundsRun = 1))
    }

    // ── 第 1 类问题：自动跳歌链熔断（起播成功不能重置本轮计数） ──

    @Test
    fun `本轮自动跳歌未到上限 → 允许继续跳`() {
        assertTrue(
            PlaybackCoordinator.autoSkipAllowed(
                autoSkipEnabled = true,
                consecutiveAutoSkips = 2,
                autoSkipFailCount = 0,   // 中途起播成功清零
                queueSize = 10,
            ),
        )
    }

    @Test
    fun `本轮自动跳歌达到上限 → 必须熔断（即使 autoSkipFailCount 被清零）`() {
        assertFalse(
            PlaybackCoordinator.autoSkipAllowed(
                autoSkipEnabled = true,
                consecutiveAutoSkips = com.yinyue.domain.play.AutoSkipGuard.MAX_CONSECUTIVE_FAILS,
                autoSkipFailCount = 0,
                queueSize = 10,
            ),
        )
    }

    @Test
    fun `关闭自动跳歌或单曲队列 → 不跳`() {
        assertFalse(
            PlaybackCoordinator.autoSkipAllowed(false, 0, 0, 10),
        )
        assertFalse(
            PlaybackCoordinator.autoSkipAllowed(true, 0, 0, 1),
        )
    }

    // ── 第 1 类问题：用户手势必须立即作废旧失败链 ──

    @Test
    fun `用户手势推进纪元后旧失败链即被取代（不再自动跳歌覆盖用户选择）`() {
        val oldEpoch = com.yinyue.player.player.PlayerController.lastStartEpoch
        val newEpoch = com.yinyue.player.player.PlayerController.supersedeInFlightChains()
        assertTrue("手势必须推进纪元", newEpoch > oldEpoch)
        assertTrue(
            "旧链纪元必须被判为已取代",
            PlaybackCoordinator.supersededByNewerRequest(oldEpoch),
        )
        assertFalse(
            "新链自身不应被判为已取代",
            PlaybackCoordinator.supersededByNewerRequest(newEpoch),
        )
    }

    @Test
    fun `熔断闩锁生效后即使计数被清零也不再自动跳歌`() {
        // 真机冒烟 2026-12-05 18:12 实锤：到上限后计数清零 → 下一轮又从 1 烧到 5，
        // 全失效队列被无限烧穿。闩锁语义：只有用户手势能解除。
        assertTrue(
            "未闩锁且计数未到上限 → 允许跳",
            PlaybackCoordinator.autoSkipAllowedWithLatch(
                autoSkipEnabled = true,
                autoSkipTripped = false,
                consecutiveAutoSkips = 0,
                autoSkipFailCount = 0,
                queueSize = 3,
            ),
        )
        assertFalse(
            "已闩锁 → 即使计数被清零也不允许跳",
            PlaybackCoordinator.autoSkipAllowedWithLatch(
                autoSkipEnabled = true,
                autoSkipTripped = true,
                consecutiveAutoSkips = 0,
                autoSkipFailCount = 0,
                queueSize = 3,
            ),
        )
    }

    // ── 瞬时抖动重试：每曲一次、非连切模式 ──

    @Test
    fun `未重试且自动切源且有脚本且非连切 → 允许抖动重试`() {
        assertTrue(
            PlaybackCoordinator.jitterRetryDecision(
                retryUsed = false, autoSwitch = true, hasScript = true, rapidSwitching = false,
            ),
        )
    }

    @Test
    fun `已重试过 → 不再重试（防死循环）`() {
        assertFalse(
            PlaybackCoordinator.jitterRetryDecision(
                retryUsed = true, autoSwitch = true, hasScript = true, rapidSwitching = false,
            ),
        )
    }

    @Test
    fun `连切模式 → 不重试（连续失败是系统性问题，重试拖时间）`() {
        assertFalse(
            PlaybackCoordinator.jitterRetryDecision(
                retryUsed = false, autoSwitch = true, hasScript = true, rapidSwitching = true,
            ),
        )
    }

    @Test
    fun `关闭自动切源或无脚本 → 不重试`() {
        assertFalse(
            PlaybackCoordinator.jitterRetryDecision(
                retryUsed = false, autoSwitch = false, hasScript = true, rapidSwitching = false,
            ),
        )
        assertFalse(
            PlaybackCoordinator.jitterRetryDecision(
                retryUsed = false, autoSwitch = true, hasScript = false, rapidSwitching = false,
            ),
        )
    }

    @Test
    fun `时长剔除的错版本流不算已起播 位置归零允许重试换源`() {
        val (playing, pos) = PlaybackCoordinator.jitterEffectiveProgress(
            currentUrl = "http://kw/wrong.mp3",
            rejectedUrls = setOf("http://kw/wrong.mp3"),
            isPlaying = true,
            positionMs = 1_520L,
        )
        assertFalse("错版本流即使还在播放也不能跳过抖动重试", playing)
        assertEquals(0L, pos)
    }

    @Test
    fun `未被剔除的正常播放流保持原进度 不触发重播`() {
        val (playing, pos) = PlaybackCoordinator.jitterEffectiveProgress(
            currentUrl = "http://kw/good.mp3",
            rejectedUrls = setOf("http://kw/wrong.mp3"),
            isPlaying = true,
            positionMs = 267_746L,
        )
        assertTrue(playing)
        assertEquals(267_746L, pos)
    }

    // ---------- 抖动重试前复核（第 3 类“尾部剩 2s 停止”，2026-12-05 5554） ----------
    //
    // 现场：首曲 7404ms 起播后滑到尾部，2s 前排队的抖动重试在 08.232 从 0
    // 重播同一首，尾部 seek 被冲掉。只有同曲、未被取代、未在播放且进度在起点才重试。

    @Test
    fun `已起播并在播放时不再抖动重试`() {
        assertFalse(
            PlaybackCoordinator.jitterRetryStillNeeded(
                sameTrack = true, superseded = false, isPlaying = true, positionMs = 267_746L,
            ),
        )
    }

    @Test
    fun `尾部 seek 后停在缓冲也不从头重播`() {
        assertFalse(
            PlaybackCoordinator.jitterRetryStillNeeded(
                sameTrack = true, superseded = false, isPlaying = false, positionMs = 267_746L,
            ),
        )
    }

    @Test
    fun `仍在起点且未起播时保留重试机会`() {
        assertTrue(
            PlaybackCoordinator.jitterRetryStillNeeded(
                sameTrack = true, superseded = false, isPlaying = false, positionMs = 0L,
            ),
        )
    }

    @Test
    fun `已被取代或已切歌时不重试`() {
        assertFalse(
            PlaybackCoordinator.jitterRetryStillNeeded(
                sameTrack = true, superseded = true, isPlaying = false, positionMs = 0L,
            ),
        )
        assertFalse(
            PlaybackCoordinator.jitterRetryStillNeeded(
                sameTrack = false, superseded = false, isPlaying = false, positionMs = 0L,
            ),
        )
    }

    // ---------- 已起播流后来就绪（第 3 类，2026-12-05 5558） ----------

    private fun st(url: String?, playing: Boolean, dur: Long, state: Int) =
        com.yinyue.player.player.PlayerUiState(
            isPlaying = playing, durationMs = dur, currentUrl = url, playbackState = state,
        )

    @Test
    fun `已试流后来 READY 时慢轮不得再接播`() {
        val s = st("http://kw/a.mp3", playing = false, dur = 268_000L, state = androidx.media3.common.Player.STATE_READY)
        assertTrue(
            PlaybackCoordinator.launchedStreamSettled(setOf("http://kw/a.mp3"), s),
        )
    }

    @Test
    fun `同一流仍在缓冲无时长时不算已就绪`() {
        val s = st("http://kw/a.mp3", playing = false, dur = 0L, state = androidx.media3.common.Player.STATE_BUFFERING)
        assertFalse(
            PlaybackCoordinator.launchedStreamSettled(setOf("http://kw/a.mp3"), s),
        )
    }

    /**
     * 2026-12-05 三 AVD 会话冒烟实锤：BUFFERING 但时长已解析、首包还没到（buffered=0）
     * 时旧口径算"已就绪"，链路因此放弃换源，用户停在静音态（第 3/4 类问题）。
     * 只有缓冲真推进（buffered>0）或 READY/出声才算就绪。
     */
    @Test
    fun `同一流缓冲中时长已知但首包未到不算已就绪`() {
        val s = com.yinyue.player.player.PlayerUiState(
            isPlaying = false,
            buffering = true,
            durationMs = 269_000L,
            bufferedPositionMs = 0L,
            currentUrl = "http://kw/a.mp3",
            playbackState = androidx.media3.common.Player.STATE_BUFFERING,
        )
        assertFalse(
            PlaybackCoordinator.launchedStreamSettled(setOf("http://kw/a.mp3"), s),
        )
    }

    @Test
    fun `同一流缓冲中首包已到算已就绪`() {
        val s = com.yinyue.player.player.PlayerUiState(
            isPlaying = false,
            buffering = true,
            durationMs = 269_000L,
            bufferedPositionMs = 65_488L,
            currentUrl = "http://kw/a.mp3",
            playbackState = androidx.media3.common.Player.STATE_BUFFERING,
        )
        assertTrue(
            PlaybackCoordinator.launchedStreamSettled(setOf("http://kw/a.mp3"), s),
        )
    }

    @Test
    fun `已切到其他流时不影响新流`() {
        val s = st("http://kg/b.mp3", playing = true, dur = 239_000L, state = androidx.media3.common.Player.STATE_READY)
        assertFalse(
            PlaybackCoordinator.launchedStreamSettled(setOf("http://kw/a.mp3"), s),
        )
    }

    @Test
    fun `时长剔除的错版本流即使 READY 也不算已就绪`() {
        // 真实网络冒烟 2026-12-19：tx 60s 错版本流起播后被时长校验剔除，
        // 但慢轮入口的 launchedStreamSettled 仍把它当"已试流后来就绪"而提前收口，
        // 跳过正确源重试且 linksSummary 为空。剔除集必须让该流不再算 settled。
        val url = "http://tx/preview60s.mp3"
        val s = st(url, playing = true, dur = 60_000L, state = androidx.media3.common.Player.STATE_READY)
        assertFalse(
            PlaybackCoordinator.launchedStreamSettled(
                setOf(url), s, rejectedUrls = setOf(url),
            ),
        )
    }

    @Test
    fun `剔除其它流不影响当前合法流就绪`() {
        val s = st("http://kw/a.mp3", playing = true, dur = 268_000L, state = androidx.media3.common.Player.STATE_READY)
        assertTrue(
            PlaybackCoordinator.launchedStreamSettled(
                setOf("http://kw/a.mp3"), s, rejectedUrls = setOf("http://tx/preview60s.mp3"),
            ),
        )
    }

    @Test
    fun `用户手势推进请求纪元但不篡改已安装流纪元`() {
        // 用户 NEXT 只推进 lastStartEpoch（作废旧链），不得改 _state.epoch：
        // 旧曲仍在播放器上，此时它的 ENDED 必须带旧纪元才会被判过期。
        val installed = com.yinyue.player.player.PlayerController.state.value.epoch
        com.yinyue.player.player.PlayerController.supersedeInFlightChains()
        assertEquals(
            "supersedeInFlightChains 不得改动 _state.epoch",
            installed,
            com.yinyue.player.player.PlayerController.state.value.epoch,
        )
    }
}
