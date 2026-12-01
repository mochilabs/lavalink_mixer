# 오토믹스 검증용 임시 하네스

[English](README.md)

자동 믹스 모드(21종) 작업 중에 쓴 임시 테스트 코드입니다. Gradle은 이 디렉터리를 컴파일하지 않습니다.
실행하려면 파일을 `src/test/kotlin/io/github/mochilabs/mixer/`에 복사하고, 테스트를 돌린 뒤 **반드시 지우세요**.
환경 변수가 없으면 테스트가 실패하므로, 남아 있으면 `./gradlew build`가 깨집니다.

```bash
H=tools/automix-harness; T=src/test/kotlin/io/github/mochilabs/mixer
```

## TmpFreqTest: 모드별 선택 빈도

`AutomixAxisSelector`에 무작위 입력 4000쌍을 넣고 모드별 선택률(chosen%)과, 게이트·금지 목록을 통과해
고를 수는 있었던 비율(eligible%, 500쌍 표본)을 출력합니다. 이력(`AxisHistory`)도 이어서 넘기므로 반복 패널티가 반영됩니다.
점수를 손볼 때 "게이트가 막는지, 점수에서 지는지"를 가르는 용도입니다.

- 입력 분포: BPM 70~179(양쪽 독립), 확신도 25% 낮음(0.2), RMS 0.05~0.35, 키 무작위, 1/3 확률로 `hardEnd`,
  창 3/5/8초, 기본 전략 5종(동기 3종 + 비동기 2종) 균등.
- 출력: `FREQ_OUT` 경로(기본 `/tmp/freq.txt`).

```bash
cp $H/TmpFreqTest.kt $T/ && FREQ_OUT=/tmp/freq.txt ./gradlew test --tests '*TmpFreqTest' -q; rm $T/TmpFreqTest.kt; cat /tmp/freq.txt
```

## TmpDemoRenderTest: 전환 구간 데모 렌더(오프라인)

로컬 WAV 두 곡을 실제 Lavaplayer 플레이어와 `GuildMixer`로 재생해 전환 구간(곡 A 끝 40초 + 핸드오프 후 12초)을
raw PCM(s16le, 48kHz, 스테레오)으로 저장합니다. 분석 캐시가 다 찰 때까지 기다린 뒤 렌더합니다(최대 240초).

- `MIX_DIR`: 기준 디렉터리. 쌍마다 `$MIX_DIR/<쌍>/a.wav`, `b.wav`.
- `MIX_OUTDIR`: `MIX_DIR` 아래 출력 하위 디렉터리(미리 만들어 둘 것).
- `MIX_JOBS`: `출력이름,쌍,volume,eq,filter,effect;...` (wire 이름). 축은 `GuildMixer.forcedAxesForTest`로 강제됩니다.
- `MIX_AUTO`: 설정하면 강제하지 않고 선택기가 고른 축으로 렌더합니다(축 칸은 무시되지만 형식상 채워야 함).
  로그의 `LOG ... axes=` 줄에서 실제로 고른 축을 확인합니다.

```bash
D=/path/to/work; mkdir -p $D/out
cp $H/TmpDemoRenderTest.kt $T/ && \
  MIX_DIR=$D MIX_OUTDIR=out MIX_JOBS="noise,pair1,smoothCrossfade,bassFadeOut,noiseOutEnd,none;echo,pair1,smoothCrossfade,centerBassSwap,none,echoHalfOutEnd" \
  timeout 560 ./gradlew test --tests 'io.github.mochilabs.mixer.TmpDemoRenderTest' -i > $D/demo.log 2>&1
rm -f $T/TmpDemoRenderTest.kt
grep -E "^\s*(LOG|RENDERED|WAITED)|BUILD|^e: " $D/demo.log
```

자동 선택으로 렌더할 때는 앞에 `MIX_AUTO=1`을 붙입니다. 같은 쌍을 거꾸로 돌리려면 `a.wav`/`b.wav`를 바꾼 심볼릭 링크 디렉터리를 만듭니다.

## TmpRealMixTest: 곡 하나를 처음부터 끝까지 실제 자동 믹스

축 강제 없이 곡 A 전체 → B를 재생해 출력 전체를 `$MIX_OUT.pcm`으로 저장합니다. 핸드오프 시점과 렌더 길이를 출력합니다.

```bash
cp $H/TmpRealMixTest.kt $T/ && MIX_A=$D/pair1/a.wav MIX_B=$D/pair1/b.wav MIX_OUT=$D/mix.wav \
  timeout 590 ./gradlew test --tests 'io.github.mochilabs.mixer.TmpRealMixTest' -i > $D/run.log 2>&1
rm -f $T/TmpRealMixTest.kt
grep -E "^ +(WAITED|HANDOFF|RENDERED|LOG |ANALYZE)|BUILD|FAILED| e: " $D/run.log
```

## PCM → mp3

```bash
ffmpeg -y -loglevel error -f s16le -ar 48000 -ac 2 -i in.pcm -codec:a libmp3lame -q:a 2 out.mp3
```

## 주의

- 실시간으로 재생하므로 한 건에 수십 초에서 몇 분이 걸립니다. `timeout`을 걸어 두세요.
- 로컬 렌더는 실제 Discord 음성 연결을 통한 재생을 증명하지 않습니다.
- 분석 캐시는 프로세스 전역이라, 같은 파일을 여러 잡에서 쓰면 두 번째부터는 캐시를 재사용합니다.
