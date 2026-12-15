use super::*;
use async_trait::async_trait;
use std::{
    any::Any,
    net::SocketAddrV4,
    sync::{
        Weak,
        atomic::{AtomicUsize, Ordering},
    },
};
use tokio::{io::AsyncReadExt, net::UdpSocket};
use tokio_util::sync::CancellationToken;
use turn::{
    auth::StaticAuthHandler,
    relay::RelayAddressGenerator,
    server::{
        Server,
        config::{ConnConfig, ServerConfig},
    },
};
use webrtc_util::{Conn, Error as SocketError};

const MAX_PACKET: usize = 1600;
const MAX_ALLOCATIONS: usize = 32;
const FRAME_AGE: Duration = Duration::from_millis(600);
type TurnResult<T> = std::result::Result<T, turn::Error>;

#[derive(Clone, Serialize)]
pub(super) struct LocalIceServer {
    urls: String,
    username: String,
    credential: String,
}

pub(super) struct CallRelay {
    fabric: Arc<Fabric>,
    server: Server,
    ice: LocalIceServer,
}

struct Fabric {
    call: String,
    group: Option<String>,
    revision: u64,
    local_ip: Ipv4Addr,
    peers: BTreeMap<EndpointId, Peer>,
    addresses: BTreeMap<Ipv4Addr, EndpointId>,
    ports: Mutex<BTreeMap<u16, mpsc::Sender<Incoming>>>,
    next_port: AtomicUsize,
    cancel: CancellationToken,
}

struct Peer {
    ip: Ipv4Addr,
    out: mpsc::Sender<Packet>,
}

struct Incoming {
    address: SocketAddr,
    bytes: Vec<u8>,
}

struct Packet {
    from: u16,
    to: u16,
    bytes: Vec<u8>,
    created: Instant,
}

struct VirtualAllocator(Arc<Fabric>);

struct VirtualSocket {
    fabric: Arc<Fabric>,
    address: SocketAddrV4,
    receive: AsyncMutex<mpsc::Receiver<Incoming>>,
    cancel: CancellationToken,
}

impl Chat {
    pub(super) async fn start_call_relay(
        &self,
        target: &str,
        call: &str,
    ) -> Result<LocalIceServer> {
        ensure!(is_hex_id(call), "invalid call ID");
        let room = self.call_room(target)?;
        let mut current = self.inner.call_relay.lock().await;
        if let Some(existing) = current.as_ref() {
            ensure!(
                existing
                    .fabric
                    .matches(call, room.group.as_deref(), room.revision)
                    && existing
                        .fabric
                        .peers
                        .keys()
                        .copied()
                        .eq(room.peers.iter().copied()),
                "another call already owns the media relay"
            );
            return Ok(existing.ice.clone());
        }
        let relay = CallRelay::start(
            Arc::downgrade(&self.inner),
            call.to_owned(),
            room.group,
            room.revision,
            room.local,
            room.peers,
        )
        .await?;
        let ice = relay.ice.clone();
        *current = Some(Arc::new(relay));
        Ok(ice)
    }

    pub(super) async fn stop_call_relay(&self, call: Option<&str>) {
        let relay = {
            let mut current = self.inner.call_relay.lock().await;
            if current
                .as_ref()
                .is_some_and(|relay| call.is_none_or(|id| relay.fabric.call == id))
            {
                current.take()
            } else {
                None
            }
        };
        if let Some(relay) = relay {
            relay.close().await;
        }
    }
}

impl Inner {
    pub(super) async fn media_tunnel(
        &self,
        peer: EndpointId,
        call: &str,
        group: Option<&str>,
        revision: u64,
    ) -> Option<Arc<CallRelay>> {
        let relay = self.call_relay.lock().await.as_ref()?.clone();
        if !relay.fabric.matches(call, group, revision) || !relay.fabric.peers.contains_key(&peer) {
            return None;
        }
        self.call_address(&self.store.lock().unwrap().history, peer, group, revision)
            .ok()?;
        Some(relay)
    }
}

impl CallRelay {
    async fn start(
        inner: Weak<Inner>,
        call: String,
        group: Option<String>,
        revision: u64,
        local: EndpointId,
        members: Vec<EndpointId>,
    ) -> Result<Self> {
        let mut ordered = members;
        ordered.push(local);
        ordered.sort_unstable();
        let mut local_ip = Ipv4Addr::UNSPECIFIED;
        let mut peers = BTreeMap::new();
        let mut addresses = BTreeMap::new();
        let mut workers = Vec::new();
        for (index, id) in ordered.into_iter().enumerate() {
            let ip = Ipv4Addr::new(198, 18, 0, index as u8 + 1);
            if id == local {
                local_ip = ip;
            } else {
                let (out, receive) = mpsc::channel(48);
                peers.insert(id, Peer { ip, out });
                addresses.insert(ip, id);
                workers.push((id, receive));
            }
        }
        let fabric = Arc::new(Fabric {
            call,
            group,
            revision,
            local_ip,
            peers,
            addresses,
            ports: Mutex::new(BTreeMap::new()),
            next_port: AtomicUsize::new(49152),
            cancel: CancellationToken::new(),
        });
        let socket = UdpSocket::bind((Ipv4Addr::LOCALHOST, 0)).await?;
        let port = socket.local_addr()?.port();
        let username = random_hex::<16>()?;
        let credential = random_hex::<24>()?;
        let server = Server::new(ServerConfig {
            conn_configs: vec![ConnConfig {
                conn: Arc::new(socket),
                relay_addr_generator: Box::new(VirtualAllocator(Arc::clone(&fabric))),
            }],
            realm: "syzweft-call".to_owned(),
            auth_handler: Arc::new(StaticAuthHandler::new(BTreeMap::from([(
                username.clone(),
                credential.clone(),
            )]))?),
            channel_bind_timeout: Duration::from_secs(600),
            alloc_close_notify: None,
        })
        .await?;
        for (peer, packets) in workers {
            let fabric = Arc::clone(&fabric);
            let inner = inner.clone();
            tokio::spawn(async move {
                let _ = fabric.send_packets(inner, peer, packets).await;
            });
        }
        Ok(Self {
            fabric,
            server,
            ice: LocalIceServer {
                urls: format!("turn:127.0.0.1:{port}?transport=udp"),
                username,
                credential,
            },
        })
    }

    async fn close(&self) {
        self.fabric.cancel.cancel();
        let _ = timeout(IO_TIMEOUT, self.server.close()).await;
    }

    pub(super) async fn receive_packets(
        &self,
        peer: EndpointId,
        connection: &Connection,
    ) -> Result<()> {
        let src_ip = self
            .fabric
            .peers
            .get(&peer)
            .context("unknown call peer")?
            .ip;
        let read = async {
            let mut stream = timeout(IO_TIMEOUT, connection.accept_uni()).await??;
            loop {
                let from = stream.read_u16().await?;
                let to = stream.read_u16().await?;
                let length = usize::from(stream.read_u16().await?);
                ensure!(
                    from >= 49152 && to >= 49152 && (1..=MAX_PACKET).contains(&length),
                    "invalid media packet"
                );
                let mut bytes = vec![0; length];
                AsyncReadExt::read_exact(&mut stream, &mut bytes).await?;
                if let Some(tx) = self.fabric.ports.lock().unwrap().get(&to) {
                    let _ = tx.try_send(Incoming {
                        address: SocketAddr::V4(SocketAddrV4::new(src_ip, from)),
                        bytes,
                    });
                }
            }
            #[allow(unreachable_code)]
            Ok::<(), anyhow::Error>(())
        };
        tokio::select! {
            result = read => result,
            _ = self.fabric.cancel.cancelled() => Ok(()),
        }
    }
}

impl Drop for CallRelay {
    fn drop(&mut self) {
        self.fabric.cancel.cancel();
    }
}

impl Fabric {
    fn matches(&self, call: &str, group: Option<&str>, revision: u64) -> bool {
        self.call == call && self.group.as_deref() == group && self.revision == revision
    }

    async fn send_packets(
        &self,
        inner: Weak<Inner>,
        peer: EndpointId,
        mut queue: mpsc::Receiver<Packet>,
    ) -> Result<()> {
        let send = async {
            let mut link = None;
            while let Some(packet) = queue.recv().await {
                if link.is_none() {
                    let Some(inner) = inner.upgrade() else {
                        break;
                    };
                    match self.connect(&inner, peer).await {
                        Ok(transport) => link = Some(transport),
                        Err(_) => {
                            tokio::time::sleep(Duration::from_millis(200)).await;
                            continue;
                        }
                    }
                }
                if packet.created.elapsed() > FRAME_AGE {
                    continue;
                }
                let (_, stream) = link.as_mut().unwrap();
                let mut encoded = Vec::with_capacity(6 + packet.bytes.len());
                encoded.extend_from_slice(&packet.from.to_be_bytes());
                encoded.extend_from_slice(&packet.to.to_be_bytes());
                encoded.extend_from_slice(&(packet.bytes.len() as u16).to_be_bytes());
                encoded.extend_from_slice(&packet.bytes);
                if !matches!(
                    timeout(Duration::from_secs(2), stream.write_all(&encoded)).await,
                    Ok(Ok(()))
                ) {
                    if let Some((connection, _)) = link.take() {
                        connection.close(0u32.into(), b"restart media tunnel");
                    }
                }
            }
            Ok(())
        };
        tokio::select! {
            result = send => result,
            _ = self.cancel.cancelled() => Ok(()),
        }
    }

    async fn connect(
        &self,
        inner: &Inner,
        peer: EndpointId,
    ) -> Result<(Connection, iroh::endpoint::SendStream)> {
        let address = {
            let store = inner.store.lock().unwrap();
            inner
                .call_address(&store.history, peer, self.group.as_deref(), self.revision)?
                .0
        };
        let (connection, receipt) = inner
            .connect_request(
                address,
                Request::CallMedia {
                    call: self.call.clone(),
                    group: self.group.clone(),
                    revision: self.revision,
                },
            )
            .await?;
        ensure!(
            matches!(receipt, Receipt::MediaReady),
            "peer's call relay is not ready"
        );
        let stream = connection.open_uni().await?;
        Ok((connection, stream))
    }
}

#[async_trait]
impl RelayAddressGenerator for VirtualAllocator {
    fn validate(&self) -> TurnResult<()> {
        Ok(())
    }

    fn supports_family(&self, use_ipv4: bool) -> bool {
        use_ipv4
    }

    async fn allocate_conn(
        &self,
        use_ipv4: bool,
        requested_port: u16,
    ) -> TurnResult<(Arc<dyn Conn + Send + Sync>, SocketAddr)> {
        if !use_ipv4 || requested_port != 0 || self.0.cancel.is_cancelled() {
            return Err(turn::Error::Other(
                "call relay allocation is unavailable".into(),
            ));
        }
        let mut ports = self.0.ports.lock().unwrap();
        if ports.len() >= MAX_ALLOCATIONS {
            return Err(turn::Error::Other(
                "call relay allocation limit reached".into(),
            ));
        }
        let port = u16::try_from(self.0.next_port.fetch_add(1, Ordering::Relaxed))
            .map_err(|_| turn::Error::Other("call relay ports exhausted".into()))?;
        let (tx, rx) = mpsc::channel(48);
        ports.insert(port, tx);
        let address = SocketAddrV4::new(self.0.local_ip, port);
        let socket = VirtualSocket {
            fabric: Arc::clone(&self.0),
            address,
            receive: AsyncMutex::new(rx),
            cancel: self.0.cancel.child_token(),
        };
        Ok((Arc::new(socket), SocketAddr::V4(address)))
    }
}

#[async_trait]
impl Conn for VirtualSocket {
    async fn connect(&self, _: SocketAddr) -> webrtc_util::Result<()> {
        Err(SocketError::Other(
            "call relay sockets are connectionless".to_owned(),
        ))
    }

    async fn recv(&self, buf: &mut [u8]) -> webrtc_util::Result<usize> {
        self.recv_from(buf).await.map(|(length, _)| length)
    }

    async fn recv_from(&self, buf: &mut [u8]) -> webrtc_util::Result<(usize, SocketAddr)> {
        let mut receiver = self.receive.lock().await;
        let packet = tokio::select! {
            _ = self.cancel.cancelled() => None,
            packet = receiver.recv() => packet,
        }
        .ok_or_else(|| SocketError::Other("call relay socket closed".into()))?;
        if packet.bytes.len() > buf.len() {
            return Err(SocketError::Other(
                "media packet exceeded receive buffer".into(),
            ));
        }
        buf[..packet.bytes.len()].copy_from_slice(&packet.bytes);
        Ok((packet.bytes.len(), packet.address))
    }

    async fn send(&self, _: &[u8]) -> webrtc_util::Result<usize> {
        Err(SocketError::Other("call relay needs a destination".into()))
    }

    async fn send_to(&self, buf: &[u8], target: SocketAddr) -> webrtc_util::Result<usize> {
        // This does not proxy arbitrary UDP or connect to the requested IP.
        // Only virtual endpoints from the authenticated call roster are routed.
        if self.cancel.is_cancelled()
            || buf.is_empty()
            || buf.len() > MAX_PACKET
            || target.port() < 49152
        {
            return Ok(0);
        }
        if let SocketAddr::V4(target) = target {
            if let Some(peer) = self
                .fabric
                .addresses
                .get(target.ip())
                .and_then(|id| self.fabric.peers.get(id))
            {
                let _ = peer.out.try_send(Packet {
                    from: self.address.port(),
                    to: target.port(),
                    bytes: buf.to_vec(),
                    created: Instant::now(),
                });
            }
        }
        Ok(buf.len())
    }

    fn local_addr(&self) -> webrtc_util::Result<SocketAddr> {
        Ok(SocketAddr::V4(self.address))
    }
    fn remote_addr(&self) -> Option<SocketAddr> {
        None
    }

    async fn close(&self) -> webrtc_util::Result<()> {
        self.cancel.cancel();
        self.fabric
            .ports
            .lock()
            .unwrap()
            .remove(&self.address.port());
        Ok(())
    }

    fn as_any(&self) -> &(dyn Any + Send + Sync) {
        self
    }
}

impl Drop for VirtualSocket {
    fn drop(&mut self) {
        self.fabric
            .ports
            .lock()
            .unwrap()
            .remove(&self.address.port());
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    #[ignore = "uses the live shared Internet relay"]
    async fn media_tunnel_works_with_no_direct_iroh_transport() -> Result<()> {
        let temp = tempfile::tempdir()?;
        let a_path = temp.path().join("a");
        let b_path = temp.path().join("b");
        let a_key = SecretKey::generate();
        let b_key = SecretKey::generate();
        let a_id = a_key.public();
        let b_id = b_key.public();
        let a = Chat::open(a_path.clone(), a_key.clone()).await?;
        let b = Chat::open(b_path.clone(), b_key.clone()).await?;
        a.pair(&b.snapshot()?.invite, "B").await?;
        a.close().await;
        b.close().await;

        let relay = parse_relay_url(PUBLIC_RELAY)?;
        let a = Chat::open_session(a_path, a_key, Some(relay.clone()), true).await?;
        let b = Chat::open_session(b_path, b_key, Some(relay), true).await?;
        for device in [&a, &b] {
            assert!(device.inner.endpoint.bound_sockets().is_empty());
            timeout(Duration::from_secs(25), device.inner.endpoint.online()).await?;
        }
        let call = random_hex::<16>()?;
        a.start_call_relay(&b_id.to_string(), &call).await?;
        b.start_call_relay(&a_id.to_string(), &call).await?;
        let a_node = a.inner.call_relay.lock().await.as_ref().unwrap().clone();
        let b_node = b.inner.call_relay.lock().await.as_ref().unwrap().clone();
        let (a_socket, a_addr) = VirtualAllocator(Arc::clone(&a_node.fabric))
            .allocate_conn(true, 0)
            .await?;
        let (b_socket, b_addr) = VirtualAllocator(Arc::clone(&b_node.fabric))
            .allocate_conn(true, 0)
            .await?;
        assert_ne!(a_addr.ip(), b_addr.ip());

        for (sender, sender_addr, receiver, receiver_addr) in [
            (&a_socket, a_addr, &b_socket, b_addr),
            (&b_socket, b_addr, &a_socket, a_addr),
        ] {
            let sample: Vec<_> = (0..1250).map(|index| (index % 251) as u8).collect();
            let send = async {
                loop {
                    sender.send_to(&sample, receiver_addr).await.unwrap();
                    tokio::time::sleep(Duration::from_millis(75)).await;
                }
            };
            let mut output = [0; 1600];
            let receive = async { receiver.recv_from(&mut output).await };
            let result = timeout(Duration::from_secs(20), async {
                tokio::select! {
                    _ = send => unreachable!(),
                    received = receive => received,
                }
            })
            .await??;
            assert_eq!(result, (sample.len(), sender_addr));
            assert_eq!(&output[..result.0], &sample);
        }
        a.close().await;
        b.close().await;
        Ok(())
    }
}
