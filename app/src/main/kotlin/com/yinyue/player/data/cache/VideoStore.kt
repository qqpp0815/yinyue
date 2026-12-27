package com.yinyue.player.data.cache

import android.content.Context
import com.yinyue.player.data.db.AppDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * video_store（Task 19）：B站 audio.m4s / video.m4s 按实体分目录落盘；
 * 找到即下载（解析成功立即落盘）；LRU + 收藏保护（复用 CacheEvictorLogic）+ 双 store 联动清理。
 */
object VideoStore {

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .callTimeout(120, TimeUnit.SECONDS) // 总超时上限，防止流式挂死
        .build()

    fun rootDir(context: Context): File = File(context.filesDir, "video_store")

    fun entityDir(context: Context, musicId: Long): File = File(rootDir(context), musicId.toString())

    fun audioPath(context: Context, musicId: Long): File = File(entityDir(context, musicId), "audio.m4s")

    fun videoPath(context: Context, musicId: Long): File = File(entityDir(context, musicId), "video.m4s")

    /** 元信息文件名（记录这条缓存是哪首歌，供下载管理显示友好名字） */
    private const val META_FILE = "meta.txt"

    /**
     * 写入元信息（歌名 - 歌手）。目录名仍是数字 key（LRU 淘汰按目录名解析，
     * 不能改名），但把人类可读的名字落到 meta.txt，下载管理据此显示。
     */
    fun writeMeta(context: Context, key: Long, displayName: String) {
        runCatching {
            val dir = entityDir(context, key)
            dir.mkdirs()
            File(dir, META_FILE).writeText(displayName)
        }
    }

    /** 读取元信息；没有则返回 null */
    fun readMeta(context: Context, dir: File): String? =
        runCatching { File(dir, META_FILE).takeIf { it.exists() }?.readText()?.trim()?.ifBlank { null } }.getOrNull()
    /** 下载到指定文件（覆盖写） */
    suspend fun download(url: String, target: File): File? = withContext(Dispatchers.IO) {
        runCatching {
            target.parentFile?.mkdirs()
            val tmp = File(target.absolutePath + ".tmp")
            var written = 0L
            client.newCall(
                Request.Builder().url(url)
                    .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64)")
                    .header("Referer", "https://www.bilibili.com/") // B站 CDN 防盗链
                    .header("Origin", "https://www.bilibili.com")
                    .build(),
            )
                .execute()
                .use { resp ->
                    if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
                    val contentLength = resp.header("Content-Length")?.toLongOrNull()
                    resp.body?.byteStream()?.use { input ->
                        tmp.outputStream().use { output -> written += input.copyTo(output, 64 * 1024) }
                    } ?: throw IllegalStateException("empty body")
                    // 完整性校验（2026-11-15：B站 CDN 会提前断流，部分下载被标 ok——
                    // 坏 m4s 进缓存后 fMP4 extractor 读到垃圾 box，播放卡 00:00/行为异常）：
                    // ① 服务器给了 Content-Length 时字节数必须一致；② m4s 必须以 ftyp 开头
                    if (contentLength != null && written != contentLength) {
                        throw IllegalStateException("incomplete $written/$contentLength")
                    }
                    val head = ByteArray(12)
                    val read = tmp.inputStream().use { it.read(head) }
                    val actualHead = head.copyOf(read.coerceAtLeast(0))
                    if (!acceptableM4sMagic(actualHead)) {
                        val hex = actualHead.joinToString("") { "%02x".format(it) }
                        throw IllegalStateException("not an mp4 fragment (bad magic: $hex)")
                    }
                }
            if (target.exists()) target.delete()
            tmp.renameTo(target)
            android.util.Log.i("YY-DL", "ok ${target.length()}B -> ${target.name}")
            target
        }.onFailure {
            // 不再静默：失败原因必须可见（此前 getOrNull 吞掉了 HTTP 码 / IO 异常）；
            // 坏 tmp 必须删除，否则残留文件会被 localAudio 当成可用缓存
            runCatching { File(target.absolutePath + ".tmp").delete() }
            android.util.Log.w("YY-DL", "failed url=${url.take(140)} err=${it::class.java.simpleName}: ${it.message}")
        }.getOrNull()
    }

    fun totalSizeBytes(context: Context): Long =
        rootDir(context).walkBottomUp().filter { it.isFile }.sumOf { it.length() }

    fun dirSize(dir: File): Long = dir.walkBottomUp().filter { it.isFile }.sumOf { it.length() }

    /** 目录级 LRU（按 lastModified 最旧优先）；收藏实体受保护 */
    suspend fun evictIfNeeded(context: Context, quotaBytes: Long, protectedMusicIds: Set<Long>): List<Long> = withContext(Dispatchers.IO) {
        val root = rootDir(context)
        if (!root.exists()) return@withContext emptyList()
        val dirs = root.listFiles { f -> f.isDirectory } ?: return@withContext emptyList()
        val spans = dirs.map {
            CacheEvictorLogic.SpanInfo(it.name, dirSize(it), it.lastModified())
        }.sortedBy { it.lastTouchOrder }
        val protectedKeys = protectedMusicIds.map { it.toString() }.toSet()
        val toEvict = CacheEvictorLogic.planEvictions(spans, protectedKeys, quotaBytes)
        toEvict.mapNotNull { key ->
            val id = key.toLongOrNull() ?: return@mapNotNull null
            entityDir(context, id).deleteRecursively()
            id
        }
    }

    /** 按实体清理（双 store 联动：video_store 目录 + audio_store 缓存键） */
    suspend fun clearEntity(context: Context, musicId: Long) {
        entityDir(context, musicId).deleteRecursively()
        com.yinyue.player.player.cache.MusicCache.clearEntityKeys(musicId)
    }

    fun clearAll(context: Context) {
        rootDir(context).deleteRecursively()
    }

    /**
     * m4s 文件魔数校验：ISO BMFF box = [4字节 size][4字节 type]，因此类型在 offset=4。
     * B站 DASH 常见定长文件以 ftyp 开头、纯媒体分段以 styp 开头；两者都合法。
     * 旧实现误把 offset=0 的 4 字节当 type（实际是 size 字节），导致合法 m4s 全被判
     * 坏文件（真机日志 `not an mp4 fragment (bad magic)`）。
     */
    internal fun acceptableM4sMagic(head: ByteArray): Boolean {
        if (head.size < 8) return false
        val type = String(head, 4, 4, Charsets.US_ASCII)
        return type == "ftyp" || type == "styp"
    }

    /** 本地缓存 m4s 有效性（MvSourceStore 复用同一口径，避免两处校验漂移） */
    internal fun isValidM4sFile(file: File): Boolean = runCatching {
        if (!file.exists() || file.length() < 64) return@runCatching false
        val head = ByteArray(12)
        val n = file.inputStream().use { it.read(head) }
        acceptableM4sMagic(head.copyOf(n.coerceAtLeast(0)))
    }.getOrDefault(false)
}
