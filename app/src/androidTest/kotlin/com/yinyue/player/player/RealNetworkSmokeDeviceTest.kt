package com.yinyue.player.player

import android.content.ComponentName
import android.content.Context
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.yinyue.player.data.db.AppDatabase
import com.yinyue.domain.play.PlayMode
import com.yinyue.player.domain.play.PlaybackCoordinator
import com.yinyue.player.domain.play.PlaybackQueue
import com.yinyue.player.domain.play.MusicUrlResolver
import com.yinyue.player.domain.search.SearchDispatcher
import com.yinyue.player.domain.search.SearchMode
import com.yinyue.player.domain.search.UnifiedSearchRequest
import com.yinyue.player.script.ScriptManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 车机四类问题的真实网络冒烟（2026-12-05 固化，此前是跑完即删的临时用例）。
 *
 * **默认不执行**：只有显式传入
 * `-Pandroid.testInstrumentationRunnerArguments.yy.smoke.realNetwork=true`
 * 才会运行（其余设备回归不依赖公网，避免 CI/弱网抖动）。
 *
 * 覆盖四项，全部使用真实 1010 音源脚本 + 真实搜索 + 真实 CDN：
 *  1. 连切：NEXT 三连，队列下标必须逐次前进一步（不吃键、不重播旧曲）；
 *  2. B 站兜底：起播必须落在脚本源（linksSummary 不含「B站」）；
 *  3. 尾部：seek 到剩 ~2s 后自然播完，必须自动续播下一首并进入播放态；
 *  4. 播一半停止：暂停后恢复必须真的回到播放态（播放键不能变停止键）。
 *
 * 2026-12-05 补强：连切/暂停恢复不再直调 `PlaybackCoordinator`/`PlayerController`，
 * 改走与车机相同的 `MediaController` 会话入口（seekToNext / pause / play），
 * 否则绕过了媒体键去重、会话路由与 `QueueAwarePlayer.play()` 恢复分支，
 * 真实车机路径未被证明。另断言播放中不得出现 IDLE（停止键）状态。
 *
 * 断言只针对"用户可感知状态"，不锁死具体平台与耗时，避免真实网络波动造成假红；
 * 失败时把关键状态打进日志（YY-SMOKE）便于对账。
 */
@RunWith(AndroidJUnit4::class)
class RealNetworkSmokeDeviceTest {

    private fun context(): Context = InstrumentationRegistry.getInstrumentation().targetContext

    /** 冒烟自举用的脚本源（与「音源管理」推荐项一致） */
    private val SMOKE_SCRIPT_URL =
        "https://raw.githubusercontent.com/Lingeng27/lx-music-1010-source/main/1010-mobile.js"

    private fun onMain(block: () -> Unit) {
        InstrumentationRegistry.getInstrumentation().runOnMainSync(block)
    }

    private fun waitFor(timeoutMs: Long, stepMs: Long = 100, cond: () -> Boolean): Boolean {
        val t0 = System.currentTimeMillis()
        while (System.currentTimeMillis() - t0 < timeoutMs) {
            if (cond()) return true
            Thread.sleep(stepMs)
        }
        return cond()
    }

    /**
     * Wait until [targetMusicId] is really installed as the settled playing track.
     *
     * 旧版只等 `state.isPlaying`：切歌/尾部续播期间旧曲仍是 isPlaying=true，
     * 即使目标曲还在解析、甚至解析失败落错源，断言也会被旧状态提前满足。
     * 这里要求 `nowPlaying` 已切到目标曲、switching 已收口、有非空 linksSummary
     * 且有真实非空 currentUrl 正在播放。
     */
    private fun awaitStarted(targetMusicId: Long, stage: String, timeoutMs: Long = 60_000) {
        val ctx = context()
        val started = waitFor(timeoutMs) {
            val now = PlaybackCoordinator.get(ctx).nowPlaying.value
            val st = PlayerController.state.value
            val liveUrl = st.currentUrl
            now.musicId == targetMusicId &&
                !now.switching &&
                st.isPlaying &&
                !liveUrl.isNullOrBlank() &&
                // 被时长校验剔除的错版本流可能仍在出声（静音前的一瞬），
                // 不能让它满足「已起播」门禁（2026-12-19 冒烟日志实锤）。
                !MusicUrlResolver.isUrlRejected(liveUrl) &&
                now.linksSummary.isNotBlank()
        }
        if (!started) {
            val now = PlaybackCoordinator.get(ctx).nowPlaying.value
            val st = PlayerController.state.value
            assertTrue(
                "「$stage」目标曲(musicId=$targetMusicId) 必须在 ${timeoutMs}ms 内真正起播并收口" +
                    "（nowId=${now.musicId} song=${now.songName} switching=${now.switching} " +
                    "isPlaying=${st.isPlaying} links=${now.linksSummary} " +
                    "rejected=${st.currentUrl?.let { MusicUrlResolver.isUrlRejected(it) }} " +
                    "url=${st.currentUrl?.take(60)}）",
                false,
            )
        }
    }

    /** 与车机/通知栏同一条会话入口（媒体键最终也汇到 MediaController） */
    private fun mediaController(ctx: Context): MediaController {
        val future = MediaController.Builder(
            ctx,
            SessionToken(ctx, ComponentName(ctx, PlaybackService::class.java)),
        ).buildAsync()
        return future.get(15, java.util.concurrent.TimeUnit.SECONDS)
    }

    /** 播放中绝不允许落到 IDLE/停止态（第 4 类「播放键变停止键」） */
    private fun assertNotStopped(stage: String) {
        val state = PlayerController.state.value
        assertTrue(
            "「$stage」不得进入 IDLE/停止态（state=${state.playbackState} url=${state.currentUrl?.take(60)}）",
            state.playbackState != androidx.media3.common.Player.STATE_IDLE,
        )
    }

    private fun commandIds(commands: androidx.media3.common.Player.Commands): String =
        (0 until commands.size()).joinToString(",") { commands.get(it).toString() }

    /**
     * 第 2 类「大部分触发 B 站兜底」的逐曲门禁（2026-12-05 补强）。
     *
     * 旧冒烟只在首曲断言「不落 B 站」，切歌链里的兜底完全不在门槛内——5558 复跑正是
     * 在 NEXT 连切回《晴天》时连续两次落兜底，而用例仍然是绿的。这里对**每一首**
     * 真正起播的歌都校验来源：`linksSummary` 不得含「B站」，当前 URL 不得是 B 站域名。
     */
    private fun assertScriptSource(stage: String) {
        val summary = PlaybackCoordinator.get(context()).nowPlaying.value.linksSummary.orEmpty()
        val url = PlayerController.state.value.currentUrl.orEmpty()
        assertTrue(
            "「$stage」脚本源必须已收口 linksSummary（links=$summary）",
            summary.isNotBlank(),
        )
        assertFalse(
            "「$stage」不应落到 B 站兜底（links=$summary url=${url.take(80)}）",
            summary.contains("B站") ||
                url.contains("bilibili", ignoreCase = true) ||
                url.contains("bilivideo", ignoreCase = true),
        )
    }

    private fun enabled(): Boolean {
        val args = InstrumentationRegistry.getArguments()
        val raw = args.getString("yy.smoke.realNetwork")
        android.util.Log.i("YY-SMOKE", "冒烟开关 yy.smoke.realNetwork=$raw（全部参数=${args.keySet()}）")
        return raw.equals("true", ignoreCase = true)
    }

    /** 真实搜索落库，返回可直接起播的 musicId（取结果里链接最多的那一首） */
    private fun seedMusicId(keyword: String): Long = runBlocking {
        val page = SearchDispatcher.get(context()).search(
            UnifiedSearchRequest(keyword = keyword, mode = SearchMode.AUDIO_ONLY),
        )
        val song = page.songs.maxByOrNull { it.audioLinks.size }
            ?: error("真实搜索无结果：$keyword（失败平台=${page.failedPlatforms}）")
        val db = AppDatabase.get(context())
        val persisted = db.audioLinkDao().listByMusicOrdered(song.music.id)
        android.util.Log.i(
            "YY-SMOKE",
            "种子：id=${song.music.id} ${song.music.songName}-${song.music.artistName} " +
                "key=${song.music.normalizedKey} 结果links=${song.audioLinks.size} " +
                "落库links=${persisted.size} states=${persisted.groupingBy { it.cacheState }.eachCount()} " +
                "platforms=${song.audioLinks.map { it.platform }.distinct()}",
        )
        song.music.id
    }

    @Test
    fun 四类问题真实网络冒烟() {
        assumeTrue("未显式开启真实网络冒烟（yy.smoke.realNetwork=true）", enabled())
        val ctx = context()

        // 前置：至少一个可用脚本源（没有脚本就没有"脚本源起播"可言）。
        // 模拟器/新装设备没有脚本时自动导入官方 1010 手机版，保证冒烟可自举复跑；
        // 导入失败才跳过（这属于外网/仓库不可达，不是本次四类问题的回归）。
        var scripts = runBlocking { ScriptManager.get(ctx).enabledScripts() }
        if (scripts.isEmpty()) {
            android.util.Log.i("YY-SMOKE", "设备无脚本，自动导入 1010 手机版")
            val imported = runBlocking {
                runCatching { ScriptManager.get(ctx).importFromUrl(SMOKE_SCRIPT_URL) }
            }
            android.util.Log.i(
                "YY-SMOKE",
                "导入结果=" + imported.map { "name=${it.entity.name} version=${it.entity.version} testOk=${it.entity.lastTestOk}" },
            )
            scripts = runBlocking { ScriptManager.get(ctx).enabledScripts() }
        }
        assumeTrue("设备上没有启用的音源脚本，跳过真实网络冒烟", scripts.isNotEmpty())
        runBlocking { ScriptManager.get(ctx).ensureEngines(scripts.map { it.id }, 20_000L) }

        val musicId = seedMusicId("周杰伦 晴天")
        val otherId = seedMusicId("梁静茹 勇气")
        assertTrue("两首种子必须是不同实体", musicId != otherId)

        PlayerController.connect(ctx)
        onMain { PlayerController.stopAndClear() }
        PlaybackQueue.clear()
        waitFor(10_000) { PlayerController.state.value.currentUrl == null }
        // 车机通常在应用启动、队列为空时连接 MediaController。media3 会把当时的
        // availableCommands 缓存在控制器里；若服务端按 queue.items 动态隐藏 NEXT，
        // 车机此后连按下一首会被客户端静默丢弃（2026-12-05 三 AVD 实锤）。
        // 这里刻意在队列为空时连接，复现真实车机连接时序。
        val controller = mediaController(ctx)
        // MediaController 是主线程限定的：命令快照也必须在主线程读。
        var emptyQueueCommands: androidx.media3.common.Player.Commands? = null
        onMain { emptyQueueCommands = controller.availableCommands }
        val commandsAtConnect = emptyQueueCommands
            ?: error("无法读取控制器连接时的命令快照")
        // 只记录快照，不在空队列时硬断言：media3 允许空队列暂时无 NEXT，合法时序是
        // 队列装载后由 onAvailableCommandsChanged 推送增强命令集。真正要守住的是
        // “起播后 NEXT 必须可用”，否则车机连切全部丢键。
        android.util.Log.i(
            "YY-SMOKE",
            "连接快照：commands=${commandsAtConnect.size()} " +
                "hasNext=${commandsAtConnect.contains(androidx.media3.common.Player.COMMAND_SEEK_TO_NEXT)} " +
                "hasPrev=${commandsAtConnect.contains(androidx.media3.common.Player.COMMAND_SEEK_TO_PREVIOUS)} " +
                "ids=${commandIds(commandsAtConnect)}",
        )

        PlaybackCoordinator.get(ctx).setPlayMode(PlayMode.LIST_LOOP)
        onMain {
            PlaybackQueue.playList(
                listOf(
                    PlaybackQueue.Item.Audio(musicId, "晴天", "周杰伦"),
                    PlaybackQueue.Item.Audio(otherId, "勇气", "梁静茹"),
                ),
                0,
            )
        }
        val beforePlay = runBlocking {
            AppDatabase.get(ctx).audioLinkDao().listByMusicOrdered(musicId)
        }
        android.util.Log.i(
            "YY-SMOKE",
            "起播前DB：id=$musicId links=${beforePlay.size} " +
                "states=${beforePlay.groupingBy { it.cacheState }.eachCount()} " +
                "platforms=${beforePlay.map { it.platform }.distinct()}",
        )
        PlaybackCoordinator.get(ctx).play(musicId, 0)

        // ① 起播 + ② 不落 B 站兜底
        awaitStarted(musicId, "首曲起播", 30_000)
        val summary = PlaybackCoordinator.get(ctx).nowPlaying.value.linksSummary.orEmpty()
        android.util.Log.i("YY-SMOKE", "首曲起播：links=$summary url=${PlayerController.state.value.currentUrl?.take(80)}")
        assertScriptSource("首曲起播")

        // ④ 暂停 → 恢复：走车机/通知栏同一个 MediaController 会话入口
        onMain { controller.pause() }
        assertTrue(
            "暂停后必须进入非播放态",
            waitFor(10_000) { !PlayerController.state.value.isPlaying },
        )
        assertNotStopped("暂停后")
        onMain { controller.play() }
        awaitStarted(musicId, "暂停恢复", 20_000)
        assertNotStopped("恢复后")

        // ③ 尾部剩 ~2s 自然播完必须续播下一首
        // 时长来自播放器 READY 回调/位置轮询，恢复后可能晚一拍到达；有界等待，
        // 但不能用 0 直接跳过尾部用例（那会把第 3 类问题放过去）。
        assertTrue(
            "首曲必须已知时长（dur=${PlayerController.state.value.durationMs}）",
            waitFor(5_000) { PlayerController.state.value.durationMs > 30_000L },
        )
        val dur = PlayerController.state.value.durationMs
        val target = (dur - 2_000L).coerceAtLeast(0L)
        PlayerController.seekTo(target)
        android.util.Log.i("YY-SMOKE", "尾部 seek=$target/$dur")
        assertTrue(
            "尾部 seek 后必须推进到队列下一首（idx=${PlaybackQueue.currentIndex.value}）",
            waitFor(10_000) { PlaybackQueue.currentIndex.value == 1 },
        )
        awaitStarted(otherId, "尾部续播下一首", 60_000)
        // 第 2 类逐曲门禁：尾部自动续播的下一首同样必须来自脚本源。
        assertScriptSource("尾部续播下一首")

        // 队列装载 + 首曲起播后，服务端必须把增强命令集推给控制器：
        // MediaController 连接时缓存快照，只有 onAvailableCommandsChanged 能刷新。
        var nextAvailable = false
        assertTrue(
            "起播后车机控制器必须收到 NEXT 命令（否则 seekToNext 被静默丢弃）",
            waitFor(5_000) {
                onMain {
                    nextAvailable = controller.isCommandAvailable(
                        androidx.media3.common.Player.COMMAND_SEEK_TO_NEXT,
                    )
                }
                nextAvailable
            },
        )
        var commandsAfterLoad = -1
        var idsAfterLoad = ""
        onMain {
            val cmds = controller.availableCommands
            commandsAfterLoad = cmds.size()
            idsAfterLoad = commandIds(cmds)
        }
        android.util.Log.i(
            "YY-SMOKE",
            "起播后命令集：commands=$commandsAfterLoad hasNext=$nextAvailable ids=$idsAfterLoad",
        )

        // ① 连切：NEXT 三连（2 首队列列表循环），走车机会话入口 seekToNext。
        // 断言逐次校验"每按一次都前进一格"：净位移只能说明最终位置，按键被吞后又被
        // 后续按键补回来也会得到同样的净位移（3 % 2 = 1），掩盖"吃键"缺陷。
        val size = PlaybackQueue.items.value.size
        assertTrue("连切用例要求队列 ≥2 首（实际 $size）", size >= 2)
        val trail = StringBuilder()
        repeat(3) {
            val before = PlaybackQueue.currentIndex.value
            var cmdSize = -1
            var hasNext = false
            onMain {
                cmdSize = controller.availableCommands.size()
                hasNext = controller.isCommandAvailable(androidx.media3.common.Player.COMMAND_SEEK_TO_NEXT)
            }
            android.util.Log.i(
                "YY-SMOKE",
                "会话 NEXT 前：idx=$before size=$size commands=$cmdSize hasNext=$hasNext",
            )
            onMain { controller.seekToNext() }
            assertTrue(
                "第 ${it + 1} 次会话 NEXT 必须被处理（下标离开 $before 或进入切歌态）",
                waitFor(10_000) {
                    PlaybackQueue.currentIndex.value != before ||
                        PlaybackCoordinator.get(ctx).nowPlaying.value.switching
                },
            )
            val expected = (before + 1) % size
            val expectedAudioId = when (val item = PlaybackQueue.items.value.getOrNull(expected)) {
                is PlaybackQueue.Item.Audio -> item.musicId
                else -> error("真实冒烟队列应为音频项（expected=$expected）")
            }
            // NEXT 只保证下标前进；新曲还要走解析/竞速/起播链（弱网可达 10s）。
            // 必须等“目标曲真正起播并收口”后再断言来源/停止态，否则会被旧曲
            // isPlaying=true / 旧 linksSummary 提前满足（2026-12-19 冒烟日志实锤）。
            awaitStarted(expectedAudioId, "第 ${it + 1} 次 NEXT 起播", 60_000)
            // 第 2 类逐曲门禁：每一次连切后的目标曲都不得来自 B 站兜底。
            assertScriptSource("第 ${it + 1} 次 NEXT 起播")
            val after = PlaybackQueue.currentIndex.value
            trail.append(" $before→$after")
            assertTrue(
                "第 ${it + 1} 次 NEXT 必须前进一步（before=$before after=$after expected=$expected）",
                after == expected,
            )
            assertNotStopped("第 ${it + 1} 次 NEXT 后")
        }
        android.util.Log.i(
            "YY-SMOKE",
            "NEXT 三连 size=$size 轨迹=$trail 净推进=${3 % size}（逐次校验已通过）",
        )

        onMain { controller.release() }
        onMain { PlayerController.stopAndClear() }
        PlaybackQueue.clear()
    }
}
