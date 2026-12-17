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

  const name = document.createElement("strong");
  name.textContent = file.name;

  const download = document.createElement("a");
  download.href = url;
  download.download = file.name;
  download.className = "quiet-btn";
  const dlIco = iconSvg("download", 15);
  const dlLbl = document.createElement("span");
  dlLbl.textContent = "Download";
  if (dlIco) download.append(dlIco);
  download.append(dlLbl);

  const closeBtn = document.createElement("button");
  closeBtn.type = "button";
  closeBtn.className = "quiet-btn";
  closeBtn.setAttribute("aria-label", "Close");
  const clIco = iconSvg("close", 16);
  if (clIco) closeBtn.append(clIco);
  else closeBtn.textContent = "Close";
  closeBtn.onclick = () => viewer.close();

  const controls = document.createElement("header");
  controls.append(name);
  if (!video) {
    const zoom = document.createElement("button");
    zoom.type = "button";
    zoom.className = "quiet-btn";
    const zIco = iconSvg("zoom", 15);
    const zLbl = document.createElement("span");
    zLbl.textContent = "Zoom";
    if (zIco) zoom.append(zIco);
    zoom.append(zLbl);
    zoom.onclick = () => content.classList.toggle("zoom");
    content.onclick = zoom.onclick;
    controls.append(zoom);
  }
  controls.append(download, closeBtn);
  viewer.replaceChildren(controls, stage);
  viewer.showModal();
}

const nearMedia = new IntersectionObserver(entries => {
  for (const { target, isIntersecting } of entries) if (isIntersecting) {
    nearMedia.unobserve(target);
    target.loadPreview?.();
  }
}, { rootMargin: "150px" });

function previewCard(peer, m) {
  const file = m.attachment;
  const isVideo = category(file) === "Videos";
  const key = [peer, m.author, m.id, m.outgoing].join("/");
  const card = document.createElement("button");
  card.type = "button";
  card.className = "preview-card";
  card.setAttribute("aria-label", "Open " + file.name);

  const load = async () => {
    nearMedia.unobserve(card);
    card.disabled = true;
    card.textContent = "Loading " + fileSize(file.length) + "…";
    try {
      if (!previewUrls.has(key)) {
        if (previewUrls.size >= 48) previewUrls.delete(previewUrls.keys().next().value);
        previewUrls.set(key, api("/api/chat/media", {
          target: peer,
          author: m.author,
          id: m.id,
          outgoing: m.outgoing,
          allow_large: file.length > 16777216,
        }));
      }
      const { url } = await previewUrls.get(key);
      if (!card.isConnected) return;
      const el = document.createElement(isVideo ? "video" : "img");
      el.alt = file.name;
      el.onerror = () => {
        previewUrls.delete(key);
        card.disabled = false;
        card.textContent = "Preview unavailable · Retry";
        card.onclick = load;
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
        el.src = url;
        card.onclick = () => viewMedia(url, file);
      } else {
        el.onload = () => {
          card.disabled = false;
          if (!card.isConnected) return;
          card.replaceChildren(el);
          card.onclick = () => viewMedia(url, file);
        };
        el.src = url;
      }
    } catch (e) {
      previewUrls.delete(key);
      card.textContent = "Tap to retry · " + e.message;
      card.onclick = load;
    } finally {
      card.disabled = false;
    }
  };
  card.textContent = "Tap to load " + fileSize(file.length) + (isVideo ? " video" : " photo");
  card.onclick = load;
  card.loadPreview = load;
  if (file.length <= 16777216 || previewUrls.has(key)) nearMedia.observe(card);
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

function callCard(call, sidebar = false) {
  const button = fileButton("", () => {
    if (sidebar) {
      selectChat(call.target);
      if (!document.getElementById("view-chat").classList.contains("active")) activateTab("chat");
      else {
        showChat(chatSession);
        refreshChat();
      }
    } else {
      media.start(call.target, call.video, { label: call.label || "" });
    }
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
  if (ico) button.append(ico);
  button.append(info);
  if (!sidebar) button.title = "Call back";
  return button;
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
