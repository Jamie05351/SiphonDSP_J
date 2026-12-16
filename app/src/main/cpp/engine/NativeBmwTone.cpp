#include "NativeBmwTone.h"
#include <cmath>
#include <algorithm>
#include "NativeBmwDspMath.h"

namespace NativeBmwDsp {

void Tilt::rebuild(float amountDb, float freqHz, float sampleRate) {
    float g = amountDb * .75f;
    makeLowShelf(loL1_, freqHz, g, sampleRate);
    makeLowShelf(loL2_, freqHz, g, sampleRate);
    makeHighShelf(hiL1_, freqHz, -g, sampleRate);
    makeHighShelf(hiL2_, freqHz, -g, sampleRate);
    makeLowShelf(loR1_, freqHz, g, sampleRate);
    makeLowShelf(loR2_, freqHz, g, sampleRate);
    makeHighShelf(hiR1_, freqHz, -g, sampleRate);
    makeHighShelf(hiR2_, freqHz, -g, sampleRate);
}
void DeepBass::curve(float volumeDb, float strength, float maxDb, float& centreHz, float& gainDb) {
    const float cut = std::max(0.f, -volumeDb);
    const float glide = std::min(cut, kGlideCutDb) / kGlideCutDb;
    centreHz = kFullVolumeHz * std::pow(kQuietHz / kFullVolumeHz, glide);
    gainDb = std::min(clampf(maxDb, kMinMaxDb, kMaxMaxDb), kPerDb * cut) * clampf(strength, 0.f, 1.f);
}
void DeepBass::rebuild(float volumeDb, float strength, float maxDb, float sampleRate) {
    float centreHz, gainDb;
    curve(volumeDb, strength, maxDb, centreHz, gainDb);
    // Always buildable: 32..50 Hz, 0..15 dB, Q 0.8 (makePeq only refuses out-of-range input).
    makePeq(bellL_, centreHz, gainDb, kQ, /*bell*/ 0, sampleRate);
    makePeq(bellR_, centreHz, gainDb, kQ, /*bell*/ 0, sampleRate);
}
void DeepBass::clear() {
    bellL_.clear();
    bellR_.clear();
}
void DeepBass::process(float& l, float& r) {
    Biquad::runPair(bellL_, bellR_, l, r);
}
void Tilt::clear() {
    for (Biquad* b : {&loL1_, &loL2_, &hiL1_, &hiL2_, &loR1_, &loR2_, &hiR1_, &hiR2_}) {
        b->clear();
    }
}
void Tilt::processBlock(float* left, float* right, std::size_t frames) {
    Biquad* chainL[] = {&loL1_, &loL2_, &hiL1_, &hiL2_};
    Biquad* chainR[] = {&loR1_, &loR2_, &hiR1_, &hiR2_};
    runBiquadPairChainBlock(chainL, chainR, 4, left, right, frames);
}
void Tilt::process(float& l, float& r) {
    // Same Lo1 -> Lo2 -> Hi1 -> Hi2 order per channel, L/R as NEON pairs.
    Biquad::runPair(loL1_, loR1_, l, r);
    Biquad::runPair(loL2_, loR2_, l, r);
    Biquad::runPair(hiL1_, hiR1_, l, r);
    Biquad::runPair(hiL2_, hiR2_, l, r);
}

}  // namespace NativeBmwDsp
