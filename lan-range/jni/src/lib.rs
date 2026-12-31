//! Private, bounded JNI bridge. No socket/network/file operations.
#![cfg_attr(all(not(test), any(target_os = "android", target_os = "linux")), no_std)]
#![deny(unsafe_op_in_unsafe_fn)]

use core::{ffi::CStr, ptr};
use jni_sys::{JNIEnv, jclass, jint, jlong, jlongArray, jstring};
use n2k02_networkcore_lan::{parse, Policy, Range};

#[cfg(all(not(test), any(target_os = "android", target_os = "linux")))]
#[panic_handler]
fn panic(_: &core::panic::PanicInfo) -> ! {
    // SAFETY: libc abort never returns. No unwind crosses JNI.
    unsafe { abort() }
}
#[cfg(all(not(test), any(target_os = "android", target_os = "linux")))]
#[link(name = "c")]
extern "C" { fn abort() -> !; }

/// Return -2 only for fallback, -1 unsatisfiable, 0 full, 1 part + bounds.
/// SAFETY: the JVM owns the thread-local JNIEnv and typed references for this
/// private static native method invocation. No references outlive this call.
#[no_mangle]
pub unsafe extern "system" fn Java_dev_n2k02_networkcore_lan_ServerRange_parseNative(
    env: *mut JNIEnv, _: jclass, header: jstring, total: jlong, policy_id: jint,
    output: jlongArray,
) -> jint {
    let policy = match policy_id {
        0 => Policy::Movie,
        1 => Policy::Cast,
        _ => return -2,
    };
    if env.is_null() || header.is_null() || output.is_null() { return -2; }
    // SAFETY: JVM supplies a valid JNI table for the current thread.
    let table = unsafe { &(**env).v1_2 };
    if unsafe { (table.GetArrayLength)(env, output) } < 2 || unsafe { (table.ExceptionCheck)(env) } {
        return -2;
    }
    let units = unsafe { (table.GetStringLength)(env, header) };
    if !(0..=4096).contains(&units) || unsafe { (table.ExceptionCheck)(env) } { return -2; }
    let raw = unsafe { (table.GetStringUTFChars)(env, header, ptr::null_mut()) };
    if raw.is_null() { return -2; }
    // SAFETY: JNI returns a zero-terminated modified UTF-8 buffer. At most
    // 4096 UTF-16 units. Embedded NUL is MUTF-8, rejected by pure ASCII parser,
    // as in original app JNI. Always release before leaving this section.
    let result = parse(unsafe { CStr::from_ptr(raw) }.to_bytes(), total, policy);
    unsafe { (table.ReleaseStringUTFChars)(env, header, raw) };
    match result {
        Range::Fallback => -2,
        Range::Unsatisfiable => -1,
        Range::Full => 0,
        Range::Part(start, end) => {
            let bounds = [start, end];
            // SAFETY: checked array length and stack array of exactly two jlongs.
            unsafe { (table.SetLongArrayRegion)(env, output, 0, 2, bounds.as_ptr()) };
            if unsafe { (table.ExceptionCheck)(env) } { -2 } else { 1 }
        }
    }
}
