#include "NativeBmwMeasurement.h"
#include <cmath>
#include "NativeBmwDspMath.h"
#include "NativeBmwDspProcessor.h"
// Declarations only -- NOT defining DR_WAV_IMPLEMENTATION here. DrWavImpl.cpp defines it once
// for the app (native-tests/drwav_impl.cpp for the host tests).
#include "third_party/dr_wav.h"

namespace NativeBmwDsp {

namespace {
// See configureMeasurementGenerator()'s timing-reference branch.
constexpr float kTimingRefChirpLevelOffsetDb = 4.f;
}  // namespace

void configureMeasurementGenerator(NativeBmwMeasurementGenerator& generator, const Params& p,
                                   float sampleRate) {
    // Control-thread only, on a DirtyMeasGen transition -- never per sample. (Re)builds
    // unconditionally for the active type; see the DirtyMeasGen comment in configure() for why
    // that's correct even for a param edit while already running.
    if (p.measGenType == 1) {
        if (p.measGenTimingRefEnabled) {
            // Timing chirp runs 4 dB hotter than the sweep (matches the measured ratio in an
            // actual REW-exported Acoustic Timing Reference file: chirp -8 dBFS vs sweep
            // -12 dBFS), clamped so a sweep level close to 0 dBFS can't push the chirp into
            // clipping.
            const float chirpLevelDb =
                std::min(0.f, p.measGenSweepLevelDb + kTimingRefChirpLevelOffsetDb);
            generator.configureTimingRef(p.measGenTimingRefMidStartHz, p.measGenTimingRefMidEndHz,
                                         p.measGenTimingRefLowStartHz, p.measGenTimingRefLowEndHz,
                                         p.measGenSweepDurationS, dbToLin(p.measGenSweepLevelDb),
                                         dbToLin(chirpLevelDb), p.measGenTimingRefSplitChannels,
                                         sampleRate);
        } else {
            generator.configureSweep(p.measGenSweepStartHz, p.measGenSweepEndHz,
                                     p.measGenSweepDurationS, dbToLin(p.measGenSweepLevelDb),
                                     sampleRate);
        }
    } else if (p.measGenType == 2) {
        generator.configurePink(p.measGenPinkPeriodS, dbToLin(p.measGenPinkLevelDb), sampleRate);
    }
}
void applyMeasurementGenerator(NativeBmwMeasurementGenerator& generator, const Params& p, float& l,
                               float& r) {
    // Replaces the real input entirely, before the capture tap sees it, so a measurement run's
    // captured "raw input" is the actual stimulus and the raw-input/output WAV pair is a valid
    // stimulus/response pair for a null test. processFrame() then runs the substituted signal
    // through the identical path real playback does, not a separate tap.
    if (p.measGenType == 1) {
        if (p.measGenTimingRefEnabled) {
            // Different content per channel (silence / timing chirp on l only / sweep on both) --
            // see nextTimingRefSample()'s own comment for why this exists.
            generator.nextTimingRefSample(l, r);
        } else {
            const float g = static_cast<float>(generator.nextSweepSample());
            l = g;
            r = g;
        }
    } else if (p.measGenType == 2) {
        const float g = static_cast<float>(generator.nextPinkSample());
        l = g;
        r = g;
    }
}

void CaptureRecorder::start(bool swapIn, std::vector<float>& rawInL, std::vector<float>& rawInR,
                            std::vector<float>& outL, std::vector<float>& outR) {
    if (swapIn) {
        rawInL_.swap(rawInL);
        rawInR_.swap(rawInR);
        outL_.swap(outL);
        outR_.swap(outR);
    }
    capacity_ = rawInL_.size();
    writeIndex_.store(0, std::memory_order_relaxed);
    enabled_ = capacity_ > 0;
}
std::size_t CaptureRecorder::take(std::vector<float>& rawInL, std::vector<float>& rawInR,
                                  std::vector<float>& outL, std::vector<float>& outR) {
    enabled_ = false;
    const std::size_t frames = std::min(frameCount(), capacity_);
    rawInL.swap(rawInL_);
    rawInR.swap(rawInR_);
    outL.swap(outL_);
    outR.swap(outR_);
    capacity_ = 0;
    return frames;
}

}  // namespace NativeBmwDsp

bool NativeBmwDspProcessor::CaptureSnapshot::exportWav(const char* rawInPath, const char* outPath,
                                                       CaptureExportResult& result) const {
    if (!rawInPath || !outPath) {
        return false;
    }
    const std::size_t n = frames;
    if (n == 0) {
        return false;
    }

    auto writeStereo = [&](const char* path, const float* left, const float* right) -> bool {
        drwav wav;
        drwav_data_format format;
        format.container = drwav_container_riff;
        format.format = DR_WAVE_FORMAT_IEEE_FLOAT;
        format.channels = 2;
        format.sampleRate = static_cast<drwav_uint32>(sampleRate);
        format.bitsPerSample = 32;
        if (!drwav_init_file_write(&wav, path, &format, nullptr)) {
            return false;
        }
        // Stream in fixed-size chunks rather than materializing the whole interleaved buffer up
        // front -- at the max 30s capture window that's ~11.5MB per call, on top of the ~46MB
        // already held across the four capture buffers.
        constexpr std::size_t kChunkFrames = 4096;
        std::array<float, kChunkFrames * 2> chunk{};
        drwav_uint64 totalWritten = 0;
        for (std::size_t offset = 0; offset < n; offset += kChunkFrames) {
            const std::size_t count = std::min(kChunkFrames, n - offset);
            for (std::size_t i = 0; i < count; ++i) {
                chunk[i * 2] = left[offset + i];
                chunk[i * 2 + 1] = right[offset + i];
            }
            totalWritten += drwav_write_pcm_frames(&wav, count, chunk.data());
        }
        drwav_uninit(&wav);
        return totalWritten == n;
    };

    if (!writeStereo(rawInPath, rawInL.data(), rawInR.data())) {
        return false;
    }
    if (!writeStereo(outPath, outL.data(), outR.data())) {
        return false;
    }

    // Null test: RMS of (final output - raw input) across both channels. Near-silent when the
    // DSP genuinely isn't changing the signal beyond headroom/tilt/limiter defaults; a nonzero
    // reading pinpoints that *something* in the chain is doing more than expected.
    float peakIn = 0.f, peakOut = 0.f, diffSumSq = 0.f;
    for (std::size_t i = 0; i < n; ++i) {
        peakIn = std::max({peakIn, std::fabs(rawInL[i]), std::fabs(rawInR[i])});
        peakOut = std::max({peakOut, std::fabs(outL[i]), std::fabs(outR[i])});
        const float dl = outL[i] - rawInL[i];
        const float dr = outR[i] - rawInR[i];
        diffSumSq += dl * dl + dr * dr;
    }
    const float rms = std::sqrt(diffSumSq / static_cast<float>(n * 2));
    result.peakInDb = peakIn > 0.f ? 20.f * std::log10(peakIn) : -100.f;
    result.peakOutDb = peakOut > 0.f ? 20.f * std::log10(peakOut) : -100.f;
    result.nullTestRmsDb = rms > 0.f ? 20.f * std::log10(rms) : -100.f;
    return true;
}
