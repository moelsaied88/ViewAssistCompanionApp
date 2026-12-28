package com.msp1974.vacompanion.ui.layouts.config

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import com.msp1974.vacompanion.audio.EchoCancellerMode
import com.msp1974.vacompanion.audio.MicGate
import com.msp1974.vacompanion.device.CloseTalkInDark
import com.msp1974.vacompanion.settings.APPConfig
import com.msp1974.vacompanion.settings.WakeScale
import com.msp1974.vacompanion.ui.VAViewModel
import kotlin.math.roundToInt

private const val VOICE = "Voice assistant"
private const val CAMERA = "Camera"

// Features that are still being tried out, so that each can be switched off if it causes trouble.
fun experimentalConfig(vm: VAViewModel): ConfigSection {
    val c = vm.config
    return ConfigSection(
        "Experimental", Icons.Default.Science, listOf(
            ConfigItem.Toggle(VOICE, "Suppress wake sound",
                "Turn the microphone right down while the wake sound plays. Use this when the sound is a spoken one, such as 'how can i help?', so it isn't heard as part of your command",
                Icons.Default.MicOff, key = "suppress_wake_sound",
                get = { c.suppressWakeSound }, set = { c.suppressWakeSound = it }),
            ConfigItem.Toggle(VOICE, "Echo cancellation",
                "Take the sound this device is playing itself (music, Sendspin, spoken replies) out of what the microphone hears, so the wake word works while it plays. Off, only noise suppression and gain control are applied. The microphone restarts when you change it",
                Icons.Default.SurroundSound, key = "echo_cancellation",
                get = { c.echoCancellation }, set = { c.echoCancellation = it }),
            ConfigItem.Options(VOICE, "Echo canceller",
                "Which echo canceller takes this device's own playback out of the microphone. Neural uses a small on-device neural network (LocalVQE), which goes back to WebRTC by itself if it can't run or does little. Neural, then WebRTC runs both, one after the other. The microphone restarts when you change it",
                Icons.Default.SurroundSound, key = "echo_canceller",
                options = EchoCancellerMode.entries.map { ConfigOption(it.key, it.label) },
                get = { c.echoCanceller }, set = { c.echoCanceller = it })
                .enabledWhen { c.echoCancellation },
            ConfigItem.Toggle(VOICE, "Interrupt with wake word",
                "Say the wake word while the assistant is answering to stop the answer and start a new request. Off, the wake word only stops the answer",
                Icons.Default.PanTool, key = "barge_in",
                get = { c.bargeIn }, set = { c.bargeIn = it }),
            ConfigItem.IntValue(VOICE, "Interrupt sensitivity margin",
                "How much surer the device must be of the wake word to interrupt an answer than to start a request, in hundredths: 5 means a score 0.05 above the detection threshold. Raise it if the assistant's own voice interrupts its answers",
                Icons.Default.Tune, key = "barge_in_margin",
                min = 0, max = (APPConfig.MAX_BARGE_IN_MARGIN * 100).roundToInt(),
                get = { (c.bargeInMargin * 100).roundToInt() }, set = { c.bargeInMargin = it / 100f }),
            ConfigItem.Toggle(VOICE, "Use both microphones",
                "Record from both of this device's built-in microphones and combine them, favoring the one that hears you better. Restarts the microphone. Has no effect with a single built-in microphone",
                Icons.Default.SettingsVoice, key = "use_both_mics",
                get = { c.useBothMics }, set = { c.useBothMics = it }),
            ConfigItem.Toggle(VOICE, "Send wake word audio",
                "Include the wake word itself at the start of what this device sends, so Home Assistant can check it was really said. Needs an integration that supports it",
                Icons.Default.RecordVoiceOver, key = "send_wake_word_audio",
                get = { c.sendWakeWordAudio }, set = { c.sendWakeWordAudio = it }),
            ConfigItem.Toggle(VOICE, "Skip the check when sure",
                "When this device is sure it heard the wake word (a clear score, or someone close looking at it), Home Assistant doesn't check it again, so it's ready about 2 seconds sooner. Borderline wake words are still checked",
                Icons.Default.RecordVoiceOver, key = "skip_wake_check_when_sure",
                get = { c.skipWakeCheckWhenSure }, set = { c.skipWakeCheckWhenSure = it })
                .enabledWhen { c.sendWakeWordAudio },
            ConfigItem.Toggle(VOICE, "Chime only when answering",
                "When several devices hear the wake word, only the one that answers plays the wake sound, once they've agreed which one that is",
                Icons.Default.RecordVoiceOver, key = "chime_only_when_answering",
                get = { c.chimeOnlyWhenAnswering }, set = { c.chimeOnlyWhenAnswering = it }),
            ConfigItem.Toggle(VOICE, "Quiet when nothing is said",
                "If the wake word was heard but nobody says anything after it, end without the error sound",
                Icons.Default.RecordVoiceOver, key = "quiet_when_nothing_said",
                get = { c.quietWhenNothingSaid }, set = { c.quietWhenNothingSaid = it }),
            ConfigItem.Toggle(VOICE, "Listening glow",
                "Light up the edges of the screen while this device is listening to you, including when it keeps listening for your answer after a reply, without the wake word. Dimmer in dark mode",
                Icons.Default.BlurOn, key = "listening_glow",
                get = { c.listeningGlow }, set = { c.listeningGlow = it }),
            ConfigItem.IntValue(VOICE, "Minimum microphone level",
                "Keep the microphone silent until it hears something louder than this, so whispers and quiet background sound are ignored. Measured on the raw microphone signal in dB below full scale, so closer to 0 is louder. The lowest value turns it off",
                Icons.Default.VoiceOverOff, key = "mic_min_level",
                min = MicGate.OFF_DBFS, max = MicGate.MAX_DBFS, unit = " dB",
                get = { c.micMinLevel }, set = { c.micMinLevel = it }),
            ConfigItem.Action(VOICE, "Microphone calibration",
                "Say the wake word in your normal voice so this device knows how loud you are. Several devices can then be compared when they all hear you. Do it on each device, from the same distance and in the same voice",
                Icons.Default.Tune,
                value = { if (c.wakeLevelCalibrated) "%+.1f dB".format(c.wakeLevelOffsetDb) else "Not calibrated" },
                onClick = { vm.openCalibrationWizard() }),
            ConfigItem.Toggle(VOICE, "Wake word arbitration",
                "When several devices hear the same wake word, they agree which one answers. Off, standard HA first detection wins applies",
                Icons.Default.HowToVote, key = "wake_word_arbitration",
                get = { c.wakeWordArbitrationEnabled }, set = { c.wakeWordArbitrationEnabled = it }),
            ConfigItem.Options(VOICE, "Ducking scope",
                "Which devices lower their music when this one answers, and whose answers lower this one's: those in the same Home Assistant area, those set to the same custom zone, or none. Disabled, this device neither ducks the others nor is ducked by them",
                Icons.Default.Hub, key = "duck_scope",
                options = listOf(
                    ConfigOption(APPConfig.DUCK_SCOPE_AREA, "Area"),
                    ConfigOption(APPConfig.DUCK_SCOPE_ZONE, "Custom zone"),
                    ConfigOption(APPConfig.DUCK_SCOPE_DISABLED, "Disabled"),
                ),
                get = { c.duckScope }, set = { c.duckScope = it }),
            ConfigItem.Options(VOICE, "Custom ducking zone", "Devices set to the same zone duck together",
                Icons.Default.Hub, key = "duck_zone",
                options = APPConfig.DUCK_ZONES.map { ConfigOption(it, it) },
                get = { c.duckZone }, set = { c.duckZone = it })
                .enabledWhen { c.duckScope == APPConfig.DUCK_SCOPE_ZONE },
            ConfigItem.Toggle(CAMERA, "Wave to stop",
                "Wave your hand side to side close to the camera to stop the assistant's reply. It never pauses or stops music. Off by default. Every wave goes to Home Assistant as a vaca_wave event. Works only while camera motion detection is set to motion or face; with it off, this does nothing. The camera's frames stay on this device",
                Icons.Default.WavingHand, key = "wave_to_stop",
                get = { c.waveToStop }, set = { c.waveToStop = it }),
            ConfigItem.Options(CAMERA, "Wave sensitivity",
                "How easily a wave counts. High: back, forth and back, from a little further away. Low: back and forth twice, close to the camera, which is least likely to be set off by someone moving nearby",
                Icons.Default.Tune, key = "wave_sensitivity",
                options = listOf(
                    ConfigOption("low", "Low"),
                    ConfigOption("normal", "Normal"),
                    ConfigOption("high", "High"),
                ),
                get = { c.waveSensitivity }, set = { c.waveSensitivity = it })
                .enabledWhen { c.waveToStop },
            ConfigItem.Toggle(CAMERA, "Look to talk",
                "While the camera sees someone looking at this device, the wake word counts at a lower threshold, so it's easier to wake. The usual threshold is back 2 seconds after nobody is seen looking. Works only while camera motion detection is set to motion or face. Faces are only detected, never recognized, and the camera's frames stay on this device",
                Icons.Default.Visibility, key = "look_to_talk",
                get = { c.lookToTalk }, set = { c.lookToTalk = it }),
            ConfigItem.FloatValue(CAMERA, "Look to talk threshold",
                "The wake word threshold while someone looks at this device, on the same scale as the detection threshold. Only ever lowers it",
                Icons.Default.Tune, key = "look_to_talk_threshold",
                min = APPConfig.MIN_LOOK_TO_TALK_THRESHOLD * 10, max = 10f, step = 0.1f,
                get = { WakeScale.slider(c.lookToTalkThreshold) },
                set = { value -> WakeScale.threshold(value)?.let { c.lookToTalkThreshold = it } })
                .enabledWhen { c.lookToTalk },
            ConfigItem.Toggle(CAMERA, "Wake on approach",
                "Switch the screen on when the camera sees a face or someone coming up close, and keep it on while they're there. The usual screen timeout dims it once nobody is seen. Home Assistant gets a 'presence_detected' sensor. Works only while camera motion detection is set to motion or face",
                Icons.Default.Person, key = "wake_on_approach",
                get = { c.wakeOnApproach }, set = { c.wakeOnApproach = it }),
            ConfigItem.Toggle(CAMERA, "Reply volume by distance",
                "Play the assistant's spoken reply louder when you're far from this device and softer when you're close, judged by the size of your face. Only the reply changes, never a device volume, and it's never louder from 9 PM to 7 AM or above full volume. Works only while camera motion detection is set to motion or face",
                Icons.Default.GraphicEq, key = "reply_volume_by_distance",
                get = { c.replyVolumeByDistance }, set = { c.replyVolumeByDistance = it }),
            ConfigItem.IntValue(CAMERA, "Reply volume range",
                "How much the reply's volume may change either way, in percent of its usual volume",
                Icons.Default.Tune, key = "reply_volume_range",
                min = 0, max = APPConfig.MAX_REPLY_VOLUME_RANGE, step = 5, unit = "%",
                get = { c.replyVolumeRange }, set = { c.replyVolumeRange = it })
                .enabledWhen { c.replyVolumeByDistance },
            ConfigItem.Toggle(CAMERA, "Whisper back",
                "When you say the wake word softly, the assistant's spoken reply is softer too. Only ever lowers the reply, never a device volume. With a face in view, soft means quieter than a normal voice from that distance; at night with nobody in view, the reply drops by a quarter at most. Needs the microphone calibration",
                Icons.Default.GraphicEq, key = "whisper_back",
                get = { c.whisperBack }, set = { c.whisperBack = it }),
            ConfigItem.Toggle(CAMERA, "Close talk in the dark",
                "In a dark room the camera can't see you looking at this device. So when the room is dark and the wake word is said from right next to this device, it counts even if it scored a little under the detection threshold. Other devices that heard it louder still answer instead. Needs the microphone calibration and a light sensor",
                Icons.Default.Visibility, key = "close_talk_in_dark",
                get = { c.closeTalkInDark }, set = { c.closeTalkInDark = it }),
            ConfigItem.IntValue(CAMERA, "Close talk level",
                "How loud the wake word must be to count as said from right next to this device, in dB on the calibrated scale where a normal voice at arm's length is -30. Closer to 0 is louder, so fewer false wakes",
                Icons.Default.Tune, key = "close_talk_min_level",
                min = CloseTalkInDark.MIN_LEVEL_SETTING_DB, max = CloseTalkInDark.MAX_LEVEL_SETTING_DB, unit = " dB",
                get = { c.closeTalkMinLevel }, set = { c.closeTalkMinLevel = it })
                .enabledWhen { c.closeTalkInDark },
        )
    )
}
