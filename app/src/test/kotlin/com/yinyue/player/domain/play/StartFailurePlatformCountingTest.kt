package com.yinyue.player.domain.play

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 疑点7 口径统一回归（第 3 轮冒烟实锤 07:17:32 / 07:23:02，2026-11-22）：
 *
 * 现场（step4d.log:16750-16835 / step4c.log:25043）：亚军接播两次出现
 * #2@kw→#3@kw 2 连同平台——[起播等待超时]（buffered=0 dur=0）+ 已剔平台={}
 * （无任何 ±5s 时长剔除）。旧口径下起播失败不进 platformRejectsBySong →
 * 计数恒空 → pickNextRunnerUp 的 ≥2 降级在"0字节卡死/起播超时"形态下永不触发，
 * 同平台坏池可以连踢任意多条（root cause ⑩ 只覆盖了时长剔除形态）。
 *
 * 修复：真实起播失败（有起播窗且未被新请求取代）与时长剔除同性质，计入平台
 * 剔除计数 ≥2 即降级。本文件钉住计数规则的真值表 + 计数生效后的接播序列效果
 * （冠军 kw 失败→#2 kw 失败→#3 必须换平台 = 冒烟判据『不得连续 2 条同平台』）。
 */
class StartFailurePlatformCountingTest {

    // ---------- 计入规则真值表 ----------

    @Test
    fun `有起播窗的真实起播失败 计入（0字节卡死·起播超时）`() {
        assertTrue(
            PlaybackCoordinator.startFailureCountsTowardPlatformReject(
                startWindowMs = 2_500L, superseded = false,
            ),
        )
        // 恰好压线：窗口只够保底 800ms 也是真实给了机会的失败
        assertTrue(
            PlaybackCoordinator.startFailureCountsTowardPlatformReject(
                startWindowMs = 800L, superseded = false,
            ),
        )
    }

    @Test
    fun `无起播窗判死 不计入（全局预算之过，RC1 已给冠军 fresh 窗兜底）`() {
        assertFalse(
            PlaybackCoordinator.startFailureCountsTowardPlatformReject(
                startWindowMs = null, superseded = false,
            ),
        )
    }

    @Test
    fun `被新请求取代 不计入（播放权归新链，失败归属不明）`() {
        assertFalse(
            PlaybackCoordinator.startFailureCountsTowardPlatformReject(
                startWindowMs = 2_500L, superseded = true,
            ),
        )
    }

    // ---------- 计数生效后的接播序列（07:17:32 现场复演） ----------

    private fun att(id: Long, platform: String, url: String): SourceResolution.Attempt {
        val link = com.yinyue.player.data.db.entity.AudioLink(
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

    @Test
    fun `现场复演 冠军kw失败加#2kw失败后 第3挑必换平台（不再 2 连同平台）`() {
        // 旧口径：起播失败不计数 → 已剔平台恒 {} → #2@kw、#3@kw 按原序连跑（R3 实锤两次）
        // 新口径：起播失败计数 → 冠军 kw 失败（kw=1）→ #2 仍 kw（1<2 不降级，既定语义）
        //        → #2 失败（kw=2）→ #3 必须换平台
        val ranked = listOf(
            att(1L, "kw", "http://kw/champion"),
            att(2L, "kw", "http://kw/second"),
            att(3L, "wy", "http://wy/third"),
        )
        // 冠军起播失败（startFailure=true → 计数 kw=1）
        var tried = setOf(1L)
        var rejects = mapOf("kw" to 1)
        val p2 = PlaybackCoordinator.pickNextRunnerUp(ranked, tried, rejects)!!
        assertEquals("http://kw/second", p2.resolved.url)
        // #2 起播失败（计数 kw=2）
        tried = tried + p2.link.id
        rejects = mapOf("kw" to 2)
        val p3 = PlaybackCoordinator.pickNextRunnerUp(ranked, tried, rejects)!!
        assertEquals(
            "0字节卡死形态下同平台不得连踢第 3 条（R3 实锤 #2@kw→#3@kw 两次）",
            "wy", p3.link.platform,
        )
    }

    @Test
    fun `慢轮串行起播复用同一降级规则（疑点3 tx,tx,tx 三连形态）`() {
        // 第 3 轮冒烟 07:14:35-40 起风了：慢轮串行起播 tx,tx,tx 三连（网络中断期全部
        // 0 字节卡死）。修复后慢轮复用 pickNextRunnerUp：tx 两条失败后第 3 挑必换平台。
        val ranked = listOf(
            att(1L, "tx", "http://tx/a"),
            att(2L, "tx", "http://tx/b"),
            att(3L, "tx", "http://tx/c"),
            att(4L, "kg", "http://kg/d"),
        )
        var tried = setOf(1L)
        var rejects = mapOf("tx" to 1)
        val p2 = PlaybackCoordinator.pickNextRunnerUp(ranked, tried, rejects)!!
        assertEquals("http://tx/b", p2.resolved.url)
        tried = tried + p2.link.id
        rejects = mapOf("tx" to 2)
        val p3 = PlaybackCoordinator.pickNextRunnerUp(ranked, tried, rejects)!!
        assertEquals("kg", p3.link.platform)
    }
}
