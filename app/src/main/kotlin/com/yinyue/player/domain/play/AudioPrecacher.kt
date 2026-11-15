package com.yinyue.player.domain.play

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSpec
import com.yinyue.player.player.cache.MusicCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 下一首音频预缓存（用户报告"车机播放时网络不好会卡顿，需要增加缓存机制"，2026-11-08）：
 *
 * YY-WARM 预热只**锁定最优链接**（直链写库），没有下载数据——车机弱网下播到下一首时
 * 才从网络拉流，下载速度 < 播放速度就卡顿。这里在锁定直链后，把下一首的**前 N 字节**
 * 用 CacheDataSource 预读进 SimpleCache（读时写缓存的 media3 标准路径）：
 * 播到该曲时 CacheDataSource 命中已缓存前缀 → 秒起 + 已缓冲部分不依赖网络。
 *
 * key 与播放路径一致（= 直链 URL，CacheDataSource 默认按 uri 做 key），预写后调
 * MusicCache.registerKey(musicId, url) 纳入受保护集合，防止被 LRU 淘汰。
 * 失败静默（弱网下预写慢→切歌时仍在线播，只是少了预缓存收益，不阻塞任何主流程）。
 */
object AudioPrecacher {

    /** 预写字节量：≈ 60s @128Kbps，单首 1MB，3 首 ≈ 3MB（配额内） */
    const val PRECACHE_BYTES = 1_000_000L

    suspend fun precache(context: Context, url: String, bytes: Long = PRECACHE_BYTES): Boolean =
        withContext(Dispatchers.IO) {
            runCatching {
                val cache = MusicCache.audioCache(context)
                val already = cache.getCachedBytes(url, 0, bytes)
                if (already >= bytes) return@runCatching true

                val dataSource = MusicCache.cacheDataSourceFactory(context).createDataSource()
                val dataSpec = DataSpec.Builder()
                    .setUri(Uri.parse(url))
                    .setKey(url)
                    .setPosition(0)
                    .setLength(bytes)
                    .build()
                var total = 0L
                val head = ByteArray(64)
                var headLen = 0
                try {
                    dataSource.open(dataSpec)
                    val buf = ByteArray(64_000)
                    while (total < bytes) {
                        val want = minOf(buf.size.toLong(), bytes - total).toInt()
                        val r = dataSource.read(buf, 0, want)
                        if (r == C.RESULT_END_OF_INPUT) break
                        // 记下响应前 64 字节做魔数验证（真机日志：kw 坏流返回错误页，
                        // 旧版原样写入 SimpleCache → 播放缓存命中必失败）
                        if (headLen < head.size) {
                            val copyN = minOf(r, head.size - headLen)
                            System.arraycopy(buf, 0, head, headLen, copyN)
                            headLen += copyN
                        }
                        total += r
                    }
                } finally {
                    dataSource.close()
                }
                val ok = total >= bytes * 9 / 10
                if (ok && headLen >= 8 && !com.yinyue.domain.play.AudioSniffer.isAudioHead(head.copyOf(headLen))) {
                    android.util.Log.i(
                        "YY-WARM",
                        "预缓存命中坏流（非音频容器），丢弃：${url.take(80)}",
                    )
                    runCatching { cache.removeResource(url) }
                    return@runCatching false
                }
                ok
            }.getOrDefault(false)
        }
}
