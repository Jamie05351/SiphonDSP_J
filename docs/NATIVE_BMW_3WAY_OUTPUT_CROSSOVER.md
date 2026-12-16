# Native BMW output architecture: 2-way → 3-way crossover (Low/Mid/High)

> **Historical on `dtx-master` / `dtx-head-unit`.** This describes the band-split engine on `master`.
> On this branch line the Clarion DTX480E does the band split, and the app outputs one tuned stereo
> pair: Pre EQ, MBC, virtual centre, tilt, post gain, the stereo convolver, master limiter, volume,
> Deep bass, then the switchable output L/R swap (slot 315 `outputSwap`). See the README.

Extends the four-output-channel architecture in `docs/NATIVE_BMW_OUTPUT_ARCHITECTURE.md` with a
third band (High), and turns Mid from HPF-only into a true bandpass. Landed as a sequence of
small, independently verified PRs directly against `master`, each behind the "byte-identical
until its migration marker is reached" contract described below — see the approved
implementation plan for the full phase breakdown. The `pre-3way-crossover` tag marks `master`'s
tip immediately before this work began, as an explicit rollback point if the feature needs to be
abandoned. This doc is Phase 0: it nails down the exact index table and the one rule every later
phase must not violate.

## Why a third band needs more than "just add two outputs"

Today, Low is LPF-only and Mid is HPF-only — there is no upper bound on Mid, so everything above
the single split frequency lands in Mid unfiltered at the top end. A proper 3-way crossover needs
Mid to become a bandpass (HPF at the Low/Mid corner, LPF at the new Mid/High corner) while Low
stays LPF-only and the new High band becomes HPF-only at the upper corner. That's a filter-topology
change to `OutputRuntime`, not just more entries in an array.

## The one rule: `kOutputCount` growing 4→6 must not move any existing schema offset

`kRoutingBase=46`, `kAllPassBase=54`, `kOutputConfigBase=87`, `kOutputConfigWidth=13` are today
*derived* from `NativeBmwRouting::kOutputCount`. If `kOutputCount` becomes 6 and those stay
derived, every index from 87 onward — the entire 139→205 tail (measurement-mute stopband, stage
delay, the multiband compressor, per-bus limiters, the master limiter, the measurement generator)
— silently shifts, and every existing user's saved config is misread on their next launch. That
is not acceptable.

**Fix:** `kLegacyOutputCount = 4` is a separate constant. `kRoutingBase`, `kAllPassBase`,
`kOutputConfigBase`, `kOutputConfigWidth` are derived from `kLegacyOutputCount`, not from
`kOutputCount`, and stay pinned at 46/54/87/13 forever. `kOutputCount` becomes 6 for in-memory
runtime array sizing only (`outputs_`, `outputConfigs_`, `RoutingMatrix`) —
none of that is persisted directly; it's rebuilt from the flat float array on every `configure()`
call. Every new persisted byte goes at the **tail**, starting at index 205, exactly like every
prior growth (46→86→139→205).

## Index table (final numbers for this growth — supersedes any earlier draft)

Existing schema is unchanged, indices `0..204`, `SIZE` currently `205`.

### Phase 2 — Mid upper crossover corner (tail growth #1: `205..209`, `SIZE` 205 → 210)

Two-output sub-block (Mid Left, Mid Right only — Low and High don't use it), width 2:

| Index | Name | Meaning |
|---|---|---|
| 205 | `INDEX_MID_UPPER_XO` (Mid Left, field 0) | Mid Left's upper (Mid/High) corner, Hz |
| 206 | `INDEX_MID_UPPER_XO` (Mid Left, field 1) | Mid Left's upper corner enabled (0/1) |
| 207 | `INDEX_MID_UPPER_XO` (Mid Right, field 0) | Mid Right's upper corner, Hz |
| 208 | `INDEX_MID_UPPER_XO` (Mid Right, field 1) | Mid Right's upper corner enabled (0/1) |
| 209 | `INDEX_MID_UPPER_XO_MIGRATED` | Kotlin-only migration marker |

`midUpperXoIndex(output, field)` helper, separate from `outputIndex()` — mirrors the existing
`subsonicEnabled` pattern (a bool gate + a Hz field, defaulting to disabled so an old save's Mid
stays byte-identical HPF-only until a user turns the upper corner on). No legacy scalar mirror is
needed — the UI writes both L and R directly via a `midUpperPair(field)` helper, the same way
`lowPair()`/`midPair()` already write today's crossover fields directly, never through the
`INDEX_LOW/MID_CROSSOVER_FREQ` legacy scalars (those exist only to seed migration).

Native: `OutputRuntime` gains `crossover3`, `crossover4` (`Biquad`). `rebuildMidCrossover()`
builds the existing HPF pair into slots 1/2 unconditionally (unchanged), then — only if the
upper-corner enabled flag is set — builds an LPF pair into slots 3/4 at the upper corner Hz, using
the same `crossoverType` switch table already used for Low/Mid. `processMidCrossover()` cascades
through slots 3/4 only when enabled.

### Phase 3 — High band (tail growth #2: `210..261`, `SIZE` 210 → 262)

| Index | Name | Meaning |
|---|---|---|
| 210 | `INDEX_HIGH_XO_PASS` | **Not** the same contract as the (since retired) `INDEX_LPF_PASS`/`INDEX_HPF_PASS`, which only bypassed the crossover filter. `true` here fully silences High: a tweeter with no HPF ahead of it is a speaker-damage risk from raw bass, not just an audio-quality one, so this flag alone is sufficient — it does not depend on the per-output mute field also being set. It is also the 3-way master-off switch's single write for High. |
| 211 | `INDEX_HIGH_GAIN_L` | |
| 212 | `INDEX_HIGH_GAIN_R` | |
| 213 | `INDEX_HIGH_DELAY_L` | |
| 214 | `INDEX_HIGH_DELAY_R` | |
| 215..218 | routing sub-block | High Left `[fromFrontL, fromFrontR]`, High Right `[fromFrontL, fromFrontR]` |
| 219..234 | all-pass sub-block | 2 outputs × 2 sections × `[enabled, order, freq, q]` |
| 235..260 | output-config sub-block | 2 outputs × 13-wide (same layout as `OUTPUT_CONFIG_WIDTH`: crossoverFreq [High's HPF corner, mirrors Mid's upper-corner value], crossoverType, subsonicEnabled/Freq [carried but ignored, same as Mid today], mute, invert, compressor 7-tuple) |
| 261 | `INDEX_HIGH_BAND_MIGRATED` | Kotlin-only migration marker — seeds High **muted/disabled by default** (same conservative opt-in launch as the multiband compressor and per-bus limiters) |
| 262 | `INDEX_BUS_LIMITER_HIGH_ENABLED` | Phase 6 (262 → 266 growth): High-bus brick-wall limiter, same contract as the Low/Mid bus limiters at 182..187. Ships **disabled**. |
| 263 | `INDEX_BUS_LIMITER_HIGH_THRESHOLD` | dBFS |
| 264 | `INDEX_BUS_LIMITER_HIGH_RELEASE` | ms |
| 265 | `INDEX_BUS_LIMITER_HIGH_MIGRATED` | Kotlin-only migration marker — forces the limiter off once for existing saves |

`highOutputIndex(output, field)` — a separate helper from `outputIndex()`, which stays
`OUTPUT_COUNT=4` forever per the offset-freeze rule above. High Left/Right get their own `OutputId`
values (`4`, `5`) for native runtime purposes only; nothing about that numbering is persisted.

Native: `configure()` reads the new tail offsets into `outputs_[HighLeft/HighRight]`,
`outputConfigs_[HighLeft/HighRight]`. `rebuildHighCrossover()`/`processHighCrossover()` mirror
Mid's original HPF-only code (before Phase 2's bandpass addition) at the shared upper corner.
`processFrame()` gets a High branch parallel to Low/Mid; `sumToStereo()` gains a third term.
`captureTruthSnapshot()`'s output block count grows 4 → 6.

### Mid lowpass slope (tail growth: `288..290`, `SIZE` 288 → 291)

Mid's upper (Mid/High) lowpass originally reused Mid's own `FIELD_CROSSOVER_TYPE`, so its slope
was tied to Mid's highpass. It now has its own slope per Mid output:

| Index | Name | Meaning |
|---|---|---|
| 288 | `midUpperXoTypeIndex(OUTPUT_MID_LEFT)` | Mid Left's lowpass slope (same 0..4 encoding as `FIELD_CROSSOVER_TYPE`) |
| 289 | `midUpperXoTypeIndex(OUTPUT_MID_RIGHT)` | Mid Right's lowpass slope |
| 290 | `INDEX_MID_UPPER_XO_TYPE_MIGRATED` | Kotlin-only migration marker |

`migrateMidUpperXoTypeIfNeeded()` runs once (after `migrateCrossoverTypeIfNeeded()`) and copies
each Mid output's own type into its new lowpass slope, so an existing save's Mid band is
bit-identical until the user picks a different lowpass slope. Native `buildMidCrossover()` builds
crossover3/4 from `upperCrossoverType`; `BmwResponseCalculator` mirrors it.

The Mid/High page also no longer links Mid's lowpass to High's highpass: each has its own
frequency and slope (High's were already separate fields natively, just mirrored by the UI).

### Phase 4 — High-band PEQ (no `SIZE` growth)

PEQ bands are a separate ABI (`configurePeq(enabled, preampDb, fullBands, lowBands, midBands, ...)`
over `double[]`, not the flat `float[205..262]` config array). High-band PEQ adds a 4th
`(const double*, size_t)` pair all the way through: `NativeBmwDspProcessor::configurePeq`/
`parsePeq` / `installPeq` → `NativeBmwDspJni.cpp`'s JNI bridge → `JamesDspWrapper.configureNativeBmwPeq`
→ `JamesDspLocalEngine`. `highPeq_` (a `PeqBank`, same as `inputPeq_`/`lowPeq_`/`midPeq_`) runs in
`processFrame()`'s High branch, and `captureTruthSnapshot()` grows from 3 PEQ bank blocks
(Full/Low/Mid) to 4.

`BmwPeqState` gains `highBandBands`, threaded through every place `lowBandBands`/`midBandBands`
already were. This forced two real file-format migrations (not just a Kotlin field addition), both
following the same "never break an old save" discipline as the native schema:
- `BmwPeqStore`'s on-disk format grows `V2 → V3` (a 6th payload line). `decodeV2`/`decodeV1` are
  kept for backward-compatible reads — an old file simply decodes with `highBandBands` empty — and
  are not force-migrated on load; the file upgrades itself to V3 the next time it's saved.
- `BmwPeqPreset`'s JSON format grows to `CURRENT_VERSION = 2`, adding `highBand: List<PresetBand>`
  with a default so `ignoreUnknownKeys` + the default make an old (no `"highBand"` key) preset
  decode cleanly.

`BmwPeqBank` (the four independently-editable PEQ banks) gains `HIGH`, which forced real cases
into every exhaustive `when` over it — most substantially `BmwResponseCalculator`, which gains a
`highCascade`/`highAllPass`/`rebuildHighCascade()` mirroring Mid's original HPF-only shape (before
Phase 2's bandpass addition), and `BmwResponseCurves` gains `highBranchDb`/`highBranchPhase`.
Unlike the retired `lpfPass`/`hpfPass` (raw passthrough when bypassed), `highXoPass` fully silences the High
branch in the response graph too, matching the native semantics decided during Phase 3's review.
`PeqScope` (the actual PEQ editing screen's Pre EQ/Low/Mid scope selector) is deliberately **not**
extended to a High entry here — that's Phase 5; High's data model and native processing are fully
wired, but nothing in the UI can reach it yet.

## The "3-way on/off" master toggle

Not a new persisted index. The UI writes to two existing flags at once: off = every Mid output's
`midUpperXoIndex(output, 1)` (upper-corner enable) set to 0 **and** `INDEX_HIGH_XO_PASS` set to
1 — which is exactly today's 2-way behavior, bit-identical, and (per the corrected semantics
above) is on its own sufficient to fully silence High regardless of the per-output mute field.
On = the upper-corner enables cleared and `INDEX_HIGH_XO_PASS` cleared, per the user's saved
band settings.

This flag's semantics went through two wrong drafts before landing here, both caught by
native-tests failures during Phase 3's own review rather than assumed correct: the first draft
had `INDEX_HIGH_XO_PASS` mirror the (since retired) `INDEX_LPF_PASS`/`INDEX_HPF_PASS` (bypass the filter only, not a
mute); a review then pointed out that leaves a real speaker-damage path (raw bass reaching a
tweeter) and breaks the "master toggle off is bit-identical to 2-way" contract if the per-output
mute field isn't *also* kept in lockstep by every caller. Since High is a genuinely new band with
no shipped users yet, its bypass flag was redefined to fully silence on its own instead of
inheriting Low/Mid's pre-existing, already-accepted bypass-only behavior.

## Persistence and migration

Same discipline as every prior growth: `NativeBmwDspStore` keys by index, so an old (210- or
205-length) save simply leaves the new tail at `DEFAULTS` — Mid upper corner disabled, High muted.
`migrateMidUpperCrossoverIfNeeded()` and `migrateHighBandIfNeeded()` follow the exact template of
`migrateMbcIfNeeded()`/`migrateMasterLimiterIfNeeded()`: gated by their own marker, force the
feature OFF for existing users even if a later default changes, never touched again once the
marker is set.

## Realtime safety

Unchanged from the existing architecture doc's guarantees: no allocation/locking/file access in
`processFrame()`/`process()`; all new coefficients only (re)built from `configure()`/
`setSampleRate()`; `configure()` rejects a bad update in full rather than partially applying it,
for every new field exactly as for the existing ones.

## Validation

Each phase adds native + JVM tests widening the existing suites (`native-tests`,
`NativeBmwSchemaAgreementTest.kt`, `NativeBmwDspStoreTest.kt`, `BmwSignalChainModelTest.kt`) and
requires physical BMW head-unit verification before merge — this project's history of
emulator-passed/head-unit-broken regressions (and the post-#340 audio outage) makes emulator-only
sign-off unacceptable for anything touching `processFrame()`'s actual filter output. See the full
phase breakdown in the approved implementation plan for what each phase's tests must cover.

## Remaining limitations (carried over, plus new ones from this growth)

- All-pass and routing UI stays restrained (per-preference-screen controls, not a patch bay),
  same as the existing 4-output model.
- Phase 6 added the High-bus brick-wall limiter (262..265) and a third measurement-mute mode:
  `INDEX_MEASUREMENT_MUTE` is now 0 off / 1 isolate Mid / 2 isolate Low / **3 isolate High** (no
  schema growth — the existing slot's range widened). Every non-isolated band is muted, so
  isolate-Mid now also mutes High, and while Mid's upper corner is on it adds a second bus LPF
  above that corner. Isolate-High puts the bus HPF below the Mid/High corner.
- The measurement generator's Acoustic Timing Reference is unchanged: its "Mid"/"Low" settings are
  REW's sweep-segment ranges, not this app's bands, and band isolation already picks which
  speakers play. Whether it needs any 3-way change is left to an on-device REW check.

## Later: the crossover bypass replaces the per-band passthroughs

`lpfPass` / `hpfPass` / `highPass` (slots 1, 2, 291) are retired: they skipped one band's chain
but still split, delayed (by the band latency) and summed the bands, so with the default routing
two passthrough bands doubled the signal. The crossover bypass (slot 309, `INDEX_CROSSOVER_BYPASS`)
removes the whole split instead -- see docs/MEASUREMENT_TOOLS.md. `highXoPass` is unchanged.
