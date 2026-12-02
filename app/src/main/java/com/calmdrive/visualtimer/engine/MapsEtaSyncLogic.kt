package com.calmdrive.visualtimer.engine

/**
 * Pure Kotlin state-transition logic for syncing a live countdown timer
 * to Google Maps minute-resolution ETA updates without jitter or backward jumps.
 */
object MapsEtaSyncLogic {

    data class SyncState(
        val totalSec: Int,
        val remainingSec: Int,
        val isPaused: Boolean,
        val isMapsSynced: Boolean,
        val lastMapsEtaMinutes: Int?
    )

    /**
     * Applies an incoming Google Maps ETA (in whole minutes) to the current timer state.
     *
     * Rules:
     * 1. First ETA of a trip (`!isMapsSynced` or `lastMapsEtaMinutes == null`):
     *    Sets a full-circle baseline (`totalSec = etaMinutes * 60`, `remainingSec = etaMinutes * 60`)
     *    and auto-starts (`isPaused = false`) so the visual timer immediately mirrors Google Maps.
     * 2. Same minute re-posted at a turn (`etaMinutes == lastMapsEtaMinutes`):
     *    Does NOT snap `remainingSec` back up to `etaMinutes * 60` (prevents annoying bounce).
     *    Only gently holds at `(etaMinutes - 1) * 60 + 5` if the local 1s ticker drifted below
     *    the minute floor while Maps still reports `etaMinutes`.
     * 3. ETA decreased (`etaMinutes < lastMapsEtaMinutes`, normal minute tick or faster route):
     *    Updates `lastMapsEtaMinutes` and keeps `remainingSec` smoothly aligned with `etaMinutes * 60`
     *    while preserving `totalSec` so the visual wedge continues shrinking.
     * 4. ETA increased (`etaMinutes > lastMapsEtaMinutes`, traffic delay or detour):
     *    Updates `remainingSec = etaMinutes * 60` and expands `totalSec` if needed so progress never exceeds 100%.
     */
    fun applyMapsEta(current: SyncState, etaMinutes: Int): SyncState {
        if (etaMinutes <= 0) return current
        val mapsEtaSec = etaMinutes * 60

        // 1. Start of a new Google Maps synced trip -> full 100% visual circle
        if (!current.isMapsSynced || current.lastMapsEtaMinutes == null) {
            return SyncState(
                totalSec = mapsEtaSec,
                remainingSec = mapsEtaSec,
                isPaused = false,
                isMapsSynced = true,
                lastMapsEtaMinutes = etaMinutes
            )
        }

        val prevMinutes = current.lastMapsEtaMinutes

        // 2. Repeated same-minute notification (e.g. turn-by-turn update still showing "22 min")
        if (etaMinutes == prevMinutes) {
            val floorSec = ((etaMinutes - 1) * 60 + 5).coerceAtLeast(5)
            val adjustedRemaining = when {
                current.remainingSec < floorSec -> floorSec
                current.remainingSec > mapsEtaSec -> mapsEtaSec
                else -> current.remainingSec
            }
            return current.copy(
                remainingSec = adjustedRemaining,
                totalSec = current.totalSec.coerceAtLeast(adjustedRemaining),
                isPaused = false,
                isMapsSynced = true
            )
        }

        // 3. ETA dropped (22 -> 21, or faster route 22 -> 17)
        if (etaMinutes < prevMinutes) {
            val newRemaining = mapsEtaSec
            return current.copy(
                remainingSec = newRemaining,
                totalSec = current.totalSec.coerceAtLeast(newRemaining),
                isPaused = false,
                isMapsSynced = true,
                lastMapsEtaMinutes = etaMinutes
            )
        }

        // 4. ETA increased (traffic delay / reroute, e.g. 18 -> 23)
        val newRemaining = mapsEtaSec
        val newTotal = current.totalSec.coerceAtLeast(newRemaining)
        return current.copy(
            totalSec = newTotal,
            remainingSec = newRemaining,
            isPaused = false,
            isMapsSynced = true,
            lastMapsEtaMinutes = etaMinutes
        )
    }

    /**
     * Handles a 1-second local tick. Always counts down smoothly (never stalls
     * if Google Maps pauses updates on a long highway or in simulated test mode),
     * while [applyMapsEta] keeps it anchored to live Google Maps minute updates.
     */
    fun applyLocalTick(current: SyncState): SyncState {
        if (current.isPaused || current.remainingSec <= 0) return current
        val nextSec = (current.remainingSec - 1).coerceAtLeast(0)
        return current.copy(remainingSec = nextSec)
    }

    /**
     * Handles Google Maps navigation notification removal (arrival or manual cancel).
     */
    fun applyNavigationEnded(current: SyncState): SyncState {
        if (!current.isMapsSynced) return current
        return if (current.remainingSec <= 120) {
            // Arrived at destination!
            current.copy(
                remainingSec = 0,
                isPaused = true,
                isMapsSynced = false,
                lastMapsEtaMinutes = null
            )
        } else {
            // Cancelled mid-trip -> pause cleanly without false celebration
            current.copy(
                isPaused = true,
                isMapsSynced = false,
                lastMapsEtaMinutes = null
            )
        }
    }
}
