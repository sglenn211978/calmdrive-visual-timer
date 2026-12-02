package com.calmdrive.visualtimer.engine

import android.content.Context
import com.calmdrive.visualtimer.data.PreferencesRepository
import com.calmdrive.visualtimer.model.DEFAULT_ROUTINES
import com.calmdrive.visualtimer.model.NumberMode
import com.calmdrive.visualtimer.model.Routine
import com.calmdrive.visualtimer.service.MapsEtaBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.ceil

class TimerEngine(private val context: Context) {

    private val prefs = PreferencesRepository(context)
    private val spokenEngine = SpokenAlertEngine(context)
    private val scope = CoroutineScope(Dispatchers.Main)
    private var tickerJob: Job? = null

    var activeRoutine: Routine = prefs.getRoutines().find { it.id == prefs.activeRoutineId }
        ?: DEFAULT_ROUTINES.first()
        private set

    var isFirstStep = true
        private set

    var totalSec: Int = activeRoutine.firstMins * 60
        private set

    var remainingSec: Int = totalSec
        private set

    var isPaused = true
        private set

    var isMapsSynced = false
        private set

    private var lastMapsEtaMinutes: Int? = null
    private val firedMilestones = mutableSetOf<String>()

    var onStateChanged: ((RenderState) -> Unit)? = null

    init {
        startRoutine(activeRoutine, announce = false, autoStart = false)
        // If Google Maps was already navigating before CalmDrive started, pick up the live ETA right away
        val liveMaps = MapsEtaBridge.currentSnapshot
        if (prefs.mapsSyncEnabled && liveMaps.isNavigating && liveMaps.etaMinutes != null) {
            updateMapsEtaMinutes(liveMaps.etaMinutes)
        }
    }

    fun startRoutine(routine: Routine, announce: Boolean = true, autoStart: Boolean = false) {
        activeRoutine = routine
        prefs.activeRoutineId = routine.id
        isFirstStep = true
        isMapsSynced = false
        lastMapsEtaMinutes = null
        totalSec = routine.firstMins * 60
        remainingSec = totalSec
        isPaused = !autoStart
        firedMilestones.clear()

        if (autoStart) {
            restartTicker()
        } else {
            tickerJob?.cancel()
        }
        notifyState()

        if (announce) {
            if (prefs.chimesEnabled) {
                HarmonicChimePlayer.playChime(isDone = false)
            }
            if (prefs.voiceEnabled) {
                val thenPart = if (!routine.thenTitle.isNullOrEmpty()) {
                    ". Then: ${routine.thenTitle}."
                } else ""
                val prompt = if (autoStart) "Starting timer" else "Timer ready"
                spokenEngine.speak("$prompt: ${routine.firstMins} minutes for ${routine.firstTitle}$thenPart")
            }
        }
    }

    fun resetTimer() {
        isFirstStep = true
        firedMilestones.clear()
        if (isMapsSynced && lastMapsEtaMinutes != null) {
            // Re-anchor the full circle to the current live Maps ETA
            val etaSec = (lastMapsEtaMinutes!! * 60).coerceAtLeast(60)
            totalSec = etaSec
            remainingSec = etaSec
            isPaused = false
            restartTicker()
        } else {
            isMapsSynced = false
            lastMapsEtaMinutes = null
            totalSec = activeRoutine.firstMins * 60
            remainingSec = totalSec
            isPaused = true
            tickerJob?.cancel()
        }
        notifyState()
    }

    fun startQuickTimer(mins: Int, autoStart: Boolean = false) {
        val quick = Routine(
            id = "quick-$mins",
            firstTitle = "$mins Minute Timer",
            firstIcon = "⏱️",
            firstMins = mins,
            thenTitle = "All Done!",
            thenIcon = "🌟",
            thenMins = 0
        )
        startRoutine(quick, announce = true, autoStart = autoStart)
    }

    fun togglePlayPause(): Boolean {
        isPaused = !isPaused
        if (!isPaused) {
            restartTicker()
        } else {
            tickerJob?.cancel()
        }
        notifyState()
        return isPaused
    }

    fun adjustTime(deltaSeconds: Int) {
        remainingSec = (remainingSec + deltaSeconds).coerceAtLeast(0)
        if (remainingSec > totalSec) {
            totalSec = remainingSec
        }
        notifyState()
    }

    fun skipToThen() {
        if (!activeRoutine.thenTitle.isNullOrEmpty() && activeRoutine.thenMins > 0) {
            isFirstStep = false
            isMapsSynced = false
            lastMapsEtaMinutes = null
            totalSec = activeRoutine.thenMins * 60
            remainingSec = totalSec
            isPaused = false
            firedMilestones.clear()

            if (prefs.chimesEnabled) HarmonicChimePlayer.playChime(isDone = true)
            if (prefs.voiceEnabled) {
                spokenEngine.speak("First step complete! Now: ${activeRoutine.thenTitle}, for ${activeRoutine.thenMins} minutes.")
            }
            restartTicker()
            notifyState()
        } else {
            remainingSec = 0
            notifyState()
        }
    }

    /**
     * Auto-follows live Google Maps ETA updates (in whole minutes) using anti-jitter rules.
     * For example, if Google Maps starts a 22-minute route, this sets a full 22-minute visual circle
     * and smoothly counts down in lockstep with Maps.
     */
    fun updateMapsEtaMinutes(etaMinutes: Int) {
        if (!prefs.mapsSyncEnabled || !isFirstStep) return
        if (etaMinutes <= 0) return

        val wasMapsSynced = isMapsSynced
        val next = MapsEtaSyncLogic.applyMapsEta(currentSyncState(), etaMinutes)
        applySyncState(next)

        if (!wasMapsSynced && next.isMapsSynced) {
            firedMilestones.clear()
        }

        if (!isPaused && tickerJob?.isActive != true) {
            restartTicker()
        }
        notifyState()
    }

    /**
     * Backwards-compatible helper accepting seconds.
     */
    fun updateMapsEta(mapsEtaSec: Int) {
        if (mapsEtaSec <= 0) return
        val mins = ceil(mapsEtaSec / 60.0).toInt().coerceAtLeast(1)
        updateMapsEtaMinutes(mins)
    }

    /**
     * Simulates a Google Maps ETA (e.g., 22 minutes) from the phone companion app so
     * parents can verify the exact visual timer experience without needing to drive.
     */
    fun simulateMapsEta(minutes: Int = 22) {
        isFirstStep = true
        isMapsSynced = false
        lastMapsEtaMinutes = null
        firedMilestones.clear()
        MapsEtaBridge.publishEta(minutes, "$minutes min · Simulated Google Maps Route")
        val next = MapsEtaSyncLogic.applyMapsEta(currentSyncState(), minutes)
        applySyncState(next)
        restartTicker()
        notifyState()
    }

    fun onMapsNavigationEnded() {
        if (!isMapsSynced) return
        val next = MapsEtaSyncLogic.applyNavigationEnded(currentSyncState())
        applySyncState(next)
        if (isPaused) {
            tickerJob?.cancel()
        }
        if (remainingSec <= 0) {
            checkMilestones()
        }
        notifyState()
    }

    private fun currentSyncState() = MapsEtaSyncLogic.SyncState(
        totalSec = totalSec,
        remainingSec = remainingSec,
        isPaused = isPaused,
        isMapsSynced = isMapsSynced,
        lastMapsEtaMinutes = lastMapsEtaMinutes
    )

    private fun applySyncState(state: MapsEtaSyncLogic.SyncState) {
        totalSec = state.totalSec
        remainingSec = state.remainingSec
        isPaused = state.isPaused
        isMapsSynced = state.isMapsSynced
        lastMapsEtaMinutes = state.lastMapsEtaMinutes
    }

    private fun restartTicker() {
        tickerJob?.cancel()
        tickerJob = scope.launch {
            while (isActive) {
                delay(1000)
                if (!isPaused && remainingSec > 0) {
                    val next = MapsEtaSyncLogic.applyLocalTick(currentSyncState())
                    applySyncState(next)
                    checkMilestones()
                    notifyState()
                }
            }
        }
    }

    private fun checkMilestones() {
        val halfSec = totalSec / 2

        // Halfway
        if (totalSec >= 120 && remainingSec == halfSec && !firedMilestones.contains("halfway")) {
            firedMilestones.add("halfway")
            triggerMilestone(
                "⭐ Halfway There!",
                "Halfway to ${getCurrentTitle()}",
                isDone = false
            )
        }

        // 5 min (300s), 2 min (120s), 1 min (60s)
        listOf(300, 120, 60).forEach { mSec ->
            val key = mSec.toString()
            if (totalSec > mSec + 15 && remainingSec == mSec && !firedMilestones.contains(key)) {
                firedMilestones.add(key)
                val mins = mSec / 60
                val label = if (mins == 1) "1 minute left" else "$mins minutes left"
                val thenHint = if (isFirstStep && !activeRoutine.thenTitle.isNullOrEmpty()) {
                    ". Then: ${activeRoutine.thenTitle}"
                } else ""
                triggerMilestone(
                    "🔔 $label",
                    "Almost at ${getCurrentTitle()}$thenHint",
                    isDone = false
                )
            }
        }

        // Completion (0s)
        if (remainingSec <= 0 && !firedMilestones.contains("0")) {
            firedMilestones.add("0")
            if (isFirstStep && !activeRoutine.thenTitle.isNullOrEmpty() && activeRoutine.thenMins > 0) {
                triggerMilestone(
                    "🎉 Arrived: ${activeRoutine.firstTitle}!",
                    "Up next: ${activeRoutine.thenIcon ?: ""} ${activeRoutine.thenTitle}",
                    isDone = true
                )
                scope.launch {
                    delay(3000)
                    if (remainingSec <= 0 && isFirstStep) {
                        skipToThen()
                    }
                }
            } else {
                triggerMilestone(
                    "🎉 All Done: ${getCurrentTitle()}!",
                    "Great job completing the routine!",
                    isDone = true
                )
            }
        }
    }

    private fun triggerMilestone(title: String, speech: String, isDone: Boolean) {
        if (prefs.chimesEnabled) {
            HarmonicChimePlayer.playChime(isDone = isDone)
        }
        if (prefs.voiceEnabled) {
            spokenEngine.speak(speech)
        }
    }

    fun getCurrentTitle(): String = when {
        isMapsSynced && isFirstStep -> "Maps Drive"
        isFirstStep -> activeRoutine.firstTitle
        else -> activeRoutine.thenTitle ?: activeRoutine.firstTitle
    }

    fun getCurrentIcon(): String = when {
        isMapsSynced && isFirstStep -> "🗺️"
        isFirstStep -> activeRoutine.firstIcon
        else -> activeRoutine.thenIcon ?: "✨"
    }

    fun formatTimeForKid(sec: Int): String {
        if (sec <= 0) return "Done!"
        return when (prefs.numberMode) {
            NumberMode.EXACT -> {
                if (sec >= 3600) {
                    val h = sec / 3600
                    val m = (sec % 3600) / 60
                    val s = sec % 60
                    String.format("%d:%02d:%02d", h, m, s)
                } else {
                    val m = sec / 60
                    val rem = sec % 60
                    String.format("%d:%02d", m, rem)
                }
            }
            NumberMode.ROUNDED -> {
                if (sec > 60) {
                    val m = ceil(sec / 60.0).toInt()
                    if (m >= 60) {
                        val hrs = m / 60
                        val remMins = m % 60
                        if (remMins == 0) "${hrs} hr" else "${hrs} hr ${remMins} min"
                    } else {
                        "$m min"
                    }
                } else if (sec > 10) {
                    val ten = ceil(sec / 10.0).toInt() * 10
                    "${ten}s"
                } else {
                    "${sec}s"
                }
            }
            NumberMode.NONE -> ""
        }
    }

    fun buildCurrentState(): RenderState {
        return RenderState(
            totalSec = totalSec,
            remainingSec = remainingSec,
            isPaused = isPaused,
            visualStyle = prefs.visualStyle,
            numberMode = prefs.numberMode,
            paletteTheme = prefs.paletteTheme,
            isFirstStep = isFirstStep,
            currentTitle = getCurrentTitle(),
            currentIcon = getCurrentIcon(),
            formattedTime = formatTimeForKid(remainingSec),
            thenTitle = activeRoutine.thenTitle,
            thenIcon = activeRoutine.thenIcon,
            isMapsSynced = isMapsSynced
        )
    }

    fun notifyState() {
        onStateChanged?.invoke(buildCurrentState())
    }

    fun release() {
        tickerJob?.cancel()
        spokenEngine.release()
    }
}
