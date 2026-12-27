package com.yinyue.player.domain.play

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 时长校验剔除是「URL 级」而非「link 级」（2026-12-20 第 2 轮全量回归实锤）：
 * 退后 tx link 一端返回 60s 试听 URL、另一端返回完整 261s；旧实现把整个 link.id 记入
 * durationRejectedBySong，快速三连 NEXT 再播该曲时只剩失败候选 → 15s 未起播/B站兜底。
 * 现在错的是具体 URL，link 仍可由其它脚本重新解析出正确版本。
 */
class RejectedUrlGuardTest {

    @Before
    fun setUp() {
        MusicUrlResolver.clearRejectedUrlsForTest()
    }

    @After
    fun tearDown() {
        MusicUrlResolver.clearRejectedUrlsForTest()
    }

    @Test
    fun `时长不符的 URL 被拒绝 换签名参数仍命中 其它 URL 不受影响`() {
        val preview = "http://ws.stream.qqmusic.qq.com/RS02001L1lqm4UAdyo.mp3?guid=api.vkeys.cn"
        val previewNewSign = "http://ws.stream.qqmusic.qq.com/RS02001L1lqm4UAdyo.mp3?guid=api.vkeys.cn&vkey=NEWVKEY"
        val full = "https://isure6.stream.qqmusic.qq.com/C600003mWw430UgYke.m4a?guid=1002212345678"
        assertFalse(MusicUrlResolver.isUrlRejected(preview))
        MusicUrlResolver.rejectUrl(preview)
        assertTrue(MusicUrlResolver.isUrlRejected(preview))
        assertTrue("CDN 换签名参数仍是同一坏资源", MusicUrlResolver.isUrlRejected(previewNewSign))
        assertFalse("同 link 另一脚本返回的完整版 URL 必须仍可采用", MusicUrlResolver.isUrlRejected(full))
    }

    @Test
    fun `空白 URL 不进入拒绝表`() {
        MusicUrlResolver.rejectUrl("")
        MusicUrlResolver.rejectUrl("   ")
        assertFalse(MusicUrlResolver.isUrlRejected(""))
    }

    @Test
    fun `探测等待保持速度优先（不超过 1_2 秒）`() {
        assertTrue(MusicUrlResolver.PROBE_WAIT_MS in 600..1_200)
    }

    @Test
    fun `探测共享总等待不超过两个窗口（慢网首包可一次补等）`() {
        assertEquals(MusicUrlResolver.PROBE_WAIT_MS * 2, MusicUrlResolver.PROBE_TOTAL_WAIT_MS)
    }

    // ── 剔除错版本流后的「已收口在线」假象（2026-12-19 冒烟日志实锤） ──

    @Test
    fun `被剔除的流仍是当前流且摘要写着脚本源时判为仍在冒充在线`() {
        val bad = "https://sycdn.kuwo.cn/a/b.mp3?vkey=1"
        assertTrue(
            PlaybackRecoveryPolicy.rejectedStreamStillAdvertised(
                liveUrl = bad,
                rejectedUrl = bad,
                linksSummary = "kw@128k",
            ),
        )
    }

    @Test
    fun `换源成功后当前流已不是被剔除 URL 时不再判冒充`() {
        val bad = "https://sycdn.kuwo.cn/a/b.mp3?vkey=1"
        val good = "https://isure6.stream.qqmusic.qq.com/full.m4a"
        assertFalse(
            PlaybackRecoveryPolicy.rejectedStreamStillAdvertised(good, bad, "tx@320k"),
        )
        assertFalse(
            PlaybackRecoveryPolicy.rejectedStreamStillAdvertised(null, bad, "kw@128k"),
        )
    }

    @Test
    fun `B 站兜底摘要不被当成本次剔除流的冒充`() {
        val bad = "https://sycdn.kuwo.cn/a/b.mp3?vkey=1"
        assertFalse(
            PlaybackRecoveryPolicy.rejectedStreamStillAdvertised(bad, bad, "B站音轨"),
        )
    }
}
