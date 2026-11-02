package com.yinyue.player.player

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 时长裁剪只对 DASH 分片（.m4s）生效（用户报告"有些歌曲没结束就下一首"，2026-10-24） */
class MvAwareSourceFactoryClipTest {

    @Test
    fun `B站音轨 m4s 需要裁剪`() {
        // DASH 分片提取器读出的时长常异常（几十分钟），按元数据裁剪是必要的
        assertTrue(MvAwareSourceFactory.needsDurationClip("https://upos.example.com/audio.m4s"))
    }

    @Test
    fun `普通 http 音频不裁剪`() {
        // mp3/flac 的真实时长 ExoPlayer 自读；按元数据硬裁会把元数据偏短的歌提前切断
        assertFalse(MvAwareSourceFactory.needsDurationClip("http://yinyue.example.net/kw/kw.php?type=mp3&id=1"))
        assertFalse(MvAwareSourceFactory.needsDurationClip("https://cdn.example.com/song.flac"))
    }

    @Test
    fun `本地文件不裁剪`() {
        assertFalse(MvAwareSourceFactory.needsDurationClip("file:///data/user/0/files/audio_downloads/1_kw.audio"))
    }
}
