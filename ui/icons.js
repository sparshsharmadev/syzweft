(() => {
  "use strict";

  const SVG_NS = "http://www.w3.org/2000/svg";

  // Monochrome 1.75px stroke-weight icons (24x24 viewBox, round caps/joins).
  // Wire message reaction payloads ("👍", "❤️", "😂", "😮", "😢", "🙏") remain untouched in mutations.rs.
  const ICONS = Object.freeze(Object.assign(Object.create(null), {
    "expand": [{d:"M4 9V4h5m6 0h5v5m0 6v5h-5M9 20H4v-5"}],
    "chats": [{ d: "M21 11a9 9 0 0 1-9 9H3l1.6-4A9 9 0 1 1 21 11Z M8 10h8m-8 4h5" }],
    "calls": [{ d: "M6 3h2l2.2 5.3L8 10.5Q10 14 13.5 16l2.2-2.2L21 16v2q0 3-3 3C10 21 3 14 3 6q0-3 3-3Z" }],
    "phone": [{ d: "M6 3h2l2.2 5.3L8 10.5Q10 14 13.5 16l2.2-2.2L21 16v2q0 3-3 3C10 21 3 14 3 6q0-3 3-3Z" }],
    "phone-off": [{ d: "M10.6 5.6 9.8 3.6A2 2 0 0 0 8 2.5H6A3 3 0 0 0 3 5.5c0 8 7 15 15 15a3 3 0 0 0 3-3v-2a2 2 0 0 0-1.1-1.8l-2-1M3 3l18 18" }],
    "files": [{ d: "M3 18V6q0-2 2-2h5l3 3h6q2 0 2 2v9q0 2-2 2H5q-2 0-2-2Z" }],
    "folder": [{ d: "M3 18V6q0-2 2-2h5l3 3h6q2 0 2 2v9q0 2-2 2H5q-2 0-2-2Z" }],
    "file": [{ d: "M6 3h8l4 4v14H6V3Z M14 3v4h4" }],
    "settings": [{ d: "M3 7h3m6 0h9M3 17h9m6 0h3M12 7a3 3 0 1 1-6 0 3 3 0 0 1 6 0Zm6 10a3 3 0 1 1-6 0 3 3 0 0 1 6 0Z" }],
    "user": [{ d: "M16 8a4 4 0 1 1-8 0 4 4 0 0 1 8 0ZM4 21c0-8 16-8 16 0" }],
    "users": [{ d: "M16 21v-2a4 4 0 0 0-4-4H6a4 4 0 0 0-4 4v2M9 11a4 4 0 1 0 0-8 4 4 0 0 0 0 8Zm13 10v-2a4 4 0 0 0-3-3.9M16 3.1a4 4 0 0 1 0 7.8" }],
    "user-plus": [{ d: "M15 21v-2a4 4 0 0 0-4-4H5a4 4 0 0 0-4 4v2M8 11a4 4 0 1 0 0-8 4 4 0 0 0 0 8Zm11-3v6m-3-3h6" }],
    "lock": [{ d: "M5 10h14v11H5V10Zm3 0V7a4 4 0 0 1 8 0v3m-4 4v3" }],
    "unlock": [{ d: "M5 10h14v11H5V10Zm3 0V7a4 4 0 0 1 7.6-1.7M12 14v3" }],
    "device": [{ d: "M5 3h14a2 2 0 0 1 2 2v11H3V5a2 2 0 0 1 2-2Zm-3 17h20" }],
    "move": [{ d: "M7 16h13l-4-4m1-4H4l4 4" }],
    "send": [{ d: "m3 4 18 8-18 8 3-8-3-8Zm3 8h15" }],
    "send-arrow": [{ d: "M12 19V5M6 11l6-6 6 6" }],
    "receive": [{ d: "M12 3v12m-5-5 5 5 5-5M4 16v4h16v-4" }],
    "download": [{ d: "M12 4v11m-4.5-4.5L12 15l4.5-4.5M4 17v2q0 1 1 1h14q1 0 1-1v-2" }],
    "outbox": [{ d: "M3 13 6 4h12l3 9v7H3Zm0 0h5l2 3h4l2-3h5" }],
    "back": [{ d: "M14 6 8 12l6 6M8 12h13" }],
    "close": [{ d: "M6 6l12 12M18 6 6 18" }],
    "chevron-right": [{ d: "m9 6 6 6-6 6" }],
    "chevron-down": [{ d: "m6 9 6 6 6-6" }],
    "chevron-up": [{ d: "m6 15 6-6 6 6" }],
    "more": [{ d: "M5.75 12a.75.75 0 1 1-1.5 0 .75.75 0 0 1 1.5 0Zm7 0a.75.75 0 1 1-1.5 0 .75.75 0 0 1 1.5 0Zm7 0a.75.75 0 1 1-1.5 0 .75.75 0 0 1 1.5 0Z" }],
    "search": [{ d: "M17 10a7 7 0 1 1-14 0 7 7 0 0 1 14 0Zm-2 5 6 6" }],
    "plus": [{ d: "M12 5v14M5 12h14" }],
    "compose": [{ d: "M14 5l5 5M4 20l5-1L21 7q1-1 0-2l-2-2q-1-1-2 0L5 15Z" }],
    "paperclip": [{ d: "m20 11-8 8a6 6 0 0 1-8-8l9-9a4 4 0 0 1 6 6l-9 9a2 2 0 0 1-3-3l8-8" }],
    "mic": [{ d: "M9 6a3 3 0 0 1 6 0v6a3 3 0 0 1-6 0ZM5 11a7 7 0 0 0 14 0m-7 7v3" }],
    "mic-off": [{ d: "M9 9v3a3 3 0 0 0 5.1 2.1M15 10V6a3 3 0 0 0-5.5-1.7M5 11a7 7 0 0 0 11.9 4.9M18.7 13a6.9 6.9 0 0 0 .3-2m-7 7v3M3 3l18 18" }],
    "play": [{ d: "M7 5.5 18.5 12 7 18.5Z" }],
    "pause": [{ d: "M8.5 6v12m7-12v12" }],
    "stop": [{ d: "M6 6h12v12H6Z" }],
    "volume": [{ d: "M11 5 6 9H3v6h3l5 4V5Zm4.5 3.5a5 5 0 0 1 0 7m3-9.5a8.5 8.5 0 0 1 0 12" }],
    "volume-off": [{ d: "M11 5 6 9H3v6h3l5 4V5Zm5 4 5 6m0-6-5 6" }],
    "camera": [{ d: "M4 7h4l2-3h4l2 3h4v12H4V7Zm11 6a3 3 0 1 1-6 0 3 3 0 0 1 6 0Z" }],
    "camera-off": [{ d: "M10.5 6H13q2 0 2 2v3.5m0 4v.5q0 2-2 2H5q-2 0-2-2V8q0-2 2-2h1m9 4 6-3v9.5L16 14M3 3l18 18" }],
    "video": [{ d: "M5 6h8q2 0 2 2v8q0 2-2 2H5q-2 0-2-2V8q0-2 2-2Zm10 4 6-3v10l-6-3" }],
    "flip-camera": [{ d: "M20 10a8 8 0 0 0-13.7-3.7M20 5v5h-5M4 14a8 8 0 0 0 13.7 3.7M4 19v-5h5" }],
    "zoom-out": [{ d: "M17 10a7 7 0 1 1-14 0 7 7 0 1 1 14 0Zm-2 5 6 6M7 10h6" }],
    "zoom-in": [{ d: "M17 10a7 7 0 1 1-14 0 7 7 0 0 1 14 0Zm-2 5 6 6M10 7v6m-3-3h6" }],
    "check": [{ d: "M5 13l4.5 4.5L19 7" }],
    "check-double": [{ d: "M2.5 13l4.3 4.3L15 8m-5.5 7.2 2.3 2.1L21.5 7" }],
    "clock": [{ d: "M21 12a9 9 0 1 1-18 0 9 9 0 0 1 18 0Zm-9-5v5l3.5 2" }],
    "alert-circle": [{ d: "M21 12a9 9 0 1 1-18 0 9 9 0 0 1 18 0Zm-9-4v4.5m.3 3.5a.3.3 0 1 1-.6 0 .3.3 0 0 1 .6 0Z" }],
    "retry": [{ d: "M21 12a9 9 0 1 1-2.7-6.3M21 4v5h-5" }],
    "waveform": [{ d: "M4 10v4m4-8v12m4-10v8m4-11v14m4-9v4" }],
    "record-dot": [{ d: "M12 7a5 5 0 1 1 0 10 5 5 0 0 1 0-10Z", fill: "currentColor", stroke: "none" }],
    "reply": [{ d: "m9 17-5-5 5-5M4 12h11a5 5 0 0 1 5 5v2" }],
    "copy": [{ d: "M9 9h11v11H9V9Zm-4 6H4V4h11v1" }],
    "edit": [{ d: "m14 5 5 5M4 20l5-1L21 7l-4-4L5 15Z" }],
    "trash": [{ d: "M4 7h16m-10 4v6m4-6v6M6 7l1 13h10l1-13M9 7V4h6v3" }],
    "bookmark": [{ d: "M6 4h12v17l-6-4-6 4Z" }],
    "shield": [{ d: "M12 2 4 5v6c0 5 3.4 8.8 8 11 4.6-2.2 8-6 8-11V5l-8-3Zm-3 10 2 2 4-5" }],
    "ban": [{ d: "M21 12a9 9 0 1 1-18 0 9 9 0 0 1 18 0ZM6 6l12 12" }],
    "flag": [{ d: "M5 21V4q4-2 8 0t7 0v10q-3 2-7 0t-8 0" }],
    "bell": [{ d: "M18 8a6 6 0 0 0-12 0c0 7-3 9-3 9h18s-3-2-3-9m-8 12a2 2 0 0 0 4 0" }],
    "bell-off": [{ d: "M18 8a6 6 0 0 0-12 0c0 7-3 9-3 9h18s-3-2-3-9m-8 13a2 2 0 0 0 4 0M3 3l18 18" }],
    "qr": [{ d: "M3 3h7v7H3V3Zm11 0h7v7h-7V3ZM3 14h7v7H3v-7Zm11 0h3m3 0h1m-7 4v3m4-4h3v4h-4" }],
    "scan": [{ d: "M4 8V5q0-1 1-1h3m8 0h3q1 0 1 1v3m0 8v3q0 1-1 1h-3M8 20H5q-1 0-1-1v-3M7 12h10" }],
    "key": [{ d: "M15 8a4 4 0 1 1-8 0 4 4 0 0 1 8 0ZM11 12v9m0-3h3m-3-3h2" }],
    "eye": [{ d: "M2 12Q12-3 22 12 12 27 2 12Zm13 0a3 3 0 1 1-6 0 3 3 0 0 1 6 0Z" }],
    "eye-off": [{ d: "M3 3l18 18M10.6 5.2A10 10 0 0 1 22 12q-2.3 3.5-5 5.4M7.2 7.2Q4.2 9.2 2 12q5 7.5 10 7.5a9.6 9.6 0 0 0 3.7-.7M9.9 9.9a3 3 0 0 0 4.2 4.2" }],
    "link": [{ d: "M10 13a5 5 0 0 0 7.5.5l2.5-2.5a5 5 0 0 0-7-7L11.5 5.5M14 11a5 5 0 0 0-7.5-.5L4 13a5 5 0 0 0 7 7l1.5-1.5" }],
    "share": [{ d: "M4 12v7q0 1 1 1h14q1 0 1-1v-7M12 15V4m-4 4 4-4 4 4" }],
    "info": [{ d: "M21 12a9 9 0 1 1-18 0 9 9 0 0 1 18 0Zm-9-4h.01M12 11v5" }],
    "globe": [{ d: "M21 12a9 9 0 1 1-18 0 9 9 0 0 1 18 0ZM3 12h18M12 3a14 14 0 0 1 0 18 14 14 0 0 1 0-18Z" }],
    "wifi-off": [{ d: "M3 3l18 18M8.5 16.5a5 5 0 0 1 7 0M5 13a10 10 0 0 1 5.2-2.6m4.8.4A10 10 0 0 1 19 13M2 9.5a15 15 0 0 1 4.2-2.6m5.1-1.3A15 15 0 0 1 22 9.5M12 20h.01" }],
    "image": [{ d: "M5 3h14q2 0 2 2v14q0 2-2 2H5q-2 0-2-2V5q0-2 2-2Zm-2 14 6-6 4 4 3-3 5 5M16 7a1.5 1.5 0 1 0 0 3 1.5 1.5 0 0 0 0-3Z" }],
    "emoji": [{ d: "M21 12a9 9 0 1 1-18 0 9 9 0 0 1 18 0Zm-12.5 2.5Q12 18 15.5 14.5M9.3 9.5a.3.3 0 1 1-.6 0 .3.3 0 0 1 .6 0Zm6 0a.3.3 0 1 1-.6 0 .3.3 0 0 1 .6 0Z" }]
  }));

  function create(name, options) {
    const shapes = has(name) ? ICONS[name] : null;
    if (!shapes) return null;

    const opts = options || {};
    const size = typeof opts.size === "number" ? opts.size : 20;
    const strokeWidth = typeof opts.strokeWidth === "number" ? opts.strokeWidth : 1.75;
    const className = typeof opts.className === "string" ? opts.className : "";
    const label = typeof opts.label === "string" ? opts.label : "";

    const svg = document.createElementNS(SVG_NS, "svg");
    svg.setAttribute("viewBox", "0 0 24 24");
    svg.setAttribute("width", String(size));
    svg.setAttribute("height", String(size));
    svg.setAttribute("fill", "none");
    svg.setAttribute("stroke", "currentColor");
    svg.setAttribute("stroke-width", String(strokeWidth));
    svg.setAttribute("stroke-linecap", "round");
    svg.setAttribute("stroke-linejoin", "round");
    svg.setAttribute("focusable", "false");
    if (className) svg.setAttribute("class", className);

    if (label) {
      svg.setAttribute("role", "img");
      svg.setAttribute("aria-label", label);
    } else {
      svg.setAttribute("aria-hidden", "true");
    }

    for (let i = 0; i < shapes.length; i += 1) {
      const entry = shapes[i];
      const path = document.createElementNS(SVG_NS, "path");
      path.setAttribute("d", entry.d);
      if (entry.fill) path.setAttribute("fill", entry.fill);
      if (entry.stroke) path.setAttribute("stroke", entry.stroke);
      svg.appendChild(path);
    }
    return svg;
  }

  function renderInto(el, name, options) {
    if (!el) return null;
    const svg = create(name, options);
    if (!svg) {
      el.replaceChildren();
      return null;
    }
    el.replaceChildren(svg);
    return svg;
  }

  function has(name) {
    return typeof name === "string" && Object.prototype.hasOwnProperty.call(ICONS, name);
  }

  function names() {
    return Object.keys(ICONS);
  }

  window.SyzweftIcons = Object.freeze({ create, renderInto, has, names });
})();
