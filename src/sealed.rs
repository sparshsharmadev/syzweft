use std::{
    fs::{self, OpenOptions},
    io::{self, Read, Write},
    path::{Path, PathBuf},
};

use age::{Decryptor, secrecy::SecretString};
use anyhow::{Context, Result, ensure};
use chacha20poly1305::{Key, KeyInit, Tag, XChaCha20Poly1305, XNonce, aead::AeadInOut};
use iroh::EndpointId;
use sha2::{Digest, Sha256};
use tempfile::NamedTempFile;
use tokio::{
    fs::File,
    io::{AsyncReadExt, AsyncSeekExt, AsyncWriteExt, SeekFrom},
};
use zeroize::Zeroizing;

use crate::{transfer::open_payload, vault};

const MAGIC: &[u8; 8] = b"SZW-RX1\n";
const MAX_ENVELOPE: usize = 4096;
pub const CHUNK_SIZE: usize = 128 * 1024;
const ENVELOPE_BYTES: usize = 32 + 8 + 32;
const RECORD_OVERHEAD: u64 = 24 + 16;
type Hash = [u8; 32];

struct Header {
    cipher: XChaCha20Poly1305,
    length: u64,
    digest: Hash,
}

impl Header {
    async fn create(
        file: &mut File,
        passphrase: &SecretString,
        length: u64,
        digest: Hash,
    ) -> Result<Self> {
        let mut secret = Zeroizing::new([0u8; ENVELOPE_BYTES]);
        getrandom::fill(&mut secret[..32])
            .map_err(|error| anyhow::anyhow!("generate receiver file key: {error}"))?;
        secret[32..40].copy_from_slice(&length.to_be_bytes());
        secret[40..].copy_from_slice(&digest);
        let mut envelope = Vec::new();
        let mut writer =
            vault::passphrase_encryptor(passphrase.clone())?.wrap_output(&mut envelope)?;
        writer.write_all(secret.as_ref())?;
        writer.finish()?;
        ensure!(
            envelope.len() <= MAX_ENVELOPE,
            "receiver key envelope is too large"
        );

        file.write_all(MAGIC).await?;
        file.write_u32(envelope.len() as u32).await?;
        file.write_all(&envelope).await?;
        file.flush().await?;
        Self::decode(&secret)
    }

    async fn read(file: &mut File, passphrase: &SecretString) -> Result<Self> {
        let mut magic = [0; MAGIC.len()];
        file.read_exact(&mut magic)
            .await
            .context("read sealed file signature")?;
        ensure!(&magic == MAGIC, "not a Syzweft sealed file");
        let size = file.read_u32().await? as usize;
        ensure!(size <= MAX_ENVELOPE, "receiver key envelope is too large");
        let mut envelope = vec![0; size];
        file.read_exact(&mut envelope).await?;

        Self::unlock(&envelope, passphrase)
    }

    fn unlock(envelope: &[u8], passphrase: &SecretString) -> Result<Self> {
        let decryptor =
            Decryptor::new(envelope).context("read receiver key envelope")?;
        ensure!(
            decryptor.is_scrypt(),
            "receiver key must be passphrase protected"
        );
        let identity = vault::passphrase_identity(passphrase.clone());
        let mut unlocked = decryptor
            .decrypt(std::iter::once(&identity as &dyn age::Identity))
            .context("unlock sealed file; check the receiver passphrase")?;
        let mut secret = Zeroizing::new([0u8; ENVELOPE_BYTES]);
        unlocked.read_exact(secret.as_mut())?;
        ensure!(
            unlocked.read(&mut [0; 1])? == 0,
            "unexpected data in receiver key envelope"
        );
        Self::decode(&secret)
    }

    fn decode(secret: &[u8; ENVELOPE_BYTES]) -> Result<Self> {
        let key = Zeroizing::new(
            Key::try_from(&secret[..32])
                .ok()
                .context("invalid receiver file key")?,
        );
        Ok(Self {
            cipher: XChaCha20Poly1305::new(&key),
            length: u64::from_be_bytes(secret[32..40].try_into()?),
            digest: secret[40..].try_into()?,
        })
    }

    fn associated_data(&self, offset: u64) -> [u8; 56] {
        let mut data = [0; 56];
        data[..8].copy_from_slice(MAGIC);
        data[8..16].copy_from_slice(&self.length.to_be_bytes());
        data[16..24].copy_from_slice(&offset.to_be_bytes());
        data[24..].copy_from_slice(&self.digest);
        data
    }

    async fn read_chunk(&self, file: &mut File, offset: u64, chunk: &mut [u8]) -> io::Result<()> {
        let mut nonce = XNonce::default();
        let mut tag = Tag::default();
        file.read_exact(nonce.as_mut()).await?;
        file.read_exact(chunk).await?;
        file.read_exact(tag.as_mut()).await?;
        self.authenticate(offset, chunk, nonce, tag)
    }

    fn authenticate(&self, offset: u64, chunk: &mut [u8], nonce: XNonce, tag: Tag) -> io::Result<()> {
        self.cipher
            .decrypt_inout_detached(&nonce, &self.associated_data(offset), chunk.into(), &tag)
            .map_err(|_| {
                io::Error::new(
                    io::ErrorKind::InvalidData,
                    "receiver chunk failed authentication",
                )
            })
    }

    async fn write_chunk(&self, file: &mut File, offset: u64, chunk: &mut [u8]) -> Result<()> {
        let mut nonce = XNonce::default();
        getrandom::fill(nonce.as_mut())
            .map_err(|error| anyhow::anyhow!("generate receiver record nonce: {error}"))?;
        let tag = self
            .cipher
            .encrypt_inout_detached(&nonce, &self.associated_data(offset), chunk.into())
            .map_err(|_| anyhow::anyhow!("encrypt receiver chunk"))?;
        file.write_all(&nonce).await?;
        file.write_all(chunk).await?;
        file.write_all(&tag).await?;
        Ok(())
    }
}

pub struct Checkpoint {
    file: File,
    path: PathBuf,
    header: Header,
    start: u64,
    offset: u64,
    hash: Sha256,
}

impl Checkpoint {
    pub async fn open(
        output: &Path,
        from: EndpointId,
        length: u64,
        digest: Hash,
        passphrase: &SecretString,
    ) -> Result<Self> {
        let name = output.file_name().context("output must name a file")?;
        let mut id = Sha256::new();
        id.update(from.as_bytes());
        id.update(name.as_encoded_bytes());
        let id = base16ct::lower::encode_string(&id.finalize());
        let path = output.with_file_name(format!(".syzweft-{id}.szw.part"));

        ensure!(!output.try_exists()?, "output already exists");
        let (mut file, header) = open_or_create(&path, passphrase, length, digest).await?;
        ensure!(
            header.length == length && header.digest == digest,
            "sealed checkpoint belongs to a different payload; choose another output path"
        );
        let start = file.stream_position().await?;
        let mut checkpoint = Self {
            file,
            path,
            header,
            start,
            offset: 0,
            hash: Sha256::new(),
        };
        checkpoint.scan().await?;
        Ok(checkpoint)
    }

    async fn scan(&mut self) -> Result<()> {
        let on_disk = self.file.metadata().await?.len();
        let mut end = self.start;
        let mut buffer = vec![0; CHUNK_SIZE];
        while end < on_disk && self.offset < self.header.length {
            let size = chunk_size(self.header.length - self.offset);
            let data = &mut buffer[..size];
            match self
                .header
                .read_chunk(&mut self.file, self.offset, data)
                .await
            {
                Ok(()) => {
                    self.hash.update(data);
                    self.offset += size as u64;
                    end += size as u64 + RECORD_OVERHEAD;
                }
                Err(error)
                    if matches!(
                        error.kind(),
                        io::ErrorKind::UnexpectedEof | io::ErrorKind::InvalidData
                    ) =>
                {
                    eprintln!("Discarding the unverified tail of an encrypted checkpoint.");
                    break;
                }
                Err(error) => return Err(error).context("read encrypted checkpoint"),
            }
        }
        if end != on_disk {
            self.file.set_len(end).await?;
        }
        self.file.seek(SeekFrom::Start(end)).await?;
        Ok(())
    }

    pub fn prefix(&self) -> (u64, Hash) {
        (self.offset, self.hash.clone().finalize().into())
    }

    pub async fn restart(&mut self) -> Result<()> {
        self.file.set_len(self.start).await?;
        self.file.seek(SeekFrom::Start(self.start)).await?;
        self.offset = 0;
        self.hash = Sha256::new();
        Ok(())
    }

    pub async fn append(&mut self, chunk: &mut [u8]) -> Result<()> {
        self.hash.update(&*chunk);
        self.header
            .write_chunk(&mut self.file, self.offset, chunk)
            .await?;
        self.offset += chunk.len() as u64;
        Ok(())
    }

    pub async fn publish(mut self, output: &Path) -> Result<()> {
        let (length, digest) = self.prefix();
        ensure!(
            length == self.header.length && digest == self.header.digest,
            "received data does not match the advertised length and SHA-256"
        );
        self.file.flush().await?;
        self.file.sync_all().await?;
        publish_new(&self.path, output).context("publish verified sealed file")
    }
}

pub fn chunk_size(remaining: u64) -> usize {
    remaining.min(CHUNK_SIZE as u64) as usize
}

pub async fn export(input: &Path, output: &Path, passphrase: &SecretString) -> Result<()> {
    ensure!(!output.try_exists()?, "output already exists");
    let temporary = NamedTempFile::new_in(output_directory(output))?;
    let destination = File::from_std(temporary.reopen()?);
    export_to_file(input, destination, passphrase).await?;
    publish_new(temporary.path(), output).context("publish plaintext export")
}

/// Decrypt a sealed `.szw` payload into an open file handle, verifying its SHA-256 digest.
pub async fn export_to_file(
    input: &Path,
    destination: File,
    passphrase: &SecretString,
) -> Result<u64> {
    export_to_file_with_progress(input, destination, passphrase, |_| {}).await
}

pub(crate) async fn export_to_file_with_progress(
    input: &Path,
    mut destination: File,
    passphrase: &SecretString,
    progress: impl Fn(u64),
) -> Result<u64> {
    let length = export_stream(input, &mut destination, passphrase, progress).await?;
    destination.sync_all().await?;
    Ok(length)
}

pub(crate) async fn export_stream(
    input: &Path,
    mut destination: impl tokio::io::AsyncWrite + Unpin,
    passphrase: &SecretString,
    progress: impl Fn(u64),
) -> Result<u64> {
    let mut input = open_payload(input).await?;
    let header = Header::read(&mut input, passphrase).await?;
    let mut offset = 0;
    let mut hash = Sha256::new();
    let mut buffer = vec![0; CHUNK_SIZE];

    while offset < header.length {
        let size = chunk_size(header.length - offset);
        let chunk = &mut buffer[..size];
        header.read_chunk(&mut input, offset, chunk).await?;
        hash.update(&*chunk);
        destination.write_all(chunk).await?;
        offset += size as u64;
        progress(offset);
    }
    ensure!(
        input.read(&mut [0; 1]).await? == 0,
        "unexpected trailing data in sealed file"
    );
    let digest: Hash = hash.finalize().into();
    ensure!(
        digest == header.digest,
        "sealed file does not match its SHA-256"
    );
    destination.flush().await?;
    Ok(header.length)
}

fn output_directory(output: &Path) -> &Path {
    output
        .parent()
        .filter(|path| !path.as_os_str().is_empty())
        .unwrap_or_else(|| Path::new("."))
}

async fn open_or_create(
    path: &Path,
    passphrase: &SecretString,
    length: u64,
    digest: Hash,
) -> Result<(File, Header)> {
    if !path.try_exists()? {
        // Publish the complete key envelope while keeping its original lock.
        let staged = NamedTempFile::new_in(output_directory(path))?;
        let file = staged.reopen()?;
        file.try_lock().context("lock new encrypted checkpoint")?;
        let mut file = File::from_std(file);
        let header = Header::create(&mut file, passphrase, length, digest).await?;
        file.sync_all().await?;
        match publish_new(staged.path(), path) {
            Ok(()) => return Ok((file, header)),
            Err(error) if error.kind() == io::ErrorKind::AlreadyExists => (),
            Err(error) => return Err(error).context("publish new encrypted checkpoint"),
        }
    }

    let mut file = open_locked(path)?;
    let header = Header::read(&mut file, passphrase).await?;
    Ok((file, header))
}

#[cfg(any(target_os = "linux", target_os = "android"))]
pub(crate) fn publish_new(input: &Path, output: &Path) -> io::Result<()> {
    use rustix::fs::{CWD, RenameFlags, renameat_with};
    renameat_with(CWD, input, CWD, output, RenameFlags::NOREPLACE)?;
    Ok(())
}

#[cfg(not(any(target_os = "linux", target_os = "android")))]
pub(crate) fn publish_new(input: &Path, output: &Path) -> io::Result<()> {
    fs::hard_link(input, output)?;
    if let Err(error) = fs::remove_file(input) {
        eprintln!("Saved the destination, but could not remove its temporary link: {error}");
    }
    Ok(())
}

fn open_locked(path: &Path) -> Result<File> {
    if let Ok(metadata) = fs::symlink_metadata(path) {
        ensure!(metadata.is_file(), "checkpoint must be a regular file");
    }
    let mut options = OpenOptions::new();
    options.read(true).write(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options
            .mode(0o600)
            .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK);
    }
    let file = options.open(path).context("open encrypted checkpoint")?;
    file.try_lock().context("checkpoint is already in use")?;
    let metadata = file.metadata()?;
    ensure!(metadata.is_file(), "checkpoint must be a regular file");
    #[cfg(unix)]
    {
        use std::os::unix::fs::MetadataExt;
        ensure!(
            metadata.nlink() == 1,
            "checkpoint is linked to another file"
        );
    }
    Ok(File::from_std(file))
}

/// Seek within a completed receive. Only the record being read is kept in
/// memory, and no bytes from it are exposed before authentication succeeds.
pub(crate) struct RangeReader {
    file: fs::File,
    header: Header,
    base: u64,
    cached: Option<u64>,
    block: Zeroizing<Vec<u8>>,
}

impl RangeReader {
    pub fn open(mut file: fs::File, key: &SecretString, length: u64, digest: Hash) -> Result<Self> {
        use io::Seek;
        let mut magic = [0; MAGIC.len()];
        file.read_exact(&mut magic)?;
        ensure!(&magic == MAGIC, "not a Syzweft sealed file");
        let mut prefix = [0; 4];
        file.read_exact(&mut prefix)?;
        let size = u32::from_be_bytes(prefix) as usize;
        ensure!(size <= MAX_ENVELOPE, "receiver key envelope is too large");
        let mut envelope = vec![0; size];
        file.read_exact(&mut envelope)?;
        let header = Header::unlock(&envelope, key)?;
        ensure!(header.length == length && header.digest == digest, "media metadata changed");
        let base = file.stream_position()?;
        let records = length.div_ceil(CHUNK_SIZE as u64);
        ensure!(file.metadata()?.len() == base + length + records * RECORD_OVERHEAD, "incomplete local media");
        Ok(Self { file, header, base, cached: None, block: Zeroizing::new(vec![0; CHUNK_SIZE]) })
    }

    pub fn read_exact_at(&mut self, mut offset: u64, mut out: &mut [u8]) -> io::Result<()> {
        use io::Seek;
        while !out.is_empty() {
            let index = offset / CHUNK_SIZE as u64;
            let start = index * CHUNK_SIZE as u64;
            let size = chunk_size(self.header.length - start);
            if self.cached != Some(index) {
                self.cached = None;
                let pos = self.base + index * (CHUNK_SIZE as u64 + RECORD_OVERHEAD);
                self.file.seek(SeekFrom::Start(pos))?;
                let mut nonce = XNonce::default();
                let mut tag = Tag::default();
                self.file.read_exact(nonce.as_mut())?;
                self.file.read_exact(&mut self.block[..size])?;
                self.file.read_exact(tag.as_mut())?;
                self.header.authenticate(start, &mut self.block[..size], nonce, tag)?;
                self.cached = Some(index);
            }
            let available = &self.block[(offset - start) as usize..size];
            let count = available.len().min(out.len());
            out[..count].copy_from_slice(&available[..count]);
            offset += count as u64;
            out = &mut out[count..];
        }
        Ok(())
    }
}
