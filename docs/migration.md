# Migrating to crossfade modes and `PATCH /mixer/{guildId}`

This release merges crossfade and automix into one `crossfade.mode`, and replaces the per-setting
REST endpoints with a single partial update. Retired fields and endpoints are removed, with no
compatibility aliases. The queue protocol (`arm`, `invalidate`, `override`, `reset`, `analyze`,
announcements, epochs, idempotency) is unchanged.

Korean: [migration.ko.md](migration.ko.md).

## What changed in behavior

| Before | Now |
| --- | --- |
| Beat matching needed `crossfadeEnabled`, `bpmDetectionEnabled`, and `beatmatchEnabled` | Set `crossfade.mode` to `automix`. Tempo analysis and beat matching follow it while crossfade is enabled |
| BPM detection could run on its own | It runs only in `automix`. In `simple`, `nextTrackBpm` and related fields are null |
| Beat matching without a usable grid gave a plain fade | `automix` still picks a volume, EQ, filter, and effect mode for the pair; only the tempo sync is skipped |
| `crossfadeCurve` shaped every fade | It shapes `simple` fades only; automix builds its own curves |
| Fallback reasons `beatmatch_disabled` and `bpm_disabled` | `simple_mode` |
| Initial fade-in settable over REST | `fadeInMs` is `application.yml` only |

Gapless advance to a queued next track is unchanged and always on. Silence removal
(`silenceSkip`) is independent of the mode.

## Server config (`application.yml`)

```yaml
mixer:
  crossfadeMode: SIMPLE        # new: SIMPLE (default) or AUTOMIX
  # removed: bpmDetectionEnabled, beatmatchEnabled
  bpmScanMs: 30000             # kept, now config-only
  maxTempoChange: 0.08         # kept, now config-only
  beatmatchMinConfidence: 0.30 # kept, now config-only
```

## REST

All settings go through one endpoint. Every section and field is optional; only what you send
changes. Values are validated first, so a rejected request changes nothing. An empty body, an
unknown `curve`, or an unknown `mode` returns 400. The guild ID is now in the path (string).

| Old request | New request |
| --- | --- |
| `POST /mixer/crossfade` `{guildId, enabled, durationMs?, curve?}` | `PATCH /mixer/{guildId}` `{"crossfade": {"enabled", "durationMs", "curve", "mode"}}` |
| `POST /mixer/normalization` `{guildId, enabled, targetLufs?}` | `{"normalization": {"enabled", "targetLufs"}}` |
| `POST /mixer/silence` `{guildId, enabled, thresholdDb?, ...}` | `{"silenceSkip": {"enabled", "thresholdDb", "minSoundMs", "headScanMs", "tailScanMs", "tailConfirmMs"}}` |
| `POST /mixer/key` `{guildId, enabled, scanMs?}` | `{"key": {"enabled", "scanMs"}}` |
| `POST /mixer/bpm` `{guildId, enabled, beatmatchEnabled, ...}` | `{"crossfade": {"mode": "automix"}}` |
| `POST /mixer/beatmatch` | removed; use `crossfade.mode` |
| `POST /mixer/fade-in` | removed; set `fadeInMs` in `application.yml` |

`scanMs`, `maxTempoChange`, and `minConfidence` no longer have a REST setter.

Before:

```http
POST /mixer/bpm
{"guildId":"123456789012345678","enabled":true,"beatmatchEnabled":true,"scanMs":30000}
POST /mixer/silence
{"guildId":"123456789012345678","enabled":true,"thresholdDb":-60}
```

After:

```http
PATCH /mixer/123456789012345678
{"crossfade":{"enabled":true,"mode":"automix"},"silenceSkip":{"enabled":true,"thresholdDb":-60}}
```

## `GET /mixer/state`

| Field | Change |
| --- | --- |
| `crossfadeMode` | Added: `simple` or `automix` |
| `currentTransition` | Added: `{mode, volume, eq, filter, effect}` of the automix transition running now; null when idle or in `simple` |
| `bpmDetectionEnabled`, `beatmatchEnabled`, `beatmatchMinConfidence`, `maxTempoChange` | Removed |
| `fadeInMs` | Removed |

Use `crossfadeMode == "automix"` where you read `beatmatchEnabled` before. Tempo and key fields
(`currentTrackBpm`, `nextTrackBpm`, `nextTrackKey`, ...) are unchanged.

## WebSocket events

`overlapStart` gains fields; no event is renamed or removed.

```jsonc
{ "op": "mixer", "type": "overlapStart", "guildId": "123",
  "mode": "automix",
  "axes": { "volume": "smoothCrossfade", "eq": "centerBassSwap", "filter": "none", "effect": "reverbOutEnd" },
  "axesReason": "F=4000ms sync=true clash=false ...", "axesScore": 0.55,
  "beatMatched": true /* existing fields unchanged */ }
```

Simple fades carry `mode: "simple"` only. A downbeat cut reports
`fadeInCutOut / quickBassCut / none / none`. Axis values:

| Axis | Values |
| --- | --- |
| `volume` | `smoothCrossfade`, `overlap`, `fadeInFadeOut`, `cutInFadeOut`, `fadeInCutOut`, `centerCut`, `linearCrossfade`, `fadeInFastOut`, `fadeInCutOutBarBefore`, `overlapCutOutBarBefore` |
| `eq` | `centerBassSwap`, `endBassSwap`, `startBassSwap`, `threeBandFade`, `quickBassCut`, `none`, `longBassCut`, `bassFadeOut` |
| `filter` | `none`, `lowpassOut`, `lowpassIn`, `lowpassInLowpassOut`, `lowpassInHighpassOut`, `highpassIn`, `highpassOut`, `highpassHalfOut`, `highpassInHighpassOut`, `highpassInLowpassOut`, `noiseOutEnd`, `resonantLowpassOut`, `distanceOut` |
| `effect` | `none`, `reverbOutCenter`, `reverbCutEnd`, `reverbOutEnd`, `echoHalfCutEnd`, `echoHalfOutEnd`, `echoThreeQuarterCutEnd`, `echoThreeQuarterOutEnd`, `echoOneCutEnd`, `echoOneOutEnd`, `delayHalfCutEnd`, `delayThreeQuarterCutEnd`, `tapeStop`, `echoFreeOutEnd` |

## Checklist for a bot

1. Replace every call to the retired endpoints with `PATCH /mixer/{guildId}`.
2. Replace reads of `bpmDetectionEnabled` / `beatmatchEnabled` with `crossfadeMode`.
3. Drop code that reads `fadeInMs` or `maxTempoChange` from state.
4. To keep the old non-beat-matched behavior, leave `crossfade.mode` as `simple`.
5. Optional: show `currentTransition` or `overlapStart.axes` in your UI.
6. Move any `fadeInMs` and tempo tuning you set at runtime into `application.yml`.

Expect higher analysis cost in `automix`: each preloaded track is decoded one extra time, and the
`MixerNeedNextTrackEvent` fires earlier (up to `crossfadeMs + 120 s`, based on `bpmScanMs`).
