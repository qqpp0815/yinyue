package com.yinyue.player.domain.play

import com.yinyue.player.data.db.entity.AudioLink
import com.yinyue.player.data.source.model.QualityType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 竞速冠军挑选（2026-12-21 真机日志实锤）：
 *
 * 真机 00:00:56 / 00:01:02 / 00:01:09 三次播放《Lemon》命中三条不同链接
 * （kw flac / kw ogg / wy），第一次女声、第二次原唱——旧口径「谁先解析完谁当冠军」
 * 不看 `originTag`（原唱=1 / 翻唱=0 / 未知=-1）与 `priorityScore`。
 *
 * 现在在**已经解析完的**结果里优先挑原唱（同层内保留竞速就绪序，速度不变），
 * 平台剔除降级（根因⑪）语义保持不变。
 */
class RaceChampionPriorityTest {

    private fun att(
        id: Long,
        platform: String,
        url: String,
        originTag: Int = -1,
        priorityScore: Int = 0,
    ): SourceResolution.Attempt {
        val link = AudioLink(
            id = id,
            musicId = 1,
            scriptId = "s",
            platform = platform,
            remoteTrackId = "t$id",
            priorityScore = priorityScore,
            scriptPriority = 0,
            responseTimeMs = null,
            originTag = originTag,
            durationMs = null,
        )
        return SourceResolution.Attempt(
            link,
            MusicUrlResolver.Resolved(
                url = url, scriptId = "s", scriptPriority = 0, responseTimeMs = 0,
                quality = QualityType.K128,
            ),
        )
    }

    @Test
    fun `先就绪的翻唱不得抢走原唱冠军位（Lemon 真机形态）`() {
        // 真机：第一条先返回的是女声翻唱（originTag=0），第二条才是原唱（originTag=1）
        val ranked = listOf(
            att(1L, "kw", "http://kw/female.flac", originTag = 0, priorityScore = 61),
            att(2L, "wy", "http://wy/original.mp3", originTag = 1, priorityScore = 141),
        )
        assertEquals(
            "http://wy/original.mp3",
            PlaybackCoordinator.pickRaceChampion(ranked, emptyMap())!!.resolved.url,
        )
    }

    @Test
    fun `同为原唱时按 priorityScore 取高 同分保持就绪序`() {
        val ranked = listOf(
            att(1L, "kw", "http://kw/a", originTag = 1, priorityScore = 61),
            att(2L, "wy", "http://wy/b", originTag = 1, priorityScore = 141),
        )
        assertEquals(
            "http://wy/b",
            PlaybackCoordinator.pickRaceChampion(ranked, emptyMap())!!.resolved.url,
        )
        // 同分 → 保持竞速就绪序（第一条）
        val sameScore = listOf(
            att(1L, "kw", "http://kw/a", originTag = 1, priorityScore = 141),
            att(2L, "wy", "http://wy/b", originTag = 1, priorityScore = 141),
        )
        assertEquals(
            "http://kw/a",
            PlaybackCoordinator.pickRaceChampion(sameScore, emptyMap())!!.resolved.url,
        )
    }

    @Test
    fun `全部非原唱时退回就绪序 不空等`() {
        val ranked = listOf(
            att(1L, "kw", "http://kw/cover", originTag = 0, priorityScore = 61),
            att(2L, "wy", "http://wy/unknown", originTag = -1, priorityScore = 141),
        )
        assertEquals(
            "http://wy/unknown",
            PlaybackCoordinator.pickRaceChampion(ranked, emptyMap())!!.resolved.url,
        )
    }

    @Test
    fun `被剔平台仍不占冠军位（根因⑪语义保持）`() {
        val ranked = listOf(
            att(1L, "mg", "http://mg/1", originTag = 1, priorityScore = 141),
            att(2L, "mg", "http://mg/2", originTag = 1, priorityScore = 141),
            att(3L, "wy", "http://wy/3", originTag = 0, priorityScore = 61),
        )
        assertEquals(
            "http://wy/3",
            PlaybackCoordinator.pickRaceChampion(ranked, mapOf("mg" to 2))!!.resolved.url,
        )
    }

    @Test
    fun `全部平台都被剔2 回退原序 空竞速返回 null`() {
        val ranked = listOf(
            att(1L, "mg", "http://mg/1", originTag = 1, priorityScore = 141),
            att(2L, "wy", "http://wy/2", originTag = 0, priorityScore = 61),
        )
        assertEquals(
            "http://mg/1",
            PlaybackCoordinator.pickRaceChampion(ranked, mapOf("mg" to 2, "wy" to 2))!!.resolved.url,
        )
        assertNull(PlaybackCoordinator.pickRaceChampion(emptyList(), mapOf("mg" to 2)))
    }
}
