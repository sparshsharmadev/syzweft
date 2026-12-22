//! Random access to authenticated local media, shared by the native player
//! and desktop byte-range endpoint. No plaintext video file is materialized.
use super::*;
use std::{
    collections::VecDeque,
    io::{Seek, SeekFrom},
};

trait ReadSeek: Read + Seek + Send {}
impl<T: Read + Seek + Send> ReadSeek for T {}

enum SourceFile {
    Received(sealed::RangeReader),
    Sent { input: Box<dyn ReadSeek>, base: u64 },
}

#[derive(Clone)]
pub struct MediaReader {
    pub mime: &'static str,
    pub length: u64,
    source: Arc<Mutex<SourceFile>>,
}

impl MediaReader {
    /// Blocking. Call from a player callback or a blocking worker.
    pub fn read_at(&self, offset: u64, out: &mut [u8]) -> Result<usize> {
        let n = self.length.saturating_sub(offset).min(out.len() as u64) as usize;
        if n == 0 {
            return Ok(0);
        }
        let mut source = self
            .source
            .lock()
            .map_err(|_| anyhow::anyhow!("media reader unavailable"))?;
        match &mut *source {
            SourceFile::Received(file) => file.read_exact_at(offset, &mut out[..n])?,
            SourceFile::Sent { input, base } => {
                input.seek(SeekFrom::Start(*base + offset))?;
                input.read_exact(&mut out[..n])?;
            }
        }
        Ok(n)
    }
}

// Keep frequently used envelopes unlocked only for this chat session. Serialize
// cold opens to bound peak memory when several posters are missing at once.
#[derive(Default)]
pub(in crate::chat) struct Readers(AsyncMutex<VecDeque<(PathBuf, [u8; 32], MediaReader)>>);

impl Chat {
    pub async fn open_media(&self, req: PreviewRequest) -> Result<MediaReader> {
        let (file, path, key) = self.media_source(&req)?;
        let mime = file.reader_type(&req)?;
        #[cfg(any(unix, windows))]
        if key.is_none() && !req.local_only && !is_hex_id(&req.target) && !path.is_file() {
            self.inner.ensure_sent_file(req.target.parse()?, &req.id, &file).await?;
        }
        if key.is_some() && !tokio::fs::try_exists(&path).await? {
            ensure!(!req.local_only, "tap to download this attachment");
            if is_hex_id(&req.target) {
                self.download_group(
                    &req.target,
                    req.author.context("select the sender")?,
                    &req.id,
                )
                .await?;
            } else {
                self.download(req.target.parse()?, &req.id).await?;
            }
        }
        let mut recent = self.readers.0.lock().await;
        let length = file.length;
        let digest = file.hash;
        let input = transfer::open_payload(&path).await?.into_std().await;
        if let Some(i) = recent
            .iter()
            .position(|(p, h, r)| p == &path && *h == digest && r.length == length)
        {
            let entry = recent.remove(i).unwrap();
            let reader = entry.2.clone();
            recent.push_front(entry);
            return Ok(reader);
        }
        let sent_key = self.inner.file_key.clone();
        let source = tokio::task::spawn_blocking(move || -> Result<_> {
            Ok(if let Some(key) = key {
                SourceFile::Received(sealed::RangeReader::open(input, &key, length, digest)?)
            } else {
                let (input, base) = vault::open_seekable(input, sent_key, length, digest)?;
                SourceFile::Sent {
                    input: Box::new(input),
                    base,
                }
            })
        })
        .await??;
        let reader = MediaReader {
            mime,
            length,
            source: Arc::new(Mutex::new(source)),
        };
        recent.push_front((path, digest, reader.clone()));
        recent.truncate(8);
        Ok(reader)
    }
}
