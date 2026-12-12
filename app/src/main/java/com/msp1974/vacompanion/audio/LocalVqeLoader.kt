package com.msp1974.vacompanion.audio

import android.content.Context
import android.os.Debug
import com.msp1974.vacompanion.BuildConfig
import com.viewassist.localvqe.LocalVqe
import timber.log.Timber
import java.io.File

/**
 * Loads LocalVQE's neural echo canceller (the `localvqe` module) as a [NeuralEchoCanceller]. This
 * is the only app file that touches that module.
 */
object LocalVqeLoader {

    /** Crashes during the model's first seconds, in a row, after which it isn't tried again in this version. */
    private const val MAX_STRIKES = 2

    /** Throws with the reason if it can't be loaded on this device. Slow: call off the audio thread. */
    fun load(context: Context): NeuralEchoCanceller {
        val canary = FileCanary(File(File(context.filesDir, "localvqe"), "crash-canary-${BuildConfig.VERSION_CODE}"))
        val strikes = canary.strikes()
        check(strikes < MAX_STRIKES) {
            "the app stopped while it was running $strikes times in a row, so it stays off until the app is updated"
        }
        val vqe = LocalVqe.create(context, threads = 1)
        return NeuralEchoCanceller(
            model = { mic, ref, out -> vqe.processHop(mic, 0, ref, 0, out, 0) },
            closeModel = vqe::close,
            describeError = vqe::lastError,
            cpuNanos = Debug::threadCpuTimeNanos,
            canary = canary,
        )
    }

    /**
     * A file holding how many times in a row the model was started and the app then stopped
     * before it had run for a few seconds - which a crash in native code would do. Cleared when
     * the model has run for a while or is closed normally; counted once however many cancellers
     * are running.
     */
    private class FileCanary(private val file: File) : NeuralEchoCanceller.CrashCanary {
        fun strikes(): Int = runCatching { if (file.isFile) file.readText().trim().toInt() else 0 }.getOrDefault(0)

        override fun arm() {
            synchronized(FileCanary::class.java) {
                if (armed++ == 0) {
                    file.parentFile?.mkdirs()
                    file.writeText((strikes() + 1).toString())
                }
            }
        }

        override fun disarm() {
            synchronized(FileCanary::class.java) {
                if (armed > 0 && --armed == 0 && file.exists() && !file.delete()) {
                    Timber.w("NeuralAEC: could not clear ${file.name}")
                }
            }
        }

        companion object {
            private var armed = 0
        }
    }
}
