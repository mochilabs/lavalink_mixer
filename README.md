# lavalink_mixer

[English](README.md) | [한국어](README.ko.md)

[![Release](https://img.shields.io/github/v/release/mochilabs/lavalink_mixer?color=blue&label=release)](https://github.com/mochilabs/lavalink_mixer/releases/latest)
[![License](https://img.shields.io/badge/license-Apache--2.0-green)](LICENSE)
[![Lavalink](https://img.shields.io/badge/Lavalink-v4-orange)](https://github.com/lavalink-devs/Lavalink)
[![Java](https://img.shields.io/badge/Java-17%2B-blue)](https://adoptium.net)

A Kotlin plugin for [Lavalink v4](https://github.com/lavalink-devs/Lavalink) that mixes audio on the server before Opus encoding.

- Crossfades with a selectable fade curve (equal power, linear, or s-curve) and server-managed advancement without overlap.
- An adaptive transition planner that picks one of six strategies per track pair: phrase-matched or short bass swap, beat-matched blend, downbeat cut, filter sweep, or a plain crossfade.
- An opt-in automix mode that also chooses a volume, EQ, filter, and effect mode (reverb, echo tails, or a tape stop) for each pair.
- Beat matching with 2- to 32-beat fades, temporary tempo adjustment, and recovery to the incoming track's original speed.
- Bass swaps on a matched 4th-order Linkwitz-Riley crossover, so the two low ends trade places without comb filtering.
- Transition memory that avoids repeating the same strategy back to back in a guild.
- Leading and trailing silence trimming, plus realtime tail-silence detection.
- EBU R128 loudness measurement and attenuation toward a configurable target, defaulting to -14 LUFS.
- Opt-in spatial audio for headphones: four presets plus your own HRTF files.
- Sequential or parallel announcement audio with music ducking and stereo-channel selection.
- Protocol v2 queue coordination with epochs and idempotency keys.

The plugin requires no Lavalink source changes. Analysis runs in Kotlin/JVM on a separate decoder. Tempo stretching uses the host's `lavadsp` native support and falls back to unstretched PCM if native processing fails. Release JARs also bundle an optional Rust library for Linux (x86-64, ARM64) and Windows (x86-64) that takes over spatial audio, analysis, and tempo stretching; other platforms keep the implementations above. Lavalink, Lavaplayer, and lavadsp are supplied by the server.

## Documentation

| Topic | English | 한국어 |
| --- | --- | --- |
| REST & WebSocket OpenAPI schema | [openapi.yaml](api/openapi.yaml) | — |
| Bot integration guide (Protocol v2) | [examples/lavalink-client/README.md](examples/lavalink-client/README.md) | [examples/lavalink-client/README.ko.md](examples/lavalink-client/README.ko.md) |
| Migrating to crossfade modes and `PATCH /mixer/{guildId}` | [docs/migration.md](docs/migration.md) | [docs/migration.ko.md](docs/migration.ko.md) |
| Architecture, locks, and mixing graph | [docs/architecture.md](docs/architecture.md) | [docs/architecture.ko.md](docs/architecture.ko.md) |
| Single-pass analysis pipeline | [docs/analysis-pipeline.md](docs/analysis-pipeline.md) | [docs/analysis-pipeline.ko.md](docs/analysis-pipeline.ko.md) |
| Build, test matrix, and release workflow | [docs/development.md](docs/development.md) | [docs/development.ko.md](docs/development.ko.md) |
| BPM extraction & calibration | [docs/bpm-detector-design.md](docs/bpm-detector-design.md) · [docs/bpm-calibration.md](docs/bpm-calibration.md) | [docs/bpm-extraction.ko.md](docs/bpm-extraction.ko.md) |
| Adaptive transition calibration | [docs/adaptive-calibration.md](docs/adaptive-calibration.md) | — |

## Quickstart

### 1. Install the plugin

Download `lavalink_mixer-<version>.jar` from [Releases](https://github.com/mochilabs/lavalink_mixer/releases), place it in Lavalink's `plugins/` directory, and restart Lavalink. You can also [build the JAR locally](#build-from-source).

Check `GET /mixer/info` with Lavalink's `Authorization` header to confirm the plugin loaded. It returns the running JAR version, `protocolVersion: 2`, and supported position options.

This checkout compiles against Lavalink plugin API 4.2.2, Lavaplayer 2.2.6, and lavadsp 0.7.8, targeting JVM 17. Use a compatible Lavalink server.

### 2. Enable the filter for each player

Before playback, use Lavalink v4's [Update Player endpoint](https://lavalink.dev/api/rest#update-player):

```http
PATCH /v4/sessions/{sessionId}/players/123456789012345678
Authorization: <Lavalink password>
Content-Type: application/json

{
	"filters": {
		"pluginFilters": {
			"mixer": {
				"guildId": "123456789012345678"
			}
		}
	}
}
```

Use the Lavalink session ID from the WebSocket `ready` message. Updating `filters` replaces the player's filter configuration, so include any other filters you need and retain `pluginFilters.mixer` on later updates. Reapply it when creating a replacement player.

Keep guild IDs as JSON strings. Discord snowflakes can exceed JavaScript's safe integer range. The mixer routes use `/mixer/*` on the same server, without the `/v4` prefix.

### 3. Connect the bot's queue handling

Start the first track through your Lavalink client and disable client auto-advance, such as `autoSkip: false` in lavalink-client. Forward custom `op: "mixer"` WebSocket messages to your bot handler.

On `MixerNeedNextTrackEvent`, arm the next track through `/mixer/queue/arm`. On `MixerAdvancedEvent`, update the bot's queue and now-playing state. The server has already started that track. Client `trackEnd` handlers must also leave advancement to the server.

Implement the [protocol v2 flow](#queue-protocol-v2) before relying on automatic transitions. Enabling the filter alone does not provide a next track.

## Server defaults

Set startup defaults in Lavalink's `application.yml` under `mixer:`:

```yaml
mixer:
  # Crossfade and initial fade-in
  crossfadeEnabled: true
  crossfadeMs: 5000
  crossfadeCurve: EQUAL_POWER   # EQUAL_POWER, LINEAR, or S_CURVE (simple mode only)
  crossfadeMode: SIMPLE         # SIMPLE or AUTOMIX
  fadeInMs: 300
  handoffBridgeMs: 3500
  automixPrefetchLeadMs: 20000  # how early automix asks for the next track (5000 to 120000)

  # Announcement ducking and concurrency
  duckLevel: 0.2
  duckFadeMs: 300
  maxParallelOverlays: 4

  # Loudness normalization
  normalizationEnabled: false
  targetLufs: -14.0

  # Spatial audio (binaural, for headphones)
  spatialEnabled: false
  spatialIntensity: 0.7         # 0.0 to 1.0
  spatialHrtf: aura             # default preset: aura, focus, vocal, wide, or a file name
  spatialTone: true             # let focus, vocal, and wide shape tone and loudness
  spatialHrtfDir: hrtf          # folder with your own HRTF WAV files

  # Silence trimming
  silenceSkipEnabled: false
  silenceThresholdDb: -60.0
  silenceMinSoundMs: 120
  silenceHeadScanMs: 15000
  silenceTailScanMs: 15000
  tailConfirmMs: 1000

  # Tempo analysis and beat matching (used by crossfadeMode: AUTOMIX)
  bpmScanMs: 30000
  maxTempoChange: 0.08
  beatmatchMinConfidence: 0.30

  # Musical key estimation
  keyDetectionEnabled: false
  keyScanMs: 30000

  # Shared analysis worker pool
  analysisThreads: 2

  # Optional Rust acceleration (bundled for Linux and Windows; otherwise Kotlin/lavadsp is used)
  nativeEnabled: true
  nativeSpatialEnabled: true
  nativeAnalysisEnabled: true
  nativeTimescaleEnabled: true
```

`PATCH /mixer/{guildId}` overrides the per-guild settings listed in the [API tables](#rest-api). Worker count, ducking-ramp duration, the parallel-overlay limit, initial fade-in, and the tempo-analysis tuning values (`bpmScanMs`, `maxTempoChange`, `beatmatchMinConfidence`) have no REST setter. `analysisThreads` is clamped to 1–8, and `maxParallelOverlays` to 1–16.

Crossfade defaults to enabled in `simple` mode. Silence trimming and normalization default to disabled, and so does `automix`, because each needs extra decoding of every preloaded track. Gapless advance to a queued next track is always on.

When the incoming track is not a local file, it reopens its stream at the handoff. Audio that is already mixed plays meanwhile, so a slow source does not cut out. `handoffBridgeMs` is how much of that audio to aim for, limited to `frameBufferDuration` minus 500 ms. The buffered crossfade counts toward it, so the crossfade ends before the outgoing track's end by only what is missing, and by at least 500 ms. `0` keeps the full window and accepts a short gap on slow sources. It has no REST setter.

## Transitions and audio processing

### Enable spatial audio

```http
PATCH /mixer/123456789012345678
{"spatial":{"enabled":true,"intensity":0.7}}
```

By default the plugin upmixes the stereo music to virtual speakers behind and above the listener, adds the early reflections of a small room, and renders them to two channels with a head model. It applies to the current track within 150 ms, runs through crossfades, and needs no extra decode. `intensity` is clamped to 0–1. Vocals and bass stay centered, and announcements stay dry.

#### Choose a preset or HRTF

An HRTF describes how sound from each direction reaches the two ears. List the available ones, then select one by name per guild:

```http
GET /mixer/hrtfs

PATCH /mixer/123456789012345678
{"spatial":{"enabled":true,"hrtf":"focus"}}
```

| Preset | Sound | Delay |
| --- | --- | --- |
| `aura` | Height and room effects around the untouched original. Lowest CPU (default) | None |
| `focus` | Spreads instruments apart around a steady center, with a lively tone. Start here for music | 27 ms |
| `vocal` | Like `focus`, with the center brought forward and less bass | 27 ms |
| `wide` | Like `focus`, as wide as it gets | 27 ms |

`focus`, `vocal`, and `wide` track where the dominant sound sits between left and right in 24 frequency bands. Sounds near the center stay put, panned ones move further out, and ambience goes to the sides. They also compress the music, shape its tone, and make it up to 3.5 dB louder; peaks are limited, and masters that are already loud are turned down instead. `{"spatial":{"tone":false}}` turns that part off and keeps only the spatial effect, for example when you use Lavalink's equalizer. `tone` has no effect on `aura` or your own files.

Instruments separate by stereo position and pitch. Those mixed to the same spot, usually vocals, kick, and bass, stay together; there is no AI stem separation.

To add your own, put WAV files in the folder `hrtf` in Lavalink's working directory (`spatialHrtfDir`). The name is the file name without `.wav`. New files appear without a restart, and a file named like a preset is ignored. Three layouts work, in PCM 16/24/32-bit or 32-bit float at 8 to 384 kHz:

| Channels | Content | Rendering |
| --- | --- | --- |
| 14 | HeSuVi 7.1 HRIR layout | The music is upmixed to 5.0: sounds keep their stereo position across the front three speakers, and ambience goes to the sides. The back pair is not used. Bass below about 140 Hz passes unchanged. `intensity` sets the amount of ambience. The set's overall coloration is equalized out. |
| 10 | FL, FR, FC, SL, SR, each as left ear then right ear | As above |
| 4 | Impulse responses of a stereo device, in the order L→L, L→R, R→L, R→R (input→output) | Left and right are convolved as they are, without an upmix. `intensity` has no effect above 0.25. |

`tools/capture_hrtf.py` measures a 7.1 headphone virtualizer running on your own computer and writes a 14-channel file; its header has the steps.

Responses are cut to 0.5 s and leveled to the input loudness. An unknown name or unusable file returns 400 and changes nothing; if the configured default `spatialHrtf` is unusable, the server logs a warning and uses `aura`. Your own files delay the audio by 21 ms (10 or 14 channels) or 11 ms (4 channels). An impulse response captures only the fixed, linear part of a device, not processing that adapts to the content.

The path from the sides to the ears in `focus`, `vocal`, and `wide` is derived from SADIE II, © University of York, under its own terms (Apache-2.0). Source and citation are in [NOTICE.txt](src/main/resources/mixer-hrtf/NOTICE.txt), which also ships inside the JAR.

This is not Dolby Atmos. Sources and Discord voice are stereo, so there are no Atmos objects to decode; the effect is a virtualization of the stereo mix. It is meant for headphones, and is weaker or colored on speakers and lost on mono output.

Turn off other headphone virtualization (Windows Sonic, Dolby Atmos for Headphones, a headset's virtual 7.1) while listening, or the effect is applied twice. Lavalink's own filters run after this plugin, so `rotation` and strong equalizer settings blur the image.

### Enable automix

Crossfade has two modes. `simple` is a timed fade with the configured curve. `automix` analyzes tempo, key, and energy of both tracks (one extra decode per preloaded track), beat-matches when the tempos allow it, and chooses how each transition sounds. Switch it with one partial update:

```http
PATCH /mixer/123456789012345678
Authorization: <Lavalink password>
Content-Type: application/json

{
	"crossfade": { "enabled": true, "durationMs": 6000, "mode": "automix" }
}
```

Automix needs crossfade enabled. Silence removal is independent: `silenceSkip.enabled` works with either mode and, when on, trims the outgoing track's silent tail before the fade window is placed.

| Setting combination | Behavior |
| --- | --- |
| Nothing enabled | Gapless advance only |
| `silenceSkip` only | Gapless advance, silence trimmed |
| `crossfade` simple | Timed fade with `curve` |
| `crossfade` automix | Tempo-aware fade with EQ, filter, and effect choices |
| Either crossfade mode with `silenceSkip` | The same, over the trimmed window |

### How automix shapes a transition

The planner below decides the window, whether the tracks can be tempo-synced, and the handoff. Automix then picks one mode on each of four independent axes for the pair, from tempo confidence, key clash, energy trend, and how abruptly the outgoing track ends:

| Axis | Modes (wire values) |
| --- | --- |
| Volume | `smoothCrossfade`, `overlap`, `fadeInFadeOut`, `cutInFadeOut`, `fadeInCutOut`, `centerCut`, `linearCrossfade`, `fadeInFastOut`, `fadeInCutOutBarBefore`, `overlapCutOutBarBefore` |
| EQ | `centerBassSwap`, `endBassSwap`, `startBassSwap`, `threeBandFade`, `quickBassCut`, `none`, `longBassCut`, `bassFadeOut` |
| Filter | `none`, `lowpassOut`, `lowpassIn`, `lowpassInLowpassOut`, `lowpassInHighpassOut`, `highpassIn`, `highpassOut`, `highpassHalfOut`, `highpassInHighpassOut`, `highpassInLowpassOut`, `noiseOutEnd`, `resonantLowpassOut`, `distanceOut` |
| Effect | `none`, `reverbOutCenter`, `reverbCutEnd`, `reverbOutEnd`, `echoHalfCutEnd`, `echoHalfOutEnd`, `echoThreeQuarterCutEnd`, `echoThreeQuarterOutEnd`, `echoOneCutEnd`, `echoOneOutEnd`, `delayHalfCutEnd`, `delayThreeQuarterCutEnd`, `tapeStop`, `echoFreeOutEnd` |

Longer windows unlock more modes (every EQ mode except `quickBassCut` needs 2.5 s, three-band fades and dual sweeps 3.5 s, and a window under 2.5 s only gets `quickBassCut`). `centerCut`, `fadeInCutOutBarBefore`, and `overlapCutOutBarBefore` cut the outgoing track once (mid-window, or one bar before the end); when a cut-end effect also asks for a cut, the earlier one wins. `tapeStop` slows and stops the outgoing track over the last second or so and needs no tempo, but only pairs with a volume mode that cuts it (`fadeInCutOut`, `fadeInCutOutBarBefore`, `overlapCutOutBarBefore`) and with no low-pass or high-pass on the outgoing track. `tapeStop` and `reverbOutEnd` keep the incoming track silent until the effect is nearly over (75% of the way through the stop, 80% of the window for the reverb) and then bring it in, so the effect is heard on its own first; both therefore only pair with `eq: none`. Some combinations are never chosen, for example a cut-end effect with the `overlap` volume mode, `centerCut` with any effect, `threeBandFade` with a low-pass on the incoming track, or a high-passed incoming track with an EQ that removes the outgoing bass early (its own bass only arrives in the last third). Each axis remembers the last few picks in the guild, so a repeat is penalized only when a nearly-as-good alternative exists. The choice is fixed once per track pair, so the poll loop cannot reshuffle it. `DOWNBEAT_CUT` keeps its 10 ms bar-line cut and reports `fadeInCutOut` / `quickBassCut` / `none` / `none`.

`noiseOutEnd` high-passes the outgoing track (20 Hz up to about 1 kHz) and adds a white-noise riser over the last two bars (one bar, or the last 60% of the window, when two do not fit) that brightens as it grows and cuts off at the end of the window. It needs a trusted tempo and a window of 3.5 s or more, is picked when an unsynced pair ends abruptly, and is never combined with another effect, `centerCut`, or an overlapping volume mode.

Three modes need no tempo at all and are the fallbacks when the beat grid is unsure (a window of 2.5 s or more): `resonantLowpassOut` is the low-pass sweep with a resonant peak (Q 3), so the closing filter is clearly heard; `distanceOut` low-passes the outgoing track down to 1.5 kHz and adds a short, quiet reverb (RT60 0.6 s), so the music seems to move away (it takes the effect slot, like the riser); `echoFreeOutEnd` is a fixed 360 ms echo that rises over the last 1.2 s and rings on for a few repeats, each darker than the last.

Echo and delay modes set their repeat time from the outgoing beat (a half, three quarters, or one beat; `delay*` modes use less feedback and no filter in the loop, so the repeats stay bright). They need a trusted tempo and an unsynced pair, and the three-quarter and one-beat modes only run when the delay stays under 650 ms (a one-beat echo needs about 92 bpm or more). `*CutEnd` modes cut the outgoing track near the end and let the repeats carry on; `*OutEnd` modes keep the send rising to the end. The same family is not picked twice in a row when a nearly-as-good alternative exists.

Reverb and echo tails keep ringing across the handoff to the incoming track and stop when the track changes, playback stops, or the overlap aborts. The `overlapStart` event and the Lavalink log line for each crossfade name the chosen axes and the inputs behind them.

### How a transition is chosen

Analysis extracts head and tail beat grids (tempo, beat phase, downbeat and phrase confidence) and local transition features (energy, rhythm stability, key). `AdaptiveTransitionPlanner` turns them into one declarative recipe per track pair, trying the most precise strategy first and degrading when the evidence is weaker:

| Situation | Strategy | Wire `transitionKind` |
| --- | --- | --- |
| Tempo stretch needed, but either side's rhythm stability is below 0.35 (soft intro, rubato) | `ABSOLUTE_FALLBACK` at native tempo, reason `unstable_rhythm` | `short_crossfade` |
| Tempos compatible, downbeats and phrases confident | `PHRASE_MATCHED_BASS_SWAP`: up to a 32-beat fade, bass swapped at the fade midpoint | `beat_matched` |
| Tempos compatible, downbeats confident | `SHORT_BASS_SWAP`: up to an 8-beat fade with a bass swap | `beat_matched` |
| Tempos compatible, bar boundaries uncertain or non-4/4 | `BEATMATCHED_BLEND`: 2-, 4-, or 8-beat phase-snapped fade | `beat_matched` |
| Tempos too far apart, both downbeats confident, high energy | `DOWNBEAT_CUT`: 10 ms cut on a bar line | `crossfade` |
| No usable grid, but valid features | `DEGRADED_FILTER_SWEEP`: high-pass sweep, up to 4 s | `crossfade` |
| Tempos too far apart otherwise, no usable incoming grid, no usable metadata, or no beat count fits `crossfadeMs` | `ABSOLUTE_FALLBACK`: plain crossfade at native tempo, using `crossfadeCurve` | `short_crossfade` |

Tempo comparison is octave-normalized (half and double time count as a match) and uses a deadband around `maxTempoChange`; inside the deadband, energy, rhythm, and key compatibility decide. Fade length never exceeds `crossfadeMs` minus the recovery period. When no 2-, 4-, 8-, 16-, or 32-beat fade fits, the planner uses a plain crossfade of the configured length and curve (`fade_window_too_short`). A `crossfadeMs` of zero or less produces no overlap.

During a matched transition the incoming track follows the outgoing tempo, then recovers to its original speed before handoff. `overlapMs` is the two-track fade duration, and `recoveryMs` is the incoming-only recovery period within the total transition window. Recovery lasts at least four outgoing beats and about 300 ms per 1% of tempo change, so the return to native speed is gradual. A short `crossfadeMs` shrinks it to keep room for a 2-beat fade, down to 500 ms or 200 ms per 1%. Stretching runs both channels through one stereo SoundTouch instance, so left and right are spliced together and the stereo image stays intact.

When two strategies are close, transition memory penalizes the ones used most recently in that guild, so consecutive transitions vary. A clear planner preference always wins.

If a track has a measurable pulse at only one end, the plugin re-measures the other end near that tempo, and otherwise projects the tempo with beat phase moved into the target window. Downbeat and phrase stay unverified in that case, so such a track cannot use a bass swap or downbeat cut.

If analysis for the incoming track is still running when the fade window opens, the mixer waits up to 2 seconds, then plans with whatever is cached. A fade that starts late is compressed so the outgoing track still reaches silence at the planned handoff. Native tempo-stretch failures fall back to an ordinary crossfade.

Confidence values and thresholds are heuristics that await calibration on representative music. See the [BPM design notes](docs/bpm-detector-design.md) for detector details and limits.

### Crossfade, silence, and normalization

Crossfades use the guild's `crossfadeCurve` and soft limiting above an absolute mixed amplitude of `0.9`. The overlap always lasts `crossfadeMs`; the curve only changes how loud each track is inside it:

| Curve | At ¼ of the fade (outgoing / incoming) | Effect |
| --- | --- | --- |
| `equalPower` (default) | 92% / 38% | Constant total power. Both tracks stay clearly audible for most of the fade, so a long fade can feel longer than its setting. |
| `linear` | 75% / 25% | Constant-rate gain. The summed level dips about 3 dB mid-fade. |
| `sCurve` | 84% / 16% | Each track stays near its starting level longer and the swap happens in the middle, so the loud overlap is shortest. The level dips about 3 dB mid-fade. |

The curve applies to plain and beat-matched fades. The filter-sweep transition keeps its linear ramps. A change applies to the next planned crossfade, never to one already running. Handoff position follows consumed incoming source samples, including tempo adjustment, rather than the secondary decoder's buffered position.

Silence analysis scans seekable tracks near their start and end. Realtime detection monitors raw main PCM before gain application. For tracks with a known duration, an early cut requires confirmed silence in the tail window after the first five seconds. Streams require at least `max(tailConfirmMs, 3000)` ms of silence. Advancement uses an armed next track when available.

Normalization uses K-weighting, 400 ms windows with 75% overlap, and absolute and relative loudness gates. Gain is capped at `1.0`, so quiet tracks are not amplified. The target is configurable from -30 to -6 LUFS through REST. A provisional estimate from the first 8 seconds of decoded audio applies before the full-track measurement finishes. Gain changes from late results ramp over one second. A track whose loudness is not known yet keeps the previous track's level instead of starting at unity. `currentTrackGain` reports the level the current track is playing at or ramping toward.

### Announcements

`POST /mixer/announce` accepts an encoded track or a source identifier. It plays supplied audio, including audio from a TTS source configured on the server. The plugin does not synthesize speech itself.

Sequential announcements share the secondary player with crossfades and wait when it is busy. Parallel announcements use separate players, up to `maxParallelOverlays`. Both modes support `channel: "both"`, `"left"`, or `"right"` and duck the main track. Any other `channel` value plays on both channels. The optional `duckLevel` sets the music level during that announcement and also applies to a track that starts meanwhile. The optional `gain` (default 1.0, clamped to [0, 4]) scales only that announcement, for TTS that is quieter than the music; it leaves the duck unchanged, and summed output above 0.9 full scale is soft-limited. Announcements also play when the main player has no track. The plugin then plays an internal endless silent track (identifier `lavalink-mixer:idle-carrier`, URI `mixer://idle-carrier`, `isStream: true`) so the filter chain runs, and stops it about one second after the last announcement ends. Lavalink forwards that track's `TrackStartEvent` and `TrackEndEvent` (end reason `stopped`) to the client and a plugin cannot suppress them, so a bot must ignore events whose track identifier is `lavalink-mixer:idle-carrier` and must not treat it as a queue item. A track the bot plays replaces the carrier. A bot that plays with `noReplace=true` while the carrier runs is ignored by Lavalink, so stop or leave out `noReplace` when the guild may be announcing. The announcement needs a connected voice channel and an unpaused player. `/mixer/announce/cancel` stops the active sequential announcement. Clear waiting items separately with `DELETE /mixer/announce/queue?guildId=...`.

## Queue protocol v2

The bot owns queue selection. After initial playback starts, the plugin owns advancement to the armed track.

1. The server sends `MixerNeedNextTrackEvent` in the prefetch window.
2. The bot sends `/mixer/queue/arm` with the exact Lavalink-encoded next track, an epoch, and an `Idempotency-Key`. Send `isEmpty: true` if the queue is empty.
3. The server accepts the arm and schedules analysis. `ARMED` means the track was accepted, not that analysis finished.
4. The server performs the transition and sends `MixerAdvancedEvent` with `handoffType: "CROSSFADE"` or `"GAPLESS"`.
5. The bot synchronizes its local queue without starting the same track again.

The prefetch window is `crossfadeMs + 7000` ms. In automix mode it becomes `crossfadeMs + automixPrefetchLeadMs` (default 20000) ms. A track shorter than the window waits until `min(15000, duration / 3, duration - crossfadeMs - 2000)` ms have played. Short tracks have a 500 ms settle delay, and reset grace can delay dispatch further.

Use a new key for each logical operation and reuse that key when retrying the same request. The server retains 64 recent operation fingerprints per guild in memory. A retained match returns a duplicate response, while a mismatch returns HTTP 422. Lower epochs return HTTP 409 for new requests; equal epochs are accepted. Reset, eviction, and process restart limit deduplication.

If the queue head changes, send `/mixer/queue/invalidate` with a higher epoch and a new key. This clears the armed slot and can request the next track again within the prefetch window. Explicit skips and stops use `/mixer/queue/override` with `PLAY_NOW` or `STOP`. Player mutation runs on an ordered executor. Confirm execution through `MixerOverriddenEvent`.

On bot startup or session resume, call `/mixer/reset` to synchronize epochs. Reset keeps the greater of the existing and supplied epochs and opens a 1500 ms grace window by default. Handle HTTP 409 (`STALE_EPOCH`, `PRE_RESET_ARRIVAL`, `SUPERSEDED`) using `lastKnownEpoch` and, for `PRE_RESET_ARRIVAL`, `windowOpenAt`.

### Preserve transitions and skip track boundaries

An arm request can include these optional fields:

| Field | Behavior |
| --- | --- |
| `preserveTransition` | Preserves this track boundary without automatic overlap or silence trimming. Applies to one arm, not a persistent album mode. |
| `startPositionMs` | Minimum incoming start position, applied before overlap or gapless playback, including preserved transitions. A nonzero value requires a seekable track with more than 500 ms remaining. |
| `outgoingEndPositionMs` | Effective end of the current track. The fade finishes there, or advancement occurs there without overlap. Requires a seekable current track, a non-empty next track, and `preserveTransition: false`. |

Check `/mixer/info` for `incomingStartPositionSupported` and `outgoingEndPositionSupported` on each node. Both position fields are milliseconds and participate in arm deduplication. Do not send either position field with `isEmpty: true`. An outgoing cutoff must be more than 500 ms from each track boundary. A cutoff already passed or within 500 ms of the current position when armed is ignored.

These options let a bot supply intro or outro boundaries, such as SponsorBlock segments. Segment lookup and selection belong to the bot. `overlapStart.incomingStartMs` reports the actual incoming position selected for an overlap.

## REST API

All endpoints use Lavalink's raw password in the `Authorization` header, without a `Bearer` prefix. All JSON guild IDs are strings. See [OpenAPI](api/openapi.yaml) for exact schemas, responses, and numeric bounds. Optional configuration fields preserve their current values when omitted; supplied numbers are clamped to documented bounds.

### Queue and playback

The four queue-control operations below require `Idempotency-Key`.

| Method | Path | Request | Result |
| --- | --- | --- | --- |
| `GET` | `/mixer/info` | None | Running version, protocol version, incoming/outgoing position capabilities, and `mixer_native` status |
| `GET` | `/mixer/state?guildId=...` | Query guild ID | State, settings, analysis, gains, BPM, key estimates, and transition diagnostics |
| `POST` | `/mixer/analyze` | `{ guildId, encodedTrack }` | HTTP 202 with `accepted`; cache warmup does not arm or start playback |
| `POST` | `/mixer/queue/arm` | `{ guildId, epoch, encodedTrack?, isEmpty?, preserveTransition?, startPositionMs?, outgoingEndPositionMs? }` | Accept next track or empty queue |
| `POST` | `/mixer/queue/invalidate` | `{ guildId, epoch }` | Clear armed track and optionally re-request next track |
| `POST` | `/mixer/queue/override` | `{ guildId, epoch, action, encodedTrack? }` | Schedule `STOP` or `PLAY_NOW`; the latter requires a track |
| `POST` | `/mixer/reset` | `{ guildId, epoch, windowOpenGraceMs? }` | Synchronize epoch and clear pending transition state; `windowOpenGraceMs` is capped at 60000 |

### DSP settings and announcements

These endpoints do not require `Idempotency-Key`.

| Method | Path | Request |
| --- | --- | --- |
| `PATCH` | `/mixer/{guildId}` | Partial update; every section and field is optional: `{ crossfade?: { enabled?, durationMs?, curve?, mode? }, normalization?: { enabled?, targetLufs? }, silenceSkip?: { enabled?, thresholdDb?, minSoundMs?, headScanMs?, tailScanMs?, tailConfirmMs? }, key?: { enabled?, scanMs? }, spatial?: { enabled?, intensity?, hrtf? } }`. Duration 500–30000 ms, curve `equalPower`/`linear`/`sCurve`, mode `simple`/`automix`. An empty body or an unknown curve, mode, or HRTF returns 400 and changes nothing. |
| `GET` | `/mixer/hrtfs` | None. Lists the names `spatial.hrtf` accepts: `{ hrtfs: [{ name, source }] }` with source `builtin`, `bundled`, or `folder` |
| `POST` | `/mixer/announce` | `{ guildId, identifier?, encodedTrack?, duckLevel?, gain?, mode?, channel? }`, HTTP 202 |
| `POST` | `/mixer/announce/cancel` | `{ guildId }` |
| `DELETE` | `/mixer/announce/queue?guildId=...` | Query guild ID |

## WebSocket events

Consume these custom messages on the existing Lavalink WebSocket connection:

```jsonc
// Arm the next track when requested.
{ "op": "mixer", "type": "MixerNeedNextTrackEvent", "guildId": "123", "remainingMs": 12000, "currentTrackEncoded": "..." }

// An automix overlap starts, including its incoming-only recovery period and the chosen axes.
{ "op": "mixer", "type": "overlapStart", "guildId": "123", "crossfadeMs": 4500, "overlapMs": 4000, "recoveryMs": 500, "handoffInMs": 4500, "incomingStartMs": 13520, "beatMatched": true, "mode": "automix", "axes": { "volume": "smoothCrossfade", "eq": "centerBassSwap", "filter": "none", "effect": "reverbOutEnd" }, "axesReason": "F=4000ms sync=true clash=false rising=false falling=false hardEnd=false beatSure=true noData=false", "axesScore": 0.55, "fadeBeats": 8, "targetBpm": 120.0, "rateRatio": 1.016, "transitionKind": "beat_matched", "track": { "identifier": "next-track", "title": "Next track" } }

// Sync the local queue. Playback has already advanced.
{ "op": "mixer", "type": "MixerAdvancedEvent", "guildId": "123", "epoch": 2, "encodedTrack": "...", "handoffType": "CROSSFADE", "handoffId": "550e8400-e29b-41d4-a716-446655440000" }

{ "op": "mixer", "type": "overlapEnd", "guildId": "123", "reason": "handoff", "beatMatched": true }
{ "op": "mixer", "type": "MixerOverriddenEvent", "guildId": "123", "epoch": 3, "requestId": "key", "action": "PLAY_NOW" }

// Parallel announcement lifecycle.
{ "op": "mixer", "type": "announceStart", "guildId": "123", "announcementId": 1, "mode": "parallel", "track": { "identifier": "notice", "title": "Notice" } }
{ "op": "mixer", "type": "announceEnd", "guildId": "123", "announcementId": 1 }
```

`handoffId` applies to crossfade advancement. Aborted overlaps use `reason: "aborted"`. A native tempo-stretch failure after `overlapStart` can make `overlapEnd` report `beatMatched: false` with `fallbackReason: "timescale_native_failed"`. Sequential `announceEnd` events omit `announcementId`. `announceEnd` always follows the same overlay's `announceStart`; an announcement whose track ends or fails before it starts sends neither event.

## Inspect playback

Each started crossfade writes one INFO line with `beatMatched`, the decision or
fallback reason, both tracks' BPM/key estimates and confidence, analysis windows,
RMS energy, rhythm stability, the selected strategy, the fade curve, and the tempo ratio and fade beats.
The line names the BPM/key analysis methods and the confidence/tempo limits used
by the planner. Missing and ambiguous measurements remain explicit. Confidence
scores are heuristic, and keys describe the sampled windows.

Progress, secondary-buffer starvation, late-start details, and handoff diagnostics
use DEBUG. Transition aborts and playback failures retain their warning logs.
See [console diagnostics](docs/development.md#read-transition-logs) for fields and
the DEBUG setting.

Use `GET /mixer/state?guildId=...` while testing:

- Check `mixerFilterActive`, `nextTrackIdentifier`, and `subTrackIdentifier` when overlap audio is missing.
- Check `state`, `lastKnownEpoch`, `hasNext`, and `analysisState` when queue ownership or analysis appears stalled. `analysisState` reflects an active scan or the next-track slot. `ready` does not guarantee that BPM grids are available.
- Check `transitionKind`, `decisionReason`, and `crossfadeHandoffInMs` for the latest transition decision and active handoff timing. `beat_matched` describes a selected plan, so also inspect completion events for fallback.
- Check `crossfadeMode` for the configured mode and `currentTransition` for the volume, EQ, filter, and effect modes of the automix transition running now (null while idle or in simple mode).
- Check `currentTrackBpmIdentifier` against the confirmed current track before displaying `currentTrackBpm`. BPM and gain values can be unknown while analysis is pending or disabled.

`POST /mixer/analyze` optionally pre-warms enabled silence, BPM, key, and transition feature caches for a seekable candidate in a single track open. HTTP `202` means the request was accepted, not finished. For seekable tracks up to 10 minutes with silence or BPM enabled, that sequential single pass computes normalization loudness as well (`shouldWarmNormFor`), so later arming requires zero additional track opens. Analysis remains completely isolated from live main and secondary playback.

## Musical key estimation

Enable key analysis independently of the crossfade mode:

```http
PATCH /mixer/123456789012345678
Content-Type: application/json

{"key":{"enabled":true,"scanMs":30000}}
```

`GET /mixer/info` advertises `keyDetectionSupported: true`. Read
`currentTrackKey` and `nextTrackKey` from `/mixer/state`:

```json
{"type":"estimated","identifier":"track-id","windowStartMs":0,"windowEndMs":30000,"key":"G","scale":"minor","confidence":0.7}
```

Compare each result's `identifier` with the bot's confirmed track before
showing it. A null result means disabled, pending, absent, or unsupported.
An inconclusive scan returns `type: "unknown"` with a `reason`, such as
`silence` or `ambiguous_key`. Unknown results are cached and do not keep retrying.

Analysis uses a separate decoder for a bounded head window of a seekable,
known-length track. `scanMs` defaults to 30000 and is clamped to 5000–60000 ms.
Compatible BPM head scans share decoded PCM. `/mixer/analyze` also supports
key-only warmup without arming playback. The cache is keyed by track identifier;
changing `scanMs` does not invalidate an existing result.

The result describes the sampled window. Modulation, relative major/minor keys,
and non-tonal audio can make the estimate ambiguous. Confidence is a heuristic
score, not a calibrated probability. Real-music accuracy remains uncalibrated.

Transitions prepare the secondary decoder up to two seconds before the fade.
They wait off the shared scheduler for captured PCM before reducing main gain.
If preparation runs late, the fade uses the remaining time until handoff without
discarding the incoming opening to catch up. Without usable PCM, the original
queued track remains available for gapless advancement.

---

## Architecture

The bot selects queue items. The plugin controls transitions after the first
track starts. Each guild has a mixer, a protocol controller, a secondary player,
and an isolated analysis path. Parallel announcements have separate players.

```mermaid
flowchart TD
	bot["Bot: queue and user commands"] --> rest["MixerRestHandler: /mixer/*"]
	rest --> registry["MixerPlugin: guild registry"]
	registry --> guild["GuildMixer: playback and transitions"]
	guild --> protocol["ProtocolController: epoch, key, armed track"]
	guild --> main["Lavalink main player"]
	guild --> secondary["Secondary: overlap or sequential announcement"]
	guild --> analysis["Isolated analysis player"]
	guild --> overlays["Parallel announcement players"]
	analysis --> caches["Track-keyed analysis caches"]
	caches -.->|"grids, features, trim, gain"| guild
	main --> socket["Main session WebSocket"]
	socket -->|"op: mixer events"| bot
```

### PCM path and analysis isolation

```mermaid
flowchart LR
	main["Main PCM"] --> mix["MixerFilter"] --> downstream["Downstream filters"] --> voice["Opus to Discord"]
	secondary["Secondary PCM"] --> tempo["Optional tempo stretch"] --> queue["SiphonQueue"] --> mix
	overlay["Parallel overlay PCM queues"] --> mix
	analysis["Analysis PCM"] --> measurements["Silence, loudness, BPM, features"]
```

Only the main player feeds Discord. The secondary capture queue carries both PCM
and source-progress accounting. Analysis PCM stays on an isolated secondary player
and `SiphonQueue`, and only its cached measurements influence planning and gain.
`TrackAnalysisService.analyze` opens each source track **at most once** per analysis—via
a streaming `0 -> EOF` sequential pass (`<= 10 min` or loudness enabled) or in-flight
`SiphonQueue.markSeekPerformed()` seeks on long tracks—while `GuildMixer` consolidates
main-track startup, warmup (`requestPreanalysis`), and `backfillPlayingTrack` into single
opens and caps failure retries at one attempt after a 5s cooldown.
See [docs/analysis-pipeline.md](docs/analysis-pipeline.md) for details. Sequential
announcements share the secondary player with overlap, while parallel announcements have
their own queues.

### Handoff and queue synchronization

```mermaid
sequenceDiagram
	participant Bot
	participant Mixer
	participant Main as Main player
	Mixer-->>Bot: MixerNeedNextTrackEvent
	Bot->>Mixer: Arm encoded track with epoch and key
	Mixer-->>Bot: ARMED accepted, analysis may still be pending
	Mixer->>Mixer: Plan transition and mix incoming secondary PCM
	Mixer-->>Bot: overlapStart when overlap is used
	Mixer->>Main: Play incoming clone at consumed source position
	Mixer-->>Bot: MixerAdvancedEvent
	Bot->>Bot: Commit the reserved queue item without play
```

The main player stays in place at handoff. The plugin clones the incoming track
and seeks from its start position plus consumed source samples. Decoder position
can run ahead because of buffering, and tempo-adjusted source progress differs
from output duration. This distinction prevents a handoff from seeking to audio
that was decoded but has not been heard.

| Concern | Responsible component |
| --- | --- |
| Full queue, repeated-track identity, user selection | Bot |
| Armed next slot, epoch checks, JIT requests | `ProtocolController` and `EpochGate` |
| Secondary playback, transition plan, gains, overlays | `GuildMixer` |
| Background measurements and shared caches | `TrackAnalysisService` and `AnalysisCaches` |
| PCM gains, mixing, downstream forwarding | `MixerFilter` |

### Threading and replacement players

The scheduler pumps secondary output every 20 ms and polls transitions every
fifth tick. Analysis uses a shared worker pool; protocol actions use a per-guild
ordered executor. Audio and player callbacks also access mixer state.

The audio callback mixes PCM and forwards it downstream. Track loading, analysis,
and blocking waits run elsewhere. A bounded sample queue handles decoder chunk
sizes, with zero-filled underflow and bounded overflow.

The guild state lock protects transition decisions, while `playerMutationLock`
serializes main-player changes. Player changes release the state lock and recheck
epochs, sequence numbers, and identity before committing. The filter looks up its
guild mixer on each chunk so replacement players can use the current instance.
Feeder election lets only one filter chain advance shared gains and secondary PCM.

The [architecture reference](docs/architecture.md) includes execution-context,
lock-order, audio-flow, and protocol-state charts. The
[detailed integration guide](examples/lavalink-client/README.ko.md) covers queue
reservations, duplicate events, retry recovery, reconnects, and boundary options.

## Build from source

Use JDK 17 to match CI. This checkout uses Kotlin 2.1.20 and the Gradle 8.14.1 wrapper. Initial dependency resolution needs Maven Central and `maven.lavalink.dev`.

```bash
# Compile, run tests, and package the plugin.
./gradlew build

# Package without running tests.
./gradlew jar

# Set an explicit artifact version.
./gradlew build -Pversion=1.2.3
```

JARs appear in `build/libs/lavalink_mixer-<version>.jar`. Version resolution uses `MIXER_VERSION`, then `-Pversion`, then an exact Git tag, then `0.0.0-SNAPSHOT`. A leading `v` is removed. `/mixer/info` reports the version embedded in the running JAR.

See the [development guide](docs/development.md) for focused tests and live validation. Local audio integration tests exercise Lavaplayer with generated WAV files. They do not prove playback through a live Discord voice connection.

## License

Copyright 2026 mochilabs. Licensed under the [Apache License, Version 2.0](LICENSE); keep the [NOTICE](NOTICE) file when you redistribute it. Versions up to v1.3.1 were released under the Unlicense and stay available under it. The bundled HRTF data comes from a third party; see [NOTICE.txt](src/main/resources/mixer-hrtf/NOTICE.txt).
