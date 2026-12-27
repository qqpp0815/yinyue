package com.yinyue.player.domain.play

/**
 * 切歌瞬间的界面中间态（2026-12-21 用户报告：点「下一首」后界面仍显示上一首，
 * 过一会儿才切过去）。
 *
 * 起播链（playInternal）要读实体、算基准、停播放器之后才写 _nowPlaying；在此之前
 * 队列下标已经跳到新曲，界面却还挂着上一首的曲名/歌词/时长/封面。这里给出切歌
 * 瞬间的中间态：曲目信息立即切到目标曲，旧歌词与旧源标签/时长/封面/播放中标记
 * 一律清掉，等起播链按实体数据补齐（不改任何播放/换源路径，只提前展示）。
 */
internal object PendingNowPlayingPolicy {

    fun pendingTrack(
        current: NowPlaying,
        musicId: Long,
        songName: String,
        artistName: String,
    ): NowPlaying = current.copy(
        musicId = musicId,
        songName = songName,
        artistName = artistName,
        lyricText = null,
        linksSummary = "",
        switching = true,
        exhausted = false,
        exhaustedReason = "",
        durationMs = null,
        coverUrl = null,
        linkState = "",
        mvMode = false,
        mvAudioUrl = null,
        playingLinkId = null,
    )
}
