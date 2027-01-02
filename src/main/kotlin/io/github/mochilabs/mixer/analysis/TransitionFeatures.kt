package io.github.mochilabs.mixer

import kotlin.math.abs
import kotlin.math.sqrt

/** Positions are source milliseconds, not bars or musical downbeats. */
data class EnergyPoint(val positionMs: Long, val rms: Float)
data class TransitionCandidate(val positionMs: Long, val energy: Float)

/**
 * Cached per track. The 20 ms energy envelope the analyzer builds is used only
 * inside [TransitionFeatureAnalyzer.analyze] and is not kept: two feature caches
 * of 1,000 entries each would otherwise hold millions of [EnergyPoint]s.
 */
data class TransitionFeatures(
    val windowStartMs: Long,
    val windowEndMs: Long,
    val rms: Float,
    val rhythmicStability: Float?,
    val key: KeyEstimate,
    val candidates: List<TransitionCandidate>,
    val leadingSilenceMs: Long = 0L,
    val trailingSilenceMs: Long = 0L,
    val phraseConfidence: Float = 0f,
    val phraseBoundaryMs: Long = -1L,
    val unknownReason: String? = null,
    /** RMS of the last audible second before [trailingSilenceMs]; close to [rms] means the track ends abruptly. */
    val endRms: Float = 0f,
    /** Mean RMS of the top 25% highest-energy bins in the analyzed window. */
    val peakBodyRms: Float = 0f,
    /** Tail-window timestamp (ms) where energy drops into a sustained low-energy outro; null for hard endings. */
    val outroStartMs: Long? = null,
    /** Head-window timestamp (ms) where energy/bass rises from a soft intro into the main body; null when full-energy at start. */
    val introDropMs: Long? = null,
)

/** Bounded offline measurements; never called from the live PCM filter. */
object TransitionFeatureAnalyzer {
    private const val SOURCE_RATE = 48000
    private const val BIN_SAMPLES = SOURCE_RATE / 50
    private const val MAX_SAMPLES = SOURCE_RATE * 62
    private const val SILENCE = 0.001f

    fun analyze(frames: List<Array<FloatArray>>, windowStartMs: Long = 0L, grid: ExtendedBeatGrid? = null): TransitionFeatures =
        analyze(frames, windowStartMs, grid, allowNative = true, packed = null)

    internal fun analyze(
        frames: List<Array<FloatArray>>,
        windowStartMs: Long = 0L,
        grid: ExtendedBeatGrid? = null,
        allowNative: Boolean,
        packed: PackedPcm? = null,
    ): TransitionFeatures {
        if (allowNative && frames.isNotEmpty() && MixerNativeLoader.isAnalysisAvailable(true, true)) {
            if (packed != null) {
                analyzeNative(packed, windowStartMs, grid)?.let { return it }
            } else {
                var nativeRes: TransitionFeatures? = null
                NativeAnalysisBuffers.withPackedPcm(frames, maxFrames = MAX_SAMPLES, requireUniformChannels = true) { p ->
                    nativeRes = analyzeNative(p, windowStartMs, grid)
                }
                if (nativeRes != null) return nativeRes!!
            }
        }
        return analyzeKotlin(frames, windowStartMs, grid)
    }

    private fun analyzeNative(packed: PackedPcm, windowStartMs: Long, grid: ExtendedBeatGrid?): TransitionFeatures? {
        val header = DoubleArray(NativeAnalysisBridge.FEATURES_HEADER_LEN)
        val candBuf = DoubleArray(NativeAnalysisBridge.FEATURES_CANDIDATES_LEN)
        val hasGrid = grid != null
        val periodMs = grid?.periodMs ?: 0.0
        val rc = NativeAnalysisBridge.nativeAnalyzeFeatures(
            packed.buffer.bytes,
            packed.channels,
            packed.frames,
            windowStartMs,
            hasGrid,
            periodMs,
            header,
            candBuf,
        )
        if (rc != NativeError.OK.code) {
            NativeLog.warn(
                "analysis.features",
                "transition feature analysis failed (${packed.channels} ch, ${packed.frames} samples): ${NativeError.describe(rc)}; using Kotlin",
            )
            return null
        }
        val candCount = header[20].toInt().coerceIn(0, 8)
        val candidates = ArrayList<TransitionCandidate>(candCount)
        for (i in 0 until candCount) {
            candidates.add(TransitionCandidate(candBuf[i * 2].toLong(), candBuf[i * 2 + 1].toFloat()))
        }
        val unknownReason = when (header[13].toInt()) {
            1 -> "empty_audio"
            2 -> "short_window"
            3 -> "silence"
            else -> null
        }
        return TransitionFeatures(
            windowStartMs = header[0].toLong(),
            windowEndMs = header[1].toLong(),
            rms = header[2].toFloat(),
            rhythmicStability = if (header[3] != 0.0) header[4].toFloat() else null,
            key = KeyDetector.decodeKeyEstimate(header[5].toInt(), header[6].toInt(), header[7].toInt(), header[8].toFloat()),
            candidates = candidates,
            leadingSilenceMs = header[9].toLong(),
            trailingSilenceMs = header[10].toLong(),
            phraseConfidence = header[11].toFloat(),
            phraseBoundaryMs = header[12].toLong(),
            unknownReason = unknownReason,
            endRms = header[14].toFloat(),
            peakBodyRms = header[15].toFloat(),
            outroStartMs = if (header[16] != 0.0) header[17].toLong() else null,
            introDropMs = if (header[18] != 0.0) header[19].toLong() else null,
        )
    }

    private fun analyzeKotlin(frames: List<Array<FloatArray>>, windowStartMs: Long, grid: ExtendedBeatGrid?): TransitionFeatures {
        val count = frames.sumOf { it.firstOrNull()?.size?.toLong() ?: 0L }.coerceAtMost(MAX_SAMPLES.toLong()).toInt()
        if (count == 0) return TransitionFeatures(windowStartMs, windowStartMs, 0f, null,
            KeyEstimate.Unknown("empty_audio"), emptyList(), unknownReason = "empty_audio")
        val mono = FloatArray((count + 3) / 4)
        val envelope = mutableListOf<EnergyPoint>()
        val lowEnvelope = mutableListOf<EnergyPoint>()
        var sample = 0
        var binEnergy = 0.0
        var lowBinEnergy = 0.0
        var totalEnergy = 0.0
        var downsampleSum = 0.0
        // 1-pole low-pass at 200 Hz (alpha = 2*pi*200 / (48000 + 2*pi*200) ~= 0.0255)
        val lpAlpha = 0.0255
        var lpState = 0.0
        for (frame in frames) {
            val size = frame.minOfOrNull { it.size } ?: 0
            for (i in 0 until size) {
                if (sample >= count) break
                var value = 0.0
                var power = 0.0
                for (channel in frame) {
                    val x = channel[i].takeIf { it.isFinite() } ?: 0f
                    value += x
                    power += x * x
                }
                value /= frame.size
                power /= frame.size
                lpState += lpAlpha * (value - lpState)
                downsampleSum += value
                binEnergy += power
                lowBinEnergy += lpState * lpState
                totalEnergy += power
                sample++
                if (sample % 4 == 0) {
                    mono[sample / 4 - 1] = (downsampleSum / 4).toFloat()
                    downsampleSum = 0.0
                }
                if (sample % BIN_SAMPLES == 0) {
                    val posMs = windowStartMs + (sample - BIN_SAMPLES) * 1000L / SOURCE_RATE
                    envelope += EnergyPoint(posMs, sqrt(binEnergy / BIN_SAMPLES).toFloat())
                    lowEnvelope += EnergyPoint(posMs, sqrt(lowBinEnergy / BIN_SAMPLES).toFloat())
                    binEnergy = 0.0
                    lowBinEnergy = 0.0
                }
            }
            if (sample >= count) break
        }
        val remainder = sample % BIN_SAMPLES
        if (remainder > 0) {
            val posMs = windowStartMs + (sample - remainder) * 1000L / SOURCE_RATE
            envelope += EnergyPoint(posMs, sqrt(binEnergy / remainder).toFloat())
            lowEnvelope += EnergyPoint(posMs, sqrt(lowBinEnergy / remainder).toFloat())
        }
        val rms = sqrt(totalEnergy / sample.coerceAtLeast(1)).toFloat()
        val end = windowStartMs + sample * 1000L / SOURCE_RATE
        val leading = envelope.takeWhile { it.rms <= SILENCE }.size * 20L
        val trailing = envelope.asReversed().takeWhile { it.rms <= SILENCE }.size * 20L
        val leadingMs = if (leading >= 100) leading.coerceAtMost(end - windowStartMs) else 0L
        val trailingMs = if (trailing >= 100) trailing.coerceAtMost(end - windowStartMs) else 0L
        val candidates = mutableListOf<TransitionCandidate>()
        for (region in listOf(envelope.filter { it.positionMs <= windowStartMs + 2000 }, envelope.filter { it.positionMs >= end - 2000 })) {
            var added = 0
            for (point in region.sortedBy { it.rms }) {
                if (candidates.all { abs(it.positionMs - point.positionMs) >= 500L }) {
                    candidates += TransitionCandidate(point.positionMs, point.rms)
                    added++
                }
                if (added == 4 || candidates.size == 8) break
            }
        }
        val (phraseConf, phraseBoundary) = detectPhrase(envelope, grid)
        val computedEndRms = endRms(envelope, trailingMs)
        val peakBody = peakBodyRms(envelope)
        val outroStart = detectOutroStart(envelope, trailingMs, rms, computedEndRms, peakBody)
        val introDrop = detectIntroDrop(envelope, lowEnvelope, leadingMs, peakBody, grid)
        return TransitionFeatures(
            windowStartMs, end, rms, stability(envelope, grid),
            if (rms <= SILENCE) KeyEstimate.Unknown("silence") else KeyDetector.estimate(mono),
            candidates.sortedBy { it.positionMs },
            leadingMs,
            trailingMs,
            phraseConfidence = phraseConf,
            phraseBoundaryMs = phraseBoundary,
            unknownReason = if (sample < SOURCE_RATE) "short_window" else if (rms <= SILENCE) "silence" else null,
            endRms = computedEndRms,
            peakBodyRms = peakBody,
            outroStartMs = outroStart,
            introDropMs = introDrop,
        )
    }

    /** Mean power of the last 50 audible envelope bins (1 s) immediately before [trailingSilenceMs], as RMS. */
    private fun endRms(envelope: List<EnergyPoint>, trailingSilenceMs: Long): Float {
        if (envelope.isEmpty()) return 0f
        val trimBins = (trailingSilenceMs / 20L).toInt().coerceIn(0, envelope.size)
        val audibleEnd = (envelope.size - trimBins).coerceAtLeast(0)
        if (audibleEnd == 0) return 0f
        val from = (audibleEnd - 50).coerceAtLeast(0)
        var sumSq = 0.0
        for (i in from until audibleEnd) {
            val r = envelope[i].rms.toDouble()
            sumSq += r * r
        }
        return sqrt(sumSq / (audibleEnd - from)).toFloat()
    }

    /** Mean RMS of the top 25% non-silent bins in the window. */
    private fun peakBodyRms(envelope: List<EnergyPoint>): Float {
        val audible = envelope.filter { it.rms > SILENCE }
        if (audible.isEmpty()) return 0f
        val sorted = audible.map { it.rms }.sortedDescending()
        val topCount = (sorted.size / 4).coerceAtLeast(1)
        var sum = 0.0
        for (i in 0 until topCount) sum += sorted[i]
        return (sum / topCount).toFloat()
    }

    /**
     * Scans backward from audible end while energy stays below `peakBodyRms * 0.35` (~-9 dB)
     * in 500ms smoothed blocks. Returns the onset of a sustained (>= 1.5s) low-energy outro,
     * or null for hard endings (`endRms >= rms * 0.7`) or tracks without a fading tail.
     */
    private fun detectOutroStart(
        envelope: List<EnergyPoint>,
        trailingSilenceMs: Long,
        rms: Float,
        endRms: Float,
        peakBodyRms: Float,
    ): Long? {
        if (envelope.size < 100 || peakBodyRms <= SILENCE) return null
        if (rms > 0f && endRms >= rms * 0.7f) return null
        val trimBins = (trailingSilenceMs / 20L).toInt().coerceIn(0, envelope.size)
        val audibleEnd = (envelope.size - trimBins).coerceAtLeast(0)
        if (audibleEnd < 75) return null
        val lowThreshold = peakBodyRms * 0.35f
        val blockBins = 25 // 500ms
        var cursor = audibleEnd
        while (cursor >= blockBins) {
            var sumSq = 0.0
            for (i in cursor - blockBins until cursor) {
                val r = envelope[i].rms.toDouble()
                sumSq += r * r
            }
            val blockRms = sqrt(sumSq / blockBins).toFloat()
            if (blockRms > lowThreshold) break
            cursor -= blockBins
        }
        val lowTailBins = audibleEnd - cursor
        // Require at least 1.5s of sustained low-energy tail and non-zero body before it
        if (lowTailBins < 75 || cursor < 25) return null
        return envelope[cursor].positionMs
    }

    /**
     * Scans forward from `windowStartMs + leadingSilenceMs` with a 1-bar (or 2s) sliding window
     * to locate the strongest upward energy/bass entry (+4.5 dB / 1.68x ratio, post >= 0.65 * peakBodyRms).
     * Returns null when the track opens at full energy without a soft intro.
     */
    private fun detectIntroDrop(
        envelope: List<EnergyPoint>,
        lowEnvelope: List<EnergyPoint>,
        leadingSilenceMs: Long,
        peakBodyRms: Float,
        grid: ExtendedBeatGrid?,
    ): Long? {
        if (envelope.size < 100 || peakBodyRms <= SILENCE) return null
        val leadBins = (leadingSilenceMs / 20L).toInt().coerceIn(0, envelope.size)
        val winBins = if (grid != null && grid.periodMs.isFinite() && grid.periodMs > 0.0) {
            (grid.periodMs * 4.0 / 20.0).toInt().coerceIn(50, 200) // 1 bar (1s..4s)
        } else 100 // 2s
        if (envelope.size - leadBins < winBins * 2) return null

        val minPostRms = peakBodyRms * 0.65f
        val stepRatio = 1.68f // ~+4.5 dB
        // If the very first audible window is already at full body energy, there is no soft intro to skip.
        val firstRms = windowRms(envelope, leadBins, leadBins + winBins)
        if (firstRms >= minPostRms * 0.92f) return null

        val stepBins = (winBins / 4).coerceAtLeast(10)
        var bestScore = 0f
        var bestPosMs: Long? = null
        var i = leadBins + winBins
        while (i + winBins <= envelope.size) {
            val preRms = windowRms(envelope, i - winBins, i)
            val postRms = windowRms(envelope, i, i + winBins)
            val preLow = windowRms(lowEnvelope, i - winBins, i)
            val postLow = windowRms(lowEnvelope, i, i + winBins)
            if (postRms >= minPostRms) {
                val rmsRatio = if (preRms > SILENCE) postRms / preRms else if (postRms > SILENCE) 10f else 1f
                val lowRatio = if (preLow > SILENCE) postLow / preLow else if (postLow > SILENCE) 10f else 1f
                val maxRatio = maxOf(rmsRatio, lowRatio)
                if (maxRatio >= stepRatio) {
                    val score = maxRatio * (postRms / peakBodyRms)
                    if (score > bestScore) {
                        bestScore = score
                        bestPosMs = envelope[i].positionMs
                    }
                }
            }
            i += stepBins
        }
        return bestPosMs
    }

    private fun windowRms(env: List<EnergyPoint>, from: Int, to: Int): Float {
        if (to <= from) return 0f
        var sumSq = 0.0
        for (i in from until to) {
            val r = env[i].rms.toDouble()
            sumSq += r * r
        }
        return sqrt(sumSq / (to - from)).toFloat()
    }

    private fun detectPhrase(envelope: List<EnergyPoint>, grid: ExtendedBeatGrid?): Pair<Float, Long> {
        if (grid == null || !grid.periodMs.isFinite() || grid.periodMs <= 0 || envelope.size < 40) {
            return 0f to -1L
        }
        val barMs = 4.0 * grid.periodMs
        val startMs = envelope.firstOrNull()?.positionMs ?: return 0f to -1L
        val endMs = envelope.lastOrNull()?.positionMs ?: return 0f to -1L
        if (endMs - startMs < barMs * 4) return 0f to -1L

        var bestContrast = 0f
        var bestBoundary = -1L
        val checkWindow = (barMs * 2).toLong()

        var t = startMs + (barMs * 2).toLong()
        while (t <= endMs - (barMs * 2).toLong()) {
            val pre = envelope.filter { it.positionMs in (t - checkWindow) until t }
            val post = envelope.filter { it.positionMs in t .. (t + checkWindow) }
            if (pre.isNotEmpty() && post.isNotEmpty()) {
                val preRms = pre.map { it.rms.toDouble() }.average()
                val postRms = post.map { it.rms.toDouble() }.average()
                val maxRms = maxOf(preRms, postRms)
                if (maxRms > 0.01) {
                    val contrast = (abs(postRms - preRms) / maxRms).toFloat()
                    if (contrast > bestContrast) {
                        bestContrast = contrast
                        bestBoundary = t
                    }
                }
            }
            t += barMs.toLong()
        }
        return bestContrast.coerceIn(0f, 1f) to bestBoundary
    }

    private fun stability(envelope: List<EnergyPoint>, grid: ExtendedBeatGrid?): Float? {
        if (grid == null || !grid.periodMs.isFinite() || grid.periodMs <= 0) return null
        val lag = (grid.periodMs / 20).toInt().coerceAtLeast(1)
        if (envelope.size < lag * 4) return null
        val mean = envelope.map { it.rms.toDouble() }.average()
        var dot = 0.0
        var aPower = 0.0
        var bPower = 0.0
        for (i in lag until envelope.size) {
            val a = envelope[i].rms - mean
            val b = envelope[i - lag].rms - mean
            dot += a * b
            aPower += a * a
            bPower += b * b
        }
        if (aPower * bPower < 1e-12) return null
        return (dot / sqrt(aPower * bPower)).toFloat().coerceIn(0f, 1f)
    }

}
