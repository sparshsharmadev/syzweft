// Independent of backup manifests. Only a scoped upload token travels to
// the linked desktop. Readers get a random object reference in the message.
use super::*;
mod cloud;
mod receipts;
#[derive(Debug)]
pub(crate) struct AlreadyCollected;
impl std::fmt::Display for AlreadyCollected {
    fn fmt(&self, f:&mut std::fmt::Formatter<'_>)->std::fmt::Result {f.write_str("All copies saved")}
}
impl std::error::Error for AlreadyCollected {}
use tokio::io::{AsyncReadExt, AsyncWriteExt};
#[derive(Debug)]
pub(crate) struct Cancelled;
impl std::fmt::Display for Cancelled {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("Transfer cancelled")
    }
}
impl std::error::Error for Cancelled {}

const CAP: u64 = 2 * 1024 * 1024 * 1024;
const KEEP: Duration = Duration::from_secs(30 * 86400);

#[derive(Clone, Serialize, Deserialize, PartialEq, Eq)]
pub(crate) struct Permit {
    server: String,
    name: String,
    token: String,
}

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
pub(crate) struct Parcel {
    server: String,
    bucket: String,
    object: String,
    key: [u8; 32],
}

#[derive(Serialize, Deserialize)]
pub(super) enum Op {
    Deposit {
        name: String,
        token: String,
        size: u64,
    },
    Collect {
        bucket: String,
        object: String,
    },
}
fn token(writer: &str) -> String {
    hash(format!("syzweft/upload/1/{writer}").as_bytes())
}
pub(crate) fn permit(state: &Path, key: &SecretKey) -> Option<Permit> {
    let c = load(state, key).ok()?.creds;
    let writer = if worker::hosted(&c.server) {
        worker::validate(&c.server).ok()?;
        hash(worker::writer(key).as_bytes())
    } else {
        hash(c.writer.as_bytes())
    };
    Some(Permit {
        server: c.server,
        name: c.name,
        token: token(&writer),
    })
}
fn fresh(meta: &fs::Metadata) -> bool {
    meta.modified()
        .ok()
        .and_then(|t| t.elapsed().ok())
        .is_some_and(|age| age < KEEP)
}
fn usage(dir: &Path) -> Result<u64> {
    let mut sum = 0;
    for entry in fs::read_dir(dir)? {
        let e = entry?;
        let meta = e.metadata()?;
        if !fresh(&meta) {
            let _ = fs::remove_file(e.path());
            continue;
        }
        sum += meta.len().max(4096);
    }
    Ok(sum)
}
impl Host {
    pub(super) async fn parcel(
        &self,
        op: Op,
        mut tx: SendStream,
        mut rx: RecvStream,
    ) -> Result<()> {
        match op {
            Op::Deposit {
                name,
                token: proof,
                size,
            } => {
                username(&name)?;
                ensure!(size <= CAP, "Attachment too large");
                let rec: Record = serde_json::from_slice(&fs::read(
                    self.root.join(format!("user-{name}/record")),
                )?)?;
                ensure!(
                    bool::from(token(&rec.writer).as_bytes().ct_eq(proof.as_bytes())),
                    "Invalid permission"
                );
                let dir = self.root.join(format!("media-{}", hash(proof.as_bytes())));
                fs::create_dir_all(&dir)?;
                {
                    let _guard = self.lock.lock().unwrap();
                    ensure!(usage(&dir)? + size <= CAP, "Attachment storage full");
                }
                let staged = NamedTempFile::new_in(&dir)?;
                let mut out = tokio::fs::File::from_std(staged.reopen()?);
                tx.write_all(b"ok").await?;
                let mut left = size;
                while left > 0 {
                    let n = left.min(BLOCK as u64) as usize;
                    let bytes = recv(&mut rx, n + 40).await?;
                    ensure!(bytes.len() == n + 40, "Bad encrypted length");
                    out.write_all(&bytes).await?;
                    left -= n as u64;
                }
                out.sync_all().await?;
                let object = random_hex::<32>()?;
                {
                    let _guard = self.lock.lock().unwrap();
                    ensure!(usage(&dir)? <= CAP, "Attachment storage full");
                    staged.persist_noclobber(dir.join(&object))?;
                    #[cfg(unix)]
                    File::open(&dir)?.sync_all()?;
                }
                tx.write_all(object.as_bytes()).await?;
            }
            Op::Collect { bucket, object } => {
                ensure!(valid(&bucket) && valid(&object), "Invalid reference");
                let mut file =
                    tokio::fs::File::open(self.root.join(format!("media-{bucket}")).join(object))
                        .await?;
                ensure!(fresh(&file.metadata().await?), "Attachment expired");
                tx.write_all(b"ok").await?;
                tokio::io::copy(&mut file, &mut tx).await?;
            }
        }
        tx.finish()?;
        tx.stopped().await?;
        Ok(())
    }
}

async fn open(server: &str, op: Op) -> Result<(Endpoint, Connection, SendStream, RecvStream)> {
    timeout(Duration::from_secs(6), async {
        let addr = address(server)?;
        let ep = transport::bind(SecretKey::generate(), addr.relay_urls().next(), PROTOCOL).await?;
        let conn = ep.connect(addr, PROTOCOL).await?;
        ensure!(hybrid_key_exchange(&conn), "Unsupported storage connection");
        let (mut tx, mut rx) = conn.open_bi().await?;
        send(&mut tx, &serde_json::to_vec(&op)?).await?;
        let mut reply = [0; 2];
        rx.read_exact(&mut reply).await?;
        ensure!(&reply == b"ok", "Storage unavailable");
        Ok((ep, conn, tx, rx))
    })
    .await?
}

impl Inner {
    pub(crate) async fn deposit(&self, path: &Path, file: &Attachment) -> Result<Parcel> {
        let p = self
            .store
            .lock()
            .unwrap()
            .history
            .devices
            .permit
            .clone()
            .context("Local account")?;
        ensure!(!worker::hosted(&p.server), "Use the hosted outbox");
        let op = Op::Deposit {
            name: p.name,
            token: p.token.clone(),
            size: file.length,
        };
        let (_ep, _conn, mut tx, mut rx) = open(&p.server, op).await?;
        let mut opened = Opened::open(path.to_owned(), self.file_key.clone()).await?;
        let key = random_bytes::<32>()?;
        let progress = self.transfers.start("Uploading", &file.name, file.length);
        let cancel = progress.token();
        let upload = async {
            let mut left = file.length;
            while left > 0 {
                let n = left.min(BLOCK as u64) as usize;
                let mut buf = Zeroizing::new(vec![0; n]);
                opened.reader.read_exact(&mut buf).await?;
                timeout(
                    Duration::from_secs(90),
                    send(&mut tx, &encrypt(&key, &buf)?),
                )
                .await??;
                left -= n as u64;
                progress.update(file.length - left);
            }
            tx.finish()?;
            let object = String::from_utf8(timeout(CONTROL_TIMEOUT, rx.read_to_end(64)).await??)?;
            ensure!(valid(&object), "Upload incomplete");
            Ok(Parcel {
                server: p.server,
                bucket: hash(p.token.as_bytes()),
                object,
                key,
            })
        };
        tokio::select! {_=cancel.cancelled()=>bail!(Cancelled),r=upload=>r}
    }
    pub(crate) async fn collect(
        &self,
        parcel: &Parcel,
        path: &Path,
        key: &SecretString,
        file: &Attachment,
        peer: EndpointId,
    ) -> Result<()> {
        ensure!(
            valid(&parcel.bucket) && valid(&parcel.object) && file.length <= CAP,
            "Invalid media reference"
        );
        if worker::hosted(&parcel.server) {
            return self.collect_cloud(parcel, path, key, file, peer).await;
        }
        let op = Op::Collect {
            bucket: parcel.bucket.clone(),
            object: parcel.object.clone(),
        };
        let (_ep, _conn, mut tx, mut rx) = open(&parcel.server, op).await?;
        tx.finish()?;
        let mut staged = sealed::Checkpoint::open(path, peer, file.length, file.hash, key).await?;
        staged.restart().await?;
        let progress = self.transfers.start("Downloading", &file.name, file.length);
        let cancel = progress.token();
        let mut left = file.length;
        while left > 0 {
            let n = left.min(BLOCK as u64) as usize;
            let mut bytes = vec![0; n + 40];
            tokio::select! {_=cancel.cancelled()=>bail!(Cancelled),r=timeout(Duration::from_secs(90),rx.read_exact(&mut bytes))=>r??}
            let mut plain = Zeroizing::new(decrypt(&parcel.key, &bytes)?);
            for chunk in plain.chunks_mut(sealed::CHUNK_SIZE) {
                staged.append(chunk).await?;
            }
            left -= n as u64;
            progress.update(file.length - left);
        }
        staged.publish(path).await
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[tokio::test(flavor = "multi_thread", worker_threads = 3)]
    async fn download_after_sender_shutdown() -> Result<()> {
        let tmp = tempfile::tempdir()?;
        let ep = transport::bind(SecretKey::generate(), None, PROTOCOL).await?;
        let ip = ep.addr().ip_addrs().find(|a| a.is_ipv4()).copied().unwrap();
        let server = format!("{}@{}", ep.id(), ip);
        let host = Arc::new(Host {
            root: tmp.path().join("host"),
            invite: "test".into(),
            beta: true,
            lock: Mutex::new(()),
            attempts: Mutex::default(),
        });
        fs::create_dir(&host.root)?;
        let listener = tokio::spawn(listen(ep, host.clone()));
        let state = tmp.path().join("sender");
        let password = "disposable login only";
        let key =
            crate::identity::load_with(&state, |_| Ok(SecretString::from(password.to_string())))?;
        let from = key.public();
        let alice = Chat::open(state.clone(), key).await?;
        run(
            &state,
            Some(&alice),
            Command {
                action: "register".into(),
                server,
                invite: "test".into(),
                name: "test_media".into(),
                passphrase: password.into(),
                ..Default::default()
            },
        )
        .await?;
        let bob = Chat::open(tmp.path().join("recipient"), SecretKey::generate()).await?;
        let to = alice.pair(&bob.snapshot()?.invite, "Bob").await?;
        let pc_state = tmp.path().join("linked");
        let pc_key = SecretKey::generate();
        let pc = Chat::open(pc_state.clone(), pc_key.clone()).await?;
        let qr = pc.desktop_code()?;
        alice
            .link_device(Some(qr["link"].as_str().unwrap()))
            .await?;
        timeout(Duration::from_secs(24), async {
            while pc.conversation(to, None).is_err()
                || pc
                    .inner
                    .store
                    .lock()
                    .unwrap()
                    .history
                    .devices
                    .permit
                    .is_none()
            {
                tokio::time::sleep(Duration::from_millis(100)).await;
            }
        })
        .await
        .context("linked PC did not receive upload permission")?;
        let input = tmp.path().join("input");
        let contents = vec![73u8; BLOCK + 937];
        fs::write(&input, &contents)?;
        let id = alice
            .attach(to, "video.mp4", tokio::fs::File::open(&input).await?)
            .await?;
        timeout(CONTROL_TIMEOUT, async {
            while bob.conversation(from, None).unwrap().messages.is_empty() {
                tokio::time::sleep(Duration::from_millis(100)).await;
            }
        })
        .await?;
        let message = bob.conversation(from, None)?.messages.pop().unwrap();
        let parcel = message
            .attachment
            .unwrap()
            .parcel
            .context("no offline copy")?;
        let path = host
            .root
            .join(format!("media-{}", parcel.bucket))
            .join(&parcel.object);
        assert!(!fs::read(path)?.windows(48).any(|w| w == &contents[..48]));
        alice.close().await;
        pc.close().await;
        let out = tmp.path().join("download");
        bob.save_attachment(from, &id, &out).await?;
        assert_eq!(fs::read(out)?, contents);

        // Reopen the PC on its own. It must retain scoped upload permission
        // without needing to reconnect to the phone or know its password.
        let pc = Chat::open(pc_state, pc_key).await?;
        let second = pc
            .attach(to, "from-pc.pdf", tokio::fs::File::open(&input).await?)
            .await?;
        timeout(Duration::from_secs(24), async {
            while !bob
                .conversation(from, None)
                .unwrap()
                .messages
                .iter()
                .any(|m| {
                    m.id == second
                        && m.attachment
                            .as_ref()
                            .is_some_and(|file| file.parcel.is_some())
                })
            {
                tokio::time::sleep(Duration::from_millis(100)).await;
            }
        })
        .await
        .context("linked PC failed to deliver hosted attachment")?;
        pc.close().await;
        fs::remove_file(input)?;
        let second_out = tmp.path().join("download-pc");
        bob.save_attachment(from, &second, &second_out).await?;
        assert_eq!(fs::read(second_out)?, contents);
        bob.close().await;
        listener.abort();
        Ok(())
    }
}
