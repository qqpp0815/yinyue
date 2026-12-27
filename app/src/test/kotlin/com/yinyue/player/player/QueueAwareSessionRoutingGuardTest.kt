package com.yinyue.player.player

import androidx.media3.common.MediaItem
import com.yinyue.player.domain.play.PlaybackQueue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
/**
 * 单 tap 双 playInternal 回归守卫（疑点2 根因修复，2026-11-21 冒烟 15:20/15:30 两进程实锤）：
 *
 * media3 session 把 MediaController.setMediaItem(item) 路由为
 * MediaSessionImpl.onSetMediaItemsOnHandler(ImmutableList.of(item), -1, pos) →
 * player.setMediaItems([item], …)（media3-session 1.4.1 字节码验证），
 * QueueAwarePlayer.setMediaItem(MediaItem) override（pendingLiveUri 的唯一旧写入点）
 * 经由 session IPC **永远不会被调到**。修复必须落在 setMediaItems(List) override 里：
 * desired 列表携带 live 直链 = session 路由 → 捕获 pendingLiveUri + live 项上 delegate
 * + 按队列占位重建。旧行为把 live 直链抹成空占位（实锤日志 syncState op=set size=1
 * live=1 uris=[<blank>]）→ c.play() 落 blank 窗口分支 → playQueueItemAt → 第二次
 * 完整 playInternal（1 次 tap = 2 次起播请求）。
 *
 * 本守卫钉死 override 的存在性（行为级设备回归见
 * QueueAwareSessionRoutedSetMediaItemInstrumentedTest）。
 */
class QueueAwareSessionRoutingGuardTest {

    @Test
    fun `setMediaItems(List) 必须被覆写（session 路由 setMediaItem 的接住点）`() {
        val names = QueueAwarePlayer::class.java.declaredMethods.map { it.name }
        assertTrue(
            "QueueAwarePlayer 缺少 setMediaItems(List) 覆写 —— session 会把 " +
                "controller.setMediaItem 路由为 setMediaItems([live])，缺了它 live 直链被占位抹掉、" +
                "play() 落 blank 窗口分支 → 单 tap 双 playInternal（疑点2 回归）",
            names.contains("setMediaItems"),
        )
    }

    @Test
    fun `setMediaItem(MediaItem) 覆写仍存在（live URI 直设路径）`() {
        val names = QueueAwarePlayer::class.java.declaredMethods.map { it.name }
        assertTrue(
            "setMediaItem override 消失 —— 同进程直调 setMediaItem 的路径（若有）会绕过 live URI 捕获",
            names.contains("setMediaItem"),
        )
    }

    @Test
    fun `replaceMediaItem 必须被覆写（live 直链权威的第三个写入点）`() {
        // 2026-12-05 会话冒烟根因：MediaController.replaceMediaItem 经 IPC 落到
        // PlayerWrapper.replaceMediaItem → QueueAwarePlayer；不覆写则 ForwardingPlayer
        // 原样透传，pendingLiveUri 仍停留在上一首，随后任意一次队列同步都会把
        // 新直链覆盖成旧值（底层 READY、控制器 BUFFERING→IDLE、isPlaying 永不触发）。
        val names = QueueAwarePlayer::class.java.declaredMethods.map { it.name }
        assertTrue(
            "QueueAwarePlayer 缺少 replaceMediaItem 覆写 —— 会话换曲后 live URI 权威不更新，" +
                "队列同步会用上一首直链覆盖新直链（第 3/4 类问题会话形态回归）",
            names.contains("replaceMediaItem"),
        )
        assertTrue(
            "QueueAwarePlayer 缺少 replaceMediaItems 覆写 —— 区间替换路径同样会绕过 live URI 捕获",
            names.contains("replaceMediaItems"),
        )
    }

    @Test
    fun `旧曲 live 身份与目标队列项不同必须判 stale`() {
        assertTrue(CarPlaylistSync.isStaleLiveIdentity("晴天", "周杰伦", "勇气", "梁静茹"))
        assertTrue(CarPlaylistSync.isStaleLiveIdentity("晴天", "周杰伦", "晴天", "翻唱歌手"))
        assertTrue(CarPlaylistSync.isStaleLiveIdentity(null, "周杰伦", "晴天", "周杰伦"))
    }

    @Test
    fun `同一首歌队列重排不判 stale`() {
        assertFalse(CarPlaylistSync.isStaleLiveIdentity("晴天", "周杰伦", "晴天", "周杰伦"))
    }

    @Test
    fun `无元数据的旧测试 live 保持兼容不判 stale`() {
        assertFalse(CarPlaylistSync.isStaleLiveIdentity(null, null, "晴天", "周杰伦"))
        assertFalse(CarPlaylistSync.isStaleLiveIdentity("", "", "晴天", "周杰伦"))
    }

    @Test
    fun `live 身份匹配队列目标项时识别为窗口漂移而非 stale`() {
        val items = listOf(
            PlaybackQueue.Item.Audio(1, "勇气", "梁静茹"),
            PlaybackQueue.Item.Audio(2, "晴天", "周杰伦"),
            PlaybackQueue.Item.Audio(3, "稻香", "周杰伦"),
        )
        assertTrue(CarPlaylistSync.liveMatchesQueueTarget("晴天", "周杰伦", items, 1))
        assertFalse(CarPlaylistSync.liveMatchesQueueTarget("晴天", "周杰伦", items, 2))
        assertFalse(CarPlaylistSync.liveMatchesQueueTarget("晴天", "周杰伦", items, 9))
    }

    @Test
    fun `PlaceholderAdvance 空 URI 口径与路由判定同源（占位项不被误判为 live）`() {
        // session 路由判定依赖 liveUriOf != null；空 URI/无 scheme 必须判为占位（非 live），
        // 才不会把队列同步产出的占位项误当 live 项捕获。
        assertTrue(PlaceholderAdvance.isBlankPlaceholderUri(null))
        assertTrue(PlaceholderAdvance.isBlankPlaceholderUri(""))
        assertTrue(PlaceholderAdvance.isBlankPlaceholderUri("file://"))
        assertFalse(
            "真实直链必须是 live（否则 session 路由的 setMediaItem 会被当成占位重建）",
            PlaceholderAdvance.isBlankPlaceholderUri("https://live.example/a.mp3"),
        )
        assertNotNull(QueueAwarePlayer::class.java.declaredMethods.map { it.name }.contains("play"))
    }
}
