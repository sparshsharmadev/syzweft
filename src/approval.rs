use std::{
    fs::File,
    io::Read,
    path::{Path, PathBuf},
};

use anyhow::{Context, Result, ensure};
use base64::{Engine, engine::general_purpose::STANDARD};
use iroh::{EndpointId, endpoint::Connection};
use p256::{
    PublicKey,
    ecdsa::{Signature, VerifyingKey, signature::Verifier},
    pkcs8::DecodePublicKey,
};
use serde::Deserialize;
use sha2::{Digest, Sha256};
use tokio::{
    fs,
    io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt},
    process::Command,
};

pub const PROTOCOL: &[u8] = b"syzweft/approved-transfer/1";
pub const PHONE_PROTOCOL: &[u8] = b"syzweft/phone-transfer/1";
const REQUEST_MAGIC: &[u8] = b"SZLINK1\0";
const APPROVAL_DOMAIN: &[u8] = b"syzweft-approve-device-v1\0";
const PROOF_DOMAIN: &[u8] = b"syzweft-transfer-possession-v1\0";
const PHONE_PROOF_DOMAIN: &[u8] = b"syzweft-phone-transfer-proof-v1\0";
const EXPORT_LABEL: &[u8] = b"EXPORTER-Syzweft-Device-Proof-v1";
const MAX_RECORD: usize = 4096;
const MAX_SIGNATURE: usize = 80;
const REQUEST_PREFIX: usize = 114;

#[derive(Deserialize)]
struct Record {
    request: String,
    request_sha256: String,
    transport_id: EndpointId,
    signature: String,
}

struct Authorization {
    laptop_key: VerifyingKey,
    request_digest: [u8; 32],
}

pub struct TrustedApprover {
    key: VerifyingKey,
    fingerprint: [u8; 32],
}

pub enum ReceiverProof {
    LinkedLaptop(TrustedApprover),
    PinnedPhone(VerifyingKey),
}

impl ReceiverProof {
    pub fn pinned_phone(path: &Path) -> Result<Self> {
        let der = read_bounded(path, 256)?;
        Ok(Self::PinnedPhone(
            parse_key(&der).context("read pinned phone signing key")?,
        ))
    }

    pub fn protocol(&self) -> &'static [u8] {
        match self {
            Self::LinkedLaptop(_) => PROTOCOL,
            Self::PinnedPhone(_) => PHONE_PROTOCOL,
        }
    }

    pub async fn verify_sender(&self, connection: &Connection) -> Result<()> {
        let (mut send, mut receive) = connection.accept_bi().await?;
        let (key, domain, context) = match self {
            Self::LinkedLaptop(approver) => {
                let record = read_frame(&mut receive, MAX_RECORD).await?;
                let authorized = approver.authorize(connection.remote_id(), &record)?;
                (
                    authorized.laptop_key,
                    PROOF_DOMAIN,
                    authorized.request_digest,
                )
            }
            Self::PinnedPhone(key) => {
                ensure!(receive.read_u8().await? == 1, "invalid phone proof request");
                (*key, PHONE_PROOF_DOMAIN, *connection.remote_id().as_bytes())
            }
        };
        let mut nonce = [0; 32];
        getrandom::fill(&mut nonce)
            .map_err(|error| anyhow::anyhow!("create approval challenge: {error}"))?;
        send.write_all(&nonce).await?;
        let proof = read_frame(&mut receive, MAX_SIGNATURE).await?;
        receive.read_to_end(0).await?;
        let payload = proof_payload(connection, &nonce, &context)?;
        verify(&key, &[domain, &payload].concat(), &proof)
            .context("verify fresh hardware signature")?;
        send.write_all(&[1]).await?;
        send.finish()?;
        Ok(())
    }
}

impl TrustedApprover {
    pub fn load(path: &Path) -> Result<Self> {
        let der = read_bounded(path, 256)?;
        Self::from_der(&der)
    }

    pub fn from_der(der: &[u8]) -> Result<Self> {
        ensure!(der.len() <= 256, "trusted phone signing key is too large");
        Ok(Self {
            key: parse_key(der).context("read trusted phone signing key")?,
            fingerprint: sha256(der),
        })
    }

    fn authorize(&self, sender: EndpointId, record: &[u8]) -> Result<Authorization> {
        let record: Record =
            serde_json::from_slice(record).context("read device approval record")?;
        ensure!(
            record.transport_id == sender,
            "approval belongs to a different transport identity"
        );
        let request = STANDARD
            .decode(&record.request)
            .context("decode signed linking request")?;
        ensure!(
            request.len() > REQUEST_PREFIX
                && request.len() <= 384
                && request.starts_with(REQUEST_MAGIC),
            "invalid signed linking request"
        );

        // Expiry controls issuance when the phone approves the link. An already
        // issued approval remains usable until its approver is removed from trust.
        ensure!(
            &request[48..80] == sender.as_bytes(),
            "signed request names a different sender"
        );
        ensure!(
            request[80..112] == self.fingerprint,
            "request names a different approving phone"
        );
        let key_size = u16::from_be_bytes([request[112], request[113]]) as usize;
        let key_end = REQUEST_PREFIX + key_size;
        ensure!(
            key_size != 0 && key_end < request.len(),
            "invalid laptop signing key length"
        );

        let laptop_key =
            parse_key(&request[REQUEST_PREFIX..key_end]).context("read laptop signing key")?;
        verify(&laptop_key, &request[..key_end], &request[key_end..])
            .context("verify laptop's signed linking request")?;
        let request_digest = sha256(&request[..key_end]);
        ensure!(
            record.request_sha256 == base16ct::lower::encode_string(&request_digest),
            "approval references a different linking request"
        );
        let signature = STANDARD
            .decode(record.signature)
            .context("decode phone approval signature")?;
        verify(
            &self.key,
            &[APPROVAL_DOMAIN, &request_digest].concat(),
            &signature,
        )
        .context("verify pinned phone approval signature")?;
        Ok(Authorization {
            laptop_key,
            request_digest,
        })
    }
}

pub struct DeviceLink {
    directory: PathBuf,
    record: Vec<u8>,
    request_digest: [u8; 32],
}

impl DeviceLink {
    pub fn load(directory: &Path, local: EndpointId) -> Result<Self> {
        let record = read_bounded(&directory.join("approved.json"), MAX_RECORD)?;
        let approval: Record = serde_json::from_slice(&record).context("read local device link")?;
        ensure!(
            approval.transport_id == local,
            "device link belongs to a different local identity"
        );
        let request_digest = base16ct::lower::decode_vec(&approval.request_sha256)
            .context("decode local request digest")?
            .try_into()
            .map_err(|_| anyhow::anyhow!("invalid local device link digest"))?;
        Ok(Self {
            directory: directory.to_path_buf(),
            record,
            request_digest,
        })
    }

    pub async fn prove(&self, connection: &Connection) -> Result<()> {
        let (mut send, mut receive) = connection.open_bi().await?;
        write_frame(&mut send, &self.record).await?;
        let mut nonce = [0; 32];
        AsyncReadExt::read_exact(&mut receive, &mut nonce).await?;
        let payload = proof_payload(connection, &nonce, &self.request_digest)?;
        let message = [PROOF_DOMAIN, &payload].concat();
        let signature = sign_with_tpm(&self.directory, &message).await?;
        submit_proof(send, receive, &signature).await
    }
}

pub async fn prove_phone_with<F: std::future::Future<Output = Result<Vec<u8>>>>(
    connection: &Connection,
    local: EndpointId,
    sign: impl FnOnce([u8; 96]) -> F,
) -> Result<()> {
    let (mut send, mut receive) = connection.open_bi().await?;
    send.write_all(&[1]).await?;
    let mut nonce = [0; 32];
    AsyncReadExt::read_exact(&mut receive, &mut nonce).await?;
    let payload = proof_payload(connection, &nonce, local.as_bytes())?;
    let signature = sign(payload).await?;
    ensure!(
        signature.len() <= MAX_SIGNATURE,
        "invalid phone signature size"
    );
    Signature::from_der(&signature).context("invalid phone transfer signature")?;
    submit_proof(send, receive, &signature).await
}

async fn submit_proof(
    mut send: iroh::endpoint::SendStream,
    mut receive: iroh::endpoint::RecvStream,
    signature: &[u8],
) -> Result<()> {
    write_frame(&mut send, signature).await?;
    send.finish()?;
    ensure!(
        receive.read_to_end(1).await? == [1],
        "receiver did not confirm device approval"
    );
    Ok(())
}

fn proof_payload(
    connection: &Connection,
    nonce: &[u8; 32],
    context: &[u8; 32],
) -> Result<[u8; 96]> {
    let mut binding = [0; 32];
    connection
        .export_keying_material(&mut binding, EXPORT_LABEL, nonce)
        .map_err(|_| anyhow::anyhow!("derive device proof channel binding"))?;
    let mut payload = [0; 96];
    payload[..32].copy_from_slice(nonce);
    payload[32..64].copy_from_slice(context);
    payload[64..].copy_from_slice(&binding);
    Ok(payload)
}

pub async fn sign_with_android_debug_apk(payload: [u8; 96]) -> Result<Vec<u8>> {
    ensure!(
        cfg!(target_os = "android"),
        "the Keystore signer requires Android"
    );
    // The debug CLI runs as the Android shell. The instrumentation signs inside
    // the APK's own UID, which owns the enrolled, non-exportable Keystore key.
    let output = Command::new("/system/bin/am")
        .args(["instrument", "-w", "-r", "-e", "transfer_proof"])
        .arg(STANDARD.encode(payload))
        .arg("dev.syzweft.signingtest/.SigningTest")
        .kill_on_drop(true)
        .output()
        .await
        .context("launch Syzweft's Android debug Keystore signer")?;
    let result = std::str::from_utf8(&output.stdout)?;
    ensure!(
        output.status.success()
            && result
                .lines()
                .any(|line| line == "INSTRUMENTATION_CODE: -1"),
        "Android Keystore signer did not complete: {}{}",
        result.trim(),
        String::from_utf8_lossy(&output.stderr).trim()
    );
    let encoded = result
        .lines()
        .find_map(|line| line.strip_prefix("INSTRUMENTATION_RESULT: transfer_signature="))
        .context("Android Keystore signer returned no transfer signature")?;
    ensure!(
        encoded.len() <= MAX_SIGNATURE.div_ceil(3) * 4,
        "invalid Android proof size"
    );
    let signature = STANDARD
        .decode(encoded)
        .context("decode Android transfer signature")?;
    Signature::from_der(&signature).context("invalid Android transfer signature")?;
    Ok(signature)
}

fn read_bounded(path: &Path, limit: usize) -> Result<Vec<u8>> {
    let file = File::open(path).with_context(|| format!("open {}", path.display()))?;
    let mut contents = Vec::new();
    file.take((limit + 1) as u64).read_to_end(&mut contents)?;
    ensure!(
        !contents.is_empty() && contents.len() <= limit,
        "approval input has an invalid size"
    );
    Ok(contents)
}

async fn read_frame(reader: &mut (impl AsyncRead + Unpin), limit: usize) -> Result<Vec<u8>> {
    let length = reader.read_u16().await? as usize;
    ensure!(
        length > 0 && length <= limit,
        "invalid device approval frame size"
    );
    let mut bytes = vec![0; length];
    reader.read_exact(&mut bytes).await?;
    Ok(bytes)
}

async fn write_frame(writer: &mut (impl AsyncWrite + Unpin), bytes: &[u8]) -> Result<()> {
    writer.write_u16(u16::try_from(bytes.len())?).await?;
    writer.write_all(bytes).await?;
    Ok(())
}

fn sha256(bytes: &[u8]) -> [u8; 32] {
    Sha256::digest(bytes).into()
}

fn parse_key(spki: &[u8]) -> Result<VerifyingKey> {
    Ok(PublicKey::from_public_key_der(spki)?.into())
}

fn verify(key: &VerifyingKey, message: &[u8], der: &[u8]) -> Result<()> {
    let signature = Signature::from_der(der).context("read P-256 signature")?;
    key.verify(message, &signature)
        .context("P-256 signature is invalid")
}

async fn sign_with_tpm(directory: &Path, message: &[u8]) -> Result<Vec<u8>> {
    let wrapped_dir = directory
        .canonicalize()
        .context("locate TPM-wrapped device key")?;
    let scratch = tempfile::tempdir()?;
    fs::write(scratch.path().join("proof"), message).await?;
    tpm(
        scratch.path(),
        "tpm2_createprimary",
        &[
            "-Q",
            "-R",
            "-C",
            "o",
            "-G",
            "ecc256",
            "-g",
            "sha256",
            "-c",
            "parent.ctx",
        ],
    )
    .await?;
    let public = wrapped_dir.join("laptop.pub");
    let private = wrapped_dir.join("laptop.priv");
    let public = public.to_str().context("invalid TPM public key path")?;
    let private = private.to_str().context("invalid TPM wrapped key path")?;
    tpm(
        scratch.path(),
        "tpm2_load",
        &[
            "-Q",
            "-R",
            "-C",
            "parent.ctx",
            "-u",
            public,
            "-r",
            private,
            "-c",
            "signing.ctx",
        ],
    )
    .await?;
    tpm(
        scratch.path(),
        "tpm2_sign",
        &[
            "-Q",
            "-c",
            "signing.ctx",
            "-g",
            "sha256",
            "-s",
            "ecdsa",
            "-f",
            "plain",
            "-o",
            "signature.der",
            "proof",
        ],
    )
    .await?;
    read_bounded(&scratch.path().join("signature.der"), MAX_SIGNATURE)
}

async fn tpm(directory: &Path, executable: &str, arguments: &[&str]) -> Result<()> {
    let output = Command::new(executable)
        .current_dir(directory)
        .args(["-T", "device:/dev/tpmrm0"])
        .args(arguments)
        .env("TPM2TOOLS_AUTOFLUSH", "yes")
        .kill_on_drop(true)
        .output()
        .await
        .with_context(|| format!("run {executable}"))?;
    ensure!(
        output.status.success(),
        "{executable} failed: {}",
        String::from_utf8_lossy(&output.stderr).trim()
    );
    Ok(())
}

#[cfg(test)]
mod tests {
    use iroh::SecretKey;
    use p256::{
        ecdsa::{SigningKey, signature::Signer},
        pkcs8::EncodePublicKey,
    };
    use serde_json::json;

    use super::*;

    #[test]
    fn approval_is_bound_to_the_pinned_phone_and_laptop_transport() -> Result<()> {
        let phone = SigningKey::from_slice(&[1; 32])?;
        let phone_der = PublicKey::from(phone.verifying_key()).to_public_key_der()?;
        let laptop = SigningKey::from_slice(&[2; 32])?;
        let laptop_der = PublicKey::from(laptop.verifying_key()).to_public_key_der()?;
        let sender = SecretKey::generate().public();
        let trusted = TrustedApprover {
            key: *phone.verifying_key(),
            fingerprint: sha256(phone_der.as_bytes()),
        };
        let mut request = Vec::new();
        request.extend_from_slice(REQUEST_MAGIC);
        request.extend_from_slice(&1u64.to_be_bytes()); // A previously issued approval remains valid.
        request.extend_from_slice(&[7; 32]);
        request.extend_from_slice(sender.as_bytes());
        request.extend_from_slice(&trusted.fingerprint);
        request.extend_from_slice(&u16::try_from(laptop_der.as_bytes().len())?.to_be_bytes());
        request.extend_from_slice(laptop_der.as_bytes());
        let digest = sha256(&request);
        let laptop_signature: Signature = laptop.sign(&request);
        request.extend_from_slice(laptop_signature.to_der().as_bytes());
        let approval_signature: Signature = phone.sign(&[APPROVAL_DOMAIN, &digest].concat());
        let mut record = json!({
            "request": STANDARD.encode(&request),
            "request_sha256": base16ct::lower::encode_string(&digest),
            "transport_id": sender,
            "signature": STANDARD.encode(approval_signature.to_der().as_bytes()),
        });
        let encoded = serde_json::to_vec(&record)?;
        assert_eq!(trusted.authorize(sender, &encoded)?.request_digest, digest);
        assert!(
            trusted
                .authorize(SecretKey::generate().public(), &encoded)
                .is_err()
        );
        let other_phone = TrustedApprover {
            key: *laptop.verifying_key(),
            fingerprint: trusted.fingerprint,
        };
        assert!(other_phone.authorize(sender, &encoded).is_err());
        request[48] ^= 1;
        record["request"] = json!(STANDARD.encode(&request));
        assert!(
            trusted
                .authorize(sender, &serde_json::to_vec(&record)?)
                .is_err()
        );
        Ok(())
    }

    #[tokio::test]
    async fn proof_message_changes_on_reconnect_even_with_the_same_nonce() -> Result<()> {
        let sender = crate::transport::bind(SecretKey::generate(), None, PROTOCOL).await?;
        let receiver = crate::transport::bind(SecretKey::generate(), None, PROTOCOL).await?;
        let nonce = [4; 32];
        let approval_digest = [5; 32];
        let mut first_message: Option<([u8; 96], Vec<u8>)> = None;
        for _ in 0..2 {
            let (outgoing, incoming) = tokio::try_join!(
                async {
                    sender
                        .connect(receiver.addr(), PROTOCOL)
                        .await
                        .context("connect")
                },
                async {
                    receiver
                        .accept()
                        .await
                        .context("accept")?
                        .await
                        .context("handshake")
                },
            )?;
            let message = proof_payload(&outgoing, &nonce, &approval_digest)?;
            assert_eq!(message, proof_payload(&incoming, &nonce, &approval_digest)?);
            let laptop = SigningKey::from_slice(&[8; 32])?;
            if let Some((previous, signature)) = &first_message {
                assert_ne!(&message, previous);
                assert!(
                    verify(
                        laptop.verifying_key(),
                        &[PROOF_DOMAIN, &message].concat(),
                        signature
                    )
                    .is_err()
                );
                assert!(
                    verify(
                        laptop.verifying_key(),
                        &[PHONE_PROOF_DOMAIN, previous].concat(),
                        signature
                    )
                    .is_err()
                );
            } else {
                let signature: Signature = laptop.sign(&[PROOF_DOMAIN, &message].concat());
                first_message = Some((message, signature.to_der().as_bytes().to_vec()));
            }
            outgoing.close(0u32.into(), b"test finished");
        }
        sender.close().await;
        receiver.close().await;
        Ok(())
    }
}
