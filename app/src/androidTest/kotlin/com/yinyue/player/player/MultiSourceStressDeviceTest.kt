package com.yinyue.player.player

import android.content.ComponentName
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.yinyue.player.data.db.AppDatabase
import com.yinyue.player.data.db.entity.MusicEntity
import com.yinyue.domain.play.PlayMode
import com.yinyue.player.domain.play.PlaybackCoordinator
import com.yinyue.player.domain.play.PlaybackQueue
import com.yinyue.player.domain.play.MusicUrlResolver
import com.yinyue.player.domain.play.SourceHealth
import com.yinyue.player.domain.play.SourcePreflight
import com.yinyue.player.script.ScriptManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit

/**
 * 多音源真实网络压力回归（2026-12-19，2026-12-21 扩容）：
 * **全部 8 个脚本资产（旧版花瓣源自锁，实际 7 个引擎）+ 10 首五平台（kg/kw/mg/tx/wy）歌曲**，反复切歌 / 自然续播 / 暂停恢复 /
 * 中途 seek / Next 竞态 / 切歌中暂停恢复 / 切歌瞬间界面立即切换 / 切歌后焦点丢失自动恢复，逐项校验：
 *  - 每首目标曲真正起播并收口（nowPlaying.musicId / switching=false / isPlaying / linksSummary）
 *  - 不落 B 站兜底；不同歌曲不得复用同一音频 URL（防「显示 A 声音 B」）
 *  - 切歌时间要求：NEXT 按键→目标曲起播 ≤ 5s；命令派发 ≤ 1s；自然续播从 ENDED 推进开始 ≤ 5s
 *  - 每首歌均覆盖 kg/kw/mg/tx/wy 五平台（2026-12-21：wy eapi 搜索被限频 → 回退网页版后补齐）
 *
 * 默认跳过；显式 `-e yy.stress.realNetwork true` 执行，避免普通设备回归依赖公网。
 */
@RunWith(AndroidJUnit4::class)
class MultiSourceStressDeviceTest {

    private fun onMain(block: () -> Unit) {
        InstrumentationRegistry.getInstrumentation().runOnMainSync(block)
    }

    private fun waitFor(timeoutMs: Long, stepMs: Long = 50, cond: () -> Boolean): Boolean {
        val t0 = System.currentTimeMillis()
        while (System.currentTimeMillis() - t0 < timeoutMs) {
            if (cond()) return true
            Thread.sleep(stepMs)
        }
        return cond()
    }

    private fun log(msg: String) {
        Log.i("YY-STRESS", msg)
    }

    private fun mediaController(ctx: Context): MediaController {
        val future = MediaController.Builder(
            ctx,
            SessionToken(ctx, ComponentName(ctx, PlaybackService::class.java)),
        ).buildAsync()
        return future.get(15, TimeUnit.SECONDS)
    }

    @Test
    fun 五音源十首以上反复切歌自然续播与突发场景() {
        val args = InstrumentationRegistry.getArguments()
        val enabled = args.getString("yy.stress.realNetwork").equals("true", ignoreCase = true) ||
            args.getString("yy.smoke.realNetwork").equals("true", ignoreCase = true)
        assumeTrue("未显式开启多音源压力验证（yy.stress.realNetwork=true）", enabled)

        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val instCtx = InstrumentationRegistry.getInstrumentation().context
        val db = AppDatabase.get(ctx)
        val manager = ScriptManager.get(ctx)

        // ---------- 1) 导入并启用全部 8 个脚本资产（旧版花瓣源自检到新版本会自锁不初始化） ----------
        // 2026-12-21 扩容：旧版只跑 5 个脚本（1010/长青/幻音/统一/忆音），同时 wy 平台
        // 链接为 0（WyProvider eapi 搜索被限频 405）→ 平台覆盖永远缺 wy。全量 8 个脚本 + wy 修复。
        val scriptFiles = listOf(
            "1010-mobile.js",
            "changqing-v1.3.js",
            "huanyin_v3.js",
            "unified-v1.js",
            "yiyin_v1.js",
            "ciallo.js",
            "huaiban_beta5.js",
            "xinghai-2.3.0.js",
        )
        val importedIds = HashSet<String>()
        for (fn in scriptFiles) {
            val text = instCtx.assets.open("stress_sources/$fn")
                .bufferedReader(Charsets.UTF_8)
                .use { it.readText() }
            val r = runCatching { runBlocking { manager.importScriptForProbe(text, "asset://stress_sources/$fn", 0) } }
            val entity = r.getOrNull()
            if (entity != null) importedIds.add(entity.id)
            val detail = entity?.let { "name=${it.name} ver=${it.version}" } ?: "err=${r.exceptionOrNull()?.message}"
            log("脚本导入 $fn -> ok=${r.isSuccess} $detail")
        }
        val allScripts = runBlocking { manager.allScriptsOnce() }
        for (s in allScripts) {
            val want = s.id in importedIds
            if (s.enabled != want) runBlocking { manager.setEnabled(s.id, want) }
        }
        val enabledScripts = runBlocking { manager.enabledScripts() }
        log(
            "启用候选音源 ${enabledScripts.size}: " +
                enabledScripts.joinToString { "${it.name}@${it.version}" },
        )
        assertTrue(
            "必须导入并启用全部 8 个脚本音源（实际 ${enabledScripts.size}，导入成功 ${importedIds.size}）",
            enabledScripts.size >= 8,
        )
        val loadedMap = runBlocking { manager.ensureEngines(enabledScripts.map { it.id }, 40_000L) }
        log(
            "音源引擎加载 ${loadedMap.size}/${enabledScripts.size}: " +
                enabledScripts.joinToString { "${it.name}:${loadedMap.containsKey(it.id)}" },
        )
        for (s in enabledScripts) {
            if (!loadedMap.containsKey(s.id)) {
                runBlocking { manager.setEnabled(s.id, false) }
                log("禁用未就绪音源 ${s.name}@${s.version}")
            }
        }
        runBlocking { manager.refreshScriptsSnapshot() }
        val activeScripts = runBlocking { manager.enabledScripts() }
        log(
            "生效音源 ${activeScripts.size}: " +
                activeScripts.joinToString { "${it.name}@${it.version}" },
        )
        assertTrue(
            "必须全部可用音源脚本引擎加载成功（8 个资产中旧版花瓣源自锁，至少 7 个生效；实际 ${activeScripts.size}/${enabledScripts.size}）",
            activeScripts.size >= 7,
        )

        // ---------- 2) 全 5 平台种子搜索 + 预热，选 10 首每首都覆盖 kg/kw/mg/tx/wy 的歌 ----------
        val requiredPlatforms = setOf("kg", "kw", "mg", "tx", "wy")
        runBlocking { db.searchCacheDao().clear() }
        val searchDispatcher = com.yinyue.player.domain.search.SearchDispatcher.get(ctx)
        fun validLinksOf(musicId: Long) = runBlocking {
            db.audioLinkDao().listValidByMusicOrdered(musicId).filterNot { it.blacklisted }
        }
        fun fivePlatformSongs(): List<Pair<MusicEntity, Int>> =
            runBlocking { db.musicDao().recent(500) }
                .mapNotNull { m ->
                    val links = validLinksOf(m.id)
                    val plats = links.map { it.platform }.toSet()
                    if (plats.containsAll(requiredPlatforms)) m to links.size else null
                }
                .sortedByDescending { it.second }
        // 非周杰伦曲目 wy 搜索能准确命中原唱（周杰伦版权曲 wy 搜索只回翻唱）；
        // 种子列表先跑非周杰伦热门曲，再补周杰伦；凑够 ≥12 首五平台候选即停。
        val seedKeywords = listOf(
            "梁静茹 勇气", "梁静茹 可惜不是你", "梁静茹 暖暖", "梁静茹 慢冷", "梁静茹 宁夏",
            "陈奕迅 孤勇者", "邓紫棋 泡沫", "薛之谦 演员", "张杰 逆战", "周深 大鱼",
            "朴树 平凡之路", "五月天 温柔", "林俊杰 江南", "孙燕姿 遇见", "王菲 红豆",
            "李荣浩 模特", "毛不易 消愁", "蔡佳雅 红色高跟鞋",
            "周杰伦 晴天", "周杰伦 告白气球", "周杰伦 稻香", "周杰伦 兰亭序",
        )
        val seedT0 = System.currentTimeMillis()
        for (kw in seedKeywords) {
            if (fivePlatformSongs().size >= 12) break
            runCatching {
                runBlocking {
                    searchDispatcher.search(
                        com.yinyue.player.domain.search.UnifiedSearchRequest(
                            keyword = kw,
                            mode = com.yinyue.player.domain.search.SearchMode.AUDIO_ONLY,
                        ),
                    )
                }
            }.onFailure { log("种子搜索失败 $kw: ${it.message}") }
            log("种子搜索 $kw -> 五平台候选=${fivePlatformSongs().size}")
        }
        log("种子搜索耗时 ${System.currentTimeMillis() - seedT0}ms，五平台候选=${fivePlatformSongs().size} 首")
        val ranked = fivePlatformSongs()
        assertTrue(
            "库内五平台（kg/kw/mg/tx/wy）齐全的候选歌曲不足 12 首（实际 ${ranked.size}）",
            ranked.size >= 12,
        )
        val candidates = ranked.take(20).map { it.first }
        log("库内五平台候选=${ranked.size} 首，预热前 ${candidates.size} 首")

        // 每轮都清掉候选的历史锁，强制走真实冷预热路径（验证预热选链基准与锁定有效）
        for (m in candidates) {
            runBlocking {
                val links = db.audioLinkDao().listValidByMusicOrdered(m.id)
                links.forEach { link ->
                    runCatching { SourceHealth.clearLock(ctx, link.id) }
                }
                runCatching { db.musicDao().update(m.copy(defaultSourceId = null)) }
            }
        }
        fun warmedCount(): Int = candidates.count { m ->
            runBlocking { db.audioLinkDao().listValidByMusicOrdered(m.id) }.any { link ->
                MusicUrlResolver.hasFreshLock(link) || MusicUrlResolver.cachedCombo(link.id) != null
            }
        }
        val warmStart = System.currentTimeMillis()
        var warmed = 0
        var warmAttempts = 0
        while (warmed < 10 && warmAttempts < 3) {
            warmAttempts++
            SourcePreflight.warmUp(ctx, candidates.map { it.id })
            val deadline = System.currentTimeMillis() + 90_000L
            var lastCount = -1
            while (System.currentTimeMillis() < deadline) {
                warmed = warmedCount()
                if (warmed != lastCount) {
                    log(
                        "预热进度 attempt=$warmAttempts $warmed/${candidates.size} " +
                            "elapsed=${System.currentTimeMillis() - warmStart}ms",
                    )
                    lastCount = warmed
                }
                if (warmed >= 10) break
                Thread.sleep(500)
            }
            if (warmed < 10) SourcePreflight.cancel()
        }
        SourcePreflight.cancel()
        val warmElapsed = System.currentTimeMillis() - warmStart
        log("预热完成 $warmed/${candidates.size} 用时=${warmElapsed}ms attempts=$warmAttempts")
        assertTrue("预热至少需要 10 首可用源（实际 $warmed）", warmed >= 10)
        val picked = candidates.filter { m ->
            runBlocking { db.audioLinkDao().listValidByMusicOrdered(m.id) }.any { link ->
                MusicUrlResolver.hasFreshLock(link) || MusicUrlResolver.cachedCombo(link.id) != null
            }
        }
        val songs = picked.take(10)
        assertTrue("至少需要 10 首可用歌曲（实际 ${songs.size}）", songs.size >= 10)
        val linksSummary = songs.joinToString { m ->
            val links = runBlocking { db.audioLinkDao().listValidByMusicOrdered(m.id) }
            val locked = links.count {
                MusicUrlResolver.hasFreshLock(it) || MusicUrlResolver.cachedCombo(it.id) != null
            }
            "${m.id}:${m.songName}[锁$locked/${links.size}]"
        }
        log("预热队列 ${songs.size} 首: $linksSummary")
        val platformSummary = songs.joinToString { m ->
            val plats = runBlocking {
                db.audioLinkDao().listValidByMusicOrdered(m.id)
                    .filterNot { it.blacklisted }.map { it.platform }.distinct().sorted()
            }
            "${m.id}:${m.songName}[${plats.joinToString(",")}]"
        }
        log("压力队列 ${songs.size} 首: $platformSummary")
        for (s in songs) {
            val plats = runBlocking {
                db.audioLinkDao().listValidByMusicOrdered(s.id)
                    .filterNot { it.blacklisted }.map { it.platform }.toSet()
            }
            assertTrue(
                "压力队列歌曲《${s.songName}》必须覆盖五平台 kg/kw/mg/tx/wy（实际 ${plats.sorted()}）",
                plats.containsAll(requiredPlatforms),
            )
        }

        // ---------- 3) 初始化播放器 / 会话 / 队列 ----------
        PlayerController.connect(ctx)
        Thread.sleep(1500)
        val controller = mediaController(ctx)
        onMain { PlayerController.stopAndClear() }
        PlaybackQueue.clear()
        assertTrue(
            "播放器需先清空到停止态",
            waitFor(10_000) { PlayerController.state.value.currentUrl == null },
        )
        val coordinator = PlaybackCoordinator.get(ctx)
        coordinator.setPlayMode(PlayMode.LIST_LOOP)
        val items = songs.map { PlaybackQueue.Item.Audio(it.id, it.songName, it.artistName) }
        val urlsBySong = HashMap<Long, String>()
        val switchBudgetMs = 5_000L
        val dispatchBudgetMs = 1_000L

        fun settle(
            expectedIdx: Int,
            song: MusicEntity,
            stage: String,
            timeoutMs: Long,
            startMs: Long = System.currentTimeMillis(),
        ): Long {
            val ok = waitFor(timeoutMs, 50) {
                val np = coordinator.nowPlaying.value
                val st = PlayerController.state.value
                np.musicId == song.id &&
                    PlaybackQueue.currentIndex.value == expectedIdx &&
                    !np.switching &&
                    st.isPlaying &&
                    !st.currentUrl.isNullOrBlank() &&
                    np.linksSummary.isNotBlank()
            }
            val elapsed = System.currentTimeMillis() - startMs
            val np = coordinator.nowPlaying.value
            val st = PlayerController.state.value
            val url = st.currentUrl.orEmpty()
            val summary = np.linksSummary
            log(
                "SETTLE stage=$stage idx=$expectedIdx id=${song.id} name=${song.songName} ok=$ok " +
                    "elapsed=${elapsed}ms switching=${np.switching} playing=${st.isPlaying} " +
                    "state=${st.playbackState} links=$summary url=${url.take(110)}",
            )
            assertTrue(
                "[$stage] 未在 ${timeoutMs}ms 内真正起播（期望 idx=$expectedIdx id=${song.id} ${song.songName}；" +
                    "实际 idx=${PlaybackQueue.currentIndex.value} np=${np.musicId}/${np.songName} " +
                    "switching=${np.switching} playing=${st.isPlaying} links=$summary url=${url.take(60)}）",
                ok,
            )
            assertEquals("[$stage] 显示歌曲与目标不一致", song.songName, np.songName)
            assertFalse(
                "[$stage] 不得落 B 站兜底（links=$summary url=${url.take(80)}）",
                summary.contains("B站") || url.contains("bilibili", true) || url.contains("bilivideo", true),
            )
            val conflict = urlsBySong.entries.firstOrNull { it.key != song.id && it.value == url }
            assertFalse(
                "[$stage] 错歌检测：歌曲 ${song.songName}(id=${song.id}) 复用了 id=${conflict?.key} 的音频 URL",
                conflict != null,
            )
            urlsBySong[song.id] = url
            return elapsed
        }

        fun dispatchNext(expectedIdx: Int, stage: String): Long {
            val t0 = System.currentTimeMillis()
            onMain { controller.seekToNext() }
            val ok = waitFor(dispatchBudgetMs, 10) { PlaybackQueue.currentIndex.value == expectedIdx }
            val ms = System.currentTimeMillis() - t0
            log("NEXT_DISPATCH stage=$stage expectedIdx=$expectedIdx ok=$ok ms=$ms")
            assertTrue("[$stage] NEXT 必须在 ${dispatchBudgetMs}ms 内被派发（实际 idx=${PlaybackQueue.currentIndex.value}）", ok)
            return t0
        }

        try {
            // ---------- A) 首曲起播 ----------
            onMain { PlaybackQueue.playList(items, 0) }
            val tFirst = System.currentTimeMillis()
            coordinator.play(songs[0].id)
            settle(0, songs[0], "首曲起播", 20_000, tFirst)
            var idx = 0

            // ---------- B) 顺序反复切歌：连续 NEXT 11 次（覆盖 12 首） ----------
            val seqLatencies = mutableListOf<Long>()
            for (step in 1..songs.lastIndex) {
                val expected = (idx + 1) % songs.size
                val tPress = dispatchNext(expected, "顺序切歌#$step")
                val elapsed = settle(expected, songs[expected], "顺序切歌#$step", 15_000, tPress)
                seqLatencies.add(elapsed)
                assertTrue(
                    "[顺序切歌#$step] 起播耗时 ${elapsed}ms 超出 ${switchBudgetMs}ms 要求",
                    elapsed <= switchBudgetMs,
                )
                idx = expected
            }
            log("SEQ_SWITCH_DONE n=${seqLatencies.size} avg=${seqLatencies.average().toLong()}ms max=${seqLatencies.maxOrNull()}ms all=${seqLatencies}")

            // ---------- C) 暂停 / 恢复（车机会话入口） ----------
            val pauseIdx = idx
            onMain { controller.pause() }
            assertTrue("暂停后必须进入非播放态", waitFor(5_000) { !PlayerController.state.value.isPlaying })
            assertTrue(
                "暂停不得进入 IDLE/停止态（否则播放键变停止键）",
                PlayerController.state.value.playbackState != Player.STATE_IDLE,
            )
            onMain { controller.play() }
            assertTrue(
                "恢复后必须回到播放态",
                waitFor(10_000) {
                    val np = coordinator.nowPlaying.value
                    val st = PlayerController.state.value
                    st.isPlaying && !np.switching && np.musicId == songs[pauseIdx].id
                },
            )
            log("PAUSE_RESUME ok idx=$pauseIdx id=${songs[pauseIdx].id} state=${PlayerController.state.value.playbackState}")

            // ---------- D) 播放中 seek（进度拖动） ----------
            assertTrue(
                "播放中必须已知时长（dur=${PlayerController.state.value.durationMs}）",
                waitFor(5_000) { PlayerController.state.value.durationMs > 30_000L },
            )
            val seekTarget = 30_000L.coerceAtMost(PlayerController.state.value.durationMs / 2)
            PlayerController.seekTo(seekTarget)
            assertTrue(
                "seek 后位置必须到位且仍在播放",
                waitFor(6_000) {
                    PlayerController.position.value >= seekTarget - 2_000L &&
                        PlayerController.state.value.isPlaying
                },
            )
            log("SEEK ok target=$seekTarget pos=${PlayerController.position.value}")

            // ---------- E) 尾部自然播完自动续播 ×2 ----------
            repeat(2) { r ->
                val curIdx = idx
                val nextIdx = (curIdx + 1) % songs.size
                assertTrue(
                    "自然续播#$r 前置：必须已知时长（dur=${PlayerController.state.value.durationMs}）",
                    waitFor(5_000) { PlayerController.state.value.durationMs > 30_000L },
                )
                val dur = PlayerController.state.value.durationMs
                val target = (dur - 2_000L).coerceAtLeast(0L)
                val tSeek = System.currentTimeMillis()
                PlayerController.seekTo(target)
                assertTrue(
                    "自然续播#$r 尾部必须自然推进到下一首（idx=${PlaybackQueue.currentIndex.value}）",
                    waitFor(15_000) { PlaybackQueue.currentIndex.value == nextIdx },
                )
                val tAdvance = System.currentTimeMillis()
                val elapsed = settle(nextIdx, songs[nextIdx], "自然续播#$r", 15_000, tAdvance)
                log(
                    "NATURAL_TAIL r=$r seek=$target/$dur advance=${tAdvance - tSeek}ms " +
                        "nextStart=$elapsed ms",
                )
                assertTrue(
                    "[自然续播#$r] 从 ENDED 推进到下一首起播 ${elapsed}ms 超出 ${switchBudgetMs}ms 要求",
                    elapsed <= switchBudgetMs,
                )
                idx = nextIdx
            }

            // ---------- F) 暂停中切歌：新曲必须自动起播 ----------
            onMain { controller.pause() }
            assertTrue("暂停中切歌前置：必须已暂停", waitFor(5_000) { !PlayerController.state.value.isPlaying })
            run {
                val expected = (idx + 1) % songs.size
                val tPress = dispatchNext(expected, "暂停中切歌")
                val elapsed = settle(expected, songs[expected], "暂停中切歌", 15_000, tPress)
                assertTrue("[暂停中切歌] 起播耗时 ${elapsed}ms > ${switchBudgetMs}ms", elapsed <= switchBudgetMs)
                idx = expected
            }

            // ---------- G) 快速无间隙三连 NEXT（突发连切） ----------
            run {
                val expected = (idx + 3) % songs.size
                val t0 = System.currentTimeMillis()
                onMain {
                    controller.seekToNext()
                    controller.seekToNext()
                    controller.seekToNext()
                }
                assertTrue(
                    "三连 NEXT 必须全部被消费（期望 idx=$expected 实际=${PlaybackQueue.currentIndex.value}）",
                    waitFor(3_000, 20) { PlaybackQueue.currentIndex.value == expected },
                )
                val elapsed = settle(expected, songs[expected], "快速三连NEXT", 15_000, t0)
                log("RAPID_NEXT3 from=$idx to=$expected elapsed=$elapsed ms")
                assertTrue("[快速三连NEXT] 起播耗时 ${elapsed}ms > ${switchBudgetMs}ms", elapsed <= switchBudgetMs)
                idx = expected
            }

            // ---------- H) 1.2s 间隔反复切歌 ×5（解析中不断被新 NEXT 接管） ----------
            run {
                var lastPress = System.currentTimeMillis()
                for (i in 1..5) {
                    val expected = (idx + 1) % songs.size
                    lastPress = dispatchNext(expected, "1.2s连切#$i")
                    idx = expected
                    if (i < 5) {
                        val elapsed = System.currentTimeMillis() - lastPress
                        if (elapsed < 1_200L) Thread.sleep(1_200L - elapsed)
                    }
                }
                val elapsed = settle(idx, songs[idx], "1.2s连切收口", 15_000, lastPress)
                log("STAGGER_NEXT5 finalIdx=$idx lastPressToStart=$elapsed ms")
                assertTrue("[1.2s连切收口] 起播耗时 ${elapsed}ms > ${switchBudgetMs}ms", elapsed <= switchBudgetMs)
            }

            // ---------- I) 切歌过程中暂停再播放 ----------
            run {
                val expected = (idx + 1) % songs.size
                val tPress = dispatchNext(expected, "切歌中暂停恢复")
                Thread.sleep(200)
                onMain { controller.pause() }
                Thread.sleep(300)
                onMain { controller.play() }
                val elapsed = settle(expected, songs[expected], "切歌中暂停恢复", 20_000, tPress)
                log("SWITCHING_PAUSE_RESUME elapsed=$elapsed ms")
                assertTrue("[切歌中暂停恢复] 恢复收口 ${elapsed}ms > ${switchBudgetMs}ms", elapsed <= switchBudgetMs)
                idx = expected
            }

            // ---------- J) 切歌瞬间界面必须立即切到目标曲、清旧歌词（2026-12-21 用户报告） ----------
            run {
                val expected = (idx + 1) % songs.size
                val target = songs[expected]
                val t0 = System.currentTimeMillis()
                onMain { coordinator.nextTrack(fromUser = true) }
                // nextTrack 返回时（锁内 playQueueItem 已先行写入中间态），界面立刻就是新曲
                val instantMs = System.currentTimeMillis() - t0
                val instant = coordinator.nowPlaying.value
                log(
                    "INSTANT_UI target=${target.id}/${target.songName} got=${instant.musicId}/${instant.songName} " +
                        "switching=${instant.switching} lyricNull=${instant.lyricText == null} " +
                        "links=${instant.linksSummary} ms=$instantMs",
                )
                assertEquals(
                    "[切歌瞬间界面] 点下一首后 nowPlaying 必须立即是目标曲 musicId",
                    target.id, instant.musicId,
                )
                assertEquals(
                    "[切歌瞬间界面] 点下一首后 nowPlaying 必须立即是目标曲名",
                    target.songName, instant.songName,
                )
                assertTrue("[切歌瞬间界面] 切歌中间态必须 switching=true", instant.switching)
                assertNull("[切歌瞬间界面] 旧歌词必须立即清空", instant.lyricText)
                assertEquals(
                    "[切歌瞬间界面] 旧曲源标签必须立即清掉",
                    "", instant.linksSummary,
                )
                val elapsed = settle(expected, target, "切歌瞬间界面收口", 15_000, t0)
                log("INSTANT_UI_SETTLE elapsed=$elapsed")
                idx = expected
            }

            // ---------- K) 切歌后 3s 内音频焦点被夺（车机迟到 focus loss）→ 必须自动恢复且不被误判起播成功 ----------
            run {
                val expected = (idx + 1) % songs.size
                val target = songs[expected]
                val tPress = dispatchNext(expected, "焦点丢失切歌")
                // 等目标曲进入播放器起播态（playUrl 已把播放意图置 true 并交给 controller）
                assertTrue(
                    "[焦点丢失切歌] 前置：目标曲必须先进入起播态",
                    waitFor(10_000, 30) {
                        val st = PlayerController.state.value
                        st.playWhenReady &&
                            st.playbackState == Player.STATE_BUFFERING
                    },
                )
                Thread.sleep(120) // 给 ExoPlayer 取到音频焦点的时间
                val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                val focusReq = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build(),
                    )
                    .setWillPauseWhenDucked(false)
                    .setOnAudioFocusChangeListener({ _ -> }, Handler(Looper.getMainLooper()))
                    .build()
                val grant = am.requestAudioFocus(focusReq)
                // 等 ExoPlayer 收到 AUDIO_FOCUS_LOSS（进入暂停/播放意图被夺）
                val pausedByLoss = waitFor(1_500, 20) {
                    val st = PlayerController.state.value
                    !st.playWhenReady || !st.isPlaying
                }
                Thread.sleep(200)
                am.abandonAudioFocusRequest(focusReq)
                val during = PlayerController.state.value
                log(
                    "FOCUS_LOSS grant=$grant pausedByLoss=$pausedByLoss " +
                        "playing=${during.isPlaying} playWhenReady=${during.playWhenReady} " +
                        "state=${during.playbackState} switching=${coordinator.nowPlaying.value.switching}",
                )
                assertTrue("[焦点丢失切歌] 抢焦点必须真正造成播放器 focus loss 暂停（否则用例未覆盖）", pausedByLoss)
                val elapsed = settle(expected, target, "焦点丢失后自动恢复", 15_000, tPress)
                log("FOCUS_LOSS_SETTLE elapsed=$elapsed")
                assertFalse(
                    "[焦点丢失切歌] 不得把 focus loss 暂停态当成起播成功而耗尽",
                    coordinator.nowPlaying.value.exhausted,
                )
                idx = expected
            }

            log(
                "STRESS_DONE ok songs=${songs.size} scripts=${activeScripts.size} " +
                    "platforms=${requiredPlatforms.sorted()} lastIdx=$idx " +
                    "distinctUrls=${urlsBySong.values.distinct().size}",
            )
        } finally {
            runCatching { onMain { controller.release() } }
            runCatching { onMain { PlayerController.stopAndClear() } }
            runCatching { PlaybackQueue.clear() }
        }
    }
}
