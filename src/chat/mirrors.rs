// Transfer verified attachment bytes only between the two paired endpoints.
// Both sides use their own storage key, including for previously saved media.
use super::*;
use iroh::endpoint::SendStream;

#[derive(Clone, Serialize, Deserialize)]
pub(super) struct Item {
    target: String,
    author: EndpointId,
    id: String,
}
struct Local {
    path: PathBuf,
    file: Attachment,
    holder: EndpointId,
    incoming: Option<SecretString>,
}
impl Inner {
    fn partner(&self) -> Option<EndpointAddr> {
        let store = self.store.lock().unwrap();
        let d = &store.history.devices;
        if d.revoked {
            return None;
        }
        d.parent
            .clone()
            .or_else(|| d.mine.as_ref()?.desktop.clone())
    }
    fn local_file(&self, item: &Item) -> Result<Local> {
        ensure!(is_hex_id(&item.id), "Invalid message");
        let outgoing = item.author == self.local_id();
        let id = &item.id;
        if is_hex_id(&item.target) {
            let file = self.media_group_offer(&item.target, item.author, id)?;
            return Ok(Local {
                file,
                path: self.group_file_path(&item.target, item.author, id, outgoing),
                holder: self.local_id(),
                incoming: (!outgoing).then(|| self.group_file_key(&item.target, item.author, id)),
            });
        }
        let peer = item.target.parse::<EndpointId>()?;
        ensure!(outgoing || item.author == peer, "Invalid author");
        let (_, file) = self.attachment(peer, id, outgoing)?;
        Ok(Local {
            file,
            path: self.file_path(peer, id, outgoing),
            holder: peer,
            incoming: (!outgoing).then(|| self.incoming_file_key(peer, id)),
        })
    }
    fn inventory(&self) -> Vec<Item> {
        let local = self.local_id();
        let store = self.store.lock().unwrap();
        let h = &store.history;
        let mut items = vec![];
        for (id, c) in h
            .contacts
            .iter()
            .map(|(id, c)| (*id, &c.messages))
            .chain(std::iter::once((local, &h.self_messages)))
        {
            for m in c.iter().filter(|m| m.attachment.is_some()) {
                items.push(Item {
                    target: id.to_string(),
                    author: if m.outgoing { local } else { id },
                    id: m.id.clone(),
                });
            }
        }
        for (id, g) in &h.groups {
            for m in g.messages.iter().filter(|m| m.attachment.is_some()) {
                items.push(Item {
                    target: id.clone(),
                    author: m.author,
                    id: m.id.clone(),
                });
            }
        }
        items.reverse();
        items
    }
    // Each item has its own stream. Keep the authenticated connection alive for
    // the rest of the batch, even when an offer has no local bytes yet.
    pub(super) async fn serve_mirrors(
        &self,
        conn: Connection,
        mut item: Item,
        mut tx: SendStream,
    ) -> Result<()> {
        loop {
            self.serve_mirror(conn.remote_id(), item, tx).await?;
            let next = timeout(CONTROL_TIMEOUT, async {
                let (tx, mut rx) = conn.accept_bi().await?;
                let Request::Mirror { item } =
                    serde_json::from_slice(&rx.read_to_end(MAX_FRAME).await?)?
                else {
                    bail!("Expected another mirror request");
                };
                Ok::<_, anyhow::Error>((tx, item))
            })
            .await??;
            (tx, item) = next;
        }
    }
    async fn serve_mirror(&self, remote: EndpointId, item: Item, mut tx: SendStream) -> Result<()> {
        ensure!(
            self.partner().is_some_and(|a| a.id == remote),
            "Unlinked device"
        );
        let _permit = self.serving.try_acquire()?;
        let Some(local) = self.local_file(&item).ok().filter(|f| f.path.is_file()) else {
            tx.write_all(b"no").await?;
            tx.finish()?;
            return Ok(());
        };
        timeout(Duration::from_secs(3600), async {
            tx.write_all(b"ok").await?;
            if let Some(key) = local.incoming {
                sealed::export_stream(&local.path, &mut tx, &key, |_| {}).await?;
            } else {
                let mut opened = Opened::open(local.path, self.file_key.clone()).await?;
                tokio::io::copy(&mut opened.reader, &mut tx).await?;
            }
            tx.finish()?;
            tx.stopped().await?;
            Ok::<_, anyhow::Error>(())
        })
        .await?
    }
    async fn copy_file(&self, conn: &Connection, item: Item, local: Local) -> Result<()> {
        let gate = self.download_gate(&local.path);
        // If a user already opened the file, let their foreground transfer finish.
        let Ok(_permit) = gate.try_lock() else {
            return Ok(());
        };
        if local.path.is_file() {
            return Ok(());
        }
        let (mut tx, mut rx) = conn.open_bi().await?;
        tx.write_all(&serde_json::to_vec(&Request::Mirror {
            item: item.clone(),
        })?)
        .await?;
        tx.finish()?;
        let mut reply = [0; 2];
        timeout(CONTROL_TIMEOUT, rx.read_exact(&mut reply)).await??;
        if &reply == b"no" {
            return Ok(());
        }
        ensure!(&reply == b"ok", "Attachment unavailable");
        let dir = local.path.parent().context("Invalid attachment")?;
        tokio::fs::create_dir_all(dir).await?;
        let file = &local.file;
        file.validate()?;
        let progress = self.transfers.start("Syncing", &file.name, file.length);
        let cancel = progress.token();
        let transfer = async {
            if let Some(key) = local.incoming {
                let mut staging = sealed::Checkpoint::open(
                    &local.path,
                    item.author,
                    file.length,
                    file.hash,
                    &key,
                )
                .await?;
                staging.restart().await?;
                let mut left = file.length;
                let mut buffer = vec![0; sealed::CHUNK_SIZE];
                while left > 0 {
                    let len = sealed::chunk_size(left);
                    rx.read_exact(&mut buffer[..len]).await?;
                    staging.append(&mut buffer[..len]).await?;
                    left -= len as u64;
                    progress.update(file.length - left);
                }
                ensure!(
                    self.partner().is_some_and(|p| p.id == conn.remote_id()),
                    "Unlinked"
                );
                staging.publish(&local.path).await?;
            } else {
                let staged = NamedTempFile::new_in(dir)?;
                let metadata = Metadata {
                    recipient: local.holder,
                    name: file.name.clone(),
                    length: file.length,
                    hash: file.hash,
                };
                vault::seal_with_progress(
                    staged.reopen()?,
                    &mut rx,
                    self.file_key.clone(),
                    &metadata,
                    |n| progress.update(n),
                )
                .await?;
                ensure!(
                    self.partner().is_some_and(|p| p.id == conn.remote_id()),
                    "Unlinked"
                );
                staged.as_file().sync_all()?;
                staged.persist_noclobber(&local.path)?;
            }
            Ok::<_, anyhow::Error>(())
        };
        tokio::select! {_=cancel.cancelled()=>bail!("Cancelled"),r=transfer=>r}
    }
    pub(super) async fn mirror_files(self: Arc<Self>) {
        let mut delay = 2;
        let mut scanned = None;
        let mut retry_at = BTreeMap::new();
        loop {
            tokio::time::sleep(Duration::from_secs(delay)).await;
            let Some(partner) = self.partner() else {
                continue;
            };
            let generation = self.store.lock().unwrap().generation;
            if let Some((previous, when)) = scanned {
                if previous == generation && Instant::now() < when {
                    continue;
                }
            }
            retry_at.retain(|_, until| *until > Instant::now());
            let missing = self
                .inventory()
                .into_iter()
                .filter_map(|item| {
                    let local = self.local_file(&item).ok()?;
                    (!local.path.is_file() && !retry_at.contains_key(&local.path))
                        .then_some((item, local))
                })
                .collect::<Vec<_>>();
            if missing.is_empty() {
                scanned = Some((generation, Instant::now() + Duration::from_secs(60)));
                delay = 5;
                continue;
            }
            let Ok(addr) = self.peer_address(partner.id, partner) else {
                continue;
            };
            let Ok(Ok(conn)) =
                timeout(CONTROL_TIMEOUT, self.endpoint.connect(addr, PROTOCOL)).await
            else {
                delay = (delay * 2).min(30);
                continue;
            };
            if !hybrid_key_exchange(&conn) {
                continue;
            }
            delay = 8;
            for (item, local) in missing {
                if conn.close_reason().is_some()
                    || !self.partner().is_some_and(|a| a.id == conn.remote_id())
                {
                    break;
                }
                let path = local.path.clone();
                let _ = timeout(
                    Duration::from_secs(3600),
                    self.copy_file(&conn, item, local),
                )
                .await;
                if path.is_file() {
                    self.file_ready.notify_one();
                } else {
                    retry_at.insert(path, Instant::now() + Duration::from_secs(60));
                }
            }
        }
    }
}
