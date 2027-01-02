use crate::ffi::NativeError;
use crate::fft::{
    c2r_1024_scaled, r2c_1024, scratch_len_c2r_1024, scratch_len_r2c_1024, BINS_1024, FFT_1024,
};
use crate::spatial::convolver::BLOCK;
use rustfft::num_complex::Complex;
use std::f64::consts::PI;
use std::sync::OnceLock;

pub const SPEAKERS: usize = 5;
const HOP: usize = BLOCK;
const SIZE: usize = FFT_1024;
const BINS: usize = BINS_1024;
const SQRT2: f32 = 1.4142135;
const SMOOTH: f32 = 0.2;
const AMBIENCE: f32 = 1.2;
const CROSSOVER_END: f32 = 4.0;
const CROSSOVER_WIDTH: f32 = 2.0;

static WINDOW: OnceLock<[f32; SIZE]> = OnceLock::new();

#[inline]
fn window() -> &'static [f32; SIZE] {
    WINDOW.get_or_init(|| {
        let mut w = [0.0_f32; SIZE];
        for (i, slot) in w.iter_mut().enumerate() {
            *slot = (PI * (i as f64 + 0.5) / (SIZE as f64)).sin() as f32;
        }
        w
    })
}

pub struct SurroundUpmixer {
    history: [[f32; SIZE]; 2],
    scratch_time: [f32; SIZE],
    in_spec: [[Complex<f32>; BINS]; 2],
    /// 0..5: FL, FR, FC, SL, SR; 5..7: L/R bass
    out_spec: [[Complex<f32>; BINS]; 7],
    r2c_scratch: Vec<Complex<f32>>,
    c2r_scratch: Vec<Complex<f32>>,
    power_l: [f32; BINS],
    power_r: [f32; BINS],
    cross: [f32; BINS],
    overlap: [[f32; SIZE]; 7],
    pub feeds: [[f32; HOP]; SPEAKERS],
    pub bass: [[f32; HOP]; 2],
}

impl SurroundUpmixer {
    pub fn new() -> Self {
        let _ = window();
        Self {
            history: [[0.0; SIZE]; 2],
            scratch_time: [0.0; SIZE],
            in_spec: [[Complex::default(); BINS]; 2],
            out_spec: [[Complex::default(); BINS]; 7],
            r2c_scratch: vec![Complex::default(); scratch_len_r2c_1024()],
            c2r_scratch: vec![Complex::default(); scratch_len_c2r_1024()],
            power_l: [0.0; BINS],
            power_r: [0.0; BINS],
            cross: [0.0; BINS],
            overlap: [[0.0; SIZE]; 7],
            feeds: [[0.0; HOP]; SPEAKERS],
            bass: [[0.0; HOP]; 2],
        }
    }

    pub fn reset(&mut self) {
        for h in &mut self.history {
            h.fill(0.0);
        }
        for o in &mut self.overlap {
            o.fill(0.0);
        }
        self.power_l.fill(0.0);
        self.power_r.fill(0.0);
        self.cross.fill(0.0);
    }

    pub fn process(
        &mut self,
        left: &[f32; HOP],
        right: &[f32; HOP],
        intensity: f32,
    ) -> Result<(), NativeError> {
        let win = window();
        let channels = [left, right];
        for (c, ch_in) in channels.iter().enumerate() {
            self.history[c].copy_within(HOP..SIZE, 0);
            self.history[c][SIZE - HOP..SIZE].copy_from_slice(*ch_in);
            for i in 0..SIZE {
                self.scratch_time[i] = self.history[c][i] * win[i];
            }
            r2c_1024(
                &mut self.scratch_time,
                &mut self.in_spec[c],
                &mut self.r2c_scratch,
            )?;
        }

        self.split(intensity);

        for slot in 0..7 {
            c2r_1024_scaled(
                &mut self.out_spec[slot],
                &mut self.scratch_time,
                &mut self.c2r_scratch,
            )?;
            let sum = &mut self.overlap[slot];
            sum.copy_within(HOP..SIZE, 0);
            sum[SIZE - HOP..SIZE].fill(0.0);
            for i in 0..SIZE {
                sum[i] += self.scratch_time[i] * win[i];
            }
            if slot < SPEAKERS {
                self.feeds[slot].copy_from_slice(&sum[..HOP]);
            } else {
                self.bass[slot - SPEAKERS].copy_from_slice(&sum[..HOP]);
            }
        }
        Ok(())
    }

    fn split(&mut self, intensity: f32) {
        for k in 0..BINS {
            let low = ((CROSSOVER_END - k as f32) / CROSSOVER_WIDTH).clamp(0.0, 1.0);
            let in_l = self.in_spec[0][k];
            let in_r = self.in_spec[1][k];
            self.out_spec[5][k] = in_l * low;
            self.out_spec[6][k] = in_r * low;

            let high_w = 1.0 - low;
            let lr = in_l.re * high_w;
            let li = in_l.im * high_w;
            let rr = in_r.re * high_w;
            let ri = in_r.im * high_w;

            let now = lr * lr + li * li + rr * rr + ri * ri;
            let before = self.power_l[k] + self.power_r[k];
            let attack = ((now / (before + 1e-12) - 2.0) * 0.25).clamp(0.0, 1.0);
            self.power_l[k] += (lr * lr + li * li - self.power_l[k]) * SMOOTH;
            self.power_r[k] += (rr * rr + ri * ri - self.power_r[k]) * SMOOTH;
            self.cross[k] += (lr * rr + li * ri - self.cross[k]) * SMOOTH;

            let diff = self.power_l[k] - self.power_r[k];
            let sum = self.power_l[k] + self.power_r[k] + 1e-12;
            let length = (diff * diff + 4.0 * self.cross[k] * self.cross[k]).sqrt();
            let clarity = if self.cross[k] < 0.0 {
                (length + 4.0 * self.cross[k]).max(0.0) / sum
            } else {
                length / sum
            };
            let angle = 0.5 * (2.0 * self.cross[k]).atan2(diff);
            let ul = angle.cos();
            let ur = angle.sin();
            let share = (clarity * 1.15).min(1.0);
            let src_re = (lr * ul + rr * ur) * share;
            let src_im = (li * ul + ri * ur) * share;
            let shared = ul.min(ur).max(0.0);

            let rest_lr = lr - src_re * ul;
            let rest_li = li - src_im * ul;
            let rest_rr = rr - src_re * ur;
            let rest_ri = ri - src_im * ur;
            let ambience = (AMBIENCE * intensity).min(0.95) * (1.0 - 0.7 * attack);
            let stay = 1.0 - ambience;

            self.out_spec[0][k] =
                Complex::new(src_re * (ul - shared) + rest_lr * stay, src_im * (ul - shared) + rest_li * stay);
            self.out_spec[1][k] =
                Complex::new(src_re * (ur - shared) + rest_rr * stay, src_im * (ur - shared) + rest_ri * stay);
            self.out_spec[2][k] =
                Complex::new(src_re * shared * SQRT2, src_im * shared * SQRT2);
            self.out_spec[3][k] = Complex::new(rest_lr * ambience, rest_li * ambience);
            self.out_spec[4][k] = Complex::new(rest_rr * ambience, rest_ri * ambience);
        }
    }
}
