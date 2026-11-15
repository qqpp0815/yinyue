package com.yinyue.domain.match

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NonStandardPenaltyTest {
    @Test
    fun `english version markers hit penalty`() {
        assertTrue(PriorityScorer.nonStandardPenalty("Song (DJ Version)") > 0)
        assertTrue(PriorityScorer.nonStandardPenalty("Song Remix") > 0)
        assertTrue(PriorityScorer.nonStandardPenalty("Song (Live)") > 0)
        assertTrue(PriorityScorer.nonStandardPenalty("Song (Radio Edit)") > 0)
    }

    @Test
    fun `chinese version markers hit penalty`() {
        assertTrue(PriorityScorer.nonStandardPenalty("Song DJ\u7248") > 0)
        assertTrue(PriorityScorer.nonStandardPenalty("Song \u526a\u8f91\u7248") > 0)
        assertTrue(PriorityScorer.nonStandardPenalty("Song \u73b0\u573a\u7248") > 0)
        assertTrue(PriorityScorer.nonStandardPenalty("Song \u7eaf\u4eab") > 0)
        assertTrue(PriorityScorer.nonStandardPenalty("Song MIX\u7248") > 0)
    }

    @Test
    fun `case insensitive english markers hit penalty`() {
        assertTrue(PriorityScorer.nonStandardPenalty("Song DJ VERSION") > 0)
        assertTrue(PriorityScorer.nonStandardPenalty("Song REMIX") > 0)
    }

    @Test
    fun `original song names have no penalty`() {
        assertEquals(0, PriorityScorer.nonStandardPenalty("Song"))
        assertEquals(0, PriorityScorer.nonStandardPenalty("Song (Album Version)"))
        assertEquals(0, PriorityScorer.nonStandardPenalty(""))
    }

    @Test
    fun `word boundaries do not hit similar english words`() {
        assertEquals(0, PriorityScorer.nonStandardPenalty("Discover"))
        assertEquals(0, PriorityScorer.nonStandardPenalty("Lively Heart"))
        assertEquals(0, PriorityScorer.nonStandardPenalty("Deliverance"))
    }

    @Test
    fun `penalty demotes non-standard originals below clean originals but above covers`() {
        val clean = PriorityScorer.score(4, PriorityScorer.ORIGINAL, "kw", songName = "Song")
        val dj = PriorityScorer.score(4, PriorityScorer.ORIGINAL, "kw", songName = "Song (DJ Version)")
        val cover = PriorityScorer.score(4, PriorityScorer.COVER, "kw", songName = "Song")
        assertEquals(141, clean)
        assertEquals(61, dj)
        assertTrue(dj < clean)
        assertTrue(dj < PriorityScorer.score(2, PriorityScorer.ORIGINAL, "kw", songName = "Song"))
        assertTrue(dj > cover)
    }
}
