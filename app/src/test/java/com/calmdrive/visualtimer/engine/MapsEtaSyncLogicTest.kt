package com.calmdrive.visualtimer.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MapsEtaSyncLogicTest {

    @Test
    fun `initial 22 min Maps ETA sets full circle baseline and starts automatically`() {
        val initial = MapsEtaSyncLogic.SyncState(
            totalSec = 30 * 60, // previously loaded 30-min manual routine
            remainingSec = 30 * 60,
            isPaused = true,
            isMapsSynced = false,
            lastMapsEtaMinutes = null
        )

        val synced = MapsEtaSyncLogic.applyMapsEta(initial, etaMinutes = 22)

        assertEquals(22 * 60, synced.totalSec)
        assertEquals(22 * 60, synced.remainingSec)
        assertFalse(synced.isPaused)
        assertTrue(synced.isMapsSynced)
        assertEquals(22, synced.lastMapsEtaMinutes)
    }

    @Test
    fun `repeated 22 min turn notifications do not snap timer backwards`() {
        val started = MapsEtaSyncLogic.applyMapsEta(
            MapsEtaSyncLogic.SyncState(900, 900, isPaused = true, isMapsSynced = false, lastMapsEtaMinutes = null),
            etaMinutes = 22
        )

        // Simulate 25 seconds elapsing locally (22:00 -> 21:35)
        var state = started
        repeat(25) {
            state = MapsEtaSyncLogic.applyLocalTick(state)
        }
        assertEquals(22 * 60 - 25, state.remainingSec)

        // Google Maps re-posts "22 min" at the next street turn
        val afterTurnRepost = MapsEtaSyncLogic.applyMapsEta(state, etaMinutes = 22)

        // Must NOT jump back up to 22:00
        assertEquals(22 * 60 - 25, afterTurnRepost.remainingSec)
        assertEquals(22 * 60, afterTurnRepost.totalSec)
    }

    @Test
    fun `minute drop 22 to 21 preserves full trip totalSec so visual wedge shrinks`() {
        val started = MapsEtaSyncLogic.applyMapsEta(
            MapsEtaSyncLogic.SyncState(900, 900, isPaused = true, isMapsSynced = false, lastMapsEtaMinutes = null),
            etaMinutes = 22
        )

        val dropped = MapsEtaSyncLogic.applyMapsEta(started, etaMinutes = 21)

        assertEquals(22 * 60, dropped.totalSec)
        assertEquals(21 * 60, dropped.remainingSec)
        assertEquals(21, dropped.lastMapsEtaMinutes)
    }

    @Test
    fun `traffic delay expands totalSec when new ETA exceeds original trip length`() {
        val started = MapsEtaSyncLogic.applyMapsEta(
            MapsEtaSyncLogic.SyncState(900, 900, isPaused = true, isMapsSynced = false, lastMapsEtaMinutes = null),
            etaMinutes = 18
        )

        val delayed = MapsEtaSyncLogic.applyMapsEta(started, etaMinutes = 23)

        assertEquals(23 * 60, delayed.totalSec)
        assertEquals(23 * 60, delayed.remainingSec)
        assertEquals(23, delayed.lastMapsEtaMinutes)
    }

    @Test
    fun `navigation ending near arrival completes timer while mid-trip cancel pauses cleanly`() {
        val arriving = MapsEtaSyncLogic.SyncState(
            totalSec = 22 * 60,
            remainingSec = 45,
            isPaused = false,
            isMapsSynced = true,
            lastMapsEtaMinutes = 1
        )
        val afterArrive = MapsEtaSyncLogic.applyNavigationEnded(arriving)
        assertEquals(0, afterArrive.remainingSec)
        assertFalse(afterArrive.isMapsSynced)
        assertNull(afterArrive.lastMapsEtaMinutes)

        val midTrip = MapsEtaSyncLogic.SyncState(
            totalSec = 22 * 60,
            remainingSec = 10 * 60,
            isPaused = false,
            isMapsSynced = true,
            lastMapsEtaMinutes = 10
        )
        val afterCancel = MapsEtaSyncLogic.applyNavigationEnded(midTrip)
        assertEquals(10 * 60, afterCancel.remainingSec)
        assertTrue(afterCancel.isPaused)
        assertFalse(afterCancel.isMapsSynced)
    }
}
