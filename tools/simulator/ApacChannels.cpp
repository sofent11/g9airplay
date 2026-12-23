// Test-only adapter for check-apac.py. Never linked into the app. The input
// consists solely of generated channel tones, one length-prefixed block at a time.
#include "apac/decoder.h"
#include <cstdint>
#include <cstdio>
#include <memory>
#include <vector>

static bool readBlock(std::vector<uint8_t>& block) {
    uint32_t size;
    if (fread(&size, sizeof(size), 1, stdin) != 1 || !size || size > 65536) return false;
    block.resize(size);
    return fread(block.data(), 1, size, stdin) == size;
}

int main() {
    uint32_t header[2]; // expected Core Audio layout tag, number of packets
    std::vector<uint8_t> block;
    if (fread(header, sizeof(header), 1, stdin) != 1 || !readBlock(block)) return 1;
    apac::GlobalConfig config{};
    apac::BitstreamReader reader(block.data(), block.size());
    const auto status = config.Deserialize(reader);
    // This version of afconvert adds scene metadata after the complete channel
    // configuration. Test only the channel core against Apple's PCM reference.
    // This is NOT a way to accept an unsupported user file or a live stream.
    if ((status != apac::kOk && status != apac::kLimitNeedsAudioScene) ||
        config.layout.tag != header[0] || config.numChannels != (header[0] & 0xffff) ||
        config.numChannels < 6 || config.numChannels > 12 ||
        config.sampleRate != 48000 || config.frameLength != 1024) {
        fprintf(stderr, "Unexpected synthetic APAC config, status %u\n", status);
        return 2;
    }
    std::unique_ptr<apac::ASPDecoder> decoder(new apac::ASPDecoder());
    if (decoder->Initialize(config) || decoder->NumChannels() != config.numChannels ||
        decoder->FrameLength() != config.frameLength) return 3;
    std::vector<float> pcm(config.frameLength * config.numChannels);
    for (uint32_t i = 0; i < header[1]; ++i) {
        if (!readBlock(block)) return 4;
        uint32_t frames = 0;
        const auto error = decoder->DecodeFrame(block.data(), block.size(), pcm.data(), &frames);
        if (error || frames != config.frameLength) {
            fprintf(stderr, "Audio packet %u failed, status %u, frames %u\n", i, error, frames);
            return 5;
        }
        if (fwrite(pcm.data(), sizeof(float), pcm.size(), stdout) != pcm.size()) return 6;
    }
    return getchar() == EOF && !ferror(stdin) && !fflush(stdout) ? 0 : 7;
}
