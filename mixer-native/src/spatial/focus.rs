use crate::ffi::NativeError;
use crate::fft::{
    c2r_1024_scaled, r2c_1024, scratch_len_c2r_1024, scratch_len_r2c_1024, BINS_1024, FFT_1024,
};
use crate::spatial::convolver::{HrirIrData, PartitionedConvolver, BLOCK};
use crate::spatial::renderer::SpatialRenderer;
use crate::spatial::{all_finite, finite_or_zero, Repairs, SpatialStageImpl};
use rustfft::num_complex::Complex;
use std::f64::consts::PI;
use std::sync::{Arc, OnceLock};

const REFERENCE: f32 = 0.7;
const FULL_BLEND: f32 = 4.0;
const SIZE: usize = FFT_1024;
const BINS: usize = BINS_1024;
const BANDS: usize = 24;
const HZ_PER_BIN: f64 = 48_000.0 / (SIZE as f64);
const FIRST_MOVED: usize = 4;
const SILENCE: f32 = 1e-7;

#[derive(Clone, Copy)]
pub enum FocusPreset {
    Focus,
    Vocal,
    Wide,
}

impl FocusPreset {
    pub fn from_ordinal(ord: i32) -> Result<Self, NativeError> {
        match ord {
            0 => Ok(Self::Focus),
            1 => Ok(Self::Vocal),
            2 => Ok(Self::Wide),
            _ => Err(NativeError::InvalidArg),
        }
    }

    fn params(self) -> PresetParams {
        match self {
            Self::Focus => PresetParams {
                push: 2.8,
                ambience: 0.6,
                ambience_gain: 2.0,
                side_gain: 1.4,
                room_gain: 0.20,
                center_gain: 0.0,
                ratio: 2.0,
                lift_db: 3.5,
            },
            Self::Vocal => PresetParams {
                push: 2.8,
                ambience: 0.6,
                ambience_gain: 1.8,
                side_gain: 1.26,
                room_gain: 0.08,
                center_gain: 0.5,
                ratio: 1.8,
                lift_db: 3.0,
            },
            Self::Wide => PresetParams {
                push: 2.8,
                ambience: 0.8,
                ambience_gain: 3.0,
                side_gain: 1.8,
                room_gain: 0.35,
                center_gain: 0.0,
                ratio: 2.0,
                lift_db: 3.0,
            },
        }
    }

    fn curve_db(self, hz: f64) -> f64 {
        match self {
            Self::Focus | Self::Wide => lively_db(hz),
            Self::Vocal => {
                1.5 * low_shelf(hz, 110.0)
                    - 1.5 * bell(hz, 330.0, 0.8)
                    + 2.2 * bell(hz, 2500.0, 0.9)
                    + 2.5 * high_shelf(hz, 8000.0)
            }
        }
    }
}

#[derive(Clone, Copy)]
struct PresetParams {
    push: f32,
    ambience: f32,
    ambience_gain: f32,
    side_gain: f32,
    room_gain: f32,
    center_gain: f32,
    ratio: f32,
    lift_db: f32,
}

#[inline]
fn bell(hz: f64, center: f64, octaves: f64) -> f64 {
    let x = ((hz + 1e-3) / center).log2() / octaves;
    (-0.5 * x * x).exp()
}

#[inline]
fn low_shelf(hz: f64, at: f64) -> f64 {
    1.0 / (1.0 + (hz / at).powf(3.0))
}

#[inline]
fn high_shelf(hz: f64, at: f64) -> f64 {
    1.0 / (1.0 + (at / (hz + 1e-3)).powf(2.5))
}

#[inline]
fn lively_db(hz: f64) -> f64 {
    4.5 * low_shelf(hz, 110.0) - 1.8 * bell(hz, 380.0, 0.8)
        + 1.5 * bell(hz, 2800.0, 0.8)
        + 4.5 * high_shelf(hz, 6500.0)
}

struct FocusTables {
    window: [f32; SIZE],
    low: [f32; BINS],
    mid: [f32; BINS],
    high: [f32; BINS],
    side_pass: [f32; BINS],
    voice_pass: [f32; BINS],
    band: [usize; BINS],
    band_share: [f32; BINS],
}

static TABLES: OnceLock<FocusTables> = OnceLock::new();

fn tables() -> &'static FocusTables {
    TABLES.get_or_init(|| {
        let mut window = [0.0_f32; SIZE];
        for (i, w) in window.iter_mut().enumerate() {
            *w = (PI * (i as f64 + 0.5) / (SIZE as f64)).sin() as f32;
        }
        let mut low = [0.0_f32; BINS];
        let mut mid = [0.0_f32; BINS];
        let mut high = [0.0_f32; BINS];
        let mut side_pass = [0.0_f32; BINS];
        let mut voice_pass = [0.0_f32; BINS];
        let mut band = [0usize; BINS];
        let mut band_share = [0.0_f32; BINS];

        let erb = |hz: f64| 21.4 * (1.0 + 0.00437 * hz).log10();
        let first = erb(2.0 * HZ_PER_BIN);
        let step = (erb(24_000.0) - first) / ((BANDS - 1) as f64);

        for k in 0..BINS {
            let hz = k as f64 * HZ_PER_BIN;
            low[k] = (1.0 / (1.0 + (hz / 160.0).powf(6.0))) as f32;
            high[k] = (1.0 / (1.0 + (3000.0 / (hz + 1e-3)).powf(6.0))) as f32;
            mid[k] = 1.0 - low[k] - high[k];
            side_pass[k] = (1.0 - 1.0 / (1.0 + (hz / 140.0).powf(4.0))) as f32;
            let vh = hz + 1e-3;
            voice_pass[k] = (1.0 / (1.0 + (180.0 / vh).powf(4.0))
                / (1.0 + (vh / 9000.0).powf(4.0))) as f32;

            let at = ((erb(hz) - first) / step).clamp(0.0, (BANDS - 1) as f64);
            let b = (at as usize).min(BANDS - 2);
            band[k] = b;
            band_share[k] = (at - b as f64) as f32;
        }

        FocusTables {
            window,
            low,
            mid,
            high,
            side_pass,
            voice_pass,
            band,
            band_share,
        }
    })
}

#[derive(Default)]
struct RunningLoudness {
    bass: [f32; 2],
    level: f32,
    blocks: usize,
}

impl RunningLoudness {
    fn reset(&mut self) {
        self.bass = [0.0; 2];
        self.level = 0.0;
        self.blocks = 0;
    }

    fn next(&mut self, signal: &[[f32; BLOCK]; 2]) -> f32 {
        let mut sum = 0.0_f32;
        for c in 0..2 {
            let mut b = self.bass[c];
            for &x in &signal[c] {
                b += (x - b) * 0.02;
                let hp = x - b;
                sum += hp * hp;
            }
            self.bass[c] = b;
        }
        self.blocks += 1;
        let alpha = (1.0_f32 / self.blocks as f32).max(0.004);
        self.level += (sum / ((2 * BLOCK) as f32) - self.level) * alpha;
        self.level
    }
}

struct BandLeveler {
    reference: f32,
    gain_db: f32,
    heard: usize,
}

impl BandLeveler {
    const MAX_LIFT_DB: f32 = 5.0;
    const SILENCE_DB: f32 = -20.0;

    fn new() -> Self {
        Self {
            reference: f32::NAN,
            gain_db: 0.0,
            heard: 0,
        }
    }

    fn reset(&mut self) {
        self.reference = f32::NAN;
        self.gain_db = 0.0;
        self.heard = 0;
    }

    fn next(&mut self, power: f32, amount: f32) -> f32 {
        let db = 10.0 * (power + 1e-12).log10();
        if db > Self::SILENCE_DB {
            if self.reference.is_nan() {
                self.reference = db;
            }
            let step = if self.heard < 300 {
                self.heard += 1;
                0.4
            } else {
                0.06
            };
            self.reference += if db > self.reference {
                step * 0.75
            } else {
                -step * 0.25
            };
            let target = ((self.reference - db) * amount).clamp(-8.0, Self::MAX_LIFT_DB);
            let rate = if target < self.gain_db { 0.35 } else { 0.06 };
            self.gain_db += (target - self.gain_db) * rate;
        }
        10.0_f32.powf(self.gain_db / 20.0)
    }
}

struct LookAheadLimiter {
    delay: [[f32; Self::DELAY]; 2],
    need: [f32; Self::PARTS],
    lowest: [f32; Self::PARTS],
    part: usize,
    release: f32,
    gain: f32,
    rider_db: f32,
    reduction_db: f32,
}

impl LookAheadLimiter {
    const PART: usize = 32;
    const PARTS: usize = 8;
    const DELAY: usize = Self::PART * Self::PARTS;
    const CEILING: f32 = 0.9;
    const KNEE: f32 = 0.8;

    fn new() -> Self {
        Self {
            delay: [[0.0; Self::DELAY]; 2],
            need: [1.0; Self::PARTS],
            lowest: [1.0; Self::PARTS],
            part: 0,
            release: 1.0,
            gain: 1.0,
            rider_db: 0.0,
            reduction_db: 0.0,
        }
    }

    fn reset(&mut self) {
        self.delay[0].fill(0.0);
        self.delay[1].fill(0.0);
        self.need.fill(1.0);
        self.lowest.fill(1.0);
        self.part = 0;
        self.release = 1.0;
        self.gain = 1.0;
        self.rider_db = 0.0;
        self.reduction_db = 0.0;
    }

    #[inline]
    fn soften(x: f32) -> f32 {
        let a = x.abs();
        if a <= Self::KNEE {
            x
        } else {
            x.signum() * (Self::KNEE + (a - Self::KNEE) / (1.0 + (a - Self::KNEE) * 0.9))
        }
    }

    fn process(&mut self, left: &mut [f32; BLOCK], right: &mut [f32; BLOCK]) {
        let rider = 10.0_f32.powf(self.rider_db / 20.0);
        for at in (0..BLOCK).step_by(Self::PART) {
            let mut peak = 0.0_f32;
            for i in at..(at + Self::PART) {
                left[i] = Self::soften(left[i] * rider);
                right[i] = Self::soften(right[i] * rider);
                peak = peak.max(left[i].abs().max(right[i].abs()));
            }
            self.need[self.part] = if peak > Self::CEILING {
                Self::CEILING / peak
            } else {
                1.0
            };
            let min_need = self.need.iter().copied().fold(f32::INFINITY, f32::min);
            self.release = min_need.min(self.release + (min_need - self.release) * 0.01);
            self.lowest[self.part] = self.release;
            let target = self.lowest.iter().sum::<f32>() / (Self::PARTS as f32);
            let slot = self.part * Self::PART;
            for j in 0..Self::PART {
                let g = self.gain + (target - self.gain) * ((j + 1) as f32) / (Self::PART as f32);
                let l = self.delay[0][slot + j];
                let r = self.delay[1][slot + j];
                self.delay[0][slot + j] = left[at + j];
                self.delay[1][slot + j] = right[at + j];
                left[at + j] = l * g;
                right[at + j] = r * g;
            }
            self.gain = target;
            self.part = (self.part + 1) % Self::PARTS;
        }
        self.reduction_db += (20.0 * self.gain.log10() - self.reduction_db) * 0.005;
        if self.reduction_db < -1.5 {
            self.rider_db = (self.rider_db - 0.02).max(-9.0);
        } else if self.reduction_db > -0.7 {
            self.rider_db = (self.rider_db + 0.002).min(0.0);
        }
    }
}

pub struct FocusStage {
    preset: FocusPreset,
    params: PresetParams,
    tone: bool,
    makeup: f32,

    history: [[f32; SIZE]; 2],
    scratch_time: [f32; SIZE],
    in_spec: [[Complex<f32>; BINS]; 2],
    out_spec: [[Complex<f32>; BINS]; 6],
    r2c_scratch: Vec<Complex<f32>>,
    c2r_scratch: Vec<Complex<f32>>,

    overlap: [[f32; SIZE]; 6],
    blocks: [[f32; BLOCK]; 6],
    sides: PartitionedConvolver,
    side_out: [[f32; BLOCK]; 2],
    room: SpatialRenderer,

    band_l: [f32; BANDS],
    band_r: [f32; BANDS],
    band_x: [f32; BANDS],
    power_l: [f32; BANDS],
    power_r: [f32; BANDS],
    cross: [f32; BANDS],
    direct: [[f32; BANDS]; 4],
    ambient: [[f32; BANDS]; 4],
    middle: [[f32; BANDS]; 2],

    levels: [BandLeveler; 3],
    curve: [f32; BINS],
    curve_strength: f32,
    limiter: LookAheadLimiter,
    heard_in: RunningLoudness,
    heard_out: RunningLoudness,
    balance: f32,

    input: [[f32; BLOCK]; 2],
    output: [[f32; BLOCK]; 2],
    fill: usize,
}

impl FocusStage {
    pub fn new(
        preset: FocusPreset,
        tone: bool,
        makeup: f32,
        sides_ir: Arc<HrirIrData>,
    ) -> Result<Self, NativeError> {
        if !makeup.is_finite() || makeup <= 0.0 || sides_ir.speakers != 2 {
            return Err(NativeError::InvalidArg);
        }
        let _ = tables();
        Ok(Self {
            preset,
            params: preset.params(),
            tone,
            makeup,
            history: [[0.0; SIZE]; 2],
            scratch_time: [0.0; SIZE],
            in_spec: [[Complex::default(); BINS]; 2],
            out_spec: [[Complex::default(); BINS]; 6],
            r2c_scratch: vec![Complex::default(); scratch_len_r2c_1024()],
            c2r_scratch: vec![Complex::default(); scratch_len_c2r_1024()],
            overlap: [[0.0; SIZE]; 6],
            blocks: [[0.0; BLOCK]; 6],
            sides: PartitionedConvolver::new(sides_ir),
            side_out: [[0.0; BLOCK]; 2],
            room: SpatialRenderer::new(),
            band_l: [0.0; BANDS],
            band_r: [0.0; BANDS],
            band_x: [0.0; BANDS],
            power_l: [0.0; BANDS],
            power_r: [0.0; BANDS],
            cross: [0.0; BANDS],
            direct: [[0.0; BANDS]; 4],
            ambient: [[0.0; BANDS]; 4],
            middle: [[0.0; BANDS]; 2],
            levels: [BandLeveler::new(), BandLeveler::new(), BandLeveler::new()],
            curve: [1.0; BINS],
            curve_strength: f32::NAN,
            limiter: LookAheadLimiter::new(),
            heard_in: RunningLoudness::default(),
            heard_out: RunningLoudness::default(),
            balance: makeup,
            input: [[0.0; BLOCK]; 2],
            output: [[0.0; BLOCK]; 2],
            fill: 0,
        })
    }

    fn render(&mut self, strength: f32) -> Result<(), NativeError> {
        let tbl = tables();
        for c in 0..2 {
            self.history[c].copy_within(BLOCK..SIZE, 0);
            self.history[c][SIZE - BLOCK..SIZE].copy_from_slice(&self.input[c]);
            for i in 0..SIZE {
                self.scratch_time[i] = self.history[c][i] * tbl.window[i];
            }
            r2c_1024(
                &mut self.scratch_time,
                &mut self.in_spec[c],
                &mut self.r2c_scratch,
            )?;
        }

        if self.tone {
            self.shape(strength, tbl);
        }
        self.steer(strength, tbl);
        self.mix(strength, tbl);

        for slot in 0..6 {
            c2r_1024_scaled(
                &mut self.out_spec[slot],
                &mut self.scratch_time,
                &mut self.c2r_scratch,
            )?;
            let sum = &mut self.overlap[slot];
            sum.copy_within(BLOCK..SIZE, 0);
            sum[SIZE - BLOCK..SIZE].fill(0.0);
            for i in 0..SIZE {
                sum[i] += self.scratch_time[i] * tbl.window[i];
            }
            self.blocks[slot].copy_from_slice(&sum[..BLOCK]);
        }

        {
            let side_feeds: [&[f32]; 2] = [&self.blocks[2], &self.blocks[3]];
            let (out_l_slice, out_r_slice) = self.side_out.split_at_mut(1);
            self.sides
                .process(&side_feeds, &mut out_l_slice[0], &mut out_r_slice[0])?;
        }
        self.room
            .render_wet(&self.blocks[4], &self.blocks[5], BLOCK);

        let ambience = self.params.ambience_gain;
        let room_gain = self.params.room_gain * strength;
        for c in 0..2 {
            for i in 0..BLOCK {
                self.output[c][i] = self.blocks[c][i]
                    + self.side_out[c][i] * ambience
                    + self.room.wet[c][i] * room_gain;
            }
        }

        let before = self.heard_in.next(&self.input);
        let after = self.heard_out.next(&self.output);
        if before > SILENCE && after > SILENCE {
            let wanted = (before / after)
                .sqrt()
                .clamp(self.makeup * 0.5, self.makeup * 2.0);
            self.balance += (wanted - self.balance) * 0.01;
        }
        let gain = if self.tone {
            self.balance * 10.0_f32.powf(self.params.lift_db * strength.min(1.0) / 20.0)
        } else {
            self.balance
        };
        for c in 0..2 {
            for i in 0..BLOCK {
                self.output[c][i] *= gain;
            }
        }
        let (out_l, out_r) = self.output.split_at_mut(1);
        self.limiter.process(&mut out_l[0], &mut out_r[0]);
        Ok(())
    }

    fn shape(&mut self, strength: f32, tbl: &FocusTables) {
        if (strength - self.curve_strength).abs() > 0.01 || self.curve_strength.is_nan() {
            self.curve_strength = strength;
            let strength_f64 = strength as f64;
            for k in 0..BINS {
                let db = self.preset.curve_db(k as f64 * HZ_PER_BIN);
                self.curve[k] = 10.0_f64.powf(db * strength_f64 / 20.0) as f32;
            }
        }
        let mut low = 0.0_f32;
        let mut mid = 0.0_f32;
        let mut high = 0.0_f32;
        for k in 1..BINS {
            let a = self.in_spec[0][k];
            let b = self.in_spec[1][k];
            let p = a.re * a.re + a.im * a.im + b.re * b.re + b.im * b.im;
            low += p * tbl.low[k] * tbl.low[k];
            mid += p * tbl.mid[k] * tbl.mid[k];
            high += p * tbl.high[k] * tbl.high[k];
        }
        let amount = (1.0 - 1.0 / self.params.ratio) * strength.min(1.0);
        let gl = self.levels[0].next(low, amount);
        let gm = self.levels[1].next(mid, amount);
        let gh = self.levels[2].next(high, amount);
        for k in 0..BINS {
            let g = (gl * tbl.low[k] + gm * tbl.mid[k] + gh * tbl.high[k]) * self.curve[k];
            self.in_spec[0][k] *= g;
            self.in_spec[1][k] *= g;
        }
    }

    fn steer(&mut self, strength: f32, tbl: &FocusTables) {
        self.band_l.fill(0.0);
        self.band_r.fill(0.0);
        self.band_x.fill(0.0);
        for k in 1..BINS {
            let b = tbl.band[k];
            let hi = tbl.band_share[k];
            let a = self.in_spec[0][k];
            let r_c = self.in_spec[1][k];
            let l = a.re * a.re + a.im * a.im;
            let r = r_c.re * r_c.re + r_c.im * r_c.im;
            let x = a.re * r_c.re + a.im * r_c.im;
            let lo = 1.0 - hi;
            self.band_l[b] += l * lo;
            self.band_r[b] += r * lo;
            self.band_x[b] += x * lo;
            self.band_l[b + 1] += l * hi;
            self.band_r[b + 1] += r * hi;
            self.band_x[b + 1] += x * hi;
        }
        let push = (self.params.push - 1.0) * strength;
        let move_amt = (self.params.ambience * strength).min(0.95);
        let pi_f32 = std::f32::consts::PI;

        for b in 0..BANDS {
            let now = self.band_l[b] + self.band_r[b];
            let before = self.power_l[b] + self.power_r[b] + 1e-12;
            let rise = now / before;
            let change =
                (self.band_l[b] - self.band_r[b] - (self.power_l[b] - self.power_r[b]) * rise)
                    .abs()
                    / (now + 1e-12);
            let speed = (0.10 + 0.5 * change * rise.min(1.0)).clamp(0.08, 0.6);
            self.power_l[b] += (self.band_l[b] - self.power_l[b]) * speed;
            self.power_r[b] += (self.band_r[b] - self.power_r[b]) * speed;
            self.cross[b] += (self.band_x[b] - self.cross[b]) * speed;

            let diff = self.power_l[b] - self.power_r[b];
            let sum = self.power_l[b] + self.power_r[b] + 1e-12;
            let length = (diff * diff + 4.0 * self.cross[b] * self.cross[b]).sqrt();
            let clarity = ((if self.cross[b] < 0.0 {
                (length + 4.0 * self.cross[b]).max(0.0)
            } else {
                length
            }) / sum
                * 1.15)
                .min(1.0);
            let angle = 0.5 * (2.0 * self.cross[b]).atan2(diff);
            let ul = angle.cos();
            let ur = angle.sin();
            let pan = angle * (4.0 / pi_f32) - 1.0;
            let outer = pan.signum() * (pan.abs() - 0.1).max(0.0) / 0.9;
            let target = (pi_f32 / 4.0) * (1.0 + (pan + push * outer).clamp(-1.3, 1.3));
            let vl = target.cos() * clarity;
            let vr = target.sin() * clarity;
            let attack = ((rise - 2.0) * 0.25).clamp(0.0, 1.0);
            let away = move_amt * (1.0 - 0.7 * attack);
            let rll = 1.0 - ul * ul * clarity;
            let rlr = -ul * ur * clarity;
            let rrr = 1.0 - ur * ur * clarity;

            self.direct[0][b] = vl * ul + rll * (1.0 - away);
            self.direct[1][b] = vl * ur + rlr * (1.0 - away);
            self.direct[2][b] = vr * ul + rlr * (1.0 - away);
            self.direct[3][b] = vr * ur + rrr * (1.0 - away);
            self.ambient[0][b] = rll * away;
            self.ambient[1][b] = rlr * away;
            self.ambient[2][b] = rlr * away;
            self.ambient[3][b] = rrr * away;
            let shared = ul.min(ur).max(0.0) * clarity;
            self.middle[0][b] = shared * ul;
            self.middle[1][b] = shared * ur;
        }
    }

    fn mix(&mut self, strength: f32, tbl: &FocusTables) {
        let side = 1.0 + (self.params.side_gain - 1.0) * strength;
        let center = self.params.center_gain * strength;

        for k in 0..BINS {
            let l = self.in_spec[0][k];
            let r = self.in_spec[1][k];
            self.out_spec[4][k] = l;
            self.out_spec[5][k] = r;
            if k < FIRST_MOVED {
                self.out_spec[0][k] = l;
                self.out_spec[1][k] = r;
                self.out_spec[2][k] = Complex::default();
                self.out_spec[3][k] = Complex::default();
                continue;
            }
            let b = tbl.band[k];
            let hi = tbl.band_share[k];
            let dll = self.direct[0][b] + (self.direct[0][b + 1] - self.direct[0][b]) * hi;
            let dlr = self.direct[1][b] + (self.direct[1][b + 1] - self.direct[1][b]) * hi;
            let drl = self.direct[2][b] + (self.direct[2][b + 1] - self.direct[2][b]) * hi;
            let drr = self.direct[3][b] + (self.direct[3][b + 1] - self.direct[3][b]) * hi;

            let out_lr = dll * l.re + dlr * r.re;
            let out_li = dll * l.im + dlr * r.im;
            let out_rr = drl * l.re + drr * r.re;
            let out_ri = drl * l.im + drr * r.im;

            let s = 1.0 + (side - 1.0) * tbl.side_pass[k];
            let mut mid_re = (out_lr + out_rr) * 0.5;
            let mut mid_im = (out_li + out_ri) * 0.5;
            let dif_re = (out_lr - out_rr) * 0.5 * s;
            let dif_im = (out_li - out_ri) * 0.5 * s;

            if center > 0.0 {
                let vc = center * tbl.voice_pass[k];
                let ml = (self.middle[0][b] + (self.middle[0][b + 1] - self.middle[0][b]) * hi) * vc;
                let mr = (self.middle[1][b] + (self.middle[1][b + 1] - self.middle[1][b]) * hi) * vc;
                mid_re += ml * l.re + mr * r.re;
                mid_im += ml * l.im + mr * r.im;
            }

            self.out_spec[0][k] = Complex::new(mid_re + dif_re, mid_im + dif_im);
            self.out_spec[1][k] = Complex::new(mid_re - dif_re, mid_im - dif_im);

            let all = self.ambient[0][b] + (self.ambient[0][b + 1] - self.ambient[0][b]) * hi;
            let alr = self.ambient[1][b] + (self.ambient[1][b + 1] - self.ambient[1][b]) * hi;
            let arl = self.ambient[2][b] + (self.ambient[2][b + 1] - self.ambient[2][b]) * hi;
            let arr = self.ambient[3][b] + (self.ambient[3][b + 1] - self.ambient[3][b]) * hi;

            self.out_spec[2][k] = Complex::new(all * l.re + alr * r.re, all * l.im + alr * r.im);
            self.out_spec[3][k] = Complex::new(arl * l.re + arr * r.re, arl * l.im + arr * r.im);
        }
    }
}

impl SpatialStageImpl for FocusStage {
    fn reset(&mut self) {
        for h in &mut self.history {
            h.fill(0.0);
        }
        for o in &mut self.overlap {
            o.fill(0.0);
        }
        for i in &mut self.input {
            i.fill(0.0);
        }
        for o in &mut self.output {
            o.fill(0.0);
        }
        self.power_l.fill(0.0);
        self.power_r.fill(0.0);
        self.cross.fill(0.0);
        for lv in &mut self.levels {
            lv.reset();
        }
        self.sides.reset();
        self.room.reset();
        self.limiter.reset();
        self.heard_in.reset();
        self.heard_out.reset();
        self.balance = self.makeup;
        self.fill = 0;
    }

    fn process(
        &mut self,
        left: &mut [f32],
        right: &mut [f32],
        from: f32,
        to: f32,
    ) -> Result<Repairs, NativeError> {
        let mut repairs = Repairs::default();
        let n = left.len();
        let inv_n = 1.0_f32 / (n as f32);
        for i in 0..n {
            let level = from + (to - from) * ((i + 1) as f32) * inv_n;
            let blend = (level * FULL_BLEND).min(1.0);
            let l = finite_or_zero(left[i], &mut repairs.input);
            let r = finite_or_zero(right[i], &mut repairs.input);
            left[i] = l + (self.output[0][self.fill] - l) * blend;
            right[i] = r + (self.output[1][self.fill] - r) * blend;
            self.input[0][self.fill] = l;
            self.input[1][self.fill] = r;
            self.fill += 1;
            if self.fill == BLOCK {
                self.fill = 0;
                self.render(level / REFERENCE)?;
                if !all_finite(&self.output) {
                    // Finite but absurd input can still overflow inside the stage.
                    self.reset();
                    repairs.state = true;
                }
            }
        }
        Ok(repairs)
    }
}
