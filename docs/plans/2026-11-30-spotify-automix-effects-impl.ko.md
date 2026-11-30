# Spotify Automix 효과 — 구현 설계 (v4 계획의 실행 설계)

짝 문서: [2026-11-30-spotify-automix-effects.ko.md](2026-11-30-spotify-automix-effects.ko.md) (요구사항 · 규칙 · 수치).
이 문서는 **어떤 파일에 어떤 타입/함수를 어떤 순서로** 만드는지 정한다. 수치는 계획서를 따른다.
모든 신규 파일은 패키지 `io.github.mochilabs.mixer`.
계획서 §2.2 블로커(O1–O4)와 §2.3 수정 권고(O5–O15)는 모두 아래 해당 절에 반영됨(O 번호로 표시).

---

## 구현 결과 — 이 문서와 달라진 점

구현하면서 요구가 바뀌어 아래가 이 문서의 해당 절보다 우선한다.

- **옵트인 플래그가 아니라 모드로 통합**: `automixEffectsEnabled`/`automixEffects` 대신 `crossfadeMode = SIMPLE | AUTOMIX`(기본 SIMPLE). 기존 `bpmDetectionEnabled`·`beatmatchEnabled`는 삭제하고, BPM 분석과 비트 매칭은 `MixerSettings.automixActive`(= 크로스페이드 켜짐 && AUTOMIX)를 따른다. simple 모드가 기존 일반 크로스페이드이며 골든(`SimpleModeGoldenTest`)이 그 출력을 고정한다(문서의 `OffModeGoldenTest`).
- **REST**: 설정 엔드포인트(crossfade, fade-in, normalization, silence, bpm, key, beatmatch)를 `PATCH /mixer/{guildId}` 하나로 통합(섹션 `crossfade`/`normalization`/`silenceSkip`/`key`). `fadeInMs`는 yml 전용. 상태에 `crossfadeMode`·`currentTransition` 추가, `overlapStart`에 `mode`·`axes`·`axesReason`·`axesScore` 추가.
- **빌더 시그니처**: `build(base, fadeSamples, axes, swapHint, beatPeriodSamples)` (문서의 `outBpm, grid` 대신 박자 길이만 받는다).
- **EQ 자동화**: 스왑은 `BassCut`이 아니라 `EqBandRamp`로 만든다(`BassCut.initiallyMuted`는 추가했지만 axes 레시피는 쓰지 않는다).
- **무할당 조회**: `filterCutoffAt`은 그대로 두고 NaN을 돌려주는 `filterCutoffHz`를 추가했다. axes 경로만 새 함수를 쓰고 기존 경로는 기존 함수를 쓴다.
- **버스 API**: `processActive`/`processTail` 대신 청크마다 `process(recipe, mainPre, sampleFrom, sampleTo, len, currentTrack)` 하나를 부르고 결과는 `bus.wet`에서 읽는다. owner 검사는 "효과가 시작된 트랙 또는 핸드오프 클론이 아닌 곡이 재생되면 릴리스"이며 `currentTrack == null`은 허용한다. 일시정지에는 별도 릴리스를 걸지 않는다(오디오가 멈추면 꼬리도 멈춘다).
- **캐시/기억**: 기억은 오버랩 시작 시 `TransitionMemory.recordAxes`로 한 번 기록, 선택은 `AxisSelectionCache`가 `(outgoing, incoming, advanceSeq)`별로 고정.
- **미구현/보류**: `MixerFilterBench` 성능 측정은 하지 않았다(청크당 할당 0 테스트로 대체). DOWNBEAT_CUT 보고 축은 `currentTransition`과 이벤트에 `reportedAxes`로 나온다.

---

## 1. 전체 데이터 흐름

```
[제어 스레드, GuildMixer.lock]
poll → planCrossfadeLocked(track, incoming, contentEnd)
   ├─ effects off → 기존 경로 (변경 없음)
   └─ effects on
        base = 기존 플래너 or TrimTransition 창 (sync/F/handoff 결정)
        axes = AxisSelectionCache.getOrSelect(key, inputs)   ← 게이트 재검사
        base.strategy == DOWNBEAT_CUT → recipe = base.copy(reportedAxes = fadeInCutOut/quickBassCut/none/none), axes=null (O11)
        그 외: recipe = AutomixRecipeBuilder.build(base, axes, swapHint, grid)
        → CrossfadePlan(recipe)  (withFadeCurve 생략)
CrossfadeEngine overlap 시작(:455) → activeRecipe = recipe; TransitionMemory.recordAxes(...)

[오디오 스레드, feeder MixerFilter]
mixInto → recipe = mixer.activeRecipe
   ├─ recipe?.axes == null → 기존 루프 그대로 (비트 동일)
   └─ axes != null → AutomixChainProcessor.process(...)  (sweep/EQ/send/dry/cut)
                    → mixer.effectBus.process(...) (wet/tail 가산)
                    → softLimit → downstream
```

---

## 2. 신규 파일

### 2.1 `analysis/AutomixAxes.kt`
```kotlin
enum class VolumeMode(val wireName: String) { SMOOTH_CROSSFADE(...), OVERLAP, FADE_IN_FADE_OUT, CUT_IN_FADE_OUT, FADE_IN_CUT_OUT }
enum class EqMode(...)     { CENTER_BASS_SWAP, END_BASS_SWAP, START_BASS_SWAP, THREE_BAND_FADE, QUICK_BASS_CUT }
enum class FilterMode(...) { NONE, LOWPASS_OUT, LOWPASS_IN, LOWPASS_IN_LOWPASS_OUT, LOWPASS_IN_HIGHPASS_OUT }
enum class EffectMode(...) { NONE, REVERB_OUT_CENTER, REVERB_CUT_END, REVERB_OUT_END, ECHO_HALF_CUT_END;
    val isCutEnd get() = this == REVERB_CUT_END || this == ECHO_HALF_CUT_END }
data class ResolvedAxes(val volume: VolumeMode, val eq: EqMode, val filter: FilterMode, val effect: EffectMode)
enum class EqBand { LOW, MID, HIGH }
enum class EffectType { REVERB, ECHO_HALF }
data class EffectParams(val type: EffectType, val delaySamples: Int, val feedback: Float, val rt60Sec: Float, val tailMaxSamples: Int)
```

### 2.2 `analysis/AutomixAxisSelector.kt`
```kotlin
internal data class SelectorInputs(
    val fadeMs: Long, val baseStrategy: TransitionStrategy?,
    val outGrid: ExtendedBeatGrid?, val inGrid: ExtendedBeatGrid?,
    val outFeat: TransitionFeatures?, val inFeat: TransitionFeatures?,
) { /* 파생: sync, clash, rising, falling, hardEnd, beatSure, noData — lazy val */ }

internal object AutomixAxisSelector {
    fun eligible(axes: ResolvedAxes, ctx: SelectorInputs): Boolean   // 게이트 + 금지 규칙 (캐시 재검사에도 사용)
    fun select(ctx: SelectorInputs, history: AxisHistory, seed: Int): Selection
    data class Selection(val axes: ResolvedAxes, val score: Float, val reason: String)
}
```
- `select`: 5×5×5×5 전수 → `eligible` 필터 → `score` → 축별 기억 감점(계획서 §3.3: "그 축 값만 다른 최고 조합"과 차 > 0.15면 무시) → 최댓값, 동점은 `seed` tie-break.
- 점수 표는 `private val` 상수 테이블로 두어 튜닝 시 한 곳만 수정.
- 게이트 F 임계(O14): 긴 모드 `F ≥ 3.5s`, 중간 `F ≥ 2.5s`, `F < 2.5s`면 EQ는 quickBassCut만. 상수 `LONG_GATE_MS=3500`, `MID_GATE_MS=2500`.
- 축별 기억(O10): 감점은 "그 축 값만 다른 최고 eligible 조합"과의 점수 차 ≤ 0.15일 때만. 그 축의 eligible 값이 1개뿐이면 감점 없음(반복 허용). tie-break jitter = `(seed * 31 + axis.ordinal) % 997` 식, `Random` 객체 생성 금지.
- `noData`(bpm off 또는 features 없음, O9): features 의존 점수 항은 0, 결과가 입력만으로 결정적이어야 함.

### 2.3 `analysis/AxisSelectionCache.kt` (GuildMixer 소유, lock 하에서만 접근)
```kotlin
internal class AxisSelectionCache {
    private var key: Key? = null; private var value: AutomixAxisSelector.Selection? = null
    data class Key(val outgoing: AudioTrack, val incoming: AudioTrack, val advanceSeq: Long) // identity 비교
    fun getOrSelectLocked(key: Key, ctx: SelectorInputs, history: AxisHistory, seed: Int): Selection
    fun clearLocked()
}
```
- `key`가 같고 `eligible(cached, ctx)`이면 재사용, 아니면 재선택(블로커 #2).
- `Key`는 track identity 비교를 위해 `equals`를 `===`로 오버라이드.

### 2.4 `analysis/AutomixRecipeBuilder.kt`
```kotlin
internal object AutomixRecipeBuilder {
    fun build(base: TransitionRecipe, fadeSamples: Long, axes: ResolvedAxes,
              swapHint: Long?, outBpm: Float?, grid: ExtendedBeatGrid?): TransitionRecipe
}
```
내부 순서(지점 의존성 때문에 고정):
1. `dryCut` = 효과가 cutEnd면 0.85F/0.88F, 아니면 null.
2. `w`(스왑 지점) = swapHint > 다운비트 > 비트 > 모드 기본값 → `[0.1F,0.9F]` 밖이면 기본값 → dryCut 있으면 `≤ dryCut − swapRamp`.
3. 볼륨: cutInFadeOut의 `c = w`(QUICK_BASS_CUT/THREE_BAND면 0.5F) 그리고 `c ≤ dryCut − swapRamp`; fadeInCutOut의 `k = dryCut ?: F − R`.
4. EQ / 필터 / 효과 자동화 생성. threeBandFade면 볼륨 램프를 바깥 1/3(`[0,F/3]` 페이드인 끝, `[2F/3,F]` 페이드아웃)로 축소, 밴드 램프는 `RampCurve.EQUAL_POWER`(O12).
   - cut-in/cut-out/dryCut은 `CutIn`/`DryCut` automation(램프 길이 10ms = 480샘플)으로만 표현. VolumeRamp로 컷을 흉내내지 않음(O5).
   - 에코 send는 **pre-fader**(outgoing 볼륨 페이드 전 신호) 기준. echoHalfCutEnd 피드백 0.45 고정(O7/O13).
   - `EffectParams.tailMaxSamples`: 리버브 `2.5s·48000`, 에코 `min(8.7·delay, 4s·48000)`. 둘 다 마지막 0.5s 선형 release(O13).
5. `base.copy(automations = 새 목록, fadeSamples = F, axes = axes, effect = EffectParams(...))` — `strategy/sync/reason/totalSamples` 유지.

### 2.5 `audio/Crossover3BandLR4.kt`
```kotlin
class Crossover3BandLR4(lowHz: Float = 250f, highHz: Float = 2500f) {
    fun process(src: FloatArray, off: Int, len: Int, low: FloatArray, mid: FloatArray, high: FloatArray)
    fun preRoll(history: FloatArray, len: Int); fun reset()
}
```
채널당 1개. 내부 biquad 10개(LP250×2, AP2500×2 … LR4 = 2단 Butterworth). 스크래치 2048 생성자 할당.

### 2.6 `audio/StereoReverb.kt`, `audio/TempoSyncedEcho.kt`
```kotlin
interface TransitionEffectProcessor {
    fun configure(p: EffectParams)            // 오디오 스레드, 할당 없음(버퍼는 이미 있음)
    fun processAdd(inL: FloatArray, inR: FloatArray, sendFrom: Float, sendTo: Float, len: Int, outL: FloatArray, outR: FloatArray): Float // 피크
    fun tailAdd(len: Int, gainFrom: Float, gainTo: Float, outL: FloatArray, outR: FloatArray): Float
    fun reset()
}
```
- 버퍼 할당은 `TransitionEffectBus.ensureAllocated()`(제어 스레드, effects on으로 recipe 만들 때 1회).
- 리버브 comb 피드백은 `configure`에서 `g_i = 10^(−3·d_i/(rt60·48000))` 계산(산술만, `Math.pow` 허용 — 할당 없음). rt60 = 2.0.
- 모든 피드백 상태(comb, allpass, delay line)는 denormal flush(`if (abs(x) < 1e-20f) x = 0f`).
- tail은 `tailMaxSamples` 경과 시 강제 0, 마지막 0.5s 선형 release.

### 2.7 `audio/TransitionEffectBus.kt` (GuildMixer 1개)
```kotlin
class TransitionEffectBus {
    // 제어 → 오디오
    private val commandSeq = AtomicLong()          // 변화 감지용(싸게 읽기)
    private val pendingBits = AtomicInteger()      // RELEASE=4, OWNER=2, RESET=1
    @Volatile private var pendingOwner: AudioTrack? = null
    fun requestRelease(); fun setOwner(track: AudioTrack); fun ensureAllocated()
    // 오디오 스레드 전용
    fun onRecipe(recipe: TransitionRecipe?)                 // 교체 감지 시
    fun processActive(mainPre: Array<FloatArray>, recipeSample: Long, len: Int, out: Array<FloatArray>)
    fun processTail(currentTrack: AudioTrack?, len: Int, out: Array<FloatArray>)
    val isIdle: Boolean
}
```
- 명령 발행(제어): `pendingOwner` 먼저 쓰고 → `pendingBits.getAndUpdate { it or BIT }` → `commandSeq.incrementAndGet()`. (O8: OR이므로 lost-update 없음)
- 명령 소비(오디오): 청크 시작에 `commandSeq.get() != lastSeenSeq`이면 `bits = pendingBits.getAndSet(0)` → 우선순위 RELEASE > OWNER > RESET.
- 상태 머신은 계획서 §7. ACTIVE→DRAINING은 `recipeSample ≥ fadeSamples`일 때 스스로.
- DRAINING 중 `currentTrack !== owner` → RELEASING.

### 2.8 `audio/AutomixChainProcessor.kt` (MixerFilter마다 1개, 생성자 할당)
```kotlin
internal class AutomixChainProcessor {
    private val sweepMainL/R, sweepSubL/R = PcmBiquadFilter()
    private val xMain2 / xSub2 = CrossoverLR4(); private val xMain3L/R, xSub3L/R = Crossover3BandLR4()
    private val preSend: Array<FloatArray>   // send 분기용 2×2048
    fun onRecipe(recipe: TransitionRecipe, recentMain: ...)  // reset + preRoll
    fun process(recipe: TransitionRecipe, recipeSample: Long, gains: Gains,
                main: Array<FloatArray>, sub: Array<FloatArray>, off: Int, len: Int,
                bus: TransitionEffectBus)
}
```
`TransitionRecipe`의 무할당 조회 함수(단계 0에서 추가): `volumeAt(target, sample)`, `eqBandGainAt(target, band, sample)`, `filterCutoffAt(target, sample): Float`(NaN = 없음), `effectSendAt(sample)`(≥F면 0), `dryGainAt(sample)`(≥F면 0), `cutGainAt(target, sample)`(선형 10ms). automation 리스트는 recipe 생성 시 타입별 배열로 미리 분리(조회 중 iterator/boxing 금지).
볼륨/EQ 게인은 청크 시작·끝 값을 선형 보간, 컷 게인은 **샘플마다** `cutGainAt` 계산(O5).

`process` 순서: sweep(128 서브블록) → EQ 밴드 게인(샘플 보간) → `preSend` = main × mainNorm 복사 → `bus.processActive(preSend…)` → main × mainFader×mainNorm×dry×cut(샘플 단위) / sub × subFader×subNorm×cutIn → 합산은 MixerFilter 기존 합산 코드 재사용.

---

## 3. 기존 파일 변경

| 파일 | 변경 | 비트 동일 영향 |
|---|---|---|
| `analysis/TransitionRecipe.kt` | `FilterType.LOW_PASS`; `FilterCutoff(logarithmic,q,holdEnd)` 기본값 보존; `ParamAutomation.EqBandRamp/EffectSend/DryCut/CutIn`; `BassCut.initiallyMuted=false`; `TransitionRecipe`에 `fadeSamples=totalSamples, axes=null, reportedAxes=null, effect=null` 기본값 필드; 무할당 조회 함수; `filterCutoffAt` → `Float`/NaN | 기본값 유지 → 없음. `filterCutoffAt` 호출부(`MixerFilter.kt:~140`) NaN 체크로 교체 |
| `analysis/AdaptiveTransitionPlanner.kt` | `keyClash` → `internal`; `buildSyncRecipe`/`nonSyncWindowRecipe`에서 `fadeSamples` 채움 | 없음 |
| `analysis/TransitionMemory.kt` | `AxisHistory`(축별 deque 4개) + `recordAxes/historyAxes`; `clear`가 함께 정리 | 없음 |
| `analysis/TransitionFeatures.kt` | `endRms: Float = 0f`(마지막 1s) 계산 추가 | 캐시 데이터 클래스 필드 추가뿐 |
| `analysis/AnalysisCoordinator.kt:242` | effects on && bpm on이면 features 대기 | off면 없음 |
| `MixerTypes.kt` | `Gains(main, sub)` → `Gains(main, sub, mainFader=main, mainNorm=1f, subFader=sub, subNorm=1f)` 기본값 필드 추가(O6) | 기존 생성자 호출 그대로 |
| `GuildMixer.kt` | `:776`에서 `Gains` 생성 시 fader/norm 분리값 전달(`main`,`sub`는 기존 곱 유지); `effectBus`, `axisCache` 소유; `planCrossfadeLocked` 분기; `:985-1006`, `destroyWhen(:1311)`, stop/pause, 사용자 seek → `effectBus.requestRelease()`; `clear(:1331)`에서 `axisCache.clearLocked()` | `main/sub` 계산식 동일 |
| `CrossfadeEngine.kt` | `:455-456`에서 `recordAxes`; 핸드오프 커밋에서 `effectBus.setOwner(clone)`; `abortXfade(:871)`에서 `requestRelease`; `overlapStart` 이벤트에 axes | 없음 |
| `audio/MixerFilter.kt` | `AutomixChainProcessor` 필드; `mixInto`에 `if (recipe?.axes != null)` 분기(기존 블록 앞, 기존 블록 무변경); fast path 조건에 `mixer.effectBus.isIdle`; main-only 경로 끝에 `effectBus.processTail`; `doBassProcessing` 조건을 `recipe.hasBassCuts` 기준으로(O15) | off면 `isIdle == true` → 없음. `hasBassCuts` 변경은 `RecipeExecutorFallbackTest:61`(gain만 검사)만 영향 → 그 테스트 통과 확인 |
| `audio/PcmBiquadFilter.kt` | `setAllPass` 추가 | 없음 |
| `MixerConfig.kt` / `MixerSettings.kt` | `automixEffectsEnabled` | 없음 |
| `protocol/MixerRestHandler.kt` / `ProtocolController.kt` | `CrossfadeRequest.automixEffects: Boolean?`; state `automixEffects`, `currentTransition`; info `automixEffectsSupported` | 응답 필드 추가 |

---

## 4. 스레드 · 동시성 규칙 요약
- 선택/캐시/빌더/`ensureAllocated`: 제어 스레드, `GuildMixer.lock` 하.
- `TransitionEffectBus` 상태·버퍼, `AutomixChainProcessor`: feeder 오디오 스레드만.
- 교차점은 `activeRecipe`(기존 volatile), `commandSeq/command/pendingOwner`(atomic/volatile)뿐.
- recipe 내 `EffectParams`는 불변 → 오디오 스레드가 `onRecipe`에서 `configure`.

---

## 5. 구현 순서 (각 단계 = 에이전트 1개 = 커밋 1개)

| 단계 | 작업 | 소유 파일(이 단계만 수정) | 산출 테스트 |
|---|---|---|---|
| 0 | 공용 타입 + 골든 기록: §2.1 `AutomixAxes.kt`, `TransitionRecipe` 확장(§3 표 + 조회 함수), `MixerTypes.Gains` 기본값 필드, `PcmBiquadFilter.setAllPass`. **코드 변경 전에** 기존 픽스처로 off 출력 해시 골든 파일 기록 | `AutomixAxes.kt`, `TransitionRecipe.kt`, `MixerTypes.kt`, `PcmBiquadFilter.kt`, `src/test/resources/golden/` | `TransitionRecipeTest` 확장(조회 함수, ≥F에서 send/dry 0, cutGain 10ms 선형), `OffModeGoldenTest`(골든 일치) |
| 1 | §2.4 빌더 | `AutomixRecipeBuilder.kt` | `AutomixRecipeBuilderTest`: 20모드 × p∈{0,.25,.5,.75,1}, `w ≤ dryCut−swapRamp`, cutIn `c` 규칙, threeBand 볼륨 바깥 1/3, tailMax 계산 |
| 2 | §2.2, §2.3, `TransitionMemory.AxisHistory`, `TransitionFeatures.endRms`, `AdaptiveTransitionPlanner.keyClash` internal | `AutomixAxisSelector.kt`, `AxisSelectionCache.kt`, `TransitionMemory.kt`, `TransitionFeatures.kt`, `AdaptiveTransitionPlanner.kt` | `AutomixAxisSelectorTest`(금지 조합 전수, 20모드 각각 선택되는 입력 존재, F 게이트, 기억 0.15 규칙, 후보 1개 반복 허용, noData 결정성), `AxisSelectionCacheTest`(identity 키, 게이트 재검사) |
| 3 | §2.5 | `Crossover3BandLR4.kt` | `Crossover3BandLR4Test`: 3밴드 합 = 입력(올패스 위상 보정 후, 크기 ±0.1dB), 각 크로스오버 −6dB |
| 4 | §2.6 | `TransitionEffectProcessor.kt`, `StereoReverb.kt`, `TempoSyncedEcho.kt` | `TransitionEffectsDspTest`: RT60 실측 2.0s±15%, 에코 반복 간격 = delay, tailMax 이후 정확히 0, denormal 없음, 할당 0 |
| 5 | §2.7, §2.8, `MixerFilter` 분기, `GuildMixer:776` Gains 분리, release 연결(`:985-1006`, `destroyWhen`, stop/pause, seek), `CrossfadeEngine` setOwner/abort | `TransitionEffectBus.kt`, `AutomixChainProcessor.kt`, `MixerFilter.kt`, `GuildMixer.kt`, `CrossfadeEngine.kt` | `TransitionEffectBusTest`(명령 연타 lost-update 없음, owner 변경 시 release), `MixerFilterAutomixTest`(cut 지점 클릭 없음: 인접 샘플 차 ≤ 램프 기울기, threeBand RMS 편차 ±1.5dB, 에코 출력 피크 ≤ 0dBFS, 할당 0), `OffModeGoldenTest` 재통과, `RecipeExecutorFallbackTest` |
| 6 | `planCrossfadeLocked` 분기(§1), `AnalysisCoordinator:242`, 설정, REST, openapi, README, examples, `CrossfadeEngine:455` recordAxes | `GuildMixer.kt`, `AnalysisCoordinator.kt`, `MixerConfig.kt`, `MixerSettings.kt`, `protocol/*`, `api/openapi.yaml`, `README*`, `examples/` | `AutomixPlanningTest`(beatmatch off에서 axes 생성, poll 반복에도 조합 고정, 기록 1회, DOWNBEAT_CUT axes=null+reportedAxes) + `GuildMixerProtocolTest`, `*BeatMatch*` |
| 7 | `docs/architecture.md`, `docs/development.md`(.ko 포함), `./gradlew build`(백그라운드) | 문서 | 전체 빌드 |

의존: **0 → {1, 2, 3, 4} 병렬 → 5(0·1·3·4 필요) → 6(2·5 필요) → 7.**
병렬 단계(1~4)는 소유 파일이 겹치지 않지만, 같은 체크아웃에서 gradle을 동시에 돌리면 서로의 미완성 파일 때문에 컴파일이 깨지므로 **에이전트마다 별도 worktree**(`isolation: worktree`)로 돌리고 끝나면 순서대로 머지.

### 5.1 모든 에이전트 공통 지시 (브리프에 그대로 붙임)
- 먼저 `AGENTS.md`, `CLAUDE.md`, 계획서 해당 절, 이 문서 해당 절을 읽을 것. 수치는 계획서가 정답.
- 소유 파일 외 수정 금지. 필요하면 멈추고 보고.
- 오디오 스레드 코드(단계 3·4·5): `process`/`processAdd`/`tailAdd`/조회 함수 안에서 할당·락·boxing·람다 캡처·iterator 금지. 버퍼는 생성자 또는 `ensureAllocated`(제어 스레드)에서만.
- effects off 경로는 한 글자도 바꾸지 않는다. 새 처리는 `recipe.axes != null` 분기 안에만.
- `...Locked` 메서드는 `GuildMixer.lock` 하에서만 호출. `playerMutationLock`을 `lock` 안에서 잡지 말 것.
- 패키지는 `io.github.mochilabs.mixer`. 테스트 실행: `./gradlew test --tests 'io.github.mochilabs.mixer.<Test>'`. 분석 테스트는 고유 track id 사용.
- 끝나면: 지정 테스트 통과 출력, 변경 파일 목록, 계획서와 다르게 한 점을 보고. 커밋 메시지 끝에 Co-Authored-By 줄.

---

## 6. 위험과 대응
| 위험 | 대응 |
|---|---|
| off 비트 동일 깨짐 | 단계 0에서 코드 변경 **전에** 골든 해시 기록, 단계 0·5·6 끝마다 재검증 |
| 3밴드 + sweep + 효과 동시 처리 CPU | 청크(960) 기준 biquad ~30개 × 2ch: 무시 가능. 단계 5에서 `MixerFilterBench` 간단 측정 |
| 추정 곡선 품질 | 수치는 `AutomixRecipeBuilder`/선택기 상수 테이블에 몰아두어 튜닝 시 한 파일만 수정 |
| 오디오 스레드 할당 회귀 | 단계 4·5 테스트에서 `ThreadMXBean.getThreadAllocatedBytes`로 axes 경로 청크 처리 전후 0 바이트 검증 |
