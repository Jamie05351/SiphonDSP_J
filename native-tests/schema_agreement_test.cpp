#include "test_support.h"

#include "NativeBmwDspSchema.h"

#include <limits>
#include <algorithm>

using namespace nbtest;
namespace sch = nbschema;

// These tests prove NativeBmwDspSchema.h's indices are the ones configure() actually consumes:
// set config slot N (via the header constant), configure(), and observe an effect that only that
// field can produce. NativeBmwSchemaAgreementTest.kt then bridges the header to the Kotlin
// INDEX_* constants, so Kotlin <-> C++ agreement is covered end to end.

static float outLevelDbAt(NativeBmwDspProcessor& proc, const std::array<float, kConfigSize>& cfg,
                          double freqHz, double amp = 0.05) {
    auto out = renderSteadyState(proc, cfg, freqHz, amp);
    return static_cast<float>(linToDb(channelMagnitudeAt(out, 0, freqHz) / amp));
}

TEST_CASE("kSize agrees with the processor's compile-time config size") {
    static_assert(sch::kSize == NativeBmwDspProcessor::kConfigSize);
    CHECK(sch::kSize == kConfigSize);
}

TEST_CASE("kEnabled slot gates the whole chain") {
    NativeBmwDspProcessor bypass, active;
    auto cOff = defaultConfig();
    cOff[sch::kEnabled] = 0.f;
    auto cOn = defaultConfig();
    cOn[sch::kEnabled] = 1.f;

    bypass.setSampleRate(kSampleRate);
    active.setSampleRate(kSampleRate);
    REQUIRE(bypass.configure(cOff.data(), cOff.size()));
    REQUIRE(active.configure(cOn.data(), cOn.size()));

    auto in = stereoSine(500.0, 0.1, 4096);
    auto passthru = in, processed = in;
    bypass.process(passthru.data(), passthru.size());
    active.process(processed.data(), processed.size());

    CHECK(passthru == in);                       // disabled -> byte-exact passthrough
    CHECK(peakAbs(processed) != doctest::Approx(peakAbs(in)));  // enabled -> headroom etc. applied
}

TEST_CASE("kHeadroom and kPostGain slots are level trims at their own stages") {
    NativeBmwDspProcessor a, b, c;
    auto flat = defaultConfig();
    flat[sch::kTiltEnabled] = 0.f;

    auto h0 = flat;
    h0[sch::kHeadroom] = 0.f;
    auto h6 = flat;
    h6[sch::kHeadroom] = -6.f;
    CHECK(outLevelDbAt(a, h0, 1000.0) - outLevelDbAt(b, h6, 1000.0) == doctest::Approx(6.0).epsilon(0.1));

    auto p6 = h0;
    p6[sch::kPostGainL] = p6[sch::kPostGainR] = 6.f;
    CHECK(outLevelDbAt(c, p6, 1000.0) - outLevelDbAt(a, h0, 1000.0) == doctest::Approx(6.0).epsilon(0.1));
}

TEST_CASE("kChannelMute slot silences one physical output") {
    NativeBmwDspProcessor proc;
    auto c = defaultConfig();
    c[sch::kChannelMute] = 1.f;
    proc.setSampleRate(kSampleRate);
    REQUIRE(proc.configure(c.data(), c.size()));

    auto buf = stereoSine(500.0, 0.2, 8192);
    proc.process(buf.data(), buf.size());

    float evenPk = 0.f, oddPk = 0.f;
    for (std::size_t i = 0; i < buf.size(); ++i) {
        (i % 2 == 0 ? evenPk : oddPk) = std::max(i % 2 == 0 ? evenPk : oddPk, std::fabs(buf[i]));
    }
    // channelMute == 1 zeroes one side (which one is post the deliberate L/R swap); the other lives.
    CHECK(std::min(evenPk, oddPk) < 1e-4f);
    CHECK(std::max(evenPk, oddPk) > 0.01f);
}

TEST_CASE("the retired band-split slots change nothing") {
    // The DTX480E does the crossovers, band EQ, delay, polarity and band gains now. An old save
    // with the whole band split dialled in hard must play exactly like the defaults: every one
    // of those slots is reserved and configure() reads none of them.
    NativeBmwDspProcessor deflt, old;
    auto base = defaultConfig();
    auto c = base;
    for (int i : {4, 6, 7, 8, 9}) c[i] = -12.f;
    for (int i = 12; i <= 24; ++i) c[i] = 1.f;
    for (int i = 28; i <= 42; ++i) c[i] = 1.f;
    for (int i = 54; i <= 143; ++i) c[i] = 3.f;
    for (int i = 182; i <= 188; ++i) c[i] = 1.f;
    for (int i = 205; i <= 265; ++i) c[i] = 2.f;
    for (int i : {288, 289, 290, 297, 298, 304, 309}) c[i] = 1.f;
    deflt.setSampleRate(kSampleRate);
    old.setSampleRate(kSampleRate);
    REQUIRE(deflt.configure(base.data(), base.size()));
    REQUIRE(old.configure(c.data(), c.size()));
    auto a = stereoSine(80.0, 0.3, 9600);
    auto b = a;
    deflt.process(a.data(), a.size());
    old.process(b.data(), b.size());
    CHECK(a == b);
}

TEST_CASE("kOutputSwap swaps L/R at the output, and only when on") {
    // On (the default) matches the car's reversed aux harness: input Left plays on output
    // channel 1. Off is the straight wiring for USB into the DTX480E.
    auto render = [](float swap) {
        NativeBmwDspProcessor proc;
        auto c = defaultConfig();
        c[sch::kOutputSwap] = swap;
        proc.setSampleRate(kSampleRate);
        REQUIRE(proc.configure(c.data(), c.size()));
        auto a = stereoSine(500.0, 0.3, 8192);
        for (std::size_t i = 0; i < a.size(); i += 2) a[i + 1] = 0.f;  // Left only
        proc.process(a.data(), a.size());
        float left = 0.f, right = 0.f;
        for (std::size_t i = a.size() / 2; i < a.size(); i += 2) {
            left = std::max(left, std::fabs(a[i]));
            right = std::max(right, std::fabs(a[i + 1]));
        }
        return std::pair<float, float>{left, right};
    };
    CHECK(defaultConfig()[sch::kOutputSwap] == 1.f);
    const auto swapped = render(1.f);
    CHECK(swapped.second > 0.1f);
    CHECK(swapped.first < 1e-3f);
    const auto straight = render(0.f);
    CHECK(straight.first > 0.1f);
    CHECK(straight.second < 1e-3f);
}

TEST_CASE("kTiltEnabled / kTiltAmount / kTiltFreq slots") {
    auto balanceDb = [](float enabled, float amount, float freq) {
        // Low-vs-high balance: enable + amount move this a lot.
        NativeBmwDspProcessor a, b;
        auto c = defaultConfig();
        c[sch::kTiltEnabled] = enabled;
        c[sch::kTiltAmount] = amount;
        c[sch::kTiltFreq] = freq;
        return outLevelDbAt(a, c, 80.0) - outLevelDbAt(b, c, 6000.0);
    };
    const float flat = balanceDb(0.f, 0.f, 550.f);
    const float tilted = balanceDb(1.f, 6.f, 550.f);
    INFO("low-minus-high dB:  flat ", flat, "  tilt+6@550 ", tilted);
    CHECK(tilted - flat > 4.f);

    // kTiltFreq: probe at 900 Hz, which sits ABOVE a 550 Hz pivot (cut shelf) but BELOW a
    // 1500 Hz pivot (boost shelf) -- so the same +6 tilt reads several dB louder there when the
    // pivot moves up. 80/6000 Hz can't show this: they're saturated on both shelves either way.
    NativeBmwDspProcessor lo, hi;
    auto c550 = defaultConfig();
    c550[sch::kTiltEnabled] = 1.f;
    c550[sch::kTiltAmount] = 6.f;
    c550[sch::kTiltFreq] = 550.f;
    auto c1500 = c550;
    c1500[sch::kTiltFreq] = 1500.f;
    const float at900_550 = outLevelDbAt(lo, c550, 900.0);
    const float at900_1500 = outLevelDbAt(hi, c1500, 900.0);
    INFO("900 Hz: pivot 550 ", at900_550, " dB   pivot 1500 ", at900_1500, " dB");
    CHECK(at900_1500 - at900_550 > 3.f);
}

TEST_CASE("MBC block base/width/field offsets drive band 2 gain reduction") {
    NativeBmwDspProcessor proc;
    auto c = defaultConfig();
    c[sch::kMbcEnabled] = 1.f;
    const int b2 = sch::kMbcBandsBase + 2 * sch::kMbcBandWidth;
    c[b2 + sch::kMbcBandEnabled] = 1.f;
    c[b2 + sch::kMbcBandThreshold] = -30.f;
    c[b2 + sch::kMbcBandRatio] = 6.f;
    c[b2 + sch::kMbcBandKnee] = 2.f;
    c[b2 + sch::kMbcBandAttack] = 5.f;
    c[b2 + sch::kMbcBandRelease] = 40.f;
    proc.setSampleRate(kSampleRate);
    REQUIRE(proc.configure(c.data(), c.size()));

    auto warm = stereoSine(1000.0, 0.2, 48000);  // 1 kHz -> band 2 (500..4000)
    proc.process(warm.data(), warm.size());
    auto tail = stereoSine(1000.0, 0.2, 8192);
    proc.process(tail.data(), tail.size());

    float m[12] = {};
    proc.readMbcMeter(m, 12);
    INFO("band2 GR = ", m[8], " dB");
    CHECK(m[8] > 3.f);            // clearly compressing
    CHECK(m[0 * 3 + 2] < 0.5f);   // band 0 untouched -> right band, right field offsets
}

TEST_CASE("kMasterLimiterEnabled / kMasterLimiterThreshold slots") {
    auto run = [](float enabled, float threshold) {
        NativeBmwDspProcessor proc;
        auto c = defaultConfig();
        c[sch::kHeadroom] = 0.f;
        c[sch::kTiltEnabled] = 0.f;
        c[sch::kPostGainL] = c[sch::kPostGainR] = 6.f;  // drive well past any ceiling
        c[sch::kMasterLimiterEnabled] = enabled;
        c[sch::kMasterLimiterThreshold] = threshold;
        proc.setSampleRate(kSampleRate);
        REQUIRE(proc.configure(c.data(), c.size()));
        auto warm = stereoSine(220.0, 0.9, 48000);
        proc.process(warm.data(), warm.size());
        auto win = stereoSine(220.0, 0.9, 32000);
        proc.process(win.data(), win.size());
        float m[1] = {};
        proc.readMasterLimiterMeter(m, 1);
        struct R {
            float peak, gr;
        };
        return R{peakAbs(win), m[0]};
    };

    const auto off = run(0.f, -6.f);
    const auto on6 = run(1.f, -6.f);   // ceiling ~0.501
    const auto on1 = run(1.f, -1.f);   // ceiling ~0.891

    INFO("bypass peak ", off.peak, " GR ", off.gr, " | on@-6 peak ", on6.peak, " GR ", on6.gr,
         " | on@-1 peak ", on1.peak, " GR ", on1.gr);
    CHECK(off.gr == doctest::Approx(0.0f));   // bypassed -> meter idle
    CHECK(off.peak >= 0.999f);                // bypassed -> nothing limits: full scale, clipped by the output guard
    CHECK(on6.gr > 3.f);                      // enabled -> limiting, meter live
    CHECK(on6.peak < 0.6f);                   // held near the -6 dBFS ceiling
    CHECK(on1.peak > on6.peak + 0.2f);        // a higher threshold lets more through
}

TEST_CASE("the old stage-delay slots (141, 142) are retired: ignored by native") {
    // The stage-centering delay was retired (Kotlin holds both slots at 0) and removed from the
    // engine; a leftover value in an old save must not shift the image.
    auto render = [](float stageL, float stageR) {
        NativeBmwDspProcessor proc;
        auto c = defaultConfig();
        c[141] = stageL;  // the old stage-delay slots, now reserved
        c[142] = stageR;
        proc.setSampleRate(kSampleRate);
        REQUIRE(proc.configure(c.data(), c.size()));
        std::vector<float> buf(4096 * 2, 0.f);
        buf[0] = buf[1] = 1.f;
        proc.process(buf.data(), buf.size());
        return buf;
    };
    CHECK(render(4.f, 0.f) == render(0.f, 0.f));
    CHECK(render(0.f, 4.f) == render(0.f, 0.f));
}

TEST_CASE("kMeasGenType slot injects a signal that fully replaces the real input") {
    // startHz == endHz degenerates the sweep to a pure tone -- lets this reuse the existing
    // steady-state magnitude helpers without needing a moving-frequency probe.
    NativeBmwDspProcessor proc;
    auto c = defaultConfig();
    c[sch::kTiltEnabled] = 0.f;
    c[sch::kMeasGenType] = 1.f;
    c[sch::kMeasGenSweepStartHz] = 5000.f;
    c[sch::kMeasGenSweepEndHz] = 5000.f;
    c[sch::kMeasGenSweepDurationS] = 5.f;
    c[sch::kMeasGenSweepLevelDb] = 0.f;

    // Feed a loud 300 Hz tone as the "real" input -- if the generator is wired in correctly it
    // never reaches the output at all.
    auto out = renderSteadyState(proc, c, 300.0, 0.5);
    const double at300 = channelMagnitudeAt(out, 0, 300.0);
    const double at5000 = channelMagnitudeAt(out, 0, 5000.0);
    INFO("300 Hz (fed input) magnitude ", at300, "   5000 Hz (generator) magnitude ", at5000);
    CHECK(at300 < 0.01);   // fed input did not get through
    CHECK(at5000 > 0.1);   // generator's tone did
}

TEST_CASE("kMeasGenSweep* slots actually sweep frequency over time") {
    NativeBmwDspProcessor early, late;
    auto c = defaultConfig();
    c[sch::kTiltEnabled] = 0.f;
    c[sch::kMeasGenType] = 1.f;
    c[sch::kMeasGenSweepStartHz] = 200.f;
    c[sch::kMeasGenSweepEndHz] = 8000.f;
    c[sch::kMeasGenSweepDurationS] = 2.f;
    c[sch::kMeasGenSweepLevelDb] = 0.f;

    early.setSampleRate(kSampleRate);
    REQUIRE(early.configure(c.data(), c.size()));
    auto earlySkip = stereoSine(0.0, 0.0, 500);  // content irrelevant; the generator overrides it
    early.process(earlySkip.data(), earlySkip.size());
    auto earlyWindow = stereoSine(0.0, 0.0, 4096);
    early.process(earlyWindow.data(), earlyWindow.size());

    late.setSampleRate(kSampleRate);
    REQUIRE(late.configure(c.data(), c.size()));
    auto lateSkip = stereoSine(0.0, 0.0, static_cast<std::size_t>(1.9 * kSampleRate));
    late.process(lateSkip.data(), lateSkip.size());
    auto lateWindow = stereoSine(0.0, 0.0, 4096);
    late.process(lateWindow.data(), lateWindow.size());

    const double earlyAt200 = channelMagnitudeAt(earlyWindow, 0, 200.0);
    const double earlyAt8000 = channelMagnitudeAt(earlyWindow, 0, 8000.0);
    const double lateAt200 = channelMagnitudeAt(lateWindow, 0, 200.0);
    const double lateAt8000 = channelMagnitudeAt(lateWindow, 0, 8000.0);
    INFO("early: 200Hz=", earlyAt200, " 8000Hz=", earlyAt8000, "   late: 200Hz=", lateAt200,
         " 8000Hz=", lateAt8000);
    CHECK(earlyAt200 > earlyAt8000 * 4.0);  // starts near 200 Hz
    CHECK(lateAt8000 > lateAt200 * 4.0);    // ends near 8000 Hz
}

TEST_CASE("kMeasGenType pink noise slot injects a signal that fully replaces the real input") {
    // Pink noise legitimately carries broadband energy at 300 Hz -- that's the point of it being
    // pink, not silence -- so an absolute "magnitude at 300 Hz must be near zero" threshold is the
    // wrong kind of check here: configurePink() reseeds its RNG every call (std::random_device),
    // so a different run can land a noisier draw at that one bin purely by chance and trip a tight
    // absolute bound (this happened in CI: 0.0274 against a 0.01 threshold, not a real bug).
    // Comparing against a generator-off control on the same config sidesteps the RNG entirely: if
    // the fed tone actually got through, its magnitude would sit close to the (deterministic,
    // sine-passthrough) off-case regardless of what the noise realization happened to look like.
    NativeBmwDspProcessor withGenerator, withoutGenerator;
    auto cOn = defaultConfig();
    cOn[sch::kTiltEnabled] = 0.f;
    cOn[sch::kMeasGenType] = 2.f;
    cOn[sch::kMeasGenPinkPeriodS] = 0.5f;
    cOn[sch::kMeasGenPinkLevelDb] = 0.f;
    auto cOff = defaultConfig();
    cOff[sch::kTiltEnabled] = 0.f;  // generator stays at its default (off)

    // A longer measurement window narrows the DFT bin (and so the noise power it captures),
    // further reducing the on-case's run-to-run variance on top of the relative-comparison fix.
    const std::size_t longWindow = 65536;
    const double magnitudeOn = channelMagnitudeAt(
        renderSteadyState(withGenerator, cOn, 300.0, 0.5, 24000, longWindow), 0, 300.0);
    const double magnitudeOff = channelMagnitudeAt(
        renderSteadyState(withoutGenerator, cOff, 300.0, 0.5, 24000, longWindow), 0, 300.0);
    INFO("300 Hz magnitude -- generator on ", magnitudeOn, "   generator off ", magnitudeOff);
    CHECK(magnitudeOn < magnitudeOff * 0.4);  // nowhere near as strong as when the tone gets through
}

TEST_CASE("kMeasGenPink* slots produce a signal that repeats every period") {
    // Periodicity is the whole point (it's what lets the capture side average synchronously), so
    // this checks two consecutive periods, well after any filter-startup transient (DC blocker,
    // crossover, allpass, limiters) has settled into its own periodic steady state, are
    // near-identical.
    NativeBmwDspProcessor proc;
    auto c = defaultConfig();
    c[sch::kTiltEnabled] = 0.f;
    c[sch::kMeasGenType] = 2.f;
    c[sch::kMeasGenPinkPeriodS] = 0.1f;  // short period -> fast test, plenty of repeats to settle
    c[sch::kMeasGenPinkLevelDb] = 0.f;

    proc.setSampleRate(kSampleRate);
    REQUIRE(proc.configure(c.data(), c.size()));
    const std::size_t periodFrames = static_cast<std::size_t>(0.1 * kSampleRate);

    auto warm = stereoSine(0.0, 0.0, periodFrames * 10);  // content irrelevant; generator overrides
    proc.process(warm.data(), warm.size());

    auto periodA = stereoSine(0.0, 0.0, periodFrames);
    proc.process(periodA.data(), periodA.size());
    auto periodB = stereoSine(0.0, 0.0, periodFrames);
    proc.process(periodB.data(), periodB.size());

    double sumSq = 0.0, diffSq = 0.0;
    for (std::size_t i = 0; i < periodA.size(); ++i) {
        sumSq += static_cast<double>(periodA[i]) * periodA[i];
        const double d = periodA[i] - periodB[i];
        diffSq += d * d;
    }
    const double relError = std::sqrt(diffSq / std::max(sumSq, 1e-12));
    INFO("period-to-period relative error ", relError);
    CHECK(relError < 0.01);  // two consecutive periods are (near-)identical
}

// Timing-reference cycle geometry (must track NativeBmwMeasurementGenerator's own constants):
// lead silence, then the first timing chirp.
constexpr double kTimingRefLeadSilenceS = 2.9016;
constexpr double kTimingRefChirpDurationS = 0.340813;

static float peakAbsChannel(const std::vector<float>& interleaved, int channel) {
    float pk = 0.f;
    for (std::size_t i = channel; i < interleaved.size(); i += 2) {
        pk = std::max(pk, std::fabs(interleaved[i]));
    }
    return pk;
}

TEST_CASE("kMeasGenTimingRefEnabled starts silent, then produces a timing chirp") {
    NativeBmwDspProcessor proc;
    auto c = defaultConfig();
    c[sch::kTiltEnabled] = 0.f;
    c[sch::kMeasGenType] = 1.f;
    c[sch::kMeasGenTimingRefEnabled] = 1.f;
    c[sch::kMeasGenSweepLevelDb] = 0.f;

    proc.setSampleRate(kSampleRate);
    REQUIRE(proc.configure(c.data(), c.size()));

    // Well inside the lead silence (which runs ~2.9 s) -- content irrelevant, generator overrides.
    auto leadWindow = stereoSine(0.0, 0.0, 4096);
    proc.process(leadWindow.data(), leadWindow.size());
    const float leadPeak = peakAbs(leadWindow);
    INFO("peak during lead silence ", leadPeak);
    CHECK(leadPeak < 0.01f);  // still silent -- the sequence hasn't reached the chirp yet

    // Skip to just past the lead silence, then land solidly inside the first chirp (skipping its
    // own short fade-in).
    const std::size_t leadSamples = static_cast<std::size_t>(kTimingRefLeadSilenceS * kSampleRate);
    auto skipToChirp = stereoSine(0.0, 0.0, leadSamples + 500);
    proc.process(skipToChirp.data(), skipToChirp.size());
    auto chirpWindow = stereoSine(0.0, 0.0, 2048);
    proc.process(chirpWindow.data(), chirpWindow.size());
    const float chirpPeak = peakAbs(chirpWindow);
    INFO("peak inside first chirp ", chirpPeak);
    CHECK(chirpPeak > 0.1f);  // the chirp is playing now
}

TEST_CASE("kMeasGenTimingRefSplitChannels routes the chirp and sweep to different channels") {
    NativeBmwDspProcessor combined, split;
    auto cCombined = defaultConfig();
    cCombined[sch::kTiltEnabled] = 0.f;
    cCombined[sch::kMeasGenType] = 1.f;
    cCombined[sch::kMeasGenTimingRefEnabled] = 1.f;
    cCombined[sch::kMeasGenTimingRefSplitChannels] = 0.f;
    cCombined[sch::kMeasGenSweepLevelDb] = 0.f;
    auto cSplit = cCombined;
    cSplit[sch::kMeasGenTimingRefSplitChannels] = 1.f;

    combined.setSampleRate(kSampleRate);
    split.setSampleRate(kSampleRate);
    REQUIRE(combined.configure(cCombined.data(), cCombined.size()));
    REQUIRE(split.configure(cSplit.data(), cSplit.size()));

    const std::size_t leadSamples = static_cast<std::size_t>(kTimingRefLeadSilenceS * kSampleRate);
    auto skip1 = stereoSine(0.0, 0.0, leadSamples + 500);
    combined.process(skip1.data(), skip1.size());
    auto skip2 = stereoSine(0.0, 0.0, leadSamples + 500);
    split.process(skip2.data(), skip2.size());

    auto combinedChirp = stereoSine(0.0, 0.0, 2048);
    combined.process(combinedChirp.data(), combinedChirp.size());
    auto splitChirp = stereoSine(0.0, 0.0, 2048);
    split.process(splitChirp.data(), splitChirp.size());

    // processFrame() ends with the output L/R swap (kOutputSwap, on by default: it corrects the
    // analogue aux cable's reversed L/R wiring; off for USB into the DTX480E). With it on, as here:
    // content fed into the generator's `l` parameter (the app's own "Left"/reference-channel
    // convention, matching every other Left-labeled control) ends up written to raw output
    // buffer index 1, not 0. So "reference channel" below means buffer index 1, the "sweep
    // channel" buffer index 0 -- the opposite of the raw index a naive stereo-file reading
    // would suggest, but correct for the app's logical Left/Right, which is what matters for
    // matching the refL convention and the Channel Isolation control.
    const float combinedIdx0 = peakAbsChannel(combinedChirp, 0), combinedIdx1 = peakAbsChannel(combinedChirp, 1);
    const float splitRef = peakAbsChannel(splitChirp, 1), splitSweepCh = peakAbsChannel(splitChirp, 0);
    INFO("combined: idx0=", combinedIdx0, " idx1=", combinedIdx1, "   split: ref(idx1)=", splitRef,
         " sweep(idx0)=", splitSweepCh);
    CHECK(combinedIdx0 > 0.1f);
    CHECK(combinedIdx1 > 0.1f);  // combined design: chirp plays on both channels
    CHECK(splitRef > 0.1f);
    CHECK(splitSweepCh < 0.01f);  // split design: chirp is reference-channel only

    // Skip ahead into the Mid sweep segment (past chirp1 + its gap) and confirm the split design
    // puts the sweep on the opposite channel from the chirp.
    const std::size_t chirpSamples = static_cast<std::size_t>(kTimingRefChirpDurationS * kSampleRate);
    const std::size_t gapBeforeSweep = static_cast<std::size_t>(0.32 * kSampleRate);
    // Already consumed leadSamples+500+2048 frames; the chirp segment itself is chirpSamples long,
    // so advance the remainder of the chirp plus the gap plus a fade-in margin to land inside the
    // sweep.
    const std::size_t alreadyConsumed = leadSamples + 500 + 2048;
    const std::size_t chirpEnd = leadSamples + chirpSamples;
    const std::size_t sweepStart = chirpEnd + gapBeforeSweep;
    REQUIRE(sweepStart > alreadyConsumed);
    auto skip3 = stereoSine(0.0, 0.0, sweepStart - alreadyConsumed + 500);
    split.process(skip3.data(), skip3.size());
    auto splitSweep = stereoSine(0.0, 0.0, 2048);
    split.process(splitSweep.data(), splitSweep.size());
    // Same swap as above: reference channel is buffer index 1, sweep channel is index 0.
    const float splitSweepRef = peakAbsChannel(splitSweep, 1), splitSweepSweep = peakAbsChannel(splitSweep, 0);
    INFO("split during sweep: ref(idx1)=", splitSweepRef, " sweep(idx0)=", splitSweepSweep);
    CHECK(splitSweepRef < 0.01f);   // reference channel is silent during the sweep
    CHECK(splitSweepSweep > 0.1f);  // sweep plays on the other channel
}

// The schema's reader column (app/src/main/schema/native_bmw_dsp.schema, generated into
// nbschema::kReadByNative) is the truth about which slots configure() consumes: every slot it
// reads goes through a finiteness check, so a NaN there rejects the whole update, and a NaN in a
// slot it never reads changes nothing.
TEST_CASE("Schema reader column: configure() reads exactly the slots marked native") {
    const auto base = defaultConfig();
    for (std::size_t i = 0; i < base.size(); ++i) {
        NativeBmwDspProcessor proc;
        proc.setSampleRate(kSampleRate);
        auto c = base;
        c[i] = std::numeric_limits<float>::quiet_NaN();
        const bool rejected = !proc.configure(c.data(), c.size());
        INFO("slot ", i, " marked ", (nbschema::kReadByNative[i] ? "native" : "not native"));
        CHECK(rejected == nbschema::kReadByNative[i]);
    }
}

TEST_CASE("the retired Virtual Bass slots (299..303, 305, 306) change nothing") {
    // Virtual Bass was removed. A config saved with it on (and set hard) must load and play
    // exactly as one with it off: the slots are reserved, configure() reads none of them.
    auto base = defaultConfig();
    auto old = base;
    old[299] = 1.f;    // enabled
    old[300] = 60.f;   // reach
    old[301] = 100.f;  // amount
    old[302] = 1.f;    // remove sub
    old[303] = 100.f;  // character
    old[305] = 8.f;    // range
    old[306] = 100.f;  // response
    NativeBmwDspProcessor off, saved;
    off.setSampleRate(kSampleRate);
    saved.setSampleRate(kSampleRate);
    REQUIRE(off.configure(base.data(), base.size()));
    REQUIRE(saved.configure(old.data(), old.size()));
    auto a = stereoSine(40.0, 0.5, 9600);
    auto b = a;
    off.process(a.data(), a.size());
    saved.process(b.data(), b.size());
    CHECK(a == b);
}
