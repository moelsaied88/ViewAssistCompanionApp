package com.viewassist.localvqe

import android.content.Context
import android.os.Build
import android.os.Process
import java.io.File
import java.security.MessageDigest

/**
 * LocalVQE's neural echo canceller (the GTCRN-AEC "compact line" model, about 49K parameters with
 * LocalVQE's adaptive-filter front-end) on 16 kHz mono PCM, one 256-sample hop at a time: the
 * microphone and the far-end reference (what the speaker played) go in, the microphone with the
 * echo taken out comes back, [HOP] samples later.
 *
 * Not thread-safe: one thread at a time per object, and nothing after [close].
 */
class LocalVqe private constructor(private var handle: Long) : AutoCloseable {

    /**
     * Cancels the echo in [HOP] samples of [mic] (from [micOffset]) using [HOP] samples of the
     * reference [ref] (from [refOffset]), writing [HOP] samples to [out] (from [outOffset]).
     * Returns 0, or a negative error code (see [lastError]); [out] is untouched on error.
     */
    fun processHop(mic: ShortArray, micOffset: Int, ref: ShortArray, refOffset: Int, out: ShortArray, outOffset: Int): Int {
        val h = handle
        if (h == 0L) return ERROR_CLOSED
        return nativeProcessHop(h, mic, micOffset, ref, refOffset, out, outOffset)
    }

    /** Back to the state of a newly loaded model. */
    fun reset() {
        val h = handle
        if (h != 0L) nativeReset(h)
    }

    /** The engine's last error message, or empty. */
    fun lastError(): String = handle.let { if (it == 0L) "" else nativeLastError(it) }

    override fun close() {
        val h = handle
        handle = 0L
        if (h != 0L) nativeDestroy(h)
    }

    companion object {
        const val SAMPLE_RATE = 16_000

        /** Samples per call of [processHop]: 16 ms. */
        const val HOP = 256

        const val ERROR_CLOSED = -200

        /** The bundled model, in this library's assets. */
        const val MODEL_ASSET = "localvqe/localvqe-pi-aec-v1-49k-f32.gguf"
        private const val MODEL_SHA256 = "b80b75b9038d0d28079a84afe7d4f0b8f6404f723af4633c05ed4f96fb30b7b8"
        private const val LIBRARY = "vaca_localvqe"

        @Volatile
        private var libraryLoaded: Boolean? = null
        private var libraryError: String = ""

        /**
         * Null if this device can run the canceller, else why not. On 32-bit ARM the library is
         * built for VFPv4 (fused multiply-add), so a CPU without it is turned away before the
         * library is loaded, since loading it there could crash the app.
         */
        fun unsupportedReason(): String? {
            val abis = Build.SUPPORTED_ABIS.orEmpty()
            val is64 = Process.is64Bit()
            if (is64 && "arm64-v8a" !in abis) return "no ARM64 support (${abis.joinToString()})"
            if (!is64) {
                if (abis.none { it == "armeabi-v7a" }) return "not an ARM device (${abis.joinToString()})"
                if (!cpuHasVfpv4()) return "this CPU has no VFPv4"
            }
            return loadLibrary()
        }

        /**
         * Loads the bundled model (copying it out of the APK into app storage the first time) and
         * returns a canceller. Throws with the reason if it can't, including when
         * [unsupportedReason] is not null.
         */
        fun create(context: Context, threads: Int = 1): LocalVqe {
            unsupportedReason()?.let { throw IllegalStateException(it) }
            val model = modelFile(context)
            var handle = nativeCreate(model.path, threads)
            if (handle == 0L) {
                // A damaged copy: copy it again once.
                model.delete()
                handle = nativeCreate(modelFile(context).path, threads)
            }
            check(handle != 0L) { "LocalVQE could not load its model" }
            return LocalVqe(handle)
        }

        @Synchronized
        private fun loadLibrary(): String? {
            libraryLoaded?.let { return if (it) null else libraryError }
            return try {
                System.loadLibrary(LIBRARY)
                check(nativeHop() == HOP) { "unexpected hop length" }
                libraryLoaded = true
                null
            } catch (t: Throwable) {
                libraryError = "native library unavailable: ${t.message ?: t.javaClass.simpleName}"
                libraryLoaded = false
                libraryError
            }
        }

        private fun cpuHasVfpv4(): Boolean = try {
            File("/proc/cpuinfo").readLines()
                .filter { it.startsWith("Features", ignoreCase = true) }
                .any { line -> line.substringAfter(':').split(' ').any { it.trim() == "vfpv4" } }
        } catch (e: Exception) {
            false
        }

        /** The model as a file in app storage (the engine loads from a path), checked by hash. */
        @Synchronized
        private fun modelFile(context: Context): File {
            val dir = File(context.filesDir, "localvqe")
            val file = File(dir, MODEL_ASSET.substringAfterLast('/'))
            if (file.isFile && sha256(file) == MODEL_SHA256) return file
            dir.mkdirs()
            val tmp = File(dir, file.name + ".tmp")
            context.assets.open(MODEL_ASSET).use { input -> tmp.outputStream().use { input.copyTo(it) } }
            check(sha256(tmp) == MODEL_SHA256) { "bundled model failed its checksum" }
            check(tmp.renameTo(file)) { "could not store the model" }
            return file
        }

        private fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        @JvmStatic private external fun nativeCreate(modelPath: String, threads: Int): Long
        @JvmStatic private external fun nativeHop(): Int
        @JvmStatic private external fun nativeProcessHop(
            handle: Long, mic: ShortArray, micOffset: Int, ref: ShortArray, refOffset: Int, out: ShortArray, outOffset: Int,
        ): Int
        @JvmStatic private external fun nativeReset(handle: Long)
        @JvmStatic private external fun nativeLastError(handle: Long): String
        @JvmStatic private external fun nativeDestroy(handle: Long)
    }
}
