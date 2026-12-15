use super::*;
use axum::{body::Body, response::Response};
use std::collections::VecDeque;
use tokio::io::{AsyncReadExt, AsyncSeekExt, AsyncWriteExt};
use tokio_util::{io::ReaderStream, sync::CancellationToken};

struct Stream {
    ticket: String,
    file: tokio::sync::Mutex<tokio::fs::File>,
    mime: &'static str,
    length: u64,
    revoked: CancellationToken,
}

#[derive(Default)]
pub(super) struct Cache(VecDeque<Arc<Stream>>);

impl Cache {
    pub fn clear(&mut self) {
        for item in self.0.drain(..) {
            item.revoked.cancel();
        }
    }
}

// Media elements cannot supply our custom header. Mint an unguessable per-file
// capability only after authenticating the POST. Never put the app token in a URL.
pub(super) async fn prepare(
    State(app): State<Arc<AppState>>,
    headers: HeaderMap,
    Json(request): Json<syzweft::chat::PreviewRequest>,
) -> Result<impl IntoResponse, (StatusCode, Json<ErrorBody>)> {
    require_token(&headers, &app.token)?;
    let _slot = app.preview_slots.acquire().await.unwrap();
    let session = app.chat.read().await;
    let chat = session
        .as_ref()
        .ok_or_else(|| json_err(anyhow::anyhow!("Unlock chats first")))?;
    let result: Result<_> = async {
        let mut token = [0u8; 32];
        getrandom::fill(&mut token).map_err(|e| anyhow::anyhow!("{e}"))?;
        let ticket = base16ct::lower::encode_string(&token);
        let file = tempfile::tempfile()?;
        let (mime, length) = chat
            .media_preview(request, tokio::fs::File::from_std(file.try_clone()?))
            .await?;
        let mut cache = app.previews.lock().unwrap();
        while cache.0.len() >= 64
            || cache.0.iter().map(|s| s.length).sum::<u64>() + length > 1024 * 1024 * 1024
        {
            if let Some(old) = cache.0.pop_front() {
                old.revoked.cancel();
            } else {
                break;
            }
        }
        cache.0.push_back(Arc::new(Stream {
            ticket: ticket.clone(),
            file: tokio::sync::Mutex::new(tokio::fs::File::from_std(file)),
            length,
            mime,
            revoked: CancellationToken::new(),
        }));
        Ok(serde_json::json!({"url": format!("/api/chat/media/{ticket}")}))
    }
    .await;
    Ok((
        [(header::CACHE_CONTROL, "no-store")],
        Json(result.map_err(json_err)?),
    ))
}

fn range(value: &str, size: u64) -> Option<(u64, u64)> {
    let (left, right) = value.strip_prefix("bytes=")?.split_once('-')?;
    let (start, end) = if left.is_empty() {
        (size.saturating_sub(right.parse().ok()?), size - 1)
    } else {
        (
            left.parse().ok()?,
            if right.is_empty() {
                size - 1
            } else {
                right.parse::<u64>().ok()?.min(size - 1)
            },
        )
    };
    (start <= end).then_some((start, end))
}

pub(super) async fn serve(
    State(app): State<Arc<AppState>>,
    axum::extract::Path(ticket): axum::extract::Path<String>,
    headers: HeaderMap,
) -> Response {
    let stream = app
        .previews
        .lock()
        .unwrap()
        .0
        .iter()
        .find(|s| s.ticket == ticket)
        .cloned();
    let Some(stream) = stream else {
        return StatusCode::NOT_FOUND.into_response();
    };
    let size = stream.length;
    let mut response = Response::builder()
        .header(header::CONTENT_TYPE, stream.mime)
        .header(header::ACCEPT_RANGES, "bytes")
        .header(header::CACHE_CONTROL, "private, no-store")
        .header("Cross-Origin-Resource-Policy", "same-origin")
        .header("X-Content-Type-Options", "nosniff")
        .header("Content-Security-Policy", "default-src 'none'; sandbox");
    let (mut offset, end) = if let Some(value) = headers.get(header::RANGE) {
        let Some((start, end)) = value.to_str().ok().and_then(|s| range(s, size)) else {
            return (
                StatusCode::RANGE_NOT_SATISFIABLE,
                [(header::CONTENT_RANGE, format!("bytes */{size}"))],
            )
                .into_response();
        };
        response = response
            .status(206)
            .header(header::CONTENT_RANGE, format!("bytes {start}-{end}/{size}"));
        (start, end)
    } else {
        (0, size - 1)
    };
    let length = end - offset + 1;
    let (mut writer, reader) = tokio::io::duplex(65536);
    tokio::spawn(async move {
        let copy = async {
            let mut buffer = vec![0; 65536];
            while offset <= end {
                let mut file = stream.file.lock().await;
                file.seek(std::io::SeekFrom::Start(offset)).await?;
                let count = (end - offset + 1).min(65536) as usize;
                file.read_exact(&mut buffer[..count]).await?;
                drop(file);
                writer.write_all(&buffer[..count]).await?;
                offset += count as u64;
            }
            Ok::<_, std::io::Error>(())
        };
        tokio::select! { _ = copy => (), _ = stream.revoked.cancelled() => () }
    });
    response
        .header(header::CONTENT_LENGTH, length)
        .body(Body::from_stream(ReaderStream::new(reader)))
        .unwrap()
}

#[test]
fn single_byte_ranges() {
    for (input, expected) in [
        ("0-0", Some((0, 0))),
        ("5-", Some((5, 9))),
        ("-3", Some((7, 9))),
        ("1-99", Some((1, 9))),
        ("-0", None),
        ("10-", None),
        ("3-2", None),
        ("1-2,4-5", None),
    ] {
        assert_eq!(range(&format!("bytes={input}"), 10), expected);
    }
}

// Fixed 640 x 480 grayscale frames. Decoding stays local, including on browsers
// that do not implement BarcodeDetector.
pub(super) async fn scan(
    State(app): State<Arc<AppState>>,
    headers: HeaderMap,
    bytes: axum::body::Bytes,
) -> Result<Json<Option<String>>, (StatusCode, Json<ErrorBody>)> {
    require_token(&headers, &app.token)?;
    if bytes.len() != 640 * 480 || app.chat.read().await.is_none() {
        return Err(json_err(anyhow::anyhow!("Cannot scan this frame")));
    }
    tokio::task::spawn_blocking(move || Json(syzweft::chat::scan_chat_invite(640, 480, &bytes)))
        .await
        .map_err(|e| json_err(e.into()))
}

// Browser drops supply byte streams, never trusted host paths. Write to an
// anonymous handle and reuse the normal fingerprint, sealing and offer pipeline.
pub(super) async fn upload(
    State(app): State<Arc<AppState>>,
    headers: HeaderMap,
    mut body: Body,
) -> Result<Json<serde_json::Value>, (StatusCode, Json<ErrorBody>)> {
    use axum::body::HttpBody;
    use base64::{Engine, engine::general_purpose::STANDARD};
    require_token(&headers, &app.token)?;
    let result: Result<_> = async {
        let field = |name: &str| {
            headers
                .get(name)
                .and_then(|h| h.to_str().ok())
                .context("missing upload details")
        };
        let target = field("x-chat-target")?;
        let name = String::from_utf8(STANDARD.decode(field("x-file-name")?)?)?;
        let size = field("content-length")?.parse::<u64>()?;
        ensure!(
            size <= 4 * 1024 * 1024 * 1024u64,
            "Use Attach for files larger than 4 GB"
        );
        let _slot = app.preview_slots.acquire().await?;
        let session = app.chat.read().await;
        let chat = session.as_ref().context("Unlock chats first")?;
        let mut file = tokio::fs::File::from_std(tempfile::tempfile()?);
        let mut written = 0u64;
        while let Some(frame) = timeout(
            Duration::from_secs(30),
            std::future::poll_fn(|cx| std::pin::Pin::new(&mut body).poll_frame(cx)),
        )
        .await?
        {
            if let Ok(data) = frame?.into_data() {
                written += data.len() as u64;
                ensure!(written <= size, "Upload too large");
                file.write_all(&data).await?;
            }
        }
        ensure!(written == size, "Incomplete upload");
        file.rewind().await?;
        let id = if let Ok(peer) = target.parse::<EndpointId>() {
            chat.attach(peer, &name, file).await?
        } else {
            chat.attach_group(target, &name, file).await?
        };
        Ok(serde_json::json!({"id":id}))
    }
    .await;
    result.map(Json).map_err(json_err)
}
