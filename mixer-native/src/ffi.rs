use jni::objects::JByteBuffer;
use jni::sys::{jint, jlong};
use jni::JNIEnv;
use std::cell::Cell;
use std::mem::align_of;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::slice;

/// Error codes returned across the JNI boundary. Matches `NativeError` in Kotlin.
#[repr(i32)]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum NativeError {
    Ok = 0,
    NullPointer = -1,
    InvalidHandle = -2,
    InvalidArg = -3,
    BufferTooSmall = -4,
    Misaligned = -5,
    UnsupportedSampleRate = -6,
    Panic = -100,
    AbiMismatch = -101,
    Internal = -199,
}

impl NativeError {
    #[inline]
    pub const fn code(self) -> jint {
        self as jint
    }
}

thread_local! {
    static LAST_ERROR: Cell<jint> = const { Cell::new(0) };
}

#[inline]
pub fn set_last_error(err: NativeError) {
    LAST_ERROR.with(|slot| slot.set(err.code()));
}

#[inline]
pub fn clear_last_error() {
    LAST_ERROR.with(|slot| slot.set(NativeError::Ok.code()));
}

#[inline]
pub fn last_error() -> jint {
    LAST_ERROR.with(|slot| slot.get())
}

/// Runs a fallible JNI entrypoint returning a status code (or >= 0 count) while
/// catching any Rust panic so it can never unwind across the FFI boundary.
pub fn ffi_guard<F>(f: F) -> jint
where
    F: FnOnce() -> Result<jint, NativeError>,
{
    match catch_unwind(AssertUnwindSafe(f)) {
        Ok(Ok(value)) => {
            clear_last_error();
            value
        }
        Ok(Err(err)) => {
            set_last_error(err);
            err.code()
        }
        Err(_) => {
            set_last_error(NativeError::Panic);
            NativeError::Panic.code()
        }
    }
}

/// Runs a fallible JNI constructor returning an opaque handle pointer (`0` on error).
/// The error code is stored in thread-local `LAST_ERROR` for `nativeLastError()`.
pub fn ffi_guard_ptr<F>(f: F) -> jlong
where
    F: FnOnce() -> Result<jlong, NativeError>,
{
    match catch_unwind(AssertUnwindSafe(f)) {
        Ok(Ok(ptr)) => {
            clear_last_error();
            ptr
        }
        Ok(Err(err)) => {
            set_last_error(err);
            0
        }
        Err(_) => {
            set_last_error(NativeError::Panic);
            0
        }
    }
}

#[inline]
pub fn box_handle<T>(value: T) -> jlong {
    Box::into_raw(Box::new(value)) as jlong
}

/// # Safety
/// Caller must ensure `ptr` came from `box_handle::<T>`, is still alive, and is
/// exclusively accessed for the duration of `'a` (enforced by Kotlin `NativeHandle`).
#[inline]
pub unsafe fn borrow_handle<'a, T>(ptr: jlong) -> Result<&'a mut T, NativeError> {
    if ptr == 0 {
        return Err(NativeError::InvalidHandle);
    }
    let raw = ptr as *mut T;
    if (raw as usize) % align_of::<T>() != 0 {
        return Err(NativeError::InvalidHandle);
    }
    Ok(&mut *raw)
}

/// # Safety
/// Caller must ensure `ptr` came from `box_handle::<T>` and will never be used
/// or dropped again (enforced by Kotlin `NativeHandle` CAS + refcount).
#[inline]
pub unsafe fn drop_handle<T>(ptr: jlong) -> Result<(), NativeError> {
    if ptr == 0 {
        return Err(NativeError::InvalidHandle);
    }
    let raw = ptr as *mut T;
    if (raw as usize) % align_of::<T>() != 0 {
        return Err(NativeError::InvalidHandle);
    }
    drop(Box::from_raw(raw));
    Ok(())
}

fn validate_direct_f32_range(
    env: &JNIEnv<'_>,
    buf: &JByteBuffer<'_>,
    offset_floats: jint,
    len_floats: jint,
) -> Result<(*mut u8, usize), NativeError> {
    if buf.is_null() {
        return Err(NativeError::NullPointer);
    }
    if offset_floats < 0 || len_floats < 0 {
        return Err(NativeError::InvalidArg);
    }
    let addr = env
        .get_direct_buffer_address(buf)
        .map_err(|_| NativeError::NullPointer)?;
    if addr.is_null() {
        return Err(NativeError::NullPointer);
    }
    let cap = env
        .get_direct_buffer_capacity(buf)
        .map_err(|_| NativeError::InvalidArg)?;

    let offset_bytes = (offset_floats as usize)
        .checked_mul(4)
        .ok_or(NativeError::InvalidArg)?;
    let len_bytes = (len_floats as usize)
        .checked_mul(4)
        .ok_or(NativeError::InvalidArg)?;
    let end_bytes = offset_bytes
        .checked_add(len_bytes)
        .ok_or(NativeError::InvalidArg)?;
    if end_bytes > cap {
        return Err(NativeError::BufferTooSmall);
    }

    let start = unsafe { addr.add(offset_bytes) };
    if (start as usize) % align_of::<f32>() != 0 {
        return Err(NativeError::Misaligned);
    }
    Ok((start, len_floats as usize))
}

/// Validates and borrows an immutable `f32` slice from a JVM `DirectByteBuffer`.
///
/// # Safety
/// The buffer memory must remain valid and not be concurrently mutated for `'a`.
pub unsafe fn direct_f32_slice<'a>(
    env: &JNIEnv<'_>,
    buf: &JByteBuffer<'_>,
    offset_floats: jint,
    len_floats: jint,
) -> Result<&'a [f32], NativeError> {
    let (start, len) = validate_direct_f32_range(env, buf, offset_floats, len_floats)?;
    if len == 0 {
        return Ok(&[]);
    }
    Ok(slice::from_raw_parts(start as *const f32, len))
}

/// Validates and borrows a mutable `f32` slice from a JVM `DirectByteBuffer`.
///
/// # Safety
/// The buffer memory must remain valid and exclusively accessed for `'a`.
pub unsafe fn direct_f32_slice_mut<'a>(
    env: &JNIEnv<'_>,
    buf: &JByteBuffer<'_>,
    offset_floats: jint,
    len_floats: jint,
) -> Result<&'a mut [f32], NativeError> {
    let (start, len) = validate_direct_f32_range(env, buf, offset_floats, len_floats)?;
    if len == 0 {
        return Ok(&mut []);
    }
    Ok(slice::from_raw_parts_mut(start as *mut f32, len))
}

/// Validates and borrows a mutable `i64` slice from a JVM `DirectByteBuffer`.
///
/// # Safety
/// The buffer memory must remain valid and exclusively accessed for `'a`.
pub unsafe fn direct_i64_slice_mut<'a>(
    env: &JNIEnv<'_>,
    buf: &JByteBuffer<'_>,
    len_i64s: jint,
) -> Result<&'a mut [i64], NativeError> {
    if buf.is_null() {
        return Err(NativeError::NullPointer);
    }
    if len_i64s < 0 {
        return Err(NativeError::InvalidArg);
    }
    let addr = env
        .get_direct_buffer_address(buf)
        .map_err(|_| NativeError::NullPointer)?;
    if addr.is_null() {
        return Err(NativeError::NullPointer);
    }
    let cap = env
        .get_direct_buffer_capacity(buf)
        .map_err(|_| NativeError::InvalidArg)?;
    let len_bytes = (len_i64s as usize)
        .checked_mul(std::mem::size_of::<i64>())
        .ok_or(NativeError::InvalidArg)?;
    if len_bytes > cap {
        return Err(NativeError::BufferTooSmall);
    }
    if (addr as usize) % align_of::<i64>() != 0 {
        return Err(NativeError::Misaligned);
    }
    if len_i64s == 0 {
        return Ok(&mut []);
    }
    Ok(slice::from_raw_parts_mut(addr as *mut i64, len_i64s as usize))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ffi_guard_catches_panic_and_sets_last_error() {
        clear_last_error();
        let code = ffi_guard(|| -> Result<jint, NativeError> {
            panic!("boom");
        });
        assert_eq!(code, NativeError::Panic.code());
        assert_eq!(last_error(), NativeError::Panic.code());

        let ok = ffi_guard(|| Ok(7));
        assert_eq!(ok, 7);
        assert_eq!(last_error(), NativeError::Ok.code());
    }

    #[test]
    fn ffi_guard_ptr_catches_panic_and_error() {
        let p = ffi_guard_ptr(|| Err(NativeError::InvalidArg));
        assert_eq!(p, 0);
        assert_eq!(last_error(), NativeError::InvalidArg.code());

        let p2 = ffi_guard_ptr(|| panic!("boom"));
        assert_eq!(p2, 0);
        assert_eq!(last_error(), NativeError::Panic.code());
    }

    #[test]
    fn handle_box_borrow_drop_roundtrip() {
        let ptr = box_handle(42_i32);
        assert_ne!(ptr, 0);
        unsafe {
            let v = borrow_handle::<i32>(ptr).unwrap();
            assert_eq!(*v, 42);
            *v = 99;
            assert_eq!(*borrow_handle::<i32>(ptr).unwrap(), 99);
            drop_handle::<i32>(ptr).unwrap();
        }
        unsafe {
            assert_eq!(borrow_handle::<i32>(0), Err(NativeError::InvalidHandle));
            assert_eq!(drop_handle::<i32>(0), Err(NativeError::InvalidHandle));
        }
    }
}
