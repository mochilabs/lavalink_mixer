pub mod convolver;
pub mod focus;
pub mod hrir;
pub mod renderer;
pub mod upmixer;

use crate::ffi::{
    borrow_handle, box_handle, direct_f32_slice_mut, drop_handle, ffi_guard, ffi_guard_ptr,
    NativeError,
};
use convolver::HrirIrData;
use focus::{FocusPreset, FocusStage};
use hrir::HrirStage;
use jni::objects::{JByteBuffer, JClass, JFloatArray, JIntArray, ReleaseMode};
use jni::sys::{jboolean, jfloat, jint, jlong, JNI_TRUE};
use jni::JNIEnv;
use std::mem::align_of;
use std::sync::Arc;

/// What a stage had to repair to keep its output finite, so Kotlin can log it.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Repairs {
    /// NaN or infinite input samples were replaced with silence.
    pub input: bool,
    /// The stage rendered non-finite audio and was reset.
    pub state: bool,
}

impl Repairs {
    /// Must match `NativeSpatialBridge.REPAIRED_*` in Kotlin.
    fn flags(self) -> jint {
        jint::from(self.input) | jint::from(self.state) << 1
    }
}

pub trait SpatialStageImpl {
    fn reset(&mut self);
    /// Renders in place. On error the block is partly written and the caller must fall back.
    fn process(
        &mut self,
        left: &mut [f32],
        right: &mut [f32],
        from: f32,
        to: f32,
    ) -> Result<Repairs, NativeError>;
}

/// Silences a NaN or infinite input sample. Every stage is recursive, so a single one would
/// otherwise stay in its state and mute the guild until the next reset.
#[inline]
pub(crate) fn finite_or_zero(x: f32, repaired: &mut bool) -> f32 {
    if x.is_finite() {
        x
    } else {
        *repaired = true;
        0.0
    }
}

pub(crate) fn all_finite(channels: &[[f32; convolver::BLOCK]; 2]) -> bool {
    channels.iter().flatten().all(|x| x.is_finite())
}

enum NativeSpatialStage {
    Focus(Box<FocusStage>),
    Hrir(Box<HrirStage>),
}

impl NativeSpatialStage {
    #[inline]
    fn as_stage_mut(&mut self) -> &mut dyn SpatialStageImpl {
        match self {
            Self::Focus(s) => s.as_mut(),
            Self::Hrir(s) => s.as_mut(),
        }
    }
}

/// # Safety
/// `ptr` must be an `Arc::into_raw` pointer created by `nativeCreateHrirData` and still alive.
unsafe fn clone_arc_from_raw(ptr: jlong) -> Result<Arc<HrirIrData>, NativeError> {
    if ptr == 0 {
        return Err(NativeError::InvalidHandle);
    }
    let raw = ptr as *const HrirIrData;
    if (raw as usize) % align_of::<HrirIrData>() != 0 {
        return Err(NativeError::InvalidHandle);
    }
    Arc::increment_strong_count(raw);
    Ok(Arc::from_raw(raw))
}

#[no_mangle]
pub extern "system" fn Java_io_github_mochilabs_mixer_NativeSpatialBridge_nativeCreateHrirData(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    responses_flat: JFloatArray<'_>,
    lengths: JIntArray<'_>,
    speakers: jint,
    gain: jfloat,
) -> jlong {
    ffi_guard_ptr(|| {
        if responses_flat.is_null() || lengths.is_null() || speakers <= 0 {
            return Err(NativeError::InvalidArg);
        }
        let resp_guard = unsafe {
            env.get_array_elements(&responses_flat, ReleaseMode::NoCopyBack)
                .map_err(|_| NativeError::InvalidArg)?
        };
        let len_guard = unsafe {
            env.get_array_elements(&lengths, ReleaseMode::NoCopyBack)
                .map_err(|_| NativeError::InvalidArg)?
        };
        let resp_slice = unsafe {
            std::slice::from_raw_parts(resp_guard.as_ptr() as *const f32, resp_guard.len())
        };
        let len_slice = unsafe {
            std::slice::from_raw_parts(len_guard.as_ptr() as *const i32, len_guard.len())
        };
        let arc = HrirIrData::from_flat(resp_slice, len_slice, speakers as usize, gain)?;
        Ok(Arc::into_raw(arc) as jlong)
    })
}

#[no_mangle]
pub extern "system" fn Java_io_github_mochilabs_mixer_NativeSpatialBridge_nativeDestroyHrirData(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    ptr: jlong,
) -> jint {
    ffi_guard(|| {
        if ptr == 0 {
            return Err(NativeError::InvalidHandle);
        }
        let raw = ptr as *const HrirIrData;
        if (raw as usize) % align_of::<HrirIrData>() != 0 {
            return Err(NativeError::InvalidHandle);
        }
        unsafe {
            drop(Arc::from_raw(raw));
        }
        Ok(NativeError::Ok.code())
    })
}

#[no_mangle]
pub extern "system" fn Java_io_github_mochilabs_mixer_NativeSpatialBridge_nativeCreateFocusStage(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    preset_ordinal: jint,
    tone: jboolean,
    makeup: jfloat,
    sides_hrir_ptr: jlong,
) -> jlong {
    ffi_guard_ptr(|| {
        let preset = FocusPreset::from_ordinal(preset_ordinal)?;
        let sides_ir = unsafe { clone_arc_from_raw(sides_hrir_ptr)? };
        let stage = FocusStage::new(preset, tone == JNI_TRUE, makeup, sides_ir)?;
        Ok(box_handle(NativeSpatialStage::Focus(Box::new(stage))))
    })
}

#[no_mangle]
pub extern "system" fn Java_io_github_mochilabs_mixer_NativeSpatialBridge_nativeCreateHrirStage(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    hrir_data_ptr: jlong,
) -> jlong {
    ffi_guard_ptr(|| {
        let ir = unsafe { clone_arc_from_raw(hrir_data_ptr)? };
        let stage = HrirStage::new(ir);
        Ok(box_handle(NativeSpatialStage::Hrir(Box::new(stage))))
    })
}

#[no_mangle]
pub extern "system" fn Java_io_github_mochilabs_mixer_NativeSpatialBridge_nativeSpatialProcess(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    buf: JByteBuffer<'_>,
    samples: jint,
    from: jfloat,
    to: jfloat,
) -> jint {
    ffi_guard(|| {
        if samples < 0 || !from.is_finite() || !to.is_finite() {
            return Err(NativeError::InvalidArg);
        }
        let mut stage = unsafe { borrow_handle::<NativeSpatialStage>(handle)? };
        if samples == 0 {
            return Ok(NativeError::Ok.code());
        }
        let total_floats = samples.checked_mul(2).ok_or(NativeError::InvalidArg)?;
        let slice = unsafe { direct_f32_slice_mut(&env, &buf, 0, total_floats)? };
        let (left, right) = slice.split_at_mut(samples as usize);
        let repairs = stage.as_stage_mut().process(left, right, from, to)?;
        Ok(repairs.flags())
    })
}

#[no_mangle]
pub extern "system" fn Java_io_github_mochilabs_mixer_NativeSpatialBridge_nativeSpatialReset(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
) -> jint {
    ffi_guard(|| {
        let mut stage = unsafe { borrow_handle::<NativeSpatialStage>(handle)? };
        stage.as_stage_mut().reset();
        Ok(NativeError::Ok.code())
    })
}

#[no_mangle]
pub extern "system" fn Java_io_github_mochilabs_mixer_NativeSpatialBridge_nativeDestroySpatialStage(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
) -> jint {
    ffi_guard(|| {
        unsafe { drop_handle::<NativeSpatialStage>(handle)? };
        Ok(NativeError::Ok.code())
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn convolver_matches_direct_convolution_in_rust() {
        let n = convolver::BLOCK * 6;
        let mut ir0 = vec![0.0_f32; 1300];
        let mut ir1 = vec![0.0_f32; 1300];
        let mut ir2 = vec![0.0_f32; 1300];
        let mut ir3 = vec![0.0_f32; 1300];
        for i in 0..1300 {
            ir0[i] = ((i * 17) as f32).sin() * 0.1;
            ir1[i] = ((i * 31) as f32).cos() * 0.1;
            ir2[i] = ((i * 13) as f32).sin() * 0.08;
            ir3[i] = ((i * 23) as f32).cos() * 0.08;
        }
        let mut flat = Vec::new();
        flat.extend_from_slice(&ir0);
        flat.extend_from_slice(&ir1);
        flat.extend_from_slice(&ir2);
        flat.extend_from_slice(&ir3);
        let ir = HrirIrData::from_flat(&flat, &[1300, 1300, 1300, 1300], 2, 1.0).unwrap();
        let mut conv = convolver::PartitionedConvolver::new(ir);

        let mut x0 = vec![0.0_f32; n];
        let mut x1 = vec![0.0_f32; n];
        for i in 0..n {
            x0[i] = ((i as f32) * 0.037).sin() * 0.5;
            x1[i] = ((i as f32) * 0.053).cos() * 0.5;
        }
        let mut out_l = vec![0.0_f32; n];
        let mut out_r = vec![0.0_f32; n];
        let mut bl = [0.0_f32; convolver::BLOCK];
        let mut br = [0.0_f32; convolver::BLOCK];
        for at in (0..n).step_by(convolver::BLOCK) {
            let feeds = [&x0[at..at + convolver::BLOCK], &x1[at..at + convolver::BLOCK]];
            conv.process(&feeds, &mut bl, &mut br).unwrap();
            out_l[at..at + convolver::BLOCK].copy_from_slice(&bl);
            out_r[at..at + convolver::BLOCK].copy_from_slice(&br);
        }

        let ir_channels = [&ir0, &ir1, &ir2, &ir3];
        for i in (0..n).step_by(29) {
            for ear in 0..2 {
                let mut want = 0.0_f64;
                for k in 0..1300.min(i + 1) {
                    want += (x0[i - k] as f64) * (ir_channels[ear][k] as f64)
                        + (x1[i - k] as f64) * (ir_channels[2 + ear][k] as f64);
                }
                let got = if ear == 0 { out_l[i] } else { out_r[i] };
                assert!(
                    (got - want as f32).abs() < 1e-4,
                    "ear {ear} sample {i}: got {got}, want {want}"
                );
            }
        }
    }

    fn stages() -> Vec<(&'static str, Box<dyn SpatialStageImpl>)> {
        let stereo = || HrirIrData::from_flat(&[0.1; 40], &[10; 4], 2, 1.0).unwrap();
        let surround = HrirIrData::from_flat(&[0.1; 100], &[10; 10], 5, 1.0).unwrap();
        let focus = FocusStage::new(FocusPreset::Focus, true, 1.0, stereo()).unwrap();
        vec![
            ("focus", Box::new(focus)),
            ("hrir stereo", Box::new(HrirStage::new(stereo()))),
            ("hrir surround", Box::new(HrirStage::new(surround))),
        ]
    }

    #[test]
    fn a_bad_sample_never_poisons_the_stage() {
        // `f32::MAX` is finite but overflows to infinity inside the power estimates.
        for bad in [f32::NAN, f32::INFINITY, f32::NEG_INFINITY, f32::MAX] {
            for (name, mut stage) in stages() {
                let mut last_peak = 0.0_f32;
                let mut seen = Repairs::default();
                for chunk in 0..60 {
                    let mut l: Vec<f32> = (0..960)
                        .map(|i| ((chunk * 960 + i) as f32 * 0.03).sin() * 0.3)
                        .collect();
                    let mut r = l.clone();
                    if chunk == 20 {
                        l[5] = bad;
                    }
                    let repairs = stage.process(&mut l, &mut r, 0.7, 0.7).unwrap();
                    assert!(chunk >= 20 || repairs == Repairs::default(), "{name}: false alarm");
                    seen.input |= repairs.input;
                    seen.state |= repairs.state;
                    assert!(
                        l.iter().chain(&r).all(|v| v.is_finite()),
                        "{name}: non-finite output in chunk {chunk} after {bad}"
                    );
                    last_peak = l.iter().fold(0.0, |m, v| m.max(v.abs()));
                }
                assert!(last_peak > 0.01, "{name}: still silent after {bad}");
                // Every repair is reported, and through the flag that names its cause.
                assert_eq!(seen.input, !bad.is_finite(), "{name}: input flag for {bad}");
                assert!(!seen.state || bad.is_finite(), "{name}: state flag for {bad}");
            }
        }
    }
}
