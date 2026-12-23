// JNI bridge for com.ikohub.voice.LocalWhisper: whisper.cpp large-v3-turbo on the Snapdragon NPU (ggml Hexagon backend),
// with the CPU taking any op the NPU can't run. Same decode settings as pc's `dictate`: greedy, best-of 1, no
// temperature fallback, English, the word list as the initial prompt, Silero VAD.
//
// C++ so every entry point can catch what the Hexagon backend throws: an exception out of a JNI call aborts the app
// (12-07..12-10: "ggml-hex: fastrpc_mmap failed" on the first dictation after a while, every time a native crash).
// A failure here returns 0 / null / false and Kotlin falls back to Google's recognizer.
#include <jni.h>
#include <string.h>
#include <stdlib.h>
#include <exception>
#include <android/log.h>
#include "whisper.h"
#include "ggml-backend.h"

#define TAG "ikowhisper"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

static void log_cb(enum ggml_log_level level, const char * text, void * user) {
    (void) user;
    if (level >= GGML_LOG_LEVEL_INFO) __android_log_write(level >= GGML_LOG_LEVEL_ERROR ? ANDROID_LOG_ERROR : ANDROID_LOG_INFO, TAG, text);
}

// whisper picks its accelerator by index among GPU-type devices: find the Hexagon one (HTP0), -1 if none.
static int htp_gpu_index(void) {
    int cnt = 0;
    for (size_t i = 0; i < ggml_backend_dev_count(); i++) {
        ggml_backend_dev_t d = ggml_backend_dev_get(i);
        enum ggml_backend_dev_type t = ggml_backend_dev_type(d);
        if (t == GGML_BACKEND_DEVICE_TYPE_GPU || t == GGML_BACKEND_DEVICE_TYPE_IGPU) {
            if (strncmp(ggml_backend_dev_name(d), "HTP", 3) == 0) return cnt;
            cnt++;
        }
    }
    return -1;
}

// Closes the NPU session once no model uses it (ggml-hexagon-release-sessions.patch): the backend otherwise keeps one
// session for the life of the process, and a session the DSP dropped while the app sat frozen in the background failed
// every later load. The next load opens a fresh one.
static void release_npu_sessions(void) {
    for (size_t i = 0; i < ggml_backend_reg_count(); i++) {
        ggml_backend_reg_t reg = ggml_backend_reg_get(i);
        if (strcmp(ggml_backend_reg_name(reg), "HTP") != 0) continue;
        auto fn = (void (*)(void)) ggml_backend_reg_get_proc_address(reg, "ggml_backend_hexagon_release_sessions");
        if (fn) fn();
    }
}

struct engine {
    struct whisper_context * ctx;
    char * vad_path;
    int npu;
};

static void engine_free(engine * e) {
    if (!e) return;
    try {
        if (e->ctx) whisper_free(e->ctx);
        release_npu_sessions();
    } catch (const std::exception & x) {
        LOGE("free failed: %s", x.what());
    } catch (...) {
        LOGE("free failed");
    }
    free(e->vad_path);
    delete e;
}

// Returns a handle (0 on failure). npu: whether the NPU was found (else the whole model runs on the CPU).
extern "C" JNIEXPORT jlong JNICALL
Java_com_ikohub_voice_LocalWhisper_nativeInit(JNIEnv * env, jclass, jstring model, jstring vad) {
    whisper_log_set(log_cb, NULL);
    const char * m = env->GetStringUTFChars(model, NULL);
    const char * v = env->GetStringUTFChars(vad, NULL);
    engine * e = NULL;
    try {
        struct whisper_context_params cp = whisper_context_default_params();
        int htp = htp_gpu_index();
        cp.use_gpu    = htp >= 0;
        cp.gpu_device = htp >= 0 ? htp : 0;
        cp.flash_attn = true;
        struct whisper_context * ctx = whisper_init_from_file_with_params(m, cp);
        if (ctx) {
            e = new engine{ctx, strdup(v), htp >= 0};
            LOGI("loaded %s (npu %d)", m, e->npu);
        } else {
            release_npu_sessions();
        }
    } catch (const std::exception & x) {
        LOGE("load failed: %s", x.what());
        release_npu_sessions();
    } catch (...) {
        LOGE("load failed");
        release_npu_sessions();
    }
    env->ReleaseStringUTFChars(model, m);
    env->ReleaseStringUTFChars(vad, v);
    return (jlong) (intptr_t) e;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_ikohub_voice_LocalWhisper_nativeOnNpu(JNIEnv *, jclass, jlong h) {
    engine * e = (engine *) (intptr_t) h;
    return e && e->npu;
}

// 16 kHz mono float samples in [-1, 1] → the text as UTF-8 (empty when nothing was said), or null on failure. After a
// failure the caller frees the handle: the NPU session may be gone, and only a fresh load gets a new one.
extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_ikohub_voice_LocalWhisper_nativeTranscribe(JNIEnv * env, jclass, jlong h, jfloatArray pcm, jstring prompt, jint threads) {
    engine * e = (engine *) (intptr_t) h;
    if (!e) return NULL;
    const char * p = prompt ? env->GetStringUTFChars(prompt, NULL) : NULL;
    jsize n = env->GetArrayLength(pcm);
    jfloat * s = env->GetFloatArrayElements(pcm, NULL);

    struct whisper_full_params wp = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    wp.n_threads        = threads;
    wp.language         = "en";
    wp.translate        = false;
    wp.no_timestamps    = true;
    wp.print_special    = false;
    wp.print_progress   = false;
    wp.print_realtime   = false;
    wp.print_timestamps = false;
    wp.greedy.best_of   = 1;
    wp.temperature_inc  = 0.0f;
    wp.initial_prompt   = (p && *p) ? p : NULL;
    wp.vad              = e->vad_path && *e->vad_path;
    wp.vad_model_path   = e->vad_path;
    wp.vad_params       = whisper_vad_default_params();

    int rc = -1;
    try {
        rc = whisper_full(e->ctx, wp, s, n);
    } catch (const std::exception & x) {
        LOGE("transcribe failed: %s", x.what());
    } catch (...) {
        LOGE("transcribe failed");
    }
    env->ReleaseFloatArrayElements(pcm, s, JNI_ABORT);
    if (p) env->ReleaseStringUTFChars(prompt, p);
    if (rc != 0) return NULL;

    size_t cap = 256, len = 0;
    char * out = (char *) malloc(cap);
    out[0] = 0;
    for (int i = 0; i < whisper_full_n_segments(e->ctx); i++) {
        const char * t = whisper_full_get_segment_text(e->ctx, i);
        size_t tl = strlen(t);
        if (len + tl + 1 > cap) { while (len + tl + 1 > cap) cap *= 2; out = (char *) realloc(out, cap); }
        memcpy(out + len, t, tl + 1);
        len += tl;
    }
    // UTF-8 bytes, decoded in Kotlin (NewStringUTF wants modified UTF-8 and aborts on a split multi-byte token)
    jbyteArray r = env->NewByteArray((jsize) len);
    env->SetByteArrayRegion(r, 0, (jsize) len, (const jbyte *) out);
    free(out);
    return r;
}

extern "C" JNIEXPORT void JNICALL
Java_com_ikohub_voice_LocalWhisper_nativeFree(JNIEnv *, jclass, jlong h) {
    engine_free((engine *) (intptr_t) h);
}
