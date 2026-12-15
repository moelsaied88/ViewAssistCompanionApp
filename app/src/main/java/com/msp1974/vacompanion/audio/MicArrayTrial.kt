package com.msp1974.vacompanion.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder.AudioSource
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.msp1974.vacompanion.BuildConfig
import com.msp1974.vacompanion.settings.APPConfig

/**
 * Opt-in diagnostic build only. Own the recorder before the regular capture starts.
 * Retain only route IDs, Android channel mappings and numeric comparisons. Neither
 * the regular capture stream nor any subscriber receives the temporary buffers.
 */
internal object MicArrayTrial {
    private const val TAG = "PortalArray"
    private fun report(message: String) = Log.i(TAG, "Array14 $message")
    private fun now() = SystemClock.elapsedRealtime()

    @Synchronized
    fun runOnce(context: Context, cfg: APPConfig, active: () -> Boolean) {
        if (!BuildConfig.TEST_BUILD || !BuildConfig.ARRAY_TRIAL || BuildConfig.SOURCE_COMMIT.isBlank()) return
        try {
            val prefs = context.getSharedPreferences("mic_trial", Context.MODE_PRIVATE)
            val key = BuildConfig.SOURCE_COMMIT
            if (prefs.getBoolean(key, false)) return
            // Claim first, even on a skipped run. Never retry in a later conversation or crash loop.
            if (!prefs.edit().putBoolean(key, true).commit()) return
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val inputs = am.getDevices(AudioManager.GET_DEVICES_INPUTS)
                .filter { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
                .distinctBy { it.id }.sortedByDescending { it.id == cfg.audioInputId }.take(2)
            fun allowed() = active() && !cfg.isMuted && cfg.useBothMics &&
                cfg.wakeMicLevelReport && !cfg.sendspinPlaying && !am.isMicrophoneMute && !am.isMusicActive
            if (inputs.isEmpty() || !allowed()) {
                report("SKIP")
                return
            }
            val start = now()
            val source = VACAAudioFormat.audioSourceForMode(cfg.audioSourceMode)
                ?: VACAAudioFormat.DEFAULT_AUDIO_SOURCE
            val alternate = if (source == AudioSource.UNPROCESSED) AudioSource.VOICE_RECOGNITION
                else AudioSource.UNPROCESSED
            report("BEGIN inputs=${inputs.joinToString(",") { it.id.toString() }} src=$source")
            var count = 0
            fun probe(devices: List<AudioDeviceInfo>, channels: Int, rate: Int, src: Int): Boolean {
                if (now() - start >= 12500 || !allowed()) return false
                sample(devices, channels, rate, src) { allowed() && now() - start < 13000 }
                count++
                return true
            }
            try {
                for (src in listOf(source, alternate)) {
                    if (inputs.size == 2 && !probe(inputs, 1, 16000, src)) return
                    for (rate in listOf(16000, 48000)) {
                        for (n in listOf(2, 4, 6, 8)) for (device in inputs) {
                            if (!probe(listOf(device), n, rate, src)) return
                        }
                    }
                }
            } finally {
                report("END count=$count ms=${now() - start}")
            }
        } catch (e: Exception) {
            report("STOP error=${e.javaClass.simpleName}")
        }
    }

    private fun mapping(record: AudioRecord): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return "na"
        return try {
            record.activeMicrophones.joinToString("/") { mic ->
                "${mic.id}:" + mic.channelMapping.joinToString("+") { "${it.first}.${it.second}" }
            }.ifEmpty { "none" }
        } catch (_: Exception) { "unknown" }
    }

    @SuppressLint("MissingPermission") // Only called inside the permission-checked capture owner.
    private fun sample(
        devices: List<AudioDeviceInfo>, n: Int, rate: Int, src: Int, allowed: () -> Boolean
    ) {
        val label = "n=$n rate=$rate src=$src want=${devices.joinToString(",") { it.id.toString() }}"
        val records = mutableListOf<AudioRecord>()
        val frames = rate / 5
        val skip = rate / 20
        val buffers = List(devices.size) { ShortArray((frames + skip) * n) }
        val block = ShortArray(frames * n * devices.size)
        try {
            val format = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(rate).apply {
                    if (n == 1) setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    else if (n == 2) setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                    else setChannelIndexMask((1 shl n) - 1)
                }.build()
            for (device in devices) {
                val record = AudioRecord.Builder().setAudioSource(src).setAudioFormat(format)
                    .setBufferSizeInBytes(rate * n).build()
                records.add(record)
                if (record.state != AudioRecord.STATE_INITIALIZED || record.channelCount != n ||
                    record.sampleRate != rate || !record.setPreferredDevice(device)) {
                    report("$label rejected actual=${record.channelCount}")
                    return
                }
            }
            for (record in records) {
                if (!allowed()) return
                record.startRecording()
                check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            }
            val end = now() + 650
            val sizes = IntArray(devices.size)
            while (sizes.any { it < buffers[0].size }) {
                if (now() > end || !allowed()) {
                    report("$label incomplete sizes=${sizes.joinToString(",")}")
                    return
                }
                for (i in records.indices) {
                    val remaining = buffers[i].size - sizes[i]
                    if (remaining == 0) continue
                    val read = records[i].read(buffers[i], sizes[i], remaining, AudioRecord.READ_NON_BLOCKING)
                    if (read < 0) {
                        report("$label readError=$read")
                        return
                    }
                    sizes[i] += read
                }
                if (sizes.any { it < buffers[0].size }) SystemClock.sleep(8)
            }
            val route = records.joinToString(",") { (it.routedDevice?.id ?: -1).toString() }
            val map = records.joinToString("|") { mapping(it) }
            for (record in records) record.stop()
            if (devices.size == 1) buffers[0].copyInto(block, startIndex = skip * n)
            else for (i in 0 until frames) for (j in devices.indices) block[i * 2 + j] = buffers[j][skip + i]
            val result = MicArrayStats.measure(block, n * devices.size)
            val lag = if (devices.size == 2) " corr=${MicArrayStats.peakCorrelation(block, 640)}" else ""
            report("$label route=$route map=$map frames=$frames $result$lag")
        } catch (e: Exception) {
            report("$label error=${e.javaClass.simpleName}")
        } finally {
            buffers.forEach { it.fill(0) }
            block.fill(0)
            for (record in records.asReversed()) {
                runCatching { if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) record.stop() }
                runCatching { record.release() }
            }
        }
    }
}
