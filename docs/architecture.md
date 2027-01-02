# Architecture reference

This reference describes the running implementation. For a walkthrough in Korean,
see the [BPM extraction explanation](bpm-extraction.ko.md) and the
[bot integration guide](../examples/lavalink-client/README.ko.md).

## Runtime boundary

`lavalink_mixer` is a plugin loaded by a Lavalink server. There is no standalone
application entry point. Spring discovers the services in
`io.github.mochilabs.mixer` through the plugin descriptor at
`src/main/resources/lavalink-plugins/mixer-plugin.properties`.

The build uses Kotlin 2.1.20 and targets JVM 17. Its host dependencies are
Lavalink plugin API 4.2.2, Lavaplayer 2.2.6, and lavadsp 0.7.8.
These versions describe this repository's build, not the latest upstream releases.

## System boundary and ownership

```mermaid
flowchart LR
	bot["Bot: queue selection and user commands"]
	rest["MixerRestHandler: /mixer/*"]
	protocol["ProtocolController: epochs and armed metadata"]
	registry["MixerPlugin: guild registry"]
	guild["GuildMixer: playback and transition state"]
	main["Lavalink main player"]
	secondary["Secondary player: overlap or sequential announcement"]
	analysis["TrackAnalysisService: isolated analysis player"]
	parallel["Parallel announcement players"]
	cache["AnalysisCaches: shared by track identifier"]
	bot -->|"HTTP commands"| rest
	rest --> registry
	registry -->|"getOrCreate by guild ID"| guild
	guild --> protocol
	guild --> main
	guild --> secondary
	guild --> analysis
	guild --> parallel
	analysis --> cache
	cache -->|"measurements"| guild
	protocol -->|"op: mixer through main socket context"| bot
```

The bot stores the full queue and chooses its next item. The plugin stores one
armed next track, not a copy of that queue. Initial playback uses Lavalink's
normal player API. Later server-driven advancement consumes the armed slot.
`MixerAdvancedEvent` tells the bot to update its local queue.

The main player belongs to Lavalink. `MixerEvents.onNewPlayer()` attaches it to
the guild mixer via `MixerPlugin.attach(player)`, and `MixerEvents.onDestroyPlayer()`
removes it via `MixerPlugin.removeIfMain(guildId, player)` atomically under
`GuildMixer.lock`. If a mixer is already destroyed when `attachMain` runs,
`attach` removes the stale registry entry and creates a fresh mixer. The secondary
and analysis players are created as needed and do not own Discord voice
connections. Each parallel announcement has its own player. A crossfade handoff
clones the incoming track into the existing main player. It does not replace the
Lavalink player with the secondary player.

The registry is process-wide, while player state and protocol state are per
guild. Analysis caches are shared across guilds. Destroying an obsolete player
from an old session does not remove a mixer attached to a newer player.
`GuildMixer.destroy()` sets a `destroyed` flag under `lock`; secondary and
parallel overlay creation, overlap start, and `TrackAnalysisService` refuse to
create new players once destroyed, and an in-flight analysis scan aborts without
caching results. `MixerPlugin.destroy()` sets a shutdown flag that rejects
concurrent `getOrCreate` calls.

## Ownership and execution

| Component | Responsibility |
| --- | --- |
| `MixerPlugin` | Stores mixers by guild ID, guards shutdown against concurrent `getOrCreate` calls, and resolves encoded tracks or source identifiers. |
| `MixerEvents` | Attaches new Lavalink players via `MixerPlugin.attach` and atomically removes a mixer via `MixerPlugin.removeIfMain` when its attached main player is destroyed. |
| `GuildMixer` | Owns main-player binding, next-track slots, normalization gains, the poll decision, and the gapless advance. It owns both locks and composes the components below. |
| `MixerSettings` | Holds a guild's runtime-adjustable settings as volatile fields shared by every component. |
| `SubDeck` | Owns the single secondary player, its siphon and tempo factory, and the main/sub gain ramps. |
| `CrossfadeEngine` | Prepares and starts an overlap on the deck, drives the fade gains, and performs the handoff or abort. |
| `OverlayController` | Owns the announcement queue, the sequential overlay on the deck, and parallel overlay slots. |
| `FeederElection` | Elects the `MixerFilter` instance that feeds the mixer and watches the filter heartbeat. |
| `TransitionEffectBus` | Owns the automix reverb, echo, noise riser, and tape stop state and their ringing tail. It belongs to the guild mixer, not to a filter, so the tail survives the new filter chain Lavaplayer builds at a handoff. |
| `SpatialProcessor` | Owns the binaural spatial stage (`SpatialRenderer`, `FocusStage`, or `HrirStage`) and its room tail, for the same reason. |
| `ProtocolController` | Owns protocol state, armed-track metadata, JIT requests, and the ordered action executor. |
| `EpochGate` | Tracks the current epoch, reset grace window, and recent request fingerprints. |
| `AnalysisCoordinator` | Schedules each guild's analysis scans one at a time, defers warmups and retries, and writes results to `AnalysisCaches`. |
| `TrackAnalysisService` | Owns a separate analysis player and capture filter for each guild. |
| `AnalysisCaches` | Shares identifier-keyed measurements across guilds. |

`MixerPlugin` schedules `drain()` every 20 ms and `poll()` every fifth tick.
The same scheduler checks analysis retries and queued announcements.
A fixed analysis pool has `analysisThreads` workers, clamped to 1–8.
Each protocol controller has a single scheduled executor named `mixer-v2-action`
for ordered actions and delayed JIT notifications.

Audio filter callbacks and player event callbacks also access mixer state.
The system is not confined to the protocol executor. `GuildMixer.lock` guards
compound state transitions, with volatile fields and atomics for selected values.
`CrossfadeEngine`, `OverlayController`, and `AnalysisCoordinator` hold no lock of
their own. Each receives `GuildMixer.lock` through its host interface
(`CrossfadeHost`, `OverlayHost`, `AnalysisHost`), and a member named `...Locked`
must be called with that lock held, whichever class declares it.
The outer `playerMutationLock` serializes main-player mutations across handoff,
gapless advance, and override. Acquiring it while holding `lock` violates the
documented lock order.

Player operations that can trigger callbacks occur outside the state lock in
the transition paths. Epoch, sequence, generation, and track-identity checks
reject work superseded while that lock was released.

### Execution contexts

| Context | Work performed | Coordination |
| --- | --- | --- |
| REST request thread | Parse requests, check epochs, accept arms and settings | Guild state lock around compound changes |
| `mixer-v2-action` | Ordered overrides, callback recovery, overlap preparation, and delayed JIT dispatch | Player-mutation lock and state rechecks for main-player changes |
| `mixer-loop` | Drain secondary frames every 20 ms, poll every fifth tick, retry analysis, start announcements | Plans state changes before callback-producing operations |
| `mixer-analysis` pool | Decode clones, measure silence and loudness, extract BPM and features | One active analysis per guild, shared worker limit across guilds |
| Lavaplayer callbacks | Track start, end, stuck, and failure handling | Identity and generation checks reject obsolete work |
| PCM filter callback | Advance the elected feeder's sample clock, apply gains, consume queues, mix, forward PCM | Atomics, gain snapshots, and bounded queue operations |

The shared scheduler is not a worker per guild. A slow operation on that scheduler
can delay other guilds, which is why analysis decoding runs on the separate pool.
`analysisThreads` limits concurrently running workers. It does not guarantee that
every submitted analysis starts immediately.

### Player-mutation lock order

```mermaid
flowchart TD
	plan["Under guild lock: capture track, epoch, sequence, and generation"]
	release["Release guild lock"]
	mutation["Acquire playerMutationLock"]
	recheck["Acquire guild lock briefly and recheck the captured state"]
	valid{"Still current?"}
	operate["Release guild lock, then call player.play or player.stop"]
	abort["Release locks and discard obsolete work"]
	finish["Release playerMutationLock"]
	plan --> release --> mutation --> recheck --> valid
	valid -->|"yes"| operate --> finish
	valid -->|"no"| abort
```

This diagram describes the main-player mutation paths, not every method in the
class. Never acquire `playerMutationLock` while holding `GuildMixer.lock`.
The reverse order is allowed for a short recheck. `play()` and `stop()` can
synchronously trigger player callbacks, so invoking them under the state lock
would make callbacks part of the locked transition.

An epoch rejects older client work. `advanceSeq` distinguishes playback advances.
Slot revisions and sub-player generations distinguish replacements within those
operations. Track-object identity prevents a transition planned for one main
track from handing off after another track has replaced it. These checks have
different scopes and are not interchangeable.

## Audio flow

```mermaid
flowchart LR
	mainDecoder["Main decoder"] --> mixer["MixerFilter"]
	mixer --> downstream["Downstream Lavalink filters"] --> opus["Opus output"] --> voice["Discord voice"]
	subDecoder["Secondary decoder"] --> tempo["TempoStretcher when configured"]
	tempo --> siphon["SiphonFilter"]
	siphon --> subQueue["SiphonQueue: PCM and source progress"] --> mixer
	siphon --> subBuffer["Secondary frame buffer"]
	pump["mixer-loop: provide and drain"] -.-> subBuffer
	overlayDecoder["Parallel overlay decoder"] --> overlayQueue["Per-overlay PCM queue"] --> mixer
	analysisDecoder["Analysis decoder"] --> analysisTap["Analysis capture queue"] --> measures["Silence, loudness, BPM, features"]
	measures -.->|"metadata only"| plans["Transition planning"]
```

Solid arrows carry audio or analysis data. Dashed arrows describe pumping or
metadata. Analysis PCM does not feed the live secondary queue. Draining a
secondary player's output advances its decoder even though its own encoded
frames are not sent to Discord.

The main decoder sends PCM through `MixerFilter` and then downstream toward
Lavalink's output. The secondary decoder sends PCM through an optional
`TempoStretcher` and `SiphonFilter`. The siphon copies PCM into `SiphonQueue`
while also forwarding audio to its own downstream frame buffer. The scheduler
drains secondary output so decoding continues.

`MixerFilter` consumes captured secondary PCM, applies the main and secondary
gains, adds parallel overlays, and forwards the result. The mixing path uses
a soft limiter above an absolute amplitude of 0.9. Main-only attenuation has
a separate path. Idle audio passes through unchanged.

With `spatial.enabled`, the finished music mix then goes through
`SpatialProcessor`: the direct signal stays in place, and virtual surround,
height, and early-reflection sources (each with an interaural delay and
head-shadow filter per ear) plus a short diffuse tail are added on top. Only
content above 180 Hz feeds them. The stage adds no latency, so the playback
positions are unaffected. `MixerFilter` holds announcements back during the
mix and adds them after this stage, so they stay dry and keep their channel.
Level changes ramp over 150 ms; when off, the stage is skipped and output is
bit-identical to a build without it.

`HrtfLibrary` lists the built-in presets and the WAVs in the server's folder,
matches requested names against that list (never as paths), and shares each
loaded `HrirSet` between guilds. REST loads a set before taking the guild lock.
A running stage fades out before the new one fades in.

The presets `focus`, `vocal`, and `wide` (`FocusPreset`) run `FocusStage`. One
1024-point transform per 512 samples carries every step: three-band compression
and the tone curve (skipped with `spatial.tone` off), then a 2x2 matrix per
frequency band that keeps the center, pushes panned sounds outwards, and moves
ambience to the sides. The ambience goes through the measured path from ±110°
to both ears (`sides.wav`), and a little of `SpatialRenderer`'s room joins it. The
stage follows the input's loudness slowly and ends in `LookAheadLimiter`, which
lowers the level of loud masters rather than limiting them all the time.

A WAV from the folder runs `HrirStage` instead.
`SurroundUpmixer` splits the stereo mix into 5 speaker feeds per frequency bin
that add up to the input again (bass below about 140 Hz bypasses them; the
upmix is skipped for a 4-channel stereo device response), and
`PartitionedConvolver` convolves them with overlap-save in 512-sample blocks.
Here the direct signal goes through the responses too. `ToneMatch` equalizes
the average coloration out of surround sets when they load.

Both stages delay the audio: `FocusStage` by 1280 samples, `HrirStage` by one
block, or two with the upmixer. The lag is constant and outside the
playback-position math, so handoffs are unaffected; the stage is fed silently
before it fades in, so the lag opens no gap.

The filter is enabled per guild with `pluginFilters.mixer.guildId`. The ID is
a JSON string. The extension receives no player identity, so the ID binds
the filter to the guild registry. The filter looks up that registry on every
chunk, allowing a newly created or replacement mixer to receive audio.

Two filter chains can briefly refer to one guild during reconnects. Feeder
election lets only one chain consume the shared PCM and advance audio state.
Closing a filter retires its feeder ID.

`SiphonQueue` is bounded by samples per channel, rather than decoder chunks.
Overflow removes old queued audio, and underflow fills the missing portion
with zeroes. Its production capacity accounts for Lavaplayer frame-buffer prefill.
Each queued frame records the source-rate span attributed to its output. Native
output can be delayed, so the stretcher maintains a FIFO of submitted rate spans
rather than reading the most recently requested rate. Reads and discards use that
speed, so a later native failure does not reinterpret already queued audio
at the fallback speed.

At crossfade handoff, the incoming track is cloned into the main player.
Its seek position comes from consumed source samples plus its starting position.
Tempo-adjusted source progress differs from output sample count. Both differ
from decoder progress, which includes buffered audio not yet heard.
Secondary reads use output coordinates to account for bounded queue overflow.
Discarded source progress contributes to the handoff seek, but not to the audible
secondary sample counter. Underflow zero-fills without inventing source progress.

The main chain runs up to `frameBufferDuration` ahead of playback, so at the
handoff the outgoing executor's frame buffer still holds finished output: the
incoming track at full gain, mixed past the handoff point. `startTrack` stops
that executor, and the clone needs as long as its source takes to open and seek
before it produces a frame. On a remote source that time was heard as a gap.
`HandoffBridge` covers it. The plugin wraps Lavaplayer's frame-buffer factory;
without a pending bridge the wrapper only delegates. `CrossfadeEngine.doHandoff` freezes a
per-chunk map from main chain samples to consumed incoming source position
(`HandoffSourceMap`) before it changes any gains, then starts the clone with the
outgoing buffer armed on a thread-local. Inside `startTrack`, the wrapped factory
drains the outgoing frames mixed before the freeze, maps where they end to an
incoming source position, sets that as the clone's initial seek, and returns a
`BridgingFrameBuffer` that plays those frames first, retimed into the clone's
coordinates. The prefix survives the clone's own initial seek clear; after the
clone delivers a frame, any later clear or seek drops it. A bridged handoff skips
the mask ramp. Without a bridge (unseekable clone, no local outgoing buffer,
nothing buffered) the handoff seeks to the consumed source position and masks
as before.

The bridge only exists if the outgoing decoder was still mixing ahead of
playback. For remote incoming tracks, `decidePollLocked` hands off once the
crossfade is audible and the decoder has finished mixing through the fade end
(`chainPos >= xfadeEndSample`), turning the entire buffered crossfade plus any
post-fade headroom into the bridge. `bridgeSafeEndLocked` reserves only the
remainder `maxOf(500ms, minOf(handoffBridgeMs, frameBufferDuration - 500ms) - crossfadeMs)`
before the outgoing duration (default `handoffBridgeMs = 3500`; `0` disables
the bridge and early handoff). Local files keep audible-position handoff.
Unseekable incoming tracks fall back to gapless advance (`incoming_unseekable`).
Frame timecodes count samples after the main filter chain; `CrossfadeEngine`
clamps retimed prefix timecodes to `>= 0`. A downstream filter
that changes the sample rate, such as Lavalink's timescale, shifts the mapping
and can misplace the seam by a few tens of milliseconds.

Player end, stuck, and exception callbacks run while Lavaplayer holds its
`trackSwitchLock`. They enqueue recovery on the guild's protocol action executor.
Recovery acquires `playerMutationLock` there and rechecks player identity, epoch,
sequence, queue identity, and slot revision before acting. Listener registration
also runs outside the guild state lock. The PCM filter reads a published parallel
overlay snapshot and volatile sequential-overlay state without acquiring that lock.

Overlap preparation also uses the action executor. Poll schedules it up to two
seconds before the planned fade, and the worker waits up to two seconds for one
second of secondary PCM or a fully decoded shorter track. A separate clone feeds
the secondary player; the original queue slot remains available until commit.
Epoch, sequence, track, and slot checks cancel stale preparations. A late ready
source rebases the fade start to the current main sample coordinate, keeping the
planned handoff and shortening the remaining fade. This prevents `takeAt` from
discarding newly arrived PCM to chase a window that started before decoding.
The crossfade secondary pump pauses while at least one second of PCM is banked, so
early preparation does not drain into queue overflow before the fade. Chunks
crossing the fade start zero-fill their prefix without consuming incoming PCM.

At overlap planning, console diagnostics snapshot the cached outgoing tail and
incoming head measurements and configured matching limits. Once preparation
commits, one INFO line reports those inputs and the applied beat-match decision.
Progress, buffer starvation, late-start details, and handoff logs use DEBUG.
Failure and abort warnings remain enabled. Diagnostic formatting does not decode
audio or run another analysis pass.

### The three playback positions

| Position | Meaning | Used for |
| --- | --- | --- |
| Secondary decoder position | How far the decoder has produced, including buffered output | Diagnostics |
| Secondary output samples | Audio samples supplied on the output timeline | Audible output and overlap timing |
| Secondary source progress | Source samples represented by consumed or deliberately skipped queued output, adjusted for speed | Seek position at handoff |

For a source speed `r`, one output sample represents approximately `r` source
samples. The queue integrates that progress across rate spans:

```text
sourceSamples = sum(outputSamplesInSpan * sourceSpeedInSpan)
handoffMs = incomingStartMs + sourceSamples * 1000 / 48000
```

For example, four seconds of output at `1.02` speed represent 4080 ms of source
audio. A one-second linear recovery from `1.02` to `1.0` represents approximately
1010 ms more. The handoff is then about `incomingStartMs + 5090`, not the decoder's
possibly later position. This is an accounting example, not a measurement of
native stretcher latency or sample-exact WSOLA input positions.

The queue records progress in thousandths of a source sample to reduce repeated
rounding. Overflow advances its output/source cursor when dropping old data.
A read that needs to catch up advances the same cursor. Zero-filled underflow
does not invent source progress. Native processing can emit output after a
delay, so `TempoStretcher` attributes output to submitted rate spans in FIFO order.

### Crossfade lifecycle

```mermaid
sequenceDiagram
	participant Bot
	participant Protocol as ProtocolController
	participant Analysis as Analysis worker
	participant Guild as GuildMixer
	participant PCM as MixerFilter
	participant Main as Main player
	Protocol-->>Bot: MixerNeedNextTrackEvent
	Bot->>Protocol: arm encoded track, epoch, key
	Protocol->>Guild: Retain armed track and next slot
	Guild->>Analysis: Schedule clone analysis asynchronously
	Protocol-->>Bot: HTTP 200 ARMED
	opt Measurements available before planning
		Analysis-->>Guild: Cache grids, features, trim, and gain when available
	end
	Guild->>Guild: Poll and select a plan from available metadata
	Guild->>Guild: Seek and start the secondary track
	Guild-->>Bot: overlapStart
	loop Main PCM chunks
		PCM->>Guild: Claim feeder and advance output clock
		Guild-->>PCM: Gains and positioned secondary PCM
		PCM->>PCM: Mix and forward downstream
	end
	Guild->>Guild: Capture consumed source progress and validate handoff
	Guild->>Main: Play incoming clone at the handoff source position
	Guild-->>Bot: MixerAdvancedEvent
	Guild-->>Bot: overlapEnd
	Bot->>Bot: Commit local queue advancement
```

This is the overlap path. Analysis can finish after planning, or return no usable
grid. Playback does not wait indefinitely for a beat result. A gapless path
consumes the ready or pending track directly and emits `MixerAdvancedEvent`
without requiring an `overlapStart` event. The relative arrival of the HTTP arm
response and background analysis is not a readiness guarantee.

## Protocol v2

`MixerRestHandler` exposes `/mixer/*`. The full request and response reference
is [api/openapi.yaml](../api/openapi.yaml). `MixerEvents.kt` contains the helper
that sends custom WebSocket messages with `op: "mixer"` to the main player's session.

| State | Implementation meaning |
| --- | --- |
| `IDLE` | Protocol state has no active playback. |
| `PLAYING` | Playback can request a next track through the JIT window. |
| `ARMED` | An incoming track has been accepted; analysis may still be pending. |
| `NO_NEXT` | The client has declared that no next track is available. |

The protocol's armed slot and the mixer's pending/ready analysis slots are
distinct. `arm()` sets `ARMED` before scheduling analysis. It does not imply
that analysis is complete.

```mermaid
stateDiagram-v2
	[*] --> IDLE
	IDLE --> PLAYING: main track starts
	PLAYING --> ARMED: arm with a track
	PLAYING --> NO_NEXT: arm with isEmpty
	ARMED --> ARMED: replace the arm
	ARMED --> NO_NEXT: arm with isEmpty
	NO_NEXT --> ARMED: arm with a track
	ARMED --> PLAYING: handoff or invalidate
	NO_NEXT --> PLAYING: invalidate while a track plays
	PLAYING --> IDLE: playback ends without a next track
	ARMED --> IDLE: STOP override
	NO_NEXT --> IDLE: STOP override
	PLAYING --> IDLE: STOP override
```

This chart shows common control paths. Reset selects `PLAYING` or `IDLE` from
the attached main player. `PLAY_NOW` selects `PLAYING` and schedules a main-player
mutation. State changes, player mutation, PCM consumption, and event delivery
are separate steps. `ARMED` is not an additional audio player or an analysis state.

`checkJitWindow()` requests the next track when the known duration has at most
`crossfadeMs + 7000` ms remaining in simple mode, or
`crossfadeMs + automixPrefetchLeadMs` (default `20000` ms) in automix mode.
Single-pass analysis decodes faster than realtime, so this replaces the old
`2 * bpmScanMs + 7000` formula. Tracks shorter than that window wait until
`min(15000, duration / 3, duration - crossfadeMs - 2000)` ms has elapsed
(with a 500 ms settle delay only when firing below 500 ms).
The reset grace window can delay dispatch further. Sequence checks suppress
duplicate notifications and notifications for replaced tracks.

The bot answers with `/mixer/queue/arm`, invalidates a changed queue with
`/mixer/queue/invalidate`, and uses `/mixer/queue/override` for `STOP` or
`PLAY_NOW`. These operations and `/mixer/reset` require an `Idempotency-Key`.
Configuration endpoints do not require that header.

An arm can include `startPositionMs` for the incoming track. The protocol
controller validates it before recording the idempotency key and retains it
with the armed slot. Crossfade seeks the secondary decoder before prefill;
gapless seeks the next main track before play, including for a preserved
transition. Beat alignment cannot choose an earlier position. The handoff
position still comes from consumed secondary source samples plus that actual
start position. `/mixer/info` advertises support so clients can check each node.

An arm can also include `outgoingEndPositionMs` to mark the start of an
outgoing SponsorBlock outro as the effective content end. The overlap plan
starts the fade before that position and hands off there. Without an overlap,
the mixer advances the armed track at that position. The cutoff is tied to the
current track instance and cleared with the armed slot; an already passed
cutoff is ignored. `/mixer/info` advertises this capability separately.

`EpochGate` retains up to 64 recent request fingerprints per guild. It checks
existing keys before checking the reset window and epoch. A matching fingerprint
is a duplicate; a different fingerprint is a payload mismatch. `arm` checks
`EpochGate.peek` for already-recorded keys before validating `outgoingEndPositionMs`
against the live playing track, so retrying an already-accepted arm returns
`Duplicate` (or `PayloadMismatch`) even after the outgoing track has ended or
changed. When an `arm` must release `GuildMixer.lock` to abort an active
crossfade, it captures a control-command sequence number under `lock` and
rechecks it on re-entry; if another control command (`arm`, `invalidate`,
`override`, or `reset`) ran in the meantime, `arm` returns HTTP 409 `SUPERSEDED`
while leaving its idempotency key recorded. A new request with an epoch below
`lastKnownEpoch` is stale. Equal epochs are accepted. Fingerprints are
operation-specific strings, not hashes of the full JSON body.

Reset keeps the maximum of the previous and supplied epochs, clears prior
request keys, records its own key, and opens an optional grace window.
The default grace is 1500 ms and values above 60 s are capped. Idempotency is bounded, in-memory behavior,
not a durable exactly-once guarantee across restarts or cache eviction.

`MixerAdvancedEvent` reports server-driven advancement. The client must sync
its queue without independently starting the same next track. The bot wiring
guide requires `autoSkip: false`. Crossfade advances include a `handoffId`.

## Analysis and overlays

See [Single-Pass Analysis Pipeline](analysis-pipeline.md) ([한국어](analysis-pipeline.ko.md)) for the full design of single-open extraction, and [architecture.ko.md](architecture.ko.md) for the Korean translation of this document.

Silence detection, normalization, key detection, and automix (which turns on BPM analysis) default to disabled.
Analysis decodes through `TrackAnalysisService`, separate from live secondary
playback (`Live` sub playback and analysis never share a decoder instance). `AnalysisState`
serializes scans per guild, deduplicates retries (at most `MAX_FAILURE_RETRIES = 1` retry
after a `FAILURE_RETRY_COOLDOWN_MS = 5_000L` cooldown on hard errors, with a `250L` ms throttle
for busy-slot deferral), and tracks clean completions cleanly:
Pending tracks can advance without completed analysis when content ends, and
a successful scan with no usable beat grid marks completion rather than triggering
repeated decodes.

Every call to `TrackAnalysisService.analyze` opens `sub.playTrack(clone)` **at most once** per track:
- **Sequential single pass (`runSequentialSinglePass`):** used whenever loudness normalization is enabled, the track is non-seekable or unbounded/infinite, or a finite seekable track needing tail metrics is at most `SEQUENTIAL_MAX_MS` (10 minutes). One linear `0 -> EOF` decode feeds `NormalizationGain`, `SilenceAnalyzer`, head/tail BPM detectors (via a bounded `TailRingBuffer`), `KeyDetector`, and `TransitionFeatureAnalyzer` simultaneously.
- **In-flight seeked single open (`runSeekedSingleOpen`):** used for finite seekable tracks longer than 10 minutes when normalization is off (or finite key-only scans). A single active `sub` decoder jumps cleanly via `seekAndCollect` (`clone.position = ...` synchronized with `SiphonQueue.markSeekPerformed()` epoch counters) to collect head and tail windows without opening a second HTTP/source stream.

Clean EOF within `METADATA_EOF_DRIFT_MS` (2,000 ms) of container `duration` is accepted without tripping `incomplete_window`. A tail scan validates coverage against trimmed content end, including explicit tail reanalysis, so container metadata rounding or trimmed endings do not discard valid caches.

`AnalysisCaches` stores trim points, loudness, BPM, head/tail beat grids, and key estimates.
Each cache uses `BoundedCache(1000)` keyed by track identifier. The key does not include
guild settings; concurrent callers do not lock globally on cache keys, while `GuildMixer`
deduplicates per-guild queued work and merges missing fields via combined entrypoints:
- `onMainTrackStart` triggers at most one combined warmup (`requestPreanalysis(clone, includeNormalization = needsBaselineAnalysis)`).
- `backfillPlayingTrack` backfills any missing loudness, trim, head/tail BPM, features, or key on the currently playing main track in a single `analysisService.analyze(...)` call instead of sequential dedicated passes.

`NormalizationGain` measures K-weighted loudness and calculates linear gain.
Measurement filtering does not replace output PCM. Normalization defaults to
attenuation only. The gains are `GainRamp`s advanced only by the elected feeder.
A provisional opening estimate (`AnalysisCaches.normProvisional`, first 8s of
decoded audio) emits early before the full-track value in `AnalysisCaches.norm`;
only the full value marks normalization analysis complete. Late results ramp
over `NORM_RAMP_MS`. An unmeasured track inherits the current level.
The analysis pump pulls frames via `SiphonQueue` with no playback pacing sleep, so a
scan runs at decoder or network speed (about 600x realtime for local WAV in tests)
and occupies one analysis thread plus its decoder thread while it runs. Silence detection combines offline trim points with a realtime
tail detector on raw main PCM before gain application.

`TransitionFeatureAnalyzer` extracts bounded energy, rhythm stability, local chroma
key candidates and boundary candidates from the existing BPM PCM scans.
`KeyDetector` owns the shared chroma/profile estimator. Independent key analysis
uses a bounded head scan, reusing BPM PCM when its coverage is sufficient. Its
cache includes inconclusive results, so silence and ambiguous keys complete a
scan. REST snapshots include track identity and window coverage. These are local
major/minor estimates with heuristic confidence, not calibrated whole-song labels.
`AdaptiveTransitionPlanner` is the single planner for transitions. It consumes
`ExtendedBeatGrid` (with downbeat and merged phrase confidence) and `TransitionFeatures`,
generating a declarative `TransitionRecipe` and deriving the phase-snapped `CrossfadePlan`
from that recipe. A beat-synced recipe has three zones on the outgoing track:
Zone 1 (`preLeadMs`, the mix window before Deck B dequeues), Zone 2 (`overlapMs`, the
gain fade from `bStartMs` to `aEndMs`), and Zone 3 (`postTailMs`, the handoff tail).
`recoveryMs` is the incoming-only speed recovery that lives in Zone 3, after the overlap,
so it does not shorten the fade: at least four outgoing beats, plus about 300 ms per 1%
of tempo change (`recoveryMsFor`). A tight window shrinks it to fit a
2-beat fade, but not below 500 ms or 200 ms per 1%. Late prefill shifts the start by
whole outgoing steps instead of compressing the recipe timeline. `TempoEnvelope` runs on projected
output sample coordinates in the secondary producer, so decoding ahead does not shift
its schedule. Keeping the native delegate alive at unity avoids discarding its tail.
The default delegate is `LinkedTimescaleFilter`: one SoundTouch instance created with
the real channel count through lavadsp's `TimescaleConverter`, fed interleaved PCM.
lavadsp's own `TimescalePcmAudioFilter` runs one mono SoundTouch per channel, so each
channel picks its own WSOLA splice offset and the stereo image smears while stretching.
`TimescaleConverter` extends `native-loader`'s `NativeResourceHolder`, so the build
declares `native-loader` `compileOnly`; Lavalink ships it with lavadsp.
Exact native per-output input positions are unavailable: FIFO source integration
is tested to a tolerance, not claimed sample-exact WSOLA correspondence. The wire
labels (`beat_matched`, `short_crossfade`, `crossfade`, `preserve`) remain for
protocol-v2 compatibility while the one-line `crossfade` log reports the active
`strategy=` and metric confidences.

### Crossfade modes and automix axes

`crossfadeMode` is `simple` (a timed fade with `crossfadeCurve`, no recipe) or `automix`.
Gapless advance to the queued next track is not a mode; it always runs. `planCrossfadeLocked`
returns a plain `TrimTransition` window in simple mode and `planAutomixLocked` in automix mode:

1. The adaptive planner (or a plain window when the incoming track is missing or
   starts outside the analysed head; unseekable incoming tracks fall back to
   gapless advance) decides window, tempo sync, handoff, and recovery.
   Its recipes carry `fadeSamples`, the two-track fade, which is shorter than `totalSamples`
   by the incoming-only recovery.
2. `DOWNBEAT_CUT` keeps its recipe and reports `reportedAxes = fadeInCutOut / quickBassCut /
   none / none`; it has no room for axes.
3. Otherwise `AutomixAxisSelector` scores every eligible volume x EQ x filter x effect combination
   (625 at most). Gates depend on window length (`MID_GATE_MS` 2.5 s, `LONG_GATE_MS` 3.5 s),
   sync, key clash, and beat confidence; cross-axis bans remove combinations such as a cut-end
   effect with `overlap`. A per-axis repetition penalty from `TransitionMemory.historyAxes` applies
   only when the best alternative on that axis is within 0.15, and a deterministic seed breaks ties.
4. `AxisSelectionCache` (guarded by the guild lock) keeps one choice per `(outgoing, incoming,
   advanceSeq)` by track identity and re-checks the gates against current inputs before reuse, so
   repeated polls do not reshuffle. `TransitionMemory.recordAxes` runs once, when the overlap starts.
5. `AutomixRecipeBuilder` turns the axes into automations: volume ramps, `EqBandRamp`s, log-frequency
   `FilterCutoff` sweeps, `EffectSend` ramps, a `DryCut` for cut-end effects, and a `CutIn` gate. All
   numbers live in that file.

A recipe with `axes != null` takes the automix branch in `MixerFilter`; recipes without axes run the
original path unchanged (`SimpleModeGoldenTest` pins its output). `AutomixChainProcessor` (one per
filter, preallocated) applies, per chunk: filter sweeps, EQ (200 Hz LR4 two-band, or the 250 Hz / 2.5 kHz
`Crossover3BandLR4`), the effect send taken after normalization and before the fader, then the fader and
the 10 ms dry-cut and cut-in gates sample by sample, and finally the wet signal. It splits chunks into
1024-sample segments so nothing grows on the audio thread.

`TransitionEffectBus` moves through `IDLE`, `ACTIVE`, `DRAINING`, and a 30 ms `RELEASING`. It starts when
the recipe has an effect, drains once the recipe sample passes `fadeSamples` (the send is zero from there),
and ends when the tail bound is reached (1.2 s reverb; tape stop 30 ms fade; echo `min(8.7 x delay, 4 s)`; reverb and echo release over 0.5 s
linear release). The control side talks to it through OR-ed command bits (`requestRelease`, `setOwner`,
`requestReset`) so a burst of commands cannot lose one. A handoff calls `setOwner(clone)`; the tail
survives while the main track is the old outgoing track or that clone, and releases when anything else
plays, on stop, seek, abort, or destroy.

### Adaptive Automix Engine

`AdaptiveTransitionPlanner` selects and generates declarative `TransitionRecipe` specifications
across an uncertainty-margin multi-level decision waterfall:
- **Level 0 (Grid-Based):** When `ExtendedBeatGrid` confidence is sufficient (`bpmConfidence >= minConfidence`).
  - **Sync Domain ($\Delta_{\log} \le \text{margin}$):** Executes `PHRASE_MATCHED_BASS_SWAP` (up to a 32-beat fade, bass swapped at the fade midpoint) when both downbeats and phrases are confident (`downbeatConfidence >= 0.4`, `phraseConfidence >= 0.4`), degrading to `SHORT_BASS_SWAP` (up to 8 beats) or `BEATMATCHED_BLEND` (2/4/8/16-beat, phase-snapped) when metric boundaries are uncertain or for non-4/4 meters.
  - **Async Domain ($\Delta_{\log} > \text{margin}$):** Executes `DOWNBEAT_CUT` when both downbeats are confident and energetic, otherwise an `ABSOLUTE_FALLBACK` plain crossfade at native tempo (`tempo_diff_exceeded`). A missing or weak incoming grid takes the same crossfade with `missing_incoming_grid` or `low_confidence_incoming_grid`. Echo Out was removed: listeners heard its level rise suddenly and then drop.
- **Rhythm gate:** When a sync would stretch the incoming track, a rhythm stability below `SYNC_MIN_RHYTHM` (0.35) on either side yields an `ABSOLUTE_FALLBACK` crossfade at native tempo with reason `unstable_rhythm`. Such grids usually fit a soft intro, and stretching to them drags the track without locking beats.
- **Grid confidence:** `TrackAnalysisService` treats a head or tail grid below `minConfidence` like a missing one. It retries further into the track and re-measures the end around the other end's tempo, keeping the more confident grid. A weak incoming grid that reaches the planner reports `low_confidence_incoming_grid` instead of `missing_incoming_grid`.
- **Level 1 (Degraded):** When beat grids are absent but envelope features are valid, executes a time-based high-pass `DEGRADED_FILTER_SWEEP` ($20\text{Hz} \to 3000\text{Hz}$).
- **Level 2 (Absolute Fallback):** When all metadata is missing or on buffer underrun, converges to an `ABSOLUTE_FALLBACK` plain crossfade that keeps the configured `crossfadeMs`, bounded by the outgoing content. The same fallback applies when no 2/4/8/16/32-beat fade fits `crossfadeMs` (reason `fade_window_too_short`); a non-positive `crossfadeMs` yields no overlap.
- **Fade curve:** The planner builds equal-power fade ramps. `GuildMixer` swaps them for the guild's `crossfadeCurve` (`TransitionRecipe.withFadeCurve`) and copies the curve into `CrossfadePlan.curve`, which the recipe-less path in `CrossfadeEngine.applyFadeGains` uses. The curve is frozen at planning, so a REST change never reshapes a running fade. The filter-sweep ramps stay linear.

In `MixerFilter`, real-time DSP automation runs with zero heap allocations during playback:
- **Dual LR4 Crossover (`CrossoverLR4`):** Both outgoing and incoming stereo audio streams pass through matched 4th-order Linkwitz-Riley filters (16 biquads total) at 200Hz. This guarantees identical group delay across both tracks, eliminating comb filtering while allowing low-frequency bass swap with 15ms smoothing ramps. When a recipe activates, the outgoing crossover is reset and pre-rolled with the last 100ms of main PCM from `RecentPcmBuffer`, so the first transition chunk starts from settled filter state without per-chunk work during normal playback.
- **High-Pass Filter Sweep (`PcmBiquadFilter`):** Executes `FilterCutoff` sweeps in place on the outgoing stream during degraded transitions.
- **Recent PCM ring (`RecentPcmBuffer`):** Pre-allocated 100 ms stereo ring that continuously banks main audio (reset on seek) for the crossover pre-roll.
- **Transition Memory (`TransitionMemory`):** Tracks the recent history of applied transition strategies per guild and applies multiplicative penalties to shift between viable candidates and prevent consecutive mechanical repetition. `rank` adds a deterministic track-pair bonus below 0.10, so penalized near-ties resolve differently per track pair while a clear planner preference (score gap ≥ 0.15) always wins.

When BPM analysis finds a grid at only one end of a track, `TrackAnalysisService` re-measures the other end on its already decoded frames within ±4% of the measured tempo. If that still fails, it projects tempo and beat phase only; downbeat and phrase confidence stay 0 because a downbeat extrapolated across the track can drift off the bar.

`requestPreanalysis` retains the latest warmup while another scan is queued or
active, and writes enabled silence, BPM, feature, and key caches — and for
seekable tracks up to `SEQUENTIAL_MAX_MS` (10 minutes) with silence or BPM enabled,
it also warms `AnalysisCaches.norm` in the same sequential single pass (`shouldWarmNormFor`)
so subsequent arming needs zero additional opens. It never arms, promotes, or changes
live gain. Current-track BPM and key analysis can run without a queued next track. Results are track-keyed; normal JIT
arming and epoch checks remain the authority for playback. Explicit preservation
is an optional arm field included in the idempotency fingerprint, never a global
sticky album mode.
`TempoStretcher` applies producer-side speed changes using lavadsp. Low confidence,
incompatible tempos, and unavailable grids can fall back to ordinary crossfade.
Native stretching failures fall back to forwarding unstretched PCM.
Beat phase is not a musical downbeat. Beat matching has no switch of its own: tempo
analysis and matching follow `crossfadeMode == AUTOMIX` while crossfade is enabled
(`MixerSettings.automixActive`).

`BpmDetector` normalizes energy and spectral analysis levels, retains local
autocorrelation tempo candidates, and fits each candidate's period/phase with WLS.
Tempo selection combines duration-aware accent periodicity, coverage of those
accents by the fitted grid, and a log-tempo prior. Coverage favors the faster
of two octave-related grids, so a winner of 155 BPM or more is checked against
its doubled period: when the events between the slower beats are much weaker
than those on them, they are subdivisions and the slower reading wins. Onset timing weights remain
separate from metrical salience. Nearby integer BPM values are accepted only when the same assigned onsets support their residual.
The first energy onset remains distinct from fitted grid phase. Confidence is
periodicity, not metrical-level certainty. The detector remains pure Kotlin/JVM;
its [research and calibration notes](bpm-detector-design.md) describe policy values
and the strong-hi-hat octave regression checks. The default scan stays at 30 seconds.

Sequential announcements share the secondary player with crossfades.
An announcement waits while a crossfade is prepared, running, or still
stopping and resetting the deck after its handoff. The secondary listener
finishes an overlay only on its own track's end, and teardown stops the
secondary player only while it still plays the track being torn down.
`AnnouncementQueue` defers track resolution until playback and can requeue
an item if the secondary player becomes busy. Parallel announcements own
separate players, queues, and gain ramps. Their count defaults to four and
is clamped to 1–16 per guild.

Each announcement carries an optional `gain` (default 1.0, clamped to [0, 4] by
`GuildMixer.sanitizeAnnounceGain`). It is the target of the overlay's own fade-in
ramp (`subGain` for sequential, `OverlaySlot.ramp` for parallel) and is independent
of the music duck on `mainGain`. Normalization stays unity for overlays.

The music duck is per announcement: `SubDeck.duck` holds the level of the
announcement that started last. A track that starts, or a crossfade that hands
off, while an announcement plays ramps to that level, not to the configured
default. During a crossfade, both tracks' fade gains and the effect tail are
multiplied by it, so a parallel announcement keeps the music ducked throughout.
`MixerFilter.softLimit` still bounds the summed output.

### Announcements on an idle main player

Lavaplayer runs the filter chain only while a track plays, and `MixerFilter` is the only place overlay PCM is mixed. With no main track the siphons are never read, so an announcement would stay silent and `overlayActive` would never clear. `GuildMixer.maintainIdleCarrier()` runs on the shared scheduler before `maybeStartAnnouncement` and covers this:

- It starts a `SilenceAudioTrack` with `startTrack(track, noInterrupt = true)` when the main player has no track, is not paused, and an announcement is queued, resolving, or audible. `noInterrupt` means a bot track started in the meantime always wins.
- The carrier is paced to real time with a 100 ms lead. A free-running decoder would pull the secondary PCM through the filter faster than it is decoded and zero-fill it.
- It stops with `stopTrack()` once nothing has needed it for `IDLE_CARRIER_GRACE_MS` (1 s). The grace bridges back-to-back announcements and lets the mixed tail play out. A stopped end reports reason `stopped`, never `finished`.
- A bot track replaces the carrier through Lavaplayer, so yielding is immediate. An overlay that is still audible keeps playing over the new track.
- `mainTrack()` hides the carrier. Transitions, JIT, analysis, tail watch and recovery use it instead of `playingTrack`, and `mainListener` ignores every carrier callback.

Lavalink emits TrackStart and TrackEnd for the carrier and the plugin API cannot suppress them, so the carrier is made distinguishable instead: identifier `lavalink-mixer:idle-carrier`, URI `mixer://idle-carrier`, stream. `SilenceSourceManager` is registered so Lavalink can encode and decode it. Lavaplayer has no compare-and-stop, so a bot track started in the microseconds between the identity check and `stopTrack()` would be stopped.

## Native DSP boundary (`mixer-native`)

Compute-heavy block DSP and offline analysis optionally run in the single Rust crate `mixer-native/` (`cdylib` + `rlib`, `panic = "unwind"`). `MixerNativeLoader` uses `dev.arbjerg:native-loader:0.0.1` (`compileOnly` in production) for platform detection and JAR resource lookup (`natives/linux-x86-64/libmixer_native.so`, `natives/linux-aarch64/libmixer_native.so`, and `natives/win-x86-64/mixer_native.dll`), then extracts the binary and calls `System.load` directly from the plugin classloader so JNI symbols bind to the same `PluginClassLoader` that defines `NativeBridge` (calling `NativeLibLoader.load()` directly binds the library to Lavalink's parent classloader instead). Releases ship no macOS binary, so macOS uses the Kotlin/lavadsp fallback; a local `-PbuildNative=true` build still works there.

- **Lifecycle and safety**: `MixerNativeLoader` verifies `ABI_VERSION` and compiled feature bits (`spatial`, `analysis`, `timescale`), enforces `-Dmixer.native.*` kill switches and startup `MixerConfig` flags, and exposes status via `GET /mixer/info`. `NativeBridge` carries common ABI/error symbols; domain bridges (`NativeSpatialBridge`, `NativeAnalysisBridge`, `NativeTimescaleBridge`) own per-module JNI calls using non-`internal` `@JvmStatic external` methods and reusable `DirectFloatBuffer`s (zero-copy `GetDirectBufferAddress`, bounds and alignment checked in Rust). `NativeHandle` pairs an `AtomicLong` pointer with an `AtomicInteger` (`CLOSED` bit + `inFlight` refcount) to prevent both double-free and use-after-free without locking audio threads. It counts callers but does not serialize them, so Rust guards each stateful handle with its own flag and returns `BUSY` to a second concurrent caller. All Rust entrypoints catch panics via `catch_unwind` and return negative `NativeError` codes; `NativeError.describe` adds the panic message to logs.
- **Accelerated domains and fallback**:
  - **Spatial**: `NativeFocusStage` and `NativeHrirStage` implement `SpatialStage` behind `SpatialProcessor`, keeping the 150 ms ramp and safe deferred retirement queue in Kotlin; `GuildMixer.destroyWhen()` closes `spatial` after releasing `lock`. Runtime errors fall back to Kotlin `FocusStage`/`HrirStage`. NaN or infinite input samples are treated as silence, and a block that still renders non-finite resets the native stage.
  - **Analysis**: `NativeAnalysisBridge` accelerates `BpmDetector` (unified single-pass result), `KeyDetector`, `TransitionFeatureAnalyzer` (bounded `32s` stereo direct buffer pool), and streaming `LoudnessMeter` (`feed`/`finish`/`close` closed in `runSequentialSinglePass` `finally`). Oversized buffers or failures fall back to Kotlin. `LoudnessMeter` is the exception: it streams, so a failure after it has started yields no loudness for that scan.
  - **Timescale**: `NativeTimescaleFilter` implements `TimescaleControlFilter` with multichannel SIMD WSOLA and exact per-chunk `sourceMilliSamples` routed to `SiphonFilter.processExact(...)` bypassing `pendingRates`. This progress is signed: WSOLA may splice backward and replay source audio, so a chunk can report negative progress. It is exact at hop boundaries (256 samples at 48 kHz) and interpolated inside a hop. Initialization failure falls back to `LinkedTimescaleFilter` (SoundTouch), and mid-stream failure falls back to unstretched passthrough while preserving already queued `SiphonQueue` spans.

## Version and design references

- `/mixer/info` returns the version resolved from the packaged plugin
  descriptor, which Gradle fills from the build version; the value matches the
  running JAR.
- The beat-matching plan describes work that is already implemented. Current
  source and tests establish what is present.

A late-starting overlap compresses the recipe timeline into the remaining window, so the outgoing gain still reaches zero at the planned handoff. The poll loop waits at most 2 s for incoming analysis before planning with whatever is cached. A `CrossfadePlan` carries its own `TransitionRecipe`, so a re-plan between polls cannot swap the recipe an overlap activates. When one end of a track has no measurable pulse, the other end's tempo is projected with beat phase moved into the target window, and features computed on that projected grid drop their phrase fields.
