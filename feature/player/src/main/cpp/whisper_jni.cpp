#include <jni.h>
#include <string>
#include "whisper.h"

extern "C" {

JNIEXPORT jlong JNICALL
Java_dev_anilbeesetti_nextplayer_feature_player_translation_WhisperNative_nativeInit(
        JNIEnv *env, jobject, jstring modelPath) {
    const char *path = env->GetStringUTFChars(modelPath, nullptr);
    whisper_context_params cparams = whisper_context_default_params();
    cparams.use_gpu = false;
    cparams.flash_attn = true;
    whisper_context *ctx = whisper_init_from_file_with_params(path, cparams);
    env->ReleaseStringUTFChars(modelPath, path);
    return reinterpret_cast<jlong>(ctx);
}

JNIEXPORT jstring JNICALL
Java_dev_anilbeesetti_nextplayer_feature_player_translation_WhisperNative_nativeTranscribe(
        JNIEnv *env, jobject, jlong handle, jfloatArray samples, jstring language) {
    auto *ctx = reinterpret_cast<whisper_context *>(handle);
    if (ctx == nullptr) return env->NewStringUTF("");
    jsize n = env->GetArrayLength(samples);
    jfloat *data = env->GetFloatArrayElements(samples, nullptr);
    whisper_full_params params = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    params.n_threads = 6;
    params.translate = false;
    // Auto-detect on the first window, then lock to the detected language:
    // re-detecting every window wastes time and can flip languages.
    const char *lang_chars = language != nullptr
        ? env->GetStringUTFChars(language, nullptr) : nullptr;
    params.language = lang_chars; // nullptr = auto-detect
    params.detect_language = false;
    params.print_progress = false;
    params.print_realtime = false;
    params.print_timestamps = false;
    params.print_special = false;
    params.no_timestamps = false;
    params.suppress_blank = true;
    params.suppress_nst = true;
    params.no_context = true;
    params.single_segment = false;
    params.temperature = 0.0f;
    // Encoder context proportional to the window (1500 = 30 s) so a 12 s
    // window does not pay for a fully padded 30 s encode on a Helio P60.
    int audio_ctx = (int) (n / 16000.0 * 50.0) + 64;
    if (audio_ctx < 256) audio_ctx = 256;
    if (audio_ctx > 1500) audio_ctx = 1500;
    params.audio_ctx = audio_ctx;
    int rc = whisper_full(ctx, params, data, n);
    if (lang_chars != nullptr) env->ReleaseStringUTFChars(language, lang_chars);
    env->ReleaseFloatArrayElements(samples, data, JNI_ABORT);
    if (rc != 0) return env->NewStringUTF("error\twhisper failed");
    std::string out;
    // First line: detected source language, e.g. "lang\ten".
    const char *lang = whisper_lang_str(whisper_full_lang_id(ctx));
    out += "lang\t";
    out += (lang != nullptr ? lang : "");
    out += "\n";
    const int segments = whisper_full_n_segments(ctx);
    for (int i = 0; i < segments; ++i) {
        const char *text = whisper_full_get_segment_text(ctx, i);
        if (text == nullptr) continue;
        const long long t0 = whisper_full_get_segment_t0(ctx, i) * 10; // centiseconds -> ms
        const long long t1 = whisper_full_get_segment_t1(ctx, i) * 10;
        out += std::to_string(t0) + "\t" + std::to_string(t1) + "\t" + text + "\n";
    }
    return env->NewStringUTF(out.c_str());
}

JNIEXPORT void JNICALL
Java_dev_anilbeesetti_nextplayer_feature_player_translation_WhisperNative_nativeFree(
        JNIEnv *, jobject, jlong handle) {
    auto *ctx = reinterpret_cast<whisper_context *>(handle);
    if (ctx != nullptr) whisper_free(ctx);
}

} // extern "C"
