// Recovery is a single-writer snapshot service. Never send messaging keys,
// passphrases, filenames or cleartext content to the storage host.
use super::super::*;
pub(crate) mod parcels;
pub(crate) mod worker;
use super::{MAX_BYTES, MAX_FILES, allowed_path, existing_key, publish, snapshot_paths};
use crate::transport;
use iroh::endpoint::{RecvStream, SendStream};
use p256::elliptic_curve::subtle::ConstantTimeEq;
use serde_json::{Value, json};
#[cfg(unix)]
use std::os::unix::fs::MetadataExt;
use tempfile::TempDir;

const PROTOCOL: &[u8] = b"syzweft/account/1";
const BLOCK: usize = 4 * 1024 * 1024;
const LIMIT: usize = 24 * 1024 * 1024;
const SIGNUP: &str = "signup-v1";
pub(in crate::chat) fn service() -> String {
    #[cfg(target_os = "linux")]
    if let Ok(value) = std::env::var("SYZWEFT_ACCOUNT_SERVER") {
        return value;
    }
    option_env!("SYZWEFT_ACCOUNT_SERVER")
        .unwrap_or("https://syzweft-accounts.syzweft.workers.dev")
        .to_owned()
}
const CONFIG: &str = "recovery.enc";
pub(super) const BINDING: &str = "identity-account.enc";

fn config_path(state: &Path) -> PathBuf {
    let binding = state.join(BINDING);
    if binding.exists() {
        binding
    } else {
        state.join(CONFIG)
    }
}

fn hash(bytes: &[u8]) -> String {
    base16ct::lower::encode_string(&Sha256::digest(bytes))
}
fn valid(id: &str) -> bool {
    id.len() == 64 && id.bytes().all(|b| b.is_ascii_hexdigit())
}
fn validate_public_password(name: &str, pass: &str) -> Result<()> {
    let normalized = Zeroizing::new(pass.trim().to_lowercase());
    let clean = normalized.as_str();
    ensure!(clean.chars().count() >= 15 && pass.len() <= 1024, "Choose a password of at least 15 characters.");
    let predictable = ["password", "qwerty", "123456789", "letmein", "syzweft", "iloveyou", "abcdefghij"]
        .into_iter().chain(std::iter::once(name)).any(|word| clean.starts_with(word)
            && clean[word.len()..].chars().all(|c| !c.is_alphabetic()));
    ensure!(!predictable && clean.chars().collect::<HashSet<_>>().len() >= 5,
        "That password is too predictable. Try several unrelated words or a password manager.");
    Ok(())
}

#[test]
fn public_signup_filters_common_passwords() {
    assert!(validate_public_password("alice", "password123456789").is_err());
    assert!(validate_public_password("alice", "alice1234567890!!").is_err());
    assert!(validate_public_password("alice", "short").is_err());
    assert!(validate_public_password("alice", "snow reed studio piano").is_ok());
}

fn username(name: &str) -> Result<()> {
    ensure!(
        (3..=40).contains(&name.len())
            && name
                .bytes()
                .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'_'),
        "Use 3–40 lowercase letters, digits or underscores"
    );
    Ok(())
}
fn atomic(path: &Path, data: &[u8]) -> Result<()> {
    let dir = path.parent().context("storage directory")?;
    let mut f = NamedTempFile::new_in(dir)?;
    f.write_all(data)?;
    f.as_file().sync_all()?;
    f.persist(path)?;
    #[cfg(unix)]
    File::open(dir)?.sync_all()?;
    Ok(())
}
fn encrypt(key: &[u8; 32], plain: &[u8]) -> Result<Vec<u8>> {
    let nonce = random_bytes::<24>()?;
    let mut bytes = nonce.to_vec();
    bytes.extend(
        XChaCha20Poly1305::new(key.into())
            .encrypt(&XNonce::from(nonce), plain)
            .map_err(|_| anyhow::anyhow!("Backup encryption failed"))?,
    );
    Ok(bytes)
}
fn decrypt(key: &[u8; 32], bytes: &[u8]) -> Result<Vec<u8>> {
    let (nonce, data) = bytes.split_at_checked(24).context("Incomplete backup")?;
    let n: [u8; 24] = nonce.try_into()?;
    XChaCha20Poly1305::new(key.into())
        .decrypt(&XNonce::from(n), data)
        .map_err(|_| anyhow::anyhow!("Backup authentication failed"))
}
async fn send(s: &mut SendStream, data: &[u8]) -> Result<()> {
    ensure!(data.len() <= LIMIT, "Backup packet too large");
    s.write_all(&(data.len() as u32).to_be_bytes()).await?;
    s.write_all(data).await?;
    Ok(())
}
async fn recv(r: &mut RecvStream, limit: usize) -> Result<Vec<u8>> {
    let mut b = [0; 4];
    r.read_exact(&mut b).await?;
    let size = u32::from_be_bytes(b) as usize;
    ensure!(size <= limit, "Backup packet too large");
    let mut data = vec![0; size];
    r.read_exact(&mut data).await?;
    Ok(data)
}

#[derive(Serialize, Deserialize)]
struct Login {
    name: String,
    proof: String,
    invite: String,
    writer: String,
}
#[derive(Serialize, Deserialize, Default, Clone)]
struct Head {
    revision: u64,
    root: String,
    blocks: BTreeSet<String>,
}
#[derive(Serialize, Deserialize)]
struct Record {
    auth: String,
    writer: String,
    current: Head,
    previous: Head,
}
#[derive(Serialize, Deserialize)]
enum Request {
    Read(String),
    Put,
    Commit(Head),
    Claim(u64, String),
}
// Keep limiter state bounded even if every request carries a different name.
// Authenticated background uploads do not spend the login failure budget.
#[derive(Default)]
struct Attempts {
    recent: std::collections::VecDeque<(Instant, String, String, bool)>,
}
impl Attempts {
    fn allow(&mut self, source: &str, name: &str, signup: bool) -> Result<()> {
        while self
            .recent
            .front()
            .is_some_and(|r| r.0.elapsed() >= Duration::from_secs(60))
        {
            self.recent.pop_front();
        }
        let per_source = self.recent.iter().filter(|r| r.1 == source).count();
        let per_name = self.recent.iter().filter(|r| r.2 == name && !r.3).count();
        let registrations = self.recent.iter().filter(|r| r.3).count();
        ensure!(
            self.recent.len() < 256
                && per_source < 20
                && per_name < 6
                && (!signup
                    || (registrations < 12
                        && self.recent.iter().filter(|r| r.3 && r.1 == source).count() < 3)),
            "Too many attempts. Please wait one minute."
        );
        Ok(())
    }
}
struct Host {
    root: PathBuf,
    invite: String,
    beta: bool,
    lock: Mutex<()>,
    attempts: Mutex<Attempts>,
}
impl Host {
    fn login(&self, l: &Login, source: String) -> Result<Head> {
        username(&l.name)?;
        ensure!(
            valid(&l.proof) && (l.writer.is_empty() || valid(&l.writer)),
            "Invalid account request"
        );
        let _guard = self.lock.lock().unwrap();
        let signup =
            !l.invite.is_empty() && !self.root.join(format!("user-{}/record", l.name)).exists();
        let mut attempts = self.attempts.lock().unwrap();
        attempts.allow(&source, &l.name, signup)?;
        let result = self.authenticate(l);
        if result.is_err() || signup {
            attempts.recent.push_back((
                Instant::now(),
                source,
                l.name.clone(),
                signup && result.is_ok(),
            ));
        }
        result
    }
    fn authenticate(&self, l: &Login) -> Result<Head> {
        let dir = self.root.join(format!("user-{}", l.name));
        let path = dir.join("record");
        let auth = hash(l.proof.as_bytes());
        if !path.exists() && !l.invite.is_empty() {
            ensure!(
                (bool::from(self.invite.as_bytes().ct_eq(l.invite.as_bytes()))
                    || (self.beta && l.invite == SIGNUP))
                    && valid(&l.writer),
                "Invalid registration invitation"
            );
            if self.beta {
                let count = fs::read_dir(&self.root)?
                    .flatten()
                    .filter(|f| f.file_name().to_string_lossy().starts_with("user-"))
                    .count();
                ensure!(count < 10, "Early access is full. Please try again later.");
            }
            fs::create_dir_all(&dir)?;
            atomic(
                &path,
                &serde_json::to_vec(&Record {
                    auth: auth.clone(),
                    writer: hash(l.writer.as_bytes()),
                    current: Head::default(),
                    previous: Head::default(),
                })?,
            )?;
            #[cfg(unix)]
            File::open(&self.root)?.sync_all()?;
        }
        let mut rec: Record =
            serde_json::from_slice(&fs::read(&path).context("Check your username and password.")?)?;
        ensure!(
            bool::from(rec.auth.as_bytes().ct_eq(auth.as_bytes())),
            "Check your username and password."
        );
        if !l.invite.is_empty()
            && rec.current.revision == 0
            && valid(&l.writer)
            && rec.writer != hash(l.writer.as_bytes())
        {
            // An interrupted enrollment has no published history. Only the
            // authenticated account holder can retry it with a new writer.
            rec.writer = hash(l.writer.as_bytes());
            atomic(&path, &serde_json::to_vec(&rec)?)?;
        }
        if !l.writer.is_empty() {
            ensure!(
                rec.writer == hash(l.writer.as_bytes()),
                "Backup access moved to another installation"
            );
        }
        Ok(rec.current)
    }
    fn process(&self, l: &Login, op: Request, data: Vec<u8>) -> Result<Vec<u8>> {
        let _guard = self.lock.lock().unwrap();
        let dir = self.root.join(format!("user-{}", l.name));
        let path = dir.join("record");
        let mut rec: Record = serde_json::from_slice(&fs::read(&path)?)?;
        let writer = !l.writer.is_empty() && rec.writer == hash(l.writer.as_bytes());
        match op {
            Request::Read(id) => {
                ensure!(valid(&id), "Invalid object");
                return Ok(fs::read(dir.join(id))?);
            }
            Request::Claim(rev, token) => {
                ensure!(
                    l.writer.is_empty() && rev == rec.current.revision && rev > 0 && valid(&token),
                    "Backup changed, retry restore"
                );
                rec.writer = hash(token.as_bytes());
            }
            Request::Put => {
                ensure!(writer, "Backup writer changed");
                let file = dir.join(hash(&data));
                if !file.exists() {
                    if self.beta {
                        let mut used = 0u64;
                        for f in fs::read_dir(&dir)? {
                            used += f?.metadata()?.len().max(4096);
                        }
                        ensure!(
                            used + data.len() as u64 <= 1024 * 1024 * 1024,
                            "Account storage full"
                        );
                    }
                    atomic(&file, &data)?;
                }
                return Ok(vec![]);
            }
            Request::Commit(next) => {
                ensure!(
                    writer
                        && next.revision == rec.current.revision + 1
                        && next.blocks.contains(&next.root),
                    "Backup changed, retry"
                );
                for id in &next.blocks {
                    ensure!(valid(id) && dir.join(id).is_file(), "Missing backup object");
                }
                rec.previous = rec.current;
                rec.current = next;
            }
        }
        atomic(&path, &serde_json::to_vec(&rec)?)?;
        for entry in fs::read_dir(&dir)?.flatten() {
            let id = entry.file_name().to_string_lossy().into_owned();
            if valid(&id) && !rec.current.blocks.contains(&id) && !rec.previous.blocks.contains(&id)
            {
                let _ = fs::remove_file(entry.path());
            }
        }
        Ok(vec![])
    }
    async fn handle(self: Arc<Self>, conn: Connection, source: String) -> Result<()> {
        ensure!(hybrid_key_exchange(&conn), "Transport unavailable");
        let (mut s, mut r) = timeout(CONTROL_TIMEOUT, conn.accept_bi()).await??;
        let packet = timeout(CONTROL_TIMEOUT, recv(&mut r, 2048)).await??;
        if let Ok(op) = serde_json::from_slice::<parcels::Op>(&packet) {
            return self.parcel(op, s, r).await;
        }
        let login: Login = serde_json::from_slice(&packet)?;
        let result = self
            .login(&login, source)
            .and_then(|h| Ok(serde_json::to_vec(&h)?));
        respond(&mut s, result).await?;
        loop {
            let op: Request = serde_json::from_slice(
                &timeout(Duration::from_secs(180), recv(&mut r, LIMIT)).await??,
            )?;
            let data = if matches!(op, Request::Put) {
                timeout(Duration::from_secs(180), recv(&mut r, LIMIT)).await??
            } else {
                vec![]
            };
            respond(&mut s, self.process(&login, op, data)).await?;
        }
    }
}
async fn respond(s: &mut SendStream, result: Result<Vec<u8>>) -> Result<()> {
    match result {
        Ok(data) => {
            send(s, b"").await?;
            send(s, &data).await
        }
        Err(e) => {
            send(s, e.to_string().as_bytes()).await?;
            s.finish()?;
            let _ = timeout(CONTROL_TIMEOUT, s.stopped()).await;
            bail!("Request rejected")
        }
    }
}
async fn listen(ep: Endpoint, host: Arc<Host>) {
    let slots = Arc::new(Semaphore::new(8));
    while let Some(incoming) = ep.accept().await {
        let Ok(permit) = slots.clone().try_acquire_owned() else {
            incoming.refuse();
            continue;
        };
        let source = match incoming.remote_addr() {
            iroh::endpoint::IncomingAddr::Ip(socket) => socket.ip().to_string(),
            iroh::endpoint::IncomingAddr::Relay { endpoint_id, .. } => endpoint_id.to_string(),
            _ => "other".to_owned(),
        };
        let h = host.clone();
        tokio::spawn(async move {
            let _permit = permit;
            let _ = timeout(Duration::from_secs(3600), async {
                h.handle(timeout(CONTROL_TIMEOUT, incoming).await??, source)
                    .await
            })
            .await;
        });
    }
}
#[cfg(unix)]
pub async fn serve(root: PathBuf, direct: bool) -> Result<()> {
    use std::os::unix::fs::DirBuilderExt;
    fs::DirBuilder::new()
        .recursive(true)
        .mode(0o700)
        .create(&root)?;
    let lock = File::open(&root)?;
    lock.try_lock()?;
    let path = root.join("server.key");
    if !path.exists() {
        atomic(&path, &random_bytes::<32>()?)?;
    }
    let key = SecretKey::from_bytes(&fs::read(path)?.as_slice().try_into()?);
    let invite_path = root.join("invite");
    if !invite_path.exists() {
        atomic(&invite_path, random_hex::<16>()?.as_bytes())?;
    }
    let invite = fs::read_to_string(&invite_path)?;
    ensure!(invite.len() == 32, "Invalid invite");
    let relay = if direct {
        None
    } else {
        Some(parse_relay_url(PUBLIC_RELAY)?)
    };
    let previous = fs::read_to_string(root.join("address"))
        .ok()
        .and_then(|s| s.split_once('@')?.1.parse::<SocketAddr>().ok());
    let ep = if direct {
        let port = previous.map_or(0, |a| a.port());
        Endpoint::builder(presets::Minimal)
            .secret_key(key)
            .relay_mode(RelayMode::Disabled)
            .alpns(vec![PROTOCOL.to_vec()])
            .bind_addr((Ipv4Addr::UNSPECIFIED, port))?
            .bind()
            .await?
    } else {
        transport::bind(key, relay.as_ref(), PROTOCOL).await?
    };
    let mut address = ep.id().to_string();
    if direct {
        let addr = ep.addr();
        // Interface order can change on a laptop when a VPN starts.
        // Keep advertising the previously configured LAN IP when still bound.
        let ip = addr
            .ip_addrs()
            .find(|a| a.is_ipv4() && Some(**a) == previous)
            .or_else(|| addr.ip_addrs().find(|a| a.is_ipv4()))
            .context("No direct IPv4 address")?;
        address.push_str(&format!("@{ip}"));
    }
    atomic(&root.join("address"), address.as_bytes())?;
    // Share only with invited users. Never print the invitation or embed it in a client.
    atomic(
        &root.join("signup-code"),
        format!("{address}#{invite}").as_bytes(),
    )?;
    println!(
        "Backup server {}\nRegistration invite stored in {}",
        address,
        invite_path.display()
    );
    listen(
        ep,
        Arc::new(Host {
            root,
            invite,
            beta: std::env::var("SYZWEFT_BETA_SIGNUPS").as_deref() == Ok("1"),
            lock: Mutex::new(()),
            attempts: Mutex::default(),
        }),
    )
    .await;
    Ok(())
}

#[derive(Serialize, Deserialize, Clone)]
struct Credentials {
    name: String,
    server: String,
    proof: String,
    key: [u8; 32],
    writer: String,
}
fn address(server: &str) -> Result<EndpointAddr> {
    let (id, direct) = server
        .split_once('@')
        .map_or((server, None), |(a, b)| (a, Some(b)));
    let target = EndpointAddr::new(id.parse().context("Enter the backup server ID")?);
    Ok(if let Some(ip) = direct {
        target.with_ip_addr(ip.parse()?)
    } else {
        target.with_relay_url(parse_relay_url(PUBLIC_RELAY)?)
    })
}
impl Credentials {
    fn derive(name: String, server: String, password: &str) -> Result<Self> {
        username(&name)?;
        let id = if worker::hosted(&server) {
            worker::validate(&server)?;
            server.clone()
        } else {
            address(&server)?.id.to_string()
        };
        let mut bytes = Zeroizing::new([0u8; 64]);
        let salt = format!("syzweft/account/1/{id}/{name}");
        let params = scrypt::Params::new(16, 8, 1).expect("valid scrypt parameters");
        scrypt::scrypt(
            password.as_bytes(),
            salt.as_bytes(),
            &params,
            &mut bytes[..],
        )
        .map_err(|_| anyhow::anyhow!("Account key unavailable"))?;
        Ok(Self {
            name,
            server,
            proof: base16ct::lower::encode_string(&bytes[..32]),
            key: bytes[32..].try_into()?,
            writer: random_hex::<32>()?,
        })
    }
    async fn connect(&self, invite: &str, restore: bool) -> Result<(Session, Head)> {
        ensure!(
            !worker::hosted(&self.server),
            "Hosted accounts have no backup service"
        );
        let addr = address(&self.server)?;
        let ep = transport::bind(SecretKey::generate(), addr.relay_urls().next(), PROTOCOL).await?;
        let conn = ep.connect(addr, PROTOCOL).await?;
        ensure!(hybrid_key_exchange(&conn), "Unsupported backup transport");
        let (mut s, r) = conn.open_bi().await?;
        send(
            &mut s,
            &serde_json::to_vec(&Login {
                name: self.name.clone(),
                proof: self.proof.clone(),
                invite: invite.into(),
                writer: if restore {
                    String::new()
                } else {
                    self.writer.clone()
                },
            })?,
        )
        .await?;
        let mut session = Session {
            _ep: ep,
            _conn: conn,
            s,
            r,
        };
        let head = serde_json::from_slice(&session.reply().await?)?;
        Ok((session, head))
    }
}
struct Session {
    _ep: Endpoint,
    _conn: Connection,
    s: SendStream,
    r: RecvStream,
}
impl Drop for Session {
    fn drop(&mut self) {
        // Keep the endpoint alive long enough to deliver the close frame.
        // Otherwise short logins can occupy the server until the idle timeout.
        self._conn.close(0u32.into(), b"finished");
        if let Ok(runtime) = tokio::runtime::Handle::try_current() {
            let endpoint = self._ep.clone();
            runtime.spawn(async move { endpoint.close().await });
        }
    }
}
impl Session {
    async fn reply(&mut self) -> Result<Vec<u8>> {
        let err = recv(&mut self.r, 1024).await?;
        ensure!(err.is_empty(), "{}", String::from_utf8_lossy(&err));
        recv(&mut self.r, LIMIT).await
    }
    async fn call(&mut self, op: Request, data: &[u8]) -> Result<Vec<u8>> {
        timeout(Duration::from_secs(180), async {
            send(&mut self.s, &serde_json::to_vec(&op)?).await?;
            if matches!(op, Request::Put) {
                send(&mut self.s, data).await?;
            }
            self.reply().await
        })
        .await
        .context("Backup connection timed out")?
    }
}
impl Session {
    async fn put(&mut self, key: &[u8; 32], data: &[u8]) -> Result<String> {
        let sealed = encrypt(key, data)?;
        let id = hash(&sealed);
        self.call(Request::Put, &sealed).await?;
        Ok(id)
    }
    async fn get(&mut self, key: &[u8; 32], id: &str) -> Result<Vec<u8>> {
        ensure!(valid(id), "Invalid backup reference");
        let bytes = self.call(Request::Read(id.into()), &[]).await?;
        ensure!(hash(&bytes) == id, "Damaged backup object");
        decrypt(key, &bytes)
    }
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq)]
struct Stamp {
    inode: u64,
    seconds: i64,
    nanos: i64,
    size: u64,
}
#[cfg(windows)]
fn stamp(m: fs::Metadata) -> Stamp {
    use std::os::windows::fs::MetadataExt;
    let ticks = m.last_write_time();
    Stamp { inode: m.creation_time(), seconds: (ticks / 10_000_000) as i64,
            nanos: ((ticks % 10_000_000) * 100) as i64, size: m.len() }
}
#[cfg(unix)]
fn stamp(m: fs::Metadata) -> Stamp {
    Stamp {
        inode: m.ino(),
        seconds: m.mtime(),
        nanos: m.mtime_nsec(),
        size: m.len(),
    }
}
#[derive(Serialize, Deserialize, Clone)]
struct Entry {
    stamp: Stamp,
    blocks: Vec<String>,
}
#[derive(Serialize, Deserialize, Clone, Default)]
struct Manifest {
    revision: u64,
    time: u64,
    identity: String,
    files: BTreeMap<String, Entry>,
}
#[derive(Serialize, Deserialize)]
struct Config {
    creds: Credentials,
    last: Manifest,
}
fn local_key(key: &SecretKey) -> [u8; 32] {
    let mut h = Sha256::new();
    h.update(b"syzweft recovery settings v1\0");
    h.update(key.to_bytes());
    h.finalize().into()
}
fn save(state: &Path, key: &SecretKey, cfg: &Config) -> Result<()> {
    if worker::hosted(&cfg.creds.server) {
        // Only the local username and origin belong in a portable backup.
        let label = Zeroizing::new(serde_json::to_vec(&(&cfg.creds.name, &cfg.creds.server))?);
        return atomic(&state.join(BINDING), &encrypt(&local_key(key), &label)?);
    }
    atomic(
        &state.join(CONFIG),
        &encrypt(&local_key(key), &Zeroizing::new(serde_json::to_vec(cfg)?))?,
    )
}
fn load(state: &Path, key: &SecretKey) -> Result<Config> {
    if state.join(BINDING).exists() {
        let label = Zeroizing::new(decrypt(&local_key(key), &fs::read(state.join(BINDING))?)?);
        let (name, server): (String, String) = serde_json::from_slice(&label)?;
        worker::validate(&server)?;
        username(&name)?;
        return Ok(Config {
            creds: Credentials {
                name,
                server,
                proof: String::new(),
                key: [0; 32],
                writer: String::new(),
            },
            last: Manifest::default(),
        });
    }
    Ok(serde_json::from_slice(&Zeroizing::new(decrypt(
        &local_key(key),
        &fs::read(state.join(CONFIG))?,
    )?))?)
}
pub(super) fn binding_slot(state: &Path, key: &SecretKey) -> Result<Option<String>> {
    if !state.join(BINDING).exists() {
        return Ok(None);
    }
    let c = load(state, key)?.creds;
    Ok(Some(hash(&serde_json::to_vec(&(&c.server, &c.name))?)))
}

fn files(state: &Path) -> Result<BTreeMap<String, Stamp>> {
    let mut result = BTreeMap::new();
    let mut total = 0;
    let paths = snapshot_paths(state)?;
    for name in paths {
        let meta = fs::symlink_metadata(state.join(&name))?;
        ensure!(
            meta.is_file() && meta.len() <= MAX_BYTES - total,
            "Invalid or oversized backup"
        );
        total += meta.len();
        result.insert(name, stamp(meta));
    }
    Ok(result)
}
async fn backup(state: &Path, key: &SecretKey, cfg: &mut Config, force: bool) -> Result<()> {
    let list = files(state)?;
    backup_files(state, key, cfg, force, list).await
}
async fn backup_files(
    state: &Path,
    key: &SecretKey,
    cfg: &mut Config,
    force: bool,
    list: BTreeMap<String, Stamp>,
) -> Result<()> {
    let previous = &cfg.last;
    let unchanged = previous.files.len() == list.len()
        && list
            .iter()
            .all(|(name, s)| previous.files.get(name).is_some_and(|f| f.stamp == *s));
    if unchanged && !force {
        return Ok(());
    }
    let c = &cfg.creds;
    let (mut session, head) = timeout(Duration::from_secs(35), c.connect("", false))
        .await
        .context("Can’t reach your account host. Check your connection and try again.")??;
    ensure!(
        head.revision >= previous.revision,
        "Older backup on server, automatic uploads paused"
    );
    if unchanged && head.revision == previous.revision {
        return Ok(());
    }
    let mut next = Manifest {
        revision: head.revision + 1,
        time: now(),
        identity: key.public().to_string(),
        ..Default::default()
    };
    let mut ids = BTreeSet::new();
    for (name, st) in list {
        let mut entry = Entry {
            stamp: st,
            blocks: vec![],
        };
        if let Some(old) = previous
            .files
            .get(&name)
            .filter(|f| f.stamp == entry.stamp && f.blocks.iter().all(|b| head.blocks.contains(b)))
        {
            entry.blocks = old.blocks.clone();
        } else {
            let mut file = File::open(state.join(&name))?;
            ensure!(
                stamp(file.metadata()?) == entry.stamp,
                "File changed during backup, retrying"
            );
            let mut remaining = entry.stamp.size;
            while remaining > 0 {
                let mut block = vec![0; remaining.min(BLOCK as u64) as usize];
                file.read_exact(&mut block)?;
                remaining -= block.len() as u64;
                entry.blocks.push(session.put(&c.key, &block).await?);
            }
        }
        ids.extend(entry.blocks.iter().cloned());
        next.files.insert(name, entry);
    }
    let root = session.put(&c.key, &serde_json::to_vec(&next)?).await?;
    ids.insert(root.clone());
    session
        .call(
            Request::Commit(Head {
                revision: next.revision,
                root,
                blocks: ids,
            }),
            &[],
        )
        .await?;
    let updated = Config {
        creds: cfg.creds.clone(),
        last: next,
    };
    save(state, key, &updated)?;
    *cfg = updated;
    Ok(())
}
async fn restore(state: &Path, c: Credentials, password: SecretString) -> Result<()> {
    ensure!(
        !state.exists() || fs::read_dir(state)?.next().is_none(),
        "Restore requires a fresh installation"
    );
    let (mut session, head) = timeout(Duration::from_secs(35), c.connect("", true))
        .await
        .context("Can’t reach your account host. Check your connection and try again.")??;
    ensure!(head.revision > 0, "This account has no completed backup");
    let mut last: Manifest = serde_json::from_slice(&session.get(&c.key, &head.root).await?)?;
    ensure!(
        last.revision == head.revision
            && last.files.contains_key("device.key")
            && last.files.len() <= MAX_FILES,
        "Invalid backup manifest"
    );
    let parent = state.parent().context("Missing storage directory")?;
    fs::create_dir_all(parent)?;
    let stage = TempDir::new_in(parent)?;
    let mut total = 0;
    for (name, entry) in &mut last.files {
        ensure!(
            allowed_path(name) && entry.stamp.size <= MAX_BYTES - total,
            "Invalid backup path or size"
        );
        total += entry.stamp.size;
        let dest = stage.path().join(name);
        let dir = dest.parent().unwrap();
        fs::create_dir_all(dir)?;
        let mut f = File::create_new(dest.as_path())?;
        let mut left = entry.stamp.size;
        for id in &entry.blocks {
            let block = session.get(&c.key, id).await?;
            ensure!(
                left > 0 && block.len() as u64 == left.min(BLOCK as u64),
                "Incorrect backup block length"
            );
            f.write_all(&block)?;
            left -= block.len() as u64;
        }
        ensure!(left == 0, "Incomplete backup");
        f.sync_all()?;
        entry.stamp = stamp(f.metadata()?);
        #[cfg(unix)]
        for d in dir.ancestors().take_while(|d| d.starts_with(stage.path())) {
            #[cfg(unix)]
            File::open(d)?.sync_all()?;
        }
    }
    let key = existing_key(stage.path(), password)?;
    ensure!(
        key.public().to_string() == last.identity,
        "Wrong identity in backup"
    );
    Store::open(stage.path(), &key)?;
    ChatNetwork::load(stage.path())?.relay()?;
    let claim = Request::Claim(last.revision, c.writer.clone());
    save(stage.path(), &key, &Config { creds: c, last })?;
    if state.exists() {
        fs::remove_dir(state)?;
    }
    session.call(claim, &[]).await?;
    publish(stage.path(), state)
}

pub(in crate::chat) fn bind_profile(store: &mut Store, path: &Path, key: &SecretKey) -> Result<()> {
    if !path.join(BINDING).is_file() {
        return Ok(());
    }
    let name = load(path, key)?.creds.name;
    if store.history.account_name != name || store.history.profile.handle != format!("@{name}") {
        let mut h = store.history.clone();
        h.account_name = name;
        // Do not outrank a primary profile while awaiting its first snapshot.
        if h.devices.parent.is_none() {
            h.profile.revision = h.profile.revision.saturating_add(1);
        }
        store.save(h)?;
    }
    Ok(())
}

fn install_profile(
    store: &mut Store,
    name: &str,
    saved: Option<(UserProfile, bool)>,
) -> Result<()> {
    let mut next = store.history.clone();
    next.account_name = name.to_owned();
    next.profile_ready = true;
    if let Some((profile, listed)) = saved {
        next.uploaded_revision = profile.revision;
        next.profile = profile;
        next.discoverable = listed;
    } else if next.devices.parent.is_none() {
        next.profile.revision = next.profile.revision.saturating_add(1);
    }
    store.save(next)
}

// Upgrade existing account installations at the next password unlock. Existing
// accounts have only a local binding, so provisioning needs one online login.
impl Chat {
    pub fn upgrade_profile(&self, password: SecretString) {
        {
            let store = self.inner.store.lock().unwrap();
            let h = &store.history;
            if h.account_name.is_empty() || h.profile_ready || h.devices.parent.is_some() {
                return;
            }
        }
        let weak = Arc::downgrade(&self.inner);
        let key = self.recovery.key.clone();
        let wake = self.recovery.wake.clone();
        let path = self.inner.file_root.parent().unwrap().to_owned();
        tokio::spawn(async move {
            let outcome: Result<()> = async {
                let c = load(&path, &key)?.creds;
                let creds = tokio::task::spawn_blocking(move || {
                    Credentials::derive(c.name, c.server, password.expose_secret())
                })
                .await??;
                ensure!(
                    worker::authenticate(&creds, None, "").await?.public() == key.public(),
                    "Different account"
                );
                let saved = worker::restore_profile(&creds, &key).await?;
                if let Some(inner) = weak.upgrade() {
                    let mut store = inner.store.lock().unwrap();
                    if !store.history.profile_ready {
                        install_profile(&mut store, &creds.name, saved)?;
                        wake.notify_one();
                    }
                }
                Ok(())
            }
            .await;
            // A failed upgrade must not prevent offline unlock. Retry next time.
            drop(outcome);
        });
    }
}

async fn publish_profile(
    inner: &std::sync::Weak<Inner>,
    key: &SecretKey,
    creds: &Credentials,
) -> Result<()> {
    let Some(inner) = inner.upgrade() else {
        return Ok(());
    };
    let (p, listed) = {
        let store = inner.store.lock().unwrap();
        let h = &store.history;
        if h.devices.parent.is_some()
            || !h.profile_ready
            || h.profile.revision <= h.uploaded_revision
        {
            return Ok(());
        }
        (h.profile.clone(), h.discoverable)
    };
    worker::upload(creds, key, &p, listed).await?;
    let mut store = inner.store.lock().unwrap();
    let mut h = store.history.clone();
    h.uploaded_revision = p.revision;
    store.save(h)
}

// Only a pending password login can be replaced. Verify ownership and prepare
// the recovered store in isolation before closing the waiting session.
#[cfg(target_os = "android")]
pub(crate) async fn recover_pending(state: &Path, chat: &Chat, req: Command) -> Result<TempDir> {
    let cfg = load(state, &chat.recovery.key)?;
    ensure!(
        state.join(BINDING).is_file(),
        "This device has no hosted account"
    );
    let owner = chat.inner.owner.get().context("Already the main device")?;
    let check = || -> Result<()> {
        let store = chat.inner.store.lock().unwrap();
        let d = &store.history.devices;
        ensure!(
            !d.ready && !d.revoked && d.parent.as_ref().map(|p| p.id) == Some(*owner),
            "This device is no longer waiting for sync."
        );
        Ok(())
    };
    check()?;
    let pass = SecretString::from(req.passphrase);
    let password = pass.clone();
    let name = cfg.creds.name.clone();
    let c = cfg.creds;
    let creds = tokio::task::spawn_blocking(move || {
        Credentials::derive(c.name, c.server, password.expose_secret())
    })
    .await??;
    let key = worker::authenticate(&creds, None, &req.passkey).await?;
    ensure!(
        key.public() == *owner,
        "Account does not match the waiting device"
    );
    let saved = worker::restore_profile(&creds, &key).await?;
    let stage = tempfile::Builder::new()
        .prefix("previous-pending-")
        .tempdir_in(state.parent().context("Missing app directory")?)?;
    crate::identity::install(stage.path(), &key, pass)?;
    save(
        stage.path(),
        &key,
        &Config {
            creds,
            last: Manifest::default(),
        },
    )?;
    let mut store = Store::open(stage.path(), &key)?;
    let current = chat.inner.store.lock().unwrap().history.profile.clone();
    if current.revision > saved.as_ref().map_or(0, |(p, _)| p.revision) {
        store.history.profile = current;
        store.history.discoverable = saved.as_ref().is_some_and(|(_,listed)|*listed);
        install_profile(&mut store, &name, None)?;
    } else {
        install_profile(&mut store, &name, saved)?;
    }
    check()?;
    Ok(stage)
}

pub(crate) struct Agent {
    status: Arc<Mutex<Value>>,
    wake: Arc<Notify>,
    task: JoinHandle<()>,
    key: SecretKey,
}
impl Drop for Agent {
    fn drop(&mut self) {
        self.task.abort();
    }
}
fn status(cfg: &Config, phase: &str) -> Value {
    if worker::hosted(&cfg.creds.server) {
        return json!({"identity_only":true,"name":cfg.creds.name,"phase":"On this device"});
    }
    json!({"identity_only":false,"name":cfg.creds.name,"server":cfg.creds.server,"last":cfg.last.time,"phase":phase,"files":cfg.last.files.keys().filter(|n|n.starts_with("chat-files/")).count()})
}
impl Agent {
    pub(crate) fn request_profile(&self) {
        self.wake.notify_one();
    }
    pub(in crate::chat) fn start(
        state: PathBuf,
        key: SecretKey,
        inner: std::sync::Weak<Inner>,
    ) -> Self {
        let wake = Arc::new(Notify::new());
        let notify = wake.clone();
        let status_ref = Arc::new(Mutex::new(json!({})));
        let view = status_ref.clone();
        let secret = key.clone();
        let task = tokio::spawn(async move {
            let mut force = false;
            let mut delay = 20u64;
            // Cache the decrypted manifest only for this unlocked session. The
            // recovery file is replaced atomically on enrollment and commit.
            let mut cached: Option<(Stamp, Config)> = None;
            loop {
                let path = config_path(&state);
                if path.exists() && !state.join("chat-moved").exists() {
                    let result: Result<()> = async {
                        let version = stamp(fs::metadata(&path)?);
                        if cached.as_ref().is_none_or(|(old, _)| old != &version) {
                            cached = Some((version, load(&state, &secret)?));
                        }
                        let (version, cfg) = cached.as_mut().context("Missing backup settings")?;
                        if worker::hosted(&cfg.creds.server) {
                            publish_profile(&inner, &secret, &cfg.creds).await?;
                            *view.lock().unwrap() = status(cfg, "On this device");
                            return Ok(());
                        }
                        let folder = state.clone();
                        let list = tokio::task::spawn_blocking(move || files(&folder)).await??;
                        let changed = cfg.last.revision == 0
                            || list.len() != cfg.last.files.len()
                            || list
                                .iter()
                                .any(|(n, s)| cfg.last.files.get(n).is_none_or(|e| e.stamp != *s));
                        if force || changed {
                            *view.lock().unwrap() = status(cfg, "Backing up…");
                            backup_files(&state, &secret, cfg, force, list).await?;
                            *version = stamp(fs::metadata(&path)?);
                        }
                        *view.lock().unwrap() = status(cfg, "Up to date");
                        Ok(())
                    }
                    .await;
                    match result {
                        Ok(()) => {
                            delay = if cached
                                .as_ref()
                                .is_some_and(|(_, c)| worker::hosted(&c.creds.server))
                            {
                                15
                            } else {
                                20
                            }
                        }
                        Err(e) => {
                            let phase = format!("Retry pending · {e}");
                            *view.lock().unwrap() = cached
                                .as_ref()
                                .map(|(_, c)| status(c, &phase))
                                .unwrap_or_else(|| json!({"phase":phase}));
                            delay = (delay * 2).min(600);
                        }
                    }
                } else {
                    cached = None;
                    delay = 20;
                }
                force = tokio::select! {
                    _ = notify.notified() => true,
                    _ = tokio::time::sleep(Duration::from_secs(delay)) => false
                };
            }
        });
        Self {
            status: status_ref,
            wake,
            task,
            key,
        }
    }
}
#[derive(Deserialize, Default)]
#[serde(default)]
pub struct Command {
    standalone: bool,
    pub(crate) action: String,
    name: String,
    server: String,
    passphrase: String,
    passkey: String,
    invite: String,
}
impl Command {
    // A private host can issue one pasteable code. Keep the invitation out of
    // saved addresses, account slot names and all sign-in requests.
    fn unpack_code(&mut self) -> Result<()> {
        if !matches!(self.action.as_str(), "create" | "restore" | "register") {
            return Ok(());
        }
        let code = self.server.trim();
        if let Some((server, invite)) = code.split_once('#') {
            ensure!(
                !server.is_empty()
                    && invite.len() == 32
                    && invite.bytes().all(|c| c.is_ascii_hexdigit()),
                "Paste the complete invite code from your host."
            );
            if self.action != "restore" {
                self.invite = invite.to_owned();
            }
            self.server = server.to_owned();
        }
        if self.action == "restore" {
            self.invite.clear();
        }
        if !self.server.trim().is_empty() {
            address(self.server.trim()).context("Check the code from your host.")?;
        }
        Ok(())
    }
}
// Keep secondary accounts out of the current identity and its backups.
#[cfg(not(target_os = "android"))]
pub async fn desktop(root: &Path, chat: Option<&Chat>, mut req: Command) -> Result<Value> {
    req.unpack_code()?;
    if let Some(chat) = chat {
        let dir = chat
            .inner
            .file_root
            .parent()
            .context("Missing account directory")?;
        ensure!(
            chat.inner.owner.get().is_none() || req.action == "options",
            "Manage backups on the phone"
        );
        return run(dir, Some(chat), req).await;
    }
    if !matches!(req.action.as_str(), "create" | "restore") {
        return run(root, None, req).await;
    }
    let name = req.name.trim().to_lowercase();
    username(&name)?;
    let server = if req.server.trim().is_empty() {
        service()
    } else {
        req.server.trim().to_owned()
    };
    let slot = hash(&serde_json::to_vec(&(&server, &name))?);
    let dir = root.join("accounts").join(&slot);
    if req.action == "restore" {
        for candidate in [dir.as_path(), root] {
            if config_path(candidate).is_file() && candidate.join("device.key").is_file() {
                if let Ok(key) = existing_key(candidate, SecretString::from(req.passphrase.clone()))
                    && let Ok(cfg) = load(candidate, &key)
                    && cfg.creds.name == name
                    && cfg.creds.server == server
                {
                    return Ok(json!({"restored":true,"slot":if candidate==root{""}else{&slot}}));
                }
            }
        }
    }
    let mut value = run(&dir, None, req).await?;
    value["slot"] = json!(slot);
    Ok(value)
}
pub async fn run(state: &Path, chat: Option<&Chat>, mut req: Command) -> Result<Value> {
    req.unpack_code()?;
    let default_server = service();
    if req.action == "options" {
        return Ok(
            json!({"archive":cfg!(not(any(target_os="ios",target_os="android"))),"managed":!default_server.is_empty(),"identity_only":worker::hosted(&default_server)}),
        );
    }
    if req.action == "enroll_passkey" {
        let chat = chat.context("Unlock your main device first.")?;
        ensure!(chat.inner.owner.get().is_none(), "Use your main device.");
        let key = &chat.recovery.key;
        let c = load(state, key)?.creds;
        worker::validate(&c.server)?;
        let code = req.passkey.trim();
        ensure!(is_hex_id(code), "Paste the full passkey code.");
        let response = worker::client(&c.server, &c.name, Some(&worker::writer(key)))?
            .post(format!("{}/v1/passkey/enroll", c.server))
            .header("X-Passkey",code).body(Vec::new()).send().await?;
        return match response.status().as_u16() {
            200 => Ok(json!({"enrolled":true})),
            409 => bail!("This account already has a passkey."),
            _ => bail!("Could not add passkey. Use a fresh code on your main device."),
        };
    }
    let agent = chat.map(|c| &c.recovery);
    if matches!(req.action.as_str(), "status" | "sync") {
        let a = agent.context("Unlock chats first")?;
        if req.action == "status"
            && a.status.lock().unwrap()["name"].is_null()
            && config_path(state).exists()
        {
            return Ok(status(&load(state, &a.key)?, "Checking backup…"));
        }
        if req.action == "sync" {
            ensure!(
                !state.join(BINDING).exists(),
                "Export an encrypted backup on this device"
            );
            a.wake.notify_one();
        }
        return Ok(a.status.lock().unwrap().clone());
    }
    let create = req.action == "create";
    let restore_mode = req.action == "restore";
    ensure!(
        create || restore_mode || req.action == "register",
        "Unknown account action"
    );
    ensure!(
        (create || restore_mode) == chat.is_none(),
        "Choose restore on a fresh install or enroll from Settings"
    );
    let dir = state.to_owned();
    let pass = SecretString::from(req.passphrase);
    let password = pass.clone();
    let name = req.name.trim().to_lowercase();
    let managed = req.server.trim().is_empty() && !default_server.is_empty();
    let server = if managed {
        default_server
    } else {
        req.server.trim().to_owned()
    };
    let invitation = if managed { SIGNUP } else { req.invite.trim() };
    if !restore_mode && worker::hosted(&server) {
        validate_public_password(&name, pass.expose_secret())?;
    }
    if create {
        ensure!(
            pass.expose_secret().chars().count() >= 12 && !pass.expose_secret().trim().is_empty(),
            "Choose a password of at least 12 characters"
        );
        ensure!(
            !state.exists() || fs::read_dir(state)?.next().is_none(),
            "Unlock your existing account first"
        );
    }
    if !restore_mode {
        ensure!(
            !invitation.is_empty(),
            "Paste the full invite code from your host."
        );
    }
    username(&name)?;
    if worker::hosted(&server) {
        worker::validate(&server)?;
    } else {
        address(&server)?;
    }
    let current = agent.map(|a| a.key.public());
    let creds = tokio::task::spawn_blocking(move || {
        if let Some(id) = current {
            ensure!(!config_path(&dir).exists(), "Already enrolled");
            ensure!(
                existing_key(&dir, password.clone())?.public() == id,
                "Wrong local account"
            );
        }
        Credentials::derive(name, server, password.expose_secret())
    })
    .await??;
    if worker::hosted(&creds.server) {
        let new_key = if create {
            Some(SecretKey::generate())
        } else {
            None
        };
        let signup = new_key.as_ref().or_else(|| agent.map(|a| &a.key));
        let key = worker::authenticate(&creds, signup, &req.passkey).await?;
        // Creating the account already succeeded. Provisioning can retry at unlock.
        let profile = worker::restore_profile(&creds, &key).await;
        let registering = signup.is_some();
        let profile = if registering {
            profile.ok()
        } else {
            Some(profile?)
        };
        let cfg = Config {
            creds,
            last: Manifest::default(),
        };
        if let Some(a) = agent {
            save(state, &key, &cfg)?;
            let inner = &chat.unwrap().inner;
            {
                let mut store = inner.store.lock().unwrap();
                store.history.discoverable = true;
                store.history.devices.permit = parcels::permit(state, &key);
                if let Some(saved) = profile {
                    install_profile(&mut store, &cfg.creds.name, saved)?
                } else {
                    bind_profile(&mut store, state, &key)?
                }
            }
            a.wake.notify_one();
            let result = status(&cfg, "On this device");
            *a.status.lock().unwrap() = result.clone();
            return Ok(result);
        }
        let parent = state.parent().context("Missing storage directory")?;
        fs::create_dir_all(parent)?;
        let stage = TempDir::new_in(parent)?;
        let key = if restore_mode && !req.standalone {
            let secondary = SecretKey::generate();
            devices::prepare_login(stage.path(), &key, &secondary)?;
            secondary
        } else {
            key
        };
        {
            let mut store = Store::open(stage.path(), &key)?;
            // Default only on registration. Never reinterpret an existing opt-out.
            store.history.discoverable = registering;
            if let Some(saved) = profile {
                install_profile(&mut store, &cfg.creds.name, saved)?;
            } else {
                // Provisioning can be retried on the next unlock.
                store.save(store.history.clone())?;
            }
        }
        crate::identity::install(stage.path(), &key, pass)?;
        save(stage.path(), &key, &cfg)?;
        if state.exists() {
            fs::remove_dir(state).context("Unlock your existing account first")?;
        }
        publish(stage.path(), state)?;
        // Start listing a new account before the first chat session opens.
        // The normal agent retries if this bounded first upload fails.
        if create && let Ok(mut store) = Store::open(state, &key) {
            let h = &store.history;
            if h.profile_ready && h.discoverable && h.uploaded_revision < h.profile.revision
                && matches!(timeout(Duration::from_secs(4),
                    worker::upload(&cfg.creds, &key, &h.profile, true)).await, Ok(Ok(()))) {
                let mut next = h.clone();
                next.uploaded_revision = next.profile.revision;
                let _ = store.save(next);
            }
        }
        return Ok(json!({"created":create,"restored":restore_mode}));
    }
    if restore_mode {
        restore(state, creds, pass).await?;
        return Ok(json!({"restored":true}));
    }

    let (_s, head) = timeout(Duration::from_secs(35), creds.connect(invitation, false))
        .await
        .context("Can’t reach your account host. Check your connection and try again.")??;
    ensure!(
        head.revision == 0,
        "This account already exists. Choose Sign in."
    );
    let cfg = Config {
        creds,
        last: Manifest::default(),
    };
    if create {
        let parent = state.parent().context("Missing storage directory")?;
        fs::create_dir_all(parent)?;
        let stage = TempDir::new_in(parent)?;
        let key = crate::identity::load_with(stage.path(), |_| Ok(pass))?;
        let mut cfg = cfg;
        backup(stage.path(), &key, &mut cfg, true).await?;
        if state.exists() {
            fs::remove_dir(state)?;
        }
        publish(stage.path(), state)?;
        return Ok(json!({"created":true}));
    }
    let a = agent.context("Unlock chats first")?;
    save(state, &a.key, &cfg)?;
    if let Some(chat) = chat {
        let mut store = chat.inner.store.lock().unwrap();
        let mut next = store.history.clone();
        next.devices.permit = parcels::permit(state, &a.key);
        store.save(next)?;
    }
    let value = status(&cfg, "Preparing first backup");
    *a.status.lock().unwrap() = value.clone();
    a.wake.notify_one();
    Ok(value)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn hosted_binding_only_delegates_scoped_uploads() -> Result<()> {
        let temp = tempfile::tempdir()?;
        let state = temp.path();
        let key = SecretKey::generate();
        let cfg = Config {
            creds: Credentials {
                name: "test_user".into(),
                server: "https://example.workers.dev".into(),
                proof: "private-proof".into(),
                key: [5; 32],
                writer: "private-writer".into(),
            },
            last: Manifest::default(),
        };
        save(state, &key, &cfg)?;
        assert!(!state.join(CONFIG).exists());
        let restored = load(state, &key)?;
        assert_eq!(restored.creds.name, cfg.creds.name);
        assert!(restored.creds.proof.is_empty() && restored.creds.writer.is_empty());
        assert_eq!(restored.creds.key, [0; 32]);
        assert!(parcels::permit(state, &key).is_some());
        assert!(snapshot_paths(state)?.contains(&BINDING.to_owned()));
        assert!(status(&restored, "")["identity_only"].as_bool().unwrap());
        Ok(())
    }

    #[test]
    fn private_code_is_only_used_for_registration() -> Result<()> {
        let server = SecretKey::generate().public().to_string();
        let invite = "ab".repeat(16);
        for action in ["create", "register", "restore"] {
            let mut req = Command {
                action: action.into(),
                server: format!(" {server}#{invite} "),
                ..Default::default()
            };
            req.unpack_code()?;
            assert_eq!(req.server, server);
            assert_eq!(
                req.invite,
                if action == "restore" {
                    ""
                } else {
                    invite.as_str()
                }
            );
        }
        let mut bad = Command {
            action: "create".into(),
            server: format!("{server}#short"),
            ..Default::default()
        };
        assert!(bad.unpack_code().is_err());
        Ok(())
    }

    #[test]
    fn account_throttling() {
        let mut a = Attempts::default();
        for _ in 0..6 {
            a.recent
                .push_back((Instant::now(), "a".into(), "alice".into(), false));
        }
        assert!(a.allow("b", "alice", false).is_err());
        assert!(a.allow("a", "bob", false).is_ok());
        for _ in 0..3 {
            a.recent
                .push_back((Instant::now(), "b".into(), "new".into(), true));
        }
        assert!(a.allow("b", "bob", true).is_err());
        assert!(a.allow("b", "bob", false).is_ok());
        for r in &mut a.recent {
            r.0 -= Duration::from_secs(61);
        }
        assert!(a.allow("b", "alice", true).is_ok());
    }
    #[tokio::test(flavor = "multi_thread", worker_threads = 3)]
    async fn account_reinstall() -> Result<()> {
        let temp = tempfile::tempdir()?;
        let host = temp.path().join("host");
        fs::create_dir(&host)?;
        let state = temp.path().join("phone");
        let password = "disposable test account passphrase";
        let pass = || SecretString::from(password.to_string());
        let key = crate::identity::load_with(&state, |_| Ok(pass()))?;
        let ep = transport::bind(SecretKey::generate(), None, PROTOCOL).await?;
        let addr = ep.addr();
        let ip = addr.ip_addrs().find(|a| a.is_ipv4()).unwrap();
        let server = format!("{}@{}", ep.id(), ip);
        let listener = tokio::spawn(listen(
            ep,
            Arc::new(Host {
                root: host.clone(),
                invite: "test".into(),
                beta: true,
                lock: Mutex::new(()),
                attempts: Mutex::default(),
            }),
        ));
        let req = |action: &str, p: &str| Command {
            action: action.into(),
            name: "tester".into(),
            server: server.clone(),
            invite: "test".into(),
            passphrase: p.into(),
            ..Default::default()
        };
        let chat = Chat::open(state.clone(), key.clone()).await?;
        {
            let mut store = chat.inner.store.lock().unwrap();
            let mut history = store.history.clone();
            history.self_messages.push(Message {
                relay_status:None,
                id: "a".repeat(32),
                text: "my private note".into(),
                time: 1,
                outgoing: true,
                delivered: true,
                attachment: None,
                reply_to: None,
                marks: Default::default(),
            });
            store.save(history)?;
        }
        let name = format!(
            "chat-files/incoming/{}/{}.szw",
            key.public(),
            "b".repeat(32)
        );
        let payload = vec![42; BLOCK + 100];
        fs::create_dir_all(state.join(&name).parent().unwrap())?;
        fs::write(state.join(&name), &payload)?;
        run(&state, Some(&chat), req("register", password)).await?;
        timeout(Duration::from_secs(30), async {
            loop {
                let v = chat.recovery.status.lock().unwrap().clone();
                assert!(
                    !v["phase"].as_str().unwrap_or("").starts_with("Retry"),
                    "{v}"
                );
                if v["last"].as_u64().unwrap_or(0) > 0 {
                    break;
                }
                tokio::time::sleep(Duration::from_millis(100)).await;
            }
        })
        .await?;
        let mut cfg = load(&state, &key)?;
        let ids = cfg.last.files[&name].blocks.clone();
        chat.close().await;
        fs::write(
            state.join("chat-network.json"),
            br#"{"direct_only":true,"relay_url":""}"#,
        )?;
        backup(&state, &key, &mut cfg, true).await?;
        assert_eq!(ids, cfg.last.files[&name].blocks);
        assert!(run(&state, None, req("restore", password)).await.is_err());
        fs::remove_dir_all(&state)?;
        assert!(
            run(&state, None, req("restore", "wrong password"))
                .await
                .is_err()
        );
        assert!(!state.exists());
        let part = host.join("user-tester").join(&ids[0]);
        let bytes = fs::read(&part)?;
        fs::write(&part, b"corrupt")?;
        assert!(run(&state, None, req("restore", password)).await.is_err());
        assert!(!state.exists());
        fs::write(part, bytes)?;
        run(&state, None, req("restore", password)).await?;
        assert!(cfg.creds.connect("", false).await.is_err());
        let recovered = existing_key(&state, pass())?;
        assert_eq!(recovered.public(), key.public());
        assert_eq!(
            Store::open(&state, &recovered)?.history.self_messages[0].text,
            "my private note"
        );
        assert_eq!(fs::read(state.join(name))?, payload);
        let fresh = temp.path().join("new");
        let signup = |action: &str| Command {
            action: action.into(),
            name: "new_account".into(),
            server: server.clone(),
            invite: SIGNUP.into(),
            passphrase: password.into(),
            ..Default::default()
        };
        run(&fresh, None, signup("create")).await?;
        let first = existing_key(&fresh, pass())?.public();
        let other = temp.path().join("other");
        assert!(run(&other, None, signup("create")).await.is_err());
        assert!(!other.exists());
        run(&other, None, signup("restore")).await?;
        assert_eq!(existing_key(&other, pass())?.public(), first);
        // More sequential logins than simultaneous server slots.
        for _ in 0..12 {
            let (session, _) = cfg.creds.connect("", true).await?;
            drop(session);
            tokio::time::sleep(Duration::from_millis(50)).await;
        }
        listener.abort();
        Ok(())
    }
}
