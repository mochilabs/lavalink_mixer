use crate::analysis::key::{self, KeyResult, KeyStatus};

const SOURCE_RATE: usize = 48_000;
const BIN_SAMPLES: usize = SOURCE_RATE / 50; // 960 (20ms)
const MAX_SAMPLES: usize = SOURCE_RATE * 62;
const SILENCE: f32 = 0.001;
const LP_ALPHA: f64 = 0.0255;

#[derive(Clone, Copy, Debug)]
struct EnergyPoint {
    position_ms: i64,
    rms: f32,
}

#[derive(Clone, Copy, Debug)]
pub struct TransitionCandidateOut {
    pub position_ms: i64,
    pub energy: f32,
}

#[derive(Clone, Debug)]
pub struct FeaturesResult {
    pub window_start_ms: i64,
    pub window_end_ms: i64,
    pub rms: f32,
    pub rhythmic_stability: Option<f32>,
    pub key: KeyResult,
    pub candidates: Vec<TransitionCandidateOut>,
    pub leading_silence_ms: i64,
    pub trailing_silence_ms: i64,
    pub phrase_confidence: f32,
    pub phrase_boundary_ms: i64,
    /// 0 = null, 1 = empty_audio, 2 = short_window, 3 = silence
    pub unknown_reason_code: i32,
    pub end_rms: f32,
    pub peak_body_rms: f32,
    pub outro_start_ms: Option<i64>,
    pub intro_drop_ms: Option<i64>,
}

/// Offline transition feature extraction matching Kotlin `TransitionFeatureAnalyzer.analyze`.
/// Input `pcm` is planar `[ch0: frames][ch1: frames]...`.
pub fn analyze(
    pcm: &[f32],
    channels: usize,
    frames: usize,
    window_start_ms: i64,
    grid_period_ms: Option<f64>,
) -> FeaturesResult {
    let count = if channels == 0 || pcm.len() < channels.saturating_mul(frames) {
        0
    } else {
        frames.min(MAX_SAMPLES)
    };
    if count == 0 {
        return FeaturesResult {
            window_start_ms,
            window_end_ms: window_start_ms,
            rms: 0.0,
            rhythmic_stability: None,
            key: KeyResult::unknown(KeyStatus::EmptyAudio, 0),
            candidates: Vec::new(),
            leading_silence_ms: 0,
            trailing_silence_ms: 0,
            phrase_confidence: 0.0,
            phrase_boundary_ms: -1,
            unknown_reason_code: 1,
            end_rms: 0.0,
            peak_body_rms: 0.0,
            outro_start_ms: None,
            intro_drop_ms: None,
        };
    }

    // Matches Kotlin `FloatArray((count + 3) / 4)` so trailing 1..3 samples leave last slot 0.0.
    let mut mono = vec![0.0_f32; (count + 3) / 4];
    let n_bins_cap = (count + BIN_SAMPLES - 1) / BIN_SAMPLES;
    let mut envelope = Vec::with_capacity(n_bins_cap);
    let mut low_envelope = Vec::with_capacity(n_bins_cap);

    let inv_ch = 1.0_f64 / channels as f64;
    let mut bin_energy = 0.0_f64;
    let mut low_bin_energy = 0.0_f64;
    let mut total_energy = 0.0_f64;
    let mut downsample_sum = 0.0_f64;
    let mut lp_state = 0.0_f64;

    for i in 0..count {
        let mut value = 0.0_f64;
        let mut power = 0.0_f64;
        for c in 0..channels {
            let raw = pcm[c * frames + i];
            let x = if raw.is_finite() { raw as f64 } else { 0.0 };
            value += x;
            power += x * x;
        }
        value *= inv_ch;
        power *= inv_ch;
        lp_state += LP_ALPHA * (value - lp_state);
        downsample_sum += value;
        bin_energy += power;
        low_bin_energy += lp_state * lp_state;
        total_energy += power;

        let sample = i + 1;
        if sample % 4 == 0 {
            mono[sample / 4 - 1] = (downsample_sum / 4.0) as f32;
            downsample_sum = 0.0;
        }
        if sample % BIN_SAMPLES == 0 {
            let pos_ms = window_start_ms + ((sample - BIN_SAMPLES) as i64 * 1000) / SOURCE_RATE as i64;
            envelope.push(EnergyPoint {
                position_ms: pos_ms,
                rms: (bin_energy / BIN_SAMPLES as f64).sqrt() as f32,
            });
            low_envelope.push(EnergyPoint {
                position_ms: pos_ms,
                rms: (low_bin_energy / BIN_SAMPLES as f64).sqrt() as f32,
            });
            bin_energy = 0.0;
            low_bin_energy = 0.0;
        }
    }

    let remainder = count % BIN_SAMPLES;
    if remainder > 0 {
        let pos_ms = window_start_ms + ((count - remainder) as i64 * 1000) / SOURCE_RATE as i64;
        envelope.push(EnergyPoint {
            position_ms: pos_ms,
            rms: (bin_energy / remainder as f64).sqrt() as f32,
        });
        low_envelope.push(EnergyPoint {
            position_ms: pos_ms,
            rms: (low_bin_energy / remainder as f64).sqrt() as f32,
        });
    }

    let rms = (total_energy / count.max(1) as f64).sqrt() as f32;
    let end = window_start_ms + (count as i64 * 1000) / SOURCE_RATE as i64;

    let leading_bins = envelope.iter().take_while(|p| p.rms <= SILENCE).count() as i64;
    let trailing_bins = envelope.iter().rev().take_while(|p| p.rms <= SILENCE).count() as i64;
    let leading = leading_bins * 20;
    let trailing = trailing_bins * 20;
    let span = end - window_start_ms;
    let leading_ms = if leading >= 100 { leading.min(span) } else { 0 };
    let trailing_ms = if trailing >= 100 { trailing.min(span) } else { 0 };

    let mut candidates: Vec<TransitionCandidateOut> = Vec::new();
    let head_points: Vec<EnergyPoint> = envelope
        .iter()
        .copied()
        .filter(|p| p.position_ms <= window_start_ms + 2000)
        .collect();
    let tail_points: Vec<EnergyPoint> = envelope
        .iter()
        .copied()
        .filter(|p| p.position_ms >= end - 2000)
        .collect();

    for mut region in [head_points, tail_points] {
        region.sort_by(|a, b| a.rms.total_cmp(&b.rms));
        let mut added = 0;
        for point in region {
            if candidates
                .iter()
                .all(|c| (c.position_ms - point.position_ms).abs() >= 500)
            {
                candidates.push(TransitionCandidateOut {
                    position_ms: point.position_ms,
                    energy: point.rms,
                });
                added += 1;
            }
            if added == 4 || candidates.len() == 8 {
                break;
            }
        }
    }
    candidates.sort_by_key(|c| c.position_ms);

    let (phrase_conf, phrase_boundary) = detect_phrase(&envelope, grid_period_ms);
    let computed_end_rms = compute_end_rms(&envelope, trailing_ms);
    let peak_body = compute_peak_body_rms(&envelope);
    let outro_start = detect_outro_start(&envelope, trailing_ms, rms, computed_end_rms, peak_body);
    let intro_drop = detect_intro_drop(&envelope, &low_envelope, leading_ms, peak_body, grid_period_ms);

    // Per cross-review #13: always invoke Rust key::estimate directly on `(count + 3) / 4` mono
    // buffer to guarantee 100% parity with Kotlin `TransitionFeatureAnalyzer`.
    let key_est = if rms <= SILENCE {
        KeyResult::unknown(KeyStatus::Silence, 0)
    } else {
        key::estimate(&mono)
    };

    let unknown_reason_code = if count < SOURCE_RATE {
        2
    } else if rms <= SILENCE {
        3
    } else {
        0
    };

    FeaturesResult {
        window_start_ms,
        window_end_ms: end,
        rms,
        rhythmic_stability: stability(&envelope, grid_period_ms),
        key: key_est,
        candidates,
        leading_silence_ms: leading_ms,
        trailing_silence_ms: trailing_ms,
        phrase_confidence: phrase_conf,
        phrase_boundary_ms: phrase_boundary,
        unknown_reason_code,
        end_rms: computed_end_rms,
        peak_body_rms: peak_body,
        outro_start_ms: outro_start,
        intro_drop_ms: intro_drop,
    }
}

fn compute_end_rms(envelope: &[EnergyPoint], trailing_silence_ms: i64) -> f32 {
    if envelope.is_empty() {
        return 0.0;
    }
    let trim_bins = ((trailing_silence_ms / 20) as isize).clamp(0, envelope.len() as isize) as usize;
    let audible_end = envelope.len().saturating_sub(trim_bins);
    if audible_end == 0 {
        return 0.0;
    }
    let from = audible_end.saturating_sub(50);
    let mut sum_sq = 0.0_f64;
    for p in &envelope[from..audible_end] {
        let r = p.rms as f64;
        sum_sq += r * r;
    }
    (sum_sq / (audible_end - from) as f64).sqrt() as f32
}

fn compute_peak_body_rms(envelope: &[EnergyPoint]) -> f32 {
    let mut audible: Vec<f32> = envelope
        .iter()
        .filter(|p| p.rms > SILENCE)
        .map(|p| p.rms)
        .collect();
    if audible.is_empty() {
        return 0.0;
    }
    audible.sort_by(|a, b| b.total_cmp(a));
    let top_count = (audible.len() / 4).max(1);
    let sum: f64 = audible[..top_count].iter().map(|&v| v as f64).sum();
    (sum / top_count as f64) as f32
}

fn detect_outro_start(
    envelope: &[EnergyPoint],
    trailing_silence_ms: i64,
    rms: f32,
    end_rms: f32,
    peak_body_rms: f32,
) -> Option<i64> {
    if envelope.len() < 100 || peak_body_rms <= SILENCE {
        return None;
    }
    if rms > 0.0 && end_rms >= rms * 0.7 {
        return None;
    }
    let trim_bins = ((trailing_silence_ms / 20) as isize).clamp(0, envelope.len() as isize) as usize;
    let audible_end = envelope.len().saturating_sub(trim_bins);
    if audible_end < 75 {
        return None;
    }
    let low_threshold = peak_body_rms * 0.35;
    let block_bins = 25;
    let mut cursor = audible_end;
    while cursor >= block_bins {
        let mut sum_sq = 0.0_f64;
        for p in &envelope[cursor - block_bins..cursor] {
            let r = p.rms as f64;
            sum_sq += r * r;
        }
        let block_rms = (sum_sq / block_bins as f64).sqrt() as f32;
        if block_rms > low_threshold {
            break;
        }
        cursor -= block_bins;
    }
    let low_tail_bins = audible_end - cursor;
    if low_tail_bins < 75 || cursor < 25 {
        return None;
    }
    Some(envelope[cursor].position_ms)
}

fn detect_intro_drop(
    envelope: &[EnergyPoint],
    low_envelope: &[EnergyPoint],
    leading_silence_ms: i64,
    peak_body_rms: f32,
    grid_period_ms: Option<f64>,
) -> Option<i64> {
    if envelope.len() < 100 || peak_body_rms <= SILENCE {
        return None;
    }
    let lead_bins = ((leading_silence_ms / 20) as isize).clamp(0, envelope.len() as isize) as usize;
    let win_bins = match grid_period_ms {
        Some(p) if p.is_finite() && p > 0.0 => ((p * 4.0 / 20.0) as isize).clamp(50, 200) as usize,
        _ => 100,
    };
    if envelope.len().saturating_sub(lead_bins) < win_bins * 2 {
        return None;
    }

    let min_post_rms = peak_body_rms * 0.65;
    let step_ratio = 1.68_f32;
    let first_rms = window_rms(envelope, lead_bins, lead_bins + win_bins);
    if first_rms >= min_post_rms * 0.92 {
        return None;
    }

    let step_bins = (win_bins / 4).max(10);
    let mut best_score = 0.0_f32;
    let mut best_pos_ms: Option<i64> = None;
    let mut i = lead_bins + win_bins;
    while i + win_bins <= envelope.len() {
        let pre_rms = window_rms(envelope, i - win_bins, i);
        let post_rms = window_rms(envelope, i, i + win_bins);
        let pre_low = window_rms(low_envelope, i - win_bins, i);
        let post_low = window_rms(low_envelope, i, i + win_bins);
        if post_rms >= min_post_rms {
            let rms_ratio = if pre_rms > SILENCE {
                post_rms / pre_rms
            } else if post_rms > SILENCE {
                10.0
            } else {
                1.0
            };
            let low_ratio = if pre_low > SILENCE {
                post_low / pre_low
            } else if post_low > SILENCE {
                10.0
            } else {
                1.0
            };
            let max_ratio = rms_ratio.max(low_ratio);
            if max_ratio >= step_ratio {
                let score = max_ratio * (post_rms / peak_body_rms);
                if score > best_score {
                    best_score = score;
                    best_pos_ms = Some(envelope[i].position_ms);
                }
            }
        }
        i += step_bins;
    }
    best_pos_ms
}

fn window_rms(env: &[EnergyPoint], from: usize, to: usize) -> f32 {
    if to <= from {
        return 0.0;
    }
    let mut sum_sq = 0.0_f64;
    for p in &env[from..to] {
        let r = p.rms as f64;
        sum_sq += r * r;
    }
    (sum_sq / (to - from) as f64).sqrt() as f32
}

fn detect_phrase(envelope: &[EnergyPoint], grid_period_ms: Option<f64>) -> (f32, i64) {
    let period_ms = match grid_period_ms {
        Some(p) if p.is_finite() && p > 0.0 => p,
        _ => return (0.0, -1),
    };
    if envelope.len() < 40 {
        return (0.0, -1);
    }
    let bar_ms = 4.0 * period_ms;
    let start_ms = envelope.first().map(|p| p.position_ms).unwrap_or(0);
    let end_ms = envelope.last().map(|p| p.position_ms).unwrap_or(0);
    if ((end_ms - start_ms) as f64) < bar_ms * 4.0 {
        return (0.0, -1);
    }

    let mut best_contrast = 0.0_f32;
    let mut best_boundary = -1_i64;
    let check_window = (bar_ms * 2.0) as i64;
    let step = bar_ms as i64;
    if step <= 0 {
        return (0.0, -1);
    }

    let mut t = start_ms + check_window;
    while t <= end_ms - check_window {
        let mut pre_sum = 0.0_f64;
        let mut pre_cnt = 0_usize;
        let mut post_sum = 0.0_f64;
        let mut post_cnt = 0_usize;
        for p in envelope {
            if p.position_ms >= t - check_window && p.position_ms < t {
                pre_sum += p.rms as f64;
                pre_cnt += 1;
            } else if p.position_ms >= t && p.position_ms <= t + check_window {
                post_sum += p.rms as f64;
                post_cnt += 1;
            }
        }
        if pre_cnt > 0 && post_cnt > 0 {
            let pre_rms = pre_sum / pre_cnt as f64;
            let post_rms = post_sum / post_cnt as f64;
            let max_rms = pre_rms.max(post_rms);
            if max_rms > 0.01 {
                let contrast = ((post_rms - pre_rms).abs() / max_rms) as f32;
                if contrast > best_contrast {
                    best_contrast = contrast;
                    best_boundary = t;
                }
            }
        }
        t += step;
    }
    (best_contrast.clamp(0.0, 1.0), best_boundary)
}

fn stability(envelope: &[EnergyPoint], grid_period_ms: Option<f64>) -> Option<f32> {
    let period_ms = match grid_period_ms {
        Some(p) if p.is_finite() && p > 0.0 => p,
        _ => return None,
    };
    let lag = ((period_ms / 20.0) as isize).max(1) as usize;
    if envelope.len() < lag * 4 {
        return None;
    }
    let mean = envelope.iter().map(|p| p.rms as f64).sum::<f64>() / envelope.len() as f64;
    let mut dot = 0.0_f64;
    let mut a_power = 0.0_f64;
    let mut b_power = 0.0_f64;
    for i in lag..envelope.len() {
        let a = envelope[i].rms as f64 - mean;
        let b = envelope[i - lag].rms as f64 - mean;
        dot += a * b;
        a_power += a * a;
        b_power += b * b;
    }
    if a_power * b_power < 1e-12 {
        return None;
    }
    Some((dot / (a_power * b_power).sqrt()).clamp(0.0, 1.0) as f32)
}
