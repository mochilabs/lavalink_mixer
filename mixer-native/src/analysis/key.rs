use std::f64::consts::PI;
use std::sync::OnceLock;

const SOURCE_RATE: usize = 48_000;
const RATE: f64 = 12_000.0;
const WINDOW: usize = 4096;
const MAX_WINDOWS: usize = 48;

const MAJOR_PROFILE: [f64; 12] = [
    6.35, 2.23, 3.48, 2.33, 4.38, 4.09, 2.52, 5.19, 2.39, 3.66, 2.29, 2.88,
];
const MINOR_PROFILE: [f64; 12] = [
    6.33, 2.68, 3.52, 5.38, 2.60, 3.53, 2.54, 4.75, 3.98, 2.69, 3.34, 3.17,
];

#[derive(Clone, Copy, Debug, PartialEq)]
pub enum KeyStatus {
    Candidate = 0,
    EmptyAudio = 1,
    ShortWindow = 2,
    Silence = 3,
    NoTonalEnergy = 4,
    AmbiguousChroma = 5,
    AmbiguousKey = 6,
}

#[derive(Clone, Copy, Debug)]
pub struct KeyResult {
    pub status: KeyStatus,
    pub pitch_class: i32,
    pub mode: i32, // 0 = MAJOR, 1 = MINOR
    pub confidence: f32,
    pub window_end_ms: i64,
}

impl KeyResult {
    pub const fn unknown(status: KeyStatus, window_end_ms: i64) -> Self {
        Self {
            status,
            pitch_class: 0,
            mode: 0,
            confidence: 0.0,
            window_end_ms,
        }
    }
}

struct GoertzelTables {
    hann: [f64; WINDOW],
    coeffs: [f64; 36],
    pitch_classes: [usize; 36],
}

fn goertzel_tables() -> &'static GoertzelTables {
    static TABLES: OnceLock<GoertzelTables> = OnceLock::new();
    TABLES.get_or_init(|| {
        let mut hann = [0.0_f64; WINDOW];
        let denom = (WINDOW - 1) as f64;
        for (i, dst) in hann.iter_mut().enumerate() {
            *dst = 0.5 - 0.5 * (2.0 * PI * i as f64 / denom).cos();
        }
        let mut coeffs = [0.0_f64; 36];
        let mut pitch_classes = [0_usize; 36];
        for idx in 0..36 {
            let midi = 48 + idx;
            let freq = 440.0 * 2.0_f64.powf((midi as f64 - 69.0) / 12.0);
            coeffs[idx] = 2.0 * (2.0 * PI * freq / RATE).cos();
            pitch_classes[idx] = midi % 12;
        }
        GoertzelTables {
            hann,
            coeffs,
            pitch_classes,
        }
    })
}

/// Bounded chroma/profile key analysis matching Kotlin `KeyDetector.analyze`.
/// Input `pcm` is planar `[ch0: frames][ch1: frames]...`.
pub fn analyze(pcm: &[f32], channels: usize, frames: usize, max_samples: usize) -> KeyResult {
    if channels == 0 || frames == 0 || pcm.len() < channels.saturating_mul(frames) {
        return KeyResult::unknown(KeyStatus::EmptyAudio, 0);
    }
    let cap = max_samples.clamp(1, SOURCE_RATE * 60);
    let count = frames.min(cap);
    let mono_len = count / 4;
    let total_samples = mono_len * 4;

    let mut mono = vec![0.0_f32; mono_len];
    let mut sum = 0.0_f64;
    let mut energy = 0.0_f64;
    let inv_ch = 1.0_f64 / channels as f64;

    for i in 0..total_samples {
        let mut ch_sum = 0.0_f64;
        for c in 0..channels {
            let x = pcm[c * frames + i];
            ch_sum += if x.is_finite() { x as f64 } else { 0.0 };
        }
        let value = ch_sum * inv_ch;
        sum += value;
        energy += value * value;
        if (i + 1) % 4 == 0 {
            mono[i / 4] = (sum / 4.0) as f32;
            sum = 0.0;
        }
    }

    let window_end_ms = (total_samples as i64 * 1000) / SOURCE_RATE as i64;
    if count == 0 {
        return KeyResult::unknown(KeyStatus::EmptyAudio, window_end_ms);
    }
    if mono.len() < WINDOW {
        return KeyResult::unknown(KeyStatus::ShortWindow, window_end_ms);
    }
    let rms = (energy / total_samples.max(1) as f64).sqrt();
    if rms <= 0.001 {
        return KeyResult::unknown(KeyStatus::Silence, window_end_ms);
    }

    let mut res = estimate(&mono);
    res.window_end_ms = window_end_ms;
    res
}

/// Shared Goertzel chroma + Krumhansl-Schmuckler estimator matching `KeyDetector.estimate`.
pub fn estimate(mono: &[f32]) -> KeyResult {
    if mono.len() < WINDOW {
        return KeyResult::unknown(KeyStatus::ShortWindow, 0);
    }

    let tables = goertzel_tables();
    let windows = MAX_WINDOWS.min(1 + (mono.len() - WINDOW) / (WINDOW / 2));
    let mut chroma = [0.0_f64; 12];
    let mut powers = [0.0_f64; 36];

    for w in 0..windows {
        let offset = if windows == 1 {
            0
        } else {
            ((mono.len() - WINDOW) as u64 * w as u64 / (windows - 1) as u64) as usize
        };
        let slice: &[f32; WINDOW] = mono[offset..offset + WINDOW]
            .try_into()
            .expect("slice length checked above");
        compute_goertzel_powers(slice, &tables.hann, &tables.coeffs, &mut powers);
        for idx in 0..36 {
            chroma[tables.pitch_classes[idx]] += powers[idx].sqrt();
        }
    }

    let total: f64 = chroma.iter().sum();
    if total < 1e-5 {
        return KeyResult::unknown(KeyStatus::NoTonalEnergy, 0);
    }

    let mut strong_count = 0usize;
    let mut max_prob = 0.0_f64;
    for &c in &chroma {
        let p = c / total;
        if p >= 0.08 {
            strong_count += 1;
        }
        if p > max_prob {
            max_prob = p;
        }
    }
    if strong_count < 3 || max_prob < 0.12 {
        return KeyResult::unknown(KeyStatus::AmbiguousChroma, 0);
    }

    let mut best_val = f64::NEG_INFINITY;
    let mut second_val = f64::NEG_INFINITY;
    let mut best_root = 0_i32;
    let mut best_mode = 0_i32;

    for root in 0..12 {
        for (mode, profile) in [(0_i32, &MAJOR_PROFILE), (1_i32, &MINOR_PROFILE)] {
            let mut rotated = [0.0_f64; 12];
            for i in 0..12 {
                rotated[i] = profile[(i + 12 - root) % 12];
            }
            let val = correlation(&chroma, &rotated);
            if val > best_val {
                second_val = best_val;
                best_val = val;
                best_root = root as i32;
                best_mode = mode;
            } else if val > second_val {
                second_val = val;
            }
        }
    }

    let margin = best_val - second_val;
    if best_val < 0.5 || margin < 0.04 {
        return KeyResult::unknown(KeyStatus::AmbiguousKey, 0);
    }
    let confidence = (best_val * (margin / 0.2).clamp(0.0, 1.0)) as f32;
    KeyResult {
        status: KeyStatus::Candidate,
        pitch_class: best_root,
        mode: best_mode,
        confidence,
        window_end_ms: 0,
    }
}

fn correlation(a: &[f64; 12], b: &[f64; 12]) -> f64 {
    let am = a.iter().sum::<f64>() / 12.0;
    let bm = b.iter().sum::<f64>() / 12.0;
    let mut dot = 0.0_f64;
    let mut aa = 0.0_f64;
    let mut bb = 0.0_f64;
    for i in 0..12 {
        let da = a[i] - am;
        let db = b[i] - bm;
        dot += da * db;
        aa += da * da;
        bb += db * db;
    }
    if aa * bb <= 1e-12 {
        0.0
    } else {
        dot / (aa * bb).sqrt()
    }
}

#[inline]
fn compute_goertzel_powers(
    mono: &[f32; WINDOW],
    hann: &[f64; WINDOW],
    coeffs: &[f64; 36],
    out_powers: &mut [f64; 36],
) {
    #[cfg(target_arch = "x86_64")]
    {
        if is_x86_feature_detected!("avx2") && is_x86_feature_detected!("fma") {
            // SAFETY: AVX2 and FMA were detected at runtime; array sizes are fixed by the types.
            unsafe {
                goertzel_powers_avx2_fma(mono, hann, coeffs, out_powers);
            }
            return;
        }
    }
    #[cfg(target_arch = "aarch64")]
    {
        // SAFETY: NEON is a baseline AArch64 feature; array sizes are fixed by the types.
        unsafe {
            goertzel_powers_neon(mono, hann, coeffs, out_powers);
        }
        return;
    }
    #[allow(unreachable_code)]
    goertzel_powers_scalar(mono, hann, coeffs, out_powers);
}

#[inline]
fn finish_power(prev: f64, prev2: f64, coeff: f64) -> f64 {
    (prev * prev + prev2 * prev2 - coeff * prev * prev2).max(0.0)
}

#[cfg(target_arch = "x86_64")]
#[target_feature(enable = "avx2", enable = "fma")]
unsafe fn goertzel_powers_avx2_fma(
    mono: &[f32; WINDOW],
    hann: &[f64; WINDOW],
    coeffs: &[f64; 36],
    out_powers: &mut [f64; 36],
) {
    use std::arch::x86_64::*;

    // Process 12 pitches per pass (3 x __m256d = 12 f64 lanes -> 3 passes for 36 pitches).
    // Uses 13 YMM registers (3 prev + 3 prev2 + 3 coeff + 1 broadcast x + 3 next) so nothing spills.
    let zero = _mm256_setzero_pd();
    for pass in 0..3 {
        let base = pass * 12;
        let c0 = _mm256_loadu_pd(coeffs.as_ptr().add(base));
        let c1 = _mm256_loadu_pd(coeffs.as_ptr().add(base + 4));
        let c2 = _mm256_loadu_pd(coeffs.as_ptr().add(base + 8));

        let mut p0 = zero;
        let mut p1 = zero;
        let mut p2 = zero;
        let mut q0 = zero;
        let mut q1 = zero;
        let mut q2 = zero;

        for i in 0..WINDOW {
            let x = (*mono.get_unchecked(i) as f64) * *hann.get_unchecked(i);
            let xv = _mm256_set1_pd(x);

            let n0 = _mm256_sub_pd(_mm256_fmadd_pd(c0, p0, xv), q0);
            let n1 = _mm256_sub_pd(_mm256_fmadd_pd(c1, p1, xv), q1);
            let n2 = _mm256_sub_pd(_mm256_fmadd_pd(c2, p2, xv), q2);

            q0 = p0;
            q1 = p1;
            q2 = p2;
            p0 = n0;
            p1 = n1;
            p2 = n2;
        }

        let mut p_arr = [0.0_f64; 12];
        let mut q_arr = [0.0_f64; 12];
        _mm256_storeu_pd(p_arr.as_mut_ptr(), p0);
        _mm256_storeu_pd(p_arr.as_mut_ptr().add(4), p1);
        _mm256_storeu_pd(p_arr.as_mut_ptr().add(8), p2);
        _mm256_storeu_pd(q_arr.as_mut_ptr(), q0);
        _mm256_storeu_pd(q_arr.as_mut_ptr().add(4), q1);
        _mm256_storeu_pd(q_arr.as_mut_ptr().add(8), q2);

        for j in 0..12 {
            out_powers[base + j] = finish_power(p_arr[j], q_arr[j], coeffs[base + j]);
        }
    }
}

#[cfg(target_arch = "aarch64")]
unsafe fn goertzel_powers_neon(
    mono: &[f32; WINDOW],
    hann: &[f64; WINDOW],
    coeffs: &[f64; 36],
    out_powers: &mut [f64; 36],
) {
    use std::arch::aarch64::*;

    // Process 12 pitches per pass (6 x float64x2_t = 12 f64 lanes -> 3 passes for 36 pitches).
    let zero = vdupq_n_f64(0.0);
    for pass in 0..3 {
        let base = pass * 12;
        let c0 = vld1q_f64(coeffs.as_ptr().add(base));
        let c1 = vld1q_f64(coeffs.as_ptr().add(base + 2));
        let c2 = vld1q_f64(coeffs.as_ptr().add(base + 4));
        let c3 = vld1q_f64(coeffs.as_ptr().add(base + 6));
        let c4 = vld1q_f64(coeffs.as_ptr().add(base + 8));
        let c5 = vld1q_f64(coeffs.as_ptr().add(base + 10));

        let (mut p0, mut p1, mut p2, mut p3, mut p4, mut p5) = (zero, zero, zero, zero, zero, zero);
        let (mut q0, mut q1, mut q2, mut q3, mut q4, mut q5) = (zero, zero, zero, zero, zero, zero);

        for i in 0..WINDOW {
            let x = (*mono.get_unchecked(i) as f64) * *hann.get_unchecked(i);
            let xv = vdupq_n_f64(x);

            let n0 = vsubq_f64(vfmaq_f64(xv, c0, p0), q0);
            let n1 = vsubq_f64(vfmaq_f64(xv, c1, p1), q1);
            let n2 = vsubq_f64(vfmaq_f64(xv, c2, p2), q2);
            let n3 = vsubq_f64(vfmaq_f64(xv, c3, p3), q3);
            let n4 = vsubq_f64(vfmaq_f64(xv, c4, p4), q4);
            let n5 = vsubq_f64(vfmaq_f64(xv, c5, p5), q5);

            q0 = p0;
            q1 = p1;
            q2 = p2;
            q3 = p3;
            q4 = p4;
            q5 = p5;
            p0 = n0;
            p1 = n1;
            p2 = n2;
            p3 = n3;
            p4 = n4;
            p5 = n5;
        }

        let mut p_arr = [0.0_f64; 12];
        let mut q_arr = [0.0_f64; 12];
        vst1q_f64(p_arr.as_mut_ptr(), p0);
        vst1q_f64(p_arr.as_mut_ptr().add(2), p1);
        vst1q_f64(p_arr.as_mut_ptr().add(4), p2);
        vst1q_f64(p_arr.as_mut_ptr().add(6), p3);
        vst1q_f64(p_arr.as_mut_ptr().add(8), p4);
        vst1q_f64(p_arr.as_mut_ptr().add(10), p5);
        vst1q_f64(q_arr.as_mut_ptr(), q0);
        vst1q_f64(q_arr.as_mut_ptr().add(2), q1);
        vst1q_f64(q_arr.as_mut_ptr().add(4), q2);
        vst1q_f64(q_arr.as_mut_ptr().add(6), q3);
        vst1q_f64(q_arr.as_mut_ptr().add(8), q4);
        vst1q_f64(q_arr.as_mut_ptr().add(10), q5);

        for j in 0..12 {
            out_powers[base + j] = finish_power(p_arr[j], q_arr[j], coeffs[base + j]);
        }
    }
}

fn goertzel_powers_scalar(
    mono: &[f32; WINDOW],
    hann: &[f64; WINDOW],
    coeffs: &[f64; 36],
    out_powers: &mut [f64; 36],
) {
    // 4-wide unrolled scalar fallback: reads each sample 9x instead of 36x.
    for group in 0..9 {
        let base = group * 4;
        let c = [coeffs[base], coeffs[base + 1], coeffs[base + 2], coeffs[base + 3]];
        let mut p = [0.0_f64; 4];
        let mut q = [0.0_f64; 4];
        for i in 0..WINDOW {
            let x = (mono[i] as f64) * hann[i];
            for j in 0..4 {
                let next = x + c[j] * p[j] - q[j];
                q[j] = p[j];
                p[j] = next;
            }
        }
        for j in 0..4 {
            out_powers[base + j] = finish_power(p[j], q[j], c[j]);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn simd_goertzel_matches_scalar() {
        let tables = goertzel_tables();
        let mut mono = [0.0_f32; WINDOW];
        for (i, dst) in mono.iter_mut().enumerate() {
            let t = i as f64 / RATE;
            *dst = (0.3 * (2.0 * PI * 261.63 * t).sin()
                + 0.2 * (2.0 * PI * 329.63 * t).sin()
                + 0.15 * (2.0 * PI * 392.0 * t).sin()
                + 0.05 * ((i as f64 * 12.9898).sin())) as f32;
        }
        let mut scalar_out = [0.0_f64; 36];
        let mut simd_out = [0.0_f64; 36];
        goertzel_powers_scalar(&mono, &tables.hann, &tables.coeffs, &mut scalar_out);
        compute_goertzel_powers(&mono, &tables.hann, &tables.coeffs, &mut simd_out);
        for i in 0..36 {
            let diff = (scalar_out[i] - simd_out[i]).abs();
            let scale = scalar_out[i].abs().max(1.0);
            assert!(
                diff / scale < 1e-12,
                "pitch idx={i} mismatch: scalar={} simd={} diff={diff}",
                scalar_out[i],
                simd_out[i]
            );
        }
    }
}
