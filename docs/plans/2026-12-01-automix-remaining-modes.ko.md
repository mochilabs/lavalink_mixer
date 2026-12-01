# Automix 남은 21개 모드 — 구현 계획

짝 문서: [2026-11-30-spotify-automix-effects.ko.md](2026-11-30-spotify-automix-effects.ko.md) (요구사항 · 규칙),
[2026-11-30-spotify-automix-effects-impl.ko.md](2026-11-30-spotify-automix-effects-impl.ko.md) (구현 설계).
이 문서는 이미 구현된 모드 위에 **빠진 21개를 어떤 순서로 어디에 추가하는지** 정한다.
수치는 모두 초안이며 `AutomixRecipeBuilder` 상단 표에 모아 귀로 튜닝한다. 코드는 아직 바뀌지 않았다.

개정: 2026-12-01 코드 대조 리뷰 반영 (저음 구멍 조합, 컷 지점 통합, 와이어 이름, 개수, 딜레이·노이즈 설계).

## 1. 범위

목표 목록은 볼륨 10 · EQ 8 · 필터 10(`none` 제외) · 효과 12(`none` 포함), 합계 40개다.
지금 구현된 것은 19개, 남은 것은 21개다. enum 값으로 세면 지금 20개(필터 `none` 포함), 완료 후 41개다.

| 축 | 목표 | 구현됨 | 추가 | 완료 후 enum 값 |
|---|---|---|---|---|
| 볼륨 | 10 | 5 | 5 | 10 |
| EQ | 8 | 5 | 3 | 8 |
| 필터 | 10 (+`none`) | 4 (+`none`) | 6 | 11 |
| 효과 | 12 | 5 | 7 | 12 |

조합 수는 5×5×5×5 = 625에서 10×8×11×12 = 10,560으로 늘어난다.

## 2. 모드 정의와 와이어 이름

`ResolvedAxes.describe()`와 REST에 노출되는 이름은 camelCase다. F는 전환 길이(fade), bar는 4박 길이(outgoing 그리드 기준)다.

### 볼륨 (5)

| 와이어 이름 | 정의 |
|---|---|
| `centerCut` | 창 중앙(0.5F)에서 outgoing 컷(`DryCut`, 램프 10ms), 같은 지점에서 incoming 컷 인(`CutIn`). 그리드가 있으면 가까운 마디선에 스냅 |
| `linearCrossfade` | outgoing 1→0, incoming 0→1을 F 전체에 걸쳐 **선형**으로 교차 (`smoothCrossfade`는 S자). `crossfade`는 로그의 `strategy=crossfade`, 설정 `crossfade.mode`와 겹쳐서 쓰지 않는다 |
| `fadeInFastOut` | incoming은 F 전체에 걸쳐 페이드 인, outgoing은 앞 25%에서 빠르게 아웃 |
| `fadeInCutOutBarBefore` | incoming 페이드 인, outgoing은 풀볼륨 유지 후 종료 1마디 전(`F - bar`, 다운비트가 확실하면 그 마디선)에 컷 |
| `overlapCutOutBarBefore` | `overlap` 곡선(둘 다 1.0, 앞쪽에서 incoming이 빠르게 올라옴) + 같은 컷 위치 |

### EQ (3)

| 와이어 이름 | 정의 |
|---|---|
| `none` | EQ 자동화 없음. 체인은 지금처럼 2밴드 크로스오버를 지나며 게인 1로 합친다(LR4 합은 올패스라 들리는 차이 없음). 스킵 경로는 만들지 않는다 |
| `longBassCut` | outgoing 저음을 앞 5%에서 0.25F까지 등파워로 0으로 내린 뒤 끝까지 0으로 유지. incoming 저음은 건드리지 않는다. **정의 확정 필요** (8절) |
| `bassFadeOut` | outgoing 저음을 F 전체에 걸쳐 등파워로 1→0. incoming 저음은 건드리지 않는다 |

세 컷 계열의 차이는 램프 길이가 아니라 **저음이 빠진 상태가 언제부터 유지되는지**로 둔다.
`quickBassCut`은 5%에서 8ms로 바로 빠지고, `longBassCut`은 0.25F까지 천천히 빠지며, `bassFadeOut`은 끝에서야 0이 된다.

### 필터 (6)

| 와이어 이름 | outgoing | incoming |
|---|---|---|
| `highpassIn` | — | HPF 4500→20Hz |
| `highpassOut` | HPF 20→4500Hz | — |
| `highpassHalfOut` | HPF 20→약 1kHz | — |
| `highpassInHighpassOut` | HPF 20→4500Hz | HPF 4500→20Hz |
| `highpassInLowpassOut` | LPF 20kHz→220Hz | HPF 4500→20Hz |
| `noiseOutEnd` | HPF 20→약 1kHz + 노이즈 라이저 | — |

- 스윕은 기존 `FilterCutoff`(`logarithmic = true, holdEnd = true`)를 쓴다. 필터는 트랙마다 하나라 outgoing과 incoming이 서로 다른 타입이어도 된다. 새 DSP 없음.
- 로그 스윕이라 4500→20Hz의 0.2F 지점은 약 1.5kHz, 0.5F 지점은 약 300Hz다. EQ 조합 규칙(4절)은 이 값을 기준으로 정했다.
- `noiseOutEnd`만 신규 DSP다(3절 5항). A에는 HPF 스윕을 걸고, 끝 2마디에 화이트 노이즈를 BPF 스윕으로 섞는다(8절 4·5항).

### 효과 (7)

지연은 기존 `echoHalfCutEnd`와 같은 공식 `fraction × 60000 / BPM`이며 `ECHO_MIN_DELAY`(4,800)~`ECHO_MAX_DELAY`(31,200 = 650ms) 안으로 클램프한다.

| 와이어 이름 | 지연 | 피드백 | 끝 처리 |
|---|---|---|---|
| `echoHalfOutEnd` | 1/2박 | 0.45 | 아웃 엔드 |
| `echoThreeQuarterCutEnd` | 3/4박 | 0.45 | 컷 엔드 |
| `echoThreeQuarterOutEnd` | 3/4박 | 0.45 | 아웃 엔드 |
| `echoOneCutEnd` | 1박 | 0.45 | 컷 엔드 |
| `echoOneOutEnd` | 1박 | 0.45 | 아웃 엔드 |
| `delayHalfCutEnd` | 1/2박 | 0.3, 루프 필터 끔 | 컷 엔드 |
| `delayThreeQuarterCutEnd` | 3/4박 | 0.3, 루프 필터 끔 | 컷 엔드 |

- 효과 축은 **send와 dry 컷만** 정한다. dry가 서서히 줄어드는 것은 볼륨 축의 일이다.
  - 컷 엔드: send를 올리다가 컷 지점에서 outgoing dry를 자르고(`DryCut`), wet 꼬리만 incoming 위로 흘린다.
  - 아웃 엔드: `DryCut` 없이 send를 F 끝까지 올린다(`reverbOutEnd`와 같은 형태).
- 딜레이는 같은 `TempoSyncedEcho`에 피드백을 낮추고 루프 필터를 끈 것이다(8절 3항). 꼬리 상한도 반복 수에 맞춰 짧게 잡는다.

## 3. 구조상 바뀌는 곳

1. **`AutomixAxes.kt`**
   - enum 4개에 값 추가.
   - `EffectMode`에 `cutEnd: Boolean`, `family`(REVERB/ECHO/DELAY) 속성을 생성자 인자로 둔다. `isCutEnd`는 목록 비교 대신 이 속성을 읽는다.
   - `VolumeMode`에 `cutsOutgoing: Boolean` 속성을 둔다(`fadeInCutOut`, `centerCut`, `*CutOutBarBefore`).
   - `EffectType`은 `REVERB`, `ECHO`, `NOISE`로 바꾼다(`ECHO_HALF` 이름 변경). `EffectType`은 외부에 노출되지 않는다. 딜레이는 `ECHO` + 낮은 피드백이므로 별도 타입을 두지 않는다.
2. **`AutomixRecipeBuilder.kt`**
   - **컷 지점 통합.** `dryCutSample(f, effect)`를 `outgoingCutSample(f, axes, barSamples)`로 바꾼다. 볼륨 컷과 효과 컷 중 **이른 쪽 하나**를 정하고, 다음 셋이 모두 그 값을 쓴다.
     - `DryCut` 하나만 넣는다.
     - `swapPoint`의 클램프(`w ≤ cut - swapRamp`). 지금은 효과 컷만 넘겨서 볼륨 컷 앞에서 스왑이 늦어질 수 있다.
     - 효과 send 구간. send는 페이더 앞 신호(`mainPre`)를 받으므로, 컷 뒤까지 send가 열려 있으면 들리지 않는 신호로 wet이 만들어진다. send 끝을 컷 지점으로 당긴다.
   - `addVolume`, `addEq`, `addFilter`, `addEffect`에 분기 추가.
   - 에코/딜레이는 `echo(fraction, feedback, cutEnd)` 공통 함수 하나로 만든다. send 시작은 지금처럼 컷(또는 F) 2박 앞이다.
   - 노이즈는 `recipe.effect` 자리에 `EffectParams(type = NOISE, ...)`로 넣고, 레벨은 `EffectSend`로 자동화한다. 노이즈와 효과 동시 사용은 금지(4절)라서 슬롯이 겹치지 않는다.
3. **`AutomixAxisSelector.kt`**
   - 모드마다 게이트·점수·금지 조합 추가(4절).
   - **후보 줄이기.** 지금은 625개 조합을 모두 만든 뒤 게이트를 본다. 축마다 단독 게이트를 먼저 걸러 후보 목록을 만들고, 그 곱에서만 `crossOk`를 본다. `select`는 guild `lock`을 잡은 채 돈다(`AxisSelectionCache.getOrSelectLocked`).
   - **계열 반복 패널티.** 에코 계열 7종은 점수 조건이 같아서 jitter로 하나가 뽑히고, 지금의 enum 값 단위 패널티로는 "매번 에코"가 걸러지지 않는다. 직전 효과와 `family`가 같으면 `REPEAT_PENALTY`를 따로 준다.
4. **`TempoSyncedEcho.kt`**: 지연 버퍼는 1초(48,000)다. 에코 1박은 BPM 약 92 이상에서만 상한 650ms 안에 들어온다. 이번에는 버퍼를 늘리지 않고 느린 곡은 게이트로 막는다. 피드백은 이미 `EffectParams`로 받는다. 딜레이용 `loopFilter` 플래그 하나만 추가한다(끄면 루프의 HPF/LPF를 건너뜀).
5. **신규 `audio/NoiseSweep.kt`** (4단계)
   - `TransitionEffectProcessor` 구현. `processAdd`의 입력 신호는 쓰지 않고, send 값을 노이즈 레벨로 쓴다.
   - 노이즈는 필드 상태 xorshift로 만든다(`java.util.Random`은 원자 연산을 쓰므로 쓰지 않는다).
   - `PcmBiquadFilter`에 `setBandPass`를 추가한다(지금은 low/high/all-pass만 있다).
   - 버퍼와 필터는 생성자에서 잡는다. `TransitionEffectBus.ensureAllocated`가 노이즈 프로세서도 만들고, `activate`는 `type`으로 프로세서를 고른다.
6. **문서·API**: `api/openapi.yaml`의 `CurrentTransitionAxes` enum(418~422행), README(.ko), `docs/migration(.ko).md`. 기존 와이어 이름을 쓰는 테스트 5개(`AutomixAxisSelectorTest`, `AutomixRecipeBuilderTest`, `MixerFilterAutomixTest`, `TransitionEffectsDspTest`, `TransitionEffectBusTest`). `examples/`에는 사용처가 없다.

## 4. 선택기 규칙 (초안)

점수 없는 모드는 영원히 뽑히지 않으므로 모드마다 최소 한 가지 "선택될 상황"을 정한다.

| 모드 | 게이트 | 점수가 오르는 상황 |
|---|---|---|
| `centerCut` | 데이터 있음, F ≥ 2.5s | 키 충돌(`clash`) |
| `linearCrossfade` | 항상 | 박자 동기(`sync`)이고 데이터 있음 |
| `fadeInFastOut` | F ≥ 2.5s | outgoing이 더 큼(`falling`), 키 충돌 |
| `fadeInCutOutBarBefore` | `beatSure`, F ≥ 2 bar | 끝이 abrupt(`hardEnd`) |
| `overlapCutOutBarBefore` | `sync`, 키 충돌 없음, `beatSure`, F ≥ 3.5s | 박자 동기 |
| EQ `none` | 항상 | 컷 계열 볼륨(컷이 저음 충돌을 가림) |
| `longBassCut` | F ≥ 2.5s | 키 충돌 |
| `bassFadeOut` | F ≥ 2.5s | 에너지 하강(`falling`) |
| 필터 HPF 5종 | F ≥ 2.5s (인+아웃 조합은 3.5s) | 에너지 상승(`rising`)은 `highpassIn`, 하강은 `highpassOut` 계열 |
| `noiseOutEnd` | `beatSure`, F ≥ 3.5s | 박자 비동기에서 끝이 abrupt |
| 에코 1/2 `OutEnd` | `echoHalfCutEnd`와 같은 게이트 | 박자 비동기 |
| 에코 3/4, 1 | 위 게이트 + 지연 ≤ 650ms | 박자 비동기 |
| 딜레이 | 에코와 같은 게이트 | 박자 비동기이고 `hardEnd`가 아님(가벼운 반복) |

### 금지 조합 (기존 `crossOk`에 추가)

**저음 구멍.** A의 저음이 빠졌는데 B의 저음이 아직 안 들어오는 구간이 생기는 조합이다.

| 조합 | 이유 |
|---|---|
| `centerCut` + `endBassSwap` | 0.5F에 A가 꺼지고 B의 저음은 0.8F까지 0 |
| `centerCut` + `threeBandFade` | B의 LOW 밴드가 0.35F~0.85F에 걸쳐 올라옴. `threeBandFade`는 `swapPoint` 클램프를 받지 않음 |
| `*CutOutBarBefore` + `threeBandFade` | 같은 이유. 컷이 0.85F보다 이를 수 있음 |
| HPF in 계열(`highpassIn`, `highpassInHighpassOut`, `highpassInLowpassOut`) + `startBassSwap`·`centerBassSwap` | 스왑 지점에서 B의 HPF가 약 1.5kHz~300Hz라 B의 저음이 막힘 |
| HPF in 계열 + `threeBandFade` | 기존 lowpassIn 금지와 같은 이유(밴드 곡선과 스윕이 겹침) |
| HPF out 계열(`highpassOut`, `highpassHalfOut`, `highpassInHighpassOut`, `lowpassInHighpassOut`) + `endBassSwap` | A의 저음이 일찍 빠지고 B의 저음은 0.8F까지 0 |

`*CutOutBarBefore`와 `fadeInCutOut`의 볼륨 컷 앞 스왑은 3절 2항의 컷 지점 통합으로 `swapPoint`가 당겨지므로 금지하지 않는다.

**컷과 효과.**
- `centerCut` + 효과 전부(`none` 제외) 금지. A가 0.5F에 꺼지므로 효과가 걸릴 dry가 없다.
- `*CutOutBarBefore` + 컷 엔드 효과는 허용한다. 3절 2항의 통합으로 컷 하나, send 구간도 그 컷에 맞춘다.
- 기존 규칙(`overlap`·`fadeInFadeOut` + 컷 엔드 금지)은 `cutEnd` 속성으로 새 컷 엔드 모드에도 적용된다.

**밀도.**
- `noiseOutEnd` + 효과 전부(`none` 제외) 금지. 이펙트 버스 슬롯도 하나다.
- `linearCrossfade`, `fadeInFastOut` + `threeBandFade` 금지. 밴드 곡선이 페이더와 겹친다.

점수에는 기존 `repeatPenalty`와 3절 3항의 계열 패널티를 쓴다. 새 모드가 자주 나오는지는 4단계 이후 렌더 데모로 확인하고 `rawScore`를 조정한다.

## 5. 단계

네 단계는 같은 파일(builder, selector, axes)을 건드리므로 순서대로 진행한다. 단계마다 코드·선택기·enum/API/문서·테스트를 묶어 한 번에 커밋한다.

| 단계 | 내용 | 신규 모드 | DSP |
|---|---|---|---|
| 1 | 컷 지점 통합 + 축 속성(`cutEnd`, `family`, `cutsOutgoing`) + 볼륨 5 + EQ 3 + 선택기 후보 줄이기 | 8 | 없음 |
| 2 | 필터 HPF 5종 + HPF·EQ 금지 조합 | 5 | 없음 (`FilterCutoff` 재사용) |
| 3 | 효과 7종, 에코 공통 함수, 계열 반복 패널티 | 7 | `TempoSyncedEcho`에 `loopFilter` 플래그 |
| 4 | `noiseOutEnd` | 1 | 신규 `NoiseSweep`, `setBandPass` |

1단계의 컷 지점 통합은 기존 모드의 레시피를 바꾸지 않아야 한다(컷이 하나뿐인 지금 조합은 결과가 같다). `AutomixRecipeBuilderTest`의 기존 기대값으로 확인한다.

## 6. 제약

- 오디오 스레드(`MixerFilter.process` 이하)에서 새로 추가하는 코드는 할당·락·박싱 금지. 노이즈 프로세서의 버퍼는 생성자에서 잡는다.
- `CrossfadeEngine`·`AnalysisCoordinator`의 락 규칙과 `playerMutationLock` 순서는 건드리지 않는다. 이 작업은 레시피 생성, 선택기, 이펙트 버스의 프로세서 선택, DSP에 한정된다.
- `simple` 모드 출력은 그대로여야 한다(`SimpleModeGoldenTest`가 비트 단위로 고정).
- 와이어 이름은 한 번 노출되면 바꾸기 어렵다. 이름은 이 문서의 2절로 확정한 뒤 시작한다.
- 선택기는 guild `lock` 안에서 돈다. 후보 줄이기 후 최악의 입력(모든 게이트 통과)에서 시간을 재고, 1ms를 넘으면 더 줄인다.

## 7. 테스트

- `AutomixAxisSelectorTest`
  - 모드 커버리지 20개 → 41개: 모든 enum 값이 어떤 입력에서든 최소 한 번 선택된다. 에코 계열은 jitter로 갈리므로 seed를 여러 개 돌린다.
  - 금지 조합 전수 검사. 특히 4절의 저음 구멍 표를 하나씩 고정한다.
  - 반복 패널티와 계열 패널티.
- `AutomixRecipeBuilderTest`
  - 새 모드별 자동화 표: 구간, 곡선, 컷 위치가 F와 bar 안에 있음.
  - 컷 지점 통합: `DryCut`이 하나, `swapPoint ≤ cut - swapRamp`, 효과 send 끝 ≤ 컷.
  - 저음 연속성: 모든 허용 조합에서 F 전체를 훑어, A와 B의 저음 게인(EQ × HPF 근사 × 볼륨) 합이 일정 값 아래로 오래 떨어지지 않음.
- `TransitionEffectsDspTest`, `TransitionEffectBusTest`: 에코 3/4·1, 딜레이, 노이즈 — NaN 없음, 출력 범위, 꼬리가 상한 안에서 끝남, 청크당 할당 0, 노이즈 타입의 프로세서 선택.
- `MixerFilterAutomixTest`: 새 컷 모드의 클릭 없음(컷 램프), 출력 범위·스파이크.
- 전체 `./gradlew build` (약 4분, 백그라운드).
- 청취 검증: 테스트 전용으로 축을 강제하는 장치를 두고, 실제 두 곡으로 모드별 데모를 렌더한다. 이 환경에서는 직접 들을 수 없어 로그와 무음/클리핑 검사까지만 검증하고, 청감은 사용자가 확인한다.

## 8. 확정된 결정 (2026-12-01)

1. **와이어 이름**: 선형 크로스페이드는 `linearCrossfade`.
2. **`longBassCut`**: A 저음을 5%부터 0.25F까지 등파워로 내리고 끝까지 0. B 저음은 그대로.
3. **딜레이**: `TempoSyncedEcho`에 피드백 0.3, 루프 필터(220Hz HPF / 4.2kHz LPF) 끔. 에코(0.45, 필터 켬)보다 반복이 적고 원음처럼 밝게 들려 귀로 구분된다. `EffectParams`에 `loopFilter: Boolean`을 추가하고 오디오 스레드에서는 분기만 한다. 2절 효과 표의 딜레이 피드백 0.25는 이 값으로 대체한다.
4. **`noiseOutEnd`**: 필터 축 유지(목록과 API 일치). 노이즈 라이저에 **A의 HPF 스윕(20Hz→약 1kHz)을 포함**한다. 그래서 2절 필터 표의 outgoing 칸은 "HPF 20→1kHz"로 본다.
5. **노이즈 타이밍**: 컷 지점(또는 F) 2마디 전부터 노이즈가 커지며 BPF가 올라가고, 마지막 다운비트에서 끊긴다. 2마디가 F보다 길면 1마디, 그래도 길면 F의 뒤 60%.
6. **청취 검증**: 테스트 전용 축 강제 장치로 오프라인 렌더. 단계마다 모드별 전환 앞뒤 약 30초 mp3를 보낸다. 해당 축만 새 모드, 나머지는 `smoothCrossfade/centerBassSwap/none/none`. 박자 동기 모드는 BPM이 가까운 쌍(167/170), 비동기 모드(에코·딜레이 등)는 BPM이 먼 쌍(122/185)으로 렌더한다.
7. **진행**: 데모를 보낸 뒤 기다리지 않고 다음 단계로 간다. 청감 피드백은 builder 상단 수치 표로 나중에 반영한다.
8. **브랜치**: `feat/automix-remaining-modes` 하나에 단계별 커밋 4개. 푸시와 PR은 끝난 뒤 따로 정한다.
9. **효과 빈도 목표**: ~~전환의 약 30%~~ → 변경(2026-12-01): 높을수록 좋다. 사용자가 기대하는 것은 오토믹스가 작동하는 소리를 듣는 것이므로 빈도를 낮추는 조정은 하지 않는다. 대신 거의 선택되지 않는 모드(`noiseOutEnd`, `highpassInHighpassOut`, 에코 `*OutEnd`)가 들리도록 점수를 조정할 수 있다.

## 9. 구현 중 바뀐 점

### 1단계 (볼륨 5 + EQ 3)

- `EffectMode.family` 속성은 쓰는 곳이 3단계라서 그때 추가한다. 1단계에는 `VolumeMode.cutsOutgoing`, `VolumeMode.isOverlapping`만 넣었다.
- EQ `none`은 F ≥ 2.5초에서만 허용하고(짧은 창은 계속 `quickBassCut`만), `overlap`·`overlapCutOutBarBefore`와는 같이 쓰지 않는다(두 곡이 풀레인지로 오래 겹침).
- `fadeInFastOut`은 outgoing이 0.25F에 사라지므로 `centerBassSwap`·`endBassSwap`·`threeBandFade`와 금지하고, `startBassSwap`의 incoming 저음 상승을 0.25F 안으로 클램프한다. `endBassSwap`은 `centerCut`과도 금지(4절)한다.
- `centerCut`의 컷은 마디 길이로 스냅하되 0.35F~0.65F 밖이면 0.5F로 둔다. 분석 데이터가 없으면(`noData`) 게이트에서 막는다.
- `*CutOutBarBefore`의 컷은 `F - 4박`이고 `[F/2, F-10ms]`로 제한한다. 다운비트 위치는 빌더에 전달되지 않아 스냅하지 않는다.
- 컷 엔드 효과의 send는 컷 지점이 더 이르면 그 지점에서 끝난다(리버브 시작은 비율 유지, 에코는 `끝 - 0.02F` 이하).
- `cutInFadeOut`의 `rising` 점수를 0.1에서 0.25로 올렸다. 새 모드가 생기며 이 모드가 한 번도 선택되지 않았다.
- 선택기 반복 패널티 테스트의 "서로 다른 조합 3개 이상"을 "2개 이상, 볼륨이 한 번은 바뀜"으로 완화했다. 박자 동기 쌍에서 `overlap`과 `overlapCutOutBarBefore`가 번갈아 나오고, 필터·EQ는 짝 축 때문에 가까운 대안이 없어 그대로 남는다(패널티가 "한 축만 바꿨을 때" 기준이라서).
- `GuildMixer.forcedAxesForTest`: 데모 렌더 전용 축 강제 장치. 프로덕션 경로는 null일 때 그대로다.

### 2단계 (HPF 필터 5종)

- 4절의 저음 구멍 표를 로그 스윕 수치로 다시 계산해 넓혔다. 4500→20Hz 스윕은 약 0.67F에야 100Hz 아래로 내려오고(incoming 저음 도착), 20→4500Hz는 약 0.3F에 100Hz를 넘는다(outgoing 저음 퇴장, `highpassHalfOut`은 약 0.41F).
  - incoming HPF(`highpassIn`, `highpassInHighpassOut`, `highpassInLowpassOut`): EQ는 `endBassSwap`, `none`, `bassFadeOut`만 허용. 볼륨은 `centerCut`, `fadeInFastOut`, `fadeInFadeOut`과 금지(outgoing이 0.67F 전에 사라짐).
  - outgoing HPF(`highpassOut`, `highpassHalfOut`, `highpassInHighpassOut`): `centerBassSwap`, `endBassSwap`, `threeBandFade`와 금지. 계획의 "end만 금지"에서 `centerBassSwap`을 더했다(0.3F~0.485F 저음 공백).
  - `highpassInHighpassOut`은 두 규칙의 교집합이라 EQ가 `none`과 `bassFadeOut`뿐이다. 이 모드는 중간 저음이 비는 것이 본래 소리다.
- 점수: `highpassIn`은 `rising`, `highpassOut`은 `falling`, `highpassHalfOut`은 `falling` 또는 박자 불확실, `highpassInHighpassOut`은 동기 + F ≥ 6초, `highpassInLowpassOut`은 키 충돌(두 곡이 다른 대역에 놓임).

### 3단계 (효과 7종)

- `EffectMode`에 `family`(`REVERB`/`ECHO`/`DELAY`), `isCutEnd`, `isOutEnd`, `beatFraction`을 생성자 속성으로 넣었다. `EffectType`은 `REVERB`, `ECHO` 두 값으로 줄였다(`ECHO_HALF` 이름 변경; 외부 노출 없음).
- `EffectParams.loopFilter`(기본 true) 추가. 끄면 `TempoSyncedEcho`가 루프의 220Hz HPF / 4.2kHz LPF를 건너뛴다(딜레이). 딜레이는 피드백 0.3, 반복 5.8회분 꼬리.
- 선택기 게이트: 에코·딜레이 공통으로 `beatSure`, 비동기, F ≥ 2박 + 0.5초. 지연이 반 박을 넘는 모드(3/4, 1박)는 `beatMs × 비율 ≤ 650ms`도 필요하다. 반 박 모드는 기존 게이트 그대로(느린 곡에서는 빌더가 650ms로 자른다).
- `fadeInFadeOut`과 금지하는 효과를 "리버브 아웃엔드·아웃센터"에서 "모든 `*OutEnd` + 리버브 아웃센터"로 넓혔다.
- 계열 반복 패널티: 직전 효과와 계열이 같지만 모드가 다르면 `REPEAT_PENALTY`를 준다(다른 계열 효과가 거의 비슷한 점수일 때만).
- **동점 처리 수정.** 기존 `jitter`는 서수를 선형으로 더해서 동점이면 항상 서수가 가장 큰 모드가 이겼다. 여섯 개가 동점인 컷 엔드 효과 중 `delayThreeQuarterCutEnd`만 나왔고 에코 4종은 한 번도 선택되지 않았다. 서수를 해시로 섞도록 바꿨다. 이전 4개 축의 동점 결과(예: 동점인 필터 둘 중 어느 쪽)가 바뀔 수 있으나 점수 차가 있는 선택은 그대로다.

### 4단계 (`noiseOutEnd`)

- 구현: `PcmBiquadFilter.setBandPass`(0 dB 피크, Q 1), 새 `audio/NoiseSweep`, `EffectType.NOISE`. `TransitionEffectBus`가 타입으로 프로세서를 고른다. 노이즈는 레시피의 효과 슬롯(`recipe.effect`)을 빌려 쓰므로 `axes.effect`는 `none`인데 `recipe.effect`는 null이 아니다.
- 노이즈 레벨은 레시피 send 값 자체다. 입력 신호는 무시하고, 같은 값이 밴드패스 중심을 400Hz에서 8kHz까지 로그로 올린다(send 0.7에서 8kHz). 블록 256샘플마다 계수를 갱신한다. 생성기는 필드 기반 xorshift(좌우 시드 다름), 할당 없음(할당 테스트에 포함).
- 길이: 마지막 2마디, 시작이 0.4F보다 앞서면 1마디, 그래도 앞서면 뒤 60%. 마지막 10ms에 send를 0으로 내려 창 끝에서 끊는다. 다운비트 위치는 빌더에 없으므로 창 끝에 맞춘다.
- 꼬리 없음. 해제·조기 종료 때는 30ms 페이드로만 끝난다(스텝 방지).
- 선택기: `beatSure`, F ≥ 3.5초. 비동기이고 `hardEnd`일 때 +0.35. 효과 축과 `centerCut`은 금지. outgoing HPF 계열이라 EQ는 `startBassSwap`, `quickBassCut`, `longBassCut`, `bassFadeOut`, `none`만.
- 노이즈 구간은 의도적으로 광대역이라 `MixerFilterAutomixTest`의 샘플 간 점프 검사는 노이즈가 시작하기 전(창 절반)까지만 본다.

### 희귀 모드 점수 조정 (2026-12-01)

무작위 입력 4000쌍 측정. 게이트는 충분히 열려 있었고(`highpassInHighpassOut` 68%, `noiseOutEnd` 48%, 에코 `*OutEnd` 28%가 선택 가능), 점수에서 졌다.

- **HPF 계열의 EQ 손실 보정.** HPF는 베이스 전환을 스스로 하고, 금지 목록 때문에 EQ가 `none`/`bassFadeOut` 같은 약한 모드로 밀려 `centerBassSwap` 점수(최대 0.4)를 잃었다. HPF가 걸린 조합은 EQ 점수를 `centerBassSwap` 기준값과 비교해 큰 쪽으로 계산한다.
- **에코 `*OutEnd`.** 컷 엔드 효과는 `fadeInCutOut` + EQ `none`(합 +0.5)을 열어 주는데 아웃엔드는 그렇지 못했다. 비동기·`beatSure`·`hardEnd` 아님일 때 +0.1.
- **`noiseOutEnd`.** `beatSure`면 +0.2, 비동기이고 `hardEnd`면 +0.2 추가(기존 `hardEnd`만 +0.35).
- **`highpassInHighpassOut`.** 동기·F ≥ 5초 +0.25(기존 6초 +0.2), 비동기·`beatSure`·F ≥ 5초 +0.1.
- **기타.** `reverbOutCenter` falling +0.3(기존 0.2, 0%였음), `threeBandFade` 동기 +0.4(기존 0.3), `lowpassInLowpassOut` F ≥ 5초 +0.2(기존 6초 +0.15).
- **jitter 폭 0.0001 → 0.08.** 선택이 상황별 argmax라 점수 0.05 차이로 모드가 0%↔20%로 뒤집혔다. 0.08 안의 조합은 트랙 쌍마다 번갈아 뽑힌다(쌍마다 결정적).

결과(선택 빈도): `highpassInHighpassOut` 0.03% → 4.7%, `noiseOutEnd` 0.05% → 4.6%, 에코 `*OutEnd` 각 0.1~0.2% → 2.2~2.6%, `reverbOutCenter` 0% → 8.3%. 필터나 효과 사용 88% → 94%. 모든 필터 모드가 1% 이상이다. 아직 낮은 것: `threeBandFade` 0.4%(동기·키 일치·긴 창에서만 가능), `overlapCutOutBarBefore` 0.25%(가능 6%).

검증용 임시 하네스(선택 빈도 측정, 데모 렌더, 실제 자동 믹스)는 `tools/automix-harness/`에 있다. 실행 방법은 그 README(`README.ko.md`)를 본다.

### 리뷰 반영 (2026-12-01)

- `noiseOutEnd`는 겹치는 볼륨 모드(`overlap`, `overlapCutOutBarBefore`)와 함께 쓰지 않는다. 두 트랙이 풀 레벨로 겹친 위에 광대역 라이저가 얹히면 싱크로 맞춘 비트를 가린다. 노이즈 선택 빈도는 4.4%로 거의 그대로다.
- 노이즈 프로세서의 꼬리 길이를 1샘플에서 30ms 페이드 길이(1440샘플)로 바꿨다. 라이저가 큰 상태에서 전환이 중간에 끊기면 버스가 첫 960샘플 블록 뒤에 리셋해서 레벨 1/3에서 잘리는 클릭이 났다.
- 빌더의 마디 전 컷과 노이즈 구간 계산이 아주 짧은 창(컷 램프 2개 미만)에서 예외를 던지지 않도록 클램프 순서를 고쳤다. 선택기는 이런 창을 고르지 않지만 강제 축은 게이트를 건너뛴다.

### `reverbOutEnd` 밸런스 조정 (2026-12-01, v1.1.0 이후)

실서버 로그(`smoothCrossfade/centerBassSwap/none/reverbOutEnd`)에서 "리버브가 너무 세고, 리버브가 걸리기 전에 다음 곡이 먼저 나온다"는 피드백이 있었다. 원인은 send가 페이더 앞에서 취해지는데 0.3F에서 시작하는 직선으로 0.75까지 올라가고(리버브 게인 `WET = 3.0`), 다음 곡은 처음부터 S커브로 올라오기 때문이다. 원본이 들리는 동안에는 리버브가 거의 없다가 원본이 사라진 뒤에 가장 커졌다.

- send 시작을 0.3F → 0.1F로 당기고 곡선을 직선 → 등전력(앞쪽이 가파름)으로 바꿨다. 1/4 지점에서 최대치의 26%, 중간에서 64%.
- 최대치를 0.75 → 0.45로 낮췄다(약 -4.4 dB).
- `reverbOutCenter`, `reverbCutEnd`, 에코 계열은 그대로다. 같은 증상이 들리면 같은 방식으로 본다.
- 리버브 출력 게인 `WET`도 3.0 → 2.0으로 낮췄다(약 -3.5 dB, 모든 리버브 모드에 적용). `reverbOutEnd`의 최대 send와 합치면 끝부분이 이전보다 약 8 dB 작다.

### 테이프 스톱과 짧은 리버브 (2026-12-01)

실서버에서 "리버브가 너무 길고 부자연스럽다"는 피드백이 나왔다. WET만 낮춰서는 해결되지 않는다(문제는 길이였다). 리버브 RT60을 2.0초 → 1.0초, 꼬리 상한을 2.5초 → 1.2초로 줄였고, 박자가 불확실한 쌍에서 쓸 수 있는 새 효과 `tapeStop`을 추가했다.

- **동작.** 나가는 곡이 느려지면서 음정이 떨어지다 멈춘다. `TapeStop` 프로세서가 센드 지점(EQ 뒤, 페이더 앞)의 신호를 링 버퍼(65,536샘플)에 계속 기록하다가, 센드가 0을 넘는 블록부터 그 위치에서 재생 속도를 1 → 0으로 선형으로 낮추며 선형 보간으로 읽는다. 레벨은 속도의 제곱근을 따라 0으로 떨어져 정지 순간에 한 샘플이 DC로 남지 않는다. 읽기 위치가 쓰기 위치보다 뒤처지는 폭은 정지 길이의 절반 이하다.
- **레시피.** 정지 길이는 1초, 짧은 창에서는 창의 40%이고 최대 1.5초다(`EffectParams.delaySamples`). 정지는 공유 컷 지점에서 시작하고 센드가 컷 램프(480샘플) 안에서 0 → 1로 올라 건식 페이드아웃과 교차한다. 마디 전 컷이 더 이르면 그 지점에서 시작하며 1.5초를 넘기면 창이 끝나기 전에 멈춘다. 꼬리는 30ms 페이드뿐이다.
- **선택기.** 게이트는 창 ≥ 2.5초뿐이고 박자·싱크는 보지 않는다. 센드가 페이더 앞에서 취해지므로 이전 곡이 컷 지점까지 풀 레벨이어야 한다. 그래서 `cutsOutgoing` 볼륨(`fadeInCutOut`, `fadeInCutOutBarBefore`, `overlapCutOutBarBefore`)과만 쓰고(`centerCut`은 이펙트 금지), 이전 곡에 로우패스·하이패스가 걸리는 필터와는 쓰지 않는다. 얇아지거나 먹먹해진 신호를 늦추면 쉿 소리만 나기 때문이다. 점수는 +0.3(`TAPE_STOP_BONUS`)로 4000쌍 중 약 12%다.
- 계열(`EffectFamily.TAPE`)은 모드가 하나뿐이라 계열 반복 감점은 의미가 없고, 직전과 같은 모드 감점만 적용된다.

### 효과 끝에 다음 곡 들이기 (2026-12-01)

피드백: "tape stop이나 reverbOutEnd 같은 효과는 거의 끝날 때쯤 다음 곡이 시작되게 해야 한다." 효과가 걸리는 동안 새 곡이 이미 들리면 효과가 묻힌다.

- 빌더가 두 효과에 한해 다음 곡에 `CutIn`을 추가한다. `tapeStop`은 정지의 75% 지점(속도 1/4), `reverbOutEnd`는 창의 80% 지점이고 진입 램프는 각각 10ms, 50ms다. `CutIn`은 여럿이면 가장 늦은 것이 이기므로(`cutGainAt`은 최솟값) `cutInFadeOut` 같은 기존 컷인과도 충돌하지 않는다.
- 다음 곡은 진입 전까지 무음으로 재생되므로(다른 컷인과 같다) 진입 시점의 볼륨 모드가 만든 레벨로 들어온다.
- 다음 곡이 늦게 들어오므로 일찍 일어나는 베이스 교체는 중간에 베이스가 빈다. 이 효과들은 EQ를 `none`으로만 허용한다(`EffectMode.entersLate`). 나가는 곡의 베이스는 효과 아래에서 끝까지 재생되고 그 시점에는 다음 곡이 아직 없다.
- 점수: `tapeStop` 보너스를 0.35로 올렸다(EQ가 `none`으로 고정되어 빈도가 6%로 떨어졌다). 4000쌍 기준 `tapeStop` 13.9%, `reverbOutEnd` 4.0%. 컷 엔드 에코는 `tapeStop`과 같은 조합을 놓고 겨뤄 0.1% 안팎으로 줄었다. 아웃엔드 에코는 약 2%를 유지한다.

### 박자 없이 쓰는 대체 효과 3종 (2026-12-01)

피드백: `tapeStop`은 건식을 자르고 다음 곡이 치고 들어와서 너무 인위적이다. 박자가 불확실한 쌍(예: 확신도 0.19)에서 쓸 수 있고 끊김이 없는 효과를 추가했다.

- **`resonantLowpassOut`**(필터). 로우패스 스윕(20kHz → 220Hz)에 Q 3.0을 준다. `FilterCutoff.q`가 이미 있어서 DSP 변경이 없다. 박자가 불확실하면 +0.3, falling이면 +0.25.
- **`distanceOut`**(필터, 이펙트 슬롯을 빌림). 로우패스 스윕(20kHz → 1.5kHz) + 짧고 작은 리버브(RT60 0.6초, 꼬리 0.8초, 센드 0.1F에서 시작해 0.35까지). 소리가 멀어지는 느낌이다. `noiseOutEnd`처럼 이펙트 축이 `none`이어야 하고 `centerCut`과는 쓰지 않는다(`FilterMode.borrowsEffectSlot`). 박자가 불확실하면 +0.4, falling이면 +0.2.
- **`echoFreeOutEnd`**(이펙트). 고정 360ms(17,280샘플), 피드백 0.4, 루프 필터 켬(반복할수록 어두워짐). 센드는 마지막 1.2초 동안 0 → 0.75, 꼬리는 반복 4회분(약 1.4초). 기존 `TempoSyncedEcho`를 쓰고 박자 격자는 보지 않는다. 박자가 불확실하면 +0.35. 계열은 `ECHO`.
- `tapeStop`은 지우지 않고 보너스를 0.35 → 0.25로 낮췄다. 박자가 불확실한 쌍 4000개 기준 7%.
- `tapeStop`과 함께 쓸 수 있는 필터는 `none`, `lowpassIn`, `highpassIn`뿐이다(나가는 곡을 건드리는 필터 전부 금지).

박자 확신도를 0.2로 고정한 4000쌍 기준 선택 빈도: `resonantLowpassOut` 15%, `distanceOut` 15%, `echoFreeOutEnd` 9%, `reverbOutCenter` 14%, `reverbOutEnd` 9.5%, `tapeStop` 7%. 평소 입력(75%가 박자 확신)에서는 각각 7%, 4.5%, 2%, 9%, 2%, 3%이고 박자 기반 에코는 그대로 2% 안팎이다.
