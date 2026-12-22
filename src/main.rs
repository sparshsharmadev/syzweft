use std::{
    fs,
    path::{Path, PathBuf},
};

use anyhow::{Context, Result, ensure};
use clap::{Parser, Subcommand};
use iroh::{
    EndpointAddr, EndpointId, RelayUrl, SecretKey,
};
use tokio::time::timeout;

use syzweft::{
    CONTROL_TIMEOUT, approval, identity, outbox, sealed, vault,
    transfer::{Source, open_payload},
    transport::{self, TRANSFER_PROTOCOL as PROTOCOL, bind, parse_relay_url, receiver_address},
};

#[derive(Parser)]
#[command(version, about)]
struct Args {
    /// Local directory for this device's software key and outbox.
    #[arg(long, default_value = ".syzweft")]
    state: PathBuf,

    /// Allow one explicitly configured HTTPS relay for this run.
    #[arg(long, global = true, value_parser = parse_relay_url)]
    relay_url: Option<RelayUrl>,

    /// Read passphrases from stdin, one line per prompt, starting with the device key.
    #[arg(long, global = true)]
    passphrase_stdin: bool,

    #[command(subcommand)]
    command: Command,
}

#[derive(Subcommand)]
enum Command {
    /// Save a local file in the outbox without connecting to another device.
    Queue {
        #[arg(long)]
        to: EndpointId,
        #[arg(long)]
        input: PathBuf,
    },
    /// List pending and delivered outbox jobs.
    Outbox,
    /// Send a pending outbox job using a fresh invitation.
    Retry {
        #[arg(long)]
        job: String,
        #[arg(long)]
        invite: PathBuf,
        /// Present a phone-approved laptop device link and prove possession with its TPM.
        #[arg(long)]
        device_link: Option<PathBuf>,
        /// Prove possession of the Android signing test APK's hardware Keystore key.
        #[arg(long, conflicts_with = "device_link")]
        android_keystore: bool,
    },
    /// Show this device's public ID, creating a key on first use.
    Id,
    /// Seal an existing plaintext device key without changing its public ID.
    ProtectKey,
    /// Wait for one approved sender and save an encrypted file.
    Receive {
        #[arg(long)]
        from: EndpointId,
        #[arg(long)]
        output: PathBuf,
        /// Require hardware-backed device approval from this pinned phone public key (DER).
        #[arg(long)]
        require_approval_from: Option<PathBuf>,
        /// Require a fresh signature from this specific phone public key (DER).
        #[arg(long, conflicts_with = "require_approval_from")]
        require_phone_key: Option<PathBuf>,
    },
    /// Unlock a received file and write a new plaintext copy.
    Export {
        #[arg(long)]
        input: PathBuf,
        #[arg(long)]
        output: PathBuf,
    },
    /// Send a local file to the device described in a verified invitation.
    Send {
        #[arg(long)]
        to: EndpointId,
        #[arg(long)]
        invite: PathBuf,
        #[arg(long)]
        input: PathBuf,
        /// Present a phone-approved laptop device link and prove possession with its TPM.
        #[arg(long)]
        device_link: Option<PathBuf>,
        /// Prove possession of the Android signing test APK's hardware Keystore key.
        #[arg(long, conflicts_with = "device_link")]
        android_keystore: bool,
    },
}

#[tokio::main]
async fn main() -> Result<()> {
    let args = Args::parse();
    let relay = args.relay_url.as_ref();
    match args.command {
        Command::Id => {
            println!("{}", identity::load(&args.state, args.passphrase_stdin)?.public());
            Ok(())
        }
        Command::ProtectKey => {
            let key = identity::protect(&args.state, args.passphrase_stdin)?;
            println!("Encrypted device key. Device ID: {}", key.public());
            Ok(())
        }
        Command::Queue { to, input } => {
            let passphrase = vault::read_passphrase(args.passphrase_stdin, true, "Outbox")?;
            println!("{}", outbox::queue(&args.state, to, &input, passphrase).await?);
            Ok(())
        }
        Command::Outbox => outbox::list(&args.state),
        Command::Retry {
            job,
            invite,
            device_link,
            android_keystore,
        } => {
            let job = outbox::Job::open(&args.state, &job)?;
            let addr = receiver_address(job.recipient(), &fs::read(&invite)?, relay)?;
            let key = identity::load(&args.state, args.passphrase_stdin)?;
            let source = job.source(args.passphrase_stdin).await?;
            send(
                key,
                addr,
                source,
                relay,
                device_link.as_deref(),
                android_keystore,
            )
            .await?;
            job.mark_delivered()
        }
        Command::Send {
            to,
            invite,
            input,
            device_link,
            android_keystore,
        } => {
            let addr = receiver_address(to, &fs::read(&invite)?, relay)?;
            let key = identity::load(&args.state, args.passphrase_stdin)?;
            let source = Source::inspect(open_payload(&input).await?).await?;
            send(
                key,
                addr,
                source,
                relay,
                device_link.as_deref(),
                android_keystore,
            )
            .await
        }
        Command::Export { input, output } => {
            ensure!(!output.try_exists()?, "output already exists");
            let passphrase = vault::read_passphrase(args.passphrase_stdin, false, "Receiver file")?;
            sealed::export(&input, &output, &passphrase).await
        }
        Command::Receive {
            from,
            output,
            require_approval_from,
            require_phone_key,
        } => {
            ensure!(!output.try_exists()?, "output already exists");
            let proof = match (require_approval_from, require_phone_key) {
                (Some(path), _) => Some(approval::ReceiverProof::LinkedLaptop(
                    approval::TrustedApprover::load(&path)?,
                )),
                (_, Some(path)) => Some(approval::ReceiverProof::pinned_phone(&path)?),
                _ => None,
            };
            let key = identity::load(&args.state, args.passphrase_stdin)?;
            let passphrase = vault::read_passphrase(args.passphrase_stdin, true, "Receiver file")?;
            let protocol = proof
                .as_ref()
                .map_or(PROTOCOL, approval::ReceiverProof::protocol);
            let endpoint = bind(key, relay, protocol).await?;
            let result = transport::receive(
                &endpoint,
                from,
                &output,
                relay.is_some(),
                &passphrase,
                proof.as_ref(),
                |invite| {
                    println!("{invite}");
                    Ok(())
                },
            )
            .await;
            endpoint.close().await;
            result
        }
    }
}

async fn send(
    key: SecretKey,
    addr: EndpointAddr,
    source: Source,
    relay: Option<&RelayUrl>,
    device_link: Option<&Path>,
    android_keystore: bool,
) -> Result<()> {
    ensure!(
        !android_keystore || cfg!(target_os = "android"),
        "--android-keystore requires Android"
    );
    let local = key.public();
    let link = device_link
        .map(|directory| approval::DeviceLink::load(directory, local))
        .transpose()?;
    let protocol = match (android_keystore, link.is_some()) {
        (true, _) => approval::PHONE_PROTOCOL,
        (_, true) => approval::PROTOCOL,
        _ => PROTOCOL,
    };
    transport::send(key, addr, source, relay, protocol, async |connection| {
        if let Some(link) = &link {
            timeout(CONTROL_TIMEOUT, link.prove(connection))
                .await
                .context("device approval proof timed out")??;
            eprintln!("Receiver accepted the hardware-backed device approval.");
        }
        if android_keystore {
            transport::prove_phone(connection, local, approval::sign_with_android_debug_apk).await?;
            eprintln!("Receiver verified the Android Keystore signature.");
        }
        Ok(())
    })
    .await
}

#[cfg(test)]
mod tests {
    use std::sync::Arc;
    use iroh::{Endpoint, RelayMode, endpoint::presets};

    use super::*;

    #[tokio::test]
    #[allow(deprecated, reason = "The fixture emulates a classical-only client.")]
    async fn sender_rejects_classical_key_exchange_before_opening_a_stream() -> Result<()> {
        let old_peer = Endpoint::builder(presets::Minimal)
            .relay_mode(RelayMode::Disabled)
            .crypto_provider(Arc::new(rustls::crypto::ring::default_provider()))
            .alpns(vec![PROTOCOL.to_vec()])
            .bind()
            .await?;
        let payload = tempfile::NamedTempFile::new()?;
        let source = Source::inspect(open_payload(payload.path()).await?).await?;

        let (result, received) = timeout(CONTROL_TIMEOUT, async {
            tokio::join!(
                send(SecretKey::generate(), old_peer.addr(), source, None, None, false),
                async {
                    let connection = old_peer.accept().await.context("no connection")?.await?;
                    Ok::<_, anyhow::Error>(connection.accept_bi().await.is_err())
                }
            )
        })
        .await?;
        old_peer.close().await;

        let error = result.expect_err("classical key exchange must fail");
        assert!(error.to_string().contains("did not negotiate X25519MLKEM768"));
        assert!(received?, "the sender opened a stream on a classical connection");
        Ok(())
    }
}
