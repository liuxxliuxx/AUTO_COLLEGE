#include <jni.h>
#include <algorithm>
#include <cstdint>
#include <string>
#include <thread>
#include <vector>
#include "whisper.h"

extern "C" JNIEXPORT jlong JNICALL
Java_com_upcpocket_app_recording_WhisperNative_open(JNIEnv* env, jobject, jstring model) {
    whisper_log_set([](enum ggml_log_level, const char*, void*) {}, nullptr);
    const char* path = env->GetStringUTFChars(model, nullptr);
    if (!path) return 0;
    auto params = whisper_context_default_params();
    params.use_gpu = false;
    auto* context = whisper_init_from_file_with_params(path, params);
    env->ReleaseStringUTFChars(model, path);
    return reinterpret_cast<jlong>(context);
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_upcpocket_app_recording_WhisperNative_decode(JNIEnv* env, jobject, jlong handle, jshortArray samples) {
    const auto size = env->GetArrayLength(samples);
    std::vector<jshort> pcm(size);
    env->GetShortArrayRegion(samples, 0, size, pcm.data());
    std::vector<float> audio(size);
    std::transform(pcm.begin(), pcm.end(), audio.begin(), [](jshort s) { return s / 32768.0f; });
    auto* context = reinterpret_cast<whisper_context*>(handle);
    auto params = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    params.language = "zh";
    params.translate = false;
    params.no_context = true;
    params.n_threads = std::min(4u, std::max(1u, std::thread::hardware_concurrency()));
    params.print_progress = params.print_realtime = params.print_timestamps = false;
    if (whisper_full(context, params, audio.data(), size) != 0) return nullptr;
    std::string result;
    for (int i = 0; i < whisper_full_n_segments(context); ++i) {
        const char* sentence = whisper_full_get_segment_text(context, i);
        if (sentence) result += sentence;
    }
    auto bytes = env->NewByteArray(static_cast<jsize>(result.size()));
    if (bytes) env->SetByteArrayRegion(bytes, 0, static_cast<jsize>(result.size()),
                                      reinterpret_cast<const jbyte*>(result.data()));
    return bytes;
}

extern "C" JNIEXPORT void JNICALL
Java_com_upcpocket_app_recording_WhisperNative_close(JNIEnv*, jobject, jlong handle) {
    whisper_free(reinterpret_cast<whisper_context*>(handle));
}
