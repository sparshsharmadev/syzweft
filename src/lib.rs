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
