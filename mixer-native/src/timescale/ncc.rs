use super::ring::PlanarRing;

/// Computes `(dot(a, b), sum(b * b))` over `a.len()` samples.
///
/// # Panics
/// If the lengths differ. The SIMD kernels read both slices through raw pointers, so this
/// must hold in release builds too.
#[inline]
pub fn dot_and_energy(a: &[f32], b: &[f32]) -> (f32, f32) {
    assert_eq!(a.len(), b.len());

    #[cfg(target_arch = "x86_64")]
    {
        if std::arch::is_x86_feature_detected!("avx2") && std::arch::is_x86_feature_detected!("fma") {
            // SAFETY: AVX2 and FMA were detected at runtime; lengths are equal (asserted above).
            return unsafe { dot_and_energy_avx2(a, b) };
        }
    }

    #[cfg(target_arch = "aarch64")]
    {
        if std::arch::is_aarch64_feature_detected!("neon") {
            // SAFETY: NEON was detected at runtime; lengths are equal (asserted above).
            return unsafe { dot_and_energy_neon(a, b) };
        }
    }

    dot_and_energy_scalar(a, b)
}

#[inline]
pub fn energy(a: &[f32]) -> f32 {
    dot_and_energy(a, a).1
}

#[inline]
fn dot_and_energy_scalar(a: &[f32], b: &[f32]) -> (f32, f32) {
    let n = a.len();
    let chunks = n / 4;
    let mut d0 = 0.0f32;
    let mut d1 = 0.0f32;
    let mut d2 = 0.0f32;
    let mut d3 = 0.0f32;
    let mut e0 = 0.0f32;
    let mut e1 = 0.0f32;
    let mut e2 = 0.0f32;
    let mut e3 = 0.0f32;
    let mut idx = 0;
    for _ in 0..chunks {
        let a0 = a[idx];
        let a1 = a[idx + 1];
        let a2 = a[idx + 2];
        let a3 = a[idx + 3];
        let b0 = b[idx];
        let b1 = b[idx + 1];
        let b2 = b[idx + 2];
        let b3 = b[idx + 3];
        d0 += a0 * b0;
        d1 += a1 * b1;
        d2 += a2 * b2;
        d3 += a3 * b3;
        e0 += b0 * b0;
        e1 += b1 * b1;
        e2 += b2 * b2;
        e3 += b3 * b3;
        idx += 4;
    }
    let mut dot = (d0 + d1) + (d2 + d3);
    let mut eng = (e0 + e1) + (e2 + e3);
    while idx < n {
        let av = a[idx];
        let bv = b[idx];
        dot += av * bv;
        eng += bv * bv;
        idx += 1;
    }
    (dot, eng)
}

#[cfg(target_arch = "x86_64")]
#[target_feature(enable = "avx2,fma")]
unsafe fn dot_and_energy_avx2(a: &[f32], b: &[f32]) -> (f32, f32) {
    use std::arch::x86_64::*;

    let n = a.len();
    let mut dot_acc = _mm256_setzero_ps();
    let mut eng_acc = _mm256_setzero_ps();
    let mut i = 0;
    let ap = a.as_ptr();
    let bp = b.as_ptr();

    while i + 16 <= n {
        let va0 = _mm256_loadu_ps(ap.add(i));
        let vb0 = _mm256_loadu_ps(bp.add(i));
        let va1 = _mm256_loadu_ps(ap.add(i + 8));
        let vb1 = _mm256_loadu_ps(bp.add(i + 8));
        dot_acc = _mm256_fmadd_ps(va0, vb0, dot_acc);
        eng_acc = _mm256_fmadd_ps(vb0, vb0, eng_acc);
        dot_acc = _mm256_fmadd_ps(va1, vb1, dot_acc);
        eng_acc = _mm256_fmadd_ps(vb1, vb1, eng_acc);
        i += 16;
    }
    while i + 8 <= n {
        let va = _mm256_loadu_ps(ap.add(i));
        let vb = _mm256_loadu_ps(bp.add(i));
        dot_acc = _mm256_fmadd_ps(va, vb, dot_acc);
        eng_acc = _mm256_fmadd_ps(vb, vb, eng_acc);
        i += 8;
    }

    let mut dot_arr = [0.0f32; 8];
    let mut eng_arr = [0.0f32; 8];
    _mm256_storeu_ps(dot_arr.as_mut_ptr(), dot_acc);
    _mm256_storeu_ps(eng_arr.as_mut_ptr(), eng_acc);
    let mut dot = dot_arr.iter().sum::<f32>();
    let mut eng = eng_arr.iter().sum::<f32>();

    while i < n {
        let av = *ap.add(i);
        let bv = *bp.add(i);
        dot += av * bv;
        eng += bv * bv;
        i += 1;
    }
    (dot, eng)
}

#[cfg(target_arch = "aarch64")]
#[target_feature(enable = "neon")]
unsafe fn dot_and_energy_neon(a: &[f32], b: &[f32]) -> (f32, f32) {
    use std::arch::aarch64::*;

    let n = a.len();
    let mut dot_acc = vdupq_n_f32(0.0);
    let mut eng_acc = vdupq_n_f32(0.0);
    let mut i = 0;
    let ap = a.as_ptr();
    let bp = b.as_ptr();

    while i + 4 <= n {
        let va = vld1q_f32(ap.add(i));
        let vb = vld1q_f32(bp.add(i));
        dot_acc = vfmaq_f32(dot_acc, va, vb);
        eng_acc = vfmaq_f32(eng_acc, vb, vb);
        i += 4;
    }

    let mut dot = vaddvq_f32(dot_acc);
    let mut eng = vaddvq_f32(eng_acc);
    while i < n {
        let av = *ap.add(i);
        let bv = *bp.add(i);
        dot += av * bv;
        eng += bv * bv;
        i += 1;
    }
    (dot, eng)
}

/// Evaluates joint multichannel NCC score with transient-aware mismatch penalty
/// and nominal-center tie-breaking.
#[inline]
fn score_candidate(
    ring: &PlanarRing,
    in_a: i64,
    cand: i64,
    search_center: i64,
    ov_len: usize,
    w_seek: i64,
    ref_energy: f64,
) -> f64 {
    let channels = ring.channels();
    let mut dot = 0.0f64;
    let mut cand_energy = 0.0f64;
    for c in 0..channels {
        let r = ring.slice_at(c, in_a, ov_len);
        let b = ring.slice_at(c, cand, ov_len);
        let (d, e) = dot_and_energy(r, b);
        dot += d as f64;
        cand_energy += e as f64;
    }

    let dist_norm = (cand - search_center).abs() as f64 / (w_seek.max(1) as f64);
    let tie = 0.005 * dist_norm * dist_norm + 1e-6 * dist_norm;
    let silence_eps = 1e-10 * (ov_len as f64) * (channels as f64);

    if ref_energy <= silence_eps {
        if cand_energy <= silence_eps {
            return -tie;
        }
        // Avoid splicing a sudden transient/signal into silence.
        let onset_pen = 0.25 * (cand_energy / (cand_energy + 1e-4 * channels as f64)).sqrt();
        return -onset_pen - tie;
    }
    if cand_energy <= silence_eps {
        return -0.25 - tie;
    }

    let denom = (ref_energy * cand_energy).sqrt();
    let ncc = (dot / denom).clamp(-1.0, 1.0);
    // Transient/envelope mismatch penalty only acts when phase alignment is weak (ncc < 1).
    let ref_rms = ref_energy.sqrt();
    let cand_rms = cand_energy.sqrt();
    let mismatch = (cand_rms - ref_rms).abs() / (cand_rms + ref_rms + 1e-9);
    let penalty = (1.0 - ncc.max(0.0)) * 0.15 * mismatch;
    ncc - penalty - tie
}

/// Finds the optimal splice position `in_b` in `[lo_abs, hi_abs]` using a single
/// joint search across all channels (guaranteeing 0-sample inter-channel skew).
pub fn find_best_splice_pos(
    ring: &PlanarRing,
    in_a: i64,
    search_center: i64,
    lo_abs: i64,
    hi_abs: i64,
    ov_len: usize,
    w_seek: i64,
) -> i64 {
    if lo_abs >= hi_abs {
        return lo_abs;
    }

    let mut ref_energy = 0.0f64;
    for c in 0..ring.channels() {
        ref_energy += energy(ring.slice_at(c, in_a, ov_len)) as f64;
    }

    // Stage 1: coarse search (step = 4), keeping top 4 distinct coarse peaks so
    // periodic sub-sample grid offsets never hide the nearest phase-locked period.
    const COARSE_STEP: i64 = 4;
    let mut top = [(search_center.clamp(lo_abs, hi_abs), f64::NEG_INFINITY); 4];

    let mut pos = lo_abs;
    while pos <= hi_abs {
        let s = score_candidate(ring, in_a, pos, search_center, ov_len, w_seek, ref_energy);
        if let Some(near_idx) = top.iter().position(|&(p, sc)| sc.is_finite() && (pos - p).abs() < 8) {
            if s > top[near_idx].1 {
                top[near_idx] = (pos, s);
                top.sort_unstable_by(|a, b| b.1.total_cmp(&a.1));
            }
        } else if s > top[3].1 {
            top[3] = (pos, s);
            top.sort_unstable_by(|a, b| b.1.total_cmp(&a.1));
        }
        pos += COARSE_STEP;
    }

    // Stage 2: fine search (+/- 4 samples, step = 1) around top coarse peaks and center.
    let mut best_pos = top[0].0;
    let mut best_score = top[0].1;

    let centers = [
        top[0].0,
        top[1].0,
        top[2].0,
        top[3].0,
        search_center.clamp(lo_abs, hi_abs),
    ];
    for &center in &centers {
        let f_lo = (center - COARSE_STEP).max(lo_abs);
        let f_hi = (center + COARSE_STEP).min(hi_abs);
        for p in f_lo..=f_hi {
            let s = score_candidate(ring, in_a, p, search_center, ov_len, w_seek, ref_energy);
            if s > best_score {
                best_score = s;
                best_pos = p;
            }
        }
    }

    best_pos
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn simd_dot_and_energy_match_scalar() {
        // Lengths around the 4/8/16-wide kernels' tails.
        for n in [0usize, 1, 3, 7, 8, 15, 16, 17, 31, 511, 512] {
            let a: Vec<f32> = (0..n).map(|i| (i as f32 * 0.37).sin()).collect();
            let b: Vec<f32> = (0..n).map(|i| (i as f32 * 0.53).cos()).collect();
            let (d, e) = dot_and_energy(&a, &b);
            let (ds, es) = dot_and_energy_scalar(&a, &b);
            assert!((d - ds).abs() < 1e-3, "n={n}: dot {d} vs {ds}");
            assert!((e - es).abs() < 1e-3, "n={n}: energy {e} vs {es}");
        }
    }

    #[test]
    #[should_panic]
    fn dot_and_energy_rejects_mismatched_lengths() {
        dot_and_energy(&[0.0; 64], &[0.0; 8]);
    }
}
