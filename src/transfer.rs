use std::{io::SeekFrom, path::Path, time::Duration};

use age::secrecy::SecretString;

use anyhow::{Context, Result, ensure};
use iroh::{EndpointId, endpoint::Connection};
use sha2::{Digest, Sha256};
use tokio::{
    fs::File,
    io::{AsyncRead, AsyncReadExt, AsyncSeekExt, AsyncWriteExt},
    time::timeout,
};

use crate::{
    CONTROL_TIMEOUT, vault,
    sealed::{self, Checkpoint},
};

type Hash = [u8; 32];
const BUFFER_SIZE: usize = 128 * 1024;
const VERIFY_TIMEOUT: Duration = Duration::from_secs(300);
const SAVED: [u8; 1] = [1];

pub async fn open_payload(path: &Path) -> Result<File> {
    ensure!(
        tokio::fs::metadata(path).await?.is_file(),
        "input must be a regular file"
    );
    File::open(path)
        .await
        .with_context(|| format!("open {}", path.display()))
}

pub async fn fingerprint(file: &mut File) -> Result<(u64, Hash)> {
    let length = file.metadata().await?.len();
    let hash = hash_bytes(file, length).await?.finalize().into();
    file.seek(SeekFrom::Start(0)).await?;
    Ok((length, hash))
}

enum Payload {
    File(File),
    Encrypted(vault::Opened),
}

impl Payload {
    fn reader(&mut self) -> &mut (dyn AsyncRead + Unpin + Send) {
        match self {
            Self::File(file) => file,
            Self::Encrypted(snapshot) => snapshot.reader.as_mut(),
        }
    }

    async fn rewind(&mut self) -> Result<()> {
        match self {
            Self::File(file) => {
                file.seek(SeekFrom::Start(0)).await?;
                Ok(())
            }
            Self::Encrypted(snapshot) => snapshot.rewind().await,
        }
    }
}

pub struct Source {
    payload: Payload,
    length: u64,
    hash: Hash,
}

impl Source {
    pub async fn inspect(mut file: File) -> Result<Self> {
        let (length, hash) = fingerprint(&mut file).await?;
        Ok(Self { payload: Payload::File(file), length, hash })
    }

    pub fn from_encrypted(snapshot: vault::Opened) -> Self {
        let vault::Metadata { length, hash, .. } = snapshot.metadata;
        Self { payload: Payload::Encrypted(snapshot), length, hash }
    }

    pub fn fingerprint(&self) -> (u64, Hash) {
        (self.length, self.hash)
    }

    pub async fn send(self, connection: &Connection) -> Result<()> {
        self.send_with_progress(connection, |_| {}).await
    }

    pub(crate) async fn send_with_progress(mut self, connection: &Connection, progress: impl Fn(u64)) -> Result<()> {
        let (mut outgoing, mut receipt) = connection.open_bi().await?;
        outgoing.write_u64(self.length).await?;
        outgoing.write_all(&self.hash).await?;

        let (offer, remote_hash) = timeout(VERIFY_TIMEOUT, async {
            let offset = receipt.read_u64().await?;
            let mut hash = [0; 32];
            AsyncReadExt::read_exact(&mut receipt, &mut hash).await?;
            Ok::<_, std::io::Error>((offset, hash))
        })
        .await
        .context("receiver did not offer a checkpoint in time")??;
        ensure!(offer <= self.length, "invalid checkpoint offset");

        let local_hash: Hash = hash_bytes(self.payload.reader(), offer).await?.finalize().into();
        let offset = if local_hash == remote_hash {
            offer
        } else {
            eprintln!("Checkpoint did not match the source. Restarting from byte zero.");
            self.payload.rewind().await?;
            0
        };

        outgoing.write_u64(offset).await?;
        let sent = {
            let mut reader = self.payload.reader().take(self.length - offset);
            let mut buffer = vec![0; BUFFER_SIZE];
            let mut count = 0u64;
            progress(offset);
            loop {
                let n = reader.read(&mut buffer).await?;
                if n == 0 { break; }
                outgoing.write_all(&buffer[..n]).await?;
                count += n as u64;
                progress(offset + count);
            }
            count
        };
        ensure!(
            sent == self.length - offset,
            "input was truncated during transfer"
        );
        if let Payload::Encrypted(snapshot) = &mut self.payload {
            let mut end = [0; 1];
            ensure!(
                snapshot.reader.read(&mut end).await? == 0,
                "encrypted snapshot contains unexpected trailing data"
            );
        }
        outgoing.finish()?;

        let answer = receipt.read_to_end(SAVED.len());
        tokio::pin!(answer);
        // QUIC can still be transmitting buffered bytes after finish(). Start
        // the save deadline once those bytes arrive, or accept an earlier receipt.
        let answer = tokio::select! {
            biased;
            receipt = &mut answer => receipt?,
            delivery = outgoing.stopped() => {
                ensure!(delivery?.is_none(), "receiver stopped the transfer");
                timeout(CONTROL_TIMEOUT, &mut answer)
                    .await
                    .context("receiver did not confirm the save in time")??
            }
        };
        ensure!(answer == SAVED, "receiver did not confirm the save");
        eprintln!(
            "Delivered {} bytes ({} reused, {} sent).",
            self.length, offset, sent
        );
        Ok(())
    }
}

pub async fn receive(
    connection: &Connection,
    from: EndpointId,
    output: &Path,
    passphrase: &SecretString,
) -> Result<()> {
    receive_payload(connection, from, output, passphrase, None, None, |_| {}).await?;
    Ok(())
}

pub(crate) async fn receive_attachment(
    connection: &Connection,
    from: EndpointId,
    output: &Path,
    passphrase: &SecretString,
    advertised: (u64, Hash),
    preview: Option<&mut File>,
    progress: impl Fn(u64),
) -> Result<bool> {
    receive_payload(connection, from, output, passphrase, Some(advertised), preview, progress).await
}

async fn receive_payload(
    connection: &Connection,
    from: EndpointId,
    output: &Path,
    passphrase: &SecretString,
    advertised: Option<(u64, Hash)>,
    preview: Option<&mut File>,
    progress: impl Fn(u64),
) -> Result<bool> {
    let (mut receipt, mut incoming) = timeout(CONTROL_TIMEOUT, connection.accept_bi())
        .await
        .context("sender did not open a transfer stream")??;
    let (length, expected) = timeout(CONTROL_TIMEOUT, async {
        let length = incoming.read_u64().await?;
        let mut hash = [0; 32];
        AsyncReadExt::read_exact(&mut incoming, &mut hash).await?;
        Ok::<_, std::io::Error>((length, hash))
    })
    .await
    .context("sender did not declare the payload")??;

    ensure!(
        advertised.is_none_or(|file| file == (length, expected)),
        "attachment bytes do not match the original file offer"
    );
    let mut checkpoint = Checkpoint::open(output, from, length, expected, passphrase).await?;
    let (offer, digest) = checkpoint.prefix();
    receipt.write_u64(offer).await?;
    receipt.write_all(&digest).await?;

    let offset = timeout(VERIFY_TIMEOUT, incoming.read_u64())
        .await
        .context("sender did not select a checkpoint in time")??;
    ensure!(
        offset == 0 || offset == offer,
        "sender did not accept the offered offset"
    );
    if offset == 0 && offer != 0 {
        checkpoint.restart().await?;
    }

    // The viewer owns a private, unpublished scratch file. A resumed transfer
    // has a sealed prefix, so it must use the normal verified local export.
    let mut preview = preview.filter(|_| offset == 0);
    progress(offset);
    let mut remaining = length - offset;
    let mut buffer = vec![0; sealed::CHUNK_SIZE];
    while remaining > 0 {
        let size = sealed::chunk_size(remaining);
        let chunk = &mut buffer[..size];
        AsyncReadExt::read_exact(&mut incoming, chunk)
            .await
            .context("read complete transfer chunk")?;
        // append encrypts in place. Capture the bytes first, but never expose
        // them to a viewer until publish verifies the entire advertised digest.
        if let Some(out) = preview.as_deref_mut() {
            out.write_all(chunk).await?;
        }
        checkpoint.append(chunk).await?;
        remaining -= size as u64;
        progress(length - remaining);
    }
    timeout(CONTROL_TIMEOUT, incoming.read_to_end(0))
        .await
        .context("sender did not finish the transfer")??;
    checkpoint.publish(output).await?;
    receipt.write_all(&SAVED).await?;
    receipt.finish()?;
    eprintln!("Saved {length} verified bytes in sealed file {}.", output.display());
    if let Some(out) = preview {
        out.flush().await?;
        return Ok(true);
    }
    Ok(false)
}

async fn hash_bytes(file: &mut (impl AsyncRead + Unpin + ?Sized), mut remaining: u64) -> Result<Sha256> {
    let mut hash = Sha256::new();
    let mut buffer = vec![0; BUFFER_SIZE];
    while remaining > 0 {
        let capacity = remaining.min(buffer.len() as u64) as usize;
        let read = file.read(&mut buffer[..capacity]).await?;
        ensure!(read != 0, "file was truncated while verifying its bytes");
        hash.update(&buffer[..read]);
        remaining -= read as u64;
    }
    Ok(hash)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;

    #[test]
    fn publication_never_replaces_an_existing_destination() -> Result<()> {
        let dir = tempfile::tempdir()?;
        let checkpoint = dir.path().join("checkpoint");
        let destination = dir.path().join("destination");
        fs::write(&checkpoint, b"verified file")?;
        fs::write(&destination, b"concurrent file")?;

        assert!(sealed::publish_new(&checkpoint, &destination).is_err());
        assert_eq!(fs::read(&destination)?, b"concurrent file");
        assert_eq!(fs::read(&checkpoint)?, b"verified file");

        fs::remove_file(&destination)?;
        sealed::publish_new(&checkpoint, &destination)?;
        assert_eq!(fs::read(&destination)?, b"verified file");
        assert!(!checkpoint.exists());
        Ok(())
    }
}
