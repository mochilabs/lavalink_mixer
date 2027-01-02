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

pub trait SpatialStageImpl {
    fn reset(&mut self);
    fn process(&mut self, left: &mut [f32], right: &mut [f32], from: f32, to: f32);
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
        let stage = unsafe { borrow_handle::<NativeSpatialStage>(handle)? };
        if samples == 0 {
            return Ok(NativeError::Ok.code());
        }
        let total_floats = samples.checked_mul(2).ok_or(NativeError::InvalidArg)?;
        let slice = unsafe { direct_f32_slice_mut(&env, &buf, 0, total_floats)? };
        let (left, right) = slice.split_at_mut(samples as usize);
        stage.as_stage_mut().process(left, right, from, to);
        Ok(NativeError::Ok.code())
    })
}

#[no_mangle]
pub extern "system" fn Java_io_github_mochilabs_mixer_NativeSpatialBridge_nativeSpatialReset(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
) -> jint {
    ffi_guard(|| {
        let stage = unsafe { borrow_handle::<NativeSpatialStage>(handle)? };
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
            conv.process(&feeds, &mut bl, &mut br);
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
}
