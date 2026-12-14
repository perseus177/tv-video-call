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
#include <chrono>
#include <cstdint>
#include <cstdio>
#include <string>
#include <cmath>
#include <mutex>
#include <vector>

#include "modules/audio_processing/include/audio_processing.h"

#define TAG "VH-AEC"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

// Diagnostická nahrávka jedného zvukového toku (len na výslovný pokyn v zrkadlovom teste).
struct Rec {
    std::vector<int16_t> pcm;
    std::vector<int64_t> timesMs;  // čas príchodu každého 10 ms rámca (odhalí výpadky)
    size_t capacity = 0;
    int rate = 0;
    int skipped = 0;
};

int64_t nowMs() {
    return std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::steady_clock::now().time_since_epoch()).count();
}

// data = FloatS16 (±32768)
void recAppend(Rec& r, const float* data, int frames, int seconds) {
    if (r.rate == 0) {
        r.rate = frames * 100;
        r.capacity = static_cast<size_t>(r.rate) * seconds;
        r.pcm.reserve(r.capacity);
    }
    if (frames * 100 != r.rate || r.pcm.size() + frames > r.capacity) {
        r.skipped++;
        return;
    }
    r.timesMs.push_back(nowMs());
    for (int i = 0; i < frames; ++i) {
        float v = data[i];
        r.pcm.push_back(static_cast<int16_t>(v > 32767.f ? 32767.f : (v < -32768.f ? -32768.f : v)));
    }
}

bool writeWav(const std::string& path, const Rec& r) {
    FILE* f = fopen(path.c_str(), "wb");
    if (!f) return false;
    const uint32_t dataBytes = static_cast<uint32_t>(r.pcm.size() * 2);
    const uint32_t rate = static_cast<uint32_t>(r.rate > 0 ? r.rate : 48000);
    const uint32_t byteRate = rate * 2, riff = 36 + dataBytes, fmtLen = 16;
    const uint16_t pcmFmt = 1, ch = 1, align = 2, bits = 16;
    fwrite("RIFF", 1, 4, f); fwrite(&riff, 4, 1, f); fwrite("WAVEfmt ", 1, 8, f);
    fwrite(&fmtLen, 4, 1, f); fwrite(&pcmFmt, 2, 1, f); fwrite(&ch, 2, 1, f);
    fwrite(&rate, 4, 1, f); fwrite(&byteRate, 4, 1, f); fwrite(&align, 2, 1, f); fwrite(&bits, 2, 1, f);
    fwrite("data", 1, 4, f); fwrite(&dataBytes, 4, 1, f);
    if (!r.pcm.empty()) fwrite(r.pcm.data(), 2, r.pcm.size(), f);
    fclose(f);
    return true;
}

struct Aec {
    std::mutex recMu;
    std::atomic<bool> recording{false};
    int recSeconds = 0;
    Rec rec[3];  // 0 = do reproduktorov (render), 1 = mikrofón pred spracovaním, 2 = mikrofón po spracovaní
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
    if (a->recording.load()) {
        std::lock_guard<std::mutex> rl(a->recMu);
        if (a->recording.load()) recAppend(a->rec[0], data, frames, a->recSeconds);
    }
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
    auto* data = static_cast<float*>(env->GetDirectBufferAddress(buf));
    if (!data) return;
    const bool rec = a->recording.load();
    if (rec) {
        std::lock_guard<std::mutex> rl(a->recMu);
        if (a->recording.load()) recAppend(a->rec[1], data, frames, a->recSeconds);
    }
    if (!a->enabled) {
        if (rec) {
            std::lock_guard<std::mutex> rl(a->recMu);
            if (a->recording.load()) recAppend(a->rec[2], data, frames, a->recSeconds);
        }
        return;
    }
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
    if (rec) {
        std::lock_guard<std::mutex> rl(a->recMu);
        if (a->recording.load()) recAppend(a->rec[2], data, frames, a->recSeconds);
    }
}

// Diagnostika: začne nahrávať [seconds] sekúnd všetkých troch tokov do pamäte.
JNIEXPORT void JNICALL
Java_sk_videohovor_tv_NativeAec_nativeRecStart(JNIEnv*, jclass, jlong h, jint seconds) {
    Aec* a = toAec(h);
    if (!a) return;
    std::lock_guard<std::mutex> rl(a->recMu);
    for (auto& r : a->rec) r = Rec();
    a->recSeconds = seconds;
    a->recording = true;
}

// Diagnostika: ukončí nahrávanie a zapíše <dir>/<tag>_render.wav, _mic_in.wav, _mic_out.wav, _times.csv.
JNIEXPORT jstring JNICALL
Java_sk_videohovor_tv_NativeAec_nativeRecSave(JNIEnv* env, jclass, jlong h, jstring jdir, jstring jtag) {
    Aec* a = toAec(h);
    if (!a) return env->NewStringUTF("no handle");
    const char* cdir = env->GetStringUTFChars(jdir, nullptr);
    const char* ctag = env->GetStringUTFChars(jtag, nullptr);
    const std::string base = std::string(cdir) + "/" + ctag;
    env->ReleaseStringUTFChars(jdir, cdir);
    env->ReleaseStringUTFChars(jtag, ctag);

    std::lock_guard<std::mutex> rl(a->recMu);
    a->recording = false;
    static const char* names[3] = {"render", "mic_in", "mic_out"};
    std::string summary;
    bool ok = true;
    FILE* tf = fopen((base + "_times.csv").c_str(), "w");
    for (int i = 0; i < 3; ++i) {
        const Rec& r = a->rec[i];
        ok = writeWav(base + "_" + names[i] + ".wav", r) && ok;
        if (tf) for (size_t k = 0; k < r.timesMs.size(); ++k)
            fprintf(tf, "%s,%zu,%lld\n", names[i], k, static_cast<long long>(r.timesMs[k]));
        char line[96];
        snprintf(line, sizeof(line), "%s %.1fs@%d skip=%d; ", names[i],
                 r.rate > 0 ? static_cast<double>(r.pcm.size()) / r.rate : 0.0, r.rate, r.skipped);
        summary += line;
    }
    if (tf) fclose(tf);
    for (auto& r : a->rec) r = Rec();
    if (!ok) summary += "CHYBA zápisu";
    return env->NewStringUTF(summary.c_str());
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
