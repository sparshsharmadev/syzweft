// A receipt attests to the final encrypted file on this device. Neither an
// offer, a partial checkpoint nor a streamed thumbnail is sufficient.
use super::*;

#[derive(Clone, Copy)]
struct Roster {
    owner: EndpointId,
    signer: EndpointId,
    linked: Option<EndpointId>,
    revision: u64,
}
impl Roster {
    fn current(inner: &Inner, h: &History) -> Option<Self> {
        let d = &h.devices;
        let owner = inner.local_id();
        let signer = inner.endpoint.id();
        let linked = d.mine.as_ref().and_then(|r| r.device());
        if d.revoked || (d.parent.is_some() && (!d.ready || linked != Some(signer))) {
            return None;
        }
        Some(Self {
            owner,
            signer,
            linked,
            revision: d.mine.as_ref().map_or(0, |r| r.sequence),
        })
    }
    // Any link, replacement or unlink invalidates the local acknowledgement.
    fn stamp(&self, p: &Parcel) -> String {
        hash(
            format!(
                "{}:{}:{}:{}:{}",
                p.bucket, p.object, self.owner, self.signer, self.revision
            )
            .as_bytes(),
        )
    }
    async fn confirm(&self, inner: &Inner, client: &reqwest::Client, p: &Parcel) -> Result<()> {
        let linked = self
            .linked
            .map(|id| id.to_string())
            .unwrap_or_else(|| "-".into());
        let time = now();
        let payload = format!(
            "syzweft/file-saved/1\n{}\n{}\n{}\n{}\n{}\n{}\n{}",
            p.bucket, p.object, self.owner, self.signer, linked, self.revision, time
        );
        let signature = inner.endpoint.secret_key().sign(payload.as_bytes());
        let response = p
            .request(client, "saved")
            .header("X-Owner", self.owner.to_string())
            .header("X-Signer", self.signer.to_string())
            .header("X-Linked", linked)
            .header("X-Revision", self.revision)
            .header("X-Time", time)
            .header(
                "X-Signature",
                base16ct::lower::encode_string(&signature.to_bytes()),
            )
            .timeout(Duration::from_secs(8))
            .send()
            .await?;
        ensure!(response.status().is_success(), "File confirmation pending");
        Ok(())
    }
}

impl Inner {
    fn remember_copies(&self, stamps: Vec<String>) -> Result<()> {
        if stamps.is_empty() {
            return Ok(());
        }
        let mut store = self.store.lock().unwrap();
        let mut next = store.history.clone();
        let t = now();
        next.file_confirmations.retain(|_, expiry| *expiry > t);
        for stamp in stamps {
            next.file_confirmations.insert(stamp, t + 15 * 86400);
        }
        store.save(next)
    }
    pub(super) async fn confirm_upload(&self, parcel: &Parcel) {
        let (roster, stamp) = {
            let store = self.store.lock().unwrap();
            let Some(roster) = Roster::current(self, &store.history) else {
                return;
            };
            let stamp = roster.stamp(parcel);
            if store.history.file_confirmations.contains_key(&stamp) {
                return;
            }
            (roster, stamp)
        };
        if let Ok(client) = worker::client(&service(), "", None)
            && roster.confirm(self, &client, parcel).await.is_ok()
        {
            let _ = self.remember_copies(vec![stamp]);
        } else {
            self.file_ready.notify_one();
        }
    }
    // Reconcile on restart as well as after a successful transfer. Only the
    // final path is published by each of the direct, cloud and mirror readers.
    pub(in crate::chat) async fn file_receipts(self: Arc<Self>) {
        if self.relay.is_none() {
            return;
        }
        let Ok(client) = worker::client(&service(), "", None) else {
            return;
        };
        let mut scanned = None;
        let mut backoff = 5u64;
        loop {
            let work = {
                let store = self.store.lock().unwrap();
                let h = &store.history;
                if scanned == Some(store.generation) {
                    None
                } else if let Some(roster) = Roster::current(&self, h) {
                    scanned = Some(store.generation);
                    let mut jobs = vec![];
                    let cutoff = now().saturating_sub(15 * 86400);
                    for (peer, c) in &h.contacts {
                        if h.blocked.contains_key(peer) {
                            continue;
                        }
                        for m in &c.messages {
                            if m.time < cutoff || !is_hex_id(&m.id) {
                                continue;
                            }
                            let Some(file) = &m.attachment else { continue };
                            let Some(p) = &file.parcel else { continue };
                            if !p.hosted() {
                                continue;
                            }
                            let stamp = roster.stamp(p);
                            if !h.file_confirmations.contains_key(&stamp) {
                                jobs.push((
                                    stamp,
                                    p.clone(),
                                    file.length,
                                    self.file_path(*peer, &m.id, m.outgoing),
                                ));
                            }
                        }
                    }
                    Some((roster, jobs))
                } else {
                    None
                }
            };
            let mut retry = false;
            if let Some((roster, jobs)) = work {
                let mut stamps = Vec::new();
                for (stamp, parcel, size, path) in jobs {
                    if !path.is_file() || parcel.check_cloud(size).is_err() {
                        continue;
                    }
                    if stamps.len() >= 24 {
                        retry = true;
                        break;
                    }
                    if roster.confirm(&self, &client, &parcel).await.is_ok() {
                        stamps.push(stamp)
                    } else {
                        retry = true;
                    }
                }
                retry |= self.remember_copies(stamps).is_err();
            }
            if retry {
                scanned = None;
                backoff = (backoff * 2).min(300)
            } else {
                backoff = 5
            }
            tokio::select! {
                _=self.file_ready.notified()=>{scanned=None;backoff=5},
                _=tokio::time::sleep(Duration::from_secs(if retry{backoff}else{45}))=>{}
            }
        }
    }
}
