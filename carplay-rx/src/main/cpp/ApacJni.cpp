// One context per buffered music decoder. The Kotlin pump owns it on a single worker.
#include "apac/decoder.h"
#include <jni.h>
#include <cmath>
#include <memory>

namespace {
constexpr int kFrames = 1024;
constexpr int kChannels = 6;
constexpr int kSamples = kFrames * kChannels;
constexpr uint32_t kMpeg51D = 0x007c0006;  // C L R Ls Rs LFE
constexpr uint32_t kMpeg51A = 0x00790006;  // L R C LFE Ls Rs
struct Context {
    apac::ASPDecoder decoder;
    uint8_t packet[65536];
    float output[kSamples];
    int16_t pcm[kSamples];
    bool waveOrder;
};

int16_t pcm16(float f) {
    if (!std::isfinite(f)) return 0;
    if (f >= 32767.f / 32768.f) return 32767;
    if (f <= -1.f) return -32768;
    return static_cast<int16_t>(std::lrintf(f * 32768.f));
}
}

extern "C" JNIEXPORT jlong JNICALL
Java_dev_carbridge_rx_ApacDecoder_create(JNIEnv* env, jobject, jbyteArray config) {
    uint8_t data[512] = {};
    const int length = env->GetArrayLength(config);
    if (length < 8 || length > static_cast<int>(sizeof data)) return 0;
    env->GetByteArrayRegion(config, 0, length, reinterpret_cast<jbyte*>(data));
    apac::BitstreamReader bits(data, length);
    apac::GlobalConfig cfg{};
    // Live input must be a complete, supported channel configuration. No partial
    // acceptance of unknown scenes, unlike the synthetic offline comparison tool.
    if (cfg.Deserialize(bits) != apac::kOk || !cfg.deserialized || bits.BitsRemaining() < 0 ||
        cfg.numCodecConfigs != 1 || cfg.sampleRate != 48000 || cfg.numChannels != kChannels ||
        (cfg.layout.tag != kMpeg51D && cfg.layout.tag != kMpeg51A) ||
        cfg.frameLength != kFrames) return 0;
    std::unique_ptr<Context> ctx(new (std::nothrow) Context{});
    if (!ctx || ctx->decoder.Initialize(cfg) != apac::kOk ||
        ctx->decoder.NumChannels() != kChannels || ctx->decoder.FrameLength() != kFrames) return 0;
    ctx->waveOrder = cfg.layout.tag == kMpeg51A;
    return reinterpret_cast<jlong>(ctx.release());
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_dev_carbridge_rx_ApacDecoder_decodeFrame(JNIEnv* env, jobject, jlong handle, jbyteArray packet) {
    auto* ctx = reinterpret_cast<Context*>(handle);
    const int size = env->GetArrayLength(packet);
    if (!ctx || size <= 0 || size > static_cast<int>(sizeof ctx->packet)) return nullptr;
    env->GetByteArrayRegion(packet, 0, size, reinterpret_cast<jbyte*>(ctx->packet));
    uint32_t frames = 0;
    if (ctx->decoder.DecodeFrame(ctx->packet, size, ctx->output, &frames) || frames != kFrames)
        return nullptr;
    constexpr int toMpeg[] = {2, 0, 1, 4, 5, 3};
    for (int i = 0; i < kSamples; i += kChannels)
        for (int c = 0; c < kChannels; ++c)
            ctx->pcm[i+c] = pcm16(ctx->output[i + (ctx->waveOrder ? toMpeg[c] : c)]);
    auto result = env->NewByteArray(sizeof ctx->pcm);
    if (result) env->SetByteArrayRegion(result, 0, sizeof ctx->pcm, reinterpret_cast<jbyte*>(ctx->pcm));
    return result;
}

extern "C" JNIEXPORT void JNICALL
Java_dev_carbridge_rx_ApacDecoder_dispose(JNIEnv*, jobject, jlong handle) {
    delete reinterpret_cast<Context*>(handle);
}
