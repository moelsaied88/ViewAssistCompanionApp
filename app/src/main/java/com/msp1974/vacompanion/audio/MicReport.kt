package com.msp1974.vacompanion.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import com.msp1974.vacompanion.settings.VoiceTuning
import timber.log.Timber
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Test builds only: writes what the device offers for recording to the log, so the
 * microphones, recording modes and channel counts can be compared from a device log.
 * Every line starts with "MicReport" so it can be filtered.
 */
object MicReport {
    internal fun playbackEnabled(config: com.msp1974.vacompanion.settings.APPConfig): Boolean =
        !config.isMuted && (config.sendspinPlaying ||
            com.msp1974.vacompanion.players.MusicPlayerService.sInstance?.playingNow == true) &&
            config.wakeMicLevelReport

    private const val TAG = "MicReport"

    private val sources = listOf(
        MediaRecorder.AudioSource.VOICE_RECOGNITION,
        MediaRecorder.AudioSource.MIC,
        MediaRecorder.AudioSource.UNPROCESSED,
        MediaRecorder.AudioSource.VOICE_COMMUNICATION,
        MediaRecorder.AudioSource.CAMCORDER,
    )

    @Volatile private var reported = false

    fun logOnce(context: Context) {
        if (reported) return
        reported = true
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            line("device ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE}) API ${Build.VERSION.SDK_INT}")
            line("unprocessed supported: ${am.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED)}")
            line("native rate: ${am.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)}")
            line("effects available: AEC=${AcousticEchoCanceler.isAvailable()} NS=${NoiseSuppressor.isAvailable()} AGC=${AutomaticGainControl.isAvailable()}")
            for (d in am.getDevices(AudioManager.GET_DEVICES_INPUTS)) {
                line(
                    "input id=${d.id} type=${d.type} name=${d.productName} address=${d.address} " +
                        "channels=${d.channelCounts.joinToString()} indexMasks=${d.channelIndexMasks.joinToString()} " +
                        "rates=${d.sampleRates.joinToString()}"
                )
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                for (m in am.microphones) {
                    line(
                        "mic id=${m.id} type=${m.type} desc=${m.description} address=${m.address} " +
                            "location=${m.location} group=${m.group} index=${m.indexInTheGroup} " +
                            "position=${m.position.x},${m.position.y},${m.position.z} " +
                            "orientation=${m.orientation.x},${m.orientation.y},${m.orientation.z} " +
                            "directionality=${m.directionality} sensitivity=${m.sensitivity}"
                    )
                }
            }
            for (source in sources) {
                for (channels in listOf(1, 2, 4, 6, 8)) {
                    line("probe ${VACAAudioFormat.getAudioSourceName(source)} x$channels: ${probe(source, channels)}")
                }
            }
        } catch (e: Exception) {
            line("report failed: ${e.message}")
        }
    }

    // [combinedToMono]: "Use both microphones" is recording 2 channels and combining them.
    fun logActive(record: AudioRecord, combinedToMono: Boolean = false) {
        try {
            line("recording with ${VACAAudioFormat.getAudioSourceName(record.audioSource)}, " +
                "${record.channelCount} channel(s)${if (combinedToMono) " combined to mono" else ""}, " +
                "${record.sampleRate} Hz, device=${record.routedDevice?.productName}")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                for (m in record.activeMicrophones) {
                    line("active mic id=${m.id} desc=${m.description} location=${m.location}")
                }
            }
        } catch (e: Exception) {
            line("active report failed: ${e.message}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun probe(source: Int, channels: Int): String {
        val format = if (channels <= 2) {
            AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(16000)
                .setChannelMask(if (channels == 1) AudioFormat.CHANNEL_IN_MONO else AudioFormat.CHANNEL_IN_STEREO)
                .build()
        } else {
            AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(16000)
                .setChannelIndexMask((1 shl channels) - 1)
                .build()
        }
        var record: AudioRecord? = null
        return try {
            record = AudioRecord.Builder()
                .setAudioSource(source)
                .setAudioFormat(format)
                .setBufferSizeInBytes(16000 * 2 * channels)
                .build()
            if (record.state == AudioRecord.STATE_INITIALIZED) "ok (${record.channelCount} ch)" else "not initialized"
        } catch (e: Exception) {
            "fails: ${e.javaClass.simpleName}"
        } finally {
            record?.release()
        }
    }

    // Average and peak level of the raw microphone audio, logged every 10 seconds.
    private var sumSquares = 0.0
    private var samples = 0L
    private var peak = 0
    private var started = 0L

    // [combiner]: when both microphones are recorded, how they were combined is logged with the level.
    fun level(frame: ShortArray, sampleRate: Int, combiner: StereoMicCombiner?, tuning: VoiceTuning) {
        for (s in frame) {
            sumSquares += s.toDouble() * s
            val a = kotlin.math.abs(s.toInt())
            if (a > peak) peak = a
        }
        samples += frame.size
        if (started == 0L) started = System.currentTimeMillis()
        if (samples >= sampleRate * 10L) {
            val rms = sqrt(sumSquares / samples)
            line("level 10s: rms ${dbfs(rms)} dBFS, peak ${dbfs(peak.toDouble())} dBFS ${tuning.health}")
            combiner?.let { line("both mics 10s: ${it.takeStats()}") }
            sumSquares = 0.0; samples = 0; peak = 0
        }
    }

    private fun dbfs(v: Double): String =
        if (v <= 0.0) "-inf" else "%.1f".format(20 * log10(v / 32768.0))

    private fun line(text: String) = Timber.tag(TAG).i("MicReport $text")
}
