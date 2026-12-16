#include "test_support.h"

#include <algorithm>
#include <cmath>
#include <vector>

using namespace nbtest;

// -1 dBFS, matching NativeBmwDspProcessor::kLimiterCeilingLin (0.891251).
constexpr float kCeiling = 0.891251f;

// Everything upstream of the limiter that would otherwise cut the level: headroom and tilt.
static void quietUpstream(std::array<float, kConfigSize>& c) {
    c[5] = 0.f;                                              // headroom 0 dB
    c[25] = 0.f;                                             // tilt off
}

TEST_CASE("master brick-wall limiter keeps the output near -1 dBFS and never clips") {
    NativeBmwDspProcessor proc;
    auto c = defaultConfig();
    quietUpstream(c);
    c[10] = c[11] = 6.f;   // +6 dB post gain -> ~ +5 dBFS into the limiter, hard overdrive

    proc.setSampleRate(kSampleRate);
    REQUIRE(proc.configure(c.data(), c.size()));

    auto warm = stereoSine(220.0, 0.9, 48000);
    proc.process(warm.data(), warm.size());
    auto win = stereoSine(220.0, 0.9, 32000);
    proc.process(win.data(), win.size());

    const float pk = peakAbs(win);
    INFO("peak out = ", pk, "  ceiling = ", kCeiling);
    CHECK(pk < 1.0f);                    // never a digital clip
    CHECK(pk <= kCeiling * 1.001f);      // lookahead peak hold: no overshoot past the ceiling
    CHECK(pk > 0.6f);                    // ...but it is clearly still limiting, not gating to silence
}

// Drives a bare MasterLimiter (-1 dBFS) with the same signal on both channels, returns its output.
static std::vector<float> runMasterLimiter(const std::vector<float>& mono) {
    NativeBmwDsp::MasterLimiter lim;
    lim.rebuild(kSampleRate, -1.f);
    lim.clear();
    std::vector<float> out(mono.size());
    for (std::size_t i = 0; i < mono.size(); ++i) {
        float l = mono[i], r = mono[i];
        lim.process(l, r);
        out[i] = std::max(std::fabs(l), std::fabs(r));
    }
    return out;
}

TEST_CASE("master limiter catches a single-sample spike") {
    std::vector<float> in(4800, 0.f);
    in[2000] = 2.f;   // +7 dB over the ceiling for one sample
    auto out = runMasterLimiter(in);
    const float pk = *std::max_element(out.begin(), out.end());
    INFO("peak out = ", pk);
    CHECK(pk <= kCeiling * 1.001f);
    CHECK(pk > 0.5f);  // turned down, not removed
}

TEST_CASE("master limiter catches a 1 ms burst shorter than its lookahead") {
    std::vector<float> in(9600, 0.f);
    for (int i = 0; i < 48; ++i) {
        in[3000 + i] = 2.f * static_cast<float>(std::sin(2 * 3.14159265358979 * 1000.0 * i / kSampleRate));
    }
    auto out = runMasterLimiter(in);
    const float pk = *std::max_element(out.begin(), out.end());
    INFO("peak out = ", pk);
    CHECK(pk <= kCeiling * 1.001f);
}

TEST_CASE("master limiter catches inter-sample (true) peaks") {
    // fs/4 sine at 45 degrees: every sample is at 0.707 of the waveform's real peak, so a
    // sample-peak limiter sees 0.85 (under the 0.891 ceiling) while the DAC outputs 1.2.
    const double amp = 1.2;
    std::vector<float> in(9600);
    for (std::size_t i = 0; i < in.size(); ++i) {
        in[i] = static_cast<float>(amp * std::sin(3.14159265358979 / 2 * i + 3.14159265358979 / 4));
    }
    NativeBmwDsp::MasterLimiter lim;
    lim.rebuild(kSampleRate, -1.f);
    lim.clear();
    float worstTruePeak = 0.f;
    float prev = 0.f;
    for (std::size_t i = 0; i < in.size(); ++i) {
        float l = in[i], r = in[i];
        lim.process(l, r);
        // At fs/4 consecutive samples are 90 degrees apart, so they give the sine's amplitude.
        if (i > 2400) {
            worstTruePeak = std::max(worstTruePeak, std::sqrt(l * l + prev * prev));
        }
        prev = l;
    }
    INFO("reconstructed peak out = ", worstTruePeak, "  ceiling = ", kCeiling);
    CHECK(worstTruePeak <= kCeiling);  // the detector's margin covers its own interpolation error
    CHECK(worstTruePeak > 0.8f);
}

TEST_CASE("master limiter holds the ceiling on a near-Nyquist true peak") {
    // Review case: 19.2 kHz (0.4 fs) at phase 3pi/2. A 4-phase detector read at most 0.951 of its
    // real peak here and let the output sit ~0.44 dB over the ceiling.
    const double fs = kSampleRate, f = 19200.0, amp = 1.2;
    const double kPi = 3.14159265358979;
    NativeBmwDsp::MasterLimiter lim;
    lim.rebuild(kSampleRate, -1.f);
    lim.clear();
    // The output's amplitude at f, from its projection over whole cycles (0.4 fs -> 2 cycles
    // every 5 samples) once the limiter has settled.
    const std::size_t total = 19200, settle = 9600;
    double sinSum = 0, cosSum = 0;
    for (std::size_t i = 0; i < total; ++i) {
        float l = static_cast<float>(amp * std::sin(2 * kPi * f / fs * i + 3 * kPi / 2)), r = l;
        lim.process(l, r);
        if (i >= settle) {
            sinSum += l * std::sin(2 * kPi * f / fs * i);
            cosSum += l * std::cos(2 * kPi * f / fs * i);
        }
    }
    const double n = static_cast<double>(total - settle);
    const double outAmp = 2 * std::sqrt(sinSum * sinSum + cosSum * cosSum) / n;
    INFO("reconstructed amplitude out = ", outAmp, "  ceiling = ", kCeiling);
    CHECK(outAmp <= kCeiling);
    CHECK(outAmp > 0.8);
}

TEST_CASE("master limiter does not touch a signal already under the ceiling") {
    NativeBmwDspProcessor proc;
    auto c = defaultConfig();
    quietUpstream(c);

    const double amp = 0.05;  // ~ -26 dBFS, nowhere near -1
    auto out = renderSteadyState(proc, c, 500.0, amp, 24000, 16384);

    const double relDb = linToDb(channelMagnitudeAt(out, 0, 500.0) / amp);
    INFO("through-level rel = ", relDb, " dB");
    CHECK(std::fabs(relDb) < 1.0);
}

namespace {
float masterVolumePeak(float volumeDb, bool mute, std::size_t frames) {
    auto c = defaultConfig();
    c[nbschema::kMasterVolumeDb] = volumeDb;
    c[nbschema::kMasterMute] = mute ? 1.f : 0.f;
    NativeBmwDspProcessor proc;
    proc.setSampleRate(48000.f);
    REQUIRE(proc.configure(c.data(), c.size()));
    auto buf = stereoSine(1000.0, 0.25, frames, 48000.f);
    proc.process(buf.data(), buf.size());
    return peakAbs(buf);
}
}  // namespace

TEST_CASE("Master volume attenuates by its dB, mutes, and starts at its level with no ramp") {
    const float full = masterVolumePeak(0.f, false, 8192);
    const float minus20 = masterVolumePeak(-20.f, false, 8192);
    INFO("0 dB peak ", full, ", -20 dB peak ", minus20);
    CHECK(20.f * std::log10(minus20 / full) == doctest::Approx(-20.f).epsilon(0.02));
    CHECK(masterVolumePeak(-20.f, true, 8192) < 1e-5f);
    // A saved low volume must apply from the very first block: no 10 ms ramp down from full.
    CHECK(masterVolumePeak(-40.f, false, 64) < full * 0.0125f);
}

TEST_CASE("Master volume steps are ramped, not instant (no click)") {
    auto c = defaultConfig();
    NativeBmwDspProcessor proc;
    proc.setSampleRate(48000.f);
    REQUIRE(proc.configure(c.data(), c.size()));
    auto warm = stereoSine(1000.0, 0.25, 8192, 48000.f);
    proc.process(warm.data(), warm.size());
    const float before = peakAbs(std::vector<float>(warm.end() - 96 * 2, warm.end()));
    c[nbschema::kMasterVolumeDb] = -40.f;
    REQUIRE(proc.configure(c.data(), c.size()));
    auto after = stereoSine(1000.0, 0.25, 8192, 48000.f);
    proc.process(after.data(), after.size());
    // The first millisecond after the step is still near full level (a ~10 ms ramp, not a jump);
    // ~150 ms later the level has arrived at -40 dB.
    const float firstMs = peakAbs(std::vector<float>(after.begin(), after.begin() + 48 * 2));
    const float settled = peakAbs(std::vector<float>(after.end() - 96 * 2, after.end()));
    INFO("before ", before, ", first ms ", firstMs, ", settled ", settled);
    CHECK(firstMs > before * 0.8f);
    CHECK(settled == doctest::Approx(before * 0.01f).epsilon(0.1));
}

