#include "test_support.h"

#include "NativeBmwDspSchema.h"

// Proves NativeBmwDspProcessor::captureTruthSnapshot() -- the native-truth debug screen's one
// data source -- actually reflects the installed Pre EQ bands,
// not just the requested values, and never adopts a rejected configuration.

using namespace nbtest;
namespace sch = nbschema;

// The 3-value header (format version, peqEnabled, preamp), then the Pre EQ bank. The
// band split (and its per-output blocks) moved to the DTX480E.
constexpr std::size_t kPeqSectionOffset = 3;

TEST_CASE("Truth snapshot reflects actual configured PEQ bands") {
    NativeBmwDspProcessor proc;
    proc.setSampleRate(kSampleRate);
    auto cfg = defaultConfig();
    REQUIRE(proc.configure(cfg.data(), cfg.size()));
    double full[5] = {1000.0, 3.0, 0.7, 0.0, 0.0};  // freq, gain, Q, type=bell, channel=both
    REQUIRE(proc.configurePeq(true, 0.f, full, 5));

    auto snap = proc.captureTruthSnapshot();
    CHECK(snap[1] == 1.0);  // peqEnabled
    CHECK(snap[kPeqSectionOffset + 0] == 1.0);  // rawBandCount
    CHECK(snap[kPeqSectionOffset + 1] == 1.0);  // leftActiveCount
    CHECK(snap[kPeqSectionOffset + 2] == 1.0);  // rightActiveCount
    CHECK(snap[kPeqSectionOffset + 3] == doctest::Approx(1000.0));  // freq
    CHECK(snap[kPeqSectionOffset + 4] == doctest::Approx(3.0));     // gain
    CHECK(snap[kPeqSectionOffset + 8] == 1.0);  // active
}

TEST_CASE("Truth snapshot reports a near-zero-gain non-notch band as inactive") {
    NativeBmwDspProcessor proc;
    proc.setSampleRate(kSampleRate);
    auto cfg = defaultConfig();
    REQUIRE(proc.configure(cfg.data(), cfg.size()));
    double band[5] = {1000.0, 0.0, 0.7, 0.0, 0.0};  // bell, ~0 dB -> parsePeq drops it
    REQUIRE(proc.configurePeq(true, 0.f, band, 5));

    auto snap = proc.captureTruthSnapshot();
    CHECK(snap[kPeqSectionOffset + 0] == 1.0);  // raw value still reported
    CHECK(snap[kPeqSectionOffset + 1] == 0.0);  // leftActiveCount: no Biquad installed
    CHECK(snap[kPeqSectionOffset + 2] == 0.0);  // rightActiveCount
    CHECK(snap[kPeqSectionOffset + 8] == 0.0);  // active flag false
}

TEST_CASE("Truth snapshot never adopts a rejected PEQ configuration") {
    NativeBmwDspProcessor proc;
    proc.setSampleRate(kSampleRate);
    auto cfg = defaultConfig();
    REQUIRE(proc.configure(cfg.data(), cfg.size()));
    double good[5] = {1000.0, 3.0, 0.7, 0.0, 0.0};
    REQUIRE(proc.configurePeq(true, 0.f, good, 5));
    auto before = proc.captureTruthSnapshot();

    // preampDb outside [-30, 12] -> parsePeq rejects before touching any state.
    double rejected[5] = {2000.0, 6.0, 1.0, 0.0, 0.0};
    CHECK_FALSE(proc.configurePeq(false, 999.f, rejected, 5));
    auto after = proc.captureTruthSnapshot();

    CHECK(before[1] == after[1]);  // peqEnabled unchanged (still true, not the rejected false)
    CHECK(after[kPeqSectionOffset + 3] == doctest::Approx(1000.0));  // still the accepted band
    CHECK(after[kPeqSectionOffset + 4] == doctest::Approx(3.0));
}

