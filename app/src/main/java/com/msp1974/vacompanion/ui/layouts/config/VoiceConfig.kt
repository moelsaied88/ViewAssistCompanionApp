package com.msp1974.vacompanion.ui.layouts.config

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import com.msp1974.vacompanion.settings.APPConfig
import com.msp1974.vacompanion.ui.VAViewModel

private const val WAKE = "Wake word"

fun voiceConfig(vm: VAViewModel): ConfigSection {
    val c = vm.config
    return ConfigSection(
        "Voice Assistant", Icons.Default.Mic, listOf(
            ConfigItem.Options(WAKE, "Detection engine", null, Icons.Default.Memory,
                key = "wake_word_engine",
                options = friendlyOptions("microwakeword", "openwakeword", "openwakeword_rt") +
                    ConfigOption("livekit", "LiveKit"),
                get = { c.wakeWordEngine }, set = { c.wakeWordEngine = it }),
            ConfigItem.Options(WAKE, "Wake word", "Choices depend on the detection engine", Icons.Default.RecordVoiceOver,
                key = "wake_word",
                optionsProvider = {
                    val engine = c.wakeWordEngine.uppercase()
                    c.availableWakeWords?.get(engine).orEmpty().map { ConfigOption(it.id, friendly(it.id)) }
                        .ifEmpty { listOf(ConfigOption(c.wakeWord, friendly(c.wakeWord))) }
                },
                get = { c.wakeWord }, set = { c.wakeWord = it }),
            ConfigItem.FloatValue(WAKE, "Detection threshold", "How sure the device must be before it responds",
                Icons.Default.Tune, key = "wake_word_threshold", min = 1f, max = 10f, step = 0.5f,
                get = { c.wakeWordThreshold * 10 }, set = { c.wakeWordThreshold = it / 10f }),
            ConfigItem.Options(WAKE, "Wake sound", "Sound played when the wake word is heard", Icons.Default.MusicNote,
                key = "wake_word_sound",
                optionsProvider = {
                    listOf(ConfigOption("none", "None")) +
                        c.availableWakeSounds.map { ConfigOption(it.id, it.name) }
                },
                get = { c.wakeWordSound }, set = { c.wakeWordSound = it }),
            ConfigItem.Toggle(WAKE, "Continue conversation",
                "Keep listening after a reply always.  When off the assistant will keep listening for a response to a question only", Icons.Default.Forum,
                key = "continue_conversation", get = { c.continueConversation }, set = { c.continueConversation = it }),
            ConfigItem.IntValue(WAKE, "Follow-up window",
                "After a reply, keep listening this many seconds for a follow-up without the wake word. Nothing is sent unless you start speaking. 0 turns it off",
                Icons.Default.Timer, key = "follow_up_seconds",
                min = 0, max = APPConfig.MAX_FOLLOW_UP_SECONDS, unit = " s",
                get = { c.followUpSeconds }, set = { c.followUpSeconds = it }),
            ConfigItem.Toggle(WAKE, "Silent replies in do not disturb",
                "While do not disturb is on, show the assistant's reply on the screen and don't speak it. Announcements, timers and alarms still play. No follow-up window opens after a silent reply",
                Icons.Default.DoNotDisturbOn, key = "silent_replies_in_dnd",
                get = { c.silentRepliesInDnd }, set = { c.silentRepliesInDnd = it }),
        )
    )
}
