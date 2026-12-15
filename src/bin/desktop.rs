#[path = "desktop/previews.rs"]
mod previews;
#[path = "desktop/platform.rs"]
mod platform;
use platform::{open_window, pick_native_file};
use std::{
    fs,
    net::SocketAddr,
    path::{Path, PathBuf},
    sync::{Arc, Mutex},
    time::{Duration, Instant},
};

use age::secrecy::{ExposeSecret, SecretString};
use anyhow::{Context, Result, ensure};
use axum::{
    Json, Router,
    extract::State,
    http::{HeaderMap, StatusCode, header},
    response::{Html, IntoResponse},
    routing::{get, post},
};
use clap::Parser;
use iroh::EndpointId;
use serde::{Deserialize, Serialize};
use tokio::{net::TcpListener, sync::RwLock, time::timeout};

use syzweft::{
    CONTROL_TIMEOUT, approval, chat::{Action, Chat, ChatNetwork, Notice, Notices, Snapshot}, identity, outbox, sealed,
    transfer::{Source, open_payload},
    transport::{self, TRANSFER_PROTOCOL, bind, receiver_address},
};

const DESKTOP_HTML: &str = include_str!("../../ui/desktop.html");

async fn media_script() -> impl IntoResponse {
    ([(header::CONTENT_TYPE, "text/javascript; charset=utf-8")], include_str!("../../ui/media.js"))
}

async fn media_style() -> impl IntoResponse {
    ([(header::CONTENT_TYPE, "text/css; charset=utf-8")], include_str!("../../ui/media.css"))
}

async fn brand_mark() -> impl IntoResponse {
    ([(header::CONTENT_TYPE, "image/svg+xml")], include_str!("../../website/assets/constellation-s.svg"))
}

async fn tokens_style() -> impl IntoResponse {
    ([(header::CONTENT_TYPE, "text/css; charset=utf-8")], include_str!("../../ui/tokens.css"))
}

async fn icons_script() -> impl IntoResponse {
    ([(header::CONTENT_TYPE, "text/javascript; charset=utf-8")], include_str!("../../ui/icons.js"))
}

#[derive(Parser)]
#[command(version, about = "Syzweft PC desktop UI")]
struct Args {
    /// Local directory for this device's encrypted key and outbox.
    #[arg(long, default_value_os_t = platform::default_state())]
    state: PathBuf,
    /// Port on 127.0.0.1 (0 picks an ephemeral port).
    #[arg(long, default_value_t = 0)]
    port: u16,
    /// Print the local URL without launching a browser window.
    #[arg(long)]
    no_open: bool,
}

#[derive(Clone, Default, Serialize)]
struct ReceiveStatus {
    state: String,
    invite: Option<String>,
    output: Option<String>,
    message: Option<String>,
}

struct AppState {
    previews: Mutex<previews::Cache>,
    preview_slots: tokio::sync::Semaphore,
    state_dir: PathBuf,
    token: String,
    receive: Mutex<ReceiveStatus>,
    chat: RwLock<Option<Chat>>,
    chat_focus: Arc<Mutex<Option<Instant>>>,
}

#[derive(Serialize)]
struct ErrorBody {
    error: String,
}

fn json_err(err: anyhow::Error) -> (StatusCode, Json<ErrorBody>) {
    (
        StatusCode::BAD_REQUEST,
        Json(ErrorBody {
            error: format!("{err:#}"),
        }),
    )
}

fn require_token(headers: &HeaderMap, expected: &str) -> std::result::Result<(), (StatusCode, Json<ErrorBody>)> {
    let got = headers
        .get("x-syzweft-token")
        .and_then(|v| v.to_str().ok())
        .unwrap_or("");
    if got != expected {
        return Err((
            StatusCode::UNAUTHORIZED,
            Json(ErrorBody {
                error: "invalid session token".to_owned(),
            }),
        ));
    }
    Ok(())
}

fn load_key(state: &Path, passphrase: &str) -> Result<iroh::SecretKey> {
    let secret = SecretString::from(passphrase.to_owned());
    identity::load_with(state, |creating| {
        ensure!(
            !secret.expose_secret().is_empty()
                && (!creating || secret.expose_secret().chars().count() >= 12),
            "use a device passphrase of at least 12 characters"
        );
        Ok(secret)
    })
}

fn require_nonempty_secret(raw: &str, label: &str, min_len: usize) -> Result<SecretString> {
    let count = raw.chars().count();
    ensure!(count > 0, "enter a nonempty {label} passphrase");
    ensure!(
        count >= min_len,
        "{label} passphrase must be at least {min_len} characters"
    );
    Ok(SecretString::from(raw.to_owned()))
}

async fn index(State(app): State<Arc<AppState>>, headers: HeaderMap) -> impl IntoResponse {
    let loopback = headers.get(header::HOST).and_then(|host| host.to_str().ok())
        .and_then(|host| host.parse::<SocketAddr>().ok())
        .is_some_and(|addr| addr.ip() == std::net::Ipv4Addr::LOCALHOST);
    if !loopback {
        return StatusCode::FORBIDDEN.into_response();
    }
    (
        [(header::CACHE_CONTROL, "no-store"), (header::X_FRAME_OPTIONS, "DENY")],
        Html(DESKTOP_HTML.replace("/* SYZWEFT_DESIGN */", include_str!("../../ui/desktop.css"))
            .replace("/* SYZWEFT_INLINE */", include_str!("../../ui/inline.js"))
            .replace("__SYZWEFT_TOKEN__", &app.token)),
    ).into_response()
}

#[derive(Deserialize)]
struct ChatStartRequest {
    passphrase: String,
    #[serde(default)]
    network: ChatNetwork,
    #[serde(default)]
    foreground: bool,
}

async fn chat_start(
    State(app): State<Arc<AppState>>,
    headers: HeaderMap,
    Json(req): Json<ChatStartRequest>,
) -> std::result::Result<Json<Snapshot>, (StatusCode, Json<ErrorBody>)> {
    require_token(&headers, &app.token)?;
    let mut chat = app.chat.write().await;
    if chat.is_some() {
        return Err(json_err(anyhow::anyhow!("messages are already open")));
    }
    let state = app.state_dir.clone();
    let key_dir = state.clone();
    let key = tokio::task::spawn_blocking(move || load_key(&key_dir, &req.passphrase))
        .await.map_err(|error| json_err(error.into()))?.map_err(json_err)?;
    let session = Chat::open_with_network(state, key, req.network).await.map_err(json_err)?;
    let snapshot = session.snapshot().map_err(json_err)?;
    *app.chat_focus.lock().unwrap() = req.foreground.then(Instant::now);
    tokio::spawn(desktop_notices(session.notices(), Arc::clone(&app.chat_focus)));
    *chat = Some(session);
    Ok(Json(snapshot))
}

#[derive(Deserialize)]
#[serde(untagged)]
enum ChatCommand {
    Shared(Action),
    File(ChatFileCommand),
}

#[derive(Deserialize)]
#[serde(tag = "action", rename_all = "snake_case")]
enum ChatFileCommand {
    AttachFile { peer: EndpointId, path: PathBuf },
    SaveFile { peer: EndpointId, id: String, path: PathBuf },
    AttachGroupFile { group: String, path: PathBuf },
    SaveGroupFile { group: String, author: EndpointId, id: String, path: PathBuf },
}

async fn chat_action(
    State(app): State<Arc<AppState>>,
    headers: HeaderMap,
    Json(command): Json<ChatCommand>,
) -> std::result::Result<impl IntoResponse, (StatusCode, Json<ErrorBody>)> {
    require_token(&headers, &app.token)?;
    let session = app.chat.read().await;
    let chat = session.as_ref().ok_or_else(|| (StatusCode::LOCKED, Json(ErrorBody {
        error: "unlock messages first".to_owned(),
    })))?;
    let result = async {
        match command {
            ChatCommand::Shared(action) => chat.apply(action).await,
            ChatCommand::File(ChatFileCommand::AttachFile { peer, path }) => {
                let name = path.file_name().and_then(|name| name.to_str())
                    .context("select a file with a valid name")?;
                let file = open_payload(&path).await?;
                let id = chat.attach(peer, name, file).await?;
                Ok(serde_json::json!({ "id": id }))
            }
            ChatCommand::File(ChatFileCommand::SaveFile { peer, id, path }) => {
                chat.save_attachment(peer, &id, &path).await?;
                Ok(serde_json::Value::Null)
            }
            ChatCommand::File(ChatFileCommand::AttachGroupFile { group, path }) => {
                let name = path.file_name().and_then(|name| name.to_str())
                    .context("select a file with a valid name")?;
                let file = open_payload(&path).await?;
                let id = chat.attach_group(&group, name, file).await?;
                Ok(serde_json::json!({ "id": id }))
            }
            ChatCommand::File(ChatFileCommand::SaveGroupFile { group, author, id, path }) => {
                chat.save_group_attachment(&group, author, &id, &path).await?;
                Ok(serde_json::Value::Null)
            }
        }
    }.await;
    let value = result.map_err(json_err)?;
    Ok(([(header::CACHE_CONTROL, "no-store")], Json(value)))
}

#[derive(Deserialize)]
struct ChatFocusRequest {
    foreground: bool,
}

async fn chat_focus(
    State(app): State<Arc<AppState>>,
    headers: HeaderMap,
    Json(req): Json<ChatFocusRequest>,
) -> std::result::Result<Json<()>, (StatusCode, Json<ErrorBody>)> {
    require_token(&headers, &app.token)?;
    *app.chat_focus.lock().unwrap() = req.foreground.then(Instant::now);
    Ok(Json(()))
}

async fn desktop_notices(notices: Arc<Notices>, focus: Arc<Mutex<Option<Instant>>>) {
    while let Some(notice) = notices.next().await {
        if focus.lock().unwrap().is_some_and(|last| last.elapsed() < Duration::from_secs(5)) {
            continue;
        }
        let body = match notice {
            Notice::Message => "New message",
            Notice::Attachment => "New file offer",
            Notice::Group => "New group conversation",
            Notice::Call => "Incoming call",
        };
        let mut command = tokio::process::Command::from(platform::notification(body));
        command.kill_on_drop(true);
        let _ = timeout(Duration::from_secs(4), command.status()).await;
    }
}

async fn chat_lock(
    State(app): State<Arc<AppState>>,
    headers: HeaderMap,
) -> std::result::Result<Json<()>, (StatusCode, Json<ErrorBody>)> {
    require_token(&headers, &app.token)?;
    let mut session = app.chat.write().await;
    app.previews.lock().unwrap().clear();
    if let Some(chat) = session.take() {
        chat.close().await;
    }
    Ok(Json(()))
}

#[derive(Serialize)]
struct StatusResponse {
    state: String,
    tpm_available: bool,
    has_identity: bool,
    chat_network: ChatNetwork,
}

async fn status(
    State(app): State<Arc<AppState>>,
    headers: HeaderMap,
) -> std::result::Result<Json<StatusResponse>, (StatusCode, Json<ErrorBody>)> {
    require_token(&headers, &app.token)?;
    let tpm_available = fs::OpenOptions::new()
        .read(true)
        .write(true)
        .open("/dev/tpmrm0")
        .is_ok();
    Ok(Json(StatusResponse {
        state: app.state_dir.display().to_string(),
        tpm_available,
        has_identity: app.state_dir.join("device.key").is_file(),
        chat_network: ChatNetwork::load(&app.state_dir).unwrap_or_default(),
    }))
}

#[derive(Deserialize)]
struct PassphraseReq {
    passphrase: String,
}

#[derive(Serialize)]
struct IdResponse {
    device_id: String,
}

async fn identity_handler(
    State(app): State<Arc<AppState>>,
    headers: HeaderMap,
    Json(req): Json<PassphraseReq>,
) -> std::result::Result<Json<IdResponse>, (StatusCode, Json<ErrorBody>)> {
    require_token(&headers, &app.token)?;
    let key = load_key(&app.state_dir, &req.passphrase).map_err(json_err)?;
    Ok(Json(IdResponse {
        device_id: key.public().to_string(),
    }))
}

async fn protect_key_handler(
    State(app): State<Arc<AppState>>,
    headers: HeaderMap,
    Json(req): Json<PassphraseReq>,
) -> std::result::Result<Json<IdResponse>, (StatusCode, Json<ErrorBody>)> {
    require_token(&headers, &app.token)?;
    let secret = require_nonempty_secret(&req.passphrase, "new device key", 12).map_err(json_err)?;
    let key = identity::protect_with(&app.state_dir, secret).map_err(json_err)?;
    Ok(Json(IdResponse {
        device_id: key.public().to_string(),
    }))
}

#[derive(Deserialize)]
struct PickReq {
    save: bool,
    #[serde(default)]
    name: String,
}

#[derive(Serialize)]
struct PickResponse {
    path: Option<String>,
    size: Option<u64>,
}

async fn pick_handler(
    State(app): State<Arc<AppState>>,
    headers: HeaderMap,
    Json(req): Json<PickReq>,
) -> std::result::Result<Json<PickResponse>, (StatusCode, Json<ErrorBody>)> {
    require_token(&headers, &app.token)?;
    let path = tokio::task::spawn_blocking(move || {
            let name = req.name.rsplit(['/', '\\']).next().unwrap_or("");
            let name = if name.starts_with('.') || name.chars().any(char::is_control) { "" } else { name };
            pick_native_file(req.save, name)
        })
        .await
        .map_err(|e| json_err(anyhow::anyhow!(e)))?
        .map_err(json_err)?;
    let size = if req.save { None } else {
        path.as_ref().and_then(|p| fs::metadata(p).ok()).map(|m| m.len())
    };
    Ok(Json(PickResponse { path, size }))
}

#[derive(Deserialize)]
struct SendReq {
    to: String,
    input: String,
    invite: String,
    passphrase: String,
    relay_url: Option<String>,
    device_link: Option<String>,
}

#[derive(Serialize)]
struct MsgResponse {
    message: String,
}

async fn send_handler(
    State(app): State<Arc<AppState>>,
    headers: HeaderMap,
    Json(req): Json<SendReq>,
) -> std::result::Result<Json<MsgResponse>, (StatusCode, Json<ErrorBody>)> {
    require_token(&headers, &app.token)?;
    let msg = send_inner(&app.state_dir, req).await.map_err(json_err)?;
    Ok(Json(MsgResponse { message: msg }))
}

async fn send_inner(state: &Path, req: SendReq) -> Result<String> {
    let to: EndpointId = req.to.parse().context("invalid 64-character recipient ID")?;
    let relay = ChatNetwork::transfer_relay(state, req.relay_url.as_deref())?;
    let addr = receiver_address(to, req.invite.as_bytes(), relay.as_ref())?;
    let key = load_key(state, &req.passphrase)?;
    let local = key.public();
    let link = req
        .device_link
        .as_deref()
        .map(|dir| approval::DeviceLink::load(Path::new(dir), local))
        .transpose()?;
    let protocol = if link.is_some() {
        approval::PROTOCOL
    } else {
        TRANSFER_PROTOCOL
    };
    let source = Source::inspect(open_payload(Path::new(&req.input)).await?).await?;
    transport::send(key, addr, source, relay.as_ref(), protocol, async |conn| {
        if let Some(link) = &link {
            timeout(CONTROL_TIMEOUT, link.prove(conn))
                .await
                .context("device approval proof timed out")??;
        }
        Ok(())
    })
    .await?;
    Ok("Delivered. Receiver confirmed X25519MLKEM768 save receipt.".to_owned())
}

#[derive(Deserialize)]
struct QueueReq {
    to: String,
    input: String,
    passphrase: String,
}

#[derive(Serialize)]
struct QueueResponse {
    job_id: String,
}

async fn queue_handler(
    State(app): State<Arc<AppState>>,
    headers: HeaderMap,
    Json(req): Json<QueueReq>,
) -> std::result::Result<Json<QueueResponse>, (StatusCode, Json<ErrorBody>)> {
    require_token(&headers, &app.token)?;
    let to: EndpointId = req
        .to
        .parse()
        .context("invalid recipient ID")
        .map_err(json_err)?;
    let pass = require_nonempty_secret(&req.passphrase, "outbox", 1).map_err(json_err)?;
    let job_id = outbox::queue(&app.state_dir, to, Path::new(&req.input), pass)
        .await
        .map_err(json_err)?;
    Ok(Json(QueueResponse { job_id }))
}

#[derive(Serialize)]
struct OutboxListResponse {
    jobs: Vec<outbox::JobSummary>,
}

async fn outbox_handler(
    State(app): State<Arc<AppState>>,
    headers: HeaderMap,
) -> std::result::Result<Json<OutboxListResponse>, (StatusCode, Json<ErrorBody>)> {
    require_token(&headers, &app.token)?;
    let jobs = outbox::summaries(&app.state_dir).map_err(json_err)?;
    Ok(Json(OutboxListResponse { jobs }))
}

#[derive(Deserialize)]
struct RetryReq {
    job: String,
    invite: String,
    device_passphrase: String,
    outbox_passphrase: String,
    relay_url: Option<String>,
}

async fn retry_handler(
    State(app): State<Arc<AppState>>,
    headers: HeaderMap,
    Json(req): Json<RetryReq>,
) -> std::result::Result<Json<MsgResponse>, (StatusCode, Json<ErrorBody>)> {
    require_token(&headers, &app.token)?;
    let msg = retry_inner(&app.state_dir, req).await.map_err(json_err)?;
    Ok(Json(MsgResponse { message: msg }))
}

async fn retry_inner(state: &Path, req: RetryReq) -> Result<String> {
    let relay = ChatNetwork::transfer_relay(state, req.relay_url.as_deref())?;
    let job = outbox::Job::open(state, &req.job)?;
    let addr = receiver_address(job.recipient(), req.invite.as_bytes(), relay.as_ref())?;
    let key = load_key(state, &req.device_passphrase)?;
    let pass = (!req.outbox_passphrase.is_empty()).then(|| SecretString::from(req.outbox_passphrase));
    let source = job.source_with(pass).await?;
    transport::send(key, addr, source, relay.as_ref(), TRANSFER_PROTOCOL, async |_| Ok(())).await?;
    job.mark_delivered()?;
    Ok(format!("Delivered outbox job {}.", req.job))
}

#[derive(Deserialize)]
struct ReceiveStartReq {
    from: String,
    output: String,
    device_passphrase: String,
    file_passphrase: String,
    approver: Option<String>,
    phone_key: Option<String>,
    relay_url: Option<String>,
}

async fn receive_start_handler(
    State(app): State<Arc<AppState>>,
    headers: HeaderMap,
    Json(req): Json<ReceiveStartReq>,
) -> std::result::Result<impl IntoResponse, (StatusCode, Json<ErrorBody>)> {
    require_token(&headers, &app.token)?;
    let from: EndpointId = req
        .from
        .parse()
        .context("invalid 64-character sender ID")
        .map_err(json_err)?;
    let output = PathBuf::from(req.output.trim());
    if output.as_os_str().is_empty() {
        return Err(json_err(anyhow::anyhow!("enter an output .szw path")));
    }
    if output.try_exists().map_err(|e| json_err(e.into()))? {
        return Err(json_err(anyhow::anyhow!("output already exists")));
    }
    let key = load_key(&app.state_dir, &req.device_passphrase).map_err(json_err)?;
    let file_pass =
        require_nonempty_secret(&req.file_passphrase, "receiver file", 12).map_err(json_err)?;
    let relay = ChatNetwork::transfer_relay(&app.state_dir, req.relay_url.as_deref()).map_err(json_err)?;
    let proof = match (req.approver.as_deref(), req.phone_key.as_deref()) {
        (Some(p), _) => Some(
            approval::TrustedApprover::load(Path::new(p))
                .map(approval::ReceiverProof::LinkedLaptop)
                .map_err(json_err)?,
        ),
        (_, Some(p)) => Some(approval::ReceiverProof::pinned_phone(Path::new(p)).map_err(json_err)?),
        _ => None,
    };

    {
        let mut st = app.receive.lock().unwrap();
        *st = ReceiveStatus {
            state: "binding".to_owned(),
            invite: None,
            output: Some(output.display().to_string()),
            message: None,
        };
    }

    let app_clone = Arc::clone(&app);
    tokio::spawn(async move {
        let protocol = proof
            .as_ref()
            .map_or(TRANSFER_PROTOCOL, approval::ReceiverProof::protocol);
        let outcome: Result<()> = async {
            let endpoint = bind(key, relay.as_ref(), protocol).await?;
            let result = transport::receive(
                &endpoint,
                from,
                &output,
                relay.is_some(),
                &file_pass,
                proof.as_ref(),
                |invite| {
                    let mut st = app_clone.receive.lock().unwrap();
                    st.state = "listening".to_owned();
                    st.invite = Some(invite.to_owned());
                    Ok(())
                },
            )
            .await;
            endpoint.close().await;
            result
        }
        .await;

        let mut st = app_clone.receive.lock().unwrap();
        match outcome {
            Ok(()) => st.state = "done".to_owned(),
            Err(err) => {
                st.state = "error".to_owned();
                st.message = Some(format!("{err:#}"));
            }
        }
    });

    Ok(Json(MsgResponse {
        message: "Listening started".to_owned(),
    }))
}

async fn receive_status_handler(
    State(app): State<Arc<AppState>>,
    headers: HeaderMap,
) -> std::result::Result<Json<ReceiveStatus>, (StatusCode, Json<ErrorBody>)> {
    require_token(&headers, &app.token)?;
    Ok(Json(app.receive.lock().unwrap().clone()))
}

#[derive(Deserialize)]
struct ExportReq {
    input: String,
    output: String,
    passphrase: String,
}

async fn export_handler(
    State(app): State<Arc<AppState>>,
    headers: HeaderMap,
    Json(req): Json<ExportReq>,
) -> std::result::Result<Json<MsgResponse>, (StatusCode, Json<ErrorBody>)> {
    require_token(&headers, &app.token)?;
    let pass = require_nonempty_secret(&req.passphrase, "receiver file", 1).map_err(json_err)?;
    sealed::export(Path::new(&req.input), Path::new(&req.output), &pass)
        .await
        .map_err(json_err)?;
    Ok(Json(MsgResponse {
        message: format!("Exported verified file to {}", req.output),
    }))
}

#[tokio::main]
async fn main() -> Result<()> {
    let args = Args::parse();
    let mut raw_token = [0u8; 32];
    getrandom::fill(&mut raw_token).map_err(|e| anyhow::anyhow!("generate session token: {e}"))?;
    let token = base16ct::lower::encode_string(&raw_token);

    let app_state = Arc::new(AppState {
        previews: Mutex::default(),
        preview_slots: tokio::sync::Semaphore::new(2),
        state_dir: args.state,
        token,
        receive: Mutex::new(ReceiveStatus::default()),
        chat: RwLock::new(None),
        chat_focus: Arc::new(Mutex::new(None)),
    });

    let router = Router::new()
        .route("/", get(index))
        .route("/media.js", get(media_script))
        .route("/media.css", get(media_style))
        .route("/tokens.css", get(tokens_style))
        .route("/icons.js", get(icons_script))
        .route("/brand.svg", get(brand_mark))
        .route("/api/status", get(status))
        .route("/api/chat/start", post(chat_start))
        .route("/api/chat", post(chat_action))
        .route("/api/chat/scan", post(previews::scan))
        .route("/api/chat/upload", post(previews::upload))
        .route("/api/chat/media", post(previews::prepare))
        .route("/api/chat/media/{ticket}", get(previews::serve))
        .route("/api/chat/lock", post(chat_lock))
        .route("/api/chat/focus", post(chat_focus))
        .route("/api/identity", post(identity_handler))
        .route("/api/protect-key", post(protect_key_handler))
        .route("/api/pick", post(pick_handler))
        .route("/api/send", post(send_handler))
        .route("/api/queue", post(queue_handler))
        .route("/api/outbox", get(outbox_handler))
        .route("/api/retry", post(retry_handler))
        .route("/api/receive/start", post(receive_start_handler))
        .route("/api/receive/status", get(receive_status_handler))
        .route("/api/export", post(export_handler))
        .with_state(app_state);

    let addr = SocketAddr::from(([127, 0, 0, 1], args.port));
    let listener = TcpListener::bind(addr).await?;
    let local_addr = listener.local_addr()?;
    let url = format!("http://{local_addr}/");
    println!("Syzweft Desktop listening on {url}");

    if !args.no_open {
        open_window(&url).context("open Syzweft in your browser")?;
    }

    axum::serve(listener, router).await?;
    Ok(())
}
