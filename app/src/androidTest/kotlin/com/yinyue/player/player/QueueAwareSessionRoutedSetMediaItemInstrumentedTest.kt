package com.yinyue.player.player

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.yinyue.player.domain.play.PlaybackQueue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 单 tap 双 playInternal 根因修复的设备级回归（疑点2，2026-11-21 冒烟实锤）：
 *
 * media3 session 把 MediaController.setMediaItem(item) 路由为
 * MediaSessionImpl.onSetMediaItemsOnHandler(ImmutableList.of(item), -1, pos) →
 * player.setMediaItems([item], …)。旧 QueueAwarePlayer.setMediaItems(List) 直接
 * syncDelegatePlaylist：delegate 全占位时 delegateLiveIndices 空 → setDelegatePlaylist
 * （pendingLiveUri=null）→ live 直链被抹成空占位（冒烟实锤日志
 * 「syncState op=set size=1 live=1 uris=[<blank>]」）→ 随后 c.play() 落 blank 窗口
 * 分支 → playQueueItemAt → 第二次完整 playInternal（1 次 tap = 2 次起播请求，
 * 两轮竞速可分别选中 kg/kw 不同源）。
 *
 * 修复后：session 路由形状的 setMediaItems([live]) 必须保住 live 直链（占位队列形状
 * 保留、live URI 落在队列当前项上）——blank 窗口不再出现，blank 分支不再误触发。
 * 这里直接以 session 侧调用的形状驱动 QueueAwarePlayer（onSetMediaItems 最终落在
 * setMediaItems(List, startIndex, startPositionMs) → setMediaItems(List)）。
 */
@RunWith(AndroidJUnit4::class)
class QueueAwareSessionRoutedSetMediaItemInstrumentedTest {

    private fun onMain(block: () -> Unit) {
        InstrumentationRegistry.getInstrumentation().runOnMainSync(block)
    }

    private fun newQueueAware(context: Context): QueueAwarePlayer {
        val delegate = ExoPlayer.Builder(context).build()
        return QueueAwarePlayer(delegate, context)
    }

    private fun liveItem(): MediaItem = MediaItem.Builder()
        .setUri("https://live.example/stream/kw-test.mp3")
        .setMediaMetadata(MediaMetadata.Builder().setTitle("山水之间").setArtist("许嵩").build())
        .build()

    private fun queueItems(): List<PlaybackQueue.Item> = listOf(
        PlaybackQueue.Item.Audio(1, "山水之间", "许嵩"),
        PlaybackQueue.Item.Audio(2, "九张机", "叶炫清"),
        PlaybackQueue.Item.Audio(3, "大鱼", "周深"),
    )

    private fun uriAt(player: QueueAwarePlayer, index: Int): String? =
        player.getMediaItemAt(index).localConfiguration?.uri?.toString()

    @Test
    fun sessionRoutedSetMediaItemsWithStartPositionKeepsLiveUri() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val queueAware = newQueueAware(context)
        try {
            onMain { PlaybackQueue.playList(queueItems(), 0) }
            // 让队列同步 collector 先落一次占位队列（复现旧 bug 的现场：delegate 全占位）
            Thread.sleep(300)
            // session 路由形状：onSetMediaItems([live], -1, pos) → setMediaItems(list, startIndex, pos)
            onMain { queueAware.setMediaItems(listOf(liveItem()), 0, C.TIME_UNSET) }
            onMain {
                assertEquals(
                    "队列形状必须保留（车机播放列表不回归）",
                    3,
                    queueAware.mediaItemCount,
                )
                assertEquals(
                    "session 路由的 setMediaItem 必须保住 live 直链（旧版被抹成空占位 → " +
                        "play() 落 blank 窗口分支 → 单 tap 双 playInternal）",
                    "https://live.example/stream/kw-test.mp3",
                    uriAt(queueAware, 0),
                )
            }
        } finally {
            onMain { queueAware.release() }
        }
    }

    @Test
    fun sessionRoutedSetMediaItemsListKeepsLiveUriAndNonLiveItemsStayPlaceholder() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val queueAware = newQueueAware(context)
        try {
            onMain { PlaybackQueue.playList(queueItems(), 0) }
            Thread.sleep(300)
            // controller.setMediaItem 的另一路由形状（MediaControllerImplBase.setMediaItem
            // 本地映射为 setMediaItemsInternal(singletonList)）
            onMain { queueAware.setMediaItems(listOf(liveItem())) }
            onMain {
                assertEquals(3, queueAware.mediaItemCount)
                assertEquals(
                    "1-arg setMediaItems([live]) 同样必须保住 live 直链",
                    "https://live.example/stream/kw-test.mp3",
                    uriAt(queueAware, 0),
                )
                // 其余队列项保持空占位（车机列表占位语义不变）
                assertTrue(
                    "占位项必须仍是空 URI",
                    PlaceholderAdvance.isBlankPlaceholderUri(uriAt(queueAware, 1)),
                )
                assertNotNull(queueAware.currentMediaItem?.localConfiguration?.uri)
            }
        } finally {
            onMain { queueAware.release() }
        }
    }

    @Test
    fun queueSyncAloneStillProducesPlaceholderPlaylist() {
        // 反向钉死：队列同步（全占位）不得被 session 路由判定误伤（CarPlaylistSync 全空 URI）
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val queueAware = newQueueAware(context)
        try {
            onMain { PlaybackQueue.playList(queueItems(), 0) }
            Thread.sleep(400)
            onMain {
                assertEquals(3, queueAware.mediaItemCount)
                for (i in 0 until queueAware.mediaItemCount) {
                    assertTrue(
                        "队列同步占位项必须全为空 URI（index=$i）",
                        PlaceholderAdvance.isBlankPlaceholderUri(uriAt(queueAware, i)),
                    )
                }
            }
        } finally {
            onMain { queueAware.release() }
        }
    }
}
