# Spotify Automix 4축 효과 구현 계획 (v4 — 전체 모드 자동 선택)

대상: `lavalink_mixer` (Lavalink v4 플러그인, Kotlin, 48kHz 스테레오 Float PCM)
기반: 초안 + 코드 검증 리뷰 + Spotify 스크린샷 5장 + Opus 5.5 코드 대조 리뷰(2026-11-30)

> **결정사항**
> - 커스텀/프리셋 선택 API 없음. 믹서가 곡 쌍마다 4축을 **자동으로** 고른다.
> - Spotify의 **모든 모드(볼륨 5 · EQ 5 · 필터 5 · 효과 5)를 구현**하고, 선택기가 축별로 조합한다.
> - 클라이언트 입력은 on/off 하나, 출력은 "골라진 4축" 보고뿐.

> **구현 반영 노트**: 실제 구현은 옵트인 플래그 대신 `crossfade.mode = simple | automix`로 기존 비트매치를 대체했고 설정은 `PATCH /mixer/{guildId}`로 통합됐다. 현재 동작은 [migration.ko.md](../migration.ko.md)를 따른다.

> 구현 설계(파일·타입·순서): [2026-11-30-spotify-automix-effects-impl.ko.md](2026-11-30-spotify-automix-effects-impl.ko.md)

> 작업 전 `CLAUDE.md`, `AGENTS.md`, `docs/architecture.md`를 먼저 읽을 것. 이 문서는 설계 계획이며 코드/테스트가 현재 동작의 근거.

---

## 0. 모드 목록과 스크린샷 사실

| 축 | 모드 (wireName) |
|---|---|
| 볼륨 | 스무스 크로스페이드 `smoothCrossfade` · 오버랩 `overlap` · 페이드 인 페이드 아웃 `fadeInFadeOut` · 컷 인 페이드 아웃 `cutInFadeOut` · 페이드 인 컷 아웃 `fadeInCutOut` |
| EQ | 센터 베이스 스왑 `centerBassSwap` · 엔드 베이스 스왑 `endBassSwap` · 스타트 베이스 스왑 `startBassSwap` · 3밴드 페이드 `threeBandFade` · 퀵 베이스 컷 `quickBassCut` |
| 필터 | 없음 `none` · 로우패스 아웃 `lowpassOut` · 로우패스 인 `lowpassIn` · 로우패스 인 + 로우패스 아웃 `lowpassInLowpassOut` · 로우패스 인 + 하이패스 아웃 `lowpassInHighpassOut` |
| 효과 | 없음 `none` · 리버브 아웃 센터 `reverbOutCenter` · 리버브 컷 엔드 `reverbCutEnd` · 리버브 아웃 엔드 `reverbOutEnd` · 에코 1/2 컷 엔드 `echoHalfCutEnd` |

- EQ에는 "없음"이 없음 → 자동 선택 시 EQ는 항상 5개 중 하나. 단 F < 2.5s 이면 `quickBassCut` 고정(다른 EQ 모드 게이트가 모두 F ≥ 2.5s).
- S1: AUTO도 결정된 4축을 표시 → state/이벤트로 보고.
- S4: 스무스 크로스페이드 = 창 전체 S자 ✔
- S5: 센터 베이스 스왑 = 저역 Out 1→0 / In 0→1 **동시**, ≈0.485F, 램프 ≈ 창의 3%, Incoming 저역 시작부터 0 ✔
- S6: 85→132BPM(싱크 불가)에도 효과 적용 → 효과 생성은 비트 분석과 분리.
- 그 외 모드의 곡선 모양은 미확인 → §5 "추정" 값은 청취 튜닝 대상.

---

## 1. 제약

1. 오디오 스레드(`MixerFilter.process/mixInto` 이하): **새로 추가하는 코드는** 할당/락/박싱 금지. (기존 `Gains`, parallels `List` 할당은 현행 유지 — 이번 범위에서 늘리지 않음.)
2. `GuildMixer.lock` 계층, `...Locked` 규칙.
3. 스테일 체크 구분(epoch / advanceSeq / revision·gen / 트랙 identity).
4. 모든 피드백 상태 denormal flush.
5. 프로토콜 변경 시 handler DTO · `ProtocolController` · 테스트 · `api/openapi.yaml` · README(.ko) · `examples/lavalink-client/` **같은 Phase에서** 함께.
6. **`automixEffectsEnabled = false`(기본)면 출력 비트 단위 동일**: 기존 `MixerFilter` 루프(`mLow*g+mHigh` 포함)는 손대지 않고, 새 처리는 `recipe.axes != null` 분기에만 둔다.

---

## 2. 블로커 / 리뷰 지적 → 해결 (코드 근거)

### 2.1 1차 리뷰 블로커
| ID | 문제 | 근거 | 해결 |
|---|---|---|---|
| B1 | 잔향 상태가 핸드오프 때 사라짐 | `MixerFilterExtension.kt:52` 트랙마다 새 필터 | 길드 단위 `TransitionEffectBus`(GuildMixer 소유) |
| B1' | clone initial seek → `seekPerformed` → `syncChainPos` | `CrossfadeEngine.kt:835`, `MixerFilter.kt:334` | 버스는 자체 샘플 카운터, `seekPerformed/flush/close`는 버스 불가침 |
| B2 | `filterCutoffAt(): Float?` 박싱 | `TransitionRecipe.kt:163` | `Float`(없으면 NaN), 분류 리스트 사전 계산 |
| B4 | beatmatch off면 recipe = null | `planCrossfadeLocked`의 `TrimTransition` 분기 | 효과 on이면 모든 크로스페이드 분기에서 recipe 생성 |
| B5 | sync recipe `totalSamples = F + recovery` | `AdaptiveTransitionPlanner.kt:302` | 정규화 기준 `F = fadeSamples`. `nonSyncWindowRecipe`도 `F = total − recoverySamples` |
| R4 | strategy 처리 | `legacyKind` exhaustive | `PROFILE` 추가 안 함. `strategy`는 창/싱크 의미 유지, 축은 `recipe.axes` |
| R10 | `withFadeCurve`가 램프 덮어씀 | `GuildMixer.kt:1169` | `axes != null`이면 생략 |

### 2.2 Opus 리뷰 블로커
| # | 문제 | 근거 | 해결 |
|---|---|---|---|
| O1 | `planCrossfadeLocked`는 armed 동안 **poll마다** 호출 → 선택/기록 반복, 조합 흔들림 | `GuildMixer.kt:1021`, 기존 기록은 `CrossfadeEngine.kt:456` | ① 선택 결과를 `(outgoing identity, incoming identity, advanceSeq)` 키로 **캐시**하되, 꺼낼 때 현재 F·sync·features로 **게이트 재검사** — 위반 시에만 재선택. ② 기록은 `CrossfadeEngine.kt:456`(overlap 시작)에서 1회 `recordAxes` |
| O2 | 핸드오프 후에도 recovery 동안 send 유지 → "유령 리버브" | `:302`, 핸드오프는 `track.position` 기준(`GuildMixer.kt:1079`), `activeRecipe=null`은 늦게(`CrossfadeEngine.kt:616`) | `effectSendAt(sample ≥ F) = 0`, outgoing dry도 `sample ≥ F`면 0. ACTIVE→DRAINING은 **오디오 스레드가 recipe 샘플 ≥ F 관측 시** 스스로 전이 |
| O3 | 효과 `configure()`를 제어 스레드(poll마다)에서 → 울리는 tail과 레이스 | — | 효과 파라미터(delay, feedback, 타입)는 recipe의 **불변 값**. 오디오 스레드가 recipe 교체 감지 지점(`MixerFilter.kt:117`)에서 적용. DRAINING 중 새 효과 → 30ms release 후 재구성 |
| O4 | 핸드오프 후 tail 수명이 어디에도 안 묶임 → 곡 변경/정지 시 남은 꼬리가 다른 곡에 섞임 | 핸드오프 후 `xfadeActive=false` → `abortXfade`(`CrossfadeEngine.kt:871`), 트랙 변경/seek 분기(`GuildMixer.kt:990`, `:999`) 미도달 | DRAINING을 **handoff clone identity**에 묶음: 오디오 스레드는 bus에 기록된 owner와 현재 track이 다르면 release. 제어 측은 `GuildMixer.kt:985-1006` 분기, `destroyWhen`(`:1311`), stop/pause 경로에서 `requestRelease` |

### 2.3 Opus 리뷰 수정 권고
| # | 문제 | 해결 |
|---|---|---|
| O5 | 10ms 컷 램프를 청크(20ms) 상수 게인으로 표현 불가 → 클릭 | 컷 계열(`DryCut`, cut-in, cut-out)은 **샘플 단위 램프 게인**으로 axes 경로에서 직접 계산(`cutGainAt(sample)` 선형, 무할당). 볼륨 S-curve는 청크 시작/끝 선형 보간 |
| O6 | `Gains`가 `fader × normalization`을 이미 곱함 | `GuildMixer.kt:776` → `Gains(mainFader, mainNorm, subFader, subNorm)`로 분리. 기존 경로는 곱을 그대로 사용(비트 동일) |
| O7 | 컷 인 계열에서 incoming이 p=0부터 full → 싱크 안 되는 두 곡이 창 내내 겹침 | cut-in 지점을 **EQ 스왑 지점 또는 효과 dry-cut 지점**에 맞춤(§5.1). architecture.md의 "Echo Out removed: level rise…" 기록을 검토해 같은 문제 회피(에코 send는 pre-fader, 출력 피크 제한 테스트) |
| O8 | volatile 명령 lost-update | 명령은 `AtomicLong commandSeq` + 명령 종류 비트. 오디오 스레드는 seq 증가만 보고 우선순위(release > handoff)로 처리 |
| O9 | features는 bpm 분석에서만 생성. beatmatch off면 `incomingFeaturesReadyLocked`가 즉시 true(`AnalysisCoordinator.kt:242`) → 분석 타이밍 따라 결과 달라짐 | 효과 on + bpm on이면 features 대기 조건에 포함. bpm off면 선택기는 "분석 없음" 규칙으로 결정적 |
| O10 | 기억 재사용 시 2개 후보면 정확히 번갈아 나옴, 후보 1개면 3연속 금지 불가 | **축별** 기억(별도 deque, `TransitionMemory.clear`(`GuildMixer.kt:1331`)에서 함께 정리). 감점은 대안과의 점수 차 ≤ 0.15일 때만. 후보 1개면 반복 허용. seed jitter는 축 enum ordinal 사용 |
| O11 | DOWNBEAT_CUT에서 보고 축과 실제 동작 불일치 | DOWNBEAT_CUT(10ms 창)은 **기존 recipe 유지, `axes = null`**. 보고용 `reportedAxes`만 `fadeInCutOut / quickBassCut / none / none` |
| O12 | 3밴드 페이드에서 볼륨×밴드 곱 → 중간 −6~7dB | `threeBandFade`일 때 볼륨 축 램프는 **바깥 1/3에만** 적용(밴드가 대부분의 교체를 담당), 밴드 램프는 EQUAL_POWER. 테스트: 전 구간 합산 RMS 편차 ≤ ±1.5dB |
| O13 | tail 상한이 감쇠 시간과 불일치 | 리버브: comb 피드백을 목표 RT60에서 직접 계산 `g_i = 10^(−3·d_i/(RT60·fs))` (RT60 = 2.0s), 상한 2.5s. 에코: 피드백 0.45 → −60dB까지 ≈ 8.7회 × delay; 상한 = `min(8.7·delay, 4s)`, 마지막 0.5s 선형 release |
| O14 | 기본 crossfadeMs 5000 → F ≥ 6s 조건 모드는 영영 안 나옴 | 게이트를 기본 창 기준으로: 긴 모드 F ≥ 3.5s, 중간 F ≥ 2.5s (§3.2). 사용자 창이 길면 자연히 더 자주 선택 |
| O15 | 비트 동일 보장 | §1.6대로 분기 분리. `doBassProcessing`의 `hasBassCuts` 기준 변경은 production에서 안전(합성 테스트 `RecipeExecutorFallbackTest:61`만 영향, gain만 검사) |

### 2.4 Nit 반영
- `TransitionDiagnostics`는 로그 문자열 생성기 → 선택 사유는 거기서 **로그로만** 출력.
- 그리드 필드명은 `bpmConfidence`.
- phrase-matched 스왑 지점은 플래너 자동화를 버리기 **전에** 기존 `BassCut.atSample`에서 추출.
- incoming LPF는 끝값을 20kHz(사실상 바이패스)로 하여 핸드오프 시 음색 단차 제거.
- 효과 on이면 `crossfadeCurve`가 무시됨을 openapi/README에 명시.

---

## 3. 자동 선택기 — `AutomixAxisSelector.kt` (신규, 순수 함수, 제어 스레드)

### 3.1 입력
| 입력 | 출처 | bpm off일 때 |
|---|---|---|
| `F` (ms) | 플래너/`TrimTransition` 창 | 있음 |
| `baseStrategy` | 기존 플래너 결과 | null |
| `outGrid`, `inGrid` (`bpm`, `bpmConfidence`, `downbeatConfidence`) | `bpmTail` / `bpmHead` | null |
| `outFeat`, `inFeat` (`rms`, `rhythmicStability`, `key`) | `featuresTail` / `featuresHead` | null |
| `outEndRms` (마지막 1s RMS, 끝이 "딱 끊기는" 곡 판정) | `featuresTail` 확장 필드(Phase 2에서 추가) | null |
| 기억, `guildId`, `trackPairSeed` | `TransitionMemory` | 있음 |

파생 상황 플래그:
- `sync` = baseStrategy ∈ {PHRASE_MATCHED_BASS_SWAP, SHORT_BASS_SWAP, BEATMATCHED_BLEND}
- `clash` = `keyClash(outKey, inKey)` (기존 함수 internal화)
- `rising` = inFeat.rms > outFeat.rms × 1.25, `falling` = outFeat.rms > inFeat.rms × 1.25
- `hardEnd` = outEndRms ≥ outFeat.rms × 0.7 (끝까지 에너지 유지 → 곡 끝이 급히 끊김)
- `beatSure` = outGrid?.bpmConfidence ≥ 0.5
- `noData` = 그리드·특징 모두 null

### 3.2 축별 자격 (gate)

| 축 / 모드 | 자격 |
|---|---|
| **볼륨** smoothCrossfade | 항상 |
| overlap | `sync` && !`clash` && F ≥ 3.5s |
| fadeInFadeOut | F ≥ 2.5s && (`clash` 또는 !`sync`) |
| cutInFadeOut | (!`noData`) && F ≥ 2.5s |
| fadeInCutOut | `hardEnd` 또는 효과가 `*CutEnd` |
| **EQ** centerBassSwap | F ≥ 2.5s |
| endBassSwap | F ≥ 2.5s && 볼륨 ≠ fadeInFadeOut |
| startBassSwap | F ≥ 2.5s && 볼륨 ≠ fadeInFadeOut |
| threeBandFade | F ≥ 3.5s && !`clash` && 볼륨 ∈ {smoothCrossfade, overlap} |
| quickBassCut | 항상 (F < 1.5s면 유일) |
| **필터** none | 항상 |
| lowpassOut / lowpassIn | F ≥ 2.5s |
| lowpassInLowpassOut / lowpassInHighpassOut | F ≥ 3.5s |
| **효과** none | 항상 |
| reverbOutCenter / reverbOutEnd | F ≥ 2.5s |
| reverbCutEnd | F ≥ 2.5s && !`sync` |
| echoHalfCutEnd | `beatSure` && F ≥ 2·beat + 0.5s && !`sync` |

**조합 금지 규칙** (축 간):
- `*CutEnd` 효과 ↔ 볼륨 `overlap` 금지 (outgoing이 끝까지 full이어야 하는 모드와 dry cut 충돌).
- `*CutEnd` 효과 → 볼륨은 {fadeInCutOut, cutInFadeOut, smoothCrossfade}만. **fadeInCutOut**의 cut-out 지점만 dry-cut으로 통일. cutInFadeOut의 cut-in `c`는 EQ 스왑 지점 유지(`c ≤ dry-cut − swapRamp`).
- `*CutEnd` 효과면 EQ 스왑 지점 `w ≤ dry-cut − swapRamp`로 클램프.
- 볼륨 `fadeInFadeOut` ↔ 효과 `reverbOutEnd`/`reverbOutCenter` 금지(outgoing이 0.5F에 사라진 뒤 wet만 남음).
- `lowpassOut`/`lowpassInLowpassOut` + `reverb*` 동시 허용(잔향이 어두워짐 — 의도된 소리), `lowpassInHighpassOut` + `echoHalfCutEnd`는 허용.
- `threeBandFade` + 필터 `lowpassIn*` 금지(incoming 고역을 두 번 깎음).

### 3.3 점수
조합 후보 = 자격을 통과하고 금지 규칙에 걸리지 않는 (V, E, Fi, X) 전체 (최대 625, 실제 수십 개 — 제어 스레드, 전환당 1회 캐시라 비용 무시).

점수 = `vScore(V) + eScore(E) + fScore(Fi) + xScore(X) + pairBonus − memoryPenalty`

| 상황 | 가점 |
|---|---|
| `sync` | overlap +0.3, threeBandFade +0.3, centerBassSwap +0.2 (phrase 지점 있음), 효과 none +0.2 |
| !`sync` && `beatSure` | reverbCutEnd +0.3, echoHalfCutEnd +0.3, fadeInCutOut +0.2 |
| !`sync` && !`beatSure` | reverbOutEnd +0.3, smoothCrossfade +0.2, lowpassOut +0.2 |
| `rising` | lowpassIn +0.25, lowpassInHighpassOut +0.3, startBassSwap +0.2 |
| `falling` | lowpassOut +0.25, reverbOutCenter +0.2, endBassSwap +0.2 |
| `clash` | fadeInFadeOut +0.3, reverb* +0.15 (겹침 마스킹), quickBassCut +0.15 |
| `hardEnd` | fadeInCutOut +0.3, reverbCutEnd/echoHalfCutEnd +0.2 |
| `noData` | smoothCrossfade +0.3, centerBassSwap +0.3 (S6), 필터 none +0.1, 효과 none +0.1 |
| 기본 바이어스 | smoothCrossfade 0.2, centerBassSwap 0.2, 필터 none 0.15, 효과 none 0.15 (과도한 효과 남용 억제) |

- **효과 밀도 제한**: 필터 ≠ none && 효과 ≠ none 조합은 −0.15 (둘 다 쓰는 전환은 가끔만).
- **기억**: 축별 최근 5개. 같은 값이 직전에 나왔으면 −0.1, 2연속이면 −0.25. 단 "1위 조합"과 "그 축 값만 다른 최고 점수 조합"의 차가 0.15 초과면 그 축 감점 무시(번갈아 나옴 방지). 동점은 `trackPairSeed` 기반 결정적 tie-break.

출력: `ResolvedAxes` + 사유 로그(`TransitionDiagnostics` 형식).

### 3.4 플래너와의 관계
- 플래너는 **창 · 싱크 · 핸드오프 · recovery**만 결정(기존 그대로).
- 효과 on: 플래너 recipe에서 phrase 스왑 지점만 추출 → 기존 볼륨/BassCut/FilterCutoff 자동화를 버리고 `AutomixRecipeBuilder.build(F, sync, grid, swapHint, axes)`로 재생성. `strategy`/`reason`/`sync` 유지.
- DOWNBEAT_CUT, preserve_context, crossfade_unavailable: 기존 그대로(`axes = null`).

---

## 4. `TransitionRecipe.kt` 확장
1. `FilterType { HIGH_PASS, LOW_PASS }`.
2. `FilterCutoff`: `logarithmic = false`(기존 보존), `q = 0.7071f`, `holdEnd = false`.
3. `ParamAutomation` 추가: `EqBandRamp(target, band, start, end, from, to, curve)`, `EffectSend(type, start, end, from, to, curve)`, `DryCut(target, atSample, rampSamples)`, `CutIn(target = INCOMING, atSample, rampSamples)`.
4. `BassCut.initiallyMuted`.
5. 메타: `fadeSamples`, `axes: ResolvedAxes?`, `reportedAxes: ResolvedAxes?`, `effect: EffectParams?`(불변: type, delaySamples, feedback, rt60, tailMaxSamples).
6. 무할당 조회: `filterCutoffAt(): Float`(NaN), `filterTypeOf`, `eqBandGainAt`, `effectSendAt`(≥F면 0), `dryGainAt`, `cutGainAt`(샘플 단위), `usesThreeBandEq / hasEffects / hasFilters / hasBassCuts`.

---

## 5. 모드별 타임라인 (F 기준, ✔ = 스크린샷 확인, 나머지 추정)
`R = 480`(10ms), `swapRamp = clamp(0.03F, 720, 9600)`, 스왑 지점 `w` = phrase 지점 > 가장 가까운 다운비트 > 비트 > 기본값(모드별), `[0.1F, 0.9F]` 밖이면 기본값.

### 5.1 볼륨
| 모드 | Outgoing | Incoming |
|---|---|---|
| smoothCrossfade ✔ | `[0,1]` 1→0 S | `[0,1]` 0→1 S |
| overlap | 1 유지 → `[0.75,1]` 1→0 S | `[0,0.25]` 0→1 S → 1 |
| fadeInFadeOut | `[0,0.5]` 1→0 EQUAL_POWER | `[0.5,1]` 0→1 EQUAL_POWER |
| cutInFadeOut | `[0,1]` 1→0 S | 0 → **`c`에서 cut-in**(R 샘플 램프), `c` = EQ 스왑 지점(없으면 0.5F) |
| fadeInCutOut | 1 → **`k`에서 cut-out**(R), `k` = 효과 dry-cut 지점(없으면 F − R) | `[0, k/F]` 0→1 S |

### 5.2 EQ (2밴드 LR4 200Hz, 3밴드는 250/2500Hz)
| 모드 | 동작 |
|---|---|
| centerBassSwap ✔ | 기본 `w = 0.485F`. Out 저역 1→0 / In 저역(initiallyMuted) 0→1 동시, swapRamp |
| endBassSwap | 기본 `w = 0.80F`, 동일 방식 |
| startBassSwap | 기본 `w = 0.20F`, 동일 방식 |
| threeBandFade | Out High `[0,0.65]`, Mid `[0.2,0.85]`, Low `[0.35,0.7]` 1→0; In High `[0,0.5]`, Mid `[0.15,0.75]`, Low `[0.35,0.85]` 0→1 — EQUAL_POWER. 볼륨 램프는 바깥 1/3에만(O12) |
| quickBassCut | Out 저역 `0.05F`에서 384샘플 램프로 0. In 저역 처음부터 1 |

### 5.3 필터 (로그 스윕, holdEnd, Q 0.7071, [20, 20000] 클램프)
| 모드 | Outgoing | Incoming |
|---|---|---|
| lowpassOut | LPF 20000→220Hz `[0,1]` | — |
| lowpassIn | — | LPF 220→20000Hz `[0,1]` |
| lowpassInLowpassOut | LPF 20000→220 | LPF 220→20000 |
| lowpassInHighpassOut | HPF 20→4500Hz | LPF 220→20000 |

### 5.4 효과 (send는 normalization 이후 · 페이더 이전, 항상 outgoing, `sample ≥ F`면 send 0)
| 모드 | Send | Dry cut | Tail 상한 |
|---|---|---|---|
| reverbOutCenter | `[0.3,0.5]` 0→0.7, `[0.5,0.7]` 0.7→0 | 없음 | 2.5s |
| reverbCutEnd | `[0.55,0.85]` 0→0.85, `[0.85,0.87]` →0 | 0.85F | 2.5s |
| reverbOutEnd | `[0.3,1]` 0→0.75 | 없음 | 2.5s |
| echoHalfCutEnd | `[s,0.88]` 0→0.85, `[0.88,0.9]` →0 | 0.88F | `min(8.7·delay, 4s)` |
- `s = clamp(1 − 2·beat/F, 0, 0.86)`, delay = 반박자 clamp(100, 650ms), 피드백 0.45.
- 출력 피크 테스트: wet 가산 후 softLimit 이전 피크 ≤ 원 피크 + 1dB (architecture.md "level rise" 전례).

---

## 6. DSP
- `PcmBiquadFilter.setAllPass`(RBJ, Q 0.7071 — LR4 합과 디지털에서도 동일 사상 ✔).
- `Crossover3BandLR4`: `low = LP250 → AP2500`, `mid = LP2500(HP250)`, `high = HP2500(HP250)` → 합 = AP250·AP2500, 진폭 평탄 ✔. 스크래치 2048 사전 할당, `preRoll`.
- 서브블록 128 로그 스윕: `sweepMainL/R`, `sweepSubL/R`.
- `StereoReverb`(Freeverb 48k): comb `[1215,1293,1390,1476,1548,1623,1695,1760]`, allpass `[605,480,371,245]`, R = L+25, INPUT 0.015 / WET 3.0, comb 피드백은 RT60 2.0s에서 계산, damping 0.35. ≈110KB 지연 할당(제어 스레드, recipe 활성화 전).
- `TempoSyncedEcho`: 링 버퍼 2ch × 1s(384KB) 지연 할당, 피드백 0.45, 루프 HPF 220 / LPF 4200.

---

## 7. `TransitionEffectBus`
- `audio/TransitionEffectBus.kt`, GuildMixer 1개 소유. feeder만 처리(비 feeder는 `mixInto`에서 조기 반환 ✔).
- 제어 → 오디오 명령: `AtomicLong commandSeq` + 종류(RELEASE > HANDOFF_OWNER(clone identity) > RESET). 오디오 스레드가 청크 시작에 소비(O8).
- 상태:
  ```
  IDLE ─(recipe.hasEffects, 오디오 스레드가 recipe 교체 감지 → EffectParams 적용)→ ACTIVE
  ACTIVE ─(recipe 샘플 ≥ F)→ DRAINING                        (O2)
  DRAINING ─(100ms < −60dBFS 또는 카운터 0, 마지막 0.5s 선형 release)→ IDLE
  DRAINING ─(owner track ≠ 현재 track / RELEASE 명령)→ RELEASING(30ms) → IDLE   (O4)
  ACTIVE ─(abort / reset / invalidate / destroy / 사용자 seek)→ RELEASING(30ms) → IDLE
  DRAINING ─(새 recipe에 효과)→ RELEASING(30ms) → 재구성 → ACTIVE   (O3)
  ```
- 신호 순서(axes 경로만): recentMain → sweep → EQ×밴드 → **send 분기(norm 이후, fader 이전, O6)** → ×fader×norm×dry×cut → 합산(+wet, +tail, +overlays) → softLimit.
- Fast path 조건에 `effectBus.isIdle`. main-only mask ramp 중에도 tail은 mask와 무관하게 가산.

---

## 8. 설정 · 플래너 연결 · REST
- `MixerConfig.automixEffectsEnabled = false`, `MixerSettings` `@Volatile`.
- `planCrossfadeLocked`: off → 현행 그대로. on → §3.4 + 선택 캐시(O1) + `axes != null`이면 `withFadeCurve` 생략 + bpm on이면 features 대기(O9).
- `CrossfadeEngine.kt:456`: 기존 strategy 기록 옆에 `recordAxes`.
- REST:
  - `POST /mixer/crossfade`: `automixEffects: Boolean?`.
  - `GET /mixer/state`: `automixEffects`, `currentTransition: { volume, eq, filter, effect } | null` (axes 또는 reportedAxes).
  - `overlapStart` 이벤트: 4축 wireName.
  - `GET /mixer/info`: `automixEffectsSupported: true`.

---

## 9. Phase 로드맵

### Phase 1 — Recipe 확장 · 빌더 (20개 모드 전부)
- `AutomixAxes.kt`(enum 4종 + `ResolvedAxes`), `AutomixRecipeBuilder.kt`, `TransitionRecipe.kt`.
- `AutomixRecipeBuilderTest`: 20개 모드 각각 × `p = 0, 0.2, 0.25, 0.485, 0.5, 0.75, 0.8, 0.85, 0.88, 1.0` / 싱크 recipe의 모든 이벤트 ≤ F, `sample ≥ F`면 send=0(B5, O2) / cut 지점 통일(fadeInCutOut ↔ *CutEnd) / cut-in 지점 = 스왑 지점(O7) / 로그 스윕 중간값 / 에코 시작 클램프 / initiallyMuted.
- 기존 `TransitionRecipeTest`, `AdaptiveTransitionPlannerTest`, `RecipeExecutorFallbackTest` 통과.

### Phase 2 — 선택기 · 기억
- `AutomixAxisSelector.kt`, `TransitionMemory.kt`(축별 deque + clear), `AdaptiveTransitionPlanner.kt`(`keyClash` internal), `TransitionFeatures`에 `endRms`.
- `AutomixAxisSelectorTest`(테이블): noData+F5s → smooth/centerBassSwap / 85→132 beatSure → *CutEnd 계열 + 볼륨 호환(S6) / sync+clash → overlap·threeBandFade 제외 / 금지 규칙 위반 조합이 절대 안 나옴(전수 검사) / 같은 쌍 반복 시 번갈아 나오지 않음, 후보 1개면 반복 허용(O10) / 20개 모드 각각이 **어떤 입력에서든 최소 1번은 선택 가능**(커버리지 테스트).
- `TransitionMemoryTest` 통과.

### Phase 3 — AllPass · 3밴드 크로스오버
- `Crossover3BandLR4Test`(분리 ≥ 20dB, 재합산 ±0.2dB, 무할당), `CrossoverLR4Test` 통과.

### Phase 4 — 리버브 · 에코
- `TransitionEffectsDspTest`: tail 단조 감쇠, NaN/Inf 없음, 상한 내 종료, 에코 간격 12000±48(120BPM), 피크 상승 ≤ 1dB.

### Phase 5 — EffectBus · MixerFilter 통합
- `TransitionEffectBus.kt`, `MixerFilter.kt`(axes 분기), `GuildMixer.kt`(`Gains` 분리, 버스 소유, 985-1006·1311 release 연결), `CrossfadeEngine.kt`.
- `MixerFilterAutomixTest`: 새 MixerFilter 인스턴스에서 tail 지속(B1) / clone seekPerformed 후 유지(B1') / F 이후 send 0(O2) / drain 중 다른 곡 play·stop 시 30ms release(O4) / 명령 연타 lost-update 없음(O8) / cut 램프 클릭 없음(O5) / threeBandFade RMS ±1.5dB(O12) / 출력 범위·NaN·스파이크.
- **효과 off 비트 동일 테스트**: 기존 픽스처로 off 상태 출력 해시가 변경 전과 동일.
- 기존 `MixerFilterTest`, `HandoffContinuityTest`, `HandoffBridgeTest`, `XfadeVoicePathTest`, `BassSwapIntegrationTest`, `StaleXfadeAbortTest`, `FeederArbitrationTest`, `MixerLifecycleTest` 통과.

### Phase 6 — 플래너 연결 · 설정 · REST · 프로토콜 문서
- `GuildMixer.kt`, `MixerConfig.kt`, `MixerSettings.kt`, `MixerRestHandler.kt`, `ProtocolController.kt`, `CrossfadeEngine.kt`(이벤트), `api/openapi.yaml`, README(.ko), `examples/lavalink-client/`.
- 테스트: 효과 on + beatmatch off → recipe·axes 생성(B4) / poll 반복해도 axes 고정, 기록 1회(O1) / off → 기존 결과 동일(`GuildMixerProtocolTest`, `*BeatMatch*`, `AdaptiveAutomixEndToEndTest`, `AutomixBoundaryMatrixTest`) / `withFadeCurve` 무영향(R10) / DOWNBEAT_CUT axes=null, reportedAxes 보고(O11) / 효과 on `OfflineMixRendererTest`.

### Phase 7 — 아키텍처 문서 · 전체 빌드 · 청취 튜닝
- `docs/architecture.md`/`.ko.md`, `docs/development.md`/`.ko.md`(변경↔테스트 표).
- `./gradlew build`(백그라운드) → JAR를 Lavalink `plugins/`에 넣고 실청취. §3 점수/게이트와 §5 추정값 조정.

---

## 10. 미결 사항
1. §5의 "추정" 곡선(✔ 아닌 18개 모드)은 Spotify 화면 스크린샷이 있으면 보정 가능. 없으면 청취 튜닝으로 결정.
2. DOWNBEAT_CUT에 에코를 쓰려면 플래너가 컷 2비트 전부터 창을 열어야 함 — 이번 범위 밖.
3. 선택기 점수/게이트 수치는 추정치. 실청취 후 조정.
