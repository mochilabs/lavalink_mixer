package io.github.mochilabs.mixer

import com.sedmelluq.discord.lavaplayer.track.AudioTrack
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Per-guild spatial audio stage: turns the stereo music mix into a binaural "speakers around and above
 * you" image for headphones. It renders through [FocusStage] or, for a measured HRTF, [HrirStage] when the
 * guild selected one, else through the built-in [SpatialRenderer]. This is a virtualizer, not a
 * Dolby Atmos decoder: sources reach the plugin as stereo PCM and leave it as stereo Opus.
 *
 * It lives in the [GuildMixer], like [TransitionEffectBus], so its room tail carries across the new filter
 * chain Lavaplayer builds at a crossfade handoff.
 *
 * Threading: [configure] belongs to the control side and only publishes volatile fields; [process] and the
 * renderer state belong to the audio thread of the elected feeder.
 */
class SpatialProcessor(
    enabled: Boolean,
    intensity: Float,
    private var engine: SpatialEngine? = null,
    private var tone: Boolean = true,
    private val nativeEnabled: Boolean = true,
    private val nativeSpatialEnabled: Boolean = true,
    private val guildId: Long? = null,
) : AutoCloseable {
    /** The stage to use. Created on first use, off the audio thread, so guilds that never enable it pay no memory. */
    @Volatile private var wanted: SpatialStage? = null
    @Volatile private var target = 0f
    @Volatile private var closed = false
    private val retired = ConcurrentLinkedQueue<SpatialStage>()
    private val deferredRetire = ArrayList<SpatialStage>(4)

    // ---- audio-thread state ----
    /** The stage in use; it follows [wanted] once it has faded out. */
    @Volatile private var stage: SpatialStage? = null
    @Volatile private var level = 0f
    private var lastTrack: AudioTrack? = null
    private var lastRunNanos = 0L
    private var running = false
    /** Samples to feed the stage before it is audible, so its latency never opens a gap. */
    private var primeLeft = 0

    init {
        configure(enabled, intensity)
    }

    /** True while [process] would change audio, including the fade-out after disabling. */
    val isActive: Boolean get() = target > 0f || level > 0f

    /**
     * Switches the renderer (null: head model) and whether it may shape the tone. A running stage fades out
     * before the new one fades in.
     */
    fun use(next: SpatialEngine?, shapeTone: Boolean) {
        if (closed) return
        // Only the focus presets have a tone stage; the others would restart for nothing.
        if (next === engine && (shapeTone == tone || next !is FocusPreset)) {
            tone = shapeTone
            return
        }
        engine = next
        tone = shapeTone
        if (wanted != null) {
            val prev = wanted
            wanted = newStage()
            if (prev != null) retired.add(prev)
        }
    }

    private fun newStage(): SpatialStage {
        val useNative = MixerNativeLoader.isSpatialAvailable(nativeEnabled, nativeSpatialEnabled)
        return when (val e = engine) {
            null -> SpatialRenderer()
            is FocusPreset -> if (useNative) NativeFocusStage.createOrFallback(e, tone, guildId) else FocusStage(e, tone)
            is HrirSet -> if (useNative) NativeHrirStage.createOrFallback(e, guildId) else HrirStage(e)
        }
    }

    fun configure(enabled: Boolean, intensity: Float) {
        if (closed) return
        val next = if (enabled) intensity.coerceIn(0f, 1f) else 0f
        if (next > 0f && wanted == null) wanted = newStage()
        target = next
    }

    /** Renders one stereo chunk in place. Changes of the target level ramp, so toggling never clicks. */
    fun process(audio: Array<FloatArray>, offset: Int, length: Int, currentTrack: AudioTrack?) {
        if (closed) return
        val next = wanted ?: return
        if (!running) {
            val prevStage = stage
            if (prevStage != null && prevStage !== next) retired.add(prevStage)
            stage = next
        }
        val r = stage ?: return
        val now = System.nanoTime()
        // Drop a room tail left over from an earlier track; a pause or a handoff keeps it.
        val stale = currentTrack !== lastTrack && now - lastRunNanos > STALE_NANOS
        if (!running || stale) {
            r.reset()
            running = true
            level = 0f
            primeLeft = r.primeSamples
        }
        lastTrack = currentTrack
        lastRunNanos = now

        val goal = if (r === next) target else 0f
        var from = level
        var done = 0
        while (done < length) {
            val n = minOf(SpatialRenderer.MAX_BLOCK, length - done)
            val step = n.toFloat() / RAMP_SAMPLES
            val to = if (primeLeft > 0) 0f else if (abs(goal - from) <= step) goal else if (goal > from) from + step else from - step
            r.process(audio[0], audio[1], offset + done, n, from, to)
            primeLeft -= n
            from = to
            done += n
        }
        if (from == 0f && goal == 0f) {
            running = false
            if (r !== next) {
                stage = null
                retired.add(r)
            }
        }
        level = from
        drainRetired(stage, wanted)
    }

    private fun drainRetired(keepA: SpatialStage?, keepB: SpatialStage?) {
        if (retired.isEmpty() && deferredRetire.isEmpty()) return
        var i = deferredRetire.size - 1
        while (i >= 0) {
            val s = deferredRetire[i]
            if (s !== keepA && s !== keepB) {
                deferredRetire.removeAt(i)
                s.close()
            }
            i--
        }
        while (true) {
            val s = retired.poll() ?: break
            if (s !== keepA && s !== keepB) {
                s.close()
            } else if (!deferredRetire.contains(s)) {
                deferredRetire.add(s)
            }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        val w = wanted
        wanted = null
        val s = stage
        stage = null
        running = false
        w?.close()
        if (s != null && s !== w) s.close()
        while (true) {
            retired.poll()?.close() ?: break
        }
    }

    companion object {
        /** Full-scale level change takes 150 ms. */
        private const val RAMP_SAMPLES = 7200f
        private const val STALE_NANOS = 10_000_000_000L
    }
}

/** Something a guild can select to render with; shared by all guilds. */
sealed interface SpatialEngine

/** One way to render the spatial image. Audio thread only, except construction. */
internal interface SpatialStage {
    /** Input the stage needs before its output is complete. */
    val primeSamples: Int

    fun reset()

    /** Renders [n] samples (at most [SpatialRenderer.MAX_BLOCK]) in place, moving the level linearly [from] → [to]. */
    fun process(left: FloatArray, right: FloatArray, off: Int, n: Int, from: Float, to: Float)

    fun close() {}
}

/**
 * Stereo-to-binaural renderer at 48 kHz. The input itself stays in the output untouched (apart from a
 * loudness trim), which keeps vocals and bass solid and adds no latency. On top of it come virtual
 * sources, each heard by both ears through [HeadModel]:
 *
 * - surrounds at ±110°, fed with the decorrelated side signal (what differs between left and right);
 * - heights at ±45° azimuth and 50° elevation, fed with the treble and an 8 kHz "above" coloration;
 * - six early reflections of a small room;
 * - a short diffuse tail from [StereoReverb].
 *
 * Everything but the direct signal is high-passed, so bass never smears. No allocation in [process].
 */
internal class SpatialRenderer : SpatialStage {
    override val primeSamples = 0

    private class VirtualSource(val feed: Int, azimuthDeg: Double, elevationDeg: Double, delayMs: Double, val gain: Float) {
        val left = HeadModel(azimuthDeg, elevationDeg, delayMs, rightEar = false)
        val right = HeadModel(azimuthDeg, elevationDeg, delayMs, rightEar = true)
    }

    private val sources = arrayOf(
        VirtualSource(SURROUND_L, -110.0, 0.0, 11.0, 0.95f),
        VirtualSource(SURROUND_R, 110.0, 0.0, 13.7, 0.95f),
        VirtualSource(TOP_L, -45.0, 50.0, 5.3, 0.55f),
        VirtualSource(TOP_R, 45.0, 50.0, 6.4, 0.55f),
        VirtualSource(ROOM_L, -70.0, 0.0, 8.3, 0.30f),
        VirtualSource(ROOM_R, 70.0, 0.0, 9.4, 0.30f),
        VirtualSource(ROOM_R, -55.0, 0.0, 17.9, 0.22f),
        VirtualSource(ROOM_L, 55.0, 0.0, 19.6, 0.22f),
        VirtualSource(ROOM_L, -150.0, 15.0, 23.9, 0.20f),
        VirtualSource(ROOM_R, 150.0, 15.0, 27.1, 0.20f),
    )

    private val feeds = Array(FEEDS) { FloatArray(RING) }
    private var pos = 0

    private val roomHp = Array(2) { PcmBiquadFilter().apply { setHighPass(FS, 180f) } }
    private val topHp = Array(2) { PcmBiquadFilter().apply { setHighPass(FS, 2500f) } }
    private val topColor = Array(2) { PcmBiquadFilter().apply { setBandPass(FS, 8000f, 1.2) } }
    private val rearLp = Array(2) { PcmBiquadFilter().apply { setLowPass(FS, 9000f) } }
    private val decorrelate = arrayOf(AllPass(149), AllPass(211))
    private val reverb = StereoReverb().apply {
        configure(EffectParams(EffectType.REVERB, 0, 0f, ROOM_RT60_SEC, FS))
    }

    private val room = Array(2) { FloatArray(MAX_BLOCK) }
    private val top = Array(2) { FloatArray(MAX_BLOCK) }
    private val color = FloatArray(MAX_BLOCK)
    private val surround = Array(2) { FloatArray(MAX_BLOCK) }
    /** What [renderWet] added up last. */
    val wet = Array(2) { FloatArray(MAX_BLOCK) }

    override fun reset() {
        for (f in feeds) f.fill(0f)
        for (group in arrayOf(roomHp, topHp, topColor, rearLp)) for (f in group) f.reset()
        for (a in decorrelate) a.reset()
        for (s in sources) { s.left.reset(); s.right.reset() }
        reverb.reset()
    }

    override fun process(left: FloatArray, right: FloatArray, off: Int, n: Int, from: Float, to: Float) {
        renderWet(left, right, off, n)
        val wetL = wet[0]
        val wetR = wet[1]
        val trimFrom = trim(from)
        val trimTo = trim(to)
        for (i in 0 until n) {
            val t = (i + 1).toFloat() / n
            val w = from + (to - from) * t
            val g = trimFrom + (trimTo - trimFrom) * t
            left[off + i] = (left[off + i] + wetL[i] * w) * g
            right[off + i] = (right[off + i] + wetR[i] * w) * g
        }
    }

    /** Renders only the virtual sources and the tail for the next [n] samples into [wet]. */
    fun renderWet(left: FloatArray, right: FloatArray, off: Int, n: Int) {
        writeFeeds(left, right, off, n)
        val wetL = wet[0]
        val wetR = wet[1]
        wetL.fill(0f, 0, n)
        wetR.fill(0f, 0, n)
        for (s in sources) {
            s.left.renderAdd(feeds[s.feed], pos, n, s.gain, wetL)
            s.right.renderAdd(feeds[s.feed], pos, n, s.gain, wetR)
        }
        reverb.processAdd(room[0], room[1], REVERB_SEND, REVERB_SEND, n, wetL, wetR)
        pos = (pos + n) and RING_MASK
    }

    private fun writeFeeds(left: FloatArray, right: FloatArray, off: Int, n: Int) {
        roomHp[0].process(left, room[0], off, 0, n)
        roomHp[1].process(right, room[1], off, 0, n)
        for (c in 0..1) {
            topHp[c].process(room[c], top[c], length = n)
            topColor[c].process(top[c], color, length = n)
            for (i in 0 until n) top[c][i] += color[i]
        }
        for (i in 0 until n) {
            val side = (room[0][i] - room[1][i]) * 0.5f
            surround[0][i] = decorrelate[0].next(side)
            surround[1][i] = decorrelate[1].next(-side)
        }
        for (c in 0..1) rearLp[c].process(surround[c], surround[c], length = n)
        for (i in 0 until n) {
            val p = (pos + i) and RING_MASK
            for (c in 0..1) {
                feeds[ROOM_L + c][p] = room[c][i]
                feeds[SURROUND_L + c][p] = surround[c][i]
                feeds[TOP_L + c][p] = top[c][i]
            }
        }
    }

    /** Keeps loudness level as the wet signal (uncorrelated with the direct one) is added. */
    private fun trim(level: Float): Float = 1f / sqrt(1f + WET_POWER * level * level)

    companion object {
        const val MAX_BLOCK = 1024
        const val RING = 4096
        const val RING_MASK = RING - 1
        const val DENORMAL = 1e-20f
        private const val FS = 48_000
        private const val ROOM_L = 0
        private const val ROOM_R = 1
        private const val SURROUND_L = 2
        private const val SURROUND_R = 3
        private const val TOP_L = 4
        private const val TOP_R = 5
        private const val FEEDS = 6
        private const val ROOM_RT60_SEC = 0.4f
        private const val REVERB_SEND = 0.5f

        /** Wet-to-direct power ratio at level 1: between the pink-noise measurements for mono (0.6) and fully wide (1.1) input. */
        private const val WET_POWER = 0.65f
    }
}

/** Schroeder all-pass: flat spectrum, scrambled phase. */
internal class AllPass(size: Int) {
    private val buf = FloatArray(size)
    private var at = 0

    fun reset() = buf.fill(0f)

    fun next(x: Float): Float {
        val delayed = buf[at]
        var w = x + delayed * 0.5f
        if (abs(w) < SpatialRenderer.DENORMAL) w = 0f
        buf[at] = w
        at = if (at + 1 == buf.size) 0 else at + 1
        return delayed - w * 0.5f
    }
}

/**
 * The path from one virtual source to one ear, after Brown and Duda's structural spherical-head model:
 * an arrival delay (the interaural time difference) and a one-pole head-shadow shelf that brightens the
 * near ear and dulls the far one.
 */
internal class HeadModel(azimuthDeg: Double, elevationDeg: Double, delayMs: Double, rightEar: Boolean) {
    private val whole: Int
    private val frac: Float
    private val b0: Float
    private val b1: Float
    private val a1: Float
    private var x1 = 0f
    private var y1 = 0f

    init {
        val az = Math.toRadians(azimuthDeg)
        val el = Math.toRadians(elevationDeg)
        // Cosine between the source direction and this ear, which sits 100 degrees off the nose.
        val earAz = Math.toRadians(if (rightEar) 100.0 else -100.0)
        val cosine = (Math.cos(el) * Math.cos(az - earAz)).coerceIn(-1.0, 1.0)
        val incidence = Math.acos(cosine)

        val headSec = HEAD_RADIUS_M / SPEED_OF_SOUND
        val arrival = if (incidence < Math.PI / 2) -headSec * cosine else headSec * (incidence - Math.PI / 2)
        val delay = (delayMs / 1000.0 + headSec + arrival) * FS
        whole = delay.toInt()
        frac = (delay - whole).toFloat()

        val alpha = 1.05 + 0.95 * Math.cos(incidence * 180.0 / 150.0)
        val beta = 2.0 * SPEED_OF_SOUND / HEAD_RADIUS_M
        val k = 2.0 * FS
        b0 = ((alpha * k + beta) / (k + beta)).toFloat()
        b1 = ((beta - alpha * k) / (k + beta)).toFloat()
        a1 = ((beta - k) / (k + beta)).toFloat()
    }

    fun reset() {
        x1 = 0f
        y1 = 0f
    }

    /** Adds [n] samples of [ring], whose newest block starts at [start], to [out] as this ear hears them. */
    fun renderAdd(ring: FloatArray, start: Int, n: Int, gain: Float, out: FloatArray) {
        var px = x1
        var py = y1
        val base = start - whole + SpatialRenderer.RING
        for (i in 0 until n) {
            val a = ring[(base + i) and SpatialRenderer.RING_MASK]
            val b = ring[(base + i - 1) and SpatialRenderer.RING_MASK]
            val x = a + (b - a) * frac
            val y = b0 * x + b1 * px - a1 * py
            px = x
            py = y
            out[i] += y * gain
        }
        x1 = px
        y1 = if (abs(py) < SpatialRenderer.DENORMAL) 0f else py
    }

    companion object {
        private const val FS = 48_000.0
        private const val HEAD_RADIUS_M = 0.0875
        private const val SPEED_OF_SOUND = 343.0
    }
}
