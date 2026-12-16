#ifndef SIPHONDSP_NATIVE_BMW_TONE_H
#define SIPHONDSP_NATIVE_BMW_TONE_H

// The stereo tone stages: the output-bus tilt EQ and Deep bass.

#include <cstddef>
#include "NativeBmwFilters.h"

namespace NativeBmwDsp {

// Deep bass: a volume-dependent bass boost. As the master volume drops below full, one broad bell
// lifts the lowest octave the ear loses first at low level, and slides deeper as it grows: 0 dB at
// 50 Hz at full volume, +0.3 dB per dB of cut, the centre gliding down to 32 Hz at a 40 dB cut.
// The gain is capped at the Max boost setting and scaled by Strength; the frequency follows the
// volume alone. The lift is always smaller than the cut itself -- it runs after the master volume,
// so it can never push the output above what full volume would produce.
class DeepBass {
public:
    static constexpr float kFullVolumeHz = 50.f, kQuietHz = 32.f;
    static constexpr float kGlideCutDb = 40.f;  // the cut at which the centre reaches kQuietHz
    static constexpr float kPerDb = 0.3f;       // dB of boost per dB of volume cut
    static constexpr float kQ = 0.8f;
    static constexpr float kMinMaxDb = 3.f, kMaxMaxDb = 15.f;
    // The bell for a given volume (dB, <= 0), strength (0..1) and cap (dB): centre Hz and gain dB.
    static void curve(float volumeDb, float strength, float maxDb, float& centreHz, float& gainDb);
    // Retunes the bell for this volume/strength/cap, keeping its state.
    void rebuild(float volumeDb, float strength, float maxDb, float sampleRate);
    void clear();
    void process(float& left, float& right);

private:
    Biquad bellL_, bellR_;
};

// Output-bus tilt EQ: two low shelves (+g) and two high shelves (-g) per channel at one corner.
class Tilt {
public:
    // Retunes the shelves, keeping their state (see Biquad::retune).
    void rebuild(float amountDb, float freqHz, float sampleRate);
    void clear();
    void process(float& left, float& right);
    // process() over a block in place, bit-identical, as one skewed chain (runBiquadPairChainBlock()).
    void processBlock(float* left, float* right, std::size_t frames);

private:
    Biquad loL1_, loL2_, hiL1_, hiL2_;
    Biquad loR1_, loR2_, hiR1_, hiR2_;
};

}  // namespace NativeBmwDsp

#endif
