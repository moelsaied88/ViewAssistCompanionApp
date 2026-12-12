// JNI bridge to LocalVQE's C API (localvqe_api.h) for com.viewassist.localvqe.LocalVqe.
//
// One context per LocalVqe object, used from one thread at a time (the Kotlin side serialises).
// Every entry point checks its arguments, so a bad call returns an error code instead of
// reaching the engine.

#include <jni.h>
#include <android/log.h>
#include <cstdint>
#include <cstring>

#include "localvqe_api.h"

#define LOG_TAG "LocalVqe"
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

namespace {

// LocalVQE works on 256-sample hops at 16 kHz.
constexpr int kHop = 256;

// Error codes returned to Kotlin, besides LocalVQE's own (negative) ones.
constexpr int kBadHandle = -100;
constexpr int kBadArgs = -101;

bool inRange(JNIEnv* env, jshortArray array, jint offset, jint count) {
    if (array == nullptr || offset < 0) return false;
    return env->GetArrayLength(array) - offset >= count;
}

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_viewassist_localvqe_LocalVqe_nativeCreate(JNIEnv* env, jclass, jstring modelPath, jint threads) {
    if (modelPath == nullptr) return 0;
    const char* path = env->GetStringUTFChars(modelPath, nullptr);
    if (path == nullptr) return 0;
    localvqe_options_t options = localvqe_options_new();
    localvqe_ctx_t ctx = 0;
    if (options != 0) {
        localvqe_options_set_model_path(options, path);
        localvqe_options_set_threads(options, threads > 0 ? threads : 1);
        ctx = localvqe_new_with_options(options);
        localvqe_options_free(options);
    }
    if (ctx == 0) LOGW("LocalVQE could not load %s", path);
    env->ReleaseStringUTFChars(modelPath, path);
    if (ctx != 0 && (localvqe_hop_length(ctx) != kHop || localvqe_sample_rate(ctx) != 16000)) {
        LOGW("LocalVQE model has an unexpected hop (%d) or rate (%d)",
             localvqe_hop_length(ctx), localvqe_sample_rate(ctx));
        localvqe_free(ctx);
        return 0;
    }
    return static_cast<jlong>(ctx);
}

JNIEXPORT jint JNICALL
Java_com_viewassist_localvqe_LocalVqe_nativeHop(JNIEnv*, jclass) {
    return kHop;
}

// One hop: kHop samples of microphone and reference in, kHop samples out.
JNIEXPORT jint JNICALL
Java_com_viewassist_localvqe_LocalVqe_nativeProcessHop(JNIEnv* env, jclass, jlong handle,
                                                      jshortArray mic, jint micOffset,
                                                      jshortArray ref, jint refOffset,
                                                      jshortArray out, jint outOffset) {
    if (handle == 0) return kBadHandle;
    if (!inRange(env, mic, micOffset, kHop) || !inRange(env, ref, refOffset, kHop) ||
        !inRange(env, out, outOffset, kHop)) {
        return kBadArgs;
    }
    int16_t micBuf[kHop];
    int16_t refBuf[kHop];
    int16_t outBuf[kHop];
    env->GetShortArrayRegion(mic, micOffset, kHop, micBuf);
    env->GetShortArrayRegion(ref, refOffset, kHop, refBuf);
    const int result = localvqe_process_frame_s16(static_cast<localvqe_ctx_t>(handle),
                                                  micBuf, refBuf, kHop, outBuf);
    if (result == 0) env->SetShortArrayRegion(out, outOffset, kHop, outBuf);
    return result;
}

JNIEXPORT void JNICALL
Java_com_viewassist_localvqe_LocalVqe_nativeReset(JNIEnv*, jclass, jlong handle) {
    if (handle != 0) localvqe_reset(static_cast<localvqe_ctx_t>(handle));
}

JNIEXPORT jstring JNICALL
Java_com_viewassist_localvqe_LocalVqe_nativeLastError(JNIEnv* env, jclass, jlong handle) {
    if (handle == 0) return env->NewStringUTF("");
    const char* error = localvqe_last_error(static_cast<localvqe_ctx_t>(handle));
    return env->NewStringUTF(error != nullptr ? error : "");
}

JNIEXPORT void JNICALL
Java_com_viewassist_localvqe_LocalVqe_nativeDestroy(JNIEnv*, jclass, jlong handle) {
    if (handle != 0) localvqe_free(static_cast<localvqe_ctx_t>(handle));
}

}  // extern "C"
