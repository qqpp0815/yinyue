package com.yinyue.player.data.cache

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * m4s 魔数校验回归（offset 修正，2026-12-20 真机日志 `not an mp4 fragment (bad magic)`）：
 *
 * ISO BMFF box 布局是 `[4字节 size][4字节 type]`，type 在 offset=4，旧实现把 offset=0
 * 的大小字段当 type，把合法 B站 m4s 全当坏文件。
 */
class VideoStoreM4sMagicTest {

    /** 构造真实 ISO BMFF box 头：[size(4)] + type(4) */
    private fun boxHead(type: String): ByteArray =
        byteArrayOf(0, 0, 0, 0x18) + type.toByteArray(Charsets.US_ASCII)

    @Test
    fun `标准ISO BMFF ftyp盒放行`() {
        assertTrue(VideoStore.acceptableM4sMagic(boxHead("ftyp")))
    }

    @Test
    fun `B站DASH styp分段盒放行`() {
        assertTrue(VideoStore.acceptableM4sMagic(boxHead("styp")))
    }

    @Test
    fun `moof与垃圾魔数照拒 并且大小字段不能冒充ftyp`() {
        assertFalse(VideoStore.acceptableM4sMagic(boxHead("moof")))
        assertFalse(VideoStore.acceptableM4sMagic(boxHead("free")))
        assertFalse(VideoStore.acceptableM4sMagic("<html>".toByteArray(Charsets.US_ASCII)))
        assertFalse(VideoStore.acceptableM4sMagic("ftyp".toByteArray(Charsets.US_ASCII)))
        assertFalse(VideoStore.acceptableM4sMagic(ByteArray(12)))
        assertFalse(VideoStore.acceptableM4sMagic(ByteArray(4)))
    }
}
