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

    /**
     * 等待队列同步 collector 落一次占位队列（2026-12-05 三台 AVD 并发实锤）：
     * 固定 Thread.sleep(300/400) 在机器负载高时不够，用例会偶发读到 mediaItemCount=0
     * （expected 3 but was 0）。改为条件轮询：既消除 flake，也不拖慢正常路径。
     */
    private fun awaitPlaceholderPlaylist(
        player: QueueAwarePlayer,
        expectedCount: Int,
        timeoutMs: Long = 10_000,
    ): Boolean {
        fun count(): Int {
            var value = -1
            InstrumentationRegistry.getInstrumentation().runOnMainSync { value = player.mediaItemCount }
            return value
        }
        val t0 = System.currentTimeMillis()
        while (System.currentTimeMillis() - t0 < timeoutMs) {
            if (count() == expectedCount) return true
            Thread.sleep(20)
        }
        return count() == expectedCount
    }

    /**
     * 等待 session 路由的 live 直链落到目标窗口（2026-12-05 三台并发实锤）：
     * 队列同步 collector 与 setMediaItems 在同一主线程队列里竞争，负载高时
     * 断言会读到 collector 刚落下的全占位快照（expected live but was ""）。
     * 这里轮询到 live 或超时，既保留"必须保住 live"的判据，也不制造假红。
     */
    private fun awaitLiveUriAt(
        player: QueueAwarePlayer,
        index: Int,
        expectedUri: String,
        timeoutMs: Long = 10_000,
    ): Boolean {
        fun matches(): Boolean {
            var value: String? = null
            InstrumentationRegistry.getInstrumentation().runOnMainSync { value = uriAt(player, index) }
            return value == expectedUri
        }
        val t0 = System.currentTimeMillis()
        while (System.currentTimeMillis() - t0 < timeoutMs) {
            if (matches()) return true
            Thread.sleep(20)
        }
        return matches()
    }

    @Test
    fun sessionRoutedSetMediaItemsWithStartPositionKeepsLiveUri() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val queueAware = newQueueAware(context)
        try {
            onMain { PlaybackQueue.playList(queueItems(), 0) }
            // 让队列同步 collector 先落一次占位队列（复现旧 bug 的现场：delegate 全占位）
            assertTrue("前置：队列同步必须落出 3 条占位项", awaitPlaceholderPlaylist(queueAware, 3))
            // session 路由形状：onSetMediaItems([live], -1, pos) → setMediaItems(list, startIndex, pos)
            onMain { queueAware.setMediaItems(listOf(liveItem()), 0, C.TIME_UNSET) }
            assertTrue(
                "session 路由的 setMediaItem 必须保住 live 直链（旧版被抹成空占位 → " +
                    "play() 落 blank 窗口分支 → 单 tap 双 playInternal）",
                awaitLiveUriAt(queueAware, 0, "https://live.example/stream/kw-test.mp3"),
            )
            onMain {
                assertEquals(
                    "队列形状必须保留（车机播放列表不回归）",
                    3,
                    queueAware.mediaItemCount,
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
            assertTrue("前置：队列同步必须落出 3 条占位项", awaitPlaceholderPlaylist(queueAware, 3))
            // controller.setMediaItem 的另一路由形状（MediaControllerImplBase.setMediaItem
            // 本地映射为 setMediaItemsInternal(singletonList)）
            onMain { queueAware.setMediaItems(listOf(liveItem())) }
            assertTrue(
                "1-arg setMediaItems([live]) 同样必须保住 live 直链",
                awaitLiveUriAt(queueAware, 0, "https://live.example/stream/kw-test.mp3"),
            )
            onMain {
                assertEquals(3, queueAware.mediaItemCount)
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

    /**
     * 车机会话命令快照回归（2026-12-05 三 AVD 会话冒烟实锤）：
     * MediaController 连接时缓存 availableCommands，之后只靠 onAvailableCommandsChanged 刷新。
     * 旧实现按队列动态隐藏 NEXT → 空队列连接后控制器永久认为"没有 NEXT"，
     * seekToNext() 被 media3 静默丢弃（日志 commands=28 hasNext=false、
     * "Controller isn't allowed to call command= 9"）。
     *
     * 本用例不依赖公网，直接驱动 QueueAwarePlayer：
     * ① 空队列时 getAvailableCommands() 必须已含 NEXT/PREVIOUS（连接快照正确）；
     * ② 队列变化后已注册 listener 必须收到增强命令集（事件刷新链路正确）。
     */
    @Test
    fun carSessionCommandsAlwaysExposeNextAndRefreshOnQueueChange() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val queueAware = newQueueAware(context)
        val received = java.util.concurrent.CopyOnWriteArrayList<androidx.media3.common.Player.Commands>()
        val listener = object : androidx.media3.common.Player.Listener {
            override fun onAvailableCommandsChanged(availableCommands: androidx.media3.common.Player.Commands) {
                received.add(availableCommands)
            }
        }
        try {
            onMain { PlaybackQueue.clear() }
            onMain { queueAware.addListener(listener) }
            // ① 空队列连接快照：车机通常在启动、队列为空时连接
            onMain {
                val commands = queueAware.availableCommands
                assertTrue(
                    "空队列时 NEXT 必须可用（否则车机连切全部丢键）：commands=${commands.size()}",
                    commands.contains(androidx.media3.common.Player.COMMAND_SEEK_TO_NEXT),
                )
                assertTrue(
                    "空队列时 PREVIOUS 必须可用：commands=${commands.size()}",
                    commands.contains(androidx.media3.common.Player.COMMAND_SEEK_TO_PREVIOUS),
                )
            }
            // ② 队列变化必须主动重发增强命令集（控制器只认这个事件）
            onMain { PlaybackQueue.playList(queueItems(), 0) }
            val t0 = System.currentTimeMillis()
            var refreshed: androidx.media3.common.Player.Commands? = null
            while (System.currentTimeMillis() - t0 < 10_000) {
                refreshed = received.lastOrNull {
                    it.contains(androidx.media3.common.Player.COMMAND_SEEK_TO_NEXT)
                }
                if (refreshed != null) break
                Thread.sleep(20)
            }
            assertNotNull(
                "队列变化后必须向 listener 重发含 NEXT 的命令集（否则控制器快照永不刷新）",
                refreshed,
            )
        } finally {
            onMain { queueAware.removeListener(listener) }
            onMain { queueAware.release() }
            onMain { PlaybackQueue.clear() }
        }
    }

    /**
     * 会话换曲的 live 直链权威回归（2026-12-05 会话冒烟根因）。
     *
     * PlayerController.playUrl 走 MediaController.replaceMediaItem 换当前项。media3
     * 链路最终落到 QueueAwarePlayer.replaceMediaItem；若该类不覆写（ForwardingPlayer
     * 原样透传），pendingLiveUri 仍停留在上一首。下一次队列同步（items/index 变化）
     * 就会用旧直链覆盖新直链 → 播放器被拉回 BUFFERING/IDLE，控制器侧 isPlaying
     * 永不触发（底层 raw 却是 READY）。
     */
    @Test
    fun sessionReplaceMediaItemKeepsNewLiveUriAcrossQueueSync() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val queueAware = newQueueAware(context)
        try {
            onMain { PlaybackQueue.playList(queueItems(), 0) }
            assertTrue("前置：队列同步必须落出 3 条占位项", awaitPlaceholderPlaylist(queueAware, 3))

            val firstLive = "https://live.example/stream/first-song.mp3"
            val secondLive = "https://live.example/stream/second-song.mp3"
            onMain { queueAware.replaceMediaItem(0, MediaItem.fromUri(firstLive)) }
            onMain { assertEquals("首次 replace 后 live 直链必须落到当前项", firstLive, uriAt(queueAware, 0)) }

            // 模拟换曲：会话 replace 新直链（这是旧实现遗漏的写入点）
            onMain { queueAware.replaceMediaItem(0, MediaItem.fromUri(secondLive)) }
            onMain { assertEquals("replace 必须立即替换当前项直链", secondLive, uriAt(queueAware, 0)) }

            // 再触发一次队列同步（切 index → items/index collector 重跑）
            onMain { PlaybackQueue.jumpTo(1) }
            val t0 = System.currentTimeMillis()
            var liveAtNewIndex: String? = null
            while (System.currentTimeMillis() - t0 < 10_000) {
                onMain { liveAtNewIndex = uriAt(queueAware, 1) }
                if (liveAtNewIndex == secondLive) break
                Thread.sleep(20)
            }
            onMain {
                // 同步会把 live 直链从旧下标搬到新当前项（0 → 1），这是正确行为；
                // 真正的回归点是「不得回退成上一首的旧直链」。
                assertEquals(
                    "live 直链必须随当前下标搬到新项，且必须是会话新设置的直链",
                    secondLive,
                    uriAt(queueAware, 1),
                )
                assertTrue(
                    "旧直链不得回退到任何队列项（否则播放器会切回上一首的流）",
                    (0 until queueAware.mediaItemCount).none { uriAt(queueAware, it) == firstLive },
                )
                assertTrue(
                    "非当前队列项必须保持空占位",
                    PlaceholderAdvance.isBlankPlaceholderUri(uriAt(queueAware, 0)) &&
                        PlaceholderAdvance.isBlankPlaceholderUri(uriAt(queueAware, 2)),
                )
            }
        } finally {
            onMain { queueAware.release() }
            onMain { PlaybackQueue.clear() }
        }
    }

    /**
     * 端到端会话 IPC 回归（2026-12-05 会话冒烟根因，最强证据）：
     * 通过真实的 MediaController.replaceMediaItem（跨进程/跨会话）设置新直链，
     * 断言服务端 QueueAwarePlayer 的当前项确实是新直链，且随后队列同步不回退。
     * 这是 PlayerController.playUrl 实际走的路径，比同进程直调更接近车机现场。
     */
    @Test
    fun controllerReplaceMediaItemReachesServiceLiveUri() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val token = androidx.media3.session.SessionToken(
            context,
            android.content.ComponentName(context, PlaybackService::class.java),
        )
        val controller = androidx.media3.session.MediaController.Builder(context, token)
            .buildAsync()
            .get(15, java.util.concurrent.TimeUnit.SECONDS)
        try {
            onMain { PlaybackQueue.playList(queueItems(), 0) }
            val deadline = System.currentTimeMillis() + 10_000
            var count = -1
            while (System.currentTimeMillis() < deadline) {
                onMain { count = controller.mediaItemCount }
                if (count == 3) break
                Thread.sleep(20)
            }
            onMain { assertEquals("前置：会话队列必须有 3 项", 3, controller.mediaItemCount) }

            val live = "https://live.example/stream/controller-ipc.mp3"
            onMain { controller.replaceMediaItem(0, MediaItem.fromUri(live)) }
            var seen: String? = null
            val t0 = System.currentTimeMillis()
            while (System.currentTimeMillis() - t0 < 10_000) {
                onMain { seen = controller.getMediaItemAt(0).localConfiguration?.uri?.toString() }
                if (seen == live) break
                Thread.sleep(20)
            }
            onMain {
                assertEquals(
                    "MediaController.replaceMediaItem 必须把新直链落到服务端当前项",
                    live,
                    controller.getMediaItemAt(0).localConfiguration?.uri?.toString(),
                )
            }

            onMain { PlaybackQueue.jumpTo(1) }
            var moved: String? = null
            val t1 = System.currentTimeMillis()
            while (System.currentTimeMillis() - t1 < 10_000) {
                onMain { moved = controller.getMediaItemAt(1).localConfiguration?.uri?.toString() }
                if (moved == live) break
                Thread.sleep(20)
            }
            onMain {
                assertEquals(
                    "会话新直链必须随当前下标搬迁（不得被旧值覆盖）",
                    live,
                    controller.getMediaItemAt(1).localConfiguration?.uri?.toString(),
                )
                assertTrue(
                    "搬迁后旧下标必须回到空占位",
                    PlaceholderAdvance.isBlankPlaceholderUri(
                        controller.getMediaItemAt(0).localConfiguration?.uri?.toString(),
                    ),
                )
            }
        } finally {
            onMain { controller.release() }
            onMain { PlaybackQueue.clear() }
        }
    }

    @Test
    fun initListenerReceivesPlaybackStateAfterSetMediaItem() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val queueAware = newQueueAware(context)
        val states = java.util.concurrent.CopyOnWriteArrayList<Int>()
        val listener = object : androidx.media3.common.Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                states.add(playbackState)
            }
        }
        try {
            onMain { PlaybackQueue.clear() }
            onMain { queueAware.addListener(listener) }
            onMain { queueAware.setMediaItem(MediaItem.fromUri("https://live.example/stream/kw-test.mp3")) }
            onMain { queueAware.prepare() }
            val t0 = System.currentTimeMillis()
            while (System.currentTimeMillis() - t0 < 5_000) {
                if (states.any { it == androidx.media3.common.Player.STATE_BUFFERING || it == androidx.media3.common.Player.STATE_READY }) break
                Thread.sleep(20)
            }
            android.util.Log.i("YY-CAR", "init listener states=${states}")
            org.junit.Assert.assertTrue("addListener 必须收到播放态事件：states=$states", states.isNotEmpty())
        } finally {
            onMain { queueAware.removeListener(listener) }
            onMain { queueAware.release() }
            onMain { PlaybackQueue.clear() }
        }
    }

    /**
     * 会话 listener 包装回归（2026-12-05 三 AVD 实锤，第 3/4 类状态不同步）：
     *
     * 旧实现用 Kotlin `by` 委托包装 `Player.Listener`——它只转发抽象方法，而
     * `Player.Listener` 的所有回调都是 Java default 方法，于是包装层收不到任何事件，
     * 会话层 MediaSessionImpl$PlayerListener 也就拿不到状态：服务端已 READY、
     * playWhenReady=true，控制器却一直 BUFFERING/pwr=false（播放键变停止键）。
     *
     * 这里钉住两件事：① addListener 注册的 listener 必须收到 onEvents；
     * ② onAvailableCommandsChanged 收到的命令集必须含 NEXT（底层原始事件被改写）。
     */
    @Test
    fun wrappedListenerReceivesEventsAndEnhancedCommands() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val queueAware = newQueueAware(context)
        val events = java.util.concurrent.atomic.AtomicInteger(0)
        val commandSets = java.util.concurrent.CopyOnWriteArrayList<androidx.media3.common.Player.Commands>()
        val listener = object : androidx.media3.common.Player.Listener {
            override fun onEvents(player: androidx.media3.common.Player, events2: androidx.media3.common.Player.Events) {
                events.incrementAndGet()
            }

            override fun onAvailableCommandsChanged(availableCommands: androidx.media3.common.Player.Commands) {
                commandSets.add(availableCommands)
            }
        }
        try {
            onMain { PlaybackQueue.clear() }
            onMain { queueAware.addListener(listener) }
            onMain {
                queueAware.setMediaItem(MediaItem.fromUri("https://live.example/stream/wrap.mp3"))
            }
            onMain { queueAware.prepare() }
            val t0 = System.currentTimeMillis()
            while (System.currentTimeMillis() - t0 < 5_000 && events.get() == 0) {
                Thread.sleep(20)
            }
            assertTrue(
                "包装后的 listener 必须收到 onEvents（by 委托会吞掉 default 方法）",
                events.get() > 0,
            )
            val deadline = System.currentTimeMillis() + 5_000
            while (System.currentTimeMillis() < deadline &&
                commandSets.none {
                    it.contains(androidx.media3.common.Player.COMMAND_SEEK_TO_NEXT)
                }
            ) {
                Thread.sleep(20)
            }
            assertTrue(
                "onAvailableCommandsChanged 必须下发增强命令集（含 NEXT），实际=" +
                    commandSets.map { it.size() },
                commandSets.any { it.contains(androidx.media3.common.Player.COMMAND_SEEK_TO_NEXT) },
            )
        } finally {
            onMain { queueAware.removeListener(listener) }
            onMain { queueAware.release() }
            onMain { PlaybackQueue.clear() }
        }
    }

    @Test
    fun queueSyncAloneStillProducesPlaceholderPlaylist() {
        // 反向钉死：队列同步（全占位）不得被 session 路由判定误伤（CarPlaylistSync 全空 URI）
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val queueAware = newQueueAware(context)
        try {
            onMain { PlaybackQueue.playList(queueItems(), 0) }
            assertTrue("前置：队列同步必须落出 3 条占位项", awaitPlaceholderPlaylist(queueAware, 3))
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
