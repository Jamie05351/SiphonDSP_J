# J_DSP

Private BMW factory-DSP tuning suite for Android, and a home screen for the car's head unit.
Originally derived from [RootlessJamesDSP](https://github.com/timschneeb/RootlessJamesDSP); the
only part of it left is how Android's audio stream is captured and played back. The DSP engine
(native C++), the UI (Kotlin + Jetpack Compose) and every feature are this project's own.

Display label **J_DSP**, package `app.siphondsp` (`.debug` suffix on debug builds),
arm64-v8a, Android 10+ (min SDK 29). Not the upstream Play/F-Droid app: build from this repo.

## Target devices: landscape only

- **Main target:** a 1280×480 mdpi landscape car head unit (Snapdragon 662), driving a BMW
  factory amplifier.
- **Also:** phones in landscape (roughly 640–960 dp wide), on their own layouts.
- **Portrait is not supported.**
- Values are set with steppers, not by dragging on graphs: the head unit is used in a car.

## What's left from upstream

J_DSP keeps RootlessJamesDSP's audio route: Android's internal audio capture, through JNI into the
native engine, then back out through `AudioTrack`. It also keeps the session tracking that decides
what gets captured.

Nothing of the JamesDSP engine remains: no libjamesdsp, no EEL/liveprog and no root or plugin
variants. The capture loop itself has been reworked for the car: one direct buffer from capture
through the engine to playback with no copies, urgent-audio thread priority, health monitoring
and automatic recovery.

## The engine

All processing runs in a native C++ core (`app/src/main/cpp/engine/`, `NativeBmwDspProcessor`). It
is configured from Kotlin through one flat float array (see
[docs/NATIVE_BMW_DSP_SCHEMA.md](docs/NATIVE_BMW_DSP_SCHEMA.md)) and runs in 64-frame chunks, with
NEON on arm64.

### Signal path

```text
stereo capture (L, R)
  → measurement generator (sweep / pink noise, when on)
  → DC blocker (3 Hz)
  → Pre EQ (full-range PEQ bank, L/R) + preamp → headroom (auto or manual)
  → multiband compressor (4 bands, full range; off by default)
  → virtual centre (off by default)
  → tilt → post gain → channel mute
  → stereo FIR convolver
  → A/B bypass (level-matched untuned input; off unless switched on)
  → master limiter
  → master volume → Deep bass
  → output L/R swap (switchable)
  → output guard (NaN / over-range check, fades, clamp)
  → stereo out to the Clarion DTX480E (crossovers, per-channel EQ, delay, polarity, gain, amp)
```

**The band split lives in the DTX480E.** The app once split the signal into Low / Mid / High itself
(crossovers, band EQ, all-pass, per-driver delay and gain, bus limiters, Mono Bass, band
convolution). The DTX480E does all of that per output channel, so this branch line (`dtx-master`,
`dtx-head-unit`) removes it: the app sends one tuned stereo pair. The old band-split app is kept on
`master` and `head-unit`. Retired settings stay in the config array as reserved slots, so old
backups still load.

**The output L/R swap is a switch** (Output page, and the Signal Generator's Routing tab; setting
slot 315). On, it cancels the analogue aux cable's reversed L/R wiring; that is the default, so an
existing install sounds the same. Off is for USB straight into the DTX480E, which keeps the
channels the right way round. Every Left/Right control in the app means the left/right of the car
either way. Details: [docs/NATIVE_BMW_OUTPUT_ARCHITECTURE.md](docs/NATIVE_BMW_OUTPUT_ARCHITECTURE.md).

Safety is built into the engine:
- **Clean edits:** changes are installed without clicks, and switches crossfade.
- **Faults are contained:** a NaN or runaway sample silences the chunk, clears the chain and fades
  back in.

## Workspaces

The DSP pages share a sidebar (PEQ, Align, Xover, Dynamics, Output). Every page has the same
toolbar status strip, showing:
- what the engine is actually running, read from the engine and not from the saved settings
- whether an edit is still pending
- pipeline health
- the A/B bypass
- the tune A/B slots

| Workspace | What's in it |
|---|---|
| **PEQ** | The Pre EQ: one full-range bank of up to 16 filters (peaking, low shelf, high shelf, notch), each on Left, Right or both. A response graph with the live spectrum, a house-curve overlay and your car's measured baseline. A filter inspector, undo/redo, presets, and import/export (including Equalizer APO text). |
| **Align** | **Centre:** the virtual centre for a both-seats tune. (Delay, phase and polarity are set on the DTX480E.) |
| **Xover** | **Tilt:** the tonality tilt over the modelled response. (The crossovers are the DTX480E's.) |
| **Dynamics** | Overview and Bands pages: the four-band compressor with its live transfer curve. |
| **Output** | Headroom (auto or manual), post gain, master limiter, master volume and the output L/R swap. Also the gain budget, the stereo convolver (see [docs/NATIVE_BMW_CONVOLVER.md](docs/NATIVE_BMW_CONVOLVER.md)) and Deep bass, a volume-dependent bass boost after the master volume. |

### Comparing

- **A/B bypass:** the strip's Bypass cell plays the untuned input at the tuned chain's loudness.
  It is matched continuously with ITU-R BS.1770, crossfaded over 50 ms, and still goes through the
  master limiter and volume. It is held off while measuring and switched off when the workspace
  closes.
- **Tune A/B slots:** two complete tunes (the Pre EQ and the whole DSP array). One tap swaps
  between them, so you can compare two ideas by ear.

### Measuring

See [docs/MEASUREMENT_TOOLS.md](docs/MEASUREMENT_TOOLS.md).

- **Signal generator:** sweeps and pink noise generated inside the engine.
- **Measurement capture:** records the raw input and processed output to WAV, for REW.
- **Measurement neutral:** a chain that is proven neutral, plus a self-test that measures an
  offline copy of the running chain to check it.
- **Native DSP Truth:** a debug screen with the engine's own state and per-stage processing time.
  See [docs/AUDIO_THREAD_PERFORMANCE.md](docs/AUDIO_THREAD_PERFORMANCE.md).

## Head unit home screen

J_DSP's front page is also an Android home screen (pick J_DSP under Settings → Home app). It has:
- a wallpaper with the car, and app tiles
- a music tile with what's playing
- a volume column
- a live DSP bar: in/out meters, compressor bands, and limiter and clip chips. It slides up into a
  panel showing the whole chain.

It works with the car's rotary knob. A sideways edge swipe moves between Spotify and Waze. Screens
stop polling the engine while they're hidden behind another app.

## Running it

Grant the app internal audio capture through Shizuku or ADB. Things to know:

- **Apps that block internal capture can't be processed.** When one takes the audio session, the
  app names it and offers to retry or to exclude it. Excluded apps are managed on the blocklist.
- **Latency is higher** than a native or root audio effect.
- **Android 15+** may need screen-share protection turned off in Developer options, or the
  projection permission granted through Shizuku or ADB.

## Building

Requirements: JDK 17, the Android SDK (compile SDK 37) and the Android NDK + CMake (through Android
Studio or `sdkmanager`).

```bash
./gradlew :app:assembleDebug      # debug APK
./gradlew :app:assemblePreview    # release build type, preview flag
```

APKs land under `app/build/outputs/apk/<buildType>/`. CI builds the APKs on every pull request to
`master` and `dtx-master`. The `head-unit` branch is `master` plus the head-unit-only launcher, and
`dtx-head-unit` is the same over `dtx-master`; CI keeps each in sync with its base.

## Tests

```bash
./gradlew :app:testDebugUnitTest    # JVM tests (~660: Kotlin, Robolectric/Compose render tests)
./scripts/run-native-tests.sh       # host-side C++ tests (cmake + C++17, doctest/ctest)
```

The native suite builds the real engine sources on the host, with no NDK or JNI. It covers:
- every stage: Pre EQ, tilt, compressor, master limiter, virtual centre, the convolver, Deep
  bass, the output swap and the output guard
- ramps, stream starts and retunes staying click-free, threading, and the A/B bypass
- the default config and Kotlin↔C++ schema agreement

CI also runs the native tests under sanitizers, checks NEON against scalar output, and runs a
static-analysis report. See [native-tests/README.md](native-tests/README.md).

Private build and recovery flow: [PRIVATE_BUILD_AND_RECOVERY.md](PRIVATE_BUILD_AND_RECOVERY.md).

## Upstream & credits

The audio capture route comes from [RootlessJamesDSP](https://github.com/timschneeb/RootlessJamesDSP)
by Tim Schneeberger. The original DSP engine was
[JamesDSP / libjamesdsp](https://github.com/james34602/JamesDSPManager) by James Fung; it is no
longer used. Third-party code in the engine: [PFFFT](https://bitbucket.org/jpommier/pffft) (FFT)
and [dr_wav](https://github.com/mackron/dr_libs) (WAV I/O).

## License

GPL-3.0, following upstream. See [LICENSE](LICENSE).
