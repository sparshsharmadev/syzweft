// Locked delivery uses a distinct transport identity. An unlocked, authenticated
// session advertises its address and PQ recipient key to existing peers only.
// Only the encrypted history has the age private key. The receiver never loads it.
use super::*;
use base64::{Engine, engine::general_purpose::STANDARD};
use std::sync::Weak;

#[derive(Clone, Serialize, Deserialize)]
#[serde(transparent)]
pub(super) struct PrivateKey(String);

impl Drop for PrivateKey {
    fn drop(&mut self) {
        zeroize::Zeroize::zeroize(&mut self.0);
    }
}

const DOMAIN: &[u8] = b"syzweft locked delivery v1\0";
const MAX_PACKET: usize = 65536;
const MAX_PENDING: usize = 512;

#[derive(Clone, Serialize, Deserialize, PartialEq)]
pub(super) struct Route {
    address: EndpointAddr,
    recipient: String,
}

#[derive(Serialize, Deserialize)]
struct Packet {
    // Authenticated public routing hints. No names, body, filenames or SDP.
    sender: EndpointId,
    target: EndpointId,
    mailbox: EndpointId,
    created: u64,
    group: Option<String>,
    kind: Kind,
    body: String,
}

#[derive(Serialize, Deserialize, PartialEq, Eq)]
enum Kind {
    Message,
    Ring(String, bool),
    End(String),
}

fn hints(req: &Request) -> Option<(Option<String>, Kind)> {
    Some(match req {
        Request::Text { .. } => (None, Kind::Message),
        Request::GroupText { group, .. } => (Some(group.clone()), Kind::Message),
        Request::Call {
            call,
            group,
            signal: CallSignal::Invite { video },
            ..
        } => (group.clone(), Kind::Ring(call.clone(), *video)),
        Request::Call {
            call,
            group,
            signal: CallSignal::Leave,
            ..
        } => (group.clone(), Kind::End(call.clone())),
        _ => return None,
    })
}

fn signed(packet: &Packet, key: &SecretKey) -> Result<Vec<u8>> {
    let mut bytes = DOMAIN.to_vec();
    bytes.extend(serde_json::to_vec(packet)?);
    let signature = key.sign(&bytes);
    bytes.extend(signature.to_bytes());
    ensure!(bytes.len() <= MAX_PACKET, "mailbox packet too large");
    Ok(bytes)
}

fn verify(bytes: &[u8], mailbox: EndpointId) -> Result<Packet> {
    ensure!(
        bytes.starts_with(DOMAIN) && bytes.len() > DOMAIN.len() + 64 && bytes.len() <= MAX_PACKET,
        "bad packet"
    );
    let (payload, sig) = bytes.split_at(bytes.len() - 64);
    let packet: Packet = serde_json::from_slice(&payload[DOMAIN.len()..])?;
    ensure!(packet.mailbox == mailbox, "incorrect mailbox");
    packet
        .sender
        .verify(payload, &iroh::Signature::from_bytes(sig.try_into()?))?;
    Ok(packet)
}

impl Inner {
    pub(super) fn register_route(
        &self,
        store: &mut Store,
        peer: EndpointId,
        mut route: Route,
    ) -> Result<Receipt> {
        ensure!(store.history.contacts.contains_key(&peer), "not paired");
        ensure!(
            route.address.id != peer && route.address.id != self.endpoint.id(),
            "invalid mailbox"
        );
        route.address = self.peer_address(route.address.id, route.address)?;
        route
            .recipient
            .parse::<age::pq::Recipient>()
            .map_err(anyhow::Error::msg)?;
        if store.history.routes.get(&peer) != Some(&route) {
            let mut next = store.history.clone();
            next.routes.insert(peer, route);
            store.save(next)?;
        }
        Ok(Receipt::Saved)
    }

    // Only race the fallback for eligible traffic. Neither an absent nor an
    // unreachable mailbox can turn a failed direct delivery into a success.
    pub(super) async fn deliver_request(
        &self,
        address: EndpointAddr,
        request: Request,
    ) -> Result<Receipt> {
        let peer = address.id;
        let route = hints(&request).and_then(|h| {
            self.store
                .lock()
                .unwrap()
                .history
                .routes
                .get(&peer)
                .cloned()
                .map(|r| (r, h))
        });
        let Some((route, (group, kind))) = route else {
            return self.connect_request(address, request).await.map(|(_, r)| r);
        };
        let plain = Zeroizing::new(serde_json::to_vec(&request)?);
        let direct = self.connect_request(address, request);
        let fallback = async {
            tokio::time::sleep(Duration::from_millis(450)).await;
            let addr = self.peer_address(route.address.id, route.address)?;
            let socket = self.endpoint.connect(addr.clone(), PROTOCOL).await?;
            ensure!(
                hybrid_key_exchange(&socket),
                "mailbox needs hybrid key exchange"
            );
            let recipient = route
                .recipient
                .parse::<age::pq::Recipient>()
                .map_err(anyhow::Error::msg)?;
            let packet = Packet {
                sender: self.endpoint.id(),
                target: peer,
                mailbox: addr.id,
                created: now(),
                group,
                kind,
                body: STANDARD.encode(age::encrypt(&recipient, &plain)?),
            };
            let wire = signed(&packet, self.endpoint.secret_key())?;
            let (mut send, mut recv) = socket.open_bi().await?;
            send.write_all(&wire).await?;
            send.finish()?;
            ensure!(recv.read_to_end(1).await? == [1], "delivery refused");
            Ok::<_, anyhow::Error>(Receipt::Saved)
        };
        let backup = timeout(Duration::from_secs(8), fallback);
        tokio::pin!(direct, backup);
        tokio::select! {
            primary=&mut direct => match primary {
                Ok((_,receipt))=>Ok(receipt),
                Err(error)=>backup.await.unwrap_or_else(|_|Err(error))
            },
            secondary=&mut backup=>match secondary {
                Ok(Ok(saved))=>Ok(saved),
                _=>direct.await.map(|(_,r)|r)
            }
        }
    }
}

#[derive(Serialize, Deserialize, Default, PartialEq)]
struct Access {
    owner: Option<EndpointId>,
    contacts: BTreeMap<EndpointId, bool>,
    groups: BTreeMap<String, (Vec<EndpointId>, bool)>,
    ports: (u16, u16),
}

struct Ring {
    sender: EndpointId,
    id: String,
    video: bool,
    created: u64,
    dismissed: bool,
}
struct State {
    access: Access,
    locked: bool,
    ring: Option<Ring>,
    unread: bool,
}

pub struct Mailbox {
    dir: PathBuf,
    endpoint: Endpoint,
    cipher: XChaCha20Poly1305,
    state: Mutex<State>,
    relay: Option<RelayUrl>,
    listener: Mutex<Option<JoinHandle<()>>>,
}

fn write_private(dir: &Path, name: &str, bytes: &[u8]) -> Result<()> {
    let mut f = NamedTempFile::new_in(dir)?;
    f.write_all(bytes)?;
    f.as_file().sync_all()?;
    f.persist(dir.join(name))?;
    #[cfg(unix)]
    File::open(dir)?.sync_all()?;
    Ok(())
}

impl Mailbox {
    pub async fn start(dir: PathBuf, seed: &[u8; 32], network: ChatNetwork) -> Result<Arc<Self>> {
        fs::create_dir_all(&dir)?;
        let relay = network.relay()?;
        let key = SecretKey::from_bytes(
            &Sha256::digest([b"syzweft receiver v1".as_slice(), seed].concat()).into(),
        );
        let cipher = XChaCha20Poly1305::new_from_slice(seed).unwrap();
        let access: Access = match fs::read(dir.join("policy")) {
            Ok(data) if data.len() >= 40 => {
                let plain = Zeroizing::new(
                    cipher
                        .decrypt(
                            &XNonce::from(<[u8; 24]>::try_from(&data[..24])?),
                            &data[24..],
                        )
                        .map_err(|_| anyhow::anyhow!("could not verify mailbox policy"))?,
                );
                serde_json::from_slice(&plain)?
            }
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => Access::default(),
            _ => bail!("invalid mailbox policy"),
        };
        let endpoint = bind(&key, access.ports, relay.as_ref(), false).await?;
        let this = Arc::new(Self {
            dir,
            endpoint,
            relay,
            cipher,
            state: Mutex::new(State {
                access,
                locked: true,
                ring: None,
                unread: false,
            }),
            listener: Mutex::default(),
        });
        // Sticky service restart: recover only public ring metadata from the
        // authenticated envelopes. The content key is still inside the vault.
        let mut pending = fs::read_dir(&this.dir)?
            .filter_map(Result::ok)
            .map(|e| e.path())
            .filter(|p| p.extension().is_some_and(|e| e == "pkt"))
            .collect::<Vec<_>>();
        pending.sort();
        for path in pending {
            if let Ok(packet) = this.read_packet(&path) {
                let mut state = this.state.lock().unwrap();
                if let Ok(muted) = Self::muted(&state, &packet) {
                    Self::notify(&mut state, packet, muted);
                }
            }
        }
        let weak = Arc::downgrade(&this);
        let endpoint = this.endpoint.clone();
        *this.listener.lock().unwrap() = Some(tokio::spawn(async move {
            let mut tasks = JoinSet::new();
            while let Some(incoming) = endpoint.accept().await {
                while tasks.try_join_next().is_some() {}
                if tasks.len() >= 12 {
                    continue;
                }
                let Some(receiver) = weak.upgrade() else {
                    break;
                };
                tasks.spawn(async move {
                    let _ = timeout(IO_TIMEOUT, receiver.handle(incoming)).await;
                });
            }
        }));
        Ok(this)
    }

    pub async fn close(&self) {
        if let Some(task) = self.listener.lock().unwrap().take() {
            task.abort();
        }
        self.endpoint.close().await;
    }

    pub async fn network_change(&self) {
        self.endpoint.network_change().await;
    }

    pub(super) fn sync_policy(&self, history: &History, local: EndpointId) {
        if self.update(history, local).is_err() {
            // A failed write must not leave removed contacts authorized.
            self.state.lock().unwrap().access = Access::default();
            let _ = fs::remove_file(self.dir.join("policy"));
        }
    }

    fn update(&self, history: &History, local: EndpointId) -> Result<()> {
        let mut access = Access {
            owner: Some(local),
            ..Default::default()
        };
        for addr in self.endpoint.bound_sockets() {
            if addr.is_ipv4() {
                access.ports.0 = addr.port()
            } else {
                access.ports.1 = addr.port()
            }
        }
        for id in history.contacts.keys() {
            if !history.blocked.contains_key(id) {
                access
                    .contacts
                    .insert(*id, history.inbox_state(&id.to_string()).muted);
            }
        }
        for group in history.groups.keys() {
            if let Ok((_, _, peers)) = history.call_members(group, local) {
                access
                    .groups
                    .insert(group.clone(), (peers, history.inbox_state(group).muted));
            }
        }
        let mut state = self.state.lock().unwrap();
        if access != state.access {
            let nonce = random_bytes::<24>()?;
            let mut data = nonce.to_vec();
            let plain = Zeroizing::new(serde_json::to_vec(&access)?);
            data.extend(
                self.cipher
                    .encrypt(&XNonce::from(nonce), plain.as_ref())
                    .map_err(|_| anyhow::anyhow!("secure mailbox policy"))?,
            );
            write_private(&self.dir, "policy", &data)?;
            state.access = access;
        }
        Ok(())
    }

    async fn handle(self: Arc<Self>, incoming: iroh::endpoint::Incoming) -> Result<()> {
        let conn = incoming.await?;
        ensure!(hybrid_key_exchange(&conn), "hybrid key exchange required");
        let peer = conn.remote_id();
        {
            let state = self.state.lock().unwrap();
            ensure!(
                state.locked && state.access.contacts.contains_key(&peer),
                "not accepting deliveries"
            );
        }
        let (mut send, mut recv) = conn.accept_bi().await?;
        let bytes = recv.read_to_end(MAX_PACKET).await?;
        tokio::task::spawn_blocking(move || self.store(peer, &bytes)).await??;
        send.write_all(&[1]).await?;
        send.finish()?;
        send.stopped().await?;
        Ok(())
    }

    fn store(&self, peer: EndpointId, bytes: &[u8]) -> Result<()> {
        let packet = verify(bytes, self.endpoint.id())?;
        ensure!(
            packet.sender == peer && now().abs_diff(packet.created) <= 120,
            "wrong sender or expired delivery"
        );
        let mut state = self.state.lock().unwrap();
        ensure!(
            state.locked && Some(packet.target) == state.access.owner,
            "inactive mailbox"
        );
        let muted = Self::muted(&state, &packet)?;
        let count = fs::read_dir(&self.dir)?
            .filter_map(Result::ok)
            .filter(|e| e.path().extension().is_some_and(|s| s == "pkt"))
            .count();
        ensure!(count < MAX_PENDING, "mailbox is full");
        // The outer policy and routing metadata are also encrypted at rest.
        let nonce = random_bytes::<24>()?;
        let mut data = nonce.to_vec();
        data.extend(
            self.cipher
                .encrypt(&XNonce::from(nonce), bytes)
                .map_err(|_| anyhow::anyhow!("protect envelope"))?,
        );
        write_private(
            &self.dir,
            &format!(
                "{:020}-{}.pkt",
                SystemTime::now().duration_since(UNIX_EPOCH)?.as_nanos(),
                random_hex::<8>()?
            ),
            &data,
        )?;
        Self::notify(&mut state, packet, muted);
        Ok(())
    }
    fn muted(state: &State, packet: &Packet) -> Result<bool> {
        let peer = packet.sender;
        ensure!(
            Some(packet.target) == state.access.owner,
            "incorrect recipient"
        );
        let mut muted = *state
            .access
            .contacts
            .get(&peer)
            .context("unpaired sender")?;
        if let Some(group) = &packet.group {
            let (members, silent) = state.access.groups.get(group).context("unknown group")?;
            ensure!(members.contains(&peer), "not a group member");
            muted = *silent;
        }
        Ok(muted)
    }
    fn notify(state: &mut State, packet: Packet, muted: bool) {
        let peer = packet.sender;
        match packet.kind {
            Kind::Message => state.unread |= !muted,
            Kind::Ring(id, video) if is_hex_id(&id) && packet.created.abs_diff(now()) < 45 => {
                state.ring = Some(Ring {
                    sender: peer,
                    id,
                    video,
                    created: packet.created,
                    dismissed: false,
                });
            }
            Kind::End(id)
                if state
                    .ring
                    .as_ref()
                    .is_some_and(|r| r.sender == peer && r.id == id) =>
            {
                state.ring = None
            }
            _ => {}
        }
    }

    pub fn poll(&self, dismiss: &str) -> serde_json::Value {
        let mut state = self.state.lock().unwrap();
        if !state.locked {
            return serde_json::Value::Null;
        }
        if let Some(r) = state.ring.as_mut() {
            if r.id == dismiss {
                r.dismissed = true;
            }
            if !r.dismissed && r.created + 45 > now() {
                return serde_json::json!({"locked":true,"call":r.id,"signal":{"video":r.video}});
            }
        }
        serde_json::json!({"locked":true})
    }

    pub fn take_notice(&self) -> bool {
        std::mem::take(&mut self.state.lock().unwrap().unread)
    }

    pub fn lock(&self) {
        self.state.lock().unwrap().locked = true;
    }

    fn read_packet(&self, path: &Path) -> Result<Packet> {
        let data = fs::read(path)?;
        ensure!(
            (40..=MAX_PACKET + 40).contains(&data.len()),
            "invalid envelope size"
        );
        let nonce = <[u8; 24]>::try_from(&data[..24])?;
        let bytes = Zeroizing::new(
            self.cipher
                .decrypt(&XNonce::from(nonce), &data[24..])
                .map_err(|_| anyhow::anyhow!("corrupt envelope"))?,
        );
        verify(&bytes, self.endpoint.id())
    }
    fn open_packet(&self, path: &Path, identity: &age::pq::Identity) -> Result<(Packet, Request)> {
        let packet = self.read_packet(path)?;
        let plain = Zeroizing::new(age::decrypt(identity, &STANDARD.decode(&packet.body)?)?);
        ensure!(plain.len() <= MAX_FRAME, "message too large");
        let request: Request = serde_json::from_slice(&plain)?;
        let (group, kind) = hints(&request).context("unsupported request")?;
        ensure!(
            kind == packet.kind && group == packet.group,
            "incorrect routing hints"
        );
        Ok((packet, request))
    }
}

impl Drop for Mailbox {
    fn drop(&mut self) {
        if let Some(listener) = self.listener.lock().unwrap().take() {
            listener.abort();
        }
    }
}

impl Chat {
    pub fn attach_mailbox(&mut self, receiver: Arc<Mailbox>) -> Result<()> {
        if self.announce.is_some() {
            return Ok(());
        }
        let local = self.inner.endpoint.id();
        let identity = {
            let mut store = self.inner.store.lock().unwrap();
            if store.history.mail_secret.is_none() {
                let mut next = store.history.clone();
                next.mail_secret = Some(PrivateKey(
                    age::pq::Identity::generate()
                        .to_string()
                        .expose_secret()
                        .to_string(),
                ));
                store.save(next)?;
            }
            receiver.update(&store.history, local)?;
            store.mailbox = Some((Arc::downgrade(&receiver), local));
            store
                .history
                .mail_secret
                .as_ref()
                .unwrap()
                .0
                .parse::<age::pq::Identity>()
                .map_err(anyhow::Error::msg)?
        };
        let active = {
            let mut state = receiver.state.lock().unwrap();
            state.locked = false;
            state.unread = false;
            state
                .ring
                .take()
                .filter(|r| !r.dismissed && r.created + 45 > now())
        };
        let mut paths = fs::read_dir(&receiver.dir)?
            .filter_map(Result::ok)
            .map(|e| e.path())
            .filter(|p| p.extension().is_some_and(|e| e == "pkt"))
            .collect::<Vec<_>>();
        paths.sort();
        for path in paths {
            let Ok((packet, request)) = receiver.open_packet(&path, &identity) else {
                continue;
            };
            if packet.target != local {
                continue;
            }
            let stale = matches!(&packet.kind,Kind::Ring(id,_) if !active.as_ref().is_some_and(|r|r.id==*id && r.sender==packet.sender));
            if stale {
                if let Request::Call {
                    call,
                    group,
                    revision,
                    signal,
                } = request
                {
                    let mut store = self.inner.store.lock().unwrap();
                    if let Ok((_, label)) = self.inner.call_address(
                        &store.history,
                        packet.sender,
                        group.as_deref(),
                        revision,
                    ) {
                        store.record_call(
                            group.unwrap_or_else(|| packet.sender.to_string()),
                            label,
                            &call,
                            &signal,
                            false,
                        )?;
                    }
                }
            } else if !matches!(
                self.inner.accept(packet.sender, request),
                Ok(Receipt::Saved)
            ) {
                continue;
            }
            fs::remove_file(path)?;
        }
        let public = identity.to_public().to_string();
        self.announce = Some(tokio::spawn(announce(
            Arc::downgrade(&self.inner),
            receiver,
            public,
        )));
        Ok(())
    }
}

async fn announce(inner: Weak<Inner>, mailbox: Arc<Mailbox>, recipient: String) {
    let mut known: BTreeMap<EndpointId, (EndpointAddr, Instant, bool)> = BTreeMap::new();
    let mut tasks: JoinSet<(EndpointId, EndpointAddr, bool)> = JoinSet::new();
    let mut pending = HashSet::new();
    loop {
        let Some(inner) = inner.upgrade() else { break };
        let mut address = mailbox.endpoint.addr();
        if let Some(relay) = &mailbox.relay {
            address = address.with_relay_url(relay.clone());
        }
        while let Some(Ok((peer, addr, success))) = tasks.try_join_next() {
            pending.remove(&peer);
            known.insert(peer, (addr, Instant::now(), success));
        }
        let contacts = {
            let store = inner.store.lock().unwrap();
            store
                .history
                .contacts
                .iter()
                .filter(|(id, _)| !store.history.blocked.contains_key(*id))
                .map(|(_, c)| c.address.clone())
                .collect::<Vec<_>>()
        };
        for addr in contacts {
            let peer = addr.id;
            if tasks.len() >= 4
                || pending.contains(&peer)
                || known.get(&peer).is_some_and(|(prev, at, ok)| {
                    *prev == address
                        && at.elapsed() < Duration::from_secs(if *ok { 180 } else { 15 })
                })
            {
                continue;
            }
            let route = Route {
                address: address.clone(),
                recipient: recipient.clone(),
            };
            pending.insert(peer);
            let source = inner.clone();
            tasks.spawn(async move {
                let reported = route.address.clone();
                let success = matches!(
                    source
                        .connect_request(addr, Request::Mailbox { route })
                        .await,
                    Ok((_, Receipt::Saved))
                );
                (peer, reported, success)
            });
        }
        drop(inner);
        tokio::time::sleep(Duration::from_secs(1)).await;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn locked_delivery_survives_cold_start_and_defers_decryption() -> Result<()> {
        let tmp = tempfile::tempdir()?;
        let dir = tmp.path().join("inbox");
        let vault = tmp.path().join("bob");
        let akey = SecretKey::generate();
        let bkey = SecretKey::generate();
        let network = ChatNetwork {
            direct_only: true,
            ..Default::default()
        };
        let seed = random_bytes::<32>()?;
        let a = Chat::open(tmp.path().join("alice"), akey.clone()).await?;
        let mut b = Chat::open(vault.clone(), bkey.clone()).await?;
        let r = Mailbox::start(dir.clone(), &seed, network.clone()).await?;
        b.attach_mailbox(r.clone())?;
        let id = a.pair(&b.snapshot()?.invite, "Bob").await?;
        timeout(Duration::from_secs(10), async {
            while !a
                .inner
                .store
                .lock()
                .unwrap()
                .history
                .routes
                .contains_key(&id)
            {
                tokio::time::sleep(Duration::from_millis(50)).await;
            }
        })
        .await
        .context("no registered route")?;
        b.close().await;
        r.lock();
        r.close().await;
        drop(r);
        assert!(
            Mailbox::start(dir.clone(), &[0; 32], network.clone())
                .await
                .is_err()
        );
        let r = Mailbox::start(dir.clone(), &seed, network.clone()).await?;
        let text = "sealed until Bob unlocks";
        a.enqueue(id, random_hex::<16>()?, text.into())?;
        timeout(Duration::from_secs(12), async {
            while !r.take_notice() {
                tokio::time::sleep(Duration::from_millis(50)).await;
            }
        })
        .await
        .context("message not queued")?;
        let call = random_hex::<16>()?;
        a.signal_call(id, &call, None, 0, CallSignal::Invite { video: true })
            .await?;
        assert_eq!(r.poll("")["call"], call);
        r.close().await;
        drop(r);
        let r = Mailbox::start(dir.clone(), &seed, network).await?;
        assert_eq!(r.poll("")["call"], call);
        for path in fs::read_dir(&dir)? {
            let path = path?.path();
            let bytes = fs::read(&path)?;
            assert!(!bytes.windows(text.len()).any(|b| b == text.as_bytes()));
            if path.extension().is_some_and(|e| e == "pkt") {
                let packet = r.read_packet(&path)?;
                assert!(
                    age::decrypt(
                        &age::pq::Identity::generate(),
                        &STANDARD.decode(&packet.body)?
                    )
                    .is_err()
                );
                let mut altered = signed(&packet, &akey)?;
                *altered.last_mut().unwrap() ^= 1;
                assert!(r.store(akey.public(), &altered).is_err());
                assert!(
                    r.store(SecretKey::generate().public(), &signed(&packet, &akey)?)
                        .is_err()
                );
            }
        }
        let mut b = Chat::open(vault, bkey).await?;
        b.attach_mailbox(r.clone())?;
        assert_eq!(b.conversation(akey.public(), None)?.messages[0].text, text);
        assert_eq!(b.call_events(false)?["call"], call);
        assert_eq!(fs::read_dir(dir)?.count(), 1);
        assert!(a.conversation(id, None)?.messages[0].delivered);
        b.close().await;
        a.close().await;
        r.close().await;
        Ok(())
    }
}
