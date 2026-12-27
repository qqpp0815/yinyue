package com.yinyue.player.player

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.yinyue.domain.normalize.MetadataNormalizer
import com.yinyue.player.data.db.AppDatabase
import com.yinyue.player.data.db.entity.AudioLink
import com.yinyue.player.data.db.entity.MusicEntity
import com.yinyue.player.domain.play.CandidateBootPolicy
import com.yinyue.player.domain.play.DurationGuardPolicy
import com.yinyue.player.domain.play.SourceResolution
import com.yinyue.player.domain.play.StandardDurationResolver
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 真机已暴露问题的设备侧场景回归（2026-12-21 重写测试方案）：
 *
 * 1. 时长基准/运行期共识：错误查找表 232s 被 kw/wy 双平台实测 254s 共识纠正后，
 *    必须同步写会话表与实体表（真机《相见恨晚》实锤）。
 * 2. 慢轮原唱层优先：混合候选池里只把 originTag>0 的候选交给慢轮首条可播路径，
 *    避免非原唱短版本（229s）抢先接播（真机《相见恨晚》第一次非原唱实锤）。
 */
@RunWith(AndroidJUnit4::class)
class RealDeviceScenarioDeviceTest {

    private fun context(): Context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun 运行期共识纠正基准写会话表与实体表() = runBlocking {
        val ctx = context()
        val db = AppDatabase.get(ctx)
        val song = "跨平台共识测试曲"
        val artist = "测试歌手甲"
        val key = MetadataNormalizer.normalizedKey(
            song, artist, MetadataNormalizer.DedupMode.SONG_AND_ARTIST,
        )
        val keyTable = StandardDurationResolver.keyOf(song, artist)
        runCatching { StandardDurationResolver.table.remove(keyTable) }
        db.openHelper.writableDatabase.execSQL(
            "DELETE FROM music_entity WHERE normalizedKey = ?", arrayOf(key),
        )
        var id = 0L
        try {
            id = db.musicDao().insert(
                MusicEntity(
                    songName = song,
                    artistName = artist,
                    durationMs = 232_000L,
                    normalizedKey = key,
                    normalizedSong = song,
                    normalizedArtist = artist,
                    createdAt = System.currentTimeMillis(),
                ),
            )
            assertEquals(
                "初始基准应为错误的 232s",
                232_000L, StandardDurationResolver.instantBaseline(song, artist, 232_000L),
            )
            val consensus = DurationGuardPolicy.runtimeConsensusBaseline(
                listOf("kw" to 254_000L, "wy" to 254_000L),
                232_000L,
            )
            assertEquals("kw/wy 双平台同时实测 254s → 共识必须纠正基准", 254_000L, consensus)
            val adopted = StandardDurationResolver.adoptRuntimeConsensus(ctx, song, artist, consensus!!)
            assertEquals("采纳的新基准必须为 254s", 254_000L, adopted)
            assertEquals(
                "会话表必须立刻返回新基准（后续起播校验/预热选链都按 254s）",
                254_000L, StandardDurationResolver.instantBaseline(song, artist, 232_000L),
            )
            assertEquals(
                "实体表 durationMs 必须持久化写回 254s",
                254_000L, db.musicDao().findById(id)?.durationMs,
            )
        } finally {
            if (id > 0L) {
                db.openHelper.writableDatabase.execSQL("DELETE FROM audio_link WHERE musicId = ?", arrayOf(id))
                db.openHelper.writableDatabase.execSQL("DELETE FROM music_entity WHERE id = ?", arrayOf(id))
            }
            runCatching { StandardDurationResolver.table.remove(keyTable) }
        }
    }

    @Test
    fun 慢轮原唱层只把原唱候选送入首条可播路径() = runBlocking {
        val ctx = context()
        val music = MusicEntity(
            id = 99_991L,
            songName = "原唱层测试曲",
            artistName = "测试歌手乙",
            durationMs = 232_000L,
            normalizedKey = "原唱层测试曲|测试歌手乙",
            normalizedSong = "原唱层测试曲",
            normalizedArtist = "测试歌手乙",
            createdAt = System.currentTimeMillis(),
        )
        val now = System.currentTimeMillis()
        // 两条都带新鲜锁（resolveOnce 直接复用锁，不走网络）；翻唱排在前面且优先级更高，
        // 旧口径「谁先可播谁接播」会先接翻唱，原唱层优先必须跳过它。
        val cover = AudioLink(
            id = 1L,
            musicId = music.id,
            scriptId = "-",
            platform = "kw",
            remoteTrackId = "cover-1",
            artistKey = "测试歌手乙",
            originTag = 0,
            durationMs = 229_000L,
            priorityScore = 999,
            resolvedUrl = "http://car-er.kuwo.cn/test/cover-229s.mp3",
            resolvedAt = now,
            resolvedQuality = "128k",
            resolvedScriptId = "-",
        )
        val original = AudioLink(
            id = 2L,
            musicId = music.id,
            scriptId = "-",
            platform = "wy",
            remoteTrackId = "orig-1",
            artistKey = "测试歌手乙",
            originTag = 1,
            durationMs = 254_000L,
            priorityScore = 100,
            resolvedUrl = "http://car-er.kuwo.cn/test/original-254s.mp3",
            resolvedAt = now,
            resolvedQuality = "320k",
            resolvedScriptId = "-",
        )
        val pool = listOf(cover, original)
        val originals = CandidateBootPolicy.originalTierPool(pool)
        assertEquals("原唱层只应包含 originTag>0 的候选", listOf(2L), originals.map { it.id })

        val first = SourceResolution.slowRaceFirstPlayable(
            ctx,
            originals,
            music,
            budgetMs = 2_000L,
            abortIfSettled = null,
        )
        assertNotNull("原唱层候选带锁必须立即解析可播", first)
        assertEquals("慢轮首条可播必须命中原唱链接", 2L, first!!.link.id)
        assertTrue("命中的链接必须标记原唱（originTag>0）", first.link.originTag > 0)
        assertEquals("http://car-er.kuwo.cn/test/original-254s.mp3", first.resolved.url)
    }
}
