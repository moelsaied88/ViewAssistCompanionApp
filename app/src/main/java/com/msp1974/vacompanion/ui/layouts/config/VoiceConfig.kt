package com.msp1974.vacompanion.ui.layouts.config

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import com.msp1974.vacompanion.settings.APPConfig
import com.msp1974.vacompanion.settings.VoiceControl
import com.msp1974.vacompanion.settings.VoiceTuningStore
import com.msp1974.vacompanion.settings.WakeScale
import com.msp1974.vacompanion.ui.VAViewModel
import java.util.Locale

private const val WAKE = "Wake word"

private const val LOCAL = "Listening on this device"

// This is an accidental-edit guard, not authentication. A stale slider or reset cannot
// commit after this visit ends, even if another visit starts on the same device.
internal class ListeningVisit(private val store: VoiceTuningStore) {
    private var open = true
    fun close() { open = false }
    fun set(control: VoiceControl, value: Int) { if (open) store.set(control, value) }
    fun reset() { if (open) store.reset() }
}

internal fun ConfigSection.withListeningEntry(open: () -> Unit): ConfigSection =
    ConfigSection(title, icon, listOf(
        ConfigItem.Action("Voice assistant", "Edit local listening",
            "Show six advanced controls in Voice Assistant until you leave the page. Changes can affect follow-ups.",
            Icons.Default.Tune, onClick = { open() }),
    ) + items)

internal fun voiceConfig(
    vm: VAViewModel, audio: ConfigSection, experimental: ConfigSection, visit: ListeningVisit? = null,
): ConfigSection {
    val c = vm.config
    val tuning = c.voiceTuning

    // Share the original rows, including their availability checks and HA unit conversions.
    val advanced = if (visit == null) emptyList() else experimental.items
    val inputs = (audio.items + advanced).filter {
        when (it) {
            is ConfigItem.IntValue -> it.key in setOf("mic_gain", "mic_min_level", "ducking_volume")
            is ConfigItem.Options -> it.key == "echo_canceller"
            is ConfigItem.Toggle -> it.key in setOf("echo_cancellation", "barge_in", "use_both_mics",
                "suppress_wake_sound", "chime_only_when_answering", "quiet_when_nothing_said", "listening_glow")
            is ConfigItem.FloatValue -> it.key == "look_to_talk_threshold"
            else -> false
        }
    }
    fun local(control: VoiceControl, label: String, detail: String, unit: String = " ms") =
        ConfigItem.IntValue(LOCAL, label, "Default ${control.initial}$unit. $detail",
            Icons.Default.Tune, key = null, min = control.min, max = control.max, step = control.step,
            unit = unit, get = { tuning.current[control] }, set = { visit?.set(control, it) })
    return ConfigSection(
        "Voice Assistant", Icons.Default.Mic, listOf(
            ConfigItem.Options(WAKE, "Detection engine", null, Icons.Default.Memory,
                key = "wake_word_engine",
                options = friendlyOptions("microwakeword", "openwakeword", "openwakeword_rt") +
                    ConfigOption("livekit", "LiveKit"),
                get = { c.wakeWordEngine }, set = { c.wakeWordEngine = it }),
            ConfigItem.Action(WAKE, "Room profiles",
                "View each room’s wake scores. Changes require Home Assistant administrator access.",
                Icons.Default.Tune, onClick = { openRoomProfiles(vm) }),
            ConfigItem.Options(WAKE, "Wake word", "Choices depend on the detection engine", Icons.Default.RecordVoiceOver,
                key = "wake_word",
                optionsProvider = {
                    val engine = c.wakeWordEngine.uppercase()
                    c.availableWakeWords?.get(engine).orEmpty().map { ConfigOption(it.id, friendly(it.id)) }
                        .ifEmpty { listOf(ConfigOption(c.wakeWord, friendly(c.wakeWord))) }
                },
                get = { c.wakeWord }, set = { c.wakeWord = it }),
            ConfigItem.Info(WAKE, "Base wake score",
                "Home Assistant can replace this value as the room or playback changes. Look to talk can lower it.",
                Icons.Default.GraphicEq, value = { String.format(Locale.US, "%.2f", c.wakeWordThreshold) }),
            ConfigItem.FloatValue(WAKE, "Detection threshold",
                "Lower values can pick up more calls and more false wakes. Divide by ten for the score.",
                Icons.Default.Tune, key = "wake_word_threshold", min = 1f, max = 10f, step = 0.1f,
                get = { WakeScale.slider(c.wakeWordThreshold) },
                set = { value -> WakeScale.threshold(value)?.let { c.wakeWordThreshold = it } }),
            ConfigItem.Options(WAKE, "Wake sound", "Sound played when the wake word is heard", Icons.Default.MusicNote,
                key = "wake_word_sound",
                optionsProvider = {
                    listOf(ConfigOption("none", "None")) +
                        c.availableWakeSounds.map { ConfigOption(it.id, it.name) }
                },
                get = { c.wakeWordSound }, set = { c.wakeWordSound = it }),
            ConfigItem.Toggle(WAKE, "Continue conversation",
                "When off, only listen for a reply if the assistant asks a question.", Icons.Default.Forum,
                key = "continue_conversation", get = { c.continueConversation }, set = { c.continueConversation = it }),
            ConfigItem.IntValue(WAKE, "Follow-up window",
                "Listen this long for more speech without the wake word. Set to zero to turn it off.",
                Icons.Default.Timer, key = "follow_up_seconds",
                min = 0, max = APPConfig.MAX_FOLLOW_UP_SECONDS, unit = " s",
                get = { c.followUpSeconds }, set = { c.followUpSeconds = it }),
            ConfigItem.Toggle(WAKE, "Silent replies in do not disturb",
                "While do not disturb is on, show the assistant's reply on the screen and don't speak it. Announcements, timers and alarms still play. No follow-up window opens after a silent reply",
                Icons.Default.DoNotDisturbOn, key = "silent_replies_in_dnd",
                get = { c.silentRepliesInDnd }, set = { c.silentRepliesInDnd = it }),
            ConfigItem.Info(LOCAL, "Local adjustments",
                if (visit == null) "To make changes, go to Experimental → Edit local listening."
                else "Keep defaults during comparisons. Shorter speech or lower margins can admit other voices.",
                Icons.Default.Settings, value = { "${tuning.current.changed} changed" }),
        ) + (if (visit == null) emptyList() else listOf(
            local(VoiceControl.GATE_HOLD, "Microphone hold",
                "Keep quiet word endings after sound crosses the minimum microphone level. Only applies with the gate on."),
            local(VoiceControl.ONSET, "Follow-up speech",
                "Minimum speech after a reply in a quiet room, checked in 80 ms blocks."),
            local(VoiceControl.NOISY_ONSET, "Follow-up speech in noise",
                "Minimum speech in noise, checked in 80 ms blocks. Raise to reject short sounds."),
            local(VoiceControl.GAP, "Pause between syllables",
                "Allow this much silence while deciding if a follow-up has started."),
            local(VoiceControl.MARGIN, "Speech above background",
                "How far speech must rise above background noise. Lower values can pick up other voices.", " dB"),
            local(VoiceControl.SETTLE, "Echo settling time",
                "Ignore the end of the reply before listening for more speech."),
            ConfigItem.Action(LOCAL, "Reset local adjustments",
                "Restore these six controls. Leave wake score, gain and Home Assistant settings unchanged.",
                Icons.Default.Restore, onClick = { visit.reset() }),
        )) + inputs
    )
}
