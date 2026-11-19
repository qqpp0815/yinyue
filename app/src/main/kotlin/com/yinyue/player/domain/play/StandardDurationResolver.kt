package com.yinyue.player.domain.play

import android.content.Context
import android.util.Log
import com.yinyue.domain.normalize.MetadataNormalizer
import com.yinyue.domain.normalize.NameCleaner
import com.yinyue.player.data.db.AppDatabase
import com.yinyue.player.data.source.SourceRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * 标准原版时长查找表（2026-11-15 用户方案落地）：
 * "把每首歌的标准原版播放时间做成查找表，播放时间跟查找表对比 + 秒级误差，
 * 筛出来的就是原版。标准原版播放时间网上都能查到。"
 *
 * 数据来源=官方网站公开搜索接口（网易/QQ/酷我等五平台 Provider，元数据查询、非批量爬取）：
 * 按「歌名+歌手」搜索 → 归一化精确匹配（歌名归一相等 + 歌手核心键一致）→ 该条的时长
 * 即标准原版时长。比"聚合多平台时长众数"可信：众数会被多平台搬运的剪辑版污染，
 * 官方精确匹配只认歌手+歌名都对得上的那一条。
 *
 * 查询结果会话内缓存 + 写回实体表持久化（music.durationMs），跨会话不再重复查询。
 */
object StandardDurationResolver {

    /** 会话内查找表：normalizedKey(song, artist) -> 标准时长 ms（internal 供单测播种） */
    internal val table = ConcurrentHashMap<String, Long>()

    private val mutex = Mutex()

    /**
     * 后台校准域（F 根因修复，2026-11-19 模拟器 6/6 复现）：官网精确匹配查询
     * （wy→kg→kw→tx，单平台预算 6s，冷启动首曲实测 wy 命中要 ~4s）**不再占用起播路径**。
     * 旧版在 playInternal 里同步查询，「候选准备 3964ms（4条）」把 TOTAL_BOOT_BUDGET_MS
     * 4.5s 吃光 → 竞速只剩 0.5s 被截断成"无可播"假阴性 → 慢轮跳过 → B站兜底起播 →
     * 复核只查 EXPIRED 链剩余=0 无自愈 → 首曲整曲停留 bilivideo（用户 F 实锤）。
     * 校准后台跑，命中写会话表+实体表，下一次播放零成本命中。
     */
    private val calibrateScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 单平台搜索预算（provider 内部自带限频，这里限总时长防起播被拖死） */
    private const val LOOKUP_BUDGET_MS = 6_000L

    /** 归一化查找表键（internal 供单测播种/断言） */
    internal fun keyOf(songName: String, artistName: String): String =
        MetadataNormalizer.normalizedKey(songName, artistName, MetadataNormalizer.DedupMode.SONG_AND_ARTIST)

    /**
     * 起播路径专用基准（0 网络成本，F 根因修复 2026-11-19）：会话查找表命中（后台校准
     * 已回填，通常是校准后的官方值）→ 实体持久值（聚合众数，即"标准原版时长查找表"
     * 设计文档定义的本体；35s 试听版之类污染值按 [isPlausibleDuration] 拒收）。
     * 官网精确匹配查询已移至 [calibrateInBackground] 后台，本函数永不阻塞起播。
     */
    fun instantBaseline(songName: String, artistName: String, entityDurationMs: Long?): Long? {
        table[keyOf(songName, artistName)]?.let { return it }
        return entityDurationMs?.takeIf { it > 0 && isPlausibleDuration(it) }
    }

    /**
     * 官网精确匹配查询后台化：命中写会话表 + 实体表持久化；全失败回退实体值并占位
     * 会话表（同 [lookup]，本会话不再重复查询）。查找表已有基准时直接返回（无协程开销）。
     */
    fun calibrateInBackground(
        context: Context,
        songName: String,
        artistName: String,
        fallbackDuration: Long?,
    ) {
        val key = keyOf(songName, artistName)
        if (table.containsKey(key)) return
        calibrateScope.launch {
            runCatching { lookup(context, songName, artistName, fallbackDuration) }
        }
    }

    /**
     * 标准时长的合理性区间（2026-11-17 模拟器实测"起风了命中 35s"）：官方搜索结果里
     * 混有试听版/花絮/预告（35s 命中即此类），污染查找表 → 候选窗口按 35s 过滤 →
     * 正常 4 分多版本全军覆没 → 只剩 B 站兜底（"切歌后放 1 秒重新改链接放"同族现象
     * 的新根因）。歌曲标准时长必在 [60s, 15min] 区间外者一律不可信。
     */
    internal fun isPlausibleDuration(ms: Long): Boolean = ms in 60_000L..900_000L

    /** 歌手核心键一致（拼音/中文归一后比对） */
    private fun artistMatches(artistA: String, artistB: String): Boolean {
        val a = NameCleaner.coreKey(artistA)
        val b = NameCleaner.coreKey(artistB)
        if (a.isBlank() || b.isBlank()) return true
        return a == b || a.contains(b) || b.contains(a)
    }

    /** 官方网站精确匹配查询（wy→kg→kw→tx 依次），命中返回标准时长；全失败返回 null */
    private suspend fun queryOfficial(songName: String, artistName: String): Long? {
        val platforms = listOf("wy", "kg", "kw", "tx")
        val normalizedSong = NameCleaner.coreSongName(songName)
        for (platform in platforms) {
            val provider = SourceRegistry.get(platform) ?: continue
            val keyword = listOf(songName, artistName).filter { it.isNotBlank() }.joinToString(" ")
            val page = withTimeoutOrNull(LOOKUP_BUDGET_MS) {
                provider.search(keyword, 1, 10)
            } ?: continue
            // 精确匹配：归一歌名相等 + 歌手一致 → 官方标准时长；时长必须在合理区间
            //（试听版/花絮的 35s 之类直接不认，见 isPlausibleDuration 注释）
            val match = page.list.firstOrNull { track ->
                NameCleaner.coreSongName(track.songName) == normalizedSong &&
                    artistMatches(track.artistName, artistName) &&
                    (track.durationMs ?: 0L).let { it > 0L && isPlausibleDuration(it) }
            } ?: continue
            table[keyOf(songName, artistName)] = match.durationMs!!
            Log.i("YY-END", "标准时长查找表命中：$songName（${match.durationMs / 1000}s）@$platform")
            return match.durationMs!!
        }
        return null
    }

    /**
     * 查标准原版时长。优先级：会话查找表 → 实体表持久值（聚合众数，低可信直接用）→
     * 官方网站精确匹配查询（成功则写回实体表覆盖/校准聚合值）。
     * @param fallbackDuration 实体表现有时长（聚合众数），官方查询全部失败时回退
     * @return 标准原版时长 ms；完全无从判定时返回 null（调用方跳过校验）
     */
    suspend fun lookup(
        context: Context,
        songName: String,
        artistName: String,
        fallbackDuration: Long?,
    ): Long? {
        val key = keyOf(songName, artistName)
        table[key]?.let { return it }

        return mutex.withLock {
            var result: Long? = null
            withContext(Dispatchers.IO) {
                runCatching {
                    // 双检：并发时另一协程可能已完成查询
                    table[key]?.let {
                        result = it
                        return@runCatching
                    }
                    val db = AppDatabase.get(context)
                    val entity = db.musicDao().findByNormalizedKey(
                        MetadataNormalizer.normalizedKey(songName, artistName, MetadataNormalizer.DedupMode.SONG_AND_ARTIST),
                    )
                    // 回退值同样要做合理性校验：历史污染写入的 35s 之类不可作为基准
                    //（返回 null = 跳过窗口校验，候选不被误杀）
                    val entityDur = entity?.durationMs?.takeIf { it > 0 && isPlausibleDuration(it) }
                    val official = queryOfficial(songName, artistName)
                    if (official != null) {
                        // 持久化：官方数据写回实体表（聚合众数被官方数据覆盖/校准）
                        if (entity != null && entityDur != official) {
                            runCatching { db.musicDao().update(entity.copy(durationMs = official)) }
                        }
                        result = official
                    } else {
                        // 官方查询全失败：回退实体持久值（聚合众数）
                        entityDur?.let {
                            table[key] = it
                            Log.i("YY-END", "标准时长查找表未命中，回退聚合众数 ${it / 1000}s：$songName")
                        }
                        result = entityDur
                    }
                }
            }
            result
        }
    }
}
