(() => {
  "use strict";

  class SyzweftMedia {
    constructor(request, onClose = () => {}) {
      this.request = request;
      this.onClose = onClose;
      this.polling = false;
      this.generation = 0;
      this.peers = new Map();
      this.dialog = document.createElement("dialog");
      this.dialog.className = "media-panel";
      this.dialog.setAttribute("aria-label", "Call");
      this.dialog.dataset.testid = "call-panel";
      this.dialog.innerHTML = `
        <div class="media-badge"><svg viewBox="0 0 24 24" aria-hidden="true"><rect x="5" y="11" width="14" height="10" rx="2"/><path d="M8 11V7a4 4 0 0 1 8 0v4"/></svg><span>End-to-end encrypted</span></div>
        <div data-ui="orb" class="media-orb" aria-hidden="true"></div>
        <h2 data-ui="title"></h2>
        <p data-ui="status" role="status"></p>
        <div data-ui="streams" class="media-streams"></div>
        <time data-ui="timer"></time>
        <details data-ui="details" hidden><summary>Call details</summary><p data-ui="summary"></p></details>
        <div class="media-actions">
          <button type="button" data-ui="primary"></button>
          <button type="button" data-ui="mute" hidden>Mute</button>
          <button type="button" data-ui="camera" hidden>Camera off</button>
          <button type="button" data-ui="speaker" hidden>Speaker</button>
          <button type="button" data-ui="flip" hidden>Flip</button>
          <button type="button" id="szw_call_hangup" data-ui="close">Close</button>
        </div>
`;
      this.ui = Object.fromEntries([...this.dialog.querySelectorAll("[data-ui]")].map(el => [el.dataset.ui, el]));
      document.body.append(this.dialog);
      // Keep the visible action and accessibility name in sync with call state.
      const glyphs = {
        Accept: "M21.5 16.6v3a2 2 0 0 1-2.18 2 19.8 19.8 0 0 1-8.63-3.07 19.5 19.5 0 0 1-6-6 19.8 19.8 0 0 1-3.07-8.67A2 2 0 0 1 3.79 1.7h3a2 2 0 0 1 2 1.72c.13.96.36 1.9.7 2.81a2 2 0 0 1-.45 2.11L7.77 9.61a16 16 0 0 0 6 6l1.27-1.27a2 2 0 0 1 2.11-.45c.91.34 1.85.57 2.81.7a2 2 0 0 1 1.54 2.01z",
        Decline: "M12 10.2c3.7 0 7.1 1.2 9.7 3.2.8.6 1 1.7.6 2.6l-.9 1.9c-.4.9-1.5 1.3-2.4.8l-2.7-1.4c-.7-.4-1.1-1.1-1.1-1.9v-1.1c-1-.2-2.1-.3-3.2-.3s-2.2.1-3.2.3v1.1c0 .8-.4 1.5-1.1 1.9l-2.7 1.4c-.9.5-2 .1-2.4-.8l-.9-1.9c-.4-.9-.2-2 .6-2.6 2.6-2 6-3.2 9.7-3.2z",
        Close: "M6.5 6.5L17.5 17.5M17.5 6.5L6.5 17.5",
        mute: "M12 3a3 3 0 0 0-3 3v5a3 3 0 0 0 6 0V6a3 3 0 0 0-3-3zM5 11a7 7 0 0 0 14 0M12 18v3M8 21h8",
        camera: "M3 7a2 2 0 0 1 2-2h9a2 2 0 0 1 2 2v10a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V7zm13 3l5-3v10l-5-3z",
        speaker: "M3 9h4l5-4v14l-5-4H3V9zm12.5 0.5a4.5 4.5 0 0 1 0 5M18 6.5a8.5 8.5 0 0 1 0 11",
        flip: "M17 2l4 4-4 4M3 11v-1a4 4 0 0 1 4-4h14M7 22l-4-4 4-4M21 13v1a4 4 0 0 1-4 4H3"
      };
      const decorate = button => {
        if (button.querySelector(".media-ico")) return;
        const name = button.textContent.trim();
        if (!name) return;
        const kind = name === "Hang up" ? "Decline" : name;
        const path = glyphs[kind] || glyphs[button.dataset.ui];
        if (!path) return;
        const off = name === "Unmute mic" || name === "Unmute" || name === "Turn camera on" || name === "Camera on";
        button.dataset.state = kind;
        button.setAttribute("aria-label", name);
        button.title = name;
        if (["mute", "camera", "speaker"].includes(button.dataset.ui)) {
          button.setAttribute("aria-pressed", String(off || name === "Earpiece"));
        }
        button.classList.toggle("toggled", off || name === "Earpiece");
        const ico = document.createElement("span");
        ico.className = "media-ico";
        ico.setAttribute("aria-hidden", "true");
        const svg = document.createElementNS("http://www.w3.org/2000/svg", "svg");
        svg.setAttribute("viewBox", "0 0 24 24");
        const shape = document.createElementNS(svg.namespaceURI, "path");
        shape.setAttribute("d", path + (off ? " M3 3L21 21" : ""));
        svg.append(shape);
        ico.append(svg);
        const lbl = document.createElement("span");
        lbl.className = "media-lbl";
        lbl.textContent = name;
        button.replaceChildren(ico, lbl);
      };
      for (const btn of this.dialog.querySelectorAll(".media-actions button")) {
        decorate(btn);
        new MutationObserver(() => decorate(btn)).observe(btn, { childList: true });
      }
      this.ui.close.onclick = () => this.close();
      this.dialog.oncancel = event => { event.preventDefault(); this.close(); };
      this.ui.mute.onclick = () => this.toggle("audio");
      this.ui.flip.onclick = () => this.flip();
      this.ui.speaker.onclick = async () => {
        try {
          if (window.SyzweftMediaBridge) {
            if (!SyzweftMediaBridge.speaker(!this.loud)) throw Error("Output unavailable. Check connected headphones.");
            this.loud = !this.loud;
            this.ui.speaker.textContent = this.loud ? "Earpiece" : "Speaker";
          } else {
            const output = await navigator.mediaDevices.selectAudioOutput();
            this.outputId = output.deviceId;
            for (const el of this.ui.streams.querySelectorAll("audio,video")) await el.setSinkId(this.outputId);
          }
        } catch(e) { this.status(e.message); }
      };
      this.ui.camera.onclick = () => this.toggle("video");
    }

    setOrb(kind, live = false, recording = false, label = "", avatar = "") {
      const icons = {
        call: '<svg viewBox="0 0 24 24"><path d="m7 3 3 4-2 2a14 14 0 0 0 7 7l2-2 4 3v2a2 2 0 0 1-2 2A18 18 0 0 1 3 5a2 2 0 0 1 2-2Z"/></svg>',
        video: '<svg viewBox="0 0 24 24"><rect x="3" y="6" width="12" height="12" rx="2"/><path d="m15 10 6-3v10l-6-3"/></svg>',
        record: '<svg viewBox="0 0 24 24"><rect x="9" y="3" width="6" height="12" rx="3"/><path d="M5 11a7 7 0 0 0 14 0m-7 7v3"/></svg>',
        play: '<svg viewBox="0 0 24 24"><polygon points="7 4 20 12 7 20 7 4"/></svg>',
      };
      const badge = kind === "call" || kind === "video"
        ? `<span class="media-orb-badge">${icons[kind]}</span>` : "";
      if (avatar && typeof avatar === "string" && avatar.startsWith("data:image/")) {
        const img = document.createElement("img");
        img.className = "media-avatar-img";
        img.alt = "";
        img.src = avatar;
        this.ui.orb.replaceChildren(img);
        if (badge) this.ui.orb.insertAdjacentHTML("beforeend", badge);
      } else if (label && typeof label === "string" && label.trim()) {
        this.ui.orb.innerHTML = '<svg viewBox="0 0 24 24"><circle cx="12" cy="8" r="4"/><path d="M4 21c0-9 16-9 16 0"/></svg>';
        if (badge) this.ui.orb.insertAdjacentHTML("beforeend", badge);
      } else {
        this.ui.orb.innerHTML = icons[kind] || icons.call;
      }
      this.ui.orb.dataset.live = String(Boolean(live));
      this.ui.orb.dataset.recording = String(Boolean(recording));
    }

    status(text) { this.ui.status.textContent = text; }

    open(mode, title, iconKind = mode) {
      if (this.dialog.open) return false;
      this.mode = mode;
      this.generation += 1;
      this.setOrb(iconKind, false, false);
      this.ui.title.textContent = title;
      this.ui.details.hidden = true;
      this.ui.details.open = false;
      this.ui.summary.textContent = "";
      this.dialog.classList.remove("camera-paused", "rear-camera", "pin-left");
      this.ui.status.textContent = "";
      this.ui.timer.textContent = "";
      this.ui.speaker.hidden = this.ui.flip.hidden = true;
      this.ui.primary.hidden = true;
      this.ui.primary.disabled = false;
      this.ui.mute.hidden = true;
      this.ui.camera.hidden = true;
      this.ui.close.textContent = "Close";
      this.dialog.showModal();
      return true;
    }

    button(label, work) {
      const button = this.ui.primary;
      button.hidden = false;
      button.disabled = false;
      button.textContent = label;
      button.onclick = async () => {
        if (button.disabled) return;
        button.disabled = true;
        try { await work(); }
        catch (error) { if (this.dialog.open) this.status(error.message); }
        finally { button.disabled = false; }
      };
    }

    async capture(video) {
      if (!navigator.mediaDevices?.getUserMedia) throw new Error("Microphone access is unavailable in this view.");
      return navigator.mediaDevices.getUserMedia({
        audio: { echoCancellation: true, noiseSuppression: true },
        video: video && !this.receiveOnlyVideo ? { width: { ideal: 640 }, height: { ideal: 480 }, facingMode: "user" } : false,
      });
    }

    async start(target, video, preset = null) {
      const initialTitle = preset?.label || (video ? "Video call" : "Voice call");
      if (!this.open("call", initialTitle, video ? "video" : "call")) return;
      if (preset?.label || preset?.avatar) {
        this.setOrb(video ? "video" : "call", true, false, preset.label || "", preset.avatar || "");
      }
      this.status("Opening microphone…");
      const generation = this.generation;
      try {
        const room = await this.request({ action: "call_room", target });
        if (!this.dialog.open || this.generation !== generation) return;
        const id = crypto.randomUUID().replaceAll("-", "");
        await this.activate(room, id, video);
        if (this.active?.id !== id) return;
        this.status("Calling…" + this.routeHint);
        const results = await this.broadcast({ kind: "invite", video });
        if (this.active?.id === id && results.every(result => result.status === "rejected")) {
          this.stopCall();
          this.ui.close.textContent = "Close";
          this.status("Couldn’t reach them. Check both connections and try again.");
        }
      } catch (error) {
        if (this.generation === generation) this.status("Check microphone and camera access. " + error.message);
      }
    }

    async flip() {
      const active = this.active;
      const old = this.stream?.getVideoTracks()[0];
      if (!old) return;
      this.ui.flip.disabled = true;
      let track;
      try {
        const facingMode = old.getSettings().facingMode === "environment" ? "user" : "environment";
        const source = await navigator.mediaDevices.getUserMedia({video:{facingMode:{exact:facingMode}}});
        track = source.getVideoTracks()[0];
        if (active !== this.active) return track.stop();
        track.enabled = old.enabled;
        for (const {pc} of this.peers.values()) {
          await pc.getSenders().find(s => s.track?.kind === "video")?.replaceTrack(track);
        }
        this.dialog.classList.toggle("rear-camera", facingMode === "environment");
        this.stream.removeTrack(old);
        this.stream.addTrack(track);
        old.stop();
      } catch { track?.stop(); this.status("Can’t switch cameras on this device."); }
      finally { this.ui.flip.disabled = false; }
    }

    async incoming(event) {
      if (this.dialog.open || !this.open("call", event.signal.video ? "Incoming video call" : "Incoming voice call", event.signal.video ? "video" : "call")) return;
      this.setOrb(event.signal.video ? "video" : "call", true, false, event.label || "", event.avatar || "");
      this.ringing = event;
      this.ui.orb.classList.add("is-ringing");
      this.ui.title.textContent = event.label;
      this.status(event.signal.video ? "Incoming video call" : "Incoming voice call");
      this.ui.close.textContent = "Decline";
      this.ringTimer = setTimeout(() => {
        if (this.ringing === event) this.close();
      }, 45000);
      this.button("Accept", async () => {
        const room = await this.request({ action: "call_room", target: event.group ?? event.from });
        if (this.ringing !== event) return;
        if (room.revision !== event.revision || !room.peers.includes(event.from)) throw new Error("This call is no longer available.");
        await this.activate(room, event.call, event.signal.video);
        if (this.active?.id !== event.call) return;
        this.ringing = null;
        clearTimeout(this.ringTimer);
        this.status(`Connecting to ${room.label}…`);
        const results = await this.broadcast({ kind: "join" });
        if (this.active?.id === event.call && results.every(result => result.status === "rejected")) {
          this.stopCall();
          this.ui.close.textContent = "Close";
          this.status("The caller is no longer reachable.");
        }
      });
    }

    async activate(room, id, video) {
      const iceServers = [];
      this.routeHint = "";
      const generation = this.generation;
      const relayReady = this.request({ action: "call_relay_start", target: room.group ?? room.peers[0], call: id })
        .catch(() => null);
      const releaseRelay = () => relayReady.then(relay => {
        if (relay) this.request({ action: "call_relay_stop", call: id }).catch(() => {});
      });
      let stream;
      try { stream = await this.capture(video); }
      catch (error) { releaseRelay(); throw error; }
      if (!this.dialog.open || this.mode !== "call" || this.generation !== generation) {
        releaseRelay();
        stream.getTracks().forEach(track => track.stop());
        return;
      }
      try {
        const relay = await relayReady;
        if (!relay) throw new Error("Relay unavailable");
        if (!this.dialog.open || this.generation !== generation) {
          this.request({ action: "call_relay_stop", call: id }).catch(() => {});
          stream.getTracks().forEach(track => track.stop());
          return;
        }
        iceServers.push(relay);
      } catch (error) {
        if (!this.dialog.open || this.generation !== generation) {
          stream.getTracks().forEach(track => track.stop());
          return;
        }
        this.routeHint = " · Relay unavailable, trying direct";
        this.status(this.routeHint.slice(3));
      }
      this.stream = stream;
      this.active = { id, room, video, iceServers, incoming: Boolean(this.ringing), started: new Date() };
      this.setOrb(video ? "video" : "call", true, false, room.label || "", room.avatar || "");
      this.ui.title.textContent = room.label;
      this.ui.orb.classList.remove("is-ringing");
      this.dialog.classList.toggle("group-call", room.peers.length > 1);
      this.dialog.classList.toggle("video-call", video);
      this.ui.flip.hidden = !video || !!this.receiveOnlyVideo;
      this.ui.speaker.hidden = !(window.SyzweftMediaBridge || navigator.mediaDevices.selectAudioOutput);
      this.ui.speaker.textContent = window.SyzweftMediaBridge ? "Speaker" : "Output";
      this.loud = false;
      this.ui.primary.hidden = true;
      this.ui.mute.hidden = false;
      this.ui.camera.hidden = !video || !!this.receiveOnlyVideo;
      this.ui.mute.textContent = "Mute";
      this.ui.camera.textContent = "Camera off";
      this.ui.close.textContent = "Hang up";
      if (video && !this.receiveOnlyVideo) this.addStream(stream, "You", true);
      this.validation = setInterval(() => this.checkRoster(), 4000);
      this.setup = setTimeout(() => {
        if (this.active?.id === id && ![...this.peers.values()].some(p => p.pc.connectionState === "connected")) {
          this.status("Still connecting. Check network access on both devices.");
        }
      }, 28000);
      this.timeout = setTimeout(() => {
        if (this.active?.id === id && !this.connectedAt) {
          this.broadcast({kind:"leave"});
          this.stopCall();
          this.ui.close.textContent = "Close";
          this.status("No answer. Try again later.");
        }
      }, 45000);
    }

    async checkRoster() {
      const active = this.active;
      if (!active?.room.group || this.validating) return;
      this.validating = true;
      try {
        const room = await this.request({ action: "call_room", target: active.room.group });
        if (this.active === active && room.revision !== active.room.revision) {
          this.stopCall();
          this.status("The group membership changed. Start a new call.");
          this.ui.close.textContent = "Close";
        }
      } catch {
        if (this.active === active) {
          this.stopCall();
          this.status("This group call is no longer available.");
        }
      } finally { this.validating = false; }
    }

    toggle(kind) {
      const tracks = this.stream?.getTracks().filter(track => track.kind === kind) ?? [];
      if (!tracks.length) return;
      const enabled = !tracks[0].enabled;
      for (const track of tracks) track.enabled = enabled;
      if (kind === "audio") this.ui.mute.textContent = enabled ? "Mute" : "Unmute";
      else {
        this.ui.camera.textContent = enabled ? "Camera off" : "Camera on";
        this.dialog.classList.toggle("camera-paused", !enabled);
      }
    }

    send(to, signal, active = this.active) {
      if (!active) return Promise.resolve();
      return this.request({ action: "call_send", to, signal, call: active.id, group: active.room.group, revision: active.room.revision });
    }

    broadcast(signal, active = this.active) {
      return Promise.allSettled((active?.room.peers ?? []).map(peer => this.send(peer, signal, active)));
    }

    async poll() {
      if (this.polling) return;
      this.polling = true;
      try {
        const items = await this.request({ action: "call_poll" });
        for (const item of items) this.receive(item);
      } catch { if (this.active) this.status("Signaling interrupted. Check the connection."); }
      finally { this.polling = false; }
    }

    receive(event) {
      const { from, signal } = event;
      if (signal.kind === "invite") {
        if (!this.dialog.open && (!this.expected || this.expected === event.call)) {
          this.incoming(event);
          if (this.autoAccept) { this.autoAccept = false; this.ui.primary.click(); }
        }
        return;
      }
      if (this.ringing?.call === event.call && this.ringing.from === from && signal.kind === "leave") {
        this.ringing = null;
        this.close();
        return;
      }
      const active = this.active;
      if (!active || event.call !== active.id || event.group !== active.room.group ||
          event.revision !== active.room.revision || !active.room.peers.includes(from)) return;
      if (signal.kind === "leave") {
        this.dropPeer(from);
        if (!active.room.group) {
          this.stopCall();
          this.status("Call ended.");
          this.ui.close.textContent = "Close";
        } else {
          this.status(this.peers.size ? "A participant left the call." : "Waiting for participants…");
        }
        return;
      }

      const peer = this.peer(from, active);
      peer.work = peer.work.then(async () => {
        if (this.active !== active || this.peers.get(from) !== peer) return;
        if (signal.kind === "join") {
          // Only the lower endpoint creates an offer. The other endpoint
          // needs a presence signal only when it is the offerer.
          if (active.room.local < from) await this.offer(from, peer, active);
          else await this.send(from, { kind: "present" }, active);
        } else if (signal.kind === "present") {
          await this.offer(from, peer, active);
        } else if (signal.kind === "offer") {
          if (active.room.local < from || peer.pc.remoteDescription) return;
          await peer.pc.setRemoteDescription({ type: "offer", sdp: signal.sdp });
          const answer = await peer.pc.createAnswer();
          await peer.pc.setLocalDescription(answer);
          await this.gather(peer.pc);
          if (this.active === active && this.peers.get(from) === peer) {
            await this.send(from, { kind: "answer", sdp: peer.pc.localDescription.sdp }, active);
          }
        } else if (signal.kind === "answer" && peer.pc.signalingState === "have-local-offer") {
          await peer.pc.setRemoteDescription({ type: "answer", sdp: signal.sdp });
        }
      }).catch(error => { if (this.active === active) this.status(`Call setup: ${error.message}`); });
    }

    async offer(from, peer, active) {
      if (active.room.local > from || peer.offered) return;
      peer.offered = true;
      const offer = await peer.pc.createOffer();
      await peer.pc.setLocalDescription(offer);
      await this.gather(peer.pc);
      if (this.active === active && this.peers.get(from) === peer) {
        await this.send(from, { kind: "offer", sdp: peer.pc.localDescription.sdp }, active);
      }
    }

    peer(id, active) {
      const existing = this.peers.get(id);
      if (existing) return existing;
      const pc = new RTCPeerConnection({ iceServers: active.iceServers });
      const peer = { pc, work: Promise.resolve(), offered: false, card: null };
      this.peers.set(id, peer);
      this.stream.getTracks().forEach(track => pc.addTrack(track, this.stream));
      if (active.video && this.receiveOnlyVideo) pc.addTransceiver("video", { direction: "recvonly" });
      pc.ontrack = event => {
        if (this.active !== active || this.peers.get(id) !== peer || peer.card) return;
        const stream = event.streams[0];
        if (stream) peer.card = this.addStream(stream, `${active.room.group ? "Participant" : active.room.label}`, false);
      };
      pc.onconnectionstatechange = () => {
        if (this.active !== active || this.peers.get(id) !== peer) return;
        if (pc.connectionState === "connected") {
          if (!this.connectedAt) {
            this.connectedAt = performance.now();
            this.ui.timer.textContent = "0:00";
            this.clock = setInterval(() => {
              const n = Math.floor((performance.now()-this.connectedAt)/1000);
              this.ui.timer.textContent = Math.floor(n/60) + ":" + String(n%60).padStart(2,"0");
            },500);
          }
          const count = [...this.peers.values()].filter(p => p.pc.connectionState === "connected").length;
          this.status(active.room.group ? `Connected · ${count + 1} participants` : active.video ? "Video call" : "Voice call");
        } else if (pc.connectionState === "failed") {
          this.status("A media connection failed. Check that both devices are reachable.");
        }
      };
      return peer;
    }

    gather(pc) {
      if (pc.iceGatheringState === "complete") return Promise.resolve();
      return new Promise(resolve => {
        const finish = () => {
          clearTimeout(timer);
          clearTimeout(ready);
          pc.removeEventListener("icecandidate", candidate);
          pc.removeEventListener("icegatheringstatechange", change);
          resolve();
        };
        const change = () => { if (pc.iceGatheringState === "complete") finish(); };
        // The local TURN relay is the last route we need. Keep the full
        // timeout if it hasn't arrived so slow networks still get a chance.
        let ready;
        const candidate = e => {
          if (e.candidate?.type === "relay" && !ready) ready = setTimeout(finish, 100);
        };
        const timer = setTimeout(finish, 4500);
        pc.addEventListener("icecandidate", candidate);
        pc.addEventListener("icegatheringstatechange", change);
      });
    }

    addStream(stream, label, muted) {
      const card = document.createElement("section");
      const media = document.createElement(this.active?.video ? "video" : "audio");
      media.autoplay = true;
      media.playsInline = true;
      media.muted = muted;
      media.srcObject = stream;
      card.className = muted ? "local" : "remote";
      if (this.outputId && media.setSinkId) media.setSinkId(this.outputId).catch(() => {});
      const name = document.createElement("span");
      name.textContent = label;
      if (muted && this.active.video) {
        card.tabIndex = 0;
        card.setAttribute("role", "button");
        card.setAttribute("aria-label", "Move self preview");
        card.onclick = () => this.dialog.classList.toggle("pin-left");
        card.onkeydown = event => {
          if (event.key === " " || event.key === "Enter") {
            event.preventDefault();
            card.click();
          }
        };
      }
      card.append(media, name);
      this.ui.streams.append(card);
      media.play().catch(() => { media.controls = true; });
      return card;
    }

    dropPeer(id) {
      const peer = this.peers.get(id);
      if (!peer) return;
      this.peers.delete(id);
      peer.pc.close();
      peer.card?.remove();
    }

    stopCall() {
      window.SyzweftMediaBridge?.ended?.();
      const active = this.active;
      if (active && this.connectedAt != null) {
        const elapsed = Math.floor((performance.now() - this.connectedAt) / 1000);
        const duration = Math.floor(elapsed / 60) + ":" + String(elapsed % 60).padStart(2, "0");
        this.ui.timer.textContent = duration;
        this.ui.summary.textContent = [active.incoming ? "Incoming" : "Outgoing",
          active.video ? "Video" : "Voice", active.started.toLocaleTimeString([], { timeStyle: "short" }),
          duration].join(" · ");
        this.ui.details.hidden = false;
      }
      this.active = null;
      if (active) this.request({ action: "call_relay_stop", call: active.id }).catch(() => {});
      for (const id of this.peers.keys()) this.dropPeer(id);
      this.stream?.getTracks().forEach(track => track.stop());
      this.stream = null;
      this.ui.streams.replaceChildren();
      this.ui.mute.hidden = true;
      this.ui.camera.hidden = true;
      this.ui.flip.hidden = this.ui.speaker.hidden = true;
      this.ui.orb.classList.remove("is-ringing");
      this.dialog.classList.remove("video-call", "group-call");
      this.connectedAt = null;
      clearInterval(this.clock);
      clearTimeout(this.timeout);
      clearInterval(this.validation);
      clearTimeout(this.setup);
    }

    close() {
      if (!this.dialog.open) return;
      this.generation += 1;
      if (this.active) this.broadcast({ kind: "leave" });
      else if (this.ringing) {
        const { from, call, group, revision } = this.ringing;
        this.request({ action: "call_send", to: from, call, group, revision, signal: { kind: "leave" } }).catch(() => {});
      }
      this.ringing = null;
      clearTimeout(this.ringTimer);
      this.stopCall();
      this.dialog.close();
      this.onClose();
    }
  }

  window.SyzweftMedia = SyzweftMedia;
})();
