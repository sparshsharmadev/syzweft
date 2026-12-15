use std::path::Path;

use age::secrecy::SecretString;
use anyhow::{Context, Result, bail, ensure};
use iroh::{
    Endpoint, EndpointAddr, EndpointId, RelayMode, RelayUrl, SecretKey,
    endpoint::{Connection, presets},
};
use tokio::time::timeout;

use crate::{CONTROL_TIMEOUT, approval, transfer::{self, Source}};

pub const TRANSFER_PROTOCOL: &[u8] = b"syzweft/transfer/2";

pub fn parse_relay_url(value: &str) -> Result<RelayUrl> {
    let url: RelayUrl = value.parse().context("parse relay URL")?;
    ensure!(
        url.scheme() == "https" && url.host().is_some(),
        "relay URL must be HTTPS and include a host"
    );
    ensure!(
        url.username().is_empty()
            && url.password().is_none()
            && url.query().is_none()
            && url.fragment().is_none(),
        "relay URL must omit credentials, queries, and fragments"
    );
    Ok(url)
}

pub async fn bind(key: SecretKey, relay: Option<&RelayUrl>, protocol: &[u8]) -> Result<Endpoint> {
    let relay_mode = relay.map_or(RelayMode::Disabled, |url| RelayMode::custom([url.clone()]));
    // Minimal deliberately leaves out Iroh's public address lookup services.
    Endpoint::builder(presets::Minimal)
        .relay_mode(relay_mode)
        .secret_key(key)
        .alpns(vec![protocol.to_vec()])
        .bind()
        .await
        .context("bind QUIC endpoint")
}

pub fn receiver_address(
    to: EndpointId,
    invite: &[u8],
    relay: Option<&RelayUrl>,
) -> Result<EndpointAddr> {
    let addr: EndpointAddr = serde_json::from_slice(invite).context("read receiver invitation")?;
    ensure!(
        addr.id == to,
        "invitation does not match the approved receiver"
    );
    if addr.relay_urls().next().is_some() {
        let configured = relay.context("invitation offers a relay; set --relay-url to opt in")?;
        ensure!(
            addr.relay_urls().all(|url| url == configured),
            "invitation offers a different relay from the configured --relay-url"
        );
    }
    ensure!(
        addr.ip_addrs().next().is_some() || addr.relay_urls().next().is_some(),
        "invitation has no supported address"
    );
    Ok(addr)
}

pub fn hybrid_key_exchange(connection: &Connection) -> bool {
    // Gate peer transfers independently of the TLS used to reach a relay.
    connection
        .handshake_data()
        .and_then(|data| data.downcast::<noq::crypto::rustls::HandshakeData>().ok())
        .and_then(|data| data.negotiated_key_exchange_group)
        == Some(rustls::NamedGroup::X25519MLKEM768)
}

pub fn report_path(connection: &Connection) {
    let paths = connection.paths();
    if let Some(path) = paths.iter().find(|path| path.is_selected()) {
        let route = if path.is_relay() {
            "encrypted relay"
        } else {
            "direct"
        };
        eprintln!("Selected path at completion: {route}.");
    }
}

pub async fn send(
    key: SecretKey,
    addr: EndpointAddr,
    source: Source,
    relay: Option<&RelayUrl>,
    protocol: &[u8],
    prove: impl AsyncFnOnce(&Connection) -> Result<()>,
) -> Result<()> {
    let endpoint = bind(key, relay, protocol).await?;
    let result = async {
        let connection = timeout(CONTROL_TIMEOUT, endpoint.connect(addr, protocol))
            .await
            .context("timed out connecting to the receiver")??;
        ensure!(
            hybrid_key_exchange(&connection),
            "peer did not negotiate X25519MLKEM768; upgrade both Syzweft clients"
        );
        prove(&connection).await?;
        source.send(&connection).await?;
        eprintln!("Peer key exchange: X25519MLKEM768.");
        report_path(&connection);
        connection.close(0u32.into(), b"receipt received");
        Ok(())
    }
    .await;
    endpoint.close().await;
    result
}

pub async fn prove_phone<F: std::future::Future<Output = Result<Vec<u8>>>>(
    connection: &Connection,
    local: EndpointId,
    sign: impl FnOnce([u8; 96]) -> F,
) -> Result<()> {
    timeout(
        CONTROL_TIMEOUT,
        approval::prove_phone_with(connection, local, sign),
    )
    .await
    .context("phone hardware proof timed out")?
}

pub async fn receive(
    endpoint: &Endpoint,
    from: EndpointId,
    output: &Path,
    relay: bool,
    passphrase: &SecretString,
    proof: Option<&approval::ReceiverProof>,
    on_invite: impl FnOnce(&str) -> Result<()>,
) -> Result<()> {
    ensure!(!output.try_exists()?, "output already exists");
    let relay_unavailable = relay && timeout(CONTROL_TIMEOUT, endpoint.online()).await.is_err();
    let mut addr = endpoint.addr();
    if relay_unavailable {
        addr.addrs.retain(|address| address.is_ip());
        eprintln!("The configured relay did not connect in time. This invitation offers direct addresses.");
    }
    ensure!(
        addr.ip_addrs().next().is_some() || addr.relay_urls().next().is_some(),
        "no connection addresses to advertise"
    );
    on_invite(&serde_json::to_string(&addr)?)?;

    while let Some(incoming) = endpoint.accept().await {
        let Ok(Ok(connection)) = timeout(CONTROL_TIMEOUT, incoming).await else {
            continue;
        };
        if connection.remote_id() != from {
            connection.close(1u32.into(), b"sender not approved");
            continue;
        }
        if !hybrid_key_exchange(&connection) {
            connection.close(2u32.into(), b"X25519MLKEM768 is required; upgrade Syzweft");
            eprintln!("Rejected sender that did not negotiate X25519MLKEM768.");
            continue;
        }
        if let Some(proof) = proof {
            let result = timeout(CONTROL_TIMEOUT, proof.verify_sender(&connection)).await;
            match result {
                Ok(Ok(())) => match proof {
                    approval::ReceiverProof::LinkedLaptop(_) => {
                        eprintln!("Verified phone approval and fresh laptop hardware proof.");
                    }
                    approval::ReceiverProof::PinnedPhone(_) => {
                        eprintln!("Verified fresh signature from the pinned phone key.");
                    }
                },
                _ => {
                    // No transfer stream was handed to the file receiver.
                    connection.close(3u32.into(), b"hardware-backed device approval required");
                    eprintln!("Rejected unverified device approval: {result:?}");
                    continue;
                }
            }
        }

        transfer::receive(&connection, from, output, passphrase).await?;
        eprintln!("Peer key exchange: X25519MLKEM768.");
        report_path(&connection);
        let _ = timeout(CONTROL_TIMEOUT, connection.closed()).await;
        return Ok(());
    }

    bail!("receive endpoint closed before delivery")
}
