# Automix tuning harnesses

[한국어](README.ko.md)

Throwaway test code used while building the remaining automix modes. Gradle does not compile this directory.
To run one, copy the file into `src/test/kotlin/io/github/mochilabs/mixer/`, run the test, then **delete it**.
Each harness fails without its environment variables, so a leftover copy breaks `./gradlew build`.

```bash
H=tools/automix-harness; T=src/test/kotlin/io/github/mochilabs/mixer
```

## TmpFreqTest: how often each mode is picked

Feeds 4,000 random input pairs to `AutomixAxisSelector` and prints, per mode, the share of picks (chosen%) and
the share of inputs where it passed the gates and the ban list (eligible%, from a 500-pair sample). The history
(`AxisHistory`) is carried from pick to pick, so repeat penalties apply. Use it to tell whether a rare mode is
blocked by a gate or loses on score.

- Input spread: 70 to 179 BPM on each side, 25% low beat confidence (0.2), RMS 0.05 to 0.35, random keys,
  a one-in-three chance of `hardEnd`, 3/5/8 s windows, five base strategies (three synced, two not) equally.
- Output: the path in `FREQ_OUT` (default `/tmp/freq.txt`).

```bash
cp $H/TmpFreqTest.kt $T/ && FREQ_OUT=/tmp/freq.txt ./gradlew test --tests '*TmpFreqTest' -q; rm $T/TmpFreqTest.kt; cat /tmp/freq.txt
```

## TmpDemoRenderTest: offline render of the transition

Plays two local WAV files through real Lavaplayer players and a `GuildMixer`, and writes the transition (the last
40 s of track A plus 12 s after the handoff) as raw PCM (s16le, 48 kHz, stereo). It waits up to 240 s for the
analysis caches to fill before rendering.

- `MIX_DIR`: base directory. Each pair is `$MIX_DIR/<pair>/a.wav` and `b.wav`.
- `MIX_OUTDIR`: output subdirectory under `MIX_DIR` (create it first).
- `MIX_JOBS`: `outName,pair,volume,eq,filter,effect;...` with wire names. The axes are forced through
  `GuildMixer.forcedAxesForTest`.
- `MIX_AUTO`: when set, the selector picks the axes instead (the axis fields are ignored but must be present).
  The `LOG ... axes=` lines show what it picked.

```bash
D=/path/to/work; mkdir -p $D/out
cp $H/TmpDemoRenderTest.kt $T/ && \
  MIX_DIR=$D MIX_OUTDIR=out MIX_JOBS="noise,pair1,smoothCrossfade,bassFadeOut,noiseOutEnd,none;echo,pair1,smoothCrossfade,centerBassSwap,none,echoHalfOutEnd" \
  timeout 560 ./gradlew test --tests 'io.github.mochilabs.mixer.TmpDemoRenderTest' -i > $D/demo.log 2>&1
rm -f $T/TmpDemoRenderTest.kt
grep -E "^\s*(LOG|RENDERED|WAITED)|BUILD|^e: " $D/demo.log
```

Prefix `MIX_AUTO=1` to render the selector's own choice. To run a pair in reverse, make a directory of symbolic
links with `a.wav` and `b.wav` swapped.

## TmpRealMixTest: one full automatic mix

Plays all of track A into track B with no forced axes and writes the whole output to `$MIX_OUT.pcm`. It prints
the handoff time and the rendered length.

```bash
cp $H/TmpRealMixTest.kt $T/ && MIX_A=$D/pair1/a.wav MIX_B=$D/pair1/b.wav MIX_OUT=$D/mix.wav \
  timeout 590 ./gradlew test --tests 'io.github.mochilabs.mixer.TmpRealMixTest' -i > $D/run.log 2>&1
rm -f $T/TmpRealMixTest.kt
grep -E "^ +(WAITED|HANDOFF|RENDERED|LOG |ANALYZE)|BUILD|FAILED| e: " $D/run.log
```

## PCM to mp3

```bash
ffmpeg -y -loglevel error -f s16le -ar 48000 -ac 2 -i in.pcm -codec:a libmp3lame -q:a 2 out.mp3
```

## Notes

- Playback runs in real time, so one job takes from tens of seconds to a few minutes. Keep the `timeout`.
- A local render does not prove playback through a live Discord voice connection.
- The analysis caches are process-wide, so a file used by several jobs is analyzed once and reused.
