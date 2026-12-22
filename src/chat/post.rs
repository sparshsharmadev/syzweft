// Offline direct messages. The service queues only sealed envelopes. The signed
// recipient key binds the age address to the same endpoint as a live chat.
use super::*;
use base64::{Engine, engine::general_purpose::STANDARD};
use migration::account::{service, worker};

const KEY_DOMAIN: &[u8] = b"syzweft/mail/recipient/1\0";
const TEXT_DOMAIN: &[u8] = b"syzweft/mail/text/1\0";
const TTL: u64 = 7 * 86400;

fn hex(bytes: &[u8]) -> String {
    base16ct::lower::encode_string(bytes)
}
fn digest(bytes: &[u8]) -> String {
    hex(&Sha256::digest(bytes))
}
fn token(peer: EndpointId, id: &str) -> String {
    digest(format!("syzweft/mail/id/{peer}/{id}").as_bytes())
}
fn signed(domain: &[u8], body: &[u8], key: &SecretKey) -> Vec<u8> {
    let mut data = domain.to_vec();
    data.extend_from_slice(body);
    let sig = key.sign(&data);
    data.extend_from_slice(&sig.to_bytes());
    data
}
fn verified<'a>(domain: &[u8], data: &'a [u8], peer: EndpointId) -> Result<&'a [u8]> {
    ensure!(
        data.starts_with(domain) && data.len() > domain.len() + 64,
        "Bad mail"
    );
    let (payload, sig) = data.split_at(data.len() - 64);
    peer.verify(payload, &iroh::Signature::from_bytes(sig.try_into()?))?;
    Ok(&payload[domain.len()..])
}

#[derive(Serialize, Deserialize)]
struct Letter {
    target: EndpointId,
    created: u64,
    // Linked senders must present the existing primary-signed authorization.
    route: Option<devices::Route>,
    handle: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    profile: Option<UserProfile>,
    request: Request,
}

fn check_offer(attachment: &Option<Attachment>) -> Result<()> {
    if let Some(file) = attachment {
        file.validate()?;
        file.parcel
            .as_ref()
            .context("File has no offline copy")?
            .check_cloud(file.length)?;
    }
    Ok(())
}

#[derive(Clone)]
struct Service {
    origin: String,
    client: reqwest::Client,
}
impl Service {
    fn new() -> Result<Self> {
        let origin = service();
        // Reuse HTTPS connections for polling, sending and ringing. Per-request
        // authorizations stay on the individual signed request.
        static SHARED: std::sync::OnceLock<Service> = std::sync::OnceLock::new();
        if let Some(s) = SHARED.get().filter(|s| s.origin == origin) {
            return Ok(s.clone());
        }
        let next = Self { client: worker::client(&origin, "", None)?, origin };
        let _ = SHARED.set(next.clone());
        Ok(next)
    }
    async fn call(
        &self,
        inner: &Inner,
        op: &str,
        target: EndpointId,
        id: &str,
        body: Vec<u8>,
        limit: usize,
    ) -> Result<Vec<u8>> {
        let name = (op == "register").then(|| inner.store.lock().unwrap().history.account_name.clone());
        self.signed_call(inner.endpoint.secret_key(), op, target, id, body, limit, name).await
    }

    async fn signed_call(&self, key: &SecretKey, op: &str, target: EndpointId, id: &str,
                         body: Vec<u8>, limit: usize, name: Option<String>) -> Result<Vec<u8>> {
        let source = key.public();
        let stamp = now();
        let signature = key.sign(
            format!(
                "syzweft-mail-v1\n{op}\n{target}\n{source}\n{stamp}\n{id}\n{}",
                digest(&body)
            )
            .as_bytes(),
        );
        let mut request = self
            .client
            .post(format!("{}/v1/mail/{op}", self.origin))
            .header("X-Mailbox", target.to_string())
            .header("X-Signer", source.to_string())
            .header("X-Time", stamp.to_string())
            .header("X-Signature", hex(&signature.to_bytes()));
        if !id.is_empty() {
            request = request.header("X-Message", id);
        }
        if op == "register" {
            let name = name.context("Missing account")?;
            ensure!(!name.is_empty(), "Hosted account required");
            request = request
                .header(
                    "X-Account",
                    digest(format!("syzweft/handle/1/{}/{name}", self.origin).as_bytes()),
                )
                .bearer_auth(worker::writer(key).as_str());
        }
        let mut res = request.timeout(Duration::from_secs(8)).body(body).send().await?.error_for_status()?;
        let mut out = Vec::new();
        while let Some(chunk) = res.chunk().await? {
            ensure!(chunk.len() <= limit - out.len(), "Oversized mail response");
            out.extend_from_slice(&chunk);
        }
        Ok(out)
    }
    async fn post(&self, inner: &Inner, target: EndpointId, request: Request) -> Result<(String, Option<u64>)> {
        let Request::Text { id, attachment, .. } = &request else {
            bail!("Direct messages only")
        };
        check_offer(attachment)?;
        let mid = token(target, id);
        let binding = self
            .call(inner, "key", target, "", Vec::new(), 8192)
            .await?;
        let raw = verified(KEY_DOMAIN, &binding, target)?;
        let recipient = std::str::from_utf8(raw)?
            .parse::<age::pq::Recipient>()
            .map_err(anyhow::Error::msg)?;
        let (route, handle, profile) = {
            let store = inner.store.lock().unwrap();
            let h = &store.history;
            ensure!(
                h.contacts.get(&target).is_some_and(|contact| {
                    contact.messages.iter().any(|m| {
                        m.outgoing && &m.id == id && !m.delivered && m.relay_status.is_none()
                    })
                }) && !h.blocked.contains_key(&target)
                    && !h.devices.revoked,
                "Unavailable"
            );
            let route = if h.devices.parent.is_some() {
                Some(h.devices.mine.clone().context("Finish sync first")?)
            } else {
                None
            };
            let handle =
                (h.discoverable && !h.profile.handle.is_empty()).then(|| h.profile.handle.clone());
            let profile = (h.profile.revision > 0
                && h.mailed_profiles.get(&target) != Some(&h.profile.revision))
                .then(|| h.profile.clone());
            (route, handle, profile)
        };
        let mut letter = Letter {
            target,
            created: now(),
            route,
            handle,
            profile,
            request,
        };
        let mut text = Zeroizing::new(serde_json::to_vec(&letter)?);
        // Leave room for the signature and encryption overhead in a 40 KiB envelope.
        if text.len() > MAX_FRAME && letter.profile.take().is_some() {
            text = Zeroizing::new(serde_json::to_vec(&letter)?);
        }
        let plain = Zeroizing::new(signed(TEXT_DOMAIN, &text, inner.endpoint.secret_key()));
        let packet = age::encrypt(&recipient, &plain)?;
        let result = self.call(inner, "send", target, &mid, packet, 32).await?;
        Ok((String::from_utf8(result)?, letter.profile.map(|p| p.revision)))
    }

    async fn collect(&self, inner: &Inner, identity: &age::pq::Identity) -> Result<usize> {
        let target = inner.endpoint.id();
        let raw = self
            .call(inner, "pull", target, "", Vec::new(), 512 * 1024)
            .await?;
        let entries: Vec<(String, String, String)> = serde_json::from_slice(&raw)?;
        ensure!(entries.len() <= 8, "Oversized batch");
        let count = entries.len();
        let mut ack = vec![];
        for (from, id, packet) in entries {
            let accepted = match self.receive(inner, identity, &from, &id, &packet).await {
                Ok(saved) => saved,
                // Retry local storage errors. Invalid packets cannot block the queue.
                Err(err) if err.downcast_ref::<std::io::Error>().is_some() => continue,
                Err(_) => false,
            };
            ack.push((from, id, accepted));
        }
        if !ack.is_empty() {
            self.call(inner, "ack", target, "", serde_json::to_vec(&ack)?, 32)
                .await?;
            return Ok(count);
        }
        Ok(0)
    }

    async fn receive(
        &self,
        inner: &Inner,
        identity: &age::pq::Identity,
        from: &str,
        mid: &str,
        encoded: &str,
    ) -> Result<bool> {
        let target = inner.endpoint.id();
        let (signer, letter) = Self::open_letter(identity, target, from, mid, encoded)?;
        self.accept_opened(inner, signer, letter).await
    }

    fn open_letter(identity: &age::pq::Identity, target: EndpointId, from: &str,
                   mid: &str, encoded: &str) -> Result<(EndpointId, Letter)> {
        let signer: EndpointId = from.parse()?;
        let data = STANDARD.decode(encoded)?;
        ensure!(data.len() <= 40960, "Oversized mail");
        let plain = Zeroizing::new(
            age::decrypt(identity, &data).map_err(|_| anyhow::anyhow!("Invalid mail"))?,
        );
        let letter: Letter = serde_json::from_slice(verified(TEXT_DOMAIN, &plain, signer)?)?;
        ensure!(
            letter.target == target
                && letter.created <= now() + 180
                && now().saturating_sub(letter.created) <= TTL + 180,
            "Wrong recipient or expired"
        );
        let Request::Text { id, attachment, .. } = &letter.request else {
            bail!("Direct messages only")
        };
        check_offer(attachment)?;
        ensure!(token(target, id) == mid, "Wrong envelope");
        Ok((signer, letter))
    }

    async fn accept_opened(&self, inner: &Inner, signer: EndpointId, letter: Letter) -> Result<bool> {
        let target = inner.endpoint.id();
        let peer = if let Some(route) = &letter.route {
            route.sender(signer, &inner.store.lock().unwrap().history.devices)?
        } else {
            signer
        };
        ensure!(target != peer && target != signer, "Self delivery");
        let needs_handle = {
            let store = inner.store.lock().unwrap();
            let h = &store.history;
            ensure!(
                !h.blocked.contains_key(&signer) && !h.blocked.contains_key(&peer),
                "Blocked"
            );
            h.contacts.get(&peer).is_none_or(|c| c.verified_handle.is_none())
        };
        let mut label = None;
        if needs_handle {
            if let Some(handle) = letter.handle {
                if let Ok(invite) = worker::lookup(&handle).await
                    && invite.address.id == peer
                {
                    label = Some(invite.code);
                }
            }
        }
        let receipt = inner.accept_letter(
            peer,
            letter.request,
            Some((label, letter.created, letter.route)),
        )?;
        if matches!(receipt, Receipt::Saved) && let Some(profile) = letter.profile {
            // An invalid optional photo must never prevent message acknowledgement.
            let _ = inner.accept_letter(peer, Request::Profile { profile }, None);
        }
        Ok(matches!(receipt, Receipt::Saved))
    }

    async fn refresh_status(&self, inner: &Inner) -> Result<()> {
        let mut batches = BTreeMap::new();
        {
            let store = inner.store.lock().unwrap();
            for (peer, c) in &store.history.contacts {
                let ids: Vec<_> = c
                    .messages
                    .iter()
                    .filter(|m| {
                        m.outgoing && !m.delivered && m.relay_status.as_deref() == Some("queued")
                    })
                    .take(48)
                    .map(|m| m.id.clone())
                    .collect();
                if !ids.is_empty() {
                    batches.insert(*peer, ids);
                }
            }
        }
        for (peer, ids) in batches {
            let keys: Vec<_> = ids.iter().map(|id| token(peer, id)).collect();
            let Ok(raw) = self
                .call(inner, "status", peer, "", serde_json::to_vec(&keys)?, 2048)
                .await
            else {
                continue;
            };
            let states: Vec<String> = serde_json::from_slice(&raw)?;
            ensure!(states.len() == ids.len(), "Invalid acknowledgements");
            if states.iter().all(|s| s == "queued") {
                continue;
            }
            let mut store = inner.store.lock().unwrap();
            let mut next = store.history.clone();
            let Some(c) = next.contacts.get_mut(&peer) else {
                continue;
            };
            for (id, state) in ids.iter().zip(states) {
                if let Some(m) = c
                    .messages
                    .iter_mut()
                    .find(|m| m.outgoing && &m.id == id && !m.delivered)
                {
                    match state.as_str() {
                        "saved" => {
                            m.delivered = true;
                            m.relay_status = None;
                        }
                        "rejected" | "expired" => m.relay_status = Some(state),
                        _ => {}
                    }
                }
            }
            store.save(next)?;
        }
        Ok(())
    }
}

// A cold push has no plaintext. Read a bounded batch using the same signed
// pull and envelope checks as normal delivery. Never ACK a preview, and
// release the local store lock before waiting for the network.
#[cfg(target_os = "android")]
impl Chat {
    pub(crate) fn prepare_preview(path: PathBuf, key: SecretKey, device: String, source: String)
        -> Result<impl std::future::Future<Output = Result<serde_json::Value>>>
    {
        ensure!(!ChatNetwork::load(&path)?.direct_only && !path.join("chat-moved").try_exists()?,
                "Local only");
        let (identity, history) = {
            let store = Store::open(&path, &key)?;
            ensure!(!store.history.devices.revoked, "Revoked");
            let identity = store.history.mail_secret.as_ref().context("No inbox")?.0
                .parse::<age::pq::Identity>().map_err(anyhow::Error::msg)?;
            (identity, store.history)
        };
        Ok(async move {
            let target = key.public();
            let raw = Service::new()?.signed_call(&key, "recent", target, "", Vec::new(), 512 * 1024, None).await?;
            let entries: Vec<(String, String, String)> = serde_json::from_slice(&raw)?;
            ensure!(entries.len() <= 8, "Oversized batch");
            let mut lines = Vec::new();
            let mut sender = None;
            for (from, mid, encoded) in entries.into_iter().rev() {
                if digest(format!("{device}/{from}").as_bytes()) != source { continue; }
                let (signer, letter) = Service::open_letter(&identity, target, &from, &mid, &encoded)?;
                let peer = match &letter.route {
                    Some(route) => route.sender(signer, &history.devices)?,
                    None => signer,
                };
                let contact = history.contacts.get(&peer);
                ensure!(peer != target && signer != target && !history.blocked.contains_key(&peer)
                    && !history.blocked.contains_key(&signer) && !history.inbox_state(&peer.to_string()).muted
                    && (contact.is_some() || (history.discoverable && !history.account_name.is_empty()
                        && history.devices.parent.is_none() && history.contacts.len() < MAX_CONTACTS)), "Hidden");
                if let Request::Text { text, attachment, content, .. } = letter.request {
                    if content.deleted || sender.is_some_and(|id| id != peer) { continue; }
                    sender = Some(peer);
                    lines.push(preview_text(&text, attachment.as_ref()));
                    if lines.len() == 6 { break; }
                }
            }
            let Some(peer) = sender else { return Ok(serde_json::Value::Null) };
            lines.reverse();
            let title = history.contacts.get(&peer).map(Contact::display_name)
                .unwrap_or_else(|| "New contact".into());
            Ok(serde_json::json!({"title":title, "target":peer.to_string(),
                "body":lines.last(), "lines":lines}))
        })
    }
}

impl Inner {
    fn post_identity(&self) -> Result<Option<age::pq::Identity>> {
        let mut store = self.store.lock().unwrap();
        let h = &store.history;
        if h.account_name.is_empty() || !h.profile_ready || h.devices.parent.is_some() {
            return Ok(None);
        }
        if h.mail_secret.is_none() {
            let mut next = h.clone();
            next.mail_secret = Some(mailbox::PrivateKey(
                age::pq::Identity::generate()
                    .to_string()
                    .expose_secret()
                    .to_owned(),
            ));
            store.save(next)?;
        }
        Ok(Some(
            store
                .history
                .mail_secret
                .as_ref()
                .unwrap()
                .0
                .parse()
                .map_err(anyhow::Error::msg)?,
        ))
    }
    pub(super) async fn mail_loop(self: Arc<Self>) {
        if self.relay.is_none() {
            return;
        }
        let Ok(service) = Service::new() else { return };
        let mut registered = None;
        let mut delay = 5u64;
        loop {
            if registered.is_none()
                && let Ok(Some(identity)) = self.post_identity()
            {
                let public = identity.to_public().to_string();
                let binding = signed(KEY_DOMAIN, public.as_bytes(), self.endpoint.secret_key());
                if service
                    .call(&self, "register", self.endpoint.id(), "", binding, 32)
                    .await
                    .is_ok()
                {
                    registered = Some(identity);
                }
            }
            // Checking sent receipts must not delay receiving new messages.
            let (count, _) = tokio::join!(async {
                if let Some(identity) = &registered {
                    service.collect(&self, identity).await.unwrap_or(0)
                } else { 0 }
            }, service.refresh_status(&self));
            // Drain bursts promptly, but back off idle or throttled clients.
            delay = match count {
                8 => 1,
                1.. => 5,
                _ => (delay * 2).min(60),
            };
            #[cfg(target_os = "android")]
            if self.screen_idle.load(std::sync::atomic::Ordering::Relaxed) && count == 0 && registered.is_some() {
                // A new high-priority hint wakes this loop. No periodic inbox
                // requests while the phone is sleeping with push enabled.
                self.mail_wake.notified().await;
                delay = 5;
                continue;
            }
            // While a delivery is pending, check its receipt promptly.
            // Fall back to the normal idle interval when the queue drains.
            if self.store.lock().unwrap().history.contacts.values()
                .any(|c| c.messages.iter().rev().take(8).any(|m| m.outgoing &&
                    m.relay_status.as_deref() == Some("queued") && now().saturating_sub(m.time) < 25)) {
                delay = delay.min(3);
            }
            let jitter =
                u16::from_le_bytes(random_bytes().unwrap_or_default()) as u64 % (delay * 200);
            tokio::select! {
                _=self.mail_wake.notified()=>delay=5,
                _=tokio::time::sleep(Duration::from_millis(delay*1000+jitter))=>{}
            }
        }
    }

    pub(super) async fn send_text(
        self: &Arc<Self>,
        address: EndpointAddr,
        mut request: Request,
    ) -> Result<Receipt> {
        if !matches!(request, Request::Text { .. }) {
            return self.send_alert(address, request).await;
        }
        let peer = address.id;
        // The outbox survives restarts. Never send a hosted reference before
        // all its parts are committed. A live peer can still accept a direct
        // transfer during an outage or when the hosting quota is full.
        if let Request::Text {
            id,
            attachment: Some(file),
            ..
        } = &mut request
            && let Some(parcel) = file.parcel.as_ref().filter(|p| p.hosted())
        {
            if self.relay.is_none() {
                file.parcel = None;
            } else if let Err(error) = self.upload_cloud(peer, id, file, parcel).await {
                if error.is::<migration::account::parcels::AlreadyCollected>() {
                    return Ok(Receipt::Saved);
                }
                self.check_pending_file(peer, id, parcel)?;
                if error.is::<migration::account::parcels::Cancelled>() {
                    let mut store = self.store.lock().unwrap();
                    let mut next = store.history.clone();
                    if let Some(m) = next
                        .contacts
                        .get_mut(&peer)
                        .and_then(|c| c.messages.iter_mut().find(|m| m.outgoing && m.id == *id))
                    {
                        m.relay_status = Some("paused".into());
                        store.save(next)?;
                    }
                    return Err(error);
                }
                file.parcel = None;
            }
        }
        if self.relay.is_none() {
            return self.send_alert(address, request).await;
        }
        let (listed, hosted, locked_route) = {
            let store = self.store.lock().unwrap();
            (
                store
                    .history
                    .contacts
                    .get(&peer)
                    .and_then(|c| c.username.clone()),
                !store.history.account_name.is_empty()
                    || store
                        .history
                        .devices
                        .permit
                        .as_ref()
                        .is_some_and(|p| p.hosted()),
                store.history.routes.contains_key(&peer),
            )
        };
        if listed.is_none() && !hosted {
            return self.send_alert(address, request).await;
        }
        let can_queue =
            matches!(&request, Request::Text {attachment,..} if check_offer(attachment).is_ok());
        let copy = serde_json::from_value(serde_json::to_value(&request)?)?;
        // A linked PC can save its copy immediately. Its receipt must not
        // cancel delivery to a sleeping phone, which relies on the queue.
        let secondary = if can_queue && locked_route {
            if let Some(pc) = self.secondary(peer) {
                let inner = self.clone();
                let other = serde_json::from_slice(&serde_json::to_vec(&request)?)?;
                Some(tokio::spawn(async move {
                    inner.connect_request(pc, other).await.map(|(_, r)| r)
                }))
            } else { None }
        } else { None };
        let direct = async {
            // An authenticated mailbox registration already proves pairing.
            // Requiring a fresh pairing handshake would bypass a locked phone.
            if let Some(code) = listed
                && !locked_route && self.owner.get().is_none()
            {
                let result = self
                    .request(
                        address.clone(),
                        Request::Pair {
                            code,
                            address: self.own_address(),
                        },
                    )
                    .await?;
                if !matches!(result, Receipt::Saved) {
                    return Ok::<_, anyhow::Error>(result);
                }
                let profile = {
                    let mut store = self.store.lock().unwrap();
                    let mut h = store.history.clone();
                    let c = h.contacts.get_mut(&peer).context("Contact removed")?;
                    c.username = None;
                    store.save(h)?;
                    store.history.profile.clone()
                };
                if profile.revision > 0 {
                    let inner = Arc::clone(self);
                    let destination = address.clone();
                    tokio::spawn(async move {
                        let _ = timeout(IO_TIMEOUT, inner.request(destination, Request::Profile {profile})).await;
                    });
                }
            }
            if can_queue && locked_route {
                self.primary(address, request).await
            } else {
                self.send_alert(address, request).await
            }
        };
        if !can_queue {
            return direct.await;
        }
        tokio::pin!(direct);
        // Give a connected peer a short head start. Don't wait for
        // connection timeouts on a phone with its radios asleep.
        let result = match timeout(Duration::from_millis(100), &mut direct).await {
            Ok(saved @ Ok(Receipt::Saved)) => saved,
            Ok(_) => self.queue_text(peer, copy).await,
            Err(_) => {
                let queue = self.queue_text(peer, copy);
                tokio::pin!(queue);
                tokio::select! {
                    result=&mut direct => match result { Ok(Receipt::Saved)=>result, _=>queue.await },
                    queued=&mut queue=>match queued{Ok(r)=>Ok(r),Err(_)=>direct.await}
                }
            }
        };
        if !matches!(result, Ok(Receipt::Saved))
            && let Some(pc) = secondary
            && let Ok(Ok(Receipt::Saved)) = pc.await
        {
            return Ok(Receipt::Saved);
        }
        result
    }

    async fn queue_text(&self, peer: EndpointId, request: Request) -> Result<Receipt> {
        let Request::Text { id, .. } = &request else {
            bail!("Expected text")
        };
        let id = id.clone();
        let (status, revision) = Service::new()?.post(self, peer, request).await?;
        if status == "saved" {
            return Ok(Receipt::Saved);
        }
        ensure!(
            matches!(status.as_str(), "queued" | "rejected"),
            "Could not queue"
        );
        let mut store = self.store.lock().unwrap();
        let mut next = store.history.clone();
        let msg = next
            .contacts
            .get_mut(&peer)
            .context("Removed contact")?
            .messages
            .iter_mut()
            .find(|m| m.outgoing && m.id == id)
            .context("Removed message")?;
        if status == "queued" && let Some(revision) = revision {
            next.mailed_profiles.insert(peer, revision);
        }
        msg.relay_status = Some(status);
        store.save(next)?;
        self.mail_wake.notify_one();
        Ok(Receipt::Saved)
    }
}

impl Inner {
    pub(super) async fn push_call(&self, target: EndpointId, route: EndpointId, wire: Vec<u8>) -> Result<Receipt> {
        ensure!(wire.len() <= 3680, "Ring exceeds push limit");
        let result = Service::new()?.call(self, "ring", target, &route.to_string(), wire, 16).await?;
        ensure!(result == b"sent", "Push unavailable");
        Ok(Receipt::Saved)
    }
}

#[cfg(target_os = "android")]
impl Chat {
    pub(crate) fn screen_idle(&self, idle: bool) {
        let inner = &self.inner;
        if inner.screen_idle.swap(idle, std::sync::atomic::Ordering::Relaxed) && !idle {
            inner.mail_wake.notify_one();
            inner.profile_wake.notify_one();
            inner.device_changed.notify_one();
        }
    }
    pub(crate) async fn register_push(&self, route: EndpointId, token: &str) -> Result<()> {
        let inner = &self.inner;
        ensure!(inner.relay.is_some() && inner.owner.get().is_none(), "Requires primary internet account");
        let body = format!("{route}\n{token}").into_bytes();
        let result = Service::new()?.call(inner, "push", inner.endpoint.id(), "", body, 16).await?;
        ensure!(result == b"ok", "Registration unavailable");
        Ok(())
    }
}
