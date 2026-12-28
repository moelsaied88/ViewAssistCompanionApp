package com.msp1974.vacompanion.satellite

import android.os.SystemClock
import com.msp1974.vacompanion.BuildConfig
import com.msp1974.vacompanion.players.MusicPlayerService
import com.msp1974.vacompanion.settings.APPConfig
import java.io.File

/** Process-local. No receiver, remote setting, saved threshold, audio or voiceprint. */
internal object AttendedWake {
    @Volatile private var window: CueWindow? = null
    private var source: APPConfig? = null
    private var capture: Long? = null
    private var consumed = false

    @Volatile private var stamps: CueClock? = null

    fun clock() = stamps
    fun active() = window != null

    fun available() = BuildConfig.TEST_BUILD && BuildConfig.ATTENDED_WAKE &&
        !BuildConfig.MODEL_SHADOW && !BuildConfig.ARRAY_TRIAL &&
        BuildConfig.JARVIS_RUN.isEmpty() && BuildConfig.SOURCE_COMMIT.length == 40

    private fun safe(c: APPConfig) = c.initSettings && c.wakeWordArbitrationEnabled &&
        c.area.replace('_', ' ').equals("living room", ignoreCase = true) && !c.isMuted && !c.doNotDisturb &&
        !c.recordingWakewordEnabled && c.sendWakeWordAudio && !c.wakeLevelCalibration.isActive &&
        c.wakeWord == "hey_jarvis" && c.wakeWordEngine == "livekit" &&
        c.wakeWordThreshold == 0.64f && c.lookToTalkActiveThreshold == null &&
        !c.sendspinPlaying && MusicPlayerService.sInstance?.playingNow != true

    // Physical confirmation only. A process restart cannot re-arm this build.
    @Synchronized fun begin(c: APPConfig): Boolean {
        if (!available() || consumed || !safe(c)) return false
        val once = File(c.context.noBackupFilesDir, "attended-" + BuildConfig.SOURCE_COMMIT)
        if (!runCatching { once.createNewFile() }.getOrDefault(false)) return false
        consumed = true
        source = c
        stamps = CueClock()
        window = CueWindow(SystemClock.elapsedRealtime())
        return true
    }

    @Synchronized fun stop() {
        window?.stop()
        stamps = null
        window = null
        source = null
    }

    @Synchronized fun display(c: APPConfig): Int {
        val w = window ?: return 0
        val cue = if (source === c && safe(c)) w.display(SystemClock.elapsedRealtime()) else 0
        if (cue == 0) stop()
        return cue
    }

    @Synchronized fun painted(c: APPConfig, cue: Int) {
        if (source === c) window?.painted(cue, SystemClock.elapsedRealtime())
    }

    @Synchronized fun claim(c: APPConfig, mark: CueMark, generation: Long): Boolean {
        val w = window ?: return false
        if (source !== c || !safe(c) || (capture != null && capture != generation)) {
            stop()
            return false
        }
        if (!w.claim(mark, SystemClock.elapsedRealtime())) return false
        capture = generation
        return true
    }

    @Synchronized fun current(c: APPConfig, mark: CueMark, generation: Long): Boolean {
        val w = window ?: return false
        if (source !== c || !safe(c) || capture != generation) {
            stop()
            return false
        }
        return w.current(mark, SystemClock.elapsedRealtime())
    }
}
