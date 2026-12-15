use std::{
    fs::{self, File},
    path::{Path, PathBuf},
};

use age::secrecy::SecretString;
use anyhow::{Context, Result, ensure};
use iroh::EndpointId;
use serde::{Deserialize, Serialize};
use tempfile::{Builder, NamedTempFile};

use crate::{
    transfer::{Source, fingerprint, open_payload},
    vault,
};

const JOB_PREFIX: &str = "job-";
const ID_LENGTH: usize = 16;
const ENTRY: &str = "entry.json";
const PAYLOAD: &str = "payload";

#[derive(Deserialize, Serialize)]
struct Entry {
    to: EndpointId,
    delivered: bool,
    #[serde(flatten)]
    storage: Storage,
}

#[derive(Deserialize, Serialize)]
#[serde(untagged)]
enum Storage {
    Encrypted { format: EncryptedFormat },
    Legacy { name: String, length: u64, hash: [u8; 32] },
}

#[derive(Deserialize, Serialize)]
enum EncryptedFormat {
    #[serde(rename = "age-v1")]
    AgeV1,
}

#[derive(Serialize)]
pub struct JobSummary {
    pub id: String,
    pub to: EndpointId,
    pub delivered: bool,
    pub format: &'static str,
    pub name: Option<String>,
    pub length: Option<u64>,
}

/// Queue an already-opened payload file into the encrypted outbox.
pub async fn queue_file(
    state: &Path,
    to: EndpointId,
    name: &str,
    mut source: tokio::fs::File,
    passphrase: SecretString,
) -> Result<String> {
    let root = state.join("outbox");
    fs::create_dir_all(&root)?;

    let mut builder = Builder::new();
    builder.prefix(JOB_PREFIX).rand_bytes(ID_LENGTH);
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        builder.permissions(fs::Permissions::from_mode(0o700));
    }
    let job = builder.tempdir_in(&root)?;
    let id = job
        .path()
        .file_name()
        .and_then(|name| name.to_str())
        .context("invalid generated job ID")?
        .to_owned();

    let (length, hash) = fingerprint(&mut source).await?;
    let protected = vault::Metadata {
        recipient: to,
        name: name.to_owned(),
        length,
        hash,
    };
    let partial = NamedTempFile::new_in(job.path())?;
    vault::seal(partial.reopen()?, source, passphrase, &protected).await?;
    partial.as_file().sync_all()?;
    partial.persist_noclobber(job.path().join(PAYLOAD))?;

    File::create(job.path().join("lock"))?;
    let entry = Entry {
        to,
        delivered: false,
        storage: Storage::Encrypted { format: EncryptedFormat::AgeV1 },
    };
    save_entry(job.path(), &entry)?;
    let _ = job.keep();
    Ok(id)
}

pub async fn queue(
    state: &Path,
    to: EndpointId,
    input: &Path,
    passphrase: SecretString,
) -> Result<String> {
    let source = open_payload(input).await?;
    let name = input
        .file_name()
        .context("input must name a file")?
        .to_string_lossy()
        .into_owned();
    queue_file(state, to, &name, source, passphrase).await
}

pub fn summaries(state: &Path) -> Result<Vec<JobSummary>> {
    let directory = match state.join("outbox").read_dir() {
        Ok(directory) => Some(directory),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => None,
        Err(error) => return Err(error).context("read outbox"),
    };
    let mut entries = Vec::new();
    for item in directory.into_iter().flatten() {
        let item = item?;
        let id = item.file_name();
        let Some(id) = id.to_str().filter(|id| valid_id(id)) else {
            continue;
        };
        match read_entry(&item.path()) {
            Ok(entry) => entries.push((id.to_owned(), entry)),
            // A concurrent queue command has not published this job yet.
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => (),
            Err(error) => return Err(error).with_context(|| format!("read outbox job {id}")),
        }
    }
    entries.sort_unstable_by(|left, right| left.0.cmp(&right.0));
    Ok(entries
        .into_iter()
        .map(|(id, entry)| match entry.storage {
            Storage::Encrypted { .. } => JobSummary {
                id,
                to: entry.to,
                delivered: entry.delivered,
                format: "encrypted",
                name: None,
                length: None,
            },
            Storage::Legacy { name, length, .. } => JobSummary {
                id,
                to: entry.to,
                delivered: entry.delivered,
                format: "legacy plaintext",
                name: Some(name),
                length: Some(length),
            },
        })
        .collect())
}

pub fn list(state: &Path) -> Result<()> {
    let entries = summaries(state)?;
    if entries.is_empty() {
        println!("Outbox is empty.");
    }
    for item in entries {
        let status = if item.delivered { "delivered" } else { "pending" };
        if item.format == "encrypted" {
            println!("{}\t{status}\t{}\tencrypted", item.id, item.to);
        } else {
            println!(
                "{}\t{status}\t{} bytes\t{}\t{:?}\tlegacy plaintext",
                item.id,
                item.length.unwrap_or(0),
                item.to,
                item.name.as_deref().unwrap_or("")
            );
        }
    }
    Ok(())
}

pub struct Job {
    dir: PathBuf,
    entry: Entry,
    _lock: File,
}

impl Job {
    pub fn open(state: &Path, id: &str) -> Result<Self> {
        ensure!(valid_id(id), "invalid outbox job ID");
        let dir = state.join("outbox").join(id);
        let lock = File::options()
            .read(true)
            .write(true)
            .open(dir.join("lock"))
            .with_context(|| format!("open outbox job {id}"))?;
        lock.try_lock().context("outbox job is already in use")?;
        let entry = read_entry(&dir).with_context(|| format!("read outbox job {id}"))?;
        ensure!(!entry.delivered, "outbox job was already delivered");
        Ok(Self {
            dir,
            entry,
            _lock: lock,
        })
    }

    pub fn recipient(&self) -> EndpointId {
        self.entry.to
    }

    pub async fn source(&self, passphrase_stdin: bool) -> Result<Source> {
        let path = self.dir.join(PAYLOAD);
        match &self.entry.storage {
            Storage::Encrypted { .. } => {
                let passphrase = vault::read_passphrase(passphrase_stdin, false, "Outbox")?;
                self.unlock_encrypted(&path, passphrase).await
            }
            Storage::Legacy { length, hash, .. } => {
                self.open_legacy(&path, *length, *hash).await
            }
        }
    }

    pub async fn source_with(&self, passphrase: Option<SecretString>) -> Result<Source> {
        let path = self.dir.join(PAYLOAD);
        match &self.entry.storage {
            Storage::Encrypted { .. } => {
                let passphrase = passphrase.context("enter the outbox passphrase")?;
                self.unlock_encrypted(&path, passphrase).await
            }
            Storage::Legacy { length, hash, .. } => {
                self.open_legacy(&path, *length, *hash).await
            }
        }
    }

    async fn unlock_encrypted(&self, path: &Path, passphrase: SecretString) -> Result<Source> {
        let snapshot = vault::Opened::open(path.to_path_buf(), passphrase).await?;
        ensure!(
            snapshot.metadata.recipient == self.entry.to,
            "queued snapshot does not match the recorded recipient"
        );
        Ok(Source::from_encrypted(snapshot))
    }

    async fn open_legacy(&self, path: &Path, length: u64, hash: [u8; 32]) -> Result<Source> {
        let source = Source::inspect(open_payload(path).await?).await?;
        ensure!(
            source.fingerprint() == (length, hash),
            "queued bytes no longer match the original snapshot"
        );
        Ok(source)
    }

    pub fn mark_delivered(mut self) -> Result<()> {
        self.entry.delivered = true;
        save_entry(&self.dir, &self.entry)
            .context("receiver confirmed delivery, but saving the outbox status failed")?;
        if let Err(error) = fs::remove_file(self.dir.join(PAYLOAD)) {
            eprintln!("Delivery recorded, but could not remove the queued copy: {error}");
        }
        Ok(())
    }
}

fn valid_id(id: &str) -> bool {
    id.strip_prefix(JOB_PREFIX).is_some_and(|suffix| {
        suffix.len() == ID_LENGTH && suffix.bytes().all(|byte| byte.is_ascii_alphanumeric())
    })
}

fn read_entry(dir: &Path) -> std::io::Result<Entry> {
    let file = File::open(dir.join(ENTRY))?;
    Ok(serde_json::from_reader(std::io::BufReader::new(file))?)
}

fn save_entry(dir: &Path, entry: &Entry) -> Result<()> {
    let mut next = NamedTempFile::new_in(dir)?;
    serde_json::to_writer(&mut next, entry)?;
    next.as_file().sync_all()?;
    next.persist(dir.join(ENTRY))?;
    Ok(())
}
