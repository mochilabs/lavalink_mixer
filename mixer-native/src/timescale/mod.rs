pub mod ncc;
pub mod ring;
pub mod wsola;

use crate::ffi::{
    borrow_handle, box_handle, direct_f32_slice, direct_f32_slice_mut, direct_i64_slice_mut,
    drop_handle, ffi_guard, ffi_guard_ptr, NativeError,
};
use jni::objects::{JByteBuffer, JClass};
use jni::sys::{jdouble, jint, jlong};
use jni::JNIEnv;
use wsola::TimescaleProcessor;

#[no_mangle]
pub extern "system" fn Java_io_github_mochilabs_mixer_NativeTimescaleBridge_nativeCreate(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    channels: jint,
    sample_rate: jint,
) -> jlong {
    ffi_guard_ptr(|| {
        if channels <= 0 || channels > 16 || sample_rate < 8_000 || sample_rate > 192_000 {
            return Err(NativeError::InvalidArg);
        }
        let proc = TimescaleProcessor::new(channels as usize, sample_rate as u32)
            .map_err(|_| NativeError::InvalidArg)?;
        Ok(box_handle(proc))
    })
}

#[no_mangle]
pub extern "system" fn Java_io_github_mochilabs_mixer_NativeTimescaleBridge_nativeDestroy(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
) -> jint {
    ffi_guard(|| {
        unsafe { drop_handle::<TimescaleProcessor>(handle)? };
        Ok(NativeError::Ok.code())
    })
}

#[no_mangle]
pub extern "system" fn Java_io_github_mochilabs_mixer_NativeTimescaleBridge_nativeSetSpeed(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    speed: jdouble,
) -> jint {
    ffi_guard(|| {
        let mut proc = unsafe { borrow_handle::<TimescaleProcessor>(handle)? };
        proc.set_speed(speed).map_err(|_| NativeError::InvalidArg)?;
        Ok(NativeError::Ok.code())
    })
}

#[no_mangle]
pub extern "system" fn Java_io_github_mochilabs_mixer_NativeTimescaleBridge_nativeReset(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
) -> jint {
    ffi_guard(|| {
        let mut proc = unsafe { borrow_handle::<TimescaleProcessor>(handle)? };
        proc.reset();
        Ok(NativeError::Ok.code())
    })
}

#[no_mangle]
pub extern "system" fn Java_io_github_mochilabs_mixer_NativeTimescaleBridge_nativeProcess(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    in_buf: JByteBuffer<'_>,
    in_frames: jint,
    in_stride_frames: jint,
    out_buf: JByteBuffer<'_>,
    out_cap_frames: jint,
    meta_buf: JByteBuffer<'_>,
) -> jint {
    ffi_guard(|| {
        let mut proc = unsafe { borrow_handle::<TimescaleProcessor>(handle)? };
        if in_frames < 0 || in_stride_frames < in_frames || out_cap_frames <= 0 {
            return Err(NativeError::InvalidArg);
        }
        let channels = proc.channels() as jint;
        let in_floats = in_stride_frames
            .checked_mul(channels)
            .ok_or(NativeError::InvalidArg)?;
        let out_floats = out_cap_frames
            .checked_mul(channels)
            .ok_or(NativeError::InvalidArg)?;

        let in_slice = unsafe { direct_f32_slice(&env, &in_buf, 0, in_floats)? };
        let out_slice = unsafe { direct_f32_slice_mut(&env, &out_buf, 0, out_floats)? };
        let meta = unsafe { direct_i64_slice_mut(&env, &meta_buf, 3)? };

        proc.push_and_process(
            in_slice,
            in_frames as usize,
            in_stride_frames as usize,
            channels as usize,
        );
        let (out_frames, src_milli, has_more) = proc.pop_output(out_slice, out_cap_frames as usize);
        meta[0] = out_frames as i64;
        meta[1] = src_milli;
        meta[2] = if has_more { 1 } else { 0 };
        Ok(if has_more { 1 } else { 0 })
    })
}

#[no_mangle]
pub extern "system" fn Java_io_github_mochilabs_mixer_NativeTimescaleBridge_nativeDrain(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    out_buf: JByteBuffer<'_>,
    out_cap_frames: jint,
    meta_buf: JByteBuffer<'_>,
) -> jint {
    ffi_guard(|| {
        let mut proc = unsafe { borrow_handle::<TimescaleProcessor>(handle)? };
        if out_cap_frames <= 0 {
            return Err(NativeError::InvalidArg);
        }
        let channels = proc.channels() as jint;
        let out_floats = out_cap_frames
            .checked_mul(channels)
            .ok_or(NativeError::InvalidArg)?;
        let out_slice = unsafe { direct_f32_slice_mut(&env, &out_buf, 0, out_floats)? };
        let meta = unsafe { direct_i64_slice_mut(&env, &meta_buf, 3)? };

        let (out_frames, src_milli, has_more) = proc.pop_output(out_slice, out_cap_frames as usize);
        meta[0] = out_frames as i64;
        meta[1] = src_milli;
        meta[2] = if has_more { 1 } else { 0 };
        Ok(if has_more { 1 } else { 0 })
    })
}

#[no_mangle]
pub extern "system" fn Java_io_github_mochilabs_mixer_NativeTimescaleBridge_nativeFlush(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    out_buf: JByteBuffer<'_>,
    out_cap_frames: jint,
    meta_buf: JByteBuffer<'_>,
) -> jint {
    ffi_guard(|| {
        let mut proc = unsafe { borrow_handle::<TimescaleProcessor>(handle)? };
        if out_cap_frames <= 0 {
            return Err(NativeError::InvalidArg);
        }
        let channels = proc.channels() as jint;
        let out_floats = out_cap_frames
            .checked_mul(channels)
            .ok_or(NativeError::InvalidArg)?;
        let out_slice = unsafe { direct_f32_slice_mut(&env, &out_buf, 0, out_floats)? };
        let meta = unsafe { direct_i64_slice_mut(&env, &meta_buf, 3)? };

        proc.flush();
        let (out_frames, src_milli, has_more) = proc.pop_output(out_slice, out_cap_frames as usize);
        meta[0] = out_frames as i64;
        meta[1] = src_milli;
        meta[2] = if has_more { 1 } else { 0 };
        Ok(if has_more { 1 } else { 0 })
    })
}

#[cfg(test)]
mod tests {
    use super::wsola::TimescaleProcessor;
    use std::f64::consts::PI;

    fn run_processor(proc: &mut TimescaleProcessor, left: &[f32], right: &[f32], chunk_size: usize) -> (Vec<f32>, Vec<f32>, i64) {
        let mut out_l = Vec::new();
        let mut out_r = Vec::new();
        let mut total_src_milli = 0i64;
        let mut in_buf = vec![0.0f32; chunk_size * 2];
        let cap = 4096;
        let mut out_buf = vec![0.0f32; cap * 2];

        let mut pos = 0;
        while pos < left.len() {
            let n = (left.len() - pos).min(chunk_size);
            in_buf[..n].copy_from_slice(&left[pos..pos + n]);
            in_buf[n..2 * n].copy_from_slice(&right[pos..pos + n]);
            proc.push_and_process(&in_buf[..2 * n], n, n, 2);
            loop {
                let (got, src_milli, more) = proc.pop_output(&mut out_buf, cap);
                if got > 0 {
                    out_l.extend_from_slice(&out_buf[..got]);
                    out_r.extend_from_slice(&out_buf[cap..cap + got]);
                    total_src_milli += src_milli;
                }
                if !more {
                    break;
                }
            }
            pos += n;
        }
        proc.flush();
        loop {
            let (got, src_milli, more) = proc.pop_output(&mut out_buf, cap);
            if got > 0 {
                out_l.extend_from_slice(&out_buf[..got]);
                out_r.extend_from_slice(&out_buf[cap..cap + got]);
                total_src_milli += src_milli;
            }
            if !more {
                break;
            }
        }
        (out_l, out_r, total_src_milli)
    }

    #[test]
    fn phase_aligned_click_track_has_zero_lr_skew_and_sub_1ms_source_accuracy() {
        let sr = 48_000;
        let total_samples = sr * 6;
        let period = sr / 2; // 120 BPM = 24,000 samples
        let mut input = vec![0.0f32; total_samples];
        let mut click_positions = Vec::new();
        let mut p = 4800; // 100ms
        while p + 128 < total_samples {
            click_positions.push(p);
            for k in 0..48 {
                input[p + k] = 0.7 * (1.0 - k as f32 / 48.0);
            }
            p += period;
        }

        for &speed in &[0.88, 0.94, 0.96, 1.04, 1.06, 1.12] {
            let mut proc = TimescaleProcessor::new(2, sr as u32).unwrap();
            proc.set_speed(speed).unwrap();

            let mut out_l = Vec::new();
            let mut out_r = Vec::new();
            let mut total_src_milli = 0i64;
            let mut click_reported_src = Vec::new();

            let chunk = 240;
            let cap = 4096;
            let mut in_buf = vec![0.0f32; chunk * 2];
            let mut out_buf = vec![0.0f32; cap * 2];
            let mut pos = 0;
            let mut in_click_l = false;

            while pos < total_samples {
                let n = (total_samples - pos).min(chunk);
                in_buf[..n].copy_from_slice(&input[pos..pos + n]);
                in_buf[n..2 * n].copy_from_slice(&input[pos..pos + n]);
                proc.push_and_process(&in_buf[..2 * n], n, n, 2);
                loop {
                    let (got, src_milli, more) = proc.pop_output(&mut out_buf, cap);
                    if got > 0 {
                        let start_src = total_src_milli;
                        for i in 0..got {
                            let l = out_buf[i];
                            let r = out_buf[cap + i];
                            // Exact 0-sample L/R skew
                            assert_eq!(l, r, "L/R mismatch at speed={speed}");
                            if l.abs() > 0.2 && !in_click_l {
                                in_click_l = true;
                                let interp = start_src + ((i as i64 * src_milli + got as i64 / 2) / got as i64);
                                click_reported_src.push(interp as f64 / 1000.0);
                            } else if l.abs() < 0.02 {
                                in_click_l = false;
                            }
                        }
                        out_l.extend_from_slice(&out_buf[..got]);
                        out_r.extend_from_slice(&out_buf[cap..cap + got]);
                        total_src_milli += src_milli;
                    }
                    if !more {
                        break;
                    }
                }
                pos += n;
            }
            proc.flush();
            let (got, src_milli, _) = proc.pop_output(&mut out_buf, cap);
            total_src_milli += src_milli;
            out_l.extend_from_slice(&out_buf[..got]);
            out_r.extend_from_slice(&out_buf[cap..cap + got]);

            assert_eq!(total_src_milli, total_samples as i64 * 1000, "exact EOF source sum");
            assert_eq!(click_reported_src.len(), click_positions.len());
            for (rep, &actual) in click_reported_src.iter().zip(click_positions.iter()) {
                let err_samples = (rep - actual as f64).abs();
                assert!(
                    err_samples < 48.0,
                    "speed={speed}: reported={rep} actual={actual} err={err_samples} samples"
                );
            }
        }
    }

    #[test]
    fn sine_wave_preserves_pitch_and_continuity() {
        let sr = 48_000;
        let len = sr * 2;
        let input: Vec<f32> = (0..len)
            .map(|i| (0.5 * (2.0 * PI * 440.0 * i as f64 / sr as f64).sin()) as f32)
            .collect();
        for &speed in &[0.94, 1.06] {
            let mut proc = TimescaleProcessor::new(2, sr as u32).unwrap();
            proc.set_speed(speed).unwrap();
            let (out_l, out_r, src_milli) = run_processor(&mut proc, &input, &input, 240);
            assert_eq!(out_l.len(), out_r.len());
            assert_eq!(src_milli, len as i64 * 1000);
            let start = sr / 4;
            let end = start + sr;
            let crossings = (start + 1..end)
                .filter(|&i| out_l[i - 1] <= 0.0 && out_l[i] > 0.0)
                .count();
            assert!((439..=441).contains(&crossings), "speed={speed} pitch={crossings}Hz");
            let max_jump = (start + 1..end)
                .map(|i| (out_l[i] - out_l[i - 1]).abs())
                .fold(0.0f32, f32::max);
            assert!(max_jump < 0.04, "speed={speed} max_jump={max_jump}");
        }
    }

    #[test]
    fn flush_does_not_pad_silence_and_unity_is_exact() {
        let sr = 48_000;
        let input: Vec<f32> = (0..2000).map(|i| (i as f32 + 1.0) * 0.0001).collect();
        let mut proc = TimescaleProcessor::new(2, sr as u32).unwrap();
        let (out_l, _, src_milli) = run_processor(&mut proc, &input, &input, 240);
        assert_eq!(out_l.len(), input.len());
        assert_eq!(src_milli, input.len() as i64 * 1000);
        for (a, b) in out_l.iter().zip(input.iter()) {
            assert!((a - b).abs() < 1e-6);
        }
    }

    #[test]
    fn tempo_envelope_440hz_tracks_phase_and_locks_unity_tail() {
        let sr = 48_000;
        let len = 192_000;
        let input: Vec<f32> = (0..len)
            .map(|i| (0.5 * (2.0 * PI * 440.0 * i as f64 / sr as f64).sin()) as f32)
            .collect();
        for &rate in &[0.94, 1.06] {
            let mut proc = TimescaleProcessor::new(2, sr as u32).unwrap();
            let mut submitted_out = 0.0f64;
            let mut total_out = 0usize;
            let mut src_at_96k = 0i64;
            let mut total_src = 0i64;
            let mut in_buf = vec![0.0f32; 240 * 2];
            let cap = 4096;
            let mut out_buf = vec![0.0f32; cap * 2];
            let mut pos = 0;
            while pos < len {
                let n = (len - pos).min(240);
                let x = ((submitted_out - 48_000.0) / 48_000.0).clamp(0.0, 1.0);
                let speed = if submitted_out < 48_000.0 {
                    rate
                } else {
                    rate + (1.0 - rate) * x * x * (3.0 - 2.0 * x)
                };
                proc.set_speed(speed).unwrap();
                submitted_out += n as f64 / speed;
                in_buf[..n].copy_from_slice(&input[pos..pos + n]);
                in_buf[n..2 * n].copy_from_slice(&input[pos..pos + n]);
                proc.push_and_process(&in_buf[..2 * n], n, n, 2);
                loop {
                    let (got, sm, more) = proc.pop_output(&mut out_buf, cap);
                    if got > 0 {
                        if total_out < 96_000 && total_out + got >= 96_000 {
                            let need = 96_000 - total_out;
                            let part = (need as i64 * sm + got as i64 / 2) / got as i64;
                            src_at_96k = total_src + part;
                        }
                        total_out += got;
                        total_src += sm;
                    }
                    if !more {
                        break;
                    }
                }
                pos += n;
            }
            let expected = ((48_000.0 * rate + 48_000.0 * (rate + 1.0) / 2.0) * 1000.0) as i64;
            // 440Hz period at 48kHz is 109.09 samples (~109,091 milli-samples); phase-locked WSOLA
            // quantizes to the nearest cycle boundary within one period of the continuous integral.
            assert!(
                (src_at_96k - expected).abs() < 110_000,
                "rate={rate}: src_at_96k={src_at_96k} expected={expected}"
            );
            let tail_out = (total_out - 96_000) as i64;
            let tail_src = total_src - src_at_96k;
            assert!(
                (tail_src - tail_out * 1000).abs() < 100,
                "rate={rate}: unity tail mismatch tail_src={tail_src} tail_out={tail_out}"
            );
        }
    }

    fn noise(len: usize) -> Vec<f32> {
        let mut r = 12_345u32;
        (0..len)
            .map(|_| {
                r ^= r << 13;
                r ^= r >> 17;
                r ^= r << 5;
                (r as f32 / u32::MAX as f32 - 0.5) * 0.6
            })
            .collect()
    }

    fn chord(len: usize) -> Vec<f32> {
        (0..len)
            .map(|i| {
                let t = i as f64 / 48_000.0;
                let sum: f64 = [110.0, 138.59, 164.81, 220.0]
                    .iter()
                    .map(|f| (2.0 * PI * f * t).sin())
                    .sum();
                (sum * 0.15) as f32
            })
            .collect()
    }

    /// At 48 kHz every 256-sample hop starts where the previous frame has full weight, so
    /// `out[k * 256]` is exactly the source sample the reported position must point at.
    const HOP: usize = 256;

    fn drain_checked(
        proc: &mut TimescaleProcessor,
        input: &[f32],
        out: &mut Vec<f32>,
        src_milli: &mut i64,
        went_back: &mut bool,
    ) {
        // Odd pop size: partial reads of one hop must telescope without rounding drift.
        let mut buf = [0.0f32; 100];
        loop {
            let to_boundary = HOP - out.len() % HOP;
            let want = to_boundary.min(buf.len());
            let (got, milli, more) = proc.pop_output(&mut buf[..want], want);
            if got > 0 {
                if out.len() % HOP == 0 {
                    assert_eq!(*src_milli % 1000, 0, "hop boundary must be a whole source sample");
                    let pos = (*src_milli / 1000) as usize;
                    assert!(
                        (buf[0] - input[pos]).abs() < 1e-6,
                        "out[{}] is not source sample {pos}",
                        out.len()
                    );
                }
                out.extend_from_slice(&buf[..got]);
                *src_milli += milli;
                *went_back |= milli < 0;
            }
            if !more {
                break;
            }
        }
    }

    #[test]
    fn reported_position_is_the_audible_source_sample_for_noise_and_chords() {
        let len = 48_000 * 4;
        for (name, input, splices_back) in [("noise", noise(len), true), ("chord", chord(len), false)] {
            for &speed in &[0.94, 0.97, 1.03, 1.06] {
                let mut proc = TimescaleProcessor::new(1, 48_000).unwrap();
                proc.set_speed(speed).unwrap();
                let (mut out, mut src, mut went_back) = (Vec::new(), 0i64, false);
                for c in input.chunks(240) {
                    proc.push_and_process(c, c.len(), c.len(), 1);
                    drain_checked(&mut proc, &input, &mut out, &mut src, &mut went_back);
                }
                proc.flush();
                let mut buf = vec![0.0f32; 8192];
                while proc.available_output_frames() > 0 {
                    src += proc.pop_output(&mut buf, 8192).1;
                }
                assert_eq!(src, len as i64 * 1000, "{name} speed={speed}: EOF source sum");
                if splices_back {
                    assert!(went_back, "{name} speed={speed}: no backward splice was exercised");
                }
            }
        }
    }

    #[test]
    fn processing_continues_seamlessly_after_flush() {
        let input = noise(48_000 * 6);
        for &speed in &[0.94, 1.06] {
            let mut proc = TimescaleProcessor::new(1, 48_000).unwrap();
            proc.set_speed(speed).unwrap();
            let mut buf = vec![0.0f32; 8192];
            let mut src = 0i64;
            let mut out_after = 0usize;
            let flush_at = 800;
            for (i, c) in input.chunks(240).enumerate() {
                proc.push_and_process(c, c.len(), c.len(), 1);
                if i == flush_at {
                    proc.flush();
                }
                let mut got_now = 0;
                while proc.available_output_frames() > 0 {
                    let (got, milli, _) = proc.pop_output(&mut buf, 8192);
                    got_now += got;
                    src += milli;
                }
                if i == flush_at {
                    assert_eq!(src, (flush_at as i64 + 1) * 240 * 1000);
                } else if i > flush_at {
                    out_after += got_now;
                    assert!(got_now <= 4 * HOP, "speed={speed}: burst of {got_now} replayed samples");
                }
            }
            let expected = (input.len() - (flush_at + 1) * 240) as f64 / speed;
            // The unflushed lookahead (search window plus one frame) is all that may be missing.
            assert!(
                (out_after as f64 - expected).abs() < 1_500.0,
                "speed={speed}: {out_after} samples after flush, expected about {expected:.0}"
            );
        }
    }
}
