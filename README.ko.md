# lavalink_mixer

[English](README.md) | [한국어](README.ko.md)

[![Release](https://img.shields.io/github/v/release/mochilabs/lavalink_mixer?color=blue&label=release)](https://github.com/mochilabs/lavalink_mixer/releases/latest)
[![License](https://img.shields.io/badge/license-Apache--2.0-green)](LICENSE)
[![Lavalink](https://img.shields.io/badge/Lavalink-v4-orange)](https://github.com/lavalink-devs/Lavalink)
[![Java](https://img.shields.io/badge/Java-17%2B-blue)](https://adoptium.net)

서버에서 Opus 인코딩 전에 오디오를 합성하는 Kotlin 기반 [Lavalink v4](https://github.com/lavalink-devs/Lavalink) 플러그인입니다.

- 페이드 커브(이퀄 파워, 선형, S 커브)를 고를 수 있는 크로스페이드와 겹침 없는 서버 주도 곡 전환.
- 곡 쌍마다 6가지 전략 중 하나를 고르는 적응형 전환 플래너: 프레이즈 정렬·짧은 베이스 스왑, 비트 매칭 블렌드, 다운비트 컷, 필터 스윕, 일반 크로스페이드.
- 곡 쌍마다 볼륨·EQ·필터·이펙트(리버브, 에코 꼬리) 모드를 함께 고르는 옵트인 오토믹스 모드.
- 2~32박자 비트 매칭, 일시적인 템포 조절, 다음 곡의 원래 속도로 복귀.
- 매칭된 4차 Linkwitz-Riley 크로스오버 기반 베이스 스왑. 위상 간섭 없이 두 곡의 저음을 교체합니다.
- 같은 전략이 길드에서 연속으로 반복되지 않게 하는 전환 기억.
- 곡 앞뒤 무음 제거와 실시간 끝무음 감지.
- EBU R128 음량 측정과 설정한 목표 음량까지 감쇠. 기본 목표는 -14 LUFS.
- 옵트인 헤드폰용 공간음향: 프리셋 4종과 직접 준비한 HRTF 파일 지원.
- 음악 덕킹과 좌우 채널 선택을 지원하는 순차·병렬 공지 오디오.
- 에포크와 멱등성 키를 사용하는 프로토콜 v2 큐 제어.

Lavalink 소스를 수정할 필요가 없습니다. 분석은 별도 디코더에서 Kotlin/JVM 코드로 수행합니다. 템포 조절은 서버가 제공하는 `lavadsp` 네이티브 기능을 사용하며, 네이티브 처리에 실패하면 속도를 조절하지 않은 PCM으로 폴백합니다. 릴리스 JAR에는 리눅스(x86-64, ARM64)와 윈도우(x86-64)용 선택적 Rust 라이브러리도 들어 있어 공간음향·분석·템포 조절을 대신 처리합니다. 그 밖의 플랫폼에서는 앞의 구현을 그대로 사용합니다. Lavalink, Lavaplayer, lavadsp는 서버에서 제공해야 합니다.

## 관련 문서

| 주제 | 한국어 | English |
| --- | --- | --- |
| REST 및 WebSocket OpenAPI 명세 | — | [openapi.yaml](api/openapi.yaml) |
| Protocol v2 봇 연동 가이드 | [examples/lavalink-client/README.ko.md](examples/lavalink-client/README.ko.md) | [examples/lavalink-client/README.md](examples/lavalink-client/README.md) |
| 아키텍처, 락 순서, 믹싱 구조 | [docs/architecture.ko.md](docs/architecture.ko.md) | [docs/architecture.md](docs/architecture.md) |
| 단일 패스 분석 파이프라인 | [docs/analysis-pipeline.ko.md](docs/analysis-pipeline.ko.md) | [docs/analysis-pipeline.md](docs/analysis-pipeline.md) |
| 빌드, 테스트 매트릭스, 배포 절차 | [docs/development.ko.md](docs/development.ko.md) | [docs/development.md](docs/development.md) |
| BPM 추출 원리 및 캘리브레이션 | [docs/bpm-extraction.ko.md](docs/bpm-extraction.ko.md) | [docs/bpm-detector-design.md](docs/bpm-detector-design.md) · [docs/bpm-calibration.md](docs/bpm-calibration.md) |
| 적응형 전환 캘리브레이션 | — | [docs/adaptive-calibration.md](docs/adaptive-calibration.md) |

## 빠른 시작

### 1. 플러그인 설치

[Releases](https://github.com/mochilabs/lavalink_mixer/releases)에서 `lavalink_mixer-<version>.jar`를 내려받아 Lavalink의 `plugins/` 디렉터리에 넣고 서버를 재시작합니다. [소스에서 JAR을 빌드](#소스-빌드)할 수도 있습니다.

Lavalink의 `Authorization` 헤더를 포함해 `GET /mixer/info`를 호출하여 로드를 확인합니다. 실행 중인 JAR 버전, `protocolVersion: 2`, 위치 지정 지원 여부를 반환합니다.

현재 코드는 Lavalink plugin API 4.2.2, Lavaplayer 2.2.6, lavadsp 0.7.8을 기준으로 컴파일하며 JVM 17을 대상으로 합니다. 호환되는 Lavalink 서버를 사용합니다.

### 2. 플레이어별 필터 활성화

재생 전에 Lavalink v4의 [Update Player API](https://lavalink.dev/api/rest#update-player)를 호출합니다.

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

`sessionId`는 WebSocket `ready` 메시지의 Lavalink 세션 ID입니다. `filters` 갱신은 기존 필터 설정을 교체하므로 필요한 다른 필터도 함께 보냅니다. 이후 갱신에서도 `pluginFilters.mixer`를 유지하고, 플레이어를 새로 만들면 다시 적용합니다.

JSON의 길드 ID는 문자열로 보냅니다. Discord Snowflake는 JavaScript의 안전한 정수 범위를 넘을 수 있습니다. 믹서 API는 같은 서버의 `/mixer/*` 경로를 사용하며 `/v4` 접두사를 붙이지 않습니다.

### 3. 봇 큐 연동

첫 곡은 Lavalink 클라이언트로 시작합니다. lavalink-client의 `autoSkip: false`처럼 클라이언트 자동 전환을 비활성화하고, `op: "mixer"`인 WebSocket 메시지를 봇 핸들러에 전달합니다.

`MixerNeedNextTrackEvent`를 받으면 `/mixer/queue/arm`으로 다음 곡을 장전합니다. `MixerAdvancedEvent`를 받으면 봇의 큐와 현재 곡 표시를 갱신합니다. 해당 곡은 서버에서 이미 재생 중입니다. 클라이언트의 `trackEnd` 핸들러에서도 서버에 곡 전환을 맡깁니다.

자동 전환을 사용하려면 [프로토콜 v2 흐름](#큐-프로토콜-v2)을 구현해야 합니다. 필터 활성화만으로 다음 곡이 제공되지는 않습니다.

## 서버 기본 설정

Lavalink `application.yml`의 `mixer:` 블록에 시작 시 기본값을 설정합니다.

```yaml
mixer:
  # 크로스페이드 및 최초 페이드인
  crossfadeEnabled: true
  crossfadeMs: 5000
  crossfadeCurve: EQUAL_POWER   # EQUAL_POWER, LINEAR, S_CURVE (simple 모드 전용)
  crossfadeMode: SIMPLE         # SIMPLE 또는 AUTOMIX
  fadeInMs: 300
  handoffBridgeMs: 3500
  automixPrefetchLeadMs: 20000  # 오토믹스가 다음 곡을 미리 요청하는 시간(5000~120000)

  # 공지 덕킹 및 동시 재생 수
  duckLevel: 0.2
  duckFadeMs: 300
  maxParallelOverlays: 4

  # 음량 정규화
  normalizationEnabled: false
  targetLufs: -14.0

  # 공간음향 (헤드폰용 바이노럴)
  spatialEnabled: false
  spatialIntensity: 0.7         # 0.0 ~ 1.0
  spatialHrtf: aura             # 기본 프리셋: aura, focus, vocal, wide 또는 파일 이름
  spatialTone: true             # focus, vocal, wide의 음색·음량 보정 사용
  spatialHrtfDir: hrtf          # 직접 준비한 HRTF WAV 폴더

  # 무음 제거
  silenceSkipEnabled: false
  silenceThresholdDb: -60.0
  silenceMinSoundMs: 120
  silenceHeadScanMs: 15000
  silenceTailScanMs: 15000
  tailConfirmMs: 1000

  # 템포 분석 및 비트 매칭 (crossfadeMode: AUTOMIX에서 사용)
  bpmScanMs: 30000
  maxTempoChange: 0.08
  beatmatchMinConfidence: 0.30

  # 조성 추정
  keyDetectionEnabled: false
  keyScanMs: 30000

  # 공용 분석 워커 풀
  analysisThreads: 2

  # 선택적 Rust 가속(리눅스·윈도우용 포함, 그 외에는 Kotlin/lavadsp 사용)
  nativeEnabled: true
  nativeSpatialEnabled: true
  nativeAnalysisEnabled: true
  nativeTimescaleEnabled: true
```

[API 표](#rest-api)에 있는 설정은 `PATCH /mixer/{guildId}`로 길드별 변경할 수 있습니다. 워커 수, 덕킹 램프 시간, 병렬 오버레이 상한, 최초 페이드인, 템포 분석 튜닝값(`bpmScanMs`, `maxTempoChange`, `beatmatchMinConfidence`)에는 REST 설정 API가 없습니다. `analysisThreads`는 1–8, `maxParallelOverlays`는 1–16으로 제한됩니다.

크로스페이드는 `simple` 모드로 기본 활성화입니다. 미리 로드한 모든 곡을 추가로 디코딩해야 하는 무음 제거와 정규화, `automix`는 기본 비활성화입니다. 대기 중인 다음 곡으로 이어 재생하는 갭리스 전환은 항상 켜져 있습니다.

다음 곡이 로컬 파일이 아니면 핸드오프 때 스트림을 다시 엽니다. 그동안 이미 믹싱된 오디오가 재생되므로 느린 소스에서도 소리가 끊기지 않습니다. `handoffBridgeMs`는 이렇게 확보하려는 오디오 길이이며 `frameBufferDuration`에서 500 ms를 뺀 값을 넘지 않습니다. 버퍼에 있는 크로스페이드 구간도 여기에 포함되므로, 크로스페이드는 모자란 만큼만, 최소 500 ms 이전 곡이 끝나기 전에 끝납니다. `0`으로 두면 전체 구간을 쓰는 대신 느린 소스에서 짧게 끊길 수 있습니다. 별도 REST 설정 API는 없습니다.

## 곡 전환 및 오디오 처리

### 공간음향 켜기

```http
PATCH /mixer/123456789012345678
{"spatial":{"enabled":true,"intensity":0.7}}
```

기본 설정에서는 스테레오 음악을 뒤쪽과 위쪽의 가상 스피커로 업믹스하고 작은 방의 초기 반사음을 더한 뒤, 머리 모델로 두 채널에 렌더링합니다. 재생 중인 곡에 150 ms 안에 적용되고 크로스페이드 중에도 이어지며 추가 디코딩이 없습니다. `intensity`는 0–1로 제한됩니다. 보컬과 저음은 가운데에 남고 공지 음성에는 적용하지 않습니다.

#### 프리셋과 HRTF 고르기

HRTF는 각 방향의 소리가 두 귀에 어떻게 도달하는지 나타내는 데이터입니다. 목록을 확인하고 길드별로 이름을 지정합니다.

```http
GET /mixer/hrtfs

PATCH /mixer/123456789012345678
{"spatial":{"enabled":true,"hrtf":"focus"}}
```

| 프리셋 | 소리 | 지연 |
| --- | --- | --- |
| `aura` | 원음은 그대로 두고 천장·룸 효과를 두름. CPU 최소 (기본값) | 없음 |
| `focus` | 가운데는 고정하고 악기를 벌리며, 음색이 생생함. 음악은 여기서 시작 | 27 ms |
| `vocal` | `focus`와 같은 방식으로 가운데를 앞으로 내고 저음을 줄임 | 27 ms |
| `wide` | `focus`와 같은 방식으로 가장 넓게 벌림 | 27 ms |

`focus`, `vocal`, `wide`는 24개 주파수 대역마다 두드러진 소리가 좌우 어디에 있는지 추적합니다. 가운데 소리는 그대로 두고, 옆에 있는 소리는 더 바깥으로 밀고, 공간음은 양옆으로 보냅니다. 압축과 음색 보정도 하며 음량을 최대 3.5 dB 키웁니다. 피크는 리미터로 막고, 이미 음량이 큰 곡은 대신 전체 음량을 낮춥니다. `{"spatial":{"tone":false}}`를 보내면 이 부분을 끄고 공간 효과만 남깁니다. Lavalink 이퀄라이저를 함께 쓸 때 유용합니다. `tone`은 `aura`와 직접 추가한 파일에는 영향이 없습니다.

악기는 스테레오 위치와 음높이로 나눕니다. 보통 보컬, 킥, 베이스처럼 같은 자리에 믹싱된 소리는 함께 움직이며, AI 음원 분리는 쓰지 않습니다.

직접 추가하려면 Lavalink 작업 디렉터리의 `hrtf` 폴더(`spatialHrtfDir`)에 WAV를 넣습니다. `.wav`를 뺀 파일 이름이 HRTF 이름이 됩니다. 재시작 없이 목록에 나타나며, 프리셋과 이름이 같은 파일은 무시합니다. PCM 16/24/32비트와 32비트 float, 8–384 kHz의 세 가지 배열을 지원합니다.

| 채널 수 | 내용 | 렌더링 |
| --- | --- | --- |
| 14 | HeSuVi 7.1 HRIR 배열 | 음악을 5.0으로 업믹스합니다. 각 소리는 앞쪽 스피커 3개에서 원래 스테레오 위치를 유지하고, 공간음은 옆으로 보냅니다. 뒤쪽 한 쌍은 쓰지 않습니다. 약 140 Hz 아래 저음은 그대로 통과합니다. `intensity`는 공간음의 양입니다. 세트 고유의 음색 변화는 보정합니다. |
| 10 | FL, FR, FC, SL, SR 순서, 각각 왼쪽 귀와 오른쪽 귀 | 위와 같음 |
| 4 | 스테레오 기기의 임펄스 응답. L→L, L→R, R→L, R→R 순서(입력→출력) | 업믹스 없이 좌우를 그대로 컨볼루션합니다. `intensity`는 0.25를 넘으면 차이가 없습니다. |

`tools/capture_hrtf.py`로 본인 PC에서 실행 중인 7.1 헤드폰 가상화 기능을 측정해 14채널 파일을 만들 수 있습니다. 절차는 파일 첫머리에 있습니다.

응답은 0.5초로 자르고 입력과 비슷한 음량으로 맞춥니다. 없는 이름이나 쓸 수 없는 파일은 400을 반환하며 아무것도 바꾸지 않습니다. 기본값 `spatialHrtf`를 쓸 수 없으면 경고를 남기고 `aura`로 동작합니다. 직접 추가한 파일은 오디오를 21 ms(10·14채널) 또는 11 ms(4채널) 늦춥니다. 임펄스 응답에는 기기의 고정된 선형 특성만 담기며, 곡에 따라 달라지는 처리는 담기지 않습니다.

`focus`, `vocal`, `wide`에서 양옆 소리가 두 귀에 닿는 경로는 SADIE II(© University of York)를 가공한 것으로 별도 조건(Apache-2.0)을 따릅니다. 출처와 인용 정보는 JAR에도 포함되는 [NOTICE.txt](src/main/resources/mixer-hrtf/NOTICE.txt)에 있습니다.

Dolby Atmos는 아닙니다. 소스와 Discord 음성이 모두 스테레오라 디코딩할 Atmos 객체가 없으며, 스테레오 믹스를 가상화한 효과입니다. 헤드폰용이라 스피커에서는 효과가 약하거나 음색이 달라질 수 있고, 모노 출력에서는 사라집니다.

들을 때는 다른 헤드폰 가상화 기능(Windows Sonic, Dolby Atmos for Headphones, 헤드셋의 가상 7.1)을 끄세요. 켜 두면 효과가 두 번 적용됩니다. Lavalink 기본 필터는 이 플러그인 뒤에서 실행되므로 `rotation`이나 강한 이퀄라이저를 함께 쓰면 공간감이 흐려집니다.

### 오토믹스 켜기

크로스페이드에는 두 가지 모드가 있습니다. `simple`은 설정한 커브로 시간만큼 페이드하고, `automix`는 두 곡의 템포·조성·에너지를 분석(미리 로드한 곡마다 디코딩 1회 추가)해 템포가 맞으면 비트 매칭을 하며 곡 쌍마다 전환 소리를 고릅니다. 부분 업데이트 한 번으로 바꿉니다.

```http
PATCH /mixer/123456789012345678
Authorization: <Lavalink password>
Content-Type: application/json

{
	"crossfade": { "enabled": true, "durationMs": 6000, "mode": "automix" }
}
```

오토믹스에는 크로스페이드가 켜져 있어야 합니다. 무음 제거는 독립 기능이라 `silenceSkip.enabled`를 어느 모드와도 함께 쓸 수 있고, 켜져 있으면 페이드 구간을 잡기 전에 이전 곡의 무음 꼬리를 먼저 잘라냅니다.

| 설정 조합 | 동작 |
| --- | --- |
| 아무것도 켜지 않음 | 갭리스 전환만 |
| `silenceSkip`만 | 갭리스 전환 + 무음 제거 |
| `crossfade` simple | 커브에 따른 시간 페이드 |
| `crossfade` automix | 템포를 읽는 페이드 + EQ·필터·이펙트 선택 |
| 어느 크로스페이드 모드든 `silenceSkip`과 함께 | 위와 같되 잘라낸 구간 기준 |

### 오토믹스가 전환을 만드는 방식

아래 플래너가 구간, 템포 동기화 가능 여부, 핸드오프를 정합니다. 그 위에서 오토믹스는 템포 신뢰도, 조성 충돌, 에너지 추세, 이전 곡이 얼마나 갑자기 끝나는지를 보고 곡 쌍마다 서로 독립인 네 축에서 모드를 하나씩 고릅니다.

| 축 | 모드 (전송되는 값) |
| --- | --- |
| 볼륨 | `smoothCrossfade`, `overlap`, `fadeInFadeOut`, `cutInFadeOut`, `fadeInCutOut`, `centerCut`, `linearCrossfade`, `fadeInFastOut`, `fadeInCutOutBarBefore`, `overlapCutOutBarBefore` |
| EQ | `centerBassSwap`, `endBassSwap`, `startBassSwap`, `threeBandFade`, `quickBassCut`, `none`, `longBassCut`, `bassFadeOut` |
| 필터 | `none`, `lowpassOut`, `lowpassIn`, `lowpassInLowpassOut`, `lowpassInHighpassOut`, `highpassIn`, `highpassOut`, `highpassHalfOut`, `highpassInHighpassOut`, `highpassInLowpassOut`, `noiseOutEnd`, `resonantLowpassOut`, `distanceOut` |
| 이펙트 | `none`, `reverbOutCenter`, `reverbCutEnd`, `reverbOutEnd`, `echoHalfCutEnd`, `echoHalfOutEnd`, `echoThreeQuarterCutEnd`, `echoThreeQuarterOutEnd`, `echoOneCutEnd`, `echoOneOutEnd`, `delayHalfCutEnd`, `delayThreeQuarterCutEnd`, `tapeStop`, `echoFreeOutEnd` |

구간이 길수록 고를 수 있는 모드가 늘어납니다. `quickBassCut`을 제외한 EQ 모드는 2.5초, 3밴드 페이드와 이중 스윕은 3.5초가 필요하고 2.5초 미만이면 `quickBassCut`만 쓰입니다. `centerCut`, `fadeInCutOutBarBefore`, `overlapCutOutBarBefore`는 이전 곡을 한 번 자르며(창 중앙 또는 끝 한 마디 전), 컷 엔드 이펙트도 컷을 요구하면 더 이른 쪽이 적용됩니다. 컷 엔드 이펙트와 `overlap` 볼륨, `centerCut`과 모든 이펙트, `threeBandFade`와 다음 곡 로우패스, 다음 곡 하이패스와 이전 곡 저음을 일찍 빼는 EQ(다음 곡 저음은 끝 3분의 1에야 들어옴)처럼 절대 함께 고르지 않는 조합도 있습니다. `tapeStop`은 마지막 1초 안팎 동안 이전 곡이 느려지다 멈추는 효과로 박자가 필요 없지만, 이전 곡을 자르는 볼륨 모드(`fadeInCutOut`, `fadeInCutOutBarBefore`, `overlapCutOutBarBefore`)와만 함께 쓰이고 이전 곡에 로우패스·하이패스가 걸리지 않을 때만 고릅니다. `tapeStop`과 `reverbOutEnd`는 효과가 거의 끝날 때까지(정지의 75%, 리버브는 창의 80% 지점) 다음 곡을 무음으로 두었다가 들여보내 효과가 먼저 단독으로 들리게 하므로, 둘 다 `eq: none`과만 함께 쓰입니다. 축마다 길드에서 최근 몇 번의 선택을 기억하며, 거의 비슷한 대안이 있을 때만 반복에 감점을 줍니다. 선택은 곡 쌍마다 한 번 고정되므로 폴링이 반복돼도 바뀌지 않습니다. `DOWNBEAT_CUT`은 10 ms 마디 컷을 그대로 쓰며 `fadeInCutOut` / `quickBassCut` / `none` / `none`으로 보고됩니다.

`noiseOutEnd`는 이전 곡을 하이패스(20Hz에서 약 1kHz까지)로 걷어 내고 마지막 두 마디(들어가지 않으면 한 마디, 그래도 안 되면 구간의 뒤 60%) 동안 점점 커지며 밝아지는 화이트 노이즈 라이저를 얹어 구간 끝에서 끊습니다. 박자를 믿을 수 있고 구간이 3.5초 이상이어야 하며, 템포 동기가 아닌 쌍이 갑자기 끝날 때 고르고 다른 이펙트, `centerCut`, 겹치는 볼륨 모드와는 함께 쓰지 않습니다.

세 모드는 템포가 전혀 필요 없어서 박자 격자를 믿기 어려울 때(구간 2.5초 이상)의 대체 수단입니다. `resonantLowpassOut`은 레조넌스 피크(Q 3)가 있는 로우패스 스윕으로 닫히는 필터가 또렷하게 들립니다. `distanceOut`은 이전 곡을 1.5kHz까지 로우패스하고 짧고 작은 리버브(RT60 0.6초)를 얹어 음악이 멀어지는 소리를 내며, 라이저처럼 이펙트 슬롯을 차지합니다. `echoFreeOutEnd`는 마지막 1.2초 동안 커지는 고정 360ms 에코로, 몇 번 반복되며 갈수록 어두워집니다.

에코·딜레이 모드는 이전 곡의 박에서 반복 간격(반 박, 3/4박, 한 박)을 정합니다. `delay*` 모드는 피드백을 낮추고 루프 필터를 끄므로 반복이 밝게 남습니다. 박자를 믿을 수 있고 템포 동기가 아닌 쌍에서만 쓰이며, 3/4박·한 박 모드는 지연이 650 ms 이하일 때만 쓰입니다(한 박 에코는 약 92 bpm 이상). `*CutEnd`는 끝 부근에서 이전 곡을 자르고 반복만 이어 가며, `*OutEnd`는 끝까지 send를 올립니다. 직전 전환과 같은 계열은 거의 비슷한 대안이 있을 때 연속으로 고르지 않습니다.

리버브·에코 꼬리는 다음 곡으로 핸드오프된 뒤에도 이어지며, 곡이 바뀌거나 재생이 멈추거나 겹침이 중단되면 끝납니다. 전환마다 `overlapStart` 이벤트와 Lavalink 로그 한 줄에 고른 축과 근거가 남습니다.

### 전환 방식이 정해지는 과정

분석기는 곡 앞뒤의 비트 그리드(템포, 박 위상, 다운비트·프레이즈 신뢰도)와 전환 구간 특성(에너지, 리듬 안정성, 조성)을 추출합니다. `AdaptiveTransitionPlanner`는 이를 곡 쌍마다 하나의 선언형 레시피로 바꿉니다. 근거가 충분하면 가장 정밀한 전략을 쓰고, 약해질수록 단계적으로 낮춥니다.

| 상황 | 전략 | 전송되는 `transitionKind` |
| --- | --- | --- |
| 템포 조정이 필요한데 한쪽이라도 리듬 안정성이 0.35 미만(잔잔한 인트로, 루바토) | 원래 템포의 `ABSOLUTE_FALLBACK`, reason `unstable_rhythm` | `short_crossfade` |
| 템포가 맞고 다운비트·프레이즈 신뢰도가 높음 | `PHRASE_MATCHED_BASS_SWAP`: 최대 32박 페이드, 페이드 중간에서 베이스 교체 | `beat_matched` |
| 템포가 맞고 다운비트 신뢰도가 높음 | `SHORT_BASS_SWAP`: 최대 8박 페이드와 베이스 교체 | `beat_matched` |
| 템포가 맞지만 마디 경계가 불확실하거나 4/4가 아님 | `BEATMATCHED_BLEND`: 박에 맞춘 2·4·8박 페이드 | `beat_matched` |
| 템포 차이가 크고, 두 곡의 다운비트가 확실하며 에너지가 높음 | `DOWNBEAT_CUT`: 마디선에서 10ms 컷 | `crossfade` |
| 사용할 그리드는 없지만 특성은 유효함 | `DEGRADED_FILTER_SWEEP`: 하이패스 스윕, 최대 4초 | `crossfade` |
| 템포 차이가 큰 그 밖의 경우, 다음 곡 그리드가 없음, 메타데이터가 없음, `crossfadeMs`에 맞는 박 수가 없음 | `ABSOLUTE_FALLBACK`: `crossfadeCurve`를 쓰는 원래 템포의 일반 크로스페이드 | `short_crossfade` |

템포 비교는 옥타브를 정규화하므로 반 박자·두 배 템포도 같은 템포로 봅니다. `maxTempoChange` 주변의 불확실 구간에서는 에너지, 리듬, 조성 호환성으로 판단합니다. 페이드 길이는 `crossfadeMs`에서 복구 구간을 뺀 값을 넘지 않습니다. 2·4·8·16·32박 중 맞는 길이가 없으면 설정한 길이와 커브의 일반 크로스페이드로 폴백합니다(`fade_window_too_short`). `crossfadeMs`가 0 이하이면 겹침 없이 전환합니다.

비트 매칭 중에는 다음 곡을 현재 곡의 템포에 맞춘 뒤 핸드오프 전에 원래 속도로 복귀시킵니다. `overlapMs`는 두 곡의 페이드 구간이며, `recoveryMs`는 전체 전환 시간 안에서 다음 곡만 재생하며 속도를 복구하는 구간입니다. 복구는 최소 현재 곡 기준 4박, 템포 변화 1%당 약 300ms이므로 원래 속도로 서서히 돌아갑니다. `crossfadeMs`가 짧으면 2박 페이드가 들어갈 만큼 줄어들며, 최소 500ms 또는 1%당 200ms를 유지합니다. 스트레칭은 두 채널을 하나의 스테레오 SoundTouch 인스턴스로 처리하므로 좌우가 같은 지점에서 이어 붙여져 스테레오 이미지가 유지됩니다.

두 전략이 비슷하면 전환 기억이 해당 길드에서 최근에 쓴 전략에 불이익을 주어 연속 전환이 달라지게 합니다. 플래너의 선호가 뚜렷하면 항상 그 전략이 선택됩니다.

곡의 한쪽 끝에서만 박이 잡히면, 그 템포 근처에서 반대쪽을 다시 측정하고 그래도 안 되면 템포와 박 위상만 대상 구간으로 투영합니다. 이 경우 다운비트와 프레이즈는 검증되지 않은 값이므로 베이스 스왑과 다운비트 컷은 쓰지 않습니다.

다음 곡의 분석이 페이드 구간이 열릴 때까지 끝나지 않으면 최대 2초 기다린 뒤 캐시된 정보로 계획합니다. 늦게 시작한 페이드는 남은 구간에 맞춰 압축되어, 나가는 곡이 예정된 핸드오프 시점에 정확히 무음이 됩니다. 네이티브 템포 스트레치가 실패하면 일반 크로스페이드로 폴백합니다.

신뢰도와 임계값은 대표적인 실제 음악으로 추가 보정이 필요한 휴리스틱입니다. 검출기 세부 동작과 한계는 [BPM 설계 문서](docs/bpm-detector-design.md)를 참고합니다.

### 크로스페이드, 무음 제거, 음량 정규화

크로스페이드는 길드의 `crossfadeCurve`와 합성 진폭 절댓값 `0.9` 이상의 소프트 리미팅을 사용합니다. 겹치는 시간은 항상 `crossfadeMs`이며, 커브는 그 안에서 각 곡의 크기만 바꿉니다.

| 커브 | 페이드 ¼ 지점 (이전 곡 / 다음 곡) | 효과 |
| --- | --- | --- |
| `equalPower` (기본) | 92% / 38% | 전체 파워를 일정하게 유지합니다. 페이드 대부분 동안 두 곡이 모두 또렷이 들려, 긴 페이드는 설정보다 길게 느껴질 수 있습니다. |
| `linear` | 75% / 25% | 게인이 일정한 속도로 바뀝니다. 페이드 중간에 합산 음량이 약 3dB 줄어듭니다. |
| `sCurve` | 84% / 16% | 각 곡이 시작 크기를 더 오래 유지하다가 중간에 교대하므로 두 곡이 크게 겹치는 시간이 가장 짧습니다. 페이드 중간에 합산 음량이 약 3dB 줄어듭니다. |

커브는 일반 페이드와 비트 매칭 페이드에 적용됩니다. 필터 스윕 전환은 자체 선형 램프를 유지합니다. 변경은 다음에 계획되는 크로스페이드부터 적용되며, 이미 진행 중인 페이드는 바뀌지 않습니다. 핸드오프 위치는 앞서 디코딩된 버퍼 위치가 아닌, 템포 조절을 반영해 실제 소비한 다음 곡 소스 샘플 수로 계산합니다.

무음 분석은 탐색 가능한 곡의 시작과 끝 부근을 디코딩합니다. 실시간 감지는 게인 적용 전 메인 PCM을 확인합니다. 길이를 아는 곡은 처음 5초 이후의 끝 구간에서 무음이 확인되어야 조기 전환할 수 있습니다. 스트림은 최소 `max(tailConfirmMs, 3000)` ms의 무음이 필요합니다. 장전된 다음 곡이 있으면 해당 곡으로 전환합니다.

정규화는 K-weighting, 75% 겹침의 400 ms 윈도, 절대·상대 음량 게이트를 사용합니다. 게인은 최대 `1.0`이므로 조용한 곡을 증폭하지 않습니다. REST로 목표 음량을 -30에서 -6 LUFS 사이로 설정할 수 있습니다. 곡 전체 측정이 끝나기 전에는 디코딩한 처음 8초로 잡은 임시 추정값을 적용합니다. 늦게 도착한 측정값으로 게인이 바뀔 때는 1초에 걸쳐 서서히 바뀝니다. 음량을 아직 모르는 곡은 1.0으로 시작하지 않고 이전 곡의 레벨을 이어받습니다. `currentTrackGain`은 현재 곡이 재생 중이거나 향해 가는 레벨을 보고합니다.

### 공지 오디오

`POST /mixer/announce`에 인코딩된 트랙이나 소스 식별자를 보냅니다. 서버에 구성한 TTS 소스의 오디오를 포함해 제공된 음성을 재생하며, 플러그인 자체가 음성을 합성하지는 않습니다.

순차 공지는 크로스페이드와 서브 플레이어를 공유하며 사용 중이면 기다립니다. 병렬 공지는 별도 플레이어를 사용하고 `maxParallelOverlays`의 제한을 받습니다. 두 모드 모두 `channel: "both"`, `"left"`, `"right"`를 지원하며 메인 음악을 덕킹합니다. 그 밖의 `channel` 값은 양쪽 채널로 재생됩니다. 선택 값인 `duckLevel`은 그 공지가 나오는 동안의 음악 크기이며, 그 사이에 시작된 트랙에도 적용됩니다. 메인 플레이어에 재생 중인 트랙이 없어도 공지가 재생됩니다. 이때 플러그인이 내부 무음 트랙(식별자 `lavalink-mixer:idle-carrier`, URI `mixer://idle-carrier`, `isStream: true`)을 재생해 필터 체인을 돌리고, 마지막 공지가 끝나고 약 1초 뒤에 멈춥니다. Lavalink는 이 트랙의 `TrackStartEvent`와 `TrackEndEvent`(종료 사유 `stopped`)를 클라이언트에 그대로 보내며 플러그인이 막을 수 없으므로, 봇은 트랙 식별자가 `lavalink-mixer:idle-carrier`인 이벤트를 무시하고 큐 항목으로 취급하지 않아야 합니다. 봇이 재생하는 트랙은 무음 트랙을 즉시 대체합니다. 무음 트랙이 돌 때 `noReplace=true`로 재생을 요청하면 Lavalink가 무시하므로, 공지가 나갈 수 있는 길드에서는 `noReplace`를 쓰지 마세요. 공지에는 음성 채널 연결과 일시정지가 아닌 플레이어가 필요합니다. `/mixer/announce/cancel`은 재생 중인 순차 공지를 중단합니다. 대기 공지는 `DELETE /mixer/announce/queue?guildId=...`로 따로 비웁니다.

## 큐 프로토콜 v2

다음 곡 선택은 봇이 담당합니다. 첫 곡을 시작한 뒤 장전된 곡으로 전환하는 일은 플러그인이 담당합니다.

1. 서버가 프리페치 구간에서 `MixerNeedNextTrackEvent`를 보냅니다.
2. 봇이 정확한 Lavalink 인코딩 트랙, 에포크, `Idempotency-Key`로 `/mixer/queue/arm`을 호출합니다. 큐가 비었으면 `isEmpty: true`를 보냅니다.
3. 서버가 장전을 수락하고 분석을 예약합니다. `ARMED`는 곡을 수락했다는 뜻이며 분석 완료를 보장하지 않습니다.
4. 서버가 전환한 뒤 `handoffType: "CROSSFADE"` 또는 `"GAPLESS"`인 `MixerAdvancedEvent`를 보냅니다.
5. 봇이 같은 곡을 다시 재생하지 않고 로컬 큐를 동기화합니다.

프리페치 구간은 `crossfadeMs + 7000` ms입니다. 오토믹스 모드에서는 `crossfadeMs + automixPrefetchLeadMs`(기본 20000) ms로 늘어납니다. 이 구간보다 짧은 곡은 `min(15000, 곡 길이 / 3, 곡 길이 - crossfadeMs - 2000)` ms가 재생된 뒤에 요청합니다. 짧은 곡에는 500 ms의 안정화 지연이 있으며 리셋 유예 시간에 따라 발송이 더 늦어질 수 있습니다.

새 작업마다 새 키를 사용하고 같은 요청을 재시도할 때만 키를 재사용합니다. 서버는 길드별 최근 작업 지문 64개를 메모리에 저장합니다. 저장된 키와 지문이 일치하면 중복 응답을 반환하고, 지문이 다르면 HTTP 422를 반환합니다. 새 요청의 에포크가 이전 값보다 낮으면 HTTP 409이며 같은 에포크는 허용합니다. 리셋, 캐시 퇴출, 프로세스 재시작 이후에는 중복 방지 범위가 제한됩니다.

큐의 첫 곡이 바뀌면 더 높은 에포크와 새 키로 `/mixer/queue/invalidate`를 호출합니다. 장전된 곡을 비우고 프리페치 구간 안에서 다음 곡을 다시 요청할 수 있습니다. 사용자 스킵과 정지는 `/mixer/queue/override`의 `PLAY_NOW` 또는 `STOP`을 사용합니다. 플레이어 변경은 순서가 보장되는 실행기에서 처리하므로 `MixerOverriddenEvent`로 실행 완료를 확인합니다.

봇 시작이나 세션 재개 시 `/mixer/reset`으로 에포크를 동기화합니다. 리셋은 기존 값과 요청 값 중 큰 에포크를 유지하며 기본 1500 ms의 유예 구간을 엽니다. HTTP 409는 `lastKnownEpoch`를 기준으로 처리하고, `PRE_RESET_ARRIVAL`이면 `windowOpenAt`도 확인합니다.

### 전환 보존과 곡 경계 건너뛰기

장전 요청은 다음 선택 필드를 지원합니다.

| 필드 | 동작 |
| --- | --- |
| `preserveTransition` | 이 경계의 자동 겹침과 무음 제거를 생략합니다. 한 번의 장전에만 적용되며 지속적인 앨범 모드가 아닙니다. |
| `startPositionMs` | 다음 곡의 최소 시작 위치입니다. 겹침 없는 전환과 보존 전환에도 적용됩니다. 0이 아닌 값은 탐색 가능하며 500 ms보다 많은 재생 시간이 남은 곡에만 허용됩니다. |
| `outgoingEndPositionMs` | 현재 곡의 유효 종료점입니다. 여기서 페이드를 끝내거나 겹침 없이 다음 곡으로 전환합니다. 탐색 가능한 현재 곡, 비어 있지 않은 다음 곡, `preserveTransition: false`가 필요합니다. |

각 노드의 `/mixer/info`에서 `incomingStartPositionSupported`와 `outgoingEndPositionSupported`를 확인합니다. 두 위치 필드는 ms 단위이며 장전 요청의 멱등성 판정에 포함됩니다. `isEmpty: true`와 함께 보내지 않습니다. 현재 곡 종료점은 곡의 시작과 끝에서 각각 500 ms보다 멀어야 합니다. 장전 시 이미 지났거나 현재 위치에서 500 ms 이내인 종료점은 무시합니다.

봇은 SponsorBlock 구간처럼 인트로·아웃트로 경계를 이 옵션에 전달할 수 있습니다. 구간 조회와 선택은 봇이 담당합니다. `overlapStart.incomingStartMs`는 실제 겹침 재생에 선택된 다음 곡 시작 위치입니다.

## REST API

모든 요청은 `Bearer` 접두사 없이 Lavalink 비밀번호를 `Authorization` 헤더로 보냅니다. JSON의 길드 ID는 문자열입니다. 정확한 스키마, 응답, 수치 범위는 [OpenAPI](api/openapi.yaml)를 참고합니다. 생략한 선택 설정은 기존 값을 유지하며, 전달한 숫자는 명세의 허용 범위로 제한됩니다.

### 큐 및 재생

아래 네 큐 제어 작업에는 `Idempotency-Key`가 필요합니다.

| 메서드 | 경로 | 요청 | 결과 |
| --- | --- | --- | --- |
| `GET` | `/mixer/info` | 없음 | 실행 버전, 프로토콜 버전, 시작·종료 위치 지원 여부, `mixer_native` 상태 |
| `GET` | `/mixer/state?guildId=...` | 길드 ID 쿼리 | 상태, 설정, 분석, 게인, BPM, 조성 추정, 전환 진단 |
| `POST` | `/mixer/analyze` | `{ guildId, encodedTrack }` | HTTP 202와 `accepted`. 캐시 예열이며 장전·재생하지 않음 |
| `POST` | `/mixer/queue/arm` | `{ guildId, epoch, encodedTrack?, isEmpty?, preserveTransition?, startPositionMs?, outgoingEndPositionMs? }` | 다음 곡 또는 빈 큐 수락 |
| `POST` | `/mixer/queue/invalidate` | `{ guildId, epoch }` | 장전 취소 및 조건에 따른 다음 곡 재요청 |
| `POST` | `/mixer/queue/override` | `{ guildId, epoch, action, encodedTrack? }` | `STOP` 또는 트랙이 필요한 `PLAY_NOW` 예약 |
| `POST` | `/mixer/reset` | `{ guildId, epoch, windowOpenGraceMs? }` | 에포크 동기화 및 대기 전환 상태 초기화. `windowOpenGraceMs`는 최대 60000 |

### DSP 설정 및 공지

다음 API에는 `Idempotency-Key`가 필요하지 않습니다.

| 메서드 | 경로 | 요청 |
| --- | --- | --- |
| `PATCH` | `/mixer/{guildId}` | 부분 업데이트이며 모든 섹션과 필드가 선택입니다: `{ crossfade?: { enabled?, durationMs?, curve?, mode? }, normalization?: { enabled?, targetLufs? }, silenceSkip?: { enabled?, thresholdDb?, minSoundMs?, headScanMs?, tailScanMs?, tailConfirmMs? }, key?: { enabled?, scanMs? }, spatial?: { enabled?, intensity?, hrtf? } }`. 길이 500–30000 ms, 커브 `equalPower`/`linear`/`sCurve`, 모드 `simple`/`automix`. 빈 본문이나 알 수 없는 커브·모드·HRTF는 400을 반환하며 아무것도 바꾸지 않습니다. |
| `GET` | `/mixer/hrtfs` | 없음. `spatial.hrtf`에 쓸 수 있는 이름 목록 `{ hrtfs: [{ name, source }] }`. source는 `builtin`, `bundled`, `folder` |
| `POST` | `/mixer/announce` | `{ guildId, identifier?, encodedTrack?, duckLevel?, gain?, mode?, channel? }`, HTTP 202 |
| `POST` | `/mixer/announce/cancel` | `{ guildId }` |
| `DELETE` | `/mixer/announce/queue?guildId=...` | 길드 ID 쿼리 |

## WebSocket 이벤트

기존 Lavalink WebSocket 연결에서 다음 사용자 정의 메시지를 처리합니다.

```jsonc
// 요청을 받으면 다음 곡을 장전합니다.
{ "op": "mixer", "type": "MixerNeedNextTrackEvent", "guildId": "123", "remainingMs": 12000, "currentTrackEncoded": "..." }

// 비트 매칭 시작. 전체 전환 시간에는 다음 곡만 재생하는 속도 복구 구간도 포함됩니다.
{ "op": "mixer", "type": "overlapStart", "guildId": "123", "crossfadeMs": 4500, "overlapMs": 4000, "recoveryMs": 500, "handoffInMs": 4500, "incomingStartMs": 13520, "beatMatched": true, "mode": "automix", "axes": { "volume": "smoothCrossfade", "eq": "centerBassSwap", "filter": "none", "effect": "reverbOutEnd" }, "axesReason": "F=4000ms sync=true clash=false rising=false falling=false hardEnd=false beatSure=true noData=false", "axesScore": 0.55, "fadeBeats": 8, "targetBpm": 120.0, "rateRatio": 1.016, "transitionKind": "beat_matched", "track": { "identifier": "next-track", "title": "Next track" } }

// 서버는 이미 다음 곡으로 전환했습니다. 로컬 큐를 동기화합니다.
{ "op": "mixer", "type": "MixerAdvancedEvent", "guildId": "123", "epoch": 2, "encodedTrack": "...", "handoffType": "CROSSFADE", "handoffId": "550e8400-e29b-41d4-a716-446655440000" }

{ "op": "mixer", "type": "overlapEnd", "guildId": "123", "reason": "handoff", "beatMatched": true }
{ "op": "mixer", "type": "MixerOverriddenEvent", "guildId": "123", "epoch": 3, "requestId": "key", "action": "PLAY_NOW" }

// 병렬 공지 시작 및 종료.
{ "op": "mixer", "type": "announceStart", "guildId": "123", "announcementId": 1, "mode": "parallel", "track": { "identifier": "notice", "title": "Notice" } }
{ "op": "mixer", "type": "announceEnd", "guildId": "123", "announcementId": 1 }
```

`handoffId`는 크로스페이드 전환에 사용됩니다. 중단된 겹침은 `reason: "aborted"`를 보냅니다. `overlapStart` 이후 네이티브 템포 조절이 실패하면 `overlapEnd`는 `beatMatched: false`, `fallbackReason: "timescale_native_failed"`를 보낼 수 있습니다. 순차 공지의 `announceEnd`에는 `announcementId`가 없습니다. `announceEnd`는 항상 같은 공지의 `announceStart` 뒤에 옵니다. 시작 전에 트랙이 끝나거나 실패한 공지는 두 이벤트를 모두 보내지 않습니다.

## 재생 상태 확인

시작한 크로스페이드마다 INFO 한 줄을 남깁니다. `beatMatched`, 적용·폴백 이유,
두 곡의 BPM·조성과 신뢰도, 분석 구간, RMS 에너지, 리듬 안정성, 선택한 전략, 페이드 커브, 실제 적용한
템포 비율·페이드 박 수를 확인할 수 있습니다. BPM·조성 분석 방법과 판정에
사용한 신뢰도·템포 변경 한계도 표시합니다. 측정값이 없거나 판단이 모호하면
이를 명시하며, 신뢰도는 휴리스틱 점수이고 조성은 분석 구간의 추정치입니다.

진행 상황·보조 버퍼 부족·지연 시작·핸드오프 상세는 DEBUG로 출력합니다.
전환 중단과 재생 실패 경고는 유지합니다.
필드 설명과 DEBUG 설정은 [콘솔 진단](docs/development.md#read-transition-logs)을 참고하세요.

테스트 중 `GET /mixer/state?guildId=...`를 확인합니다.

- 겹침 오디오가 들리지 않으면 `mixerFilterActive`, `nextTrackIdentifier`, `subTrackIdentifier`를 확인합니다.
- 큐 소유권이나 분석이 멈춘 것 같으면 `state`, `lastKnownEpoch`, `hasNext`, `analysisState`를 확인합니다. `analysisState`는 진행 중인 분석이나 다음 곡 슬롯을 반영합니다. `ready`가 BPM 그리드 준비까지 보장하지는 않습니다.
- 최근 전환 결정과 진행 중인 핸드오프 시간은 `transitionKind`, `decisionReason`, `crossfadeHandoffInMs`로 확인합니다. `beat_matched`는 선택한 계획이므로 완료 이벤트에서도 폴백 여부를 확인합니다.
- 설정된 모드는 `crossfadeMode`, 지금 진행 중인 오토믹스 전환의 볼륨·EQ·필터·이펙트 모드는 `currentTransition`으로 확인합니다(대기 중이거나 simple이면 null).
- `currentTrackBpm`을 표시하기 전에 `currentTrackBpmIdentifier`가 현재 곡과 일치하는지 확인합니다. 분석이 진행 중이거나 비활성화된 경우 BPM·게인 값이 아직 없을 수 있습니다.

`POST /mixer/analyze`는 탐색 가능한 후보곡의 활성화된 무음·BPM·조성·전환 특성 캐시를 단일 트랙 오픈으로 미리 채웁니다. HTTP `202`는 비동기 접수를 뜻하며 분석 완료를 의미하지 않습니다. 무음이나 BPM 분석이 활성화된 10분 이하의 탐색 가능한 곡은 순차 단일 패스 과정에서 정규화 음량도 함께 계산하므로, 이후 장전 시 추가 오픈이 발생하지 않습니다. 모든 분석은 실제 메인·서브 재생과 격리된 전용 디코더에서 수행됩니다.

## 조성 추정

크로스페이드 모드와 독립적으로 조성 분석을 활성화할 수 있습니다.

```http
PATCH /mixer/123456789012345678
Content-Type: application/json

{"key":{"enabled":true,"scanMs":30000}}
```

`GET /mixer/info`의 `keyDetectionSupported: true`로 지원 여부를 확인하고,
`/mixer/state`의 `currentTrackKey`·`nextTrackKey`에서 결과를 조회합니다.

```json
{"type":"estimated","identifier":"track-id","windowStartMs":0,"windowEndMs":30000,"key":"G","scale":"minor","confidence":0.7}
```

표시 전에 결과의 `identifier`가 봇이 확인한 곡과 같은지 비교하세요.
결과가 null이면 비활성화·분석 대기·곡 없음·지원하지 않는 곡 중 하나입니다.
판단하기 어려우면 `type: "unknown"`과 `silence`, `ambiguous_key` 같은
`reason`을 반환합니다. Unknown도 완료된 결과로 캐싱하며 반복 분석하지 않습니다.

길이를 알고 탐색할 수 있는 곡의 시작 구간을 별도 디코더로 분석합니다.
`scanMs` 기본값은 30000이며 5000–60000 ms로 제한합니다. BPM 시작 구간과
범위가 맞으면 이미 디코딩한 PCM을 재사용합니다. `/mixer/analyze`로 조성만
미리 분석할 수도 있으며 재생 큐를 바꾸지 않습니다. 캐시는 곡 식별자 기준이므로
`scanMs`를 바꿔도 기존 결과를 무효화하지 않습니다.

결과는 분석한 구간의 추정치입니다. 전조·관계장단조·비음악 신호는 판단이
어려울 수 있고, confidence는 정답 확률이 아닌 휴리스틱 점수입니다.
실제 음악에 대한 정확도 보정은 아직 완료하지 않았습니다.

전환은 페이드 시작 최대 2초 전부터 보조 디코더를 준비하고, 공유 스케줄러
밖에서 PCM 확보를 기다린 뒤 메인 음량을 줄입니다. 준비가 늦으면 핸드오프까지
남은 시간으로 페이드를 진행하며 새 곡 앞부분을 따라잡기 용도로 버리지 않습니다.
PCM을 확보하지 못하면 원래 다음 곡을 유지해 갭리스 전환할 수 있습니다.

---

## 아키텍처

봇은 전체 큐와 다음 곡 선택을 담당하고, 플러그인은 첫 곡 이후의 자동 전환을 담당합니다. 길드마다 믹서·프로토콜 제어기·서브 플레이어·별도 분석 경로가 있으며 병렬 공지는 각각 전용 플레이어를 사용합니다.

```mermaid
flowchart TD
	bot["봇: 큐와 사용자 명령"] --> rest["MixerRestHandler"]
	rest --> registry["MixerPlugin"]
	registry --> guild["GuildMixer"]
	guild --> protocol["ProtocolController"]
	guild --> main["메인 플레이어"]
	guild --> secondary["서브 플레이어"]
	guild --> analysis["분석 플레이어"]
	guild --> overlays["병렬 공지"]
	analysis --> caches["트랙별 분석 캐시"]
	caches -.->|"그리드, 특성, 무음, 게인"| guild
	main --> socket["메인 세션 WebSocket"]
	socket -->|"op: mixer 이벤트"| bot
```

### PCM 경로와 분석 격리

```mermaid
flowchart LR
	main["메인 PCM"] --> mix["MixerFilter"] --> downstream["후속 필터"] --> voice["Opus 인코딩 후 Discord"]
	secondary["서브 PCM"] --> tempo["선택적 템포 조절"] --> queue["SiphonQueue"] --> mix
	overlay["병렬 공지 PCM 큐"] --> mix
	analysis["분석 PCM"] --> measurements["무음, 음량, BPM, 전환 특성"]
```

Discord로 출력하는 플레이어는 메인 하나뿐입니다. 서브 캡처 큐는 PCM과 소스 진행량을 함께 보관합니다. 분석용 PCM은 실시간 재생과 격리된 전용 플레이어·`SiphonQueue`에서 처리되며, 캐시된 측정 결과만 전환 계획과 게인에 반영됩니다. `TrackAnalysisService.analyze`는 분석당 소스 트랙을 **최대 1회만** 오픈하며(10분 이하 또는 음량 정규화 활성화 시 `0 -> EOF` 순차 스트리밍 단일 패스, 10분 초과+정규화 OFF 시 `SiphonQueue.markSeekPerformed()` 기반 세션 내 seek 단일 오픈), `GuildMixer`는 메인 트랙 시작·프리분석 예열·백필을 단일 스캔으로 통합하고 실패 재시도를 5초 쿨다운 후 1회로 제한합니다. 자세한 내용은 [docs/analysis-pipeline.ko.md](docs/analysis-pipeline.ko.md)를 참고하세요. 순차 공지는 겹침 재생과 서브 플레이어를 공유하고, 병렬 공지는 각각 별도 큐를 사용합니다.

### 핸드오프와 봇 큐 동기화

```mermaid
sequenceDiagram
	participant Bot as 봇
	participant Mixer as 믹서
	participant Main as 메인 플레이어
	Mixer-->>Bot: MixerNeedNextTrackEvent
	Bot->>Mixer: 트랙, 에포크, 키로 장전
	Mixer-->>Bot: ARMED 수락, 분석은 진행 중일 수 있음
	Mixer->>Mixer: 전환 계획 후 서브 PCM 합성
	Mixer-->>Bot: 겹침을 사용하면 overlapStart
	Mixer->>Main: 소비한 소스 위치에서 다음 곡 복제본 재생
	Mixer-->>Bot: MixerAdvancedEvent
	Bot->>Bot: 재생 호출 없이 예약한 큐 항목 확정
```

핸드오프에서도 메인 플레이어는 유지합니다. 다음 곡의 복제본을 만들고 실제 시작 위치에 소비한 소스 샘플의 진행량을 더해 탐색합니다. 디코더는 버퍼 때문에 청취 지점보다 앞설 수 있으며 템포 조절 시 출력 시간과 소스 진행량도 다릅니다. 디코더 위치를 그대로 쓰면 아직 듣지 않은 부분을 건너뛸 수 있습니다.

| 관심사 | 담당 |
| --- | --- |
| 전체 큐, 반복된 같은 음원의 항목 구분, 사용자 선택 | 봇 |
| 다음 곡 장전 슬롯, 에포크 검증, JIT 요청 | `ProtocolController`, `EpochGate` |
| 서브 재생, 전환 계획, 게인, 오버레이 | `GuildMixer` |
| 백그라운드 측정과 공용 캐시 | `TrackAnalysisService`, `AnalysisCaches` |
| PCM 게인 적용, 합성, 다음 필터 전달 | `MixerFilter` |

### 스레딩과 교체 플레이어

공용 스케줄러는 20 ms마다 서브 출력을 배출하고 다섯 틱마다 전환을 검사합니다. 분석은 공용 워커 풀, 프로토콜의 순서가 필요한 작업은 길드별 실행기를 사용합니다. 오디오 콜백과 플레이어 콜백도 상태에 접근합니다.

오디오 콜백에서는 PCM을 합성하고 후속 필터로 전달합니다. 트랙 로드, 분석, 블로킹 대기는 다른 경로에서 처리합니다. 샘플 단위의 제한된 큐가 청크 크기 차이를 흡수하고, 언더플로는 0으로 채우며 오버플로는 오래된 오디오를 제거합니다.

길드 상태 락은 전환 결정을 보호하고 `playerMutationLock`은 메인 플레이어 변경을 직렬화합니다. 실제 플레이어 변경 전에는 상태 락을 놓고 에포크·순번·트랙 동일성을 다시 검사합니다. 필터는 청크마다 현재 길드 믹서를 조회하므로 재접속으로 교체된 인스턴스를 사용할 수 있습니다. 피더 선출로 한 필터 체인만 공용 게인과 서브 PCM을 진행시킵니다.

[아키텍처 문서](docs/architecture.md)에 실행 문맥, 락 순서, 오디오 흐름, 프로토콜 상태 차트가 있습니다. [상세 연동 가이드](examples/lavalink-client/README.ko.md)는 큐 예약, 이벤트 중복 처리, 재시도·재접속 복구, 곡 경계 옵션을 설명합니다.

## 소스 빌드

CI와 같은 JDK 17을 사용합니다. 현재 코드는 Kotlin 2.1.20과 Gradle 8.14.1 래퍼를 사용합니다. 최초 의존성 다운로드에는 Maven Central과 `maven.lavalink.dev` 접근이 필요합니다.

```bash
# 컴파일, 테스트, 플러그인 패키징
./gradlew build

# 테스트 없이 JAR 패키징
./gradlew jar

# 아티팩트 버전 지정
./gradlew build -Pversion=1.2.3
```

결과물은 `build/libs/lavalink_mixer-<version>.jar`입니다. 버전은 `MIXER_VERSION`, `-Pversion`, 현재 커밋의 정확한 Git 태그, `0.0.0-SNAPSHOT` 순서로 결정합니다. 앞의 `v`는 제거합니다. `/mixer/info`는 실행 중인 JAR에 포함된 버전을 반환합니다.

선택 테스트와 실제 연동 검증은 [개발 가이드](docs/development.md)를 참고합니다. 로컬 오디오 통합 테스트는 생성한 WAV 파일로 Lavaplayer를 검증합니다. 실제 Discord 음성 연결을 통한 재생까지 보장하지는 않습니다.

## 라이선스

Copyright 2026 mochilabs. [Apache License 2.0](LICENSE)에 따라 배포합니다. 재배포할 때는 [NOTICE](NOTICE) 파일을 함께 포함하세요. v1.3.1까지는 Unlicense로 배포했으며, 해당 버전은 계속 그 조건으로 쓸 수 있습니다. 동봉된 HRTF 데이터는 제3자의 것입니다. [NOTICE.txt](src/main/resources/mixer-hrtf/NOTICE.txt)를 참고하세요.
