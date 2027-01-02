# 아키텍처 레퍼런스 (Architecture)

> English version: [architecture.md](architecture.md) · 단일 패스 분석 상세: [analysis-pipeline.ko.md](analysis-pipeline.ko.md)

이 문서는 `lavalink_mixer`의 런타임 경계, 스레드/락 소유권, PCM 믹싱 파이프라인, Protocol v2 제어 평면, 단일 오픈(single-open) 분석 엔진 및 Adaptive Automix 설계를 정리합니다. 코드 변경 없이 현재 구현된 계약과 불변식을 기준으로 서술합니다.

---

## 런타임 경계

`lavalink_mixer`는 Spring Boot 기반 Lavalink v4 서버 내부에서 `AudioFilterExtension`, REST `@RestController`, `PluginEventHandler`로 동작하는 플러그인입니다 (`plugin-api 4.2.2`, `Lavaplayer 2.2.6`, `lavadsp 0.7.8`, Kotlin `2.1.20`, JVM `17`).

| 경계 | 담당 클래스 | 역할 |
| --- | --- | --- |
| 필터 확장 | `MixerFilterExtension`, `MixerFilter` | 길드 메인 플레이어의 PCM 필터 체인에 믹싱 포인트 삽입 (`pluginFilters.mixer`) |
| 플러그인 코어 & 스케줄러 | `MixerPlugin`, `GuildMixer` | 길드별 믹서 수명주기 관리, ~50Hz 2차 디코더 펌프 및 ~10Hz 크로스페이드 폴링 |
| 길드 믹서 구성 요소 | `MixerSettings`, `SubDeck`, `CrossfadeEngine`, `OverlayController`, `FeederElection` | 런타임 설정, 2차 덱과 게인, 오버랩 크로스페이드와 핸드오프, 공지 큐와 오버레이, 피더 선출을 각각 담당. 모두 `GuildMixer`의 락을 공유 |
| HTTP / WebSocket 제어 평면 | `MixerRestHandler`, `MixerEvents`, `ProtocolController` | `/mixer/*` REST API 처리 및 `{op: "mixer"}` WebSocket 이벤트 송신 |
| 오프라인 분석 | `AnalysisCoordinator`, `TrackAnalysisService`, `AnalysisCaches`, `SiphonQueue` | 실시간 재생과 격리된 전용 디코더로 무음·음량·BPM·조성·전환 특성 추출 |

---

## 시스템 소유권과 스레드 모델

```mermaid
flowchart LR
    subgraph "Lavalink Voice / Main Player"
        MainDec["Main Track Decoder"] --> MF["MixerFilter.process()"]
        MF -->|"downstream"| OutBuf["AudioFrameBuffer -> Discord UDP"]
    end

    subgraph "MixerPlugin (~50Hz Loop + Analysis Pool)"
        Loop["mixer-loop (20ms tick)"] -->|"drain() ~50Hz / poll() ~10Hz"| GM["GuildMixer"]
        SubDec["Sub AudioPlayer"] -->|"SiphonFilter"| SQ["SiphonQueue"]
        OverlayDec["OverlaySlot Players"] -->|"SiphonFilter"| OSQ["Overlay SiphonQueues"]
        AnaExec["mixer-analysis Pool"] --> TAS["TrackAnalysisService"]
        TAS -->|"isolated decode"| AnaSub["Analysis AudioPlayer"]
    end

    SQ -->|"subGain + DSP"| MF
    OSQ -->|"ducking / overlay mix"| MF
    V2Q["mixer-v2-action (FIFO)"] -->|"player mutations outside locks"| MainDec
```

### 실행 컨텍스트

| 스레드 / 풀 | 주기 · 성격 | 책임 |
| --- | --- | --- |
| `mixer-loop` (`ScheduledExecutorService`) | 단일 데몬 스레드, `20ms` (~50Hz) | 모든 활성 `GuildMixer`의 `drain()` 호출(서브·오버레이 디코더 프레임 회수) 및 `tick % 5 == 0` (~10Hz)마다 `poll()` 실행 |
| `mixer-analysis` | `config.analysisThreads.coerceIn(1, 8)` 크기의 스레드 풀 | `TrackAnalysisService.analyze(...)` 및 프리분석/백필 오프라인 디코딩 수행 |
| `mixer-v2-action` (`ProtocolController.actionQueue`) | 단일 FIFO 스케줄러 | `override` (`STOP` / `PLAY_NOW`), `invalidate` 재요청, JIT 지연 트리거 등 순서 민감 작업을 Lavaplayer 콜백 락 밖에서 실행 |
| 오디오 보이스/전송 스레드 | 청크 단위 (~20ms) | `MixerFilter.process()`에서 게인 스냅샷을 전진시키고 메인/서브/오버레이 PCM을 합산 |

### 플레이어 변경 락 순서 (Lock Order Invariant)

- `GuildMixer`는 내부 상태 보호용 `lock`과 메인 플레이어 조작 직렬화용 `playerMutationLock`을 구분합니다.
- `CrossfadeEngine`, `OverlayController`, `AnalysisCoordinator`는 자체 락이 없습니다. 각자의 Host 인터페이스(`CrossfadeHost`, `OverlayHost`, `AnalysisHost`)로 `GuildMixer.lock`을 받아 쓰며, 이름이 `...Locked`로 끝나는 멤버는 어느 클래스에 있든 이 락을 잡은 상태에서 호출해야 합니다.
- **불변식**: `playerMutationLock`은 항상 외곽 락(outer lock)이며, **`lock`을 보유한 상태에서는 절대 `playerMutationLock`을 획득하지 않습니다.**
- `main.playTrack` / `main.stopTrack` 호출(핸드오프, `advanceNext`, `override`)은 반드시 `lock`을 해제한 뒤 `playerMutationLock` 안에서 실행합니다.
- Lavaplayer 이벤트 콜백(`onTrackStart`, `onTrackEnd`)은 Lavaplayer 내부 `trackSwitchLock`을 잡고 호출되므로, 상태 변경·후속 재생·복구 액션은 `actionQueue` 또는 별도 스레드로 오프로드해 교착 상태를 방지합니다.

### 재연결, 수명주기 및 중복 필터 중재

- WebSocket 세션 재개(resume) 중 동일 길드에 플레이어 2개가 잠시 공존할 수 있습니다.
- `MixerEvents.onNewPlayer()`는 `MixerPlugin.attach(player)`를 통해 플레이어를 연결하고, `MixerEvents.onDestroyPlayer()`는 `MixerPlugin.removeIfMain(guildId, player)`를 통해 `GuildMixer.lock` 아래에서 원자적으로 메인 플레이어 일치 여부를 확인한 뒤 파기·제거합니다. `attachMain` 실행 시점에 이미 파기된(`destroyed`) 믹서가 감지되면 `attach`는 해당 엔트리를 제거하고 새 믹서를 생성합니다.
- `GuildMixer.destroy()`는 `lock` 아래에서 `destroyed` 플래그를 설정합니다. 파기된 이후에는 2차/병렬 오버레이 생성, 오버랩 시작, `TrackAnalysisService`가 새 플레이어 생성을 거부하며, 진행 중이던 분석 스캔도 결과를 캐시하지 않고 즉시 중단됩니다. `MixerPlugin.destroy()`는 종료 플래그를 설정해 동시 `getOrCreate` 호출을 거부합니다.
- `MixerFilterExtension.build`는 믹서 인스턴스를 정적으로 캡처하지 않고 청크마다 `plugin.find(guildId)`로 조회하며, `MixerFilter.feederId` 기반 피더 중재로 단 하나의 체인만 믹서 상태를 전진시킵니다.

---

## 오디오 믹싱 파이프라인과 핸드오프

- **실시간 필터 체인 (`MixerFilter`)**:
  - `output = main * mainGain + sub * subGain` (+ 활성 `OverlaySlot` 합산) 후 `softLimit`으로 `[-1, 1]` 범위를 클리핑합니다.
  - idle 상태(`main=1, sub=0`, 오버레이 없음)에서는 입력 버퍼를 수정 없이 다운스트림으로 통과(passthrough)시킵니다.
  - 필터 내부 예외가 발생해도 스로틀된 경고를 남기고 원본 오디오를 다운스트림으로 전달하므로, 최악의 경우에도 무음 장애로 이어지지 않습니다.
- **공간음향 (`SpatialProcessor`, `SpatialRenderer`)**:
  - `spatial.enabled`이면 완성된 음악 믹스에 가상 서라운드·천장·초기 반사 음원(귀마다 도달 시간차와 머리 그림자 필터 적용)과 짧은 잔향을 더합니다. 직접음은 그대로 두고 180 Hz 위 성분만 가상 음원에 보냅니다.
  - 내장 렌더러는 지연이 추가되지 않으므로 재생 위치 계산에 영향이 없습니다. 상태는 `GuildMixer`가 소유해 핸드오프로 필터 체인이 바뀌어도 잔향이 이어집니다.
  - `MixerFilter`는 공지 음성을 따로 빼 두었다가 이 단계 뒤에 더하므로 공지는 원음과 채널 배치를 유지합니다. 강도 변경은 150 ms 램프로 적용하며, 꺼져 있으면 단계를 건너뛰어 출력이 비트 단위로 같습니다.
  - `HrtfLibrary`는 내장 프리셋과 서버 폴더의 WAV 목록에서만 이름을 찾고(경로로 해석하지 않음) 읽은 `HrirSet`을 길드끼리 공유합니다. REST는 길드 락을 잡기 전에 파일을 읽으며, 재생 중 교체하면 기존 렌더러가 페이드아웃한 뒤 새 렌더러가 들어옵니다.
  - `focus`, `vocal`, `wide`(`FocusPreset`)는 `FocusStage`가 렌더링합니다. 512샘플마다 1024포인트 FFT 한 번으로 3밴드 압축과 음색 곡선(`spatial.tone`을 끄면 생략), 대역별 2x2 행렬(가운데 유지, 옆 소리는 바깥으로, 공간음은 양옆으로)을 모두 처리합니다. 공간음은 ±110°에서 두 귀까지 실측한 경로(`sides.wav`)를 거치고 `SpatialRenderer`의 룸 효과를 조금 더합니다. 입력 음량을 천천히 따라가며, 마지막의 `LookAheadLimiter`는 큰 음량의 곡을 계속 누르는 대신 전체 음량을 낮춥니다.
  - 폴더의 WAV는 `HrirStage`가 렌더링합니다. `SurroundUpmixer`가 주파수 빈마다 5개 스피커로 나눈 뒤(합치면 다시 입력과 같음, 약 140 Hz 아래 저음은 제외, 4채널 응답은 생략) `PartitionedConvolver`가 512샘플 블록 overlap-save로 컨볼루션합니다. 서라운드 세트의 평균 음색 변화는 불러올 때 `ToneMatch`가 보정합니다.
  - 지연은 `FocusStage`가 1280샘플, `HrirStage`가 한 블록(업믹스 포함 시 두 블록)입니다. 지연이 일정하고 재생 위치 계산 밖에 있어 핸드오프에는 영향이 없고, 들리기 전에 미리 채워 두므로 켤 때 끊기지 않습니다.
- **핸드오프 브리지 (`HandoffBridge`)**:
  - 크로스페이드 핸드오프 시점에는 이미 믹싱이 끝난 프레임이 기존 메인 트랙의 `AudioFrameBuffer`에 남아 있습니다.
  - `startTrack`로 클론 트랙을 시작하면 원격 소스 재오픈·seek 동안 프레임 공백이 생길 수 있으므로, `HandoffBridge`가 `AudioFrameBufferFactory`를 래핑해 스레드 로컬 `PrefixBuilder`로 이미 믹싱된 프레임을 클론 버퍼 앞단에 주입하고 클론 시작 오프셋을 그 뒤로 맞춥니다.
- **템포 스트레칭 (`TempoStretcher`, `TempoEnvelope`)**:
  - `lavadsp` 기반 producer-side 타임 스트레칭을 사용하며, 디코드 선행(decode-ahead)에 의해 스케줄이 밀리지 않도록 출력 샘플 좌표계에서 `TempoEnvelope`을 진행합니다.
  - 기본 델리게이트는 `LinkedTimescaleFilter`입니다. lavadsp의 `TimescaleConverter`로 실제 채널 수의 SoundTouch 인스턴스 하나를 만들고 인터리브 PCM을 넣습니다. lavadsp의 `TimescalePcmAudioFilter`는 채널마다 모노 SoundTouch를 따로 돌려 WSOLA 접합 지점이 좌우로 달라지고, 스트레칭 중 스테레오 이미지가 흐트러집니다. `TimescaleConverter`의 부모 `NativeResourceHolder` 때문에 `native-loader`를 `compileOnly`로 선언합니다(런타임은 Lavalink가 제공).
  - 박자 맞춤 전환은 원곡 기준 세 구간으로 나뉩니다. 구간 1(`preLeadMs`)은 Deck B 큐 인출 전 믹스 창, 구간 2(`overlapMs`)는 `bStartMs`부터 `aEndMs`까지의 게인 페이드, 구간 3(`postTailMs`)은 핸드오프 꼬리입니다.
  - 복구 구간(`recoveryMs`)은 구간 3에 들어가므로 페이드를 줄이지 않습니다. 최소 현재 곡 기준 4박, 템포 변화 1%당 약 300ms입니다(`recoveryMsFor`). 전환 창이 좁으면 2박 페이드가 들어가도록 줄이되 500ms 또는 1%당 200ms 아래로는 줄이지 않습니다. 늦은 프리필은 레시피 타임라인을 압축하지 않고 아웃 박자 단위로 시작점을 앞으로 밀어 맞춥니다.

---

## Protocol v2 제어 평면

`MixerVersion.PROTOCOL_VERSION = 2` 제어 평면은 봇 클라이언트와 플러그인 사이의 큐 상태를 **Epoch**, **Idempotency-Key**, **명시적 상태 머신(`PlaybackState`)** 으로 동기화합니다.

| 항목 | 구현 상세 |
| --- | --- |
| 상태 머신 (`PlaybackState`) | `IDLE`, `PLAYING`, `ARMED`, `NO_NEXT` |
| 멱등성 & 에포크 게이트 (`EpochGate`) | 최근 64개 `Idempotency-Key` 지문을 `LinkedHashMap`에 유지 (`Duplicate` vs `PayloadMismatch` → HTTP 422); 구 에포크 거부(`Stale` → HTTP 409 `STALE_EPOCH`); `reset` 직후 `windowOpenGraceMs` 동안 `PreResetArrival` 반환(60초를 넘는 값은 60초로 제한). `arm`은 현재 재생 트랙을 기준으로 `outgoingEndPositionMs`를 검증하기 전에 `EpochGate.peek`으로 기등록 키를 먼저 확인하며, 활성 크로스페이드 중단을 위해 `lock`을 잠시 해제했다가 재진입할 때 제어 명령 시퀀스 번호를 재확인해 그사이 다른 제어 명령이 실행되었으면(멱등성 키는 기록된 채로 유지하고) HTTP 409 `SUPERSEDED`를 반환 |
| REST 엔드포인트 (`MixerRestHandler`) | `/mixer/info`, `/mixer/state`, `/mixer/analyze`, `/mixer/reset`, `/mixer/queue/{arm,invalidate,override}`, `PATCH /mixer/{guildId}`(crossfade·normalization·silenceSkip·key 부분 업데이트), `/mixer/announce`, `/mixer/announce/{queue,cancel}` |
| WebSocket 이벤트 (`{op: "mixer"}`) | `MixerNeedNextTrackEvent`, `MixerAdvancedEvent`, `MixerOverriddenEvent`, `overlapStart`, `overlapEnd`, `announceStart`, `announceEnd` |

---

## 오프라인 분석과 단일 오픈 보장

> 상세한 동작 흐름과 메모리 예산, 링 버퍼 슬라이싱 구조는 [단일 패스 분석 파이프라인](analysis-pipeline.ko.md)을 참고하세요.

무음 검출, 음량 정규화, BPM 검출, 조성 추정은 기본적으로 모두 비활성화되어 있습니다. 모든 분석은 라이브 서브 재생과 분리된 `TrackAnalysisService` 전용 디코더에서 수행되며, `TrackAnalysisService.analyze`는 한 번의 분석당 `sub.playTrack(clone)`를 **최대 1회만** 호출합니다.

### 하이브리드 단일 오픈 전략

| 실행 모드 | 선택 조건 | 동작 방식 |
| --- | --- | --- |
| 순차 스트리밍 단일 패스 (`runSequentialSinglePass`) | `normalization == true` OR 탐색 불가/길이 미상 스트림 OR (테일 분석 필요 AND `duration <= SEQUENTIAL_MAX_MS`(10분)) | `0 -> EOF`를 1회 순차 스트리밍하며 `LoudnessMeter`($O(1)$), `SilenceAnalyzer.LeadScanner`($O(1)$), `headFrames`, 스마트 재시도 캡처, `TailRingBuffer`를 동시에 공급 |
| 세션 내 Seek 단일 오픈 (`runSeekedSingleOpen`) | `duration > 10분`이면서 `normalization == false`인 탐색 가능 트랙, 또는 유한 길이 Key 단독 스캔 | 동일 `clone`을 1회만 연 상태에서 `seekAndCollect`로 필요한 앞/재시도/끝 창(window)으로 점프해 수집 |

- **안전한 In-Flight Seek 동기화**: `SiphonQueue`의 원자적 `seekEpoch` 카운터와 `SiphonFilter.seekPerformed` → `SiphonQueue.markSeekPerformed()` 연동을 통해 탐색 이전 잔류 PCM을 비운 뒤 새 위치의 프레임만 기록합니다.
- **길드 수명주기 통합**:
  - `mainListener.onTrackStart`는 기준 음량 스캔과 프리분석(`BPM`/`Key`/`Silence`)을 하나의 스캔으로 통합합니다.
  - `requestPreanalysis`는 `shouldWarmNormFor(track)` 조건(정규화 ON + 무음 또는 BPM ON + 탐색 가능 + `<= 10분`)에서 `AnalysisCaches.norm`까지 함께 채워 장전(`arm`) 시 추가 오픈을 없앱니다.
  - `backfillPlayingTrack`은 현재 재생 중인 트랙에 누락된 모든 항목(`norm`, `trim`, `bpm` tail, `key`)을 **단 1회** `analysisService.analyze` 호출로 일괄 보충합니다.
- **보수적 재시도 및 EOF 오차 허용**:
  - `AnalysisState`는 길드당 분석을 직렬화하고, 실제 실패 시 재시도를 `MAX_FAILURE_RETRIES = 1`, `FAILURE_RETRY_COOLDOWN_MS = 5_000L`로 제한합니다 (다른 트랙 점유로 밀린 정상 지연은 `DEFERRED_RETRY_THROTTLE_MS = 250L` 유지).
  - `TrackAnalysisService`는 `AudioEventAdapter`로 `FINISHED` / `LOAD_FAILED` / 예외를 추적하며, 정상 EOF가 컨테이너 메타데이터 길이와 `METADATA_EOF_DRIFT_MS`(`2000 ms`) 이내 차이일 때 `incomplete_window` 재시도를 유발하지 않습니다.
- **캐시 및 음량 정규화**:
  - `AnalysisCaches`는 트랙 `identifier`를 키로 하는 `BoundedCache(1000)` 6종(트림, 음량/임시 음량, BPM/그리드, 전환 특성, Key)을 유지합니다.
  - `NormalizationGain`은 K-가중 음량으로 선형 게인을 산출하며(기본 감쇠 전용), 첫 8초 임시 추정(`normProvisional`) 후 전체 트랙 LUFS가 확정되면 `NORM_RAMP_MS` 동안 부드럽게 램프합니다.

---

## 크로스페이드 모드와 오토믹스 축

`crossfadeMode`는 `simple`(`crossfadeCurve`를 따르는 시간 페이드, 레시피 없음) 또는 `automix`입니다. 대기 중인 다음 곡으로의 갭리스 전환은 모드가 아니라 항상 동작합니다. `planCrossfadeLocked`는 simple에서 기존 `TrimTransition` 구간을, automix에서 `planAutomixLocked`를 사용합니다.

1. 적응형 플래너(다음 곡이 없거나 탐색 불가이거나 분석된 앞부분 밖에서 시작하면 단순 구간)가 구간·템포 동기화·핸드오프·복귀 구간을 정합니다. 플래너 레시피는 `fadeSamples`(두 곡이 겹치는 페이드, 복귀 구간만큼 `totalSamples`보다 짧음)를 가집니다.
2. `DOWNBEAT_CUT`은 축을 넣을 여지가 없으므로 기존 레시피를 유지하고 `reportedAxes = fadeInCutOut / quickBassCut / none / none`만 보고합니다.
3. 그 외에는 `AutomixAxisSelector`가 자격을 통과한 볼륨 × EQ × 필터 × 이펙트 조합(최대 625개)에 점수를 매깁니다. 게이트는 구간 길이(`MID_GATE_MS` 2.5초, `LONG_GATE_MS` 3.5초), 동기화, 조성 충돌, 비트 신뢰도에 따르고, 축 간 금지 규칙이 컷 엔드 이펙트와 `overlap` 같은 조합을 제거합니다. 축별 반복 감점은 `TransitionMemory.historyAxes` 기준으로 그 축의 최선 대안과 점수 차가 0.15 이내일 때만 적용되며 동점은 시드로 결정적으로 정합니다.
4. `AxisSelectionCache`(길드 락 하에서만 접근)는 `(outgoing, incoming, advanceSeq)` 트랙 정체성별로 선택을 하나만 유지하고, 재사용 전에 현재 입력으로 게이트를 다시 검사하므로 폴링이 반복돼도 조합이 흔들리지 않습니다. `TransitionMemory.recordAxes`는 오버랩이 시작될 때 한 번만 실행됩니다.
5. `AutomixRecipeBuilder`가 축을 볼륨 램프, `EqBandRamp`, 로그 주파수 `FilterCutoff` 스윕, `EffectSend` 램프, 컷 엔드 이펙트용 `DryCut`, `CutIn` 게이트로 바꿉니다. 수치는 모두 이 파일에 있습니다.

`axes != null`인 레시피는 `MixerFilter`에서 오토믹스 분기를 타고, 축이 없는 레시피는 기존 경로를 그대로 탑니다(`SimpleModeGoldenTest`가 출력을 고정). 필터마다 하나씩 미리 할당된 `AutomixChainProcessor`가 청크마다 필터 스윕, EQ(200 Hz LR4 2밴드 또는 250 Hz / 2.5 kHz `Crossover3BandLR4`), 정규화 뒤·페이더 앞의 이펙트 센드, 페이더와 10 ms 드라이 컷·컷 인 게이트(샘플 단위), 마지막으로 웻 신호를 처리합니다. 청크를 1024샘플 구간으로 나눠 오디오 스레드에서 버퍼가 늘어나지 않습니다.

`TransitionEffectBus`는 `IDLE`, `ACTIVE`, `DRAINING`, 30 ms `RELEASING` 상태를 거칩니다. 레시피에 이펙트가 있으면 시작하고, 레시피 샘플이 `fadeSamples`를 지나면(그 뒤 센드는 0) 꼬리를 흘려보내며, 꼬리 상한(리버브 1.2초, 테이프 스톱 30 ms 페이드, 에코 `min(8.7 × 지연, 4초)`; 리버브와 에코는 마지막 0.5초 선형 릴리스)에서 끝납니다. 제어 쪽은 OR로 합쳐지는 명령 비트(`requestRelease`, `setOwner`, `requestReset`)로만 통신하므로 명령이 몰려도 하나도 사라지지 않습니다. 핸드오프는 `setOwner(clone)`을 호출하며, 메인 트랙이 이전 곡이거나 그 클론인 동안 꼬리가 유지되고 다른 곡이 재생되거나 정지·시크·중단·파괴되면 릴리스됩니다.

## Adaptive Automix 엔진

`AdaptiveTransitionPlanner`는 양쪽 트랙의 `ExtendedBeatGrid`(다운비트·프레이즈 신뢰도 포함)와 `TransitionFeatures`를 입력받아 선언적 `TransitionRecipe`를 생성하고 위상 스냅된 `CrossfadePlan`을 도출합니다.

```mermaid
flowchart TD
    In["Outgoing Tail Grid + Incoming Head Grid + Features"] --> L0{"Both grids >= minConfidence?"}
    L0 -->|"Stretch needed + rhythm stability < 0.35"| Plain["ABSOLUTE_FALLBACK (unstable_rhythm)"]
    L0 -->|"Sync domain (log2 diff <= margin)"| Sync["PHRASE_MATCHED_BASS_SWAP -> SHORT_BASS_SWAP -> BEATMATCHED_BLEND"]
    L0 -->|"Async domain (log2 diff > margin)"| Async["DOWNBEAT_CUT (confident + energetic) or ABSOLUTE_FALLBACK"]
    L0 -->|"Missing / weak grid"| L1{"Valid envelope features?"}
    L1 -->|"Yes"| Sweep["Level 1: DEGRADED_FILTER_SWEEP (20Hz -> 3000Hz HPF)"]
    L1 -->|"No"| Fallback["Level 2: ABSOLUTE_FALLBACK (일반 크로스페이드)"]
```

- **실시간 무할당 DSP (`MixerFilter`)**:
  - `CrossoverLR4`: 200Hz 4차 Linkwitz-Riley 크로스오버(총 16 biquad)를 송출·수신 양쪽에 동일 적용해 그룹 딜레이 불일치를 없애고 15ms 스무딩 램프로 베이스 스왑을 수행합니다. 전환 활성 시 직전 100ms 메인 PCM으로 프리롤하여 시작 틱을 안정화합니다.
  - `PcmBiquadFilter`: 열화 전환 시 송출 스트림에 20Hz → 3000Hz 하이패스 스윕을 적용합니다.
  - `RecentPcmBuffer`: 크로스오버 프리롤용으로 최근 메인 PCM 100ms를 담는 스테레오 링 버퍼입니다(탐색 시 초기화).
  - Echo Out은 음량이 갑자기 커졌다 줄어드는 문제로 제거했으며, 템포 차이가 큰 전환은 원래 템포의 일반 크로스페이드(`tempo_diff_exceeded`)로 처리합니다.
- **페이드 커브**: 플래너는 이퀄 파워 페이드 램프를 만들고, `GuildMixer`가 이를 길드의 `crossfadeCurve`로 바꿉니다(`TransitionRecipe.withFadeCurve`). 커브는 `CrossfadePlan.curve`에도 복사되어 레시피가 없는 경로(`CrossfadeEngine.applyFadeGains`)에서 사용됩니다. 커브는 계획 시점에 고정되므로 REST 변경이 진행 중인 페이드를 바꾸지 않습니다. 필터 스윕 램프는 선형을 유지합니다.
- **전환 다양성 (`TransitionMemory`)**: 최근 길드 내 전환 전략 이력에 곱셈 페널티를 적용하고, 점수 차가 근소(`rank` 보너스 `< 0.10`, 명확한 우위 `>= 0.15` 미달)할 때 트랙 쌍 시드로 기계적 반복을 줄입니다.
- **오버레이 (`OverlaySlot`)**: `sequential` 또는 최대 `maxParallelOverlays`개까지 `parallel` 공존 TTS/효과음 재생을 지원하며 좌/우/양쪽 채널 라우팅과 메인 음악 덕킹(`duckLevel`)을 적용합니다. 덕킹 값은 공지마다 다를 수 있으며, 공지 재생 중에 곡이 시작되거나 크로스페이드 핸드오프가 끝나면 설정 기본값이 아니라 마지막으로 시작한 공지의 값을 유지합니다(`SubDeck.duck`). 크로스페이드 중에는 두 곡의 페이드 게인과 이펙트 잔향에 이 값을 곱하므로, 병렬 공지 중에도 덕킹이 풀리지 않습니다. 순차 공지는 크로스페이드가 준비 중이거나 진행 중일 때, 그리고 핸드오프 뒤 덱을 멈추고 초기화하는 동안 기다립니다. 2차 리스너는 오버레이 자신의 트랙이 끝났을 때만 오버레이를 종료하며, 정리 작업은 2차 플레이어가 정리 대상 트랙을 아직 재생 중일 때만 멈춥니다.

---

## 네이티브 DSP 경계 (`mixer-native`)

연산 밀도가 높은 블록 DSP와 오프라인 분석은 단일 Rust 크레이트 `mixer-native/` (`cdylib` + `rlib`, `panic = "unwind"`)로 선택적 가속합니다. `MixerNativeLoader`는 `dev.arbjerg:native-loader:0.0.1`(프로덕션 `compileOnly`)로 플랫폼 감지와 JAR 리소스 조회(`natives/linux-x86-64/libmixer_native.so`, `natives/linux-aarch64/libmixer_native.so`, `natives/win-x86-64/mixer_native.dll`)만 수행한 뒤, 바이너리를 추출하고 플러그인 클래스로더에서 직접 `System.load`를 호출합니다(`NativeLibLoader.load()`를 직접 호출하면 Lavalink 부모 클래스로더에 바인딩되어 플러그인의 `NativeBridge`에서 `UnsatisfiedLinkError`가 발생합니다). 릴리스에는 macOS 바이너리가 없어 macOS에서는 Kotlin/lavadsp로 폴백하며, 로컬 `-PbuildNative=true` 빌드는 그대로 됩니다.

- **수명 및 안전성**: `MixerNativeLoader`가 `ABI_VERSION`·기능 비트(`spatial`/`analysis`/`timescale`)·`-Dmixer.native.*` 및 기동 시 `MixerConfig` 플래그를 검증하고 상태를 `GET /mixer/info`에 노출합니다. 공통 `NativeBridge`와 도메인 브리지(`NativeSpatialBridge`, `NativeAnalysisBridge`, `NativeTimescaleBridge`)는 비-`internal` `@JvmStatic external` 메서드와 재사용 `DirectFloatBuffer`(`GetDirectBufferAddress` 제로카피, Rust 측 경계·정렬 검증)를 사용합니다. `NativeHandle`은 `AtomicLong` 포인터와 `AtomicInteger`(`CLOSED` 비트 + `inFlight` 카운트)로 오디오 스레드 무락 환경에서 double-free와 use-after-free를 동시에 방지합니다. 이 카운트는 동시 호출을 직렬화하지 않으므로, Rust가 상태를 가진 핸들마다 별도 플래그를 두고 동시에 들어온 두 번째 호출에 `BUSY`를 반환합니다. 모든 Rust 엔트리는 `catch_unwind`로 패닉을 차단하고 음수 `NativeError` 코드를 반환하며, `NativeError.describe`가 로그에 패닉 메시지를 덧붙입니다.
- **이관 모듈 및 자동 폴백**:
  - **공간음향**: `NativeFocusStage`·`NativeHrirStage`가 `SpatialProcessor` 아래 `SpatialStage`를 구현하며 150ms 램프와 안전한 지연 퇴역 큐를 Kotlin에 유지합니다. `GuildMixer.destroyWhen()`은 락 해제 후 `spatial.close()`를 호출하며, 오류 시 Kotlin 스테이지로 폴백합니다. NaN·무한대 입력 샘플은 무음으로 처리하고, 그래도 유한하지 않은 블록이 나오면 네이티브 스테이지를 초기화합니다.
  - **오프라인 분석**: `BpmDetector`(단일 패스 통합), `KeyDetector`, `TransitionFeatureAnalyzer`(32초 스테레오 상한 다이렉트 버퍼 풀), 스트리밍 `LoudnessMeter`(`runSequentialSinglePass`의 `finally`에서 해제)를 가속하며 버퍼 초과·오류 시 Kotlin으로 폴백합니다. 스트리밍으로 동작하는 `LoudnessMeter`는 예외로, 시작한 뒤 오류가 나면 해당 스캔의 라우드니스 값이 나오지 않습니다.
  - **타임스트레처**: `NativeTimescaleFilter`가 멀티채널 SIMD WSOLA로 청크별 정확한 `sourceMilliSamples`를 `SiphonFilter.processExact(...)`에 전달해 `pendingRates`를 우회합니다. WSOLA는 뒤로 접합해 소스를 다시 재생할 수 있으므로 이 진행량은 부호가 있으며 음수일 수 있습니다. 홉 경계(48kHz에서 256샘플)에서는 정확하고 홉 안에서는 보간한 값입니다. 초기화 실패 시 `LinkedTimescaleFilter`(SoundTouch), 스트리밍 중 오류 시 기존 `SiphonQueue` 스팬을 보존한 채 무변조 패스스루로 2단 폴백합니다.
