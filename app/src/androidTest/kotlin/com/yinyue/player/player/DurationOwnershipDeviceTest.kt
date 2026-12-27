package com.yinyue.player.player

import android.content.Context
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.yinyue.player.player.cache.MusicCache
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream

/**
 * 时长身份守卫的设备级集成回归（第 2/3 轮冒烟疑点3/疑点4 两轮实锤）：
 *
 * playUrl 走 replaceMediaItem 无缝替换——请求落定到新源就绪之间 c.duration 仍暴露
 * **上一曲 timeline 的时长**；且 PLAYLIST_CHANGED 过渡会立即把 currentUrl 翻到新项，
 * 第 2 轮的"过渡确认"守卫在该窗口形同虚设（第 3 轮实锤：进度条 max 钉死上一曲
 * 244512ms，切歌后 95% 点击恒落 232227ms）。
 *
 * 本测试在真实 Media3 时间线（app 真实 MvAwareSourceFactory+CacheDataSource 装配链，
 * 本地 WAV 无网络依赖）上以与 PlayerController 逐位一致的守卫接线复演——
 * pendingItemUrl + pendingOldDurationMs 于请求时同步写入、confirmedUrl 由真实
 * onMediaItemTransition 事件确认、时长读取统一经 acceptedDurationMs 四参口径。
 * 断言：换曲请求落定后、新曲时长到达前，守卫后的时长绝不携带上一曲流时长
 * **（即使过渡事件已早触发）**；新曲就位后必须接受新曲自己的时长。
 * （不经过 PlaybackService：车机队列同步会按 PlaybackQueue 重建 delegate 时间线，
 * 裸播放的 item 会被占位化覆盖，属队列同步的职责而非本守卫的。）
 */
@RunWith(AndroidJUnit4::class)
class DurationOwnershipDeviceTest {

    private fun onMain(block: () -> Unit) {
        InstrumentationRegistry.getInstrumentation().runOnMainSync(block)
    }

    /** 与 BlankPlaceholderMediaSourceInstrumentedTest 同款播放器装配（真实缓存工厂链） */
    private fun newPlayer(context: Context): ExoPlayer {
        val cacheFactory = MusicCache.cacheDataSourceFactory(context)
        return ExoPlayer.Builder(context)
            .setMediaSourceFactory(
                MvAwareSourceFactory(
                    DefaultMediaSourceFactory(cacheFactory),
                    cacheFactory,
                ),
            )
            .build()
    }

    /** 生成 16bit 单声道 PCM 静音 WAV（时长 = 数据字节数/字节率，ExoPlayer 头解析即知） */
    private fun writeSilentWav(file: File, seconds: Int, sampleRate: Int = 8_000) {
        val samples = seconds * sampleRate
        val dataSize = samples * 2
        DataOutputStream(BufferedOutputStream(FileOutputStream(file))).use { out ->
            out.writeBytes("RIFF")
            out.writeIntLe(36 + dataSize)
            out.writeBytes("WAVE")
            out.writeBytes("fmt ")
            out.writeIntLe(16)
            out.writeShortLe(1) // PCM
            out.writeShortLe(1) // mono
            out.writeIntLe(sampleRate)
            out.writeIntLe(sampleRate * 2) // byte rate
            out.writeShortLe(2) // block align
            out.writeShortLe(16) // bits
            out.writeBytes("data")
            out.writeIntLe(dataSize)
            repeat(samples) { out.writeShortLe(0) }
        }
    }

    private fun DataOutputStream.writeIntLe(v: Int) {
        write(v and 0xFF); write((v shr 8) and 0xFF); write((v shr 16) and 0xFF); write((v shr 24) and 0xFF)
    }

    private fun DataOutputStream.writeShortLe(v: Int) {
        write(v and 0xFF); write((v shr 8) and 0xFF)
    }

    /** A 曲 30s（测试窗内不自然 ENDED），B 曲 8s */
    @Test
    fun 换曲无缝替换窗内守卫拒绝上一曲时长且确认后接受新时长() {
        val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
        val fileA = File(context.cacheDir, "dur_guard_a_30s.wav")
        val fileB = File(context.cacheDir, "dur_guard_b_8s.wav")
        writeSilentWav(fileA, 30)
        writeSilentWav(fileB, 8)
        val uriA = android.net.Uri.fromFile(fileA).toString()
        val uriB = android.net.Uri.fromFile(fileB).toString()

        // 与 PlayerController 逐位一致的守卫接线：
        // pendingItemUrl/pendingOldDurationMs 请求时同步写入（caller 线程快照）；
        // confirmedUrl 由 onMediaItemTransition 事件确认；时长读取统一经 acceptedDurationMs 四参口径。
        var pendingItemUrl: String? = null
        var pendingOldDurationMs = 0L
        var confirmedUrl: String? = null
        val player = newPlayer(context)
        onMain {
            player.addListener(object : Player.Listener {
                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    confirmedUrl = mediaItem?.localConfiguration?.uri?.toString()
                }
            })
            player.playWhenReady = true
        }

        // ── 起播 A 曲：守卫放行正常口径（就位后必须报告 A 自己的时长）──
        val durA = 30_000L
        onMain {
            // playUrl 同款快照：同 URL 重播不设窗；否则快照当前已接受时长
            pendingOldDurationMs = if (confirmedUrl == uriA) DURATION_NO_WINDOW
            else (if (player.duration > 0) player.duration else 0L)
            pendingItemUrl = uriA
            player.setMediaItem(MediaItem.fromUri(uriA))
            player.prepare()
            player.play()
        }
        var rawA = -1L
        assertTrue(
            "A 曲必须在 20s 内 READY（真实缓存工厂链 + 本地 WAV）",
            waitFor(20_000) {
                onMain {
                    if (player.playbackState == Player.STATE_READY) rawA = player.duration
                }
                rawA in (durA - 2_000)..(durA + 2_000)
            },
        )
        assertEquals("过渡确认信号必须指向 A", uriA, confirmedUrl)
        onMain {
            val guarded = acceptedDurationMs(pendingItemUrl, confirmedUrl, pendingOldDurationMs, player.duration)
            assertTrue("正常播放期守卫必须接受当前流时长（raw=$rawA guarded=$guarded）", guarded in (durA - 2_000)..(durA + 2_000))
        }

        // ── 换 B 曲：pendingItemUrl/pendingOldDurationMs 先于任何时长读取更新（playUrl 同款）──
        onMain {
            pendingOldDurationMs = if (confirmedUrl == uriB) DURATION_NO_WINDOW
            else (if (player.duration > 0) player.duration else 0L) // 快照 = A 的 30000
            pendingItemUrl = uriB
            player.replaceMediaItem(player.currentMediaItemIndex, MediaItem.Builder().setUri(uriB).build())
            player.prepare()
            player.play()
        }

        // 替换窗全程（PLAYLIST_CHANGED 过渡可能已早触发 confirmedUrl==B）：守卫后的时长
        // 绝不允许是 A 曲的流时长（±200ms），直到 B 曲新时长到达并被守卫接受。
        var sawFreshBDuration = false
        var staleRawSamples = 0
        val t0 = System.currentTimeMillis()
        while (System.currentTimeMillis() - t0 < 15_000 && !sawFreshBDuration) {
            onMain {
                val raw = player.duration
                val guarded = acceptedDurationMs(pendingItemUrl, confirmedUrl, pendingOldDurationMs, raw)
                assertTrue(
                    "换曲替换窗内守卫后时长=$guarded 不得携带上一曲 A 的流时长（±200ms）" +
                        "（raw=$raw pending=${pendingItemUrl?.takeLast(20)} confirmed=${confirmedUrl?.takeLast(20)}）",
                    guarded !in (durA - 200)..(durA + 200),
                )
                // 机制取证（不硬断言：本地文件替换窗可短于采样粒度）：raw 是否出现过上一曲时长
                if (raw in (durA - 200)..(durA + 200)) staleRawSamples++
                if (guarded in 6_000..10_000) sawFreshBDuration = true
            }
            Thread.sleep(20)
        }
        assertTrue("必须观察到 B 曲新时长被守卫接受（0/旧 → B_dur）", sawFreshBDuration)
        assertEquals("过渡确认信号必须指向 B", uriB, confirmedUrl)
        android.util.Log.i("YY-DEBUG", "DurationOwnershipDeviceTest: 替换窗内 raw 携带上一曲时长的采样数=$staleRawSamples")

        onMain { player.release() }
    }

    /** 本地 WAV 可播放性隔离探测（真实缓存工厂链；守卫测试的前置事实） */
    @Test
    fun 裸播放器本地WAV可READY隔离探测() {
        val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
        val fileA = File(context.cacheDir, "dur_guard_a_30s.wav")
        writeSilentWav(fileA, 30)
        android.util.Log.i("YY-DEBUG", "WAV probe: exists=${fileA.exists()} len=${fileA.length()} uri=${android.net.Uri.fromFile(fileA)}")
        val player = newPlayer(context) // 探测缓存工厂链
        var err: String? = null
        onMain {
            player.addListener(object : Player.Listener {
                override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                    err = error.errorCodeName + " " + error.message
                }
            })
            player.setMediaItem(MediaItem.fromUri(android.net.Uri.fromFile(fileA)))
            player.prepare()
            player.playWhenReady = true
        }
        var probeState = -1
        var probeDur = -1L
        val ok = waitFor(10_000) {
            onMain {
                probeState = player.playbackState
                probeDur = if (player.playbackState == Player.STATE_READY) player.duration else -1L
            }
            probeState == Player.STATE_READY
        }
        android.util.Log.i("YY-DEBUG", "WAV probe: ready=$ok state=$probeState dur=$probeDur err=$err")
        assertTrue("裸播放器必须能播本地 WAV（ready=$ok err=$err）", ok)
        onMain { player.release() }
    }

    private fun waitFor(timeoutMs: Long, cond: () -> Boolean): Boolean {
        val t0 = System.currentTimeMillis()
        while (System.currentTimeMillis() - t0 < timeoutMs) {
            if (cond()) return true
            Thread.sleep(50)
        }
        return cond()
    }
}
