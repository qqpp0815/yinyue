package com.yinyue.player.domain.play

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 切歌瞬间界面中间态（2026-12-21 用户报告：点「下一首」后界面仍显示上一首，
 * 过一会儿才切过去）。
 *
 * 队列下标已跳到新曲、起播链还没跑完（读实体/算基准/停播放器）之前，界面必须先切到
 * 目标曲，并清掉上一首残留的歌词、源标签、时长/封面、播放中标记与耗尽态。
 */
class PendingNowPlayingPolicyTest {

    private val previous = NowPlaying(
        musicId = 1L,
        songName = "上一首",
        artistName = "旧歌手",
        lyricText = "[00:00.00]上一首歌词",
        linksSummary = "kw@flac24bit",
        switching = false,
        exhausted = true,
        exhaustedReason = "旧提示",
        mvMode = true,
        durationMs = 229_000L,
        coverUrl = "http://cover/old.jpg",
        linkState = "在线",
        mvAudioUrl = "http://mv/old.m4a",
        playingLinkId = 7L,
    )

    @Test
    fun `切歌瞬间立即切曲目信息并清掉上一首的歌词与源标签`() {
        val next = PendingNowPlayingPolicy.pendingTrack(previous, 2L, "相见恨晚", "彭佳慧")
        assertEquals(2L, next.musicId)
        assertEquals("相见恨晚", next.songName)
        assertEquals("彭佳慧", next.artistName)
        assertNull("旧歌词必须清掉（否则整屏挂着上一首歌词）", next.lyricText)
        assertEquals("旧源标签必须清掉", "", next.linksSummary)
        assertTrue("切歌中间态必须处于 switching", next.switching)
        assertFalse("耗尽态不得从上一首带过来", next.exhausted)
        assertEquals("", next.exhaustedReason)
        assertEquals("", next.linkState)
        assertNull("旧时长不得挂在新曲上", next.durationMs)
        assertNull("旧封面不得挂在新曲上", next.coverUrl)
        assertFalse("上一首是 MV 时新曲不得仍是 MV 态", next.mvMode)
        assertNull(next.mvAudioUrl)
    }

    @Test
    fun `待切换态不得把上一首的播放中标记留给新曲`() {
        val next = PendingNowPlayingPolicy.pendingTrack(previous, 2L, "相见恨晚", "彭佳慧")
        assertNull("播放中标记必须清空，等新链起播成功再标", next.playingLinkId)
    }

    @Test
    fun `同曲重播也必须清歌词（起播链会重新加载）`() {
        val next = PendingNowPlayingPolicy.pendingTrack(previous, 1L, "上一首", "旧歌手")
        assertNull(next.lyricText)
        assertTrue(next.switching)
    }
}
