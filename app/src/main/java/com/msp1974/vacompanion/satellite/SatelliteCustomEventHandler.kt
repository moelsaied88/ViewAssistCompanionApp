package com.msp1974.vacompanion.satellite

import android.content.Context
import android.media.AudioManager
import com.msp1974.vacompanion.audio.LocalWakeDuck
import com.msp1974.vacompanion.broadcasts.VacaBroadcastMessage
import com.msp1974.vacompanion.broadcasts.VacaUdpBroadcast
import com.msp1974.vacompanion.broadcasts.WakeVote
import com.msp1974.vacompanion.device.DeviceManager
import com.msp1974.vacompanion.device.VolumeManager
import com.msp1974.vacompanion.device.WaveDetection
import com.msp1974.vacompanion.device.WaveDetector
import com.msp1974.vacompanion.players.MusicPlayerService
import com.msp1974.vacompanion.utils.Event
import com.msp1974.vacompanion.utils.EventListener
import com.msp1974.vacompanion.utils.SoundControl
import com.msp1974.vacompanion.utils.WebViewGestureDetector
import com.msp1974.vacompanion.wyoming.WyomingInfoBuilder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import timber.log.Timber
import java.time.Instant
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.milliseconds


class SatelliteCustomEventHandler(
    val context: Context,
    val deviceManager: DeviceManager,
    val scope: CoroutineScope,
    val satellite: Satellite
): EventListener {

    val volumeManager = VolumeManager(context)
    val config = deviceManager.config

    private val serviceStarted = CompletableDeferred<Int>()

    fun run() {
        scope.launch {
            start()
        }
        Timber.d("Satellite custom event handler started")
    }

    suspend fun start() {
        withContext(Dispatchers.Default) {
            val job = launch {
                try {
                    config.eventBroadcaster.addListener(this@SatelliteCustomEventHandler)
                    awaitCancellation()
                } finally {
                    config.eventBroadcaster.removeListener(this@SatelliteCustomEventHandler)
                }
            }


            serviceStarted.await()
            job.cancel()
            Timber.d("Satellite custom event handler stopped")
        }
    }

    fun stop() {
        serviceStarted.complete(0)
    }

    // The initial settings from HA are processed before this handler is listening, and the config
    // properties only notify on a change from their in-memory default, so push the volumes to the
    // device explicitly once they have arrived.
    fun applyVolumes() {
        if (!SoundControl.isDoNotDisturbEnabled(context)) {
            volumeManager.setVolume(AudioManager.STREAM_NOTIFICATION, config.notificationVolume)
        }
        volumeManager.setVolume(AudioManager.STREAM_MUSIC, config.musicVolume)
        volumeManager.setVolume(AudioManager.STREAM_ALARM, config.alarmVolume)
    }

    // When the last idle wave went to Home Assistant, so one wave sends one event.
    private var lastIdleWaveMs = Long.MIN_VALUE

    /**
     * A hand wave in front of the camera ("wave to stop"). Stops the assistant's reply if there is
     * one. It never pauses or stops music: on the Portals, camera motion was taken for a wave and
     * paused the music, with no wake word heard.
     *
     * With no reply to stop, the wave goes to Home Assistant as the idle wave gesture instead (see
     * [IDLE_WAVE_GESTURE]), for automations such as moving on to a recipe's next step. Either way,
     * every wave is reported to Home Assistant ("wave", fired there as vaca_wave), with what it did
     * and what was playing, so a false one can be told apart.
     */
    private suspend fun handleWave(wave: WaveDetection) {
        val detected = "Wave: detected (reversals=${wave.reversals}, area=${(wave.area * 100).roundToInt()}%)"
        val voicePlayer = satellite.mediaManager.voicePlayer
        val responding = satellite.isResponding()
        val speaking = voicePlayer.isPlaying()
        val musicPlaying = withContext(Dispatchers.Main) { MusicPlayerService.sInstance?.isPlaying() == true }
        val action = when {
            !config.waveToStop -> {
                // Only reachable if the camera's analysis was already running when it was turned off.
                Timber.i("$detected, wave to stop is off, ignored")
                "ignored_off"
            }
            responding || speaking -> {
                Timber.i("$detected, stopping reply")
                // The same stop as a stop word or a wake word heard mid-reply: HA is told the audio
                // has stopped, and the pipeline's end stops the voice player and unducks the music.
                satellite.stopAudioPipeline()
                if (!responding) voicePlayer.stop()
                "stopped_reply"
            }
            else -> {
                if (musicPlaying || config.sendspinPlaying) {
                    Timber.i("$detected, music playing, left alone")
                }
                if (sendIdleWave(detected)) "idle_gesture" else "idle_gesture_repeat"
            }
        }
        satellite.sendCustomEvent("wave", buildJsonObject {
            put("time", DateTimeFormatter.ISO_INSTANT.format(Instant.now()))
            put("action", action)
            put("reversals", wave.reversals)
            put("area_pct", (wave.area * 1000).roundToInt() / 10.0)
            put("sensitivity", config.waveSensitivity)
            put("responding", responding)
            put("speaking", speaking)
            put("music_playing", musicPlaying)
            put("sendspin_playing", config.sendspinPlaying)
        })
    }

    /**
     * Sends a wave made while there is no reply to stop to Home Assistant as a gesture, the same
     * way a touch swipe is sent. The wave detector already waits [WaveDetector.COOLDOWN_MS] after
     * a wave; this waits as long again, so a wave reported twice still sends one event. False if
     * it was such a repeat and not sent.
     */
    private fun sendIdleWave(detected: String): Boolean {
        val now = System.currentTimeMillis()
        if (lastIdleWaveMs != Long.MIN_VALUE && now - lastIdleWaveMs < WaveDetector.COOLDOWN_MS) {
            Timber.d("$detected, no reply to stop, idle wave already sent")
            return false
        }
        lastIdleWaveMs = now
        Timber.i("$detected, no reply to stop, sent idle wave")
        sendGesture(IDLE_WAVE_GESTURE, IDLE_WAVE_TOUCH_POINTS, 0f, 0f)
        return true
    }

    /** A gesture for Home Assistant's gesture event entity: its name and how many fingers made it. */
    private fun sendGesture(gesture: String, touchPoints: Int, x: Float, y: Float) {
        satellite.sendCustomEvent("gesture",
            buildJsonObject {
                put("gesture", gesture)
                put("touch_points", touchPoints)
                put("x", x)
                put("y", y)
            }
        )
    }

    override fun onEventTriggered(event: Event) {
        var consumed = true
        when (event.eventName) {
            "isMuted" -> {
                try {
                    satellite.muteMicrophone(event.newValue as Boolean)
                } catch (e: Exception) {
                    Timber.e("Error setting muted: ${e.message.toString()}")
                }
            }
            "notificationVolume" -> {
                if (!SoundControl.isDoNotDisturbEnabled(context)) {
                    volumeManager.setVolume(AudioManager.STREAM_NOTIFICATION, event.newValue as Int)
                }
            }
            "musicVolume" -> {
                volumeManager.setVolume(AudioManager.STREAM_MUSIC, event.newValue as Int)
            }
            "alarmVolume" -> {
                volumeManager.setVolume(AudioManager.STREAM_ALARM, event.newValue as Int)
            }
            "wakeWord", "wakeWordSound", "wakeWordThreshold", "wakeWordEngine" -> {
                scope.launch {
                    satellite.restartWakeWordDetection()
                }
            }
            "recognitionError" -> {
                val errorText = event.oldValue as? String ?: ""
                if (errorText.isNotEmpty()) {
                    config.eventBroadcaster.notifyEvent(Event("showToastError", "", errorText))
                }

                if (config.wakeWordSound != "none") {
                    satellite.playErrorSound()
                }
                //audioRoute = AudioRouteOption.DETECT
                satellite.sendDiagnostics(0f, 0f)
            }
            "doNotDisturb" -> {
                volumeManager.setDoNotDisturb(event.newValue as Boolean)
                satellite.sendSetting("do_not_disturb", event.newValue)
            }
            "screenSaver" -> {
                satellite.sendSetting("screen_saver", event.newValue)
            }
            "screenSaverDisableOnTouch" -> {
                satellite.sendSetting("screen_saver_disable_on_touch", event.newValue)
            }
            "currentPath" -> {
                satellite.sendStatus(
                    buildJsonObject {
                        putJsonObject("sensors", {
                            put("current_path", event.newValue.toString())
                        })
                    }
                )
            }
            "screenOn" -> {
                val isOn = event.newValue as Boolean
                satellite.sendSetting("screen_on", isOn)
                if (isOn && config.enableMotionDetection) {
                    // Force restart of camera when screen turns on to ensure recovery
                    scope.launch {
                        satellite.startMotionDetection(delay=1)
                    }
                }
            }
            "motionDetectionMode" -> {
                // The shared CameraController lets motion/face detection run alongside the
                // on-device preview and the RTSP stream, so this no longer needs to defer to
                // cameraStreamActive.
                val mode = event.newValue as String
                if (mode != "none") {
                    scope.launch { satellite.startMotionDetection() }
                } else {
                    scope.launch { satellite.stopMotionDetection() }
                }
            }
            "motion" -> {
                val value = event.newValue as? Boolean ?: true
                config.lastMotion = DateTimeFormatter.ISO_INSTANT.format(Instant.now())
                satellite.sendStatus(
                    buildJsonObject {
                        putJsonObject("sensors", {
                            put("motion_detected", value)
                            if (value) {
                                put("last_motion", config.lastMotion)
                            }
                        })
                    }
                )
            }
            // "Wake on approach": someone is in front of the camera (a face, or someone coming up
            // close), reported like motion, as a sensor.
            "cameraPresence" -> {
                val value = event.newValue as? Boolean ?: false
                satellite.sendStatus(
                    buildJsonObject {
                        putJsonObject("sensors", {
                            put("presence_detected", value)
                        })
                    }
                )
            }
            "lastActivity" -> {
                satellite.sendStatus(
                    buildJsonObject {
                        putJsonObject("sensors", {
                            put("last_activity", config.lastActivity)
                        })
                    }
                )
            }
            "musicPlayerPlayingStatus" -> {
                satellite.sendStatus(
                    buildJsonObject {
                        putJsonObject("media_player", {
                            put("playing", event.newValue as Boolean)
                        })
                    }
                )
            }
            "rtspClientCount" -> {
                satellite.sendStatus(
                    buildJsonObject {
                        putJsonObject("sensors", {
                            put("rtsp_clients", event.newValue as Int)
                        })
                    }
                )
            }
            "updateAvailableWakeWords" -> {
                val infoBuilder = WyomingInfoBuilder(deviceManager)
                satellite.sendEvent("info", infoBuilder.buildInfo())
            }
            "updateCustomFiles" -> {
                satellite.sendCapabilities()
            }
            "gesture" -> {
                val data = event.newValue as? WebViewGestureDetector.GestureEvent
                if (data != null) {
                    sendGesture(data.direction.toString().lowercase(), data.pointers, data.startX, data.startX)
                }
            }
            "wave" -> {
                val wave = event.newValue as? WaveDetection
                if (wave != null) scope.launch { handleWave(wave) }
            }
            // This device's own wake word turned its music down, or back up (LocalWakeDuck).
            LocalWakeDuck.EVENT -> {
                satellite.sendMediaAction(if (event.newValue == true) "duck" else "unduck", "wake_word")
            }
            // Another device in this one's duck group heard its wake word, or finished: reported
            // only while something plays here, as only then does it change anything.
            "remoteWakeWordDetected", "remotePipelineCompleted" -> {
                val message = event.newValue as? VacaBroadcastMessage
                val playing = MusicPlayerService.sInstance?.playingNow == true || config.sendspinPlaying
                if (playing && message?.isRelevantTo(config.duckGroupKey) == true) {
                    satellite.sendMediaAction(
                        if (event.eventName == "remoteWakeWordDetected") "duck" else "unduck",
                        "other_device",
                    )
                }
                consumed = false
            }
            // A wake word vote this device saw: who answered and why, for the "Last wake vote" sensor.
            VacaUdpBroadcast.EVENT_WAKE_VOTE -> {
                val vote = event.newValue as? WakeVote
                if (vote != null) {
                    satellite.sendCustomEvent("wake_vote",
                        buildJsonObject {
                            put("time", DateTimeFormatter.ISO_INSTANT.format(Instant.now()))
                            put("device", config.uuid)
                            put("winner", vote.winner)
                            put("role", vote.role.key)
                            put("rule", vote.rule)
                            put("master", vote.master)
                            vote.wakeWord?.let { put("wake_word", it) }
                            putJsonArray("contenders") {
                                vote.contenders.forEach { c ->
                                    addJsonObject {
                                        put("device", c.device)
                                        put("level_db", c.levelDb)
                                        put("score", c.score)
                                        put("responding", c.responding)
                                        put("near_miss", c.near)
                                        put("winner", c.winner)
                                    }
                                }
                            }
                        }
                    )
                }
            }
            "proximity" -> {
                val value = event.newValue as? Float
                if (value != null) {
                    satellite.sendCustomEvent("proximity",
                        buildJsonObject {
                            put("proximity", value)
                            put("near", value == 0f)
                        }
                    )
                }
            }
            else -> consumed = false
        }
        if (consumed) {
            Timber.d("Event: ${event.eventName} - ${event.newValue}")
        }
    }

    companion object {
        /**
         * The agreed "idle wave" code: a hand wave in front of the camera while nothing is
         * playing. Home Assistant's gesture event entity only takes gesture names from a fixed list
         * (left, right, up, down and their two-way combinations) with 1 to 3 touch points, so the
         * wave borrows a combination no swipe here makes: "left_up" with 3 touch points, which
         * reaches Home Assistant as the event type "left_up_3".
         */
        const val IDLE_WAVE_GESTURE = "left_up"
        const val IDLE_WAVE_TOUCH_POINTS = 3
    }
}
