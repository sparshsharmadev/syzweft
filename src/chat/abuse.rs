// Local, bounded abuse protection. Charge the authenticated sender, including
// linked devices, without inspecting message text or sending reports off-device.
use super::{BTreeMap, CallSignal, Duration, EndpointId, Instant, Request};

#[derive(Clone, Copy, Eq, Ord, PartialEq, PartialOrd)]
pub(super) enum Class {
    Message,
    Ring,
    Group,
    Pair,
    Control,
}

impl Class {
    // Burst and time to replenish one slot. Short bursts of offline messages
    // should catch up without letting a caller exhaust the message budget.
    fn policy(self) -> (u32, Duration) {
        match self {
            Self::Message => (48, Duration::from_millis(500)),
            Self::Ring => (3, Duration::from_secs(20)),
            Self::Group => (6, Duration::from_secs(10)),
            Self::Pair => (5, Duration::from_secs(12)),
            Self::Control => (40, Duration::from_millis(250)),
        }
    }

    pub(super) fn of(r: &Request) -> Self {
        match r {
            Request::Pair { .. } | Request::Enroll { .. } | Request::AccountEnroll { .. } => {
                Self::Pair
            }
            Request::GroupInvite { .. } => Self::Group,
            Request::Text { .. } | Request::GroupText { .. } | Request::MessageUpdate { .. } => {
                Self::Message
            }
            Request::Call {
                signal: CallSignal::Invite { .. },
                ..
            } => Self::Ring,
            _ => Self::Control,
        }
    }
}

// Each timestamp is the instant a bucket is fully replenished. Expired
// entries are disposable. A rotating set of senders cannot grow this map.
const MAX_BUCKETS: usize = 4096;
#[derive(Default)]
pub(super) struct Limits {
    until: BTreeMap<(EndpointId, Class), Instant>,
}

impl Limits {
    pub(super) fn allow(&mut self, peer: EndpointId, class: Class, now: Instant) -> bool {
        let key = (peer, class);
        if self.until.len() >= MAX_BUCKETS && !self.until.contains_key(&key) {
            self.until.retain(|_, end| *end > now);
            if self.until.len() >= MAX_BUCKETS {
                return false;
            }
        }
        let (burst, interval) = class.policy();
        let end = self.until.entry(key).or_insert(now);
        let next = now.max(*end) + interval;
        if next > now + interval * burst {
            return false;
        }
        *end = next;
        true
    }
}

impl super::History {
    pub(super) fn charge_send(&mut self, now: u64) -> anyhow::Result<()> {
        self.recent_sends.retain(|&t| t <= now && now - t < 60);
        anyhow::ensure!(self.recent_sends.len() < 45,
            "Message limit reached. Give it a minute before sending more.");
        anyhow::ensure!(self.recent_sends.iter().filter(|&&t| now - t < 5).count() < 12,
            "Sending too quickly. Wait a few seconds and try again.");
        self.recent_sends.push(now);
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::chat::SecretKey;

    #[test]
    fn send_limits_survive_restart_and_expire() {
        let mut h = super::super::History::default();
        for _ in 0..12 { h.charge_send(100).unwrap(); }
        assert!(h.charge_send(104).is_err());
        h = serde_json::from_slice(&serde_json::to_vec(&h).unwrap()).unwrap();
        assert!(h.charge_send(104).is_err());
        for i in 0..33 { h.charge_send(105 + i).unwrap(); }
        assert!(h.charge_send(159).is_err());
        assert!(h.charge_send(160).is_ok());
    }

    #[tokio::test]
    async fn repeated_rings_do_not_stop_normal_messages() -> anyhow::Result<()> {
        use crate::chat::{Chat, Receipt, random_hex};
        let root = tempfile::tempdir()?;
        let alice = Chat::open(root.path().join("alice"), SecretKey::generate()).await?;
        let bob = Chat::open(root.path().join("bob"), SecretKey::generate()).await?;
        let id = alice.pair(&bob.snapshot()?.invite, "Bob").await?;
        let address = alice.inner.store.lock().unwrap().history.contacts[&id]
            .address
            .clone();
        for i in 0..4 {
            let response = alice
                .inner
                .request(
                    address.clone(),
                    Request::Call {
                        call: random_hex::<16>()?,
                        group: None,
                        revision: 0,
                        signal: CallSignal::Invite { video: false },
                    },
                )
                .await?;
            assert_eq!(matches!(response, Receipt::Saved), i < 3);
        }
        let response = alice
            .inner
            .request(
                address,
                Request::Text {
                    id: random_hex::<16>()?,
                    text: "still here".into(),
                    sender_handle: None,
                    reply_to: None,
                    attachment: None,
                    content: Default::default(),
                },
            )
            .await?;
        assert!(matches!(response, Receipt::Saved));
        assert_eq!(bob.conversation(alice.inner.local_id(), None)?.total, 1);
        alice.close().await;
        bob.close().await;
        Ok(())
    }

    #[test]
    fn bursts_are_independent_and_refill_gradually() {
        let mut limits = Limits::default();
        let a = SecretKey::generate().public();
        let b = SecretKey::generate().public();
        let start = Instant::now();
        for class in [
            Class::Ring,
            Class::Group,
            Class::Message,
            Class::Pair,
            Class::Control,
        ] {
            let (burst, step) = class.policy();
            for _ in 0..burst {
                assert!(limits.allow(a, class, start));
            }
            assert!(!limits.allow(a, class, start));
            assert!(limits.allow(b, class, start));
            assert!(!limits.allow(a, class, start + step / 2));
            assert!(limits.allow(a, class, start + step));
            assert!(!limits.allow(a, class, start + step));
            assert!(limits.allow(a, class, start + Duration::from_secs(61)));
        }
    }
}
