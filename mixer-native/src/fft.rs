use crate::ffi::NativeError;
use realfft::{ComplexToReal, RealFftPlanner, RealToComplex};
use rustfft::num_complex::Complex;
use std::sync::{Arc, OnceLock};

pub const FFT_1024: usize = 1024;
pub const BINS_1024: usize = FFT_1024 / 2 + 1;

pub const FFT_2048: usize = 2048;
/// Number of complex bins produced by `realfft` for N=2048 (caller uses bins `0..1023` for analysis).
pub const BINS_2048: usize = FFT_2048 / 2 + 1;

static R2C_1024: OnceLock<Arc<dyn RealToComplex<f32>>> = OnceLock::new();
static C2R_1024: OnceLock<Arc<dyn ComplexToReal<f32>>> = OnceLock::new();
static R2C_2048: OnceLock<Arc<dyn RealToComplex<f32>>> = OnceLock::new();

#[inline]
pub fn plan_r2c_1024() -> &'static Arc<dyn RealToComplex<f32>> {
    R2C_1024.get_or_init(|| RealFftPlanner::<f32>::new().plan_fft_forward(FFT_1024))
}

#[inline]
pub fn plan_c2r_1024() -> &'static Arc<dyn ComplexToReal<f32>> {
    C2R_1024.get_or_init(|| RealFftPlanner::<f32>::new().plan_fft_inverse(FFT_1024))
}

#[inline]
pub fn plan_r2c_2048() -> &'static Arc<dyn RealToComplex<f32>> {
    R2C_2048.get_or_init(|| RealFftPlanner::<f32>::new().plan_fft_forward(FFT_2048))
}

#[inline]
pub fn scratch_len_r2c_1024() -> usize {
    plan_r2c_1024().get_scratch_len()
}

#[inline]
pub fn scratch_len_c2r_1024() -> usize {
    plan_c2r_1024().get_scratch_len()
}

#[inline]
pub fn scratch_len_r2c_2048() -> usize {
    plan_r2c_2048().get_scratch_len()
}

/// Unnormalized forward real-to-complex FFT of length 1024.
pub fn r2c_1024(
    input: &mut [f32],
    output: &mut [Complex<f32>],
    scratch: &mut [Complex<f32>],
) -> Result<(), NativeError> {
    if input.len() != FFT_1024 || output.len() != BINS_1024 {
        return Err(NativeError::InvalidArg);
    }
    plan_r2c_1024()
        .process_with_scratch(input, output, scratch)
        .map_err(|_| NativeError::InvalidArg)
}

/// Inverse complex-to-real FFT of length 1024 scaled by `1 / 1024`.
/// Zeroes `spectrum[0].im` and `spectrum[512].im` before invoking `realfft`.
pub fn c2r_1024_scaled(
    spectrum: &mut [Complex<f32>],
    output: &mut [f32],
    scratch: &mut [Complex<f32>],
) -> Result<(), NativeError> {
    if spectrum.len() != BINS_1024 || output.len() != FFT_1024 {
        return Err(NativeError::InvalidArg);
    }
    spectrum[0].im = 0.0;
    spectrum[FFT_1024 / 2].im = 0.0;
    plan_c2r_1024()
        .process_with_scratch(spectrum, output, scratch)
        .map_err(|_| NativeError::InvalidArg)?;
    let inv = 1.0_f32 / FFT_1024 as f32;
    for s in output.iter_mut() {
        *s *= inv;
    }
    Ok(())
}

/// Unnormalized forward real-to-complex FFT of length 2048.
/// Writes 1025 complex bins; Phase 2 spectral flux consumes bins `0..1023`.
pub fn r2c_2048(
    input: &mut [f32],
    output: &mut [Complex<f32>],
    scratch: &mut [Complex<f32>],
) -> Result<(), NativeError> {
    if input.len() != FFT_2048 || output.len() != BINS_2048 {
        return Err(NativeError::InvalidArg);
    }
    plan_r2c_2048()
        .process_with_scratch(input, output, scratch)
        .map_err(|_| NativeError::InvalidArg)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::f32::consts::PI;

    #[test]
    fn roundtrip_1024_impulse_and_sine() {
        let mut r2c_scratch = vec![Complex::default(); scratch_len_r2c_1024()];
        let mut c2r_scratch = vec![Complex::default(); scratch_len_c2r_1024()];
        let mut spec = vec![Complex::default(); BINS_1024];

        let mut original = [0.0_f32; FFT_1024];
        for (i, sample) in original.iter_mut().enumerate() {
            let phase = 2.0 * PI * 32.0 * (i as f32) / FFT_1024 as f32;
            *sample = phase.sin() + if i == 17 { 0.5 } else { 0.0 };
        }
        let mut input = original;
        let mut output = [0.0_f32; FFT_1024];

        r2c_1024(&mut input, &mut spec, &mut r2c_scratch).unwrap();
        // Inject non-zero imaginary parts at DC/Nyquist to prove we clear them.
        spec[0].im = 123.0;
        spec[FFT_1024 / 2].im = -456.0;

        c2r_1024_scaled(&mut spec, &mut output, &mut c2r_scratch).unwrap();

        let mse: f32 = original
            .iter()
            .zip(output.iter())
            .map(|(a, b)| (a - b) * (a - b))
            .sum::<f32>()
            / FFT_1024 as f32;
        let rms = mse.sqrt();
        assert!(rms < 1e-5, "roundtrip RMS error too high: {rms}");
    }

    #[test]
    fn r2c_2048_unnormalized_peak_bin() {
        let mut scratch = vec![Complex::default(); scratch_len_r2c_2048()];
        let mut spec = vec![Complex::default(); BINS_2048];
        let mut input = [0.0_f32; FFT_2048];
        let target_bin = 64usize;
        for (i, sample) in input.iter_mut().enumerate() {
            *sample = (2.0 * PI * (target_bin as f32) * (i as f32) / FFT_2048 as f32).cos();
        }
        r2c_2048(&mut input, &mut spec, &mut scratch).unwrap();
        let mag = spec[target_bin].norm();
        assert!(
            (mag - (FFT_2048 as f32 / 2.0)).abs() < 1e-2,
            "expected unnormalized peak ~1024.0, got {mag}"
        );
    }

    #[test]
    fn rejects_wrong_buffer_lengths() {
        let mut short_in = [0.0_f32; 512];
        let mut spec = vec![Complex::default(); BINS_1024];
        let mut scratch = vec![Complex::default(); scratch_len_r2c_1024()];
        assert_eq!(
            r2c_1024(&mut short_in, &mut spec, &mut scratch),
            Err(NativeError::InvalidArg)
        );
    }
}
