use crate::ffi::NativeError;
use crate::fft::{
    c2r_1024_scaled, r2c_1024, scratch_len_c2r_1024, scratch_len_r2c_1024, BINS_1024, FFT_1024,
};
use rustfft::num_complex::Complex;
use std::sync::Arc;

pub const BLOCK: usize = 512;
pub const SIZE: usize = FFT_1024;
pub const BINS: usize = BINS_1024;
/// 513 padded up to a multiple of 8 (`65 * 8 = 520`), keeping every row 32-byte aligned for AVX2.
pub const PADDED_BINS: usize = 520;

#[repr(C, align(32))]
#[derive(Clone, Copy)]
pub struct AlignedSpectrum(pub [f32; PADDED_BINS]);

impl Default for AlignedSpectrum {
    fn default() -> Self {
        Self([0.0; PADDED_BINS])
    }
}

pub struct HrirIrData {
    pub speakers: usize,
    pub partitions: usize,
    pub gain: f32,
    /// Layout: `[p * speakers * 2 + s * 2 + ear]`
    spec_re: Vec<AlignedSpectrum>,
    spec_im: Vec<AlignedSpectrum>,
}

impl HrirIrData {
    pub fn from_flat(
        responses_flat: &[f32],
        lengths: &[i32],
        speakers: usize,
        gain: f32,
    ) -> Result<Arc<Self>, NativeError> {
        if speakers == 0 || speakers > 8 || lengths.len() != speakers * 2 || !gain.is_finite() {
            return Err(NativeError::InvalidArg);
        }
        let mut total_expected = 0usize;
        let mut max_len = 0usize;
        for &len in lengths {
            if len < 0 {
                return Err(NativeError::InvalidArg);
            }
            let u = len as usize;
            total_expected = total_expected.checked_add(u).ok_or(NativeError::InvalidArg)?;
            if u > max_len {
                max_len = u;
            }
        }
        if max_len == 0 || responses_flat.len() != total_expected {
            return Err(NativeError::InvalidArg);
        }

        let partitions = (max_len + BLOCK - 1) / BLOCK;
        let total_spectra = partitions * speakers * 2;
        let mut spec_re = vec![AlignedSpectrum::default(); total_spectra];
        let mut spec_im = vec![AlignedSpectrum::default(); total_spectra];

        let mut time_buf = [0.0_f32; SIZE];
        let mut freq_buf = vec![Complex::<f32>::default(); BINS];
        let mut scratch = vec![Complex::<f32>::default(); scratch_len_r2c_1024()];

        let mut offsets = Vec::with_capacity(lengths.len());
        let mut cursor = 0usize;
        for &len in lengths {
            offsets.push(cursor);
            cursor += len as usize;
        }

        for p in 0..partitions {
            let from = p * BLOCK;
            for s in 0..speakers {
                for ear in 0..2 {
                    let ch = s * 2 + ear;
                    let r_len = lengths[ch] as usize;
                    let r_off = offsets[ch];
                    time_buf.fill(0.0);
                    if from < r_len {
                        let take = (r_len - from).min(BLOCK);
                        time_buf[..take].copy_from_slice(&responses_flat[r_off + from..r_off + from + take]);
                    }
                    r2c_1024(&mut time_buf, &mut freq_buf, &mut scratch)?;
                    let idx = p * speakers * 2 + s * 2 + ear;
                    for (k, c) in freq_buf.iter().enumerate() {
                        spec_re[idx].0[k] = c.re;
                        spec_im[idx].0[k] = c.im;
                    }
                }
            }
        }

        Ok(Arc::new(Self {
            speakers,
            partitions,
            gain,
            spec_re,
            spec_im,
        }))
    }
}

pub struct PartitionedConvolver {
    ir: Arc<HrirIrData>,
    /// Layout: `[p * speakers + s]`
    feed_re: Vec<AlignedSpectrum>,
    feed_im: Vec<AlignedSpectrum>,
    window: Vec<[f32; SIZE]>,
    time_scratch: [f32; SIZE],
    freq_scratch: [Complex<f32>; BINS],
    r2c_scratch: Vec<Complex<f32>>,
    c2r_scratch: Vec<Complex<f32>>,
    ears: [[f32; SIZE]; 2],
    sum_re: [AlignedSpectrum; 2],
    sum_im: [AlignedSpectrum; 2],
    newest: usize,
}

impl PartitionedConvolver {
    pub fn new(ir: Arc<HrirIrData>) -> Self {
        let count = ir.partitions * ir.speakers;
        let speakers = ir.speakers;
        Self {
            ir,
            feed_re: vec![AlignedSpectrum::default(); count],
            feed_im: vec![AlignedSpectrum::default(); count],
            window: vec![[0.0; SIZE]; speakers],
            time_scratch: [0.0; SIZE],
            freq_scratch: [Complex::default(); BINS],
            r2c_scratch: vec![Complex::default(); scratch_len_r2c_1024()],
            c2r_scratch: vec![Complex::default(); scratch_len_c2r_1024()],
            ears: [[0.0; SIZE]; 2],
            sum_re: [AlignedSpectrum::default(), AlignedSpectrum::default()],
            sum_im: [AlignedSpectrum::default(), AlignedSpectrum::default()],
            newest: 0,
        }
    }

    pub fn ir(&self) -> &Arc<HrirIrData> {
        &self.ir
    }

    pub fn reset(&mut self) {
        for s in &mut self.feed_re {
            s.0.fill(0.0);
        }
        for s in &mut self.feed_im {
            s.0.fill(0.0);
        }
        for w in &mut self.window {
            w.fill(0.0);
        }
    }

    pub fn process(
        &mut self,
        feeds: &[&[f32]],
        out_l: &mut [f32],
        out_r: &mut [f32],
    ) -> Result<(), NativeError> {
        let parts = self.ir.partitions;
        let speakers = self.ir.speakers;
        debug_assert_eq!(feeds.len(), speakers);

        self.newest = if self.newest == 0 {
            parts - 1
        } else {
            self.newest - 1
        };

        for s in 0..speakers {
            let win = &mut self.window[s];
            win.copy_within(BLOCK..SIZE, 0);
            win[BLOCK..SIZE].copy_from_slice(&feeds[s][..BLOCK]);
            self.time_scratch.copy_from_slice(win);
            r2c_1024(&mut self.time_scratch, &mut self.freq_scratch, &mut self.r2c_scratch)?;
            let dst = self.newest * speakers + s;
            let dst_re = &mut self.feed_re[dst].0;
            let dst_im = &mut self.feed_im[dst].0;
            for (k, c) in self.freq_scratch.iter().enumerate() {
                dst_re[k] = c.re;
                dst_im[k] = c.im;
            }
        }

        self.sum_re[0].0.fill(0.0);
        self.sum_im[0].0.fill(0.0);
        self.sum_re[1].0.fill(0.0);
        self.sum_im[1].0.fill(0.0);

        let (sum_re0, sum_re1) = self.sum_re.split_at_mut(1);
        let (sum_im0, sum_im1) = self.sum_im.split_at_mut(1);
        let yr0 = &mut sum_re0[0];
        let yr1 = &mut sum_re1[0];
        let yi0 = &mut sum_im0[0];
        let yi1 = &mut sum_im1[0];

        for p in 0..parts {
            let feed_p = if self.newest + p >= parts {
                self.newest + p - parts
            } else {
                self.newest + p
            };
            for s in 0..speakers {
                let x_idx = feed_p * speakers + s;
                let h_base = p * speakers * 2 + s * 2;
                let xr = &self.feed_re[x_idx];
                let xi = &self.feed_im[x_idx];
                let hr0 = &self.ir.spec_re[h_base];
                let hi0 = &self.ir.spec_im[h_base];
                let hr1 = &self.ir.spec_re[h_base + 1];
                let hi1 = &self.ir.spec_im[h_base + 1];
                mac_2ears(xr, xi, hr0, hi0, hr1, hi1, yr0, yi0, yr1, yi1);
            }
        }

        for ear in 0..2 {
            let sr = &self.sum_re[ear].0;
            let si = &self.sum_im[ear].0;
            for k in 0..BINS {
                self.freq_scratch[k] = Complex::new(sr[k], si[k]);
            }
            c2r_1024_scaled(
                &mut self.freq_scratch,
                &mut self.ears[ear],
                &mut self.c2r_scratch,
            )?;
        }

        out_l[..BLOCK].copy_from_slice(&self.ears[0][BLOCK..SIZE]);
        out_r[..BLOCK].copy_from_slice(&self.ears[1][BLOCK..SIZE]);
        Ok(())
    }
}

/// Takes [`AlignedSpectrum`] rather than bare arrays: the AVX2 kernel uses aligned loads, and
/// a misaligned row would fault the process, which `catch_unwind` cannot stop.
#[inline]
#[allow(clippy::too_many_arguments)]
fn mac_2ears(
    AlignedSpectrum(xr): &AlignedSpectrum,
    AlignedSpectrum(xi): &AlignedSpectrum,
    AlignedSpectrum(hr0): &AlignedSpectrum,
    AlignedSpectrum(hi0): &AlignedSpectrum,
    AlignedSpectrum(hr1): &AlignedSpectrum,
    AlignedSpectrum(hi1): &AlignedSpectrum,
    AlignedSpectrum(yr0): &mut AlignedSpectrum,
    AlignedSpectrum(yi0): &mut AlignedSpectrum,
    AlignedSpectrum(yr1): &mut AlignedSpectrum,
    AlignedSpectrum(yi1): &mut AlignedSpectrum,
) {
    #[cfg(any(target_arch = "x86", target_arch = "x86_64"))]
    {
        if std::is_x86_feature_detected!("avx2") && std::is_x86_feature_detected!("fma") {
            // SAFETY: AVX2 and FMA were detected, and `AlignedSpectrum` rows are 32-byte aligned.
            unsafe {
                mac_2ears_avx2_fma(xr, xi, hr0, hi0, hr1, hi1, yr0, yi0, yr1, yi1);
            }
            return;
        }
    }
    #[cfg(target_arch = "aarch64")]
    {
        // SAFETY: NEON is a baseline AArch64 feature; row lengths are fixed by the types.
        unsafe {
            mac_2ears_neon(xr, xi, hr0, hi0, hr1, hi1, yr0, yi0, yr1, yi1);
        }
        return;
    }
    #[cfg(not(target_arch = "aarch64"))]
    mac_2ears_scalar(xr, xi, hr0, hi0, hr1, hi1, yr0, yi0, yr1, yi1);
}

#[allow(dead_code, clippy::too_many_arguments)]
fn mac_2ears_scalar(
    xr: &[f32; PADDED_BINS],
    xi: &[f32; PADDED_BINS],
    hr0: &[f32; PADDED_BINS],
    hi0: &[f32; PADDED_BINS],
    hr1: &[f32; PADDED_BINS],
    hi1: &[f32; PADDED_BINS],
    yr0: &mut [f32; PADDED_BINS],
    yi0: &mut [f32; PADDED_BINS],
    yr1: &mut [f32; PADDED_BINS],
    yi1: &mut [f32; PADDED_BINS],
) {
    for k in 0..BINS {
        let rx = xr[k];
        let ix = xi[k];
        yr0[k] += rx * hr0[k] - ix * hi0[k];
        yi0[k] += rx * hi0[k] + ix * hr0[k];
        yr1[k] += rx * hr1[k] - ix * hi1[k];
        yi1[k] += rx * hi1[k] + ix * hr1[k];
    }
}

/// # Safety
/// Requires AVX2 and FMA, and every row must be 32-byte aligned.
#[cfg(any(target_arch = "x86", target_arch = "x86_64"))]
#[target_feature(enable = "avx2,fma")]
#[allow(clippy::too_many_arguments)]
unsafe fn mac_2ears_avx2_fma(
    xr: &[f32; PADDED_BINS],
    xi: &[f32; PADDED_BINS],
    hr0: &[f32; PADDED_BINS],
    hi0: &[f32; PADDED_BINS],
    hr1: &[f32; PADDED_BINS],
    hi1: &[f32; PADDED_BINS],
    yr0: &mut [f32; PADDED_BINS],
    yi0: &mut [f32; PADDED_BINS],
    yr1: &mut [f32; PADDED_BINS],
    yi1: &mut [f32; PADDED_BINS],
) {
    #[cfg(target_arch = "x86")]
    use std::arch::x86::*;
    #[cfg(target_arch = "x86_64")]
    use std::arch::x86_64::*;

    let mut k = 0usize;
    while k < PADDED_BINS {
        let v_xr = _mm256_load_ps(xr.as_ptr().add(k));
        let v_xi = _mm256_load_ps(xi.as_ptr().add(k));

        let v_hr0 = _mm256_load_ps(hr0.as_ptr().add(k));
        let v_hi0 = _mm256_load_ps(hi0.as_ptr().add(k));
        let mut acc_r0 = _mm256_load_ps(yr0.as_ptr().add(k));
        let mut acc_i0 = _mm256_load_ps(yi0.as_ptr().add(k));
        acc_r0 = _mm256_fmadd_ps(v_xr, v_hr0, acc_r0);
        acc_r0 = _mm256_fnmadd_ps(v_xi, v_hi0, acc_r0);
        acc_i0 = _mm256_fmadd_ps(v_xr, v_hi0, acc_i0);
        acc_i0 = _mm256_fmadd_ps(v_xi, v_hr0, acc_i0);
        _mm256_store_ps(yr0.as_mut_ptr().add(k), acc_r0);
        _mm256_store_ps(yi0.as_mut_ptr().add(k), acc_i0);

        let v_hr1 = _mm256_load_ps(hr1.as_ptr().add(k));
        let v_hi1 = _mm256_load_ps(hi1.as_ptr().add(k));
        let mut acc_r1 = _mm256_load_ps(yr1.as_ptr().add(k));
        let mut acc_i1 = _mm256_load_ps(yi1.as_ptr().add(k));
        acc_r1 = _mm256_fmadd_ps(v_xr, v_hr1, acc_r1);
        acc_r1 = _mm256_fnmadd_ps(v_xi, v_hi1, acc_r1);
        acc_i1 = _mm256_fmadd_ps(v_xr, v_hi1, acc_i1);
        acc_i1 = _mm256_fmadd_ps(v_xi, v_hr1, acc_i1);
        _mm256_store_ps(yr1.as_mut_ptr().add(k), acc_r1);
        _mm256_store_ps(yi1.as_mut_ptr().add(k), acc_i1);

        k += 8;
    }
}

/// # Safety
/// Requires NEON.
#[cfg(target_arch = "aarch64")]
#[allow(clippy::too_many_arguments)]
unsafe fn mac_2ears_neon(
    xr: &[f32; PADDED_BINS],
    xi: &[f32; PADDED_BINS],
    hr0: &[f32; PADDED_BINS],
    hi0: &[f32; PADDED_BINS],
    hr1: &[f32; PADDED_BINS],
    hi1: &[f32; PADDED_BINS],
    yr0: &mut [f32; PADDED_BINS],
    yi0: &mut [f32; PADDED_BINS],
    yr1: &mut [f32; PADDED_BINS],
    yi1: &mut [f32; PADDED_BINS],
) {
    use std::arch::aarch64::*;

    let mut k = 0usize;
    while k < PADDED_BINS {
        let v_xr = vld1q_f32(xr.as_ptr().add(k));
        let v_xi = vld1q_f32(xi.as_ptr().add(k));

        let v_hr0 = vld1q_f32(hr0.as_ptr().add(k));
        let v_hi0 = vld1q_f32(hi0.as_ptr().add(k));
        let mut acc_r0 = vld1q_f32(yr0.as_ptr().add(k));
        let mut acc_i0 = vld1q_f32(yi0.as_ptr().add(k));
        acc_r0 = vfmaq_f32(acc_r0, v_xr, v_hr0);
        acc_r0 = vfmsq_f32(acc_r0, v_xi, v_hi0);
        acc_i0 = vfmaq_f32(acc_i0, v_xr, v_hi0);
        acc_i0 = vfmaq_f32(acc_i0, v_xi, v_hr0);
        vst1q_f32(yr0.as_mut_ptr().add(k), acc_r0);
        vst1q_f32(yi0.as_mut_ptr().add(k), acc_i0);

        let v_hr1 = vld1q_f32(hr1.as_ptr().add(k));
        let v_hi1 = vld1q_f32(hi1.as_ptr().add(k));
        let mut acc_r1 = vld1q_f32(yr1.as_ptr().add(k));
        let mut acc_i1 = vld1q_f32(yi1.as_ptr().add(k));
        acc_r1 = vfmaq_f32(acc_r1, v_xr, v_hr1);
        acc_r1 = vfmsq_f32(acc_r1, v_xi, v_hi1);
        acc_i1 = vfmaq_f32(acc_i1, v_xr, v_hi1);
        acc_i1 = vfmaq_f32(acc_i1, v_xi, v_hr1);
        vst1q_f32(yr1.as_mut_ptr().add(k), acc_r1);
        vst1q_f32(yi1.as_mut_ptr().add(k), acc_i1);

        k += 4;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn simd_mac_matches_scalar() {
        let row = |seed: f32| {
            let mut r = AlignedSpectrum::default();
            for (k, v) in r.0[..BINS].iter_mut().enumerate() {
                *v = (k as f32 * seed).sin();
            }
            r
        };
        let x = [row(0.11), row(0.23), row(0.37), row(0.41), row(0.53), row(0.67)];
        let start = [row(0.71), row(0.83), row(0.97), row(1.03)];
        let mut simd = start;
        let mut scalar = start;
        {
            let [a, b, c, d] = &mut simd;
            mac_2ears(&x[0], &x[1], &x[2], &x[3], &x[4], &x[5], a, b, c, d);
        }
        {
            let [a, b, c, d] = &mut scalar;
            mac_2ears_scalar(
                &x[0].0, &x[1].0, &x[2].0, &x[3].0, &x[4].0, &x[5].0, &mut a.0, &mut b.0, &mut c.0,
                &mut d.0,
            );
        }
        for (out, want) in simd.iter().zip(&scalar) {
            for k in 0..BINS {
                assert!((out.0[k] - want.0[k]).abs() < 1e-5, "bin {k}: {} vs {}", out.0[k], want.0[k]);
            }
        }
    }
}
