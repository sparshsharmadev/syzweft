// Desktop-only controls. Nothing in this module runs in the Android call WebView.
const secondsText = n => Math.floor(n / 60) + ":" + String(Math.floor(n % 60)).padStart(2, "0");
const iconSvg = (name, size = 16) => {
  if (!window.SyzweftIcons) return null;
  const aliases = { checkDouble: "check-double", zoom: "zoom-in", alert: "alert-circle" };
  return window.SyzweftIcons.create(aliases[name] || name, { size });
};
const previewUrls = new Map();
const waveCache = new Map();

const viewer = document.createElement("dialog");
viewer.className = "lightbox";
viewer.dataset.testid = "media-lightbox";
document.body.append(viewer);
viewer.onclose = () => {
  viewer.querySelector("video")?.pause();
  viewer.replaceChildren();
};

function category(file) {
  if (/\.(png|jpe?g|gif|webp|heic)$/i.test(file.name)) return "Photos";
  if (/\.(mp4|mov|mkv|webm)$/i.test(file.name)) return "Videos";
  return "Docs";
}

function viewMedia(url, file) {
  stopVoice();
  const video = category(file) === "Videos";
  const content = document.createElement(video ? "video" : "img");
  content.src = url;
  content.alt = file.name;
  if (video) content.controls = content.autoplay = content.playsInline = true;
  const stage = document.createElement("div");
  stage.className = "lightbox-stage";
  stage.append(content);

  viewer.setAttribute("aria-label", file.name);
  const controls = document.createElement("header");
  function action(icon, label, callback) {
    const el = document.createElement(callback ? "button" : "a");
    el.className = "viewer-action";
    el.setAttribute("aria-label", label);
    el.title = label;
    if (callback) {
      el.type = "button";
      el.onclick = callback;
    }
    el.append(iconSvg(icon, 21));
    controls.append(el);
    return el;
  }
  action("close", "Close", () => viewer.close());
  const toolbar = document.createElement("div");
  toolbar.className = "viewer-tools";
  const caption = document.createElement("div");
  caption.className = "viewer-caption";
  const title = document.createElement("strong"), meta = document.createElement("small");
  title.textContent = file.name;
  meta.textContent = fileKind(file.name)+" · "+fileSize(file.length);
  caption.append(title,meta);
  if (!video) {
    const zoom = action("zoom", "Zoom in", () => {
      const enlarged = content.classList.toggle("zoom");
      zoom.replaceChildren(iconSvg(enlarged ? "zoom-out" : "zoom", 21));
      zoom.title = enlarged ? "Zoom out" : "Zoom in";
      zoom.setAttribute("aria-label", zoom.title);
      stage.scrollLeft = (stage.scrollWidth - stage.clientWidth) / 2;
      stage.scrollTop = (stage.scrollHeight - stage.clientHeight) / 2;
    });
    content.onclick = () => zoom.click();
  }
  if (video) {
    const speed = action("clock", "Playback speed", () => {
      const rates = [1, 1.25, 1.5, 2, .5];
      content.playbackRate = rates[(rates.indexOf(content.playbackRate)+1)%rates.length];
      speed.textContent = content.playbackRate+"×";
    });
    speed.textContent = "1×";
    action("expand", "Fullscreen", () => content.requestFullscreen?.());
  } else {
    action("edit", "Edit and save copy", async () => {
      try {
        const response = await fetch(url);
        if (!response.ok || !viewer.open) return;
        const copy = await editPhoto(new File([await response.blob()],file.name),false,true);
        if (!copy || !viewer.open) return;
        const link = document.createElement("a");
        link.href = URL.createObjectURL(copy); link.download = copy.name; link.click();
        setTimeout(() => URL.revokeObjectURL(link.href),30000);
      } catch { setStatus("chat-status", "Could not edit this image", "err"); }
    });
  }
  const info = document.createElement("div");
  info.className = "media-info";
  info.hidden = true;
  stage.append(info);
  action("info", "File details", () => {
    const width = content.videoWidth || content.naturalWidth, height = content.videoHeight || content.naturalHeight;
    info.textContent = [file.name,fileSize(file.length),width && width+" × "+height].filter(Boolean).join(" · ");
    info.hidden = !info.hidden;
  });
  const download = action("download", "Download " + file.name);
  download.href = url;
  download.download = file.name;
  stage.onclick = event => { if (event.target === stage) viewer.close(); };
  // Keep the exit in a fixed corner and group media actions below the stage.
  toolbar.append(...Array.from(controls.children).slice(1));
  viewer.replaceChildren(controls, caption, stage, toolbar);
  viewer.showModal();
}

const nearMedia = new IntersectionObserver(entries => {
  for (const { target, isIntersecting } of entries) if (isIntersecting) {
    nearMedia.unobserve(target);
    target.loadPreview?.();
  }
}, { rootMargin: "150px" });

// Only a small JPEG goes to the local, authenticated poster cache. The
// original stays in the chat vault and is opened on demand after a restart.
function rememberPoster(media, element) {
  try {
    const width = element.videoWidth || element.naturalWidth;
    const height = element.videoHeight || element.naturalHeight;
    if (!width || !height || !element.isConnected) return;
    const scale = Math.min(1, 640 / Math.max(width, height));
    const canvas = document.createElement("canvas");
    canvas.width = Math.max(1, Math.round(width * scale));
    canvas.height = Math.max(1, Math.round(height * scale));
    canvas.getContext("2d").drawImage(element, 0, 0, canvas.width, canvas.height);
    const data = canvas.toDataURL("image/jpeg", .78).split(",")[1];
    if (data.length > 256 * 1024) return;
    const duration_ms = Number.isFinite(element.duration) ? Math.round(element.duration * 1000) : 0;
    chatRequest("media_poster", { media, data, duration_ms }).catch(() => {});
  } catch { /* Unsupported frames still play from the local original. */ }
}

function previewCard(peer, m) {
  const file = m.attachment;
  const isVideo = category(file) === "Videos";
  const key = [peer, m.author, m.id, m.outgoing].join("/");
  const card = document.createElement("button");
  card.type = "button";
  card.className = "preview-card";
  card.setAttribute("aria-label", "Open " + file.name);

  const media = { target: peer, author: m.author, id: m.id, outgoing: m.outgoing,
    allow_large: file.length > 16777216 };
  const local = m.outgoing || m.local_payload || previewUrls.has(key);
  async function prepare(localOnly) {
    if (!previewUrls.has(key)) {
      if (previewUrls.size >= 48) previewUrls.delete(previewUrls.keys().next().value);
      previewUrls.set(key, api("/api/chat/media", { ...media, local_only: Boolean(localOnly) }));
    }
    return previewUrls.get(key);
  }
  const load = async (open = false) => {
    if (card.disabled) return;
    nearMedia.unobserve(card);
    card.disabled = true;
    card.textContent = local ? "Opening…" : "Receiving " + fileSize(file.length) + "…";
    try {
      const { url } = await prepare(local || !open);
      if (!card.isConnected) return;
      card.setAttribute("aria-label", "Open " + file.name);
      const el = document.createElement(isVideo ? "video" : "img");
      el.alt = file.name;
      el.onerror = () => {
        previewUrls.delete(key);
        card.disabled = false;
        card.textContent = "Preview unavailable · Retry";
        card.onclick = () => load(true);
        const save = document.createElement("a");
        save.href = url;
        save.download = file.name;
        save.className = "chat-save-link";
        save.textContent = "Download " + file.name;
        card.after(save);
      };
      if (isVideo) {
        card.replaceChildren(el);
        el.muted = el.playsInline = true;
        el.preload = "metadata";
        const badge = document.createElement("span");
        badge.className = "video-badge";
        const pIco = iconSvg("play", 12);
        const durLbl = document.createElement("span");
        durLbl.textContent = "Video";
        if (pIco) badge.append(pIco);
        badge.append(durLbl);
        card.append(badge);
        el.onloadedmetadata = () => {
          if (Number.isFinite(el.duration)) {
            durLbl.textContent = secondsText(Math.ceil(el.duration));
            el.currentTime = Math.min(0.2, el.duration / 2);
          }
        };
        el.onseeked = () => {
          el.onseeked = null;
          rememberPoster(media, el);
        };
        el.src = url;
        card.onclick = () => viewMedia(url, file);
        if (open && local) viewMedia(url, file);
      } else {
        el.onload = () => {
          card.disabled = false;
          if (!card.isConnected) return;
          card.replaceChildren(el);
          rememberPoster(media, el);
          card.onclick = () => viewMedia(url, file);
        };
        el.src = url;
      }
    } catch (e) {
      previewUrls.delete(key);
      card.textContent = "Tap to retry · " + e.message;
      card.onclick = () => load(true);
    } finally {
      card.disabled = false;
    }
  };
  const label = local ? "Open" : "Download";
  card.setAttribute("aria-label", label + " " + file.name + ", " + fileSize(file.length));
  card.append(iconSvg(local ? "play" : "download", 18), " " + label + " · " + fileSize(file.length));
  card.onclick = () => load(true);
  card.loadPreview = async () => {
    if (previewUrls.has(key)) return load();
    const saved = await chatRequest("media_poster", { media }).catch(() => null);
    if (!card.isConnected || card.disabled) return;
    if (previewUrls.has(key)) return load();
    if (!saved?.data) {
      if (isVideo || !media.allow_large) return load();
      return;
    }
    const poster = document.createElement("img");
    poster.alt = file.name;
    poster.src = "data:image/jpeg;base64," + saved.data;
    poster.onerror = () => load();
    card.replaceChildren(poster);
    if (isVideo) {
      const badge = document.createElement("span");
      badge.className = "video-badge";
      badge.append(iconSvg("play", 12), saved.duration_ms ? secondsText(Math.ceil(saved.duration_ms / 1000)) : "Video");
      card.append(badge);
    }
    card.onclick = async () => {
      card.disabled = true;
      try {
        const { url } = await prepare(true);
        if (card.isConnected) viewMedia(url, file);
      } catch {
        previewUrls.delete(key);
        card.textContent = "Couldn’t open · Retry";
        card.onclick = () => load(true);
      } finally {
        card.disabled = false;
      }
    };
  };
  if (local) nearMedia.observe(card);
  return card;
}

let recording = null;
let playing = null;

function stopVoice() {
  if (!playing) return;
  playing.audio.pause();
  playing.audio.removeAttribute("src");
  playing.audio.load();
  playing = null;
}

function cleanupInline() {
  recording?.cancel();
  stopVoice();
  viewer.close();
}

function setPlayIcon(btn, isPlaying) {
  const ico = iconSvg(isPlaying ? "pause" : "play", 15);
  if (ico) btn.replaceChildren(ico);
  else btn.textContent = isPlaying ? "Pause" : "Play";
  btn.setAttribute("aria-label", isPlaying ? "Pause voice note" : "Play voice note");
}

function applyWaveHeights(bars, peaks) {
  bars.forEach((b, i) => {
    const p = peaks[i] ?? 0.12;
    b.style.height = (4 + 24 * p) + "px";
  });
}

function voiceBar(peer, m) {
  const key = [peer, m.author, m.id, m.outgoing].join("/");
  if (playing?.key === key && playing.bar) return playing.bar;

  const bar = document.createElement("div");
  bar.className = "voice-bar";
  bar.dataset.testid = "voice-player";

  const button = fileButton("", play, "voice-play");
  setPlayIcon(button, false);

  const track = document.createElement("div");
  track.className = "wave";
  track.dataset.testid = "voice-waveform";

  const time = document.createElement("time");
  time.textContent = secondsText(Math.ceil(m.attachment.voice.duration_ms / 1000));

  const audio = new Audio();
  const bars = Array.from({ length: 36 }, (_, idx) => {
    const iEl = document.createElement("i");
    if (!waveCache.has(key)) {
      const pseudo = 0.25 + 0.55 * Math.abs(Math.sin((idx + 1) * 0.72 + (m.id.charCodeAt(0) || 3)));
      iEl.style.height = (4 + 18 * pseudo) + "px";
    }
    iEl.dataset.heard = "false";
    track.append(iEl);
    return iEl;
  });
  if (waveCache.has(key)) applyWaveHeights(bars, waveCache.get(key));

  bar.append(button, track, time);

  audio.onplay = () => setPlayIcon(button, true);
  audio.onpause = () => setPlayIcon(button, false);
  audio.ontimeupdate = () => {
    const duration = Number.isFinite(audio.duration) ? audio.duration : m.attachment.voice.duration_ms / 1000;
    const ratio = duration > 0 ? audio.currentTime / duration : 0;
    bars.forEach((b, i) => {
      const heard = !audio.ended && i < ratio * bars.length;
      b.classList.toggle("heard", heard);
      b.dataset.heard = String(heard);
    });
    time.textContent = secondsText(audio.ended ? Math.ceil(duration) : audio.currentTime);
  };
  track.onclick = e => {
    if (Number.isFinite(audio.duration) && audio.duration > 0) {
      const rect = track.getBoundingClientRect();
      const frac = Math.max(0, Math.min(1, (e.clientX - rect.left) / Math.max(1, rect.width)));
      audio.currentTime = audio.duration * frac;
    }
  };

  async function play() {
    if (!audio.paused) return audio.pause();
    button.disabled = true;
    try {
      if (playing?.audio !== audio) {
        stopVoice();
        playing = { key, bar, audio };
        const { mime, data } = await chatRequest("voice_play", {
          target: peer,
          author: m.author,
          id: m.id,
          outgoing: m.outgoing,
        });
        if (playing?.audio !== audio) return;
        audio.src = "data:" + mime + ";base64," + data;
        const bytes = Uint8Array.from(atob(data), c => c.charCodeAt(0));
        new OfflineAudioContext(1, 1, 16000).decodeAudioData(bytes.buffer).then(buffer => {
          const samples = buffer.getChannelData(0);
          const width = Math.max(1, Math.ceil(samples.length / bars.length));
          const peaks = bars.map((_, i) => {
            let peak = 0;
            const end = Math.min(samples.length, (i + 1) * width);
            for (let j = i * width; j < end; j += 8) peak = Math.max(peak, Math.abs(samples[j]));
            return Math.sqrt(peak);
          });
          waveCache.set(key, peaks);
          applyWaveHeights(bars, peaks);
        }).catch(() => {});
      }
      await audio.play();
    } catch (e) {
      if (playing?.audio === audio) {
        stopVoice();
        setStatus("chat-status", "Couldn’t play note. " + e.message, "err");
      }
    } finally {
      button.disabled = false;
    }
  }

  return bar;
}

async function recordInline(target) {
  if (recording || media.dialog.open) return;
  stopVoice();
  const form = chatElement("send");
  const dock = form.closest(".composer-dock") || form;
  const row = document.createElement("div");
  row.className = "recording";
  row.dataset.testid = "voice-recorder";

  const recDot = document.createElement("span");
  recDot.className = "rec-dot";
  const time = document.createElement("time");
  time.textContent = "0:00";
  const wave = document.createElement("canvas");
  wave.width = 360;
  wave.height = 44;

  const cancel = fileButton("Cancel", () => session.cancel(), "quiet-btn");
  const send = fileButton("Send", () => finish(true), "btn-primary");
  send.disabled = true;

  row.append(cancel, recDot, time, wave, send);
  form.hidden = true;
  dock.append(row);

  let stream, context, frame, timer, recorder, start, duration, sending = false;
  const session = recording = { cancel: () => finish(false) };

  function finish(save) {
    if (recording !== session) return;
    recording = null;
    sending = save;
    duration = Math.max(1, Math.min(120000, Math.round(performance.now() - start)));
    cancelAnimationFrame(frame);
    clearTimeout(timer);
    if (recorder && recorder.state !== "inactive") recorder.stop();
    stream?.getTracks().forEach(t => t.stop());
    context?.close();
    row.remove();
    form.hidden = false;
  }

  const fail = error => {
    finish(false);
    setStatus("chat-status", "Couldn’t record. Check microphone access. " + error.message, "err");
  };

  try {
    stream = await media.capture(false);
    if (recording !== session) return stream.getTracks().forEach(t => t.stop());
    for (const [mimeType, format] of [
      ["audio/mp4;codecs=mp4a.40.2", "mp4"],
      ["audio/webm;codecs=opus", "webm"],
      ["audio/ogg;codecs=opus", "ogg"],
      ["audio/mp4", "mp4"],
      ["audio/webm", "webm"],
    ]) {
      if (!MediaRecorder.isTypeSupported(mimeType)) continue;
      try {
        recorder = new MediaRecorder(stream, { mimeType, audioBitsPerSecond: 48000 });
        recorder.start();
        recorder.noteFormat = format;
        break;
      } catch {
        recorder = null;
      }
    }
    if (!recorder) throw Error("No supported audio encoder.");
    const chunks = [];
    recorder.ondataavailable = e => chunks.push(e.data);
    recorder.onerror = e => fail(e.error);
    const generation = chatGeneration;
    recorder.onstop = async () => {
      if (recording === session) finish(false);
      if (!sending || generation !== chatGeneration) return;
      try {
        const blob = new Blob(chunks);
        if (!blob.size || blob.size > 1250000) throw Error("Try a shorter note.");
        const data = await new Promise((resolve, reject) => {
          const reader = new FileReader();
          reader.onload = () => resolve(reader.result.split(",")[1]);
          reader.onerror = reject;
          reader.readAsDataURL(blob);
        });
        if (generation !== chatGeneration) return;
        await chatRequest("voice_send", { target, note: { format: recorder.noteFormat, duration_ms: duration }, data });
        refreshChat();
      } catch (e) {
        setStatus("chat-status", "Note wasn’t sent. " + e.message, "err");
      }
    };

    context = new AudioContext();
    const analyser = context.createAnalyser();
    analyser.fftSize = 128;
    context.createMediaStreamSource(stream).connect(analyser);
    const values = new Uint8Array(64);
    const ctx = wave.getContext("2d");
    start = performance.now();

    function draw() {
      analyser.getByteFrequencyData(values);
      ctx.clearRect(0, 0, wave.width, wave.height);
      ctx.fillStyle = "#bd1e38";
      for (let i = 0; i < 45; i++) {
        const h = Math.max(4, Math.min(36, 4 + values[i] / 6));
        ctx.fillRect(i * 8, (wave.height - h) / 2, 4, h);
      }
      time.textContent = secondsText((performance.now() - start) / 1000);
      frame = requestAnimationFrame(draw);
    }
    draw();
    send.disabled = false;
    timer = setTimeout(() => {
      recorder.pause();
      stream.getTracks().forEach(t => { t.enabled = false; });
      cancelAnimationFrame(frame);
      time.textContent = "2:00";
    }, 120000);
  } catch (e) {
    fail(e);
  }
}

function showCallDetails(call) {
  const started = new Date(call.time * 1000).toLocaleString(undefined, { dateStyle: "medium", timeStyle: "short" });
  const status = call.answered ? "Answered" : call.declined ? "Declined" : call.outgoing ? "No answer" : "Missed";
  openConfirm({
    title: call.label || "Call details",
    message: [call.outgoing ? "Outgoing" : "Incoming", call.video ? "Video" : "Voice", status, started].join(" · "),
    confirmLabel: "Call back", danger: false,
    onConfirm: () => media.start(call.target, call.video, { label: call.label || "" }),
  });
}

function callCard(call, sidebar = false) {
  const button = fileButton("", () => {
    if (!sidebar) return showCallDetails(call);
    selectChat(call.target);
    activateTab("chat");
    showChat(chatSession);
    refreshChat();
  }, sidebar ? "call-row call-card" : "call-card");
  button.dataset.testid = sidebar ? "call-row" : "call-card";
  const ico = iconSvg(call.video ? "video" : "phone", 18);
  const info = document.createElement("span");
  const name = document.createElement("strong");
  const direction = call.declined ? "Declined" : call.outgoing ? "Outgoing" : call.answered ? "Incoming" : "Missed";
  const title = direction + (call.video ? " video call" : " voice call");
  name.textContent = sidebar ? call.label : title;
  const date = document.createElement("small");
  date.textContent = (sidebar ? title + " · " : "") + new Date(call.time * 1000).toLocaleString(undefined, {
    month: "short", day: "numeric", hour: "numeric", minute: "2-digit",
  });
  info.append(name, date);
  button.classList.toggle("missed", direction === "Missed");
  if (sidebar) {
    const avatar = document.createElement("div");
    avatar.className = "chat-avatar";
    decorateAvatar(avatar, chatSummary(call.target) ?? { id: call.target, label: call.label });
    button.append(avatar);
  } else if (ico) button.append(ico);
  button.append(info);
  if (sidebar && ico) button.append(ico);
  if (!sidebar) {
    button.title = "Call details";
    button.append(iconSvg("info", 16));
    return button;
  }
  const row = document.createElement("div");
  row.className = "call-entry";
  const details = fileButton("", () => showCallDetails(call), "action-icon");
  details.title = "Call details";
  details.setAttribute("aria-label", "Call details for " + call.label);
  details.append(iconSvg("info", 20));
  row.append(button, details);
  return row;
}

const scanner = chatElement("scanner");
function stopScanner() {
  scanner.srcObject?.getTracks().forEach(t => t.stop());
  scanner.srcObject = null;
  scanner.hidden = true;
}
chatElement("pair").addEventListener("close", stopScanner);
chatElement("scan").onclick = async () => {
  openAddContact();
  const status = chatElement("add").querySelector("[data-form-status]");
  status.textContent = "Point the camera at an invite QR code.";
  try {
    const stream = await navigator.mediaDevices.getUserMedia({ video: { facingMode: "environment", width: 640, height: 480 } });
    if (!chatElement("pair").open) return stream.getTracks().forEach(t => t.stop());
    scanner.hidden = false;
    scanner.srcObject = stream;
    await scanner.play();
    const canvas = document.createElement("canvas");
    canvas.width = 640;
    canvas.height = 480;
    const ctx = canvas.getContext("2d", { willReadFrequently: true });
    while (scanner.srcObject === stream) {
      ctx.drawImage(scanner, 0, 0, 640, 480);
      const frame = ctx.getImageData(0, 0, 640, 480).data;
      const body = new Uint8Array(640 * 480);
      for (let i = 0; i < body.length; i++) body[i] = frame[4 * i + 1];
      const link = await (await fetch("/api/chat/scan", { method: "POST", headers: { "X-Syzweft-Token": TOKEN }, body })).json();
      if (scanner.srcObject !== stream) return;
      if (typeof link === "string") {
        chatElement("invite").value = link;
        stopScanner();
        status.textContent = "Invite scanned. Choose Connect to continue.";
        break;
      }
      await new Promise(r => setTimeout(r, 280));
    }
  } catch {
    stopScanner();
    status.textContent = "Allow camera access or paste an invite link.";
  }
};

function formatRate(bps) {
  if (!Number.isFinite(bps) || bps <= 0) return "";
  if (bps < 1024) return `${Math.round(bps)} B/s`;
  if (bps < 1048576) return `${(bps / 1024).toFixed(1)} KB/s`;
  return `${(bps / 1048576).toFixed(1)} MB/s`;
}

function showTransfers(transfers = [], failed = []) {
  const bar = chatElement("transfers");
  const totalCount = transfers.length + failed.length;
  bar.hidden = totalCount === 0;
  bar.replaceChildren();
  if (!totalCount) return;

  for (const t of transfers) {
    const item = document.createElement("div");
    item.className = "transfer-item";
    item.dataset.testid = "transfer-item";

    const top = document.createElement("div");
    top.className = "transfer-top";
    const title = document.createElement("strong");
    const pct = t.total ? Math.min(100, Math.floor((100 * t.bytes) / t.total)) : 0;
    title.textContent = `${t.phase} ${t.name}`;
    const pctEl = document.createElement("span");
    pctEl.className = "transfer-pct";
    pctEl.textContent = `${pct}%`;
    top.append(title, pctEl);

    const meta = document.createElement("small");
    const parts = [`${fileSize(t.bytes)} / ${fileSize(t.total)}`];
    const rate = formatRate(t.bytes_per_sec);
    if (rate) parts.push(rate);
    if (Number.isFinite(t.eta_secs) && t.eta_secs > 0) parts.push(`${t.eta_secs}s left`);
    if (t.resumed_bytes > 0) parts.push(`Resumed from ${fileSize(t.resumed_bytes)}`);
    else if (t.resumable) parts.push("Resumable");
    meta.textContent = parts.join(" · ");

    const track = document.createElement("div");
    track.className = "transfer-progress";
    const fill = document.createElement("div");
    fill.className = "transfer-fill";
    fill.style.width = `${pct}%`;
    track.append(fill);

    const rowWrap = document.createElement("div");
    rowWrap.className = "transfer-main";
    rowWrap.append(top, meta, track);
    item.append(rowWrap);

    if (t.id) {
      const cancel = document.createElement("button");
      cancel.type = "button";
      cancel.className = "transfer-cancel";
      cancel.dataset.testid = "transfer-cancel";
      cancel.textContent = "Cancel";
      cancel.onclick = () => chatRequest("cancel_transfer", { id: t.id })
        .then(() => { setStatus("chat-status", "Transfer cancelled."); return refreshChat(); })
        .catch(e => setStatus("chat-status", e.message, "err"));
      item.append(cancel);
    }
    bar.append(item);
  }

  for (const f of failed) {
    const item = document.createElement("div");
    item.className = "transfer-item failed";
    item.dataset.testid = "transfer-item";
    item.dataset.failed = "true";

    const main = document.createElement("div");
    main.className = "transfer-main";
    const title = document.createElement("strong");
    title.textContent = `${f.name || "Transfer"} · ${f.resumable ? "Paused (resumable)" : "Failed"}`;
    const meta = document.createElement("small");
    meta.textContent = `${f.error || "Connection interrupted"} · ${fileSize(f.bytes || 0)} / ${fileSize(f.total || 0)}`;
    main.append(title, meta);
    item.append(main);

    const dismiss = document.createElement("button");
    dismiss.type = "button";
    dismiss.className = "transfer-cancel";
    dismiss.dataset.testid = "transfer-cancel";
    dismiss.textContent = "Dismiss";
    dismiss.onclick = () => chatRequest("cancel_transfer", { id: f.id })
      .then(() => refreshChat())
      .catch(() => {});
    item.append(dismiss);
    bar.append(item);
  }
}

function uploadDrop(peer, file, progressLabel) {
  return new Promise((resolve, reject) => {
    const xhr = new XMLHttpRequest();
    xhr.open("POST", "/api/chat/upload");
    xhr.setRequestHeader("X-Syzweft-Token", TOKEN);
    xhr.setRequestHeader("X-Chat-Target", peer);
    xhr.setRequestHeader("X-File-Name", btoa(String.fromCharCode(...new TextEncoder().encode(file.name))));
    xhr.upload.onprogress = e => {
      if (e.lengthComputable && progressLabel) {
        progressLabel.textContent = e.loaded < e.total
          ? `Reading ${Math.floor((e.loaded * 100) / e.total)}%` : "Encrypting…";
      }
    };
    xhr.responseType = "json";
    xhr.onload = () => xhr.status === 200 ? resolve(xhr.response) : reject(Error(xhr.response?.error || "Couldn’t upload this file."));
    xhr.onerror = () => reject(Error("Upload interrupted. Try again."));
    xhr.send(file);
  });
}

const threadDrop = chatElement("thread");
window.addEventListener("dragover", e => {
  if (!e.dataTransfer?.types?.includes("Files")) return;
  e.preventDefault();
  const allowed = selectedPeer && threadDrop.contains(e.target) && !chatElement("send").hidden;
  threadDrop.classList.toggle("drop-ready", Boolean(allowed));
  e.dataTransfer.dropEffect = allowed ? "copy" : "none";
});
threadDrop.addEventListener("dragleave", e => {
  if (!threadDrop.contains(e.relatedTarget)) threadDrop.classList.remove("drop-ready");
});
window.addEventListener("drop", e => {
  if (!e.dataTransfer?.types?.includes("Files")) return;
  e.preventDefault();
  threadDrop.classList.remove("drop-ready");
  if (!chatSession || !selectedPeer || !threadDrop.contains(e.target) || chatElement("send").hidden) return;
  const files = [...e.dataTransfer.files];
  if (!files.length) return;
  if (files.length > 1) {
    setStatus("chat-status", "Send one file at a time.", "warn");
    return;
  }
  chooseFile(selectedPeer, files[0]);
});

// The editor draws a scaled preview. Only Apply renders the output bitmap.
async function editPhoto(file, avatar = false, exportCopy = false) {
  const session = chatSession?.device_id;
  const bitmap = await createImageBitmap(file);
  if (!session || session !== chatSession?.device_id) { bitmap.close(); return null; }
  const dialog = document.createElement("dialog");
  dialog.className = "photo-editor";
  dialog.setAttribute("aria-label", avatar ? "Edit profile photo" : "Edit photo");
  dialog.innerHTML = `<header><strong></strong><button type="button" aria-label="Close editor"></button></header>
    <div class="crop-frame"><canvas></canvas></div>
    <small>Drag to reframe</small>
    <div class="crop-tools"><button>Rotate</button><button>Flip</button>
    <select aria-label="Crop ratio"><option value="0">Original</option><option value="1">Square</option><option value="1.333333">4:3</option><option value=".8">4:5</option><option value="1.777778">16:9</option></select></div>
    <label>Zoom<input type="range" min="1" max="5" step=".01" value="1"></label>
    <label>Light<input type="range" min=".4" max="1.6" step=".01" value="1"></label>
    <footer><button>Reset</button><button class="apply"></button></footer>`;
  const [close, rotate, flip, reset, apply] = dialog.querySelectorAll("button");
  const [zoom, light] = dialog.querySelectorAll("input");
  const ratio = dialog.querySelector("select"), canvas = dialog.querySelector("canvas");
  dialog.querySelector("strong").textContent = avatar ? "Profile photo" : "Edit photo";
  close.append(iconSvg("close", 18));
  if (avatar) { ratio.value = "1"; ratio.hidden = true; canvas.style.borderRadius = "50%"; }
  apply.textContent = exportCopy ? "Save copy" : "Apply";
  let angle = 0, flipped = false, x = 0, y = 0, result = null;
  function draw(out = canvas) {
    const w = angle % 2 ? bitmap.height : bitmap.width, h = angle % 2 ? bitmap.width : bitmap.height;
    const r = Number(ratio.value) || w / h;
    const cw = Math.min(w, h*r), ch = cw/r;
    const limit = out === canvas ? 860 : avatar ? 160 : 4096;
    const size = Math.min(limit/Math.max(cw,ch), avatar ? Infinity : 1);
    out.width = Math.max(1,Math.round(cw*size));
    out.height = Math.max(1,Math.round(ch*size));
    const scale = Math.max(out.width/w, out.height/h)*Number(zoom.value);
    const clamp = (v, span) => Math.max(-span, Math.min(span, v));
    x = clamp(x, Math.max(0,(w*scale/out.width-1)/2));
    y = clamp(y, Math.max(0,(h*scale/out.height-1)/2));
    const ctx = out.getContext("2d");
    ctx.translate(out.width*(.5+x),out.height*(.5+y));
    ctx.scale(flipped ? -scale : scale,scale);
    ctx.rotate(angle*Math.PI/2);
    ctx.filter = "brightness("+light.value+")";
    ctx.drawImage(bitmap,-bitmap.width/2,-bitmap.height/2);
  }
  canvas.onpointerdown = e => { canvas.setPointerCapture(e.pointerId); };
  canvas.onpointermove = e => {
    if (!canvas.hasPointerCapture(e.pointerId)) return;
    x += e.movementX/canvas.clientWidth; y += e.movementY/canvas.clientHeight; draw();
  };
  rotate.onclick = () => { angle=(angle+1)%4; x=y=0; draw(); };
  flip.onclick = () => { flipped=!flipped; x=-x; draw(); };
  reset.onclick = () => { angle=x=y=0; flipped=false; zoom.value=light.value="1"; ratio.value=avatar?"1":"0"; draw(); };
  zoom.oninput = light.oninput = ratio.onchange = () => draw();
  close.onclick = () => dialog.close();
  apply.onclick = () => { result=document.createElement("canvas"); draw(result); dialog.close(); };
  document.body.append(dialog);
  dialog.showModal();
  draw();
  await new Promise(resolve => dialog.onclose=resolve);
  bitmap.close();
  dialog.remove();
  if (!result || session !== chatSession?.device_id) return null;
  if (avatar) return result;
  const blob = await new Promise(resolve => result.toBlob(resolve,"image/jpeg",.94));
  if (!blob) throw new Error("Unable to save photo");
  return new File([blob],(file.name || "Photo").replace(/\.[^.]+$/,"")+"-edit.jpg",{type:blob.type});
}

const motionOK = matchMedia("(prefers-reduced-motion: no-preference)");
document.addEventListener("pointermove", e => {
  const button = e.target.closest(".viewer-action, #chat-attach, #chat-send");
  if (!button || !motionOK.matches || e.pointerType !== "mouse") return;
  const box = button.getBoundingClientRect();
  button.style.translate = ((e.clientX-box.left-box.width/2)*.12)+"px "+((e.clientY-box.top-box.height/2)*.12)+"px";
  button.onpointerleave = () => button.style.translate = "";
});

const documentExtensions = new Set("txt md markdown csv tsv log json jsonl yaml yml toml ini conf xml html htm css scss js mjs cjs jsx ts tsx vue svelte py rs go java kt kts swift c h cc cpp hpp cs php rb sh bash zsh sql dart lua r pl scala gradle diff patch tex env properties svg pdf".split(" "));
function attachReader(row, peer, message) {
  const file = message.attachment;
  const ext = file.name.split(".").pop().toLowerCase();
  if (!documentExtensions.has(ext) || !file.length || file.length > (ext === "pdf" ? 64 : 1)*1048576) return;
  const open = document.createElement("button");
  open.type = "button";
  open.className = "open-document";
  open.setAttribute("aria-label","Open "+file.name);
  open.append(...row.childNodes);
  row.append(open);
  open.onclick = e => {
    e.stopPropagation();
    if (!multiSelectMode) readDocument(peer,message,ext);
  };
}

// Markdown is a small, inert reading view. Links, HTML and code never run.
function markdownView(text) {
  const article = document.createElement("article");
  let fenced = false;
  for (const line of text.split(/\r?\n/)) {
    if (line.startsWith("```")) { fenced = !fenced; continue; }
    const heading = !fenced && line.match(/^(#{1,4})\s+/);
    const block = document.createElement(fenced ? "pre" : heading ? "h"+heading[1].length : "p");
    block.textContent = fenced ? line : line.replace(/^#{1,4}\s+/,"").replace(/^[-*] /,"• ");
    article.append(block);
  }
  return article;
}

async function readDocument(peer, message, ext) {
  stopVoice();
  const file = message.attachment;
  const dialog = document.createElement("dialog");
  dialog.className = "reader";
  dialog.setAttribute("aria-label",file.name);
  dialog.innerHTML = '<header><div><strong></strong><small></small></div></header><section>Opening…</section>';
  const bar = dialog.querySelector("header"), stage = dialog.querySelector("section");
  bar.querySelector("strong").textContent = file.name;
  bar.querySelector("small").textContent = ext.toUpperCase()+" · "+fileSize(file.length);
  const control = (symbol,label,run) => {
    const b = document.createElement("button");
    b.title = label; b.setAttribute("aria-label",label);
    b.className = "viewer-action"; b.append(iconSvg(symbol,19)); b.onclick = run;
    bar.append(b);
    return b;
  };
  const close = control("close","Close document",()=>dialog.close());
  const controller = new AbortController();
  let url;
  dialog.onclose = () => {
    controller.abort();
    if (url) URL.revokeObjectURL(url);
    dialog.remove();
  };
  document.body.append(dialog);
  dialog.showModal();
  try {
    const ticket = await api("/api/chat/media", {target:peer,id:message.id,author:message.author,
      outgoing:message.outgoing,document:true,local_only:Boolean(message.outgoing || message.local_payload)});
    if (!dialog.open) return;
    const response = await fetch(ticket.url,{signal:controller.signal});
    if (!response.ok) throw Error();
    const bytes = await response.arrayBuffer();
    if (!dialog.open || bytes.byteLength !== file.length) throw Error();
    if (ext === "pdf" || ext === "svg") {
      if (ext === "pdf" && !new TextDecoder().decode(bytes.slice(0,1024)).includes("%PDF-")) throw Error();
      url = URL.createObjectURL(new Blob([bytes],{type:ext==="pdf"?"application/pdf":"image/svg+xml"}));
      const view = document.createElement(ext==="pdf"?"iframe":"img");
      view.title = file.name;
      view.onerror = () => stage.textContent = "Preview unavailable. Save to open in another app.";
      view.src = url;
      if (ext==="svg") view.onclick = () => view.classList.toggle("actual");
      stage.replaceChildren(view);
    } else {
      const text = new TextDecoder("utf-8",{fatal:true}).decode(bytes);
      if (text.includes("\0")) throw Error();
      const source = document.createElement("pre");
      source.textContent = text;
      stage.replaceChildren(source);
      if ((ext==="md" || ext==="markdown") && text.split("\n",5001).length<=5000) {
        const article = markdownView(text);
        stage.replaceChildren(article);
        control("file","Toggle source",()=>stage.replaceChildren(stage.contains(source)?article:source));
      }
      control("copy","Copy text",async e=>{
        const button=e.currentTarget;
        try {
          await navigator.clipboard.writeText(text);
          button.replaceChildren(iconSvg("check",19));
          setTimeout(()=>button.replaceChildren(iconSvg("copy",19)),1300);
        } catch { button.title="Select text to copy"; }
      });
    }
    control("download","Save "+file.name,()=>{
      const link=document.createElement("a");
      link.href=ticket.url; link.download=file.name; link.click();
    });
    bar.append(close);
  } catch { stage.textContent="Couldn’t preview this document. Check the sender is reachable for the first download, or save it to open externally."; }
}
