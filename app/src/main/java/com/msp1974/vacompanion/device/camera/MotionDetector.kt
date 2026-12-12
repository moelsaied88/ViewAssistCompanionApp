package com.msp1974.vacompanion.device.camera

import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.msp1974.vacompanion.device.MotionDetectionEngine
import com.msp1974.vacompanion.device.MotionDetectionEngine.Companion.MOTION_INTERVAL_TIMEOUT
import com.msp1974.vacompanion.device.MotionDetectionMode
import com.msp1974.vacompanion.device.MotionResult
import com.msp1974.vacompanion.device.WaveDetector
import com.msp1974.vacompanion.device.WaveThresholds
import com.msp1974.vacompanion.players.MusicPlayerService
import com.msp1974.vacompanion.players.VoicePlayerService
import com.msp1974.vacompanion.settings.APPConfig
import com.msp1974.vacompanion.utils.Event
import com.msp1974.vacompanion.utils.EventListener
import com.msp1974.vacompanion.utils.ImageProcessing
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import timber.log.Timber
import kotlin.time.Duration.Companion.milliseconds

/**
 * Drives the shared [CameraController]'s image analysis use case for motion/face detection.
 * Replaces the old `Camera` class, which bound its own CameraX session - that made it exclusive
 * with the on-device camera preview and the RTSP encoder. Mode/sensitivity changes no longer
 * need a camera restart: they just retarget the same analysis stream live.
 */
class MotionDetector(
    private val cameraController: CameraController,
    private val config: APPConfig,
) : EventListener, ImageAnalysis.Analyzer {

    companion object {
        private const val TARGET_ANALYSIS_FPS = 4
        private const val ANALYSIS_FRAME_INTERVAL_NS = 1_000_000_000L / TARGET_ANALYSIS_FPS

        // "Wave to stop" looks at more frames than motion detection: a wave turns three times
        // in a second or so, and at 4 frames a second the hand is at the other end each time.
        private const val WAVE_FRAME_INTERVAL_NS = 50_000_000L
        // A previous frame older than this is too far apart to compare with.
        private const val WAVE_MAX_FRAME_GAP_NS = 400_000_000L
        // How often the "Wave stats" line is logged.
        private const val WAVE_STATS_INTERVAL_NS = 10_000_000_000L
    }

    private val job = SupervisorJob()
    private val scope = CoroutineScope(job + Dispatchers.IO)

    private val motionEngine = MotionDetectionEngine()
    val motionFlow: SharedFlow<MotionResult> = motionEngine.motionFlow

    private var isRunning = false

    private var lastDetection: Long = 0
    private val settleDelay: Long = 5000
    private var settleDelayJob: Job? = null

    private var faceDetected = false
    private var motionDetected = false

    private var nextAnalysisTimestampNs = 0L

    // "Wave to stop": a tiny greyscale copy of the last frame, compared with the next one. Kept in
    // memory only; frames are never saved or sent anywhere. Used on the analysis thread only.
    private var waveSensitivity = ""
    private var waveThresholds = WaveThresholds.HIGH
    private var waveDetector = WaveDetector(waveThresholds)
    private var waveFrame: IntArray? = null
    private var waveFrameTimestampNs = 0L
    // Set from other threads (stop, mode change); the analysis thread does the reset.
    @Volatile private var waveResetPending = false
    // For the "Wave stats" line: frames the analyzer got and frames compared since it was logged.
    private var waveStatsStartNs = 0L
    private var waveStatsFrames = 0
    private var waveStatsCompared = 0

    init {
        config.eventBroadcaster.addListener(this)
        scope.launch {
            motionFlow.collect { result ->
                if (config.motionDetectionMode == "face") {
                    handleFaceDetection(result.hasMotion)
                } else {
                    handleStandardMotion(result.hasMotion)
                }
                config.eventBroadcaster.notifyEvent(Event("motionBoxes", "", result))
            }
        }
    }

    fun start() {
        if (config.motionDetectionMode == "none") return
        if (isRunning) return
        isRunning = true
        motionEngine.detectorMode = if (config.motionDetectionMode == "face") MotionDetectionMode.FACE_DETECTION else MotionDetectionMode.PIXEL_DIFF
        nextAnalysisTimestampNs = 0L
        startSettleDelay()

        cameraController.attachAnalyzer(this)
        Timber.i("MotionDetector: started (mode=${config.motionDetectionMode})")
    }

    fun stop() {
        if (!isRunning) return
        isRunning = false
        cameraController.detachAnalyzer()
        settleDelayJob?.cancel()
        motionDetected = false
        faceDetected = false
        lastDetection = 0
        motionEngine.reset()
        resetWave()
        config.eventBroadcaster.notifyEvent(Event("motion", oldValue = false, newValue = false))
        Timber.i("MotionDetector: stopped")
    }

    private fun startSettleDelay() {
        // Settle motion detection to reduce false detections at start/mode-switch. Face
        // detection can settle faster than pixel diff.
        val delayMs = if (config.motionDetectionMode == "face") 1500L else settleDelay
        settleDelayJob?.cancel()
        settleDelayJob = scope.launch { delay(delayMs.milliseconds) }
    }

    override fun analyze(image: ImageProxy) {
        processImageProxy(image)
    }

    private fun processImageProxy(image: ImageProxy) {
        val timestampNs = image.imageInfo.timestamp
        // Before the frame rate limit below, which would leave too few frames to see a wave.
        if (config.waveToStop) {
            try {
                if (settleDelayJob?.isActive != true) checkForWave(image, timestampNs)
                logWaveStats(timestampNs)
            } catch (e: Exception) {
                Timber.e("MotionDetector: wave check failed: $e")
            }
        }
        if (nextAnalysisTimestampNs == 0L) {
            nextAnalysisTimestampNs = timestampNs
        }
        if (timestampNs < nextAnalysisTimestampNs) {
            image.close()
            return
        }

        // Keep processing close to the target FPS when camera frames do not line up exactly.
        nextAnalysisTimestampNs += ANALYSIS_FRAME_INTERVAL_NS
        if (nextAnalysisTimestampNs <= timestampNs) {
            nextAnalysisTimestampNs = timestampNs + ANALYSIS_FRAME_INTERVAL_NS
        }

        var shouldCloseInFinally = true
        try {
            if (settleDelayJob != null && settleDelayJob!!.isActive) {
                return
            }

            if (config.motionDetectionMode == "face") {
                motionEngine.detectorMode = MotionDetectionMode.FACE_DETECTION
                shouldCloseInFinally = false
                scope.launch {
                    try {
                        motionEngine.processImageProxy(image)
                    } finally {
                        image.close()
                    }
                }
                return
            } else if (config.motionDetectionMode == "motion") {
                motionEngine.detectorMode = MotionDetectionMode.PIXEL_DIFF
            }

            motionEngine.squeezedFrames = cameraController.frameIsSqueezed

            val plane = image.planes[0]
            val buffer = plane.buffer
            val width = image.width
            val height = image.height
            val rowStride = plane.rowStride

            // Extract luma data while respecting stride
            val lumaData = ByteArray(width * height)
            if (rowStride == width) {
                buffer.get(lumaData)
            } else {
                for (row in 0 until height) {
                    buffer.position(row * rowStride)
                    buffer.get(lumaData, row * width, width)
                }
            }

            val luma = ImageProcessing.decodeYUV420SPtoLuma(lumaData, width, height)
            val rotation = image.imageInfo.rotationDegrees

            scope.launch {
                motionEngine.processFrame(luma, width, height, rotation)
            }
        } catch (e: Exception) {
            Timber.e("MotionDetector: Error processing image: $e")
        } finally {
            if (shouldCloseInFinally) {
                image.close()
            }
        }
    }

    /**
     * "Wave to stop": shrinks the frame's brightness to a small greyscale picture, compares it with
     * the previous one and tells [WaveDetector] where the change is. A wave found is announced as
     * a "wave" event; what it stops (if anything) is decided by whoever acts on it. Works the same
     * in motion and face mode, on the frames this analyzer already gets.
     */
    private fun checkForWave(image: ImageProxy, timestampNs: Long) {
        // The setting is read here, on the analysis thread, so a change applies from the next frame.
        val sensitivity = config.waveSensitivity
        if (sensitivity != waveSensitivity) {
            waveSensitivity = sensitivity
            waveThresholds = WaveThresholds.forSensitivity(sensitivity)
            waveDetector = WaveDetector(waveThresholds)
            Timber.i("Wave: sensitivity $sensitivity ($waveThresholds)")
        }
        if (waveResetPending) {
            waveResetPending = false
            waveFrame = null
            waveFrameTimestampNs = 0L
            waveDetector.reset()
            waveStatsStartNs = 0L
            waveStatsFrames = 0
            waveStatsCompared = 0
        }
        if (timestampNs - waveFrameTimestampNs < WAVE_FRAME_INTERVAL_NS) return
        val plane = image.planes[0]
        val grid = WaveDetector.sampleGrid(plane.buffer, plane.rowStride, plane.pixelStride, image.width, image.height)
        val previous = waveFrame?.takeIf { timestampNs - waveFrameTimestampNs <= WAVE_MAX_FRAME_GAP_NS }
        waveFrame = grid
        waveFrameTimestampNs = timestampNs
        if (previous == null) return
        waveStatsCompared++
        // Side to side for the person in front of the device is the frame's vertical when the
        // frame is a quarter turn from upright.
        val alongX = image.imageInfo.rotationDegrees % 180 == 0
        val sample = WaveDetector.measure(previous, grid, alongX)
        val wave = waveDetector.addSample(timestampNs / 1_000_000, sample) ?: return
        config.eventBroadcaster.notifyEvent(Event("wave", "", wave))
    }

    /**
     * Every 10 s, logs what the wave check saw: the frame rate the analyzer actually gets, how
     * many frames had a changed area inside the window, the largest area and swing, the most
     * reversals at once and how often too much changed. At info level while something is playing
     * (when a wave would act), otherwise at debug level. Called for every frame the analyzer gets.
     */
    private fun logWaveStats(timestampNs: Long) {
        waveStatsFrames++
        if (waveStatsStartNs == 0L) waveStatsStartNs = timestampNs
        val elapsedNs = timestampNs - waveStatsStartNs
        if (elapsedNs < WAVE_STATS_INTERVAL_NS) return
        val seconds = elapsedNs / 1e9
        val stats = waveDetector.takeStats()
        val t = waveThresholds
        val line = "Wave stats: %.1f fps received, %.1f compared, %d of %d in the %d-%d%% area window, ".format(
            waveStatsFrames / seconds, waveStatsCompared / seconds, stats.inWindow, stats.samples,
            (t.minArea * 100).toInt(), (t.maxArea * 100).toInt(),
        ) + "peak area %d%%, largest swing %d%% (needs %d%%), most reversals %d (needs %d), %d over-area resets, exposure shift up to %d, sensitivity %s".format(
            (stats.peakArea * 100).toInt(), (stats.largestSwing * 100).toInt(), (t.minSwing * 100).toInt(),
            stats.maxReversals, t.minReversals, stats.overAreaResets, stats.peakShift, waveSensitivity,
        )
        if (somethingIsPlaying()) Timber.i(line) else Timber.d(line)
        waveStatsStartNs = timestampNs
        waveStatsFrames = 0
        waveStatsCompared = 0
    }

    /** Whether a wave would have something to stop: a spoken reply or this device's music. */
    private fun somethingIsPlaying(): Boolean =
        VoicePlayerService.sInstance?.isPlaying == true ||
            MusicPlayerService.sInstance?.playingNow == true ||
            config.sendspinPlaying

    /** Forgets the wave in progress, from any thread: the camera's picture has changed. */
    private fun resetWave() {
        waveResetPending = true
    }

    private fun handleFaceDetection(currentDetected: Boolean) {
        var sendBroadcast = false
        if (currentDetected) {
            lastDetection = System.currentTimeMillis()
            if (!faceDetected) {
                Timber.i("Face detected")
                faceDetected = true
                sendBroadcast = true
            }
        } else {
            if (faceDetected && (System.currentTimeMillis() - lastDetection) > 1000) {
                Timber.i("Face no longer detected")
                faceDetected = false
                sendBroadcast = true
            }
        }

        if (sendBroadcast) {
            config.eventBroadcaster.notifyEvent(Event("motion", oldValue = false, newValue = faceDetected))
        }
    }

    private fun handleStandardMotion(currentDetected: Boolean) {
        var sendBroadcast = false
        if (currentDetected) {
            lastDetection = System.currentTimeMillis()
            if (!motionDetected) {
                Timber.i("Motion detected")
                motionDetected = true
                sendBroadcast = true
            }
        } else {
            if (motionDetected && (System.currentTimeMillis() - lastDetection) > MOTION_INTERVAL_TIMEOUT) {
                Timber.i("Motion no longer detected")
                motionDetected = false
                sendBroadcast = true
            }
        }

        if (sendBroadcast) {
            config.eventBroadcaster.notifyEvent(Event("motion", oldValue = false, newValue = motionDetected))
        }
    }

    override fun onEventTriggered(event: Event) {
        when (event.eventName) {
            "motionDetectionMode" -> {
                if (isRunning && event.newValue != event.oldValue) {
                    val mode = event.newValue as? String ?: "none"
                    if (mode == "none") {
                        stop()
                        return
                    }
                    Timber.i("MotionDetector: switching mode to $mode")
                    motionEngine.detectorMode = if (mode == "face") MotionDetectionMode.FACE_DETECTION else MotionDetectionMode.PIXEL_DIFF
                    motionEngine.reset()
                    resetWave()
                    startSettleDelay()
                }
            }
            "motionDetectionSensitivity" -> motionEngine.setSensitivity(event.newValue as Int)
        }
    }

    fun release() {
        config.eventBroadcaster.removeListener(this)
        if (isRunning) cameraController.detachAnalyzer()
        motionEngine.close()
        job.cancel()
    }
}
