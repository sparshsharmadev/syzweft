use std::{
    collections::{BTreeMap, BTreeSet, HashSet},
    fs::{self, File, OpenOptions},
    io::{Read, Write},
    net::{Ipv4Addr, Ipv6Addr, SocketAddr},
    path::{Path, PathBuf},
    sync::{Arc, Mutex},
    time::{Duration, Instant, SystemTime, UNIX_EPOCH},
};

use age::secrecy::{ExposeSecret, SecretString};
use anyhow::{Context, Result, bail, ensure};
use chacha20poly1305::{
    XChaCha20Poly1305, XNonce,
    aead::{Aead, AeadInOut, KeyInit},
};
use iroh::{
    Endpoint, EndpointAddr, EndpointId, RelayMode, RelayUrl, SecretKey, Watcher,
    endpoint::{Connection, presets},
};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use tempfile::NamedTempFile;
use tokio::{
    sync::{Mutex as AsyncMutex, Notify, Semaphore, mpsc, watch},
    task::{JoinHandle, JoinSet},
    time::timeout,
};
use zeroize::Zeroizing;

use crate::{
    CONTROL_TIMEOUT, sealed,
    transfer::{self, Source},
    transport::{hybrid_key_exchange, parse_relay_url},
    vault::{self, Metadata, Opened},
};

mod abuse;
mod activity;
mod profiles;
pub use activity::ChatPrivacy;
use activity::{Activity, PendingReads, TypingState};
mod call_relay;
use call_relay::CallRelay;
mod groups;
mod inbox;
use inbox::InboxState;
pub(crate) mod invites;
pub mod companion;
mod devices;
mod mirrors;
pub fn scan_chat_invite(width: usize, height: usize, luma: &[u8]) -> Option<String> {
    invites::scan(width, height, luma)
}
mod media;
mod mailbox;
#[cfg(any(unix, windows))]
mod post;
pub use mailbox::Mailbox;
mod progress;
mod mutations;
pub use mutations::{MessageMarks, Mutation};
use mutations::{ContentVersion, PendingMutation, Update};
mod threads;
pub use threads::{MessageExcerpt, MessageRef};
use threads::{MessageEntry, excerpts, search, validate_reply};
#[cfg(any(unix, windows))]
pub mod migration;
use groups::{Group, GroupRoster};
pub use groups::{GroupChange, GroupConversation, GroupDetails, GroupMessageView, GroupRole};
use media::CallInbox;
pub use media::playback::MediaReader;
pub use media::{AudioFormat, CallRoom, CallSignal, VoiceNote, PreviewRequest};

const PROTOCOL: &[u8] = b"syzweft/chat/1";
const HISTORY_MARKER: &[u8] = b"syzweft-chat-v1\n";
const MAX_TEXT: usize = 4096;
const MAX_BIO: usize = 160;
const MAX_HANDLE: usize = 40;
const MAX_AVATAR: usize = 24 * 1024;
const MAX_FRAME: usize = 32 * 1024;
// Limit each untrusted peer frame independently of the local history file.
const MAX_SYNC_FRAME: usize = 64 * 1024 * 1024;
const MAX_CONTACTS: usize = 128;
const IO_TIMEOUT: Duration = Duration::from_secs(5);
const RETRY_DELAY: Duration = Duration::from_secs(4);
const PUBLIC_RELAY: &str = "https://aps1-1.relay.n0.iroh.link/";
// The standalone transfer tool opens its own endpoint with the device key.
// Separate default relays let it run without replacing the chat registration.
const TRANSFER_RELAY: &str = "https://usw1-1.relay.n0.iroh.link/";

#[derive(Clone, Default, Deserialize, Serialize)]
#[serde(default)]
pub struct ChatNetwork {
    pub direct_only: bool,
    pub relay_url: String,
}

impl ChatNetwork {
    pub fn load(state: &Path) -> Result<Self> {
        match fs::read(state.join("chat-network.json")) {
            Ok(bytes) => Ok(serde_json::from_slice(&bytes)?),
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => Ok(Self::default()),
            Err(error) => Err(error.into()),
        }
    }

    fn save(&self, state: &Path) -> Result<()> {
        let mut staged = NamedTempFile::new_in(state)?;
        serde_json::to_writer(&mut staged, self)?;
        staged.as_file().sync_all()?;
        staged.persist(state.join("chat-network.json"))?;
        Ok(())
    }

    pub fn transfer_relay(state: &Path, override_url: Option<&str>) -> Result<Option<RelayUrl>> {
        if let Some(url) = override_url.map(str::trim).filter(|url| !url.is_empty()) {
            return Ok(Some(parse_relay_url(url)?));
        }
        let network = Self::load(state)?;
        let Some(chat_relay) = network.relay()? else {
            return Ok(None);
        };
        let transfer_relay = parse_relay_url(TRANSFER_RELAY)?;
        Ok(Some(if chat_relay == transfer_relay {
            parse_relay_url(PUBLIC_RELAY)?
        } else {
            transfer_relay
        }))
    }

    fn relay(&self) -> Result<Option<RelayUrl>> {
        if self.direct_only {
            return Ok(None);
        }
        let url = self.relay_url.trim();
        Ok(Some(parse_relay_url(if url.is_empty() {
            PUBLIC_RELAY
        } else {
            url
        })?))
    }
}

#[derive(Serialize)]
#[serde(rename_all = "snake_case")]
enum NetworkStatus {
    Direct,
    Connecting,
    Internet,
}

#[derive(Clone, Deserialize, Serialize)]
pub struct Message {
    pub id: String,
    pub text: String,
    pub time: u64,
    pub outgoing: bool,
    pub delivered: bool,
    #[serde(default,skip_serializing_if="Option::is_none")]
    pub relay_status: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub attachment: Option<Attachment>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub reply_to: Option<MessageRef>,
    #[serde(default, skip_serializing_if = "MessageMarks::is_empty")]
    pub marks: MessageMarks,
}

#[derive(Clone, Debug, Deserialize, Serialize, PartialEq, Eq)]
pub struct Attachment {
    #[cfg(any(unix, windows))]
    #[serde(default,skip_serializing_if="Option::is_none")]
    parcel:Option<migration::account::parcels::Parcel>,
    pub name: String,
    pub length: u64,
    hash: [u8; 32],
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub voice: Option<VoiceNote>,
}

#[derive(Clone, Debug, Default, PartialEq, Eq, Deserialize, Serialize)]
#[serde(default)]
pub struct UserProfile {
    pub name: String,
    pub bio: String,
    pub handle: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub avatar: Option<String>,
    pub revision: u64,
}

#[derive(Clone, Debug, Deserialize, Serialize)]
pub struct ReportRecord {
    pub id: String,
    pub target: String,
    pub label: String,
    pub reason: String,
    pub note: String,
    pub time: u64,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub sample_message_ids: Vec<String>,
}

#[derive(Clone, Deserialize, Serialize)]
struct Contact {
    #[serde(default,skip_serializing_if="Option::is_none")]
    username:Option<String>,
    // Unlike the one-use pairing code, keep this after the first delivery.
    #[serde(default,skip_serializing_if="Option::is_none")]
    verified_handle:Option<String>,
    label: String,
    address: EndpointAddr,
    messages: Vec<Message>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    profile: Option<UserProfile>,
}

impl Contact {
    fn display_name(&self) -> String {
        if !self.generated_label() { return self.label.clone(); }
        self.verified_handle.clone()
            .or_else(|| self.profile.as_ref().map(|p| p.name.clone()).filter(|n| !n.is_empty()))
            .unwrap_or_else(|| "New contact".into())
    }

    fn generated_label(&self) -> bool {
        self.label == format!("Device {}", &self.address.id.to_string()[..8])
    }

    fn remember_handle(&mut self, handle: &str) {
        if self.generated_label() {
            self.label = handle.to_owned();
        }
        self.verified_handle = Some(handle.to_owned());
    }
}

#[derive(Clone, Default, Deserialize, Serialize)]
struct History {
    // Local confirmations only. Never include in a linked device's replica.
    #[serde(default, skip_serializing_if="BTreeMap::is_empty")]
    file_confirmations: BTreeMap<String,u64>,
    #[serde(default, skip_serializing_if="BTreeMap::is_empty")]
    mailed_profiles: BTreeMap<EndpointId,u64>,
    // Local send timestamps only. A retry never consumes another slot.
    #[serde(default, skip_serializing_if="Vec::is_empty")]
    recent_sends: Vec<u64>,
    #[serde(default)]
    devices: devices::Devices,
    #[serde(default,skip_serializing_if="Option::is_none")]
    mail_secret: Option<mailbox::PrivateKey>,
    #[serde(default,skip_serializing_if="BTreeMap::is_empty")]
    routes: BTreeMap<EndpointId, mailbox::Route>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    calls: Vec<media::CallRecord>,
    port: u16,
    #[serde(default)]
    port_v6: u16,
    contacts: BTreeMap<EndpointId, Contact>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    self_messages: Vec<Message>,
    #[serde(default)]
    self_muted: bool,
    #[serde(default)]
    profile: UserProfile,
    #[serde(default)]
    account_name: String,
    #[serde(default)]
    discoverable: bool,
    #[serde(default)]
    profile_ready: bool,
    #[serde(default)]
    uploaded_revision: u64,
    #[serde(default, skip_serializing_if = "BTreeMap::is_empty")]
    blocked: BTreeMap<EndpointId, String>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    reports: Vec<ReportRecord>,
    #[serde(default)]
    groups: BTreeMap<String, Group>,
    #[serde(default)]
    unseen_group_removals: BTreeMap<String, groups::RemovalMarker>,
    #[serde(default)]
    inbox: BTreeMap<String, InboxState>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    mutations: Vec<PendingMutation>,
    #[serde(default)]
    privacy: ChatPrivacy,
    #[serde(default, skip_serializing_if = "BTreeMap::is_empty")]
    pending_reads: PendingReads,
}

#[derive(Serialize)]
pub struct ContactSummary {
    id: EndpointId,
    label: String,
    last: Option<Message>,
    unread: usize,
    muted: bool,
    blocked: bool,
    is_self: bool,
    #[serde(skip_serializing_if = "String::is_empty")]
    bio: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    handle: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    avatar: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    remote_name: Option<String>,
}

#[derive(Serialize)]
pub struct BlockedContact {
    id: EndpointId,
    label: String,
}

#[derive(Serialize)]
pub struct Snapshot {
    account_name: String,
    discoverable: bool,
    profile_pending: bool,
    linked_device: bool,
    sync_pending: bool,
    sync_revoked: bool,
    companion_id: Option<EndpointId>,
    transfers: Vec<progress::Progress>,
    #[serde(skip_serializing_if = "Vec::is_empty")]
    failed_transfers: Vec<progress::Progress>,
    calls: Vec<media::CallRecord>,
    device_id: EndpointId,
    pub invite: String,
    network: NetworkStatus,
    privacy: ChatPrivacy,
    profile: UserProfile,
    self_chat: ContactSummary,
    contacts: Vec<ContactSummary>,
    groups: Vec<groups::GroupSummary>,
    blocked_contacts: Vec<BlockedContact>,
    reports_count: usize,
}

#[derive(Serialize)]
pub struct Conversation {
    pub total: usize,
    pub end: usize,
    pub messages: Vec<Message>,
    pub quotes: BTreeMap<String, MessageExcerpt>,
    pub typing: Vec<String>,
    pub blocked: bool,
    pub is_self: bool,
}

#[derive(Deserialize)]
#[serde(tag = "action", rename_all = "snake_case")]
pub enum Action {
    Snapshot,
    DisconnectDevice,
    ShareInvite,
    NetworkChanged,
    Conversation {
        peer: EndpointId,
        before: Option<usize>,
        limit: Option<usize>,
    },
    SearchConversation {
        target: String,
        query: String,
    },
    MarkRead {
        target: String,
        through: usize,
    },
    SetPrivacy { privacy: ChatPrivacy },
    SetDiscovery { discoverable: bool },
    #[cfg(any(unix, windows))]
    LookupUsername { username: String },
    #[cfg(any(unix, windows))]
    StartUsernameChat { username: String, peer: EndpointId },
    Typing { target: String },
    SetMuted {
        target: String,
        muted: bool,
    },
    MutateMessage {
        target: String,
        message: MessageRef,
        change: Mutation,
    },
    Pair {
        invite: String,
        label: String,
    },
    Rename {
        peer: EndpointId,
        label: String,
    },
    Send {
        peer: EndpointId,
        id: String,
        text: String,
        reply_to: Option<MessageRef>,
    },
    MediaPoster {
        media: PreviewRequest,
        data: Option<String>,
        duration_ms: Option<u32>,
    },
    Download {
        peer: EndpointId,
        id: String,
    },
    CreateGroup {
        label: String,
        members: Vec<EndpointId>,
    },
    GroupDetails {
        group: String,
    },
    ManageGroup {
        group: String,
        revision: u64,
        change: GroupChange,
    },
    GroupConversation {
        group: String,
        before: Option<usize>,
        limit: Option<usize>,
    },
    SendGroup {
        group: String,
        expected_revision: Option<u64>,
        id: String,
        text: String,
        reply_to: Option<MessageRef>,
    },
    DownloadGroup {
        group: String,
        author: EndpointId,
        id: String,
    },
    CallRoom {
        target: String,
    },
    CallRelayStart {
        target: String,
        call: String,
    },
    CallRelayStop {
        call: String,
    },
    CallPoll,
    IncomingCall,
    CallSend {
        to: EndpointId,
        call: String,
        group: Option<String>,
        revision: u64,
        signal: CallSignal,
    },
    VoiceSend {
        target: String,
        note: VoiceNote,
        data: String,
    },
    VoicePlay {
        target: String,
        author: Option<EndpointId>,
        id: String,
        #[serde(default)]
        outgoing: bool,
    },
    SetProfile {
        name: String,
        bio: String,
        handle: String,
        avatar: Option<String>,
    },
    SetBlocked {
        peer: EndpointId,
        blocked: bool,
    },
    ClearChat {
        target: String,
    },
    DeleteContact {
        target: String,
    },
    ReportContact {
        target: String,
        reason: String,
        note: String,
        #[serde(default)]
        block_and_delete: bool,
    },
    RetryMessage {
        target: String,
        id: String,
    },
    CancelMessage {
        target: String,
        id: String,
    },
    DeleteLocalMessage {
        target: String,
        id: String,
        author: Option<EndpointId>,
    },
    CancelTransfer {
        id: String,
    },
}

#[derive(Deserialize, Serialize)]
struct Invite {
    version: u8,
    address: EndpointAddr,
    code: String,
}

#[derive(Deserialize, Serialize)]
#[serde(tag = "type", rename_all = "snake_case")]
enum Request {
    AccountEnroll { proof: devices::SignIn, device: EndpointAddr },
    Mirror { item: mirrors::Item },
    Enroll { token: String, phone: EndpointAddr, route: devices::Route },
    DeviceRoute { route: devices::Route },
    DeviceSync { seen: u64, upload: bool },
    DeviceMessage { owner: EndpointId, body: String },
    DesktopText {
        grant: companion::Grant,
        id: String,
        text: String,
        reply_to: Option<MessageRef>,
    },
    Mailbox { route: mailbox::Route },
    Pair {
        code: String,
        address: EndpointAddr,
    },
    Text {
        id: String,
        text: String,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        sender_handle: Option<String>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        attachment: Option<Attachment>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        reply_to: Option<MessageRef>,
        #[serde(default, skip_serializing_if = "ContentVersion::is_original")]
        content: ContentVersion,
    },
    Fetch {
        id: String,
    },
    GroupInvite {
        roster: GroupRoster,
    },
    GroupRemoved {
        group: String,
        revision: u64,
    },
    GroupManage {
        group: String,
        revision: u64,
        change: GroupChange,
    },
    GroupText {
        group: String,
        #[serde(default)]
        revision: u64,
        id: String,
        text: String,
        attachment: Option<Attachment>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        reply_to: Option<MessageRef>,
        #[serde(default, skip_serializing_if = "ContentVersion::is_original")]
        content: ContentVersion,
    },
    Activity { group: Option<String>, revision: u64, activity: Activity },
    MessageUpdate {
        group: Option<String>,
        revision: u64,
        update: Update,
    },
    GroupFetch {
        group: String,
        id: String,
    },
    CallMedia {
        call: String,
        group: Option<String>,
        revision: u64,
    },
    Call {
        call: String,
        group: Option<String>,
        revision: u64,
        signal: CallSignal,
    },
    GetProfile { known: Option<u64> },
    Profile {
        profile: UserProfile,
    },
}

#[derive(Deserialize, Serialize)]
enum Receipt {
    Profile(Box<UserProfile>),
    LoginRevoked,
    Saved,
    FileReady,
    MediaReady,
    PairingDenied,
    ContactRequired,
    GroupChangeDenied(String),
    Unavailable,
}

// Without a hosted copy, a text-only mailbox acknowledgement would
// strand the offer as soon as the origin goes offline.
impl Request {
    fn direct_file(&self)->Option<(Option<String>,String)>{
        let (group,id,file)=match self{
            Self::Text{id,attachment:Some(file),..}=>(None,id,file),
            Self::GroupText{id,group,attachment:Some(file),..}=>(Some(group.clone()),id,file),
            _=>return None,
        };
        #[cfg(any(unix, windows))]
        if file.parcel.is_some(){return None}
        // Very large unhosted files require explicit download.
        (file.length<=512*1024*1024).then(||(group,id.clone()))
    }
}

struct OutgoingFile {
    path: PathBuf,
    holder: EndpointId,
    file: Attachment,
}

enum DeliveryKey {
    Direct(String),
    Mutation(String),
    Read { target: String, ids: Vec<String> },
    GroupRoster {
        group: String,
        revision: u64,
        removal: bool,
    },
    GroupMessage {
        group: String,
        id: String,
    },
}

struct Delivery {
    address: EndpointAddr,
    request: Request,
    key: DeliveryKey,
}

struct Store {
    generation: u64,
    cursor: devices::Cursor,
    mailbox: Option<(std::sync::Weak<Mailbox>, EndpointId)>,
    _lock: File,
    path: PathBuf,
    cipher: XChaCha20Poly1305,
    history: History,
    code: String,
}

impl Store {
    fn open(state: &Path, key: &SecretKey) -> Result<Self> {
        fs::create_dir_all(state)?;
        let lock = OpenOptions::new()
            .read(true)
            .write(true)
            .create(true)
            .truncate(false)
            .open(state.join("chat.lock"))?;
        lock.try_lock()
            .context("messages are already open for this device")?;
        let secret = Zeroizing::new(key.to_bytes());
        let mut derivation = Sha256::new();
        derivation.update(b"syzweft local chat storage key v1\0");
        derivation.update(secret.as_ref());
        let storage_key = Zeroizing::new(<[u8; 32]>::from(derivation.finalize()));
        let cipher =
            XChaCha20Poly1305::new_from_slice(storage_key.as_ref()).expect("32-byte history key");
        let path = state.join("chat.enc");
        let history = match File::open(&path) {
            Ok(mut file) => {
                let mut marker = [0; HISTORY_MARKER.len()];
                file.read_exact(&mut marker)?;
                ensure!(marker == HISTORY_MARKER, "unknown chat history format");
                let mut nonce = [0; 24];
                file.read_exact(&mut nonce)?;
                let size = file.metadata()?.len().checked_sub((marker.len() + nonce.len()) as u64)
                    .context("truncated chat history")?;
                // Reuse one allocation for ciphertext and plaintext, preserving v1 compatibility.
                let mut plain = Zeroizing::new(Vec::new());
                plain.try_reserve_exact(size.try_into()?).context("not enough memory to open chats")?;
                file.take(size).read_to_end(&mut plain)?;
                cipher.decrypt_in_place(&XNonce::from(nonce), b"", &mut *plain)
                    .map_err(|_| anyhow::anyhow!("could not decrypt chat history with this device key"))?;
                serde_json::from_slice(&plain).context("read chat history")?
            }
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => History::default(),
            Err(error) => return Err(error).context("open chat history"),
        };
        Ok(Self {
            generation: u64::from_le_bytes(random_bytes()?),
            cursor: Default::default(),
            mailbox: None,
            _lock: lock,
            path,
            cipher,
            history,
            code: random_hex::<16>()?,
        })
    }

    fn save(&mut self, mut next: History) -> Result<()> {
        if !next.account_name.is_empty() {
            next.profile.handle = format!("@{}",next.account_name);
        }
        let mut encrypted = Zeroizing::new(serde_json::to_vec(&next)?);
        let nonce = random_bytes::<24>()?;
        self.cipher
            .encrypt_in_place(&XNonce::from(nonce), b"", &mut *encrypted)
            .map_err(|_| anyhow::anyhow!("could not encrypt chat history"))?;
        let mut staged =
            NamedTempFile::new_in(self.path.parent().context("chat state directory missing")?)?;
        staged.write_all(HISTORY_MARKER)?;
        staged.write_all(&nonce)?;
        staged.write_all(&encrypted)?;
        staged.as_file().sync_all()?;
        staged
            .persist(&self.path)
            .context("save encrypted chat history")?;
        self.generation = self.generation.wrapping_add(1);
        self.history = next;
        if let Some((weak, local)) = &self.mailbox {
            if let Some(receiver) = weak.upgrade() {
                receiver.sync_policy(&self.history, *local);
            }
        }
        Ok(())
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Notice {
    Message,
    Attachment,
    Group,
    Call,
}

// Keep plaintext out of the event queue. Resolve locally after delivery.
#[derive(Debug)]
pub struct NoticeEvent {
    pub kind: Notice,
    pub target: String,
    pub video: bool,
}

pub struct Notices(AsyncMutex<mpsc::Receiver<NoticeEvent>>, std::sync::Weak<Inner>);

fn preview_text(text: &str, file: Option<&Attachment>) -> String {
    let body = match file {
        Some(f) if f.voice.is_some() => "Voice message",
        Some(f) => &f.name,
        _ => text,
    };
    body.split_whitespace().collect::<Vec<_>>().join(" ").chars()
        .filter(|c| !c.is_control()).take(180).collect()
}

impl Notices {
    pub fn preview(&self, event: &NoticeEvent) -> Option<(String, String)> {
        self.preview_lines(event).map(|(name, lines)| (name, lines.join("\n")))
    }

    pub fn preview_lines(&self, event: &NoticeEvent) -> Option<(String, Vec<String>)> {
        let inner = self.1.upgrade()?;
        let store = inner.store.lock().unwrap();
        let h = &store.history;
        let inbox = h.inbox_state(&event.target);
        if inbox.muted || h.devices.revoked { return None; }
        let count = inbox.unread.min(6);
        let (title, mut lines) = if let Some(group) = h.groups.get(&event.target) {
            let title = group.roster.label.clone();
            if matches!(event.kind, Notice::Call | Notice::Group) { return Some((title, vec![])); }
            let lines = group.messages.iter().rev().filter(|m| m.author != inner.local_id())
                .take(count).filter(|m| !m.marks.content.deleted && !h.blocked.contains_key(&m.author))
                .map(|m| {
                    let text = preview_text(&m.text, m.attachment.as_ref());
                    match h.contacts.get(&m.author) {
                        Some(c) => format!("{} · {text}", c.display_name()),
                        None => text,
                    }
                }).collect::<Vec<_>>();
            (title, lines)
        } else {
            let id = event.target.parse::<EndpointId>().ok()?;
            if h.blocked.contains_key(&id) { return None; }
            let c = h.contacts.get(&id)?;
            if event.kind == Notice::Call { return Some((c.display_name(), vec![])); }
            let lines = c.messages.iter().rev().filter(|m| !m.outgoing)
                .take(count).filter(|m| !m.marks.content.deleted)
                .map(|m| preview_text(&m.text, m.attachment.as_ref())).collect();
            (c.display_name(), lines)
        };
        lines.reverse();
        Some((title, lines))
    }

    pub async fn next(&self) -> Option<Notice> {
        self.next_event().await.map(|event| event.kind)
    }

    pub async fn next_event(&self) -> Option<NoticeEvent> {
        self.0.lock().await.recv().await
    }
}

struct Inner {
    #[cfg(any(unix, windows))]
    last_lookup: Mutex<Option<(Instant, Invite)>>,
    #[cfg(any(unix, windows))]
    handle_checks: Mutex<BTreeMap<EndpointId,Instant>>,
    owner: std::sync::OnceLock<EndpointId>,
    ticket: Mutex<Option<(String,Instant)>>,
    profile_wake: Notify,
    device_changed: Notify,
    transfers: progress::Transfers,
    endpoint: Endpoint,
    relay: Option<RelayUrl>,
    store: Mutex<Store>,
    queued: Notify,
    #[cfg(target_os="android")]
    screen_idle: std::sync::atomic::AtomicBool,
    mail_wake:Notify,
    file_ready:Notify,
    file_root: PathBuf,
    downloads: Mutex<BTreeMap<PathBuf, std::sync::Weak<AsyncMutex<()>>>>,
    poster_lock: AsyncMutex<()>,
    file_key: SecretString,
    serving: Semaphore,
    notices: mpsc::Sender<NoticeEvent>,
    limits: Mutex<abuse::Limits>,
    calls: Mutex<CallInbox>,
    call_devices: Mutex<BTreeMap<(EndpointId,String),EndpointId>>,
    typing: Mutex<TypingState>,
    privacy: watch::Sender<ChatPrivacy>,
    call_relay: AsyncMutex<Option<Arc<CallRelay>>>,
    started: Instant,
}

pub struct Chat {
    #[cfg(any(unix, windows))]
    recovery: migration::account::Agent,
    readers: media::playback::Readers,
    announce: Option<JoinHandle<()>>,
    inner: Arc<Inner>,
    receiver: JoinHandle<()>,
    delivery: JoinHandle<()>,
    devices: JoinHandle<()>,
    mirrors: JoinHandle<()>,
    notices: Arc<Notices>,
}

impl Chat {
    pub async fn open(state: PathBuf, key: SecretKey) -> Result<Self> {
        Self::open_session(state, key, None, false).await
    }

    pub async fn open_with_network(
        state: PathBuf,
        key: SecretKey,
        network: ChatNetwork,
    ) -> Result<Self> {
        let chat = Self::open_session(state.clone(), key, network.relay()?, false).await?;
        if let Err(error) = network.save(&state) {
            chat.close().await;
            return Err(error).context("save chat network preference");
        }
        Ok(chat)
    }

    async fn open_session(
        state: PathBuf,
        key: SecretKey,
        relay: Option<RelayUrl>,
        relay_only: bool,
    ) -> Result<Self> {
        let file_root = state.join("chat-files");
        #[cfg(any(unix, windows))]
        let recovery_dir=state.clone();
        let secret = Zeroizing::new(key.to_bytes());
        let mut derive = Sha256::new();
        derive.update(b"syzweft local chat file key v1\0");
        derive.update(secret.as_ref());
        let digest = Zeroizing::new(<[u8; 32]>::from(derive.finalize()));
        let file_key = SecretString::from(base16ct::lower::encode_string(digest.as_ref()));
        let local_key = key.clone();
        let mut store =
            tokio::task::spawn_blocking(move || Store::open(&state, &local_key)).await??;
        ensure!(
            !store.path.with_file_name("chat-moved").try_exists()?,
            "Chats were moved from this phone. Unlock on the new phone, or retry Move chats here."
        );
        #[cfg(any(unix, windows))]
        migration::account::bind_profile(&mut store,&recovery_dir,&key)?;
        let endpoint = match bind(
            &key,
            (store.history.port, store.history.port_v6),
            relay.as_ref(),
            relay_only,
        )
        .await
        {
            Err(_) if !relay_only && (store.history.port != 0 || store.history.port_v6 != 0) => {
                bind(&key, (0, 0), relay.as_ref(), relay_only).await
            }
            result => result,
        }
        .context("start chat listener")?;
        let bound = endpoint.bound_sockets();
        let port = bound
            .iter()
            .find(|addr| addr.is_ipv4())
            .map_or(0, SocketAddr::port);
        let port_v6 = bound
            .iter()
            .find(|addr| addr.is_ipv6())
            .map_or(0, SocketAddr::port);
        if !relay_only && (port, port_v6) != (store.history.port, store.history.port_v6) {
            let mut next = store.history.clone();
            next.port = port;
            next.port_v6 = port_v6;
            store.save(next)?;
        }
        #[cfg(any(unix, windows))]
        if store.history.devices.parent.is_none(){
            store.history.devices.permit=migration::account::parcels::permit(&recovery_dir,&key);
        }
        let (notice_tx, notice_rx) = mpsc::channel(128);
        let inner = Arc::new(Inner {
            #[cfg(any(unix, windows))]
            last_lookup: Mutex::default(),
            #[cfg(any(unix, windows))]
            handle_checks: Mutex::default(),
            owner: store.history.devices.parent.as_ref().map(|p| std::sync::OnceLock::from(p.id)).unwrap_or_default(),
            ticket: Mutex::default(),
            profile_wake: Notify::new(),
            device_changed: Notify::new(),
            endpoint,
            relay,
            privacy: watch::channel(store.history.privacy).0,
            typing: Mutex::default(),
            store: Mutex::new(store),
            queued: Notify::new(),
            #[cfg(target_os="android")]
            screen_idle: Default::default(),
            mail_wake:Notify::new(),
            file_ready:Notify::new(),
            file_root,
            downloads: Mutex::default(),
            poster_lock: AsyncMutex::default(),
            transfers: progress::Transfers::default(),
            file_key,
            serving: Semaphore::new(4),
            notices: notice_tx,
            limits: Mutex::default(),
            calls: Mutex::new(CallInbox::default()),
            call_devices: Mutex::default(),
            call_relay: AsyncMutex::new(None),
            started: Instant::now(),
        });
        let receiver = tokio::spawn(Arc::clone(&inner).listen());
        let sender = inner.clone();
        let delivery = tokio::spawn(async move {
            #[cfg(any(unix, windows))]
            tokio::join!(sender.clone().deliver(),sender.clone().mail_loop(),sender.file_receipts());
            #[cfg(not(any(unix, windows)))]
            sender.deliver().await;
        });
        Ok(Self {
            #[cfg(any(unix, windows))]
            recovery: migration::account::Agent::start(recovery_dir,key,Arc::downgrade(&inner)),
            devices: tokio::spawn({
                let sync = inner.clone();
                async move { tokio::join!(sync.clone().devices(), sync.refresh_profiles()); }
            }),
            mirrors: tokio::spawn(inner.clone().mirror_files()),
            inner: inner.clone(),
            receiver,
            announce:None,
            readers: Default::default(),
            delivery,
            notices: Arc::new(Notices(AsyncMutex::new(notice_rx), Arc::downgrade(&inner))),
        })
    }

    #[cfg(target_os = "android")]
    pub(crate) fn receiver_ready(&self) -> bool { self.announce.is_some() }

    #[cfg(target_os = "android")]
    pub(crate) fn session_key(&self) -> zeroize::Zeroizing<[u8; 32]> {
        zeroize::Zeroizing::new(self.inner.endpoint.secret_key().to_bytes())
    }

    #[cfg(target_os = "android")]
    pub(crate) fn matches_identity(&self, key: &SecretKey) -> bool {
        self.inner.endpoint.id() == key.public()
    }

    pub fn notices(&self) -> Arc<Notices> {
        Arc::clone(&self.notices)
    }

    pub async fn close(mut self) {
        if let Some(task) = self.announce.take() {
            task.abort();
            let _ = task.await;
        }
        self.stop_call_relay(None).await;
        self.receiver.abort();
        self.delivery.abort();
        self.devices.abort();
        self.mirrors.abort();
        self.inner.endpoint.close().await;
        let _ = self.receiver.await;
        let _ = self.delivery.await;
        let _ = self.devices.await;
        let _ = self.mirrors.await;
    }

    // Only annotate UI responses. Cache state never belongs in history or on the wire.
    fn mark_local_attachments(&self, mut page: serde_json::Value, target: &str) -> serde_json::Value {
        if let Some(messages) = page["messages"].as_array_mut() {
            for message in messages {
                if message["attachment"].is_null() || message["outgoing"] != false {
                    continue;
                }
                let Some(id) = message["id"].as_str().filter(|id| is_hex_id(id)) else {
                    continue;
                };
                let path = if is_hex_id(target) {
                    let Some(author) = message["author"].as_str().and_then(|s| s.parse().ok()) else {
                        continue;
                    };
                    self.inner.group_file_path(target, author, id, false)
                } else if let Ok(peer) = target.parse() {
                    self.inner.file_path(peer, id, false)
                } else {
                    continue;
                };
                if path.is_file() {
                    message["local_payload"] = true.into();
                }
            }
        }
        page
    }

    pub async fn apply(&self, action: Action) -> Result<serde_json::Value> {
        if self.inner.owner.get().is_some(){
            #[cfg(any(unix, windows))]
            if let Action::Pair { invite, .. } = &action {
                if invite.trim().starts_with('@') {
                    ensure!(self.inner.relay.is_some(), "Turn on Internet mode to search usernames.");
                    let resolved = migration::account::worker::lookup(invite).await?;
                    let peer = resolved.address.id;
                    let username = resolved.code.clone();
                    *self.inner.last_lookup.lock().unwrap() = Some((Instant::now(), resolved));
                    self.inner.start_username_chat(username,peer).await?;
                    return Ok(serde_json::json!({"peer": peer}));
                }
            }
            ensure!(!matches!(action,Action::Pair{..}|Action::ShareInvite|Action::CreateGroup{..}|Action::ManageGroup{..}),"Manage contacts and groups on your phone");
        }
        let value = match action {
            Action::Snapshot => serde_json::to_value(self.snapshot()?)?,
            Action::DisconnectDevice => {
                self.link_device(None).await?;
                serde_json::Value::Null
            }
            Action::ShareInvite => invites::share(&self.snapshot()?.invite),
            Action::NetworkChanged => {
                self.inner.endpoint.network_change().await;
                self.inner.mail_wake.notify_one();
                self.inner.file_ready.notify_one();
                self.inner.device_changed.notify_one();
                self.inner.profile_wake.notify_one();
                self.inner.queued.notify_one();
                serde_json::Value::Null
            }
            Action::Conversation { peer, before, limit } => {
                let page = serde_json::to_value(self.conversation_window(peer, before, limit.unwrap_or(60))?)?;
                self.mark_local_attachments(page, &peer.to_string())
            }
            Action::SearchConversation { target, query } => {
                serde_json::to_value(self.search_conversation(&target, &query)?)?
            }
            Action::MarkRead { target, through } => {
                self.mark_read(&target, through)?;
                serde_json::Value::Null
            }
            Action::SetDiscovery { discoverable } => {
                let mut store = self.inner.store.lock().unwrap();
                ensure!(store.history.devices.parent.is_none() && !store.history.account_name.is_empty(),
                    "Change username discovery on the main account device.");
                if store.history.discoverable != discoverable {
                    let mut next = store.history.clone();
                    next.discoverable = discoverable;
                    next.profile.revision = next.profile.revision.saturating_add(1);
                    store.save(next)?;
                }
                #[cfg(any(unix, windows))]
                self.recovery.request_profile();
                serde_json::json!({"pending":store.history.uploaded_revision < store.history.profile.revision})
            }
            #[cfg(any(unix, windows))]
            Action::LookupUsername { username } => {
                ensure!(self.inner.relay.is_some(), "Turn on Internet mode to search usernames.");
                let invite = migration::account::worker::lookup(&username).await?;
                let peer = invite.address.id;
                ensure!(!self.inner.store.lock().unwrap().history.blocked.contains_key(&peer),
                    "Unblock this account in Privacy first.");
                // A directory hit also repairs a conversation created before the
                // sender shared its profile. Never overwrite a user's nickname.
                self.inner.remember_lookup(&invite)?;
                let result = serde_json::json!({"username": invite.code, "peer": peer});
                *self.inner.last_lookup.lock().unwrap() = Some((Instant::now(), invite));
                result
            }
            #[cfg(any(unix, windows))]
            Action::StartUsernameChat { username, peer } => {
                self.inner.start_username_chat(username, peer).await?;
                serde_json::json!({"peer": peer})
            }
            Action::SetPrivacy { privacy } => {
                self.set_privacy(privacy)?;
                serde_json::Value::Null
            }
            Action::Typing { target } => {
                self.publish_typing(&target)?;
                serde_json::Value::Null
            }
            Action::SetMuted { target, muted } => {
                self.set_muted(&target, muted)?;
                serde_json::Value::Null
            }
            Action::MutateMessage { target, message, change } => {
                self.mutate_message(&target, message, change)?;
                serde_json::Value::Null
            }
            Action::Pair { invite, label } => {
                serde_json::json!({ "peer": self.pair(&invite, &label).await? })
            }
            Action::Rename { peer, label } => {
                self.rename(peer, &label)?;
                serde_json::Value::Null
            }
            Action::Send { peer, id, text, reply_to } => {
                self.enqueue_message(peer, id, text, None, reply_to)?;
                serde_json::Value::Null
            }
            Action::MediaPoster { media, data, duration_ms } => {
                self.media_poster(media, data, duration_ms).await?
            }
            Action::Download { peer, id } => {
                self.download(peer, &id).await?;
                serde_json::Value::Null
            }
            Action::CreateGroup { label, members } => {
                serde_json::json!({ "group": self.create_group(&label, members)? })
            }
            Action::GroupDetails { group } => serde_json::to_value(self.group_details(&group)?)?,
            Action::ManageGroup {
                group,
                revision,
                change,
            } => {
                self.manage_group(&group, revision, change).await?;
                serde_json::Value::Null
            }
            Action::GroupConversation { group, before, limit } => {
                let page = serde_json::to_value(self.group_window(&group, before, limit.unwrap_or(60))?)?;
                self.mark_local_attachments(page, &group)
            }
            Action::SendGroup { group, id, text, reply_to, expected_revision } => {
                self.enqueue_group(&group, id, text, None, reply_to, expected_revision)?;
                serde_json::Value::Null
            }
            Action::DownloadGroup { group, author, id } => {
                self.download_group(&group, author, &id).await?;
                serde_json::Value::Null
            }
            Action::CallRoom { target } => serde_json::to_value(self.call_room(&target)?)?,
            Action::CallRelayStart { target, call } => {
                serde_json::to_value(self.start_call_relay(&target, &call).await?)?
            }
            Action::CallRelayStop { call } => {
                self.stop_call_relay(Some(&call)).await;
                serde_json::Value::Null
            }
            Action::CallPoll => self.call_events(true)?,
            Action::IncomingCall => self.call_events(false)?,
            Action::CallSend {
                to,
                call,
                group,
                revision,
                signal,
            } => {
                self.signal_call(to, &call, group, revision, signal).await?;
                serde_json::Value::Null
            }
            Action::VoiceSend { target, note, data } => {
                serde_json::json!({ "id": self.send_voice(&target, note, &data).await? })
            }
            Action::VoicePlay {
                target,
                author,
                id,
                outgoing,
            } => self.play_voice(&target, author, &id, outgoing).await?,
            Action::SetProfile {
                name,
                bio,
                handle,
                avatar,
            } => {
                let profile = self.set_profile(&name, &bio, &handle, avatar)?;
                #[cfg(any(unix, windows))]
                if !self.inner.store.lock().unwrap().history.account_name.is_empty() {
                    self.recovery.request_profile();
                }
                self.push_profile_to_peers(profile);
                serde_json::Value::Null
            }
            Action::SetBlocked { peer, blocked } => {
                self.set_blocked(peer, blocked)?;
                serde_json::Value::Null
            }
            Action::ClearChat { target } => {
                self.clear_chat(&target)?;
                serde_json::Value::Null
            }
            Action::DeleteContact { target } => {
                self.delete_contact(&target)?;
                serde_json::Value::Null
            }
            Action::ReportContact {
                target,
                reason,
                note,
                block_and_delete,
            } => serde_json::to_value(self.report_contact(&target, &reason, &note, block_and_delete)?)?,
            Action::RetryMessage { target, id } => {
                self.retry_message(&target, &id).await?;
                serde_json::Value::Null
            }
            Action::CancelMessage { target, id } => {
                self.cancel_message(&target, &id)?;
                serde_json::Value::Null
            }
            Action::DeleteLocalMessage { target, id, author } => {
                self.delete_local_message(&target, &id, author)?;
                serde_json::Value::Null
            }
            Action::CancelTransfer { id } => {
                serde_json::json!({ "cancelled": self.inner.transfers.cancel(&id) })
            }
        };
        Ok(value)
    }

    pub fn snapshot(&self) -> Result<Snapshot> {
        let local = self.inner.local_id();
        let store = self.inner.store.lock().unwrap();
        let mut contacts: Vec<_> = store
            .history
            .contacts
            .iter()
            .map(|(&id, contact)| {
                let inbox = store.history.inbox_state(&id.to_string());
                let profile = contact.profile.as_ref();
                ContactSummary {
                    id,
                    label: contact.display_name(),
                    last: contact.messages.last().cloned(),
                    unread: inbox.unread,
                    muted: inbox.muted,
                    blocked: store.history.blocked.contains_key(&id),
                    is_self: false,
                    bio: profile.map_or_else(String::new, |p| p.bio.clone()),
                    handle: contact.verified_handle.clone().unwrap_or_else(||
                        profile.map_or_else(String::new, |p| p.handle.clone())) ,
                    avatar: profile.and_then(|p| p.avatar.clone()),
                    remote_name: profile
                        .map(|p| p.name.clone())
                        .filter(|name| !name.is_empty()),
                }
            })
            .collect();
        contacts
            .sort_by_key(|contact| std::cmp::Reverse(contact.last.as_ref().map(|msg| msg.time)));
        let profile = store.history.profile.clone();
        let self_label = if profile.name.is_empty() {
            "You".to_owned()
        } else {
            format!("{} (You)", profile.name)
        };
        let self_chat = ContactSummary {
            id: local,
            label: self_label,
            last: store.history.self_messages.last().cloned(),
            unread: 0,
            muted: store.history.self_muted,
            blocked: false,
            is_self: true,
            bio: profile.bio.clone(),
            handle: profile.handle.clone(),
            avatar: profile.avatar.clone(),
            remote_name: (!profile.name.is_empty()).then(|| profile.name.clone()),
        };
        let blocked_contacts = store
            .history
            .blocked
            .iter()
            .map(|(&id, label)| BlockedContact {
                id,
                label: label.clone(),
            })
            .collect();
        Ok(Snapshot {
            account_name: store.history.account_name.clone(),
            discoverable: store.history.discoverable,
            profile_pending: !store.history.account_name.is_empty() && store.history.profile.revision>store.history.uploaded_revision,
            linked_device: self.inner.owner.get().is_some(),
            sync_pending: store.history.devices.parent.is_some() && !store.history.devices.ready,
            sync_revoked: store.history.devices.revoked,
            companion_id: store.history.devices.mine.as_ref().and_then(|r|r.device()).filter(|_|self.inner.owner.get().is_none()),
            transfers: self.inner.transfers.list(),
            failed_transfers: self.inner.transfers.list_failed(),
            calls: store.history.calls.clone(),
            device_id: local,
            invite: serde_json::to_string(&Invite {
                version: 1,
                address: self.inner.own_address(),
                code: store.code.clone(),
            })?,
            network: self.inner.network_status(),
            privacy: store.history.privacy,
            profile,
            self_chat,
            contacts,
            groups: store.history.group_summaries(),
            blocked_contacts,
            reports_count: store.history.reports.len(),
        })
    }

    pub fn conversation(&self, peer: EndpointId, before: Option<usize>) -> Result<Conversation> {
        self.conversation_window(peer, before, 60)
    }

    fn conversation_window(&self, peer: EndpointId, before: Option<usize>, limit: usize) -> Result<Conversation> {
        let local = self.inner.local_id();
        let store = self.inner.store.lock().unwrap();
        let (messages, blocked, is_self) = if peer == local {
            (&store.history.self_messages, false, true)
        } else {
            let contact = store
                .history
                .contacts
                .get(&peer)
                .context("contact not found")?;
            (
                &contact.messages,
                store.history.blocked.contains_key(&peer),
                false,
            )
        };
        let end = before.unwrap_or(messages.len()).min(messages.len());
        let page = &messages[end.saturating_sub(limit.clamp(1, 480))..end];
        Ok(Conversation {
            total: messages.len(),
            end,
            quotes: excerpts(
                page.iter().filter_map(|message| message.reply_to.as_ref()),
                messages.iter().map(|message| message.entry(local, peer)),
            ),
            messages: page.to_vec(),
            typing: if is_self {
                Vec::new()
            } else {
                self.inner.typing_names(&store.history, &peer.to_string())
            },
            blocked,
            is_self,
        })
    }

    fn search_conversation(&self, target: &str, query: &str) -> Result<Vec<MessageExcerpt>> {
        let query = query.trim();
        ensure!(!query.is_empty() && query.chars().count() <= 160, "enter a search of up to 160 characters");
        if is_hex_id(target) {
            return self.search_group(target, query);
        }
        let peer = target.parse()?;
        let local = self.inner.local_id();
        let store = self.inner.store.lock().unwrap();
        let messages = if peer == local {
            &store.history.self_messages
        } else {
            &store
                .history
                .contacts
                .get(&peer)
                .context("contact not found")?
                .messages
        };
        Ok(search(query, messages.iter().map(|message| message.entry(local, peer))))
    }

    pub async fn pair(&self, input: &str, label: &str) -> Result<EndpointId> {
        #[cfg(any(unix, windows))]
        let invite = if input.trim().starts_with('@') {
            ensure!(self.inner.relay.is_some(), "Turn on Internet mode to find a username.");
            migration::account::worker::lookup(input).await?
        } else { invites::parse(input)? };
        #[cfg(not(any(unix, windows)))]
        let invite = invites::parse(input)?;
        self.inner.pair_invite(invite,label).await
    }

    pub fn rename(&self, peer: EndpointId, label: &str) -> Result<()> {
        let label = checked_label(label)?.context("enter a contact name")?;
        let mut store = self.inner.store.lock().unwrap();
        let mut next = store.history.clone();
        next.contacts
            .get_mut(&peer)
            .context("contact not found")?
            .label = label;
        store.save(next)
    }

    pub fn enqueue(&self, peer: EndpointId, id: String, text: String) -> Result<()> {
        self.enqueue_message(peer, id, text, None, None)
    }

    fn enqueue_message(
        &self,
        peer: EndpointId,
        id: String,
        text: String,
        attachment: Option<Attachment>,
        reply_to: Option<MessageRef>,
    ) -> Result<()> {
        ensure!(is_hex_id(&id), "invalid message ID");
        validate_text(&text)?;
        let local = self.inner.local_id();
        validate_reply(&reply_to, local, &id)?;
        let mut store = self.inner.store.lock().unwrap();
        let is_self = peer == local;
        if !is_self {
            ensure!(
                !store.history.blocked.contains_key(&peer),
                "unblock this contact before sending messages"
            );
        }
        let messages = if is_self {
            &store.history.self_messages
        } else {
            &store
                .history
                .contacts
                .get(&peer)
                .context("contact not found")?
                .messages
        };
        if let Some(previous) = messages
            .iter()
            .find(|msg| msg.outgoing && msg.id == id)
        {
            ensure!(
                previous.text == text && previous.attachment == attachment && previous.reply_to == reply_to,
                "message ID is already in use"
            );
            return Ok(());
        }
        if let Some(target) = &reply_to {
            ensure!(
                messages.iter().any(|message| message.entry(local, peer).matches(target)),
                "the original message is missing from this chat"
            );
        }
        let mut next = store.history.clone();
        if !is_self { next.charge_send(now())?; }
        let dest = if is_self {
            &mut next.self_messages
        } else {
            &mut next.contacts.get_mut(&peer).unwrap().messages
        };
        dest.push(Message {
            relay_status: None,
            id,
            text,
            time: now(),
            outgoing: true,
            delivered: is_self,
            attachment,
            reply_to,
            marks: MessageMarks::default(),
        });
        store.save(next)?;
        if !is_self {
            self.inner.queued.notify_one();
        }
        Ok(())
    }

    pub async fn attach(
        &self,
        peer: EndpointId,
        name: &str,
        source: tokio::fs::File,
    ) -> Result<String> {
        self.attach_media(peer, name, source, None).await
    }

    async fn attach_media(
        &self,
        peer: EndpointId,
        name: &str,
        source: tokio::fs::File,
        voice: Option<VoiceNote>,
    ) -> Result<String> {
        let local = self.inner.local_id();
        {
            let store = self.inner.store.lock().unwrap();
            if peer != local {
                ensure!(
                    !store.history.blocked.contains_key(&peer),
                    "unblock this contact before sending files"
                );
                ensure!(
                    store.history.contacts.contains_key(&peer),
                    "contact not found"
                );
            }
        }
        let id = random_hex::<16>()?;
        let path = self.inner.file_path(peer, &id, true);
        let mut attachment = self.inner.stage_file(&path, peer, name, source).await?;
        attachment.voice = voice;
        #[cfg(any(unix, windows))]
        if let Err(err) = self.inner.prepare_cloud(peer, &mut attachment) {
            let _ = tokio::fs::remove_file(path).await;
            return Err(err);
        }
        if let Err(error) = attachment.validate() {
            let _ = tokio::fs::remove_file(path).await;
            return Err(error);
        }
        // Version 0.13 understands the text and can continue receiving later messages.
        let text = format!("File: {name}\nOpen Syzweft 0.14 or newer to save this attachment.");
        if let Err(error) = self.enqueue_message(peer, id.clone(), text, Some(attachment), None) {
            let _ = tokio::fs::remove_file(path).await;
            return Err(error);
        }
        Ok(id)
    }

    async fn download(&self, peer: EndpointId, id: &str) -> Result<PathBuf> {
        self.download_into(peer, id, None).await.map(|(path, _)| path)
    }

    async fn download_into(
        &self,
        peer: EndpointId,
        id: &str,
        preview: Option<&mut tokio::fs::File>,
    ) -> Result<(PathBuf, bool)> {
        let (address, file) = self.inner.attachment(peer, id, false)?;
        let path = self.inner.file_path(peer, id, false);
        self.inner
            .receive_file(
                address,
                Request::Fetch { id: id.to_owned() },
                path,
                self.inner.incoming_file_key(peer, id),
                file,
                preview,
            )
            .await
    }

    pub async fn save_attachment(&self, peer: EndpointId, id: &str, output: &Path) -> Result<()> {
        self.save_chat_file(peer, id, output, false).await
    }

    pub async fn save_chat_file(&self, peer: EndpointId, id: &str, output: &Path, outgoing: bool) -> Result<()> {
        ensure!(
            !tokio::fs::try_exists(output).await?,
            "output already exists"
        );
        if outgoing || peer == self.inner.local_id() {
            let (_, file) = self.inner.attachment(peer, id, true)?;
            #[cfg(any(unix, windows))]
            let path = self.inner.ensure_sent_file(peer, id, &file).await?;
            #[cfg(not(any(unix, windows)))]
            let path = self.inner.file_path(peer, id, true);
            let staged = NamedTempFile::new_in(
                output.parent().filter(|p| !p.as_os_str().is_empty()).unwrap_or_else(|| Path::new(".")),
            )?;
            let dest = tokio::fs::File::from_std(staged.reopen()?);
            export_outgoing_file(path, self.inner.file_key.clone(), &file, dest).await?;
            staged.as_file().sync_all()?;
            staged.persist_noclobber(output)?;
            return Ok(());
        }
        let file = self.download(peer, id).await?;
        sealed::export(&file, output, &self.inner.incoming_file_key(peer, id)).await
    }

    #[cfg(target_os = "android")]
    pub async fn export_attachment(
        &self,
        peer: EndpointId,
        id: &str,
        destination: tokio::fs::File,
        outgoing: bool,
    ) -> Result<()> {
        if outgoing || peer == self.inner.local_id() {
            let (_, file) = self.inner.attachment(peer, id, true)?;
            #[cfg(any(unix, windows))]
            let path = self.inner.ensure_sent_file(peer, id, &file).await?;
            #[cfg(not(any(unix, windows)))]
            let path = self.inner.file_path(peer, id, true);
            return export_outgoing_file(path, self.inner.file_key.clone(), &file, destination).await;
        }
        let path = self.download(peer, id).await?;
        sealed::export_to_file(&path, destination, &self.inner.incoming_file_key(peer, id)).await?;
        Ok(())
    }

    fn set_profile(
        &self,
        name: &str,
        bio: &str,
        handle: &str,
        avatar: Option<String>,
    ) -> Result<UserProfile> {
        let name = checked_label(name)?.unwrap_or_default();
        let bio = checked_bio(bio)?;
        let handle = checked_handle(handle)?;
        let avatar = checked_avatar(avatar)?;
        let mut store = self.inner.store.lock().unwrap();
        let mut next = store.history.clone();
        let handle = if !next.account_name.is_empty() {
            format!("@{}",next.account_name)
        } else {handle};
        // Two devices can edit offline starting at the same revision.
        // Millisecond revisions also supersede old counters after restore.
        let revision = next.profile.revision.saturating_add(1).max(
            SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or_default().as_millis() as u64
        );
        let profile = UserProfile {
            name,
            bio,
            handle,
            avatar,
            revision,
        };
        next.profile = profile.clone();
        store.save(next)?;
        Ok(profile)
    }

    fn push_profile_to_peers(&self, profile: UserProfile) {
        let addrs: Vec<_> = {
            let store = self.inner.store.lock().unwrap();
            store
                .history
                .contacts
                .iter()
                .filter(|(id, _)| !store.history.blocked.contains_key(*id))
                .map(|(_, c)| c.address.clone())
                .collect()
        };
        if addrs.is_empty() {
            return;
        }
        let inner = Arc::clone(&self.inner);
        tokio::spawn(async move {
            let mut sends = JoinSet::new();
            for addr in addrs {
                let inner = Arc::clone(&inner);
                let profile = profile.clone();
                sends.spawn(async move {
                    let _ = timeout(IO_TIMEOUT, inner.request(addr, Request::Profile { profile })).await;
                });
            }
            while sends.join_next().await.is_some() {}
        });
    }

    fn set_blocked(&self, peer: EndpointId, blocked: bool) -> Result<()> {
        ensure!(peer != self.inner.local_id(), "cannot block yourself");
        let mut store = self.inner.store.lock().unwrap();
        let mut next = store.history.clone();
        if blocked {
            let label = next
                .contacts
                .get(&peer)
                .map(|c| c.label.clone())
                .or_else(|| next.blocked.get(&peer).cloned())
                .unwrap_or_else(|| format!("Device {}", &peer.to_string()[..8]));
            next.blocked.insert(peer, label);
            next.routes.remove(&peer);
            next.pending_reads.remove(&peer.to_string());
            if let Some(inbox) = next.inbox.get_mut(&peer.to_string()) {
                inbox.unread = 0;
            }
        } else {
            next.blocked.remove(&peer);
        }
        store.save(next)?;
        self.inner.queued.notify_one();
        Ok(())
    }

    fn clear_chat(&self, target: &str) -> Result<()> {
        let local = self.inner.local_id();
        let mut store = self.inner.store.lock().unwrap();
        let mut next = store.history.clone();
        let mut remove_dirs = Vec::new();
        if is_hex_id(target) {
            let group = next.groups.get_mut(target).context("group not found")?;
            group.messages.clear();
            next.inbox.remove(target);
            next.pending_reads.remove(target);
            next.calls.retain(|c| c.target != target);
            remove_dirs.push(self.inner.file_root.join("groups").join(target));
        } else {
            let peer: EndpointId = target.parse()?;
            if peer == local {
                next.self_messages.clear();
                remove_dirs.push(self.inner.file_root.join("outgoing").join(local.to_string()));
            } else {
                next.contacts
                    .get_mut(&peer)
                    .context("contact not found")?
                    .messages
                    .clear();
                let key = peer.to_string();
                next.inbox.remove(&key);
                next.pending_reads.remove(&key);
                next.calls.retain(|c| c.target != key);
                remove_dirs.push(self.inner.file_root.join("incoming").join(&key));
                remove_dirs.push(self.inner.file_root.join("outgoing").join(&key));
            }
        }
        store.save(next)?;
        for dir in remove_dirs {
            let _ = fs::remove_dir_all(dir);
        }
        Ok(())
    }

    fn delete_contact(&self, target: &str) -> Result<()> {
        let local = self.inner.local_id();
        let mut store = self.inner.store.lock().unwrap();
        let mut next = store.history.clone();
        let mut remove_dirs = Vec::new();
        if is_hex_id(target) {
            next.groups.remove(target).context("group not found")?;
            next.inbox.remove(target);
            next.pending_reads.remove(target);
            next.calls.retain(|c| c.target != target);
            remove_dirs.push(self.inner.file_root.join("groups").join(target));
        } else {
            let peer: EndpointId = target.parse()?;
            ensure!(peer != local, "cannot delete your self contact");
            next.contacts.remove(&peer).context("contact not found")?;
            next.mailed_profiles.remove(&peer);
            let key = peer.to_string();
            next.routes.remove(&peer);
            next.inbox.remove(&key);
            next.pending_reads.remove(&key);
            next.calls.retain(|c| c.target != key);
            remove_dirs.push(self.inner.file_root.join("incoming").join(&key));
            remove_dirs.push(self.inner.file_root.join("outgoing").join(&key));
        }
        store.save(next)?;
        for dir in remove_dirs {
            let _ = fs::remove_dir_all(dir);
        }
        Ok(())
    }

    fn report_contact(
        &self,
        target: &str,
        reason: &str,
        note: &str,
        block_and_delete: bool,
    ) -> Result<ReportRecord> {
        let local = self.inner.local_id();
        let reason = reason.trim();
        ensure!(
            !reason.is_empty() && reason.chars().count() <= 64 && !reason.chars().any(char::is_control),
            "choose a report reason"
        );
        let note = note.trim();
        ensure!(
            note.chars().count() <= 400 && !note.chars().any(|ch| ch.is_control() && ch != '\n'),
            "report details can be up to 400 characters"
        );
        let (label, sample_ids) = {
            let store = self.inner.store.lock().unwrap();
            if is_hex_id(target) {
                let group = store.history.groups.get(target).context("group not found")?;
                let samples = group
                    .messages
                    .iter()
                    .rev()
                    .filter(|m| m.author != local)
                    .take(5)
                    .map(|m| m.id.clone())
                    .collect();
                (group.roster.label.clone(), samples)
            } else {
                let peer: EndpointId = target.parse()?;
                ensure!(peer != local, "cannot report yourself");
                let contact = store.history.contacts.get(&peer).context("contact not found")?;
                let samples = contact
                    .messages
                    .iter()
                    .rev()
                    .filter(|m| !m.outgoing)
                    .take(5)
                    .map(|m| m.id.clone())
                    .collect();
                (contact.label.clone(), samples)
            }
        };
        let record = ReportRecord {
            id: random_hex::<8>()?,
            target: target.to_owned(),
            label,
            reason: reason.to_owned(),
            note: note.to_owned(),
            time: now(),
            sample_message_ids: sample_ids,
        };
        {
            let mut store = self.inner.store.lock().unwrap();
            let mut next = store.history.clone();
            next.reports.insert(0, record.clone());
            next.reports.truncate(100);
            store.save(next)?;
        }
        if block_and_delete {
            if !is_hex_id(target) {
                let peer: EndpointId = target.parse()?;
                self.set_blocked(peer, true)?;
            }
            self.delete_contact(target)?;
        }
        Ok(record)
    }

    async fn retry_message(&self, target: &str, id: &str) -> Result<()> {
        ensure!(is_hex_id(id), "invalid message ID");
        {
            let local = self.inner.local_id();
            let mut store = self.inner.store.lock().unwrap();
            if is_hex_id(target) {
                let group = store.history.groups.get(target).context("group not found")?;
                ensure!(
                    group.messages.iter().any(|m| m.author == local && m.id == id),
                    "message not found"
                );
            } else {
                let peer: EndpointId = target.parse()?;
                if peer != local {
                    ensure!(
                        !store.history.blocked.contains_key(&peer),
                        "unblock this contact before resending"
                    );
                    let contact = store.history.contacts.get(&peer).context("contact not found")?;
                    let index=contact.messages.iter().position(|m|m.outgoing && m.id==id).context("message not found")?;
                    match contact.messages[index].relay_status.as_deref(){
                        Some("queued")=>bail!("Already queued on the server"),
                        Some(_)=>{
                            let mut next=store.history.clone();
                            next.contacts.get_mut(&peer).unwrap().messages[index].relay_status=None;
                            store.save(next)?;
                        }
                        None=>{}
                    }
                }
            }
        }
        self.inner.endpoint.network_change().await;
        self.inner.queued.notify_one();
        Ok(())
    }

    fn cancel_message(&self, target: &str, id: &str) -> Result<()> {
        ensure!(is_hex_id(id), "invalid message ID");
        let local = self.inner.local_id();
        let mut store = self.inner.store.lock().unwrap();
        let mut next = store.history.clone();
        let mut file_to_remove = None;
        if is_hex_id(target) {
            let group = next.groups.get_mut(target).context("group not found")?;
            let idx = group
                .messages
                .iter()
                .position(|m| m.author == local && m.id == id)
                .context("message not found")?;
            let audience_len = group.messages[idx]
                .audience
                .as_ref()
                .map_or_else(|| group.roster.members.len().saturating_sub(1), BTreeSet::len);
            ensure!(
                group.messages[idx].pending.len() == audience_len,
                "already delivered to members — use Delete for everyone"
            );
            let removed = group.messages.remove(idx);
            if removed.attachment.is_some() {
                file_to_remove = Some(self.inner.group_file_path(target, local, id, true));
            }
        } else {
            let peer: EndpointId = target.parse()?;
            ensure!(peer != local, "self messages are delivered immediately");
            let contact = next.contacts.get_mut(&peer).context("contact not found")?;
            let idx = contact
                .messages
                .iter()
                .position(|m| m.outgoing && m.id == id)
                .context("message not found")?;
            ensure!(
                !contact.messages[idx].delivered && contact.messages[idx].relay_status.as_deref()!=Some("queued"),
                "message was already delivered — use Delete for everyone"
            );
            let removed = contact.messages.remove(idx);
            if removed.attachment.is_some() {
                file_to_remove = Some(self.inner.file_path(peer, id, true));
            }
        }
        store.save(next)?;
        if let Some(path) = file_to_remove {
            let _ = fs::remove_file(path);
        }
        Ok(())
    }

    fn delete_local_message(
        &self,
        target: &str,
        id: &str,
        author: Option<EndpointId>,
    ) -> Result<()> {
        ensure!(is_hex_id(id), "invalid message ID");
        let local = self.inner.local_id();
        let mut store = self.inner.store.lock().unwrap();
        let mut next = store.history.clone();
        let mut file_to_remove = None;
        if is_hex_id(target) {
            let group = next.groups.get_mut(target).context("group not found")?;
            let idx = group
                .messages
                .iter()
                .position(|m| m.id == id && author.is_none_or(|a| m.author == a))
                .context("message not found")?;
            let removed = group.messages.remove(idx);
            if removed.attachment.is_some() {
                file_to_remove = Some(self.inner.group_file_path(
                    target,
                    removed.author,
                    id,
                    removed.author == local,
                ));
            }
        } else {
            let peer: EndpointId = target.parse()?;
            let messages = if peer == local {
                &mut next.self_messages
            } else {
                &mut next
                    .contacts
                    .get_mut(&peer)
                    .context("contact not found")?
                    .messages
            };
            let idx = messages
                .iter()
                .position(|m| {
                    m.id == id
                        && author.is_none_or(|a| (if m.outgoing { local } else { peer }) == a)
                })
                .context("message not found")?;
            let removed = messages.remove(idx);
            if removed.attachment.is_some() {
                file_to_remove = Some(self.inner.file_path(peer, id, removed.outgoing));
            }
        }
        store.save(next)?;
        if let Some(path) = file_to_remove {
            let _ = fs::remove_file(path);
        }
        Ok(())
    }
}

impl Inner {
    async fn stage_file(
        &self,
        path: &Path,
        peer: EndpointId,
        name: &str,
        mut source: tokio::fs::File,
    ) -> Result<Attachment> {
        validate_name(name)?;
        let directory = path.parent().context("attachment directory missing")?;
        tokio::fs::create_dir_all(directory).await?;
        let (length, hash) = transfer::fingerprint(&mut source).await?;
        let metadata = Metadata {
            recipient: peer,
            name: name.to_owned(),
            length,
            hash,
        };
        let staged = NamedTempFile::new_in(directory)?;
        let progress = self.transfers.start("Encrypting", name, length);
        let cancel = progress.token();
        let res = tokio::select! {
            _ = cancel.cancelled() => bail!("Transfer cancelled"),
            res = vault::seal_with_progress(staged.reopen()?, source, self.file_key.clone(), &metadata, |n| progress.update(n)) => res,
        };
        if let Err(err) = res {
            progress.fail(format!("{err:#}"));
            return Err(err);
        }
        staged.as_file().sync_all()?;
        staged
            .persist_noclobber(path)
            .context("save encrypted attachment")?;
        drop(progress);
        let mut file=Attachment {
            #[cfg(any(unix, windows))]
            parcel:None,
            name: metadata.name,
            length,
            hash,
            voice: None,
        };
        #[cfg(any(unix, windows))]
        match self.deposit(path, &file).await {
            Ok(parcel) => file.parcel = Some(parcel),
            Err(err) if err.is::<migration::account::parcels::Cancelled>() => {
                let _ = tokio::fs::remove_file(path).await;
                return Err(err);
            }
            Err(_) => {} // No host available. Deliver directly to the recipient.
        }
        Ok(file)
    }

    async fn cache_offer(&self,peer:EndpointId,group:Option<String>,id:&str)->Result<()>{
        if let Some(group)=group{
            let (address,file)=self.group_attachment(&group,peer,id)?;
            self.receive_file(address,Request::GroupFetch{group:group.clone(),id:id.into()},
                self.group_file_path(&group,peer,id,false),self.group_file_key(&group,peer,id),file,None).await?;
        }else{
            let (address,file)=self.attachment(peer,id,false)?;
            self.receive_file(address,Request::Fetch{id:id.into()},self.file_path(peer,id,false),
                self.incoming_file_key(peer,id),file,None).await?;
        }
        Ok(())
    }

    fn download_gate(&self, path: &Path) -> Arc<AsyncMutex<()>> {
        // Chat, gallery, export and linked-device sync must share one writer.
        // Keep the filesystem lock below for other processes.
        let mut pending = self.downloads.lock().unwrap();
        pending.retain(|_, gate| gate.strong_count() > 0);
        let slot = pending.entry(path.to_owned()).or_default();
        slot.upgrade().unwrap_or_else(|| {
            let gate = Arc::new(AsyncMutex::new(()));
            *slot = Arc::downgrade(&gate);
            gate
        })
    }

    async fn receive_file(
        &self,
        address: EndpointAddr,
        request: Request,
        path: PathBuf,
        key: SecretString,
        file: Attachment,
        preview: Option<&mut tokio::fs::File>,
    ) -> Result<(PathBuf, bool)> {
        let gate = self.download_gate(&path);
        let _permit = gate.lock().await;
        if tokio::fs::try_exists(&path).await? {
            return Ok((path, false));
        }
        tokio::fs::create_dir_all(path.parent().context("attachment directory missing")?).await?;
        let lock = OpenOptions::new()
            .read(true)
            .write(true)
            .create(true)
            .truncate(false)
            .open(path.with_extension("download.lock"))?;
        lock.try_lock()
            .context("this file is already downloading")?;
        if tokio::fs::try_exists(&path).await? {
            return Ok((path, false));
        }
        let peer = address.id;
        #[cfg(any(unix, windows))]
        if let Some(parcel) = &file.parcel {
            match self.collect(parcel, &path, &key, &file, peer).await {
                Ok(()) => { self.file_ready.notify_one(); return Ok((path, false)); },
                Err(err) if err.is::<migration::account::parcels::Cancelled>() => return Err(err),
                Err(_) => {} // The hosted copy may have expired. Try the sender.
            }
        }
        let (connection, receipt) = self.fetch_device(address, request).await.context(
            "could not reach the sender; try again when Syzweft is open on both devices",
        )?;
        ensure!(
            matches!(receipt, Receipt::FileReady),
            "sender could not serve the file; try again later"
        );
        let progress = self.transfers.start_resumable("Receiving", &file.name, file.length);
        let cancel = progress.token();
        let res = tokio::select! {
            _ = cancel.cancelled() => bail!("Transfer cancelled"),
            res = transfer::receive_attachment(&connection, peer, &path, &key, (file.length, file.hash), preview, |n| progress.update(n)) => res,
        };
        let prepared = res.inspect_err(|err| progress.fail(format!("{err:#}")))?;
        let _ = timeout(CONTROL_TIMEOUT, connection.closed()).await;
        self.file_ready.notify_one();
        Ok((path, prepared))
    }
    async fn listen(self: Arc<Self>) {
        let limit = Arc::new(Semaphore::new(24));
        let mut active = JoinSet::new();
        while let Some(incoming) = self.endpoint.accept().await {
            while active.try_join_next().is_some() {}
            let Ok(permit) = Arc::clone(&limit).try_acquire_owned() else {
                incoming.refuse();
                continue;
            };
            let inner = Arc::clone(&self);
            active.spawn(async move {
                let _permit = permit;
                let _ = inner.serve(incoming).await;
            });
        }
    }

    async fn serve(self: Arc<Self>, incoming: iroh::endpoint::Incoming) -> Result<()> {
        let (connection, mut send, request) = timeout(IO_TIMEOUT, async {
            let connection = incoming.await?;
            ensure!(
                hybrid_key_exchange(&connection),
                "chat requires hybrid key exchange"
            );
            let (send, mut receive) = connection.accept_bi().await?;
            let request = serde_json::from_slice(&receive.read_to_end(MAX_FRAME).await?)?;
            Ok::<_, anyhow::Error>((connection, send, request))
        })
        .await??;
        let remote = connection.remote_id();
        if let Request::Mirror { item } = request {
            return self.serve_mirrors(connection, item, send).await;
        }
        if let Request::DeviceSync { seen, upload } = request {
            return self.sync_device(remote, seen, upload, connection, send).await;
        }
        if self.owner.get().is_some(){
            ensure!(Self::allowed(&request)||matches!(&request,Request::DeviceMessage{..}|Request::DeviceRoute{..}|Request::Mailbox{..}),"Use primary device");
            ensure!(!self.store.lock().unwrap().history.devices.revoked,"Desktop disconnected");
        }
        let (peer, request) = self.unwrap_device(remote, request)?;
        // Apply limits after resolving linked-device ownership. Check old
        // delegated text grants separately, after verifying their signature.
        let blocked = self.store.lock().unwrap().history.blocked.contains_key(&peer)
            || !self.limits.lock().unwrap().allow(peer, abuse::Class::of(&request), Instant::now());
        let call_route = match &request {
            Request::Call { call, group, revision, signal } => {
                let end = matches!(signal, CallSignal::Join | CallSignal::Leave)
                    && !self.call_devices.lock().unwrap().contains_key(&(peer, call.clone()));
                Some((call.clone(), end.then(|| Request::Call {
                    call: call.clone(), group: group.clone(), revision: *revision, signal: CallSignal::Leave,
                })))
            }
            _ => None,
        };
        let transfer = if blocked {
            None
        } else {
            match &request {
                Request::Fetch { id } => {
                    self.attachment(peer, id, true)
                        .ok()
                        .map(|(_, file)| OutgoingFile {
                            path: self.file_path(peer, id, true),
                            holder: peer,
                            file,
                        })
                }
                Request::GroupFetch { group, id } => self.group_upload(peer, group, id).ok(),
                _ => None,
            }
            .filter(|file| file.path.is_file())
            .and_then(|file| self.serving.try_acquire().ok().map(|permit| (permit, file)))
        };
        let media = if blocked {
            None
        } else if let Request::CallMedia {
            call,
            group,
            revision,
        } = &request
        {
            self.media_tunnel(peer, call, group.as_deref(), *revision)
                .await
        } else {
            None
        };
        let direct_file=request.direct_file();
        let is_pair = matches!(&request, Request::Pair { .. });
        let receipt = if blocked {
            Receipt::Unavailable
        } else {
            match &request {
                Request::CallMedia { .. } if media.is_some() => Receipt::MediaReady,
                Request::CallMedia { .. } => Receipt::Unavailable,
                Request::Fetch { .. } | Request::GroupFetch { .. } if transfer.is_some() => {
                    Receipt::FileReady
                }
                Request::Fetch { .. } | Request::GroupFetch { .. } => Receipt::Unavailable,
                _ => {
                    let inner = Arc::clone(&self);
                    tokio::task::spawn_blocking(move || inner.accept(peer, request))
                        .await?
                        .unwrap_or(Receipt::Unavailable)
                }
            }
        };
        if let Some((call, end)) = call_route && matches!(receipt, Receipt::Saved) {
            self.remember_call(peer, &call, remote);
            if let Some(leave) = end { self.end_other_ring(peer, remote, leave); }
        }
        let receipt=if let Some((group,id))=direct_file && matches!(receipt,Receipt::Saved) {
            match self.cache_offer(peer,group,&id).await{
                Ok(())=>Receipt::Saved,
                Err(_)=>Receipt::Unavailable,
            }
        }else{receipt};
        timeout(IO_TIMEOUT, async {
            send.write_all(&serde_json::to_vec(&receipt)?).await?;
            send.finish()?;
            send.stopped().await?;
            Ok::<_, anyhow::Error>(())
        })
        .await??;
        if is_pair && matches!(receipt, Receipt::Saved) {
            let (profile, addr) = {
                let store = self.store.lock().unwrap();
                (
                    store.history.profile.clone(),
                    store.history.contacts.get(&peer).map(|c| c.address.clone()),
                )
            };
            if profile.revision > 0 {
                if let Some(addr) = addr {
                    let inner = Arc::clone(&self);
                    tokio::spawn(async move {
                        let _ = timeout(IO_TIMEOUT, inner.request(addr, Request::Profile { profile })).await;
                    });
                }
            }
        }
        if let Some(media) = media {
            media.receive_packets(peer, &connection).await?;
        }
        if let Some((_permit, OutgoingFile { path, holder, file })) = transfer {
            let snapshot = Opened::open(path, self.file_key.clone()).await?;
            ensure!(
                snapshot.metadata.recipient == holder
                    && snapshot.metadata.name == file.name
                    && (snapshot.metadata.length, snapshot.metadata.hash)
                        == (file.length, file.hash),
                "outgoing snapshot does not match the original attachment"
            );
            let progress = self.transfers.start_resumable("Sending", &file.name, file.length);
            let cancel = progress.token();
            let res = tokio::select! {
                _ = cancel.cancelled() => {
                    connection.close(1u32.into(), b"transfer cancelled");
                    bail!("Transfer cancelled");
                }
                res = Source::from_encrypted(snapshot)
                    .send_with_progress(&connection, |n| progress.update(n)) => res,
            };
            if let Err(err) = res {
                progress.fail(format!("{err:#}"));
                return Err(err);
            }
            connection.close(0u32.into(), b"file received");
        }
        Ok(())
    }

    fn attachment(
        &self,
        peer: EndpointId,
        id: &str,
        outgoing: bool,
    ) -> Result<(EndpointAddr, Attachment)> {
        ensure!(is_hex_id(id), "invalid attachment ID");
        let store = self.store.lock().unwrap();
        if peer == self.local_id() {
            let message = store
                .history
                .self_messages
                .iter()
                .find(|message| message.id == id)
                .context("file offer not found")?;
            return Ok((
                self.own_address(),
                message
                    .attachment
                    .clone()
                    .context("message has no attachment")?,
            ));
        }
        let contact = store
            .history
            .contacts
            .get(&peer)
            .context("contact not found")?;
        let message = contact
            .messages
            .iter()
            .find(|message| message.outgoing == outgoing && message.id == id)
            .context("file offer not found")?;
        Ok((
            contact.address.clone(),
            message
                .attachment
                .clone()
                .context("message has no attachment")?,
        ))
    }

    fn incoming_file_key(&self, peer: EndpointId, id: &str) -> SecretString {
        let mut derive = Sha256::new();
        derive.update(b"syzweft incoming attachment cache v1\0");
        derive.update(self.file_key.expose_secret().as_bytes());
        derive.update(peer.to_string().as_bytes());
        derive.update(id.as_bytes());
        let digest = Zeroizing::new(<[u8; 32]>::from(derive.finalize()));
        SecretString::from(base16ct::lower::encode_string(digest.as_ref()))
    }

    fn file_path(&self, peer: EndpointId, id: &str, outgoing: bool) -> PathBuf {
        let directory = if outgoing { "outgoing" } else { "incoming" };
        let extension = if outgoing { "age" } else { "szw" };
        self.file_root
            .join(directory)
            .join(peer.to_string())
            .join(format!("{id}.{extension}"))
    }

    fn accept(self: &Arc<Self>, peer: EndpointId, request: Request) -> Result<Receipt> {
        #[cfg(any(unix, windows))]
        let hint = match &request {
            Request::Text { sender_handle, .. } => sender_handle.clone(),
            Request::Profile { profile } => Some(profile.handle.clone()),
            _ => None,
        };
        let receipt = self.accept_letter(peer,request,None)?;
        #[cfg(any(unix, windows))]
        if matches!(receipt, Receipt::Saved) && let Some(handle) = hint {
            self.check_sender_handle(peer, handle);
        }
        Ok(receipt)
    }

    #[cfg(any(unix, windows))]
    fn remember_lookup(&self, invite: &Invite) -> Result<()> {
        let peer = invite.address.id;
        let mut store = self.store.lock().unwrap();
        let h = &store.history;
        if h.blocked.contains_key(&peer) || h.contacts.get(&peer).is_none_or(|c|
            c.verified_handle.as_ref()==Some(&invite.code) && !c.generated_label()
        ) { return Ok(()) }
        let mut next = h.clone();
        next.contacts.get_mut(&peer).unwrap().remember_handle(&invite.code);
        store.save(next)
    }

    #[cfg(any(unix, windows))]
    fn check_sender_handle(self:&Arc<Self>,peer:EndpointId,handle:String) {
        if self.relay.is_none() || handle.is_empty() || checked_handle(&handle).is_err() { return }
        {
            let store = self.store.lock().unwrap();
            if store.history.blocked.contains_key(&peer)
                || store.history.contacts.get(&peer).is_none_or(|c| c.verified_handle.is_some()) {
                return
            }
        }
        // An incoming handle is only a hint. Resolve it against the authenticated
        // peer without making message delivery wait for an Internet round trip.
        let Ok(runtime) = tokio::runtime::Handle::try_current() else {return};
        {
            let mut checks = self.handle_checks.lock().unwrap();
            checks.retain(|_,last|last.elapsed()<Duration::from_secs(30));
            if checks.contains_key(&peer) || checks.len()>=12 {return}
            checks.insert(peer,Instant::now());
        }
        let weak = Arc::downgrade(self);
        runtime.spawn(async move {
            if let Ok(invite) = migration::account::worker::lookup(&handle).await
                && invite.address.id == peer && let Some(inner) = weak.upgrade() {
                let _ = inner.remember_lookup(&invite);
            }
        });
    }
    fn accept_letter(&self,peer:EndpointId,request:Request,mail:Option<(Option<String>,u64,Option<devices::Route>)>)->Result<Receipt>{
        let mut store = self.store.lock().unwrap();
        if store.history.blocked.contains_key(&peer) {
            return Ok(Receipt::Unavailable);
        }
        match request {
            Request::AccountEnroll { proof, device } => return self.accept_sign_in(&mut store, peer, proof, device),
            Request::Enroll { token, phone, route } => return self.enroll(&mut store, peer, token, phone, route),
            Request::DeviceRoute { route } => return self.register_device(&mut store, peer, route),
            Request::Mirror { .. } | Request::DeviceMessage { .. } | Request::DeviceSync { .. } => bail!("unexpected device request"),
            Request::DesktopText { grant, id, text, reply_to } => {
                drop(store);
                grant.verify(peer, self.local_id())?;
                if !self.limits.lock().unwrap().allow(grant.owner, abuse::Class::Message, Instant::now()) {
                    return Ok(Receipt::Unavailable);
                }
                let message = match grant.group {
                    Some((group, revision)) => Request::GroupText {
                        group, revision, id, text, reply_to, attachment: None, content: Default::default(),
                    },
                    None => Request::Text {
                        id, text, reply_to, attachment: None, sender_handle: None, content: Default::default(),
                    },
                };
                return self.accept_letter(grant.owner, message, None);
            }
            Request::Mailbox { route } => return self.register_route(&mut store, peer, route),
            Request::GetProfile { known } => {
                let h = &store.history;
                if !h.contacts.contains_key(&peer) || h.devices.revoked {
                    return Ok(Receipt::ContactRequired);
                }
                return Ok(if known.is_some_and(|rev| rev >= h.profile.revision) {
                    Receipt::Saved
                } else {
                    Receipt::Profile(Box::new(h.profile.clone()))
                });
            }
            Request::Profile { profile } => {
                if !store.history.contacts.contains_key(&peer) {
                    return Ok(Receipt::ContactRequired);
                }
                let profile = profile.validated()?;
                let current = store.history.contacts[&peer].profile.as_ref();
                if current.is_none_or(|old| profile.revision > old.revision) {
                    let mut next = store.history.clone();
                    let contact = next.contacts.get_mut(&peer).unwrap();
                    if contact.generated_label() && !profile.name.is_empty() {
                        contact.label = profile.name.clone();
                    }
                    contact.profile = Some(profile);
                    store.save(next)?;
                }
                return Ok(Receipt::Saved);
            }
            Request::Pair { code, address } => {
                let address = self.peer_address(peer, address)?;
                let existing = store.history.contacts.get(&peer);
                let by_name=store.history.discoverable && !store.history.account_name.is_empty()
                    && store.history.devices.parent.is_none() && code==format!("@{}",store.history.account_name);
                if existing.is_none()
                    && ((!by_name && store.code != code) || store.history.contacts.len() >= MAX_CONTACTS)
                {
                    return Ok(Receipt::PairingDenied);
                }
                let new_code = if existing.is_none() && !by_name {
                    Some(random_hex::<16>()?)
                } else {
                    None
                };
                let mut next = store.history.clone();
                update_contact(&mut next, address, None);
                store.save(next)?;
                if let Some(code) = new_code {
                    store.code = code;
                }
            }
            Request::Text {
                id,
                text,
                sender_handle: _,
                attachment,
                reply_to,
                content,
            } => {
                ensure!(is_hex_id(&id), "invalid message ID");
                validate_text(&text)?;
                validate_reply(&reply_to, peer, &id)?;
                content.validate(&text, &attachment, &reply_to)?;
                ensure!(
                    reply_to.as_ref().is_none_or(|target| target.author == peer || target.author == self.local_id()),
                    "reply author is outside this chat"
                );
                if let Some(file) = &attachment {
                    file.validate()?;
                }
                let existing=store.history.contacts.get(&peer);
                if let Some(previous)=existing.and_then(|c|c.messages.iter().find(|msg|!msg.outgoing && msg.id==id)){
                    ensure!(!previous.marks.content.is_original() || !content.is_original() ||
                        (previous.text==text && previous.attachment==attachment && previous.reply_to==reply_to),
                        "message ID is already in use");
                    return Ok(Receipt::Saved);
                }
                let mut next=store.history.clone();
                if existing.is_none(){
                    let Some((label,_,_))=&mail else{return Ok(Receipt::ContactRequired)};
                    ensure!(next.discoverable && !next.account_name.is_empty() && next.devices.parent.is_none()
                        && next.contacts.len()<MAX_CONTACTS,"Not accepting new contacts");
                    update_contact(&mut next,EndpointAddr::new(peer),label.clone());
                }
                if let Some((Some(handle),_,_))=&mail {
                    next.contacts.get_mut(&peer).unwrap().remember_handle(handle);
                }
                if let Some((_,_,Some(route)))=&mail{
                    route.sender(route.device().context("Missing device")?,&next.devices)?;
                    route.remember(&mut next.devices);
                }
                let notice = if attachment.is_some() {
                    Notice::Attachment
                } else {
                    Notice::Message
                };
                let position = next.contacts[&peer].messages.len();
                let notify = next.record_incoming(&peer.to_string(), position);
                next.contacts
                    .get_mut(&peer)
                    .unwrap()
                    .messages
                    .push(Message {
                        relay_status: None,
                        id,
                        text,
                        time: mail.as_ref().map_or_else(now,|(_,stamp,_)|*stamp),
                        outgoing: false,
                        delivered: true,
                        attachment,
                        reply_to,
                        marks: MessageMarks::from_content(content),
                    });
                store.save(next)?;
                self.profile_wake.notify_one();
                if notify {
                    let _ = self.notices.try_send(NoticeEvent { kind: notice, target: peer.to_string(), video: false });
                }
            }
            Request::GroupInvite { roster } => {
                return self.accept_group_invite(&mut store, peer, roster);
            }
            Request::GroupRemoved { group, revision } => {
                return self.accept_group_removal(&mut store, peer, &group, revision);
            }
            Request::GroupManage {
                group,
                revision,
                change,
            } => {
                return Ok(
                    match self.owner_group_change(&mut store, peer, &group, revision, change) {
                        Ok(()) => Receipt::Saved,
                        Err(error) => Receipt::GroupChangeDenied(error.to_string()),
                    },
                );
            }
            Request::GroupText {
                group,
                revision,
                id,
                text,
                attachment,
                reply_to,
                content,
            } => {
                return self
                    .accept_group_text(&mut store, peer, &group, revision, id, text, attachment, reply_to, content);
            }
            Request::Activity { group, revision, activity } => {
                return self.accept_activity(&mut store, peer, group, revision, activity);
            }
            Request::MessageUpdate { group, revision, update } => {
                return self.accept_update(&mut store, peer, group.as_deref(), revision, update);
            }
            Request::Call {
                call,
                group,
                revision,
                signal,
            } => {
                return self.accept_call(&mut store, peer, call, group, revision, signal);
            }
            Request::Fetch { .. } | Request::GroupFetch { .. } | Request::CallMedia { .. } => {
                return Ok(Receipt::Unavailable);
            }
        }
        Ok(Receipt::Saved)
    }

    // Pin the account returned by exact search without waiting for a live peer.
    #[cfg(any(unix, windows))]
    async fn start_username_chat(self:&Arc<Self>, username:String, peer:EndpointId) -> Result<()> {
        ensure!(self.relay.is_some(), "Turn on Internet mode to start a chat.");
        {
            let store = self.store.lock().unwrap();
            ensure!(!store.history.blocked.contains_key(&peer), "Unblock this account in Privacy first.");
            if peer == self.local_id() || store.history.contacts.contains_key(&peer) { return Ok(()); }
            let devices = &store.history.devices;
            ensure!(devices.parent.is_none() || (devices.ready && !devices.revoked), "Finish syncing your devices first.");
        }
        // Consume a recent exact match once. Its recipient still checks visibility
        // when accepting the introduction, including an opt-out since the lookup.
        let cached = self.last_lookup.lock().unwrap().take();
        let invite = match cached {
            Some((at, invite)) if at.elapsed() < Duration::from_secs(30)
                && invite.address.id == peer && invite.code == username => invite,
            _ => migration::account::worker::lookup(&username).await?,
        };
        ensure!(invite.address.id == peer, "This username changed. Search again.");
        self.save_username(invite,None)
    }

    fn save_username(&self,invite:Invite,label:Option<String>)->Result<()>{
        let peer=invite.address.id;
        ensure!(peer!=self.local_id(),"This is your own username");
        let mut store=self.store.lock().unwrap();
        ensure!(!store.history.blocked.contains_key(&peer),"This account is blocked");
        if store.history.contacts.contains_key(&peer){
            drop(store);
            #[cfg(any(unix, windows))]
            self.remember_lookup(&invite)?;
            return Ok(())
        }
        ensure!(store.history.contacts.len()<MAX_CONTACTS,"Contact list is full");
        let mut next=store.history.clone();
        update_contact(&mut next,invite.address,label.or_else(||Some(invite.code.clone())));
        let contact=next.contacts.get_mut(&peer).unwrap();
        contact.remember_handle(&invite.code);
        contact.username=Some(invite.code);
        store.save(next)
    }

    async fn pair_invite(self:&Arc<Self>,invite:Invite,label:&str)->Result<EndpointId>{
        let peer = invite.address.id;
        if invite.code.starts_with('@'){
            self.save_username(invite,checked_label(label)?)?;
            return Ok(peer)
        }
        ensure!(
            peer != self.local_id(),
            "this is your own chat invite"
        );
        let address = self.peer_address(peer, invite.address)?;
        let label = checked_label(label)?;
        {
            let store = self.store.lock().unwrap();
            ensure!(
                !store.history.blocked.contains_key(&peer),
                "this contact is blocked — unblock them in Privacy settings first"
            );
            ensure!(
                store.history.contacts.contains_key(&peer)
                    || store.history.contacts.len() < MAX_CONTACTS,
                "contact list is full"
            );
        }
        let request = Request::Pair {
            code: invite.code,
            address: self.own_address(),
        };
        match self.request(address.clone(), request).await {
            Ok(Receipt::Saved) => {
                self.save_contact(address.clone(), label)?;
                let profile = self.store.lock().unwrap().history.profile.clone();
                if profile.revision > 0 {
                    let inner = Arc::clone(self);
                    tokio::spawn(async move {
                        let _ = inner.connect_request(address, Request::Profile { profile }).await;
                    });
                }
                self.queued.notify_one();
                Ok(peer)
            }
            Ok(Receipt::PairingDenied) => {
                bail!("invite expired; ask your contact for a fresh invite")
            }
            Ok(_) => bail!("the other device could not save this contact"),
            Err(error) => Err(error).context(
                "could not reach the other device; keep Syzweft open and try the invite again",
            ),
        }
    }

    fn save_contact(&self, address: EndpointAddr, label: Option<String>) -> Result<()> {
        let mut store = self.store.lock().unwrap();
        let mut next = store.history.clone();
        ensure!(!next.blocked.contains_key(&address.id), "This account is blocked.");
        ensure!(
            next.contacts.contains_key(&address.id) || next.contacts.len() < MAX_CONTACTS,
            "contact list is full"
        );
        update_contact(&mut next, address, label);
        store.save(next)
    }

    fn own_address(&self) -> EndpointAddr {
        let mut address = self.endpoint.addr();
        if let Some(relay) = &self.relay {
            address = address.with_relay_url(relay.clone());
        }
        address
    }

    fn network_status(&self) -> NetworkStatus {
        if self.relay.is_none() {
            NetworkStatus::Direct
        } else if self
            .endpoint
            .home_relay_status()
            .get()
            .iter()
            .any(|status| status.is_connected())
        {
            NetworkStatus::Internet
        } else {
            NetworkStatus::Connecting
        }
    }

    fn peer_address(&self, peer: EndpointId, mut address: EndpointAddr) -> Result<EndpointAddr> {
        ensure!(
            address.id == peer,
            "address does not match the device identity"
        );
        ensure!(
            self.relay.is_some() || address.ip_addrs().next().is_some(),
            "enable Internet mode to reach this contact"
        );
        // Only the locally opted-in relay may be dialed. A saved LAN contact can
        // move online without exchanging IDs or posting an address to a directory.
        address.addrs.retain(|address| address.is_ip());
        if let Some(relay) = &self.relay {
            address = address.with_relay_url(relay.clone());
        }
        Ok(address)
    }

    async fn request(&self, address: EndpointAddr, request: Request) -> Result<Receipt> {
        self.send_devices(address, request).await
    }

    async fn connect_request(
        &self,
        address: EndpointAddr,
        request: Request,
    ) -> Result<(Connection, Receipt)> {
        let file=request.direct_file().is_some();
        let limit = if matches!(request, Request::GetProfile { .. }) { MAX_FRAME } else { 128 };
        let request = self.wrap_device(request)?;
        let address = self.peer_address(address.id, address)?;
        let deadline = if self.relay.is_some() {
            CONTROL_TIMEOUT
        } else {
            IO_TIMEOUT
        };
        let connection=timeout(deadline,self.endpoint.connect(address,PROTOCOL)).await??;
        timeout(if file{Duration::from_secs(3600)}else{deadline}, async {
            ensure!(
                hybrid_key_exchange(&connection),
                "chat requires hybrid key exchange"
            );
            let (mut send, mut receive) = connection.open_bi().await?;
            send.write_all(&serde_json::to_vec(&request)?).await?;
            send.finish()?;
            let receipt = serde_json::from_slice(&receive.read_to_end(limit).await?)?;
            Ok((connection, receipt))
        })
        .await
        .context("direct connection timed out")?
    }

    fn pending(&self, peer: EndpointId, files: bool, skipped: &HashSet<String>) -> Option<Delivery> {
        let store = self.store.lock().unwrap();
        if let Some(contact) = store.history.contacts.get(&peer) {
            if let Some(message) = contact
                .messages
                .iter()
                .find(|msg| msg.outgoing && !msg.delivered && msg.relay_status.is_none()
                    && msg.attachment.is_some() == files)
            {
                return Some(Delivery {
                    address: contact.address.clone(),
                    request: Request::Text {
                        id: message.id.clone(),
                        text: message.text.clone(),
                        sender_handle: (store.history.discoverable && !store.history.profile.handle.is_empty())
                            .then(||store.history.profile.handle.clone()),
                        attachment: message.attachment.clone(),
                        reply_to: message.reply_to.clone(),
                        content: message.marks.content,
                    },
                    key: DeliveryKey::Direct(message.id.clone()),
                });
            }
        }
        if files { return None; }
        store.history.pending_group(self.local_id(), peer)
            .or_else(|| store.history.pending_mutation(peer, skipped))
            .or_else(|| store.history.pending_reads(self.local_id(), peer))
    }

    async fn deliver(self: Arc<Self>) {
        let mut active = JoinSet::new();
        let mut transmitting = HashSet::<(EndpointId, bool)>::new();
        let mut ticker = tokio::time::interval(RETRY_DELAY);
        loop {
            let peers: HashSet<_> = {
                let store = self.store.lock().unwrap();
                store
                    .history
                    .contacts
                    .keys()
                    .copied()
                    .chain(store.history.group_peers())
                    .filter(|id| *id != self.local_id() && !store.history.blocked.contains_key(id))
                    .collect()
            };
            // One ordered text lane and one attachment lane per peer. Limit
            // concurrent file buffers even when many chats have pending uploads.
            for (peer, files) in peers.iter().map(|&p| (p, false)).chain(peers.iter().map(|&p| (p, true))) {
                if files && transmitting.iter().filter(|(_, f)| *f).count() >= 2 { break; }
                if transmitting.len() >= 16 {
                    break;
                }
                if transmitting.contains(&(peer, files)) || self.pending(peer, files, &HashSet::new()).is_none() {
                    continue;
                }
                transmitting.insert((peer, files));
                let inner = Arc::clone(&self);
                active.spawn(async move {
                    let mut skipped = HashSet::new();
                    let mut last_direct = None;
                    while let Some(Delivery {
                        address,
                        request,
                        key,
                    }) = inner.pending(peer, files, &skipped)
                    {
                        if let DeliveryKey::Direct(id) = &key { last_direct = Some(id.clone()); }
                        #[cfg(any(unix, windows))]
                        let sending = inner.send_text(address, request);
                        #[cfg(not(any(unix, windows)))]
                        let sending = inner.send_alert(address, request);
                        let result = if matches!(key, DeliveryKey::Read { .. }) {
                            let mut privacy = inner.privacy.subscribe();
                            tokio::select! {
                                biased;
                                _ = privacy.wait_for(|settings| !settings.receipts) => break,
                                // A stale read receipt must not block a new message behind a 15s connection.
                                _ = tokio::time::sleep(Duration::from_millis(900)) => break,
                                result = sending => result,
                            }
                        } else {
                            sending.await
                        };
                        match result {
                            Ok(Receipt::Saved) => {}
                            Ok(Receipt::Unavailable) if matches!(&key, DeliveryKey::Mutation(_)) => {
                                if let DeliveryKey::Mutation(id) = key {
                                    skipped.insert(id);
                                }
                                continue;
                            }
                            _ => break,
                        }
                        let target = Arc::clone(&inner);
                        if !matches!(
                            tokio::task::spawn_blocking(move || target.mark_delivered(peer, key))
                                .await,
                            Ok(Ok(()))
                        ) {
                            break;
                        }
                    }
                    (peer, files, last_direct)
                });
            }
            // Only scan again on new work or the retry clock. A failed send
            // stays queued and does not spin while the other device is offline.
            loop {
                tokio::select! {
                    _ = self.queued.notified() => break,
                    _ = ticker.tick() => break,
                    Some(Ok((peer, files, last))) = active.join_next(), if !active.is_empty() => {
                        transmitting.remove(&(peer, files));
                        // A wake may have been consumed while this peer was still busy.
                        if let Some(Delivery { key: DeliveryKey::Direct(id), .. }) = self.pending(peer, files, &HashSet::new())
                            && last.as_ref() != Some(&id) { break; }
                    }
                }
            }
        }
    }

    fn mark_delivered(&self, peer: EndpointId, key: DeliveryKey) -> Result<()> {
        let mut store = self.store.lock().unwrap();
        let mut next = store.history.clone();
        let local = self.local_id();
        match key {
            DeliveryKey::Mutation(id) => {
                if let Some(update) = next.mutations.iter_mut().find(|update| update.id == id) {
                    update.recipients.remove(&peer);
                }
                next.mutations.retain(|update| !update.recipients.is_empty());
            }
            DeliveryKey::GroupRoster {
                group,
                revision,
                removal,
            } => {
                next.acknowledge_roster(peer, &group, revision, removal)?;
            }
            DeliveryKey::GroupMessage { group, id } => {
                next.acknowledge_group_message(local, peer, &group, &id)?;
            }
            DeliveryKey::Read { target, ids } => next.acknowledge_reads(&target, peer, &ids),
            DeliveryKey::Direct(id) => {
                let m=next.contacts
                    .get_mut(&peer)
                    .context("contact not found")?
                    .messages
                    .iter_mut()
                    .find(|msg| msg.outgoing && msg.id == id)
                    .context("message not found")?;
                if m.relay_status.is_some(){return Ok(())}
                m.delivered = true;
            }
        }
        store.save(next)
    }
}

async fn bind(
    key: &SecretKey,
    ports: (u16, u16),
    relay: Option<&RelayUrl>,
    relay_only: bool,
) -> Result<Endpoint> {
    let relay_mode = relay.map_or(RelayMode::Disabled, |url| RelayMode::custom([url.clone()]));
    let builder = Endpoint::builder(presets::Minimal)
        .secret_key(key.clone())
        .alpns(vec![PROTOCOL.to_vec()])
        .relay_mode(relay_mode);
    let builder = if relay_only {
        builder.clear_ip_transports()
    } else {
        builder
            .bind_addr((Ipv4Addr::UNSPECIFIED, ports.0))?
            .bind_addr((Ipv6Addr::UNSPECIFIED, ports.1))?
    };
    Ok(builder.bind().await?)
}

fn update_contact(history: &mut History, address: EndpointAddr, label: Option<String>) {
    let id = address.id;
    let contact = history.contacts.entry(id).or_insert_with(|| Contact {
        username:None,
        verified_handle:None,
        label: format!("Device {}", &id.to_string()[..8]),
        address: address.clone(),
        messages: Vec::new(),
        profile: None,
    });
    contact.address = address;
    if let Some(label) = label {
        contact.label = label;
    }
}

fn checked_label(label: &str) -> Result<Option<String>> {
    let label = label.trim();
    ensure!(
        label.chars().count() <= 64 && !label.chars().any(char::is_control),
        "use a contact name of up to 64 characters"
    );
    Ok((!label.is_empty()).then(|| label.to_owned()))
}

fn checked_bio(bio: &str) -> Result<String> {
    let bio = bio.trim();
    ensure!(
        bio.chars().count() <= MAX_BIO && !bio.chars().any(|ch| ch.is_control() && ch != '\n'),
        "about text can be up to 160 characters"
    );
    Ok(bio.to_owned())
}

fn checked_handle(handle: &str) -> Result<String> {
    let trimmed = handle.trim().trim_start_matches('@');
    ensure!(
        trimmed.chars().count() <= MAX_HANDLE
            && trimmed
                .chars()
                .all(|ch| ch.is_ascii_alphanumeric() || ch == '_' || ch == '.' || ch == '-'),
        "username can use up to 40 letters, numbers, _, ., or -"
    );
    Ok(if trimmed.is_empty() {
        String::new()
    } else {
        format!("@{trimmed}")
    })
}

fn checked_avatar(avatar: Option<String>) -> Result<Option<String>> {
    use base64::{Engine, engine::general_purpose::STANDARD};
    let Some(raw) = avatar.map(|s| s.trim().to_owned()).filter(|s| !s.is_empty()) else {
        return Ok(None);
    };
    ensure!(raw.len() <= MAX_AVATAR, "profile photo is too large");
    let body = raw
        .strip_prefix("data:image/jpeg;base64,")
        .or_else(|| raw.strip_prefix("data:image/png;base64,"))
        .or_else(|| raw.strip_prefix("data:image/webp;base64,"))
        .context("profile photo must be a JPEG, PNG, or WebP image")?;
    STANDARD.decode(body).context("invalid profile photo encoding")?;
    Ok(Some(raw))
}

async fn export_outgoing_file(
    path: PathBuf,
    file_key: SecretString,
    file: &Attachment,
    mut dest: tokio::fs::File,
) -> Result<()> {
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    let mut opened = Opened::open(path, file_key).await?;
    ensure!(
        opened.metadata.length == file.length && opened.metadata.hash == file.hash,
        "attachment metadata changed"
    );
    let mut digest = Sha256::new();
    let mut bytes = Zeroizing::new(vec![0; 65536]);
    let mut total = 0u64;
    loop {
        let n = opened.reader.read(&mut bytes).await?;
        if n == 0 {
            break;
        }
        total += n as u64;
        ensure!(total <= file.length, "invalid attachment length");
        digest.update(&bytes[..n]);
        dest.write_all(&bytes[..n]).await?;
    }
    dest.flush().await?;
    ensure!(
        total == file.length && <[u8; 32]>::from(digest.finalize()) == file.hash,
        "attachment verification failed"
    );
    Ok(())
}

fn validate_name(name: &str) -> Result<()> {
    ensure!(
        !name.trim().is_empty()
            && name.len() <= 255
            && name != "."
            && name != ".."
            && !name
                .chars()
                .any(|ch| ch == '/' || ch == '\\' || ch.is_control()),
        "attachment needs a valid file name of up to 255 UTF-8 bytes"
    );
    Ok(())
}

fn validate_text(text: &str) -> Result<()> {
    ensure!(
        !text.trim().is_empty() && text.len() <= MAX_TEXT,
        "enter a message of up to 4,096 UTF-8 bytes"
    );
    Ok(())
}

fn is_hex_id(id: &str) -> bool {
    id.len() == 32
        && id
            .bytes()
            .all(|byte| byte.is_ascii_hexdigit() && !byte.is_ascii_uppercase())
}

fn random_bytes<const N: usize>() -> Result<[u8; N]> {
    let mut output = [0; N];
    getrandom::fill(&mut output)
        .map_err(|error| anyhow::anyhow!("could not generate chat randomness: {error}"))?;
    Ok(output)
}

fn random_hex<const N: usize>() -> Result<String> {
    Ok(base16ct::lower::encode_string(&random_bytes::<N>()?))
}

fn now() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs()
}

#[cfg(test)]
mod internet_tests {
    use super::*;

    #[cfg(any(unix, windows))]
    #[tokio::test]
    async fn username_repairs_existing_contact_without_overwriting_alias() -> Result<()> {
        let tmp = tempfile::tempdir()?;
        let chat = Chat::open(tmp.path().join("recipient"), SecretKey::generate()).await?;
        let peer = SecretKey::generate().public();
        let invite = Invite { version: 1, address: EndpointAddr::new(peer), code: "@user2".into() };
        chat.inner.save_contact(invite.address.clone(), None)?;
        let id = random_hex::<16>()?;
        let letter = || Request::Text {
            id: id.clone(), text: "hello".into(), sender_handle: None,
            attachment: None, reply_to: None, content: Default::default(),
        };
        chat.inner.accept(peer,letter())?;
        chat.inner.remember_lookup(&invite)?;
        let first=chat.snapshot()?.contacts.remove(0);
        assert_eq!(first.label,"@user2");
        assert_eq!(first.handle,"@user2");
        assert_eq!(first.last.unwrap().id,id);
        chat.rename(peer,"Friend")?;
        chat.inner.remember_lookup(&invite)?;
        chat.inner.accept_letter(peer,Request::Text {
            id: random_hex::<16>()?, text:"second".into(),sender_handle:None,
            attachment:None,reply_to:None,content:Default::default()
        },Some((Some("@user2".into()),now(),None)))?;
        let snapshot=chat.snapshot()?;
        assert_eq!(snapshot.contacts.len(),1);
        assert_eq!(snapshot.contacts[0].label,"Friend");
        assert_eq!(snapshot.contacts[0].handle,"@user2");
        chat.close().await;
        Ok(())
    }

    #[tokio::test]
    #[ignore = "uses Iroh's shared public relay"]
    async fn existing_contacts_chat_and_share_files_over_the_public_relay() -> Result<()> {
        let temp = tempfile::tempdir()?;
        let alice_dir = temp.path().join("alice");
        let bob_dir = temp.path().join("bob");
        let alice_key = SecretKey::generate();
        let bob_key = SecretKey::generate();
        let (alice_id, bob_id) = (alice_key.public(), bob_key.public());

        let alice = Chat::open(alice_dir.clone(), alice_key.clone()).await?;
        let bob = Chat::open(bob_dir.clone(), bob_key.clone()).await?;
        alice.pair(&bob.snapshot()?.invite, "Bob").await?;
        alice.close().await;
        bob.close().await;

        let relay = parse_relay_url(PUBLIC_RELAY)?;
        let alice = Chat::open_session(alice_dir, alice_key, Some(relay.clone()), true).await?;
        let bob = Chat::open_session(bob_dir, bob_key, Some(relay), true).await?;
        for chat in [&alice, &bob] {
            ensure!(
                chat.inner.endpoint.bound_sockets().is_empty(),
                "test must run without UDP sockets"
            );
            timeout(Duration::from_secs(30), chat.inner.endpoint.online())
                .await
                .context("public chat relay did not connect")?;
        }

        alice.enqueue(bob_id, random_hex::<16>()?, "Over the internet".into())?;
        bob.enqueue(
            alice_id,
            random_hex::<16>()?,
            "Reply over the internet".into(),
        )?;
        timeout(Duration::from_secs(30), async {
            loop {
                let arrived = |chat: &Chat, peer| {
                    chat.conversation(peer, None).is_ok_and(|thread| {
                        thread.total == 2 && thread.messages.iter().all(|msg| msg.delivered)
                    })
                };
                if arrived(&alice, bob_id) && arrived(&bob, alice_id) {
                    break;
                }
                tokio::time::sleep(Duration::from_millis(100)).await;
            }
        })
        .await
        .context("two-way chat over the relay")?;

        let input = temp.path().join("attachment.txt");
        let bytes = "Syzweft attachment relay test. Various bytes.\n".repeat(1024);
        tokio::fs::write(&input, bytes.as_bytes()).await?;
        let id = alice
            .attach(
                bob_id,
                "attachment.txt",
                tokio::fs::File::open(&input).await?,
            )
            .await?;
        timeout(Duration::from_secs(30), async {
            while !bob
                .conversation(alice_id, None)?
                .messages
                .iter()
                .any(|msg| msg.id == id)
            {
                tokio::time::sleep(Duration::from_millis(100)).await;
            }
            Ok::<_, anyhow::Error>(())
        })
        .await
        .context("file offer over the relay")??;
        let output = temp.path().join("saved.txt");
        timeout(
            Duration::from_secs(30),
            bob.save_attachment(alice_id, &id, &output),
        )
        .await
        .context("file download over the relay")??;
        assert_eq!(tokio::fs::read(output).await?, bytes.as_bytes());
        alice.close().await;
        bob.close().await;
        Ok(())
    }
}
