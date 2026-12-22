pub mod account;
use std::{
    fs::{self, File},
    io::Write,
    path::Path,
    time::Duration,
};

use age::secrecy::SecretString;
use anyhow::{Context, Result, ensure};
use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
use iroh::{
    Endpoint, EndpointAddr, EndpointId, RelayUrl, SecretKey,
    endpoint::{Connection, RecvStream, SendStream},
};
use p256::elliptic_curve::subtle::ConstantTimeEq;
use serde::{Deserialize, Serialize};
use serde_json::Value;
use tempfile::{NamedTempFile, TempDir};
use tokio::{
    io::{self, AsyncReadExt, AsyncWriteExt},
    time::timeout,
};
use tokio_util::compat::{
    FuturesAsyncReadCompatExt, FuturesAsyncWriteCompatExt, TokioAsyncReadCompatExt,
    TokioAsyncWriteCompatExt,
};
use tokio_util::sync::CancellationToken;

use super::{ChatNetwork, Store, invites, is_hex_id, random_bytes};
use crate::{CONTROL_TIMEOUT, identity, transport};

const ALPN: &[u8] = b"syzweft/chat-move/1";
const PREFIX: &str = "syzweft://move/";
const MAX_LINK: usize = 4096;
const MAX_PATH: usize = 256;
const MAX_FILES: usize = 65_536;
const MAX_BYTES: u64 = 64 * 1024 * 1024 * 1024;
const WAIT_FOR_SCAN: Duration = Duration::from_secs(240);
const MOVE_TIMEOUT: Duration = Duration::from_secs(3600);

#[derive(Serialize, Deserialize)]
struct Invite {
    address: EndpointAddr,
    token: [u8; 32],
}

impl Invite {
    fn decode(link: &str) -> Result<Self> {
        ensure!(link.len() <= MAX_LINK, "move invite is too large");
        let value = link
            .strip_prefix(PREFIX)
            .context("scan the new phone's move QR code")?;
        Ok(serde_json::from_slice(&URL_SAFE_NO_PAD.decode(value)?)?)
    }

    fn link(&self) -> Result<String> {
        Ok(format!(
            "{PREFIX}{}",
            URL_SAFE_NO_PAD.encode(serde_json::to_vec(self)?)
        ))
    }
}

#[cfg(target_os = "android")]
pub(crate) fn scan(width: usize, height: usize, luma: &[u8]) -> Option<String> {
    invites::scan_link(width, height, luma, |link| Invite::decode(link).is_ok())
}

pub async fn receive(
    state: &Path,
    passphrase: SecretString,
    network: ChatNetwork,
    cancel: CancellationToken,
    show: impl FnOnce(Value) -> Result<()>,
) -> Result<()> {
    receive_with_relay(state, passphrase, cancel, network.relay()?, show).await
}

pub async fn send(state: &Path, passphrase: SecretString, link: &str) -> Result<()> {
    send_with_relay(state, passphrase, link, ChatNetwork::load(state)?.relay()?).await
}

const BACKUP_HEADER: &[u8] = b"syzweft-chat-backup-v1\n";

/// One offline copy, without the retirement handshake used by a live move.
/// Both file names and contents travel inside the passphrase-encrypted age stream.
pub async fn backup(state: &Path, passphrase: SecretString, output: File) -> Result<()> {
    let meta = output.metadata()?;
    ensure!(!meta.is_file() || meta.len() == 0, "choose a new backup file");
    ensure!(state.join("device.key").is_file(), "no device identity to back up");
    let key = existing_key(state, passphrase.clone())?;
    let _store = Store::open(state, &key)?;
    ensure!(!state.join("chat-moved").try_exists()?, "this device has moved");
    let paths = snapshot_paths(state)?;
    let writer = tokio::fs::File::from_std(output.try_clone()?);
    let mut encrypted = crate::vault::passphrase_encryptor(passphrase)?
        .wrap_async_output(writer.compat_write())
        .await?
        .compat_write();
    encrypted.write_all(BACKUP_HEADER).await?;
    send_snapshot(state, &paths, &mut encrypted).await?;
    encrypted.shutdown().await.context("finish backup")?;
    if meta.is_file() {
        output.sync_all().context("save backup")?;
    }
    Ok(())
}

/// Only publish a complete, authenticated snapshot to a previously absent vault.
pub async fn restore(state: &Path, passphrase: SecretString, input: File) -> Result<()> {
    ensure!(!state.try_exists()?, "restore needs a fresh installation");
    let reader = io::BufReader::new(tokio::fs::File::from_std(input));
    let decryptor = age::Decryptor::new_async_buffered(reader.compat()).await?;
    ensure!(decryptor.is_scrypt(), "expected a passphrase-encrypted backup");
    let identity = crate::vault::passphrase_identity(passphrase.clone());
    let mut decrypted = decryptor
        .decrypt_async(std::iter::once(&identity as &dyn age::Identity))
        .context("check the backup passphrase")?
        .compat();
    let mut header = [0; BACKUP_HEADER.len()];
    decrypted.read_exact(&mut header).await?;
    ensure!(header == BACKUP_HEADER, "unsupported Syzweft backup");
    let parent = state.parent().context("missing app storage directory")?;
    fs::create_dir_all(parent)?;
    let stage = TempDir::new_in(parent)?;
    stage_snapshot(&mut decrypted, stage.path(), passphrase).await?;
    // Force verification of the final age chunk before publishing the staged files.
    ensure!(decrypted.read(&mut [0]).await? == 0, "unexpected backup data");
    publish(stage.path(), state)
}

/// Desktop state shares its root with application files. Restore to a new
/// account directory, retaining the deterministic offline sign-in slot.
#[cfg(not(target_os = "android"))]
pub async fn restore_desktop(root: &Path, password: SecretString, input: File) -> Result<String> {
    ensure!(!root.join("device.key").exists() && !root.join("account-current").exists(),
        "Restore needs a fresh installation");
    let accounts = root.join("accounts");
    fs::create_dir_all(&accounts)?;
    let temp = TempDir::new_in(&accounts)?;
    let state = temp.path().join("restored");
    restore(&state, password.clone(), input).await?;
    let key = existing_key(&state, password)?;
    let slot = account::binding_slot(&state, &key)?.unwrap_or(super::random_hex::<32>()?);
    let marker = tempfile::NamedTempFile::new_in(root)?;
    fs::write(marker.path(), &slot)?;
    marker.as_file().sync_all()?;
    publish(&state, &accounts.join(&slot))?;
    marker.persist_noclobber(root.join("account-current"))?;
    Ok(slot)
}

async fn receive_with_relay(
    state: &Path,
    passphrase: SecretString,
    cancel: CancellationToken,
    relay: Option<RelayUrl>,
    show: impl FnOnce(Value) -> Result<()>,
) -> Result<()> {
    ensure!(
        !state.try_exists()?,
        "Move chats requires a fresh Syzweft install on the receiving phone"
    );
    let parent = state.parent().context("missing app storage directory")?;
    fs::create_dir_all(parent)?;
    let staging = TempDir::new_in(parent).context("prepare private move storage")?;
    let endpoint = transport::bind(SecretKey::generate(), relay.as_ref(), ALPN).await?;
    let result = async {
        let token = random_bytes::<32>()?;
        let mut address = endpoint.addr();
        if let Some(relay) = relay {
            address = address.with_relay_url(relay);
        }
        let invitation = invites::share_link(Invite { address, token }.link()?);
        ensure!(invitation["qr"].is_object(), "move QR code is too large");
        show(invitation)?;
        let (_connection, mut upload, mut reply) = tokio::select! {
            result = timeout(WAIT_FOR_SCAN, wait_for_sender(&endpoint, &token)) =>
                result.context("move QR code expired")??,
            _ = cancel.cancelled() => anyhow::bail!("Move cancelled"),
        };
        // Cancellation can discard staging up until the receiver is ready to commit.
        tokio::select! {
            result = timeout(MOVE_TIMEOUT, stage_snapshot(&mut upload, staging.path(), passphrase)) =>
                result.context("history transfer timed out")??,
            _ = cancel.cancelled() => anyhow::bail!("Move cancelled"),
        }
        reply.write_all(b"R").await?;
        let mut commit = [0; 1];
        timeout(CONTROL_TIMEOUT, upload.read_exact(&mut commit)).await??;
        ensure!(&commit == b"C", "source did not commit the move");
        ensure!(timeout(CONTROL_TIMEOUT, upload.read_to_end(0)).await??.is_empty(), "unexpected move data");
        publish(staging.path(), state)?;
        // The destination is authoritative after publication even if the final receipt is lost.
        let _ = timeout(CONTROL_TIMEOUT, async {
            reply.write_all(b"K").await?;
            reply.finish()?;
            reply.stopped().await?;
            Ok::<_, anyhow::Error>(())
        }).await;
        Ok(())
    }.await;
    endpoint.close().await;
    result
}

async fn wait_for_sender(
    endpoint: &Endpoint,
    token: &[u8; 32],
) -> Result<(Connection, RecvStream, SendStream)> {
    while let Some(incoming) = endpoint.accept().await {
        if let Ok(Ok(streams)) = timeout(Duration::from_secs(5), async {
            let connection = incoming.await?;
            ensure!(
                transport::hybrid_key_exchange(&connection),
                "unsupported move connection"
            );
            let (send, mut receive) = connection.accept_bi().await?;
            let mut offered = [0; 32];
            receive.read_exact(&mut offered).await?;
            ensure!(bool::from(token.ct_eq(&offered)), "wrong move code");
            Ok::<_, anyhow::Error>((connection, receive, send))
        })
        .await
        {
            return Ok(streams);
        }
    }
    anyhow::bail!("move receiver closed")
}

async fn send_with_relay(
    state: &Path,
    passphrase: SecretString,
    link: &str,
    relay: Option<RelayUrl>,
) -> Result<()> {
    let mut invite = Invite::decode(link)?;
    invite.address.addrs.retain(|address| match address {
        iroh::TransportAddr::Relay(url) => relay.as_ref() == Some(url),
        _ => true,
    });
    let address = transport::receiver_address(
        invite.address.id,
        &serde_json::to_vec(&invite.address)?,
        relay.as_ref(),
    )?;
    let local = existing_key(state, passphrase)?;
    // The chat lock makes history and completed attachment paths stable while sending.
    let _store = Store::open(state, &local)?;
    let paths = snapshot_paths(state)?;
    let endpoint = transport::bind(SecretKey::generate(), relay.as_ref(), ALPN).await?;
    let result = async {
        let connection = timeout(CONTROL_TIMEOUT, endpoint.connect(address, ALPN)).await??;
        ensure!(transport::hybrid_key_exchange(&connection), "unsupported move connection");
        let (mut upload, mut reply) = timeout(CONTROL_TIMEOUT, connection.open_bi()).await??;
        upload.write_all(&invite.token).await?;
        timeout(MOVE_TIMEOUT, send_snapshot(state, &paths, &mut upload)).await??;
        let mut ready = [0; 1];
        timeout(CONTROL_TIMEOUT, reply.read_exact(&mut ready)).await?
            .context("the new phone could not verify the history or passphrase")?;
        ensure!(&ready == b"R", "new phone did not verify the move");
        retire(state)?;
        confirm_commit(&mut upload, &mut reply).await
            .context("Move receipt was lost. Try unlocking on the new phone. If it has no chats, retry Move chats from the old phone.")
    }.await;
    endpoint.close().await;
    result
}

async fn confirm_commit(upload: &mut SendStream, reply: &mut RecvStream) -> Result<()> {
    timeout(CONTROL_TIMEOUT, async {
        upload.write_all(b"C").await?;
        upload.finish()?;
        let mut receipt = [0; 1];
        reply.read_exact(&mut receipt).await?;
        ensure!(&receipt == b"K", "new phone did not save the move");
        reply.read_to_end(0).await?;
        Ok(())
    })
    .await?
}

fn existing_key(state: &Path, passphrase: SecretString) -> Result<SecretKey> {
    identity::load_with(state, |creating| {
        ensure!(!creating, "no existing Syzweft identity to move");
        Ok(passphrase)
    })
}

fn retire(state: &Path) -> Result<()> {
    let mut marker = NamedTempFile::new_in(state)?;
    marker.write_all(b"syzweft-chat-move-v1\n")?;
    marker.as_file().sync_all()?;
    marker.persist(state.join("chat-moved"))?;
    #[cfg(unix)]
    File::open(state)?.sync_all()?;
    Ok(())
}

fn publish(stage: &Path, target: &Path) -> Result<()> {
    #[cfg(any(target_os = "linux", target_os = "android"))]
    use rustix::fs::{CWD, RenameFlags, renameat_with};
    #[cfg(unix)]
    File::open(stage)?.sync_all()?;
    #[cfg(target_vendor = "apple")]
    {
        use std::{ffi::CString, os::unix::ffi::OsStrExt};
        let from = CString::new(stage.as_os_str().as_bytes())?;
        let to = CString::new(target.as_os_str().as_bytes())?;
        // Both nul-terminated path buffers live through this exclusive rename.
        if unsafe { libc::renamex_np(from.as_ptr(), to.as_ptr(), libc::RENAME_EXCL) } != 0 {
            return Err(std::io::Error::last_os_error().into());
        }
    }
    #[cfg(windows)]
    {
        use std::os::windows::ffi::OsStrExt;
        #[link(name = "kernel32")]
        unsafe extern "system" { fn MoveFileW(from: *const u16, to: *const u16) -> i32; }
        let wide = |path: &Path| path.as_os_str().encode_wide().chain(Some(0)).collect::<Vec<_>>();
        let (from, to) = (wide(stage), wide(target));
        ensure!(!from[..from.len()-1].contains(&0) && !to[..to.len()-1].contains(&0), "Invalid vault path");
        // MoveFileW fails when the destination already exists.
        if unsafe { MoveFileW(from.as_ptr(), to.as_ptr()) } == 0 {
            return Err(std::io::Error::last_os_error().into());
        }
    }
    #[cfg(any(target_os = "linux", target_os = "android"))]
    renameat_with(CWD, stage, CWD, target, RenameFlags::NOREPLACE)
        .context("receiving phone already has Syzweft data")?;
    #[cfg(unix)]
    File::open(target.parent().context("missing app storage directory")?)?.sync_all()?;
    Ok(())
}

fn snapshot_paths(state: &Path) -> Result<Vec<String>> {
    let mut paths = vec!["device.key".to_owned()];
    if state.join(account::BINDING).try_exists()? {
        paths.push(account::BINDING.into());
    }
    if state.join("chat.enc").try_exists()? {
        paths.push("chat.enc".into());
    }
    if state.join("chat-network.json").try_exists()? {
        paths.push("chat-network.json".into());
    }
    let files = state.join("chat-files");
    if files.try_exists()? {
        let mut directories = vec![(files, 0)];
        while let Some((directory, depth)) = directories.pop() {
            for entry in fs::read_dir(directory)? {
                let entry = entry?;
                let kind = entry.file_type()?;
                let path = entry.path();
                if kind.is_dir() && depth < 3 {
                    directories.push((path, depth + 1));
                } else if kind.is_file() {
                    let Some(relative) = path.strip_prefix(state)?.to_str() else {
                        continue;
                    };
                    if allowed_path(relative) {
                        paths.push(relative.to_owned());
                        ensure!(paths.len() <= MAX_FILES, "too many files to move");
                    }
                }
            }
        }
    }
    paths.sort_unstable();
    Ok(paths)
}

fn allowed_path(name: &str) -> bool {
    if matches!(name, "device.key" | account::BINDING | "chat.enc" | "chat-network.json") {
        return true;
    }
    let parts: Vec<_> = name.split('/').collect();
    let (peer, filename, extension) = match parts.as_slice() {
        ["chat-files", "incoming", peer, file] => (peer, file, Some("szw")),
        ["chat-files", "outgoing", peer, file] => (peer, file, Some("age")),
        ["chat-files", "groups", group, peer, file] if is_hex_id(group) => (peer, file, None),
        _ => return false,
    };
    peer.parse::<EndpointId>().is_ok()
        && filename.split_once('.').is_some_and(|(id, suffix)| {
            is_hex_id(id) && extension.map_or(matches!(suffix, "age" | "szw"), |ext| ext == suffix)
        })
}

async fn send_snapshot(
    state: &Path,
    paths: &[String],
    upload: &mut (impl io::AsyncWrite + Unpin),
) -> Result<()> {
    let mut total = 0u64;
    upload.write_u32(u32::try_from(paths.len())?).await?;
    for relative in paths {
        let file = tokio::fs::File::open(state.join(relative)).await?;
        let stat = file.metadata().await?;
        let size = stat.len();
        ensure!(
            stat.is_file() && size <= MAX_BYTES - total,
            "snapshot exceeds the move size limit"
        );
        total += size;
        upload.write_u16(u16::try_from(relative.len())?).await?;
        upload.write_all(relative.as_bytes()).await?;
        upload.write_u64(size).await?;
        ensure!(
            io::copy(&mut file.take(size), upload).await? == size,
            "source file changed during move"
        );
    }
    Ok(())
}

async fn stage_snapshot(
    upload: &mut (impl io::AsyncRead + Unpin),
    stage: &Path,
    passphrase: SecretString,
) -> Result<()> {
    let count = upload.read_u32().await? as usize;
    ensure!((1..=MAX_FILES).contains(&count), "invalid move file count");
    let mut total = 0u64;
    for _ in 0..count {
        let length = upload.read_u16().await? as usize;
        ensure!((1..=MAX_PATH).contains(&length), "invalid move path length");
        let mut name = vec![0; length];
        upload.read_exact(&mut name).await?;
        let name = std::str::from_utf8(&name)?;
        ensure!(allowed_path(name), "invalid file in move snapshot");
        let size = upload.read_u64().await?;
        let limit = match name {
            "device.key" => 4096,
            account::BINDING => 4096,
            "chat-network.json" => 8192,
            _ => MAX_BYTES,
        };
        ensure!(
            size <= limit && size <= MAX_BYTES - total,
            "snapshot exceeds the move size limit"
        );
        total += size;
        let path = stage.join(name);
        let parent = path.parent().context("missing snapshot directory")?;
        tokio::fs::create_dir_all(parent).await?;
        let mut file = tokio::fs::OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&path)
            .await?;
        ensure!(
            io::copy(&mut (&mut *upload).take(size), &mut file).await? == size,
            "truncated move snapshot"
        );
        file.sync_all().await?;
        #[cfg(unix)]
        for ancestor in parent.ancestors().take_while(|dir| dir.starts_with(stage)) {
            tokio::fs::File::open(ancestor).await?.sync_all().await?;
        }
    }
    let stage = stage.to_owned();
    tokio::task::spawn_blocking(move || {
        let key = existing_key(&stage, passphrase)?;
        Store::open(&stage, &key)?;
        account::binding_slot(&stage, &key)?;
        super::ChatNetwork::load(&stage)?.relay()?;
        Ok::<_, anyhow::Error>(())
    })
    .await??;
    Ok(())
}

#[cfg(test)]
mod tests {
    use std::path::PathBuf;

    use super::*;
    use crate::chat::Chat;

    fn password() -> SecretString {
        SecretString::from("Migration test passphrase".to_owned())
    }

    #[test]
    fn local_history_exceeds_old_64_mib_limit() -> Result<()> {
        let state = tempfile::tempdir()?;
        let key = SecretKey::generate();
        {
            let mut store = Store::open(state.path(), &key)?;
            let mut history = store.history.clone();
            for n in 0..16_384 {
                history.self_messages.push(super::super::Message {
                relay_status:None,
                    id: format!("{n:032x}"), text: "x".repeat(4096), time: 1,
                    outgoing: true, delivered: true, attachment: None, reply_to: None,
                    marks: Default::default(),
                });
            }
            store.save(history)?;
        }
        assert!(state.path().join("chat.enc").metadata()?.len() > 64 * 1024 * 1024);
        let store = Store::open(state.path(), &key)?;
        assert_eq!(store.history.self_messages.len(), 16_384);
        Ok(())
    }

    #[cfg(target_os = "linux")]
    #[tokio::test]
    async fn offline_backup_streams_to_provider_and_restores_desktop() -> Result<()> {
        use std::os::{fd::OwnedFd, unix::net::UnixStream};
        let temp = tempfile::tempdir()?;
        let state = temp.path().join("phone");
        let desktop = temp.path().join("desktop");
        let key = identity::load_with(&state, |_| Ok(password()))?;
        let (writer, reader) = UnixStream::pair()?;
        let (saved, opened) = tokio::join!(
            backup(&state, password(), File::from(OwnedFd::from(writer))),
            restore_desktop(&desktop, password(), File::from(OwnedFd::from(reader))),
        );
        saved?;
        let slot = opened?;
        assert_eq!(fs::read_to_string(desktop.join("account-current"))?, slot);
        assert_eq!(existing_key(&desktop.join("accounts").join(slot), password())?.public(), key.public());
        Ok(())
    }

    #[tokio::test]
    async fn offline_backup_restores_after_uninstall_without_overwriting_or_retiring() -> Result<()> {
        let temp = tempfile::tempdir()?;
        let state = temp.path().join("transfer-state");
        let archive = temp.path().join("outside-app.age");
        let key = identity::load_with(&state, |_| Ok(password()))?;
        {
            let mut store = Store::open(&state, &key)?;
            let mut history = store.history.clone();
            history.self_messages.push(super::super::Message {
                relay_status:None,
                id: "a".repeat(32),
                text: "offline test message".into(),
                time: 1,
                outgoing: true,
                delivered: true,
                attachment: None,
                reply_to: None,
                marks: Default::default(),
            });
            store.save(history)?;
        }
        let path = format!("chat-files/incoming/{}/{}.szw", key.public(), "b".repeat(32));
        fs::create_dir_all(state.join(&path).parent().unwrap())?;
        let payload = vec![42; 200_000];
        fs::write(state.join(&path), &payload)?;
        fs::write(state.join("unrelated.txt"), "skip")?;
        backup(&state, password(), File::create_new(&archive)?).await?;
        assert!(!state.join("chat-moved").exists());
        assert!(restore(&state, password(), File::open(&archive)?).await.is_err());
        assert!(state.join("unrelated.txt").exists());
        fs::remove_dir_all(&state)?;
        let wrong = SecretString::from("wrong test passphrase".to_owned());
        assert!(restore(&state, wrong, File::open(&archive)?).await.is_err());
        assert!(!state.exists());
        let damaged = temp.path().join("damaged.age");
        let mut bytes = fs::read(&archive)?;
        assert!(bytes.starts_with(b"age-encryption.org/v1"));
        assert!(!bytes.windows(path.len()).any(|part| part == path.as_bytes()));
        *bytes.last_mut().unwrap() ^= 1;
        fs::write(&damaged, bytes)?;
        assert!(restore(&state, password(), File::open(damaged)?).await.is_err());
        assert!(!state.exists());
        restore(&state, password(), File::open(archive)?).await?;
        assert_eq!(existing_key(&state, password())?.public(), key.public());
        let store = Store::open(&state, &key)?;
        assert_eq!(store.history.self_messages[0].text, "offline test message");
        assert_eq!(fs::read(state.join(path))?, payload);
        assert!(!state.join("unrelated.txt").exists());
        Ok(())
    }

    async fn start_test_receiver(
        destination: PathBuf,
        passphrase: SecretString,
        relay: Option<RelayUrl>,
    ) -> Result<(String, tokio::task::JoinHandle<Result<()>>)> {
        let (ready, waiting) = tokio::sync::oneshot::channel();
        let receiver = tokio::spawn(async move {
            receive_with_relay(
                &destination,
                passphrase,
                CancellationToken::new(),
                relay,
                |invite| {
                    let link = invite["link"]
                        .as_str()
                        .context("missing move link")?
                        .to_owned();
                    ready
                        .send(link)
                        .map_err(|_| anyhow::anyhow!("test stopped"))
                },
            )
            .await
        });
        Ok((timeout(Duration::from_secs(20), waiting).await??, receiver))
    }

    async fn wait_for_message(chat: &Chat, peer: EndpointId, id: &str) -> Result<()> {
        timeout(Duration::from_secs(20), async {
            loop {
                if chat
                    .conversation(peer, None)?
                    .messages
                    .iter()
                    .any(|message| message.id == id)
                {
                    return Ok::<_, anyhow::Error>(());
                }
                tokio::time::sleep(Duration::from_millis(40)).await;
            }
        })
        .await?
    }

    #[tokio::test]
    async fn moves_identity_groups_messages_and_cached_attachment() -> Result<()> {
        let temp = tempfile::tempdir()?;
        let old = temp.path().join("old");
        let new = temp.path().join("new");
        let key = identity::load_with(&old, |_| Ok(password()))?;
        super::super::ChatNetwork {
            direct_only: true,
            relay_url: String::new(),
        }
        .save(&old)?;
        let alice = Chat::open(old.clone(), key.clone()).await?;
        let bob_key = SecretKey::generate();
        let bob_id = bob_key.public();
        let bob_state = temp.path().join("bob");
        let bob = Chat::open(bob_state.clone(), bob_key.clone()).await?;
        let cara = Chat::open(temp.path().join("cara"), SecretKey::generate()).await?;
        alice.pair(&bob.snapshot()?.invite, "Bob").await?;
        let cara_id = alice.pair(&cara.snapshot()?.invite, "Cara").await?;
        let group = alice.create_group("Family", vec![bob_id, cara_id])?;
        let file = temp.path().join("file.bin");
        let bytes = vec![42; 12_000];
        fs::write(&file, &bytes)?;
        let attachment = bob
            .attach(
                key.public(),
                "file.bin",
                tokio::fs::File::open(&file).await?,
            )
            .await?;
        wait_for_message(&alice, bob_id, &attachment).await?;
        alice
            .save_attachment(bob_id, &attachment, &temp.path().join("preview.bin"))
            .await?;
        bob.close().await;
        let queued = "4f0e37fab68c4916ae3005fe31da25c5".to_owned();
        alice.enqueue(
            bob_id,
            queued.clone(),
            "Queued before switching phones".into(),
        )?;
        alice.close().await;

        let (link, receiver) = start_test_receiver(new.clone(), password(), None).await?;
        send_with_relay(&old, password(), &link, None).await?;
        receiver.await??;
        assert!(Chat::open(old.clone(), key.clone()).await.is_err());
        assert!(
            old.join("device.key").is_file(),
            "source backup was removed"
        );
        let restored_key = existing_key(&new, password())?;
        assert_eq!(restored_key.public(), key.public());
        assert!(super::super::ChatNetwork::load(&new)?.direct_only);
        let restored = Chat::open(new, restored_key).await?;
        assert_eq!(restored.group_details(&group)?.label, "Family");
        let history = restored.conversation(bob_id, None)?;
        assert!(
            history
                .messages
                .iter()
                .any(|message| message.id == queued && !message.delivered)
        );
        let saved = temp.path().join("restored.bin");
        restored
            .save_attachment(bob_id, &attachment, &saved)
            .await?;
        assert_eq!(fs::read(saved)?, bytes);
        let bob = Chat::open(bob_state, bob_key).await?;
        wait_for_message(&bob, key.public(), &queued).await?;
        bob.close().await;
        restored.close().await;
        cara.close().await;
        Ok(())
    }

    #[tokio::test]
    async fn bad_passphrase_does_not_install_or_retire_and_existing_data_is_safe() -> Result<()> {
        let temp = tempfile::tempdir()?;
        let old = temp.path().join("old");
        let new = temp.path().join("new");
        let key = identity::load_with(&old, |_| Ok(password()))?;
        Chat::open(old.clone(), key.clone()).await?.close().await;
        let (link, receiver) =
            start_test_receiver(new.clone(), "Wrong passphrase".to_owned().into(), None).await?;
        assert!(
            send_with_relay(&old, password(), &link, None)
                .await
                .is_err()
        );
        assert!(receiver.await?.is_err());
        assert!(!old.join("chat-moved").exists());
        assert!(!new.exists());
        Chat::open(old, key).await?.close().await;
        identity::load_with(&new, |_| Ok(password()))?;
        assert!(
            receive_with_relay(&new, password(), CancellationToken::new(), None, |_| {
                panic!("an existing identity must not expose a receive invitation")
            })
            .await
            .is_err()
        );
        assert!(new.join("device.key").is_file());
        assert!(!allowed_path("chat-files/incoming/../../device.key"));
        Ok(())
    }

    #[tokio::test]
    #[ignore = "uses the shared internet relay"]
    async fn move_works_when_invitation_has_only_a_public_relay() -> Result<()> {
        let temp = tempfile::tempdir()?;
        let old = temp.path().join("old");
        let new = temp.path().join("new");
        let key = identity::load_with(&old, |_| Ok(password()))?;
        Chat::open(old.clone(), key.clone()).await?.close().await;
        let relay = transport::parse_relay_url(super::super::PUBLIC_RELAY)?;
        let (link, receiver) =
            start_test_receiver(new.clone(), password(), Some(relay.clone())).await?;
        let mut invite = Invite::decode(&link)?;
        invite.address.addrs.retain(|address| address.is_relay());
        assert_eq!(invite.address.ip_addrs().count(), 0);
        send_with_relay(&old, password(), &invite.link()?, Some(relay)).await?;
        receiver.await??;
        assert_eq!(existing_key(&new, password())?.public(), key.public());
        Ok(())
    }
}
