#ifndef SIPHONDSP_NATIVE_BMW_DSP_PROCESSOR_H
#define SIPHONDSP_NATIVE_BMW_DSP_PROCESSOR_H

#include <array>
#include <atomic>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <mutex>
#include <thread>
#include <memory>
#include <string>
#include <vector>
#include "NativeBmwCompare.h"
#include "NativeBmwConvolver.h"
#include "NativeBmwCrossovers.h"
#include "NativeBmwDelayGain.h"
#include "NativeBmwDspParams.h"
#include "NativeBmwDynamics.h"
#include "NativeBmwFilters.h"
#include "NativeBmwHandoff.h"
#include "NativeBmwMeasurement.h"
#include "NativeBmwMeasurementGenerator.h"
#include "NativeBmwProfiler.h"
#include "NativeBmwRouting.h"

// Thin orchestrator over the NativeBmwDsp modules: parses/validates config (configure(),
// configurePeq() -- NativeBmwDspProcessorConfig.cpp), rebuilds only what changed (applyDirty()),
// and wires the per-frame signal path (processFrame()). The DSP itself lives in the modules:
//   NativeBmwFilters      Biquad, stereo PEQ bank, coefficient builders
//   NativeBmwCrossovers   per-output crossover chains, all-pass sections, tilt
//   NativeBmwDynamics     per-output compressor, master + bus limiters, multiband compressor
//   NativeBmwDelayGain    delay lines, DC-blocking input stage
//   NativeBmwMeasurement  measurement-mute bus, signal generator hookup, capture
//   NativeBmwConvolver    the stereo FIR convolver, after the band sum, ahead of the limiter
//   NativeBmwDspMath      shared pure math (ftz, clamps, dB, SVF step, NEON helpers)

class NativeBmwDspProcessor {
public:
    // The flat config's layout -- every slot, its default, and whether configure() reads it -- is
    // generated from app/src/main/schema/native_bmw_dsp.schema into NativeBmwDspSchema.h (with the
    // Kotlin side and docs/NATIVE_BMW_DSP_SCHEMA.md). kConfigSize is pinned to it by a static_assert
    // there. Slots are append-only: saves are stored by index.
    enum : std::size_t { kLegacyConfigSize = 86, kConfigSize = 315 };
    enum : std::size_t {
        kMaxPeqSectionsPerChannel = NativeBmwDsp::kMaxPeqSectionsPerChannel,
        kPeqBandWidth = NativeBmwDsp::kPeqBandWidth,
    };
    enum : unsigned { kDelayLineCapacity = NativeBmwDsp::kDelayLineCapacity };
    // Multi-millisecond delay ring size and range, used by the virtual-centre feeds.
    enum : unsigned { kStageDelayCapacity = NativeBmwDsp::kStageDelayCapacity };
    static constexpr float kStageDelayMaxMs = 10.f;
    // kRoutingBase is the one literal anchor here (the first slot after the earlier scalar
    // fields, index 46) -- kAllPassBase/kOutputSchemaMarkerIndex/kOutputConfigBase are all
    // derived from it and the (retired) routing/all-pass block sizes, rather than being independent
    // literals that would silently misalign with configure()'s actual v[] reads (and with
    // NativeBmwDspSchema.h's own copies of these same offsets) if kLegacyOutputCount/kInputCount/
    // kAllPassSectionsPerOutput ever changed without every bare-literal copy being updated too.
    //
    // Deliberately derived from NativeBmwRouting::kLegacyOutputCount (4), NOT kOutputCount (6):
    // these four offsets are the persisted-schema layout every existing saved config already
    // relies on. If they were derived from kOutputCount instead, adding the High band would
    // silently shift every index from 87 onward (the whole 139->205 tail: measurement-mute,
    // MBC, bus limiters, master limiter, measurement generator) and corrupt every existing
    // user's save on their next launch. High's own persisted block lives in the schema's tail
    // (appended after index 204) instead of growing this block in place. See
    // docs/NATIVE_BMW_3WAY_OUTPUT_CROSSOVER.md.
    enum : std::size_t {
        kRoutingBase = 46,
        kRoutingValueCount = NativeBmwRouting::kLegacyOutputCount * NativeBmwRouting::kInputCount,
        kAllPassBase = kRoutingBase + kRoutingValueCount,
        kAllPassValueWidth = 4,
        kAllPassValueCount = NativeBmwRouting::kLegacyOutputCount *
                             NativeBmwRouting::kAllPassSectionsPerOutput * kAllPassValueWidth,
        kOutputSchemaMarkerIndex = kAllPassBase + kAllPassValueCount,
        kOutputConfigBase = kOutputSchemaMarkerIndex + 1,
        kOutputConfigWidth = 13,
    };
    // Capture buffers hold this many seconds at whatever sampleRate_ is current when
    // startCapture() (re)allocates them -- fixed duration, not a wraparound ring: capture
    // auto-stops once full rather than overwriting the start of a long take.
    static constexpr float kCaptureMaxSeconds = 30.f;

    struct CaptureExportResult {
        float peakInDb = -100.f;
        float peakOutDb = -100.f;
        float nullTestRmsDb = -100.f;
    };

    // Owns a stopped take independently of the processor. Export needs no audio
    // lock and remains safe after a new capture starts or the engine is closed.
    struct CaptureSnapshot {
        std::vector<float> rawInL, rawInR, outL, outR;
        std::size_t frames = 0;
        float sampleRate = 48000.f;
        bool exportWav(const char* rawInPath, const char* outPath,
                       CaptureExportResult& result) const;
    };

    // Threading. The running DSP state belongs to whoever holds ownership_: the audio thread for
    // the length of each process() buffer, which it claims and releases with one atomic each and
    // never waits for while audio is flowing. No call here takes a lock on the audio thread.
    //
    // configure() and configurePeq() (config thread) validate and build their update on the
    // calling thread and hand it over through a lock-free triple buffer (configHandoff_ /
    // peqHandoff_); the owner installs it at the start of its next buffer. Nothing installed runs
    // allocating work on the audio thread: the measurement generator, the one stage whose rebuild
    // allocates, is built with the update and swapped in (see ParsedConfig::generator).
    //
    // setSampleRate(), the truth snapshot and the capture calls are control requests: one at a
    // time (controlMutex_), each posted to the audio thread, which serves it at the start of its
    // next buffer -- an O(1) swap, a flag or a fill of a buffer the caller reserved -- while the
    // caller waits. While no audio is flowing (no buffer for kAudioIdleNs, or the call is on the
    // thread that ran the last buffer) the caller claims ownership itself and serves the request
    // on its own thread. Only then can a buffer that starts at that moment wait for it: a stream
    // resuming, never one in progress. A sample-rate change is the exception: it rebuilds
    // everything (and allocates), so the caller always serves it itself, between buffers. The
    // pipeline changes rate before audio flows; were a live stream to change rate, its next
    // buffer would wait out the rebuild, as it would have for the old lock.
    NativeBmwDspProcessor();
    ~NativeBmwDspProcessor();
    void setSampleRate(float sampleRate);
    bool configure(const float* values, std::size_t count);
    bool configurePeq(bool enabled, float preampDb, const double* fullBands,
                      std::size_t fullValueCount, const double* lowBands, std::size_t lowValueCount,
                      const double* midBands, std::size_t midValueCount, const double* highBands,
                      std::size_t highValueCount);
    // Processes one interleaved stereo buffer of `sampleCount` samples in place. Allocation-free.
    const int16_t* process(const int16_t* samples, std::size_t sampleCount);
    const int32_t* process(const int32_t* samples, std::size_t sampleCount);
    const float* process(const float* samples, std::size_t sampleCount);
    // Any thread, lock-free: a stream is (re)starting. The next processed buffer starts the whole
    // chain from silence -- every filter, delay, limiter and convolver history cleared; settings,
    // coefficients and the IR kept -- and fades the output in from silence over kFadeInSeconds,
    // so the first audio of a stream never arrives as a step. Except while measuring (measurement
    // neutral, or the measurement generator on): then no fade, and from there the output is
    // exactly what a freshly started engine plays, so a sweep played into the stream is untouched.
    // Without the reset a resumed stream carries on from whatever state the last one left behind.
    void notifyStreamStart() { streamStartPending_.fetch_or(kStartPending, std::memory_order_release); }
    // As notifyStreamStart(), but never faded whatever the settings: for the engine's own
    // measurements (the self-test's impulse responses), which must see the chain untouched.
    void notifyStreamStartUnfaded() {
        streamStartPending_.fetch_or(kStartPending | kStartUnfaded, std::memory_order_release);
    }

    // The output guard after the limiter (see processChunk()). Per sample, ahead of the clamp to
    // +-1: a NaN/Inf, or a finite sample beyond kFaultLevel (+36 dBFS: no setting gets there,
    // only a stage whose state has run away), is a fault -- the rest of that chunk is silenced,
    // the whole chain cleared as for a stream start, and the output faded back in. Without the
    // reset a runaway stage would play on as full-scale noise through the clamp.
    static constexpr float kFaultLevel = 64.f;
    static constexpr float kFadeInSeconds = 0.05f;
    // Ahead of an IR's fade-in while audio is playing, so the dip doesn't click.
    static constexpr float kFadeOutSeconds = 0.005f;
    struct GuardCounters {
        std::int64_t nonFiniteFaults = 0;  // faults caused by a NaN/Inf sample
        std::int64_t overRangeFaults = 0;  // faults caused by a sample beyond kFaultLevel
        std::int64_t clippedSamples = 0;   // finite samples the clamp to +-1 cut
        std::int64_t streamStarts = 0;     // notifyStreamStart() resets served
        std::int64_t fadeIns = 0;          // fade-ins started (stream start, guard fault, IR load)
    };
    // Lock-free (relaxed atomics written by the audio thread).
    GuardCounters guardCounters() const;

    // Per-stage timing for Native DSP Truth (NativeBmwProfiler.h). Any thread: switches it on or
    // off from the next buffer (on starts the counts from zero). read: StageProfiler::kSize
    // values, lock-free.
    void setStageProfiling(bool on) { profiler_.request(on); }
    void readStageProfile(double* values, std::size_t count) const { profiler_.read(values, count); }

    // 12 floats: 4 MBC bands x [inputDb, outputDb, gainReductionDb]. All-idle (-60/-60/0)
    // while the multiband compressor is disabled. Lock-free: reads atomics published by
    // MultibandCompressor::process().
    void readMbcMeter(float* values, std::size_t count) const;
    // 3 floats: [lowBusGrDb, midBusGrDb, highBusGrDb] -- gain reduction of the per-bus
    // brick-wall limiters.
    // 0 for a bus whose limiter is disabled. Lock-free; published by BusLimiter::process().
    void readBusLimiterMeter(float* values, std::size_t count) const;
    // 1 float: gain reduction (dB, >= 0) of the master brick-wall limiter on the summed output.
    // 0 while the limiter is bypassed. Lock-free; published by MasterLimiter::process().
    void readMasterLimiterMeter(float* values, std::size_t count) const;
    // 2 floats: [centreWeight 0..1, centreRmsDb] of the virtual centre. Idle [0, -60] while the
    // virtual stage is disabled. Lock-free; published by VirtualSourceStage::process().
    void readVirtualMeter(float* values, std::size_t count) const;

    // The level-matched A/B bypass (NativeBmwCompare.h). Any thread, lock-free: on plays the
    // untuned input at the tuned chain's loudness, through the master limiter and master volume;
    // held off while measuring. Not saved: a new engine starts with it off.
    void setCompareBypass(bool on) { compare_.setRequested(on); }
    // CompareStage::kMeterSize floats: [requested, engaged, mix, matchDb, matchValid]. Lock-free.
    void readCompareMeter(float* values, std::size_t count) const { compare_.read(values, count); }

    // Read-only whole-state snapshot for the native-truth debug screen (proves what this
    // processor is actually running, as opposed to what Kotlin/UI last requested). A control
    // request: the owner installs any pending update first and fills a buffer this call reserved
    // beforehand, so it reports every accepted configure()/configurePeq(), the crossover and PEQ
    // data returned together represent one consistent instant, and the audio thread allocates
    // nothing to produce it.
    //
    // Every value is a double. Layout:
    //   [0] sampleRate
    //   [1] peqEnabled (0/1)                  [2] peqPreampDb
    //   then 6 fixed-width (kTruthOutputWidth doubles) output blocks, in OutputId order
    //   (LowLeft, LowRight, MidLeft, MidRight, HighLeft, HighRight):
    //     crossoverFreqHz, crossoverType (OutputConfig::CrossoverType ordinal), subsonicEnabled
    //     (0/1; Mid/High outputs are always 0 -- subsonic only ever applies to Low, see
    //     processLowCrossover/processMidCrossover/processHighCrossover), subsonicFreqHz, muted,
    //     polarityInverted, gainDb (from the runtime gain actually multiplied in, i.e. what's
    //     really applied, not replayed from a config field), delayMs,
    //     stage1: topology (Biquad::Topology ordinal), a1, a2, a3, m0, m1, m2, opA
    //     stage2: same 8 fields
    //     stage3: same 8 fields (Mid's optional upper-corner LPF; identity/inert for Low/High,
    //             which never touch crossover3/4 -- reported truthfully either way, same
    //             "actual installed state, not requested" contract as everything else here)
    //     stage4: same 8 fields
    //   then 4 variable-length PEQ bank blocks, in order Full, Low, Mid, High:
    //     rawBandCount, leftActiveCount, rightActiveCount (the last two are PeqBank::leftCount/
    //     rightCount -- the actual number of Biquads process() runs for that bank/channel),
    //     then rawBandCount * [freqHz, gainDb, q, type, channel, active (0/1)]. "active" mirrors
    //     parsePeq()'s build() skip (peqBandSkipped()) -- a band this processor discarded
    //     as a no-op is reported as inactive even though its raw values are still shown.
    //   then the engine status block: kEngineStatusSize doubles, laid out as readEngineStatus().
    //   (A crossover auto-pair block used to follow; it went with the retired auto-pair.)
    enum : std::size_t { kTruthOutputWidth = 40 };
    std::vector<double> captureTruthSnapshot();

    // Measurement neutral, as configure() applies it: in (a full kConfigSize config) copied to
    // out with every neutralised stage's slots set to their bypass values. The stages are
    // nbschema::kStage* bits 0 .. kStageNeutralCount - 1; those set in in[kNeutralAllow] are left
    // as configured. PreEq, BandEq and DcBlocker aren't config slots (parseConfig() handles them).
    static void applyMeasurementNeutral(const float* in, float* out);

    // What the engine is actually running, from its installed state (never from what was
    // requested): lock-free, any thread. kEngineStatusSize floats:
    //   [0] 1 (valid)            [1] active stages (nbschema::kStage* bits, as an exact integer)
    //   [2] measurement neutral  [3] neutral allow mask
    //   [4] crossover: 0 bypassed (one full-range path), 2 = 2-way, 3 = 3-way
    //   [5] tilt dB              [6] master limiter threshold dBFS
    //   [7] MBC bands compressing (0 while the MBC is off)
    //   [8] outputs with an all-pass section running
    //   [9] master volume dB     [10] master mute     [11] headroom dB    [12] sample rate
    //   [13] config revision: bumped by every install, so a reader can tell it caught up
    enum : std::size_t { kEngineStatusSize = 14 };
    void readEngineStatus(float* values, std::size_t count) const;
    // Whether a config or PEQ handed over by configure()/configurePeq() is still waiting for the
    // owner to install it (no audio buffer since): the engine status then predates it. Lock-free.
    bool configPending() const { return configHandoff_.pending() || peqHandoff_.pending(); }

    // Everything needed to rebuild this processor offline for the self-test: the last accepted
    // config and PEQ as sent, the stream rate, and the running IR at that rate (null for none).
    struct SelfTestSource {
        std::vector<float> config;
        bool peqValid = false, peqEnabled = false;
        float peqPreampDb = 0.f;
        std::array<std::vector<double>, 4> peqBanks;
        float sampleRate = 48000.f;
        std::shared_ptr<const NativeBmwDsp::ConvolverIr> ir;
        std::array<std::shared_ptr<const NativeBmwDsp::ConvolverIr>, 3> bandIrs;
        int convolverMode = 0;
    };
    bool selfTestSource(SelfTestSource& out);

    // Raw-input/final-output capture for the in-app measurement tool. Control requests:
    // startCapture() (re)allocates the capture buffers at the current sample rate on the calling
    // thread when their size changes, and the owner swaps them in; the retired buffers are freed
    // back on the calling thread too.
    void startCapture();
    void stopCapture();
    // Acquire-paired with CaptureRecorder::tapOut()'s release store: any caller that reads this (UI-thread
    // progress polling) is guaranteed to see every capture-buffer
    // write up to the returned count, not just an up-to-date index with possibly-stale/torn
    // sample data behind it on a weakly-ordered CPU (this app's target, ARM64).
    std::size_t captureFrameCount() const;
    // Stops capture and transfers its buffers out in O(1) (a control request).
    // The take is consumed; startCapture() allocates fresh buffers for the next take.
    std::unique_ptr<CaptureSnapshot> takeCaptureSnapshot();

    // ---- Convolver IR (see NativeBmwConvolver.h) ----
    // Control calls, one at a time (convolverMutex_), never on the audio thread. A load reads
    // the WAV, resamples it to the stream rate when the rates differ, builds the kernel and hands
    // it to the audio thread lock-free; the stage crossfades to it. The decoded source is kept so
    // a later sample-rate change rebuilds the kernel without reading the file again. The
    // enable/bypass and gain are ordinary config slots (v[307..308]).
    struct ConvolverInfo {
        bool loaded = false;
        int channels = 0;
        double sourceRate = 0.0;
        std::size_t sourceFrames = 0;   // after trailing-silence trim, at sourceRate
        double streamRate = 0.0;
        std::size_t streamFrames = 0;   // what the kernel runs, at streamRate
        std::size_t partitions = 0;
        double peakGainDb = -200.0;     // the IR's loudest frequency, dB
        // The IR's bulk latency (its largest-magnitude sample) at streamRate; 0 when not running.
        std::size_t latencyFrames = 0;
        double latencyMs = 0.0;
        std::string error;              // why the last load / rebuild failed ("" when it didn't)
    };
    // False with a user-facing message in error; the previous IR (if any) keeps running.
    bool loadConvolverIr(const char* wavPath, std::string& error);
    bool loadConvolverIr(NativeBmwDsp::ConvolverIr ir, std::string& error);
    void clearConvolverIr();
    ConvolverInfo convolverInfo();
    // Correction-only FIRs in the existing Low/Mid/High branches (0/1/2). All three
    // must be loaded before mode 1 can be selected. Mode 0 is the legacy stereo FIR.
    bool loadBandConvolverIr(int band, const char* wavPath, std::string& error);
    bool loadBandConvolverIr(int band, NativeBmwDsp::ConvolverIr ir, std::string& error);
    void clearBandConvolverIr(int band);
    ConvolverInfo bandConvolverInfo(int band);
    bool setConvolverMode(int mode, std::string& error);
    int convolverMode() const { return requestedConvolverMode_.load(std::memory_order_acquire); }
    // The mode the audio actually runs: 0 while per-band is requested but the crossovers are
    // bypassed (or until a requested switch completes).
    int activeConvolverMode() const { return activeConvolverMode_.load(std::memory_order_acquire); }
    bool bandConvolverKernelActive(int band) const {
        return band >= 0 && band < 3 && bandConvolvers_[band].kernelActive();
    }
    // The running IR's complex response, for the app's graphs. generation is the convolver's
    // generation (bumped by every load, rebuild and clear), so the app refetches only when it
    // moves. left / right: re, im per frequency, the IR's bulk latency taken out (see
    // convolverIrResponse()); a mono IR's right is a copy of its left.
    struct ConvolverResponse {
        std::uint64_t generation = 0;
        double sampleRate = 0.0;
        std::size_t latencyFrames = 0;
        double peakGainDb = -200.0;
        std::vector<double> left, right;
    };
    std::uint64_t convolverGeneration();
    // What the response needs, taken under convolverMutex_ in O(1) (the taps are shared, not
    // copied): the app takes one under its engine-handle lock and evaluates it after letting go,
    // so the DTFT never holds up teardown or other control calls.
    struct ConvolverSnapshot {
        std::uint64_t generation = 0;
        std::shared_ptr<const NativeBmwDsp::ConvolverIr> ir;  // null with no IR running
        std::size_t latencyFrames = 0;
        double peakGainDb = -200.0;
    };
    ConvolverSnapshot convolverSnapshot();
    ConvolverSnapshot bandConvolverSnapshot(int band);
    // Evaluates a snapshot at freqs. Any thread but the audio thread (allocates; O(IR length x
    // count)); needs no processor. False when the snapshot holds no IR (out.generation still set).
    static bool convolverResponse(const ConvolverSnapshot& snapshot, const double* freqs,
                                  std::size_t count, ConvolverResponse& out);
    // convolverSnapshot() then convolverResponse(), for callers that hold nothing else.
    bool convolverResponse(const double* freqs, std::size_t count, ConvolverResponse& out);
    // Lock-free: a kernel is installed on the audio side (it lands at the next buffer).
    bool convolverKernelActive() const { return convolver_.kernelActive(); }

private:
    enum Dirty : uint32_t {
        DirtyNone = 0,
        DirtyGains = 1u << 0,
        DirtySubsonic = 1u << 1,
        DirtyLowXo = 1u << 2,
        DirtyMidXo = 1u << 3,
        DirtyDelays = 1u << 4,
        DirtyTilt = 1u << 5,
        DirtyTiltResume = 1u << 8,  // tilt switched on: clear the state it froze with when off
        DirtyPolarity = 1u << 9,
        DirtyMeasBus = 1u << 10,
        DirtyMbc = 1u << 11,  // crossover-tree coefficients (split freqs) -- keeps filter state
        DirtyMbcTiming = 1u << 12,  // attack/release/makeup/mix scalars only -- no filter touch
        DirtyMbcState = 1u << 13,   // reset detector cells + tree state (enable / stereo-link flip)
        DirtyBusLimiter = 1u << 14,
        DirtyLimiter = 1u << 16,  // master limiter ceiling scalar (threshold dB); enable read live
        DirtyMeasGen = 1u << 17,  // measurement generator type/params -- restarts the run
        DirtyHighXo = 1u << 18,
        DirtyHighResume = 1u << 19,  // High's chain runs again (highXoPass off): clear its state
        DirtyVirtual = 1u << 20,       // virtual-stage coefficients (keeps filter/delay state)
        DirtyVirtualState = 1u << 21,  // virtual stage switched on/off: clear its state + meter
        DirtyDeepBass = 1u << 24,   // volume or Deep bass settings changed: retune (keeps state)
        DirtyDeepBassResume = 1u << 25,  // Deep bass switched on: clear the state it froze with
        DirtyMbcEnable = 1u << 26,  // the MBC as a whole switched on/off: start at the set Mix
        DirtyMonoBass = 1u << 27,        // Mono Bass split frequency: retune (keeps state)
        DirtyMonoBassResume = 1u << 28,  // Mono Bass switched on from silent: clear its state
        DirtyAll = 0xffffffffu,
    };

    using Biquad = NativeBmwDsp::Biquad;
    // Host tests only (native-tests/concurrency_test.cpp): holds ownership like process().
    friend struct NativeBmwDspProcessorTestAccess;

    using PeqBank = NativeBmwDsp::PeqBank;
    using OutputConfig = NativeBmwDsp::OutputConfig;
    using OutputRuntime = NativeBmwDsp::OutputRuntime;
    using BusLimiter = NativeBmwDsp::BusLimiter;
    using Params = NativeBmwDsp::Params;

    Params p_;

    // The chain runs in chunks of up to kChunkFrames frames (see processChunk()): the input
    // stages frame by frame into one lane per output, each band's chain over the whole chunk, then
    // the output stages frame by frame. Same arithmetic in the same order per band as a
    // frame-by-frame loop, so bit-identical to it.
    enum : std::size_t { kChunkFrames = 64 };
    void processChunk(float* interleaved, std::size_t frames);
    // The chain, each stage over the whole chunk before the next (see processChunk()):
    // the input stages from chunkFullL_/R_ (left there as the full-range path), copied
    // into chunkLanes_; every band's sub-stages in place on chunkLanes_; the band sum (or the
    // full-range path), tilt, post gain, channel mute and measurement bus into chunkConvL_/R_;
    // then the master limiter, volume, Deep bass and the hardware swap in place there.
    void processInputStages(std::size_t frames);
    void processBandStages(std::size_t frames);
    void processOutputStages(std::size_t frames, bool bandsRun);
    void processBackStages(std::size_t frames);
    // Every band chain's running state (filters, all-pass, delays, band EQ, bus limiters), or
    // one band's.
    void clearBandState();
    void clearBandState(NativeBmwRouting::Band band);
    // Per band (Low, Mid, High): muted on both outputs, so its chain is skipped (see
    // processBandStages()).
    std::array<bool, 3> bandMuted_{};
    // Per-band mode running with no High IR (a 2-way set): High is held silent, since without its
    // IR it would play a whole IR latency ahead of Low and Mid. Audio thread.
    bool highUncorrected_ = false;
    // The float processing for one buffer.
    void processBlock(float* interleaved, std::size_t sampleCount);
    // Owner only, at the start of each processed buffer: serves notifyStreamStart().
    void beginBuffer();
    // Owner only, allocation-free: every stage's running history cleared (stream start or guard
    // fault), and every smoothed gain/mix snapped to its setting. Coefficients, settings and the
    // convolver kernel are kept.
    void clearChainState();
    // Owner only: restart the output fade-in -- from silence (fromSilence: the chain was just
    // cleared, nothing to fade down from), or down over kFadeOutSeconds first.
    void startFadeIn(bool fromSilence);
    // Output fade (see kFadeInSeconds): fadeGain_ multiplies the output ahead of the guard.
    float fadeGain_ = 1.f;
    bool fadeDown_ = false;
    float fadeInStep_ = 1.f / (kFadeInSeconds * 48000.f);
    float fadeOutStep_ = 1.f / (kFadeOutSeconds * 48000.f);
    // notifyStreamStart*() requests, served by beginBuffer(): kStartPending, plus kStartUnfaded
    // if any request since the last buffer asked for no fade.
    static constexpr std::uint8_t kStartPending = 1u, kStartUnfaded = 2u;
    std::atomic<std::uint8_t> streamStartPending_{0};
    // Per-stage timing (see NativeBmwProfiler.h); off unless requested.
    NativeBmwDsp::StageProfiler profiler_;
    struct GuardAtomics {
        std::atomic<std::int64_t> nonFiniteFaults{0}, overRangeFaults{0}, clippedSamples{0},
            streamStarts{0}, fadeIns{0};
    } guard_;
    static void bump(std::atomic<std::int64_t>& counter, std::int64_t by = 1) {
        counter.store(counter.load(std::memory_order_relaxed) + by, std::memory_order_relaxed);
    }
    // The integer formats: each chunk converted to float, processed and converted back.
    template <class Sample>
    void processInt(Sample* samples, std::size_t sampleCount, float scale);
    // processChunk()'s per-output lanes and the integer paths' float chunk. Fixed size: nothing
    // is allocated per buffer.
    std::array<std::array<float, kChunkFrames>, NativeBmwRouting::kOutputCount> chunkLanes_{};
    std::array<float, 2 * kChunkFrames> chunkInt_{};
    // Each chunk frame's raw input, for the capture's input/output pairs.
    std::array<float, 2 * kChunkFrames> chunkRawIn_{};
    // The chunk's logical L/R after processOutputStages(): the convolver's input and output, and
    // processBackStages()'s working buffer.
    static_assert(static_cast<std::size_t>(kChunkFrames) ==
                      static_cast<std::size_t>(NativeBmwDsp::kConvolverBlockFrames),
                  "the convolver stage takes at most one chunk per call");
    std::array<float, kChunkFrames> chunkConvL_{}, chunkConvR_{};
    // The chunk's stereo signal through the input stages, left as the full-range path ahead of
    // the band split (see processInputStages()).
    std::array<float, kChunkFrames> chunkFullL_{}, chunkFullR_{};
    // The chunk's first frame with a NaN/Inf ahead of the band split (kNoInputFault: none), set
    // by processInputStages() and handled as a fault by the output guard.
    static constexpr std::size_t kNoInputFault = static_cast<std::size_t>(-1);
    std::size_t inputFaultFrame_ = kNoInputFault;
    // A validated configure() update, built on the config thread: everything configure() reads
    // from v[], with the all-pass coefficients built at sampleRate.
    struct ParsedConfig {
        Params params;
        std::array<OutputConfig, NativeBmwRouting::kOutputCount> outputConfigs{};
        std::array<std::array<NativeBmwRouting::AllPassSection, NativeBmwRouting::kAllPassSectionsPerOutput>,
                   NativeBmwRouting::kOutputCount>
            allPass{};
        float sampleRate = 0.f;
        // A fresh measurement generator for exactly these settings, built on the config thread:
        // (re)building one allocates and, for pink noise, synthesises up to 10 s of samples --
        // never audio-thread work. Every published update carries one. generatorParams /
        // generatorSampleRate record what it was built for, so a parse into this slot reuses it
        // only when those match. installConfig() swaps it in when the settings changed
        // (generatorInstalled: the slot then holds the retired one, rebuilt on the next parse).
        std::unique_ptr<NativeBmwMeasurementGenerator> generator;
        Params generatorParams;
        float generatorSampleRate = 0.f;
        bool generatorInstalled = false;
    };
    // A validated configurePeq() update: the four banks built at sampleRate (clean state) and
    // the raw band values they came from. Bank order: Full, Low, Mid, High.
    struct ParsedPeq {
        bool enabled = false;
        float preampDb = 0.f;
        std::array<PeqBank, 4> banks{};
        std::array<std::array<double, kMaxPeqSectionsPerChannel * kPeqBandWidth>, 4> values{};
        std::array<std::size_t, 4> counts{};
        float sampleRate = 0.f;
    };
    // Config thread (configMutex_): parses and validates v[] into out, starting from the last
    // accepted update (configShadow_). Touches no audio state. False rejects the whole update.
    bool parseConfig(const float* v, ParsedConfig& out) const;
    // Pure: validates and builds a PEQ update at sampleRate. False rejects it.
    // dropUnbuildable is for values already accepted at another rate (a sample-rate change):
    // a band that can't be built at the new one -- its frequency at or above the new Nyquist --
    // is left out instead of rejecting the whole update, as an invalid all-pass section degrades
    // to identity rather than failing configure().
    static bool parsePeq(bool enabled, float preampDb, const double* fullBands,
                         std::size_t fullValueCount, const double* lowBands,
                         std::size_t lowValueCount, const double* midBands,
                         std::size_t midValueCount, const double* highBands,
                         std::size_t highValueCount, float sampleRate, ParsedPeq& out,
                         bool dropUnbuildable = false);
    // Owner only: install an update, diffing it against the running state.
    void installConfig(ParsedConfig& config);
    void installPeq(ParsedPeq& peq);
    // Owner only: install whatever configure()/configurePeq() handed over since last time.
    void installPending();
    // Owner only: rebuild the PEQ banks from their saved raw values at sampleRate_ (a
    // sample-rate change, or an update built at a rate that has since changed).
    void rebuildPeqLocked();
    void rebuildAll();
    void applyDirty(uint32_t dirty);
    void rebuildGains();
    void rebuildSubsonic();
    void rebuildLowCrossover();
    void rebuildMidCrossover();
    void rebuildHighCrossover();
    void updateDelays();
    void rebuildBusLimiter();
    // snap: jump outputGain straight to its target (start-up / full rebuild) instead of ramping.
    void rebuildPolarityAndMute(bool snap = false);
    void rebuildAllPass();
    OutputRuntime& output(NativeBmwRouting::OutputId id) {
        return outputs_[static_cast<std::size_t>(id)];
    }
    const OutputRuntime& output(NativeBmwRouting::OutputId id) const {
        return outputs_[static_cast<std::size_t>(id)];
    }
    OutputConfig& outputConfig(NativeBmwRouting::OutputId id) {
        return outputConfigs_[static_cast<std::size_t>(id)];
    }
    const OutputConfig& outputConfig(NativeBmwRouting::OutputId id) const {
        return outputConfigs_[static_cast<std::size_t>(id)];
    }

    // Per-output state, indexed by OutputId.
    std::array<OutputRuntime, NativeBmwRouting::kOutputCount> outputs_{};
    std::array<OutputConfig, NativeBmwRouting::kOutputCount> outputConfigs_{};
    float sampleRate_ = 48000.0f;

    // Master volume (v[292..293]). masterGain_ ramps toward masterGainTarget_ every sample with
    // a ~10 ms one-pole (masterRampCoef_, rebuilt with the sample rate) so a step never clicks.
    // The first configure() snaps straight to the target, so start-up never ramps down from
    // full level at a low saved volume.
    float masterGainTarget_ = 1.f;
    float masterGain_ = 1.f;
    float masterRampCoef_ = 0.0020811617f;  // 1 - exp(-1 / (10 ms * 48 kHz))
    bool masterGainPrimed_ = false;

    // Per-output polarity/mute and channel-mute ramps: a ~5 ms one-pole (outputRampCoef_, rebuilt
    // with the sample rate), so toggles fade instead of clicking. Snapped to their targets on a
    // full rebuild and on the first configure(), so start-up never fades in or out.
    static constexpr float kOutputRampSeconds = 0.005f;
    float outputRampCoef_ = 0.0041580101f;  // 1 - exp(-1 / (5 ms * 48 kHz))
    float channelGainL_ = 1.f, channelGainR_ = 1.f;
    bool outputGainsPrimed_ = false;
    // Delay-change crossfade length, seconds (AlignmentDelay::fadeLength).
    static constexpr float kDelayFadeSeconds = 0.01f;

    // Input stage.
    NativeBmwDsp::DcBlocker inputDcL_, inputDcR_;
    float dcR_ = 0.0f;

    // PEQ: four stereo banks plus the raw band values they were built from (kept so rebuildAll()
    // can rebuild them at a new sample rate, and for captureTruthSnapshot()).
    PeqBank inputPeq_, lowPeq_, midPeq_, highPeq_;
    bool peqEnabled_ = false;
    float peqPreampDb_ = 0, peqPreamp_ = 1;
    std::array<double, kMaxPeqSectionsPerChannel * kPeqBandWidth> inputPeqValues_{};
    std::array<double, kMaxPeqSectionsPerChannel * kPeqBandWidth> lowPeqValues_{};
    std::array<double, kMaxPeqSectionsPerChannel * kPeqBandWidth> midPeqValues_{};
    std::array<double, kMaxPeqSectionsPerChannel * kPeqBandWidth> highPeqValues_{};
    std::size_t inputPeqValueCount_ = 0, lowPeqValueCount_ = 0, midPeqValueCount_ = 0,
                highPeqValueCount_ = 0;

    // Gains, tilt and the summed-bus stages.
    float headroom_ = 1, postGainL_ = 1, postGainR_ = 1;
    // headroom_ ramps toward headroomTarget_ with a ~10 ms one-pole (headroomRampCoef_, rebuilt
    // with the sample rate), like the master volume, so a change -- the automatic headroom
    // following a PEQ edit included -- never steps. Snapped on a full rebuild and on the first
    // configure(), so start-up doesn't fade in.
    float headroomTarget_ = 1;
    static constexpr float kHeadroomRampSeconds = 0.01f;
    float headroomRampCoef_ = 0.0020811617f;  // 1 - exp(-1 / (10 ms * 48 kHz))
    NativeBmwDsp::Tilt tilt_;
    // Mono Bass, right after the input DC blocker. monoBassMix_ is the crossfade from the input
    // (0) to the split (1), a linear ramp over kMonoBassFadeSeconds toward p_.monoBassEnabled;
    // at 0 the stage is skipped, so with Mono Bass off the signal is untouched. Snapped on a full
    // rebuild and on the first configure().
    NativeBmwDsp::MonoBass monoBass_;
    float monoBassMix_ = 0.f;
    static constexpr float kMonoBassFadeSeconds = 0.02f;
    float monoBassFadeStep_ = 1.f / (0.02f * 48000.f);
    // Deep bass, after the master volume (see DeepBass).
    NativeBmwDsp::DeepBass deepBass_;
    // Retunes deepBass_ for the volume actually reaching the output: the smaller of the cut at the
    // ramping masterGain_ and at its target, so the boost never exceeds the attenuation in effect
    // while the volume ramps either way.
    void retuneDeepBass();
    unsigned deepBassRetuneCounter_ = 0;
    // Effective strength (0..1), ramped toward p_ (0 while switched off) over ~50 ms -- slow
    // enough that the stepwise retunes are far smaller than the signal's own movement.
    float deepBassStrength_ = 0.f;
    // Effective Max boost (dB), ramped toward p_ the same way, so a cap change at a deep volume
    // cut glides instead of stepping the bell's gain (up to 12 dB) at once.
    float deepBassMaxDb_ = 12.f;
    static constexpr float kLevelRampSeconds = 0.05f;
    float levelRampCoef_ = 0.00041658f;  // 1 - exp(-1 / (50 ms * 48 kHz))
    // On/off crossfades, linear over kMixFadeSeconds (kCrossoverFadeSeconds for the crossover
    // bypass) toward their targets, each stage skipped while its mix is 0 and started from a
    // clean state when it comes back: the DC blocker, the Pre EQ, each band's EQ, and the band
    // split (xoverMix_: 0 = the bands, 1 = the full-range path). Targets follow p_ and the PEQ
    // switch (updateMixTargets()); snapped on start-up, a stream start and a full rebuild.
    static constexpr float kMixFadeSeconds = 0.02f;
    static constexpr float kCrossoverFadeSeconds = 0.02f;
    float mixFadeStep_ = 1.f / (0.02f * 48000.f);
    float xoverFadeStep_ = 1.f / (0.02f * 48000.f);
    float dcMix_ = 1.f, dcTarget_ = 1.f;
    float preEqMix_ = 0.f, preEqTarget_ = 0.f;
    std::array<float, 3> bandEqMix_{};
    float bandEqTarget_ = 0.f;
    float xoverMix_ = 0.f;
    bool peqPrimed_ = false;
    static float stepMix(float mix, float target, float step) {
        return mix < target ? std::min(target, mix + step) : mix > target ? std::max(target, mix - step) : mix;
    }
    float stepMix(float mix, float target) const { return stepMix(mix, target, mixFadeStep_); }
    void updateMixTargets();
    void snapMixes();
    // Owner only: recomputes the engine status (activeStages() and friends) from what is
    // installed. Called after every install.
    void publishStatus();
    // Virtual-source stage (the virtual centre), between the MBC and the band split. Skipped entirely
    // while p_.virtualStage.enabled is false; see docs/NATIVE_BMW_VIRTUAL_CHANNELS.md.
    NativeBmwDsp::VirtualSourceStage virtual_;
    // The level-matched A/B bypass, between the convolver and the master limiter.
    NativeBmwDsp::CompareStage compare_;
    // Whether the deep bass should be heading on: its switch, and not while the A/B bypass plays.
    bool deepBassOn() const { return p_.deepBassEnabled && !compare_.engaged(); }

    // Dynamics.
    NativeBmwDsp::DetectorTiming detector_;
    NativeBmwDsp::MasterLimiter limiter_;
    NativeBmwDsp::MultibandCompressor mbc_;
    // Per-bus output limiters (Low, Mid, High). Shared lookahead; release per bus.
    BusLimiter busLimLow_, busLimMid_, busLimHigh_;
    // Mirrors of p_.mbcEnabled/busLim{Low,Mid,High}Enabled/limiterEnabled, published by
    // configure() right after p_ = next. The read*Meter() functions are const and take no lock,
    // so they can't safely read the plain bools inside p_ directly -- that's a data race against
    // configure()'s whole-struct p_ = next assignment from the control thread. Same "atomic
    // mirror, no lock" discipline the modules already use for the GR meters themselves.
    std::atomic<bool> mbcEnabledMeterFlag_{false};
    std::atomic<bool> virtualEnabledMeterFlag_{false};
    std::atomic<bool> busLimLowEnabledMeterFlag_{false}, busLimMidEnabledMeterFlag_{false};
    std::atomic<bool> busLimHighEnabledMeterFlag_{false};
    std::atomic<bool> masterLimiterEnabledMeterFlag_{true};
    // The engine status (see readEngineStatus()), published by the owner after each install.
    std::array<std::atomic<float>, 16> status_{};

    // Measurement.
    NativeBmwDsp::MeasurementBus measBus_;
    // Measurement signal generator (own module, see NativeBmwMeasurementGenerator.h). Per-instance
    // state, only ever touched from the process() loops (audio thread, while p_.measGenType != 0)
    // and applyDirty() (by the owner, like everything else here).
    NativeBmwMeasurementGenerator measGen_;
    // Capture state -- see startCapture()/stopCapture()/takeCaptureSnapshot(). Touched only by
    // the owner; captureFrameCount() is the lock-free exception, see CaptureRecorder.
    NativeBmwDsp::CaptureRecorder capture_;

    // Convolver: the stage is the owner's; the source IR and info are the control side's.
    NativeBmwDsp::ConvolverStage convolver_;
    std::array<NativeBmwDsp::ConvolverStage, 3> bandConvolvers_;
    std::array<NativeBmwDsp::ConvolverIr, 3> bandConvolverSources_;
    std::array<ConvolverInfo, 3> bandConvolverInfos_;
    std::array<std::shared_ptr<const NativeBmwDsp::ConvolverIr>, 3> bandConvolverStreamIrs_;
    std::atomic<int> requestedConvolverMode_{0};
    int audioConvolverMode_ = 0;  // audio owner only
    bool modeSwitchPending_ = false;  // audio owner only: dipping for a mode switch
    // audioConvolverMode_ as last published by the audio side (status / UI).
    std::atomic<int> activeConvolverMode_{0};
    // Band stages count only while the bands are in the output: fully bypassed they don't run
    // (so can't finish a dip), aren't heard, and are snapped when the bands come back.
    bool convolverStagesIdle() const {
        return convolver_.idle() &&
               (xoverMix_ >= 1.f || (bandConvolvers_[0].idle() && bandConvolvers_[1].idle() &&
                                     bandConvolvers_[2].idle()));
    }
    float crossoverTarget() const {
        return modeSwitchPending_ ? xoverMix_ : (p_.crossoverBypass ? 1.f : 0.f);
    }
    float convolverModeGain_ = 1.f;
    std::mutex convolverMutex_;
    NativeBmwDsp::ConvolverIr convolverSource_;
    ConvolverInfo convolverInfo_;
    // The running kernel's taps at the stream rate (null when none), for convolverResponse().
    std::shared_ptr<const NativeBmwDsp::ConvolverIr> convolverStreamIr_;
    // Bumped by every commit, load and clear: a kernel built outside the lock from an older
    // source or rate is dropped instead of published.
    std::uint64_t convolverGeneration_ = 0;
    // convolverMutex_ held: publishes kernel (null = can't run at rate) and records it in the info.
    void commitConvolverLocked(std::unique_ptr<NativeBmwDsp::ConvolverKernel> kernel,
                               std::shared_ptr<const NativeBmwDsp::ConvolverIr> streamIr, float rate,
                               std::size_t streamFrames, const std::string& error);
    // After a sample-rate change: rebuilds the kernel from convolverSource_ outside the lock.
    void rebuildConvolverForRate();
    void rebuildBandConvolversForRate();
    void commitBandConvolverLocked(int band, std::unique_ptr<NativeBmwDsp::ConvolverKernel> kernel,
                                  std::shared_ptr<const NativeBmwDsp::ConvolverIr> streamIr,
                                  float rate, std::size_t frames, const std::string& error);

    // ---- Ownership and control requests (see the threading comment above the constructor) ----
    enum : std::uint32_t { kOwnerFree = 0, kOwnerAudio = 1, kOwnerControl = 2 };
    // No buffer for this long and the stream counts as stopped: a control call serves itself.
    static constexpr std::int64_t kAudioIdleNs = 200'000'000;
    // How long a control call waits for the audio thread before serving itself.
    static constexpr std::int64_t kRequestTimeoutNs = 1'000'000'000;
    enum class RequestKind : std::uint8_t { SetSampleRate, TruthSnapshot, StartCapture, StopCapture, TakeCapture };
    struct ControlRequest {
        RequestKind kind = RequestKind::StopCapture;
        float sampleRate = 0.f;                 // SetSampleRate
        std::vector<double>* truth = nullptr;   // TruthSnapshot: reserved by the caller
        std::size_t captureCapacity = 0;        // StartCapture: frames
        bool captureStarted = false;            // StartCapture result: false = needs buffers
        std::vector<float> rawInL, rawInR, outL, outR;  // StartCapture in / TakeCapture out
        std::size_t frames = 0;                 // TakeCapture result
        float capturedSampleRate = 0.f;         // TakeCapture result
    };
    // process()'s claim on the running state for one buffer: claims ownership, serves a pending
    // control request and installs pending updates; gives ownership back when it goes.
    class AudioOwnership {
    public:
        explicit AudioOwnership(NativeBmwDspProcessor& processor);
        ~AudioOwnership();
        AudioOwnership(const AudioOwnership&) = delete;
        AudioOwnership& operator=(const AudioOwnership&) = delete;

    private:
        NativeBmwDspProcessor& processor_;
    };
    // Owner only: setSampleRate()'s work.
    void applySampleRate(float sampleRate);
    // Posts the request to the audio thread and waits for it to be served, or serves it on this
    // thread while no audio is flowing. Caller holds controlMutex_.
    void runControlRequest();
    // Owner only: serves request_ if one is pending.
    void serveControlRequest();
    void serveRequest(ControlRequest& request);
    // Owner only: the truth snapshot itself (see captureTruthSnapshot()).
    void fillTruthSnapshot(std::vector<double>& out);
    // Claims ownership for the audio thread (process()); returns when it has it.
    void claimAudioOwnership();
    std::mutex controlMutex_;
    ControlRequest request_;
    std::atomic<std::uint32_t> requestSeq_{0};
    std::atomic<std::uint32_t> servedSeq_{0};
    std::atomic<std::uint32_t> ownership_{kOwnerFree};
    std::atomic<std::int64_t> lastBufferNs_{0};
    std::atomic<std::thread::id> audioThread_{};
    // Requests the audio thread served (as opposed to a control call serving itself); tests.
    std::atomic<std::uint32_t> audioServedRequests_{0};

    // Config-thread side of the handoff (see the threading comment above the constructor).
    // configMutex_ serialises configure()/configurePeq() callers among themselves; the audio
    // thread never takes it. configShadow_ is the last accepted update, so the next parse starts
    // from it exactly as configure() used to start from p_. configSampleRate_ is the rate new
    // updates are built at; an update built at a rate that changed before it was installed is
    // rebuilt at install.
    std::mutex configMutex_;
    ParsedConfig configShadow_;
    // The last accepted config as sent (before measurement neutral is applied) and the last
    // accepted PEQ, for selfTestSource(); configure()'s neutral workspace.
    std::array<float, kConfigSize> rawConfig_{};
    bool rawConfigValid_ = false;
    std::array<float, kConfigSize> neutralScratch_{};
    struct RawPeq {
        bool valid = false, enabled = false;
        float preampDb = 0.f;
        std::array<std::vector<double>, 4> banks;
    } rawPeq_;
    std::atomic<float> configSampleRate_{48000.0f};
    NativeBmwDsp::TripleBuffer<ParsedConfig> configHandoff_;
    NativeBmwDsp::TripleBuffer<ParsedPeq> peqHandoff_;
    // rebuildPeqLocked()'s workspace (too big for the stack); the owner's.
    ParsedPeq peqScratch_;
};

#endif
