// Desktop-only controls. Nothing in this module runs in the Android call WebView.
const secondsText = n => Math.floor(n / 60) + ":" + String(Math.floor(n % 60)).padStart(2, "0");
const previewUrls = new Map();
const viewer = document.createElement("dialog");
viewer.className = "lightbox";
document.body.append(viewer);
viewer.onclose = () => {
  viewer.querySelector("video")?.pause();
  viewer.replaceChildren();
};
function category(file) {
  if (/\.(png|jpe?g|gif|webp)$/i.test(file.name)) return "Photos";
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
  stage.append(content);
  const name = document.createElement("strong");
  name.textContent = file.name;
  const download = document.createElement("a");
  download.href = url;
  download.download = file.name;
  download.textContent = "Download";
  const controls = document.createElement("header");
  controls.append(name);
  if (!video) {
    const zoom = fileButton("Zoom", () => content.classList.toggle("zoom"), "quiet-btn");
    content.onclick = zoom.onclick;
    controls.append(zoom);
  }
  controls.append(download, fileButton("Close", () => viewer.close(), "quiet-btn"));
  viewer.replaceChildren(controls, stage);
  viewer.showModal();
}
const nearMedia = new IntersectionObserver(entries => {
  for (const {target, isIntersecting} of entries) if (isIntersecting) {
    nearMedia.unobserve(target);
    target.loadPreview();
  }
}, {rootMargin:"150px"});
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
        previewUrls.set(key, api("/api/chat/media", {target:peer, author:m.author, id:m.id,
          outgoing:m.outgoing, allow_large:file.length > 16777216}));
      }
      const {url} = await previewUrls.get(key);
      if (!card.isConnected) return;
      const el = document.createElement(isVideo ? "video" : "img");
      el.alt = file.name;
      el.onerror = () => {
        previewUrls.delete(key);
        card.textContent = "Preview unavailable · Retry";
        card.onclick = load;
        const save = document.createElement("a");
        save.href = url;
        save.download = file.name;
        save.textContent = "Download " + file.name;
        card.after(save);
      };
      card.replaceChildren(el);
      if (isVideo) {
        el.muted = el.playsInline = true;
        el.preload = "metadata";
        const badge = document.createElement("span");
        badge.textContent = "▶";
        card.append(badge);
        el.onloadedmetadata = () => {
          if (Number.isFinite(el.duration)) {
            badge.textContent = "▶  " + secondsText(Math.ceil(el.duration));
            el.currentTime = Math.min(.2, el.duration / 2);
          }
        };
      }
      el.src = url;
      card.onclick = () => viewMedia(url, file);
    } catch (e) {
      previewUrls.delete(key);
      card.textContent = "Tap to retry · " + e.message;
      card.onclick = load;
    } finally { card.disabled = false; }
  };
  card.textContent = "Tap to load " + fileSize(file.length) + (isVideo ? " video" : " photo");
  card.onclick = load;
  card.loadPreview = load;
  if (file.length <= 16777216 || previewUrls.has(key)) nearMedia.observe(card);
  return card;
}

let recording, playing;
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
function voiceBar(peer, m) {
  const key = [peer,m.author,m.id,m.outgoing].join("/");
  if (playing?.key === key) return playing.bar;
  const bar = document.createElement("div");
  bar.className = "voice-bar";
  const button = fileButton("▶", play, "voice-play");
  button.setAttribute("aria-label","Play voice note");
  const track = document.createElement("div");
  track.className = "wave";
  const time = document.createElement("time");
  time.textContent = secondsText(Math.ceil(m.attachment.voice.duration_ms/1000));
  const audio = new Audio();
  const bars = Array.from({length:36}, () => track.appendChild(document.createElement("i")));
  bar.append(button, track, time);
  audio.onplay = () => {button.textContent = "Ⅱ"; button.setAttribute("aria-label","Pause voice note");};
  audio.onpause = () => {button.textContent = "▶"; button.setAttribute("aria-label","Play voice note");};
  audio.ontimeupdate = () => {
    const duration = Number.isFinite(audio.duration) ? audio.duration : m.attachment.voice.duration_ms/1000;
    bars.forEach((b,i) => b.classList.toggle("heard", !audio.ended && i < audio.currentTime / duration * bars.length));
    time.textContent = secondsText(audio.ended ? Math.ceil(duration) : audio.currentTime);
  };
  track.onclick = e => {
    if (Number.isFinite(audio.duration)) audio.currentTime = audio.duration * (e.clientX-track.getBoundingClientRect().left)/track.clientWidth;
  };
  async function play() {
    if (!audio.paused) return audio.pause();
    button.disabled = true;
    try {
      if (playing?.audio !== audio) {
        stopVoice();
        playing = {key,bar,audio};
        const {mime,data} = await chatRequest("voice_play",{target:peer,author:m.author,id:m.id,outgoing:m.outgoing});
        if (playing?.audio !== audio) return;
        audio.src = "data:" + mime + ";base64," + data;
        const bytes = Uint8Array.from(atob(data), c => c.charCodeAt(0));
        new OfflineAudioContext(1,1,16000).decodeAudioData(bytes.buffer).then(buffer => {
          const samples = buffer.getChannelData(0);
          const width = Math.ceil(samples.length/bars.length);
          bars.forEach((b,i) => {
            let peak = 0;
            for (let j=i*width;j<Math.min(samples.length,(i+1)*width);j+=8) peak = Math.max(peak, Math.abs(samples[j]));
            b.style.height = 4 + 25*Math.sqrt(peak) + "px";
          });
        }).catch(() => {});
      }
      await audio.play();
    } catch (e) {
      if (playing?.audio === audio) {stopVoice();setStatus("chat-status","Couldn’t play note. " + e.message,"err");}
    } finally {button.disabled = false;}
  }
  return bar;
}

async function recordInline(target) {
  if (recording || media.dialog.open) return;
  stopVoice();
  const form = chatElement("send");
  const row = document.createElement("div");
  row.className = "recording";
  const time = document.createElement("time");
  time.textContent = "0:00";
  const wave = document.createElement("canvas");
  wave.width = 360;
  wave.height = 60;
  const cancel = fileButton("Cancel", () => session.cancel(), "quiet-btn");
  const send = fileButton("Send", () => finish(true), "btn-primary");
  send.disabled = true;
  row.append(cancel,time,wave,send);
  form.append(row);
  let stream, context, frame, timer, recorder, start, duration, sending = false;
  const session = recording = { cancel: () => finish(false) };
  function finish(save) {
    if (recording !== session) return;
    recording = null;
    sending = save;
    duration = Math.max(1,Math.min(120000,Math.round(performance.now()-start)));
    cancelAnimationFrame(frame);
    clearTimeout(timer);
    if (recorder && recorder.state !== "inactive") recorder.stop();
    stream?.getTracks().forEach(t => t.stop());
    context?.close();
    row.remove();
  }
  const fail = error => {
    finish(false);
    setStatus("chat-status", "Couldn’t record. Check microphone access. " + error.message,"err");
  };
  try {
    stream = await media.capture(false);
    if (recording !== session) return stream.getTracks().forEach(t => t.stop());
    for (const [mimeType, format] of [["audio/mp4;codecs=mp4a.40.2","mp4"],["audio/webm;codecs=opus","webm"],["audio/ogg;codecs=opus","ogg"],["audio/mp4","mp4"],["audio/webm","webm"]]) {
      if (!MediaRecorder.isTypeSupported(mimeType)) continue;
      try {
        recorder = new MediaRecorder(stream,{mimeType,audioBitsPerSecond:48000});
        recorder.start();
        recorder.noteFormat = format;
        break;
      } catch { recorder = null; }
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
        const data = await new Promise((resolve,reject) => {
          const reader = new FileReader();
          reader.onload = () => resolve(reader.result.split(",")[1]);
          reader.onerror = reject;
          reader.readAsDataURL(blob);
        });
        if (generation !== chatGeneration) return;
        await chatRequest("voice_send", {target,note:{format:recorder.noteFormat,duration_ms:duration},data});
        refreshChat();
      } catch(e) {setStatus("chat-status","Note wasn’t sent. " + e.message,"err");}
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
      ctx.clearRect(0,0,360,60);
      ctx.fillStyle = getComputedStyle(form).getPropertyValue("--accent");
      for (let i=0;i<45;i++) {
        const h = 4 + values[i]/5;
        ctx.fillRect(i*8,30-h/2,5,h);
      }
      time.textContent = secondsText((performance.now()-start)/1000);
      frame = requestAnimationFrame(draw);
    }
    draw();
    send.disabled = false;
    timer = setTimeout(() => {
      recorder.pause();
      stream.getTracks().forEach(t => t.enabled = false);
      cancelAnimationFrame(frame);
      time.textContent = "2:00";
    },120000);
  } catch (e) {fail(e);}
}

function callCard(call, sidebar = false) {
  const button = fileButton("", () => {
    if (sidebar) { selectChat(call.target); showChat(chatSession); refreshChat(); }
    else media.start(call.target, call.video);
  }, "call-card");
  const icon = chatElement(call.video ? "video-call" : "voice-call").firstElementChild.cloneNode(true);
  const info = document.createElement("span");
  const name = document.createElement("strong");
  const direction = call.declined ? "Declined" : call.outgoing ? "Outgoing" : call.answered ? "Incoming" : "Missed";
  const title = direction + (call.video ? " video call" : " voice call");
  name.textContent = sidebar ? call.label : title;
  const date = document.createElement("small");
  date.textContent = (sidebar ? title + " · " : "") + new Date(call.time*1000).toLocaleString(undefined,{month:"short",day:"numeric",hour:"numeric",minute:"2-digit"});
  info.append(name, date);
  button.classList.toggle("missed",direction === "Missed");
  button.append(icon,info);
  if (!sidebar) button.title = "Call back";
  return button;
}

const scanner = chatElement("scanner");
function stopScanner() {
  scanner.srcObject?.getTracks().forEach(t => t.stop());
  scanner.srcObject = null;
  scanner.hidden = true;
}
chatElement("pair").addEventListener("close",stopScanner);
chatElement("scan").onclick = async () => {
  openAddContact();
  const status = chatElement("add").querySelector("[data-form-status]");
  status.textContent = "Point the camera at an invite QR code.";
  try {
    const stream = await navigator.mediaDevices.getUserMedia({video:{facingMode:"environment",width:640,height:480}});
    if (!chatElement("pair").open) return stream.getTracks().forEach(t => t.stop());
    scanner.hidden = false;
    scanner.srcObject = stream;
    await scanner.play();
    const canvas = document.createElement("canvas");
    canvas.width = 640;
    canvas.height = 480;
    const ctx = canvas.getContext("2d",{willReadFrequently:true});
    while (scanner.srcObject === stream) {
      ctx.drawImage(scanner,0,0,640,480);
      const frame = ctx.getImageData(0,0,640,480).data;
      const body = new Uint8Array(640*480);
      for (let i=0;i<body.length;i++) body[i] = frame[4*i+1];
      const link = await (await fetch("/api/chat/scan",{method:"POST",headers:{"X-Syzweft-Token":TOKEN},body})).json();
      if (scanner.srcObject !== stream) return;
      if (typeof link === "string") {
        chatElement("invite").value = link;
        stopScanner();
        status.textContent = "Invite scanned. Choose Connect to continue.";
        break;
      }
      await new Promise(r => setTimeout(r,280));
    }
  } catch { stopScanner(); status.textContent = "Allow camera access or paste an invite link."; }
};

function transferSummary(transfers) {
  return transfers.map(({phase,name,total,bytes}) => {
    const pct = total ? Math.floor(100*bytes/total) : 0;
    return phase + " " + name + " · " + pct + "% · " + fileSize(bytes) + " / " + fileSize(total);
  }).join("\n");
}
function showTransfers(transfers = []) {
  const bar = chatElement("transfers");
  bar.hidden = !transfers.length;
  bar.replaceChildren();
  if (transfers.length) {
    const summary = document.createElement("span");
    summary.className = "transfers-text";
    summary.textContent = transferSummary(transfers);
    bar.append(summary);
    const active = transfers.find(t => t.id);
    if (active) {
      const cancel = document.createElement("button");
      cancel.type = "button";
      cancel.className = "transfer-cancel";
      cancel.textContent = "Cancel";
      cancel.onclick = () => chatRequest("cancel_transfer", { id: active.id })
        .then(() => { setStatus("chat-status", "Transfer cancelled."); return refreshChat(); })
        .catch(e => setStatus("chat-status", e.message, "err"));
      bar.append(cancel);
    }
  }
  if (review.open && confirmSend.disabled) {
    const staging = transfers.find(t => t.phase === "Encrypting" && t.name === chatElement("filename").textContent);
    if (staging) chatElement("filesize").textContent = transferSummary([staging]);
  }
}

function uploadDrop(peer, file) {
  return new Promise((resolve,reject) => {
    const xhr = new XMLHttpRequest();
    xhr.open("POST","/api/chat/upload");
    xhr.setRequestHeader("X-Syzweft-Token",TOKEN);
    xhr.setRequestHeader("X-Chat-Target",peer);
    xhr.setRequestHeader("X-File-Name",btoa(String.fromCharCode(...new TextEncoder().encode(file.name))));
    xhr.upload.onprogress = e => {
      if (e.lengthComputable) confirmSend.textContent = e.loaded < e.total ?
        "Reading " + Math.floor(e.loaded*100/e.total) + "%" : "Encrypting…";
    };
    xhr.responseType = "json";
    xhr.onload = () => xhr.status === 200 ? resolve(xhr.response) : reject(Error(xhr.response?.error || "Couldn’t upload this file."));
    xhr.onerror = () => reject(Error("Upload interrupted. Try again."));
    xhr.send(file);
  });
}

const threadDrop = chatElement("thread");
window.addEventListener("dragover", e => {
  if (!e.dataTransfer.types.includes("Files")) return;
  e.preventDefault();
  const allowed = selectedPeer && threadDrop.contains(e.target) && !chatElement("send").hidden;
  threadDrop.classList.toggle("drop-ready",Boolean(allowed));
  e.dataTransfer.dropEffect = allowed ? "copy" : "none";
});
threadDrop.addEventListener("dragleave",e => {
  if (!threadDrop.contains(e.relatedTarget)) threadDrop.classList.remove("drop-ready");
});
window.addEventListener("drop", e => {
  if (!e.dataTransfer.types.includes("Files")) return;
  e.preventDefault();
  threadDrop.classList.remove("drop-ready");
  if (!chatSession || !selectedPeer || !threadDrop.contains(e.target) || chatElement("send").hidden) return;
  if (e.dataTransfer.files.length !== 1) return setStatus("chat-status","Drop one file at a time.","err");
  chooseFile(selectedPeer,e.dataTransfer.files[0]);
});
