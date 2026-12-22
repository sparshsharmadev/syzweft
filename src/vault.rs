use std::{fs::File as StdFile, io, path::PathBuf};

use age::{
    Decryptor, Encryptor, scrypt,
    secrecy::{ExposeSecret, SecretString},
};
use anyhow::{Context, Result, ensure};
use iroh::EndpointId;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use tokio::{
    fs::File,
    io::{AsyncRead, AsyncReadExt, AsyncWriteExt, BufReader},
};
use tokio_util::compat::{
    FuturesAsyncReadCompatExt, FuturesAsyncWriteCompatExt, TokioAsyncReadCompatExt,
    TokioAsyncWriteCompatExt,
};

use crate::transfer::open_payload;

const SCRYPT_LOG_N: u8 = 17;
const MAX_HEADER: usize = 16 * 1024;

#[derive(Debug, Deserialize, Serialize, PartialEq, Eq)]
pub struct Metadata {
    pub recipient: EndpointId,
    pub name: String,
    pub length: u64,
    pub hash: [u8; 32],
}

pub fn read_passphrase(from_stdin: bool, confirm: bool, purpose: &str) -> Result<SecretString> {
    let passphrase = if from_stdin {
        let mut line = String::new();
        io::stdin().read_line(&mut line).context("read passphrase from stdin")?;
        if line.ends_with('\n') {
            line.pop();
            if line.ends_with('\r') {
                line.pop();
            }
        }
        SecretString::from(line)
    } else {
        SecretString::from(rpassword::prompt_password(format!("{purpose} passphrase: "))
            .context("read a passphrase from the terminal")?)
    };
    ensure!(!passphrase.expose_secret().is_empty(), "enter a nonempty passphrase");
    if confirm && !from_stdin {
        let repeated = SecretString::from(rpassword::prompt_password(format!("Repeat {purpose} passphrase: "))
            .context("confirm outbox passphrase")?);
        ensure!(
            passphrase.expose_secret() == repeated.expose_secret(),
            "passphrases did not match"
        );
    }
    Ok(passphrase)
}

pub fn passphrase_encryptor(passphrase: SecretString) -> Result<Encryptor> {
    let mut recipient = scrypt::Recipient::new(passphrase);
    recipient.set_work_factor(SCRYPT_LOG_N);
    Encryptor::with_recipients(std::iter::once(&recipient as &dyn age::Recipient))
        .context("create passphrase-encrypted file")
}

pub fn passphrase_identity(passphrase: SecretString) -> scrypt::Identity {
    let mut identity = scrypt::Identity::new(passphrase);
    identity.set_max_work_factor(SCRYPT_LOG_N);
    identity
}

pub async fn seal(
    output: StdFile,
    input: File,
    passphrase: SecretString,
    metadata: &Metadata,
) -> Result<()> {
    seal_with_progress(output, input, passphrase, metadata, |_| {}).await
}

pub(crate) async fn seal_with_progress(
    output: StdFile,
    input: impl AsyncRead + Unpin,
    passphrase: SecretString,
    metadata: &Metadata,
    progress: impl Fn(u64),
) -> Result<()> {
    let header = serde_json::to_vec(metadata)?;
    ensure!(header.len() <= MAX_HEADER, "outbox metadata is too large");
    let mut encrypted = passphrase_encryptor(passphrase)?
        .wrap_async_output(File::from_std(output).compat_write())
        .await?
        .compat_write();
    encrypted.write_u32(header.len() as u32).await?;
    encrypted.write_all(&header).await?;

    let mut input = input.take(metadata.length);
    let mut hash = Sha256::new();
    let mut count = 0;
    let mut buffer = vec![0; 128 * 1024];
    loop {
        let read = input.read(&mut buffer).await?;
        if read == 0 {
            break;
        }
        encrypted.write_all(&buffer[..read]).await?;
        hash.update(&buffer[..read]);
        count += read as u64;
        progress(count);
    }
    let hash: [u8; 32] = hash.finalize().into();
    ensure!(
        count == metadata.length && hash == metadata.hash,
        "source changed during queueing"
    );
    encrypted.shutdown().await.context("finish encrypted outbox snapshot")?;
    Ok(())
}

type Reader = Box<dyn AsyncRead + Unpin + Send>;

pub struct Opened {
    path: PathBuf,
    passphrase: SecretString,
    pub metadata: Metadata,
    pub reader: Reader,
}

impl Opened {
    pub async fn open(path: PathBuf, passphrase: SecretString) -> Result<Self> {
        let input = open_payload(&path).await?;
        let decryptor = Decryptor::new_async_buffered(BufReader::new(input).compat())
            .await
            .context("read encrypted outbox snapshot")?;
        ensure!(decryptor.is_scrypt(), "outbox snapshot must use passphrase encryption");
        let identity = passphrase_identity(passphrase.clone());
        let mut reader = decryptor
            .decrypt_async(std::iter::once(&identity as &dyn age::Identity))
            .context("unlock outbox snapshot; check the passphrase")?
            .compat();
        let size = reader.read_u32().await? as usize;
        ensure!(size <= MAX_HEADER, "outbox metadata is too large");
        let mut header = vec![0; size];
        reader.read_exact(&mut header).await?;
        let metadata = serde_json::from_slice(&header).context("read protected outbox metadata")?;
        Ok(Self {
            path,
            passphrase,
            metadata,
            reader: Box::new(reader),
        })
    }

    pub async fn rewind(&mut self) -> Result<()> {
        let reopened = Self::open(self.path.clone(), self.passphrase.clone()).await?;
        ensure!(reopened.metadata == self.metadata, "outbox snapshot changed while sending");
        self.reader = reopened.reader;
        Ok(())
    }
}

/// Open an existing snapshot for authenticated, seekable playback. Offsets in
/// age's plaintext stream include the protected metadata prefix.
pub(crate) fn open_seekable(
    input: StdFile,
    passphrase: SecretString,
    length: u64,
    hash: [u8; 32],
) -> Result<(impl io::Read + io::Seek + Send, u64)> {
    use io::{Read, Seek, SeekFrom};
    let decryptor = Decryptor::new_buffered(io::BufReader::new(input))?;
    ensure!(decryptor.is_scrypt(), "expected encrypted outbox snapshot");
    let identity = passphrase_identity(passphrase);
    let mut reader = decryptor.decrypt(std::iter::once(&identity as &dyn age::Identity))?;
    let mut prefix = [0; 4];
    reader.read_exact(&mut prefix)?;
    let size = u32::from_be_bytes(prefix) as usize;
    ensure!(size <= MAX_HEADER, "outbox metadata is too large");
    let mut header = vec![0; size];
    reader.read_exact(&mut header)?;
    let metadata: Metadata = serde_json::from_slice(&header)?;
    ensure!(metadata.length == length && metadata.hash == hash, "media metadata changed");
    let base = 4 + size as u64;
    ensure!(reader.seek(SeekFrom::End(0))? == base + length, "invalid snapshot length");
    Ok((reader, base))
}
