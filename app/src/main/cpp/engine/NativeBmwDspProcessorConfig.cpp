#include "NativeBmwDspProcessor.h"
#include <algorithm>
#include <cmath>
#include <limits>
#include "NativeBmwDspMath.h"
#include "NativeBmwDspSchema.h"

namespace {
using NativeBmwDsp::clampf;
using NativeBmwDsp::changed;
using NativeBmwDsp::dbToLin;

// Any generator param change restarts the run, not just a type flip -- editing the sweep
// range/duration/level while it's already playing is expected to retrigger it.
bool measGenChanged(const NativeBmwDsp::Params& a, const NativeBmwDsp::Params& b) {
    return a.measGenType != b.measGenType ||
           changed(a.measGenSweepStartHz, b.measGenSweepStartHz) ||
           changed(a.measGenSweepEndHz, b.measGenSweepEndHz) ||
           changed(a.measGenSweepDurationS, b.measGenSweepDurationS) ||
           changed(a.measGenSweepLevelDb, b.measGenSweepLevelDb) ||
           changed(a.measGenPinkPeriodS, b.measGenPinkPeriodS) ||
           changed(a.measGenPinkLevelDb, b.measGenPinkLevelDb) ||
           a.measGenTimingRefEnabled != b.measGenTimingRefEnabled ||
           a.measGenTimingRefSplitChannels != b.measGenTimingRefSplitChannels ||
           changed(a.measGenTimingRefMidStartHz, b.measGenTimingRefMidStartHz) ||
           changed(a.measGenTimingRefMidEndHz, b.measGenTimingRefMidEndHz) ||
           changed(a.measGenTimingRefLowStartHz, b.measGenTimingRefLowStartHz) ||
           changed(a.measGenTimingRefLowEndHz, b.measGenTimingRefLowEndHz);
}
}  // namespace

void NativeBmwDspProcessor::applyMeasurementNeutral(const float* in, float* out) {
    namespace sch = nbschema;
    std::copy(in, in + kConfigSize, out);
    const float allowRaw = std::isfinite(in[sch::kNeutralAllow]) ? in[sch::kNeutralAllow] : 0.f;
    const auto allow = static_cast<std::uint32_t>(
        clampf(allowRaw, 0.f, static_cast<float>((1u << sch::kStageNeutralCount) - 1u)));
    auto bypassed = [allow](int bit) { return (allow & (1u << bit)) == 0; };
    auto set = [out](int slot, float value) { out[slot] = value; };
    if (bypassed(sch::kStageVirtualCentre)) set(sch::kVirtualEnabled, 0.f);
    if (bypassed(sch::kStageMbc)) set(sch::kMbcEnabled, 0.f);
    if (bypassed(sch::kStageTilt)) set(sch::kTiltEnabled, 0.f);
    if (bypassed(sch::kStageConvolver)) set(sch::kConvolverEnabled, 0.f);
    if (bypassed(sch::kStageMasterLimiter)) set(sch::kMasterLimiterEnabled, 0.f);
    if (bypassed(sch::kStageDeepBass)) set(sch::kDeepBassEnabled, 0.f);
    if (bypassed(sch::kStageHeadroom)) set(sch::kHeadroom, 0.f);
    if (bypassed(sch::kStagePostGain)) {
        set(sch::kPostGainL, 0.f);
        set(sch::kPostGainR, 0.f);
    }
    // PreEq and DcBlocker aren't config slots: parseConfig() reads them from the allow mask
    // itself.
}

bool NativeBmwDspProcessor::configure(const float* v, std::size_t n) {
    if (!v || n != kConfigSize) {
        return false;
    }
    // Never ownership_: see the threading comment in NativeBmwDspProcessor.h.
    std::lock_guard<std::mutex> lock(configMutex_);
    // Measurement neutral is applied to a copy of the config, so every neutralised stage goes
    // through its normal parse, diff, ramp and rebuild, and the saved settings are never touched:
    // switching neutral off is the same config without the flag.
    const float* src = v;
    const float neutralFlag = v[nbschema::kMeasurementNeutral];
    if (std::isfinite(neutralFlag) && neutralFlag >= .5f) {
        applyMeasurementNeutral(v, neutralScratch_.data());
        src = neutralScratch_.data();
    }
    ParsedConfig& update = configHandoff_.back();
    if (!parseConfig(src, update)) {
        return false;
    }
    configShadow_.params = update.params;
    configHandoff_.publish();
    std::copy(v, v + n, rawConfig_.begin());
    rawConfigValid_ = true;
    return true;
}

bool NativeBmwDspProcessor::parseConfig(const float* v, ParsedConfig& parsed) const {
    const float sampleRate = configSampleRate_.load(std::memory_order_relaxed);
    parsed.sampleRate = sampleRate;
    Params& next = parsed.params;
    next = configShadow_.params;
    // clampf() maps NaN to its upper bound (std::min(hi, NaN) == hi), and `NaN >= .5f` is
    // false, so a non-finite slot would silently land on max gain or switch a control off (e.g.
    // drop the master limiter). Every clamped slot goes through clampIn() and every on/off slot
    // through flagIn(); the whole update is rejected below (before any member state is touched)
    // if one wasn't finite -- same policy as the MBC-crossover checks.
    bool allFinite = true;
    auto clampIn = [&allFinite](float x, float lo, float hi) {
        allFinite = allFinite && std::isfinite(x);
        return clampf(x, lo, hi);
    };
    auto flagIn = [&allFinite](float x) {
        allFinite = allFinite && std::isfinite(x);
        return x >= .5f;
    };
    next.enabled = flagIn(v[0]);
    // Every slot of the retired band split (marked reserved in the schema) is not read.
    next.measurementNeutral = flagIn(v[nbschema::kMeasurementNeutral]);
    {
        const float allowRaw = clampIn(v[nbschema::kNeutralAllow], 0.f,
                                       static_cast<float>((1u << nbschema::kStageNeutralCount) - 1u));
        next.neutralAllow = next.measurementNeutral ? static_cast<std::uint32_t>(allowRaw) : 0u;
        auto runs = [&next](int bit) {
            return !next.measurementNeutral || (next.neutralAllow & (1u << bit)) != 0;
        };
        next.preEqOn = runs(nbschema::kStagePreEq);
        next.dcBlockerOn = runs(nbschema::kStageDcBlocker);
    }
    next.channelMute = static_cast<int>(clampIn(v[3], 0, 2));
    next.headroom = clampIn(v[5], -30, 0);
    next.postGainL = clampIn(v[10], -6, 6);
    next.postGainR = clampIn(v[11], -6, 6);
    next.tilt = flagIn(v[25]);
    next.tiltAmount = clampIn(v[26], -6, 6);
    next.tiltFreq = clampIn(v[27], 200, 2000);

    // v[192..199]: measurement signal generator. type: 0 off, 1 sweep, 2 pink periodic noise.
    next.measGenType = static_cast<int>(clampIn(v[192], 0, 2));
    next.measGenSweepStartHz = clampIn(v[193], 10, 24000);
    next.measGenSweepEndHz = clampIn(v[194], 10, 24000);
    next.measGenSweepDurationS = clampIn(v[195], 0.5f, 60);
    next.measGenSweepLevelDb = clampIn(v[196], -60, 0);
    next.measGenPinkPeriodS = clampIn(v[197], 0.1f, 10);
    next.measGenPinkLevelDb = clampIn(v[198], -60, 0);
    next.measGenTimingRefEnabled = flagIn(v[199]);
    next.measGenTimingRefSplitChannels = flagIn(v[200]);
    next.measGenTimingRefMidStartHz = clampIn(v[201], 10, 24000);
    next.measGenTimingRefMidEndHz = clampIn(v[202], 10, 24000);
    next.measGenTimingRefLowStartHz = clampIn(v[203], 10, 24000);
    next.measGenTimingRefLowEndHz = clampIn(v[204], 10, 24000);

    next.masterVolumeDb = clampIn(v[nbschema::kMasterVolumeDb], -80, 0);
    next.masterMute = flagIn(v[nbschema::kMasterMute]);
    next.deepBassEnabled = flagIn(v[nbschema::kDeepBassEnabled]);
    next.deepBassStrength = clampIn(v[nbschema::kDeepBassStrength], 0, 100) * .01f;
    next.deepBassMaxDb = clampIn(v[nbschema::kDeepBassMaxDb], NativeBmwDsp::DeepBass::kMinMaxDb,
                                 NativeBmwDsp::DeepBass::kMaxMaxDb);
    // v[307..308]: the convolver's enable and IR gain trim. The IR is loaded separately
    // (loadConvolverIr()), not through the flat config.
    next.convolverEnabled = flagIn(v[nbschema::kConvolverEnabled]);
    next.convolverGainDb = clampIn(v[nbschema::kConvolverGain], -30, 12);
    next.outputSwap = flagIn(v[nbschema::kOutputSwap]);

    // Multiband compressor (v[144..180]). v[181] is the Kotlin-only migration marker.
    next.mbcEnabled = flagIn(v[144]);
    next.mbcMix = clampIn(v[145], 0, 100) * .01f;
    // Out-of-order input (e.g. v[147] < v[146]) previously reached MultibandCompressor::rebuild() as-is, where its
    // sequential spacing-clamp chain silently pushed the later value up to fit rather than the
    // update being rejected or the values being reordered predictably -- the resulting split
    // frequencies depended on which slot the clamp chain happened to touch, not on the values the
    // caller actually sent. Sorting the raw magnitudes first (before the per-slot clamp below)
    // means the same three magnitudes always normalize the same way regardless of which slot the
    // caller put them in. std::sort requires a strict weak ordering that NaN violates, so reject
    // a non-finite triple up front rather than letting it reach the sort.
    if (!std::isfinite(v[146]) || !std::isfinite(v[147]) || !std::isfinite(v[148])) {
        return false;
    }
    float mbcXoSorted[3] = {v[146], v[147], v[148]};
    std::sort(std::begin(mbcXoSorted), std::end(mbcXoSorted));
    next.mbcXo[0] = clampf(mbcXoSorted[0], 20, 2000);
    next.mbcXo[1] = clampf(mbcXoSorted[1], 40, 8000);
    next.mbcXo[2] = clampf(mbcXoSorted[2], 80, 20000);
    for (int b = 0; b < 4; ++b) {
        const std::size_t base = 149 + b * 8;
        auto& mb = next.mbcBand[b];
        mb.enabled = flagIn(v[base]);
        mb.threshold = clampIn(v[base + 1], -48, 0);
        mb.ratio = clampIn(v[base + 2], 1, 20);
        mb.knee = clampIn(v[base + 3], 0, 24);
        mb.attack = clampIn(v[base + 4], 1, 200);
        mb.release = clampIn(v[base + 5], 20, 1000);
        mb.makeup = clampIn(v[base + 6], 0, 12);
        mb.stereoLink = flagIn(v[base + 7]);
    }
    // v[189/190]: master limiter enable + threshold dBFS (v[191] is a Kotlin-only migration
    // marker). Slots reclaimed from the 188..191 "reserved" run -- SIZE stays 192.
    next.limiterEnabled = flagIn(v[189]);
    next.limiterThreshDb = clampIn(v[190], -12, 0);

    // Virtual-source stage (v[266..286], added in the 266 -> 288 growth); v[287] is the
    // Kotlin-only migration marker. See docs/NATIVE_BMW_VIRTUAL_CHANNELS.md.
    {
        namespace sch = nbschema;
        auto& vs = next.virtualStage;
        vs.enabled = flagIn(v[sch::kVirtualEnabled]);
        vs.detectHpfHz = clampIn(v[sch::kVirtualDetectHpf], 20, 1000);
        vs.detectLpfHz = clampIn(v[sch::kVirtualDetectLpf], 1000, 20000);
        vs.attackMs = clampIn(v[sch::kVirtualAttack], 1, 500);
        vs.releaseMs = clampIn(v[sch::kVirtualRelease], 10, 2000);
        vs.centreLevelDb = clampIn(v[sch::kVirtualCentreLevel], -24, 6);
        vs.sideLevelDb = clampIn(v[sch::kVirtualSideLevel], -24, 6);
        for (std::size_t side = 0; side < vs.centreFeed.size(); ++side) {
            const std::size_t base = sch::kVirtualFeedBase + side * sch::kVirtualFeedWidth;
            auto& feed = vs.centreFeed[side];
            feed.gainDb = clampIn(v[base + sch::kVirtualFeedGain], -24, 6);
            feed.delayMs = clampIn(v[base + sch::kVirtualFeedDelay], 0, kStageDelayMaxMs);
            feed.polarityInverted = flagIn(v[base + sch::kVirtualFeedPolarity]);
            feed.allPass.enabled = flagIn(v[base + sch::kVirtualFeedApEnabled]);
            feed.allPass.frequencyHz = clampIn(v[base + sch::kVirtualFeedApFreq], 20, 20000);
            feed.allPass.q = clampIn(v[base + sch::kVirtualFeedApQ], 0.1f, 30);
            // Same encoding as the per-output all-pass order slot: 1 = 1st order, 2 = 2nd.
            feed.allPass.secondOrder = clampIn(v[base + sch::kVirtualFeedApOrder], 1, 2) >= 1.5f;
        }
        // The detector band must be a real band; an inverted pair is a caller bug, not
        // something to silently reorder. Rejected in full like any other invalid update.
        if (vs.detectHpfHz >= vs.detectLpfHz) {
            return false;
        }
    }

    if (!allFinite) {
        return false;
    }
    // Make this slot's generator a fresh one for exactly these settings (see
    // ParsedConfig::generator). Kept as it is only if it is unused and was built for the same
    // settings at the same rate; otherwise rebuilt here, on this thread. Only reached on
    // success: a rejected update leaves the slot as it was.
    const bool reusable = parsed.generator && !parsed.generatorInstalled &&
                          parsed.generatorSampleRate == sampleRate &&
                          !measGenChanged(parsed.generatorParams, next);
    if (!reusable) {
        auto fresh = std::make_unique<NativeBmwMeasurementGenerator>();
        NativeBmwDsp::configureMeasurementGenerator(*fresh, next, sampleRate);
        parsed.generator = std::move(fresh);  // frees a retired or stale one, on this thread
        parsed.generatorParams = next;
        parsed.generatorSampleRate = sampleRate;
        parsed.generatorInstalled = false;
    }
    return true;
}

void NativeBmwDspProcessor::installConfig(ParsedConfig& parsed) {
    const Params& next = parsed.params;
    uint32_t dirty = DirtyNone;
    if (changed(next.headroom, p_.headroom) || changed(next.postGainL, p_.postGainL) ||
        changed(next.postGainR, p_.postGainR)) {
        dirty |= DirtyGains;
    }
    if (changed(next.tiltAmount, p_.tiltAmount) || changed(next.tiltFreq, p_.tiltFreq)) {
        dirty |= DirtyTilt;
    }
    // Tilt doesn't run while off, so its filters still hold whatever played when it was switched
    // off; clear them when it comes back on, or that stale audio replays as a short burst.
    if (!p_.tilt && next.tilt) {
        dirty |= DirtyTiltResume;
    }

    if (next.channelMute != p_.channelMute) {
        dirty |= DirtyChannelMute;
    }
    if (measGenChanged(next, p_)) {
        // Swap in the fresh generator the config thread built for these settings. The fallback
        // (configuring it in place, in applyDirty()) is only for one built at a sample rate
        // that has changed since -- the same rare race the all-pass and PEQ paths rebuild for.
        if (parsed.generator && !parsed.generatorInstalled &&
            parsed.generatorSampleRate == sampleRate_) {
            std::swap(measGen_, *parsed.generator);
            parsed.generatorInstalled = true;
        } else {
            dirty |= DirtyMeasGen;
        }
    }

    // MBC: split-freq changes -> DirtyMbc (rebuild filter coeffs, keeps tree state, same cost as
    // the band crossovers). mix/makeup/attack/release -> DirtyMbcTiming (scalars only, no click).
    // threshold/ratio/knee are read live in MultibandCompressor::bandGain() and need no rebuild. enable or
    // stereo-link flips -> DirtyMbcState (reset cells + tree so a re-enabled band starts clean
    // and stale unlinked-[1] state can't leak in).
    if (changed(next.mbcMix, p_.mbcMix)) {
        dirty |= DirtyMbcTiming;
    }
    for (int i = 0; i < 3; ++i) {
        if (changed(next.mbcXo[i], p_.mbcXo[i])) {
            dirty |= DirtyMbc;
        }
    }
    if (next.mbcEnabled != p_.mbcEnabled) {
        dirty |= DirtyMbcState | DirtyMbcEnable;
    }
    for (int b = 0; b < 4; ++b) {
        const auto& cur = p_.mbcBand[b];
        const auto& nxt = next.mbcBand[b];
        if (changed(cur.attack, nxt.attack) || changed(cur.release, nxt.release) ||
            changed(cur.makeup, nxt.makeup)) {
            dirty |= DirtyMbcTiming;
        }
        if (cur.enabled != nxt.enabled || cur.stereoLink != nxt.stereoLink) {
            dirty |= DirtyMbcState;
        }
    }
    // Virtual stage: any parameter change rebuilds its coefficients (state kept, so a slider
    // drag doesn't click); switching it on or off also clears its state, so stale detector
    // and delay-line contents can't replay when it comes back on.
    {
        const auto& cur = p_.virtualStage;
        const auto& nxt = next.virtualStage;
        bool feedChanged = false;
        for (std::size_t side = 0; side < cur.centreFeed.size(); ++side) {
            const auto& a = cur.centreFeed[side];
            const auto& b = nxt.centreFeed[side];
            feedChanged = feedChanged || changed(a.gainDb, b.gainDb) ||
                          changed(a.delayMs, b.delayMs) ||
                          a.polarityInverted != b.polarityInverted ||
                          a.allPass.enabled != b.allPass.enabled ||
                          a.allPass.secondOrder != b.allPass.secondOrder ||
                          changed(a.allPass.frequencyHz, b.allPass.frequencyHz) ||
                          changed(a.allPass.q, b.allPass.q);
        }
        if (feedChanged || changed(cur.detectHpfHz, nxt.detectHpfHz) ||
            changed(cur.detectLpfHz, nxt.detectLpfHz) || changed(cur.attackMs, nxt.attackMs) ||
            changed(cur.releaseMs, nxt.releaseMs) || changed(cur.centreLevelDb, nxt.centreLevelDb) ||
            changed(cur.sideLevelDb, nxt.sideLevelDb)) {
            dirty |= DirtyVirtual;
        }
        if (cur.enabled != nxt.enabled) {
            dirty |= DirtyVirtual | DirtyVirtualState;
        }
    }
    // Master limiter: enable is checked live in processFrame; only the threshold -> ceiling
    // scalar needs a (cheap, state-free) recompute.
    if (changed(next.limiterThreshDb, p_.limiterThreshDb)) {
        dirty |= DirtyLimiter;
    }
    if (changed(next.masterVolumeDb, p_.masterVolumeDb) ||
        changed(next.deepBassStrength, p_.deepBassStrength) ||
        changed(next.deepBassMaxDb, p_.deepBassMaxDb) ||
        next.deepBassEnabled != p_.deepBassEnabled) {
        dirty |= DirtyDeepBass;
    }
    // Deep bass is skipped once fully faded out; switching it back on then starts its bell
    // clean (its lift starts from 0, so the clean state is inaudible while it fades in).
    if (!p_.deepBassEnabled && next.deepBassEnabled && deepBassStrength_ == 0.f) {
        dirty |= DirtyDeepBassResume;
    }
    p_ = next;
    masterGainTarget_ = p_.masterMute ? 0.f : std::pow(10.f, p_.masterVolumeDb / 20.f);
    if (!masterGainPrimed_) {
        masterGain_ = masterGainTarget_;
        masterGainPrimed_ = true;
    }
    // See mbcEnabledMeterFlag_ etc's declaration: the read*Meter() functions are lock-free and
    // read these atomics instead of the plain bools inside p_ to avoid racing this assignment.
    mbcEnabledMeterFlag_.store(p_.mbcEnabled, std::memory_order_relaxed);
    masterLimiterEnabledMeterFlag_.store(p_.limiterEnabled, std::memory_order_relaxed);
    virtualEnabledMeterFlag_.store(p_.virtualStage.enabled, std::memory_order_relaxed);
    applyDirty(dirty);
    // The first configure() lands the real settings: snap the channel-mute ramps to them rather
    // than fading from the constructor's defaults at start-up.
    if (!outputGainsPrimed_) {
        headroom_ = headroomTarget_;
        rebuildChannelMute(/*snap=*/true);
        // ...nor fade Deep bass in at start-up.
        deepBassStrength_ = p_.deepBassEnabled ? p_.deepBassStrength : 0.f;
        deepBassMaxDb_ = p_.deepBassMaxDb;
        retuneDeepBass();
        // ...nor the DC blocker or the EQ.
        snapMixes();
        outputGainsPrimed_ = true;
    }
}

bool NativeBmwDspProcessor::configurePeq(bool enabled, float preampDb, const double* bands,
                                         std::size_t valueCount) {
    // Never ownership_: see the threading comment in NativeBmwDspProcessor.h.
    std::lock_guard<std::mutex> lock(configMutex_);
    if (!parsePeq(enabled, preampDb, bands, valueCount, configSampleRate_.load(std::memory_order_relaxed),
                  peqHandoff_.back())) {
        return false;
    }
    peqHandoff_.publish();
    rawPeq_.valid = true;
    rawPeq_.enabled = enabled;
    rawPeq_.preampDb = preampDb;
    rawPeq_.bands.assign(bands, bands + (bands ? valueCount : 0));
    return true;
}
bool NativeBmwDspProcessor::parsePeq(bool enabled, float preampDb, const double* v, std::size_t n,
                                     float sampleRate, ParsedPeq& out, bool dropUnbuildable) {
    if (!std::isfinite(preampDb) || preampDb < -30 || preampDb > 12) {
        return false;
    }
    if (n % 5 || n / 5 > 16 || (n && v == nullptr)) {
        return false;
    }
    PeqBank& b = out.bank;
    b = PeqBank{};
    b.rawBandCount = n / 5;
    for (std::size_t i = 0; i < n; i += 5) {
        // v[i+3]/v[i+4] (type, channel) are cast to int below; casting a value outside int's
        // representable range (including NaN/Infinity, but also a finite-but-huge double from
        // the raw JNI array) is UB ([conv.fpint]), so both have to be ruled out before either
        // cast runs, not deferred to makePeq()'s own isfinite checks (which only cover
        // f/gainDb/Q) or to the type/channel range checks below the casts.
        constexpr double kIntMin = static_cast<double>(std::numeric_limits<int>::min()),
                         kIntMax = static_cast<double>(std::numeric_limits<int>::max());
        if (!std::isfinite(v[i + 3]) || !std::isfinite(v[i + 4]) || v[i + 3] < kIntMin ||
            v[i + 3] > kIntMax || v[i + 4] < kIntMin || v[i + 4] > kIntMax) {
            return false;
        }
        int type = static_cast<int>(v[i + 3]);
        int ch = static_cast<int>(v[i + 4]);
        if (ch < 0 || ch > 2) {
            return false;
        }
        Biquad q;
        if (!NativeBmwDsp::makePeq(q, v[i], v[i + 1], v[i + 2], type, sampleRate)) {
            if (dropUnbuildable) {
                continue;
            }
            return false;
        }
        if (NativeBmwDsp::peqBandSkipped(type, v[i + 1])) {
            continue;
        }
        const PeqBank::BandKey key{static_cast<int>(i / 5), type, v[i], v[i + 1], v[i + 2]};
        if (ch != 2) {
            b.append(PeqBank::kLeftLane, q, key);
        }
        if (ch != 1) {
            b.append(PeqBank::kRightLane, q, key);
        }
    }
    out.values.fill(0);
    if (n > 0) {
        std::copy_n(v, n, out.values.begin());
    }
    out.count = n;
    out.enabled = enabled;
    out.preampDb = preampDb;
    out.sampleRate = sampleRate;
    return true;
}
void NativeBmwDspProcessor::installPeq(ParsedPeq& peq) {
    ParsedPeq* update = &peq;
    if (peq.sampleRate != sampleRate_) {
        // Built at a rate that has changed since: rebuild it at the one now running. It was
        // accepted (and acknowledged) already, so a band the new rate can't hold is left out
        // rather than dropping the whole update. Can't fail: everything else was validated.
        if (&peq == &peqScratch_ ||
            !parsePeq(peq.enabled, peq.preampDb, peq.values.data(), peq.count, sampleRate_, peqScratch_,
                      /*dropUnbuildable=*/true)) {
            return;
        }
        update = &peqScratch_;
    }
    // An edit retunes the running bank: each surviving band carries its filter state over, so
    // dragging a band doesn't drop every band's memory at once (a click per drag event, worst on
    // bass). The bank doesn't run while the PEQ is off, so switching it back on starts clean.
    if (update->enabled && peqEnabled_) {
        update->bank.inheritState(inputPeq_);
    }
    inputPeq_ = update->bank;
    inputPeqValues_ = update->values;
    inputPeqValueCount_ = update->count;
    peqEnabled_ = update->enabled;
    peqPreampDb_ = update->preampDb;
    peqPreamp_ = dbToLin(update->preampDb);
    // The first PEQ lands at once, rather than fading in at start-up.
    if (!peqPrimed_) {
        updateMixTargets();
        preEqMix_ = preEqTarget_;
        peqPrimed_ = true;
    }
}
void NativeBmwDspProcessor::rebuildPeqLocked() {
    // The saved values were accepted once already; a band that can't be built at the new rate
    // is left out rather than dropping the whole PEQ.
    if (parsePeq(peqEnabled_, peqPreampDb_, inputPeqValues_.data(), inputPeqValueCount_, sampleRate_,
                 peqScratch_, /*dropUnbuildable=*/true)) {
        installPeq(peqScratch_);
    }
}
void NativeBmwDspProcessor::installPending() {
    bool installed = false;
    if (ParsedConfig* config = configHandoff_.take()) {
        installConfig(*config);
        installed = true;
    }
    if (ParsedPeq* peq = peqHandoff_.take()) {
        installPeq(*peq);
        installed = true;
    }
    if (installed) {
        updateMixTargets();
        publishStatus();
    }
}

// ---- Rebuilds: derived state from p_ / outputConfigs_ / sampleRate_ ----------------------------
void NativeBmwDspProcessor::rebuildGains() {
    headroomTarget_ = dbToLin(p_.headroom);
    postGainL_ = dbToLin(p_.postGainL);
    postGainR_ = dbToLin(p_.postGainR);
}
void NativeBmwDspProcessor::retuneDeepBass() {
    auto cutDb = [](float gain) { return -20.f * std::log10(std::max(gain, 1e-6f)); };
    const float cut = std::min(cutDb(masterGain_), cutDb(masterGainTarget_));
    deepBass_.rebuild(-cut, deepBassStrength_, deepBassMaxDb_, sampleRate_);
}
void NativeBmwDspProcessor::rebuildChannelMute(bool snap) {
    if (snap) {
        channelGainL_ = p_.channelMute == 1 ? 0.f : 1.f;
        channelGainR_ = p_.channelMute == 2 ? 0.f : 1.f;
    }
    // Not snapped, the ramps in processOutputStages() head for the new targets on their own.
}
void NativeBmwDspProcessor::applyDirty(uint32_t d) {
    if (d & DirtyGains) {
        rebuildGains();
    }
    if (d & DirtyTilt) {
        tilt_.rebuild(p_.tiltAmount, p_.tiltFreq, sampleRate_);
    }
    if (d & DirtyTiltResume) {
        tilt_.clear();
    }
    if (d & DirtyChannelMute) {
        rebuildChannelMute();
    }
    if (d & DirtyMeasGen) {
        NativeBmwDsp::configureMeasurementGenerator(measGen_, p_, sampleRate_);
    }
    if (d & DirtyMbc) {
        mbc_.rebuild(p_.mbcXo, p_.mbcMix, p_.mbcBand, sampleRate_);
    }
    if (d & DirtyMbcTiming) {
        mbc_.rebuildTiming(p_.mbcMix, p_.mbcBand, sampleRate_);
    }
    if (d & DirtyMbcState) {
        mbc_.resetState();
    }
    if (d & DirtyMbcEnable) {
        mbc_.snapMix();  // after rebuildTiming(), so it snaps to the new Mix
    }
    if (d & DirtyLimiter) {
        limiter_.rebuild(sampleRate_, p_.limiterThreshDb);
    }
    if (d & DirtyDeepBass) {
        retuneDeepBass();
    }
    if (d & DirtyDeepBassResume) {
        deepBass_.clear();
    }
    if (d & DirtyVirtual) {
        virtual_.rebuild(p_.virtualStage, sampleRate_, (d & DirtyVirtualState) != 0);
    }
    if ((d & DirtyVirtualState) && !p_.virtualStage.enabled) {
        virtual_.zeroMeter();
    }
}

void NativeBmwDspProcessor::rebuildAll() {
    dcR_ = NativeBmwDsp::DcBlocker::coefficient(sampleRate_);
    rebuildGains();
    headroom_ = headroomTarget_;  // a full rebuild applies it at once, no ramp
    tilt_.rebuild(p_.tiltAmount, p_.tiltFreq, sampleRate_);
    tilt_.clear();
    retuneDeepBass();
    deepBass_.clear();
    snapMixes();
    detector_.rebuild(sampleRate_);
    limiter_.rebuild(sampleRate_, p_.limiterThreshDb);
    mbc_.rebuild(p_.mbcXo, p_.mbcMix, p_.mbcBand, sampleRate_);
    rebuildChannelMute(/*snap=*/true);
    NativeBmwDsp::configureMeasurementGenerator(measGen_, p_, sampleRate_);
    virtual_.rebuild(p_.virtualStage, sampleRate_, true);
    inputDcL_.clear();
    inputDcR_.clear();
    limiter_.clear();
    mbc_.resetState();
    mbc_.snapMix();
    // A full rebuild starts every filter clean; the PEQ rebuild below would otherwise carry the
    // bank's state over (see installPeq).
    inputPeq_.clear();

    // Runs from the constructor or a sample-rate change (by the owner).
    rebuildPeqLocked();
}
