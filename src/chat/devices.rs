// Persistent companions have an independent transport key and encrypted store.
// Only explicitly delegated message types use the parent's logical identity.
use super::*;
use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
use iroh::endpoint::SendStream;
use p256::elliptic_curve::subtle::ConstantTimeEq;
use serde_json::Value;

const PREFIX: &str = "syzweft://desktop/v2/";
#[derive(Serialize, Deserialize)]
struct Ticket {
    address: EndpointAddr,
    token: String,
}
fn decode(s: &str) -> Result<Ticket> {
    ensure!(s.len() < 4096, "Invalid desktop code");
    Ok(serde_json::from_slice(&URL_SAFE_NO_PAD.decode(
        s.strip_prefix(PREFIX).context("Update the desktop app")?,
    )?)?)
}
pub(super) fn is_ticket(s: &str) -> bool {
    decode(s).is_ok()
}

// A login authorizes a fresh transport key, never two endpoints with the same
// identity. The signed request stays inside the new device's encrypted history
// until the primary has confirmed the first sync.
#[derive(Clone, Serialize, Deserialize)]
pub(super) struct SignIn {
    issued: u64,
    signature: String,
}

fn login_time() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_millis() as u64
}
impl SignIn {
    fn payload(owner: EndpointId, device: EndpointId, issued: u64) -> Result<Vec<u8>> {
        let mut bytes = b"syzweft/account-device-login/1\0".to_vec();
        bytes.extend(serde_json::to_vec(&(owner, device, issued))?);
        Ok(bytes)
    }
    fn verify(&self, owner: EndpointId, device: EndpointId) -> Result<()> {
        ensure!(
            owner != device && self.issued <= login_time() + 300_000,
            "Invalid device or clock"
        );
        let sig = URL_SAFE_NO_PAD.decode(&self.signature)?;
        owner.verify(
            &Self::payload(owner, device, self.issued)?,
            &iroh::Signature::from_bytes(sig.as_slice().try_into()?),
        )?;
        Ok(())
    }
}

#[cfg(any(unix, windows))]
pub(super) fn prepare_login(state: &Path, owner: &SecretKey, device: &SecretKey) -> Result<()> {
    let issued = login_time();
    let payload = SignIn::payload(owner.public(), device.public(), issued)?;
    let mut store = Store::open(state, device)?;
    let mut next = store.history.clone();
    next.devices.parent = Some(EndpointAddr::new(owner.public()));
    next.devices.sign_in = Some(SignIn {
        issued,
        signature: URL_SAFE_NO_PAD.encode(owner.sign(&payload).to_bytes()),
    });
    store.save(next)
}

impl Inner {
    pub(super) fn accept_sign_in(
        &self,
        store: &mut Store,
        peer: EndpointId,
        proof: SignIn,
        device: EndpointAddr,
    ) -> Result<Receipt> {
        let owner = self.endpoint.id();
        ensure!(
            self.owner.get().is_none() && device.id == peer,
            "Wrong device"
        );
        proof.verify(owner, peer)?;
        let d = &store.history.devices;
        if proof.issued <= d.login_watermark {
            // Retry after a lost acknowledgement. An old proof can never
            // reactivate a disconnected or superseded device.
            return Ok(if d.mine.as_ref().and_then(Route::device) == Some(peer) {
                Receipt::Saved
            } else {
                Receipt::LoginRevoked
            });
        }
        let mut route = Route {
            owner,
            sequence: d
                .mine
                .as_ref()
                .map_or(1, |r| r.sequence.saturating_add(1))
                .max(now()),
            desktop: Some(self.peer_address(peer, device)?),
            signature: String::new(),
        };
        route.signature = URL_SAFE_NO_PAD.encode(
            self.endpoint
                .secret_key()
                .sign(&route.payload()?)
                .to_bytes(),
        );
        let mut next = store.history.clone();
        next.devices.mine = Some(route);
        next.devices.login_watermark = proof.issued;
        store.save(next)?;
        self.device_changed.notify_one();
        Ok(Receipt::Saved)
    }

    async fn sign_in(&self, parent: EndpointAddr, proof: SignIn) -> Result<()> {
        let (_, receipt) = self
            .connect_request(
                parent,
                Request::AccountEnroll {
                    proof,
                    device: self.own_address(),
                },
            )
            .await?;
        if matches!(receipt, Receipt::LoginRevoked) {
            let mut store = self.store.lock().unwrap();
            let mut next = store.history.clone();
            next.devices.revoked = true;
            next.devices.sign_in = None;
            store.save(next)?;
        }
        ensure!(matches!(receipt, Receipt::Saved), "Device sign-in pending");
        Ok(())
    }
}

#[derive(Clone, Default, Serialize, Deserialize)]
pub(super) struct Devices {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    sign_in: Option<SignIn>,
    #[serde(default)]
    login_watermark: u64,
    #[cfg(any(unix, windows))]
    #[serde(default)]
    pub(super) permit: Option<migration::account::parcels::Permit>,
    pub(super) parent: Option<EndpointAddr>,
    pub(super) mine: Option<Route>,
    peers: BTreeMap<EndpointId, Route>,
    pub(super) ready: bool,
    #[serde(default)]
    pub(super) revoked: bool,
}
#[derive(Clone, Serialize, Deserialize)]
pub(super) struct Route {
    owner: EndpointId,
    pub(super) sequence: u64,
    pub(super) desktop: Option<EndpointAddr>,
    signature: String,
}
impl Devices {
    pub(super) fn linked_peer(&self, owner: EndpointId) -> Option<&EndpointAddr> {
        self.peers.get(&owner)?.desktop.as_ref()
    }
}

impl Route {
    pub(super) fn sender(&self, signer:EndpointId, devices:&Devices)->Result<EndpointId>{
        ensure!(self.device()==Some(signer),"Wrong sending device");
        self.verify()?;
        if let Some(known)=devices.peers.get(&self.owner){
            ensure!(self.sequence>known.sequence || self.signature==known.signature,"Disconnected device");
        }
        Ok(self.owner)
    }
    pub(super) fn remember(&self, devices:&mut Devices) {
        devices.peers.insert(self.owner,self.clone());
    }

    fn payload(&self) -> Result<Vec<u8>> {
        let mut data = b"syzweft/device-route/2\0".to_vec();
        data.extend(serde_json::to_vec(&(
            self.owner,
            self.sequence,
            &self.desktop,
        ))?);
        Ok(data)
    }
    fn verify(&self) -> Result<()> {
        let sig = URL_SAFE_NO_PAD.decode(&self.signature)?;
        self.owner.verify(
            &self.payload()?,
            &iroh::Signature::from_bytes(sig.as_slice().try_into()?),
        )?;
        Ok(())
    }
    pub(super) fn device(&self) -> Option<EndpointId> {
        self.desktop.as_ref().map(|a| a.id)
    }
}
impl Chat {
    pub fn desktop_code(&self) -> Result<Value> {
        ensure!(self.inner.owner.get().is_none(), "Desktop already linked");
        let token = random_hex::<32>()?;
        let ticket = Ticket {
            address: self.inner.own_address(),
            token: token.clone(),
        };
        *self.inner.ticket.lock().unwrap() = Some((token, Instant::now()));
        Ok(invites::share_link(format!(
            "{PREFIX}{}",
            URL_SAFE_NO_PAD.encode(serde_json::to_vec(&ticket)?)
        )))
    }
    pub fn device_status(&self) -> &'static str {
        let store = self.inner.store.lock().unwrap();
        let d = &store.history.devices;
        if d.revoked {
            "revoked"
        } else if d.parent.is_some() && !d.ready {
            "syncing"
        } else if d.mine.as_ref().and_then(Route::device).is_some() {
            "connected"
        } else if self
            .inner
            .ticket
            .lock()
            .unwrap()
            .as_ref()
            .is_some_and(|(_, t)| t.elapsed() < Duration::from_secs(120))
        {
            "waiting"
        } else {
            "offline"
        }
    }
    pub async fn link_device(&self, link: Option<&str>) -> Result<()> {
        ensure!(self.inner.owner.get().is_none(), "Use the primary phone");
        let ticket = link.map(decode).transpose()?;
        let mut route = {
            let store = self.inner.store.lock().unwrap();
            Route {
                owner: self.inner.endpoint.id(),
                sequence: store
                    .history
                    .devices
                    .mine
                    .as_ref()
                    .map_or(1, |r| r.sequence + 1)
                    .max(now()),
                desktop: ticket.as_ref().map(|t| t.address.clone()),
                signature: String::new(),
            }
        };
        route.signature = URL_SAFE_NO_PAD.encode(
            self.inner
                .endpoint
                .secret_key()
                .sign(&route.payload()?)
                .to_bytes(),
        );
        if let Some(t) = ticket {
            let (_, receipt) = self
                .inner
                .connect_request(
                    t.address,
                    Request::Enroll {
                        token: t.token,
                        phone: self.inner.own_address(),
                        route: route.clone(),
                    },
                )
                .await?;
            ensure!(
                matches!(receipt, Receipt::Saved),
                "Scan a fresh desktop code"
            );
        }
        let mut store = self.inner.store.lock().unwrap();
        let mut next = store.history.clone();
        ensure!(
            next.devices
                .mine
                .as_ref()
                .is_none_or(|r| r.sequence < route.sequence),
            "Device changed, try again"
        );
        next.devices.mine = Some(route);
        next.devices.login_watermark = next.devices.login_watermark.max(login_time());
        store.save(next)?;
        self.inner.device_changed.notify_one();
        Ok(())
    }
}
impl Inner {
    pub(super) fn local_id(&self) -> EndpointId {
        self.owner
            .get()
            .copied()
            .unwrap_or_else(|| self.endpoint.id())
    }
    pub(super) fn enroll(
        &self,
        store: &mut Store,
        peer: EndpointId,
        token: String,
        phone: EndpointAddr,
        route: Route,
    ) -> Result<Receipt> {
        ensure!(
            peer == phone.id
                && peer == route.owner
                && route.device() == Some(self.endpoint.id())
                && self.owner.get().is_none(),
            "Wrong device"
        );
        let mut slot = self.ticket.lock().unwrap();
        let (expected, t) = slot.as_ref().context("No pending link")?;
        ensure!(
            t.elapsed() < Duration::from_secs(120)
                && bool::from(expected.as_bytes().ct_eq(token.as_bytes())),
            "Expired code"
        );
        route.verify()?;
        let mut next = store.history.clone();
        next.devices.parent = Some(phone);
        next.devices.mine = Some(route);
        store.save(next)?;
        self.owner
            .set(peer)
            .map_err(|_| anyhow::anyhow!("Already linked"))?;
        *slot = None;
        self.device_changed.notify_one();
        Ok(Receipt::Saved)
    }
    pub(super) fn register_device(
        &self,
        store: &mut Store,
        peer: EndpointId,
        route: Route,
    ) -> Result<Receipt> {
        let owner = route.owner;
        ensure!(
            peer == owner || route.device() == Some(peer),
            "Wrong sender"
        );
        ensure!(
            store.history.contacts.contains_key(&owner)
                || store.history.group_peers().any(|id| id == owner),
            "Unknown owner"
        );
        ensure!(!store.history.blocked.contains_key(&owner), "Blocked");
        if let Some(old) = store.history.devices.peers.get(&owner) {
            ensure!(old.sequence <= route.sequence, "Revoked");
            if old.sequence == route.sequence {
                ensure!(
                    old.signature == route.signature,
                    "Conflicting authorization"
                );
                return Ok(Receipt::Saved);
            }
        }
        route.verify()?;
        let mut next = store.history.clone();
        next.devices.peers.insert(owner, route);
        store.save(next)?;
        self.queued.notify_one();
        Ok(Receipt::Saved)
    }
    pub(super) fn allowed(r: &Request) -> bool {
        matches!(
            r,
            Request::Call { .. }
                | Request::CallMedia { .. }
                | Request::GetProfile { .. }
                | Request::Profile { .. }
                | Request::Text { .. }
                | Request::GroupText { .. }
                | Request::Fetch { .. }
                | Request::GroupFetch { .. }
                | Request::Activity { .. }
                | Request::MessageUpdate { .. }
        )
    }
    pub(super) fn wrap_device(&self, r: Request) -> Result<Request> {
        if let Some(&owner) = self.owner.get()
            && Self::allowed(&r)
        {
            ensure!(
                !self.store.lock().unwrap().history.devices.revoked,
                "Desktop disconnected"
            );
            return Ok(Request::DeviceMessage {
                owner,
                body: serde_json::to_string(&r)?,
            });
        }
        Ok(r)
    }
    pub(super) fn unwrap_device(
        &self,
        remote: EndpointId,
        r: Request,
    ) -> Result<(EndpointId, Request)> {
        if let Request::DeviceMessage { owner, body } = r {
            let store = self.store.lock().unwrap();
            ensure!(
                !store.history.blocked.contains_key(&remote)
                    && store
                        .history
                        .devices
                        .peers
                        .get(&owner)
                        .and_then(Route::device)
                        == Some(remote),
                "Unlinked desktop"
            );
            let inner = serde_json::from_str(&body)?;
            ensure!(Self::allowed(&inner), "Unsupported device request");
            Ok((owner, inner))
        } else {
            Ok((remote, r))
        }
    }
    pub(super) fn secondary(&self, id: EndpointId) -> Option<EndpointAddr> {
        self.store
            .lock()
            .unwrap()
            .history
            .devices
            .peers
            .get(&id)?
            .desktop
            .clone()
    }
    pub(super) fn remember_call(&self, peer: EndpointId, call: &str, remote: EndpointId) {
        if !is_hex_id(call) {
            return;
        }
        let mut routes = self.call_devices.lock().unwrap();
        if routes.len() >= 128 {
            routes.pop_first();
        }
        routes.insert((peer, call.into()), remote);
    }
    fn call_destination(&self, primary: &EndpointAddr, r: &Request) -> Option<EndpointAddr> {
        let (Request::Call { call, .. } | Request::CallMedia { call, .. }) = r else {
            return None;
        };
        let id = *self
            .call_devices
            .lock()
            .unwrap()
            .get(&(primary.id, call.clone()))?;
        if id == primary.id {
            Some(primary.clone())
        } else {
            self.secondary(primary.id).filter(|a| a.id == id)
        }
    }
    // Leave the other delivery running after the first receipt. In particular,
    // a fast PC must not cancel the phone's delayed sealed-inbox fallback.
    // Only fan out file metadata when a durable hosted copy already exists.
    pub(super) async fn send_alert(self: &Arc<Self>, address: EndpointAddr, r: Request) -> Result<Receipt> {
        let fan_out = match &r {
            Request::Call { signal: CallSignal::Invite { .. } | CallSignal::Leave, .. } =>
                self.call_destination(&address, &r).is_none(),
            Request::Text { .. } | Request::GroupText { .. } => r.direct_file().is_none()
                && self.store.lock().unwrap().history.routes.contains_key(&address.id),
            _ => false,
        };
        if !fan_out {
            return self.send_devices(address, r).await;
        }
        let Some(other) = self.secondary(address.id) else {
            return self.primary(address, r).await;
        };
        let copy = serde_json::from_slice(&serde_json::to_vec(&r)?)?;
        let (tx, mut rx) = mpsc::channel(2);
        for (addr, request, primary) in [(address, r, true), (other, copy, false)] {
            let inner = self.clone();
            let tx = tx.clone();
            tokio::spawn(async move {
                let result = if primary {
                    inner.primary(addr, request).await
                } else {
                    inner.connect_request(addr, request).await.map(|(_, receipt)| receipt)
                };
                let _ = tx.send(result).await;
            });
        }
        drop(tx);
        let first = rx.recv().await.context("Call interrupted")?;
        if matches!(first, Ok(Receipt::Saved)) { return first; }
        rx.recv().await.unwrap_or(first)
    }

    pub(super) fn end_other_ring(self: &Arc<Self>, peer: EndpointId, remote: EndpointId, leave: Request) {
        let Some(pc) = self.secondary(peer) else { return };
        let phone = self.store.lock().unwrap().history.contacts.get(&peer).map(|c| c.address.clone());
        let inner = self.clone();
        tokio::spawn(async move {
            if remote == peer {
                let _ = inner.connect_request(pc, leave).await;
            } else if let Some(phone) = phone {
                let _ = inner.primary(phone, leave).await;
            }
        });
    }

    pub(super) async fn send_devices(&self, address: EndpointAddr, r: Request) -> Result<Receipt> {
        if let Some(dest) = self.call_destination(&address, &r) {
            return self
                .connect_request(dest, r)
                .await
                .map(|(_, receipt)| receipt);
        }
        let Some(other) = self.secondary(address.id).filter(|_| Self::allowed(&r)) else {
            return self.primary(address, r).await;
        };
        let copy = serde_json::from_slice(&serde_json::to_vec(&r)?)?;
        let one = self.primary(address, r);
        let two = async { self.connect_request(other, copy).await.map(|(_, r)| r) };
        tokio::pin!(one, two);
        tokio::select! {
            a=&mut one=>if matches!(a,Ok(Receipt::Saved | Receipt::Profile(_))){a}else{two.await},
            b=&mut two=>if matches!(b,Ok(Receipt::Saved | Receipt::Profile(_))){b}else{one.await}
        }
    }
    pub(super) async fn primary(&self, address: EndpointAddr, r: Request) -> Result<Receipt> {
        if r.direct_file().is_some() {
            self.connect_request(address, r).await.map(|(_, r)| r)
        } else {
            self.deliver_request(address, r).await
        }
    }
    pub(super) async fn fetch_device(
        &self,
        address: EndpointAddr,
        r: Request,
    ) -> Result<(Connection, Receipt)> {
        if let Some(dest) = self.call_destination(&address, &r) {
            return self.connect_request(dest, r).await;
        }
        let Some(other) = self.secondary(address.id) else {
            return self.connect_request(address, r).await;
        };
        let copy = serde_json::from_slice(&serde_json::to_vec(&r)?)?;
        let one = self.connect_request(address, r);
        let two = self.connect_request(other, copy);
        tokio::pin!(one, two);
        tokio::select! {
            a=&mut one=>if matches!(a,Ok((_,Receipt::FileReady | Receipt::MediaReady))){a}else{two.await},
            b=&mut two=>if matches!(b,Ok((_,Receipt::FileReady | Receipt::MediaReady))){b}else{one.await}
        }
    }
}

// Whitelist replicated fields. Transport credentials, mailbox private keys,
// local paths, delivery queues and invitations never migrate to another device.
#[derive(Serialize, Deserialize)]
struct Replica {
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    peer_routes: Vec<Route>,
    #[serde(default, skip_serializing_if="Option::is_none")]
    discoverable: Option<bool>,
    #[serde(default)]
    calls: Vec<media::CallRecord>,
    #[serde(default)]
    settings: Option<(ChatPrivacy, BTreeMap<String, InboxState>, bool)>,
    #[serde(default)]
    authorized_route: Option<Route>,
    #[serde(default)]
    primary_address: Option<EndpointAddr>,
    #[cfg(any(unix, windows))]
    #[serde(default)]
    pub(super) permit: Option<migration::account::parcels::Permit>,
    contacts: BTreeMap<EndpointId, Contact>,
    groups: BTreeMap<String, Group>,
    notes: Vec<Message>,
    profile: UserProfile,
    blocked: BTreeMap<EndpointId, String>,
}
// A cursor belongs to one acknowledged generation. If either app
// restarts, or a list was rewritten, send that history again for deduplication.
#[derive(Default)]
pub(super) struct Cursor {
    generation: u64,
    route_versions: BTreeMap<EndpointId, u64>,
    marks: BTreeMap<(String, String), [u8; 32]>,
    tails: BTreeMap<String, (usize, String, [u8; 32])>,
}
impl Cursor {
    fn trim<T>(
        &mut self,
        previous: &Cursor,
        key: String,
        items: &mut Vec<T>,
        id: impl Fn(&T) -> String,
        meta: [u8; 32],
        marks: impl Fn(&T) -> &MessageMarks,
    ) -> Result<()> {
        let len = items.len();
        self.tails.insert(
            key.clone(),
            (len, items.last().map(&id).unwrap_or_default(), meta),
        );
        let skip = previous.tails.get(&key).map_or(0, |(count, last, _)| {
            if *count <= len && (*count == 0 || id(&items[count - 1]) == *last) {
                *count
            } else {
                0
            }
        });
        let mut updates = BTreeSet::new();
        for (index, item) in items.iter().enumerate() {
            let version = marks(item);
            if version.is_empty() {
                continue;
            }
            let k = (key.clone(), id(item));
            let digest = Sha256::digest(serde_json::to_vec(version)?).into();
            if index < skip && previous.marks.get(&k) != Some(&digest) {
                updates.insert(index);
            }
            self.marks.insert(k, digest);
        }
        let mut index = 0;
        items.retain(|_| {
            let keep = index >= skip || updates.contains(&index);
            index += 1;
            keep
        });
        Ok(())
    }
}
impl Replica {
    fn encode(
        store: &mut Store,
        seen: u64,
        primary_address: Option<EndpointAddr>,
    ) -> Result<Vec<u8>> {
        let mut cursor = Cursor {
            generation: store.generation,
            ..Default::default()
        };
        let empty = Cursor::default();
        let prior = if seen != 0 && store.cursor.generation == seen {
            &store.cursor
        } else {
            &empty
        };
        let h = &store.history;
        let mut groups = h.groups.clone();
        for (id, g) in &mut groups {
            g.invitations.clear();
            g.removals.clear();
            let meta = Sha256::digest(serde_json::to_vec(&(&g.roster, g.removed))?).into();
            cursor.trim(
                prior,
                id.clone(),
                &mut g.messages,
                |m| format!("{}-{}", m.author, m.id),
                meta,
                |m| &m.marks,
            )?;
            for m in &mut g.messages {
                m.pending.clear();
            }
        }
        groups
            .retain(|id, g| !g.messages.is_empty() || prior.tails.get(id) != cursor.tails.get(id));
        let mut contacts = h.contacts.clone();
        for (id, c) in &mut contacts {
            let meta =
                Sha256::digest(serde_json::to_vec(&(&c.address, &c.label, &c.profile, &c.verified_handle))?).into();
            cursor.trim(
                prior,
                id.to_string(),
                &mut c.messages,
                |m| format!("{}-{}", m.outgoing, m.id),
                meta,
                |m| &m.marks,
            )?;
        }
        contacts.retain(|id, c| {
            !c.messages.is_empty()
                || prior.tails.get(&id.to_string()) != cursor.tails.get(&id.to_string())
        });
        let mut notes = h.self_messages.clone();
        cursor.trim(
            prior,
            "notes".into(),
            &mut notes,
            |m| m.id.clone(),
            [0; 32],
            |m| &m.marks,
        )?;
        let mut peer_routes = Vec::new();
        if h.devices.parent.is_none() {
            for (&owner, route) in &h.devices.peers {
                if h.contacts.contains_key(&owner) && !h.blocked.contains_key(&owner) {
                    cursor.route_versions.insert(owner, route.sequence);
                    if prior.route_versions.get(&owner) != Some(&route.sequence) {
                        peer_routes.push(route.clone());
                    }
                }
            }
        }
        let replica = Self {
            peer_routes,
            discoverable: h.devices.parent.is_none().then_some(h.discoverable),
            calls: h.calls.clone(),
            settings: (seen == 0 && h.devices.parent.is_none())
                .then(|| (h.privacy, h.inbox.clone(), h.self_muted)),
            authorized_route: h
                .devices
                .parent
                .is_none()
                .then(|| h.devices.mine.clone())
                .flatten(),
            primary_address,
            #[cfg(any(unix, windows))]
            permit: if h.devices.parent.is_none() {
                h.devices.permit.clone()
            } else {
                None
            },
            contacts,
            groups,
            notes,
            profile: h.profile.clone(),
            blocked: h.blocked.clone(),
        };
        let data = serde_json::to_vec(&replica)?;
        store.cursor = cursor;
        Ok(data)
    }
    fn merge(&mut self, h: &mut History, from_phone: bool, local_id: EndpointId, alerts: &mut Vec<NoticeEvent>) -> Result<bool> {
        let live = !from_phone || h.devices.ready;
        let recent = now().saturating_sub(300);
        let mut changed = false;
        if from_phone && let Some(visible) = self.discoverable && h.discoverable != visible {
            h.discoverable = visible;
            changed = true;
        }
        if !self.calls.is_empty() {
            let mut calls = h.calls.clone();
            for item in self.calls.drain(..).take(100) {
                if let Some(local) = calls
                    .iter_mut()
                    .find(|c| c.id == item.id && c.target == item.target)
                {
                    local.answered |= item.answered;
                    local.declined = !local.answered && (local.declined || item.declined);
                } else {
                    calls.push(item);
                }
            }
            calls.sort_by_key(|c| (std::cmp::Reverse(c.time), c.id.clone()));
            calls.truncate(100);
            if calls != h.calls {
                h.calls = calls;
                changed = true;
            }
        }
        #[cfg(any(unix, windows))]
        if from_phone && h.devices.permit != self.permit {
            h.devices.permit = self.permit.clone();
            changed = true;
        }
        if self.profile.revision > h.profile.revision
            || (from_phone
                && self.profile.revision == h.profile.revision
                && self.profile != h.profile)
        {
            let mut profile = self.profile.clone();
            profile.name = checked_label(&profile.name)?.unwrap_or_default();
            profile.bio = checked_bio(&profile.bio)?;
            profile.handle = checked_handle(&profile.handle)?;
            profile.avatar = checked_avatar(profile.avatar)?;
            h.profile = profile;
            changed = true;
        }
        if from_phone && h.blocked != self.blocked {
            h.blocked = self.blocked.clone();
            changed = true;
        }
        for (peer, remote) in &self.contacts {
            if remote.address.id != *peer || h.blocked.contains_key(peer) {
                continue;
            }
            if !from_phone && !h.contacts.contains_key(peer) && h.contacts.len()<MAX_CONTACTS
                && let Some(name)=remote.username.as_deref()
                && name.starts_with('@') && checked_handle(name).is_ok()
                && remote.messages.iter().any(|m|m.outgoing) {
                // The already authenticated companion started this conversation.
                // Never import arbitrary network addresses from a replica.
                update_contact(h,EndpointAddr::new(*peer),Some(name.to_owned()));
                h.contacts.get_mut(peer).unwrap().username=Some(name.to_owned());
                changed=true;
            }
            if from_phone && !h.contacts.contains_key(peer) {
                h.contacts.insert(
                    *peer,
                    Contact {
                        messages: vec![],
                        ..remote.clone()
                    },
                );
                changed = true;
            }
            let Some(c) = h.contacts.get_mut(peer) else {
                continue;
            };
            if c.verified_handle.is_none() && let Some(handle) = &remote.verified_handle
                && handle.starts_with('@') && checked_handle(handle).is_ok() {
                c.remember_handle(handle);
                changed = true;
            }
            let label = if remote.generated_label() {
                c.verified_handle.as_ref().unwrap_or(&remote.label)
            } else {&remote.label};
            if from_phone && (c.address != remote.address || &c.label != label) {
                c.address = remote.address.clone();
                c.label = label.clone();
                changed = true;
            }
            if let Some(profile) = &remote.profile
                && c.profile.as_ref().is_none_or(|p| p.revision < profile.revision)
            {
                c.profile = Some(profile.clone().validated()?);
                changed = true;
            }
            let start = c.messages.len();
            changed |= append(&mut c.messages, &remote.messages)?;
            let incoming: Vec<_> = c
                .messages
                .iter()
                .enumerate()
                .skip(start)
                .filter(|(_, m)| !m.outgoing)
                .map(|(i, _)| i)
                .collect();
            changed |= start != c.messages.len();
            let target = peer.to_string();
            let mut latest = None;
            for i in incoming {
                if h.record_incoming(&target, i) && live {
                    let msg = &h.contacts[peer].messages[i];
                    if msg.time >= recent && !msg.marks.content.deleted {
                        latest = Some(if msg.attachment.is_some() { Notice::Attachment } else { Notice::Message });
                    }
                }
            }
            if let Some(kind) = latest {
                alerts.push(NoticeEvent { kind, target, video: false });
            }
        }
        // A linked sender also needs the recipient's signed device address
        // to keep their desktop ringing when their phone is asleep.
        if from_phone {
            for route in self.peer_routes.drain(..) {
                if !h.contacts.contains_key(&route.owner) || h.blocked.contains_key(&route.owner)
                    || h.devices.peers.get(&route.owner).is_some_and(|old| old.sequence >= route.sequence) {
                    continue;
                }
                route.verify()?;
                route.remember(&mut h.devices);
                changed = true;
            }
        }
        let start = h.self_messages.len();
        changed |= append(&mut h.self_messages, &self.notes)?;
        changed |= start != h.self_messages.len();
        for (id, remote) in &self.groups {
            if id != &remote.roster.id || !is_hex_id(id) {
                continue;
            }
            if from_phone && !h.groups.contains_key(id) {
                h.groups.insert(
                    id.clone(),
                    Group {
                        messages: vec![],
                        ..remote.clone()
                    },
                );
                changed = true;
            }
            let Some(g) = h.groups.get_mut(id) else {
                continue;
            };
            if from_phone
                && remote.roster.revision >= g.roster.revision
                && (g.roster != remote.roster || g.removed != remote.removed)
            {
                g.roster = remote.roster.clone();
                g.removed = remote.removed;
                changed = true;
            }
            let start = g.messages.len();
            let mut seen: BTreeMap<_, _> = g
                .messages
                .iter()
                .enumerate()
                .map(|(i, m)| ((m.author, m.id.clone()), i))
                .collect();
            for m in &remote.messages {
                let key = (m.author, m.id.clone());
                if let Some(&i) = seen.get(&key) {
                    let local = &mut g.messages[i];
                    let (updated, replace) = local.marks.sync_from(&m.marks);
                    if replace {
                        local.text = m.text.clone();
                        local.attachment = m.attachment.clone();
                        local.reply_to = m.reply_to.clone();
                    }
                    changed |= updated;
                    continue;
                }
                seen.insert(key, g.messages.len());
                ensure!(is_hex_id(&m.id), "Bad message id");
                let mut copy = m.clone();
                copy.pending.clear();
                g.messages.push(copy);
                changed = true;
            }
            if live && !g.removed {
                let mut latest = None;
                let end = g.messages.len();
                for i in start..end {
                    let msg = &h.groups[id].messages[i];
                    if msg.author == local_id || h.blocked.contains_key(&msg.author) || msg.marks.content.deleted {
                        continue;
                    }
                    let kind = if msg.attachment.is_some() { Notice::Attachment } else { Notice::Message };
                    let fresh = msg.time >= recent;
                    if h.record_incoming(id, i) && fresh { latest = Some(kind); }
                }
                if let Some(kind) = latest {
                    alerts.push(NoticeEvent { kind, target: id.clone(), video: false });
                }
            }
        }
        if from_phone
            && !h.devices.ready
            && let Some((privacy, inbox, muted)) = self.settings.take()
        {
            h.privacy = privacy;
            h.inbox = inbox;
            h.self_muted = muted;
            changed = true;
        }
        Ok(changed)
    }
}
fn append(local: &mut Vec<Message>, remote: &[Message]) -> Result<bool> {
    let mut changed = false;
    let mut seen: BTreeMap<_, _> = local
        .iter()
        .enumerate()
        .map(|(i, m)| ((m.outgoing, m.id.clone()), i))
        .collect();
    for m in remote {
        let key = (m.outgoing, m.id.clone());
        if let Some(&i) = seen.get(&key) {
            let old = &mut local[i];
            let (updated, replace) = old.marks.sync_from(&m.marks);
            if replace {
                old.text = m.text.clone();
                old.attachment = m.attachment.clone();
                old.reply_to = m.reply_to.clone();
            }
            changed |= updated;
            continue;
        }
        seen.insert(key, local.len());
        changed = true;
        ensure!(is_hex_id(&m.id), "Bad message id");
        let mut copy = m.clone();
        // The originating device keeps responsibility for its own outbox.
        if copy.outgoing {
            copy.delivered = true;
            copy.relay_status = None;
        }
        local.push(copy);
    }
    Ok(changed)
}
impl Inner {
    fn merge_replica(&self, remote: EndpointId, data: &[u8], from_phone: bool) -> Result<()> {
        let mut replica: Replica = serde_json::from_slice(data)?;
        let mut store = self.store.lock().unwrap();
        let d = &store.history.devices;
        ensure!(
            if from_phone {
                d.parent.as_ref().is_some_and(|p| p.id == remote)
            } else {
                d.parent.is_none() && d.mine.as_ref().and_then(Route::device) == Some(remote)
            },
            "Unlinked"
        );
        let mut next = store.history.clone();
        if from_phone && next.devices.sign_in.is_some() {
            let route = replica
                .authorized_route
                .take()
                .context("Update the primary device")?;
            ensure!(
                route.owner == remote && route.device() == Some(self.endpoint.id()),
                "Wrong device approval"
            );
            route.verify()?;
            let address = replica
                .primary_address
                .take()
                .context("Missing primary address")?;
            next.devices.parent = Some(self.peer_address(remote, address)?);
            next.devices.mine = Some(route);
            next.devices.sign_in = None;
            self.device_changed.notify_one();
        }
        let mut alerts = Vec::new();
        let changed = replica.merge(&mut next, from_phone, self.local_id(), &mut alerts)?;
        if changed || (from_phone && !next.devices.ready) {
            if from_phone {
                next.devices.ready = true;
            }
            store.save(next)?;
            for alert in alerts { let _ = self.notices.try_send(alert); }
            self.privacy.send_replace(store.history.privacy);
            self.queued.notify_one();
        }
        Ok(())
    }
    pub(super) async fn sync_device(
        &self,
        remote: EndpointId,
        seen: u64,
        upload: bool,
        c: Connection,
        mut send: SendStream,
    ) -> Result<()> {
        let response = {
            let mut store = self.store.lock().unwrap();
            let d = &store.history.devices;
            if d.parent.is_none() && d.mine.as_ref().and_then(Route::device) == Some(remote) {
                Some((
                    store.generation,
                    if seen != store.generation {
                        Replica::encode(&mut store, seen, Some(self.own_address()))?
                    } else {
                        vec![]
                    },
                ))
            } else {
                None
            }
        };
        let Some((generation, data)) = response else {
            send.write_all(b"unlinked").await?;
            send.finish()?;
            timeout(IO_TIMEOUT, send.stopped()).await??;
            return Ok(());
        };
        timeout(CONTROL_TIMEOUT, async {
            send.write_all(&generation.to_le_bytes()).await?;
            send.write_all(&data).await?;
            send.finish()?;
            if upload {
                let (mut ack, mut rx) = c.accept_bi().await?;
                let bytes = rx.read_to_end(MAX_SYNC_FRAME).await?;
                self.merge_replica(remote, &bytes, false)?;
                ack.write_all(b"ok").await?;
                ack.finish()?;
                ack.stopped().await?;
            } else {
                send.stopped().await?;
            }
            Ok::<_, anyhow::Error>(())
        })
        .await?
    }
    async fn pull(&self, parent: EndpointAddr, seen: &mut u64, sent: &mut u64) -> Result<()> {
        let proof = self.store.lock().unwrap().history.devices.sign_in.clone();
        if let Some(proof) = proof {
            self.sign_in(parent.clone(), proof).await?;
        }
        let (generation, upload) = {
            let store = self.store.lock().unwrap();
            (
                store.generation,
                store.history.devices.ready && store.generation != *sent,
            )
        };
        let peer = parent.id;
        let c = self
            .endpoint
            .connect(self.peer_address(peer, parent)?, PROTOCOL)
            .await?;
        ensure!(hybrid_key_exchange(&c), "Unsupported transport");
        let (mut tx, mut rx) = c.open_bi().await?;
        tx.write_all(&serde_json::to_vec(&Request::DeviceSync {
            seen: *seen,
            upload,
        })?)
        .await?;
        tx.finish()?;
        let bytes = rx.read_to_end(MAX_SYNC_FRAME + 8).await?;
        if bytes == b"unlinked" {
            let mut store = self.store.lock().unwrap();
            if store.history.devices.ready {
                let mut next = store.history.clone();
                next.devices.revoked = true;
                #[cfg(any(unix, windows))]
                {
                    next.devices.permit = None;
                }
                next.devices.mine = None;
                store.save(next)?;
            }
            bail!("Device not authorized")
        }
        let (header, data) = bytes.split_at_checked(8).context("Incomplete sync")?;
        let next = u64::from_le_bytes(header.try_into()?);
        if !data.is_empty() {
            self.merge_replica(peer, data, true)?;
        }
        *seen = next;
        if upload {
            let bytes = Replica::encode(&mut self.store.lock().unwrap(), *sent, None)?;
            let (mut tx, mut rx) = c.open_bi().await?;
            tx.write_all(&bytes).await?;
            tx.finish()?;
            ensure!(rx.read_to_end(2).await? == b"ok", "Sync incomplete");
            *sent = generation;
        }
        Ok(())
    }
    pub(super) async fn devices(self: Arc<Self>) {
        let mut seen = 0;
        let mut sent = 0;
        let mut failures = 0u32;
        let mut announced = BTreeMap::new();
        let mut active = JoinSet::new();
        let mut pending = HashSet::new();
        let slots = Arc::new(Semaphore::new(8));
        loop {
            while let Some(Ok((id, version, ok))) = active.try_join_next() {
                pending.remove(&id);
                if ok {
                    announced.insert(id, version);
                }
            }
            let (parent, route, peers) = {
                let store = self.store.lock().unwrap();
                let h = &store.history;
                if h.devices.revoked {
                    return;
                }
                let mut peers = BTreeMap::new();
                if h.devices.mine.is_some() {
                    for g in h.groups.values().filter(|g| !g.removed) {
                        for (id, m) in &g.roster.members {
                            peers.insert(*id, m.address.clone());
                        }
                    }
                    for (id, c) in &h.contacts {
                        peers.insert(*id, c.address.clone());
                    }
                    peers.retain(|id, _| *id != self.local_id() && !h.blocked.contains_key(id));
                }
                (h.devices.parent.clone(), h.devices.mine.clone(), peers)
            };
            if let Some(route) = route {
                for (id, addr) in peers {
                    if announced.get(&id) == Some(&route.sequence) || !pending.insert(id) {
                        continue;
                    }
                    let inner = self.clone();
                    let route = route.clone();
                    let slots = slots.clone();
                    active.spawn(async move {
                        let _permit = slots.acquire().await.unwrap();
                        let version = route.sequence;
                        let result = inner
                            .connect_request(addr, Request::DeviceRoute { route })
                            .await;
                        (id, version, matches!(result, Ok((_, Receipt::Saved))))
                    });
                }
            }
            let mut delay = Duration::from_secs(15);
            if let Some(parent) = parent {
                delay = Duration::from_secs(4);
                if matches!(
                    timeout(CONTROL_TIMEOUT, self.pull(parent, &mut seen, &mut sent)).await,
                    Ok(Ok(()))
                ) {
                    failures = 0;
                } else {
                    failures = (failures + 1).min(3);
                    delay = Duration::from_secs(2 << failures);
                }
                if sent == 0 && seen != 0 {
                    delay = Duration::from_millis(150);
                }
            }
            tokio::select! {_=self.device_changed.notified()=>{},_=tokio::time::sleep(delay)=>{}}
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    async fn wait_for(f: impl Fn() -> bool) -> Result<()> {
        timeout(Duration::from_secs(24), async {
            while !f() {
                tokio::time::sleep(Duration::from_millis(100)).await;
            }
        })
        .await
        .context("device condition timed out")
    }
    #[cfg(any(unix, windows))]
    #[tokio::test]
    async fn signed_login_syncs_without_qr_and_cannot_replay_after_disconnect() -> Result<()> {
        let tmp = tempfile::tempdir()?;
        let owner = SecretKey::generate();
        let key = SecretKey::generate();
        let phone = Chat::open(tmp.path().join("phone"), owner.clone()).await?;
        let pc_dir = tmp.path().join("pc");
        prepare_login(&pc_dir, &owner, &key)?;
        let proof = {
            let mut store = Store::open(&pc_dir, &key)?;
            let mut history = store.history.clone();
            history.devices.parent = Some(phone.inner.own_address());
            store.save(history)?;
            store.history.devices.sign_in.clone().unwrap()
        };
        assert!(
            proof
                .verify(owner.public(), SecretKey::generate().public())
                .is_err()
        );
        phone.enqueue(owner.public(), random_hex::<16>()?, "from phone".into())?;
        let pc = Chat::open(pc_dir.clone(), key.clone()).await?;
        wait_for(|| pc.device_status() == "connected").await?;
        assert_eq!(pc.snapshot()?.device_id, owner.public());
        assert_eq!(
            pc.conversation(owner.public(), None)?.messages[0].text,
            "from phone"
        );
        pc.enqueue(owner.public(), random_hex::<16>()?, "from PC".into())?;
        wait_for(|| phone.conversation(owner.public(), None).unwrap().total == 2).await?;
        pc.close().await;
        let pc = Chat::open(pc_dir, key.clone()).await?;
        assert_eq!(pc.device_status(), "connected");
        phone.link_device(None).await?;
        assert!(matches!(
            phone.inner.accept(
                key.public(),
                Request::AccountEnroll {
                    proof,
                    device: pc.inner.own_address()
                }
            )?,
            Receipt::LoginRevoked
        ));
        pc.close().await;
        phone.close().await;
        Ok(())
    }

    #[tokio::test]
    async fn locked_phone_receives_from_linked_sender_even_when_pc_answers_first() -> Result<()> {
        let tmp = tempfile::tempdir()?;
        let phone_key = SecretKey::generate();
        let owner = phone_key.public();
        let mut phone = Chat::open(tmp.path().join("phone"), phone_key.clone()).await?;
        let inbox = Mailbox::start(tmp.path().join("inbox"), &random_bytes::<32>()?,
            ChatNetwork { direct_only: true, ..Default::default() }).await?;
        phone.attach_mailbox(inbox.clone())?;
        let pc = Chat::open(tmp.path().join("pc"), SecretKey::generate()).await?;
        let sender = Chat::open(tmp.path().join("sender"), SecretKey::generate()).await?;
        let laptop = Chat::open(tmp.path().join("laptop"), SecretKey::generate()).await?;
        let peer = phone.pair(&sender.snapshot()?.invite, "Sender").await?;
        phone.link_device(Some(pc.desktop_code()?["link"].as_str().unwrap())).await?;
        sender.link_device(Some(laptop.desktop_code()?["link"].as_str().unwrap())).await?;
        wait_for(|| laptop.device_status() == "connected" && pc.device_status() == "connected"
            && laptop.inner.secondary(owner).is_some()
            && laptop.inner.store.lock().unwrap().history.routes.contains_key(&owner)).await.context("signed desktop and receiver routes")?;
        inbox.lock();
        phone.close().await;
        sender.close().await;
        laptop.enqueue_message(owner, random_hex::<16>()?, "Locked".into(), None, None)?;
        wait_for(|| pc.conversation(peer, None).unwrap().total == 1).await.context("desktop copy")?;
        wait_for(|| inbox.take_notice()).await.context("sealed phone copy")?;
        let call = random_hex::<16>()?;
        laptop.signal_call(owner, &call, None, 0, CallSignal::Invite { video: true }).await?;
        wait_for(|| inbox.poll("")["call"] == call).await?;
        let mut phone = Chat::open(tmp.path().join("phone"), phone_key).await?;
        phone.attach_mailbox(inbox.clone())?;
        assert_eq!(phone.conversation(peer, None)?.total, 1);
        assert_eq!(phone.call_events(false)?["from"], peer.to_string());
        phone.signal_call(peer, &call, None, 0, CallSignal::Join).await?;
        wait_for(|| pc.call_events(false).unwrap().is_null()).await?;
        phone.close().await;
        pc.close().await;
        laptop.close().await;
        inbox.close().await;
        Ok(())
    }

    #[tokio::test]
    async fn alerts_keep_last_six_unread_in_order() -> Result<()> {
        let tmp = tempfile::tempdir()?;
        let phone = Chat::open(tmp.path().join("phone"), SecretKey::generate()).await?;
        let bob = Chat::open(tmp.path().join("bob"), SecretKey::generate()).await?;
        let peer = phone.pair(&bob.snapshot()?.invite, "Bob").await?;
        for i in 1..=8 {
            phone.inner.accept(peer, Request::Text {
                id: random_hex::<16>()?, text: i.to_string(), sender_handle: None,
                attachment: None, reply_to: None, content: Default::default(),
            })?;
        }
        let event = phone.notices.next_event().await.unwrap();
        assert_eq!(phone.notices.preview(&event), Some(("Bob".into(), "3\n4\n5\n6\n7\n8".into())));
        phone.close().await;
        bob.close().await;
        Ok(())
    }

    #[tokio::test]
    async fn linked_alerts_for_messages_and_calls() -> Result<()> {
        let tmp = tempfile::tempdir()?;
        let phone = Chat::open(tmp.path().join("phone"), SecretKey::generate()).await?;
        let owner = phone.inner.local_id();
        let pc = Chat::open(tmp.path().join("pc"), SecretKey::generate()).await?;
        let bob = Chat::open(tmp.path().join("bob"), SecretKey::generate()).await?;
        let peer = phone.pair(&bob.snapshot()?.invite, "Bob").await?;
        let qr = pc.desktop_code()?;
        phone.link_device(Some(qr["link"].as_str().unwrap())).await?;
        wait_for(|| pc.device_status() == "connected" && bob.inner.secondary(owner).is_some()).await?;
        // Force a primary-only delivery. Its live replica should notify the PC once.
        let msg = || Request::Text {
            id: "b".repeat(32), text: "Hello".into(), sender_handle: None,
            attachment: None, reply_to: None, content: Default::default(),
        };
        phone.inner.accept(peer, msg())?;
        for chat in [&phone, &pc] {
            let event = timeout(Duration::from_secs(15), chat.notices.next_event()).await?.unwrap();
            assert_eq!(event.kind, Notice::Message);
            assert_eq!(chat.notices.preview(&event), Some(("Bob".into(), "Hello".into())));
            assert_eq!(event.target, peer.to_string());
        }
        pc.inner.accept(peer, msg())?;
        let call = random_hex::<16>()?;
        bob.signal_call(owner, &call, None, 0, CallSignal::Invite { video: true }).await?;
        for chat in [&phone, &pc] {
            let event = timeout(Duration::from_secs(10), chat.notices.next_event()).await?.unwrap();
            assert_eq!(event.kind, Notice::Call);
            assert_eq!(event.target, peer.to_string());
            assert!(event.video);
        }
        pc.signal_call(peer, &call, None, 0, CallSignal::Join).await?;
        wait_for(|| phone.call_events(false).unwrap().is_null()).await?;
        phone.close().await;
        let call = random_hex::<16>()?;
        bob.signal_call(owner, &call, None, 0, CallSignal::Invite { video: false }).await?;
        let event = timeout(Duration::from_secs(10), pc.notices.next_event()).await?.unwrap();
        assert_eq!(event.kind, Notice::Call);
        assert!(!event.video);
        pc.close().await;
        bob.close().await;
        Ok(())
    }

    #[tokio::test]
    async fn persistent_device_receives_and_sends_files_without_phone() -> Result<()> {
        let tmp = tempfile::tempdir()?;
        let key = SecretKey::generate();
        let owner = key.public();
        let pc_key = SecretKey::generate();
        let pc_id = pc_key.public();
        let phone = Chat::open(tmp.path().join("phone"), key.clone()).await?;
        let pc = Chat::open(tmp.path().join("pc"), pc_key.clone()).await?;
        let bob = Chat::open(tmp.path().join("bob"), SecretKey::generate()).await?;
        let peer = phone.pair(&bob.snapshot()?.invite, "Bob").await?;
        let qr = pc.desktop_code()?;
        phone
            .link_device(Some(qr["link"].as_str().unwrap()))
            .await?;
        wait_for(|| pc.device_status() == "connected" && bob.inner.secondary(owner).is_some())
            .await
            .context("registration")?;
        assert_eq!(pc.snapshot()?.device_id, owner);
        assert!(
            bob.inner
                .unwrap_device(
                    SecretKey::generate().public(),
                    Request::DeviceMessage {
                        owner,
                        body: "{}".into()
                    }
                )
                .is_err()
        );
        phone.close().await;
        pc.close().await;
        let pc = Chat::open(tmp.path().join("pc"), pc_key).await?;
        assert_eq!(pc.device_status(), "connected");
        assert_eq!(pc.inner.endpoint.id(), pc_id);
        bob.enqueue_message(owner, "a".repeat(32), "phone offline".into(), None, None)?;
        wait_for(|| !pc.conversation(peer, None).unwrap().messages.is_empty())
            .await
            .context("incoming")?;
        let call = "e".repeat(32);
        pc.signal_call(peer, &call, None, 0, CallSignal::Invite { video: true })
            .await?;
        assert_eq!(bob.call_events(true)?[0]["from"], owner.to_string());
        bob.signal_call(owner, &call, None, 0, CallSignal::Join)
            .await?;
        assert_eq!(pc.call_events(true)?[0]["signal"]["kind"], "join");
        pc.apply(Action::SetProfile {
            name: "New profile".into(),
            bio: "From desktop".into(),
            handle: "newprofile".into(),
            avatar: None,
        })
        .await?;
        let input = tmp.path().join("input");
        let bytes = vec![71u8; 130000];
        fs::write(&input, &bytes)?;
        for name in ["photo.jpg", "video.mp4", "document.pdf"] {
            let id = pc
                .attach(peer, name, tokio::fs::File::open(&input).await?)
                .await?;
            wait_for(|| {
                bob.conversation(owner, None)
                    .unwrap()
                    .messages
                    .iter()
                    .any(|m| m.id == id)
            })
            .await
            .context("offer")?;
            let out = tmp.path().join(name);
            bob.save_attachment(owner, &id, &out).await?;
            assert_eq!(fs::read(out)?, bytes);
        }
        let missing = pc
            .attach(peer, "missing.txt", tokio::fs::File::open(&input).await?)
            .await?;
        wait_for(|| {
            pc.conversation(peer, None)
                .unwrap()
                .messages
                .iter()
                .any(|m| m.id == missing && m.delivered)
        })
        .await?;
        fs::remove_file(pc.inner.file_path(peer, &missing, true))?;
        let phone = Chat::open(tmp.path().join("phone"), key).await?;
        wait_for(|| phone.conversation(peer, None).unwrap().messages.len() == 5)
            .await
            .context("sync")?;
        let messages = pc.conversation(peer, None)?.messages;
        let files: Vec<_> = messages
            .iter()
            .filter(|m| m.attachment.is_some() && m.id != missing)
            .collect();
        assert_eq!(files.len(), 3);
        // Simulate an offer with no cached bytes at the head of the batch.
        // Older files must still sync on the same connection.
        for message in files {
            let path = phone.inner.file_path(peer, &message.id, true);
            wait_for(|| path.is_file())
                .await
                .context("outgoing file sync")?;
            let mut opened = Opened::open(path, phone.inner.file_key.clone()).await?;
            let mut content = vec![];
            tokio::io::AsyncReadExt::read_to_end(&mut opened.reader, &mut content).await?;
            assert_eq!(content, bytes);
        }
        assert_eq!(phone.snapshot()?.profile.name, "New profile");
        let incoming = bob
            .attach(owner, "incoming.txt", tokio::fs::File::open(&input).await?)
            .await?;
        wait_for(|| {
            phone
                .conversation(peer, None)
                .unwrap()
                .messages
                .iter()
                .any(|m| m.id == incoming)
        })
        .await?;
        phone.download(peer, &incoming).await?;
        wait_for(|| pc.inner.file_path(peer, &incoming, false).is_file())
            .await
            .context("incoming file sync")?;
        phone.link_device(None).await?;
        wait_for(|| bob.inner.secondary(owner).is_none())
            .await
            .context("revoke")?;
        phone.close().await;
        pc.close().await;
        bob.close().await;
        Ok(())
    }
}
