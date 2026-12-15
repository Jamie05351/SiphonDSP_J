#ifndef SIPHONDSP_NATIVE_BMW_DSP_PARAMS_H
#define SIPHONDSP_NATIVE_BMW_DSP_PARAMS_H

// The processor's parsed scalar config (everything configure() reads that isn't per-output).

#include <cstdint>

#include "NativeBmwDynamics.h"
#include "NativeBmwVirtual.h"

namespace NativeBmwDsp {

struct Params {
    bool enabled = true, tilt = true;
    int channelMute = 0;
    float headroom = -6, postGainL = 0, postGainR = 0;
    // v[310..311]: measurement neutral and the stages kept running under it (kStage* bits).
    // Neutral is applied to a copy of the config before parsing (see neutralConfig()), so the
    // fields above already hold the effective, neutralised values; these three cover the stages
    // that are not config slots.
    bool measurementNeutral = false;
    std::uint32_t neutralAllow = 0;
    bool preEqOn = true, dcBlockerOn = true;
    // v[292..293]: master volume -- the DSP as the car's volume control. Applied last, after
    // the limiter, ramped so a step never clicks.
    float masterVolumeDb = 0.f;
    bool masterMute = false;
    // Deep bass (v[294..295], v[312]): on/off, strength 0..1 (v[295] is percent) and the boost
    // cap, dB.
    bool deepBassEnabled = false;
    float deepBassStrength = 1.f;
    float deepBassMaxDb = 12.f;
    // Convolver (v[307..308]): on/off (off is a crossfaded bypass) and the IR gain trim, dB.
    bool convolverEnabled = false;
    float convolverGainDb = 0.f;
    float tiltAmount = 3, tiltFreq = 550;
    // v[315]: swap L and R at the output (on by default: the car's aux cable is wired reversed).
    // Off for a straight connection, e.g. USB into the DTX480E. See processBackStages().
    bool outputSwap = true;
    // Measurement signal generator (v[192..199]). 0 = off; nonzero replaces the real input
    // entirely, upstream of the capture tap -- see applyMeasurementGenerator()
    // (NativeBmwMeasurement.h). Ships off.
    int measGenType = 0;
    float measGenSweepStartHz = 20, measGenSweepEndHz = 20000, measGenSweepDurationS = 10,
          measGenSweepLevelDb = -12;
    float measGenPinkPeriodS = 2, measGenPinkLevelDb = -12;
    // v[199..204]: only meaningful while measGenType == 1. Wraps the sweep in REW's Acoustic
    // Timing Reference cycle (Mid sweep, Low sweep, Mid sweep, bracketed by timing chirps)
    // instead of the bare continuously-looping single sweep -- see
    // NativeBmwMeasurementGenerator::configureTimingRef()/nextTimingRefSample().
    bool measGenTimingRefEnabled = false;
    bool measGenTimingRefSplitChannels = false;
    float measGenTimingRefMidStartHz = 100, measGenTimingRefMidEndHz = 20000;
    float measGenTimingRefLowStartHz = 20, measGenTimingRefLowEndHz = 400;
    // Multiband compressor (v[144..180]). Ships disabled.
    bool mbcEnabled = false;
    float mbcMix = 1.f;  // 0..1 dry/wet (v[145] is percent)
    float mbcXo[3] = {80.f, 500.f, 4000.f};
    MbcBands mbcBand;
    // Master brick-wall limiter on the summed output. enabled == false is a true bypass
    // (MasterLimiter::process is not called); the threshold defaults to -1 dBFS, the fixed
    // ceiling this stage always used before it was made adjustable.
    bool limiterEnabled = true;
    float limiterThreshDb = -1.f;
    // Virtual-source stage (v[266..286]): the virtual centre and its per-side feeds, run between
    // the MBC and tilt. Ships disabled; see docs/NATIVE_BMW_VIRTUAL_CHANNELS.md.
    VirtualConfig virtualStage;
};

}  // namespace NativeBmwDsp

#endif
