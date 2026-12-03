#ifndef SIPHONDSP_NATIVE_BMW_COMPARE_H
#define SIPHONDSP_NATIVE_BMW_COMPARE_H

// The level-matched A/B bypass: the untuned input in place of the tuned chain, at the tuned
// chain's loudness, for comparing the two by ear without "louder sounds better" deciding it.
//
// Two loudness meters run all the time, one on the raw input and one on the tuned signal where
// this stage sits (after the band sum, output gains and convolver, ahead of the master limiter):
// ITU-R BS.1770 K-weighting (a +4 dB high shelf, then a 38 Hz high-pass), both channels' power
// summed, smoothed over kPowerSeconds. Their ratio is the match gain the bypass plays the input
// at, so the offset is ready the moment the bypass is switched on. Below kGateDb on either side
// (a pause, silence) the match holds where it was instead of chasing noise.
//
// The bypass waits for a valid match: switched on before both meters have passed the gate (no
// music yet since the stream started), the tuned chain keeps playing until there is one, rather
// than the input playing at unity gain, which could be many dB away from the tuning's level.
//
// Deep bass runs after this stage (after master volume, which it tracks), and its lift is part of
// the tuning's loudness. A third pair of meters reads deep bass's input and output
// (meterLift()/endLift()), and their ratio joins the match. While the bypass is in use deep bass
// ramps out, so that ratio is held from before the switch.
//
// Measuring (measurement neutral, the generator) holds the bypass off and drops the request, so
// it can't come back unannounced when measuring stops.
//
// Switching crossfades the two over kFadeSeconds. Fully off (the normal state) the tuned signal
// passes untouched, bit for bit. The bypass joins ahead of the master limiter and master volume,
// so both still apply to it: with the car's own volume fixed at max, a bypass without them would
// play at full scale.
//
// The input and the tuned path are not time-aligned (the tuned chain has a few ms of latency:
// delays, lookaheads, the convolver's partition), so the crossfade briefly mixes two offset copies.
// Over 50 ms that is heard as a soft change, not a click.
//
// Threading: setRequested() and read() from any thread (relaxed atomics); everything else is the
// audio thread's. Allocation-free.

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstddef>

namespace NativeBmwDsp {

class CompareStage {
public:
    static constexpr float kFadeSeconds = 0.05f;
    static constexpr double kPowerSeconds = 3.0;
    // The match gain glides toward each chunk's estimate over about this long.
    static constexpr float kGainSeconds = 0.2f;
    static constexpr float kGateDb = -70.f;
    static constexpr float kMaxMatchDb = 18.f;
    // read(): [requested 0/1, engaged 0/1 (requested, allowed, match valid), mix 0..1,
    //         matchDb (deep bass's lift included), matchValid 0/1]
    static constexpr std::size_t kMeterSize = 5;

    void setSampleRate(float sr) {
        designKWeighting(static_cast<double>(sr));
        powerCoef_ = 1.0 - std::exp(-1.0 / (kPowerSeconds * sr));
        fadeStep_ = 1.f / (kFadeSeconds * sr);
        gainCoef_ = 1.f - std::exp(-1.f / (kGainSeconds * sr));
        clear();
    }

    // Any thread: the user's A/B switch.
    void setRequested(bool on) { requested_.store(on, std::memory_order_relaxed); }
    bool requested() const { return requested_.load(std::memory_order_relaxed); }

    // Audio thread: whether the bypass is heading on (as of the last process()).
    bool engaged() const { return engaged_; }

    // Clears the meters' filter history and lands the crossfade and gain on their targets (a
    // stream start, a fault). The loudness estimates and the match stay: they are statistics of
    // the material, not audio state.
    void clear() {
        dryL_ = dryR_ = wetL_ = wetR_ = liftInL_ = liftInR_ = liftOutL_ = liftOutR_ = KState{};
        mix_ = engaged_ ? 1.f : 0.f;
        gain_ = gainTarget_;
    }

    // Audio thread. raw: the chunk's raw input, interleaved stereo. l/r: the tuned signal, in place.
    // allowed: false while measuring (measurement neutral, the generator): the bypass stays off,
    // and the request is dropped.
    void process(const float* raw, float* l, float* r, std::size_t frames, bool allowed) {
        if (!allowed) {
            requested_.store(false, std::memory_order_relaxed);
            // Out at once, not over the crossfade: none of the input may reach a measurement.
            mix_ = 0.f;
        }
        double dryP = dryPower_, wetP = wetPower_;
        for (std::size_t i = 0; i < frames; ++i) {
            const double dl = kWeight(dryL_, raw[2 * i]), dr = kWeight(dryR_, raw[2 * i + 1]);
            const double wl = kWeight(wetL_, l[i]), wr = kWeight(wetR_, r[i]);
            dryP += (dl * dl + dr * dr - dryP) * powerCoef_;
            wetP += (wl * wl + wr * wr - wetP) * powerCoef_;
        }
        // A NaN reaching here is the output guard's to handle (it clears the chain); the
        // estimates just start again.
        dryPower_ = std::isfinite(dryP) ? flushTiny(dryP) : 0.0;
        wetPower_ = std::isfinite(wetP) ? flushTiny(wetP) : 0.0;
        const double gate = std::pow(10.0, kGateDb / 10.0);
        if (dryPower_ > gate && wetPower_ > gate) {
            chainDb_ = static_cast<float>(10.0 * std::log10(wetPower_ / dryPower_));
            matchValid_ = true;
        }
        matchDb_ = std::clamp(chainDb_ + liftDb_, -kMaxMatchDb, kMaxMatchDb);
        gainTarget_ = std::pow(10.f, matchDb_ / 20.f);
        // No match yet: the tuned chain keeps playing (see the top).
        engaged_ = allowed && requested() && matchValid_;
        const float target = engaged_ ? 1.f : 0.f;

        if (mix_ > 0.f || target > 0.f) {
            for (std::size_t i = 0; i < frames; ++i) {
                mix_ = mix_ < target ? std::min(target, mix_ + fadeStep_)
                                     : mix_ > target ? std::max(target, mix_ - fadeStep_) : mix_;
                gain_ += (gainTarget_ - gain_) * gainCoef_;
                const float dl = raw[2 * i] * gain_, dr = raw[2 * i + 1] * gain_;
                l[i] = mix_ == 1.f ? dl : l[i] + (dl - l[i]) * mix_;
                r[i] = mix_ == 1.f ? dr : r[i] + (dr - r[i]) * mix_;
            }
        } else {
            // Off: the gain lands on its target, so a switch-on starts at the current match.
            gain_ = gainTarget_;
        }
        meterEngaged_.store(engaged_, std::memory_order_relaxed);
        meterMix_.store(mix_, std::memory_order_relaxed);
        meterMatchDb_.store(matchDb_, std::memory_order_relaxed);
        meterValid_.store(matchValid_, std::memory_order_relaxed);
    }

    // Audio thread, in the back stage. Deep bass's lift is metered only while the bypass is out
    // of the way (deep bass ramps out under it): liftLive() says whether to call meterLift().
    bool liftLive() const { return mix_ == 0.f && !engaged_; }

    // Audio thread: one stereo sample into and out of deep bass, at a time it is running.
    void meterLift(float inL, float inR, float outL, float outR) {
        const double il = kWeight(liftInL_, inL), ir = kWeight(liftInR_, inR);
        const double ol = kWeight(liftOutL_, outL), orr = kWeight(liftOutR_, outR);
        liftInP_ += (il * il + ir * ir - liftInP_) * powerCoef_;
        liftOutP_ += (ol * ol + orr * orr - liftOutP_) * powerCoef_;
    }

    // Audio thread, once per chunk after the back stage. running: deep bass ran on any sample of
    // the chunk. With it fully off (and the bypass out of the way) there is no lift.
    void endLift(bool running) {
        if (!liftLive()) {
            return;
        }
        if (!running) {
            liftDb_ = 0.f;
            liftInP_ = liftOutP_ = 0.0;
            liftInL_ = liftInR_ = liftOutL_ = liftOutR_ = KState{};
            return;
        }
        liftInP_ = std::isfinite(liftInP_) ? flushTiny(liftInP_) : 0.0;
        liftOutP_ = std::isfinite(liftOutP_) ? flushTiny(liftOutP_) : 0.0;
        const double gate = std::pow(10.0, kGateDb / 10.0);
        if (liftInP_ > gate && liftOutP_ > gate) {
            liftDb_ = static_cast<float>(10.0 * std::log10(liftOutP_ / liftInP_));
        }
    }

    // Any thread, lock-free. See kMeterSize.
    void read(float* v, std::size_t n) const {
        const float values[kMeterSize] = {
            requested() ? 1.f : 0.f,
            meterEngaged_.load(std::memory_order_relaxed) ? 1.f : 0.f,
            meterMix_.load(std::memory_order_relaxed),
            meterMatchDb_.load(std::memory_order_relaxed),
            meterValid_.load(std::memory_order_relaxed) ? 1.f : 0.f,
        };
        for (std::size_t i = 0; i < n && i < kMeterSize; ++i) {
            v[i] = values[i];
        }
    }

private:
    struct Coefs {
        double b0 = 1, b1 = 0, b2 = 0, a1 = 0, a2 = 0;
    };
    // Two DF2T sections' state: the shelf, then the high-pass.
    struct KState {
        double s1a = 0, s2a = 0, s1b = 0, s2b = 0;
    };

    static double flushTiny(double x) { return x < 1e-30 ? 0.0 : x; }

    static double section(const Coefs& c, double& s1, double& s2, double x) {
        const double y = c.b0 * x + s1;
        s1 = c.b1 * x - c.a1 * y + s2;
        s2 = c.b2 * x - c.a2 * y;
        return y;
    }

    double kWeight(KState& s, float x) const {
        const double shelved = section(shelf_, s.s1a, s.s2a, static_cast<double>(x));
        return section(highPass_, s.s1b, s.s2b, shelved);
    }

    // BS.1770-4's K-weighting, redesigned for any rate from its analogue prototypes as libebur128
    // does (bilinear, with the shelf's band gain Vb = Vh^0.49967): at 48 kHz this is the standard's
    // own coefficients. (An RBJ shelf on the same constants is up to 0.45 dB off.)
    void designKWeighting(double fs) {
        constexpr double kPi = 3.14159265358979323846;
        {
            const double f0 = 1681.974450955533, gainDb = 3.999843853973347, q = 0.7071752369554196;
            const double k = std::tan(kPi * f0 / fs);
            const double vh = std::pow(10.0, gainDb / 20.0), vb = std::pow(vh, 0.4996667741545416);
            const double a0 = 1.0 + k / q + k * k;
            shelf_.b0 = (vh + vb * k / q + k * k) / a0;
            shelf_.b1 = 2.0 * (k * k - vh) / a0;
            shelf_.b2 = (vh - vb * k / q + k * k) / a0;
            shelf_.a1 = 2.0 * (k * k - 1.0) / a0;
            shelf_.a2 = (1.0 - k / q + k * k) / a0;
        }
        {
            const double f0 = 38.13547087602444, q = 0.5003270373238773;
            const double k = std::tan(kPi * f0 / fs);
            const double a0 = 1.0 + k / q + k * k;
            highPass_.b0 = 1.0;
            highPass_.b1 = -2.0;
            highPass_.b2 = 1.0;
            highPass_.a1 = 2.0 * (k * k - 1.0) / a0;
            highPass_.a2 = (1.0 - k / q + k * k) / a0;
        }
    }

    std::atomic<bool> requested_{false};
    std::atomic<bool> meterEngaged_{false};
    std::atomic<float> meterMix_{0.f};
    std::atomic<float> meterMatchDb_{0.f};
    std::atomic<bool> meterValid_{false};

    Coefs shelf_, highPass_;
    KState dryL_, dryR_, wetL_, wetR_, liftInL_, liftInR_, liftOutL_, liftOutR_;
    double powerCoef_ = 1.0 - std::exp(-1.0 / (kPowerSeconds * 48000.0));
    double dryPower_ = 0.0, wetPower_ = 0.0, liftInP_ = 0.0, liftOutP_ = 0.0;
    float fadeStep_ = 1.f / (kFadeSeconds * 48000.f);
    float gainCoef_ = 1.f - std::exp(-1.f / (kGainSeconds * 48000.f));
    float chainDb_ = 0.f, liftDb_ = 0.f, matchDb_ = 0.f;
    bool matchValid_ = false;
    float gainTarget_ = 1.f, gain_ = 1.f;
    float mix_ = 0.f;
    bool engaged_ = false;
};

}  // namespace NativeBmwDsp

#endif  // SIPHONDSP_NATIVE_BMW_COMPARE_H
