package com.yinyue.domain.play

import com.yinyue.domain.match.ClipNoiseDetector
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 剪辑词表回归（2026-11-15 用户报告《山水之间（听歌版）》1:51 漏网 131 分排第二） */
class ClipWordListTest {
    @Test
    fun `听歌版 keyword hits clip detector`() {
        assertTrue(ClipNoiseDetector.isClipOrEdit("山水之间（听歌版）"))
        assertTrue(ClipNoiseDetector.isClipOrEdit("山水之间 听歌"))
        assertTrue(ClipNoiseDetector.isClipOrEdit("山水之间（空灵鼓）"))
        assertTrue(ClipNoiseDetector.isClipOrEdit("山水之间 拼音师BGM"))
        assertTrue(ClipNoiseDetector.isClipOrEdit("BGM版"))
        assertTrue(ClipNoiseDetector.isClipOrEdit("山水之间 (纯音乐)"))
        assertFalse(ClipNoiseDetector.isClipOrEdit("山水之间"))
        assertFalse(ClipNoiseDetector.isClipOrEdit("如愿"))
    }
}
