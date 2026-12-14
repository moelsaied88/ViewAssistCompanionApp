package com.msp1974.vacompanion.audio

/**
 * Tells when someone starts speaking, from the level of the processed microphone audio, for the
 * follow-up window (see satellite/FollowUpWindow). The app has no voice activity detector of its
 * own: once a request reaches Home Assistant, its VAD decides where speech starts and stops
 * ("voice-started"). This only has to decide whether anything is said at all before anything is
 * sent, so it is deliberately simple.
 *
 * Speech is audio at least [marginDb] over the background level and at least [minLevelDbfs], for
 * [minSpeechMs] in all, with no gap over [maxGapMs] (short dips between syllables are allowed).
 * The background level follows the quietest audio quickly and louder audio slowly, and is capped
 * at [maxFloorDbfs], so someone already speaking when it starts still counts. The first [settleMs]
 * only set the background level, so the very end of the reply (the room's echo) can't count.
 *
 * Frames are 16-bit mono PCM of any length, as the microphone stream gives them, after WebRTC
 * processing and the minimum microphone level gate (a gated frame is all zeros).
 */
class SpeechOnsetDetector(
    private val sampleRate: Int = VACAAudioFormat.SAMPLE_RATE_HZ,
    private val minSpeechMs: Int = MIN_SPEECH_MS,
    private val maxGapMs: Int = MAX_GAP_MS,
    private val marginDb: Float = MARGIN_DB,
    private val minLevelDbfs: Float = MIN_LEVEL_DBFS,
    private val maxFloorDbfs: Float = MAX_FLOOR_DBFS,
    private val settleMs: Int = SETTLE_MS,
) {
    private var elapsedMs = 0
    private var loudMs = 0
    private var quietMs = 0
    private var floorDbfs: Float? = null
    private var heard = false
    @Volatile var pendingSpeech = false
        private set

    /** The background level in dBFS, or null before the first frame. */
    val backgroundDbfs: Float?
        get() = floorDbfs

    /** Feeds one frame. True once speech has started (and from then on). */
    fun onFrame(frame: ShortArray): Boolean {
        if (heard) return true
        if (frame.isEmpty()) return false
        val ms = frame.size * 1000 / sampleRate
        val level = MicGate.frameDbfs(frame).coerceAtLeast(LOWEST_DBFS)
        elapsedMs += ms

        val floor = floorDbfs
        if (floor == null || elapsedMs <= settleMs) {
            updateFloor(level)
            return false
        }

        if (level >= maxOf(minLevelDbfs, floor + marginDb)) {
            loudMs += ms
            quietMs = 0
            if (loudMs >= minSpeechMs) heard = true
        } else {
            quietMs += ms
            if (quietMs > maxGapMs) loudMs = 0
            updateFloor(level)
        }
        pendingSpeech = !heard && loudMs >= 120 && quietMs <= 80
        return heard
    }

    private fun updateFloor(level: Float) {
        val floor = floorDbfs
        floorDbfs = when {
            floor == null -> level
            level < floor -> level
            else -> floor + (level - floor) * FLOOR_RISE
        }.coerceAtMost(maxFloorDbfs)
    }

    companion object {
        /** Speech has to last this long in all before it counts: a cough or a click doesn't. */
        const val MIN_SPEECH_MS = 200

        /** A quieter stretch longer than this starts the count again. */
        const val MAX_GAP_MS = 240

        /** How far over the background level speech has to be. */
        const val MARGIN_DB = 12f

        /** Speech is at least this loud, however quiet the room. WebRTC's gain control brings
         *  speech up to around -25 dBFS. */
        const val MIN_LEVEL_DBFS = -42f

        /** The background level never counts as louder than this. */
        const val MAX_FLOOR_DBFS = -50f

        /** The first audio only sets the background level. */
        const val SETTLE_MS = 160

        /** How quickly the background level follows louder audio, per frame. */
        private const val FLOOR_RISE = 0.05f

        private const val LOWEST_DBFS = -90f
    }
}
