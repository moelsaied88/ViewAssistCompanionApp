package com.msp1974.vacompanion.settings

import com.msp1974.vacompanion.audio.MicGate
import com.msp1974.vacompanion.audio.SpeechOnsetDetector
import kotlin.math.roundToInt

/** Home Assistant uses 1.0..10.0, while the engine uses a fraction. Round once, before division. */
object WakeScale {
    fun threshold(value: Float): Float? =
        if (value in 1f..10f) (value * 10f).roundToInt() / 100f else null

    fun slider(score: Float): Float = (score * 100f).roundToInt() / 10f
}

/** Independent of server settings. All durations are in milliseconds. */
enum class VoiceControl(val key: String, val initial: Int, val min: Int, val max: Int, val step: Int) {
    GATE_HOLD("gate_hold", MicGate.HOLD_MS.toInt(), 500, 1500, 100),
    // Each position requires a different number of 80 ms capture frames, even at defaults.
    ONSET("onset", SpeechOnsetDetector.MIN_SPEECH_MS, 160, 200, 40),
    NOISY_ONSET("noisy_onset", 280, 200, 360, 80),
    GAP("gap", SpeechOnsetDetector.MAX_GAP_MS, 80, 240, 80),
    MARGIN("margin_db", SpeechOnsetDetector.MARGIN_DB.toInt(), 10, 16, 1),
    SETTLE("settle", SpeechOnsetDetector.SETTLE_MS, 160, 320, 80);

    fun accepts(value: Int) = value in min..max && (value - min) % step == 0
}

/** Read once per follow-up. Preserve the adaptive floor and the existing audio window sizes. */
class VoiceTuning(stored: Map<String, *> = emptyMap<String, Int>(), val revision: Long = 0) {
    private val values = VoiceControl.entries.associateWith { control ->
        (stored[control.key] as? Int)?.takeIf(control::accepts) ?: control.initial
    }
    operator fun get(control: VoiceControl): Int = values.getValue(control)
    val gateHoldMs = get(VoiceControl.GATE_HOLD).toLong()
    val changed = VoiceControl.entries.count { get(it) != it.initial }

    // Precompute on edit, never format or read preferences on the capture thread.
    // Use an explicit field order. The last number also exposes a change followed by reset
    // between two reports in the same process. No audio, score or identity.
    val health = "vt1=${if (changed == 0) 1 else 0},$gateHoldMs," +
        "${get(VoiceControl.ONSET)},${get(VoiceControl.NOISY_ONSET)},${get(VoiceControl.GAP)}," +
        "${get(VoiceControl.MARGIN)},${get(VoiceControl.SETTLE)},$revision"

    fun detector(minimum: Float, noisy: Boolean): SpeechOnsetDetector = SpeechOnsetDetector(
        minLevelDbfs = minimum,
        minSpeechMs = get(if (noisy) VoiceControl.NOISY_ONSET else VoiceControl.ONSET),
        maxGapMs = get(VoiceControl.GAP),
        marginDb = get(VoiceControl.MARGIN).toFloat(),
        settleMs = get(VoiceControl.SETTLE),
    )
}
