package io.github.mochilabs.mixer

import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager
import java.io.File
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Pins the output of the pre-automix ("simple") mix path bit for bit. Synthetic
 * PCM goes straight through [MixerFilter] with recipes the existing planner
 * produces, so no native library or decoder is involved and the hashes are
 * deterministic across platforms. Refresh the golden file only on purpose, with
 * `GOLDEN_UPDATE=1 ./gradlew test --tests '*SimpleModeGoldenTest'`.
 */
class SimpleModeGoldenTest {
    private val total = 9600L
    private val chunk = 960

    private fun mixer(id: Long): GuildMixer {
        val manager = Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(AudioPlayerManager::class.java),
        ) { _, _, _ -> throw UnsupportedOperationException("not needed") } as AudioPlayerManager
        return GuildMixer(id, manager, MixerConfig(), java.util.concurrent.Executor { it.run() })
    }

    private fun sine(freq: Double, amp: Float, n: Int, phase: Int): FloatArray =
        FloatArray(n) { amp * sin(2.0 * PI * freq * (it + phase) / 48000.0).toFloat() }

    private fun noise(seed: Long, amp: Float, n: Int): FloatArray {
        var s = seed
        return FloatArray(n) {
            s = s * 6364136223846793005L + 1442695040888963407L
            amp * (((s ushr 40).toInt() and 0xFFFF) / 32768f - 1f)
        }
    }

    private fun noSync() = BeatSyncConfig(enabled = false, targetBpm = 0f, handoffSample = total)

    private fun ramps(curve: RampCurve) = listOf(
        ParamAutomation.VolumeRamp(TrackTarget.OUTGOING, 0L, total, 1f, 0f, curve),
        ParamAutomation.VolumeRamp(TrackTarget.INCOMING, 0L, total, 0f, 1f, curve),
    )

    private val scenarios: Map<String, TransitionRecipe> = mapOf(
        "equalPower" to TransitionRecipe(TransitionStrategy.ABSOLUTE_FALLBACK, total, noSync(), ramps(RampCurve.EQUAL_POWER)),
        "linear" to TransitionRecipe(TransitionStrategy.ABSOLUTE_FALLBACK, total, noSync(), ramps(RampCurve.LINEAR)),
        "bassSwap" to TransitionRecipe(
            TransitionStrategy.PHRASE_MATCHED_BASS_SWAP, total, noSync(),
            ramps(RampCurve.EQUAL_POWER) + listOf(
                ParamAutomation.BassCut(TrackTarget.OUTGOING, atSample = total / 2, muteLow = true),
                ParamAutomation.BassCut(TrackTarget.INCOMING, atSample = 0L, muteLow = true),
                ParamAutomation.BassCut(TrackTarget.INCOMING, atSample = total / 2, muteLow = false),
            ),
        ),
        "filterSweep" to TransitionRecipe(
            TransitionStrategy.DEGRADED_FILTER_SWEEP, total, noSync(),
            ramps(RampCurve.LINEAR) + ParamAutomation.FilterCutoff(
                TrackTarget.OUTGOING, FilterType.HIGH_PASS, 0L, total, 40f, 4000f,
            ),
        ),
    )

    private fun hashScenario(id: Long, recipe: TransitionRecipe): String {
        val m = mixer(id)
        val filter = MixerFilter(m, null)
        val digest = MessageDigest.getInstance("SHA-256")
        val chunks = (total / chunk).toInt()
        m.setActiveRecipeForTest(recipe, startSample = 0L, endSample = total)
        // Feed the chunks the way the player would: sub PCM first, then main chunk.
        for (k in 0 until chunks) {
            val phase = k * chunk
            m.siphon.push(arrayOf(sine(330.0, 0.5f, chunk, phase), noise(7L + k, 0.2f, chunk)), 0, chunk)
            val input = arrayOf(
                sine(110.0, 0.6f, chunk, phase),
                sine(220.0, 0.5f, chunk, phase),
            )
            filter.process(input, 0, chunk)
            val bytes = ByteBuffer.allocate(chunk * 2 * 4)
            for (c in input.indices) for (i in 0 until chunk) bytes.putFloat(input[c][i])
            digest.update(bytes.array())
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    @Test
    fun `simple mode output matches the recorded golden hashes`() {
        val actual = scenarios.entries.mapIndexed { i, (name, recipe) -> name to hashScenario(9000L + i, recipe) }
        val file = File("src/test/resources/golden/simple-mode.txt")
        if (System.getenv("GOLDEN_UPDATE") == "1") {
            file.parentFile.mkdirs()
            file.writeText(actual.joinToString("\n", postfix = "\n") { "${it.first}=${it.second}" })
        }
        assertTrue(file.exists(), "golden file missing; record it with GOLDEN_UPDATE=1")
        val expected = file.readLines().filter { it.isNotBlank() }.associate {
            val (k, v) = it.split("=", limit = 2)
            k to v
        }
        for ((name, hash) in actual) assertEquals(expected[name], hash, "scenario $name drifted from the golden output")
        assertEquals(scenarios.keys, expected.keys)
    }

    @Test
    fun `idle passthrough leaves audio untouched`() {
        val m = mixer(9100L)
        val filter = MixerFilter(m, null)
        val input = arrayOf(sine(440.0, 0.5f, chunk, 0), sine(220.0, 0.5f, chunk, 0))
        val copy = arrayOf(input[0].copyOf(), input[1].copyOf())
        filter.process(input, 0, chunk)
        assertTrue(input[0].contentEquals(copy[0]) && input[1].contentEquals(copy[1]))
    }
}
