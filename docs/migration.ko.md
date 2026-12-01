# 크로스페이드 모드와 `PATCH /mixer/{guildId}`로 마이그레이션

이번 버전은 크로스페이드와 오토믹스를 `crossfade.mode` 하나로 합치고, 설정별 REST 엔드포인트를 부분 업데이트 하나로 대체합니다. 폐기된 필드와 엔드포인트는 별칭 없이 삭제됐습니다. 큐 프로토콜(`arm`, `invalidate`, `override`, `reset`, `analyze`, 공지, 에포크, 멱등성)은 그대로입니다.

영문: [migration.md](migration.md)

## 동작 변화

| 이전 | 현재 |
| --- | --- |
| 비트 매칭에 `crossfadeEnabled`, `bpmDetectionEnabled`, `beatmatchEnabled`가 모두 필요 | `crossfade.mode`를 `automix`로 설정. 크로스페이드가 켜져 있으면 템포 분석과 비트 매칭이 따라옴 |
| BPM 검출을 단독으로 켤 수 있음 | `automix`에서만 동작. `simple`에서는 `nextTrackBpm` 등이 null |
| 쓸 만한 그리드가 없으면 일반 페이드 | `automix`는 곡 쌍마다 볼륨·EQ·필터·이펙트 모드를 그대로 고르고 템포 동기화만 생략 |
| `crossfadeCurve`가 모든 페이드에 적용 | `simple` 페이드에만 적용. 오토믹스는 자체 커브를 만듦 |
| 폴백 사유 `beatmatch_disabled`, `bpm_disabled` | `simple_mode` |
| 최초 페이드인을 REST로 설정 | `fadeInMs`는 `application.yml` 전용 |

대기 중인 다음 곡으로의 갭리스 전환은 그대로이며 항상 켜져 있습니다. 무음 제거(`silenceSkip`)는 모드와 독립입니다.

## 서버 설정 (`application.yml`)

```yaml
mixer:
  crossfadeMode: SIMPLE        # 신규: SIMPLE(기본) 또는 AUTOMIX
  # 삭제: bpmDetectionEnabled, beatmatchEnabled
  bpmScanMs: 30000             # 유지, 이제 설정 파일 전용
  maxTempoChange: 0.08         # 유지, 이제 설정 파일 전용
  beatmatchMinConfidence: 0.30 # 유지, 이제 설정 파일 전용
```

## REST

모든 설정은 한 엔드포인트로 보냅니다. 섹션과 필드는 모두 선택이며 보낸 것만 바뀝니다. 값을 먼저 모두 검증하므로 거부된 요청은 아무것도 바꾸지 않습니다. 빈 본문, 알 수 없는 `curve`, 알 수 없는 `mode`는 400입니다. 길드 ID는 이제 경로(문자열)에 넣습니다.

| 이전 요청 | 새 요청 |
| --- | --- |
| `POST /mixer/crossfade` `{guildId, enabled, durationMs?, curve?}` | `PATCH /mixer/{guildId}` `{"crossfade": {"enabled", "durationMs", "curve", "mode"}}` |
| `POST /mixer/normalization` `{guildId, enabled, targetLufs?}` | `{"normalization": {"enabled", "targetLufs"}}` |
| `POST /mixer/silence` `{guildId, enabled, thresholdDb?, ...}` | `{"silenceSkip": {"enabled", "thresholdDb", "minSoundMs", "headScanMs", "tailScanMs", "tailConfirmMs"}}` |
| `POST /mixer/key` `{guildId, enabled, scanMs?}` | `{"key": {"enabled", "scanMs"}}` |
| `POST /mixer/bpm` `{guildId, enabled, beatmatchEnabled, ...}` | `{"crossfade": {"mode": "automix"}}` |
| `POST /mixer/beatmatch` | 삭제. `crossfade.mode` 사용 |
| `POST /mixer/fade-in` | 삭제. `application.yml`의 `fadeInMs` 사용 |

`scanMs`, `maxTempoChange`, `minConfidence`는 더 이상 REST로 바꿀 수 없습니다.

이전:

```http
POST /mixer/bpm
{"guildId":"123456789012345678","enabled":true,"beatmatchEnabled":true,"scanMs":30000}
POST /mixer/silence
{"guildId":"123456789012345678","enabled":true,"thresholdDb":-60}
```

이후:

```http
PATCH /mixer/123456789012345678
{"crossfade":{"enabled":true,"mode":"automix"},"silenceSkip":{"enabled":true,"thresholdDb":-60}}
```

## `GET /mixer/state`

| 필드 | 변경 |
| --- | --- |
| `crossfadeMode` | 추가: `simple` 또는 `automix` |
| `currentTransition` | 추가: 지금 진행 중인 오토믹스 전환의 `{mode, volume, eq, filter, effect}`. 대기 중이거나 `simple`이면 null |
| `bpmDetectionEnabled`, `beatmatchEnabled`, `beatmatchMinConfidence`, `maxTempoChange` | 삭제 |
| `fadeInMs` | 삭제 |

이전에 `beatmatchEnabled`를 읽던 곳은 `crossfadeMode == "automix"`로 바꿉니다. 템포·조성 필드(`currentTrackBpm`, `nextTrackBpm`, `nextTrackKey` 등)는 그대로입니다.

## WebSocket 이벤트

`overlapStart`에 필드가 늘었을 뿐 이름이 바뀌거나 사라진 이벤트는 없습니다.

```jsonc
{ "op": "mixer", "type": "overlapStart", "guildId": "123",
  "mode": "automix",
  "axes": { "volume": "smoothCrossfade", "eq": "centerBassSwap", "filter": "none", "effect": "reverbOutEnd" },
  "axesReason": "F=4000ms sync=true clash=false ...", "axesScore": 0.55,
  "beatMatched": true /* 기존 필드는 그대로 */ }
```

simple 페이드는 `mode: "simple"`만 보냅니다. 다운비트 컷은 `fadeInCutOut / quickBassCut / none / none`으로 보고됩니다. 축 값:

| 축 | 값 |
| --- | --- |
| `volume` | `smoothCrossfade`, `overlap`, `fadeInFadeOut`, `cutInFadeOut`, `fadeInCutOut`, `centerCut`, `linearCrossfade`, `fadeInFastOut`, `fadeInCutOutBarBefore`, `overlapCutOutBarBefore` |
| `eq` | `centerBassSwap`, `endBassSwap`, `startBassSwap`, `threeBandFade`, `quickBassCut`, `none`, `longBassCut`, `bassFadeOut` |
| `filter` | `none`, `lowpassOut`, `lowpassIn`, `lowpassInLowpassOut`, `lowpassInHighpassOut`, `highpassIn`, `highpassOut`, `highpassHalfOut`, `highpassInHighpassOut`, `highpassInLowpassOut`, `noiseOutEnd`, `resonantLowpassOut`, `distanceOut` |
| `effect` | `none`, `reverbOutCenter`, `reverbCutEnd`, `reverbOutEnd`, `echoHalfCutEnd`, `echoHalfOutEnd`, `echoThreeQuarterCutEnd`, `echoThreeQuarterOutEnd`, `echoOneCutEnd`, `echoOneOutEnd`, `delayHalfCutEnd`, `delayThreeQuarterCutEnd`, `tapeStop`, `echoFreeOutEnd` |

## 봇 점검 목록

1. 폐기된 엔드포인트 호출을 모두 `PATCH /mixer/{guildId}`로 바꿉니다.
2. `bpmDetectionEnabled` / `beatmatchEnabled`를 읽던 코드를 `crossfadeMode`로 바꿉니다.
3. 상태에서 `fadeInMs`, `maxTempoChange`를 읽는 코드를 지웁니다.
4. 비트 매칭 없는 예전 동작을 유지하려면 `crossfade.mode`를 `simple`로 둡니다.
5. 선택 사항: UI에 `currentTransition`이나 `overlapStart.axes`를 보여 줍니다.
6. 런타임에 설정하던 `fadeInMs`와 템포 튜닝값은 `application.yml`로 옮깁니다.

`automix`에서는 분석 비용이 늘어납니다. 미리 로드한 곡마다 디코딩이 한 번 더 들고, `MixerNeedNextTrackEvent`도 더 일찍(`bpmScanMs` 기준 최대 `crossfadeMs + 120초`) 옵니다.
