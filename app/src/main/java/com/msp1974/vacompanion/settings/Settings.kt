package com.msp1974.vacompanion.settings

import com.msp1974.vacompanion.BuildConfig
import com.msp1974.vacompanion.audio.EchoCancellerMode
import com.msp1974.vacompanion.audio.MicGate
import com.msp1974.vacompanion.audio.MicLevelMonitor
import com.msp1974.vacompanion.audio.WakeLevelCalibration
import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Build.UNKNOWN
import android.provider.Settings.Secure
import androidx.preference.PreferenceManager
import androidx.core.content.edit
import com.google.android.gms.common.util.ClientLibraryUtils.getPackageInfo
import com.msp1974.vacompanion.data.AvailableAlarm
import com.msp1974.vacompanion.device.CloseTalkInDark
import com.msp1974.vacompanion.data.AvailableWakeSound
import com.msp1974.vacompanion.utils.Event
import com.msp1974.vacompanion.utils.EventNotifier
import com.msp1974.vacompanion.utils.FirebaseManager
import com.msp1974.vacompanion.utils.Helpers.Companion.round
import kotlin.math.roundToInt
import com.msp1974.vacompanion.utils.Logger
import com.msp1974.vacompanion.wakeword.AvailableWakeWordsType
import kotlinx.serialization.json.*
import java.util.UUID
import javax.inject.Inject
import kotlin.properties.Delegates
import kotlin.reflect.KProperty

enum class BackgroundTaskStatus {
    NOT_STARTED,
    STARTING,
    STARTED,
}

enum class PageLoadingStage {
    NOT_STARTED,
    STARTED,
    AUTHORISING,
    AUTHORISED,
    LOADED,
    AUTH_FAILED,
    AUTH_REQUIRED,
    ERROR
}

class APPConfig @Inject constructor(val context: Context) {
    private val sharedPrefs = PreferenceManager.getDefaultSharedPreferences(context.applicationContext)
    private val log = Logger()
    private val firebase = FirebaseManager.getInstance(context)
    var eventBroadcaster: EventNotifier
    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
        onSharedPreferenceChangedListener(prefs, key)
    }

    init {
        sharedPrefs.registerOnSharedPreferenceChangeListener(prefListener)
        eventBroadcaster = EventNotifier()
    }

    val voiceTuning = VoiceTuningStore(context.getSharedPreferences("voice_tuning_v1", Context.MODE_PRIVATE)) {
        eventBroadcaster.notifyEvent(Event("voiceTuningChanged", false, true))
    }

    // Constant values
    val name = NAME
    //val version = getPackageInfo(context, context.packageName)?.versionName.toString()
    // A test build uses the next port, so it can run next to the released app.
    val serverPort = if (BuildConfig.TEST_BUILD) SERVER_PORT + 2 else SERVER_PORT

    // Versions
    var integrationVersion: String = "0.0.0"
    var minRequiredApkVersion: String = getPackageInfo(context, context.packageName)?.versionName.toString()


    // In memory only settings
    var accessToken: String = ""
    var tokenExpiry: Long = 0


    var initSettings: Boolean = false
    var homeAssistantConnectedIP: String = ""
    var homeAssistantHTTPPort: Int = DEFAULT_HA_HTTP_PORT
    var homeAssistantURL: String = ""
    var homeAssistantDashboard: String = ""

    var sampleRate: Int = 16000
    var audioChannels: Int = 1
    var audioWidth: Int = 2

    //var connectionCount: Int = 0
    var currentActivity: String = ""
    var backgroundTaskRunning: Boolean = false
    var backgroundTaskStatus: BackgroundTaskStatus = BackgroundTaskStatus.NOT_STARTED
    var isRunning: Boolean = false
    var cameraStreamActive: Boolean = false

    // True while Sendspin audio is being streamed to this device. Set by SendspinPlayer so other
    // components (e.g. a set-volume action) can tell whether Sendspin is the thing playing.
    @Volatile
    var sendspinPlaying: Boolean = false
    var settingsOpen: Boolean = false

    // Whether each optional service is actually up (as opposed to just enabled in the settings),
    // set by its manager and shown in Device Info.
    var rtspServerRunning: Boolean by Delegates.observable(false) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }
    var sendspinRunning: Boolean by Delegates.observable(false) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    // Port the Sendspin player is listening on (it takes the first free one from a small range, so
    // it isn't fixed); 0 while the player isn't running. Set by SendspinManager.
    @Volatile
    var sendspinPort: Int = 0

    // Settings changed on the device (Configuration screen) that Home Assistant has not been told
    // about yet, by HA settings key. Latest value wins; the Satellite sends them as soon as it is
    // running, so a change made while HA is disconnected is not lost.
    val pendingHaSettings = java.util.concurrent.ConcurrentHashMap<String, Any>()

    // True while the Bluetooth proxy cannot scan because system Location is off. Set by the scanner.
    var bluetoothProxyLocationOff: Boolean by Delegates.observable(false) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }
    var bluetoothProxyRunning: Boolean by Delegates.observable(false) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var hasRecordAudioPermission: Boolean = false
    var hasPostNotificationPermission: Boolean = false
    var hasWriteExternalStoragePermission: Boolean = false

    // Delegates.observable (unlike its siblings above) so CameraController and the foreground
    // service can react immediately to a permission grant/revoke rather than only on next bind.
    var hasCameraPermission: Boolean by Delegates.observable(false) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var ignoreSSLErrors: Boolean = alwaysIgnoreSSLErrors

    var availableWakeWords: AvailableWakeWordsType? = null
    var availableWakeSounds: List<AvailableWakeSound> = emptyList()
    var availableAlarms: List<AvailableAlarm> = emptyList()

    //In memory settings with change notification
    var useAdvancedGain: Boolean by Delegates.observable(false) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var wakeWordEngine: String by Delegates.observable("openwakeword") { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var wakeWord: String by Delegates.observable(DEFAULT_WAKE_WORD) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var wakeWordSound: String by Delegates.observable(DEFAULT_WAKE_WORD_SOUND) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var alarmSound: String by Delegates.observable(DEFAULT_ALARM_SOUND) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var rawProximitySensorThreshold: Int by Delegates.observable(DEFAULT_RAW_PROXIMITY_THRESHOLD) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    // LiveKit reads this from its scoring thread without rebuilding the wake stream.
    @Volatile
    var wakeWordThreshold: Float = DEFAULT_WAKE_WORD_THRESHOLD
        set(value) {
            val old = field
            field = value
            onValueChangedListener(this::wakeWordThreshold, old, value)
        }

    var continueConversation: Boolean by Delegates.observable(false) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var notificationVolume: Int by Delegates.observable(DEFAULT_NOTIFICATION_VOLUME) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var musicVolume: Int by Delegates.observable(DEFAULT_MUSIC_VOLUME) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var alarmVolume: Int by Delegates.observable(DEFAULT_ALARM_VOLUME) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var duckingVolume: Int by Delegates.observable(DEFAULT_DUCKING_VOLUME) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    // Home Assistant area this device is in, pushed by HA. Used to scope VACA UDP broadcasts.
    var area: String
        get() = this.sharedPrefs.getString("area", "") ?: ""
        set(value) = this.sharedPrefs.edit { putString("area", value.trim()) }

    // Which devices this one ducks with: those in the same HA [DUCK_SCOPE_AREA] (default), those set
    // to the same custom [duckZone], or none at all ([DUCK_SCOPE_DISABLED]). On-device preference
    // that HA can also push.
    var duckScope: String
        get() = this.sharedPrefs.getString("duck_scope", DUCK_SCOPE_AREA)
            ?.takeIf { it == DUCK_SCOPE_ZONE || it == DUCK_SCOPE_DISABLED } ?: DUCK_SCOPE_AREA
        set(value) = this.sharedPrefs.edit { putString("duck_scope", value) }

    /** Whether this device ducks, and is ducked, with others at all: everything but [DUCK_SCOPE_DISABLED]. */
    val groupDuckingEnabled: Boolean
        get() = duckScope != DUCK_SCOPE_DISABLED

    // One of [DUCK_ZONES], used when [duckScope] is [DUCK_SCOPE_ZONE].
    var duckZone: String
        get() = this.sharedPrefs.getString("duck_zone", DUCK_ZONES.first())
            ?.takeIf { it in DUCK_ZONES } ?: DUCK_ZONES.first()
        set(value) = this.sharedPrefs.edit { putString("duck_zone", value.takeIf { it in DUCK_ZONES } ?: DUCK_ZONES.first()) }

    /**
     * Identifies the group of devices this one ducks with; blank when it has none (ducking disabled,
     * or area scope with no area set), so it then never matches another device. The prefix keeps an
     * area and a zone with the same name apart.
     */
    val duckGroupKey: String
        get() = when (duckScope) {
            DUCK_SCOPE_DISABLED -> ""
            DUCK_SCOPE_ZONE -> "zone:${duckZone.lowercase()}"
            else -> area.lowercase().let { if (it.isEmpty()) "" else "area:$it" }
        }

    var isMuted: Boolean by Delegates.observable(DEFAULT_MUTE) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    // Keep the microphone silent until it hears something over this level, in dBFS (MicGate). The lowest
    // value is off. Stored on the device, so it survives a restart; HA can also push it.
    var micMinLevel: Int
        get() = this.sharedPrefs.getInt("mic_min_level", MicGate.OFF_DBFS).coerceIn(MicGate.OFF_DBFS, MicGate.MAX_DBFS)
        set(value) {
            val old = micMinLevel
            this.sharedPrefs.edit { putInt("mic_min_level", value) }
            if (old != micMinLevel) eventBroadcaster.notifyEvent(Event("micMinLevel", old, micMinLevel))
        }

    // Follow-up window: after a reply has played, keep listening this many seconds for a follow-up
    // without the wake word; 0 is off. Stored on the device, so it survives a restart; HA can also
    // push it (follow_up_seconds).
    var followUpSeconds: Int
        get() = this.sharedPrefs.getInt("follow_up_seconds", DEFAULT_FOLLOW_UP_SECONDS).coerceIn(0, MAX_FOLLOW_UP_SECONDS)
        set(value) {
            val old = followUpSeconds
            this.sharedPrefs.edit { putInt("follow_up_seconds", value.coerceIn(0, MAX_FOLLOW_UP_SECONDS)) }
            if (old != followUpSeconds) eventBroadcaster.notifyEvent(Event("followUpSeconds", old, followUpSeconds))
        }

    // Silent replies: while do not disturb is on, the reply to a request is shown as text and not
    // spoken (SilentReply). On by default. Stored on the device; HA can also push it.
    var silentRepliesInDnd: Boolean
        get() = this.sharedPrefs.getBoolean("silent_replies_in_dnd", true)
        set(value) {
            val old = silentRepliesInDnd
            this.sharedPrefs.edit { putBoolean("silent_replies_in_dnd", value) }
            if (old != value) eventBroadcaster.notifyEvent(Event("silentRepliesInDnd", old, value))
        }

    // Turn the microphone right down while the wake sound plays, so a spoken one isn't heard as speech.
    // Stored on the device, so it survives a restart; HA can also push it.
    var suppressWakeSound: Boolean
        get() = this.sharedPrefs.getBoolean("suppress_wake_sound", false)
        set(value) {
            val old = suppressWakeSound
            this.sharedPrefs.edit { putBoolean("suppress_wake_sound", value) }
            if (old != value) eventBroadcaster.notifyEvent(Event("suppressWakeSound", old, value))
        }

    // Cancel the echo of this app's own playback (music, Sendspin, spoken replies) in the
    // microphone, so the wake word is heard while the device is playing. On by default. Stored on
    // the device; read when the microphone is set up, so a change applies from its next start.
    var echoCancellation: Boolean
        get() = this.sharedPrefs.getBoolean("echo_cancellation", true)
        set(value) {
            val old = echoCancellation
            this.sharedPrefs.edit { putBoolean("echo_cancellation", value) }
            if (old != value) eventBroadcaster.notifyEvent(Event("echoCancellation", old, value))
        }

    // Which echo canceller the microphone uses (an [EchoCancellerMode] key): WebRTC's, LocalVQE's
    // neural one, the neural one then WebRTC's (default), or none. Stored on the device; read when
    // the microphone starts, and a change restarts it.
    var echoCanceller: String
        get() = EchoCancellerMode.fromKey(this.sharedPrefs.getString("echo_canceller", null)).key
        set(value) {
            val old = echoCanceller
            this.sharedPrefs.edit { putString("echo_canceller", EchoCancellerMode.fromKey(value).key) }
            if (old != echoCanceller) eventBroadcaster.notifyEvent(Event("echoCanceller", old, echoCanceller))
        }

    /** The echo canceller to use: none when [echoCancellation] is off, else [echoCanceller]. */
    val echoCancellerMode: EchoCancellerMode
        get() = if (!echoCancellation) EchoCancellerMode.OFF else EchoCancellerMode.fromKey(echoCanceller)

    // Barge-in: saying the wake word while the assistant's reply is playing stops the reply and
    // starts a new request. Off, the wake word only stops the reply. On by default. Stored on the
    // device; read at each detection, so a change applies at once.
    var bargeIn: Boolean
        get() = this.sharedPrefs.getBoolean("barge_in", true)
        set(value) {
            val old = bargeIn
            this.sharedPrefs.edit { putBoolean("barge_in", value) }
            if (old != value) eventBroadcaster.notifyEvent(Event("bargeIn", old, value))
        }

    // How much higher than the detection threshold the wake word's score must be to interrupt a
    // reply (barge-in), from 0.00 to [MAX_BARGE_IN_MARGIN]. 0 by default: the usual threshold. Raise
    // it if the reply's own voice sets barge-in off. Stored on the device; read at each detection.
    var bargeInMargin: Float
        get() = this.sharedPrefs.getFloat("barge_in_margin", 0f).coerceIn(0f, MAX_BARGE_IN_MARGIN)
        set(value) {
            val old = bargeInMargin
            val new = value.coerceIn(0f, MAX_BARGE_IN_MARGIN)
            this.sharedPrefs.edit { putFloat("barge_in_margin", new) }
            if (old != new) eventBroadcaster.notifyEvent(Event("bargeInMargin", old, new))
        }

    // Record both built-in microphones (2 channels) and combine them to mono. Only does anything on
    // a device whose built-in microphone records 2 channels. On by default. Stored on the device; a
    // change restarts the microphone.
    var useBothMics: Boolean
        get() = this.sharedPrefs.getBoolean("use_both_mics", true)
        set(value) {
            val old = useBothMics
            this.sharedPrefs.edit { putBoolean("use_both_mics", value) }
            if (old != value) eventBroadcaster.notifyEvent(Event("useBothMics", old, value))
        }

    // Send the wake word's own audio at the start of the pipeline, so Home Assistant can check it.
    // Off by default: it needs an integration that tells Home Assistant how long that audio is.
    var sendWakeWordAudio: Boolean
        get() = this.sharedPrefs.getBoolean("send_wake_word_audio", BuildConfig.TEST_BUILD)
        set(value) {
            val old = sendWakeWordAudio
            this.sharedPrefs.edit { putBoolean("send_wake_word_audio", value) }
            if (old != value) eventBroadcaster.notifyEvent(Event("sendWakeWordAudio", old, value))
        }

    // Skip Home Assistant's check of the wake word when this device is sure of it (see
    // WakeCheckPolicy): Jarvis is ready about 2 s sooner. Borderline detections are still checked.
    // On by default.
    var skipWakeCheckWhenSure: Boolean
        get() = this.sharedPrefs.getBoolean("skip_wake_check_when_sure", true)
        set(value) {
            val old = skipWakeCheckWhenSure
            this.sharedPrefs.edit { putBoolean("skip_wake_check_when_sure", value) }
            if (old != value) eventBroadcaster.notifyEvent(Event("skipWakeCheckWhenSure", old, value))
        }

    // Play the wake sound only on the device that answers, once the devices that heard the wake
    // word have agreed which one that is, so the others stay silent. On by default.
    var chimeOnlyWhenAnswering: Boolean
        get() = this.sharedPrefs.getBoolean("chime_only_when_answering", true)
        set(value) {
            val old = chimeOnlyWhenAnswering
            this.sharedPrefs.edit { putBoolean("chime_only_when_answering", value) }
            if (old != value) eventBroadcaster.notifyEvent(Event("chimeOnlyWhenAnswering", old, value))
        }

    // End quietly, with no error sound, when the wake word was heard but nobody said anything
    // after it (a false wake). On by default.
    var quietWhenNothingSaid: Boolean
        get() = this.sharedPrefs.getBoolean("quiet_when_nothing_said", true)
        set(value) {
            val old = quietWhenNothingSaid
            this.sharedPrefs.edit { putBoolean("quiet_when_nothing_said", value) }
            if (old != value) eventBroadcaster.notifyEvent(Event("quietWhenNothingSaid", old, value))
        }

    // Light up the edges of the screen while the device listens to the user, so a follow-up
    // question (listened for without the wake word) is easy to see. On by default. Stored on the
    // device; the change shows at once (the shared preference change is broadcast by its key).
    var listeningGlow: Boolean
        get() = this.sharedPrefs.getBoolean("listening_glow", true)
        set(value) = this.sharedPrefs.edit { putBoolean("listening_glow", value) }

    var micGain: Int by Delegates.observable(DEFAULT_MIC_GAIN) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }


    var screenBrightness: Float by Delegates.observable(DEFAULT_SCREEN_BRIGHTNESS) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var screenAutoBrightness: Boolean by Delegates.observable(DEFAULT_SCREEN_AUTO_BRIGHTNESS) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var screenAlwaysOn: Boolean by Delegates.observable(false) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var doNotDisturb: Boolean by Delegates.observable(false) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    // Persisted so the UI can pick the right theme at launch, before HA connects and pushes settings.
    var darkMode: Boolean by Delegates.observable(sharedPrefs.getBoolean("dark_mode", false)) { property, oldValue, newValue ->
        if (oldValue != newValue) sharedPrefs.edit { putBoolean("dark_mode", newValue) }
        onValueChangedListener(property, oldValue, newValue)
    }

    var diagnosticsEnabled: Boolean by Delegates.observable(false) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var recordingWakewordEnabled: Boolean by Delegates.observable(false) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var zoomLevel: Int by Delegates.observable(0) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var textSize: Int by Delegates.observable(0) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var screenOnWakeWord: Boolean by Delegates.observable(false) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var screenOnBump: Boolean by Delegates.observable(false) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var screenOnProximity: Boolean by Delegates.observable(false) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var screenOnMotion: Boolean by Delegates.observable(true) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var screenOn: Boolean by Delegates.observable(false) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    // Whether to try to reconnect Wi-Fi if it stays down, including with root (`su`) as a last
    // resort. On-device preference that HA can also push. Turning it back on after being off gives
    // root another chance (see [wifiRootFailed]).
    var enableNetworkRecovery: Boolean
        get() = this.sharedPrefs.getBoolean("enable_network_recovery", true)
        set(value) {
            val wasEnabled = enableNetworkRecovery
            this.sharedPrefs.edit {
                putBoolean("enable_network_recovery", value)
                if (value && !wasEnabled) putBoolean("wifi_root_failed", false)
            }
        }

    // Set when root was refused, missing or didn't answer, so Wi-Fi recovery never asks again
    // (a root manager such as Magisk prompts on every attempt).
    var wifiRootFailed: Boolean
        get() = this.sharedPrefs.getBoolean("wifi_root_failed", false)
        set(value) = this.sharedPrefs.edit { putBoolean("wifi_root_failed", value) }


    // Wave a hand close to the camera to stop the assistant's reply. It never pauses or stops
    // music. Off by default: on the Portals, camera motion set it off falsely and paused music.
    // Works only while motion or face detection has the camera running. Stored on the device under
    // a new key, so a device that had it on (the old default) starts with it off.
    var waveToStop: Boolean
        get() = this.sharedPrefs.getBoolean(WAVE_TO_STOP_KEY, false)
        set(value) {
            val old = waveToStop
            this.sharedPrefs.edit { putBoolean(WAVE_TO_STOP_KEY, value) }
            if (old != value) eventBroadcaster.notifyEvent(Event("waveToStop", old, value))
        }

    // How easily a wave counts: "low", "normal" or "high" (WaveThresholds). High for now, as the
    // stricter settings didn't trigger on a Portal. Read by the camera's analysis on every frame.
    var waveSensitivity: String
        get() = this.sharedPrefs.getString("wave_sensitivity", "high") ?: "high"
        set(value) {
            val old = waveSensitivity
            this.sharedPrefs.edit { putString("wave_sensitivity", value) }
            if (old != value) eventBroadcaster.notifyEvent(Event("waveSensitivity", old, value))
        }

    // "Look to talk": while the camera sees someone looking at the device, the wake word threshold
    // is lowered to [lookToTalkThreshold], and put back 2 s after they were last seen. On by
    // default; works only while motion or face detection has the camera running. Stored on the
    // device; read on every camera frame.
    var lookToTalk: Boolean
        get() = this.sharedPrefs.getBoolean("look_to_talk", true)
        set(value) {
            val old = lookToTalk
            this.sharedPrefs.edit { putBoolean("look_to_talk", value) }
            if (old != value) eventBroadcaster.notifyEvent(Event("lookToTalk", old, value))
        }

    // The wake word threshold while someone looks at the device (0..1, like [wakeWordThreshold]).
    // Only ever lowers the threshold: a value above the usual one does nothing.
    var lookToTalkThreshold: Float
        get() = this.sharedPrefs.getFloat("look_to_talk_threshold", DEFAULT_LOOK_TO_TALK_THRESHOLD)
            .coerceIn(MIN_LOOK_TO_TALK_THRESHOLD, 1f)
        set(value) {
            val old = lookToTalkThreshold
            val new = value.coerceIn(MIN_LOOK_TO_TALK_THRESHOLD, 1f)
            this.sharedPrefs.edit { putFloat("look_to_talk_threshold", new) }
            if (old != new) eventBroadcaster.notifyEvent(Event("lookToTalkThreshold", old, new))
        }

    // The lowered threshold "look to talk" has in force now, or null for the usual one. Set by the
    // camera's analysis, never stored.
    @Volatile
    var lookToTalkActiveThreshold: Float? = null

    /** The wake word threshold in force: [wakeWordThreshold], or lower while someone looks at the device. */
    val detectionThreshold: Float
        get() {
            val usual = wakeWordThreshold
            return lookToTalkActiveThreshold?.let { minOf(it, usual) } ?: usual
        }

    // "Wake on approach": switch the screen on when the camera sees a face or someone coming up
    // close, keep it on while they are there, and tell Home Assistant ("presence_detected"). The
    // usual screen timeout dims it once nobody is seen. On by default; works only while motion or
    // face detection has the camera running.
    var wakeOnApproach: Boolean
        get() = this.sharedPrefs.getBoolean("wake_on_approach", true)
        set(value) {
            val old = wakeOnApproach
            this.sharedPrefs.edit { putBoolean("wake_on_approach", value) }
            if (old != value) eventBroadcaster.notifyEvent(Event("wakeOnApproach", old, value))
        }

    // "Reply volume by distance": play a spoken reply louder for someone far from the device and
    // softer for someone close (by the size of their face), within [replyVolumeRange]. Only the
    // reply's own playback changes, never a device volume; never louder at night. On by default.
    var replyVolumeByDistance: Boolean
        get() = this.sharedPrefs.getBoolean("reply_volume_by_distance", true)
        set(value) {
            val old = replyVolumeByDistance
            this.sharedPrefs.edit { putBoolean("reply_volume_by_distance", value) }
            if (old != value) eventBroadcaster.notifyEvent(Event("replyVolumeByDistance", old, value))
        }

    // How much a reply's volume may change either way, in percent of its usual volume (0..50).
    var replyVolumeRange: Int
        get() = this.sharedPrefs.getInt("reply_volume_range", DEFAULT_REPLY_VOLUME_RANGE).coerceIn(0, MAX_REPLY_VOLUME_RANGE)
        set(value) {
            val old = replyVolumeRange
            val new = value.coerceIn(0, MAX_REPLY_VOLUME_RANGE)
            this.sharedPrefs.edit { putInt("reply_volume_range", new) }
            if (old != new) eventBroadcaster.notifyEvent(Event("replyVolumeRange", old, new))
        }

    // "Close talk in the dark": in a dark room (light sensor), a wake word score just under the
    // threshold counts when it was as loud as only someone right next to the device makes it
    // ([closeTalkMinLevel]). Needs a calibrated microphone. On by default.
    var closeTalkInDark: Boolean
        get() = this.sharedPrefs.getBoolean("close_talk_in_dark", true)
        set(value) {
            val old = closeTalkInDark
            this.sharedPrefs.edit { putBoolean("close_talk_in_dark", value) }
            if (old != value) eventBroadcaster.notifyEvent(Event("closeTalkInDark", old, value))
        }

    // The lowest calibrated mic level, in dB, that counts as close for [closeTalkInDark]. A normal
    // voice at arm's length is -30 dB once calibrated; closer to 0 is louder, so stricter.
    var closeTalkMinLevel: Int
        get() = this.sharedPrefs.getInt("close_talk_min_level", CloseTalkInDark.DEFAULT_MIN_LEVEL_DB)
            .coerceIn(CloseTalkInDark.MIN_LEVEL_SETTING_DB, CloseTalkInDark.MAX_LEVEL_SETTING_DB)
        set(value) {
            val old = closeTalkMinLevel
            val new = value.coerceIn(CloseTalkInDark.MIN_LEVEL_SETTING_DB, CloseTalkInDark.MAX_LEVEL_SETTING_DB)
            this.sharedPrefs.edit { putInt("close_talk_min_level", new) }
            if (old != new) eventBroadcaster.notifyEvent(Event("closeTalkMinLevel", old, new))
        }

    // "Whisper back": a wake word said softly gets a softer reply. Only ever lowers the reply's own
    // playback volume, on top of [replyVolumeByDistance] and its night rule. Needs a calibrated
    // microphone. On by default.
    var whisperBack: Boolean
        get() = this.sharedPrefs.getBoolean("whisper_back", true)
        set(value) {
            val old = whisperBack
            this.sharedPrefs.edit { putBoolean("whisper_back", value) }
            if (old != value) eventBroadcaster.notifyEvent(Event("whisperBack", old, value))
        }

    var enableMotionDetection: Boolean by Delegates.observable(false) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var motionDetectionMode: String by Delegates.observable("none") { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue) // or motion
    }

    var motionDetectionSensitivity: Int by Delegates.observable(0) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var currentPath: String by Delegates.observable("") { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var lastMotion: String by Delegates.observable("") { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var lastActivity: Long by Delegates.observable(0) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var screenTimeout: Int by Delegates.observable(300000) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var bumpSensitivity: Float by Delegates.observable(0.1f) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var screenSaver: Boolean by Delegates.observable(false) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var screenSaverDisableOnTouch: Boolean by Delegates.observable(true) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var screenOrientationMode: String by Delegates.observable("auto") { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var enableQuickActions: Boolean by Delegates.observable(true) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var customFiles: JsonElement by Delegates.observable(buildJsonObject {
        putJsonArray("microwakeword") {}
        putJsonArray("openwakeword") {}
    }) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var rtspEnabled: Boolean by Delegates.observable(true) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var rtspPort: Int by Delegates.observable(DEFAULT_RTSP_PORT) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var rtspResolution: String by Delegates.observable(DEFAULT_RTSP_RESOLUTION) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var rtspFps: Int by Delegates.observable(DEFAULT_RTSP_FPS) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var rtspBitrate: Int by Delegates.observable(DEFAULT_RTSP_BITRATE) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    // Lower = a client joining or resyncing waits less time for a keyframe, at the cost of a
    // slightly higher bitrate. Keep in sync with rtsp_keyframe_interval in processSettings.
    var rtspKeyframeIntervalSecs: Float by Delegates.observable(DEFAULT_RTSP_KEYFRAME_INTERVAL_SECS) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var rtspUsername: String by Delegates.observable("") { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    var rtspPassword: String by Delegates.observable("") { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    // -1 = automatically let Android/AudioManager pick the output; otherwise an
    // AudioDeviceInfo.id (see AudioOutputRouter, which resolves this into an actual device for
    // every player to route to). Settable via the Wyoming settings push (audio_output) or the
    // on-device quick actions menu - both just assign this same property.
    var audioOutputId: Int by Delegates.observable(DEFAULT_AUDIO_OUTPUT_ID) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    // -1 = AudioInRouter's normal auto-selection logic (USB > Bluetooth > Wired > built-in);
    // otherwise an AudioDeviceInfo.id to force as the microphone, falling back to auto-selection
    // if that device isn't currently connected. Settable via the Wyoming settings push
    // (audio_input).
    var audioInputId: Int by Delegates.observable(DEFAULT_AUDIO_INPUT_ID) { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }

    // Recording mode for the built-in mic: "auto" keeps the normal choice, otherwise one of
    // voice_recognition, mic, unprocessed, voice_communication or camcorder. Settable via the
    // Wyoming settings push (audio_source), to compare how each mode sounds on a device.
    var audioSourceMode: String by Delegates.observable("auto") { property, oldValue, newValue ->
        onValueChangedListener(property, oldValue, newValue)
    }


    // SharedPreferences
    var canSetScreenWritePermission: Boolean
        get() = this.sharedPrefs.getBoolean("can_set_screen_write_permission", true)
        set(value) = this.sharedPrefs.edit { putBoolean("can_set_screen_write_permission", value) }

    // Packages shown on the app launcher page, in order. Local to this device (not shared with HA).
    var launcherApps: List<String>
        get() = this.sharedPrefs.getString("launcher_apps", "")?.split('\n')?.filter { it.isNotBlank() } ?: emptyList()
        set(value) = this.sharedPrefs.edit { putString("launcher_apps", value.joinToString("\n")) }

    var canSetNotificationPolicyAccess: Boolean
        get() = this.sharedPrefs.getBoolean("can_set_notification_policy_access", true)
        set(value) = this.sharedPrefs.edit { putBoolean("can_set_notification_policy_access", value) }

    // True once the background services have started for the first time. Installs that pre-date
    // this setting already have a uuid stored, so they are marked onboarded on first read.
    var onboarded: Boolean
        get() {
            if (!this.sharedPrefs.contains("onboarded") && pairedDeviceId.isNotEmpty()) {
                this.sharedPrefs.edit { putBoolean("onboarded", true) }
            }
            return this.sharedPrefs.getBoolean("onboarded", false)
        }
        set(value) = this.sharedPrefs.edit { putBoolean("onboarded", value) }

    var uuid: String
        get() = this.sharedPrefs.getString("uuid", "") ?: ""
        set(value) = this.sharedPrefs.edit { putString("uuid", value) }

    var refreshToken: String
        get() = this.sharedPrefs.getString("refresh_token", "") ?: ""
        set(value) = this.sharedPrefs.edit { putString("refresh_token", value) }

    var pairedDeviceId: String
        get() = this.sharedPrefs.getString("paired_device_id", "") ?: ""
        set(value) = this.sharedPrefs.edit { putString("paired_device_id", value) }

    var alwaysIgnoreSSLErrors: Boolean
        get() = this.sharedPrefs.getBoolean("always_ignore_ssl_errors", false)
        set(value) = this.sharedPrefs.edit { putBoolean("always_ignore_ssl_errors", value) }

    var bluetoothMicEnabled: Boolean
        get() = this.sharedPrefs.getBoolean("bluetooth_mic_enabled", false)
        set(value) = this.sharedPrefs.edit { putBoolean("bluetooth_mic_enabled", value) }

    // On-device-only display preference (not HA-driven, unlike rtspEnabled etc.) - whether to
    // show the on-screen indicator while the RTSP stream has one or more connections.
    var showRtspStreamingIndicator: Boolean
        get() = this.sharedPrefs.getBoolean("show_rtsp_streaming_indicator", true)
        set(value) = this.sharedPrefs.edit { putBoolean("show_rtsp_streaming_indicator", value) }

    // Whether the Android status bar is shown. Off (hidden) is the kiosk default. HA-pushed only.
    // The navigation bar stays hidden either way.
    var showStatusBar: Boolean
        get() = this.sharedPrefs.getBoolean("show_status_bar", false)
        set(value) = this.sharedPrefs.edit { putBoolean("show_status_bar", value) }

    // Whether to run the Sendspin player (this device appears as a synchronised audio output to
    // Music Assistant / Home Assistant). On-device preference that can also be pushed by HA, so it
    // is persisted rather than only held in memory.
    var sendspinEnabled: Boolean
        get() = this.sharedPrefs.getBoolean("sendspin_enabled", false)
        set(value) = this.sharedPrefs.edit { putBoolean("sendspin_enabled", value) }

    // Which Music Assistant (Sendspin) server this device accepts, as the URL HA gives for it (e.g.
    // http://192.168.200.240:8095), or blank for Auto: whichever server connects first. Pushed by
    // HA only, and persisted so it applies after a reboot before HA has reconnected.
    var sendspinPreferredServer: String
        get() = this.sharedPrefs.getString("sendspin_preferred_server", "") ?: ""
        set(value) = this.sharedPrefs.edit { putString("sendspin_preferred_server", value.trim()) }

    // Whether to run the Home Assistant Bluetooth proxy (this device appears as an ESPHome node that
    // forwards BLE advertisements and GATT connections). On-device preference that can also be
    // pushed by HA, so it is persisted rather than only held in memory.
    var bluetoothProxyEnabled: Boolean
        get() = this.sharedPrefs.getBoolean("bluetooth_proxy_enabled", false)
        set(value) = this.sharedPrefs.edit { putBoolean("bluetooth_proxy_enabled", value) }

    // Whether to show the on-screen now-playing player while Sendspin audio is playing. Separate
    // from sendspinEnabled: the audio can play without the overlay. On-device preference that HA
    // can also push; on unless turned off.
    // Experimental: whether this device takes part in wake word arbitration, reporting what it hears
    // to the master and abiding by its decision. Off, it answers every wake word it hears. On-device
    // preference that HA can also push; on unless turned off.
    var wakeWordArbitrationEnabled: Boolean
        get() = this.sharedPrefs.getBoolean("wake_word_arbitration", true)
        set(value) = this.sharedPrefs.edit { putBoolean("wake_word_arbitration", value) }

    // Whether each wake word vote this device sees (who answered and why) is sent to Home
    // Assistant for its "Last wake vote" sensor. On unless turned off.
    var wakeVoteReport: Boolean
        get() = this.sharedPrefs.getBoolean("wake_vote_report", true)
        set(value) = this.sharedPrefs.edit { putBoolean("wake_vote_report", value) }

    // Whether how loud each wake word reached this device (after gain control and mic gain) is sent
    // to Home Assistant for its "Wake mic level" sensor, which an automation can use to set
    // mic_gain. On unless turned off.
    var wakeMicLevelReport: Boolean
        get() = this.sharedPrefs.getBoolean("wake_mic_level_report", true)
        set(value) = this.sharedPrefs.edit { putBoolean("wake_mic_level_report", value) }

    var sendspinOverlayEnabled: Boolean
        get() = this.sharedPrefs.getBoolean("sendspin_overlay_enabled", false)
        set(value) = this.sharedPrefs.edit { putBoolean("sendspin_overlay_enabled", value) }

    // Extra rotation (0, 90, 180 or 270 degrees) applied to the camera image - the RTSP stream and
    // the on-device preview - on top of the automatic orientation, for a device whose camera
    // orientation is reported wrongly. On-device preference that HA can also push.
    /**
     * How much is added to this device's measured wake word level so it can be compared with other
     * devices' (microphones differ in sensitivity). Set by the calibration wizard; 0 until then.
     * On-device only: Home Assistant isn't told.
     */
    /**
     * Whether the microphone has been calibrated, so [wakeLevelOffsetDb] means
     * something. A device that saved an offset before this was kept separately counts as calibrated.
     */
    var wakeLevelCalibrated: Boolean
        get() = this.sharedPrefs.getBoolean("wake_level_calibrated", this.sharedPrefs.getFloat("wake_level_offset_db", 0f) != 0f)
        set(value) {
            val old = wakeLevelCalibrated
            this.sharedPrefs.edit { putBoolean("wake_level_calibrated", value) }
            if (old != value) eventBroadcaster.notifyEvent(Event("wakeLevelCalibrated", old, value))
        }

    var wakeLevelOffsetDb: Float
        get() = this.sharedPrefs.getFloat("wake_level_offset_db", 0f)
        set(value) {
            val old = wakeLevelOffsetDb
            val new = value.coerceIn(-WakeLevelCalibration.MAX_OFFSET_DB, WakeLevelCalibration.MAX_OFFSET_DB)
            this.sharedPrefs.edit { putFloat("wake_level_offset_db", new) }
            if (old != new) eventBroadcaster.notifyEvent(Event("wakeLevelOffsetDb", old, new))
        }

    /** Collects the readings for the wake level calibration wizard. Not stored. */
    val wakeLevelCalibration = WakeLevelCalibration()

    var cameraRotationOffset: Int
        get() = this.sharedPrefs.getInt("camera_rotation_offset", 0)
        set(value) = this.sharedPrefs.edit {
            putInt("camera_rotation_offset", (((value % 360) + 360) % 360) / 90 * 90)
        }

    /** Flips the camera image left to right, in the on-device preview and in the RTSP stream. */
    var cameraMirror: Boolean
        get() = this.sharedPrefs.getBoolean("camera_mirror", false)
        set(value) {
            val old = cameraMirror
            this.sharedPrefs.edit { putBoolean("camera_mirror", value) }
            if (old != value) eventBroadcaster.notifyEvent(Event("cameraMirror", old, value))
        }

    fun processSettings(settingString: String) {
        val settings = Json.parseToJsonElement(settingString).jsonObject

        settings["ha_port"]?.jsonPrimitive?.intOrNull?.let { homeAssistantHTTPPort = it }
        settings["ha_url"]?.jsonPrimitive?.contentOrNull?.let { homeAssistantURL = it }
        settings["ha_dashboard"]?.jsonPrimitive?.contentOrNull?.let { homeAssistantDashboard = it }
        settings["advanced_gain"]?.jsonPrimitive?.booleanOrNull?.let { useAdvancedGain = it }
        settings["wake_word_engine"]?.jsonPrimitive?.contentOrNull?.let { wakeWordEngine = it }
        settings["wake_word"]?.jsonPrimitive?.contentOrNull?.let { wakeWord = it }
        settings["wake_word_sound"]?.jsonPrimitive?.contentOrNull?.let { wakeWordSound = it }
        settings["alarm_sound"]?.jsonPrimitive?.contentOrNull?.let { alarmSound = it }
        settings["wake_word_threshold"]?.jsonPrimitive?.floatOrNull?.let(WakeScale::threshold)?.let {
            wakeWordThreshold = it
        }
        settings["raw_proximity_threshold"]?.jsonPrimitive?.intOrNull?.let { rawProximitySensorThreshold = it }
        settings["notification_volume"]?.jsonPrimitive?.floatOrNull?.let { notificationVolume = it.toInt() }
        settings["music_volume"]?.jsonPrimitive?.floatOrNull?.let { musicVolume = it.toInt() }
        settings["alarm_volume"]?.jsonPrimitive?.floatOrNull?.let { alarmVolume = it.toInt() }
        settings["ducking_volume"]?.jsonPrimitive?.floatOrNull?.let { duckingVolume = it.toInt() }
        settings["area"]?.jsonPrimitive?.contentOrNull?.let { area = it }
        settings["duck_scope"]?.jsonPrimitive?.contentOrNull?.let { duckScope = it }
        settings["duck_zone"]?.jsonPrimitive?.contentOrNull?.let { duckZone = it }
        settings["mic_gain"]?.jsonPrimitive?.intOrNull?.let { micGain = it }
        settings["mute"]?.jsonPrimitive?.booleanOrNull?.let { isMuted = it }
        settings["screen_brightness"]?.jsonPrimitive?.floatOrNull?.let { screenBrightness = it / 100 }
        settings["screen_auto_brightness"]?.jsonPrimitive?.booleanOrNull?.let { screenAutoBrightness = it }
        settings["screen_always_on"]?.jsonPrimitive?.booleanOrNull?.let { screenAlwaysOn = it }
        settings["do_not_disturb"]?.jsonPrimitive?.booleanOrNull?.let { doNotDisturb = it }
        settings["dark_mode"]?.jsonPrimitive?.booleanOrNull?.let { darkMode = it }
        settings["diagnostics_enabled"]?.jsonPrimitive?.booleanOrNull?.let { diagnosticsEnabled = it }
        settings["integration_version"]?.jsonPrimitive?.contentOrNull?.let { integrationVersion = it }
        settings["min_required_apk_version"]?.jsonPrimitive?.contentOrNull?.let { minRequiredApkVersion = it }
        settings["zoom_level"]?.jsonPrimitive?.intOrNull?.let { zoomLevel = it }
        settings["text_size"]?.jsonPrimitive?.intOrNull?.let { textSize = it }
        settings["screen_on_wake_word"]?.jsonPrimitive?.booleanOrNull?.let { screenOnWakeWord = it }
        settings["screen_on_bump"]?.jsonPrimitive?.booleanOrNull?.let { screenOnBump = it }
        settings["screen_on_proximity"]?.jsonPrimitive?.booleanOrNull?.let { screenOnProximity = it }
        settings["screen_on_motion"]?.jsonPrimitive?.booleanOrNull?.let { screenOnMotion = it }
        settings["screen_on"]?.jsonPrimitive?.booleanOrNull?.let { screenOn = it }
        settings["enable_network_recovery"]?.jsonPrimitive?.booleanOrNull?.let { enableNetworkRecovery = it }
        settings["motion_detection_mode"]?.jsonPrimitive?.contentOrNull?.let {
            motionDetectionMode = it
            enableMotionDetection = it != "none"
        }
        settings["motion_detection_sensitivity"]?.jsonPrimitive?.intOrNull?.let { motionDetectionSensitivity = it }
        settings["screen_timeout"]?.jsonPrimitive?.intOrNull?.let { screenTimeout = it * 1000 }
        settings["bump_sensitivity"]?.jsonPrimitive?.floatOrNull?.let { bumpSensitivity = it / 10 }
        settings["screen_saver"]?.jsonPrimitive?.booleanOrNull?.let { screenSaver = it }
        settings["screen_saver_disable_on_touch"]?.jsonPrimitive?.booleanOrNull?.let { screenSaverDisableOnTouch = it }
        settings["screen_orientation_mode"]?.jsonPrimitive?.contentOrNull?.let { screenOrientationMode = it }
        settings["continue_conversation"]?.jsonPrimitive?.booleanOrNull?.let { continueConversation = it }
        // A number entity may send it as 5.0.
        settings["follow_up_seconds"]?.jsonPrimitive?.doubleOrNull?.let { followUpSeconds = kotlin.math.round(it).toInt() }
        settings["suppress_wake_sound"]?.jsonPrimitive?.booleanOrNull?.let { suppressWakeSound = it }
        settings["silent_replies_in_dnd"]?.jsonPrimitive?.booleanOrNull?.let { silentRepliesInDnd = it }
        settings["barge_in"]?.jsonPrimitive?.booleanOrNull?.let { bargeIn = it }
        settings["barge_in_margin"]?.jsonPrimitive?.floatOrNull?.let { bargeInMargin = it.round(2) }
        settings["use_both_mics"]?.jsonPrimitive?.booleanOrNull?.let { useBothMics = it }
        settings["look_to_talk"]?.jsonPrimitive?.booleanOrNull?.let { lookToTalk = it }
        // In tenths like wake_word_threshold (6.5 = 0.65); a value of 1 or less is taken as is.
        settings["look_to_talk_threshold"]?.jsonPrimitive?.floatOrNull?.let {
            lookToTalkThreshold = ((if (it > 1f) it / 10 else it) * 100).roundToInt() / 100f
        }
        settings["wake_on_approach"]?.jsonPrimitive?.booleanOrNull?.let { wakeOnApproach = it }
        settings["reply_volume_by_distance"]?.jsonPrimitive?.booleanOrNull?.let { replyVolumeByDistance = it }
        settings["reply_volume_range"]?.jsonPrimitive?.floatOrNull?.let { replyVolumeRange = it.roundToInt() }
        settings["close_talk_in_dark"]?.jsonPrimitive?.booleanOrNull?.let { closeTalkInDark = it }
        settings["close_talk_min_level"]?.jsonPrimitive?.floatOrNull?.let { closeTalkMinLevel = it.roundToInt() }
        settings["whisper_back"]?.jsonPrimitive?.booleanOrNull?.let { whisperBack = it }
        settings["send_wake_word_audio"]?.jsonPrimitive?.booleanOrNull?.let { sendWakeWordAudio = it }
        settings["skip_wake_check_when_sure"]?.jsonPrimitive?.booleanOrNull?.let { skipWakeCheckWhenSure = it }
        settings["chime_only_when_answering"]?.jsonPrimitive?.booleanOrNull?.let { chimeOnlyWhenAnswering = it }
        settings["quiet_when_nothing_said"]?.jsonPrimitive?.booleanOrNull?.let { quietWhenNothingSaid = it }
        settings["mic_min_level"]?.jsonPrimitive?.intOrNull?.let { micMinLevel = it }
        settings["quick_actions"]?.jsonPrimitive?.booleanOrNull?.let { enableQuickActions = it }
        settings["custom_files"]?.let { customFiles = it }
        settings["rtsp_enabled"]?.jsonPrimitive?.booleanOrNull?.let { rtspEnabled = it }
        settings["rtsp_port"]?.jsonPrimitive?.intOrNull?.let { rtspPort = it }
        settings["rtsp_resolution"]?.jsonPrimitive?.contentOrNull?.let { rtspResolution = it }
        settings["rtsp_fps"]?.jsonPrimitive?.intOrNull?.let { rtspFps = it }
        settings["rtsp_bitrate"]?.jsonPrimitive?.intOrNull?.let { rtspBitrate = it }
        // Seconds, and may be a fraction (0.5 = a keyframe twice a second); 0.1 is the shortest.
        settings["rtsp_keyframe_interval"]?.jsonPrimitive?.floatOrNull?.let { rtspKeyframeIntervalSecs = it.coerceIn(0.1f, 10f) }
        settings["rtsp_username"]?.jsonPrimitive?.contentOrNull?.let { rtspUsername = it }
        settings["rtsp_password"]?.jsonPrimitive?.contentOrNull?.let { rtspPassword = it }
        settings["audio_output"]?.jsonPrimitive?.intOrNull?.let { audioOutputId = it }
        settings["audio_input"]?.jsonPrimitive?.intOrNull?.let { audioInputId = it }
        settings["audio_source"]?.jsonPrimitive?.contentOrNull?.let { audioSourceMode = it }
        settings["sendspin_enabled"]?.jsonPrimitive?.booleanOrNull?.let { sendspinEnabled = it }
        settings["sendspin_preferred_server"]?.jsonPrimitive?.contentOrNull?.let { sendspinPreferredServer = it }
        settings["sendspin_overlay_enabled"]?.jsonPrimitive?.booleanOrNull?.let { sendspinOverlayEnabled = it }
        settings["wake_word_arbitration"]?.jsonPrimitive?.booleanOrNull?.let { wakeWordArbitrationEnabled = it }
        settings["wake_vote_report"]?.jsonPrimitive?.booleanOrNull?.let { wakeVoteReport = it }
        settings["wake_mic_level_report"]?.jsonPrimitive?.booleanOrNull?.let { wakeMicLevelReport = it }
        settings["bluetooth_proxy_enabled"]?.jsonPrimitive?.booleanOrNull?.let { bluetoothProxyEnabled = it }
        settings["camera_rotation_offset"]?.jsonPrimitive?.intOrNull?.let { cameraRotationOffset = it }
        settings["camera_mirror"]?.jsonPrimitive?.booleanOrNull?.let { cameraMirror = it }
        settings["show_status_bar"]?.jsonPrimitive?.booleanOrNull?.let { showStatusBar = it }

        initSettings = true
        firebase.addToCrashLog("Settings update")
    }

    @SuppressLint("HardwareIds")
    private fun getUUID(): String {
        if (Build.SERIAL != UNKNOWN) {
            if (Build.MANUFACTURER.lowercase() != "google") {
                return "${Build.MANUFACTURER}-${Build.SERIAL}".lowercase()
            } else {
                return "${Build.SERIAL}".lowercase()
            }
        }
        val aId = Secure.getString(context.applicationContext.contentResolver, Secure.ANDROID_ID)
        if (aId != null) {
            return aId.slice(0..8)
        }
        val uid = UUID.randomUUID().toString()
        return uid.slice(0..8)

    }

    // Before onboarding existed the uuid defaulted to getUUID() without ever being saved, so
    // upgraded installs can have no stored value yet still be using that derived id. Adopt and
    // persist it for any install that is already onboarded or has been paired, so its identity
    // is kept. Fresh installs return "" and go through onboarding.
    fun storedOrLegacyUuid(): String {
        val stored = this.sharedPrefs.getString("uuid", "") ?: ""
        if (stored.isNotEmpty()) return stored
        val alreadyOnboarded = this.sharedPrefs.getBoolean("onboarded", false)
        val legacyInstall = !this.sharedPrefs.contains("onboarded") && this.sharedPrefs.contains("paired_device_id")
        if (!alreadyOnboarded && !legacyInstall) return ""
        return getUUID().also { id -> this.sharedPrefs.edit { putString("uuid", id) } }
    }

    fun onSharedPreferenceChangedListener(prefs: SharedPreferences, key: String?) {
        log.d("SharedPreference changed: $key")
        val event = Event(key.toString(), "", "")
        firebase.addToCrashLog("${key.toString()} changed")
        eventBroadcaster.notifyEvent(event)
        // The event above carries no old/new value, so UI that only reacts to a changed value
        // (the Configuration screen) would miss it. This one differs by carrying the key.
        eventBroadcaster.notifyEvent(Event("preferenceChanged", "", key.toString()))
    }

    fun onValueChangedListener(property: KProperty<*>, oldValue: Any, newValue: Any) {
        if (oldValue != newValue) {
            val event = Event(property.name, oldValue, newValue)
            firebase.addToCrashLog("${property.name} changed from $oldValue to $newValue")
            eventBroadcaster.notifyEvent(event)
        }
    }

    companion object {
        // "wave_to_stop" held the old setting, on by default; the new key starts every device off.
        const val WAVE_TO_STOP_KEY = "wave_to_stop_v2"
        const val NAME = "VACA"
        const val SERVER_PORT = 10800
        const val DEFAULT_HA_HTTP_PORT = 8123
        const val DEFAULT_RAW_PROXIMITY_THRESHOLD = 300
        const val DEFAULT_WAKE_WORD = "hey_jarvis"
        const val DEFAULT_WAKE_WORD_SOUND = "none"
        const val DEFAULT_ALARM_SOUND = "alarm_sound"
        const val DEFAULT_WAKE_WORD_THRESHOLD = 0.6f
        const val MAX_BARGE_IN_MARGIN = 0.15f
        const val DEFAULT_LOOK_TO_TALK_THRESHOLD = 0.65f
        const val MIN_LOOK_TO_TALK_THRESHOLD = 0.3f
        const val DEFAULT_REPLY_VOLUME_RANGE = 25
        const val MAX_REPLY_VOLUME_RANGE = 50
        const val DEFAULT_FOLLOW_UP_SECONDS = 5
        const val MAX_FOLLOW_UP_SECONDS = 30
        const val DEFAULT_NOTIFICATION_VOLUME = 10
        const val DEFAULT_MUSIC_VOLUME = 10
        const val DEFAULT_ALARM_VOLUME = 10
        const val DEFAULT_SCREEN_BRIGHTNESS = 0.5f
        const val DEFAULT_SCREEN_AUTO_BRIGHTNESS = true
        const val DEFAULT_DUCKING_VOLUME = 2
        const val DUCK_SCOPE_AREA = "area"
        const val DUCK_SCOPE_ZONE = "zone"
        const val DUCK_SCOPE_DISABLED = "disabled"
        val DUCK_ZONES = (1..10).map { "Zone$it" }
        const val DEFAULT_MUTE = false
        const val DEFAULT_MIC_GAIN = 0
        const val DEFAULT_RTSP_PORT = 8554
        const val DEFAULT_RTSP_RESOLUTION = "720p"
        const val DEFAULT_RTSP_FPS = 15
        const val DEFAULT_RTSP_BITRATE = 2_000_000
        const val DEFAULT_RTSP_KEYFRAME_INTERVAL_SECS = 1f
        const val DEFAULT_AUDIO_OUTPUT_ID = -1
        const val DEFAULT_AUDIO_INPUT_ID = -1
        const val GITHUB_API_URL = "https://api.github.com/repos/msp1974/ViewAssist_Companion_App/releases"
        const val GITHUB_RELEASES_URL = "https://github.com/msp1974/ViewAssist_Companion_App/releases"
    }
}
