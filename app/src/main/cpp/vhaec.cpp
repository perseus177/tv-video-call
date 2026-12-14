// Vlastné potlačenie ozveny (AEC3) pre videohovor-tv.
//
// WebRTC na Androide napevno používa AECM (mobile_mode), ktoré na TV s reproduktormi cez HDMI/AVR
// nestačí. Tu beží samostatná kópia webrtc-audio-processing (AEC3 + NS + HPF + AGC2), napojená cez
// ExternalAudioProcessingFactory:
//   render pre-processing  → AnalyzeReverseStream (zvuk druhej strany = referencia ozveny)
//   capture post-processing → ProcessStream (mikrofón, vyčistený na mieste)
// Dáta prichádzajú ako float vo „FloatS16“ rozsahu (±32768), 10 ms, mono kanál 0.

#include <jni.h>
#include <android/log.h>
#include <atomic>
#include <cmath>
#include <mutex>
#include <vector>

#include "modules/audio_processing/include/audio_processing.h"

#define TAG "VH-AEC"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

struct Aec {
    webrtc::AudioProcessing* apm = nullptr;
    std::atomic<bool> enabled{true};
    std::atomic<long> renderFrames{0};
    std::atomic<long> captureFrames{0};
    std::atomic<int> lastError{0};
    std::vector<float> renderTmp;
    std::mutex renderMu;  // renderTmp
};

constexpr float kScale = 32768.f;

// Zvukový profil: 0 = NS vysoké + AGC2, 1 = NS mierne bez AGC, 2 = len AEC3 (+HPF).
// (AGC2 v tichu dvíha šum miestnosti, NS kHigh robí „bublanie“ — porovnanie ušami 2026-12-14.)
void applyProfile(webrtc::AudioProcessing* apm, int profile) {
    webrtc::AudioProcessing::Config c;
    c.echo_canceller.enabled = true;
    c.echo_canceller.mobile_mode = false;  // AEC3, nie AECM
    c.high_pass_filter.enabled = true;
    c.gain_controller1.enabled = false;
    c.noise_suppression.enabled = profile <= 1;
    c.noise_suppression.level = profile == 0
        ? webrtc::AudioProcessing::Config::NoiseSuppression::kHigh
        : webrtc::AudioProcessing::Config::NoiseSuppression::kModerate;
    c.gain_controller2.enabled = profile == 0;
    c.gain_controller2.adaptive_digital.enabled = profile == 0;
    apm->ApplyConfig(c);
    LOGI("APM profil %d: AEC3%s%s", profile,
         profile == 0 ? " + NS(high) + AGC2" : (profile == 1 ? " + NS(moderate)" : ""), " + HPF");
}

webrtc::AudioProcessing* createApm(int profile) {
    webrtc::AudioProcessing* apm = webrtc::AudioProcessingBuilder().Create();
    applyProfile(apm, profile);
    return apm;
}

inline Aec* toAec(jlong h) { return reinterpret_cast<Aec*>(h); }

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_sk_videohovor_tv_NativeAec_nativeCreate(JNIEnv*, jclass, jint profile) {
    auto* a = new Aec();
    a->apm = createApm(profile);
    return reinterpret_cast<jlong>(a);
}

JNIEXPORT void JNICALL
Java_sk_videohovor_tv_NativeAec_nativeDestroy(JNIEnv*, jclass, jlong h) {
    Aec* a = toAec(h);
    if (!a) return;
    delete a->apm;
    delete a;
}

JNIEXPORT void JNICALL
Java_sk_videohovor_tv_NativeAec_nativeSetProfile(JNIEnv*, jclass, jlong h, jint profile) {
    if (Aec* a = toAec(h)) applyProfile(a->apm, profile);
}

JNIEXPORT void JNICALL
Java_sk_videohovor_tv_NativeAec_nativeSetEnabled(JNIEnv*, jclass, jlong h, jboolean on) {
    if (Aec* a = toAec(h)) a->enabled = on;
}

// Zvuk druhej strany (pred prehraním) — len analýza, dáta sa nemenia.
JNIEXPORT void JNICALL
Java_sk_videohovor_tv_NativeAec_nativeRender(JNIEnv* env, jclass, jlong h, jobject buf, jint frames) {
    Aec* a = toAec(h);
    if (!a || frames <= 0) return;
    auto* data = static_cast<float*>(env->GetDirectBufferAddress(buf));
    if (!data) return;
    std::lock_guard<std::mutex> lock(a->renderMu);
    a->renderTmp.resize(frames);
    for (int i = 0; i < frames; ++i) a->renderTmp[i] = data[i] / kScale;
    const float* ch[1] = {a->renderTmp.data()};
    webrtc::StreamConfig sc(frames * 100, 1);
    int err = a->apm->AnalyzeReverseStream(ch, sc);
    if (err != 0) a->lastError = err;
    a->renderFrames++;
}

// Mikrofón — vyčistí sa na mieste (ozvena, šum, zosilnenie).
JNIEXPORT void JNICALL
Java_sk_videohovor_tv_NativeAec_nativeCapture(JNIEnv* env, jclass, jlong h, jobject buf, jint frames) {
    Aec* a = toAec(h);
    if (!a || frames <= 0) return;
    a->captureFrames++;
    if (!a->enabled) return;
    auto* data = static_cast<float*>(env->GetDirectBufferAddress(buf));
    if (!data) return;
    for (int i = 0; i < frames; ++i) data[i] /= kScale;
    float* ch[1] = {data};
    webrtc::StreamConfig sc(frames * 100, 1);
    a->apm->set_stream_delay_ms(0);  // AEC3 si oneskorenie odhaduje sám
    int err = a->apm->ProcessStream(ch, sc, sc, ch);
    if (err != 0) a->lastError = err;
    for (int i = 0; i < frames; ++i) {
        float v = data[i] * kScale;
        data[i] = v > 32767.f ? 32767.f : (v < -32768.f ? -32768.f : v);
    }
}

// [ERL dB, ERLE dB, oneskorenie ms, render rámce, capture rámce, posledná chyba]; NaN = nedostupné
JNIEXPORT jdoubleArray JNICALL
Java_sk_videohovor_tv_NativeAec_nativeStats(JNIEnv* env, jclass, jlong h) {
    jdoubleArray out = env->NewDoubleArray(6);
    Aec* a = toAec(h);
    double v[6] = {NAN, NAN, NAN, 0, 0, 0};
    if (a) {
        webrtc::AudioProcessingStats s = a->apm->GetStatistics(true);
        if (s.echo_return_loss) v[0] = *s.echo_return_loss;
        if (s.echo_return_loss_enhancement) v[1] = *s.echo_return_loss_enhancement;
        if (s.delay_ms) v[2] = *s.delay_ms;
        v[3] = (double) a->renderFrames.load();
        v[4] = (double) a->captureFrames.load();
        v[5] = (double) a->lastError.load();
    }
    env->SetDoubleArrayRegion(out, 0, 6, v);
    return out;
}

}  // extern "C"
