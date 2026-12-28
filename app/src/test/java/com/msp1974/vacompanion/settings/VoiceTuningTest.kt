package com.msp1974.vacompanion.settings

import com.msp1974.vacompanion.audio.MicGate
import com.msp1974.vacompanion.audio.SpeechOnsetDetector
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.pow
import kotlin.math.roundToInt

class VoiceTuningTest {
    @Test fun allNinetyOneStepsRoundTrip() {
        for (i in 10..100) {
            val score = i / 100f
            val selection = 1f + (i - 10) * 0.1f
            val sent = (selection * 10).roundToInt() / 10f
            assertEquals(sent, WakeScale.slider(score), 0f)
            assertEquals(score, WakeScale.threshold(sent)!!, 0f)
        }
        assertEquals(0.64f, WakeScale.threshold(6.4f)!!, 0f)
    }

    @Test fun rejectInvalidScale() {
        for (x in listOf(0f, -1f, 10.1f, 0.99f, Float.NaN, Float.POSITIVE_INFINITY)) {
            assertNull(WakeScale.threshold(x))
        }
    }

    @Test fun rejectInvalidOrStalePreferences() {
        for (c in VoiceControl.entries) {
            assertTrue(c.accepts(c.initial))
            assertTrue(c.accepts(c.max))
            for (x in listOf(c.min - 1, c.max + 1, 10L, "", false, null)) {
                assertEquals(c.initial, VoiceTuning(mapOf(c.key to x))[c])
            }
            if (c.step > 1) assertEquals(c.initial, VoiceTuning(mapOf(c.key to c.min + 1))[c])
            for (x in c.min..c.max step c.step) {
                val t = VoiceTuning(mapOf(c.key to x))
                assertEquals(x, t[c])
                assertEquals(if (x == c.initial) 0 else 1, t.changed)
            }
        }
        assertEquals(0, VoiceTuning(mapOf("wake_word_threshold" to 5)).changed)
    }

    private fun frame(value: Int, ms: Int = 80) = ShortArray(ms * 16) { value.toShort() }

    @Test fun defaultsPreserveQuietAndNoisyBehavior() {
        for (minimum in listOf(-42f, -35f, -34f, -28f)) {
            val noisy = minimum >= -34f
            for (amplitude in listOf(0, 90, 300, 400, 800, 5000)) {
                val original = SpeechOnsetDetector(minLevelDbfs = minimum, minSpeechMs = if (noisy) 280 else 200)
                val tuned = VoiceTuning().detector(minimum, noisy)
                for (sample in listOf(0, 0, amplitude, amplitude, 0, 0, amplitude, amplitude, 0)) {
                    val pcm = frame(sample)
                    assertEquals(original.onFrame(pcm), tuned.onFrame(pcm))
                    assertEquals(original.pendingSpeech, tuned.pendingSpeech)
                }
            }
        }
    }

    @Test fun snapshotAndNoiseFloorSurviveEdits() {
        val data = mutableMapOf("onset" to 160, "noisy_onset" to 360)
        val t = VoiceTuning(data)
        data.clear()
        fun fires(min: Float, noisy: Boolean, level: Int, ms: Int): Boolean {
            val d = t.detector(min, noisy)
            d.onFrame(frame(0, 160))
            return d.onFrame(frame(level, ms))
        }
        assertTrue(fires(-42f, false, 3000, 160))
        assertFalse(fires(-34f, true, 3000, 320))
        assertTrue(fires(-34f, true, 3000, 360))
        assertFalse(fires(-28f, true, 800, 480))
        assertEquals(0, VoiceTuning(data).changed)
    }

    @Test fun everyGapAndFirstLongerGapOnCaptureFrames() {
        for (gap in listOf(80, 160, 240)) {
            for (extra in listOf(0, 80)) {
                val d = VoiceTuning(mapOf("gap" to gap)).detector(-42f, false)
                repeat(2) { assertFalse(d.onFrame(frame(0))) }
                repeat(2) { assertFalse(d.onFrame(frame(1500))) }
                repeat((gap + extra) / 80) { assertFalse(d.onFrame(frame(0))) }
                assertEquals(extra == 0, d.onFrame(frame(1500)))
            }
        }
    }

    @Test fun eachMarginSeparatesSoundsHalfADecibelAboveAndBelow() {
        for (margin in 10..16) {
            for (delta in listOf(-0.5, 0.5)) {
                val d = VoiceTuning(mapOf("margin_db" to margin)).detector(-42f, false)
                repeat(2) { assertFalse(d.onFrame(frame(100))) }
                val level = (100 * 10.0.pow((margin + delta) / 20)).roundToInt()
                repeat(2) { assertFalse(d.onFrame(frame(level))) }
                assertEquals(delta > 0, d.onFrame(frame(level)))
            }
        }
    }

    @Test fun everySettleChoiceExcludesExactlyItsLeadingFrames() {
        for (settle in listOf(160, 240, 320)) {
            val d = VoiceTuning(mapOf("settle" to settle)).detector(-42f, false)
            repeat(settle / 80 + 2) { assertFalse(d.onFrame(frame(2100))) }
            assertTrue(d.onFrame(frame(2100)))
        }
    }

    @Test fun compactReportUsesOnlyEffectiveTuningInFixedOrder() {
        val controls = listOf("gate_hold", "onset", "noisy_onset", "gap", "margin_db", "settle")
        val defaults = listOf(1000, 200, 280, 240, 12, 160)
        val base = "vt1=1,1000,200,280,240,12,160,0"
        assertEquals(base, VoiceTuning().health)
        assertEquals(base, VoiceTuning(mapOf("margin_db" to 99, "other" to "ignored")).health)
        for (control in VoiceControl.entries) {
            for (value in control.min..control.max step control.step) {
                val values = defaults.toMutableList()
                values[controls.indexOf(control.key)] = value
                val flag = if (values == defaults) 1 else 0
                val snapshot = VoiceTuning(mapOf(control.key to value), 42)
                assertEquals("vt1=$flag,${values.joinToString(",")},42", snapshot.health)
            }
        }
    }

    @Test fun gapResetsTheSpeechCounter() {
        for (gap in listOf(80, 240)) {
            val d = VoiceTuning(mapOf("gap" to gap)).detector(-42f, false)
            d.onFrame(frame(0, 160))
            assertFalse(d.onFrame(frame(1600, 120)))
            assertFalse(d.onFrame(frame(0, 160)))
            assertEquals(gap == 240, d.onFrame(frame(1600, 80)))
        }
    }

    @Test fun backgroundMarginAndEchoTimeAreEffective() {
        fun fires(margin: Int, settle: Int): Boolean {
            val d = VoiceTuning(mapOf("margin_db" to margin, "settle" to settle)).detector(-42f, false)
            d.onFrame(frame(100, 160))
            return d.onFrame(frame(400, 80)) || d.onFrame(frame(400, 120))
        }
        assertTrue(fires(10, 160))
        assertFalse(fires(16, 160))
        assertFalse(fires(10, 240))
    }

    @Test fun everyOnsetChoiceChangesFullFrameBehavior() {
        for (control in listOf(VoiceControl.ONSET, VoiceControl.NOISY_ONSET)) {
            val counts = (control.min..control.max step control.step).map { value ->
                val d = VoiceTuning(mapOf(control.key to value)).detector(-34f, control == VoiceControl.NOISY_ONSET)
                repeat(2) { d.onFrame(frame(0)) }
                (1..5).first { d.onFrame(frame(2000)) }
            }
            assertEquals(if (control == VoiceControl.ONSET) listOf(2, 3) else listOf(3, 4, 5), counts)
        }
    }

    @Test fun holdOnlyAppliesAfterTheGateOpens() {
        for (duration in 500..1500 step 100) {
            val t = VoiceTuning(mapOf("gate_hold" to duration))
            var now = 10L
            val gate = MicGate { now }
            fun open(value: Int) = gate.isOpen(frame(value), -40, t.gateHoldMs)
            assertFalse(open(0))
            assertTrue(open(700))
            now += duration - 1
            assertTrue(open(0))
            now++
            assertFalse(open(0))
            assertTrue(gate.isOpen(frame(0), MicGate.OFF_DBFS, t.gateHoldMs))
        }
    }
}
