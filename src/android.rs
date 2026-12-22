use std::{
    fs::File,
    future::ready,
    io::{Seek, SeekFrom},
    os::fd::{FromRawFd, RawFd},
    path::{Path, PathBuf},
    sync::{Mutex, OnceLock},
};

use age::secrecy::{ExposeSecret, SecretString};
use anyhow::{Context, Result, ensure};
use jni::{
    JNIEnv,
    objects::{GlobalRef, JByteArray, JClass, JObject, JString, JValue},
    sys::{jboolean, jint, jlong, jstring},
};
use tokio_util::sync::CancellationToken;

use crate::{
    approval, chat::{Action, Chat, ChatNetwork, Notice}, identity, outbox, sealed,
    transfer::Source,
    transport::{self, TRANSFER_PROTOCOL},
};

static APPLICATION: OnceLock<GlobalRef> = OnceLock::new();

static CHAT_RUNTIME: OnceLock<tokio::runtime::Runtime> = OnceLock::new();

// A lock-screen answer may use call signaling without exposing the chat UI.
// Promotion to a foreground session requires the device key again.
struct PhoneSession {
    chat: Option<Chat>,
    calls_only: bool,
}

impl PhoneSession {
    fn foreground(&self) -> Option<&Chat> {
        if self.calls_only { None } else { self.chat.as_ref() }
    }

    async fn lock(&mut self) {
        self.calls_only = false;
        PLAYERS.lock().unwrap().clear();
        if let Some((_, mailbox)) = MAILBOX.read().await.as_ref() {
            mailbox.lock();
        }

        if let Some(chat) = self.chat.take() {
            chat.close().await;
        }
    }
}
static CHAT: tokio::sync::RwLock<PhoneSession> =
    tokio::sync::RwLock::const_new(PhoneSession { chat: None, calls_only: false });
type BackgroundInbox = (ChatNetwork, std::sync::Arc<crate::chat::Mailbox>);
static MAILBOX: tokio::sync::RwLock<Option<BackgroundInbox>> = tokio::sync::RwLock::const_new(None);
static MOVE_RECEIVER: Mutex<Option<(String, CancellationToken)>> = Mutex::new(None);

#[unsafe(no_mangle)]
extern "system" fn Java_dev_syzweft_signingtest_NativeTransfer_scanInvite(
    env: JNIEnv,
    _: JClass,
    preview: JByteArray,
    width: jint,
    height: jint,
    moving: jboolean,
) -> jstring {
    let scanned = (|| {
        let width = usize::try_from(width).ok()?;
        let height = usize::try_from(height).ok()?;
        let bytes = env.convert_byte_array(preview).ok()?;
        let link = if moving != 0 {
            crate::chat::migration::scan(width, height, &bytes)
        } else {
            crate::chat::invites::scan(width, height, &bytes)
        }?;
        Some(env.new_string(link).ok()?.into_raw())
    })();
    scanned.unwrap_or(std::ptr::null_mut())
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_syzweft_signingtest_NativeTransfer_chatMoveReceive(
    mut env: JNIEnv,
    _: JClass,
    state: JString,
    password: JString,
    job: JString,
    direct_only: jboolean,
    relay_url: JString,
    listener: JObject,
) {
    let result = (|| -> Result<()> {
        let state = PathBuf::from(String::from(env.get_string(&state)?));
        let password = SecretString::from(String::from(env.get_string(&password)?));
        let job = String::from(env.get_string(&job)?);
        let network = ChatNetwork {
            direct_only: direct_only != 0,
            relay_url: env.get_string(&relay_url)?.into(),
        };
        let runtime = chat_runtime()?;
        let cancel = CancellationToken::new();
        {
            let mut current = MOVE_RECEIVER.lock().unwrap();
            ensure!(current.is_none(), "a phone move is already open");
            *current = Some((job, cancel.clone()));
        }
        let result = runtime.block_on(async {
            let session = CHAT.write().await;
            ensure!(session.chat.is_none(), "lock chats before receiving a phone move");
            crate::chat::migration::receive(&state, password, network, cancel, |invite| {
                notify_invite(&mut env, &listener, &invite.to_string())
            })
            .await
        });
        *MOVE_RECEIVER.lock().unwrap() = None;
        result
    })();
    raise_error(&mut env, result);
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_syzweft_signingtest_NativeTransfer_chatMoveCancel(
    mut env: JNIEnv,
    _: JClass,
    job: JString,
) {
    if let Ok(job) = env.get_string(&job).map(String::from) {
        if let Some((_, cancel)) = MOVE_RECEIVER.lock().unwrap().as_ref().filter(|(active, _)| *active == job) {
            cancel.cancel();
        }
    }
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_syzweft_signingtest_NativeTransfer_chatMoveSend(
    mut env: JNIEnv,
    _: JClass,
    state: JString,
    password: JString,
    invite: JString,
) {
    let result = (|| -> Result<()> {
        let state = PathBuf::from(String::from(env.get_string(&state)?));
        let password = SecretString::from(String::from(env.get_string(&password)?));
        let invite = String::from(env.get_string(&invite)?);
        chat_runtime()?.block_on(async {
            let mut session = CHAT.write().await;
            session.lock().await;
            if let Some((_, receiver)) = MAILBOX.write().await.take() {
                receiver.close().await;
            }
            crate::chat::migration::send(&state, password, &invite).await
        })
    })();
    raise_error(&mut env, result);
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_syzweft_signingtest_NativeTransfer_chatBackup(
    mut env: JNIEnv,
    _: JClass,
    state: JString,
    password: JString,
    fd: jint,
    restore: jboolean,
) {
    let result = (|| -> Result<()> {
        let state = PathBuf::from(String::from(env.get_string(&state)?));
        let password = SecretString::from(String::from(env.get_string(&password)?));
        // Document providers can stream through a pipe. Backup and restore
        // are sequential and do not need the seek required for media access.
        use std::os::unix::fs::FileTypeExt;
        let file = duplicate_descriptor(fd)?;
        let kind = file.metadata()?.file_type();
        ensure!(kind.is_file() || kind.is_fifo() || kind.is_socket(), "Unsupported backup document");
        chat_runtime()?.block_on(async {
            let session = CHAT.write().await;
            ensure!(session.chat.is_none(), "lock chats before backup or restore");
            if restore != 0 {
                crate::chat::migration::restore(&state, password, file).await
            } else {
                crate::chat::migration::backup(&state, password, file).await
            }
        })
    })();
    raise_error(&mut env, result);
}

fn chat_runtime() -> Result<&'static tokio::runtime::Runtime> {
    if CHAT_RUNTIME.get().is_none() {
        let runtime = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .enable_all()
            .build()?;
        let _ = CHAT_RUNTIME.set(runtime);
    }
    Ok(CHAT_RUNTIME.get().unwrap())
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_syzweft_signingtest_NativeTransfer_chatMailboxStart(
    mut env: JNIEnv,
    _: JClass,
    state: JString,
    seed: JByteArray,
) {
    let result = (|| -> Result<()> {
        let state = PathBuf::from(String::from(env.get_string(&state)?));
        let secret = zeroize::Zeroizing::new(env.convert_byte_array(seed)?);
        let key: &[u8; 32] = secret.as_slice().try_into()?;
        chat_runtime()?.block_on(async {
            // Never wait behind a long outgoing connection for an already
            // attached receiver when handling a high priority push.
            {
                let session = CHAT.read().await;
                if session.chat.as_ref().is_some_and(Chat::receiver_ready)
                    && MAILBOX.read().await.is_some() { return Ok(()); }
            }
            let mut chat = CHAT.write().await;
            ensure!(!state.join("chat-moved").try_exists()? && state.join("chat.enc").is_file(),
                "local chats unavailable");
            let mut receiver = MAILBOX.write().await;
            let network = ChatNetwork::load(&state)?;
            if receiver.as_ref().is_some_and(|(previous, _)| previous.direct_only != network.direct_only || previous.relay_url != network.relay_url) {
                if let Some((_, old)) = receiver.take() {
                    old.close().await;
                }
            }
            if receiver.is_none() {
                let mailbox = crate::chat::Mailbox::start(state.with_file_name("locked-inbox"), key, network.clone()).await?;
                *receiver = Some((network, mailbox));
            }
            if let (Some(session), Some((_, mailbox))) = (chat.chat.as_mut(), receiver.as_ref()) {
                session.attach_mailbox(mailbox.clone())?;
            }
            Ok(())
        })
    })();
    raise_error(&mut env, result);
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_syzweft_signingtest_NativeTransfer_chatMailboxPoll(
    mut env: JNIEnv,
    _: JClass,
    dismiss: JString,
    changed: jboolean,
) -> jstring {
    let result = (|| -> Result<serde_json::Value> {
        let id: String = env.get_string(&dismiss)?.into();
        chat_runtime()?.block_on(async {
            if let Some((_, mailbox)) = MAILBOX.read().await.as_ref() {
                if changed != 0 { mailbox.network_change().await; }
                return Ok(mailbox.poll(&id));
            }
            Ok(serde_json::Value::Null)
        })
    })();
    chat_response(&mut env, result)
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_syzweft_signingtest_NativeTransfer_chatNetwork(
    mut env: JNIEnv,
    _: JClass,
    state: JString,
) -> jstring {
    let result = (|| -> Result<serde_json::Value> {
        let path: String = env.get_string(&state)?.into();
        let mut info = serde_json::to_value(ChatNetwork::load(Path::new(&path))?)?;
        info["open"] = chat_runtime()?.block_on(async { CHAT.read().await.foreground().is_some() }).into();
        Ok(info)
    })();
    chat_response(&mut env, result)
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_syzweft_signingtest_NativeTransfer_chatSessionKey(
    mut env: JNIEnv, _: JClass,
) -> jni::sys::jbyteArray {
    let result = (|| -> Result<_> {
        let bytes = chat_runtime()?.block_on(async {
            CHAT.read().await.foreground().map(Chat::session_key)
        }).context("Unlock first")?;
        Ok(env.byte_array_from_slice(&bytes[..])?.into_raw())
    })();
    result.unwrap_or_else(|err| {
        raise_error(&mut env, Err(err));
        std::ptr::null_mut()
    })
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_syzweft_signingtest_NativeTransfer_chatResume(
    mut env: JNIEnv, _: JClass, state: JString, bytes: JByteArray, calls_only: jboolean,
) {
    let result = (|| -> Result<()> {
        let path = PathBuf::from(String::from(env.get_string(&state)?));
        ensure!(path.join("chat.enc").is_file() && !path.join("chat-moved").try_exists()?, "Missing chats");
        let raw = zeroize::Zeroizing::new(env.convert_byte_array(bytes)?);
        let key = iroh::SecretKey::from_bytes(raw.as_slice().try_into()?);
        chat_runtime()?.block_on(async {
            let mut session = CHAT.write().await;
            if let Some(chat) = session.chat.as_ref() {
                ensure!(chat.matches_identity(&key), "Account changed");
                if calls_only == 0 { session.calls_only = false; }
            } else {
                let network = ChatNetwork::load(&path)?;
                let chat = Chat::open_with_network(path, key, network).await?;
                chat.screen_idle(calls_only != 0);
                session.chat = Some(chat);
                session.calls_only = calls_only != 0;
            }
            Ok(())
        })
    })();
    raise_error(&mut env, result);
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_syzweft_signingtest_NativeTransfer_chatEndCallSession(
    _: JNIEnv, _: JClass,
) {
    if let Some(runtime) = CHAT_RUNTIME.get() {
        runtime.block_on(async {
            let mut session = CHAT.write().await;
            if session.calls_only { session.lock().await; }
        });
    }
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_syzweft_signingtest_NativeTransfer_chatStart(
    mut env: JNIEnv,
    _: JClass,
    state: JString,
    password: JString,
    direct_only: jni::sys::jboolean,
    relay_url: JString,
) -> jstring {
    let result = (|| -> Result<serde_json::Value> {
        ensure!(APPLICATION.get().is_some(), "Android application context is missing");
        let path: String = env.get_string(&state)?.into();
        let network = ChatNetwork {
            direct_only: direct_only != 0,
            relay_url: env.get_string(&relay_url)?.into(),
        };
        chat_runtime()?.block_on(async {
            let mut session = CHAT.write().await;
            ensure!(session.foreground().is_none(), "messages are already open");
            PLAYERS.lock().unwrap().clear();
            let key = device_key(&mut env, &state, &password)?;
            if let Some(chat) = session.chat.as_ref() {
                ensure!(chat.matches_identity(&key), "This session belongs to another account");
                let snapshot = serde_json::to_value(chat.snapshot()?)?;
                session.calls_only = false;
                return Ok(snapshot);
            }
            let chat = Chat::open_with_network(PathBuf::from(path), key, network).await?;
            chat.upgrade_profile(age::secrecy::SecretString::from(String::from(env.get_string(&password)?)));
            let value = serde_json::to_value(chat.snapshot()?)?;
            session.chat = Some(chat);
            Ok(value)
        })
    })();
    chat_response(&mut env, result)
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_syzweft_signingtest_NativeTransfer_chatAction(
    mut env: JNIEnv,
    _: JClass,
    request: JString,
) -> jstring {
    let result = (|| -> Result<serde_json::Value> {
        let request: String = env.get_string(&request)?.into();
        let action: Action = serde_json::from_str(&request)?;
        CHAT_RUNTIME.get().context("unlock messages first")?.block_on(async {
            let session = CHAT.read().await;
            let chat = if matches!(action, Action::NetworkChanged | Action::IncomingCall
                | Action::CallRoom { .. } | Action::CallRelayStart { .. } | Action::CallRelayStop { .. }
                | Action::CallPoll | Action::CallSend { .. }) {
                session.chat.as_ref()
            } else {
                session.foreground()
            };
            chat.context("unlock messages first")?.apply(action).await
        })
    })();
    chat_response(&mut env, result)
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_syzweft_signingtest_NativeTransfer_chatAttach(
    mut env: JNIEnv,
    _: JClass,
    peer: JString,
    name: JString,
    fd: jint,
) {
    let result = (|| -> Result<()> {
        let peer: String = env.get_string(&peer)?.into();
        let name: String = env.get_string(&name)?.into();
        let file = duplicate_file(fd, false)?;
        CHAT_RUNTIME.get().context("unlock messages first")?.block_on(async {
            let session = CHAT.read().await;
            let chat = session.foreground().context("unlock messages first")?;
            if let Ok(contact) = peer.parse() {
                chat.attach(contact, &name, tokio::fs::File::from_std(file)).await?;
            } else {
                chat.attach_group(&peer, &name, tokio::fs::File::from_std(file)).await?;
            }
            Ok(())
        })
    })();
    raise_error(&mut env, result);
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_syzweft_signingtest_NativeTransfer_chatMediaPreview(
    mut env: JNIEnv,
    _: JClass,
    request: JString,
    fd: jint,
) {
    let result = (|| -> Result<()> {
        let request: String = env.get_string(&request)?.into();
        let request = serde_json::from_str(&request)?;
        let file = duplicate_file(fd, true)?;
        chat_runtime()?.block_on(async {
            let session = CHAT.read().await;
            session.foreground().context("unlock messages first")?
                .media_preview(request, tokio::fs::File::from_std(file)).await?;
            Ok(())
        })
    })();
    raise_error(&mut env, result);
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_syzweft_signingtest_NativeTransfer_chatExport(
    mut env: JNIEnv,
    _: JClass,
    peer: JString,
    author: JString,
    id: JString,
    fd: jint,
) {
    let result = (|| -> Result<()> {
        let peer: String = env.get_string(&peer)?.into();
        let author: String = env.get_string(&author)?.into();
        let id: String = env.get_string(&id)?.into();
        let file = duplicate_file(fd, true)?;
        CHAT_RUNTIME.get().context("unlock messages first")?.block_on(async {
            let session = CHAT.read().await;
            let chat = session.foreground().context("unlock messages first")?;
            if author.is_empty() || author == "sent" {
                chat.export_attachment(peer.parse()?, &id, tokio::fs::File::from_std(file), author == "sent").await
            } else {
                chat.export_group_attachment(&peer, author.parse()?, &id, tokio::fs::File::from_std(file)).await
            }
        })
    })();
    raise_error(&mut env, result);
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_syzweft_signingtest_NativeTransfer_chatRegisterPush(
    mut env: JNIEnv, _: JClass, token: JString,
) {
    let result = (|| -> Result<()> {
        let token = String::from(env.get_string(&token)?);
        chat_runtime()?.block_on(async {
            let session = CHAT.read().await;
            let chat = session.foreground().context("Unlock chats first")?;
            let route = MAILBOX.read().await.as_ref().context("Start receiver first")?.1.push_id();
            tokio::time::timeout(std::time::Duration::from_secs(8), chat.register_push(route, &token)).await?
        })
    })();
    raise_error(&mut env, result);
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_syzweft_signingtest_NativeTransfer_chatPushPreview(
    mut env: JNIEnv, _: JClass, state: JString, bytes: JByteArray, token: JString, sender: JString,
) -> jstring {
    let result = (|| -> Result<serde_json::Value> {
        let path = PathBuf::from(String::from(env.get_string(&state)?));
        let raw = zeroize::Zeroizing::new(env.convert_byte_array(bytes)?);
        let key = iroh::SecretKey::from_bytes(raw.as_slice().try_into()?);
        let token = String::from(env.get_string(&token)?);
        let sender = String::from(env.get_string(&sender)?);
        chat_runtime()?.block_on(async {
            let session = CHAT.read().await;
            ensure!(session.chat.is_none(), "Live receiver active");
            let preview = Chat::prepare_preview(path, key, token, sender)?;
            drop(session);
            preview.await
        })
    })();
    chat_response(&mut env, result)
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_syzweft_signingtest_NativeTransfer_chatPushEvent(
    mut env: JNIEnv, _: JClass, token: JString, inbox: JString, sender: JString, bytes: JByteArray,
) -> jstring {
    let result = (|| -> Result<serde_json::Value> {
        let token = String::from(env.get_string(&token)?);
        let inbox = String::from(env.get_string(&inbox)?);
        let sender = String::from(env.get_string(&sender)?);
        let wire = env.convert_byte_array(bytes)?;
        chat_runtime()?.block_on(async {
            let session = CHAT.read().await;
            let receiver = MAILBOX.read().await;
            let mailbox = &receiver.as_ref().context("Missing receiver")?.1;
            let event = mailbox.push_event(session.chat.as_ref(), &token, &inbox, &sender, &wire)?;
            let ring = match session.chat.as_ref() {
                Some(chat) if !wire.is_empty() => chat.apply(Action::IncomingCall).await?,
                _ => mailbox.poll(""),
            };
            let contact = if event == "message" { mailbox.push_sender(&token, &sender) } else { None };
            Ok(serde_json::json!({"event":event,"ring":ring,"sender":contact,
                "cold":session.chat.is_none()}))
        })
    })();
    chat_response(&mut env, result)
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_syzweft_signingtest_NativeTransfer_chatReceiverIdle(
    _: JNIEnv, _: JClass,
) {
    if let Some(runtime) = CHAT_RUNTIME.get() {
        runtime.block_on(async {
            let session = CHAT.read().await;
            if session.chat.is_none() && let Some((_, mailbox)) = MAILBOX.write().await.take() {
                mailbox.close().await;
            }
        });
    }
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_syzweft_signingtest_NativeTransfer_chatScreenIdle(
    _: JNIEnv, _: JClass, idle: jboolean,
) {
    if let Some(runtime) = CHAT_RUNTIME.get() {
        runtime.block_on(async {
            if let Some(chat) = CHAT.read().await.foreground() {
                chat.screen_idle(idle != 0);
            }
        });
    }
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_syzweft_signingtest_NativeTransfer_chatWaitNotice(
    mut env: JNIEnv,
    _: JClass,
) -> jstring {
    let Some(runtime) = CHAT_RUNTIME.get() else { return std::ptr::null_mut() };
    let event = runtime.block_on(async {
        let notices = CHAT.read().await.chat.as_ref().map(Chat::notices);
        let Some(notices) = notices else {
            let mailbox = MAILBOX.read().await.as_ref().map(|(_, m)| m.clone())?;
            return mailbox.wait_for_delivery().await.then(|| serde_json::json!({"kind":"locked"}));
        };
        let event = tokio::time::timeout(std::time::Duration::from_secs(2), notices.next_event())
            .await.ok()??;
        let kind = match event.kind {
            Notice::Message => "message",
            Notice::Attachment => "file",
            Notice::Group => "group",
            Notice::Call => "call",
        };
        let (title, lines) = notices.preview_lines(&event).unwrap_or_default();
        let body = lines.last().map(String::as_str).unwrap_or_default();
        Some(serde_json::json!({"kind":kind,"target":event.target,"title":title,"body":body,"lines":lines}))
    });
    event.map_or(std::ptr::null_mut(), |event| chat_response(&mut env, Ok(event)))
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_syzweft_signingtest_NativeTransfer_chatBackground(
    _: JNIEnv,
    _: JClass,
) {
    let Some(runtime) = CHAT_RUNTIME.get() else { return };
    runtime.block_on(async {
        let mut session = CHAT.write().await;
        // The PC has its own encrypted store. No unlocked background
        // phone session is needed to keep the desktop working.
        session.lock().await;
    });
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_syzweft_signingtest_NativeTransfer_chatLock(
    _: JNIEnv,
    _: JClass,
) {
    if let Some(runtime) = CHAT_RUNTIME.get() {
        runtime.block_on(async {
            CHAT.write().await.lock().await;
        });
    }
}

fn chat_response(env: &mut JNIEnv, result: Result<serde_json::Value>) -> jstring {
    match result.and_then(|response| Ok(env.new_string(response.to_string())?)) {
        Ok(response) => response.into_raw(),
        Err(error) => {
            raise_error(env, Err(error));
            std::ptr::null_mut()
        }
    }
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_syzweft_signingtest_NativeTransfer_initialize(
    mut env: JNIEnv,
    _: JClass,
    context: JObject,
) {
    let result = (|| -> Result<()> {
        let app = env.new_global_ref(context)?;
        let vm = env.get_java_vm()?;
        APPLICATION.get_or_init(|| {
            // The process-lifetime global reference keeps the application context valid.
            unsafe {
                ndk_context::initialize_android_context(
                    vm.get_java_vm_pointer().cast(),
                    app.as_obj().as_raw().cast(),
                );
            }
            app
        });
        Ok(())
    })();
    raise_error(&mut env, result);
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_syzweft_signingtest_NativeTransfer_deviceId(
    mut env: JNIEnv,
    _: JClass,
    state: JString,
    password: JString,
) -> jstring {
    let result = (|| -> Result<JString> {
        let key = device_key(&mut env, &state, &password)?;
        Ok(env.new_string(key.public().to_string())?)
    })();
    match result {
        Ok(id) => id.into_raw(),
        Err(error) => {
            raise_error(&mut env, Err(error));
            std::ptr::null_mut()
        }
    }
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_syzweft_signingtest_NativeTransfer_send(
    mut env: JNIEnv,
    _: JClass,
    state: JString,
    password: JString,
    receiver: JString,
    invitation: JByteArray,
    relay_url: JString,
    hardware_proof: jni::sys::jboolean,
    fd: jint,
    signer: JObject,
) {
    let result = (|| -> Result<()> {
        ensure!(
            APPLICATION.get().is_some(),
            "Android application context is missing"
        );
        let recipient: String = env.get_string(&receiver)?.into();
        let recipient = recipient
            .parse()
            .context("enter the verified recipient device ID")?;
        let invitation = env.convert_byte_array(invitation)?;
        ensure!(invitation.len() <= 16 * 1024, "invitation is too large");
        let relay = app_relay(&mut env, &state, &relay_url)?;
        let address = transport::receiver_address(recipient, &invitation, relay.as_ref())?;
        let key = device_key(&mut env, &state, &password)?;
        let local = key.public();
        let file = duplicate_file(fd, false)?;
        let use_phone_proof = hardware_proof != 0;
        let protocol = if use_phone_proof {
            approval::PHONE_PROTOCOL
        } else {
            TRANSFER_PROTOCOL
        };

        // Keep the protocol future on the Java worker thread. Its JNI environment
        // and local signer reference are valid only for this call on this thread.
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()?;
        rt.block_on(async {
            let source = Source::inspect(tokio::fs::File::from_std(file)).await?;
            transport::send(
                key,
                address,
                source,
                relay.as_ref(),
                protocol,
                async |connection| {
                    if use_phone_proof {
                        transport::prove_phone(connection, local, |payload| {
                            ready(sign_in_keystore(&mut env, &signer, &payload))
                        })
                        .await?;
                    }
                    Ok(())
                },
            )
            .await
        })
    })();
    raise_error(&mut env, result);
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_syzweft_signingtest_NativeTransfer_receive(
    mut env: JNIEnv,
    _: JClass,
    state: JString,
    password: JString,
    sender: JString,
    relay_url: JString,
    approver_der: JByteArray,
    output_path: JString,
    receive_password: JString,
    listener: JObject,
) {
    let result = (|| -> Result<()> {
        ensure!(
            APPLICATION.get().is_some(),
            "Android application context is missing"
        );
        let from: String = env.get_string(&sender)?.into();
        let from = from
            .parse()
            .context("enter the verified sender device ID")?;
        let relay = app_relay(&mut env, &state, &relay_url)?;
        let output: String = env.get_string(&output_path)?.into();
        let output = Path::new(&output);
        let key = device_key(&mut env, &state, &password)?;
        let file_pass = require_secret(&mut env, &receive_password, "receiver file", 12)?;
        let der = if approver_der.is_null() {
            Vec::new()
        } else {
            env.convert_byte_array(approver_der)?
        };
        let proof = if der.is_empty() {
            None
        } else {
            Some(approval::ReceiverProof::LinkedLaptop(
                approval::TrustedApprover::from_der(&der)?,
            ))
        };
        let protocol = proof
            .as_ref()
            .map_or(TRANSFER_PROTOCOL, approval::ReceiverProof::protocol);

        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()?;
        rt.block_on(async {
            let endpoint = transport::bind(key, relay.as_ref(), protocol).await?;
            let res = transport::receive(
                &endpoint,
                from,
                output,
                relay.is_some(),
                &file_pass,
                proof.as_ref(),
                |invite| notify_invite(&mut env, &listener, invite),
            )
            .await;
            endpoint.close().await;
            res
        })
    })();
    raise_error(&mut env, result);
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_syzweft_signingtest_NativeTransfer_exportFile(
    mut env: JNIEnv,
    _: JClass,
    input_path: JString,
    out_fd: jint,
    receive_password: JString,
) -> jlong {
    let result = (|| -> Result<u64> {
        let input: String = env.get_string(&input_path)?.into();
        let pass = require_secret(&mut env, &receive_password, "receiver file", 1)?;
        let file = duplicate_file(out_fd, true)?;
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()?;
        rt.block_on(sealed::export_to_file(
            Path::new(&input),
            tokio::fs::File::from_std(file),
            &pass,
        ))
    })();
    match result {
        Ok(bytes) => bytes as jlong,
        Err(error) => {
            raise_error(&mut env, Err(error));
            -1
        }
    }
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_syzweft_signingtest_NativeTransfer_queueFile(
    mut env: JNIEnv,
    _: JClass,
    state: JString,
    receiver: JString,
    file_name: JString,
    fd: jint,
    outbox_password: JString,
) -> jstring {
    let result = (|| -> Result<JString> {
        let state: String = env.get_string(&state)?.into();
        let to: String = env.get_string(&receiver)?.into();
        let to = to.parse().context("enter the verified recipient device ID")?;
        let name: String = env.get_string(&file_name)?.into();
        let pass = require_secret(&mut env, &outbox_password, "outbox", 1)?;
        let file = duplicate_file(fd, false)?;
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()?;
        let job_id = rt.block_on(outbox::queue_file(
            Path::new(&state),
            to,
            &name,
            tokio::fs::File::from_std(file),
            pass,
        ))?;
        Ok(env.new_string(job_id)?)
    })();
    match result {
        Ok(id) => id.into_raw(),
        Err(error) => {
            raise_error(&mut env, Err(error));
            std::ptr::null_mut()
        }
    }
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_syzweft_signingtest_NativeTransfer_listOutbox(
    mut env: JNIEnv,
    _: JClass,
    state: JString,
) -> jstring {
    let result = (|| -> Result<JString> {
        let state: String = env.get_string(&state)?.into();
        let jobs = outbox::summaries(Path::new(&state))?;
        Ok(env.new_string(serde_json::to_string(&jobs)?)?)
    })();
    match result {
        Ok(json) => json.into_raw(),
        Err(error) => {
            raise_error(&mut env, Err(error));
            std::ptr::null_mut()
        }
    }
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_syzweft_signingtest_NativeTransfer_retryJob(
    mut env: JNIEnv,
    _: JClass,
    state: JString,
    password: JString,
    job_id: JString,
    invitation: JByteArray,
    outbox_password: JString,
    relay_url: JString,
    hardware_proof: jni::sys::jboolean,
    signer: JObject,
) {
    let result = (|| -> Result<()> {
        ensure!(
            APPLICATION.get().is_some(),
            "Android application context is missing"
        );
        let state_str: String = env.get_string(&state)?.into();
        let job_str: String = env.get_string(&job_id)?.into();
        let job = outbox::Job::open(Path::new(&state_str), &job_str)?;
        let invitation = env.convert_byte_array(invitation)?;
        ensure!(invitation.len() <= 16 * 1024, "invitation is too large");
        let relay = app_relay(&mut env, &state, &relay_url)?;
        let addr = transport::receiver_address(job.recipient(), &invitation, relay.as_ref())?;
        let key = device_key(&mut env, &state, &password)?;
        let local = key.public();
        let out_pass: String = env.get_string(&outbox_password)?.into();
        let out_pass = (!out_pass.is_empty()).then(|| SecretString::from(out_pass));
        let use_phone_proof = hardware_proof != 0;
        let protocol = if use_phone_proof {
            approval::PHONE_PROTOCOL
        } else {
            TRANSFER_PROTOCOL
        };

        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()?;
        rt.block_on(async {
            let source = job.source_with(out_pass).await?;
            transport::send(
                key,
                addr,
                source,
                relay.as_ref(),
                protocol,
                async |connection| {
                    if use_phone_proof {
                        transport::prove_phone(connection, local, |payload| {
                            ready(sign_in_keystore(&mut env, &signer, &payload))
                        })
                        .await?;
                    }
                    Ok(())
                },
            )
            .await
        })?;
        job.mark_delivered()
    })();
    raise_error(&mut env, result);
}

fn app_relay(env: &mut JNIEnv, state: &JString, relay: &JString) -> Result<Option<iroh::RelayUrl>> {
    let path: String = env.get_string(state)?.into();
    let url = if relay.is_null() {
        None
    } else {
        Some(String::from(env.get_string(relay)?))
    };
    ChatNetwork::transfer_relay(Path::new(&path), url.as_deref())
}

fn require_secret(
    env: &mut JNIEnv,
    val: &JString,
    label: &str,
    min_len: usize,
) -> Result<SecretString> {
    let raw: String = env.get_string(val)?.into();
    let secret = SecretString::from(raw);
    let count = secret.expose_secret().chars().count();
    ensure!(count > 0, "enter a nonempty {label} passphrase");
    ensure!(
        count >= min_len,
        "{label} passphrase must be at least {min_len} characters"
    );
    Ok(secret)
}

fn device_key(env: &mut JNIEnv, state: &JString, password: &JString) -> Result<iroh::SecretKey> {
    let state: String = env.get_string(state)?.into();
    let password: String = env.get_string(password)?.into();
    let password = SecretString::from(password);
    identity::load_with(Path::new(&state), |creating| {
        ensure!(
            !password.expose_secret().is_empty()
                && (!creating || password.expose_secret().chars().count() >= 12),
            "use a device passphrase of at least 12 characters"
        );
        Ok(password)
    })
}

fn duplicate_descriptor(fd: RawFd) -> Result<File> {
    // Java holds the descriptor open until this native call returns.
    let owned_fd = unsafe { libc::fcntl(fd, libc::F_DUPFD_CLOEXEC, 0) };
    if owned_fd < 0 {
        return Err(std::io::Error::last_os_error()).context("open the selected file");
    }
    // fcntl returned a new descriptor owned by this File.
    Ok(unsafe { File::from_raw_fd(owned_fd) })
}

fn duplicate_file(fd: RawFd, writable_empty: bool) -> Result<File> {
    let mut file = duplicate_descriptor(fd)?;
    ensure!(file.metadata()?.is_file(), "expected a seekable file");
    if writable_empty {
        file.set_len(0)?;
    }
    file.seek(SeekFrom::Start(0))?;
    Ok(file)
}

fn notify_invite(env: &mut JNIEnv, listener: &JObject, invite: &str) -> Result<()> {
    let msg = env.new_string(invite)?;
    if let Err(error) = env.call_method(
        listener,
        "onInvite",
        "(Ljava/lang/String;)V",
        &[JValue::Object(&msg)],
    ) {
        if env.exception_check()? {
            env.exception_clear()?;
        }
        return Err(error).context("deliver invitation to Android UI");
    }
    Ok(())
}

fn sign_in_keystore(env: &mut JNIEnv, signer: &JObject, payload: &[u8; 96]) -> Result<Vec<u8>> {
    let input = env.byte_array_from_slice(payload)?;
    let result = env.call_method(
        signer,
        "signTransfer",
        "([B)[B",
        &[JValue::Object(input.as_ref())],
    );
    let proof = match result {
        Ok(value) => value.l()?,
        Err(error) => {
            if env.exception_check()? {
                env.exception_clear()?;
            }
            return Err(error).context("Android Keystore could not sign the transfer");
        }
    };
    Ok(env.convert_byte_array(JByteArray::from(proof))?)
}

fn raise_error(env: &mut JNIEnv, result: Result<()>) {
    if let Err(error) = result {
        if env.exception_check().unwrap_or(false) {
            return;
        }
        let _ = env.throw_new("java/lang/IllegalStateException", format!("{error:#}"));
    }
}

// Opaque IDs instead of native pointers. A lock invalidates every outstanding
// MediaDataSource, even if Android still has a pending decoder callback.
static PLAYERS: Mutex<std::collections::BTreeMap<jlong, crate::chat::MediaReader>> =
    Mutex::new(std::collections::BTreeMap::new());

#[unsafe(no_mangle)]
extern "system" fn Java_dev_syzweft_signingtest_NativeTransfer_chatMediaOpen(
    mut env: JNIEnv, _: JClass, request: JString, length: jlong,
) -> jlong {
    use std::sync::atomic::{AtomicI64, Ordering};
    static NEXT: AtomicI64 = AtomicI64::new(1);
    let result = (|| -> Result<jlong> {
        let request: String = env.get_string(&request)?.into();
        let request = serde_json::from_str(&request)?;
        chat_runtime()?.block_on(async {
            let session = CHAT.read().await;
            let reader = session.foreground().context("unlock messages first")?.open_media(request).await?;
            ensure!(length > 0 && reader.length == length as u64, "media size changed");
            let mut players = PLAYERS.lock().unwrap();
            ensure!(players.len() < 16, "too many active players");
            let id = NEXT.fetch_add(1, Ordering::Relaxed);
            players.insert(id, reader);
            Ok(id)
        })
    })();
    result.unwrap_or_else(|err| { raise_error(&mut env, Err(err)); 0 })
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_syzweft_signingtest_NativeTransfer_chatMediaRead(
    mut env: JNIEnv, _: JClass, id: jlong, position: jlong, data: JByteArray, offset: jint, size: jint,
) -> jint {
    let result = (|| -> Result<jint> {
        ensure!(position >= 0 && offset >= 0 && size >= 0
            && size <= env.get_array_length(&data)? - offset, "invalid media range");
        if size == 0 { return Ok(0); }
        let _session = CHAT.blocking_read();
        let reader = PLAYERS.lock().unwrap().get(&id).cloned().context("player closed")?;
        let mut bytes = zeroize::Zeroizing::new(vec![0; (size as usize).min(128 * 1024)]);
        let count = reader.read_at(position as u64, &mut bytes)?;
        if count == 0 { return Ok(-1); }
        // JNI jbyte is signed, with identical size and alignment to u8.
        let signed = unsafe { std::slice::from_raw_parts(bytes.as_ptr().cast::<i8>(), count) };
        env.set_byte_array_region(&data, offset, signed)?;
        Ok(count as jint)
    })();
    result.unwrap_or_else(|err| { raise_error(&mut env, Err(err)); -1 })
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_syzweft_signingtest_NativeTransfer_chatMediaClose(
    _: JNIEnv, _: JClass, id: jlong,
) {
    PLAYERS.lock().unwrap().remove(&id);
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_syzweft_signingtest_NativeTransfer_chatAccount(
    mut env: JNIEnv, _: JClass, state: JString, request:JString,
) -> jstring {
    let result = (|| -> Result<serde_json::Value> {
        let path: String = env.get_string(&state)?.into();
        let body:String=env.get_string(&request)?.into();
        let req:crate::chat::migration::account::Command=serde_json::from_str(&body)?;
        chat_runtime()?.block_on(async {
            let mut session = CHAT.write().await;
            let state=PathBuf::from(path);
            if req.action=="recover_pending" {
                use rustix::fs::{renameat_with,CWD,RenameFlags};
                let chat=session.foreground().context("Unlock chats first")?;
                let staged=crate::chat::migration::account::recover_pending(&state,chat,req).await?;
                session.lock().await;
                renameat_with(CWD,staged.path(),CWD,&state,RenameFlags::EXCHANGE)
                    .context("Could not switch accounts. Unlock again to retry.")?;
                // Keep the encrypted pending device directory, including any local drafts.
                let _previous=staged.keep();
                return Ok(serde_json::json!({"restored":true}));
            }
            crate::chat::migration::account::run(&state,session.foreground(),req).await
        })
    })();
    chat_response(&mut env,result)
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_syzweft_signingtest_NativeTransfer_chatDesktop(
    mut env: JNIEnv, _: JClass, state: JString, command:JString,
) -> jstring {
    let result = (|| -> Result<serde_json::Value> {
        let _=state;
        let link:String=env.get_string(&command)?.into();
        chat_runtime()?.block_on(async {
            let session=CHAT.read().await;
            let chat=session.foreground().context("Unlock chats first")?;
            match link.as_str(){
                "unlink"=>chat.link_device(None).await?,
                "status"=>{},
                _=>chat.link_device(Some(&link)).await?,
            }
            let status=chat.device_status();
            Ok(serde_json::json!({"status":status}))
        })
    })();
    chat_response(&mut env,result)
}
