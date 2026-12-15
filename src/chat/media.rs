use super::*;
use base64::{Engine, engine::general_purpose::STANDARD};
use std::{collections::VecDeque, io::Seek};
use tokio::io::AsyncReadExt;

const MAX_NOTE: usize = 1_250_000;
const SIGNAL_LIFETIME: Duration = Duration::from_secs(45);

#[derive(Clone, Copy, Debug, Deserialize, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum AudioFormat {
    Webm,
    Ogg,
    Mp4,
}

impl AudioFormat {
    fn extension(self) -> &'static str {
        match self {
            Self::Webm => "webm",
            Self::Ogg => "ogg",
            Self::Mp4 => "m4a",
        }
    }

    fn mime(self) -> &'static str {
        match self {
            Self::Webm => "audio/webm",
            Self::Ogg => "audio/ogg",
            Self::Mp4 => "audio/mp4",
        }
    }
}

#[derive(Clone, Copy, Debug, Deserialize, PartialEq, Eq, Serialize)]
pub struct VoiceNote {
    pub format: AudioFormat,
    pub duration_ms: u32,
}

impl Attachment {
    pub(super) fn validate(&self) -> Result<()> {
        validate_name(&self.name)?;
        if let Some(voice) = self.voice {
            ensure!(
                self.length > 0
                    && self.length <= MAX_NOTE as u64
                    && (1..=121_000).contains(&voice.duration_ms),
                "invalid voice note size or duration"
            );
        }
        Ok(())
    }
}

#[derive(Clone, Deserialize, Serialize)]
#[serde(tag = "kind", rename_all = "snake_case")]
pub enum CallSignal {
    Invite { video: bool },
    Join,
    Present,
    Offer { sdp: String },
    Answer { sdp: String },
    Leave,
}

impl CallSignal {
    fn validate(&self) -> Result<()> {
        if let Self::Offer { sdp } | Self::Answer { sdp } = self {
            ensure!(
                !sdp.is_empty() && sdp.len() <= 20 * 1024,
                "invalid call description size"
            );
        }
        Ok(())
    }
}

#[derive(Serialize)]
pub struct CallRoom {
    pub(super) local: EndpointId,
    label: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    avatar: Option<String>,
    pub(super) group: Option<String>,
    pub(super) revision: u64,
    pub(super) peers: Vec<EndpointId>,
}

#[derive(Clone, Serialize)]
pub(super) struct CallEvent {
    from: EndpointId,
    label: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    avatar: Option<String>,
    call: String,
    group: Option<String>,
    revision: u64,
    signal: CallSignal,
}

#[derive(Default)]
pub(super) struct CallInbox {
    events: VecDeque<(Duration, CallEvent)>,
    invitations: VecDeque<(Duration, EndpointId, String)>,
}

impl CallInbox {
    fn prune(&mut self, clock: Duration) {
        self.events
            .retain(|(at, _)| clock.saturating_sub(*at) < SIGNAL_LIFETIME);
        self.invitations
            .retain(|(at, _, _)| clock.saturating_sub(*at) < SIGNAL_LIFETIME);
    }

    fn record(&mut self, clock: Duration, event: CallEvent) -> bool {
        self.prune(clock);
        let ringing = if matches!(event.signal, CallSignal::Invite { .. }) {
            if self
                .invitations
                .iter()
                .any(|(_, from, id)| *from == event.from && id == &event.call)
            {
                return false;
            }
            if self.invitations.len() >= 128 {
                self.invitations.pop_front();
            }
            self.invitations
                .push_back((clock, event.from, event.call.clone()));
            true
        } else {
            if matches!(event.signal, CallSignal::Leave) {
                self.events.retain(|(_, other)| {
                    !(other.call == event.call
                        && other.from == event.from
                        && matches!(other.signal, CallSignal::Invite { .. }))
                });
            }
            false
        };
        if self.events.len() >= 128 {
            self.events.pop_front();
        }
        self.events.push_back((clock, event));
        ringing
    }
}

impl Chat {
    pub fn call_room(&self, target: &str) -> Result<CallRoom> {
        let local = self.inner.endpoint.id();
        let store = self.inner.store.lock().unwrap();
        if is_hex_id(target) {
            let (label, revision, peers) = store.history.call_members(target, local)?;
            ensure!(
                (2..=6).contains(&peers.len()),
                "this call supports 2 to 6 group members"
            );
            Ok(CallRoom {
                local,
                label,
                avatar: None,
                revision,
                group: Some(target.to_owned()),
                peers: peers.into_iter().filter(|peer| *peer != local).collect(),
            })
        } else {
            let peer = target.parse().context("select a contact to call")?;
            ensure!(peer != local, "cannot call this device");
            ensure!(
                !store.history.blocked.contains_key(&peer),
                "unblock this contact before calling"
            );
            let contact = store
                .history
                .contacts
                .get(&peer)
                .context("contact not found")?;
            Ok(CallRoom {
                local,
                label: contact.label.clone(),
                avatar: contact.profile.as_ref().and_then(|p| p.avatar.clone()),
                group: None,
                revision: 0,
                peers: vec![peer],
            })
        }
    }

    pub async fn signal_call(
        &self,
        to: EndpointId,
        call: &str,
        group: Option<String>,
        revision: u64,
        signal: CallSignal,
    ) -> Result<()> {
        ensure!(is_hex_id(call), "invalid call ID");
        signal.validate()?;
        let address = {
            let mut store = self.inner.store.lock().unwrap();
            let (address, label) =
                self.inner
                    .call_address(&store.history, to, group.as_deref(), revision)?;
            let target = group.clone().unwrap_or_else(|| to.to_string());
            store.record_call(target, label, call, &signal, true)?;
            if matches!(signal, CallSignal::Leave | CallSignal::Join) {
                self.inner.calls.lock().unwrap().events.retain(|(_, e)| {
                    !(e.call == call
                        && e.from == to
                        && e.group == group
                        && matches!(e.signal, CallSignal::Invite { .. }))
                });
            }
            address
        };
        let request = Request::Call {
            call: call.to_owned(),
            group,
            revision,
            signal,
        };
        ensure!(
            serde_json::to_vec(&request)?.len() <= MAX_FRAME,
            "call signal is too large"
        );
        ensure!(
            matches!(self.inner.request(address, request).await?, Receipt::Saved),
            "the other device is not accepting calls for this conversation"
        );
        Ok(())
    }

    pub(super) fn call_events(&self, drain: bool) -> Result<serde_json::Value> {
        let mut inbox = self.inner.calls.lock().unwrap();
        inbox.prune(self.inner.started.elapsed());
        if drain {
            let items: Vec<_> = inbox.events.drain(..).map(|(_, event)| event).collect();
            Ok(serde_json::to_value(items)?)
        } else {
            Ok(serde_json::to_value(inbox.events.iter().find_map(
                |(_, event)| matches!(event.signal, CallSignal::Invite { .. }).then_some(event),
            ))?)
        }
    }

    pub(super) async fn send_voice(
        &self,
        target: &str,
        voice: VoiceNote,
        data: &str,
    ) -> Result<String> {
        ensure!(
            data.len() <= MAX_NOTE.div_ceil(3) * 4,
            "voice note is too large"
        );
        ensure!(
            (1..=121_000).contains(&voice.duration_ms),
            "voice notes are limited to two minutes"
        );
        let bytes = Zeroizing::new(STANDARD.decode(data).context("read voice note")?);
        ensure!(
            !bytes.is_empty() && bytes.len() <= MAX_NOTE,
            "invalid voice note size"
        );
        let mut file = tempfile::tempfile_in(
            self.inner
                .file_root
                .parent()
                .context("missing chat directory")?,
        )?;
        file.write_all(&bytes)?;
        file.rewind()?;
        let file = tokio::fs::File::from_std(file);
        let name = format!("Voice note.{}", voice.format.extension());
        if is_hex_id(target) {
            self.attach_group_media(target, &name, file, Some(voice))
                .await
        } else {
            self.attach_media(target.parse()?, &name, file, Some(voice))
                .await
        }
    }

    pub(super) async fn play_voice(
        &self,
        target: &str,
        author: Option<EndpointId>,
        id: &str,
        outgoing: bool,
    ) -> Result<serde_json::Value> {
        let local = self.inner.endpoint.id();
        let (attachment, bytes) = if is_hex_id(target) {
            let author = author.context("group voice note needs its sender")?;
            let attachment = self.inner.media_group_offer(target, author, id)?;
            ensure!(attachment.voice.is_some(), "message is not a voice note");
            let bytes = if author == local {
                self.inner
                    .read_outgoing_voice(
                        self.inner.group_file_path(target, author, id, true),
                        &attachment,
                    )
                    .await?
            } else {
                let path = self.download_group(target, author, id).await?;
                read_voice_cache(&path, &self.inner.group_file_key(target, author, id)).await?
            };
            (attachment, bytes)
        } else {
            let peer = target.parse()?;
            let outgoing = outgoing || peer == local;
            let (_, attachment) = self.inner.attachment(peer, id, outgoing)?;
            ensure!(attachment.voice.is_some(), "message is not a voice note");
            let bytes = if outgoing {
                self.inner
                    .read_outgoing_voice(self.inner.file_path(peer, id, true), &attachment)
                    .await?
            } else {
                let path = self.download(peer, id).await?;
                read_voice_cache(&path, &self.inner.incoming_file_key(peer, id)).await?
            };
            (attachment, bytes)
        };
        Ok(
            serde_json::json!({ "mime": attachment.voice.unwrap().format.mime(), "data": STANDARD.encode(&*bytes) }),
        )
    }
}

async fn read_voice_cache(path: &Path, key: &SecretString) -> Result<Zeroizing<Vec<u8>>> {
    let mut file = tempfile::tempfile_in(path.parent().context("missing cache directory")?)?;
    sealed::export_to_file(path, tokio::fs::File::from_std(file.try_clone()?), key).await?;
    file.rewind()?;
    let mut bytes = Zeroizing::new(Vec::new());
    file.take((MAX_NOTE + 1) as u64).read_to_end(&mut bytes)?;
    ensure!(bytes.len() <= MAX_NOTE, "voice note is too large");
    Ok(bytes)
}

impl Inner {
    pub(super) fn accept_call(
        &self,
        store: &mut Store,
        from: EndpointId,
        call: String,
        group: Option<String>,
        revision: u64,
        signal: CallSignal,
    ) -> Result<Receipt> {
        ensure!(is_hex_id(&call), "invalid call ID");
        signal.validate()?;
        let (_, label) = self.call_address(&store.history, from, group.as_deref(), revision)?;
        let avatar = if group.is_none() {
            store
                .history
                .contacts
                .get(&from)
                .and_then(|c| c.profile.as_ref())
                .and_then(|p| p.avatar.clone())
        } else {
            None
        };
        store.record_call(
            group.clone().unwrap_or_else(|| from.to_string()),
            label.clone(),
            &call,
            &signal,
            false,
        )?;
        let event = CallEvent {
            from,
            label,
            avatar,
            call,
            group,
            revision,
            signal,
        };
        if self
            .calls
            .lock()
            .unwrap()
            .record(self.started.elapsed(), event)
        {
            let _ = self.notices.try_send(Notice::Call);
        }
        Ok(Receipt::Saved)
    }

    pub(super) fn call_address(
        &self,
        history: &History,
        peer: EndpointId,
        group: Option<&str>,
        revision: u64,
    ) -> Result<(EndpointAddr, String)> {
        let local = self.endpoint.id();
        ensure!(local != peer, "cannot call this device");
        if let Some(group) = group {
            return history.call_group_peer(group, local, peer, revision);
        }
        ensure!(!history.blocked.contains_key(&peer), "contact is blocked");
        let contact = history
            .contacts
            .get(&peer)
            .context("caller is not a contact")?;
        Ok((contact.address.clone(), contact.label.clone()))
    }

    async fn read_outgoing_voice(
        &self,
        path: PathBuf,
        file: &Attachment,
    ) -> Result<Zeroizing<Vec<u8>>> {
        let opened = Opened::open(path, self.file_key.clone()).await?;
        ensure!(
            opened.metadata.length == file.length && opened.metadata.hash == file.hash,
            "voice note metadata changed"
        );
        let mut bytes = Zeroizing::new(Vec::new());
        opened
            .reader
            .take((MAX_NOTE + 1) as u64)
            .read_to_end(&mut bytes)
            .await?;
        ensure!(
            bytes.len() as u64 == file.length
                && <[u8; 32]>::from(Sha256::digest(&*bytes)) == file.hash,
            "voice note verification failed"
        );
        Ok(bytes)
    }
}

// Only local summaries go into encrypted history. Never persist SDP or ICE credentials.
#[derive(Clone, Deserialize, Serialize)]
pub(super) struct CallRecord {
    pub(super) target: String,
    label: String,
    id: String,
    time: u64,
    video: bool,
    outgoing: bool,
    answered: bool,
    declined: bool,
}

impl Store {
    pub(super) fn record_call(
        &mut self,
        target: String,
        label: String,
        id: &str,
        signal: &CallSignal,
        sending: bool,
    ) -> Result<()> {
        let current = self
            .history
            .calls
            .iter()
            .position(|c| c.target == target && c.id == id);
        let mut next = match (current, signal) {
            (None, CallSignal::Invite { video }) => {
                let mut next = self.history.clone();
                next.calls.insert(
                    0,
                    CallRecord {
                        target,
                        label,
                        id: id.into(),
                        time: now(),
                        video: *video,
                        outgoing: sending,
                        answered: false,
                        declined: false,
                    },
                );
                next
            }
            (Some(i), CallSignal::Join | CallSignal::Leave) => {
                let c = &self.history.calls[i];
                if c.outgoing == sending || c.answered || c.declined {
                    return Ok(());
                }
                let mut next = self.history.clone();
                next.calls[i].answered = matches!(signal, CallSignal::Join);
                next.calls[i].declined = !next.calls[i].answered;
                next
            }
            _ => return Ok(()),
        };
        next.calls.truncate(100);
        self.save(next)
    }
}

#[derive(Deserialize)]
pub struct PreviewRequest {
    target: String,
    id: String,
    author: Option<EndpointId>,
    outgoing: bool,
    #[serde(default)]
    allow_large: bool,
}

impl Attachment {
    fn preview_type(&self, allow_large: bool) -> Result<&'static str> {
        ensure!(
            self.voice.is_none() && self.length > 0,
            "not a photo or video"
        );
        ensure!(
            allow_large || self.length <= 16 * 1024 * 1024,
            "tap to load large media"
        );
        ensure!(
            self.length <= 1024 * 1024 * 1024,
            "save this file to view it"
        );
        Ok(
            match self
                .name
                .rsplit_once('.')
                .context("missing format")?
                .1
                .to_ascii_lowercase()
                .as_str()
            {
                "jpg" | "jpeg" => "image/jpeg",
                "png" => "image/png",
                "gif" => "image/gif",
                "webp" => "image/webp",
                "mp4" => "video/mp4",
                "webm" => "video/webm",
                "mov" => "video/quicktime",
                "mkv" => "video/x-matroska",
                _ => bail!("unsupported media"),
            },
        )
    }
}

impl Chat {
    /// The caller owns a private scratch descriptor. Publish it only after authentication.
    pub async fn media_preview(
        &self,
        req: PreviewRequest,
        mut out: tokio::fs::File,
    ) -> Result<(&'static str, u64)> {
        use tokio::io::AsyncWriteExt;
        let PreviewRequest {
            target,
            author,
            id,
            outgoing,
            allow_large,
        } = req;
        let (file, path, key) = if is_hex_id(&target) {
            let sender = author.context("select the sender")?;
            ensure!(
                outgoing == (sender == self.inner.endpoint.id()),
                "wrong sender"
            );
            let file = self.inner.media_group_offer(&target, sender, &id)?;
            file.preview_type(allow_large)?;
            if outgoing {
                (
                    file,
                    self.inner.group_file_path(&target, sender, &id, true),
                    None,
                )
            } else {
                (
                    file,
                    self.download_group(&target, sender, &id).await?,
                    Some(self.inner.group_file_key(&target, sender, &id)),
                )
            }
        } else {
            let peer = target.parse()?;
            let outgoing = outgoing || peer == self.inner.endpoint.id();
            let (_, file) = self.inner.attachment(peer, &id, outgoing)?;
            file.preview_type(allow_large)?;
            if outgoing {
                (file, self.inner.file_path(peer, &id, true), None)
            } else {
                (
                    file,
                    self.download(peer, &id).await?,
                    Some(self.inner.incoming_file_key(peer, &id)),
                )
            }
        };
        let progress = self
            .inner
            .transfers
            .start("Opening", &file.name, file.length);
        let cancel = progress.token();
        let result: Result<u64> = if let Some(key) = key {
            tokio::select! {
                _ = cancel.cancelled() => Err(anyhow::anyhow!("Transfer cancelled")),
                res = sealed::export_to_file_with_progress(&path, out, &key, |n| progress.update(n)) => res,
            }
        } else {
            async {
                let mut opened = Opened::open(path, self.inner.file_key.clone()).await?;
                ensure!(
                    opened.metadata.length == file.length && opened.metadata.hash == file.hash,
                    "media metadata changed"
                );
                let mut digest = Sha256::new();
                let mut bytes = Zeroizing::new(vec![0; 65536]);
                let mut total = 0;
                loop {
                    let n = opened.reader.read(&mut bytes).await?;
                    if n == 0 {
                        break;
                    }
                    total += n as u64;
                    ensure!(total <= file.length, "invalid media length");
                    digest.update(&bytes[..n]);
                    out.write_all(&bytes[..n]).await?;
                    progress.update(total);
                }
                out.flush().await?;
                ensure!(
                    total == file.length && <[u8; 32]>::from(digest.finalize()) == file.hash,
                    "media verification failed"
                );
                Ok(total)
            }
            .await
        };
        let n = match result {
            Ok(n) => n,
            Err(err) => {
                progress.fail(format!("{err:#}"));
                return Err(err);
            }
        };
        if n != file.length {
            let err = anyhow::anyhow!("media size changed");
            progress.fail(format!("{err:#}"));
            return Err(err);
        }
        Ok((file.preview_type(allow_large)?, file.length))
    }
}
