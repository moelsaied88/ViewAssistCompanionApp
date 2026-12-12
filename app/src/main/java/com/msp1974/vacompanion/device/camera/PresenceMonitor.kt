package com.msp1974.vacompanion.device.camera

import com.msp1974.vacompanion.device.FacePresence
import com.msp1974.vacompanion.device.FaceSample
import com.msp1974.vacompanion.device.LookToTalk
import com.msp1974.vacompanion.device.PresenceTracker
import com.msp1974.vacompanion.device.ReplyVolume
import com.msp1974.vacompanion.players.VoicePlayerService
import com.msp1974.vacompanion.settings.APPConfig
import com.msp1974.vacompanion.utils.Event
import timber.log.Timber

/**
 * The camera's presence features, fed by [MotionDetector] from the frames it already analyses:
 *
 * - "Look to talk": lowers the wake word threshold while someone looks at the device.
 * - "Wake on approach": announces a "cameraPresence" event while a face or someone coming up close is
 *   seen, which switches the screen on and is reported to Home Assistant.
 * - "Reply volume by distance": keeps the size of the last face seen ([FacePresence]) for the
 *   voice player.
 *
 * Only numbers are kept: face sizes and turns, never a picture, and nothing that tells one person
 * from another. Called from the analysis thread and from face detection, so every entry point
 * holds the lock.
 */
class PresenceMonitor(private val config: APPConfig) {

    companion object {
        private const val STATS_INTERVAL_MS = 10_000L
    }

    private val lookToTalk = LookToTalk()
    private val presence = PresenceTracker()

    // For the "Presence stats" line, since it was last logged.
    private var statsStartMs = 0L
    private var faceChecks = 0
    private var faceCheckMsTotal = 0L
    private var faceCheckMsCount = 0
    private var checksWithFace = 0
    private var checksLooking = 0
    private var largestFace = 0f
    private var approaches = 0

    /** Whether any presence feature is on, so faces need looking for. */
    val wanted: Boolean
        get() = config.lookToTalk || config.wakeOnApproach || config.replyVolumeByDistance

    /** Called for every frame the analyzer gets: applies the time that has passed. */
    @Synchronized
    fun onFrame(nowMs: Long) {
        applyLookToTalk(nowMs)
        if (!config.wakeOnApproach) {
            if (presence.reset()) announce(false, "wake on approach turned off")
        } else if (presence.update(nowMs)) {
            announce(false, "nobody seen for ${PresenceTracker.DEFAULT_HOLD_MS / 1000} s")
        }
        logStats(nowMs)
    }

    /** The faces found in one frame (none: empty), and how long finding them took, if known. */
    @Synchronized
    fun onFaces(nowMs: Long, faces: List<FaceSample>, checkMs: Long? = null) {
        faceChecks++
        checkMs?.let { faceCheckMsTotal += it; faceCheckMsCount++ }
        val largest = faces.maxByOrNull { it.height } ?: return
        checksWithFace++
        if (largest.height > largestFace) largestFace = largest.height
        FacePresence.record(nowMs, largest.height)
        if (faces.any { LookToTalk.isLooking(it.height, it.yawDegrees) }) {
            checksLooking++
            lookToTalk.onFaceSeen(nowMs)
            applyLookToTalk(nowMs)
        }
        if (config.wakeOnApproach && presence.onFace(nowMs)) announce(true, "face")
    }

    /** A motion detection result: [largestArea] is the share of the picture its largest moving area covers. */
    @Synchronized
    fun onMotion(nowMs: Long, largestArea: Float) {
        if (!config.wakeOnApproach) return
        if (presence.onMotion(nowMs, largestArea)) {
            approaches++
            announce(true, "someone came up close")
        }
    }

    /** The camera has stopped: everything goes back to how it is without it. */
    @Synchronized
    fun stop(nowMs: Long) {
        lookToTalk.reset(nowMs)?.let { apply(it) }
        if (presence.reset()) announce(false, "camera stopped")
        FacePresence.clear()
        statsStartMs = 0L
        resetStats()
    }

    private fun applyLookToTalk(nowMs: Long) {
        // Left alone while a reply plays, when barge-in has its own threshold.
        val replying = VoicePlayerService.sInstance?.isPlaying == true
        lookToTalk.update(nowMs, config.lookToTalk, config.wakeWordThreshold, config.lookToTalkThreshold, replying)
            ?.let { apply(it) }
    }

    private fun apply(change: LookToTalk.Change) {
        config.lookToTalkActiveThreshold = change.lowered
        if (change.lowered != null) {
            Timber.i("LookToTalk: face seen, threshold %.2f".format(change.lowered))
        } else {
            Timber.i("LookToTalk: restored %.2f".format(config.wakeWordThreshold))
        }
    }

    private fun announce(present: Boolean, why: String) {
        Timber.i("Presence: %s (%s)".format(if (present) "someone there" else "nobody there", why))
        config.eventBroadcaster.notifyEvent(Event("cameraPresence", !present, present))
    }

    private fun logStats(nowMs: Long) {
        if (statsStartMs == 0L) statsStartMs = nowMs
        val elapsedMs = nowMs - statsStartMs
        if (elapsedMs < STATS_INTERVAL_MS) return
        val seconds = elapsedMs / 1000.0
        val loweredMs = lookToTalk.takeLoweredMs(nowMs)
        val avgCheck = if (faceCheckMsCount > 0) " (avg %d ms)".format(faceCheckMsTotal / faceCheckMsCount) else ""
        val nearest = ReplyVolume.distanceFromFaceHeight(largestFace)
            ?.let { "largest face %d%% of the height (about %.1f m)".format((largestFace * 100).toInt(), it) }
            ?: "no face"
        val line = "Presence stats: %.1f face checks/s%s, a face in %d of %d, looking in %d, %s, ".format(
            faceChecks / seconds, avgCheck, checksWithFace, faceChecks, checksLooking, nearest,
        ) + "look to talk %s, lowered %.1f s (threshold %.2f, usual %.2f), presence %s, %d approaches".format(
            if (config.lookToTalk) "on" else "off", loweredMs / 1000.0, config.lookToTalkThreshold,
            config.wakeWordThreshold, if (presence.present) "yes" else "no", approaches,
        )
        if (checksWithFace > 0 || presence.present) Timber.i(line) else Timber.d(line)
        statsStartMs = nowMs
        resetStats()
    }

    private fun resetStats() {
        faceChecks = 0
        faceCheckMsTotal = 0L
        faceCheckMsCount = 0
        checksWithFace = 0
        checksLooking = 0
        largestFace = 0f
        approaches = 0
    }
}
