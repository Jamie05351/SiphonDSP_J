#include "test_support.h"

#include "NativeBmwDspSchema.h"

using namespace nbtest;
namespace sch = nbschema;

// The level-matched A/B bypass (NativeBmwCompare.h): the untuned input in place of the tuned chain,
// at the tuned chain's loudness, through the master limiter and volume; held off while measuring;
// crossfaded; and fully off, the tuned output untouched.

namespace {

// Interleaved stereo sum of equal-amplitude sines, same on both channels.
std::vector<float> tones(std::initializer_list<double> freqs, double amp, std::size_t frames,
                         std::size_t startFrame = 0) {
    std::vector<float> buf(frames * 2, 0.f);
    for (double f : freqs) {
        const double w = 2.0 * kPi * f / kSampleRate;
        for (std::size_t n = 0; n < frames; ++n) {
            const float x = static_cast<float>(amp * std::sin(w * static_cast<double>(n + startFrame)));
            buf[2 * n] += x;
            buf[2 * n + 1] += x;
        }
    }
    return buf;
}

// Runs `frames` of the tones through proc, continuing the waveform from `pos` (advanced).
std::vector<float> run(NativeBmwDspProcessor& proc, std::initializer_list<double> freqs, double amp,
                       std::size_t frames, std::size_t& pos) {
    auto buf = tones(freqs, amp, frames, pos);
    proc.process(buf.data(), buf.size());
    pos += frames;
    return buf;
}

struct Meter {
    float requested, engaged, mix, matchDb, valid;
};
Meter meter(const NativeBmwDspProcessor& proc) {
    float v[NativeBmwDsp::CompareStage::kMeterSize];
    proc.readCompareMeter(v, NativeBmwDsp::CompareStage::kMeterSize);
    return {v[0], v[1], v[2], v[3], v[4]};
}

NativeBmwDspProcessor& started(NativeBmwDspProcessor& proc, const std::array<float, kConfigSize>& cfg) {
    proc.setSampleRate(kSampleRate);
    REQUIRE(proc.configure(cfg.data(), cfg.size()));
    return proc;
}

constexpr std::size_t kSecond = 48000;
constexpr std::size_t kWindow = 16384;

}  // namespace

TEST_CASE("the match is the tuned chain's loudness relative to the input") {
    // One 1 kHz tone: K-weighting scales both sides alike, so the match is the chain's gain there.
    auto cfg = defaultConfig();
    NativeBmwDspProcessor proc;
    started(proc, cfg);
    std::size_t pos = 0;
    run(proc, {1000.0}, 0.05, 3 * kSecond, pos);
    const auto tuned = run(proc, {1000.0}, 0.05, kWindow, pos);
    const double chainDb = linToDb(channelMagnitudeAt(tuned, 0, 1000.0) / 0.05);
    const Meter m = meter(proc);
    INFO("chain ", chainDb, " dB, match ", m.matchDb, " dB");
    CHECK(m.valid == 1.f);
    CHECK(m.requested == 0.f);
    CHECK(m.engaged == 0.f);
    CHECK(std::fabs(m.matchDb - chainDb) < 0.3);
}

TEST_CASE("the bypass plays the untuned input at the match") {
    // Default tuning: -6 dB headroom and a +3 dB tilt at 550 Hz, so 100 Hz and 4 kHz come out of
    // the tuned chain at different levels; in the bypass they're level again, at the match gain.
    auto cfg = defaultConfig();
    NativeBmwDspProcessor proc;
    started(proc, cfg);
    std::size_t pos = 0;
    run(proc, {100.0, 4000.0}, 0.05, 3 * kSecond, pos);
    const auto tuned = run(proc, {100.0, 4000.0}, 0.05, kWindow, pos);
    const double tunedTiltDb = linToDb(channelMagnitudeAt(tuned, 0, 4000.0) / channelMagnitudeAt(tuned, 0, 100.0));

    proc.setCompareBypass(true);
    run(proc, {100.0, 4000.0}, 0.05, kSecond / 2, pos);
    const auto bypass = run(proc, {100.0, 4000.0}, 0.05, kWindow, pos);
    const Meter m = meter(proc);
    const double low = linToDb(channelMagnitudeAt(bypass, 0, 100.0) / 0.05);
    const double high = linToDb(channelMagnitudeAt(bypass, 0, 4000.0) / 0.05);
    INFO("tuned 4k/100 ", tunedTiltDb, " dB; bypass 100 Hz ", low, " dB, 4 kHz ", high, " dB, match ", m.matchDb);
    CHECK(std::fabs(tunedTiltDb) > 1.0);  // the tuning really does shape it
    CHECK(m.engaged == 1.f);
    CHECK(m.mix == 1.f);
    CHECK(std::fabs(low - high) < 0.2);    // untuned: flat
    CHECK(std::fabs(low - m.matchDb) < 0.3);
    CHECK(std::fabs(high - m.matchDb) < 0.3);
}

TEST_CASE("master volume still applies to the bypass") {
    auto level = [](float volumeDb) {
        auto cfg = defaultConfig();
        cfg[sch::kMasterVolumeDb] = volumeDb;
        NativeBmwDspProcessor proc;
        started(proc, cfg);
        std::size_t pos = 0;
        run(proc, {1000.0}, 0.05, 2 * kSecond, pos);
        proc.setCompareBypass(true);
        run(proc, {1000.0}, 0.05, kSecond / 2, pos);
        return linToDb(channelMagnitudeAt(run(proc, {1000.0}, 0.05, kWindow, pos), 0, 1000.0));
    };
    const double full = level(0.f), down = level(-12.f);
    INFO("bypass at 0 dB volume ", full, " dB, at -12 dB ", down, " dB");
    CHECK(std::fabs((full - down) - 12.0) < 0.2);
}

TEST_CASE("measurement holds the bypass off") {
    auto cfg = defaultConfig();
    cfg[sch::kMeasurementNeutral] = 1.f;
    NativeBmwDspProcessor ref, proc;
    started(ref, cfg);
    started(proc, cfg);
    proc.setCompareBypass(true);
    std::size_t refPos = 0, pos = 0;
    const auto a = run(ref, {100.0, 4000.0}, 0.05, kSecond, refPos);
    const auto b = run(proc, {100.0, 4000.0}, 0.05, kSecond, pos);
    // The request is dropped, not held: turning measurement off later doesn't bring it back.
    CHECK(meter(proc).requested == 0.f);
    CHECK(meter(proc).engaged == 0.f);
    CHECK(a == b);
}

TEST_CASE("the generator drops the request too") {
    auto cfg = defaultConfig();
    cfg[sch::kMeasGenType] = 1.f;
    NativeBmwDspProcessor proc;
    started(proc, cfg);
    std::size_t pos = 0;
    run(proc, {1000.0}, 0.05, kSecond, pos);
    proc.setCompareBypass(true);
    run(proc, {1000.0}, 0.05, kSecond / 4, pos);
    CHECK(meter(proc).requested == 0.f);
    CHECK(meter(proc).engaged == 0.f);
    CHECK(meter(proc).mix == 0.f);
}

TEST_CASE("switched on before there is a match, the tuned chain keeps playing") {
    auto cfg = defaultConfig();
    NativeBmwDspProcessor ref, proc;
    started(ref, cfg);
    started(proc, cfg);
    proc.setCompareBypass(true);
    // Silence first: no match to play the input at.
    std::vector<float> silenceA(2 * kSecond, 0.f), silenceB(2 * kSecond, 0.f);
    ref.process(silenceA.data(), silenceA.size());
    proc.process(silenceB.data(), silenceB.size());
    CHECK(meter(proc).requested == 1.f);
    CHECK(meter(proc).engaged == 0.f);
    CHECK(meter(proc).valid == 0.f);
    CHECK(silenceA == silenceB);
    // Music arrives: once there's a match, the bypass comes in.
    std::size_t pos = 0;
    run(proc, {1000.0}, 0.05, kSecond / 4, pos);
    CHECK(meter(proc).valid == 1.f);
    CHECK(meter(proc).engaged == 1.f);
    CHECK(meter(proc).mix == 1.f);
}

TEST_CASE("deep bass's lift is in the match") {
    // A 40 Hz tone at -20 dB volume with deep bass at full strength: deep bass lifts it, and the
    // bypass (deep bass ramped out) plays at the same loudness.
    auto cfg = defaultConfig();
    cfg[sch::kMasterVolumeDb] = -20.f;
    cfg[sch::kDeepBassEnabled] = 1.f;
    cfg[sch::kDeepBassStrength] = 100.f;
    NativeBmwDspProcessor proc;
    started(proc, cfg);
    std::size_t pos = 0;
    run(proc, {40.0}, 0.05, 4 * kSecond, pos);
    const double tuned = linToDb(channelMagnitudeAt(run(proc, {40.0}, 0.05, kWindow, pos), 0, 40.0));
    proc.setCompareBypass(true);
    run(proc, {40.0}, 0.05, kSecond, pos);
    const double bypass = linToDb(channelMagnitudeAt(run(proc, {40.0}, 0.05, kWindow, pos), 0, 40.0));
    INFO("tuned ", tuned, " dB, bypass ", bypass, " dB, match ", meter(proc).matchDb, " dB");
    CHECK(meter(proc).engaged == 1.f);
    CHECK(std::fabs(tuned - bypass) < 0.5);
}

TEST_CASE("switching crossfades without a step, and off is the tuned output exactly") {
    auto cfg = defaultConfig();
    NativeBmwDspProcessor ref, proc;
    started(ref, cfg);
    started(proc, cfg);
    std::size_t refPos = 0, pos = 0;
    run(ref, {1000.0}, 0.05, 2 * kSecond, refPos);
    run(proc, {1000.0}, 0.05, 2 * kSecond, pos);

    // On, then off again, each over a buffer: no sample-to-sample jump beyond what the tone itself
    // moves (a 1 kHz sine moves at most ~0.0065 x amplitude-gain per sample).
    float prevL = 0.f;
    float maxStep = 0.f;
    bool first = true;
    for (bool on : {true, false}) {
        proc.setCompareBypass(on);
        const auto buf = run(proc, {1000.0}, 0.05, kSecond / 4, pos);
        run(ref, {1000.0}, 0.05, kSecond / 4, refPos);
        for (std::size_t i = 0; i < buf.size() / 2; ++i) {
            if (!first) maxStep = std::max(maxStep, std::fabs(buf[2 * i] - prevL));
            prevL = buf[2 * i];
            first = false;
        }
    }
    INFO("largest step ", maxStep);
    CHECK(maxStep < 0.02f);
    CHECK(meter(proc).mix == 0.f);

    // Back off: the tuned chain kept running underneath, so its output is the reference's, bit for bit.
    const auto a = run(ref, {1000.0}, 0.05, kWindow, refPos);
    const auto b = run(proc, {1000.0}, 0.05, kWindow, pos);
    CHECK(a == b);
}

TEST_CASE("silence holds the match instead of chasing it") {
    auto cfg = defaultConfig();
    NativeBmwDspProcessor proc;
    started(proc, cfg);
    std::size_t pos = 0;
    run(proc, {1000.0}, 0.05, 3 * kSecond, pos);
    const float before = meter(proc).matchDb;
    std::vector<float> silence(2 * 4 * kSecond, 0.f);
    proc.process(silence.data(), silence.size());
    const Meter m = meter(proc);
    INFO("before ", before, " dB, after 4 s of silence ", m.matchDb, " dB");
    CHECK(m.valid == 1.f);
    CHECK(std::fabs(m.matchDb - before) < 0.05);
}
