// Ephemeral desktop sessions. The phone grants scoped, time-limited text access.
// A scanned QR pins an ephemeral desktop key. A random capability authorizes
// the initial handshake, then reconnects are pinned to that same phone key.
use super::*;
mod offline;
use crate::transport;
use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
pub(super) use offline::Grant;
use p256::elliptic_curve::subtle::ConstantTimeEq;
use serde_json::{Value, json};
const ALPN: &[u8] = b"syzweft/companion/1";
const PREFIX: &str = "syzweft://desktop/";
const TTL: Duration = Duration::from_secs(120);
const SESSION: Duration = Duration::from_secs(8 * 3600);
const RESPONSE: usize = 16 * 1024 * 1024;
#[derive(Serialize, Deserialize)]
struct Ticket {
    address: EndpointAddr,
    secret: [u8; 32],
}
fn decode(link: &str) -> Result<Ticket> {
    ensure!(link.len() < 4096, "Invalid desktop link");
    let data = URL_SAFE_NO_PAD.decode(
        link.strip_prefix(PREFIX)
            .context("Scan a desktop QR code")?,
    )?;
    Ok(serde_json::from_slice(&data)?)
}
pub(super) fn is_ticket(link: &str) -> bool {
    super::devices::is_ticket(link) || (link.starts_with(PREFIX) && decode(link).is_ok())
}
#[derive(Default)]
struct State {
    phone: Option<EndpointId>,
    connection: Option<Connection>,
    ended: bool,
}
pub struct Desktop {
    endpoint: Endpoint,
    relay: Option<RelayUrl>,
    cache: Mutex<offline::Cache>,
    sending: AsyncMutex<()>,
    state: Arc<Mutex<State>>,
    worker: JoinHandle<()>,
    started: Instant,
}
impl Drop for Desktop {
    fn drop(&mut self) {
        self.worker.abort();
        if let Some(c) = self.state.lock().unwrap().connection.take() {
            c.close(0u32.into(), b"unlinked");
        }
    }
}
impl Desktop {
    pub async fn start(network: ChatNetwork) -> Result<(Self, Value)> {
        let relay = network.relay()?;
        let ep = transport::bind(SecretKey::generate(), relay.as_ref(), ALPN).await?;
        let mut address = ep.addr();
        if let Some(r) = relay.clone() {
            address = address.with_relay_url(r);
        }
        let secret = random_bytes::<32>()?;
        let encoded = URL_SAFE_NO_PAD.encode(serde_json::to_vec(&Ticket { address, secret })?);
        let qr = invites::share_link(format!("{PREFIX}{encoded}"));
        ensure!(qr["qr"].is_object(), "Unable to display desktop QR");
        let state = Arc::new(Mutex::new(State::default()));
        let shared = state.clone();
        let started = Instant::now();
        let endpoint = ep.clone();
        let worker = tokio::spawn(async move {
            let _ = timeout(SESSION, async {
                while let Some(incoming) = ep.accept().await {
                    let _ = timeout(Duration::from_secs(5), async {
                        let c = incoming.await?;
                        ensure!(hybrid_key_exchange(&c), "Unsupported connection");
                        let (mut tx, mut rx) = c.accept_bi().await?;
                        let proof = rx.read_to_end(32).await?;
                        ensure!(
                            bool::from(secret.as_slice().ct_eq(&proof)),
                            "Invalid desktop ticket"
                        );
                        {
                            let mut s = shared.lock().unwrap();
                            if s.ended
                                || !s
                                    .phone
                                    .map_or(started.elapsed() < TTL, |p| p == c.remote_id())
                            {
                                c.close(1u32.into(), b"expired");
                                bail!("Expired link");
                            }
                            s.phone = Some(c.remote_id());
                            s.connection = Some(c.clone());
                        }
                        tx.write_all(b"ok").await?;
                        tx.finish()?;
                        let other = shared.clone();
                        tokio::spawn(async move {
                            let mut ack = None;
                            let ended = match c.accept_bi().await {
                                Ok((tx,mut rx)) => {
                                    ack=Some(tx);
                                    matches!(timeout(Duration::from_secs(2),rx.read_to_end(8)).await,Ok(Ok(bytes)) if bytes==b"unlink")
                                }
                                Err(iroh::endpoint::ConnectionError::ApplicationClosed(close)) =>
                                    close.reason.as_ref()==b"unlinked",
                                Err(_) => false,
                            };
                            {
                                let mut s=other.lock().unwrap();
                                if s.connection.as_ref().is_some_and(|live|live.stable_id()==c.stable_id()){
                                    s.connection=None;
                                    s.ended=ended;
                                }
                            }
                            if let Some(mut tx)=ack {
                                let _=tx.write_all(b"ok").await;
                                let _=tx.finish();
                            }
                        });
                        Ok::<_, anyhow::Error>(())
                    })
                    .await;
                }
            })
            .await;
            let mut s = shared.lock().unwrap();
            s.ended = true;
            s.connection = None;
        });
        Ok((
            Self {
                endpoint,
                relay,
                cache: Mutex::default(),
                sending: AsyncMutex::new(()),
                state,
                worker,
                started,
            },
            qr,
        ))
    }
    pub fn status(&self) -> &'static str {
        let s = self.state.lock().unwrap();
        if s.ended || (s.phone.is_none() && self.started.elapsed() >= TTL) {
            "expired"
        } else if s.connection.is_some() {
            "connected"
        } else if s.phone.is_some() {
            "reconnecting"
        } else {
            "waiting"
        }
    }
    async fn rpc(&self, request: &Value) -> Result<Value> {
        let conn = self
            .state
            .lock()
            .unwrap()
            .connection
            .clone()
            .context("Waiting for phone")?;
        let bytes = serde_json::to_vec(&request)?;
        ensure!(bytes.len() <= MAX_FRAME, "Message too large");
        let result = timeout(Duration::from_secs(3), async {
            let (mut tx, mut rx) = conn.open_bi().await?;
            tx.write_all(&bytes).await?;
            tx.finish()?;
            let reply: Value = serde_json::from_slice(&rx.read_to_end(RESPONSE).await?)?;
            Ok(reply)
        })
        .await;
        if result.is_err() {
            // A phone in airplane mode may leave QUIC looking connected.
            // Stop paying the timeout on every local refresh.
            conn.close(1u32.into(), b"outage");
        }
        result.context("Phone connection timed out")?
    }
}
pub struct Phone {
    worker: JoinHandle<()>,
    live: Arc<Mutex<Option<Connection>>>,
}
impl Drop for Phone {
    fn drop(&mut self) {
        self.worker.abort();
        if let Some(c) = self.live.lock().unwrap().take() {
            c.close(0u32.into(), b"unlinked");
        }
    }
}
async fn connect(ep: &Endpoint, ticket: &Ticket) -> Result<Connection> {
    let c = ep.connect(ticket.address.clone(), ALPN).await?;
    ensure!(hybrid_key_exchange(&c), "Unsupported connection");
    let (mut tx, mut rx) = c.open_bi().await?;
    tx.write_all(&ticket.secret).await?;
    tx.finish()?;
    ensure!(rx.read_to_end(2).await? == b"ok", "Scan a new desktop QR");
    Ok(c)
}
impl Phone {
    pub async fn disconnect(self) {
        // Acknowledge revocation before Android can suspend the process.
        let live = self.live.lock().unwrap().clone();
        if let Some(conn) = live {
            let _ = timeout(Duration::from_secs(1), async {
                let (mut tx, mut rx) = conn.open_bi().await?;
                tx.write_all(b"unlink").await?;
                tx.finish()?;
                rx.read_to_end(2).await?;
                Ok::<_, anyhow::Error>(())
            })
            .await;
        }
    }
    pub fn status(&self) -> &'static str {
        if self.worker.is_finished() {
            "offline"
        } else if self.live.lock().unwrap().is_some() {
            "connected"
        } else {
            "reconnecting"
        }
    }
    pub async fn approve<F, Fut>(link: &str, network: ChatNetwork, apply: F) -> Result<Self>
    where
        F: Fn(Action, Option<(EndpointId, u64)>) -> Fut + Send + Sync + 'static,
        Fut: std::future::Future<Output = Result<Value>> + Send,
    {
        let mut ticket = decode(link)?;
        let relay = network.relay()?;
        ticket.address.addrs.retain(|a| a.is_ip());
        if let Some(url) = &relay {
            ticket.address = ticket.address.with_relay_url(url.clone());
        }
        let ep = transport::bind(SecretKey::generate(), relay.as_ref(), ALPN).await?;
        let mut c = timeout(CONTROL_TIMEOUT, connect(&ep, &ticket))
            .await
            .context("Keep the desktop QR open and try again")??;
        let live = Arc::new(Mutex::new(Some(c.clone())));
        let state = live.clone();
        let worker = tokio::spawn(async move {
            let expires = now() + SESSION.as_secs();
            let session = async {
                loop {
                    let mut refresh = 0;
                    while let Ok((mut tx, mut rx)) = c.accept_bi().await {
                        let result = timeout(CONTROL_TIMEOUT, async {
                            let action: Action =
                                serde_json::from_slice(&rx.read_to_end(MAX_FRAME).await?)?;
                            let snapshot = matches!(action, Action::Snapshot);
                            ensure!(
                                matches!(
                                    action,
                                    Action::Snapshot
                                        | Action::Conversation { .. }
                                        | Action::GroupConversation { .. }
                                        | Action::SearchConversation { .. }
                                        | Action::GroupDetails { .. }
                                        | Action::Send { .. }
                                        | Action::SendGroup { .. }
                                        | Action::MarkRead { .. }
                                        | Action::Typing { .. }
                                ),
                                "Use your phone for this action"
                            );
                            let grant = (snapshot && now() >= refresh)
                                .then_some((ticket.address.id, expires));
                            let mut data = apply(action, grant).await?;
                            if grant.is_some() {
                                refresh = now() + 30;
                            }
                            if snapshot && let Some(o) = data.as_object_mut() {
                                o.remove("invite");
                                o.insert("companion".into(), json!(true));
                            }
                            Ok::<_, anyhow::Error>(data)
                        })
                        .await;
                        let reply = match result {
                            Ok(Ok(v)) => v,
                            Ok(Err(e)) => json!({"error": e.to_string()}),
                            Err(_) => break,
                        };
                        let Ok(bytes) = serde_json::to_vec(&reply) else {
                            break;
                        };
                        if !matches!(
                            timeout(CONTROL_TIMEOUT, tx.write_all(&bytes)).await,
                            Ok(Ok(()))
                        ) {
                            break;
                        }
                        let _ = tx.finish();
                    }
                    *state.lock().unwrap() = None;
                    if matches!(c.close_reason(), Some(iroh::endpoint::ConnectionError::ApplicationClosed(reason)) if reason.reason.as_ref()==b"unlinked")
                    {
                        break;
                    }
                    let reconnect = async {
                        let mut delay = 2;
                        loop {
                            tokio::time::sleep(Duration::from_secs(delay)).await;
                            delay = (delay * 2).min(30);
                            if let Ok(Ok(next)) =
                                timeout(CONTROL_TIMEOUT, connect(&ep, &ticket)).await
                            {
                                return next;
                            }
                        }
                    };
                    c = reconnect.await;
                    *state.lock().unwrap() = Some(c.clone());
                }
            };
            let _ = timeout(SESSION, session).await;
            if let Some(c) = state.lock().unwrap().take() {
                c.close(0u32.into(), b"unlinked");
            }
        });
        Ok(Self { worker, live })
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    #[tokio::test]
    async fn companion_authorization_reconnect_and_lock() -> Result<()> {
        let net = ChatNetwork {
            direct_only: true,
            ..Default::default()
        };
        let (desktop, qr) = Desktop::start(net.clone()).await?;
        let link = qr["link"].as_str().unwrap();
        let code = &qr["qr"];
        let w = code["width"].as_u64().unwrap() as usize;
        let size = (w + 8) * 5;
        let mut img = vec![255; size * size];
        for (n, m) in code["modules"].as_str().unwrap().bytes().enumerate() {
            if m == b'1' {
                for y in 0..5 {
                    for x in 0..5 {
                        img[((n / w + 4) * 5 + y) * size + (n % w + 4) * 5 + x] = 0;
                    }
                }
            }
        }
        assert_eq!(invites::scan(size, size, &img).as_deref(), Some(link));
        let dir = tempfile::tempdir()?;
        let key = SecretKey::generate();
        let id = key.public();
        let chat = Arc::new(Chat::open(dir.path().to_owned(), key).await?);
        let phone = Phone::approve(link, net.clone(), move |a, grant| {
            let c = chat.clone();
            async move { c.companion_apply(a, grant).await }
        })
        .await?;
        let snapshot = desktop.call(json!({"action":"snapshot"})).await?;
        assert!(snapshot.get("invite").is_none());
        assert_eq!(snapshot["device_id"], json!(id));
        assert!(
            desktop
                .call(json!({"action":"share_invite"}))
                .await
                .is_err()
        );
        assert!(
            Phone::approve(link, net, |_, _| async { Ok(Value::Null) })
                .await
                .is_err()
        );
        desktop
            .call(json!({"action":"send","peer":id,"id":"a".repeat(32),"text":"companion test"}))
            .await?;
        desktop
            .state
            .lock()
            .unwrap()
            .connection
            .as_ref()
            .unwrap()
            .close(1u32.into(), b"outage");
        tokio::time::sleep(Duration::from_secs(3)).await;
        let page = desktop
            .call(json!({"action":"conversation","peer":id}))
            .await?;
        assert_eq!(page["messages"][0]["text"], "companion test");
        phone.disconnect().await;
        assert_eq!(desktop.status(), "expired");
        tokio::time::sleep(Duration::from_millis(300)).await;
        assert!(desktop.call(json!({"action":"snapshot"})).await.is_err());
        Ok(())
    }
}
