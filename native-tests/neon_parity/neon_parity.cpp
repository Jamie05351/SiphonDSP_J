// NEON parity harness for NativeBmwDspProcessor.
//
// Renders a fixed set of scenarios through the public API (configure / configurePeq / process)
// and prints one FNV-1a hash of the raw output bytes per scenario. The scenarios are picked to
// hit every NEON-paired stage AND every scalar fallback next to it: uneven L/R Pre EQ band counts,
// tilt, the virtual centre, the multiband compressor (linked, unlinked and disabled bands), the
// master limiter and both output-swap settings, plus tiny (denormal-range), silent,
// NaN and over-full-scale input.
//
// Not part of native_tests: the value is comparing two BUILDS of the same scenarios, e.g. the
// arm64 NEON build against the same source built with -DSIPHON_DISABLE_NEON, or against the
// previous release's source. Identical hashes = bit-identical output. See
// scripts/run-neon-parity.sh.

#include "NativeBmwDspProcessor.h"
#include "NativeBmwDspSchema.h"

#include <array>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <functional>
#include <limits>
#include <string>
#include <vector>

namespace {

constexpr float kSampleRate = 48000.0f;
constexpr std::size_t kFrames = 96000;
constexpr std::size_t kBlockFrames = 480;
using Config = std::array<float, nbschema::kSize>;

bool loadDefaultConfig(const char* path, Config& cfg) {
    std::ifstream in(path);
    if (!in.is_open()) {
        return false;
    }
    std::size_t count = 0;
    std::string line;
    while (std::getline(in, line)) {
        if (const auto hash = line.find('#'); hash != std::string::npos) {
            line.erase(hash);
        }
        const auto first = line.find_first_not_of(" \t\r\n");
        if (first == std::string::npos) {
            continue;
        }
        // A file longer than this build's schema is a newer tree's config: the schema only ever
        // grows at the tail (see docs/NATIVE_BMW_VIRTUAL_CHANNELS.md and earlier growth docs),
        // so the slots this build knows are the file's first cfg.size() values and the rest are
        // newer features it doesn't have. That's how a BASELINE_REF build (older schema) reads
        // the working tree's default_config.txt. A file that's too short is still an error.
        if (count < cfg.size()) {
            cfg[count] = std::stof(line.substr(first));
        }
        ++count;
    }
    return count >= cfg.size();
}

// Deterministic stereo test signal: noise + two sines, with stretches of silence, denormal-range
// values, over-full-scale peaks and a few NaN/inf samples (the input stage flushes those).
std::vector<float> makeInput() {
    std::vector<float> buf(kFrames * 2);
    std::uint32_t seed = 0x12345678u;
    auto noise = [&seed]() {
        seed = seed * 1664525u + 1013904223u;
        return static_cast<float>(seed >> 8) / static_cast<float>(1u << 24) - 0.5f;
    };
    for (std::size_t n = 0; n < kFrames; ++n) {
        const double t = static_cast<double>(n) / kSampleRate;
        float l = 0.3f * noise() + 0.3f * static_cast<float>(std::sin(2 * M_PI * 55.0 * t));
        float r = 0.3f * noise() + 0.3f * static_cast<float>(std::sin(2 * M_PI * 3100.0 * t));
        const std::size_t segment = (n / 4000) % 6;
        if (segment == 2) {
            l *= 1e-25f;  // denormal-range once it's inside the filters
            r *= 1e-25f;
        } else if (segment == 3) {
            l = r = 0.f;  // silence: filter state decays through the flush thresholds
        } else if (segment == 4) {
            l *= 5.f;  // over full scale: limiters/compressors engage
            r *= 5.f;
        }
        buf[2 * n] = l;
        buf[2 * n + 1] = r;
    }
    buf[2 * 12345] = std::numeric_limits<float>::quiet_NaN();
    buf[2 * 23456 + 1] = std::numeric_limits<float>::infinity();
    return buf;
}

std::uint64_t fnv1a(const std::vector<float>& data) {
    std::uint64_t h = 1469598103934665603ull;
    const auto* p = reinterpret_cast<const unsigned char*>(data.data());
    for (std::size_t i = 0; i < data.size() * sizeof(float); ++i) {
        h = (h ^ p[i]) * 1099511628211ull;
    }
    return h;
}

// Band = {freq, gainDb, Q, type, channel(0 both / 1 left / 2 right)}.
using Bands = std::vector<double>;
void band(Bands& b, double f, double g, double q, int type, int ch) {
    b.insert(b.end(), {f, g, q, static_cast<double>(type), static_cast<double>(ch)});
}

// Multiband compressor on (it ships off): stereo-linked, unlinked and disabled bands, partial mix.
void multiband(Config& c) {
    c[nbschema::kMbcEnabled] = 1;
    c[nbschema::kMbcMix] = 80;
    c[nbschema::kMbcXo0] = 120;
    c[nbschema::kMbcXo1] = 900;
    c[nbschema::kMbcXo2] = 5000;
    auto bandCfg = [&c](int b, bool on, float thresh, float ratio, bool linked) {
        const int i = nbschema::kMbcBandsBase + b * nbschema::kMbcBandWidth;
        c[i + nbschema::kMbcBandEnabled] = on ? 1.f : 0.f;
        c[i + nbschema::kMbcBandThreshold] = thresh;
        c[i + nbschema::kMbcBandRatio] = ratio;
        c[i + nbschema::kMbcBandKnee] = 6;
        c[i + nbschema::kMbcBandAttack] = 10;
        c[i + nbschema::kMbcBandRelease] = 150;
        c[i + nbschema::kMbcBandMakeup] = 2;
        c[i + nbschema::kMbcBandStereoLink] = linked ? 1.f : 0.f;
    };
    bandCfg(0, true, -20, 4, true);
    bandCfg(1, true, -18, 3, false);
    bandCfg(2, false, -24, 2, true);
    bandCfg(3, true, -30, 6, true);
}

// The master limiter clamped hard (the per-band compressors and bus limiters went with the band
// split; the DTX480E has the crossovers now).
void dynamics(Config& c) {
    c[nbschema::kMasterLimiterEnabled] = 1;
    c[nbschema::kMasterLimiterThreshold] = -6;
}

void tilt(Config& c) {
    c[nbschema::kTiltEnabled] = 1;
    c[nbschema::kTiltAmount] = 3;
    c[nbschema::kTiltFreq] = 800;
}

struct Peq {
    bool enabled = false;
    Bands full;
};

Peq unevenPeq() {
    Peq p;
    p.enabled = true;
    band(p.full, 60, 4, 1.0, 0, 0);
    band(p.full, 250, -3, 2.0, 0, 0);
    band(p.full, 1000, 2, 0.7, 1, 0);
    band(p.full, 4000, -2, 0.7, 2, 0);
    band(p.full, 8000, 0, 5.0, 3, 0);   // notch: never skipped at 0 dB
    band(p.full, 120, 6, 4.0, 0, 1);    // left-only
    band(p.full, 3000, -6, 3.0, 0, 1);  // left-only
    band(p.full, 500, 3, 1.5, 0, 2);    // right-only
    band(p.full, 700, 0, 1.0, 0, 0);    // 0 dB bell: skipped on both
    return p;
}

// configurePeq() lost its Low / Mid / High banks with the band split (the DTX480E does them).
// A BASELINE_REF build from before that has only the 10-argument form: give it empty banks, so
// the same Pre EQ goes in either way. Overload resolution picks whichever form the engine has.
template <typename P>
auto applyPeq(P& proc, const Peq& peq, int)
    -> decltype(proc.configurePeq(true, 0.f, static_cast<const double*>(nullptr), std::size_t{})) {
    return proc.configurePeq(peq.enabled, -3.f, peq.full.data(), peq.full.size());
}
template <typename P>
bool applyPeq(P& proc, const Peq& peq, long) {
    return proc.configurePeq(peq.enabled, -3.f, peq.full.data(), peq.full.size(), nullptr, 0,
                             nullptr, 0, nullptr, 0);
}

bool render(const char* name, const Config& cfg, const Peq& peq, const std::vector<float>& input) {
    NativeBmwDspProcessor proc;
    proc.setSampleRate(kSampleRate);
    if (!proc.configure(cfg.data(), cfg.size())) {
        std::printf("%-22s CONFIGURE-FAILED\n", name);
        return false;
    }
    if (!applyPeq(proc, peq, 0)) {
        std::printf("%-22s PEQ-FAILED\n", name);
        return false;
    }
    std::vector<float> out = input;
    for (std::size_t f = 0; f < kFrames; f += kBlockFrames) {
        proc.process(out.data() + 2 * f, 2 * kBlockFrames);
    }
    std::printf("%-22s %016llx\n", name, static_cast<unsigned long long>(fnv1a(out)));
    return true;
}

}  // namespace

int main(int argc, char** argv) {
    if (argc < 2) {
        std::fprintf(stderr, "usage: %s <default_config.txt>\n", argv[0]);
        return 2;
    }
    Config base{};
    if (!loadDefaultConfig(argv[1], base)) {
        std::fprintf(stderr, "cannot load %s\n", argv[1]);
        return 2;
    }
    base[nbschema::kEnabled] = 1;
    const std::vector<float> input = makeInput();
    const Peq noPeq, peq = unevenPeq();

    struct Scenario {
        const char* name;
        std::function<void(Config&)> edit;
        bool withPeq;
    };
    const Scenario scenarios[] = {
        {"default", [](Config&) {}, false},
        {"peq-uneven", [](Config&) {}, true},
        {"tilt", [](Config& c) { tilt(c); }, false},
        {"multiband", [](Config& c) { multiband(c); }, true},
        {"dynamics", [](Config& c) { dynamics(c); }, true},
        // The Pre EQ and virtual centre at the front, Deep bass at the back, at a real volume.
        {"front-stages",
         [](Config& c) {
             c[nbschema::kVirtualEnabled] = 1;
             c[nbschema::kVirtualFeedBase + nbschema::kVirtualFeedDelay] = 0.6f;
             c[nbschema::kVirtualFeedBase + nbschema::kVirtualFeedApEnabled] = 1;
             c[nbschema::kDeepBassEnabled] = 1;
             c[nbschema::kMasterVolumeDb] = -20;
         },
         true},
        {"everything",
         [](Config& c) {
             tilt(c);
             multiband(c);
             dynamics(c);
             c[nbschema::kVirtualEnabled] = 1;
             c[nbschema::kDeepBassEnabled] = 1;
             if (c.size() > 315) {
                 c[315] = 0;  // output swap off (USB into the DTX480E); raw index for old builds
             }
         },
         true},
    };
    bool ok = true;
    for (const auto& s : scenarios) {
        Config c = base;
        s.edit(c);
        ok = render(s.name, c, s.withPeq ? peq : noPeq, input) && ok;
    }
    return ok ? 0 : 1;
}
