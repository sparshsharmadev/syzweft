(() => {
  const prefersReduced = window.matchMedia("(prefers-reduced-motion: reduce)").matches;
  const currentPage = window.location.pathname.split("/").pop() || "index.html";

  // Theme state (dark default, persisted in localStorage)
  let currentTheme = localStorage.getItem("syzweft-theme") === "light" ? "light" : "dark";
  document.documentElement.setAttribute("data-theme", currentTheme);

  const SUN_SVG = `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><circle cx="12" cy="12" r="4"/><path d="M12 2v2M12 20v2M4.93 4.93l1.41 1.41M17.66 17.66l1.41 1.41M2 12h2M20 12h2M6.34 17.66l-1.41 1.41M19.07 4.93l-1.41 1.41"/></svg>`;
  const MOON_SVG = `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M21 12.79A9 9 0 1 1 11.21 3 7 7 0 0 0 21 12.79z"/></svg>`;

  const syncThemeButtons = () => {
    const next = currentTheme === "light" ? "dark" : "light";
    const markup =
      `<span class="theme-opt${currentTheme === "light" ? " active" : ""}">${SUN_SVG}</span>` +
      `<span class="theme-opt${currentTheme === "dark" ? " active" : ""}">${MOON_SVG}</span>`;
    document.querySelectorAll("[data-theme-toggle]").forEach((btn) => {
      btn.innerHTML = markup;
      btn.setAttribute("aria-label", `Switch to ${next} mode`);
      btn.setAttribute("title", `Switch to ${next} mode`);
    });
  };

  // 0. Centralized Header & Footer (single source of truth across all pages)
  const headerSlot = document.querySelector("[data-shared-header]");
  if (headerSlot) {
    const isActive = (page) => (currentPage === page ? ' class="active"' : "");
    headerSlot.outerHTML = `
    <header class="navbar">
      <div class="container nav-inner">
        <a class="brand" href="index.html" aria-label="Syzweft home">
          <img class="brand-mark" src="assets/constellation-s.svg" width="36" height="36" alt="" />
          <span>Syzweft</span>
        </a>
        <div class="nav-right">
          <nav class="nav-links" id="site-navigation" aria-label="Main navigation" data-nav-links>
            <a${isActive("downloads.html")} href="downloads.html">Downloads</a>
            <a${isActive("docs.html")} href="docs.html">Docs</a>
            <a${isActive("about.html")} href="about.html">About</a>
            <a${isActive("brand.html")} href="brand.html">Brand &amp; IP</a>
            <button class="nav-mobile-search" type="button" data-cmdk-open>Search docs (⌘K)</button>
          </nav>
          <button class="theme-toggle" type="button" data-theme-toggle aria-label="Toggle theme"></button>
          <button class="cmdk-trigger" type="button" data-cmdk-open aria-label="Search docs">⌘K</button>
          <a class="btn-pill" href="downloads.html">Download</a>
          <button class="nav-toggle" type="button" data-nav-toggle aria-expanded="false" aria-controls="site-navigation">Menu</button>
        </div>
      </div>
    </header>`;
  }

  const footerSlot = document.querySelector("[data-shared-footer]");
  if (footerSlot) {
    footerSlot.outerHTML = `
    <footer class="footer">
      <div class="container">
        <div class="footer-columns release-footer">
          <div class="footer-col">
            <h4>Get started</h4>
            <ul>
              <li><a href="docs.html#quickstart">Quick Start</a></li>
              <li><a href="docs.html#transfer">Send &amp; Receive</a></li>
              <li><a href="docs.html#resume">Resumable Checkpoints</a></li>
              <li><a href="docs.html#outbox">Encrypted Outbox</a></li>
              <li><a href="docs.html#relay">Connection Settings</a></li>
              <li><a href="docs.html#android-build">Android APK Build</a></li>
            </ul>
          </div>
          <div class="footer-col">
            <h4>Platforms</h4>
            <ul>
              <li><a href="downloads.html#android">Android</a></li>
              <li><a href="downloads.html#linux">Linux portable</a></li>
              <li><a href="downloads.html#windows">Windows</a></li>
              <li><a href="downloads.html#macos">macOS</a></li>
              <li><a href="downloads.html#ios">iOS development</a></li>
              <li><a href="downloads.html#source">Source on GitHub</a></li>
            </ul>
          </div>
          <div class="footer-col">
            <h4>Protocol &amp; Security</h4>
            <ul>
              <li><a href="docs.html#protocol">Wire Spec v2</a></li>
              <li><a href="docs.html#hardware">Hardware Signing</a></li>
              <li><a href="docs.html#privacy">Privacy Model</a></li>
              <li><a href="https://github.com/sparshsharmadev/syzweft/blob/v0.39.0/docs/technical-report.md">Technical Report</a></li>
              <li><a href="downloads.html#source">Source and Build Instructions</a></li>
            </ul>
          </div>
          <div class="footer-col">
            <h4>About Syzweft</h4>
            <ul>
              <li><a href="about.html#mission">Our Mission</a></li>
              <li><a href="about.html#roadmap">Current Scope</a></li>
              <li><a href="about.html#stack">Architecture Stack</a></li>
              <li><a href="about.html#faq">FAQ</a></li>
              <li><a href="brand.html">Brand &amp; IP</a></li>
              <li><a href="https://github.com/sparshsharmadev/syzweft/tree/v0.39.0#readme">README</a></li>
              <li><a href="releases/LICENSE.txt">Apache-2.0 License</a></li>
            </ul>
          </div>
        </div>
        <div class="footer-bottom">
          <a class="brand" href="index.html" aria-label="Syzweft home">
            <img class="brand-logo" src="assets/syzweft-logo-white.svg" alt="Syzweft" />
          </a>
          <div class="footer-meta" style="display: flex; align-items: center; gap: 24px;">
            <span>v0.39 Preview · Apache-2.0</span>
            <button class="theme-toggle" type="button" data-theme-toggle aria-label="Toggle theme"></button>
          </div>
        </div>
      </div>
    </footer>`;
  }

  syncThemeButtons();
  document.querySelectorAll("[data-theme-toggle]").forEach((btn) => {
    btn.addEventListener("click", () => {
      currentTheme = currentTheme === "light" ? "dark" : "light";
      document.documentElement.setAttribute("data-theme", currentTheme);
      localStorage.setItem("syzweft-theme", currentTheme);
      syncThemeButtons();
    });
  });

  // 0.5 Cmd+K / '/' Global Quick-Jump Palette
  const CMDK_ITEMS = [
    { label: "Get Started", tag: "docs · #quickstart", href: "docs.html#quickstart" },
    { label: "Send, Receive & Export (.szw)", tag: "docs · #transfer", href: "docs.html#transfer" },
    { label: "Resumable Checkpoints (.szw.part)", tag: "docs · #resume", href: "docs.html#resume" },
    { label: "Encrypted Outbox (age-v1 / queue / retry)", tag: "docs · #outbox", href: "docs.html#outbox" },
    { label: "Connection Settings (--relay-url)", tag: "docs · #relay", href: "docs.html#relay" },
    { label: "Hardware Signing (Keystore TEE & TPM 2.0)", tag: "docs · #hardware", href: "docs.html#hardware" },
    { label: "Android APK Build (aarch64)", tag: "docs · #android-build", href: "docs.html#android-build" },
    { label: "Wire Protocol (syzweft/transfer/2)", tag: "docs · #protocol", href: "docs.html#protocol" },
    { label: "Move Chats Between Android Phones", tag: "docs · #migration", href: "docs.html#migration" },
    { label: "Privacy & Threat Model", tag: "docs · #privacy", href: "docs.html#privacy" },
    { label: "Downloads — All platforms", tag: "downloads", href: "downloads.html" },
    { label: "About — Etymology, Stack & Roadmap", tag: "about", href: "about.html" },
    { label: "Intellectual Property & Brand Guidelines", tag: "brand · #ip", href: "brand.html" },
    { label: "Brand Motion Reveal & SVG Downloads", tag: "brand · #marks", href: "brand.html#marks" },
  ];

  const backdrop = document.createElement("div");
  backdrop.className = "cmdk-backdrop";
  backdrop.setAttribute("role", "dialog");
  backdrop.setAttribute("aria-label", "Quick navigation");
  backdrop.innerHTML = `
    <div class="cmdk-panel">
      <input class="cmdk-input" type="text" placeholder="Search docs, flags, or platforms..." aria-label="Search" />
      <ul class="cmdk-list"></ul>
    </div>`;
  document.body.appendChild(backdrop);

  const cmdInput = backdrop.querySelector(".cmdk-input");
  const cmdList = backdrop.querySelector(".cmdk-list");
  let cmdMatches = [];
  let cmdIndex = 0;

  const updateCmdSelection = () => {
    const links = cmdList.querySelectorAll("a");
    links.forEach((a, i) => a.classList.toggle("selected", i === cmdIndex));
    links[cmdIndex]?.scrollIntoView({ block: "nearest" });
  };

  const renderCmdk = (q = "") => {
    const query = q.trim().toLowerCase();
    cmdMatches = CMDK_ITEMS.filter(
      (item) => item.label.toLowerCase().includes(query) || item.tag.toLowerCase().includes(query)
    );
    cmdIndex = 0;
    cmdList.innerHTML = cmdMatches
      .map((item, i) => `<li><a class="${i === 0 ? "selected" : ""}" href="${item.href}">${item.label}<span>${item.tag}</span></a></li>`)
      .join("");
  };

  const openCmdk = () => {
    renderCmdk("");
    backdrop.classList.add("open");
    cmdInput.value = "";
    cmdInput.focus();
  };

  const closeCmdk = () => backdrop.classList.remove("open");

  document.querySelectorAll("[data-cmdk-open]").forEach((btn) => btn.addEventListener("click", openCmdk));
  backdrop.addEventListener("click", (e) => {
    if (e.target === backdrop) closeCmdk();
  });
  cmdInput.addEventListener("input", () => renderCmdk(cmdInput.value));
  cmdInput.addEventListener("keydown", (e) => {
    if (!cmdMatches.length) return;
    if (e.key === "ArrowDown") {
      e.preventDefault();
      cmdIndex = (cmdIndex + 1) % cmdMatches.length;
      updateCmdSelection();
    } else if (e.key === "ArrowUp") {
      e.preventDefault();
      cmdIndex = (cmdIndex - 1 + cmdMatches.length) % cmdMatches.length;
      updateCmdSelection();
    } else if (e.key === "Enter") {
      e.preventDefault();
      const target = cmdMatches[cmdIndex];
      if (target) {
        closeCmdk();
        window.location.href = target.href;
      }
    }
  });
  cmdList.addEventListener("click", closeCmdk);

  window.addEventListener("keydown", (e) => {
    if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === "k") {
      e.preventDefault();
      backdrop.classList.contains("open") ? closeCmdk() : openCmdk();
    } else if (e.key === "/" && !["INPUT", "TEXTAREA"].includes(document.activeElement?.tagName)) {
      e.preventDefault();
      openCmdk();
    } else if (e.key === "Escape") {
      closeCmdk();
    }
  });

  // 0.75 Interactive SHA-256 & Wire Playground (docs.html)
  const pgInput = document.querySelector("[data-playground-input]");
  const pgFile = document.querySelector("[data-playground-file]");
  const pgOutput = document.querySelector("[data-playground-output]");
  if (pgInput && pgOutput && window.crypto?.subtle) {
    const renderDigest = async (bytes, sourceLabel) => {
      const buf = await crypto.subtle.digest("SHA-256", bytes);
      const hex = Array.from(new Uint8Array(buf))
        .map((b) => b.toString(16).padStart(2, "0"))
        .join("");
      const resumeAt = Math.floor(bytes.byteLength * 0.62);
      const safeLabel = String(sourceLabel).replace(/[&<>"']/g, (ch) => (
        { "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[ch]
      ));
      pgOutput.innerHTML =
        `SOURCE            <strong>${safeLabel}</strong>\n` +
        `LENGTH (u64 BE)   <strong>${bytes.byteLength} bytes</strong>\n` +
        `SHA-256 DIGEST    <strong>${hex}</strong>\n` +
        `WIRE OFFER        syzweft/transfer/2 · [8B len | 32B sha256]\n` +
        `RESUME AT 62%     offset ${resumeAt} bytes · remaining ${bytes.byteLength - resumeAt} bytes · receipt 0x01`;
    };

    const updateFromText = () => {
      const text = pgInput.value || "Hello from Syzweft\n";
      renderDigest(new TextEncoder().encode(text), "text input");
    };
    pgInput.addEventListener("input", updateFromText);
    if (pgFile) {
      pgFile.addEventListener("change", async () => {
        const file = pgFile.files?.[0];
        if (!file) return;
        const buf = await file.arrayBuffer();
        renderDigest(buf, file.name);
      });
    }
    updateFromText();
  }

  // 1. Mobile nav toggle (with Escape & outside-click dismissal)
  const toggle = document.querySelector("[data-nav-toggle]");
  const navLinks = document.querySelector("[data-nav-links]");
  if (toggle && navLinks) {
    const closeMobileNav = () => {
      navLinks.classList.remove("open");
      toggle.setAttribute("aria-expanded", "false");
    };
    toggle.addEventListener("click", () => {
      const open = navLinks.classList.toggle("open");
      toggle.setAttribute("aria-expanded", String(open));
    });
    navLinks.addEventListener("click", (e) => {
      if (e.target.closest("a, button")) closeMobileNav();
    });
    document.addEventListener("click", (e) => {
      if (!e.target.closest(".navbar")) closeMobileNav();
    });
    window.addEventListener("keydown", (e) => {
      if (e.key === "Escape") closeMobileNav();
    });
  }

  // 2. Scroll-reveal choreography
  const revealEls = document.querySelectorAll("[data-reveal]");
  if (!prefersReduced && revealEls.length && "IntersectionObserver" in window) {
    const io = new IntersectionObserver(
      (entries) => {
        entries.forEach((entry) => {
          if (entry.isIntersecting) {
            entry.target.classList.add("is-visible");
            io.unobserve(entry.target);
          }
        });
      },
      { threshold: 0.12 }
    );
    revealEls.forEach((el) => io.observe(el));
  } else {
    revealEls.forEach((el) => el.classList.add("is-visible"));
  }

  // 3. Kinetic glyph resolve on hero headline
  const kineticEl = document.querySelector("[data-kinetic]");
  if (kineticEl && !prefersReduced) {
    const final = kineticEl.textContent.trim();
    const glyphs = "∆◊○□×÷≡≈";
    let frame = 0;
    const totalFrames = 22;
    const timer = setInterval(() => {
      frame++;
      const progress = frame / totalFrames;
      kineticEl.textContent = final
        .split("")
        .map((ch, idx) => {
          if (ch === " " || ch === ".") return ch;
          if (idx / final.length < progress) return ch;
          return glyphs[Math.floor(Math.random() * glyphs.length)];
        })
        .join("");
      if (frame >= totalFrames) {
        kineticEl.textContent = final;
        clearInterval(timer);
      }
    }, 28);
  }

  // 4. Copy buttons (code blocks + inline value pills)
  const flashCopyFeedback = (el, text) => {
    const target = el.querySelector("[data-copy-label]") || el;
    if (!target.dataset.copyOrig) target.dataset.copyOrig = target.textContent;
    target.textContent = text;
    clearTimeout(Number(target.dataset.copyTimer || 0));
    target.dataset.copyTimer = String(setTimeout(() => {
      target.textContent = target.dataset.copyOrig;
    }, 1600));
  };

  document.querySelectorAll("[data-copy-btn]").forEach((btn) => {
    btn.addEventListener("click", async () => {
      const block = btn.closest(".code-block");
      const text = block?.querySelector("pre")?.textContent ?? "";
      if (!text) return;
      try {
        await navigator.clipboard.writeText(text.trim());
        flashCopyFeedback(btn, "Copied");
      } catch {
        flashCopyFeedback(btn, "Copy failed");
      }
    });
  });

  document.querySelectorAll("[data-copy-value]").forEach((btn) => {
    btn.addEventListener("click", async () => {
      const value = btn.getAttribute("data-copy-value") || "";
      if (!value) return;
      try {
        await navigator.clipboard.writeText(value);
        flashCopyFeedback(btn, "Copied");
      } catch {
        flashCopyFeedback(btn, "Copy failed");
      }
    });
  });

  // 6. Docs sidebar scroll-spy
  const docsSections = Array.from(document.querySelectorAll(".docs-section[id]"));
  const docsLinks = Array.from(document.querySelectorAll(".docs-nav a[href^='#']"));
  if (docsSections.length && docsLinks.length) {
    const updateDocsSpy = () => {
      const marker = window.innerHeight * 0.3;
      let activeId = docsSections[0].id;
      for (const sec of docsSections) {
        if (sec.getBoundingClientRect().top <= marker) {
          activeId = sec.id;
        }
      }
      docsLinks.forEach((link) => {
        link.classList.toggle("active", link.getAttribute("href") === `#${activeId}`);
      });
    };
    window.addEventListener("scroll", updateDocsSpy, { passive: true });
    updateDocsSpy();
  }

  // Fast zero-allocation triangle renderer (no ctx.save / ctx.restore overhead)
  const PALETTE_DARK = ["#ff3b9a", "#ffb829", "#15846e", "#f472b6", "#fb7185", "#ff66b2"];
  const PALETTE_LIGHT = ["#db2777", "#b45309", "#0f766e", "#e11d48", "#be185d", "#9333ea"];
  const PALETTE = PALETTE_DARK;
  const themeColor = (hex) => {
    if (currentTheme !== "light") return hex;
    if (hex === "#ffb829") return "#b45309";
    if (hex === "#ff3b9a") return "#db2777";
    if (hex === "#15846e") return "#0f766e";
    return hex;
  };

  function drawTriFast(ctx, x, y, r, rot, color, alpha) {
    const c = Math.cos(rot);
    const s = Math.sin(rot);
    const x1 = x + r * s;
    const y1 = y - r * c;
    const rx = r * 0.866;
    const ry = r * 0.5;
    const x2 = x + rx * c - ry * s;
    const y2 = y + rx * s + ry * c;
    const x3 = x - rx * c - ry * s;
    const y3 = y - rx * s + ry * c;

    ctx.globalAlpha = alpha;
    ctx.strokeStyle = color;
    ctx.beginPath();
    ctx.moveTo(x1, y1);
    ctx.lineTo(x2, y2);
    ctx.lineTo(x3, y3);
    ctx.closePath();
    ctx.stroke();
  }

  // 7. Ambient drifting field (subpages)
  const ambientCanvas = document.getElementById("ambient-canvas");
  if (ambientCanvas) {
    const actx = ambientCanvas.getContext("2d");
    let aw = window.innerWidth;
    let ah = window.innerHeight;
    const resizeAmbient = () => {
      const dpr = Math.min(window.devicePixelRatio || 1, 2);
      aw = window.innerWidth;
      ah = window.innerHeight;
      ambientCanvas.width = aw * dpr;
      ambientCanvas.height = ah * dpr;
      actx.setTransform(dpr, 0, 0, dpr, 0, 0);
    };
    resizeAmbient();
    window.addEventListener("resize", resizeAmbient);

    const stars = Array.from({ length: 85 }, (_, i) => ({
      x: Math.random() * aw,
      y: Math.random() * ah,
      r: 2 + Math.random() * 4.5,
      rot: Math.random() * Math.PI * 2,
      vrot: (Math.random() - 0.5) * 0.004,
      vx: (Math.random() - 0.5) * 0.12,
      vy: (Math.random() - 0.5) * 0.12,
      color: PALETTE[i % PALETTE.length],
      alpha: 0.12 + Math.random() * 0.22,
    }));

    const renderAmbient = () => {
      actx.clearRect(0, 0, aw, ah);
      actx.lineWidth = 0.95;
      for (const s of stars) {
        if (!prefersReduced) {
          s.x = (s.x + s.vx + aw) % aw;
          s.y = (s.y + s.vy + ah) % ah;
          s.rot += s.vrot;
        }
        drawTriFast(actx, s.x, s.y, s.r, s.rot, themeColor(s.color), s.alpha);
      }
      if (!prefersReduced) requestAnimationFrame(renderAmbient);
    };
    renderAmbient();
  }

  // 8. UNIFIED CONTINUOUS SCROLL-MORPHING STAGE (index.html)
  const stageCanvas = document.getElementById("stage-canvas");
  if (stageCanvas) {
    const ctx = stageCanvas.getContext("2d");
    let W = window.innerWidth;
    let H = window.innerHeight;
    const pointer = { x: 0.5, y: 0.5, active: false };
    let pulse = { x: 0.5, y: 0.5, r: 0, strength: 0 };
    let activeRoute = "direct";
    let dropActive = false;
    let continuousScene = 0; // smooth float 0..5

    const resizeStage = () => {
      const dpr = Math.min(window.devicePixelRatio || 1, 2);
      W = window.innerWidth;
      H = window.innerHeight;
      stageCanvas.width = W * dpr;
      stageCanvas.height = H * dpr;
      ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    };
    resizeStage();
    window.addEventListener("resize", resizeStage);

    window.addEventListener("mousemove", (e) => {
      pointer.x = e.clientX / W;
      pointer.y = e.clientY / H;
      pointer.active = true;
    });
    window.addEventListener("mouseleave", () => {
      pointer.active = false;
    });
    window.addEventListener("click", (e) => {
      if (e.target.closest("a, button")) return;
      pulse = { x: e.clientX / W, y: e.clientY / H, r: 0.01, strength: 1 };
    });

    const sceneEls = Array.from(document.querySelectorAll("[data-scene]"));
    const railDots = Array.from(document.querySelectorAll("[data-rail-dot]"));
    const railCurrent = document.querySelector("[data-rail-current]");

    const updateScrollState = () => {
      const mid = window.innerHeight * 0.45;
      const centers = sceneEls.map((el) => {
        const r = el.getBoundingClientRect();
        return r.top + r.height * 0.5;
      });

      // Continuous interpolation between adjacent scene centers
      let f = 0;
      for (let i = 0; i < centers.length - 1; i++) {
        if (mid >= centers[i] && mid <= centers[i + 1]) {
          const span = Math.max(1, centers[i + 1] - centers[i]);
          f = i + (mid - centers[i]) / span;
          break;
        }
        if (mid > centers[centers.length - 1]) {
          f = centers.length - 1;
        }
      }
      continuousScene = Math.max(0, Math.min(centers.length - 1, f));
      const nearest = Math.round(continuousScene);
      railDots.forEach((dot, idx) => dot.classList.toggle("active", idx === nearest));
      if (railCurrent) railCurrent.textContent = String(nearest + 1).padStart(2, "0");
    };
    window.addEventListener("scroll", updateScrollState, { passive: true });
    updateScrollState();

    railDots.forEach((dot, idx) => {
      dot.addEventListener("click", () => {
        sceneEls[idx]?.scrollIntoView({ behavior: "smooth", block: "center" });
      });
    });

    // Route & drop controls
    const routeData = {
      direct: {
        kicker: "Direct first",
        title: "Direct device-to-device QUIC.",
        body: "Files travel directly between devices over authenticated TLS 1.3 with X25519MLKEM768. Direct transfers require no hosted file storage.",
        telemetry: "PATH: DIRECT UDP  ·  HANDSHAKE: X25519MLKEM768  ·  OFFLINE: ENCRYPTED OUTBOX",
      },
      outbox: {
        kicker: "Offline delivery",
        title: "Send now. Read later.",
        body: "A temporary encrypted inbox lets registered users collect direct messages even after the sender goes offline. Direct-only chats retry from your device.",
        telemetry: "Encrypted inbox · Up to 7 days",
      },
      relay: {
        kicker: "Live relay fallback",
        title: "A route across different networks.",
        body: "If a direct route is unavailable, the apps can use Iroh’s live relay or a compatible relay you configure. It forwards encrypted traffic while both devices are reachable.",
        telemetry: "Live forwarding · Configurable relay",
      },
    };

    const routeBtns = Array.from(document.querySelectorAll("[data-route-btn]"));
    const rKicker = document.querySelector("[data-route-kicker]");
    const rTitle = document.querySelector("[data-route-title]");
    const rBody = document.querySelector("[data-route-body]");
    const rTel = document.querySelector("[data-route-telemetry]");
    const selectRoute = (btn) => {
      const key = btn.getAttribute("data-route-btn");
      const data = routeData[key];
      if (!data) return;
      activeRoute = key;
      routeBtns.forEach((b) => b.setAttribute("aria-selected", String(b === btn)));
      if (rKicker) rKicker.textContent = data.kicker;
      if (rTitle) rTitle.textContent = data.title;
      if (rBody) rBody.textContent = data.body;
      if (rTel) rTel.textContent = data.telemetry;
    };
    routeBtns.forEach((btn, idx) => {
      btn.addEventListener("click", () => selectRoute(btn));
      btn.addEventListener("keydown", (e) => {
        if (e.key !== "ArrowRight" && e.key !== "ArrowLeft") return;
        e.preventDefault();
        const nextIdx = e.key === "ArrowRight"
          ? (idx + 1) % routeBtns.length
          : (idx - 1 + routeBtns.length) % routeBtns.length;
        routeBtns[nextIdx].focus();
        selectRoute(routeBtns[nextIdx]);
      });
    });

    const dropBtn = document.querySelector("[data-simulate-drop]");
    const streamTel = document.querySelector("[data-stream-telemetry]");
    if (dropBtn) {
      dropBtn.addEventListener("click", () => {
        if (dropActive) return;
        dropActive = true;
        const origLabel = dropBtn.textContent;
        dropBtn.disabled = true;
        dropBtn.textContent = "Simulating drop · Verifying prefix…";
        if (streamTel) streamTel.textContent = "SIGNAL LOST · VERIFYING PREFIX (62%) · RESUMING";
        setTimeout(() => {
          dropActive = false;
          dropBtn.disabled = false;
          dropBtn.textContent = origLabel;
          if (streamTel) streamTel.textContent = "RESUMED · 0 BYTES WASTED · SHA-256 VERIFIED · 0x01";
        }, 2600);
      });
    }

    const N = 2400;
    const pts = [];
    const cols = 20;
    const rows = 12;

    for (let i = 0; i < N; i++) {
      const cluster = i % 5;
      let s0x = 0.72;
      let s0y = 0.5;
      if (cluster <= 1) {
        const a = Math.random() * Math.PI * 2;
        const r = Math.pow(Math.random(), 0.56) * 0.14;
        s0x = 0.65 + Math.cos(a) * r * 0.9;
        s0y = 0.48 + Math.sin(a) * r * 1.45;
      } else if (cluster <= 3) {
        const a = Math.random() * Math.PI * 2;
        const r = Math.pow(Math.random(), 0.56) * 0.14;
        s0x = 0.79 + Math.cos(a) * r * 0.9;
        s0y = 0.5 + Math.sin(a) * r * 1.45;
      } else {
        const t = Math.random() * Math.PI * 2;
        s0x = 0.72 + Math.cos(t) * 0.16 + (Math.random() - 0.5) * 0.04;
        s0y = 0.5 + Math.sin(t * 2) * 0.11 + (Math.random() - 0.5) * 0.05;
      }

      const fold = Math.sin(s0x * 18 + s0y * 14) * 0.015;
      s0x += fold;
      s0y -= fold * 0.7;

      const idx2 = i % (cols * rows);
      const gx = (idx2 % cols) - cols / 2 + 0.5;
      const gy = Math.floor(idx2 / cols) - rows / 2 + 0.5;
      const gz = (Math.floor(i / (cols * rows)) - 4.5) * 0.015;
      const z = 0.3 + Math.random() * 0.7;

      pts.push({
        x: s0x,
        y: s0y,
        vx: 0,
        vy: 0,
        s0x,
        s0y,
        role1: i % 10,
        a1: Math.random() * Math.PI * 2,
        r1: Math.pow(Math.random(), 0.6) * 0.06,
        u1: Math.random(),
        gx,
        gy,
        gz,
        lane3: i % 5,
        u3: (i / N + Math.random() * 0.02) % 1,
        ring4: i % 3,
        angle4: (i / N) * Math.PI * 2 * 7,
        z,
        phase: Math.random() * Math.PI * 2,
        speed: 0.4 + Math.random() * 0.8,
        size: (1.1 + Math.random() * 2.2) * (0.65 + z * 0.45),
        rot: Math.random() * Math.PI * 2,
        vrot: (Math.random() - 0.5) * 0.018,
        color: PALETTE[Math.floor(Math.random() * PALETTE.length)],
        alpha: 0.25 + z * 0.7,
      });
    }

    const anchors = pts.slice(0, 120);
    const links = [];
    for (let i = 0; i < anchors.length; i++) {
      for (let j = i + 1; j < anchors.length; j++) {
        if (Math.hypot(anchors[i].s0x - anchors[j].s0x, anchors[i].s0y - anchors[j].s0y) < 0.055 && links.length < 160) {
          links.push([anchors[i], anchors[j]]);
        }
      }
    }

    const getTarget = (p, sceneIdx, time, isMobile, cxOffset) => {
      if (sceneIdx === 0) {
        const breathe = 1 + Math.sin(time * 0.5) * 0.015;
        const baseX = isMobile ? p.s0x - 0.22 : p.s0x;
        const cx = isMobile ? 0.5 : 0.72;
        return [
          cx + (baseX - cx) * breathe + Math.sin(time * p.speed + p.phase) * 0.006 * p.z,
          0.49 + (p.s0y - 0.49) * breathe + Math.cos(time * p.speed + p.phase * 1.2) * 0.006 * p.z,
          p.color,
          p.alpha,
        ];
      }
      if (sceneIdx === 1) {
        const ax = isMobile ? 0.2 : 0.52;
        const bx = isMobile ? 0.8 : 0.9;
        const ay = 0.52;
        const my = activeRoute === "direct" ? 0.52 : activeRoute === "outbox" ? 0.24 : 0.8;
        if (p.role1 < 2) {
          return [ax + Math.cos(p.a1 + time * 0.3) * p.r1, ay + Math.sin(p.a1 + time * 0.3) * p.r1 * 1.3, "#ff3b9a", p.alpha];
        }
        if (p.role1 < 4) {
          return [bx + Math.cos(p.a1 - time * 0.3) * p.r1, ay + Math.sin(p.a1 - time * 0.3) * p.r1 * 1.3, "#15846e", p.alpha];
        }
        const u = p.u1;
        const inv = 1 - u;
        const col = activeRoute !== "direct" && Math.abs(u - 0.5) < 0.08 ? "#ffb829" : p.color;
        return [
          inv * inv * ax + 2 * inv * u * ((ax + bx) * 0.5) + u * u * bx,
          inv * inv * ay + 2 * inv * u * my + u * u * ay + Math.sin(u * Math.PI) * (p.z - 0.5) * 0.04,
          col,
          p.alpha,
        ];
      }
      if (sceneIdx === 2) {
        const ang = time * 0.35;
        const rx = p.gx * 0.015 * Math.cos(ang) - p.gz * Math.sin(ang);
        const rz = p.gx * 0.015 * Math.sin(ang) + p.gz * Math.cos(ang);
        const wave = Math.sin(Math.hypot(p.gx, p.gy) * 0.45 - time * 2.4);
        const col = wave > 0.35 ? "#ffb829" : wave > -0.2 ? "#ff3b9a" : "#15846e";
        return [cxOffset + rx, 0.5 + p.gy * 0.022 + rz * 0.45 + wave * 0.008, col, 0.28 + (wave + 1) * 0.35];
      }
      if (sceneIdx === 3) {
        const startX = isMobile ? 0.08 : 0.48;
        const spanX = isMobile ? 0.84 : 0.46;
        const col = dropActive && p.u3 <= 0.62 ? "#ffb829" : p.color;
        const alp = dropActive && p.u3 <= 0.62 ? 0.26 : p.alpha;
        return [startX + p.u3 * spanX, 0.5 + Math.sin(p.u3 * 9 + time * 1.8 + p.lane3 * 1.25) * 0.16, col, alp];
      }
      if (sceneIdx === 4) {
        const rad = [0.08, 0.14, 0.2][p.ring4];
        const spd = [0.6, -0.4, 0.25][p.ring4];
        const a = p.angle4 + time * spd;
        return [cxOffset + Math.cos(a) * rad * 0.9, 0.5 + Math.sin(a) * rad * 1.35, ["#ffb829", "#ff3b9a", "#15846e"][p.ring4], p.alpha];
      }
      return [
        (p.s0x * 1.3 - 0.15 + Math.sin(time * 0.3 + p.phase) * 0.02) % 1,
        (p.s0y * 1.2 - 0.1 + Math.cos(time * 0.3 + p.phase) * 0.02) % 1,
        p.color,
        p.alpha * 0.22,
      ];
    };

    let t = 0;
    const renderStage = () => {
      if (!prefersReduced) t += 0.012;
      ctx.clearRect(0, 0, W, H);

      if (pulse.strength > 0.01) {
        pulse.r += 0.016;
        pulse.strength *= 0.94;
      }

      const isMobile = W < 960;
      const cxOffset = isMobile ? 0.5 : 0.72;
      const mobileDim = isMobile ? 0.38 : 1.0;
      const sA = Math.floor(continuousScene);
      const sB = Math.min(5, sA + 1);
      const frac = continuousScene - sA;

      // Scene 0 weft filaments fade out smoothly as you scroll into Scene 1
      if (continuousScene < 1) {
        ctx.lineWidth = 0.65;
        ctx.strokeStyle = "#ff3b9a";
        ctx.globalAlpha = 0.13 * (1 - continuousScene) * mobileDim;
        ctx.beginPath();
        for (const [a, b] of links) {
          ctx.moveTo(a.x * W, a.y * H);
          ctx.lineTo(b.x * W, b.y * H);
        }
        ctx.stroke();
      }

      // Scene 3 checkpoint vertical hairline when drop simulation is active
      if (dropActive && continuousScene > 2.4 && continuousScene < 3.6) {
        const startX = isMobile ? 0.08 : 0.48;
        const spanX = isMobile ? 0.84 : 0.46;
        const cx = (startX + 0.62 * spanX) * W;
        ctx.lineWidth = 1;
        ctx.strokeStyle = "#ffb829";
        ctx.globalAlpha = 0.55;
        ctx.beginPath();
        ctx.moveTo(cx, H * 0.28);
        ctx.lineTo(cx, H * 0.72);
        ctx.stroke();
      }

      ctx.lineWidth = 0.95;
      for (let i = 0; i < N; i++) {
        const p = pts[i];
        if (!prefersReduced) {
          p.u1 = (p.u1 + 0.003 * p.z) % 1;
          if (!dropActive || p.u3 > 0.62) p.u3 = (p.u3 + 0.0022 * p.z) % 1;
        }

        const [ax, ay, colA, alpA] = getTarget(p, sA, t, isMobile, cxOffset);
        const [bx, by, colB, alpB] = sA === sB ? [ax, ay, colA, alpA] : getTarget(p, sB, t, isMobile, cxOffset);

        const tx = ax + (bx - ax) * frac;
        const ty = ay + (by - ay) * frac;
        const col = frac > 0.5 ? colB : colA;
        const alp = (alpA + (alpB - alpA) * frac) * mobileDim;

        if (prefersReduced) {
          p.x = tx;
          p.y = ty;
        } else {
          p.vx += (tx - p.x) * 0.075;
          p.vy += (ty - p.y) * 0.075;

          if (pointer.active) {
            const dx = p.x - pointer.x;
            const dy = p.y - pointer.y;
            const dist = Math.hypot(dx, dy);
            if (dist < 0.14 && dist > 0.001) {
              const f = ((0.14 - dist) / 0.14) * 0.004 * p.z;
              p.vx += (dx / dist) * f;
              p.vy += (dy / dist) * f;
            }
          }

          if (pulse.strength > 0.02) {
            const dx = p.x - pulse.x;
            const dy = p.y - pulse.y;
            const dist = Math.hypot(dx, dy);
            if (Math.abs(dist - pulse.r) < 0.06 && dist > 0.001) {
              const f = 0.012 * pulse.strength * p.z;
              p.vx += (dx / dist) * f;
              p.vy += (dy / dist) * f;
            }
          }

          p.vx *= 0.84;
          p.vy *= 0.84;
          p.x += p.vx;
          p.y += p.vy;
          p.rot += p.vrot;
        }

        drawTriFast(ctx, p.x * W, p.y * H, p.size, p.rot, themeColor(col), alp);
      }

      if (!prefersReduced) requestAnimationFrame(renderStage);
    };
    renderStage();
  }
})();
