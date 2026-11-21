package com.yinyue.player.player

import android.content.Context
import android.os.SystemClock
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.yinyue.player.player.cache.MusicCache
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 空 URI 占位项守卫的设备集成回归（根因⑧，2026-11-21 冒烟第 16 项 K·空 URL 守卫）：
 * 车机队列同步把整个队列以空 URI 占位项塞进 delegate ExoPlayer 时间线；当前曲流尾
 * ExoPlayer 预加载"下一项"会把空 URI 当媒体打开 → CacheDataSource→DefaultDataSource→
 * FileDataSource.openLocalFile("") → ENOENT（冒烟全会话 7 次，被「IO错误@尾部→自动
 * 下一首」自愈掩盖）。修复后空 URI 必须路由到静音占位源，整链不再产生任何播放错误。
 */
@RunWith(AndroidJUnit4::class)
class BlankPlaceholderMediaSourceInstrumentedTest {

    private fun onMain(block: () -> Unit) {
        InstrumentationRegistry.getInstrumentation().runOnMainSync(block)
    }

    /** 与 CarPlaylistSyncInstrumentedTest 同款播放器装配（真实 MvAwareSourceFactory 链） */
    private fun newPlayer(context: Context): ExoPlayer {
        val cacheFactory = MusicCache.cacheDataSourceFactory(context)
        return ExoPlayer.Builder(context)
            .setMediaSourceFactory(
                MvAwareSourceFactory(
                    DefaultMediaSourceFactory(cacheFactory),
                    cacheFactory,
                ),
            )
            .build()
    }

    private fun blankItem(title: String): MediaItem =
        MediaItem.Builder()
            .setUri("")
            .setMediaMetadata(MediaMetadata.Builder().setTitle(title).setArtist("占位歌手").build())
            .build()

    @Test
    fun factoryRoutesBlankUriToPlaceholderSilenceSource() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val cacheFactory = MusicCache.cacheDataSourceFactory(context)
        val factory = MvAwareSourceFactory(DefaultMediaSourceFactory(cacheFactory), cacheFactory)
        val item = blankItem("下一首占位")
        val real = MediaItem.Builder().setUri("https://live.example/audio.mp3").build()
        onMain {
            val fromBlank = factory.createMediaSource(item)
            assertTrue("空 URI 占位项必须路由到静音占位源（不得开数据源）", fromBlank is BlankPlaceholderMediaSource)
            assertEquals(
                "占位源必须保留原 MediaItem（车机播放列表标题/歌手元数据不回归）",
                item,
                fromBlank.mediaItem,
            )
            assertFalse("真实直链不得走占位静音源", factory.createMediaSource(real) is BlankPlaceholderMediaSource)
        }
    }

    @Test
    fun blankUriItemPlaysToEndedWithoutError() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val player = newPlayer(context)
        val errors = CopyOnWriteArrayList<PlaybackException>()
        val ended = AtomicBoolean(false)
        onMain {
            player.addListener(
                object : Player.Listener {
                    override fun onPlayerError(error: PlaybackException) {
                        errors.add(error)
                    }

                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (playbackState == Player.STATE_ENDED) ended.set(true)
                    }
                },
            )
            // 修复前：空 URI → ProgressiveMediaSource → FileDataSource.openLocalFile("") →
            // ENOENT → IDLE 死（错误码 IO_FILE_NOT_FOUND）；修复后：静音 10ms 自然到 ENDED
            player.setMediaItem(PlaybackService.buildMediaItem("", "占位标题", "占位歌手", 10_000L, null))
            player.prepare()
            player.play()
        }
        val deadline = SystemClock.elapsedRealtime() + 5_000
        while (!ended.get() && errors.isEmpty() && SystemClock.elapsedRealtime() < deadline) {
            Thread.sleep(50)
        }
        onMain { player.release() }
        assertTrue("空 URI 占位项应（静音）播放到 ENDED，实际 errors=$errors", ended.get())
        assertTrue("空 URI 不得触发播放错误（ENOENT 根因回归）: $errors", errors.isEmpty())
    }

    @Test
    fun blankUriQueueBurnsThroughToEndedWithoutError() {
        // 拦截链失效时的兜底路径：全占位队列快速烧穿到 ENDED，全程无错误、不静音卡死
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val player = newPlayer(context)
        val errors = CopyOnWriteArrayList<PlaybackException>()
        val ended = AtomicBoolean(false)
        onMain {
            player.addListener(
                object : Player.Listener {
                    override fun onPlayerError(error: PlaybackException) {
                        errors.add(error)
                    }

                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (playbackState == Player.STATE_ENDED) ended.set(true)
                    }
                },
            )
            player.setMediaItems(
                listOf(blankItem("占位 1"), blankItem("占位 2"), blankItem("占位 3"), blankItem("占位 4")),
            )
            player.prepare()
            player.play()
        }
        val deadline = SystemClock.elapsedRealtime() + 8_000
        while (!ended.get() && errors.isEmpty() && SystemClock.elapsedRealtime() < deadline) {
            Thread.sleep(50)
        }
        onMain { player.release() }
        assertTrue("全占位队列应烧穿到 ENDED（不静音卡死），实际 errors=$errors", ended.get())
        assertTrue("烧穿全程不得触发播放错误: $errors", errors.isEmpty())
    }
}
