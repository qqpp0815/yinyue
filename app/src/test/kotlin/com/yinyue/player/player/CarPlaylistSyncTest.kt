package com.yinyue.player.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CarPlaylistSyncTest {

    @Test
    fun `live playlist window stays unchanged while playing`() {
        val live = CarPlaylistSync.decideLiveWindow(
            itemCount = 5,
            requestIndex = 0,
            currentIndex = 2,
            hasCurrentUri = true,
            currentPositionMs = 321L,
        )

        assertEquals(2, live?.liveIndex)
        assertEquals(321L, live?.livePositionMs)
    }

    @Test
    fun `missing live media falls back to requested index and zero position`() {
        val live = CarPlaylistSync.decideLiveWindow(
            itemCount = 5,
            requestIndex = 3,
            currentIndex = 2,
            hasCurrentUri = false,
            currentPositionMs = 321L,
        )

        assertNull(live)
    }

    @Test
    fun `empty playlist never keeps a live window`() {
        assertNull(
            CarPlaylistSync.decideLiveWindow(
                itemCount = 0,
                requestIndex = 1,
                currentIndex = 1,
                hasCurrentUri = true,
                currentPositionMs = 321L,
            ),
        )
    }

    @Test
    fun `only unresolved placeholder is replaced with resolved media`() {
        assertTrue(CarPlaylistSync.replacePlaceholder(actualHasMedia = false, expectedHasMedia = true))
        assertFalse(CarPlaylistSync.replacePlaceholder(actualHasMedia = true, expectedHasMedia = true))
        assertFalse(CarPlaylistSync.replacePlaceholder(actualHasMedia = true, expectedHasMedia = false))
        assertFalse(CarPlaylistSync.replacePlaceholder(actualHasMedia = false, expectedHasMedia = false))
    }
}
