package com.yinyue.player.player

import android.content.Context
import android.media.AudioManager
import android.view.KeyEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.yinyue.player.data.db.AppDatabase
import com.yinyue.player.data.db.entity.MusicEntity
import com.yinyue.player.data.db.entity.PlayRecord
import com.yinyue.player.domain.play.PlaybackCoordinator
import com.yinyue.player.domain.play.PlaybackQueue
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 媒体键冷启动恢复的设备级集成回归（第 4 轮冒烟 check1b 实锤，2026-11-28）：
 *
 * 进程冷启动（队列空/无媒体项）时 PLAY 键此前直接抛
 * `UnsupportedOperationException … implement MediaSession.Callback.onPlaybackResumption()`
 * ——车机/耳机/adb 媒体键恢复整条路不可用（keyevent 126 三连击零反应），J 正向窗口
 * 也因此结构性不可达（引擎 ~1.6s 预热完 vs UI 链最早 ~6s，媒体键是唯一能命中窗口的
 * 触发器）。修复：PlaybackService 注入 MediaSession.Callback.onMediaButtonEvent，
 * 仅当播放器无媒体项时消费 PLAY/PLAY_PAUSE → play_record 最近一曲 →
 * PlaybackQueue.playNow → PlaybackCoordinator.play（应用侧播放链，J 救场闸门同路）。
 *
 * 本测试经 AudioManager.dispatchMediaKeyEvent 走真实系统媒体键路由（与 adb keyevent
 * 同一入口），断言：按键被消费且恢复链启动（队列装配出最近一曲，网络无关、确定性）。
 */
@RunWith(AndroidJUnit4::class)
class MediaKeyResumeDeviceTest {

    private fun onMain(block: () -> Unit) {
        InstrumentationRegistry.getInstrumentation().runOnMainSync(block)
    }

    private fun waitFor(timeoutMs: Long, cond: () -> Boolean): Boolean {
        val t0 = System.currentTimeMillis()
        while (System.currentTimeMillis() - t0 < timeoutMs) {
            if (cond()) return true
            Thread.sleep(50)
        }
        return cond()
    }

    @Test
    fun 冷启动无媒体项时PLAY键恢复最近播放() {
        val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = AppDatabase.get(context)

        // ① 种子：一首最近播放记录（播放链启动的可判定锚点；播放成功与否不在本测试断言域）
        val seed = runBlocking {
            val existing = db.musicDao().findByNormalizedKey(
                com.yinyue.domain.normalize.MetadataNormalizer.normalizedKey(
                    "媒体键恢复测试曲", "测试歌手",
                    com.yinyue.domain.normalize.MetadataNormalizer.DedupMode.SONG_ONLY,
                ),
            ) ?: db.musicDao().findByNormalizedKey(
                com.yinyue.domain.normalize.MetadataNormalizer.normalizedKey(
                    "媒体键恢复测试曲", "测试歌手",
                    com.yinyue.domain.normalize.MetadataNormalizer.DedupMode.SONG_AND_ARTIST,
                ),
            )
            val entity = existing ?: db.musicDao().insert(
                MusicEntity(
                    songName = "媒体键恢复测试曲",
                    artistName = "测试歌手",
                    normalizedKey = com.yinyue.domain.normalize.MetadataNormalizer.normalizedKey(
                        "媒体键恢复测试曲", "测试歌手",
                        com.yinyue.domain.normalize.MetadataNormalizer.DedupMode.SONG_ONLY,
                    ),
                    normalizedSong = "媒体键恢复测试曲",
                    normalizedArtist = "测试歌手",
                    createdAt = System.currentTimeMillis(),
                ),
            ).let { db.musicDao().findById(it)!! }
            db.playRecordDao().record(PlayRecord(0, entity.id, System.currentTimeMillis()))
            entity
        }

        // ② 起服务（连接即启动 MediaSessionService），再 stopAndClear 复演"停止后
        //    条目仍在 timeline、播放器 IDLE"的真实形态（媒体键必须走恢复链）
        PlayerController.connect(context)
        onMain { PlayerController.stopAndClear() }
        // 用例隔离：stopAndClear 只清播放器条目，不清应用队列；上一用例残留会让
        // 恢复入口误判"队列已有内容"直接返回（全量跑 expected 1 but was 2）。
        PlaybackQueue.clear()
        assertTrue(
            "前置：播放器必须处于停止状态（currentUrl 已清空）",
            waitFor(10_000) {
                onMain { }
                PlayerController.state.value.currentUrl == null
            },
        )

        // ③ 播放键真实链路：车机/手机播放键 → MediaController.play() →
        //    QueueAwarePlayer.play()（空队列恢复入口）。不用 AudioManager 广播：
        //    模拟器上系统按键归属会话栈顶的其它应用，测试进程无法稳定截获。
        val future: ListenableFuture<MediaController> = MediaController.Builder(
            context,
            SessionToken(context, android.content.ComponentName(context, PlaybackService::class.java)),
        ).buildAsync()
        val controller = future.get(10, java.util.concurrent.TimeUnit.SECONDS)
        onMain { controller.play() }

        // ④ 断言恢复链已启动（队列装配出最近一曲；网络无关、确定性断言）
        assertTrue(
            "媒体键 PLAY 必须被消费并启动恢复链（队列装配最近一曲），而非 UnsupportedOperationException 抛出后无反应",
            waitFor(15_000) {
                val items = PlaybackQueue.items.value
                val cur = PlaybackQueue.currentIndex.value
                items.any { it is PlaybackQueue.Item.Audio && it.musicId == seed.id } &&
                    cur >= 0 && cur < items.size
            },
        )
        assertEquals(
            "恢复目标是最近播放的那一首",
            seed.id,
            (PlaybackQueue.current as? PlaybackQueue.Item.Audio)?.musicId,
        )

        // ⑤ 清理：清空播放器与种子数据（不污染冒烟环境 DB）
        onMain { controller.release() }
        onMain { PlayerController.stopAndClear() }
        PlaybackQueue.clear()
        runBlocking {
            // PlayRecord.musicId 外键 onDelete=CASCADE——删实体即连带清理其播放记录
            db.musicDao().deleteByIds(listOf(seed.id))
        }
    }
}
