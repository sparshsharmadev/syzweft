use std::time::Duration;

pub const CONTROL_TIMEOUT: Duration = Duration::from_secs(15);

pub mod approval;
pub mod chat;
pub mod identity;
pub mod outbox;
pub mod sealed;
pub mod transfer;
pub mod transport;
pub mod vault;

#[cfg(target_os = "android")]
mod android;

#[cfg(target_os = "ios")]
extern crate self as syzweft;
#[cfg(target_os = "ios")]
#[path = "bin/desktop.rs"]
mod ios_runtime;

/// # Safety
/// The Swift host supplies a valid, nul-terminated UTF-8 sandbox path.
/// The returned URL is process-owned and must not be freed.
#[cfg(target_os = "ios")]
#[unsafe(no_mangle)]
pub unsafe extern "C" fn syzweft_ios_start(path: *const std::ffi::c_char) -> *const std::ffi::c_char {
    use std::{ffi::{CStr, CString}, sync::OnceLock};
    static URL: OnceLock<Option<CString>> = OnceLock::new();
    if path.is_null() { return std::ptr::null(); }
    URL.get_or_init(|| {
        let state = unsafe { CStr::from_ptr(path) }.to_str().ok()?;
        CString::new(ios_runtime::start_ios(state.into())?).ok()
    }).as_ref().map_or(std::ptr::null(), |s| s.as_ptr())
}
