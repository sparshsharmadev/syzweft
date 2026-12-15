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
static CHAT: tokio::sync::RwLock<Option<Chat>> = tokio::sync::RwLock::const_new(None);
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
            ensure!(session.is_none(), "lock chats before receiving a phone move");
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
            if let Some(chat) = session.take() {
                chat.close().await;
            }
            if let Some((_, receiver)) = MAILBOX.write().await.take() {
                receiver.close().await;
            }
            crate::chat::migration::send(&state, password, &invite).await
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
            if let (Some(session), Some((_, mailbox))) = (chat.as_mut(), receiver.as_ref()) {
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
        Ok(serde_json::to_value(ChatNetwork::load(Path::new(&path))?)?)
    })();
    chat_response(&mut env, result)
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
            ensure!(session.is_none(), "messages are already open");
            let key = device_key(&mut env, &state, &password)?;
            let chat = Chat::open_with_network(PathBuf::from(path), key, network).await?;
            let value = serde_json::to_value(chat.snapshot()?)?;
            *session = Some(chat);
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
            session.as_ref().context("unlock messages first")?.apply(action).await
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
            let chat = session.as_ref().context("unlock messages first")?;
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
            session.as_ref().context("unlock messages first")?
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
            let chat = session.as_ref().context("unlock messages first")?;
            if author.is_empty() {
                chat.export_attachment(peer.parse()?, &id, tokio::fs::File::from_std(file)).await
            } else {
                chat.export_group_attachment(&peer, author.parse()?, &id, tokio::fs::File::from_std(file)).await
            }
        })
    })();
    raise_error(&mut env, result);
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_syzweft_signingtest_NativeTransfer_chatWaitNotice(
    _: JNIEnv,
    _: JClass,
) -> jint {
    let Some(runtime) = CHAT_RUNTIME.get() else { return 0; };
    runtime.block_on(async {
        let notices = CHAT.read().await.as_ref().map(Chat::notices);
        let Some(notices) = notices else {
            return if MAILBOX.read().await.as_ref().is_some_and(|(_, m)| m.take_notice()) { 5 } else { 0 };
        };
        match tokio::time::timeout(std::time::Duration::from_secs(2), notices.next()).await {
            Ok(Some(Notice::Message)) => 1,
            Ok(Some(Notice::Attachment)) => 2,
            Ok(Some(Notice::Group)) => 3,
            Ok(Some(Notice::Call)) => 4,
            _ => 0,
        }
    })
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_syzweft_signingtest_NativeTransfer_chatLock(
    _: JNIEnv,
    _: JClass,
) {
    if let Some(runtime) = CHAT_RUNTIME.get() {
        runtime.block_on(async {
            let mut session = CHAT.write().await;
            if let Some((_, mailbox)) = MAILBOX.read().await.as_ref() {
                mailbox.lock();
            }
            if let Some(chat) = session.take() {
                chat.close().await;
            }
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

fn duplicate_file(fd: RawFd, writable_empty: bool) -> Result<File> {
    // Java holds the descriptor open until this native call returns.
    let owned_fd = unsafe { libc::fcntl(fd, libc::F_DUPFD_CLOEXEC, 0) };
    if owned_fd < 0 {
        return Err(std::io::Error::last_os_error()).context("open the selected file");
    }
    // fcntl returned a new descriptor owned by this File.
    let mut file = unsafe { File::from_raw_fd(owned_fd) };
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
