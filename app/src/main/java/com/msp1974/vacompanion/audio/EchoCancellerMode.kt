package com.msp1974.vacompanion.audio

/**
 * Which echo canceller takes this app's own playback out of the microphone (the "Echo canceller"
 * setting). Read when the microphone starts.
 */
enum class EchoCancellerMode(val key: String, val label: String) {
    /** WebRTC's adaptive echo canceller (AEC3) alone. */
    WEBRTC("webrtc", "WebRTC"),

    /** LocalVQE's neural echo canceller alone; WebRTC's takes over if it can't run or does badly. */
    NEURAL("neural", "Neural"),

    /** LocalVQE's neural echo canceller, then WebRTC's on what is left. */
    NEURAL_THEN_WEBRTC("neural_then_webrtc", "Neural, then WebRTC"),

    /** No echo cancellation. */
    OFF("off", "Off");

    val usesNeural: Boolean get() = this == NEURAL || this == NEURAL_THEN_WEBRTC

    companion object {
        val DEFAULT = NEURAL_THEN_WEBRTC

        fun fromKey(key: String?): EchoCancellerMode = entries.firstOrNull { it.key == key } ?: DEFAULT
    }
}
