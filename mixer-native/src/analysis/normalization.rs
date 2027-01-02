/// Streaming ITU-R BS.1770-4 / EBU R128 loudness meter matching Kotlin `LoudnessMeter`.
///
/// Uses four 100ms sub-block sum-of-squares accumulators for O(1) hop computation
/// (when `block_samples == 4 * hop_samples`, e.g., 48 kHz and 44.1 kHz) instead of
/// re-summing 19,200 samples on every 100ms hop. `finish()` is read-only so provisional
/// 8-second estimates never mutate or clear meter state.
#[derive(Clone, Copy)]
struct BiquadFilter {
    b0: f64,
    b1: f64,
    b2: f64,
    a1: f64,
    a2: f64,
    s1: f64,
    s2: f64,
}

impl BiquadFilter {
    const fn new(b0: f64, b1: f64, b2: f64, a1: f64, a2: f64) -> Self {
        Self {
            b0,
            b1,
            b2,
            a1,
            a2,
            s1: 0.0,
            s2: 0.0,
        }
    }

    #[inline]
    fn process(&mut self, x: f64) -> f64 {
        let y = self.b0 * x + self.s1;
        let mut s1 = self.b1 * x - self.a1 * y + self.s2;
        let mut s2 = self.b2 * x - self.a2 * y;
        if s1 != 0.0 && s1.abs() < 1e-15 {
            s1 = 0.0;
        }
        if s2 != 0.0 && s2.abs() < 1e-15 {
            s2 = 0.0;
        }
        self.s1 = s1;
        self.s2 = s2;
        y
    }

    #[inline]
    fn reset(&mut self) {
        self.s1 = 0.0;
        self.s2 = 0.0;
    }
}

#[derive(Clone, Copy)]
struct KWeightingFilter {
    stage1: BiquadFilter,
    stage2: BiquadFilter,
}

impl KWeightingFilter {
    // Stage 1: High-shelf pre-filter (48 kHz)
    const PRE_B0: f64 = 1.53512485958697;
    const PRE_B1: f64 = -2.69169618940638;
    const PRE_B2: f64 = 1.19839281085285;
    const PRE_A1: f64 = -1.69065929318241;
    const PRE_A2: f64 = 0.73248077421585;

    // Stage 2: High-pass RLB filter (48 kHz)
    const RLB_B0: f64 = 1.0;
    const RLB_B1: f64 = -2.0;
    const RLB_B2: f64 = 1.0;
    const RLB_A1: f64 = -1.99004745483398;
    const RLB_A2: f64 = 0.99007225036621;

    const fn new() -> Self {
        Self {
            stage1: BiquadFilter::new(
                Self::PRE_B0,
                Self::PRE_B1,
                Self::PRE_B2,
                Self::PRE_A1,
                Self::PRE_A2,
            ),
            stage2: BiquadFilter::new(
                Self::RLB_B0,
                Self::RLB_B1,
                Self::RLB_B2,
                Self::RLB_A1,
                Self::RLB_A2,
            ),
        }
    }

    #[inline]
    fn filter(&mut self, sample: f32) -> f64 {
        let y1 = self.stage1.process(sample as f64);
        let y2 = self.stage2.process(y1);
        // Match Kotlin `KWeightingFilter.filter` intermediate f32 quantization.
        (y2 as f32) as f64
    }

    #[inline]
    fn reset(&mut self) {
        self.stage1.reset();
        self.stage2.reset();
    }
}

pub struct LoudnessMeter {
    block_samples: usize,
    hop_samples: usize,
    filters: [KWeightingFilter; 2],
    // O(1) 4-subblock ring used when block_samples == 4 * hop_samples
    use_subblocks: bool,
    sub_ring: [[f64; 4]; 2],
    cur_sub_sq: [f64; 2],
    sub_pos: usize,
    sub_idx: usize,
    filled_subs: usize,
    // Short (<400ms) accumulator before first block completes
    short_sq: [f64; 2],
    samples_seen: usize,
    // Fallback full ring when block_samples != 4 * hop_samples
    fallback_ring: [Vec<f64>; 2],
    ring_pos: usize,
    hop_counter: usize,
    block_powers: Vec<f64>,
}

impl LoudnessMeter {
    pub fn new(sample_rate: i32) -> Option<Self> {
        if sample_rate <= 0 {
            return None;
        }
        let block_samples = (sample_rate as f64 * 0.400) as usize;
        let hop_samples = (sample_rate as f64 * 0.100) as usize;
        if block_samples == 0 || hop_samples == 0 {
            return None;
        }
        let use_subblocks = block_samples == 4 * hop_samples;
        let fallback_ring = if use_subblocks {
            [Vec::new(), Vec::new()]
        } else {
            [vec![0.0; block_samples], vec![0.0; block_samples]]
        };
        Some(Self {
            block_samples,
            hop_samples,
            filters: [KWeightingFilter::new(), KWeightingFilter::new()],
            use_subblocks,
            sub_ring: [[0.0; 4]; 2],
            cur_sub_sq: [0.0; 2],
            sub_pos: 0,
            sub_idx: 0,
            filled_subs: 0,
            short_sq: [0.0; 2],
            samples_seen: 0,
            fallback_ring,
            ring_pos: 0,
            hop_counter: 0,
            block_powers: Vec::new(),
        })
    }

    /// Feeds planar PCM `[ch0: frames][ch1: frames]...`. Mono mirrors ch0 to ch1; >2ch uses ch0..2.
    pub fn feed(&mut self, pcm: &[f32], channels: usize, frames: usize) {
        if channels == 0 || frames == 0 || pcm.len() < channels.saturating_mul(frames) {
            return;
        }
        let mono = channels == 1;
        let ch0 = &pcm[..frames];
        let ch1 = if mono { ch0 } else { &pcm[frames..2 * frames] };
        let inv_block = 1.0_f64 / self.block_samples as f64;

        if self.use_subblocks {
            for i in 0..frames {
                let y0 = self.filters[0].filter(ch0[i]);
                let y1 = if mono {
                    y0
                } else {
                    self.filters[1].filter(ch1[i])
                };
                let sq0 = y0 * y0;
                let sq1 = y1 * y1;
                if self.samples_seen < self.block_samples {
                    self.short_sq[0] += sq0;
                    self.short_sq[1] += sq1;
                    self.samples_seen += 1;
                }
                self.cur_sub_sq[0] += sq0;
                self.cur_sub_sq[1] += sq1;
                self.sub_pos += 1;
                if self.sub_pos == self.hop_samples {
                    self.sub_ring[0][self.sub_idx] = self.cur_sub_sq[0];
                    self.sub_ring[1][self.sub_idx] = self.cur_sub_sq[1];
                    self.cur_sub_sq = [0.0; 2];
                    self.sub_pos = 0;
                    self.sub_idx = (self.sub_idx + 1) & 3;
                    if self.filled_subs < 4 {
                        self.filled_subs += 1;
                    }
                    if self.filled_subs == 4 {
                        let p0 = (self.sub_ring[0][0]
                            + self.sub_ring[0][1]
                            + self.sub_ring[0][2]
                            + self.sub_ring[0][3])
                            * inv_block;
                        let p1 = (self.sub_ring[1][0]
                            + self.sub_ring[1][1]
                            + self.sub_ring[1][2]
                            + self.sub_ring[1][3])
                            * inv_block;
                        self.block_powers.push(p0 + p1);
                    }
                }
            }
        } else {
            for i in 0..frames {
                let y0 = self.filters[0].filter(ch0[i]);
                let y1 = if mono {
                    y0
                } else {
                    self.filters[1].filter(ch1[i])
                };
                self.fallback_ring[0][self.ring_pos] = y0;
                self.fallback_ring[1][self.ring_pos] = y1;
                self.ring_pos += 1;
                if self.ring_pos == self.block_samples {
                    self.ring_pos = 0;
                }
                if self.samples_seen < self.block_samples {
                    self.samples_seen += 1;
                }
                self.hop_counter += 1;
                if self.samples_seen == self.block_samples && self.hop_counter >= self.hop_samples {
                    self.hop_counter = 0;
                    let mut p = 0.0_f64;
                    for c in 0..2 {
                        let mut sum_sq = 0.0_f64;
                        for &s in &self.fallback_ring[c] {
                            sum_sq += s * s;
                        }
                        p += sum_sq * inv_block;
                    }
                    self.block_powers.push(p);
                }
            }
        }
    }

    /// Read-only snapshot computing integrated LUFS without mutating or clearing state.
    pub fn finish(&self) -> f32 {
        if self.block_powers.is_empty() {
            if self.samples_seen == 0 {
                return -70.0;
            }
            let total_power = if self.use_subblocks {
                (self.short_sq[0] + self.short_sq[1]) / self.samples_seen as f64
            } else {
                let mut tp = 0.0_f64;
                for c in 0..2 {
                    let mut sum_sq = 0.0_f64;
                    for &s in &self.fallback_ring[c][..self.samples_seen] {
                        sum_sq += s * s;
                    }
                    tp += sum_sq / self.samples_seen as f64;
                }
                tp
            };
            if total_power <= 1e-12 {
                return -70.0;
            }
            return (-0.691 + 10.0 * total_power.log10()) as f32;
        }

        // Stage 1: Absolute gate at -70 LKFS
        let abs_threshold_power = 10.0_f64.powf((-70.0 + 0.691) / 10.0);
        let mut abs_sum = 0.0_f64;
        let mut abs_count = 0_usize;
        for &p in &self.block_powers {
            if p >= abs_threshold_power {
                abs_sum += p;
                abs_count += 1;
            }
        }
        if abs_count == 0 {
            return -70.0;
        }
        let z_avg_abs = abs_sum / abs_count as f64;
        let abs_loudness = -0.691 + 10.0 * z_avg_abs.log10();

        // Stage 2: Relative gate at -10 LU below Stage 1
        let rel_threshold_lufs = abs_loudness - 10.0;
        let rel_threshold_power = 10.0_f64.powf((rel_threshold_lufs + 0.691) / 10.0);
        let mut rel_sum = 0.0_f64;
        let mut rel_count = 0_usize;
        for &p in &self.block_powers {
            if p >= abs_threshold_power && p >= rel_threshold_power {
                rel_sum += p;
                rel_count += 1;
            }
        }
        if rel_count == 0 {
            return abs_loudness as f32;
        }
        let z_avg_rel = rel_sum / rel_count as f64;
        (-0.691 + 10.0 * z_avg_rel.log10()) as f32
    }

    pub fn reset(&mut self) {
        self.filters[0].reset();
        self.filters[1].reset();
        self.sub_ring = [[0.0; 4]; 2];
        self.cur_sub_sq = [0.0; 2];
        self.sub_pos = 0;
        self.sub_idx = 0;
        self.filled_subs = 0;
        self.short_sq = [0.0; 2];
        self.samples_seen = 0;
        for ring in &mut self.fallback_ring {
            ring.fill(0.0);
        }
        self.ring_pos = 0;
        self.hop_counter = 0;
        self.block_powers.clear();
    }
}
