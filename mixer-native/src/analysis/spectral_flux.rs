use crate::fft::{r2c_2048, scratch_len_r2c_2048, FFT_2048};
use rustfft::num_complex::Complex;
use std::f64::consts::PI;
use std::sync::OnceLock;

const HALF_FFT: usize = FFT_2048 / 2;
const INACTIVE_STD: f32 = 0.05;

#[derive(Clone, Copy, Debug)]
pub struct FluxWeights {
    pub low: f32,
    pub mid: f32,
    pub high: f32,
}

impl Default for FluxWeights {
    fn default() -> Self {
        Self {
            low: 0.40,
            mid: 0.40,
            high: 0.20,
        }
    }
}

fn symmetric_hann_2048() -> &'static [f32; FFT_2048] {
    static WINDOW: OnceLock<[f32; FFT_2048]> = OnceLock::new();
    WINDOW.get_or_init(|| {
        let mut w = [0.0_f32; FFT_2048];
        let denom = (FFT_2048 - 1) as f64;
        for (n, dst) in w.iter_mut().enumerate() {
            *dst = (0.5 * (1.0 - (2.0 * PI * n as f64 / denom).cos())) as f32;
        }
        w
    })
}

/// 3-band spectral flux matching Kotlin `SpectralFluxAnalyzer.computeSpectralFlux`.
/// Input `pcm` is planar `[ch0: frames][ch1: frames]...`.
pub fn compute_spectral_flux(
    pcm: &[f32],
    channels: usize,
    frames: usize,
    sample_rate: i32,
    weights: FluxWeights,
    pcm_scale: f32,
) -> Option<Vec<f32>> {
    if channels == 0 || frames < FFT_2048 || sample_rate <= 0 {
        return None;
    }
    if pcm.len() < channels.checked_mul(frames)? {
        return None;
    }

    let sr = sample_rate as f64;
    let hop_size = (sample_rate / 100).max(1) as usize;
    let center_offset = ((FFT_2048 - hop_size) / 2) as isize;
    let n_hops = (frames + hop_size - 1) / hop_size;
    if n_hops == 0 {
        return None;
    }

    let fft_f64 = FFT_2048 as f64;
    let low_start = ((30.0 * fft_f64 / sr).round_ties_even() as isize).max(1) as usize;
    let low_end = ((150.0 * fft_f64 / sr).round_ties_even() as isize).max(low_start as isize) as usize;
    let mid_start = low_end + 1;
    let mid_end = ((2000.0 * fft_f64 / sr).round_ties_even() as isize).max(mid_start as isize) as usize;
    let high_start = mid_end + 1;

    // At very low sample rates (e.g. 4000 Hz) Kotlin's midEnd hits 1024 and throws
    // ArrayIndexOutOfBoundsException, which BpmDetector catches to fall back to energy flux.
    if low_start >= HALF_FFT || low_end >= HALF_FFT || mid_start >= HALF_FFT || mid_end >= HALF_FFT || high_start >= HALF_FFT {
        return None;
    }

    let high_end = ((10000.0 * fft_f64 / sr).round_ties_even() as isize)
        .clamp(high_start as isize, (HALF_FFT - 1) as isize) as usize;

    let mut low_flux = vec![0.0_f32; n_hops];
    let mut mid_flux = vec![0.0_f32; n_hops];
    let mut high_flux = vec![0.0_f32; n_hops];

    let hann = symmetric_hann_2048();
    let mut input = [0.0_f32; FFT_2048];
    let mut spec = vec![Complex::default(); HALF_FFT + 1];
    let mut scratch = vec![Complex::default(); scratch_len_r2c_2048()];
    let mut curr_log_avg = [0.0_f32; HALF_FFT];
    let mut prev_log_avg = [0.0_f32; HALF_FFT];

    let norm_factor = 1024.0_f32 / FFT_2048 as f32;
    let inv_channels = 1.0_f32 / channels as f32;
    let log_scale = 10.0_f32 * norm_factor * pcm_scale;
    let frames_i = frames as isize;

    for h in 0..n_hops {
        let start = (h * hop_size) as isize - center_offset;
        curr_log_avg.fill(0.0);

        for c in 0..channels {
            let ch_pcm = &pcm[c * frames..(c + 1) * frames];
            if start >= 0 && start + FFT_2048 as isize <= frames_i {
                let s = start as usize;
                for i in 0..FFT_2048 {
                    input[i] = ch_pcm[s + i] * hann[i];
                }
            } else {
                for i in 0..FFT_2048 {
                    let idx = start + i as isize;
                    input[i] = if idx >= 0 && idx < frames_i {
                        ch_pcm[idx as usize] * hann[i]
                    } else {
                        0.0
                    };
                }
            }

            r2c_2048(&mut input, &mut spec, &mut scratch).ok()?;

            for i in 0..HALF_FFT {
                let mag = (spec[i].re * spec[i].re + spec[i].im * spec[i].im).sqrt();
                curr_log_avg[i] += (1.0_f32 + log_scale * mag).ln() * inv_channels;
            }
        }

        if h > 0 {
            let mut low = 0.0_f32;
            for k in low_start..=low_end {
                let d = curr_log_avg[k] - prev_log_avg[k];
                if d > 0.0 {
                    low += d;
                }
            }
            low_flux[h] = low;

            let mut mid = 0.0_f32;
            for k in mid_start..=mid_end {
                let d = curr_log_avg[k] - prev_log_avg[k];
                if d > 0.0 {
                    mid += d;
                }
            }
            mid_flux[h] = mid;

            let mut high = 0.0_f32;
            for k in high_start..=high_end {
                let d = curr_log_avg[k] - prev_log_avg[k];
                if d > 0.0 {
                    high += d;
                }
            }
            high_flux[h] = high;
        }

        prev_log_avg.copy_from_slice(&curr_log_avg);
    }

    let low_std = std_dev(&low_flux);
    let mid_std = std_dev(&mid_flux);
    let high_std = std_dev(&high_flux);

    if low_std < INACTIVE_STD && mid_std < INACTIVE_STD && high_std < INACTIVE_STD {
        return None;
    }

    let inv_low = if low_std >= INACTIVE_STD {
        weights.low / low_std
    } else {
        0.0
    };
    let inv_mid = if mid_std >= INACTIVE_STD {
        weights.mid / mid_std
    } else {
        0.0
    };
    let inv_high = if high_std >= INACTIVE_STD {
        weights.high / high_std
    } else {
        0.0
    };

    let mut combined = vec![0.0_f32; n_hops];
    for i in 0..n_hops {
        combined[i] = low_flux[i] * inv_low + mid_flux[i] * inv_mid + high_flux[i] * inv_high;
    }
    Some(combined)
}

fn std_dev(a: &[f32]) -> f32 {
    if a.is_empty() {
        return 0.0;
    }
    let mut sum = 0.0_f64;
    for &v in a {
        sum += v as f64;
    }
    let mean = sum / a.len() as f64;
    let mut var_acc = 0.0_f64;
    for &v in a {
        let d = v as f64 - mean;
        var_acc += d * d;
    }
    (var_acc / a.len() as f64).sqrt() as f32
}
