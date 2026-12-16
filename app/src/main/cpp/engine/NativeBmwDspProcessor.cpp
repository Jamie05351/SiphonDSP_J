#include "NativeBmwDspProcessor.h"
#include "NativeBmwDspSchema.h"
#include <algorithm>
#include <chrono>
#include <cmath>
#include <limits>
#include <vector>
#include "NativeBmwDspMath.h"

namespace {
using NativeBmwDsp::clampf;
using NativeBmwDsp::changed;
using NativeBmwDsp::dbToLin;
}  // namespace

NativeBmwDspProcessor::NativeBmwDspProcessor() {
    compare_.setSampleRate(sampleRate_);
    // The first configure() parses from here, as it would have from p_.
    configShadow_.params = p_;
    rebuildAll();
}
NativeBmwDspProcessor::~NativeBmwDspProcessor() = default;
void NativeBmwDspProcessor::setSampleRate(float sr) {
    {
        std::lock_guard<std::mutex> lock(controlMutex_);
        request_.kind = RequestKind::SetSampleRate;
        request_.sampleRate = sr;
        runControlRequest();
    }
    // The kernel is built for one rate: rebuild it from the kept source at the new one, on this
    // thread but outside convolverMutex_ (a resample + transform of up to 65536 taps, tens of ms
    // on a phone), so convolverInfo() and loads never wait on it. The old kernel keeps running
    // until the new one lands.
    rebuildConvolverForRate();
}

void NativeBmwDspProcessor::applySampleRate(float sr) {
    installPending();
    if (sr >= 8000 && std::fabs(sr - sampleRate_) > .5f) {
        sampleRate_ = sr;
        configSampleRate_.store(sr, std::memory_order_relaxed);
        masterRampCoef_ = 1.f - std::exp(-1.f / (0.01f * sr));
        headroomRampCoef_ = 1.f - std::exp(-1.f / (kHeadroomRampSeconds * sr));
        outputRampCoef_ = 1.f - std::exp(-1.f / (kOutputRampSeconds * sr));
        levelRampCoef_ = 1.f - std::exp(-1.f / (kLevelRampSeconds * sr));
        mixFadeStep_ = 1.f / (kMixFadeSeconds * sr);
        fadeInStep_ = 1.f / (kFadeInSeconds * sr);
        fadeOutStep_ = 1.f / (kFadeOutSeconds * sr);
        convolver_.setSampleRate(sr);
        compare_.setSampleRate(sr);
        rebuildAll();
        publishStatus();
    }
}

// ---- Per-chunk signal path ---------------------------------------------------------------------
// ---- The chain, stage by stage over a chunk ------------------------------------------------------
// Every stage runs over the whole chunk before the next one starts. A stage's state (filters,
// ramps, detectors) is its own, and it sees exactly the samples it saw frame by frame, in the same
// order, so this is bit-identical to running each frame through every stage -- and each stage
// keeps its coefficients and state hot, and costs one clock read per chunk to time (profiler_).

void NativeBmwDspProcessor::processInputStages(std::size_t frames) {
    using P = NativeBmwDsp::StageProfiler;
    float* L = chunkL_.data();
    float* R = chunkR_.data();
    // The 3 Hz DC blocker, crossfaded out under measurement neutral (it turns the phase by ~8.5
    // degrees at 20 Hz) and back in from a clean state.
    if (dcMix_ > 0.f || dcTarget_ > 0.f) {
        for (std::size_t i = 0; i < frames; ++i) {
            if (dcMix_ == 0.f && dcTarget_ > 0.f) {
                inputDcL_.clear();
                inputDcR_.clear();
            }
            dcMix_ = stepMix(dcMix_, dcTarget_);
            if (dcMix_ > 0.f) {
                const float l = L[i], r = R[i];
                const float bl = inputDcL_.run(l, dcR_), br = inputDcR_.run(r, dcR_);
                L[i] = dcMix_ == 1.f ? bl : l + (bl - l) * dcMix_;
                R[i] = dcMix_ == 1.f ? br : r + (br - r) * dcMix_;
            }
        }
    }
    profiler_.lap(P::DcBlocker);
    // Pre EQ (the full-range bank and its preamp), crossfaded on/off: the PEQ switch and
    // measurement neutral both land here. Then the headroom gain. Settled on, the bank runs over
    // the whole chunk at once (PeqBank::processBlock(), bit-identical to frame by frame).
    if (preEqMix_ == 1.f && preEqTarget_ == 1.f) {
        for (std::size_t i = 0; i < frames; ++i) {
            L[i] *= peqPreamp_;
            R[i] *= peqPreamp_;
        }
        inputPeq_.processBlock(L, R, frames);
        for (std::size_t i = 0; i < frames; ++i) {
            headroom_ = NativeBmwDsp::rampToward(headroom_, headroomTarget_, headroomRampCoef_);
            L[i] *= headroom_;
            R[i] *= headroom_;
        }
    } else {
    for (std::size_t i = 0; i < frames; ++i) {
        if (preEqMix_ == 0.f && preEqTarget_ > 0.f) {
            inputPeq_.clear();
        }
        preEqMix_ = stepMix(preEqMix_, preEqTarget_);
        float sL = L[i], sR = R[i];
        if (preEqMix_ > 0.f) {
            float wl = sL * peqPreamp_, wr = sR * peqPreamp_;
            inputPeq_.process(wl, wr);
            if (preEqMix_ < 1.f) {
                wl = sL + (wl - sL) * preEqMix_;
                wr = sR + (wr - sR) * preEqMix_;
            }
            sL = wl;
            sR = wr;
        }
        headroom_ = NativeBmwDsp::rampToward(headroom_, headroomTarget_, headroomRampCoef_);
        L[i] = sL * headroom_;
        R[i] = sR * headroom_;
    }
    }
    profiler_.lap(P::PreEq);
    // Multiband compressor: full-range stereo. Skipped
    // entirely while disabled (how it ships).
    if (p_.mbcEnabled) {
        mbc_.processBlock(L, R, frames, p_.mbcBand, detector_);
    }
    profiler_.lap(P::Mbc);
    // Virtual-source stage: extracts the virtual centre and feeds it back into the internal L/R
    // with its own per-side level/delay/polarity/all-pass, before the DTX480E's crossovers so it
    // then reaches every speaker on its side. Skipped entirely while disabled (how it ships).
    if (p_.virtualStage.enabled) {
        for (std::size_t i = 0; i < frames; ++i) {
            virtual_.process(L[i], R[i]);
        }
    }
    profiler_.lap(P::VirtualCentre);
    // A non-finite sample goes on as silence, so it can't stick in any later filter's state, and
    // is a fault: the first one's frame is kept for the output guard (processChunk()), which
    // handles it as a NaN reaching the output -- counted, the rest of the chunk silenced, the
    // chain cleared and faded back in -- since the later stages would otherwise hide it.
    inputFaultFrame_ = kNoInputFault;
    for (std::size_t i = 0; i < frames; ++i) {
        const bool finite = std::isfinite(L[i]) && std::isfinite(R[i]);
        if (!finite) {
            if (inputFaultFrame_ == kNoInputFault) {
                inputFaultFrame_ = i;
            }
            L[i] = std::isfinite(L[i]) ? L[i] : 0.f;
            R[i] = std::isfinite(R[i]) ? R[i] : 0.f;
        }
    }
}

void NativeBmwDspProcessor::processOutputStages(std::size_t frames) {
    using P = NativeBmwDsp::StageProfiler;
    float* L = chunkL_.data();
    float* R = chunkR_.data();
    if (p_.tilt) {
        tilt_.processBlock(L, R, frames);
    }
    profiler_.lap(P::Tilt);
    // Post gain, then channel mute (ramped, ~5 ms): on logical L/R, before the master limiter and
    // the output swap.
    const float channelTargetL = p_.channelMute == 1 ? 0.f : 1.f;
    const float channelTargetR = p_.channelMute == 2 ? 0.f : 1.f;
    for (std::size_t i = 0; i < frames; ++i) {
        float oL = L[i] * postGainL_, oR = R[i] * postGainR_;
        channelGainL_ = NativeBmwDsp::rampToward(channelGainL_, channelTargetL, outputRampCoef_);
        channelGainR_ = NativeBmwDsp::rampToward(channelGainR_, channelTargetR, outputRampCoef_);
        oL = NativeBmwDsp::ftz(oL * channelGainL_);
        oR = NativeBmwDsp::ftz(oR * channelGainR_);
        L[i] = oL;
        R[i] = oR;
    }
    profiler_.lap(P::OutputGains);
}

void NativeBmwDspProcessor::processBackStages(std::size_t frames) {
    using P = NativeBmwDsp::StageProfiler;
    float* L = chunkL_.data();
    float* R = chunkR_.data();
    // Master brick-wall limiter. enabled == false is a true bypass: the stage is skipped
    // entirely and nothing constrains the summed output level. Then the last clean-up before the
    // output gains: with the limiter off, nothing else between the front of the chain and the
    // output would catch a denormal.
    const bool limiter = p_.limiterEnabled;
    for (std::size_t i = 0; i < frames; ++i) {
        if (limiter) {
            limiter_.process(L[i], R[i]);
        }
        L[i] = NativeBmwDsp::ftz(L[i]);
        R[i] = NativeBmwDsp::ftz(R[i]);
    }
    profiler_.lap(P::MasterLimiter);
    // Master volume -- the very last gain, after the limiter (which so always sees full level),
    // ramped toward its target so a steering-wheel step never clicks. Deep bass follows the
    // volume, after it: its boost is always less than the cut. The switch and strength
    // ramp the effective strength (so on/off fades, no thump) and Max boost ramps the same way;
    // while any of those or the volume is moving the boost is retuned every 8 samples (see retuneDeepBass()), so it never runs ahead
    // of the attenuation. Fully off, the stage is skipped.
    // The A/B bypass plays the untuned input: deep bass is part of the tuning, so it ramps out.
    const float strengthTarget = deepBassOn() ? p_.deepBassStrength : 0.f;
    // Skipped while fully out (see below), so its bell holds whatever played then: coming back
    // (the A/B bypass switched off; its own switch does the same through DirtyDeepBassResume)
    // starts it clean, inaudibly, as its lift starts from 0.
    if (deepBassStrength_ == 0.f && strengthTarget > 0.f) {
        deepBass_.clear();
    }
    // Deep bass's lift is part of the tuning's loudness: the A/B bypass's match includes it.
    const bool meterLift = compare_.liftLive();
    bool deepBassRan = false;
    const bool swap = p_.outputSwap;
    for (std::size_t i = 0; i < frames; ++i) {
        masterGain_ = NativeBmwDsp::rampToward(masterGain_, masterGainTarget_, masterRampCoef_);
        float oL = L[i] * masterGain_, oR = R[i] * masterGain_;
        const bool deepBassMoving = deepBassStrength_ != strengthTarget || deepBassMaxDb_ != p_.deepBassMaxDb ||
                                    masterGain_ != masterGainTarget_;
        deepBassStrength_ = NativeBmwDsp::rampToward(deepBassStrength_, strengthTarget, levelRampCoef_);
        deepBassMaxDb_ = NativeBmwDsp::rampToward(deepBassMaxDb_, p_.deepBassMaxDb, levelRampCoef_);
        if (deepBassMoving && (++deepBassRetuneCounter_ & 7u) == 0) {
            retuneDeepBass();
        }
        if (deepBassStrength_ > 0.f) {
            const float inL = oL, inR = oR;
            deepBass_.process(oL, oR);
            if (meterLift) {
                compare_.meterLift(inL, inR, oL, oR);
            }
            deepBassRan = true;
        }
        // The output swap (v[315], on by default). The aux cable into the car is wired L/R
        // reversed, so with it on, logical L goes out on the right channel and logical R on the
        // left, and every Left/Right control in the app lands on the speakers it names. Switch it
        // off for a straight connection (USB into the DTX480E). Never add a compensating swap
        // anywhere else: this switch is the one place the wiring is accounted for.
        if (swap) {
            L[i] = oR;
            R[i] = oL;
        } else {
            L[i] = oL;
            R[i] = oR;
        }
    }
    compare_.endLift(deepBassRan);
    profiler_.lap(P::VolumeDeepBass);
}

void NativeBmwDspProcessor::processChunk(float* w, std::size_t frames) {
    using P = NativeBmwDsp::StageProfiler;
    profiler_.startChunk();
    // Input: the measurement generator, and the raw input the capture records in pairs with the
    // output (it advances on tapOut), so it waits here until the frame's output is known.
    for (std::size_t i = 0; i < frames; ++i) {
        float& l = w[2 * i];
        float& r = w[2 * i + 1];
        NativeBmwDsp::applyMeasurementGenerator(measGen_, p_, l, r);
        chunkRawIn_[2 * i] = l;
        chunkRawIn_[2 * i + 1] = r;
        chunkL_[i] = l;
        chunkR_[i] = r;
    }
    profiler_.lap(P::Input);
    processInputStages(frames);
    // Tilt, post gain and channel mute.
    processOutputStages(frames);
    // The convolver, over the chunk (one partition late while it convolves), ahead of the master
    // limiter: an IR that corrects phase raises the crest factor without raising the magnitude,
    // so its peaks must still pass through the limiter. Logical L/R in (the output swap comes
    // later), so the IR's left channel is the car's left. A true bypass (untouched samples) while
    // off or with no IR loaded. (Its own dip / crossfade covers switching it, loading and
    // swapping IRs: see ConvolverStage::process().)
    convolver_.process(chunkL_.data(), chunkR_.data(), frames, p_.convolverEnabled, p_.convolverGainDb);
    profiler_.lap(P::Convolver);
    // The level-matched A/B bypass: meters both sides always; while on, the untuned input at the
    // tuned chain's loudness replaces the tuned signal here, ahead of the master limiter and
    // volume. Held off while measuring. Off, the tuned signal passes untouched. (Its time is
    // counted with the master limiter's.)
    compare_.process(chunkRawIn_.data(), chunkL_.data(), chunkR_.data(), frames,
                     !p_.measurementNeutral && p_.measGenType == 0);
    // The master limiter, volume, Deep bass and the output swap.
    processBackStages(frames);
    // The fault check, the output fade, the output guard and the capture tap.
    bool nonFinite = false, overRange = false;
    std::int64_t clipped = 0;
    for (std::size_t i = 0; i < frames; ++i) {
        float l = chunkL_[i], r = chunkR_[i];
        if (i == inputFaultFrame_ && !overRange) {
            // A NaN/Inf out of the input stages (processInputStages()): the same fault as one
            // reaching the output, from the frame it appeared on.
            nonFinite = true;
        }
        if (!nonFinite && !overRange) {
            // fabs(NaN) <= x is false, so a NaN fails the range test too; told apart for the count.
            if (!(std::fabs(l) <= kFaultLevel) || !(std::fabs(r) <= kFaultLevel)) {
                nonFinite = !std::isfinite(l) || !std::isfinite(r);
                overRange = !nonFinite;
            }
        }
        if (nonFinite || overRange) {
            // The chain's state is bad from here on: silence the rest of the chunk.
            l = r = 0.f;
        } else {
            if (fadeDown_) {
                fadeGain_ -= fadeOutStep_;
                if (fadeGain_ <= 0.f) {
                    fadeGain_ = 0.f;
                    fadeDown_ = false;
                }
            } else if (fadeGain_ < 1.f) {
                fadeGain_ = std::min(1.f, fadeGain_ + fadeInStep_);
            }
            l *= fadeGain_;
            r *= fadeGain_;
            clipped += (std::fabs(l) > 1.f) + (std::fabs(r) > 1.f);
        }
        l = NativeBmwDsp::outputGuard(l);
        r = NativeBmwDsp::outputGuard(r);
        capture_.tapIn(chunkRawIn_[2 * i], chunkRawIn_[2 * i + 1]);
        capture_.tapOut(l, r);
        w[2 * i] = l;
        w[2 * i + 1] = r;
    }
    if (clipped > 0) {
        bump(guard_.clippedSamples, clipped);
    }
    if (nonFinite || overRange) {
        bump(nonFinite ? guard_.nonFiniteFaults : guard_.overRangeFaults);
        clearChainState();
        startFadeIn(/*fromSilence=*/true);
    }
    profiler_.lap(P::OutputGuard);
}

void NativeBmwDspProcessor::beginBuffer() {
    if (streamStartPending_.load(std::memory_order_relaxed) == 0) {
        return;
    }
    const std::uint8_t start = streamStartPending_.exchange(0, std::memory_order_acquire);
    if ((start & kStartPending) == 0) {
        return;
    }
    bump(guard_.streamStarts);
    clearChainState();
    const bool measuring = p_.measurementNeutral || p_.measGenType != 0 || (start & kStartUnfaded) != 0;
    if (measuring) {
        // Clean state only, no fade: from here the output is sample-for-sample what a freshly
        // started engine would play, so a measurement sweep (REW's, played into the stream, or
        // the generator's) is never shaped by it. That includes ending a fade still running from
        // the last stream (an IR dip or a fault's fade-in).
        fadeGain_ = 1.f;
        fadeDown_ = false;
    } else {
        // Music: the stream's first audio ramps up from silence instead of arriving as a step.
        startFadeIn(/*fromSilence=*/true);
    }
}

void NativeBmwDspProcessor::startFadeIn(bool fromSilence) {
    bump(guard_.fadeIns);
    if (fromSilence) {
        fadeGain_ = 0.f;
        fadeDown_ = false;
    } else {
        fadeDown_ = fadeGain_ > 0.f;
    }
}

void NativeBmwDspProcessor::clearChainState() {
    // The smoothed gains and mixes land on their settings (where a running stream normally has
    // them anyway): a bad value in one would otherwise survive the clear and trip the guard
    // again on every chunk.
    headroom_ = headroomTarget_;
    masterGain_ = masterGainTarget_;
    rebuildChannelMute(/*snap=*/true);
    compare_.clear();
    deepBassStrength_ = deepBassOn() ? p_.deepBassStrength : 0.f;
    deepBassMaxDb_ = p_.deepBassMaxDb;
    retuneDeepBass();
    snapMixes();
    mbc_.snapMix();
    convolver_.snap(p_.convolverEnabled, p_.convolverGainDb);
    // Every stage that keeps history, front to back. Coefficients, settings and the convolver's
    // kernel stay as they are: only what the audio left behind goes. Nothing here allocates.
    inputDcL_.clear();
    inputDcR_.clear();
    inputPeq_.clear();
    mbc_.resetState();
    virtual_.clear();
    tilt_.clear();
    convolver_.clearHistory();
    limiter_.clear();
    deepBass_.clear();
}

NativeBmwDspProcessor::GuardCounters NativeBmwDspProcessor::guardCounters() const {
    GuardCounters c;
    c.nonFiniteFaults = guard_.nonFiniteFaults.load(std::memory_order_relaxed);
    c.overRangeFaults = guard_.overRangeFaults.load(std::memory_order_relaxed);
    c.clippedSamples = guard_.clippedSamples.load(std::memory_order_relaxed);
    c.streamStarts = guard_.streamStarts.load(std::memory_order_relaxed);
    c.fadeIns = guard_.fadeIns.load(std::memory_order_relaxed);
    return c;
}

void NativeBmwDspProcessor::processBlock(float* w, std::size_t n) {
    profiler_.beginBuffer();
    beginBuffer();
    const std::size_t frames = n / 2;
    for (std::size_t done = 0; done < frames;) {
        const std::size_t count = std::min<std::size_t>(frames - done, kChunkFrames);
        processChunk(w + 2 * done, count);
        done += count;
    }
    profiler_.endBuffer(frames);
}

const float* NativeBmwDspProcessor::process(const float* s, std::size_t n) {
    if (!s) {
        return s;
    }
    const AudioOwnership owner(*this);
    if (!p_.enabled) {
        return s;
    }
    processBlock(const_cast<float*>(s), n);
    return s;
}

template <class Sample>
void NativeBmwDspProcessor::processInt(Sample* w, std::size_t n, float scale) {
    profiler_.beginBuffer();
    beginBuffer();
    const float invScale = 1.f / scale;
    const std::size_t frames = n / 2;
    for (std::size_t done = 0; done < frames;) {
        const std::size_t count = std::min<std::size_t>(frames - done, kChunkFrames);
        Sample* in = w + 2 * done;
        for (std::size_t i = 0; i < 2 * count; ++i) {
            chunkInt_[i] = static_cast<float>(in[i]) * invScale;
        }
        processChunk(chunkInt_.data(), count);
        for (std::size_t i = 0; i < 2 * count; ++i) {
            in[i] = NativeBmwDsp::clampInt<Sample>(chunkInt_[i] * scale);
        }
        done += count;
    }
    profiler_.endBuffer(frames);
}

const int16_t* NativeBmwDspProcessor::process(const int16_t* s, std::size_t n) {
    if (!s) {
        return s;
    }
    const AudioOwnership owner(*this);
    if (!p_.enabled) {
        return s;
    }
    processInt(const_cast<int16_t*>(s), n, 32768.f);
    return s;
}
const int32_t* NativeBmwDspProcessor::process(const int32_t* s, std::size_t n) {
    if (!s) {
        return s;
    }
    const AudioOwnership owner(*this);
    if (!p_.enabled) {
        return s;
    }
    processInt(const_cast<int32_t*>(s), n, 2147483648.f);
    return s;
}
void NativeBmwDspProcessor::readMbcMeter(float* v, std::size_t n) const {
    if (!v || n < 12) {
        return;
    }
    mbc_.readMeter(v, mbcEnabledMeterFlag_.load(std::memory_order_relaxed));
}
void NativeBmwDspProcessor::readVirtualMeter(float* v, std::size_t n) const {
    if (!v) {
        return;
    }
    if (!virtualEnabledMeterFlag_.load(std::memory_order_relaxed)) {
        if (n > 0) {
            v[0] = 0.f;
        }
        if (n > 1) {
            v[1] = -60.f;
        }
        return;
    }
    virtual_.readMeter(v, n);
}
void NativeBmwDspProcessor::readMasterLimiterMeter(float* v, std::size_t n) const {
    if (!v || n < 1) {
        return;
    }
    v[0] = masterLimiterEnabledMeterFlag_.load(std::memory_order_relaxed)
               ? limiter_.grDb() : 0.f;
}


// ---- Engine status: what is actually running --------------------------------------------------
void NativeBmwDspProcessor::updateMixTargets() {
    dcTarget_ = p_.dcBlockerOn ? 1.f : 0.f;
    preEqTarget_ = peqEnabled_ && p_.preEqOn ? 1.f : 0.f;
}

void NativeBmwDspProcessor::snapMixes() {
    updateMixTargets();
    dcMix_ = dcTarget_;
    preEqMix_ = preEqTarget_;
}

void NativeBmwDspProcessor::publishStatus() {
    namespace sch = nbschema;
    std::uint32_t mask = 0;
    auto mark = [&mask](int bit, bool on) {
        if (on) {
            mask |= 1u << bit;
        }
    };
    mark(sch::kStagePreEq, peqEnabled_ && p_.preEqOn &&
                               (inputPeq_.leftCount + inputPeq_.rightCount > 0 || peqPreampDb_ != 0.f));
    mark(sch::kStageVirtualCentre, p_.virtualStage.enabled);
    mark(sch::kStageMbc, p_.mbcEnabled);
    mark(sch::kStageTilt, p_.tilt);
    // Only while an IR is running too: readEngineStatus() checks that live.
    mark(sch::kStageConvolver, p_.convolverEnabled);
    mark(sch::kStageMasterLimiter, p_.limiterEnabled);
    mark(sch::kStageDeepBass, p_.deepBassEnabled && p_.deepBassStrength > 0.f);
    mark(sch::kStageHeadroom, p_.headroom != 0.f);
    mark(sch::kStagePostGain, p_.postGainL != 0.f || p_.postGainR != 0.f);
    mark(sch::kStageDcBlocker, p_.dcBlockerOn);
    mark(sch::kStageChannelMute, p_.channelMute != 0);
    mark(sch::kStageSignalGenerator, p_.measGenType != 0);

    int mbcBands = 0;
    if (p_.mbcEnabled) {
        for (const auto& band : p_.mbcBand) {
            mbcBands += band.enabled ? 1 : 0;
        }
    }
    const float values[kEngineStatusSize - 1] = {
        1.f,
        static_cast<float>(mask),
        p_.measurementNeutral ? 1.f : 0.f,
        static_cast<float>(p_.neutralAllow),
        0.f,  // retired: the band split's 2-way/3-way state
        p_.tiltAmount,
        p_.limiterThreshDb,
        static_cast<float>(mbcBands),
        0.f,  // retired: outputs with an all-pass section running
        p_.masterVolumeDb,
        p_.masterMute ? 1.f : 0.f,
        p_.headroom,
        sampleRate_,
    };
    for (std::size_t i = 0; i < kEngineStatusSize - 1; ++i) {
        status_[i].store(values[i], std::memory_order_relaxed);
    }
    const float revision = status_[kEngineStatusSize - 1].load(std::memory_order_relaxed) + 1.f;
    // Release: a reader that sees the new revision sees every value above.
    status_[kEngineStatusSize - 1].store(revision >= 16777216.f ? 1.f : revision, std::memory_order_release);
}

void NativeBmwDspProcessor::readEngineStatus(float* v, std::size_t n) const {
    if (!v) {
        return;
    }
    const std::size_t count = std::min<std::size_t>(n, kEngineStatusSize);
    const float revision = status_[kEngineStatusSize - 1].load(std::memory_order_acquire);
    for (std::size_t i = 0; i + 1 < kEngineStatusSize && i < count; ++i) {
        v[i] = status_[i].load(std::memory_order_relaxed);
    }
    if (count == kEngineStatusSize) {
        v[kEngineStatusSize - 1] = revision;
    }
    if (count > 1) {
        // The convolver counts only while a kernel is installed on the audio side.
        auto mask = static_cast<std::uint32_t>(v[1]);
        if (!convolver_.kernelActive()) {
            mask &= ~(1u << nbschema::kStageConvolver);
        }
        v[1] = static_cast<float>(mask);
    }
}

bool NativeBmwDspProcessor::selfTestSource(SelfTestSource& out) {
    {
        std::lock_guard<std::mutex> lock(configMutex_);
        if (!rawConfigValid_) {
            return false;
        }
        out.config.assign(rawConfig_.begin(), rawConfig_.end());
        out.peqValid = rawPeq_.valid;
        out.peqEnabled = rawPeq_.enabled;
        out.peqPreampDb = rawPeq_.preampDb;
        out.peqBands = rawPeq_.bands;
        out.sampleRate = configSampleRate_.load(std::memory_order_relaxed);
    }
    {
        std::lock_guard<std::mutex> lock(convolverMutex_);
        out.ir = convolverStreamIr_;
    }
    return true;
}

std::vector<double> NativeBmwDspProcessor::captureTruthSnapshot() {
    std::vector<double> out;
    // Every value the snapshot can hold, so filling it never allocates (it may be the audio
    // thread that fills it).
    out.reserve(3 + (3 + kMaxPeqSectionsPerChannel * 6) + kEngineStatusSize);
    std::lock_guard<std::mutex> lock(controlMutex_);
    request_.kind = RequestKind::TruthSnapshot;
    request_.truth = &out;
    runControlRequest();
    request_.truth = nullptr;
    return out;
}

void NativeBmwDspProcessor::fillTruthSnapshot(std::vector<double>& out) {
    installPending();
    out.clear();
    out.push_back(static_cast<double>(sampleRate_));
    out.push_back(peqEnabled_ ? 1.0 : 0.0);
    out.push_back(static_cast<double>(peqPreampDb_));

    auto appendBank = [&out, this](const std::array<double, kMaxPeqSectionsPerChannel * kPeqBandWidth>& values,
                             std::size_t valueCount, const PeqBank& bank) {
        const std::size_t bandCount = valueCount / kPeqBandWidth;
        out.push_back(static_cast<double>(bandCount));
        out.push_back(static_cast<double>(bank.leftCount));
        out.push_back(static_cast<double>(bank.rightCount));
        for (std::size_t i = 0; i < bandCount; ++i) {
            const double* v = &values[i * kPeqBandWidth];
            const int type = static_cast<int>(v[3]);
            out.push_back(v[0]);  // frequency Hz
            out.push_back(v[1]);  // gain dB
            out.push_back(v[2]);  // Q
            out.push_back(v[3]);  // type
            out.push_back(v[4]);  // channel (0 both, 1 left, 2 right)
            // Inactive too: a band left out because it can't be built at the running rate (see
            // parsePeq's dropUnbuildable).
            NativeBmwDsp::Biquad probe;
            const bool built = NativeBmwDsp::makePeq(probe, v[0], v[1], v[2], type, sampleRate_);
            out.push_back(!built || NativeBmwDsp::peqBandSkipped(type, v[1]) ? 0.0 : 1.0);
        }
    };
    appendBank(inputPeqValues_, inputPeqValueCount_, inputPeq_);
    // The engine status as of this same instant (installPending() above published it).
    float status[kEngineStatusSize];
    readEngineStatus(status, kEngineStatusSize);
    for (float value : status) {
        out.push_back(static_cast<double>(value));
    }
}

void NativeBmwDspProcessor::startCapture() {
    std::lock_guard<std::mutex> lock(controlMutex_);
    const auto capacity =
        static_cast<std::size_t>(configSampleRate_.load(std::memory_order_relaxed) * kCaptureMaxSeconds);
    // First without buffers: the current ones are reused when they already have this size.
    request_.kind = RequestKind::StartCapture;
    request_.captureCapacity = capacity;
    runControlRequest();
    if (!request_.captureStarted) {
        // The up-to-~46 MB allocation and zeroing happen here, on the calling thread; the owner
        // only swaps the buffers in (O(1)).
        request_.rawInL.assign(capacity, 0.f);
        request_.rawInR.assign(capacity, 0.f);
        request_.outL.assign(capacity, 0.f);
        request_.outR.assign(capacity, 0.f);
        runControlRequest();
    }
    // The retired buffers (swapped out by the owner) are freed here, not on the audio thread.
    request_.rawInL = {};
    request_.rawInR = {};
    request_.outL = {};
    request_.outR = {};
}

void NativeBmwDspProcessor::stopCapture() {
    std::lock_guard<std::mutex> lock(controlMutex_);
    request_.kind = RequestKind::StopCapture;
    runControlRequest();
}

std::size_t NativeBmwDspProcessor::captureFrameCount() const {
    return capture_.frameCount();
}

std::unique_ptr<NativeBmwDspProcessor::CaptureSnapshot>
NativeBmwDspProcessor::takeCaptureSnapshot() {
    auto snapshot = std::make_unique<CaptureSnapshot>();
    std::lock_guard<std::mutex> lock(controlMutex_);
    request_.kind = RequestKind::TakeCapture;
    runControlRequest();
    snapshot->sampleRate = request_.capturedSampleRate;
    snapshot->frames = request_.frames;
    snapshot->rawInL.swap(request_.rawInL);
    snapshot->rawInR.swap(request_.rawInR);
    snapshot->outL.swap(request_.outL);
    snapshot->outR.swap(request_.outR);
    return snapshot;
}

// ---- Convolver IR ----------------------------------------------------------------------------
namespace {
// Pure: the source IR at rate, built into a kernel; streamIr gets the taps at rate (for the
// graphs' response). Allocates; never on the audio thread.
std::unique_ptr<NativeBmwDsp::ConvolverKernel> buildConvolverKernel(
    const NativeBmwDsp::ConvolverIr& source, float rate, std::size_t& streamFrames,
    std::shared_ptr<const NativeBmwDsp::ConvolverIr>& streamIr, std::string& error) {
    streamIr.reset();
    auto atRate = std::make_shared<NativeBmwDsp::ConvolverIr>();
    if (!NativeBmwDsp::resampleConvolverIr(source, rate, *atRate, error)) {
        return nullptr;
    }
    streamFrames = atRate->frames();
    auto kernel = NativeBmwDsp::ConvolverKernel::build(*atRate, error);
    if (kernel) {
        streamIr = std::move(atRate);
    }
    return kernel;
}
}  // namespace

void NativeBmwDspProcessor::commitConvolverLocked(
    std::unique_ptr<NativeBmwDsp::ConvolverKernel> kernel,
    std::shared_ptr<const NativeBmwDsp::ConvolverIr> streamIr, float rate, std::size_t streamFrames,
    const std::string& error) {
    ++convolverGeneration_;
    convolverInfo_.streamRate = rate;
    convolverStreamIr_ = kernel ? std::move(streamIr) : nullptr;
    if (!kernel) {
        // Can't run at this rate (e.g. too long once resampled up): unload rather than convolve
        // at the wrong rate. The source is kept; the next rate change tries again.
        convolverInfo_.streamFrames = 0;
        convolverInfo_.partitions = 0;
        convolverInfo_.latencyFrames = 0;
        convolverInfo_.latencyMs = 0.0;
        convolverInfo_.error = error;
        convolver_.publish(nullptr);
        return;
    }
    convolverInfo_.streamFrames = streamFrames;
    convolverInfo_.partitions = kernel->partitions();
    convolverInfo_.peakGainDb = kernel->peakGainDb();
    convolverInfo_.latencyFrames = kernel->latencyFrames();
    convolverInfo_.latencyMs = rate > 0.f ? 1000.0 * static_cast<double>(kernel->latencyFrames()) / rate : 0.0;
    convolverInfo_.error.clear();
    convolver_.publish(std::move(kernel));
}

void NativeBmwDspProcessor::rebuildConvolverForRate() {
    // Retries until a build lands for the current source at the current rate: a load, clear or
    // second rate change that commits meanwhile makes this build stale.
    for (;;) {
        NativeBmwDsp::ConvolverIr source;
        std::uint64_t generation;
        float rate;
        {
            std::lock_guard<std::mutex> lock(convolverMutex_);
            rate = configSampleRate_.load(std::memory_order_relaxed);
            if (!convolverInfo_.loaded || std::fabs(convolverInfo_.streamRate - rate) <= .5) {
                return;
            }
            source = convolverSource_;
            generation = convolverGeneration_;
        }
        std::string error;
        std::size_t frames = 0;
        std::shared_ptr<const NativeBmwDsp::ConvolverIr> streamIr;
        auto kernel = buildConvolverKernel(source, rate, frames, streamIr, error);
        std::lock_guard<std::mutex> lock(convolverMutex_);
        if (generation == convolverGeneration_ &&
            std::fabs(configSampleRate_.load(std::memory_order_relaxed) - rate) <= .5f) {
            commitConvolverLocked(std::move(kernel), std::move(streamIr), rate, frames, error);
            return;
        }
    }
}

bool NativeBmwDspProcessor::loadConvolverIr(const char* wavPath, std::string& error) {
    NativeBmwDsp::ConvolverIr ir;
    if (!NativeBmwDsp::loadConvolverIrWav(wavPath, ir, error)) {
        std::lock_guard<std::mutex> lock(convolverMutex_);
        convolverInfo_.error = error;
        return false;
    }
    return loadConvolverIr(std::move(ir), error);
}

bool NativeBmwDspProcessor::loadConvolverIr(NativeBmwDsp::ConvolverIr ir, std::string& error) {
    if (ir.frames() == 0 || ir.sampleRate < 8000.0 || (ir.stereo() && ir.right.size() != ir.frames())) {
        error = "No usable IR";
        return false;
    }
    if (ir.channels == 0) {
        ir.channels = ir.stereo() ? 2 : 1;
    }
    // Validate and build before touching the running source, so a rejected file leaves the
    // current IR playing; outside the lock, like a rate change.
    float rate = configSampleRate_.load(std::memory_order_relaxed);
    std::size_t frames = 0;
    std::shared_ptr<const NativeBmwDsp::ConvolverIr> streamIr;
    auto kernel = buildConvolverKernel(ir, rate, frames, streamIr, error);
    if (!kernel) {
        std::lock_guard<std::mutex> lock(convolverMutex_);
        convolverInfo_.error = error;
        return false;
    }
    std::lock_guard<std::mutex> lock(convolverMutex_);
    // A rate change that ran while this built saw the previous source (or none) and won't
    // rebuild this one: build it again at the rate that is current now. Rare, so under the lock.
    const float now = configSampleRate_.load(std::memory_order_relaxed);
    if (std::fabs(now - rate) > .5f) {
        rate = now;
        kernel = buildConvolverKernel(ir, rate, frames, streamIr, error);
        if (!kernel) {
            convolverInfo_.error = error;
            return false;
        }
    }
    convolverInfo_ = ConvolverInfo{};
    convolverInfo_.loaded = true;
    convolverInfo_.channels = ir.channels;
    convolverInfo_.sourceRate = ir.sampleRate;
    convolverInfo_.sourceFrames = ir.frames();
    convolverSource_ = std::move(ir);
    commitConvolverLocked(std::move(kernel), std::move(streamIr), rate, frames, error);
    return true;
}

void NativeBmwDspProcessor::clearConvolverIr() {
    std::lock_guard<std::mutex> lock(convolverMutex_);
    ++convolverGeneration_;
    convolverSource_ = NativeBmwDsp::ConvolverIr{};
    convolverInfo_ = ConvolverInfo{};
    convolverStreamIr_.reset();
    convolver_.publish(nullptr);
}

NativeBmwDspProcessor::ConvolverInfo NativeBmwDspProcessor::convolverInfo() {
    std::lock_guard<std::mutex> lock(convolverMutex_);
    return convolverInfo_;
}

std::uint64_t NativeBmwDspProcessor::convolverGeneration() {
    std::lock_guard<std::mutex> lock(convolverMutex_);
    return convolverGeneration_;
}

NativeBmwDspProcessor::ConvolverSnapshot NativeBmwDspProcessor::convolverSnapshot() {
    std::lock_guard<std::mutex> lock(convolverMutex_);
    ConvolverSnapshot snapshot;
    snapshot.generation = convolverGeneration_;
    snapshot.ir = convolverStreamIr_;
    snapshot.latencyFrames = convolverInfo_.latencyFrames;
    snapshot.peakGainDb = convolverInfo_.peakGainDb;
    return snapshot;
}

bool NativeBmwDspProcessor::convolverResponse(const ConvolverSnapshot& snapshot, const double* freqs,
                                              std::size_t count, ConvolverResponse& out) {
    out = ConvolverResponse{};
    out.generation = snapshot.generation;
    out.latencyFrames = snapshot.latencyFrames;
    out.peakGainDb = snapshot.peakGainDb;
    const auto& ir = snapshot.ir;
    if (!ir || ir->frames() == 0 || ir->sampleRate <= 0.0 || (count > 0 && freqs == nullptr)) {
        return false;
    }
    // The taps' own rate: the stream rate they were built at.
    out.sampleRate = ir->sampleRate;
    out.left.resize(2 * count);
    NativeBmwDsp::convolverIrResponse(ir->left, ir->sampleRate, out.latencyFrames, freqs, count,
                                      out.left.data());
    if (ir->stereo()) {
        out.right.resize(2 * count);
        NativeBmwDsp::convolverIrResponse(ir->right, ir->sampleRate, out.latencyFrames, freqs, count,
                                          out.right.data());
    } else {
        out.right = out.left;
    }
    return true;
}

bool NativeBmwDspProcessor::convolverResponse(const double* freqs, std::size_t count,
                                              ConvolverResponse& out) {
    return convolverResponse(convolverSnapshot(), freqs, count, out);
}

// ---- Ownership and control requests --------------------------------------------------------
namespace {
std::int64_t nowNs() {
    return std::chrono::duration_cast<std::chrono::nanoseconds>(
               std::chrono::steady_clock::now().time_since_epoch())
        .count();
}
}  // namespace

void NativeBmwDspProcessor::claimAudioOwnership() {
    // Free unless a control call is serving a request on its own thread, which it only does while
    // no audio was flowing: this buffer is the stream resuming, and waits out that one request.
    std::uint32_t expected = kOwnerFree;
    for (unsigned spins = 0; !ownership_.compare_exchange_weak(
             expected, kOwnerAudio, std::memory_order_acquire, std::memory_order_relaxed);
         ++spins) {
        expected = kOwnerFree;
        if (spins > 64) {
            std::this_thread::yield();
        }
    }
    audioThread_.store(std::this_thread::get_id(), std::memory_order_relaxed);
    lastBufferNs_.store(nowNs(), std::memory_order_relaxed);
}

NativeBmwDspProcessor::AudioOwnership::AudioOwnership(NativeBmwDspProcessor& processor)
    : processor_(processor) {
    processor_.claimAudioOwnership();
    if (processor_.requestSeq_.load(std::memory_order_acquire) !=
        processor_.servedSeq_.load(std::memory_order_relaxed)) {
        processor_.serveControlRequest();
        processor_.audioServedRequests_.fetch_add(1, std::memory_order_relaxed);
    }
    processor_.installPending();
}

NativeBmwDspProcessor::AudioOwnership::~AudioOwnership() {
    processor_.ownership_.store(kOwnerFree, std::memory_order_release);
}

void NativeBmwDspProcessor::serveControlRequest() {
    serveRequest(request_);
    servedSeq_.store(requestSeq_.load(std::memory_order_relaxed), std::memory_order_release);
}

void NativeBmwDspProcessor::serveRequest(ControlRequest& request) {
    switch (request.kind) {
        case RequestKind::SetSampleRate:
            applySampleRate(request.sampleRate);
            break;
        case RequestKind::TruthSnapshot:
            if (request.truth != nullptr) {
                fillTruthSnapshot(*request.truth);
            }
            break;
        case RequestKind::StartCapture: {
            const bool sized = capture_.sizedFor(request.captureCapacity);
            const bool supplied = request.rawInL.size() == request.captureCapacity &&
                                  request.captureCapacity > 0;
            request.captureStarted = sized || supplied;
            if (request.captureStarted) {
                capture_.start(!sized, request.rawInL, request.rawInR, request.outL, request.outR);
            }
            break;
        }
        case RequestKind::StopCapture:
            capture_.stop();
            break;
        case RequestKind::TakeCapture:
            request.capturedSampleRate = sampleRate_;
            request.frames = capture_.take(request.rawInL, request.rawInR, request.outL, request.outR);
            break;
    }
}

void NativeBmwDspProcessor::runControlRequest() {
    const std::uint32_t seq = requestSeq_.load(std::memory_order_relaxed) + 1;
    const std::int64_t start = nowNs();
    // A sample-rate change rebuilds everything (and allocates): never audio-thread work, so the
    // caller always serves it, between buffers.
    const bool audioFlowing =
        request_.kind != RequestKind::SetSampleRate &&
        start - lastBufferNs_.load(std::memory_order_relaxed) < kAudioIdleNs &&
        audioThread_.load(std::memory_order_relaxed) != std::this_thread::get_id();
    if (audioFlowing) {
        // The audio thread serves it at the start of its next buffer.
        requestSeq_.store(seq, std::memory_order_release);
        while (servedSeq_.load(std::memory_order_acquire) != seq) {
            if (nowNs() - start > kRequestTimeoutNs) {
                break;  // the stream stopped meanwhile: serve it below
            }
            std::this_thread::sleep_for(std::chrono::microseconds(500));
        }
        if (servedSeq_.load(std::memory_order_acquire) == seq) {
            return;
        }
    }
    // Serve it here, as the owner. Waits out a buffer in progress (a stream that stopped
    // mid-request, or a live stream changing rate).
    std::uint32_t expected = kOwnerFree;
    while (!ownership_.compare_exchange_weak(expected, kOwnerControl, std::memory_order_acquire,
                                             std::memory_order_relaxed)) {
        expected = kOwnerFree;
        std::this_thread::yield();
    }
    // The audio thread may have served a request posted above just before stopping.
    if (!audioFlowing || servedSeq_.load(std::memory_order_acquire) != seq) {
        serveRequest(request_);
        requestSeq_.store(seq, std::memory_order_relaxed);
        servedSeq_.store(seq, std::memory_order_relaxed);
    }
    ownership_.store(kOwnerFree, std::memory_order_release);
}

