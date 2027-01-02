use jni::objects::JByteBuffer;
use jni::sys::{jint, jlong};
use jni::JNIEnv;
use std::any::Any;
use std::cell::{Cell, RefCell, UnsafeCell};
use std::mem::align_of;
use std::ops::{Deref, DerefMut};
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::slice;
use std::sync::atomic::{AtomicBool, Ordering};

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
    /// Another thread is already inside a call on the same handle.
    Busy = -7,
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
    static LAST_PANIC: RefCell<Option<String>> = const { RefCell::new(None) };
}

/// Records a caught panic so Kotlin can log why the call failed, not only that it did.
fn record_panic(payload: Box<dyn Any + Send>) {
    let message = payload
        .downcast_ref::<&str>()
        .map(|s| s.to_string())
        .or_else(|| payload.downcast_ref::<String>().cloned())
        .unwrap_or_else(|| "non-string panic payload".to_string());
    set_last_error(NativeError::Panic);
    LAST_PANIC.with(|slot| *slot.borrow_mut() = Some(message));
}

/// Takes the message of the last panic caught on this thread, if it was not read yet.
pub fn take_last_panic() -> Option<String> {
    LAST_PANIC.with(|slot| slot.borrow_mut().take())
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
        Err(payload) => {
            record_panic(payload);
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
        Err(payload) => {
            record_panic(payload);
            0
        }
    }
}

/// Heap cell behind every stateful handle.
///
/// Kotlin's `NativeHandle` keeps the pointer alive while calls are in flight, but it counts
/// callers and does not serialize them. `busy` is what makes `&mut T` exclusive.
struct HandleCell<T> {
    busy: AtomicBool,
    value: UnsafeCell<T>,
}

/// Exclusive access to a handle's state; released on drop, including during unwinding.
pub struct HandleGuard<'a, T> {
    cell: &'a HandleCell<T>,
}

impl<T> Deref for HandleGuard<'_, T> {
    type Target = T;

    #[inline]
    fn deref(&self) -> &T {
        // SAFETY: `busy` was acquired by this guard, so no other reference exists.
        unsafe { &*self.cell.value.get() }
    }
}

impl<T> DerefMut for HandleGuard<'_, T> {
    #[inline]
    fn deref_mut(&mut self) -> &mut T {
        // SAFETY: `busy` was acquired by this guard, so no other reference exists.
        unsafe { &mut *self.cell.value.get() }
    }
}

impl<T> Drop for HandleGuard<'_, T> {
    #[inline]
    fn drop(&mut self) {
        self.cell.busy.store(false, Ordering::Release);
    }
}

fn checked_cell_ptr<T>(ptr: jlong) -> Result<*mut HandleCell<T>, NativeError> {
    let raw = ptr as *mut HandleCell<T>;
    if raw.is_null() || (raw as usize) % align_of::<HandleCell<T>>() != 0 {
        return Err(NativeError::InvalidHandle);
    }
    Ok(raw)
}

/// `T: Send` because handles are created, used, and freed (by a `Cleaner`) on different threads.
#[inline]
pub fn box_handle<T: Send>(value: T) -> jlong {
    Box::into_raw(Box::new(HandleCell {
        busy: AtomicBool::new(false),
        value: UnsafeCell::new(value),
    })) as jlong
}

/// Borrows a handle's state, or returns `Busy` if another call is already using it.
///
/// # Safety
/// `ptr` must come from `box_handle::<T>` and stay alive for `'a` (Kotlin `NativeHandle`
/// defers the destructor until no call is in flight).
#[inline]
pub unsafe fn borrow_handle<'a, T>(ptr: jlong) -> Result<HandleGuard<'a, T>, NativeError> {
    let cell: &'a HandleCell<T> = &*checked_cell_ptr::<T>(ptr)?;
    if cell.busy.swap(true, Ordering::Acquire) {
        return Err(NativeError::Busy);
    }
    Ok(HandleGuard { cell })
}

/// # Safety
/// `ptr` must come from `box_handle::<T>`, have no call in flight, and never be used or
/// dropped again (enforced by Kotlin `NativeHandle` CAS + refcount).
#[inline]
pub unsafe fn drop_handle<T>(ptr: jlong) -> Result<(), NativeError> {
    drop(Box::from_raw(checked_cell_ptr::<T>(ptr)?));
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
        assert_eq!(take_last_panic().as_deref(), Some("boom"));
        assert_eq!(take_last_panic(), None);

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
    fn panic_inside_a_call_releases_the_handle() {
        let ptr = box_handle(1_i32);
        let code = ffi_guard(|| {
            let _state = unsafe { borrow_handle::<i32>(ptr)? };
            panic!("boom {}", 7);
        });
        assert_eq!(code, NativeError::Panic.code());
        assert_eq!(take_last_panic().as_deref(), Some("boom 7"));
        unsafe {
            assert!(borrow_handle::<i32>(ptr).is_ok());
            drop_handle::<i32>(ptr).unwrap();
        }
    }

    #[test]
    fn handle_box_borrow_drop_roundtrip() {
        let ptr = box_handle(42_i32);
        assert_ne!(ptr, 0);
        unsafe {
            let mut v = borrow_handle::<i32>(ptr).unwrap();
            assert_eq!(*v, 42);
            *v = 99;
            // A second caller is rejected while the first still holds the state.
            assert_eq!(borrow_handle::<i32>(ptr).err(), Some(NativeError::Busy));
            drop(v);
            assert_eq!(*borrow_handle::<i32>(ptr).unwrap(), 99);
            drop_handle::<i32>(ptr).unwrap();
        }
        unsafe {
            assert_eq!(borrow_handle::<i32>(0).err(), Some(NativeError::InvalidHandle));
            assert_eq!(drop_handle::<i32>(0), Err(NativeError::InvalidHandle));
        }
    }
}
