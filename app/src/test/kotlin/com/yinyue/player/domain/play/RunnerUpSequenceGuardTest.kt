package com.yinyue.player.domain.play

import com.yinyue.player.data.db.entity.AudioLink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 第 2 轮冒烟 7 条疑点处置回归（2026-11-22，v0.13.93/133）：把本轮取证得到的接播序列
 * 形态钉成测试，防止后续轮次改接播/剔除语义时无意识破坏已验证的冒烟判据
 * 『时长偏差剔除后接播序列不得连续 2 条同平台（真机三连踢形态）』。
 *
 * 本文件只增不改：DurationGuardTest 已钉住的单条语义（1剔不降级 :303 / 2剔降级 :285 /
 * 全剔回退 :315 / 全试尽无接播 :325）在这里以「多步序列复演」组合验证——判据考的是
 * 序列形态，不是单次挑选；另补池耗尽→补搜→兜底的自愈链复演（04:19:28-38 九张机实锤）。
 */
class RunnerUpSequenceGuardTest {

    private fun att(id: Long, platform: String, url: String): SourceResolution.Attempt {
        val link = AudioLink(
            id = id,
            musicId = 1,
            scriptId = "s",
            platform = platform,
            remoteTrackId = "t$id",
            priorityScore = 0,
            scriptPriority = 0,
            responseTimeMs = null,
            originTag = -1,
            durationMs = null,
        )
        return SourceResolution.Attempt(
            link,
            MusicUrlResolver.Resolved(
                url = url, scriptId = "s", scriptPriority = 0, responseTimeMs = 0,
                quality = com.yinyue.player.data.source.model.QualityType.K128,
            ),
        )
    }

    // ---------- 疑点5/根因⑩：接播序列多步复演（判据的序列形态） ----------

    @Test
    fun `真机三连踢序列复演 同平台第3挑必换平台`() {
        // 真机 12:40:51 山水之间现场：kw(200s)→kw(229s)→kw(213s) 三连踢。
        // 复演为逐次挑选：冠军剔（kw=1）→ 接播 kw2（只剔1条不降级，v0.13.92 既定语义）
        // → kw2 剔（kw=2）→ 接播必须换平台 wy（判据：不得连续 2 条同平台接播）
        // → wy 剔 → 全平台被剔过 → 回退可疑 kw3（宁试可疑不判死）→ 全试尽 → null。
        val ranked = listOf(
            att(1L, "kw", "http://kw/200s"),
            att(2L, "kw", "http://kw/229s"),
            att(3L, "wy", "http://wy/276s"),
            att(4L, "kw", "http://kw/213s"),
        )
        var tried = setOf(1L)
        var rejects = mapOf("kw" to 1)
        val p1 = PlaybackCoordinator.pickNextRunnerUp(ranked, tried, rejects)!!
        assertEquals("kw", p1.link.platform)
        assertEquals("http://kw/229s", p1.resolved.url)

        tried = tried + p1.link.id
        rejects = mapOf("kw" to 2)
        val p2 = PlaybackCoordinator.pickNextRunnerUp(ranked, tried, rejects)!!
        assertEquals("wy", p2.link.platform)

        tried = tried + p2.link.id
        rejects = mapOf("kw" to 2, "wy" to 1)
        val p3 = PlaybackCoordinator.pickNextRunnerUp(ranked, tried, rejects)!!
        assertEquals("http://kw/213s", p3.resolved.url)

        assertNull(PlaybackCoordinator.pickNextRunnerUp(ranked, tried + p3.link.id, rejects))
    }

    @Test
    fun `疑点5 模拟器形态 1剔后同平台不同链接亚军允许接播`() {
        // 验证器 05:59:08 现场：起风了冠军 tx 坏链（stream=19s vs 表321s 差301s）剔除后，
        // 亚军 tx@128k 不同链接（C400000JGGSX1mAt5U.m4a，323s 有效）接播成功。
        // 处置结论：v0.13.92 既定语义=同平台被剔 ≥2 才降级，1 剔不降级（钉死于
        // DurationGuardTest『同平台只剔1条时 不降级』，改动须用户真机复核决策）。
        // 本测试以疑点5 的真实平台/链接形态钉住该结论，防止后续轮误"加固"破坏语义。
        val ranked = listOf(
            att(1L, "tx", "http://tx/bad-19s.m4a"),
            att(2L, "tx", "http://tx/C400000JGGSX1mAt5U.m4a"),
            att(3L, "wy", "http://wy/323s.m4a"),
        )
        val picked = PlaybackCoordinator.pickNextRunnerUp(ranked, setOf(1L), mapOf("tx" to 1))!!
        assertEquals(2L, picked.link.id)
        assertEquals("http://tx/C400000JGGSX1mAt5U.m4a", picked.resolved.url)
    }

    @Test
    fun `接播序列绝不重试已剔坏链且计数递增驱动降级`() {
        // 疑点4 现场：起风了 kw 312s vs 表321s（差8s）被 ±5s 门禁剔除重试 → 同会话
        // kw 323s 好链接播成功。关键性质：坏链（已 tried）在全序列任何一次挑选中
        // 都不会再出现；同平台坏链计数递增到 2 后挑选自动换平台。
        val ranked = listOf(
            att(1L, "kw", "http://kw/312s-bad"),
            att(2L, "kw", "http://kw/323s-good"),
            att(3L, "wy", "http://wy/321s"),
        )
        var tried = setOf(1L)
        val rejects = mutableMapOf("kw" to 1)
        repeat(4) {
            val picked = PlaybackCoordinator.pickNextRunnerUp(ranked, tried, rejects) ?: return@repeat
            assertFalse("已剔坏链 ${picked.link.id} 被重试", picked.link.id in tried)
            tried = tried + picked.link.id
            rejects[picked.link.platform] = (rejects[picked.link.platform] ?: 0) + 1
        }
        // 序列走完：kw 323s（kw=1 不降级）→ wy 321s（kw=2 降级换平台）；三链全试尽
        assertEquals(setOf(1L, 2L, 3L), tried)
    }

    // ---------- 疑点3/池耗尽：04:19:28-38 九张机自愈链复演 ----------

    @Test
    fun `池被时长剔除耗尽时 补搜触发且兜底门禁放行`() {
        // 04:19:28-38 九张机实锤：候选被 ±5s 门禁逐轮剔除（wy/kw/kg 276s、tx 220s，
        // 池 4→3→2→1→0）→ 接播无、慢轮无剩余 → jitter 重试 → 新尝试候选=0 →
        // 空库补搜触发 → 重取仍 0 → B站兜底 04:19:38 起播成功（全程 0 跳歌）。
        // 钉住整条自愈链的决策组合，防止后续轮改剔除/救援/门禁任何一环时断链。
        val pool = listOf(
            att(1L, "wy", "http://wy/276s"),
            att(2L, "kw", "http://kw/276s"),
            att(3L, "kg", "http://kg/276s"),
            att(4L, "tx", "http://tx/220s"),
            att(5L, "mg", "http://mg/244s"),
        )
        val rejectedIds = (1L..5L).toSet()
        val validCands = PlaybackCoordinator.pruneDurationRejected(pool, rejectedIds) { it.link.id }
        assertTrue("被剔链必须全部退出候选", validCands.isEmpty())

        // 会话内剔除只 clearLock 不落 EXPIRED → EXPIRED 残留救援接不住（rescueCount=0）
        val rescue = PlaybackCoordinator.expiredRescueCandidates(
            validCount = validCands.size,
            expiredNoLocal = emptyList(),
        )
        assertTrue(rescue.isEmpty())

        // 空池（validCount=0 且 rescueCount=0）且有脚本 → 后台补搜触发
        assertTrue(
            PlaybackCoordinator.needsBackgroundMetadataSearch(
                validCount = validCands.size, rescueCount = rescue.size, hasScript = true,
            ),
        )

        // 补搜重取仍 0 → 新尝试 tried 为空（noCandidatesLeft）→ 门禁放行 B站兜底
        // （兜底只服务"真的试过而无源"——本轮每条链都真实起播并被 ±5s 剔除过）
        assertTrue(
            PlaybackCoordinator.fallbackGateDecision(
                autoSwitch = true, hasScript = true, noCandidatesLeft = true,
                slowRoundsRun = 0, starvedButAttempted = false,
            ),
        )
    }

    @Test
    fun `池耗尽复演中未剔链保留且剔除不清空未剔候选`() {
        // 与上一条对偶的保护：剔除集合外的链（mg 244s 正确版本）必须留在候选池，
        // 保证"剔坏链"只收窄池而不误伤正确源（时长剔除按 link.id 记账，非平台清空）。
        val pool = listOf(
            att(1L, "wy", "http://wy/276s"),
            att(2L, "mg", "http://mg/244s"),
        )
        val kept = PlaybackCoordinator.pruneDurationRejected(pool, setOf(1L)) { it.link.id }
        assertEquals(listOf(2L), kept.map { it.link.id })
    }
}
