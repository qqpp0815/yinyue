package com.yinyue.player.domain.play

import com.yinyue.player.data.db.entity.AudioLink
import com.yinyue.player.data.db.entity.CacheState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 冷启动 EXPIRED 残留救援回归（疑点1 定案配套，2026-11-21 冒烟 j15b 实锤）：
 *
 * j15b 冷启动+6.7s 候选准备 32ms（0条）→B站兜底起播；同进程 3.2s 后「复核候选 1=30 条」
 * ——同一首歌 30 条链接全在库。定案：不是读取/快照竞态（两条查询同库、3.2s 窗口内无
 * audio_link 写入者，Room 读不可见性不存在），而是上一轮会话解析失败把全部远端链标了
 * EXPIRED，起播路径 listValidByMusicOrdered 恒滤 EXPIRED → 候选恒 0 → 脚本源永无机会、
 * 必走 B站兜底（j15c/j15d 读到 6 条 = 复核救回的部分）。
 *
 * 修复：候选为空且有脚本时，把该曲 EXPIRED 残留链（无本地文件、未被时长校验记仇）前
 * [PlaybackCoordinator.EXPIRED_RESCUE_MAX] 条放进竞速重新解析（resolve 重新解析成功即
 * markPlayable 回 REMOTE 并起播，失败保持 EXPIRED 照旧进兜底）。本测试钉死选择语义。
 */
class ColdStartCandidateRescueTest {

    private fun link(id: Long, state: CacheState, localPath: String? = null) = AudioLink(
        id = id,
        musicId = 1,
        scriptId = "",
        platform = "kw",
        remoteTrackId = "t$id",
        cacheState = state,
        localPath = localPath,
    )

    // ---------- 疑点1：候选为空时救援 EXPIRED 残留链 ----------

    @Test
    fun `疑点1 候选为空时 EXPIRED 残留链进救援候选`() {
        val expired = listOf(link(11, CacheState.EXPIRED), link(12, CacheState.EXPIRED))
        val rescued = PlaybackCoordinator.expiredRescueCandidates(validCount = 0, expiredNoLocal = expired)
        assertEquals(expired, rescued)
    }

    @Test
    fun `疑点1 有候选时零开销不救援（正常路径绝不多试）`() {
        val expired = listOf(link(11, CacheState.EXPIRED))
        assertTrue(PlaybackCoordinator.expiredRescueCandidates(validCount = 1, expiredNoLocal = expired).isEmpty())
        assertTrue(PlaybackCoordinator.expiredRescueCandidates(validCount = 6, expiredNoLocal = expired).isEmpty())
    }

    @Test
    fun `疑点1 救援候选有上限（竞速预算纪律不变）`() {
        val expired = (1L..10L).map { link(it, CacheState.EXPIRED) }
        val rescued = PlaybackCoordinator.expiredRescueCandidates(validCount = 0, expiredNoLocal = expired)
        assertEquals(PlaybackCoordinator.EXPIRED_RESCUE_MAX, rescued.size)
        // 按库内优先级序取前 N 条（调用点传入的列表已按 listByMusicOrdered 排好）
        assertEquals(expired.take(PlaybackCoordinator.EXPIRED_RESCUE_MAX), rescued)
    }

    @Test
    fun `疑点1 无残留链时救援为空（照旧走兜底门禁）`() {
        assertTrue(PlaybackCoordinator.expiredRescueCandidates(validCount = 0, expiredNoLocal = emptyList()).isEmpty())
    }

    @Test
    fun `疑点1 REMOTE 链不在救援之列（listValidByMusicOrdered 已含它们）`() {
        val mixed = listOf(link(21, CacheState.REMOTE), link(22, CacheState.LOCAL))
        val rescued = PlaybackCoordinator.expiredRescueCandidates(validCount = 0, expiredNoLocal = mixed)
        // 调用点已过滤（cacheState==EXPIRED && localFileOf==null），纯函数只负责空态判定与截断
        assertEquals(mixed.take(PlaybackCoordinator.EXPIRED_RESCUE_MAX), rescued)
    }

    // ---------- 疑点3a：audio_link 空库后台补搜触发门 ----------

    @Test
    fun `疑点3a 空库且有脚本时后台补搜（新装·清库环境结构性修复）`() {
        assertTrue(PlaybackCoordinator.needsBackgroundMetadataSearch(validCount = 0, rescueCount = 0, hasScript = true))
    }

    @Test
    fun `疑点3a 有候选或残留时不补搜（起播路径零额外网络成本）`() {
        assertFalse(PlaybackCoordinator.needsBackgroundMetadataSearch(validCount = 6, rescueCount = 0, hasScript = true))
        assertFalse(PlaybackCoordinator.needsBackgroundMetadataSearch(validCount = 0, rescueCount = 4, hasScript = true))
    }

    @Test
    fun `疑点3a 无脚本时不补搜（未导入音源是终态提示职责，不是搜索职责）`() {
        assertFalse(PlaybackCoordinator.needsBackgroundMetadataSearch(validCount = 0, rescueCount = 0, hasScript = false))
    }

    // ---------- 疑点1/6：空库补搜有界等待（第 2 轮冒烟 item1/item10 实锤，2026-11-22） ----------
    // 空库首播旧版 31ms 直进 B站兜底（候选准备 18-52ms 0条 → 31ms 后兜底开始），后台补搜
    // 来不及救当次起播：九张机 R1 兜底 221s vs 查找表 244s，复核事后缓存 kw→REMOTE 但当次
    // 不重播。修复：空库特例里有界等待补搜落库后当次重取候选走正常竞速（等待时长与 B站
    // 兜底解析 2-5s 同量级，并按实际等待豁免回全局预算）。

    @Test
    fun `疑点1 空库时按剩余预算给补搜等待窗口（理想 4s）`() {
        assertEquals(
            PlaybackCoordinator.METADATA_SEARCH_WAIT_MS,
            PlaybackCoordinator.metadataSearchWaitMs(remainingMs = 10_000L),
        )
        assertEquals(
            PlaybackCoordinator.METADATA_SEARCH_WAIT_MS,
            PlaybackCoordinator.metadataSearchWaitMs(remainingMs = 4_000L),
        )
        // 剩余介于 800ms 与 4s 之间：等满剩余（不超过全局承诺）
        assertEquals(2_000L, PlaybackCoordinator.metadataSearchWaitMs(remainingMs = 2_000L))
    }

    @Test
    fun `疑点1 剩余预算不足 800ms 不等（照旧兜底，不越过全局承诺太多）`() {
        assertNull(PlaybackCoordinator.metadataSearchWaitMs(remainingMs = 100L))
        assertNull(PlaybackCoordinator.metadataSearchWaitMs(remainingMs = 799L))
        // 恰好 800ms 是保底线
        assertEquals(800L, PlaybackCoordinator.metadataSearchWaitMs(remainingMs = 800L))
    }

    @Test
    fun `疑点1 空库+脚本+预算足够 = 起播路径等待补搜（当次重取候选）`() {
        assertTrue(
            PlaybackCoordinator.needsBackgroundMetadataSearch(validCount = 0, rescueCount = 0, hasScript = true) &&
                PlaybackCoordinator.metadataSearchWaitMs(remainingMs = 4_400L) != null,
        )
    }

    @Test
    fun `疑点1 有候选时不等待补搜（正常路径零变化，F 根因纪律）`() {
        // 有候选时不需要补搜，也就不该有等待：needs=false 直接短路
        assertFalse(
            PlaybackCoordinator.needsBackgroundMetadataSearch(validCount = 6, rescueCount = 0, hasScript = true) &&
                PlaybackCoordinator.metadataSearchWaitMs(remainingMs = 4_400L) != null,
        )
        assertFalse(
            PlaybackCoordinator.needsBackgroundMetadataSearch(validCount = 0, rescueCount = 4, hasScript = true) &&
                PlaybackCoordinator.metadataSearchWaitMs(remainingMs = 4_400L) != null,
        )
    }
}
