package io.github.mochilabs.mixer

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Head-related (or any stereo) impulse responses loaded from a WAV (see [HrtfLibrary]): how each speaker reaches each ear.
 * Immutable once loaded, so every guild shares one instance. Three layouts are accepted:
 *
 * - 10 channels: 5.0 speakers, FL, FR, FC, SL, SR, each as left ear then right ear;
 * - 14 channels: the HeSuVi 7.1 layout ([HESUVI_MAP]), of which the back pair is not used;
 * - 4 channels: a measured stereo device, in the order L→L, L→R, R→L, R→R (input → output).
 *
 * PCM 16/24/32-bit and 32-bit float files of any common rate work; other rates are resampled to 48 kHz.
 */
class HrirSet internal constructor(internal val responses: Array<FloatArray>, knownGain: Float? = null) : SpatialEngine {
    /** 5 for the surround layouts, 2 for a measured stereo device. */
    internal val speakers = responses.size / 2
    internal val partitions = (responses.maxOf { it.size } + PartitionedConvolver.BLOCK - 1) / PartitionedConvolver.BLOCK

    /** Spectra per response, partition after partition; [PartitionedConvolver.BINS] values each. */
    internal val specRe = Array(responses.size) { FloatArray(partitions * PartitionedConvolver.BINS) }
    internal val specIm = Array(responses.size) { FloatArray(partitions * PartitionedConvolver.BINS) }

    /** Makes the rendered music as loud as the input; files differ widely in level. */
    internal val gain: Float

    @Volatile private var nativeRef: NativeHrirDataRef? = null
    private val nativeRefLock = Any()

    internal fun nativeRefOrNull(): NativeHrirDataRef? {
        nativeRef?.let { return it }
        synchronized(nativeRefLock) {
            nativeRef?.let { return it }
            val created = NativeHrirDataRef.create(responses, speakers, gain) ?: return null
            nativeRef = created
            return created
        }
    }

    init {
        val fft = PairFft(PartitionedConvolver.SIZE)
        val a = FloatArray(PartitionedConvolver.SIZE)
        val b = FloatArray(PartitionedConvolver.SIZE)
        for (s in 0 until speakers) for (p in 0 until partitions) {
            a.fill(0f)
            b.fill(0f)
            val from = p * PartitionedConvolver.BLOCK
            for ((ear, dst) in arrayOf(a, b).withIndex()) {
                val r = responses[s * 2 + ear]
                if (from < r.size) r.copyInto(dst, 0, from, minOf(r.size, from + PartitionedConvolver.BLOCK))
            }
            val at = p * PartitionedConvolver.BINS
            fft.forward(a, b)
            fft.aRe.copyInto(specRe[s * 2], at); fft.aIm.copyInto(specIm[s * 2], at)
            fft.bRe.copyInto(specRe[s * 2 + 1], at); fft.bIm.copyInto(specIm[s * 2 + 1], at)
        }
        gain = knownGain ?: HrirStage.measureGain(this)
    }

    companion object {
        private const val FS = 48_000

        /** Longer room tails are faded out here; the cost of the convolution grows with the length. */
        private const val MAX_SAMPLES = FS / 2

        /** HeSuVi channel of (left ear, right ear) for FL, FR, FC, SL, SR. The right side is stored right ear first. */
        internal val HESUVI_MAP = intArrayOf(0, 1, 8, 7, 6, 13, 2, 3, 10, 9)

        /** The responses of a 48 kHz WAV exactly as stored. */
        internal fun raw(wav: ByteArray): HrirSet = HrirSet(readWav(wav).second, 1f)

        internal fun load(wav: ByteArray): HrirSet {
            val (rate, channels) = readWav(wav)
            val ordered = when (channels.size) {
                14 -> Array(HESUVI_MAP.size) { channels[HESUVI_MAP[it]] }
                10, 4 -> channels
                else -> throw IllegalArgumentException("${channels.size} channels; expected 10 (5.0), 14 (HeSuVi) or 4 (L>L, L>R, R>L, R>R)")
            }
            val set = HrirSet(trim(Array(ordered.size) { resample(ordered[it], rate) }))
            // A measured device keeps its tone on purpose; a surround set should only add space.
            if (set.speakers != SurroundUpmixer.SPEAKERS) return set
            return HrirSet(ToneMatch.apply(set))
        }

        /** Drops the lead-in shared by all channels (keeping their relative delays) and bounds the length. */
        private fun trim(ir: Array<FloatArray>): Array<FloatArray> {
            val peak = ir.maxOf { c -> c.maxOfOrNull { abs(it) } ?: 0f }
            require(peak > 1e-6f && peak.isFinite()) { "the impulse responses are silent or invalid" }
            val start = (ir.minOf { c -> c.indexOfFirst { abs(it) > peak * 0.003f }.let { if (it < 0) Int.MAX_VALUE else it } } - 8)
                .coerceAtLeast(0)
            val end = ir.maxOf { c -> c.indexOfLast { abs(it) > peak * 1e-4f } } + 1
            val n = minOf(end - start, MAX_SAMPLES)
            val fade = if (end - start > MAX_SAMPLES) MAX_SAMPLES / 8 else 0
            return Array(ir.size) { c ->
                FloatArray(n) { i ->
                    val g = if (i >= n - fade) (n - i).toFloat() / fade else 1f
                    ir[c].getOrElse(start + i) { 0f } * g
                }
            }
        }

        /** Hann-windowed sinc resampler; offline only. */
        internal fun resample(x: FloatArray, rate: Int): FloatArray {
            if (rate == FS) return x
            val step = rate.toDouble() / FS
            val cutoff = minOf(1.0, 1.0 / step)
            val half = 32.0 / cutoff
            return FloatArray((x.size / step).toInt()) { i ->
                val center = i * step
                var sum = 0.0
                for (k in maxOf(0, (center - half).toInt())..minOf(x.size - 1, (center + half).toInt())) {
                    val d = k - center
                    if (abs(d) >= half) continue
                    val t = PI * d * cutoff
                    val sinc = if (abs(t) < 1e-9) 1.0 else sin(t) / t
                    sum += x[k] * sinc * cutoff * (0.5 + 0.5 * cos(PI * d / half))
                }
                sum.toFloat()
            }
        }

        private fun readWav(bytes: ByteArray): Pair<Int, Array<FloatArray>> {
            val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            require(bytes.size > 12 && tag(b, 0) == "RIFF" && tag(b, 8) == "WAVE") { "not a WAV file" }
            var at = 12
            var format = 0; var channels = 0; var rate = 0; var bits = 0
            while (at + 8 <= bytes.size) {
                val id = tag(b, at)
                val size = b.getInt(at + 4).toLong() and 0xFFFFFFFFL
                val body = at + 8
                if (id == "fmt ") {
                    require(size >= 16 && body + 16 <= bytes.size) { "broken fmt chunk" }
                    format = b.getShort(body).toInt() and 0xFFFF
                    channels = b.getShort(body + 2).toInt()
                    rate = b.getInt(body + 4)
                    bits = b.getShort(body + 14).toInt()
                    // WAVE_FORMAT_EXTENSIBLE keeps the real format at the start of its sub-format GUID.
                    if (format == 0xFFFE && size >= 26 && body + 26 <= bytes.size) format = b.getShort(body + 24).toInt()
                } else if (id == "data") {
                    require(channels in 1..64 && rate in 8_000..384_000) { "unsupported WAV: $channels channels at $rate Hz" }
                    require((format == 1 && bits in intArrayOf(16, 24, 32)) || (format == 3 && bits == 32)) {
                        "unsupported WAV sample format $format/$bits-bit"
                    }
                    val width = bits / 8
                    val frames = (minOf(size, (bytes.size - body).toLong()) / (width * channels)).toInt()
                    return rate to Array(channels) { c ->
                        FloatArray(frames) { f -> sample(b, body + (f * channels + c) * width, format, bits) }
                    }
                }
                val next = body + size + (size and 1)
                if (next > bytes.size) break
                at = next.toInt()
            }
            throw IllegalArgumentException("no audio data in the WAV file")
        }

        private fun tag(b: ByteBuffer, at: Int) = String(ByteArray(4) { b.get(at + it) }, Charsets.US_ASCII)

        private fun sample(b: ByteBuffer, at: Int, format: Int, bits: Int): Float = when {
            format == 3 -> b.getFloat(at)
            bits == 16 -> b.getShort(at) / 32768f
            bits == 24 -> ((b.get(at + 2).toInt() shl 16) or ((b.getShort(at).toInt()) and 0xFFFF)) / 8388608f
            else -> b.getInt(at) / 2147483648f
        }
    }
}
