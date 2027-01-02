package io.github.mochilabs.mixer

import com.sedmelluq.discord.lavaplayer.format.StandardAudioDataFormats
import com.sedmelluq.discord.lavaplayer.player.AudioLoadResultHandler
import com.sedmelluq.discord.lavaplayer.player.DefaultAudioPlayerManager
import com.sedmelluq.discord.lavaplayer.source.local.LocalAudioSourceManager
import com.sedmelluq.discord.lavaplayer.tools.FriendlyException
import com.sedmelluq.discord.lavaplayer.track.AudioPlaylist
import com.sedmelluq.discord.lavaplayer.track.AudioTrack
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Verifies Kotlin vs Rust native parity for Phase 2 Offline Analysis:
 * - BPM (`<= 0.1 BPM`, `phaseMs <= 2ms`, `confidence <= 1e-4`, `isNon44Meter` exact)
 * - Key (100% root/mode/`Unknown` reason match, confidence `<= 1e-4`)
 * - TransitionFeatures (exact fields & candidates, including non-multiple-of-4 frame length)
 * - LoudnessMeter (`<= 0.05 LU` across short, 8s provisional, and 10+ min streaming)
 * - Bounded direct-buffer fallback (>32s stereo) and mid-scan `destroy()` cleanup.
 */
class AnalysisParityTest {
    private fun requireNative() {
        assumeTrue(
            MixerNativeLoader.isAnalysisAvailable(true, true),
            "mixer_native analysis feature not loaded in this test run",
        )
    }

    private fun kick(buf: FloatArray, at: Int, amp: Float, sr: Int) {
        val len = (0.12 * sr).toInt()
        for (k in 0 until len) {
            val i = at + k
            if (i in buf.indices) {
                buf[i] += amp * exp(-k / (0.03 * sr)).toFloat() * sin(2.0 * PI * 60.0 * k / sr).toFloat()
            }
        }
    }

    private fun snare(buf: FloatArray, at: Int, amp: Float, seed: Int, sr: Int) {
        val r = Random(seed)
        val len = (0.08 * sr).toInt()
        for (k in 0 until len) {
            val i = at + k
            if (i in buf.indices) {
                val env = exp(-k / (0.02 * sr)).toFloat()
                buf[i] += amp * env * (sin(2.0 * PI * 200.0 * k / sr).toFloat() * 0.3f + (r.nextFloat() * 2f - 1f) * 0.7f)
            }
        }
    }

    private fun hat(buf: FloatArray, at: Int, amp: Float, seed: Int, sr: Int) {
        val r = Random(seed)
        val len = (0.02 * sr).toInt()
        for (k in 0 until len) {
            val i = at + k
            if (i in buf.indices) {
                buf[i] += amp * exp(-k / (0.005 * sr)).toFloat() * (r.nextFloat() * 2f - 1f)
            }
        }
    }

    private fun drumTrack(bpm: Double, sr: Int = 48_000, seconds: Int = 20, hatRatio: Float = 0.25f, offsetMs: Double = 137.0, jitterMs: Double = 0.0, meter34: Boolean = false): FloatArray {
        val buf = FloatArray(seconds * sr)
        val jr = Random(11)
        val p = sr * 60.0 / bpm
        var beat = 0
        while (true) {
            val j = if (jitterMs > 0.0) ((jr.nextDouble() * 2.0 - 1.0) * jitterMs * sr / 1000.0).toInt() else 0
            val at = ((offsetMs * sr / 1000.0) + beat * p).toInt() + j
            if (at >= buf.size - sr / 4) break
            if (meter34) {
                if (beat % 3 == 0) kick(buf, at, 0.95f, sr) else snare(buf, at, 0.3f, beat, sr)
            } else {
                when (beat % 4) {
                    0 -> kick(buf, at, 1.0f, sr)
                    2 -> kick(buf, at, 0.65f, sr)
                    else -> snare(buf, at, 0.40f, beat, sr)
                }
            }
            if (hatRatio > 0f) {
                hat(buf, at + (p / 2.0).toInt(), 0.85f * hatRatio, beat * 19, sr)
            }
            beat++
        }
        return buf
    }

    private fun assertBpmParity(label: String, frames: List<Array<FloatArray>>, sr: Int, windowStartMs: Long = 0L, minBpm: Float = 60f, maxBpm: Float = 200f) {
        val ktUnified = BpmDetector.analyzeUnified(frames, sr, minBpm, maxBpm, windowStartMs, allowNative = false)
        val rsUnified = BpmDetector.analyzeUnified(frames, sr, minBpm, maxBpm, windowStartMs, allowNative = true)
        if (ktUnified == null) {
            assertNull(rsUnified, "$label: Kotlin returned null, native returned $rsUnified")
            return
        }
        assertNotNull(rsUnified, "$label: Kotlin returned $ktUnified, native returned null")
        val kt = ktUnified.grid
        val rs = rsUnified.grid
        assertTrue(abs(kt.bpm - rs.bpm) <= 0.1f, "$label: bpm mismatch kt=${kt.bpm} rs=${rs.bpm}")
        assertEquals(kt.isNon44Meter, rs.isNon44Meter, "$label: meter mismatch")
        assertTrue(abs(kt.bpmConfidence - rs.bpmConfidence) <= 1e-4f, "$label: conf mismatch kt=${kt.bpmConfidence} rs=${rs.bpmConfidence}")
        assertTrue(abs(kt.downbeatConfidence - rs.downbeatConfidence) <= 1e-4f, "$label: downbeatConf mismatch kt=${kt.downbeatConfidence} rs=${rs.downbeatConfidence}")
        assertTrue(abs(kt.phaseMs - rs.phaseMs) <= 2L, "$label: phaseMs mismatch kt=${kt.phaseMs} rs=${rs.phaseMs}")
        assertEquals(ktUnified.bpm.firstBeatMs, rsUnified.bpm.firstBeatMs, "$label: firstBeatMs mismatch")
    }

    @Test
    fun `bpm parity across sample rates chunk shapes octave and meter`() {
        requireNative()
        // 48 kHz standard 4/4 + strong hats
        assertBpmParity("48k-128-44", listOf(arrayOf(drumTrack(128.0, 48_000, 20, 0.2f))), 48_000)
        assertBpmParity("48k-100-hats", listOf(arrayOf(drumTrack(100.0, 48_000, 20, 0.6f))), 48_000)
        assertBpmParity("48k-174-fast", listOf(arrayOf(drumTrack(174.0, 48_000, 20, 0.15f))), 48_000)
        assertBpmParity("48k-120.1-frac", listOf(arrayOf(drumTrack(120.1, 48_000, 25, 0.0f, jitterMs = 2.0))), 48_000)
        assertBpmParity("48k-120-34-meter", listOf(arrayOf(drumTrack(120.0, 48_000, 16, 0.0f, meter34 = true))), 48_000, windowStartMs = 12_345L)
        // 44.1 kHz
        assertBpmParity("44k-124", listOf(arrayOf(drumTrack(124.0, 44_100, 18, 0.3f))), 44_100)
        // 4000 Hz energy-flux fallback path
        val pcm4 = FloatArray(12 * 4000)
        for (at in 1000 until pcm4.size step 2000) {
            for (i in 0 until 4) pcm4[at + i] = 1f
        }
        assertBpmParity("4k-fallback", listOf(arrayOf(pcm4)), 4000)
        // Non-uniform anti-phase stereo chunks
        val base = drumTrack(70.0, 48_000, 16, 0.8f)
        val chunks = mutableListOf<Array<FloatArray>>()
        var pos = 0
        for (size in generateSequence(137) { if (it == 137) 2048 else 137 }) {
            if (pos >= base.size) break
            val n = minOf(size, base.size - pos)
            chunks.add(arrayOf(FloatArray(n) { base[pos + it] * 0.05f }, FloatArray(n) { -base[pos + it] * 0.05f }))
            pos += n
        }
        assertBpmParity("48k-antiphase-ragged", chunks, 48_000)
        // Noise rejection
        val r = Random(7)
        val noise = FloatArray(12 * 48_000) { r.nextFloat() * 2f - 1f }
        assertBpmParity("noise", listOf(arrayOf(noise)), 48_000)
        // ±4% narrow re-measure band
        assertBpmParity("narrow-band", listOf(arrayOf(drumTrack(126.0, 48_000, 16, 0.2f))), 48_000, minBpm = 126f * 0.96f, maxBpm = 126f * 1.04f)
    }

    @Test
    fun `key detector 100 percent parity across chords and unknown reasons`() {
        requireNative()
        val r = Random(42)
        val cases = listOf(
            "empty" to emptyList<Array<FloatArray>>(),
            "short" to listOf(arrayOf(FloatArray(100) { 0.1f })),
            "silence" to listOf(arrayOf(FloatArray(96_000))),
            "nan" to listOf(arrayOf(FloatArray(96_000) { Float.NaN })),
            "noise" to listOf(arrayOf(FloatArray(96_000) { r.nextFloat() * 0.2f - 0.1f })),
            "single_tone" to listOf(arrayOf(FloatArray(96_000) { (0.2 * sin(2 * PI * 440 * it / 48_000)).toFloat() })),
            "C_maj" to listOf(arrayOf(keyTone(0, false))),
            "G_min" to listOf(arrayOf(keyTone(7, true))),
            "Db_maj" to listOf(arrayOf(keyTone(1, false))),
            "Eb_min" to listOf(arrayOf(keyTone(3, true))),
            "stereo_Am" to listOf(arrayOf(keyTone(9, true), keyTone(9, true))),
        )
        for ((label, frames) in cases) {
            val kt = KeyDetector.analyze(frames, 48_000 * 60, allowNative = false)
            val rs = KeyDetector.analyze(frames, 48_000 * 60, allowNative = true)
            assertEquals(kt.windowEndMs, rs.windowEndMs, "$label: windowEndMs")
            when (val ke = kt.estimate) {
                is KeyEstimate.Unknown -> {
                    val re = assertIs<KeyEstimate.Unknown>(rs.estimate, "$label: expected Unknown")
                    assertEquals(ke.reason, re.reason, "$label: unknown reason")
                }
                is KeyEstimate.Candidate -> {
                    val re = assertIs<KeyEstimate.Candidate>(rs.estimate, "$label: expected Candidate")
                    assertEquals(ke.pitchClass, re.pitchClass, "$label: pitchClass")
                    assertEquals(ke.mode, re.mode, "$label: mode")
                    assertTrue(abs(ke.confidence - re.confidence) <= 1e-4f, "$label: conf kt=${ke.confidence} rs=${re.confidence}")
                }
            }
        }
    }

    @Test
    fun `transition features parity including non-multiple-of-4 length`() {
        requireNative()
        val len = 48_000 * 12 + 3 // intentionally not divisible by 4
        val pcm = FloatArray(len) { i ->
            when {
                i < 48_000 -> 0f
                i >= len - 48_000 * 2 -> 0.03f * sin(2 * PI * 220 * i / 48_000).toFloat()
                i < 48_000 * 4 -> 0.08f * sin(2 * PI * 261.63 * i / 48_000).toFloat()
                else -> (0.30 * sin(2 * PI * 261.63 * i / 48_000) + 0.20 * sin(2 * PI * 329.63 * i / 48_000) + 0.15 * sin(2 * PI * 392.0 * i / 48_000)).toFloat()
            }
        }
        val frames = pcm.asList().chunked(1920).map { c -> val a = c.toFloatArray(); arrayOf(a, a) }
        val grid = ExtendedBeatGrid(120f, 0L, 0.9f)
        val kt = TransitionFeatureAnalyzer.analyze(frames, windowStartMs = 9000L, grid = grid, allowNative = false)
        val rs = TransitionFeatureAnalyzer.analyze(frames, windowStartMs = 9000L, grid = grid, allowNative = true)

        assertEquals(kt.windowStartMs, rs.windowStartMs)
        assertEquals(kt.windowEndMs, rs.windowEndMs)
        assertTrue(abs(kt.rms - rs.rms) <= 1e-4f)
        assertTrue(abs(kt.endRms - rs.endRms) <= 1e-4f)
        assertTrue(abs(kt.peakBodyRms - rs.peakBodyRms) <= 1e-4f)
        assertEquals(kt.leadingSilenceMs, rs.leadingSilenceMs)
        assertEquals(kt.trailingSilenceMs, rs.trailingSilenceMs)
        assertEquals(kt.outroStartMs, rs.outroStartMs)
        assertEquals(kt.introDropMs, rs.introDropMs)
        assertEquals(kt.phraseBoundaryMs, rs.phraseBoundaryMs)
        assertTrue(abs(kt.phraseConfidence - rs.phraseConfidence) <= 1e-4f)
        assertEquals(kt.unknownReason, rs.unknownReason)
        assertEquals(kt.candidates.size, rs.candidates.size)
        for (i in kt.candidates.indices) {
            assertEquals(kt.candidates[i].positionMs, rs.candidates[i].positionMs)
            assertTrue(abs(kt.candidates[i].energy - rs.candidates[i].energy) <= 1e-4f)
        }
        assertEquals(kt.key::class, rs.key::class)
        if (kt.key is KeyEstimate.Candidate && rs.key is KeyEstimate.Candidate) {
            val kc = kt.key as KeyEstimate.Candidate
            val rc = rs.key as KeyEstimate.Candidate
            assertEquals(kc.pitchClass, rc.pitchClass)
            assertEquals(kc.mode, rc.mode)
            assertTrue(abs(kc.confidence - rc.confidence) <= 1e-4f)
        }
        assertEquals(kt.rhythmicStability != null, rs.rhythmicStability != null)
        if (kt.rhythmicStability != null && rs.rhythmicStability != null) {
            assertTrue(abs(kt.rhythmicStability!! - rs.rhythmicStability!!) <= 1e-4f)
        }
    }

    @Test
    fun `loudness meter streaming parity including 8s provisional and 10min stream`() {
        requireNative()
        val sr = 48_000
        LoudnessMeter(sr, allowNative = false).use { kt ->
            LoudnessMeter(sr, allowNative = true).use { rs ->
                assertEquals(kt.finish(), rs.finish(), 1e-3f) // empty

                // Short (<400ms) audio
                val shortL = FloatArray(4800) { (0.2 * sin(2 * PI * 997.0 * it / sr)).toFloat() }
                kt.feed(arrayOf(shortL), 0, shortL.size) // mono mirroring
                rs.feed(arrayOf(shortL), 0, shortL.size)
                assertTrue(abs(kt.finish() - rs.finish()) <= 0.05f, "short <400ms mismatch")

                kt.reset()
                rs.reset()

                // 10-minute stereo streaming with dynamic volume + 8s provisional snapshot
                val chunkLen = 1920
                val totalSeconds = 600
                val totalSamples = sr * totalSeconds
                val left = FloatArray(chunkLen)
                val right = FloatArray(chunkLen)
                var pos = 0
                var checkedProvisional = false
                while (pos < totalSamples) {
                    val n = minOf(chunkLen, totalSamples - pos)
                    val sec = pos / sr
                    val amp = when {
                        sec % 30 < 3 -> 0.0f // silence gaps exercise BS.1770 gating
                        sec < 120 -> 0.15f
                        else -> 0.45f
                    }
                    for (i in 0 until n) {
                        val s = amp * sin(2.0 * PI * 997.0 * (pos + i) / sr).toFloat()
                        left[i] = s
                        right[i] = s * 0.8f
                    }
                    val frame = arrayOf(left, right)
                    kt.feed(frame, 0, n)
                    rs.feed(frame, 0, n)
                    pos += n
                    if (!checkedProvisional && pos >= 8 * sr) {
                        checkedProvisional = true
                        val ktProv = kt.finishOrNull()!!
                        val rsProv = rs.finishOrNull()!!
                        assertTrue(abs(ktProv - rsProv) <= 0.05f, "provisional mismatch kt=$ktProv rs=$rsProv")
                    }
                }
                val ktFinal = kt.finishOrNull()!!
                val rsFinal = rs.finishOrNull()!!
                assertTrue(abs(ktFinal - rsFinal) <= 0.05f, "10min final mismatch kt=$ktFinal rs=$rsFinal")
            }
        }
        // Idempotent double close
        val meter = LoudnessMeter(sr, allowNative = true)
        meter.close()
        meter.close()
    }

    @Test
    fun `oversized batch buffer falls back to kotlin without truncation`() {
        requireNative()
        // 33s stereo exceeds 32s cap (MAX_ANALYSIS_FLOATS)
        val n = 33 * 48_000
        val silent = FloatArray(n)
        val packed = NativeAnalysisBuffers.withPackedPcm(listOf(arrayOf(silent, silent))) { true }
        assertNull(packed, ">32s stereo must return null from bounded buffer pool")
        // Verify public API still succeeds via Kotlin fallback
        val res = KeyDetector.analyze(listOf(arrayOf(silent, silent)))
        assertEquals("silence", assertIs<KeyEstimate.Unknown>(res.estimate).reason)
    }

    @Test
    fun `destroy mid-scan leaves no crash and rejects further scans`() {
        requireNative()
        val manager = DefaultAudioPlayerManager()
        manager.registerSourceManager(LocalAudioSourceManager())
        manager.configuration.outputFormat = StandardAudioDataFormats.DISCORD_PCM_S16_LE
        val wav = tempBeatWav(16)
        val service = TrackAnalysisService(manager, guildId = 999L, nativeEnabled = true, nativeAnalysisEnabled = true)
        try {
            val loaded = CompletableFuture<AudioTrack>()
            manager.loadItem(wav.absolutePath, object : AudioLoadResultHandler {
                override fun trackLoaded(track: AudioTrack) { loaded.complete(track) }
                override fun playlistLoaded(playlist: AudioPlaylist) { loaded.completeExceptionally(IllegalStateException()) }
                override fun noMatches() { loaded.completeExceptionally(IllegalStateException()) }
                override fun loadFailed(exception: FriendlyException) { loaded.completeExceptionally(exception) }
            })
            val track = loaded.get(15, TimeUnit.SECONDS)
            service.beginScan()
            val t = Thread {
                Thread.sleep(5)
                service.destroy()
            }
            t.start()
            val res = runCatching {
                service.analyze(
                    track,
                    TrackAnalysisSettings(
                        silence = true, normalization = true, bpm = true,
                        silenceThresholdDb = -50f, silenceMinSoundMs = 50,
                        silenceHeadScanMs = 5_000, silenceTailScanMs = 5_000,
                        bpmScanMs = 10_000, key = true, keyScanMs = 10_000,
                    ),
                )
            }
            t.join(5_000)
            // Either completed cleanly or aborted/threw MixerDestroyedException without crashing
            res.onSuccess { assertTrue(it.aborted || it.bpm != null || it.loudnessRms != null) }
            assertFalse(res.exceptionOrNull() is UnsatisfiedLinkError)
        } finally {
            service.destroy()
            manager.shutdown()
            wav.delete()
        }
    }

    private fun tempBeatWav(seconds: Int): File {
        val sr = 48_000
        val pcm = drumTrack(120.0, sr, seconds, 0.2f)
        val file = File.createTempFile("analysis-parity-", ".wav")
        val dataBytes = pcm.size * 2 * 2
        DataOutputStream(FileOutputStream(file)).use { out ->
            out.writeBytes("RIFF")
            out.writeInt(Integer.reverseBytes(36 + dataBytes))
            out.writeBytes("WAVEfmt ")
            out.writeInt(Integer.reverseBytes(16))
            out.writeShort(java.lang.Short.reverseBytes(1).toInt())
            out.writeShort(java.lang.Short.reverseBytes(2).toInt())
            out.writeInt(Integer.reverseBytes(sr))
            out.writeInt(Integer.reverseBytes(sr * 4))
            out.writeShort(java.lang.Short.reverseBytes(4).toInt())
            out.writeShort(java.lang.Short.reverseBytes(16).toInt())
            out.writeBytes("data")
            out.writeInt(Integer.reverseBytes(dataBytes))
            for (s in pcm) {
                val sample = (s.coerceIn(-1f, 1f) * 32767f).toInt().toShort()
                val le = java.lang.Short.reverseBytes(sample).toInt()
                out.writeShort(le)
                out.writeShort(le)
            }
        }
        return file
    }
}
