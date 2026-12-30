package io.github.mochilabs.mixer

/** FFT of two real signals at once, on top of the complex [RealFft.transform]. No allocation after construction. */
internal class PairFft(private val size: Int) {
    private val fft = RealFft(size)
    private val re = FloatArray(size)
    private val im = FloatArray(size)
    private val half = size / 2

    /** Bins 0..size/2 of the two signals: output of [forward], input of [inverse]. */
    val aRe = FloatArray(half + 1)
    val aIm = FloatArray(half + 1)
    val bRe = FloatArray(half + 1)
    val bIm = FloatArray(half + 1)

    fun forward(a: FloatArray, b: FloatArray) {
        a.copyInto(re, 0, 0, size)
        b.copyInto(im, 0, 0, size)
        fft.transform(re, im)
        for (k in 0..half) {
            val m = (size - k) and (size - 1)
            aRe[k] = (re[k] + re[m]) * 0.5f
            aIm[k] = (im[k] - im[m]) * 0.5f
            bRe[k] = (im[k] + im[m]) * 0.5f
            bIm[k] = (re[m] - re[k]) * 0.5f
        }
    }

    fun inverse(a: FloatArray, b: FloatArray) {
        for (k in 0..half) {
            val m = (size - k) and (size - 1)
            re[m] = aRe[k] + bIm[k]
            im[m] = bRe[k] - aIm[k]
            re[k] = aRe[k] - bIm[k]
            im[k] = aIm[k] + bRe[k]
        }
        // Swapping the parts turns the forward transform into the inverse one.
        fft.transform(im, re)
        val scale = 1f / size
        for (i in 0 until size) {
            a[i] = re[i] * scale
            b[i] = im[i] * scale
        }
    }
}

/**
 * Convolves every speaker feed with its two ear responses and sums them per ear: uniformly partitioned
 * overlap-save in blocks of [BLOCK] samples. The caller's buffering of one block is its only latency.
 */
internal class PartitionedConvolver(private val set: HrirSet) {
    private val fft = PairFft(SIZE)
    private val feedRe = Array(set.speakers) { FloatArray(set.partitions * BINS) }
    private val feedIm = Array(set.speakers) { FloatArray(set.partitions * BINS) }
    /** Overlap-save input per speaker (plus one silent partner for an odd count): previous block, then the new one. */
    private val window = Array(set.speakers + 1) { FloatArray(SIZE) }
    private val ears = Array(2) { FloatArray(SIZE) }
    private val sumRe = Array(2) { FloatArray(BINS) }
    private val sumIm = Array(2) { FloatArray(BINS) }
    private var newest = 0

    fun reset() {
        for (group in arrayOf(feedRe, feedIm, window)) for (f in group) f.fill(0f)
    }

    /** [feeds] holds one [BLOCK] per speaker; the ear signals land in [outL] and [outR]. */
    fun process(feeds: Array<FloatArray>, outL: FloatArray, outR: FloatArray) {
        val parts = set.partitions
        newest = if (newest == 0) parts - 1 else newest - 1
        val head = newest * BINS
        for (s in 0 until set.speakers) {
            window[s].copyInto(window[s], 0, BLOCK, SIZE)
            feeds[s].copyInto(window[s], BLOCK, 0, BLOCK)
        }
        for (s in 0 until set.speakers step 2) {
            fft.forward(window[s], window[s + 1])
            fft.aRe.copyInto(feedRe[s], head); fft.aIm.copyInto(feedIm[s], head)
            if (s + 1 < set.speakers) {
                fft.bRe.copyInto(feedRe[s + 1], head); fft.bIm.copyInto(feedIm[s + 1], head)
            }
        }
        for (ear in 0..1) {
            val yr = sumRe[ear]
            val yi = sumIm[ear]
            yr.fill(0f)
            yi.fill(0f)
            for (s in 0 until set.speakers) {
                val hr = set.specRe[s * 2 + ear]
                val hi = set.specIm[s * 2 + ear]
                val xr = feedRe[s]
                val xi = feedIm[s]
                for (p in 0 until parts) {
                    val h = p * BINS
                    val x = (if (newest + p >= parts) newest + p - parts else newest + p) * BINS
                    for (k in 0 until BINS) {
                        yr[k] += xr[x + k] * hr[h + k] - xi[x + k] * hi[h + k]
                        yi[k] += xr[x + k] * hi[h + k] + xi[x + k] * hr[h + k]
                    }
                }
            }
        }
        sumRe[0].copyInto(fft.aRe); sumIm[0].copyInto(fft.aIm)
        sumRe[1].copyInto(fft.bRe); sumIm[1].copyInto(fft.bIm)
        fft.inverse(ears[0], ears[1])
        ears[0].copyInto(outL, 0, BLOCK, SIZE)
        ears[1].copyInto(outR, 0, BLOCK, SIZE)
    }

    companion object {
        const val BLOCK = 512
        const val SIZE = BLOCK * 2
        const val BINS = BLOCK + 1
    }
}
