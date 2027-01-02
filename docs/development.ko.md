# 개발 및 테스트 가이드 (Development Guide)

> English version: [development.md](development.md)

이 문서는 `lavalink_mixer`의 로컬 빌드, 변경 범위별 테스트 선택, 캘리브레이션 태스크, 전환 로그 분석 및 버전/API 스키마 관리 절차를 설명합니다.

---

## 로컬 빌드 및 테스트 실행

**JDK 17** 환경에서 저장소 루트로부터 Gradle 래퍼를 실행합니다 (`./gradlew` 내부 Java 17 툴체인 설정 포함).

```bash
# 전체 컴파일, 유닛/통합 테스트, JAR 패키징 검증
./gradlew build

# 특정 테스트 클래스 또는 패턴만 빠르게 실행
./gradlew test --tests 'io.github.mochilabs.mixer.SinglePassAnalysisTest'
./gradlew test --tests 'io.github.mochilabs.mixer.*BeatMatch*'
```

> [!IMPORTANT]
> 코드 변경 후에는 선택 실행 테스트 외의 상호작용까지 검증하기 위해 반드시 `./gradlew build` 전체 통과를 확인하세요. 문서만 수정한 경우에도 문서 내 모든 심볼, 명령어, 경로, Markdown 링크를 저장소와 대조 검증해야 합니다.

---

## 변경 영역별 테스트 매트릭스

통합 테스트는 로컬 합성 WAV 파일을 생성해 실제 Lavaplayer 플레이어 파이프라인을 구동하며, 실행 중인 Discord 봇이 필요하지 않습니다. 일부 테스트는 네이티브 오디오 라이브러리를 로드하므로 환경의 네이티브 로딩 오류와 동작 회귀를 구분해야 합니다.

| 변경 영역 | 우선 실행할 테스트 클래스 |
| --- | --- |
| 분석 소유권, 단일 오픈, 재시도 정책 | `SinglePassAnalysisTest`, `AnalysisIsolatedFromLiveSubTest`, `DeferredAnalysisTest` |
| 에포크, 멱등성, `reset`, `override` | `GuildMixerProtocolTest`, `ProtocolPrefetchTest` |
| Stale 전환 중단 및 핸드오프 | `StaleXfadeAbortTest`, `CrossfadeMixIntegrationTest`, `XfadeVoicePathTest` |
| 느린 소스에서의 핸드오프 출력 연속성 | `HandoffContinuityTest`, `HandoffBridgeTest` |
| 필터 체인 바인딩 및 재연결 복구 | `MixerFilterExtensionTest`, `ChainDiagnosticTest`, `FeederArbitrationTest`, `FirstTrackIntegrationTest` |
| PCM 믹싱, 게인 램프, `SiphonQueue` | `MixerFilterTest`, `GainRampTest`, `SiphonQueueTest` |
| 콜백 락 안전성 및 디코더 준비 상태 | `PlayerCallbackLockTest`, `OverlapPreparationTest`, `XfadeVoicePathTest` |
| 조성(Key) 추정 및 REST 메타데이터 | `KeyDetectorTest`, `KeyIntegrationTest`, `TransitionFeaturesTest` |
| 전환 콘솔 진단 로그 | `TransitionDiagnosticsTest`, `BeatMatchOutputTest`, `BeatMatchIntegrationTest` |
| 공지 / TTS 오버레이 큐 | `AnnounceQueueTest`, `IdleAnnounceTest` |
| 무음 검출 및 트림 경계 | `SilenceAnalyzerTest`, `TailCutDeciderTest`, `TrimTransitionTest` |
| 음량 정규화 | `NormalizationGainTest`, `NormalizationBaselineTest`, `NormalizationIntegrationTest` |
| BPM, 비트 매칭, Adaptive Automix, DSP | `RealFftTest`, `BpmDetectorTest`, `BpmPrecisionTest`, `BpmGridTest`, `BpmIntegrationTest`, `BpmOctaveTest`, `DownbeatDetectorTest`, `PhraseDetectionTest`, `BeatMatchIntegrationTest`, `BeatMatchOutputTest`, `TempoStretcherTest`, `LinkedTimescaleFilterTest`, `TempoEnvelopeTest`, `AdaptiveRecoveryIntegrationTest`, `AdaptiveRuntimeTest`, `AdaptiveTransitionRaceTest`, `TransitionFeaturesTest`, `AdaptiveTransitionPlannerTest`, `AutomixBoundaryMatrixTest`, `TransitionRecipeTest`, `TransitionMemoryTest`, `BassSwapIntegrationTest`, `CrossoverLR4Test` |
| 오토믹스 축·레시피·이펙트 | `AutomixRecipeBuilderTest`, `AutomixAxisSelectorTest`, `AutomixPlanningTest`, `Crossover3BandLR4Test`, `TransitionEffectsDspTest`, `TransitionEffectBusTest`, `MixerFilterAutomixTest`, `TransitionRecipeAutomixLookupTest` |
| 공간음향 | `SpatialProcessorTest`, `FocusStageTest`, `HrirSpatialTest`, `SpatialParityTest`, `MixerFilterTest` |
| 네이티브 라이브러리 및 수명 관리 | `NativeHandleTest`, `MixerNativeLoaderTest`, `SpatialParityTest`, `AnalysisParityTest`, `NativeTimescaleParityTest` |
| simple 모드 출력의 비트 동일 유지 | `SimpleModeGoldenTest` (의도했을 때만 `GOLDEN_UPDATE=1 ./gradlew test --tests '*SimpleModeGoldenTest'`로 `src/test/resources/golden/simple-mode.txt` 갱신) |

### 테스트 작성 시 주의사항

- **고유 트랙 식별자 사용**: `AnalysisCaches`는 프로세스 내 정적 캐시이므로 분석 테스트 간 캐시 오염을 막으려면 테스트마다 고유한 `identifier`를 사용하세요.
- **리소스 정리**: 테스트에서 생성한 `AudioPlayer`, `AudioPlayerManager`, `ExecutorService`는 `finally` 또는 `@AfterEach`에서 반드시 종료하세요.

---

## 캘리브레이션 및 디버깅

### BPM / Adaptive 캘리브레이션 태스크

실제 로컬 WAV 파일 모음으로 알고리즘 측정치를 추출할 때 사용하는 opt-in Gradle 태스크입니다.

| 목적 | 명령 / 가이드 |
| --- | --- |
| BPM 신뢰도 및 head/tail 오프셋 측정 | `./gradlew -q bpmCalibration -PaudioDir=/absolute/path/to/wavs` ([bpm-calibration.md](bpm-calibration.md)) |
| 트랙 쌍 Adaptive Automix 전략 평가 | [adaptive-calibration.md](adaptive-calibration.md) 참고 (`adaptiveCalibration` 태스크) |

### 전환 로그 확인

전환이 시작될 때 남는 INFO 한 줄은 `mode=simple` 또는 `mode=automix`로 끝납니다. 오토믹스에서는 `axes=volume/eq/filter/effect`가 고른 모드를, `axesReason={...}`이 선택의 근거 입력을, `axesScore`가 진단용 점수를 보여 줍니다.
전환 의사결정(`strategy=`, 계획에 고정된 페이드 커브 `curve=`, 신뢰도 지표, `overlapEnd` 폴백 사유 등)을 상세히 추적하려면 Lavalink 로깅 설정에서 `GuildMixer` 레벨을 `DEBUG`로 높입니다.

```yaml
logging:
  level:
    io.github.mochilabs.mixer.GuildMixer: DEBUG
```

> 시작 요약 로그가 찍힌 뒤에 네이티브 디코더 오류가 발생하면 최종 비트매칭 결과나 `overlapEnd` 폴백 필드가 바뀔 수 있으므로 경고(`WARN`) 및 `overlapEnd` 필드를 함께 점검하세요.

---

## 공간음향 프리셋

프리셋은 `FocusPreset`의 항목입니다. 추가할 때는 두 README에도 적습니다. `src/main/resources/mixer-hrtf/sides.wav`는 `tools/build_bundled_hrtf.py`가 파일 첫머리에 적힌 데이터셋으로 생성하며, 바꾸면 같은 폴더의 `NOTICE.txt`도 맞춥니다. 재배포가 허용된 데이터만 동봉합니다. `processResources`는 `.properties`만 필터링합니다. WAV까지 필터링하면 파일이 깨집니다. `tools/capture_hrtf.py`는 가상화 기능을 개인용으로 측정하는 도구입니다.

## 네이티브 DSP (`mixer-native`)

기본 `./gradlew build`는 Rust 없이도 동작하며 Kotlin/lavadsp 구현으로 폴백합니다. Rust `mixer-native` 라이브러리를 함께 빌드·패키징하려면 아래 Gradle 프로퍼티를 사용합니다.

```bash
./gradlew build -PbuildNative=true
./gradlew test -PbuildNative=true -PnativeTestHooks=true
./gradlew cargoTest
```

| 프로퍼티 / 플래그 | 설명 |
| --- | --- |
| `-PbuildNative=true` (또는 `MIXER_BUILD_NATIVE=true`) | `mixer-native` 릴리스 빌드 후 `natives/<platform>/` 레이아웃으로 복사 |
| `-PnativeTarget=<rust-triple>` | Cargo 크로스 타겟 지정 (기본값: 호스트 플랫폼) |
| `-PnativeResourcesDir=<dir>` | 사전 빌드된 `natives/` 상위 디렉터리 주입 (CI 패키징용, 기본값: `build/generated/resources`) |
| `-PnativeTestHooks=true` | JNI 패닉/수명/경계 테스트용 Cargo `test-hooks` 활성화 (릴리스 빌드 금지) |
| `-Dmixer.native.enabled=false` | 전체 네이티브 경로 비활성화 및 Kotlin/lavadsp 강제 폴백 |
| `-Dmixer.native.{spatial,analysis,timescale}.enabled=false` | 개별 네이티브 모듈만 비활성화 |

라이브러리 관련 로그는 모두 `NativeLog`가 남기며 `mixer_native:`로 시작합니다.

| 레벨 | 내용 |
| --- | --- |
| INFO | 시작 시 플랫폼·ABI·SIMD 수준, 이어서 모듈별로 쓰는 구현(`native` 또는 `kotlin`)과 그 이유 |
| WARN | 라이브러리 로드 실패, 작업 실패, 잘못된 오디오 복구. 실행 중 경고는 대신 무엇을 쓰는지 알려 주며, 작업별로 1분에 한 번만 남기고 그사이 생략한 횟수를 함께 적습니다 |
| ERROR | 패닉으로 모든 길드의 네이티브 DSP가 꺼짐(Lavalink를 재시작할 때까지) |
| DEBUG | 스테이지 생성, 로드 실패 스택 트레이스, 네이티브 버퍼보다 긴 분석 |

```yaml
logging:
  level:
    io.github.mochilabs.mixer.NativeLog: DEBUG
```

벤치마크 태스크(선택 실행, 네이티브 비교 시 `-PbuildNative=true` 지정):

```bash
./gradlew spatialBenchmark -PbuildNative=true
./gradlew analysisBenchmark -PbuildNative=true
./gradlew timescaleBenchmark -PbuildNative=true
```

CI는 PR과 `main` 푸시에서만 돌고, PR에 새 커밋이 올라오면 실행 중이던 빌드를 취소합니다. PR이 없는 브랜치는 빌드하지 않습니다. 빌드 작업은 Rust 단위 테스트와 `./gradlew build -PbuildNative=true`를 실행합니다. `mixer-native/`를 바꾸면 `native.yml`이 리눅스(x86-64, ARM64)와 윈도우(x86-64) 라이브러리도 빌드합니다. NEON 코드는 x86에서 컴파일되지 않으므로 ARM 작업에서 Rust 테스트를 함께 돌립니다.

## 빌드 버전 및 API 스키마 관리

- **버전 결정 우선순위**: 환경 변수 `MIXER_VERSION` → Gradle 프로퍼티 `-Pversion` → 정확한 Git 태그(앞자리 `v` 제거) → `0.0.0-SNAPSHOT`
  ```bash
  ./gradlew build -Pversion=1.2.3
  ```
- `processResources` 단계에서 플러그인 디스크립터(`src/main/resources/lavalink-plugins/mixer-plugin.properties`)의 `@version@` 토큰이 실제 빌드 버전으로 치환되며, 런타임에서 `MixerVersion.version`이 이를 읽습니다.
- Maven 배포 아티팩트 ID는 `mixer-plugin`이며, 로컬 빌드 JAR 기본 이름은 `RootProject` 이름인 `lavalink_mixer`를 따릅니다.
- **프로토콜 변경 규칙**: REST 요청/응답 DTO 또는 WebSocket `{op: "mixer"}` 페이로드를 수정할 때는 **핸들러 DTO, 매핑 로직, `ProtocolController`, 단위/통합 테스트, [api/openapi.yaml](../api/openapi.yaml), [봇 연동 가이드](../examples/lavalink-client/README.ko.md)** 를 반드시 함께 갱신하세요. 폐기된 필드는 하위 호환 별칭으로 남기지 않고 현재 스키마에서 제거합니다.

---

## 관련 문서

- [아키텍처 레퍼런스](architecture.ko.md) ([English](architecture.md))
- [단일 패스 분석 파이프라인](analysis-pipeline.ko.md) ([English](analysis-pipeline.md))
- [BPM 추출 알고리즘 해설](bpm-extraction.ko.md) · [설계 근거](bpm-detector-design.md)
- [v2 봇 연동 가이드](../examples/lavalink-client/README.ko.md) ([English](../examples/lavalink-client/README.md))
