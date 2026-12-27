package com.yinyue.player.data.source.wy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 网易云 eapi 搜索被限频（`code=405 操作频繁`）时的网页版 cloudsearch 回退解析
 * （2026-12-21 模拟器实锤：全库 106 首歌 0 条 wy 链接，压力测试平台覆盖缺 wy）。
 */
class WyWebSearchFallbackParseTest {

    @Test
    fun `网页版 cloudsearch 响应解析为 song与歌手与时长与封面`() {
        val body = """
            {"code":200,"result":{"songCount":71,"songs":[
              {"id":280922,"name":"相见恨晚","dt":254760,
               "ar":[{"id":1,"name":"彭佳慧"}],
               "al":{"id":9,"name":"敲敲我的头","picUrl":"https://p1.music.126.net/a.jpg"}},
              {"id":1901371647,"name":"孤勇者","dt":256000,
               "ar":[{"id":2,"name":"陈奕迅"}],
               "al":{"id":10,"name":"孤勇者"}}
            ]}}
        """.trimIndent()
        val tracks = WyProvider.parseWebSearch(body)
        assertEquals(2, tracks.size)
        val first = tracks.first()
        assertEquals("wy", first.platform)
        assertEquals("280922", first.remoteTrackId)
        assertEquals("相见恨晚", first.songName)
        assertEquals("彭佳慧", first.artistName)
        assertEquals(254_760L, first.durationMs)
        assertEquals("敲敲我的头", first.albumName)
        assertNotNull(first.coverUrl)
        assertTrue(first.qualitys.isNotEmpty())
        assertEquals("1901371647", tracks[1].remoteTrackId)
    }

    @Test
    fun `风控或非 JSON 响应不得抛异常 返回空集合走失败隔离`() {
        assertTrue(WyProvider.parseWebSearch("""{"code":405,"message":"操作频繁，请稍候再试"}""").isEmpty())
        assertTrue(WyProvider.parseWebSearch("not json").isEmpty())
        assertTrue(WyProvider.parseWebSearch("").isEmpty())
    }
}
