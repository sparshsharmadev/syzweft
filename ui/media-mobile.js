(() => {
  "use strict";
  let counter = 0;
  const pending = new Map();
  const request = payload => new Promise((resolve, reject) => {
    const id = ++counter;
    pending.set(id, { resolve, reject, data: [] });
    const message = JSON.stringify(payload);
    for (let i = 0; i < message.length; i += 48000) {
      SyzweftMediaBridge.requestPart(id, message.slice(i, i + 48000), i + 48000 >= message.length);
    }
  });
  window.syzweftMediaResult = (id, success, finished, text) => {
    const result = pending.get(id);
    if (!result) return;
    result.data.push(text);
    if (!finished) return;
    pending.delete(id);
    const content = result.data.join("");
    if (success) {
      try { result.resolve(JSON.parse(content)); }
      catch (error) { result.reject(error); }
    } else result.reject(new Error(content));
  };
  const media = new window.SyzweftMedia(request, () => SyzweftMediaBridge.close());
  window.syzweftOpenMedia = options => {
    media.receiveOnlyVideo = !!options.receiveOnlyVideo;
    if (options.mode === "incoming") {
      media.expected = options.call;
      media.autoAccept = options.accept;
      // An empty first poll during radio or session recovery is not a hangup.
      const deadline = performance.now() + 6000;
      const waitForInvite = async () => {
        await media.poll();
        if (media.dialog.open) return;
        if (performance.now() < deadline) setTimeout(waitForInvite, 160);
        else SyzweftMediaBridge.close();
      };
      waitForInvite();
    }
    if (options.mode === "call") media.start(options.target, options.video, options);
    const pump = async () => {
      if (media.dialog.open) await media.poll();
      setTimeout(pump, media.connectedAt ? 450 : 120);
    };
    setTimeout(pump, 120);
  };
  window.syzweftCloseMedia = () => {
    if (media.dialog.open) media.close();
    else SyzweftMediaBridge.close();
  };
})();
