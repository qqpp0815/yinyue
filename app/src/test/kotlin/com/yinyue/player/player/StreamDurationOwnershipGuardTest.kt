package com.yinyue.player.player

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 时长身份守卫回归（第 2/3 轮冒烟疑点3/疑点4 两轮实锤）：
 *
 * playUrl 走 replaceMediaItem 无缝替换——请求落定到新源就绪之间 c.duration 仍暴露
 * **上一曲 timeline 的时长**。且 PLAYLIST_CHANGED 过渡会**立即**把 state.currentUrl
 * 翻到新项：第 2 轮的"过渡确认"守卫在该窗口形同虚设——
 * 第 2 轮实锤：起风了 323s 旧时长被当成九张机流，244s 网易直链好流被误剔 → 候选=0；
 * 第 3 轮实锤：进度条 max 钉死在上一曲（九张机 B站流 244512ms），切歌后 95% 点击
 * 恒落 232227ms（=244512×94.975%），长歌（山水之间 276s/起风了 326s）无法拖到真 95%。
 *
 * 口径（第 3 轮升级）：请求在途期间，与请求前快照**同值**的时长一律拒收为 0
 * （可能是旧源仍在播）；不同值的正时长才接受（新源已解析出自己的时长）。
 * 快照与真值巧合相等的场景拒收后 durationMs=0 → 校验按设计跳过、UI 回退声明
 * 时长——数值本就相等，无误伤面。同 URL 重播不设窗（DURATION_NO_WINDOW 哨兵）。
 */
class StreamDurationOwnershipGuardTest {

    // ---------- 第 3 轮冒烟疑点4 实锤形态（进度条 max 钉死上一曲） ----------

    /** 九张机 B站流 244512ms 在换到山水之后仍在替换窗内被报告——必须拒收为 0 */
    @Test
    fun `冒烟疑点4形态_上一曲244512ms在替换窗内被拒收（即使过渡已早确认）`() {
        assertEquals(
            0L,
            acceptedDurationMs(
                pendingItemUrl = "https://hb.example/shanshui.mp3",   // 山水之间（刚请求）
                confirmedItemUrl = "https://hb.example/shanshui.mp3", // PLAYLIST_CHANGED 过渡已早确认
                pendingOldDurationMs = 244_512L,                      // 请求前快照 = 九张机 B站流时长
                rawDurationMs = 244_512L,                             // 旧源仍在播，报的还是九张机时长
            ),
        )
    }

    /** 95% 换算基准链：拒收后 UI 走声明时长回退，不再拿 244512 给长歌当 max */
    @Test
    fun `新源自己的时长到达后被接受`() {
        assertEquals(
            276_000L,
            acceptedDurationMs(
                pendingItemUrl = "https://hb.example/shanshui.mp3",
                confirmedItemUrl = "https://hb.example/shanshui.mp3",
                pendingOldDurationMs = 244_512L,
                rawDurationMs = 276_000L,
            ),
        )
    }

    // ---------- 第 2 轮冒烟疑点3 形态（时长校验误剔好流） ----------

    /** 起风了 323s 旧时长出现在九张机请求之后——同值即拒，异值放行 */
    @Test
    fun `旧流时长与快照同值拒收_异值接受`() {
        val pending = "https://music.126.net/jiuzhangji.mp3"
        val confirmed = "https://music.126.net/jiuzhangji.mp3"
        assertEquals(0L, acceptedDurationMs(pending, confirmed, 323_000L, 323_000L))
        assertEquals(244_000L, acceptedDurationMs(pending, confirmed, 323_000L, 244_000L))
    }

    // ---------- 确认 URL 口径 ----------

    /** 首播 setMediaItem 的 playlist 更新前窗：确认 URL ≠ 请求 URL → 0 */
    @Test
    fun `确认URL未翻到请求项时拒收`() {
        assertEquals(
            0L,
            acceptedDurationMs(
                pendingItemUrl = "https://x/b.mp3",
                confirmedItemUrl = "https://x/a.mp3",
                pendingOldDurationMs = 100_000L,
                rawDurationMs = 100_000L,
            ),
        )
        assertEquals(
            0L,
            acceptedDurationMs(
                pendingItemUrl = "https://x/b.mp3",
                confirmedItemUrl = null,
                pendingOldDurationMs = 0L,
                rawDurationMs = 50_000L,
            ),
        )
    }

    // ---------- 同 URL 重播不设窗 ----------

    /** 同 URL 重播：DURATION_NO_WINDOW 哨兵——旧 item 就是同一首歌，时长同值照常接受 */
    @Test
    fun `同URL重播哨兵不设窗_时长照常接受`() {
        assertEquals(
            244_512L,
            acceptedDurationMs(
                pendingItemUrl = "https://hb.example/jiuzhangji.mp3",
                confirmedItemUrl = "https://hb.example/jiuzhangji.mp3",
                pendingOldDurationMs = DURATION_NO_WINDOW,
                rawDurationMs = 244_512L,
            ),
        )
    }

    // ---------- 无请求在途 / 异常输入 ----------

    /** 无请求在途（pendingItemUrl=null）→ 纯透传口径 */
    @Test
    fun `无请求在途时透传原始时长`() {
        assertEquals(100_500L, acceptedDurationMs(null, "https://x/a.mp3", 0L, 100_500L))
        assertEquals(0L, acceptedDurationMs(null, "https://x/a.mp3", 0L, -1L))
        assertEquals(0L, acceptedDurationMs(null, null, 0L, 0L))
    }

    /** 播放器尚未报时长（TIME_UNSET→负值 / 0）一律 0（不伪造时长） */
    @Test
    fun `未就绪时长一律0`() {
        assertEquals(0L, acceptedDurationMs("https://x/b.mp3", "https://x/b.mp3", 100_000L, -9_223_372_036_854_775_807L))
        assertEquals(0L, acceptedDurationMs("https://x/b.mp3", "https://x/b.mp3", 100_000L, 0L))
    }
}
