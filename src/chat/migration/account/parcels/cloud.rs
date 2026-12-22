// The encrypted outbox keeps the random object reference and key across
// restarts. A linked device receives upload permission, never the profile writer.
use super::*;
const MAX_FILE: u64 = 512 * 1024 * 1024;

impl Permit {
    pub(in crate::chat) fn hosted(&self) -> bool {
        worker::hosted(&self.server) && self.server == service()
    }
}

impl Parcel {
    pub(in crate::chat) fn hosted(&self) -> bool {
        worker::hosted(&self.server)
    }
    pub(in crate::chat) fn check_cloud(&self, size: u64) -> Result<()> {
        ensure!(
            self.server == service()
                && self.hosted()
                && size <= MAX_FILE
                && valid(&self.bucket)
                && valid(&self.object),
            "Invalid hosted attachment"
        );
        worker::validate(&self.server)
    }
    pub(super) fn request(&self, client: &reqwest::Client, op: &str) -> reqwest::RequestBuilder {
        client
            .post(format!("{}/v1/files/{op}", self.server))
            .header("X-Bucket", &self.bucket)
            .header("X-Object", &self.object)
            .timeout(Duration::from_secs(120))
    }
    async fn part(
        &self,
        client: &reqwest::Client,
        offset: u64,
        size: usize,
    ) -> Result<Zeroizing<Vec<u8>>> {
        let bytes = response(self.request(client, "get").header("X-Offset", offset), size + 40).await?;
        ensure!(bytes.len() == size + 40, "Incomplete encrypted file part");
        Ok(Zeroizing::new(decrypt(&self.key, &bytes)?))
    }
}

// Requests with replayable bodies keep the same encrypted bytes. A dropped
// PUT response is ambiguous, so query the committed offset before retrying.
#[derive(Debug)]
struct RetryAfter(u64);
impl std::fmt::Display for RetryAfter {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("Attachment service temporarily busy")
    }
}
impl std::error::Error for RetryAfter {}

fn retry_delay(error: &anyhow::Error, attempt: u32) -> Option<Duration> {
    if attempt >= 4 { return None; }
    let backoff = Duration::from_millis(350 << attempt);
    if let Some(delay) = error.downcast_ref::<RetryAfter>() {
        return Some(backoff.max(Duration::from_secs(delay.0.min(120))));
    }
    let cause = error.downcast_ref::<reqwest::Error>()?;
    (cause.is_timeout() || cause.is_connect() || cause.is_body() || cause.is_request() || cause.is_decode())
        .then_some(backoff)
}

async fn response(req: reqwest::RequestBuilder, max: usize) -> Result<Vec<u8>> {
    let mut attempt = 0;
    loop {
        let copy = req.try_clone().context("Could not replay attachment request")?;
        match response_once(copy, max).await {
            Ok(bytes) => return Ok(bytes),
            Err(err) => {
                let Some(delay) = retry_delay(&err, attempt) else { return Err(err) };
                tokio::time::sleep(delay).await;
                attempt += 1;
            }
        }
    }
}

async fn response_once(req: reqwest::RequestBuilder, max: usize) -> Result<Vec<u8>> {
    let mut res = req.send().await?;
    if matches!(res.status().as_u16(), 408 | 429 | 500 | 502 | 503 | 504) {
        let seconds = res.headers().get("Retry-After").and_then(|v| v.to_str().ok())
            .and_then(|v| v.parse().ok()).unwrap_or(0);
        bail!(RetryAfter(seconds));
    }
    if res.status().as_u16() == 410 {
        bail!(AlreadyCollected);
    }
    ensure!(res.status().as_u16() != 507, "Offline storage full");
    ensure!(
        res.status().as_u16() != 404,
        "Offline copy unavailable or expired"
    );
    ensure!(
        res.status().is_success(),
        "Attachment service returned {}",
        res.status()
    );
    let mut data = Vec::new();
    while let Some(part) = res.chunk().await? {
        ensure!(
            part.len() <= max - data.len(),
            "Oversized attachment response"
        );
        data.extend_from_slice(&part);
    }
    if max > 40 && data.len() < max { bail!(RetryAfter(0)); }
    Ok(data)
}
async fn cursor(req: reqwest::RequestBuilder) -> Result<u64> {
    Ok(std::str::from_utf8(&response(req, 24).await?)?.parse()?)
}

impl Inner {
    // Only direct hosted conversations use this transport. Notes and groups
    // should never leave the device via the hosted mailbox.
    pub(in crate::chat) fn prepare_cloud(
        &self,
        peer: EndpointId,
        file: &mut Attachment,
    ) -> Result<()> {
        if self.relay.is_none()
            || peer == self.local_id()
            || file.parcel.is_some()
            || file.length > MAX_FILE
        {
            return Ok(());
        }
        let store = self.store.lock().unwrap();
        let Some(p) = &store.history.devices.permit else {
            return Ok(());
        };
        if p.hosted() && !store.history.devices.revoked {
            file.parcel = Some(Parcel {
                server: p.server.clone(),
                bucket: hash(p.token.as_bytes()),
                object: random_hex::<32>()?,
                key: random_bytes::<32>()?,
            });
        }
        Ok(())
    }
    pub(in crate::chat) async fn upload_cloud(
        &self,
        peer: EndpointId,
        id: &str,
        file: &Attachment,
        parcel: &Parcel,
    ) -> Result<()> {
        parcel.check_cloud(file.length)?;
        let permit = {
            let store = self.store.lock().unwrap();
            let devices = &store.history.devices;
            ensure!(!devices.revoked, "Device disconnected");
            devices
                .permit
                .clone()
                .context("Sync your device before uploading")?
        };
        ensure!(
            parcel.server == permit.server && parcel.bucket == hash(permit.token.as_bytes()),
            "Wrong upload account"
        );
        let client = worker::client(&permit.server, &permit.name, Some(&permit.token))?;
        let progress = self
            .transfers
            .start_resumable("Uploading", &file.name, file.length);
        let cancel = progress.token();
        let upload = async {
            let begin = || parcel.request(&client, "begin")
                .header("X-Source", self.local_id().to_string())
                .header("X-Target", peer.to_string())
                .header("X-Size", file.length);
            let mut offset = cursor(begin()).await?;
            ensure!(
                offset <= file.length && (offset == file.length || offset % BLOCK as u64 == 0),
                "Invalid upload offset"
            );
            progress.update(offset);
            if offset < file.length {
                let mut opened =
                    Opened::open(self.file_path(peer, id, true), self.file_key.clone()).await?;
                if offset > 0 {
                    let n = tokio::io::copy(
                        &mut (&mut opened.reader).take(offset),
                        &mut tokio::io::sink(),
                    )
                    .await?;
                    ensure!(n == offset, "Local file is incomplete");
                }
                while offset < file.length {
                    self.check_pending_file(peer, id, parcel)?;
                    let n = (file.length - offset).min(BLOCK as u64) as usize;
                    let mut plain = Zeroizing::new(vec![0; n]);
                    opened.reader.read_exact(&mut plain).await?;
                    let packet = encrypt(&parcel.key, &plain)?;
                    let req = parcel.request(&client, "put")
                        .header("X-Offset", offset).body(packet);
                    let mut attempt = 0;
                    let next = loop {
                        self.check_pending_file(peer, id, parcel)?;
                        let part = req.try_clone().context("Could not replay upload")?;
                        match response_once(part, 24).await {
                            Ok(bytes) => break std::str::from_utf8(&bytes)?.parse::<u64>()?,
                            Err(err) => {
                                let Some(delay) = retry_delay(&err, attempt) else { return Err(err) };
                                tokio::time::sleep(delay).await;
                                let remote = cursor(begin()).await?;
                                if remote != offset { break remote; }
                                attempt += 1;
                            }
                        }
                    };
                    ensure!(next == offset + n as u64, "Invalid upload receipt");
                    offset = next;
                    progress.update(offset);
                }
            }
            self.check_pending_file(peer, id, parcel)?;
            // Record the originating copy before the offer can reach a peer.
            // A lost receipt is retried by the same loop as mirrored copies.
            self.confirm_upload(parcel).await;
            self.check_pending_file(peer, id, parcel)
        };
        tokio::select! {
            _=cancel.cancelled()=>bail!(Cancelled),
            result=upload=>result.inspect_err(|e|progress.fail(e.to_string()))
        }
    }
    pub(in crate::chat) fn check_pending_file(
        &self,
        peer: EndpointId,
        id: &str,
        parcel: &Parcel,
    ) -> Result<()> {
        let store = self.store.lock().unwrap();
        let h = &store.history;
        ensure!(
            !h.devices.revoked
                && !h.blocked.contains_key(&peer)
                && h.contacts
                    .get(&peer)
                    .is_some_and(|c| c.messages.iter().any(|m| m.outgoing
                        && m.id == id
                        && !m.delivered
                        && m.relay_status.is_none()
                        && m.attachment.as_ref().and_then(|a| a.parcel.as_ref()) == Some(parcel))),
            "File no longer pending"
        );
        Ok(())
    }

    pub(super) async fn collect_cloud(
        &self,
        parcel: &Parcel,
        path: &Path,
        key: &SecretString,
        file: &Attachment,
        peer: EndpointId,
    ) -> Result<()> {
        ensure!(self.relay.is_some(), "Internet mode is off");
        parcel.check_cloud(file.length)?;
        let client = worker::client(&parcel.server, "", None)?;
        let mut staged = sealed::Checkpoint::open(path, peer, file.length, file.hash, key).await?;
        let progress = self
            .transfers
            .start_resumable("Downloading", &file.name, file.length);
        let cancel = progress.token();
        let download = async {
            let mut offset = staged.prefix().0;
            progress.update(offset);
            while offset < file.length {
                let start = offset - offset % BLOCK as u64;
                let n = (file.length - start).min(BLOCK as u64) as usize;
                let mut plain = parcel.part(&client, start, n).await?;
                for chunk in plain[(offset - start) as usize..].chunks_mut(sealed::CHUNK_SIZE) {
                    staged.append(chunk).await?;
                    offset += chunk.len() as u64;
                }
                progress.update(offset);
            }
            if staged.prefix() != (file.length, file.hash) {
                staged.restart().await?;
                bail!("Downloaded file failed verification")
            }
            staged.publish(path).await
        };
        tokio::select! {_=cancel.cancelled()=>bail!(Cancelled),result=download=>result}
    }
}

// A synced outgoing message uses the sent-file vault format on the companion.
// Stream decrypted blocks straight into that vault, verifying the digest before
// publishing. The mirror and foreground paths share the same local file gate.
impl Inner {
    pub(in crate::chat) async fn ensure_sent_file(
        &self,
        peer: EndpointId,
        id: &str,
        file: &Attachment,
    ) -> Result<PathBuf> {
        let path = self.file_path(peer, id, true);
        let gate = self.download_gate(&path);
        let _guard = gate.lock().await;
        if path.is_file() {
            return Ok(path);
        }
        ensure!(
            self.relay.is_some(),
            "Turn on Internet mode or sync with your other device"
        );
        let parcel = file
            .parcel
            .as_ref()
            .context("Sync this file with your other device")?;
        parcel.check_cloud(file.length)?;
        let client = worker::client(&parcel.server, "", None)?;
        let dir = path.parent().context("Missing file directory")?;
        tokio::fs::create_dir_all(dir).await?;
        let temp = NamedTempFile::new_in(dir)?;
        let metadata = Metadata {
            recipient: peer,
            name: file.name.clone(),
            length: file.length,
            hash: file.hash,
        };
        let progress = self.transfers.start("Downloading", &file.name, file.length);
        let cancel = progress.token();
        let (mut sink, source) = tokio::io::duplex(sealed::CHUNK_SIZE);
        let fetch = async move {
            let mut start = 0;
            while start < file.length {
                let n = (file.length - start).min(BLOCK as u64) as usize;
                let plain = parcel.part(&client, start, n).await?;
                sink.write_all(&plain).await?;
                start += n as u64;
            }
            Ok::<_, anyhow::Error>(())
        };
        let seal = vault::seal_with_progress(
            temp.reopen()?,
            source,
            self.file_key.clone(),
            &metadata,
            |n| progress.update(n),
        );
        tokio::select! {
            _=cancel.cancelled()=>bail!(Cancelled),
            result=async{tokio::try_join!(fetch,seal)}=>{result?;}
        }
        ensure!(
            self.attachment(peer, id, true)?.1 == *file,
            "File removed during download"
        );
        temp.as_file().sync_all()?;
        temp.persist_noclobber(&path)?;
        self.file_ready.notify_one();
        Ok(path)
    }
}

#[cfg(test)]
mod retry_tests {
    use super::*;
    #[test]
    fn retries_are_bounded_and_respect_backoff() {
        let busy = anyhow::Error::new(RetryAfter(12));
        assert_eq!(retry_delay(&busy, 1), Some(Duration::from_secs(12)));
        assert!(retry_delay(&busy, 4).is_none());
        assert!(retry_delay(&anyhow::anyhow!("verification failed"), 0).is_none());
    }

    #[tokio::test]
    async fn retries_a_short_part_and_a_service_failure() -> Result<()> {
        use tokio::net::TcpListener;
        let listener = TcpListener::bind("127.0.0.1:0").await?;
        let url = format!("http://{}/", listener.local_addr()?);
        let serve = tokio::spawn(async move {
            for (code, size) in [(503, 0), (200, 12), (200, 64)] {
                let (mut conn, _) = listener.accept().await.unwrap();
                let mut buf = [0; 1024];
                conn.read(&mut buf).await.unwrap();
                let header = format!("HTTP/1.1 {code} Test\r\nConnection: close\r\nContent-Length: {size}\r\n\r\n");
                conn.write_all(header.as_bytes()).await.unwrap();
                conn.write_all(&vec![7;size]).await.unwrap();
            }
        });
        let tls = rustls::ClientConfig::builder_with_provider(iroh::tls::default_provider())
            .with_safe_default_protocol_versions()?
            .with_root_certificates(rustls::RootCertStore::empty())
            .with_no_client_auth();
        let client = reqwest::Client::builder().no_proxy().tls_backend_preconfigured(tls).build()?;
        assert_eq!(response(client.post(url), 64).await?, vec![7;64]);
        serve.await?;
        Ok(())
    }
}
