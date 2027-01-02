pub mod ffi;
pub mod fft;
#[cfg(feature = "analysis")]
pub mod analysis;
#[cfg(feature = "spatial")]
pub mod spatial;
#[cfg(feature = "timescale")]
pub mod timescale;

use jni::objects::JClass;
use jni::sys::jint;
use jni::JNIEnv;

/// Must match `NativeBridge.ABI_VERSION` in Kotlin.
pub const ABI_VERSION: jint = 1;

/// Feature bitmask returned by `nativeBuildFeatures()`.
pub const FEATURE_SPATIAL: jint = 1 << 0;
pub const FEATURE_ANALYSIS: jint = 1 << 1;
pub const FEATURE_TIMESCALE: jint = 1 << 2;

#[inline]
pub const fn build_features() -> jint {
    let mut bits = 0;
    #[cfg(feature = "spatial")]
    {
        bits |= FEATURE_SPATIAL;
    }
    #[cfg(feature = "analysis")]
    {
        bits |= FEATURE_ANALYSIS;
    }
    #[cfg(feature = "timescale")]
    {
        bits |= FEATURE_TIMESCALE;
    }
    bits
}

#[no_mangle]
pub extern "system" fn Java_io_github_mochilabs_mixer_NativeBridge_nativeAbiVersion(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jint {
    ABI_VERSION
}

#[no_mangle]
pub extern "system" fn Java_io_github_mochilabs_mixer_NativeBridge_nativeBuildFeatures(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jint {
    build_features()
}

#[no_mangle]
pub extern "system" fn Java_io_github_mochilabs_mixer_NativeBridge_nativeLastError(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jint {
    ffi::last_error()
}

#[cfg(feature = "test-hooks")]
mod test_hooks {
    use crate::ffi::{
        borrow_handle, box_handle, direct_f32_slice_mut, drop_handle, ffi_guard, ffi_guard_ptr,
        NativeError,
    };
    use jni::objects::{JByteBuffer, JClass};
    use jni::sys::{jfloat, jint, jlong};
    use jni::JNIEnv;

    struct TestState {
        gain: f32,
        calls: i32,
    }

    #[no_mangle]
    pub extern "system" fn Java_io_github_mochilabs_mixer_NativeBridge_nativeTestCreate(
        _env: JNIEnv<'_>,
        _class: JClass<'_>,
        gain: jfloat,
    ) -> jlong {
        ffi_guard_ptr(|| {
            if !gain.is_finite() {
                return Err(NativeError::InvalidArg);
            }
            Ok(box_handle(TestState { gain, calls: 0 }))
        })
    }

    #[no_mangle]
    pub extern "system" fn Java_io_github_mochilabs_mixer_NativeBridge_nativeTestProcess(
        env: JNIEnv<'_>,
        _class: JClass<'_>,
        handle: jlong,
        buf: JByteBuffer<'_>,
        offset_floats: jint,
        len_floats: jint,
    ) -> jint {
        ffi_guard(|| {
            let state = unsafe { borrow_handle::<TestState>(handle)? };
            let samples = unsafe { direct_f32_slice_mut(&env, &buf, offset_floats, len_floats)? };
            for sample in samples.iter_mut() {
                *sample *= state.gain;
            }
            state.calls = state.calls.saturating_add(1);
            Ok(NativeError::Ok.code())
        })
    }

    #[no_mangle]
    pub extern "system" fn Java_io_github_mochilabs_mixer_NativeBridge_nativeTestDestroy(
        _env: JNIEnv<'_>,
        _class: JClass<'_>,
        handle: jlong,
    ) -> jint {
        ffi_guard(|| {
            unsafe { drop_handle::<TestState>(handle)? };
            Ok(NativeError::Ok.code())
        })
    }

    #[no_mangle]
    pub extern "system" fn Java_io_github_mochilabs_mixer_NativeBridge_nativeTestPanic(
        _env: JNIEnv<'_>,
        _class: JClass<'_>,
    ) -> jint {
        ffi_guard(|| -> Result<jint, NativeError> {
            panic!("intentional test panic");
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn abi_and_features_match_defaults() {
        assert_eq!(ABI_VERSION, 1);
        let bits = build_features();
        assert_eq!(cfg!(feature = "spatial"), (bits & FEATURE_SPATIAL) != 0);
        assert_eq!(cfg!(feature = "analysis"), (bits & FEATURE_ANALYSIS) != 0);
        assert_eq!(cfg!(feature = "timescale"), (bits & FEATURE_TIMESCALE) != 0);
    }
}
