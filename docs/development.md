# Develop and verify the plugin

## Build locally

Use JDK 17 to match CI. The Gradle wrapper pins Gradle 8.14.1. Initial dependency
resolution needs access to Maven Central and `maven.lavalink.dev`.

Run commands from the repository root:

```bash
./gradlew build
./gradlew test
./gradlew jar
```

`build` compiles the plugin, runs tests, and packages the JAR. `jar` packages
without running tests. Find artifacts under `build/libs/` and the test report
at `build/reports/tests/test/index.html`.

If Java is missing from `PATH`, point `JAVA_HOME` to an installed JDK and add
its `bin` directory to `PATH`. This checkout has an ignored local JDK that can
be used as follows, when that directory exists:

```bash
JAVA_HOME="$PWD/.jdks/jdk-17.0.21+9" PATH="$PWD/.jdks/jdk-17.0.21+9/bin:$PATH" ./gradlew build
```

Do not assume `.jdks/` exists in another checkout. The build sets a JVM target
but does not configure automatic JDK provisioning.

## Select tests for a change

Run a test class by its fully qualified name:

```bash
./gradlew test --tests 'io.github.mochilabs.mixer.GuildMixerProtocolTest'
./gradlew test --tests 'io.github.mochilabs.mixer.*BeatMatch*'
```

Use these existing tests as starting points:

| Change | Relevant test classes |
| --- | --- |
| Epochs, idempotency, reset, override | `GuildMixerProtocolTest` |
| Stale transitions and handoff | `StaleXfadeAbortTest`, `CrossfadeMixIntegrationTest`, `XfadeVoicePathTest` |
| Handoff output continuity on slow sources | `HandoffContinuityTest` (provided output, slow local HTTP server), `HandoffBridgeTest` |
| Filter chain binding and reconnects | `MixerFilterExtensionTest`, `ChainDiagnosticTest`, `FeederArbitrationTest`, `FirstTrackIntegrationTest` |
| PCM and gain behavior | `MixerFilterTest`, `GainRampTest`, `SiphonQueueTest` |
| Transition callback locks and decoder readiness | `PlayerCallbackLockTest`, `OverlapPreparationTest`, `XfadeVoicePathTest` |
| Musical key estimation and REST metadata | `KeyDetectorTest`, `KeyIntegrationTest`, `TransitionFeaturesTest` |
| Transition console diagnostics | `TransitionDiagnosticsTest`, `BeatMatchOutputTest`, `BeatMatchIntegrationTest` |
| Announcements | `AnnounceQueueTest`, `IdleAnnounceTest` |
| Analysis ownership, single-pass, and retries | `SinglePassAnalysisTest`, `AnalysisIsolatedFromLiveSubTest`, `DeferredAnalysisTest` |
| Silence and trim | `SilenceAnalyzerTest`, `TailCutDeciderTest`, `TrimTransitionTest` |
| Loudness | `NormalizationGainTest`, `NormalizationBaselineTest`, `NormalizationIntegrationTest` |
| BPM and beat matching | `RealFftTest`, `BpmDetectorTest`, `BpmPrecisionTest`, `BpmGridTest`, `BpmIntegrationTest`, `BpmOctaveTest`, `DownbeatDetectorTest`, `PhraseDetectionTest`, `BeatMatchIntegrationTest`, `BeatMatchOutputTest`, `TempoStretcherTest`, `LinkedTimescaleFilterTest`, `TempoEnvelopeTest`, `AdaptiveRecoveryIntegrationTest`, `AdaptiveRuntimeTest`, `AdaptiveTransitionRaceTest`, `TransitionFeaturesTest`, `AdaptiveTransitionPlannerTest`, `AutomixBoundaryMatrixTest`, `TransitionRecipeTest`, `TransitionMemoryTest`, `BassSwapIntegrationTest`, `CrossoverLR4Test` |
| Automix axes, recipes, and effects | `AutomixRecipeBuilderTest`, `AutomixAxisSelectorTest`, `AutomixPlanningTest`, `Crossover3BandLR4Test`, `TransitionEffectsDspTest`, `TransitionEffectBusTest`, `MixerFilterAutomixTest`, `TransitionRecipeAutomixLookupTest` |
| Spatial audio | `SpatialProcessorTest`, `FocusStageTest`, `HrirSpatialTest`, `SpatialParityTest`, `MixerFilterTest` |
| Native library & lifecycle | `NativeHandleTest`, `MixerNativeLoaderTest`, `SpatialParityTest`, `AnalysisParityTest`, `NativeTimescaleParityTest` |
| Simple-mode output stays bit-identical | `SimpleModeGoldenTest` (refresh `src/test/resources/golden/simple-mode.txt` only on purpose: `GOLDEN_UPDATE=1 ./gradlew test --tests '*SimpleModeGoldenTest'`) |

Integration tests generate local WAV files and exercise Lavaplayer players.
They do not require a running Discord bot. Some tests exercise native audio
libraries, so distinguish native-loading failures from behavioral failures.
Use unique track identifiers in new analysis tests because caches are shared.
Release players and executors in test cleanup.

For protocol timing and re-requests after an empty arm, also run
`ProtocolPrefetchTest`. For how the hybrid single-pass analyzer avoids
duplicate track opens, see the [single-pass analysis pipeline](analysis-pipeline.md)
([Korean](analysis-pipeline.ko.md)). For the detector's stages and
interpretation of results, see the [BPM extraction explanation](bpm-extraction.ko.md).
The [detailed bot integration guide](../examples/lavalink-client/README.ko.md)
describes queue reservations, uncertain request outcomes, and reconnect reconciliation.
See [development.ko.md](development.ko.md) for the Korean translation of this guide.

After code changes, run `./gradlew build` to cover interactions beyond the
selected tests. For documentation-only changes, check referenced symbols,
commands, paths, and links against the repository.

## Verify live integration

For adaptive pair decisions and analysis timing, use the
[local pair evaluation runner](adaptive-calibration.md). It accepts an explicit
WAV-pair manifest and preserves uncalibrated/unknown results in its report.

For offline head/tail BPM measurements, use the
[local calibration runner](bpm-calibration.md). Synthetic smoke checks validate
the runner, not the confidence threshold for real music.

1. Build with `./gradlew jar`.
2. Copy the resulting JAR into a compatible Lavalink server's `plugins/` directory.
3. Restart Lavalink and inspect plugin startup logs.
4. Enable `pluginFilters.mixer` with the guild ID as a string before playback.
5. Use the [bot wiring guide](../examples/lavalink-client/README.md) to exercise
   JIT requests, arming, advancement, and queue synchronization.
6. Check `/mixer/state` for filter activity, analysis state, next-track identity,
   and handoff timing while listening to the transition.

For missing overlap audio, inspect filter binding and downstream forwarding
before changing fade durations. For repeated or skipped tracks, inspect bot
auto-skip behavior, epochs, and `MixerAdvancedEvent` handling.

The TypeScript client example has no repository-level package manifest or
dedicated type-check task. Validate example changes in a consuming bot project
and state when that validation is unavailable.

### Idle-main announcements

A local audio test does not prove playback through Discord. After changing the idle carrier (`SilenceAudioTrack`, `maintainIdleCarrier`), check on a real node with no track playing:

1. `/mixer/announce` in sequential and parallel mode with `channel` `both`, `left`, and `right` is heard on the right sides.
2. `announceStart` follows the request promptly, and the carrier stops about one second after the last `announceEnd` (log lines `idle announcement carrier started/stopped`).
3. The bot client library ignores `TrackStartEvent` and `TrackEndEvent` (reason `stopped`) for identifier `lavalink-mixer:idle-carrier` and does not queue it or log warnings.
4. While the carrier runs, `GET player` reports it as `track` and playerUpdate positions advance. Bots that read these must filter the identifier.
5. A bot `play` request replaces the carrier at once, and an announcement still playing continues over the new track. A request with `noReplace=true` is ignored by Lavalink while the carrier runs.
6. Back-to-back announcements reuse one carrier (one start, one end in the logs).
7. A paused player or a guild without a voice connection stays silent.

## Read transition logs

A started crossfade produces one INFO line. `beatMatched=true` means preparation
committed with beat matching active. `strategy` reports the selected `TransitionStrategy`
(`phrase_matched_bass_swap`, `short_bass_swap`, `beatmatched_blend`, `downbeat_cut`,
`degraded_filter_sweep`, `absolute_fallback`, or `crossfade`). `targetBpm`,
`rateRatio`, and `fadeBeats` report its target tempo, source speed ratio, and
number of fade beats. A fallback reports `beatMatched=false`,
`rateRatio=1.0`, and its reason. `mode=simple` or `mode=automix` closes the line; in automix mode `axes=volume/eq/filter/effect` names the chosen
modes, `axesReason={...}` lists the inputs that drove the choice, and `axesScore` is its diagnostic score.
`curve` is the fade shape frozen into the plan
(`equalPower`, `linear`, or `sCurve`). `durationMs` is the remaining overlap window; `lateMs`
records preparation delay beyond the planned start.

The `outgoing={...}` and `incoming={...}` groups snapshot cached planning inputs:

| Field | Meaning |
| --- | --- |
| `bpm`, `bpmConfidence` | Beat-grid tempo and periodicity confidence. Outgoing prefers the tail grid; incoming uses the head grid. |
| `beatPhaseMs` | Track-relative fitted grid phase, not a musical downbeat. |
| `downbeatConfidence`, `phraseConfidence` | Bar-level downbeat contrast and 8/16-bar phrase boundary energy contrast merged onto the extended grid. |
| `key`, `keyConfidence` | Local pitch name and major/minor mode, such as `G:minor`, with heuristic confidence. Unknown keys retain their reason. |
| `keyWindowMs` | Source interval covered by the key estimate. Independent head-key analysis is used only if transition features are absent. |
| `featureWindowMs`, `featureStatus` | Source interval and validity of the transition features. |
| `rms`, `rhythmStability` | RMS amplitude and energy-envelope correlation at the beat period. |
`bpmMethod=onset_acf_wls` names onset analysis, autocorrelation tempo candidates,
and weighted least-squares grid fitting. `keyMethod=chroma_profile` names chroma
correlation against major/minor profiles. `limits` contains the planner's minimum
beat confidence and maximum allowed tempo-ratio change. `unknown` values mean
no usable measurement exists. These scores are not calibrated probabilities.

Progress, buffer starvation, late-start details, and handoff positions use DEBUG.
Enable them in Lavalink's `application.yml` when investigating a transition:

```yaml
logging:
  level:
    io.github.mochilabs.mixer.GuildMixer: DEBUG
```

An abort or playback error still produces a warning. A native failure after the
start summary can change the final beat-match result; inspect the warning and
`overlapEnd` fallback fields in that case.

## Spatial audio presets

The presets are entries of `FocusPreset`; add one there and to both READMEs.
`sides.wav` in `src/main/resources/mixer-hrtf/` is generated by
`tools/build_bundled_hrtf.py` from the dataset named in its header; keep
`NOTICE.txt` in that folder in step. Bundle only data whose license allows
redistribution. `processResources` filters only `.properties` files, because
filtering would corrupt the WAV. `tools/capture_hrtf.py` measures a virtualizer
for personal use.

## Native DSP (`mixer-native`)

Default `./gradlew build` works without Rust installed and falls back to the Kotlin/lavadsp implementations. Opt in to building and bundling the Rust `mixer-native` library with Gradle properties:

```bash
./gradlew build -PbuildNative=true
./gradlew test -PbuildNative=true -PnativeTestHooks=true
./gradlew cargoTest
```

| Property / Flag | Purpose |
| --- | --- |
| `-PbuildNative=true` (or `MIXER_BUILD_NATIVE=true`) | Runs `cargo build --release` for `mixer-native` and copies the output into `natives/<platform>/` |
| `-PnativeTarget=<rust-triple>` | Overrides the Cargo target triple (default: host platform) |
| `-PnativeResourcesDir=<dir>` | Uses a prebuilt `natives/` root directory (used by CI artifact packaging; default: `build/generated/resources`) |
| `-PnativeTestHooks=true` | Enables Cargo feature `test-hooks` for JNI panic/lifecycle/bounds tests (never for releases) |
| `-Dmixer.native.enabled=false` | Disables all native DSP paths and forces Kotlin/lavadsp fallback |
| `-Dmixer.native.{spatial,analysis,timescale}.enabled=false` | Disables an individual native DSP module |

Everything about the library is logged by `NativeLog` and starts with `mixer_native:`.

| Level | What it reports |
| --- | --- |
| INFO | At startup: platform, ABI, SIMD level, then which implementation (`native` or `kotlin`, with the reason) each module uses |
| WARN | The library could not be loaded, or an operation failed or repaired bad audio. Runtime warnings say what is used instead and appear at most once a minute per operation, with a count of those held back |
| ERROR | A panic turned native DSP off for all guilds until Lavalink restarts |
| DEBUG | Stage creation, load failure stack traces, and analyses too long for the native buffer |

```yaml
logging:
  level:
    io.github.mochilabs.mixer.NativeLog: DEBUG
```

Benchmark tasks (opt-in, run with `-PbuildNative=true` to compare native against Kotlin/lavadsp):

```bash
./gradlew spatialBenchmark -PbuildNative=true
./gradlew analysisBenchmark -PbuildNative=true
./gradlew timescaleBenchmark -PbuildNative=true
```

## Maintain build and API metadata

Version resolution uses `MIXER_VERSION`, then `-Pversion`, then an exact Git
tag, then `0.0.0-SNAPSHOT`. A leading `v` is removed. To build a specific version:

```bash
./gradlew build -Pversion=1.2.3
```

If `MIXER_VERSION` is set, it takes precedence over the property.
`processResources` replaces `@version@` in the plugin descriptor.
The Maven artifact ID is `mixer-plugin`; the local JAR basename follows
the project name `lavalink_mixer`.

CI builds pull requests and pushes to `main`; a branch without a pull request is
not built, and a new commit cancels the pull request's running build. Build jobs
use Java 17, run the Rust unit tests, and run `./gradlew build -PbuildNative=true`. Changes under `mixer-native/` also build the
Linux (x86-64, ARM64) and Windows (x86-64) libraries (`native.yml`); the ARM job
runs the Rust tests there, because the NEON kernels are compiled out on x86. Markdown-only changes are
excluded by the build workflow. Release workflows attach JARs to GitHub
releases and publish the Maven artifact to GitHub Packages.

When changing the protocol, update handler DTOs and mappings, controller logic,
tests, `api/openapi.yaml`, and the v2 bot integration guide together. Check both
REST responses and WebSocket event payloads. Treat the schema as the exact
current contract; remove retired fields rather than retaining compatibility
aliases.
