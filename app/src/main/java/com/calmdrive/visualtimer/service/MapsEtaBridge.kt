package com.calmdrive.visualtimer.service

import java.util.concurrent.CopyOnWriteArraySet

/**
 * In-memory live bridge connecting [MapsNotificationListenerService] to
 * [CalmDriveMediaService], [com.calmdrive.visualtimer.engine.TimerEngine], and [com.calmdrive.visualtimer.MainActivity].
 *
 * Caching the latest snapshot ensures that if Google Maps starts navigating before
 * CalmDriveMediaService spins up, the live ETA (e.g. 22 min) is immediately picked up.
 */
object MapsEtaBridge {

    data class MapsEtaSnapshot(
        val etaMinutes: Int?,
        val isNavigating: Boolean,
        val rawText: String?,
        val updatedAtMs: Long = System.currentTimeMillis()
    )

    @Volatile
    var isListenerConnected: Boolean = false
        private set

    @Volatile
    var currentSnapshot: MapsEtaSnapshot = MapsEtaSnapshot(
        etaMinutes = null,
        isNavigating = false,
        rawText = null
    )
        private set

    private val etaListeners = CopyOnWriteArraySet<(MapsEtaSnapshot) -> Unit>()

    fun setListenerConnected(connected: Boolean) {
        isListenerConnected = connected
    }

    fun publishEta(etaMinutes: Int, rawText: String) {
        val snapshot = MapsEtaSnapshot(
            etaMinutes = etaMinutes,
            isNavigating = true,
            rawText = rawText,
            updatedAtMs = System.currentTimeMillis()
        )
        currentSnapshot = snapshot
        etaListeners.forEach { it.invoke(snapshot) }
    }

    fun publishNavigationEnded() {
        val snapshot = MapsEtaSnapshot(
            etaMinutes = null,
            isNavigating = false,
            rawText = null,
            updatedAtMs = System.currentTimeMillis()
        )
        currentSnapshot = snapshot
        etaListeners.forEach { it.invoke(snapshot) }
    }

    fun addListener(listener: (MapsEtaSnapshot) -> Unit) {
        etaListeners.add(listener)
    }

    fun removeListener(listener: (MapsEtaSnapshot) -> Unit) {
        etaListeners.remove(listener)
    }
}
