package com.msp1974.vacompanion.satellite

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class WakeDeliveryTest {
    private fun exercise(ms: Int, allowed: Boolean, ready: Boolean = false) = runBlocking {
        val audio = List(35) { n -> ShortArray(1280) { (n * 1280 + it).toShort() } }
        val expected = audio.flatMap { it.toList() }
        val limit = if (ms > 0) ms * 16 + 4800 else 0
        val gate = WakeDelivery(ms, 16000)
        if (ready) gate.transcribe()
        val sent = mutableListOf<Short>()
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            gate.forward(audio.asFlow()) { sent.addAll(it.toList()) }
        }
        assertEquals(if (ready) expected else expected.take(limit), sent)
        if (allowed) {
            gate.transcribe()
            gate.transcribe()
            job.join()
            assertEquals(expected, sent)
        } else {
            job.cancelAndJoin()
            gate.transcribe()
            assertEquals(expected.take(limit), sent)
        }
    }

    @Test fun sendsVerificationWindowThenRemainderOnce() = exercise(2000, true)
    @Test fun refusalHoldsAt2300ms() = exercise(2000, false)
    @Test fun shortBufferStopsAtExactBoundary() = exercise(123, true)
    @Test fun noWakePrefixSendsNothingEarly() = exercise(0, true)
    @Test fun earlyTranscribeDoesNotDuplicateAudio() = exercise(2000, true, true)
    @Test fun noPrefixRefusalSendsNothing() = exercise(0, false)
    @Test fun shortPrefixRefusalStopsAtVerifierTail() = exercise(123, false)
    @Test fun processingGraceCannotExtendListening() {
        assertFalse(replyGrace(20000, false, 2000))
        assertTrue(replyGrace(31000, true, 17099))
        assertFalse(replyGrace(34000, true, 20000))
        assertFalse(replyGrace(40000, true, 1))
    }
}
