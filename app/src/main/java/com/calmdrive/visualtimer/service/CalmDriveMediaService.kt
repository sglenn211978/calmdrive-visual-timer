package com.calmdrive.visualtimer.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.support.v4.media.MediaBrowserCompat
import android.support.v4.media.MediaDescriptionCompat
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.core.app.NotificationCompat
import androidx.media.MediaBrowserServiceCompat
import com.calmdrive.visualtimer.CalmDriveApp
import com.calmdrive.visualtimer.MainActivity
import com.calmdrive.visualtimer.R
import com.calmdrive.visualtimer.data.PreferencesRepository
import com.calmdrive.visualtimer.engine.RenderState
import com.calmdrive.visualtimer.engine.SilentKeepAlivePlayer
import com.calmdrive.visualtimer.engine.TimerArtworkRenderer
import com.calmdrive.visualtimer.engine.TimerEngine
import com.calmdrive.visualtimer.model.NumberMode
import com.calmdrive.visualtimer.model.VisualStyle

class CalmDriveMediaService : MediaBrowserServiceCompat() {

    companion object {
        const val ACTION_SUBTRACT_1M = "com.calmdrive.visualtimer.ACTION_SUBTRACT_1M"
        const val ACTION_ADD_1M = "com.calmdrive.visualtimer.ACTION_ADD_1M"
        const val ACTION_ADD_5M = "com.calmdrive.visualtimer.ACTION_ADD_5M"
        const val ACTION_RESET = "com.calmdrive.visualtimer.ACTION_RESET"
        const val ACTION_SKIP_THEN = "com.calmdrive.visualtimer.ACTION_SKIP_THEN"

        private const val NOTIFICATION_ID = 1001
        private const val ROOT_ID = "calmdrive_root"
        private const val TAB_ROUTINES = "tab_routines"
        private const val TAB_QUICK = "tab_quick"
        private const val TAB_STYLES = "tab_styles"

        var instance: CalmDriveMediaService? = null
            private set
    }

    private lateinit var mediaSession: MediaSessionCompat
    lateinit var timerEngine: TimerEngine
        private set
    private lateinit var prefs: PreferencesRepository
    private val silentKeepAlive = SilentKeepAlivePlayer()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var isForegroundStarted = false
    private var lastPushedState: RenderState? = null
    private var lastArtworkPushAtMs: Long = 0L

    private val mapsBridgeListener: (MapsEtaBridge.MapsEtaSnapshot) -> Unit = { snapshot ->
        mainHandler.post {
            if (!prefs.mapsSyncEnabled) return@post
            if (snapshot.isNavigating && snapshot.etaMinutes != null) {
                timerEngine.updateMapsEtaMinutes(snapshot.etaMinutes)
            } else if (!snapshot.isNavigating) {
                timerEngine.onMapsNavigationEnded()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        prefs = PreferencesRepository(this)
        timerEngine = TimerEngine(this)

        val sessionActivityIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val sessionActivityPendingIntent = PendingIntent.getActivity(
            this, 0, sessionActivityIntent, PendingIntent.FLAG_IMMUTABLE
        )

        mediaSession = MediaSessionCompat(this, "CalmDriveMediaSession").apply {
            setSessionActivity(sessionActivityPendingIntent)
            setCallback(sessionCallback)
            isActive = true
        }
        sessionToken = mediaSession.sessionToken

        timerEngine.onStateChanged = { renderState ->
            updateMediaSessionAndNotification(renderState)
        }

        // Subscribe to live Google Maps ETA updates (handles trips started before or after service launch)
        MapsEtaBridge.addListener(mapsBridgeListener)

        // Start silent keep-alive audio so Android Auto immediately recognizes
        // CalmDrive as active media and persistently docks the card beside Google Maps.
        silentKeepAlive.start()
        updateMediaSessionAndNotification(timerEngine.buildCurrentState(), forceMetadataPush = true)
    }

    private val sessionCallback = object : MediaSessionCompat.Callback() {
        override fun onPlay() {
            if (timerEngine.isPaused) {
                timerEngine.togglePlayPause()
            }
            silentKeepAlive.start()
        }

        override fun onPause() {
            if (!timerEngine.isPaused) {
                timerEngine.togglePlayPause()
            }
            // Keep silentKeepAlive running so Android Auto does not drop the Coolwalk split-screen card
        }

        override fun onSkipToNext() {
            timerEngine.skipToThen()
        }

        override fun onCustomAction(action: String?, extras: Bundle?) {
            when (action) {
                ACTION_RESET -> {
                    timerEngine.resetTimer()
                    // Keep silent keep-alive active so the card stays on screen
                }
                ACTION_ADD_1M -> timerEngine.adjustTime(60)
            }
        }

        override fun onPlayFromMediaId(mediaId: String?, extras: Bundle?) {
            if (mediaId == null) return
            when {
                mediaId.startsWith("routine_") -> {
                    val id = mediaId.removePrefix("routine_")
                    val found = prefs.getRoutines().find { it.id == id }
                    if (found != null) {
                        timerEngine.startRoutine(found, announce = true, autoStart = false)
                    }
                }
                mediaId.startsWith("quick_") -> {
                    val mins = mediaId.removePrefix("quick_").toIntOrNull() ?: 5
                    timerEngine.startQuickTimer(mins, autoStart = false)
                }
                mediaId.startsWith("style_") -> {
                    val styleId = mediaId.removePrefix("style_")
                    prefs.visualStyle = VisualStyle.fromId(styleId)
                    timerEngine.notifyState()
                }
            }
        }
    }

    private fun shouldPushMetadata(state: RenderState, nowMs: Long, force: Boolean): Boolean {
        if (force) return true
        val prev = lastPushedState ?: return true

        // Always push immediately on any structural, mode, or visible label change
        if (prev.isPaused != state.isPaused ||
            prev.isMapsSynced != state.isMapsSynced ||
            prev.visualStyle != state.visualStyle ||
            prev.numberMode != state.numberMode ||
            prev.paletteTheme != state.paletteTheme ||
            prev.isFirstStep != state.isFirstStep ||
            prev.currentTitle != state.currentTitle ||
            prev.formattedTime != state.formattedTime ||
            prev.totalSec != state.totalSec ||
            (prev.remainingSec > 0 && state.remainingSec <= 0)
        ) {
            return true
        }

        // Throttle intermediate visual-wedge ticks to avoid Android Auto Binder IPC throttling
        val intervalMs = when {
            state.remainingSec <= 60 -> 2000L
            else -> 5000L
        }
        return (nowMs - lastArtworkPushAtMs) >= intervalMs
    }

    private fun updateMediaSessionAndNotification(state: RenderState, forceMetadataPush: Boolean = false) {
        val nowMs = System.currentTimeMillis()
        val pushMetadata = shouldPushMetadata(state, nowMs, forceMetadataPush)

        val titleText = when {
            state.remainingSec <= 0 -> "🎉 Arrived • ${state.currentTitle}"
            state.isMapsSynced -> {
                if (state.numberMode == NumberMode.NONE) "Google Maps 🗺️"
                else "${state.formattedTime} • Google Maps 🗺️"
            }
            state.remainingSec == state.totalSec && state.isPaused ->
                "Ready • ${state.currentTitle} ${state.currentIcon}"
            state.numberMode == NumberMode.NONE -> "${state.currentTitle} ${state.currentIcon}"
            else -> "${state.formattedTime} left • ${state.currentTitle} ${state.currentIcon}"
        }

        val subtitleText = when {
            state.remainingSec <= 0 -> "Routine Complete"
            state.isMapsSynced && !state.isPaused -> {
                if (state.isFirstStep && !state.thenTitle.isNullOrEmpty()) {
                    "Live Maps ETA • Next: ${state.thenIcon ?: "✨"} ${state.thenTitle}"
                } else {
                    "Synced with Google Maps ETA"
                }
            }
            state.remainingSec == state.totalSec && state.isPaused -> "Tap Play to begin countdown"
            state.isPaused -> "⏸ Paused (Tap Play to resume)"
            state.isFirstStep && !state.thenTitle.isNullOrEmpty() ->
                "Next: ${state.thenIcon ?: "✨"} ${state.thenTitle} (${timerEngine.activeRoutine.thenMins}m)"
            !state.isFirstStep -> "Step 2 of 2 • Doing great!"
            else -> "Visual Timer Active"
        }

        // 1 & 2. Push fresh immutable 512x512 Bitmap + Metadata (throttled for Android Auto IPC stability)
        if (pushMetadata) {
            val artwork = TimerArtworkRenderer.render(state)
            // Setting METADATA_KEY_DURATION to -1L marks this as a live non-seekable stream,
            // which eliminates Android Auto's Material UI squiggly track seekbar.
            val metadata = MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, titleText)
                .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, subtitleText)
                .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, "CalmDrive")
                .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, -1L)
                .putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, artwork)
                .build()
            mediaSession.setMetadata(metadata)
            lastArtworkPushAtMs = nowMs
        }

        // 3. Update PlaybackStateCompat when play/pause state or initial push changes
        val playbackChanged = lastPushedState == null || lastPushedState?.isPaused != state.isPaused
        if (pushMetadata || playbackChanged) {
            val playbackStateVal = if (state.isPaused) {
                PlaybackStateCompat.STATE_PAUSED
            } else {
                PlaybackStateCompat.STATE_PLAYING
            }

            // Exactly 3 intuitive car controls: [ ↺ Reset ] [ ▶ Play / ⏸ Pause ] [ +1m ]
            val stateBuilder = PlaybackStateCompat.Builder()
                .setActions(
                    PlaybackStateCompat.ACTION_PLAY or
                    PlaybackStateCompat.ACTION_PAUSE or
                    PlaybackStateCompat.ACTION_PLAY_PAUSE
                )
                .setState(
                    playbackStateVal,
                    PlaybackStateCompat.PLAYBACK_POSITION_UNKNOWN,
                    if (state.isPaused) 0f else 1f
                )
                .addCustomAction(
                    PlaybackStateCompat.CustomAction.Builder(
                        ACTION_RESET,
                        getString(R.string.action_reset),
                        R.drawable.ic_reset
                    ).build()
                )
                .addCustomAction(
                    PlaybackStateCompat.CustomAction.Builder(
                        ACTION_ADD_1M,
                        getString(R.string.action_plus_1m),
                        R.drawable.ic_plus_1m
                    ).build()
                )

            mediaSession.setPlaybackState(stateBuilder.build())
        }

        // 4. Start foreground once; update notification only when metadata/state actually pushed
        if (!isForegroundStarted) {
            val notification = buildForegroundNotification(titleText, subtitleText)
            startForeground(NOTIFICATION_ID, notification)
            isForegroundStarted = true
        } else if (pushMetadata || playbackChanged) {
            val notification = buildForegroundNotification(titleText, subtitleText)
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIFICATION_ID, notification)
        }

        if (pushMetadata) {
            lastPushedState = state
        }
    }

    private fun buildForegroundNotification(title: String, subtitle: String): Notification {
        val launchIntent = Intent(this, MainActivity::class.java)
        val contentPendingIntent = PendingIntent.getActivity(
            this, 0, launchIntent, PendingIntent.FLAG_IMMUTABLE
        )

        val playPauseAction = if (timerEngine.isPaused) {
            NotificationCompat.Action(
                android.R.drawable.ic_media_play, "Play",
                androidx.media.session.MediaButtonReceiver.buildMediaButtonPendingIntent(
                    this, PlaybackStateCompat.ACTION_PLAY
                )
            )
        } else {
            NotificationCompat.Action(
                android.R.drawable.ic_media_pause, "Pause",
                androidx.media.session.MediaButtonReceiver.buildMediaButtonPendingIntent(
                    this, PlaybackStateCompat.ACTION_PAUSE
                )
            )
        }

        return NotificationCompat.Builder(this, CalmDriveApp.NOTIFICATION_CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setSmallIcon(R.drawable.ic_timer)
            .setContentIntent(contentPendingIntent)
            .addAction(playPauseAction)
            .setStyle(
                androidx.media.app.NotificationCompat.MediaStyle()
                    .setMediaSession(mediaSession.sessionToken)
                    .setShowActionsInCompactView(0)
            )
            .setOngoing(!timerEngine.isPaused || timerEngine.isMapsSynced)
            .setOnlyAlertOnce(true)
            .build()
    }

    // MediaBrowserService Tree for car screen drawer (browse routines & quick timers)
    override fun onGetRoot(
        clientPackageName: String,
        clientUid: Int,
        rootHints: Bundle?
    ): BrowserRoot {
        return BrowserRoot(ROOT_ID, null)
    }

    override fun onLoadChildren(
        parentId: String,
        result: Result<MutableList<MediaBrowserCompat.MediaItem>>
    ) {
        val items = mutableListOf<MediaBrowserCompat.MediaItem>()
        when (parentId) {
            ROOT_ID -> {
                items.add(createBrowseFolder(TAB_ROUTINES, "Saved Routines", "First → Then car schedules"))
                items.add(createBrowseFolder(TAB_QUICK, "Quick Timers", "Fixed 2m to 30m countdowns"))
                items.add(createBrowseFolder(TAB_STYLES, "Visual Style", "Disc, Journey Path, Blocks"))
            }
            TAB_ROUTINES -> {
                prefs.getRoutines().forEach { r ->
                    val desc = if (!r.thenTitle.isNullOrEmpty()) {
                        "Then: ${r.thenIcon ?: ""} ${r.thenTitle} (${r.thenMins}m)"
                    } else "Single timer"
                    items.add(createPlayableItem("routine_${r.id}", "${r.firstIcon} ${r.firstTitle} (${r.firstMins}m)", desc))
                }
            }
            TAB_QUICK -> {
                listOf(2, 5, 10, 15, 20, 30).forEach { mins ->
                    items.add(createPlayableItem("quick_$mins", "⏱️ $mins Minute Timer", "Quick countdown"))
                }
            }
            TAB_STYLES -> {
                VisualStyle.entries.forEach { style ->
                    val isCurrent = if (prefs.visualStyle == style) " (Active)" else ""
                    items.add(createPlayableItem("style_${style.id}", "${style.icon} ${style.title}$isCurrent", "Switch graphic"))
                }
            }
        }
        result.sendResult(items)
    }

    private fun createBrowseFolder(id: String, title: String, subtitle: String): MediaBrowserCompat.MediaItem {
        val desc = MediaDescriptionCompat.Builder()
            .setMediaId(id)
            .setTitle(title)
            .setSubtitle(subtitle)
            .build()
        return MediaBrowserCompat.MediaItem(desc, MediaBrowserCompat.MediaItem.FLAG_BROWSABLE)
    }

    private fun createPlayableItem(id: String, title: String, subtitle: String): MediaBrowserCompat.MediaItem {
        val desc = MediaDescriptionCompat.Builder()
            .setMediaId(id)
            .setTitle(title)
            .setSubtitle(subtitle)
            .build()
        return MediaBrowserCompat.MediaItem(desc, MediaBrowserCompat.MediaItem.FLAG_PLAYABLE)
    }

    override fun onDestroy() {
        super.onDestroy()
        MapsEtaBridge.removeListener(mapsBridgeListener)
        silentKeepAlive.release()
        timerEngine.release()
        mediaSession.release()
        instance = null
    }
}
