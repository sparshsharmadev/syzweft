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
    if (options.mode === "incoming") {
      media.expected = options.call;
      media.autoAccept = options.accept;
      media.poll().then(() => {
        if (!media.dialog.open) SyzweftMediaBridge.close();
      });
    }
    if (options.mode === "call") media.start(options.target, options.video, options);
    setInterval(() => media.poll(), 450);
  };
  window.syzweftCloseMedia = () => {
    if (media.dialog.open) media.close();
    else SyzweftMediaBridge.close();
  };
})();
