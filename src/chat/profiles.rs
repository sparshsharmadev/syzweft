use super::*;

impl UserProfile {
    pub(super) fn validated(self) -> Result<Self> {
        Ok(Self {
            name: checked_label(&self.name)?.unwrap_or_default(),
            bio: checked_bio(&self.bio)?,
            handle: checked_handle(&self.handle)?,
            avatar: checked_avatar(self.avatar)?,
            revision: self.revision,
        })
    }
}

impl Inner {
    // Repair missed pushes after reconnecting. Only ask an existing contact
    // over its authenticated chat connection, never the username directory.
    pub(super) async fn refresh_profiles(self: Arc<Self>) {
        let mut schedule = BTreeMap::<EndpointId, (Instant, u64, usize)>::new();
        let mut pending = HashSet::new();
        let mut jobs = JoinSet::new();
        loop {
            {
                let store = self.store.lock().unwrap();
                let h = &store.history;
                if h.devices.revoked {
                    return;
                }
                schedule.retain(|id, _| h.contacts.contains_key(id));
                for (&peer, c) in &h.contacts {
                    #[cfg(target_os = "android")]
                    if self.screen_idle.load(std::sync::atomic::Ordering::Relaxed) { break; }
                    if pending.len() >= 4 {
                        break;
                    }
                    if h.blocked.contains_key(&peer)
                        || pending.contains(&peer)
                        || (c.username.is_some() && c.messages.is_empty())
                    {
                        continue;
                    }
                    let count = c.messages.len();
                    let mut delay = 10;
                    if let Some(&(due, backoff, seen)) = schedule.get(&peer) {
                        if due > Instant::now() && (seen == count || due.saturating_duration_since(Instant::now()) > Duration::from_secs(backoff.saturating_sub(15))) {
                            continue;
                        }
                        delay = (backoff * 2).min(300);
                    }
                    let addr = c.address.clone();
                    let known = c.profile.as_ref().map(|p| p.revision);
                    pending.insert(peer);
                    let inner = self.clone();
                    jobs.spawn(async move {
                        let result = timeout(
                            IO_TIMEOUT,
                            inner.request(addr, Request::GetProfile { known }),
                        )
                        .await;
                        let ok = match result {
                            Ok(Ok(Receipt::Profile(profile))) => matches!(
                                inner.accept(peer, Request::Profile { profile: *profile }),
                                Ok(Receipt::Saved)
                            ),
                            Ok(Ok(Receipt::Saved)) => true,
                            _ => false,
                        };
                        (peer, count, if ok { 600 } else { delay })
                    });
                }
            }
            tokio::select! {
                Some(Ok((peer, count, delay))) = jobs.join_next(), if !jobs.is_empty() => {
                    pending.remove(&peer);
                    schedule.insert(peer, (Instant::now() + Duration::from_secs(delay), delay, count));
                },
                _ = self.profile_wake.notified() => {},
                _ = tokio::time::sleep(Duration::from_secs(10)) => {},
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn reconnect_recovers_missed_photo_and_removal() -> Result<()> {
        let tmp = tempfile::tempdir()?;
        let alice = Chat::open(tmp.path().join("alice"), SecretKey::generate()).await?;
        let path = tmp.path().join("bob");
        let key = SecretKey::generate();
        let bob = Chat::open(path.clone(), key.clone()).await?;
        bob.pair(&alice.snapshot()?.invite, "My alias").await?;
        bob.close().await;
        let photo = "data:image/png;base64,AA==";
        for avatar in [Some(photo), None] {
            let profile =
                alice.set_profile("Alice", "About", "@alice", avatar.map(str::to_owned))?;
            let bob = Chat::open(path.clone(), key.clone()).await?;
            timeout(Duration::from_secs(12), async {
                loop {
                    if bob.snapshot().unwrap().contacts[0].bio == "About"
                        && bob.snapshot().unwrap().contacts[0].avatar.as_deref() == avatar
                    {
                        break;
                    }
                    tokio::time::sleep(Duration::from_millis(50)).await;
                }
            })
            .await?;
            assert_eq!(bob.snapshot()?.contacts[0].label, "My alias");
            assert!(matches!(
                alice.inner.accept(
                    key.public(),
                    Request::GetProfile {
                        known: Some(profile.revision)
                    }
                )?,
                Receipt::Saved
            ));
            bob.close().await;
        }
        assert!(matches!(
            alice.inner.accept(
                SecretKey::generate().public(),
                Request::GetProfile { known: None }
            )?,
            Receipt::ContactRequired
        ));
        alice.set_blocked(key.public(), true)?;
        assert!(matches!(
            alice
                .inner
                .accept(key.public(), Request::GetProfile { known: None })?,
            Receipt::Unavailable
        ));
        alice.close().await;
        Ok(())
    }
}
