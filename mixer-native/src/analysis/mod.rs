pub mod bpm;
pub mod features;
pub mod key;
pub mod normalization;
pub mod spectral_flux;

use crate::ffi::{
    borrow_handle, box_handle, direct_f32_slice, drop_handle, ffi_guard, ffi_guard_ptr, NativeError,
};
use jni::objects::{JByteBuffer, JClass, JDoubleArray, JFloatArray};
use jni::sys::{jboolean, jdouble, jfloat, jint, jlong, JNI_TRUE};
use jni::JNIEnv;
use normalization::LoudnessMeter;

const BPM_OUT_LEN: usize = 8;
const KEY_OUT_LEN: usize = 5;
const FEATURES_HEADER_LEN: usize = 21;
const FEATURES_CANDIDATES_LEN: usize = 16;

fn checked_planar_len(channels: jint, frames: jint) -> Result<(usize, usize, jint), NativeError> {
    if channels <= 0 || frames < 0 {
        return Err(NativeError::InvalidArg);
    }
    let ch = channels as usize;
    let fr = frames as usize;
    let total = ch.checked_mul(fr).ok_or(NativeError::InvalidArg)?;
    let total_jint = i32::try_from(total).map_err(|_| NativeError::InvalidArg)?;
    Ok((ch, fr, total_jint))
}

#[no_mangle]
pub extern "system" fn Java_io_github_mochilabs_mixer_NativeAnalysisBridge_nativeDetectBpm(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
    pcm_buf: JByteBuffer<'_>,
    channels: jint,
    frames: jint,
    sample_rate: jint,
    min_bpm: jfloat,
    max_bpm: jfloat,
    out: JDoubleArray<'_>,
) -> jint {
    ffi_guard(|| {
        if out.is_null() {
            return Err(NativeError::NullPointer);
        }
        let out_len = env
            .get_array_length(&out)
            .map_err(|_| NativeError::InvalidArg)? as usize;
        if out_len < BPM_OUT_LEN {
            return Err(NativeError::BufferTooSmall);
        }
        if sample_rate <= 0 || !min_bpm.is_finite() || !max_bpm.is_finite() || min_bpm <= 0.0 || max_bpm < min_bpm {
            return Err(NativeError::InvalidArg);
        }
        let (ch, fr, total_jint) = checked_planar_len(channels, frames)?;
        let pcm = unsafe { direct_f32_slice(&env, &pcm_buf, 0, total_jint)? };

        let mut result = [0.0_f64; BPM_OUT_LEN];
        match bpm::detect(pcm, ch, fr, sample_rate, min_bpm, max_bpm) {
            Some(det) => {
                result[0] = 0.0; // OK
                result[1] = det.bpm as f64;
                result[2] = det.confidence as f64;
                result[3] = det.first_beat_idx as f64;
                result[4] = det.phase_hops;
                result[5] = det.downbeat_hop_offset;
                result[6] = det.downbeat_confidence as f64;
                result[7] = if det.is_non_44_meter { 1.0 } else { 0.0 };
            }
            None => {
                result[0] = 1.0; // NO_PULSE
            }
        }
        env.set_double_array_region(&out, 0, &result)
            .map_err(|_| NativeError::Internal)?;
        Ok(NativeError::Ok.code())
    })
}

#[no_mangle]
pub extern "system" fn Java_io_github_mochilabs_mixer_NativeAnalysisBridge_nativeDetectKey(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
    pcm_buf: JByteBuffer<'_>,
    channels: jint,
    frames: jint,
    max_samples: jint,
    out: JDoubleArray<'_>,
) -> jint {
    ffi_guard(|| {
        if out.is_null() {
            return Err(NativeError::NullPointer);
        }
        let out_len = env
            .get_array_length(&out)
            .map_err(|_| NativeError::InvalidArg)? as usize;
        if out_len < KEY_OUT_LEN {
            return Err(NativeError::BufferTooSmall);
        }
        if max_samples <= 0 {
            return Err(NativeError::InvalidArg);
        }
        let (ch, fr, total_jint) = checked_planar_len(channels, frames)?;
        let pcm = unsafe { direct_f32_slice(&env, &pcm_buf, 0, total_jint)? };
        let res = key::analyze(pcm, ch, fr, max_samples as usize);
        let packed = [
            res.status as i32 as f64,
            res.pitch_class as f64,
            res.mode as f64,
            res.confidence as f64,
            res.window_end_ms as f64,
        ];
        env.set_double_array_region(&out, 0, &packed)
            .map_err(|_| NativeError::Internal)?;
        Ok(NativeError::Ok.code())
    })
}

#[no_mangle]
pub extern "system" fn Java_io_github_mochilabs_mixer_NativeAnalysisBridge_nativeAnalyzeFeatures(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
    pcm_buf: JByteBuffer<'_>,
    channels: jint,
    frames: jint,
    window_start_ms: jlong,
    has_grid: jboolean,
    grid_period_ms: jdouble,
    out_header: JDoubleArray<'_>,
    out_candidates: JDoubleArray<'_>,
) -> jint {
    ffi_guard(|| {
        if out_header.is_null() || out_candidates.is_null() {
            return Err(NativeError::NullPointer);
        }
        let h_len = env
            .get_array_length(&out_header)
            .map_err(|_| NativeError::InvalidArg)? as usize;
        let c_len = env
            .get_array_length(&out_candidates)
            .map_err(|_| NativeError::InvalidArg)? as usize;
        if h_len < FEATURES_HEADER_LEN || c_len < FEATURES_CANDIDATES_LEN {
            return Err(NativeError::BufferTooSmall);
        }
        let (ch, fr, total_jint) = checked_planar_len(channels, frames)?;
        let pcm = unsafe { direct_f32_slice(&env, &pcm_buf, 0, total_jint)? };
        let period = if has_grid == JNI_TRUE {
            Some(grid_period_ms)
        } else {
            None
        };
        let res = features::analyze(pcm, ch, fr, window_start_ms, period);

        let mut header = [0.0_f64; FEATURES_HEADER_LEN];
        header[0] = res.window_start_ms as f64;
        header[1] = res.window_end_ms as f64;
        header[2] = res.rms as f64;
        header[3] = if res.rhythmic_stability.is_some() { 1.0 } else { 0.0 };
        header[4] = res.rhythmic_stability.unwrap_or(0.0) as f64;
        header[5] = res.key.status as i32 as f64;
        header[6] = res.key.pitch_class as f64;
        header[7] = res.key.mode as f64;
        header[8] = res.key.confidence as f64;
        header[9] = res.leading_silence_ms as f64;
        header[10] = res.trailing_silence_ms as f64;
        header[11] = res.phrase_confidence as f64;
        header[12] = res.phrase_boundary_ms as f64;
        header[13] = res.unknown_reason_code as f64;
        header[14] = res.end_rms as f64;
        header[15] = res.peak_body_rms as f64;
        header[16] = if res.outro_start_ms.is_some() { 1.0 } else { 0.0 };
        header[17] = res.outro_start_ms.unwrap_or(0) as f64;
        header[18] = if res.intro_drop_ms.is_some() { 1.0 } else { 0.0 };
        header[19] = res.intro_drop_ms.unwrap_or(0) as f64;
        header[20] = res.candidates.len().min(8) as f64;

        let mut cand_buf = [0.0_f64; FEATURES_CANDIDATES_LEN];
        for (idx, c) in res.candidates.iter().take(8).enumerate() {
            cand_buf[idx * 2] = c.position_ms as f64;
            cand_buf[idx * 2 + 1] = c.energy as f64;
        }

        env.set_double_array_region(&out_header, 0, &header)
            .map_err(|_| NativeError::Internal)?;
        env.set_double_array_region(&out_candidates, 0, &cand_buf)
            .map_err(|_| NativeError::Internal)?;
        Ok(NativeError::Ok.code())
    })
}

#[no_mangle]
pub extern "system" fn Java_io_github_mochilabs_mixer_NativeAnalysisBridge_nativeLoudnessCreate(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    sample_rate: jint,
) -> jlong {
    ffi_guard_ptr(|| {
        let meter = LoudnessMeter::new(sample_rate).ok_or(NativeError::UnsupportedSampleRate)?;
        Ok(box_handle(meter))
    })
}

#[no_mangle]
pub extern "system" fn Java_io_github_mochilabs_mixer_NativeAnalysisBridge_nativeLoudnessFeed(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    pcm_buf: JByteBuffer<'_>,
    channels: jint,
    frames: jint,
) -> jint {
    ffi_guard(|| {
        let mut meter = unsafe { borrow_handle::<LoudnessMeter>(handle)? };
        let (ch, fr, total_jint) = checked_planar_len(channels, frames)?;
        if fr == 0 {
            return Ok(NativeError::Ok.code());
        }
        let pcm = unsafe { direct_f32_slice(&env, &pcm_buf, 0, total_jint)? };
        meter.feed(pcm, ch, fr);
        Ok(NativeError::Ok.code())
    })
}

#[no_mangle]
pub extern "system" fn Java_io_github_mochilabs_mixer_NativeAnalysisBridge_nativeLoudnessFinish(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    out: JFloatArray<'_>,
) -> jint {
    ffi_guard(|| {
        if out.is_null() {
            return Err(NativeError::NullPointer);
        }
        let out_len = env
            .get_array_length(&out)
            .map_err(|_| NativeError::InvalidArg)? as usize;
        if out_len < 1 {
            return Err(NativeError::BufferTooSmall);
        }
        let meter = unsafe { borrow_handle::<LoudnessMeter>(handle)? };
        let lufs = [meter.finish()];
        env.set_float_array_region(&out, 0, &lufs)
            .map_err(|_| NativeError::Internal)?;
        Ok(NativeError::Ok.code())
    })
}

#[no_mangle]
pub extern "system" fn Java_io_github_mochilabs_mixer_NativeAnalysisBridge_nativeLoudnessReset(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
) -> jint {
    ffi_guard(|| {
        let mut meter = unsafe { borrow_handle::<LoudnessMeter>(handle)? };
        meter.reset();
        Ok(NativeError::Ok.code())
    })
}

#[no_mangle]
pub extern "system" fn Java_io_github_mochilabs_mixer_NativeAnalysisBridge_nativeLoudnessDestroy(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
) -> jint {
    ffi_guard(|| {
        unsafe { drop_handle::<LoudnessMeter>(handle)? };
        Ok(NativeError::Ok.code())
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::f32::consts::PI;

    #[test]
    fn loudness_meter_1khz_0dbfs_left_only() {
        let sr = 48_000;
        let mut meter = LoudnessMeter::new(sr).unwrap();
        let total = sr as usize * 2;
        let mut buf = vec![0.0_f32; 1920 * 2];
        let mut off = 0usize;
        while off < total {
            let n = (total - off).min(1920);
            for i in 0..n {
                buf[i] = (2.0 * PI * 997.0 * (off + i) as f32 / sr as f32).sin();
                buf[n + i] = 0.0;
            }
            meter.feed(&buf[..2 * n], 2, n);
            off += n;
        }
        let lufs = meter.finish();
        assert!((lufs - (-3.01)).abs() < 0.2, "got {lufs}");
        // Second read-only finish() must return identical value.
        assert_eq!(lufs, meter.finish());
    }

    #[test]
    fn loudness_meter_silence_and_empty() {
        let mut meter = LoudnessMeter::new(48_000).unwrap();
        assert_eq!(meter.finish(), -70.0);
        let silence = vec![0.0_f32; 48_000 * 2];
        meter.feed(&silence, 2, 48_000);
        assert_eq!(meter.finish(), -70.0);
    }

    #[test]
    fn key_detector_major_and_unknown() {
        let sr = 48_000_f64;
        let n = 96_000usize;
        let mut pcm = vec![0.0_f32; n];
        let pitches = [0.0, 4.0, 7.0];
        let weights = [1.0, 0.7, 0.5];
        for i in 0..n {
            let mut s = 0.0;
            for (p, w) in pitches.iter().zip(weights.iter()) {
                let f = 440.0 * 2.0_f64.powf((48.0 + p - 69.0) / 12.0);
                s += w * (2.0 * std::f64::consts::PI * f * i as f64 / sr).sin();
            }
            pcm[i] = (s * 0.1) as f32;
        }
        let res = key::analyze(&pcm, 1, n, 48_000 * 60);
        assert_eq!(res.status, key::KeyStatus::Candidate);
        assert_eq!(res.pitch_class, 0);
        assert_eq!(res.mode, 0);
        assert_eq!(res.window_end_ms, 2000);

        let empty = key::analyze(&[], 1, 0, 48_000);
        assert_eq!(empty.status, key::KeyStatus::EmptyAudio);
    }

    #[test]
    fn bpm_detector_120_click_and_4000hz_fallback() {
        let sr = 48_000usize;
        let total = 10 * sr;
        let mut pcm = vec![0.0_f32; total];
        let period = sr / 2;
        let mut pos = sr / 4;
        while pos + 64 < total {
            for i in 0..64 {
                pcm[pos + i] = 1.0;
            }
            pos += period;
        }
        let det = bpm::detect(&pcm, 1, total, sr as i32, 60.0, 200.0).unwrap();
        assert!((det.bpm - 120.0).abs() < 0.5, "got {}", det.bpm);

        // 4000 Hz energy-flux fallback path
        let sr4 = 4_000usize;
        let total4 = 12 * sr4;
        let mut pcm4 = vec![0.0_f32; total4];
        let mut p = sr4 / 4;
        while p + 4 < total4 {
            for i in 0..4 {
                pcm4[p + i] = 1.0;
            }
            p += sr4 / 2;
        }
        let det4 = bpm::detect(&pcm4, 1, total4, sr4 as i32, 60.0, 200.0).unwrap();
        assert_eq!(det4.bpm, 120.0);
    }
}
