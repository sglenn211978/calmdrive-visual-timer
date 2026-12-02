package com.calmdrive.visualtimer.service

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.RemoteViews
import android.widget.TextView
import com.calmdrive.visualtimer.data.PreferencesRepository

class MapsNotificationListenerService : NotificationListenerService() {

    companion object {
        private const val MAPS_PACKAGE = "com.google.android.apps.maps"
    }

    private lateinit var prefs: PreferencesRepository
    private var activeNavNotificationKey: String? = null

    override fun onCreate() {
        super.onCreate()
        prefs = PreferencesRepository(this)
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        MapsEtaBridge.setListenerConnected(true)
        // Scan already-active notifications so a Google Maps trip started before CalmDrive
        // is picked up immediately.
        try {
            activeNotifications?.forEach { sbn ->
                if (sbn.packageName == MAPS_PACKAGE) {
                    processMapsNotification(sbn)
                }
            }
        } catch (_: Exception) {
            // Safe fallback if system bars active notification query during boot
        }
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        MapsEtaBridge.setListenerConnected(false)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null || sbn.packageName != MAPS_PACKAGE) return
        processMapsNotification(sbn)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn == null || sbn.packageName != MAPS_PACKAGE) return
        val wasTrackedNav = sbn.key == activeNavNotificationKey
        val isOngoing = (sbn.notification.flags and Notification.FLAG_ONGOING_EVENT) != 0
        val isNavCategory = sbn.notification.category == Notification.CATEGORY_NAVIGATION

        if (wasTrackedNav || isOngoing || isNavCategory) {
            activeNavNotificationKey = null
            MapsEtaBridge.publishNavigationEnded()
            if (prefs.mapsSyncEnabled) {
                CalmDriveMediaService.instance?.timerEngine?.onMapsNavigationEnded()
            }
        }
    }

    private fun processMapsNotification(sbn: StatusBarNotification) {
        val notification = sbn.notification ?: return
        val extras = notification.extras

        val fragments = mutableListOf<String>()

        if (extras != null) {
            // Order matters: SUB_TEXT and TEXT/BIG_TEXT most frequently carry "22 min · 14 mi"
            listOf(
                Notification.EXTRA_SUB_TEXT,
                Notification.EXTRA_TEXT,
                Notification.EXTRA_BIG_TEXT,
                Notification.EXTRA_TITLE,
                Notification.EXTRA_TITLE_BIG,
                Notification.EXTRA_INFO_TEXT,
                Notification.EXTRA_SUMMARY_TEXT
            ).forEach { key ->
                extras.getCharSequence(key)?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let {
                    fragments.add(it)
                }
            }

            extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.forEach { line ->
                line?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let {
                    fragments.add(it)
                }
            }
        }

        notification.tickerText?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let {
            fragments.add(it)
        }

        val isOngoing = (notification.flags and Notification.FLAG_ONGOING_EVENT) != 0
        val isNavCategory = notification.category == Notification.CATEGORY_NAVIGATION
        val hasExitNavAction = notification.actions?.any { action ->
            val title = action.title?.toString() ?: ""
            title.contains("exit", ignoreCase = true) ||
                title.contains("stop", ignoreCase = true) ||
                title.contains("navigation", ignoreCase = true)
        } ?: false

        // First attempt parsing from standard notification extras
        var parsed = MapsEtaParser.parseNavigationEta(
            textFragments = fragments,
            isOngoing = isOngoing,
            isNavigationCategory = isNavCategory,
            hasExitNavigationAction = hasExitNavAction
        )

        // Fallback: Some Google Maps versions place the ETA ("22 min · 14 mi") exclusively inside
        // custom RemoteViews (contentView / bigContentView). Safely extract TextView strings.
        if (parsed == null && (isOngoing || isNavCategory || hasExitNavAction)) {
            val remoteTexts = extractRemoteViewsTexts(notification)
            if (remoteTexts.isNotEmpty()) {
                fragments.addAll(remoteTexts)
                parsed = MapsEtaParser.parseNavigationEta(
                    textFragments = fragments,
                    isOngoing = isOngoing,
                    isNavigationCategory = isNavCategory,
                    hasExitNavigationAction = hasExitNavAction
                )
            }
        }

        if (parsed != null) {
            activeNavNotificationKey = sbn.key
            MapsEtaBridge.publishEta(parsed.etaMinutes, parsed.matchedText)
            if (prefs.mapsSyncEnabled) {
                CalmDriveMediaService.instance?.timerEngine?.updateMapsEtaMinutes(parsed.etaMinutes)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun extractRemoteViewsTexts(notification: Notification): List<String> {
        val results = mutableListOf<String>()
        val views = mutableListOf<RemoteViews>()

        try {
            notification.bigContentView?.let { views.add(it) }
            notification.contentView?.let { views.add(it) }
            // Also try Notification.Builder.recoverBuilder for modern styled notifications
            val recovered = Notification.Builder.recoverBuilder(this, notification)
            recovered.createBigContentView()?.let { views.add(it) }
            recovered.createContentView()?.let { views.add(it) }
        } catch (_: Exception) {
            // Ignore if system refuses recovery
        }

        for (rv in views) {
            try {
                val dummyParent = FrameLayout(this)
                val inflated = rv.apply(this, dummyParent)
                collectTextViews(inflated, results)
            } catch (_: Exception) {
                // Safe guard against custom vendor RemoteViews that require Maps' own resources
            }
        }
        return results.distinct()
    }

    private fun collectTextViews(view: View?, out: MutableList<String>) {
        if (view == null) return
        if (view is TextView) {
            view.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { out.add(it) }
        } else if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                collectTextViews(view.getChildAt(i), out)
            }
        }
    }
}
