use super::*;
use std::sync::atomic::{AtomicU64, Ordering};
use tokio_util::sync::CancellationToken;

const STALL_AFTER: Duration = Duration::from_secs(3);
const SPEED_WINDOW: Duration = Duration::from_millis(500);
const MIN_RATE_ELAPSED: Duration = Duration::from_millis(250);
const FAILED_TTL: Duration = Duration::from_secs(30);
const MAX_FAILED: usize = 8;

#[derive(Default)]
pub(super) struct Transfers {
    active: Mutex<Vec<Arc<Counter>>>,
    failed: Mutex<Vec<(Instant, Progress)>>,
    next_id: AtomicU64,
}

struct Counter {
    id: String,
    phase: &'static str,
    name: String,
    total: u64,
    resumable: bool,
    cancelled: CancellationToken,
    metrics: Mutex<Metrics>,
}

struct Metrics {
    bytes: u64,
    started: Instant,
    transfer_started: Option<Instant>,
    resumed_bytes: Option<u64>,
    window_at: Instant,
    window_bytes: u64,
    last_update_at: Option<Instant>,
    ewma_bps: Option<f64>,
    error: Option<String>,
}

#[derive(Debug, Clone, Serialize)]
pub(super) struct Progress {
    pub(super) id: String,
    pub(super) phase: &'static str,
    pub(super) name: String,
    pub(super) bytes: u64,
    pub(super) total: u64,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub(super) bytes_per_sec: Option<u64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub(super) resumed_bytes: Option<u64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub(super) resumable: Option<bool>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub(super) eta_secs: Option<u64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub(super) error: Option<String>,
}

// Counters are session-local. Dropping the guard removes a cancelled or failed
// operation as well as successful transfers. A resumed transfer starts at offset.
pub(super) struct Guard<'a>(&'a Transfers, Arc<Counter>);

impl Transfers {
    pub fn start(&self, phase: &'static str, name: &str, total: u64) -> Guard<'_> {
        self.start_with_mode(phase, name, total, false, Instant::now())
    }

    pub fn start_resumable(&self, phase: &'static str, name: &str, total: u64) -> Guard<'_> {
        self.start_with_mode(phase, name, total, true, Instant::now())
    }

    fn start_with_mode(
        &self,
        phase: &'static str,
        name: &str,
        total: u64,
        resumable: bool,
        now: Instant,
    ) -> Guard<'_> {
        let seq = self.next_id.fetch_add(1, Ordering::Relaxed) + 1;
        let counter = Arc::new(Counter {
            id: seq.to_string(),
            phase,
            name: name.to_owned(),
            total,
            resumable,
            cancelled: CancellationToken::new(),
            metrics: Mutex::new(Metrics {
                bytes: 0,
                started: now,
                transfer_started: None,
                resumed_bytes: None,
                window_at: now,
                window_bytes: 0,
                last_update_at: None,
                ewma_bps: None,
                error: None,
            }),
        });
        self.active.lock().unwrap().push(counter.clone());
        Guard(self, counter)
    }

    pub fn cancel(&self, id: &str) -> bool {
        let active = self.active.lock().unwrap();
        if let Some(counter) = active.iter().find(|c| c.id == id) {
            counter.cancelled.cancel();
            return true;
        }
        drop(active);
        let mut failed = self.failed.lock().unwrap();
        let before = failed.len();
        failed.retain(|(_, p)| p.id != id);
        failed.len() != before
    }

    pub fn list(&self) -> Vec<Progress> {
        self.list_at(Instant::now())
    }

    fn list_at(&self, now: Instant) -> Vec<Progress> {
        self.active
            .lock()
            .unwrap()
            .iter()
            .map(|c| c.snapshot(now))
            .collect()
    }

    pub fn list_failed(&self) -> Vec<Progress> {
        self.list_failed_at(Instant::now())
    }

    fn list_failed_at(&self, now: Instant) -> Vec<Progress> {
        let mut failed = self.failed.lock().unwrap();
        failed.retain(|(at, _)| now.saturating_duration_since(*at) <= FAILED_TTL);
        failed.iter().map(|(_, p)| p.clone()).collect()
    }
}

impl Counter {
    fn snapshot(&self, now: Instant) -> Progress {
        let metrics = self.metrics.lock().unwrap();
        let bytes = metrics.bytes;
        let base = metrics.resumed_bytes.unwrap_or(0);
        let start_ref = metrics.transfer_started.unwrap_or(metrics.started);
        let stalled = metrics
            .last_update_at
            .is_some_and(|t| now.saturating_duration_since(t) > STALL_AFTER);

        let bytes_per_sec = if metrics.error.is_some() {
            None
        } else if stalled {
            Some(0)
        } else if let Some(ewma) = metrics.ewma_bps {
            Some(ewma.round() as u64)
        } else {
            let elapsed = now.saturating_duration_since(start_ref);
            if elapsed >= MIN_RATE_ELAPSED && bytes > base {
                Some(((bytes - base) as f64 / elapsed.as_secs_f64()).round() as u64)
            } else {
                None
            }
        };

        let resumed_bytes = metrics.resumed_bytes.filter(|&b| b > 0);
        let resumable = self.resumable.then_some(true);
        let eta_secs = if metrics.error.is_some() {
            None
        } else {
            bytes_per_sec
                .filter(|&bps| bps > 0 && self.total > bytes)
                .map(|bps| (self.total - bytes).div_ceil(bps))
        };

        Progress {
            id: self.id.clone(),
            phase: self.phase,
            name: self.name.clone(),
            bytes,
            total: self.total,
            bytes_per_sec,
            resumed_bytes,
            resumable,
            eta_secs,
            error: metrics.error.clone(),
        }
    }
}

impl Guard<'_> {
    pub fn update(&self, bytes: u64) {
        self.update_at(bytes, Instant::now());
    }

    fn update_at(&self, bytes: u64, now: Instant) {
        let mut metrics = self.1.metrics.lock().unwrap();
        let prev = metrics.bytes;
        metrics.bytes = bytes;
        if self.1.resumable && metrics.resumed_bytes.is_none() {
            metrics.resumed_bytes = Some(bytes);
            metrics.transfer_started = Some(now);
            metrics.window_at = now;
            metrics.window_bytes = bytes;
            metrics.last_update_at = Some(now);
            return;
        }
        if metrics.transfer_started.is_none() {
            metrics.transfer_started = Some(now);
        }
        if bytes > metrics.window_bytes {
            let elapsed = now.saturating_duration_since(metrics.window_at);
            if elapsed >= SPEED_WINDOW {
                let inst = (bytes - metrics.window_bytes) as f64 / elapsed.as_secs_f64();
                metrics.ewma_bps = Some(match metrics.ewma_bps {
                    Some(prev_ewma) => 0.4 * inst + 0.6 * prev_ewma,
                    None => inst,
                });
                metrics.window_at = now;
                metrics.window_bytes = bytes;
            }
        }
        if bytes != prev || metrics.last_update_at.is_none() {
            metrics.last_update_at = Some(now);
        }
    }

    pub fn fail(&self, message: impl Into<String>) {
        if self.1.cancelled.is_cancelled() {
            return;
        }
        let message = message.into();
        if message == "Transfer cancelled" {
            return;
        }
        self.1.metrics.lock().unwrap().error = Some(message);
    }

    pub fn token(&self) -> CancellationToken {
        self.1.cancelled.clone()
    }
}

impl Drop for Guard<'_> {
    fn drop(&mut self) {
        self.0
            .active
            .lock()
            .unwrap()
            .retain(|c| !Arc::ptr_eq(c, &self.1));
        let has_error = !self.1.cancelled.is_cancelled()
            && self.1.metrics.lock().unwrap().error.is_some();
        if has_error {
            let now = Instant::now();
            let snapshot = self.1.snapshot(now);
            let mut failed = self.0.failed.lock().unwrap();
            failed.retain(|(at, _)| now.saturating_duration_since(*at) <= FAILED_TTL);
            failed.push((now, snapshot));
            if failed.len() > MAX_FAILED {
                let excess = failed.len() - MAX_FAILED;
                failed.drain(..excess);
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn non_resumable_omits_resumable_and_resumed_bytes() {
        let transfers = Transfers::default();
        let t0 = Instant::now();
        let guard = transfers.start_with_mode("Encrypting", "photo.png", 1_000, false, t0);
        guard.update_at(500, t0 + Duration::from_millis(500));

        let items = transfers.list_at(t0 + Duration::from_millis(500));
        assert_eq!(items.len(), 1);
        let p = &items[0];
        assert_eq!(p.bytes, 500);
        assert_eq!(p.total, 1_000);
        assert_eq!(p.resumable, None);
        assert_eq!(p.resumed_bytes, None);
        assert_eq!(p.bytes_per_sec, Some(1_000));
        assert_eq!(p.eta_secs, Some(1));
        assert_eq!(p.error, None);

        let json = serde_json::to_value(p).unwrap();
        assert!(json.get("resumable").is_none());
        assert!(json.get("resumed_bytes").is_none());
        assert!(json.get("error").is_none());
    }

    #[test]
    fn resumable_zero_offset_omits_resumed_bytes_nonzero_emits_and_excludes_from_speed() {
        let transfers = Transfers::default();
        let t0 = Instant::now();

        let fresh = transfers.start_with_mode("Receiving", "a.bin", 10_000, true, t0);
        fresh.update_at(0, t0 + Duration::from_millis(50));
        let item_fresh = &transfers.list_at(t0 + Duration::from_millis(50))[0];
        assert_eq!(item_fresh.resumable, Some(true));
        assert_eq!(item_fresh.resumed_bytes, None);
        drop(fresh);

        let resumed = transfers.start_with_mode("Receiving", "b.bin", 10_000, true, t0);
        // First update is negotiated checkpoint offset (4,000 bytes already on disk)
        resumed.update_at(4_000, t0 + Duration::from_millis(100));
        // 1s later, 2,000 *new* bytes transferred (total 6,000)
        resumed.update_at(6_000, t0 + Duration::from_millis(1_100));

        let items = transfers.list_at(t0 + Duration::from_millis(1_100));
        assert_eq!(items.len(), 1);
        let p = &items[0];
        assert_eq!(p.resumable, Some(true));
        assert_eq!(p.resumed_bytes, Some(4_000));
        assert_eq!(p.bytes, 6_000);
        // Speed reflects only the 2,000 new bytes over 1.0s, NOT 6,000 bytes
        assert_eq!(p.bytes_per_sec, Some(2_000));
        // Remaining 4,000 bytes at 2,000 B/s => 2s ETA
        assert_eq!(p.eta_secs, Some(2));
    }

    #[test]
    fn stalled_transfer_reports_zero_bps_and_clears_eta() {
        let transfers = Transfers::default();
        let t0 = Instant::now();
        let guard = transfers.start_with_mode("Sending", "clip.mp4", 5_000, true, t0);
        guard.update_at(0, t0);
        guard.update_at(1_000, t0 + Duration::from_secs(1));

        let active = &transfers.list_at(t0 + Duration::from_secs(1))[0];
        assert_eq!(active.bytes_per_sec, Some(1_000));
        assert_eq!(active.eta_secs, Some(4));

        let stalled = &transfers.list_at(t0 + Duration::from_secs(5))[0];
        assert_eq!(stalled.bytes_per_sec, Some(0));
        assert_eq!(stalled.eta_secs, None);
    }

    #[test]
    fn failed_transfer_moves_to_failed_list_and_is_dismissible() {
        let transfers = Transfers::default();
        let guard = transfers.start_resumable("Receiving", "archive.tar", 8_192);
        let id = guard.1.id.clone();
        guard.update(2_048);
        guard.fail("peer disconnected");
        drop(guard);

        assert!(transfers.list().is_empty());
        let failed = transfers.list_failed();
        assert_eq!(failed.len(), 1);
        assert_eq!(failed[0].id, id);
        assert_eq!(failed[0].bytes, 2_048);
        assert_eq!(failed[0].resumable, Some(true));
        assert_eq!(failed[0].error.as_deref(), Some("peer disconnected"));

        assert!(transfers.cancel(&id));
        assert!(transfers.list_failed().is_empty());
        assert!(!transfers.cancel(&id));
    }

    #[test]
    fn cancelled_transfer_does_not_record_failure() {
        let transfers = Transfers::default();
        let guard = transfers.start_resumable("Receiving", "archive.tar", 8_192);
        let id = guard.1.id.clone();
        assert!(transfers.cancel(&id));
        guard.fail("Transfer cancelled");
        drop(guard);

        assert!(transfers.list().is_empty());
        assert!(transfers.list_failed().is_empty());
    }

    #[test]
    fn resumable_snapshot_never_observes_checkpoint_bytes_without_resumed_bytes() {
        let transfers = Arc::new(Transfers::default());
        for _ in 0..200 {
            let t0 = Instant::now();
            let guard = transfers.start_with_mode("Receiving", "resume.bin", 10_000, true, t0);
            std::thread::scope(|scope| {
                let reader = Arc::clone(&transfers);
                scope.spawn(move || {
                    for _ in 0..50 {
                        if let Some(p) = reader.list_at(t0 + Duration::from_secs(1)).into_iter().next() {
                            if p.bytes == 4_000 {
                                assert_eq!(p.resumed_bytes, Some(4_000));
                                assert_eq!(p.bytes_per_sec, None);
                            }
                        }
                    }
                });
                guard.update_at(4_000, t0 + Duration::from_millis(500));
            });
        }
    }
}
