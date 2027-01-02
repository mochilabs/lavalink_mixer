use crate::analysis::spectral_flux::{compute_spectral_flux, FluxWeights};
use std::collections::{BTreeMap, BTreeSet, HashSet};
use std::f64::consts::PI;

const FRAMES_PER_SECOND: i32 = 100;
const HOP_MS: f64 = 1000.0 / FRAMES_PER_SECOND as f64;
const MIN_REL_FLUX_MS: f64 = 0.02;
const PRIOR_CENTER_BPM: f64 = 120.0;
const PRIOR_SIGMA_OCT: f64 = 1.0;
const SPECTRAL_REFERENCE_RMS: f64 = 0.1;
const SPECTRAL_ONSET_BIAS_HOPS: f64 = 1.15;
const ACCENT_PREROLL_HOPS: f64 = 2.0;
const SUBDIVISION_CONTRAST_CENTER: f64 = 0.48;
const SUBDIVISION_CONTRAST_GAIN: f64 = 15.0;
const SUBDIVISION_PRIOR_SIGMA_OCT: f64 = 0.5;
const SUBDIVISION_PERIOD_TOLERANCE: f64 = 0.03;
const SUBDIVISION_MIN_ACCENT_RATIO: f32 = 0.8;
const SUBDIVISION_MIN_OFF_SHARE: f64 = 0.25;
const SUBDIVISION_MIN_FAST_BPM: f64 = 155.0;
const SNAP_MAX_DELTA_BPM: f64 = 0.15;
const SNAP_MIN_ONSETS: usize = 8;
const SNAP_MIN_BEAT_SPAN: f64 = 12.0;
const SNAP_RMS_FACTOR: f64 = 1.2;
const SNAP_RMS_SLACK_HOPS: f64 = 0.1;
const DETREND_HALF_WINDOW: usize = 50;
const ADAPTIVE_HALF_WINDOW: usize = 250;

#[derive(Clone, Copy, Debug)]
struct Onset {
    hop: f64,
    weight: f64,
    salience: f64,
}

#[derive(Clone, Copy, Debug)]
struct AssignedOnset {
    beat: f64,
    hop: f64,
    weight: f64,
}

struct GridFit {
    period: f64,
    phase: f64,
    phase_raw: f64,
    assigned: Vec<AssignedOnset>,
}

#[derive(Clone, Copy, Debug)]
pub struct BpmDetection {
    pub bpm: f32,
    pub confidence: f32,
    pub first_beat_idx: i32,
    pub phase_hops: f64,
    pub downbeat_hop_offset: f64,
    pub downbeat_confidence: f32,
    pub is_non_44_meter: bool,
}

/// Full beat/tempo detection matching Kotlin `BpmDetector.detect`.
/// Input `pcm` is planar `[ch0: frames][ch1: frames]...`.
pub fn detect(
    pcm: &[f32],
    channels: usize,
    frames: usize,
    sample_rate: i32,
    min_bpm: f32,
    max_bpm: f32,
) -> Option<BpmDetection> {
    if channels == 0 || frames == 0 || sample_rate <= 0 || min_bpm <= 0.0 || max_bpm < min_bpm {
        return None;
    }
    if pcm.len() < channels.checked_mul(frames)? {
        return None;
    }

    let mut env = envelope(pcm, channels, frames, sample_rate);
    let n = env.len();
    if n < 8 {
        return None;
    }

    let mean_env = env.iter().map(|&v| v as f64).sum::<f64>() / n as f64;
    if mean_env < 1e-9 {
        return None;
    }
    let inv_mean = (1.0 / mean_env) as f32;
    for v in env.iter_mut() {
        *v *= inv_mean;
    }

    let mut energy_flux = vec![0.0_f32; n];
    for i in 1..n {
        let d = env[i] - env[i - 1];
        if d > 0.0 {
            energy_flux[i] = d;
        }
    }
    let (e_detrended, e_variance) = detrend(&energy_flux);
    if e_variance / (n as f64) < MIN_REL_FLUX_MS {
        return None;
    }

    let pcm_scale = (SPECTRAL_REFERENCE_RMS / mean_env.sqrt()) as f32;
    let spec_flux = compute_spectral_flux(
        pcm,
        channels,
        frames,
        sample_rate,
        FluxWeights::default(),
        pcm_scale,
    );

    let (_, e_std) = stats(&energy_flux);
    let flux: Vec<f32> = if let Some(ref sf_vec) = spec_flux {
        let (_, s_std) = stats(sf_vec);
        let inv_e = if e_std > 1e-4 { 1.0 / e_std } else { 0.0 };
        let inv_s = if s_std > 1e-4 { 1.0 / s_std } else { 0.0 };
        (0..n)
            .map(|i| {
                let ef = energy_flux[i] * inv_e;
                let sf = if i < sf_vec.len() {
                    sf_vec[i] * inv_s
                } else {
                    0.0
                };
                0.30 * ef + 0.70 * sf
            })
            .collect()
    } else {
        energy_flux.clone()
    };

    let (g_mean, g_std) = stats(&flux);
    if g_std <= 1e-4 {
        return None;
    }

    let min_threshold = (g_mean + 0.5 * g_std).max(0.05);
    let threshold = adaptive_threshold(&flux, min_threshold);

    let (e_g_mean, e_g_std) = stats(&energy_flux);
    let e_min_threshold = (e_g_mean + 0.5 * e_g_std).max(0.005);
    let e_threshold = adaptive_threshold(&energy_flux, e_min_threshold);

    let mut first_beat_idx: i32 = -1;
    for i in 0..n {
        if energy_flux[i] > e_threshold[i] {
            first_beat_idx = i as i32;
            break;
        }
    }

    let min_lag = (((60_000.0 / max_bpm as f64) / HOP_MS) as i32).max(1) as usize;
    let max_lag = (((60_000.0 / min_bpm as f64) / HOP_MS) as i32).min((n / 2) as i32);
    if max_lag < min_lag as i32 {
        return None;
    }
    let max_lag = max_lag as usize;

    let (detrended, variance) = detrend(&flux);
    if variance <= 0.0 {
        return None;
    }

    let mut scores = vec![0.0_f32; max_lag + 1];
    let mut best_lag: usize = 0;
    let mut best_corr = -1.0_f32;
    for lag in min_lag..=max_lag {
        let s = normalized_correlation(&detrended, variance, lag) as f32;
        scores[lag] = s;
        if s > best_corr {
            best_corr = s;
            best_lag = lag;
        }
    }
    if best_lag == 0 {
        return None;
    }

    let onset_bias = if spec_flux.is_some() {
        SPECTRAL_ONSET_BIAS_HOPS
    } else {
        0.0
    };
    let mut onsets = extract_onsets(&flux, &threshold, onset_bias);
    measure_onset_salience(pcm, channels, frames, sample_rate, &mut onsets, min_lag);

    let mut raw_candidates = HashSet::new();
    raw_candidates.insert(best_lag);
    raw_candidates.insert(best_lag * 2);
    raw_candidates.insert((best_lag as f64 / 2.0).round_ties_even() as usize);

    let mut energy_best_lag = min_lag;
    let mut energy_best_corr = f64::NEG_INFINITY;
    for lag in min_lag..=max_lag {
        let c = normalized_correlation(&e_detrended, e_variance, lag);
        if c > energy_best_corr {
            energy_best_corr = c;
            energy_best_lag = lag;
        }
    }
    raw_candidates.insert(energy_best_lag);
    raw_candidates.insert(energy_best_lag * 2);
    raw_candidates.insert((energy_best_lag as f64 / 2.0).round_ties_even() as usize);

    for lag in min_lag..=max_lag {
        let left = if lag > min_lag { scores[lag - 1] } else { -1.0 };
        let right = if lag < max_lag { scores[lag + 1] } else { -1.0 };
        if scores[lag] > left && scores[lag] >= right {
            raw_candidates.insert(lag);
        }
    }

    let mut candidate_lags = BTreeSet::new();
    for l in raw_candidates {
        if l >= min_lag && l <= max_lag {
            candidate_lags.insert(l);
        }
        let d = l * 2;
        if d >= min_lag && d <= max_lag {
            candidate_lags.insert(d);
        }
    }
    if candidate_lags.is_empty() {
        return None;
    }

    let mut merged: Vec<(usize, f32)> = Vec::new();
    for lag in candidate_lags {
        let corr = normalized_correlation(&detrended, variance, lag) as f32;
        if let Some(last) = merged.last_mut() {
            if lag - last.0 <= 1 {
                if corr > last.1 {
                    *last = (lag, corr);
                }
                continue;
            }
        }
        merged.push((lag, corr));
    }

    let candidates: Vec<(usize, f32)> = merged
        .into_iter()
        .map(|(lag, _)| (lag, sample_confidence(&detrended, variance, lag)))
        .collect();

    let mut accents = vec![0.0_f32; n];
    for onset in &onsets {
        let center = onset.hop as isize;
        let lo = (center - 3).max(0) as usize;
        let hi = (center + 3).min((n - 1) as isize);
        if hi >= lo as isize {
            for i in lo..=(hi as usize) {
                let dist = i as f64 - onset.hop;
                accents[i] += (onset.salience * (-0.5 * dist * dist).exp()) as f32;
            }
        }
    }
    let (accent_signal, accent_variance) = detrend(&accents);

    // Ordered maps: ties between lags must resolve to the shortest one, as in Kotlin.
    let mut candidate_grids: BTreeMap<usize, (f64, f64, f32)> = BTreeMap::new();
    let mut accent_confs: BTreeMap<usize, f32> = BTreeMap::new();
    for &(lag, conf) in &candidates {
        let refined = refine_lag(&detrended, variance, lag, min_lag, max_lag);
        let supported = supported_onset_period(&onsets, lag, refined).unwrap_or(refined);
        candidate_grids.insert(lag, optimize_phase_and_period(&onsets, supported));
        let a_conf = if accent_variance > 0.0 {
            sample_confidence(&accent_signal, accent_variance, lag)
        } else {
            conf
        };
        accent_confs.insert(lag, a_conf);
    }

    let mut scored_lag = best_lag;
    let mut best_score = f64::NEG_INFINITY;
    for &(lag, _conf) in &candidates {
        let a_conf = accent_confs[&lag] as f64;
        let (period, phase, _) = candidate_grids[&lag];
        let coverage = accent_coverage(&onsets, period, phase);
        let score = a_conf * coverage * tempo_prior(60_000.0 / (lag as f64 * HOP_MS));
        if score > best_score {
            best_score = score;
            scored_lag = lag;
        }
    }

    let chosen_lag = if candidate_grids.contains_key(&scored_lag) {
        resolve_subdivision(scored_lag, &onsets, &candidate_grids, &accent_confs)
    } else {
        scored_lag
    };

    let energy_conf = sample_confidence(&e_detrended, e_variance, chosen_lag);
    let spec_conf = sample_confidence(&detrended, variance, chosen_lag);
    let raw_conf = energy_conf.max(spec_conf);
    let chosen_conf = if onsets.len() < 4 { 0.0 } else { raw_conf };

    let &(refined_period, phase_hops, _) = candidate_grids.get(&chosen_lag)?;
    let bpm = (60_000.0 / (refined_period * HOP_MS)) as f32;

    let lag3 = (3.0 * refined_period).round_ties_even() as isize;
    let lag4 = (4.0 * refined_period).round_ties_even() as isize;
    let lag6 = (6.0 * refined_period).round_ties_even() as isize;
    let lag8 = (8.0 * refined_period).round_ties_even() as isize;

    let corr_if_valid = |lag: isize| -> f64 {
        if lag >= 1 && (lag as usize) < n && accent_variance > 0.0 {
            normalized_correlation(&accent_signal, accent_variance, lag as usize)
        } else {
            0.0
        }
    };
    let r3 = corr_if_valid(lag3);
    let r6 = corr_if_valid(lag6);
    let r4 = corr_if_valid(lag4);
    let r8 = corr_if_valid(lag8);

    let triple_score = r3.max(0.0) + r6.max(0.0);
    let quad_score = r4.max(0.0) + r8.max(0.0);
    let is_non_44 = triple_score > 1.25 * quad_score && r3 > 0.35;

    let mut best_downbeat_hop = phase_hops;
    let mut downbeat_conf = 0.0_f32;

    if !is_non_44 && !onsets.is_empty() {
        let bar_hops = 4.0 * refined_period;
        let mut phase_scores = [0.0_f64; 4];
        let mut phase_counts = [0_usize; 4];
        let tol_hops = (1.5_f64).max(refined_period * 0.25);

        for onset in &onsets {
            let raw_offset = (onset.hop - phase_hops) % bar_hops;
            let norm_offset = (raw_offset + bar_hops) % bar_hops;
            for p in 0..4 {
                let target = p as f64 * refined_period;
                let dist = (norm_offset - target).abs();
                let circular_dist = dist.min(bar_hops - dist);
                if circular_dist <= tol_hops {
                    let weight = 1.0 - (circular_dist / tol_hops);
                    phase_scores[p] += onset.salience * weight;
                    phase_counts[p] += 1;
                }
            }
        }

        for p in 0..4 {
            if phase_counts[p] > 0 {
                phase_scores[p] /= phase_counts[p] as f64;
            }
        }

        let mut best_phase = 0;
        let mut best_p_score = phase_scores[0];
        for p in 1..4 {
            if phase_scores[p] > best_p_score {
                best_p_score = phase_scores[p];
                best_phase = p;
            }
        }
        let sum_scores: f64 = phase_scores.iter().sum();
        let other_mean = (sum_scores - best_p_score) / 3.0;
        if best_p_score > 1e-4 && other_mean > 1e-4 {
            let contrast = ((best_p_score - other_mean) / other_mean).clamp(0.0, 1.0);
            downbeat_conf = (chosen_conf as f64 * contrast).clamp(0.0, 1.0) as f32;
        }
        best_downbeat_hop = phase_hops + best_phase as f64 * refined_period;
    }

    Some(BpmDetection {
        bpm,
        confidence: chosen_conf,
        first_beat_idx,
        phase_hops,
        downbeat_hop_offset: best_downbeat_hop,
        downbeat_confidence: downbeat_conf,
        is_non_44_meter: is_non_44,
    })
}

fn adaptive_threshold(signal: &[f32], min_threshold: f32) -> Vec<f32> {
    let n = signal.len();
    let mut prefix = vec![0.0_f64; n + 1];
    let mut prefix_sq = vec![0.0_f64; n + 1];
    for i in 0..n {
        let v = signal[i] as f64;
        prefix[i + 1] = prefix[i] + v;
        prefix_sq[i + 1] = prefix_sq[i] + v * v;
    }
    let mut out = vec![0.0_f32; n];
    for i in 0..n {
        let lo = i.saturating_sub(ADAPTIVE_HALF_WINDOW);
        let hi = (i + ADAPTIVE_HALF_WINDOW).min(n - 1);
        let len = (hi - lo + 1) as f64;
        let m = (prefix[hi + 1] - prefix[lo]) / len;
        let v = ((prefix_sq[hi + 1] - prefix_sq[lo]) / len - m * m).max(0.0);
        let s = v.sqrt();
        out[i] = ((m + 1.5 * s) as f32).max(min_threshold);
    }
    out
}

fn supported_onset_period(onsets: &[Onset], lag: usize, auto_refined_lag: f64) -> Option<f64> {
    if onsets.len() < 4 {
        return None;
    }
    let center = auto_refined_lag;
    let tol = (1.5_f64).max(lag as f64 * 0.05);

    let mut pairs: Vec<(f64, f64)> = Vec::new();
    let mut total_weight = 0.0_f64;
    for i in 0..onsets.len() {
        let o1 = onsets[i];
        for o2 in &onsets[i + 1..] {
            let diff = o2.hop - o1.hop;
            if diff > center + tol {
                break;
            }
            if (diff - center).abs() <= tol {
                let w = o1.weight.min(o2.weight);
                pairs.push((diff, w));
                total_weight += w;
            }
        }
    }
    if pairs.len() < 4 {
        return None;
    }

    pairs.sort_by(|a, b| a.0.total_cmp(&b.0));
    let half_weight = total_weight / 2.0;
    let mut acc = 0.0_f64;
    let mut median = pairs[0].0;
    for &(d, w) in &pairs {
        acc += w;
        if acc >= half_weight {
            median = d;
            break;
        }
    }

    if (median - auto_refined_lag).abs() > auto_refined_lag * 0.05 {
        Some(auto_refined_lag)
    } else {
        Some(median)
    }
}

fn resolve_subdivision(
    fast_lag: usize,
    onsets: &[Onset],
    grids: &BTreeMap<usize, (f64, f64, f32)>,
    accent_confs: &BTreeMap<usize, f32>,
) -> usize {
    let &(fast_period, fast_phase, _) = &grids[&fast_lag];
    let fast_bpm = 60_000.0 / (fast_period * HOP_MS);
    if fast_bpm < SUBDIVISION_MIN_FAST_BPM {
        return fast_lag;
    }
    let fast_accent = accent_confs[&fast_lag];

    let mut slow_lag: Option<usize> = None;
    let mut best_slow_accent = f32::NEG_INFINITY;
    for (&lag, &(period, _, _)) in grids {
        if lag != fast_lag && (period / fast_period - 2.0).abs() <= 2.0 * SUBDIVISION_PERIOD_TOLERANCE
        {
            let ac = accent_confs[&lag];
            if ac > best_slow_accent {
                best_slow_accent = ac;
                slow_lag = Some(lag);
            }
        }
    }
    let slow_lag = match slow_lag {
        Some(l) => l,
        None => return fast_lag,
    };
    if accent_confs[&slow_lag] < SUBDIVISION_MIN_ACCENT_RATIO * fast_accent {
        return fast_lag;
    }

    let slow_period = 2.0 * fast_period;
    let c1 = half_beat_contrast(onsets, slow_period, fast_phase);
    let c2 = half_beat_contrast(onsets, slow_period, fast_phase + fast_period);
    let chosen = match (c1, c2) {
        (Some(a), Some(b)) => {
            if a.0 <= b.0 {
                a
            } else {
                b
            }
        }
        (Some(a), None) => a,
        (None, Some(b)) => b,
        (None, None) => return fast_lag,
    };
    let (ratio, off_share) = chosen;
    if off_share < SUBDIVISION_MIN_OFF_SHARE {
        return fast_lag;
    }
    let slow_bpm = fast_bpm / 2.0;
    let log_prior_ratio = log_pair_prior(slow_bpm) - log_pair_prior(fast_bpm);
    let evidence = SUBDIVISION_CONTRAST_GAIN * (SUBDIVISION_CONTRAST_CENTER - ratio) + log_prior_ratio;
    if evidence > 0.0 {
        slow_lag
    } else {
        fast_lag
    }
}

fn half_beat_contrast(onsets: &[Onset], period: f64, phase: f64) -> Option<(f64, f64)> {
    let tolerance = (1.5_f64).max(period * 0.10);
    let mut on_sum = 0.0_f64;
    let mut on_count = 0.0_f64;
    let mut off_sum = 0.0_f64;
    let mut off_count = 0.0_f64;

    for onset in onsets {
        let offset = ((onset.hop - phase) % period + period) % period;
        let beat_dist = offset.min(period - offset);
        let half_dist = (offset - period / 2.0).abs();
        if beat_dist < tolerance {
            let c = (PI * beat_dist / (2.0 * tolerance)).cos();
            let kernel = c * c;
            on_sum += kernel * onset.weight;
            on_count += kernel;
        } else if half_dist < tolerance {
            let c = (PI * half_dist / (2.0 * tolerance)).cos();
            let kernel = c * c;
            off_sum += kernel * onset.weight;
            off_count += kernel;
        }
    }
    if on_count <= 0.0 || on_sum <= 0.0 || off_count <= 0.0 {
        return None;
    }
    Some(((off_sum / off_count) / (on_sum / on_count), off_count / (on_count + off_count)))
}

fn log_pair_prior(bpm: f64) -> f64 {
    let oct = (bpm / PRIOR_CENTER_BPM).ln() / 2.0_f64.ln();
    -0.5 * (oct / SUBDIVISION_PRIOR_SIGMA_OCT) * (oct / SUBDIVISION_PRIOR_SIGMA_OCT)
}

fn accent_coverage(onsets: &[Onset], period: f64, phase: f64) -> f64 {
    let total: f64 = onsets.iter().map(|o| o.salience).sum();
    if total <= 0.0 {
        return 0.0;
    }
    let tolerance = (1.5_f64).max(period * 0.10);
    let mut covered = 0.0_f64;
    for onset in onsets {
        let offset = ((onset.hop - phase) % period + period) % period;
        let dist = offset.min(period - offset);
        if dist < tolerance {
            let c = (PI * dist / (2.0 * tolerance)).cos();
            covered += onset.salience * c * c;
        }
    }
    covered / total
}

fn measure_onset_salience(
    pcm: &[f32],
    channels: usize,
    frames: usize,
    sample_rate: i32,
    onsets: &mut [Onset],
    shortest_period_hops: usize,
) {
    let hop_samples = (sample_rate / FRAMES_PER_SECOND).max(1) as usize;
    let starts: Vec<usize> = onsets
        .iter()
        .map(|o| ((o.hop - ACCENT_PREROLL_HOPS) * hop_samples as f64).max(0.0) as usize)
        .collect();
    let block_size = (hop_samples / 4).max(1);
    let inv_channels = 1.0_f64 / channels as f64;
    let hop_samples_f = hop_samples as f64;

    for idx in 0..onsets.len() {
        let start = starts[idx];
        let max_end = start.saturating_add(shortest_period_hops.saturating_mul(hop_samples));
        let next_start = starts.get(idx + 1).copied().unwrap_or(usize::MAX);
        let end = max_end.min(next_start).min(frames);

        let mut block_energy = 0.0_f64;
        let mut block_samples = 0_usize;
        let mut area = 0.0_f64;
        let mut peak = 0.0_f64;

        let mut finish_block = |be: &mut f64, bs: &mut usize| {
            if *bs == 0 {
                return;
            }
            let rms = (*be / *bs as f64).sqrt();
            area += rms * *bs as f64;
            if rms > peak {
                peak = rms;
            }
            *be = 0.0;
            *bs = 0;
        };

        if start < end {
            for i in start..end {
                let mut e = 0.0_f64;
                for c in 0..channels {
                    let s = pcm[c * frames + i] as f64;
                    e += s * s;
                }
                block_energy += e * inv_channels;
                block_samples += 1;
                if block_samples == block_size {
                    finish_block(&mut block_energy, &mut block_samples);
                }
            }
        }
        finish_block(&mut block_energy, &mut block_samples);

        let duration_hops = if peak > 0.0 {
            area / (peak * hop_samples_f)
        } else {
            0.0
        };
        let w = onsets[idx].weight;
        onsets[idx].salience = duration_hops * w / (1.0 + w);
    }
}

fn extract_onsets(flux: &[f32], threshold: &[f32], bias: f64) -> Vec<Onset> {
    let mut onsets = Vec::new();
    let mut i = 0;
    while i < flux.len() {
        if flux[i] <= threshold[i] {
            i += 1;
            continue;
        }
        let mut sum_weight = 0.0_f64;
        let mut sum_pos = 0.0_f64;
        while i < flux.len() && flux[i] > threshold[i] {
            let w = ((flux[i] - threshold[i]) / threshold[i]) as f64;
            sum_weight += w;
            sum_pos += i as f64 * w;
            i += 1;
        }
        if sum_weight > 0.0 {
            onsets.push(Onset {
                hop: sum_pos / sum_weight + bias,
                weight: sum_weight,
                salience: sum_weight,
            });
        }
    }
    onsets
}

fn optimize_phase_and_period(onsets: &[Onset], initial_period: f64) -> (f64, f64, f32) {
    if onsets.is_empty() || initial_period <= 0.0 {
        return (initial_period, 0.0, 0.0);
    }
    let total_weight: f64 = onsets.iter().map(|o| o.weight).sum();
    if total_weight <= 0.0 {
        return (initial_period, 0.0, 0.0);
    }

    let tolerance = (1.5_f64).max(initial_period * 0.10);
    let mut best_phi = 0.0_f64;
    let mut best_score = -1.0_f64;
    let steps = ((initial_period * 10.0) as usize).max(1);
    for step in 0..steps {
        let phi = step as f64 * 0.1;
        let mut score = 0.0_f64;
        for o in onsets {
            let offset = (o.hop - phi) % initial_period;
            let norm_offset = (offset + initial_period) % initial_period;
            let dist = norm_offset.min(initial_period - norm_offset);
            if dist < tolerance {
                let c = (PI * dist / (2.0 * tolerance)).cos();
                score += o.weight * c * c;
            }
        }
        if score > best_score {
            best_score = score;
            best_phi = phi;
        }
    }
    let alignment_ratio = (best_score / total_weight).clamp(0.0, 1.0) as f32;

    let fit = match refine_period_and_phase_wls(onsets, initial_period, best_phi) {
        Some(f) => f,
        None => return (initial_period, best_phi, alignment_ratio),
    };
    if let Some((snap_period, snap_phase)) = snap_to_integer_bpm(&fit) {
        return (snap_period, snap_phase, alignment_ratio);
    }
    (fit.period, fit.phase, alignment_ratio)
}

fn refine_period_and_phase_wls(
    onsets: &[Onset],
    initial_period: f64,
    initial_phase: f64,
) -> Option<GridFit> {
    if onsets.len() < 4 || initial_period <= 0.0 {
        return None;
    }

    let mut curr_period = initial_period;
    let mut curr_phase = initial_phase;
    let tolerance_ratios = [0.22_f64, 0.12, 0.08];
    let mut best: Option<GridFit> = None;

    for &tol_ratio in &tolerance_ratios {
        let tol = (1.2_f64).max(curr_period * tol_ratio);
        let mut sum_w = 0.0_f64;
        let mut sum_k = 0.0_f64;
        let mut sum_t = 0.0_f64;
        let mut valid = Vec::new();
        let mut beat_indices = HashSet::new();

        for onset in onsets {
            let k = ((onset.hop - curr_phase) / curr_period).round_ties_even();
            let expected = curr_phase + k * curr_period;
            if (onset.hop - expected).abs() <= tol {
                valid.push(AssignedOnset {
                    beat: k,
                    hop: onset.hop,
                    weight: onset.weight,
                });
                beat_indices.insert(k as i64);
                sum_w += onset.weight;
                sum_k += onset.weight * k;
                sum_t += onset.weight * onset.hop;
            }
        }

        if valid.len() < 4 || beat_indices.len() < 3 || sum_w <= 0.0 {
            break;
        }

        let mean_k = sum_k / sum_w;
        let mean_t = sum_t / sum_w;

        let mut num = 0.0_f64;
        let mut den = 0.0_f64;
        for a in &valid {
            let dk = a.beat - mean_k;
            let dt = a.hop - mean_t;
            num += a.weight * dk * dt;
            den += a.weight * dk * dk;
        }

        if den <= 1e-9 {
            break;
        }
        let refined_period = num / den;
        if (refined_period - initial_period).abs() > initial_period * 0.03 {
            break;
        }
        let refined_phase = mean_t - refined_period * mean_k;
        curr_period = refined_period;
        curr_phase = ((refined_phase % curr_period) + curr_period) % curr_period;
        best = Some(GridFit {
            period: curr_period,
            phase: curr_phase,
            phase_raw: refined_phase,
            assigned: valid,
        });
    }

    best
}

fn weighted_rms(assigned: &[AssignedOnset], period: f64, phase_raw: f64) -> f64 {
    let mut sum_weight = 0.0_f64;
    let mut sum_sq = 0.0_f64;
    for a in assigned {
        let r = a.hop - (phase_raw + a.beat * period);
        sum_sq += a.weight * r * r;
        sum_weight += a.weight;
    }
    (sum_sq / sum_weight).sqrt()
}

fn snap_to_integer_bpm(fit: &GridFit) -> Option<(f64, f64)> {
    let bpm = 60_000.0 / (fit.period * HOP_MS);
    let target = bpm.round_ties_even();
    if target < 1.0 || (bpm - target).abs() > SNAP_MAX_DELTA_BPM {
        return None;
    }
    let assigned = &fit.assigned;
    if assigned.len() < SNAP_MIN_ONSETS {
        return None;
    }
    let mut min_beat = assigned[0].beat;
    let mut max_beat = assigned[0].beat;
    for a in assigned {
        if a.beat < min_beat {
            min_beat = a.beat;
        }
        if a.beat > max_beat {
            max_beat = a.beat;
        }
    }
    if max_beat - min_beat < SNAP_MIN_BEAT_SPAN {
        return None;
    }

    let snap_period = 60_000.0 / (target * HOP_MS);
    let sum_weight: f64 = assigned.iter().map(|a| a.weight).sum();
    let snap_phase_raw: f64 = assigned
        .iter()
        .map(|a| a.weight * (a.hop - a.beat * snap_period))
        .sum::<f64>()
        / sum_weight;
    let free_rms = weighted_rms(assigned, fit.period, fit.phase_raw);
    let snap_rms = weighted_rms(assigned, snap_period, snap_phase_raw);
    if snap_rms > free_rms * SNAP_RMS_FACTOR + SNAP_RMS_SLACK_HOPS {
        return None;
    }
    Some((
        snap_period,
        ((snap_phase_raw % snap_period) + snap_period) % snap_period,
    ))
}

fn tempo_prior(bpm: f64) -> f64 {
    let oct = (bpm / PRIOR_CENTER_BPM).ln() / 2.0_f64.ln();
    (-0.5 * (oct / PRIOR_SIGMA_OCT) * (oct / PRIOR_SIGMA_OCT)).exp()
}

fn refine_lag(x: &[f64], variance: f64, best_lag: usize, min_lag: usize, max_lag: usize) -> f64 {
    if best_lag <= min_lag || best_lag >= max_lag {
        return best_lag as f64;
    }
    let b = normalized_correlation(x, variance, best_lag);
    let a = normalized_correlation(x, variance, best_lag - 1);
    let c = normalized_correlation(x, variance, best_lag + 1);
    let denom = a - 2.0 * b + c;
    let scale = a.abs().max(b.abs()).max(c.abs()).max(1.0);
    if denom >= -1e-9 * scale {
        return best_lag as f64;
    }
    let delta = 0.5 * (a - c) / denom;
    if !(-0.5..=0.5).contains(&delta) {
        return best_lag as f64;
    }
    best_lag as f64 + delta
}

fn detrend(flux: &[f32]) -> (Vec<f64>, f64) {
    let n = flux.len();
    let mut prefix = vec![0.0_f64; n + 1];
    for i in 0..n {
        prefix[i + 1] = prefix[i] + flux[i] as f64;
    }
    let mut x = vec![0.0_f64; n];
    let mut variance = 0.0_f64;
    for i in 0..n {
        let lo = i.saturating_sub(DETREND_HALF_WINDOW);
        let hi = (i + DETREND_HALF_WINDOW).min(n - 1);
        let local_mean = (prefix[hi + 1] - prefix[lo]) / (hi - lo + 1) as f64;
        let v = flux[i] as f64 - local_mean;
        x[i] = v;
        variance += v * v;
    }
    (x, variance)
}

fn normalized_correlation(x: &[f64], variance: f64, lag: usize) -> f64 {
    let n = x.len();
    if lag < 1 || lag >= n || variance <= 0.0 {
        return 0.0;
    }
    let overlap = n - lag;
    let mut cross = 0.0_f64;
    for i in 0..overlap {
        cross += x[i] * x[i + lag];
    }
    ((cross / overlap as f64) / (variance / n as f64)).clamp(0.0, 1.0)
}

fn sample_confidence(x: &[f64], variance: f64, lag: usize) -> f32 {
    let mut best = 0.0_f64;
    let lo = lag.saturating_sub(1);
    let hi = lag.saturating_add(1);
    for l in lo..=hi {
        best = best.max(normalized_correlation(x, variance, l));
    }
    best as f32
}

fn envelope(pcm: &[f32], channels: usize, frames: usize, sample_rate: i32) -> Vec<f32> {
    let hop = (sample_rate / FRAMES_PER_SECOND).max(1) as usize;
    let out_len = (frames + hop - 1) / hop;
    let mut out = vec![0.0_f32; out_len];
    let mut oi = 0usize;
    let mut acc = 0.0_f64;
    let mut cnt = 0usize;
    let div_ch = if channels > 1 {
        1.0_f64 / channels as f64
    } else {
        1.0_f64
    };

    for i in 0..frames {
        let mut e = 0.0_f64;
        for c in 0..channels {
            let s = pcm[c * frames + i] as f64;
            e += s * s;
        }
        e *= div_ch;
        acc += e;
        cnt += 1;
        if cnt == hop {
            out[oi] = (acc / cnt as f64) as f32;
            oi += 1;
            acc = 0.0;
            cnt = 0;
        }
    }
    if cnt > 0 && oi < out.len() {
        out[oi] = (acc / cnt as f64) as f32;
    }
    out
}

fn stats(a: &[f32]) -> (f32, f32) {
    let n = a.len() as f64;
    let mut mean = 0.0_f64;
    for &v in a {
        mean += v as f64;
    }
    mean /= n;
    let mut var_acc = 0.0_f64;
    for &v in a {
        let d = v as f64 - mean;
        var_acc += d * d;
    }
    let std = (var_acc / n).sqrt();
    (mean as f32, std as f32)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn subdivision_tie_resolves_to_the_shortest_lag() {
        // Strong beats every 60 hops with weak off-beats: 200 BPM should halve to 100 BPM,
        // and both half-tempo candidates score the same.
        let onsets: Vec<Onset> = (0..40)
            .map(|i| {
                let weight = if i % 2 == 0 { 1.0 } else { 0.1 };
                Onset { hop: i as f64 * 30.0, weight, salience: weight }
            })
            .collect();
        for _ in 0..32 {
            let grids = [30usize, 61, 59]
                .into_iter()
                .map(|lag| (lag, (if lag == 30 { 30.0 } else { 60.0 }, 0.0, 1.0)))
                .collect();
            let confs = [(30usize, 0.9_f32), (61, 0.9), (59, 0.9)].into_iter().collect();
            assert_eq!(resolve_subdivision(30, &onsets, &grids, &confs), 59);
        }
    }
}
