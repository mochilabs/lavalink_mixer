package io.github.mochilabs.mixer

import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource
import com.sedmelluq.discord.lavaplayer.player.DefaultAudioPlayerManager
import org.springframework.web.server.ResponseStatusException
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class HrirSpatialTest {
    private fun noise(seed: Int, n: Int, amp: Float = 0.1f): FloatArray {
        val r = java.util.Random(seed.toLong())
        return FloatArray(n) { (r.nextGaussian() * amp).toFloat() }
    }

    private fun power(x: FloatArray, from: Int = 0): Double {
        var s = 0.0
        for (i in from until x.size) s += x[i].toDouble() * x[i]
        return s / (x.size - from)
    }

    /** Writes a WAV; [bits] 32 means float. [extensible] uses the header multichannel tools write. */
    private fun wav(channels: Array<FloatArray>, rate: Int = 48_000, bits: Int = 32, extensible: Boolean = true): ByteArray {
        val w = bits / 8
        val fmt = if (extensible) 40 else 16
        val data = channels[0].size * channels.size * w
        val b = ByteBuffer.allocate(28 + fmt + data).order(ByteOrder.LITTLE_ENDIAN)
        val code = if (bits == 32) 3 else 1
        b.put("RIFF".toByteArray()).putInt(20 + fmt + data).put("WAVEfmt ".toByteArray()).putInt(fmt)
        b.putShort((if (extensible) 0xFFFE else code).toShort()).putShort(channels.size.toShort()).putInt(rate)
        b.putInt(rate * channels.size * w).putShort((channels.size * w).toShort()).putShort(bits.toShort())
        if (extensible) b.putShort(22).putShort(bits.toShort()).putInt(0).putShort(code.toShort()).put(ByteArray(14))
        b.put("data".toByteArray()).putInt(data)
        for (i in channels[0].indices) for (c in channels) when (bits) {
            16 -> b.putShort((c[i] * 32767).toInt().toShort())
            24 -> (c[i] * 8388607).toInt().let { b.put(it.toByte()).put((it shr 8).toByte()).put((it shr 16).toByte()) }
            else -> b.putFloat(c[i])
        }
        return b.array()
    }

    private fun <T> withFolder(files: Map<String, ByteArray>, block: (File) -> T): T {
        val dir = java.nio.file.Files.createTempDirectory("hrtf").toFile()
        try {
            for ((name, bytes) in files) File(dir, name).writeBytes(bytes)
            return block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    /** Ears hear their own side only, at [level]. */
    private fun plain(level: Float = 0.5f) =
        wav(Array(4) { c -> FloatArray(64).also { it[8] = if (c == 0 || c == 3) level else 0f } })

    @Test
    fun `convolver matches direct convolution across partitions`() {
        val n = PartitionedConvolver.BLOCK * 8
        val ir = Array(4) { noise(20 + it, 1300) }
        val x = Array(2) { noise(30 + it, n) }
        val conv = PartitionedConvolver(HrirSet(ir))
        val out = Array(2) { FloatArray(n) }
        val l = FloatArray(PartitionedConvolver.BLOCK)
        val r = FloatArray(PartitionedConvolver.BLOCK)
        for (at in 0 until n step PartitionedConvolver.BLOCK) {
            conv.process(Array(2) { x[it].copyOfRange(at, at + PartitionedConvolver.BLOCK) }, l, r)
            l.copyInto(out[0], at)
            r.copyInto(out[1], at)
        }
        for (ear in 0..1) for (i in 0 until n step 37) {
            var want = 0.0
            for (s in 0..1) for (k in 0 until minOf(1300, i + 1)) want += x[s][i - k].toDouble() * ir[s * 2 + ear][k]
            assertEquals(want.toFloat(), out[ear][i], 1e-4f, "ear $ear sample $i")
        }
    }

    @Test
    fun `HeSuVi channels land on the right speaker and ear`() {
        // Channel c carries an impulse of height (c + 1) / 100.
        val wav = wav(Array(14) { c -> FloatArray(64).also { it[10] = (c + 1) / 100f } })
        val set = HrirSet.load(wav)
        assertEquals(5, set.speakers)
        // Tone matching scales all responses alike; the largest one used belongs to channel 13.
        val peaks = set.responses.map { r -> r.maxOf { abs(it) } }
        val order = peaks.map { Math.round(it / peaks.max() * 14) - 1 }
        // FL, FR, FC, SL, SR as (left ear, right ear), after PipeWire's HeSuVi filter-chain config. The back pair is unused.
        assertEquals(listOf(0, 1, 8, 7, 6, 13, 2, 3, 10, 9), order)
    }

    @Test
    fun `every sample format decodes and other rates are resampled in place`() {
        for (bits in listOf(16, 24, 32)) for (ext in listOf(true, false)) {
            val set = HrirSet.load(wav(Array(4) { c -> FloatArray(64).also { it[8] = if (c % 2 == 0) 0.5f else -0.25f } }, bits = bits, extensible = ext))
            assertEquals(0.5f, set.responses[0][8], 1e-3f, "$bits-bit")
            assertEquals(-0.25f, set.responses[1][8], 1e-3f, "$bits-bit")
        }
        val tone = FloatArray(4410) { sin(2 * PI * 1000 * it / 44_100).toFloat() }
        val at48 = HrirSet.resample(tone, 44_100)
        assertEquals(4800, at48.size)
        for (i in 200 until 4600) assertEquals(sin(2 * PI * 1000 * i / 48_000).toFloat(), at48[i], 0.005f)
    }

    @Test
    fun `relative delays between ears survive trimming`() {
        val set = HrirSet.load(wav(Array(4) { c -> FloatArray(600).also { it[if (c == 1) 330 else 300] = 0.5f } }))
        assertEquals(30, set.responses[1].indexOfFirst { it > 0.4f } - set.responses[0].indexOfFirst { it > 0.4f })
        assertTrue(set.responses[0].size < 100, "shared lead-in is dropped")
    }

    @Test
    fun `library lists built-in presets and folder sets and rejects everything else`() {
        val files = mapOf(
            "mine.wav" to plain(), "vocal.wav" to plain(), "Focus.wav" to plain(), "stereo.wav" to wav(Array(2) { FloatArray(64) { 0.1f } }),
            "silent.wav" to wav(Array(4) { FloatArray(64) }), "junk.wav" to ByteArray(100) { 7 },
            "aura.wav" to plain(), "notes.txt" to ByteArray(1),
        )
        withFolder(files) { dir ->
            val lib = HrtfLibrary(dir)
            assertEquals(
                mapOf(
                    "aura" to "builtin", "focus" to "builtin", "vocal" to "builtin", "wide" to "builtin",
                    "mine" to "folder", "stereo" to "folder", "silent" to "folder", "junk" to "folder",
                ),
                lib.list().associate { it.name to it.source.wireName },
            )
            val mine = assertNotNull(lib.select("mine").engine)
            assertTrue(mine === lib.select("MINE").engine, "guilds share one loaded set")
            assertEquals(null, lib.select("aura").engine)
            for (bad in listOf("stereo", "silent", "junk", "nope", "../mine", "${dir.path}/mine", "")) {
                val e = assertFailsWith<IllegalArgumentException>(bad) { lib.select(bad) }
                assertFalse(e.message!!.contains(dir.path) && !bad.contains(dir.path), "leaks the server path: ${e.message}")
            }
            assertEquals("aura", lib.selectOrModel("junk").name)

            // Added and replaced files are picked up without a restart.
            File(dir, "late.wav").writeBytes(plain())
            assertNotNull(lib.select("late").engine)
            File(dir, "mine.wav").writeBytes(wav(Array(4) { FloatArray(128).also { it[8] = 0.5f } }))
            assertTrue(mine !== lib.select("mine").engine)
        }
        assertEquals(HrtfLibrary.BUILTIN, HrtfLibrary(File("/does/not/exist")).list().map { it.name })
        assertEquals(FocusPreset.WIDE, HrtfLibrary(File("/does/not/exist")).select("Wide").engine)
    }

    @Test
    fun `config default applies, and REST lists, selects, and validates HRTFs`() = withFolder(mapOf("mine.wav" to plain(), "junk.wav" to ByteArray(9))) { dir ->
        // Bound the way Spring Boot does it, which also proves the class has no unbindable property.
        val source = MapConfigurationPropertySource(mapOf("mixer.spatial-hrtf-dir" to dir.path, "mixer.spatialHrtf" to "mine"))
        val config = Binder(source).bind("mixer", MixerConfig::class.java).get()
        val manager = DefaultAudioPlayerManager()
        val plugin = MixerPlugin(manager, config)
        try {
            val handler = MixerRestHandler(plugin)
            fun patch(s: SpatialPatch) = handler.patch("1", MixerPatchRequest(spatial = s)).body!!
            assertEquals(listOf("aura", "focus", "vocal", "wide", "junk", "mine"), handler.hrtfs().body!!.hrtfs.map { it.name })
            assertEquals("mine", handler.state(1L).body!!.spatialHrtf)
            val set = patch(SpatialPatch(enabled = true, hrtf = "focus"))
            assertEquals("focus", set.spatialHrtf)
            assertEquals("focus", patch(SpatialPatch(intensity = 0.5f)).spatialHrtf, "omitting hrtf keeps it")
            for (bad in listOf("nope", "junk", "../mine")) {
                val e = assertFailsWith<ResponseStatusException> { patch(SpatialPatch(enabled = false, hrtf = bad)) }
                assertEquals(400, e.statusCode.value())
            }
            assertTrue(handler.state(1L).body!!.spatialEnabled, "a rejected request changes nothing")
            assertTrue(handler.state(1L).body!!.spatialTone, "on by default")
            assertFalse(patch(SpatialPatch(tone = false)).spatialTone)
            assertFalse(patch(SpatialPatch(hrtf = "wide")).spatialTone, "the choice outlives a preset change")
            assertEquals("mine", handler.state(2L).body!!.spatialHrtf, "guilds choose independently")
        } finally {
            plugin.destroy()
            manager.shutdown()
        }
    }

    @Test
    fun `switching the HRTF while playing fades instead of clicking or dropping out`() {
        val a = HrirSet.load(plain())
        val b = HrirSet.load(wav(Array(4) { c -> FloatArray(64).also { it[8] = if (c == 1 || c == 2) 0.5f else 0f } })) // swaps the ears
        val p = SpatialProcessor(true, 1f, a)
        val chunk = 960
        val n = chunk * 60
        val l = FloatArray(n) { 0.4f * sin(2 * PI * 200 * it / 48_000).toFloat() }
        val r = FloatArray(n)
        for (k in 0 until 60) {
            if (k == 25) p.use(b, true)
            p.process(arrayOf(l, r), k * chunk, chunk, null)
        }
        fun chunkPower(x: FloatArray, k: Int) = power(x.copyOfRange(k * chunk, (k + 1) * chunk))
        assertTrue(chunkPower(l, 24) > 100 * chunkPower(r, 24))
        assertTrue(chunkPower(r, 59) > 100 * chunkPower(l, 59), "the new set must take over")
        val worst = (1 until n).maxOf { maxOf(abs(l[it] - l[it - 1]), abs(r[it] - r[it - 1])) }
        assertTrue(worst < 0.03f, "largest step $worst") // the tone itself moves 0.0105
        for (k in 2 until 60) assertTrue(chunkPower(l, k) + chunkPower(r, k) > 0.01, "dropout in chunk $k")
    }

    @Test
    fun `upmixer sends mono to the center, wide sound to the surrounds, and panned sound to its own side`() {
        fun levels(l: FloatArray, r: FloatArray): List<Double> {
            val up = SurroundUpmixer()
            val sums = DoubleArray(SurroundUpmixer.SPEAKERS)
            val block = PartitionedConvolver.BLOCK
            for (b in 0 until l.size / block) {
                val f = up.process(arrayOf(l.copyOfRange(b * block, (b + 1) * block), r.copyOfRange(b * block, (b + 1) * block)), 1f)
                if (b > 20) for (s in sums.indices) sums[s] += power(f[s])
            }
            val total = sums.sum()
            return sums.map { it / total }
        }
        val a = noise(1, 100_000)
        val (monoFl, _, monoFc, monoSl) = levels(a, a.copyOf())
        assertTrue(monoFc > 0.8 && monoFl < 0.1 && monoSl < 0.01, "mono: FL $monoFl FC $monoFc SL $monoSl")
        val wide = levels(a, noise(2, 100_000))
        assertTrue(wide.drop(3).sum() > 0.4, "wide surround share ${wide.drop(3).sum()}")
        val panned = levels(a, FloatArray(a.size))
        assertTrue(panned[0] > 0.98, "hard left stays in the left speaker: $panned")
    }

    @Test
    fun `upmixer feeds add up to the original`() {
        val n = PartitionedConvolver.BLOCK * 100
        val common = noise(1, n)
        // Centered, wide, one-sided and out-of-phase content together, with attacks.
        val x = Array(2) { c ->
            val own = noise(2 + c, n, 0.06f)
            val anti = noise(9, n, 0.03f)
            FloatArray(n) { i -> (common[i] + own[i] + (if (c == 0) anti[i] else -anti[i])) * (if (i / 9000 % 2 == 0) 1f else 0.1f) }
        }
        val block = PartitionedConvolver.BLOCK
        val late = SurroundUpmixer.LATENCY_BLOCKS * block
        for (intensity in listOf(0f, 0.7f, 1f)) {
            val up = SurroundUpmixer()
            for (b in 0 until n / block) {
                val f = up.process(Array(2) { x[it].copyOfRange(b * block, (b + 1) * block) }, intensity)
                if (b > SurroundUpmixer.LATENCY_BLOCKS) for (c in 0..1) for (i in 0 until block) {
                    val sum = f[c][i] + f[3 + c][i] + f[2][i] * 0.70710677f + up.bass[c][i]
                    assertEquals(x[c][b * block + i - late], sum, 1e-4f, "intensity $intensity block $b")
                }
            }
        }
    }

    @Test
    fun `stage keeps loudness, starts without a gap, and leaves cleanly`() {
        // A crude HeSuVi set: near ear direct, far ear later and quieter, plus a tail.
        val file = wav(Array(14) { c ->
            val near = c in setOf(0, 2, 4, 6, 7, 9, 11, 13)
            val tail = noise(50 + c, 4000, 0.01f)
            FloatArray(4000) { i -> tail[i] * (1f - i / 4000f) + if (i == (if (near) 20 else 50)) (if (near) 0.6f else 0.3f) else 0f }
        })
        val p = SpatialProcessor(true, 0.7f, HrirSet.load(file))
        val chunk = 960
        val n = chunk * 100
        val common = noise(1, n)
        val l = noise(2, n, 0.04f).also { for (i in it.indices) it[i] += common[i] }
        val r = noise(3, n, 0.04f).also { for (i in it.indices) it[i] += common[i] }
        val inL = l.copyOf()
        val inR = r.copyOf()
        for (k in 0 until 100) {
            if (k == 70) p.configure(false, 0.7f)
            if (p.isActive) p.process(arrayOf(l, r), k * chunk, chunk, null)
            val level = 10 * log10(power(l.copyOfRange(k * chunk, (k + 1) * chunk)) / power(inL))
            assertTrue(level > -6, "chunk $k dropped to $level dB")
        }
        fun mid(x: FloatArray) = power(x.copyOfRange(20 * chunk, 70 * chunk))
        val change = 10 * log10((mid(l) + mid(r)) / (mid(inL) + mid(inR)))
        assertTrue(abs(change) < 2, "level changed by $change dB")
        for (i in 90 * chunk until n) assertEquals(inL[i], l[i])
    }
}
