# Rust 네이티브 DSP / 분석 포팅 계획

작성일: 2027-01-02  
상태: 구현 완료 (Phase 0–3, Gate 3→Release PASS)

## 1. 목표 및 원칙

JVM(Kotlin) 위에서 동작하는 `lavalink_mixer`의 **연산 밀도가 높은 블록 단위 DSP 및 오프라인 분석 모듈**만 단일 Rust 크레이트(`mixer-native`)로 이관하여 CPU 사용량, GC/JIT 지터, 타임스트레칭 정밀도를 개선한다.

### Kotlin에 유지할 영역
- `GuildMixer`, `CrossfadeEngine`, `OverlayController`, `ProtocolController`, `EpochGate`, `HandoffBridge` 등 상태 머신·락·Lavaplayer/Lavalink JVM API 결합 계층
- `GainRamp`, `softLimit`, `SiphonQueue`, 단순 `PcmBiquadFilter`/`CrossoverLR4` 같은 경량 실시간 필터 (20ms 청크마다 JNI 경계를 넘는 비용이 HotSpot JIT 대비 이득을 상쇄)

### Rust로 이관할 원칙
1. **단일 크레이트(`mixer-native`, `cdylib`)**로 관리한다.
2. **블록 단위 호출 + `DirectByteBuffer` 제로카피**로 FFI 경계 비용을 최소화한다.
3. **안전한 자동 폴백**: 네이티브 라이브러리 로드 실패나 지원하지 않는 아키텍처에서는 기존 Kotlin 구현으로 그대로 동작한다.
4. **수치 동치성 우선**: 각 Phase는 Kotlin 기준 출력과 비교하는 테스트를 먼저 통과시킨 뒤 기본 경로로 전환한다.

---

## 2. 아키텍처 및 JNI/FFI 경계

- **빌드/타겟**: JVM 17 타겟 JNI (Project Panama FFM 대신 현 빌드 `sourceCompatibility = 17`과 호환되는 JNI 채택)
- **네이티브 패키징**: 기존 `dev.arbjerg:native-loader:0.0.1` 의존성을 활용해 JAR 내부 리소스로 바이너리를 포함
  - 지원 대상: `linux-x86_64`, `linux-aarch64`, `macos-arm64`, `windows-x86_64`
- **메모리/수명 관리**:
  - Rust 측 프로세서 인스턴스는 불투명 포인터 핸들(`jlong`)로 반환
  - Kotlin 래퍼는 `AutoCloseable`을 구현하고 `AtomicLong` CAS로 `0L` 전환 후 1회만 `destroy` 호출 (double-free 방지)
  - 오디오 스레드에서는 `DirectByteBuffer`의 `GetDirectBufferAddress`로 직접 float PCM을 읽고 쓰며, 힙 할당 및 복사를 금지한다.
- **오류 처리**:
  - Rust 측에서 `std::panic::catch_unwind`로 모든 FFI 엔트리포인트를 감싸 JVM 크래시를 방지
  - 예외/패닉 시 오류 코드를 반환하고, Kotlin 래퍼는 해당 인스턴스를 Kotlin 폴백으로 전환 + 경고 로그(쓰로틀) 기록

```text
mixer-native/
├── Cargo.toml
├── src/
│   ├── lib.rs              # JNI exports, panic guard, handle registry
│   ├── fft.rs              # realfft 래퍼 (RealFft / PairFft 대체)
│   ├── spatial/            # Phase 1: PartitionedConvolver, FocusStage, HrirStage
│   ├── analysis/           # Phase 2: BpmDetector, SpectralFlux, KeyDetector, NormalizationGain
│   └── timescale/          # Phase 3: 멀티채널 SIMD WSOLA / 타임스트레처
```

---

## 3. 단계별 로드맵 및 기대 효과

| 단계 | 대상 모듈 | 주요 크레이트/기법 | 기대 성능/품질 향상 | 비고 |
| --- | --- | --- | --- | --- |
| **Phase 1 (최우선)** | `PartitionedConvolver`, `FocusStage`, `HrirStage`, `RealFft` | `realfft`, SIMD FMA (`std::arch` 또는 `wide`) | 실시간 오디오 스레드 CPU **3~8배 절감**, GC/JIT 지터 제거. 공간음향 활성 길드 100개 기준 CPU ~2~3코어 → **~0.3~0.6코어** 수준 | `SpatialProcessor.process` 1회당 JNI 1회 호출 (~1~2µs 오버헤드) |
| **Phase 2** | `BpmDetector`, `SpectralFlux`, `KeyDetector`, `NormalizationGain` | 배치 PCM 입력, `realfft`, SIMD 루프 | 순수 분석 연산 **3~5배 단축**, 분석 시 힙/GC 스파이크 대폭 감소. 로컬 트랙 3~5배 / 원격 트랙(네트워크·디코딩 병목 포함) **1.2~1.5배** 체감 | 동시 분석 길드 수가 많은 서버에서 CPU 스파이크 완화 효과가 큼 |
| **Phase 3** | `LinkedTimescaleFilter` (SoundTouch 대체) | 자체 멀티채널 SIMD WSOLA 또는 RubberBand/Phase Vocoder 래핑 | 트랜지언트 번짐 감소 + 정확한 `outputSample -> sourceSample` 매핑 반환으로 핸드오프 이음새 오차 **40~80ms → <1ms** | 구현 및 청감 튜닝 난이도가 가장 높음 |

### Phase 1 세부 범위 (`SpatialProcessor`)
- `SpatialStage` 인터페이스 뒤에 `NativeFocusStage` / `NativeHrirStage` 구현체 추가
- `FocusStage`: 1024-pt STFT/ISTFT(`PairFft`), 3밴드 컴프레션, 2×2 스티어링 매트릭스, `sides.wav` 파티션드 컨볼루션, 리미터까지 **단일 네이티브 스테이트**로 통합
- `HrirStage`: 5채널 서라운드 업믹서 + `PartitionedConvolver` 복소수 MAC(`5ch × 2ear × N partitions × 513 bins`) 전체를 Rust로 이관
- `SpatialProcessor`의 150ms 레벨 램프와 트랙 전환/폴백 제어는 Kotlin에 유지

### Phase 2 세부 범위 (오프라인 분석)
- `TrackAnalysisService`가 이미 캡처한 30초~전체 PCM 버퍼를 1회 JNI 호출로 전달
- 반환값은 소형 구조체(float/long 배열)로만 받아 JNI 역호출(callback) 제거
- `BpmDetector`의 자기상관/온셋 WLS, `KeyDetector`의 크로마/프로파일 상관, `NormalizationGain`의 K-weighting biquad + 게이팅 블록 계산을 이관

### Phase 3 세부 범위 (타임스트레처)
- `TempoStretcher`가 기존 `SiphonQueue`에 기록하는 `sourceSpeed` 적분(근사치) 대신, 네이티브 스트레처가 **방출 청크별 실제 소비한 소스 샘플 수(fractional source samples)**를 직접 반환
- `LinkedTimescaleFilter`의 채널 링크(스테레오 동일 스플라이스 오프셋) 불변식 유지
- 네이티브 실패 시 기존 `lavadsp` `TimescaleConverter` → 무변조 패스스루 2단 폴백 유지

---

## 4. 검증 및 벤치마크 계획

1. **수치 동치성 테스트 (Kotlin vs Rust)**
   - Phase 1: 동일 임펄스/화이트노이즈/실음원 10초 입력 대비 출력 RMS 오차 `< -80 dBFS`, 스펙트럼 피크 오차 `< 0.05 dB`
   - Phase 2: 동일 테스트 WAV 세트(`BpmCalibration`, `KeyDetectorTest`, `NormalizationGainTest`) 대비 BPM 오차 `<= 0.1 BPM`, LUFS 오차 `<= 0.05 LU`, 키 일치율 100%
   - Phase 3: 위상 정렬된 클릭 트랙 스트레치 후 스테레오 좌/우 지연 0 샘플, 보고된 `sourceSamples` vs 실측 위치 오차 `< 1ms`

2. **성능 벤치마크 기준선**
   - 각 Phase 착수 전 Kotlin 기준 처리 시간(p50/p99, ns/chunk 및 alloc bytes/chunk)을 JMH 또는 전용 벤치마크 태스크로 측정
   - `FocusStage` / `HrirStage`는 1, 10, 50, 100 길드 동시 시뮬레이션에서 실시간 예산(20ms/chunk) 대비 CPU 점유율 비교

3. **안정성 / 메모리 테스트**
   - `create -> process -> destroy` 수천 회 반복 후 RSS 누수 없음 확인
   - 멀티스레드 동시 생성/해제 및 `close()` 중복 호출 시 크래시 없음 확인
   - 라이브러리 강제 로드 실패 시 Kotlin 폴백으로 모든 기존 `./gradlew test` 통과 확인

4. **CI 크로스 빌드**
   - GitHub Actions 매트릭스로 4개 타겟(`.so`/`.dylib`/`.dll`) 빌드 후 Gradle 리소스 디렉터리(`src/main/resources/natives/...`)에 패키징
   - 릴리스 JAR에는 Rust 없는 개발 환경에서도 `./gradlew build`가 깨지지 않도록 사전 빌드 아티팩트 포함 또는 opt-in Gradle 태스크로 분리

---

## 5. 구현 완료 요약 (실제 산출물 및 실측 결과)

### 실제 패키징 경로 (`dev.arbjerg:native-loader:0.0.1` 규약)
설계 초안의 `linux-x86_64`/`macos-arm64` 대신 실제 `native-loader:0.0.1`이 탐색하는 경로에 맞춰 `build/generated/resources/natives/`(CI: `.github/workflows/native.yml`)로 패키징했다.
- `natives/linux-x86-64/libmixer_native.so` (`ubuntu-22.04`, `x86_64-unknown-linux-gnu`)
- `natives/linux-aarch64/libmixer_native.so` (`ubuntu-22.04`, `aarch64-unknown-linux-gnu`)
- `natives/darwin/libmixer_native.dylib` (`macos-14`, `aarch64-apple-darwin` + `x86_64-apple-darwin` `lipo` universal)
- `natives/win-x86-64/mixer_native.dll` (`windows-latest`, `x86_64-pc-windows-msvc`, `+crt-static`)

### 검증 및 실측 벤치마크 요약
| 단계 | 수치 동치성 / 정확도 | 실측 성능 (x86_64, JDK 17) |
| --- | --- | --- |
| **Phase 0 (공통 인프라)** | `NativeHandle` 10k·동시성 UAF/double-free 0, JNI `test-hooks` 패닉/경계/정렬 차단, JAR SHA-256 일치, 강제 폴백(`-Dmixer.native.enabled=false`) 및 `SimpleModeGoldenTest` 통과 | `cargo test`: **16/16**, `./gradlew cleanTest build -PbuildNative=true`: **80 suites / 545 tests PASS** (1 skipped: `test-hooks` 전용) |
| **Phase 1 (Spatial DSP)** | `SpatialParityTest`: 전 프리셋/`tone`/4·10·14ch HRIR/엣지 청크/전환 램프 RMS 오차 `< -80 dBFS`, 스펙트럼 피크 `< 0.05 dB` | `FocusStage(tone=true)` 1길드 `p50` `274 µs → 134 µs` (**2.04x**, 0 B), 100길드 `1.536 → 0.831 cores` (**1.85x**); `HrirStage(5ch,48p)` 1길드 `849 µs → 139 µs` (**6.12x**, 0 B), 100길드 `4.411 → 1.046 cores` (**4.22x**) |
| **Phase 2 (Analysis)** | `AnalysisParityTest`: `<= 0.1 BPM`, `phaseMs <= 2ms`, `confidence <= 1e-4`, Key 100% 일치, LUFS `<= 0.05 LU` (8s provisional + 10분 스트림), `>32s` 버퍼 폴백 | `BPM 30s unified` `237.40 ms → 41.69 ms` (**5.69x**), `LoudnessMeter 10분` `455.13 ms → 221.28 ms` (**2.06x**), `Key 30s` `18.17 → 18.64 ms` (**0.97x**), `Features 30s` `23.02 → 22.21 ms` (**1.04x**) |
| **Phase 3 (Timescale)** | 클릭 트랙 `0.88x..1.12x` + `TempoEnvelope`: L/R 스큐 **0 샘플**, 보고 `sourceMilliSamples` vs 실측 `< 1ms` (`< 48` 샘플), 피치 `<= ±0.5 Hz`, `maxJump < 0.05f`, 2단 폴백 통과 | `timescaleBenchmark` (960샘플): SoundTouch `p50=13.7 µs` (`0.07%` of 20ms, 0 B) vs Rust WSOLA `p50=107.1 µs` (`0.54%` of 20ms, 0 B, 5.33ms 홉 합동 NCC + 정확한 청크별 소스 커서 추적 포함) |

> 참고: 실제 Discord 음성 연결 및 원격 4타겟 CI 매트릭스 실행은 로컬 단위/통합 검증 범위에 포함되지 않는다.
