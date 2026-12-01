package io.github.mochilabs.mixer
import kotlin.test.Test
class TmpFreqTest {
    @Test fun freq() {
        val r = java.util.Random(42)
        fun feat(rms: Float, end: Float, key: KeyEstimate) = TransitionFeatures(windowStartMs = 0L, windowEndMs = 30_000L, rms = rms, rhythmicStability = 0.8f, key = key, candidates = emptyList(), endRms = end)
        val bases = listOf(TransitionStrategy.PHRASE_MATCHED_BASS_SWAP, TransitionStrategy.SHORT_BASS_SWAP, TransitionStrategy.BEATMATCHED_BLEND, TransitionStrategy.ABSOLUTE_FALLBACK, TransitionStrategy.DEGRADED_FILTER_SWEEP)
        val counts = HashMap<String, Int>()
        val elig = HashMap<String, Int>()
        var withFx = 0; var n = 0
        var history = AxisHistory.EMPTY
        repeat(4000) { i ->
            val bpm = 70f + r.nextInt(110)
            val conf = if (r.nextInt(4) == 0) 0.2f else 0.9f
            val ro = 0.05f + r.nextFloat() * 0.3f; val ri = 0.05f + r.nextFloat() * 0.3f
            val k1 = KeyEstimate.Candidate(r.nextInt(12), KeyMode.MAJOR, 0.9f); val k2 = KeyEstimate.Candidate(r.nextInt(12), KeyMode.MAJOR, 0.9f)
            val ctx = SelectorInputs(
                listOf(3000L, 5000L, 8000L)[r.nextInt(3)], bases[r.nextInt(bases.size)],
                ExtendedBeatGrid(bpm, 0L, conf), ExtendedBeatGrid(70f + r.nextInt(110), 0L, conf),
                feat(ro, if (r.nextInt(3) == 0) ro * 0.9f else 0.01f, k1), feat(ri, 0f, k2),
            )
            val a = AutomixAxisSelector.select(ctx, history, i * 7).axes
            history = AxisHistory((listOf(a.volume) + history.volume).take(5), (listOf(a.eq) + history.eq).take(5), (listOf(a.filter) + history.filter).take(5), (listOf(a.effect) + history.effect).take(5))
            n++
            if (a.filter != FilterMode.NONE || a.effect != EffectMode.NONE) withFx++
            for (k in listOf("V:" + a.volume.wireName, "E:" + a.eq.wireName, "F:" + a.filter.wireName, "X:" + a.effect.wireName)) counts.merge(k, 1, Int::plus)
            if (i % 8 == 0) {
                val seen = HashSet<String>()
                for (v in VolumeMode.entries) for (e in EqMode.entries) for (f in FilterMode.entries) for (x in EffectMode.entries) {
                    if (AutomixAxisSelector.eligible(ResolvedAxes(v, e, f, x), ctx)) { seen += "V:" + v.wireName; seen += "E:" + e.wireName; seen += "F:" + f.wireName; seen += "X:" + x.wireName }
                }
                for (s in seen) elig.merge(s, 1, Int::plus)
            }
        }
        val sb = StringBuilder("n=$n filterOrEffect=${withFx * 100 / n}%\nmode chosen% eligible%\n")
        val keys = (counts.keys + elig.keys).toSortedSet()
        keys.forEach { sb.append("%-32s %6.2f %6.1f\n".format(it, (counts[it] ?: 0) * 100.0 / n, (elig[it] ?: 0) * 100.0 / 500)) }
        java.io.File(System.getenv("FREQ_OUT") ?: "/tmp/freq.txt").writeText(sb.toString())
    }
}
