package com.yinyue.player.player

import android.os.Handler
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.yinyue.player.domain.play.PlaybackQueue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
            player.release()
        }
    }
}
