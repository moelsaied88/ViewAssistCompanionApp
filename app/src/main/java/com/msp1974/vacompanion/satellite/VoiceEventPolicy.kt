package com.msp1974.vacompanion.satellite

/** A camera gesture may dismiss an audible reply or signal a genuinely idle device. */
internal enum class WaveAction(val event: String) {
    OFF("ignored_off"),
    ALARM("ignored_alarm"),
    REPLY("stopped_reply"),
    BUSY("ignored_busy"),
    MUSIC("ignored_music"),
    IDLE("idle_gesture"),
}

internal object VoiceEventPolicy {
    fun wave(
        enabled: Boolean,
        alarm: Boolean,
        speaking: Boolean,
        responding: Boolean,
        music: Boolean,
    ): WaveAction = when {
        !enabled -> WaveAction.OFF
        alarm -> WaveAction.ALARM
        speaking && responding -> WaveAction.REPLY
        speaking || responding -> WaveAction.BUSY
        music -> WaveAction.MUSIC
        else -> WaveAction.IDLE
    }

    // Both the LiveKit scorer and the rearm gate consult the current threshold on each score.
    fun restartForWakeSetting(setting: String, engine: String): Boolean =
        setting != "wakeWordThreshold" || engine != "livekit"
}
