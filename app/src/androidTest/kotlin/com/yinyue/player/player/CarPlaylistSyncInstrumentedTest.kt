package com.yinyue.player.player

import android.os.Handler
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.yinyue.player.domain.play.PlaybackQueue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class CarPlaylistSyncInstrumentedTest {

    private fun awaitQueueSync() {
        val latch = CountDownLatch(1)
        Handler(Looper.getMainLooper()).postDelayed(latch::countDown, 250L)
        assertTrue(latch.await(2L, TimeUnit.SECONDS))
    }

    private fun onMain(block: () -> Unit) {
        InstrumentationRegistry.getInstrumentation().runOnMainSync(block)
    }

    private fun newPlayer(context: android.content.Context): ExoPlayer {
        val cacheFactory = com.yinyue.player.player.cache.MusicCache.cacheDataSourceFactory(context)
        return ExoPlayer.Builder(context)
            .setMediaSourceFactory(
                MvAwareSourceFactory(
                    androidx.media3.exoplayer.source.DefaultMediaSourceFactory(cacheFactory),
                    cacheFactory,
                )
            )
            .build()
    }

    private fun newPlayerAndSync(context: android.content.Context): Pair<ExoPlayer, QueueAwarePlayer> {
        val player = newPlayer(context)
        val carPlayer = QueueAwarePlayer(player, context)
        onMain {
            carPlayer.wrappedPlayer.setMediaItems(
                (0 until PlaybackQueue.items.value.size).map {
                    MediaItem.Builder().setUri("").build()
                },
            )
            carPlayer.wrappedPlayer.seekTo(PlaybackQueue.currentIndex.value, 0L)
        }
        awaitQueueSync()
        return player to carPlayer
    }

    @Test
    fun fullQueueSyncKeepsLiveMediaWindow() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        PlaybackQueue.playList(
            listOf(
                PlaybackQueue.Item.Audio(1L, "Song One", "Artist One"),
                PlaybackQueue.Item.Audio(2L, "Song Two", "Artist Two"),
                PlaybackQueue.Item.Audio(3L, "Song Three", "Artist Three"),
            ),
            1,
        )
        val (player, carPlayer) = newPlayerAndSync(context)
        onMain {
            assertEquals(3, player.mediaItemCount)
            assertEquals(1, player.currentMediaItemIndex)
            assertEquals("", player.getMediaItemAt(1).localConfiguration?.uri?.toString() ?: "")
            player.replaceMediaItem(1, MediaItem.fromUri("https://live.example/audio.mp3"))
        }
        awaitQueueSync()
        onMain {
            assertEquals(3, player.mediaItemCount)
            assertEquals(1, player.currentMediaItemIndex)
            assertNotNull(player.getMediaItemAt(1).localConfiguration)
            assertEquals("https://live.example/audio.mp3", player.getMediaItemAt(1).localConfiguration?.uri?.toString() ?: "")
            carPlayer.releaseQueueSync()
            player.release()
        }
    }

    @Test
    fun queueGrowthAddsPlaceholderWithoutRebuildingLiveWindow() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val baseQueue = listOf(
            PlaybackQueue.Item.Audio(1L, "Song One", "Artist One"),
            PlaybackQueue.Item.Audio(2L, "Song Two", "Artist Two"),
        )
        PlaybackQueue.playList(baseQueue, 0)
        val (player, carPlayer) = newPlayerAndSync(context)
        onMain {
            assertEquals(2, player.mediaItemCount)
            assertEquals(0, player.currentMediaItemIndex)
            player.replaceMediaItem(0, MediaItem.fromUri("https://live.example/audio.mp3"))
            PlaybackQueue.playList(
                baseQueue + PlaybackQueue.Item.Audio(3L, "Song Three", "Artist Three"),
                0,
            )
        }
        awaitQueueSync()
        onMain {
            assertEquals(3, player.mediaItemCount)
            assertEquals(0, player.currentMediaItemIndex)
            assertEquals("https://live.example/audio.mp3", player.getMediaItemAt(0).localConfiguration?.uri?.toString() ?: "")
            assertEquals("", player.getMediaItemAt(2).localConfiguration?.uri?.toString() ?: "")
            carPlayer.releaseQueueSync()
            player.release()
        }
    }

    @Test
    fun queueIndexChangeMovesLiveWindowToTarget() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        PlaybackQueue.playList(
            listOf(
                PlaybackQueue.Item.Audio(1L, "Song One", "Artist One"),
                PlaybackQueue.Item.Audio(2L, "Song Two", "Artist Two"),
                PlaybackQueue.Item.Audio(3L, "Song Three", "Artist Three"),
            ),
            1,
        )
        val (player, carPlayer) = newPlayerAndSync(context)
        onMain {
            assertEquals(3, player.mediaItemCount)
            assertEquals(1, player.currentMediaItemIndex)
            player.replaceMediaItem(1, MediaItem.fromUri("https://live.example/audio.mp3"))
            PlaybackQueue.jumpTo(2)
        }
        awaitQueueSync()
        onMain {
            assertEquals(3, player.mediaItemCount)
            assertEquals(2, player.currentMediaItemIndex)
            assertEquals("https://live.example/audio.mp3", player.getMediaItemAt(2).localConfiguration?.uri?.toString() ?: "")
            carPlayer.releaseQueueSync()
            player.release()
        }
    }

    @Test
    fun playingUrlKeepsCarPlaylistWindows() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        PlaybackQueue.playList(
            listOf(
                PlaybackQueue.Item.Audio(1L, "Song One", "Artist One"),
                PlaybackQueue.Item.Audio(2L, "Song Two", "Artist Two"),
                PlaybackQueue.Item.Audio(3L, "Song Three", "Artist Three"),
            ),
            1,
        )
        val (player, carPlayer) = newPlayerAndSync(context)
        onMain {
            assertEquals(3, player.mediaItemCount)
            assertEquals(1, player.currentMediaItemIndex)
            carPlayer.setMediaItem(MediaItem.fromUri("https://live.example/audio.mp3"))
        }
        awaitQueueSync()
        onMain {
            assertEquals(3, player.mediaItemCount)
            assertEquals(1, player.currentMediaItemIndex)
            assertEquals(
                "https://live.example/audio.mp3",
                player.getMediaItemAt(1).localConfiguration?.uri?.toString() ?: "",
            )
            carPlayer.releaseQueueSync()
            player.release()
        }
    }

    @Test
    fun sameSizeQueueMovesLiveWindowToTargetIndex() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        PlaybackQueue.playList(
            listOf(
                PlaybackQueue.Item.Audio(1L, "Song One", "Artist One"),
                PlaybackQueue.Item.Audio(2L, "Song Two", "Artist Two"),
                PlaybackQueue.Item.Audio(3L, "Song Three", "Artist Three"),
            ),
            1,
        )
        val (player, carPlayer) = newPlayerAndSync(context)
        onMain {
            assertEquals(3, player.mediaItemCount)
            assertEquals(1, player.currentMediaItemIndex)
            player.replaceMediaItem(1, MediaItem.fromUri("https://live.example/audio.mp3"))
            PlaybackQueue.jumpTo(2)
        }
        awaitQueueSync()
        onMain {
            assertEquals(3, player.mediaItemCount)
            assertEquals(2, player.currentMediaItemIndex)
            assertEquals(
                "https://live.example/audio.mp3",
                player.getMediaItemAt(2).localConfiguration?.uri?.toString() ?: "",
            )
            assertEquals(
                "",
                player.getMediaItemAt(1).localConfiguration?.uri?.toString() ?: "",
            )
            assertEquals(
                "",
                player.getMediaItemAt(0).localConfiguration?.uri?.toString() ?: "",
            )
            carPlayer.releaseQueueSync()
            carPlayer.releaseQueueSync()
            player.release()
        }
    }

    private fun taggedLiveItem(uri: String, title: String, artist: String): MediaItem =
        MediaItem.Builder()
            .setUri(uri)
            .setMediaMetadata(
                androidx.media3.common.MediaMetadata.Builder()
                    .setTitle(title)
                    .setArtist(artist)
                    .build(),
            )
            .build()

    @Test
    fun staleLiveUriOfDifferentSongIsDroppedWhenQueueSwitches() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        PlaybackQueue.playList(
            listOf(
                PlaybackQueue.Item.Audio(1L, "Song One", "Artist One"),
                PlaybackQueue.Item.Audio(2L, "Song Two", "Artist Two"),
            ),
            0,
        )
        val (player, carPlayer) = newPlayerAndSync(context)
        val oldLive = "https://live.example/old-song.mp3"
        onMain {
            carPlayer.replaceMediaItem(0, taggedLiveItem(oldLive, "Song One", "Artist One"))
            assertEquals(oldLive, player.getMediaItemAt(0).localConfiguration?.uri?.toString() ?: "")
            // 用户改播另一张歌单第一首（同尺寸队列替换）：旧曲 live 不得被搬进新首曲窗口
            PlaybackQueue.playList(
                listOf(
                    PlaybackQueue.Item.Audio(2L, "Song Two", "Artist Two"),
                    PlaybackQueue.Item.Audio(3L, "Song Three", "Artist Three"),
                ),
                0,
            )
        }
        awaitQueueSync()
        onMain {
            val uri0 = player.getMediaItemAt(0).localConfiguration?.uri?.toString()
            val uri1 = player.getMediaItemAt(1).localConfiguration?.uri?.toString()
            assertEquals("旧曲 live 直链不得被搬到新歌单首曲窗口（否则车机 play 显示 A 播 B）", "", uri0 ?: "")
            assertEquals("", uri1 ?: "")
            assertFalse("旧曲 live 必须被停止，不能被车机 play 重新拉起", player.isPlaying)
            carPlayer.releaseQueueSync()
            player.release()
        }
    }

    @Test
    fun sameSongLiveUriStillMovesAcrossQueueReorder() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        PlaybackQueue.playList(
            listOf(
                PlaybackQueue.Item.Audio(1L, "Song One", "Artist One"),
                PlaybackQueue.Item.Audio(2L, "Song Two", "Artist Two"),
            ),
            0,
        )
        val (player, carPlayer) = newPlayerAndSync(context)
        val live = "https://live.example/song-one.mp3"
        onMain {
            carPlayer.replaceMediaItem(0, taggedLiveItem(live, "Song One", "Artist One"))
            PlaybackQueue.playList(
                listOf(
                    PlaybackQueue.Item.Audio(2L, "Song Two", "Artist Two"),
                    PlaybackQueue.Item.Audio(1L, "Song One", "Artist One"),
                ),
                1,
            )
        }
        awaitQueueSync()
        onMain {
            assertEquals("", player.getMediaItemAt(0).localConfiguration?.uri?.toString() ?: "")
            assertEquals(live, player.getMediaItemAt(1).localConfiguration?.uri?.toString() ?: "")
            carPlayer.releaseQueueSync()
            player.release()
        }
    }

    @Test
    fun carPlayOnStaleLiveWindowDoesNotResumeOldSong() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        PlaybackQueue.playList(
            listOf(
                PlaybackQueue.Item.Audio(990001L, "Song One", "Artist One"),
                PlaybackQueue.Item.Audio(990002L, "Song Two", "Artist Two"),
            ),
            0,
        )
        val (player, carPlayer) = newPlayerAndSync(context)
        val oldLive = "https://live.example/stale-old-song.mp3"
        onMain {
            // 队列已是新歌单，但 delegate 当前窗口仍残留上一首旧 live（模拟切歌单窗口的竞态）
            carPlayer.replaceMediaItem(0, taggedLiveItem(oldLive, "Old Song", "Old Artist"))
            assertEquals(oldLive, player.getMediaItemAt(0).localConfiguration?.uri?.toString() ?: "")
            carPlayer.play()
        }
        awaitQueueSync()
        onMain {
            val nowUri = player.getMediaItemAt(0).localConfiguration?.uri?.toString() ?: ""
            assertEquals("车机 play 不得把旧曲 live 窗口当新歌恢复", "", nowUri)
            assertFalse("旧曲不得被车机 play 重新拉起播放", player.isPlaying)
            carPlayer.releaseQueueSync()
            player.release()
        }
    }
}
