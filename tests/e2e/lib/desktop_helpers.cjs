"use strict";

const { spawn } = require("node:child_process");
const { once } = require("node:events");
const { existsSync, mkdirSync, mkdtempSync, readdirSync, rmSync, statSync, writeFileSync } = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const assert = require("node:assert/strict");

const REPO_ROOT = path.resolve(__dirname, "../../..");
const DEFAULT_TMP_BASE = path.join(REPO_ROOT, "target", "e2e-tmp");

function resolvePlaywright() {
  const candidates = [
    process.env.NODE_PATH,
    path.join(os.homedir(), ".cache/codex-runtimes/codex-primary-runtime/dependencies/node/node_modules"),
  ].filter(Boolean);
  const resolved = require.resolve("playwright", { paths: [...candidates, ...module.paths] });
  return require(resolved);
}

function resolveChromium() {
  if (process.env.CHROMIUM && existsSync(process.env.CHROMIUM)) return process.env.CHROMIUM;
  const cacheDir = path.join(os.homedir(), ".cache/ms-playwright");
  if (existsSync(cacheDir)) {
    const dirs = readdirSync(cacheDir)
      .filter((d) => d.startsWith("chromium_headless_shell-"))
      .sort()
      .reverse();
    for (const d of dirs) {
      const bin = path.join(cacheDir, d, "chrome-headless-shell-linux64/chrome-headless-shell");
      if (existsSync(bin)) return bin;
    }
    const fullDirs = readdirSync(cacheDir)
      .filter((d) => d.startsWith("chromium-"))
      .sort()
      .reverse();
    for (const d of fullDirs) {
      const bin = path.join(cacheDir, d, "chrome-linux64/chrome");
      if (existsSync(bin)) return bin;
    }
  }
  return undefined;
}

function resolveDesktopBinary(profile = "debug") {
  const exe = process.platform === "win32" ? "syzweft-desktop.exe" : "syzweft-desktop";
  return path.join(REPO_ROOT, "target", profile, exe);
}

const CHROMIUM_ARGS = [
  "--use-fake-device-for-media-stream",
  "--use-fake-ui-for-media-stream",
  "--mute-audio",
  "--no-sandbox",
];

/**
 * Dual-layer HOOKS registry per TEST_INFRA.md.
 * In `full` mode: uses data-testid + WAI-ARIA only (strict opaque-box contract).
 * In `baseline` mode: falls back to current prototype selectors for diagnostic runs.
 */
const HOOKS = {
  "app-shell": { testid: "app-shell", baseline: ".app-shell" },
  "nav-rail": { testid: "nav-rail", aria: (p) => p.getByRole("navigation"), baseline: ".nav-list" },
  "nav-calls": { testid: "nav-calls", aria: (p) => p.getByRole("button", { name: /^calls$/i }), baseline: '[data-filter="calls"]' },
  "unlock-screen": { testid: "unlock-screen", baseline: "#chat-unlock" },
  "passphrase-input": {
    aria: (p) => p.getByLabel(/device passphrase/i),
    baseline: "#chat-pass",
  },
  "confirm-input": {
    aria: (p) => p.getByLabel(/confirm passphrase/i),
    baseline: "#chat-confirm",
  },
  "passphrase-meter": { testid: "passphrase-meter", baseline: "#chat-pass-meter" },
  "reveal-passphrase": {
    aria: (p) => p.getByRole("button", { name: /^(show|hide)$/i }),
    baseline: "#chat-reveal",
  },
  "unlock-submit": {
    testid: "unlock-submit",
    aria: (p) => p.locator("[data-testid='unlock-screen'] button[type='submit']").first(),
    baseline: "#chat-unlock-submit",
  },
  "unlock-error": {
    aria: (p) => p.locator("[data-testid='unlock-screen'] [role='alert']").first(),
    baseline: "#chat-unlock-error",
  },
  "connection-settings": {
    testid: "connection-settings",
    aria: (p) => p.getByText(/connection settings/i),
    baseline: ".chat-network-setting summary",
  },
  "direct-checkbox": {
    aria: (p) => p.getByLabel(/direct connections only/i),
    baseline: "#chat-direct",
  },
  "relay-url-input": {
    aria: (p) => p.getByLabel(/custom https relay/i),
    baseline: "#chat-relay-url",
  },
  "network-status": { testid: "network-status", baseline: "#chat-network-status" },
  "network-details": { testid: "network-details", baseline: "#chat-network-status" },
  "chat-list": { testid: "chat-list", baseline: "#chat-contacts" },
  "chat-row": { testid: "chat-row", baseline: "#chat-contacts > button, #chat-contacts > .self-row" },
  "unread-badge": { testid: "unread-badge", baseline: ".unread-badge" },
  "filter-unread": { testid: "filter-unread", aria: (p) => p.getByRole("button", { name: /^unread$/i }), baseline: '[data-filter="unread"]' },
  "chat-search": { testid: "chat-search", aria: (p) => p.getByPlaceholder(/search chats/i), baseline: "#chat-search" },
  "new-chat-btn": { testid: "new-chat-btn", baseline: "#chat-new-menu summary" },
  "scan-qr-btn": { testid: "scan-qr-btn", aria: (p) => p.getByRole("button", { name: /scan qr/i }), baseline: "#chat-scan" },
  "share-invite-panel": { testid: "share-invite-panel", baseline: "#chat-share-dialog" },
  "invite-qr": { testid: "invite-qr", baseline: "#chat-share-qr" },
  "add-contact-panel": { testid: "add-contact-panel", baseline: "#chat-pair" },
  "group-create-panel": { testid: "group-create-panel", baseline: "#chat-group-create" },
  "thread-panel": { testid: "thread-panel", baseline: "#chat-thread" },
  "thread-header": { testid: "thread-header", baseline: ".thread-header" },
  "thread-options": { testid: "thread-options", aria: (p) => p.getByRole("button", { name: /chat options/i }), baseline: "#chat-thread-menu summary" },
  "open-shared-media": { testid: "open-shared-media", aria: (p) => p.getByRole("button", { name: /shared media/i }), baseline: "#chat-shared" },
  "voice-call-btn": { testid: "voice-call-btn", aria: (p) => p.getByRole("button", { name: /voice call/i }), baseline: "#chat-voice-call" },
  "video-call-btn": { testid: "video-call-btn", aria: (p) => p.getByRole("button", { name: /video call/i }), baseline: "#chat-video-call" },
  "message-stream": { testid: "message-stream", aria: (p) => p.getByRole("log"), baseline: "#chat-log" },
  "message-item": { testid: "message-item", baseline: "#chat-log .msg" },
  "message-body": { testid: "message-body", baseline: "#chat-log .msg .msg-text, #chat-log .msg" },
  "message-timestamp": { testid: "message-timestamp", baseline: "#chat-log .msg time" },
  "delivery-status": { testid: "delivery-status", baseline: "#chat-log .msg .chat-receipt, #chat-log .msg .delivery" },
  "message-actions": { testid: "message-actions", baseline: "#chat-log .msg .msg-more" },
  "reaction-picker": { testid: "reaction-picker", baseline: "#chat-reaction-choices" },
  "message-reactions": { testid: "message-reactions", baseline: "#chat-log .reactions" },
  "message-select-toggle": { testid: "message-select-toggle", baseline: "#chat-message-select" },
  "multi-select-bar": { testid: "multi-select-bar" },
  "reply-quote": { testid: "reply-quote", baseline: "#chat-log .reply-quote" },
  "scroll-to-latest": {
    testid: "scroll-to-latest",
    aria: (p) => p.getByRole("button", { name: /scroll to bottom|jump to latest/i }),
    baseline: "#chat-scroll-bottom",
  },
  "blocked-banner": { testid: "blocked-banner", baseline: "#chat-blocked-banner" },
  "group-inactive-banner": { testid: "group-inactive-banner", baseline: "#chat-group-inactive" },
  "composer-form": { testid: "composer-form", baseline: "#chat-send" },
  "composer-attach": { testid: "composer-attach", aria: (p) => p.getByRole("button", { name: /attach file/i }), baseline: "#chat-attach" },
  "composer-input": {
    testid: "composer-input",
    aria: (p) => p.getByPlaceholder(/write a message|message/i),
    baseline: "#chat-text",
  },
  "composer-mic": {
    testid: "composer-mic",
    aria: (p) => p.getByRole("button", { name: /record/i }),
    baseline: "#chat-voice-note",
  },
  "composer-send": {
    testid: "composer-send",
    aria: (p) => p.getByRole("button", { name: /^send$/i }),
    baseline: "#chat-send .send-action",
  },
  "attachment-preview-strip": { testid: "attachment-preview-strip", baseline: "#chat-review" },
  "reply-draft": { testid: "reply-draft", baseline: "#chat-reply-draft" },
  "voice-recorder": { testid: "voice-recorder", baseline: ".recording" },
  "voice-player": { testid: "voice-player", baseline: ".voice-bar" },
  "voice-waveform": { testid: "voice-waveform", baseline: ".wave" },
  "media-lightbox": { testid: "media-lightbox", baseline: ".lightbox" },
  "transfer-list": { testid: "transfer-list", baseline: "#chat-transfers" },
  "transfer-item": { testid: "transfer-item", baseline: "#chat-transfers" },
  "transfer-cancel": { testid: "transfer-cancel", baseline: ".transfer-cancel" },
  "settings-view": { testid: "settings-view", baseline: "#chat-preferences" },
  "settings-group": { testid: "settings-group", baseline: ".settings-list" },
  "profile-view": { testid: "profile-view", baseline: "#chat-my-profile-dialog" },
  "privacy-view": { testid: "privacy-view", baseline: "#chat-privacy-dialog" },
  "blocked-view": { testid: "blocked-view", baseline: "#chat-blocked-dialog" },
  "shared-media-view": { testid: "shared-media-view", baseline: "#chat-library" },
  "calls-view": { testid: "calls-view", baseline: '[data-filter="calls"]' },
  "call-row": { testid: "call-row", baseline: ".call-card" },
  "call-card": { testid: "call-card", baseline: ".call-card" },
  "contact-profile-view": { testid: "contact-profile-view", baseline: "#chat-contact-profile-dialog" },
  "group-info-view": { testid: "group-info-view", baseline: "#chat-group-dialog" },
  "tools-view": { testid: "tools-view", baseline: "#view-send" },
  "call-panel": {
    testid: "call-panel",
    aria: (p) => p.locator("dialog[open]:has([data-ui='status']), [role='dialog']:has([data-ui='status'])").first(),
    baseline: ".media-panel",
  },
  "call-timer": { aria: (p) => p.locator("[data-ui='timer']") },
  "call-status": { aria: (p) => p.locator("[data-ui='status']") },
  "call-primary": { aria: (p) => p.locator("[data-ui='primary']") },
  "call-mute": { aria: (p) => p.locator("[data-ui='mute']") },
  "call-camera": { aria: (p) => p.locator("[data-ui='camera']") },
  "call-close": { aria: (p) => p.locator("[data-ui='close']") },
};

async function locate(page, key, mode = "full") {
  const def = HOOKS[key];
  if (!def) throw new Error(`Unknown HOOKS key: ${key}`);
  if (def.testid) {
    const loc = page.locator(`[data-testid="${def.testid}"]`);
    if ((await loc.count()) > 0) return loc;
  }
  if (def.aria) {
    const loc = def.aria(page);
    if ((await loc.count()) > 0) return loc;
  }
  if (mode === "baseline" && def.baseline) {
    return page.locator(def.baseline);
  }
  if (def.testid) return page.locator(`[data-testid="${def.testid}"]`);
  return def.aria ? def.aria(page) : page.locator('[data-testid="__missing_full_hook__"]');
}

class TestCluster {
  constructor({ profile = "debug", mode = "full", screenshotsDir = null, browser = null }) {
    this.profile = profile;
    this.mode = mode;
    this.screenshotsDir = screenshotsDir;
    this.browser = browser;
    mkdirSync(DEFAULT_TMP_BASE, { recursive: true });
    this.root = mkdtempSync(path.join(DEFAULT_TMP_BASE, "desk-"));
    this.children = [];
    this.contexts = [];
    this.errors = [];
  }

  async spawnPeer(name, { viewport = { width: 1280, height: 800 }, colorScheme = "dark", permissions = null } = {}) {
    const bin = resolveDesktopBinary(this.profile);
    if (!existsSync(bin)) {
      throw new Error(`Missing syzweft-desktop binary at ${bin}`);
    }
    const stateDir = path.join(this.root, name);
    mkdirSync(stateDir, { recursive: true });

    const child = spawn(bin, ["--no-open", "--port", "0", "--state", stateDir], {
      stdio: ["ignore", "pipe", "pipe"],
    });
    this.children.push(child);

    const url = await new Promise((resolve, reject) => {
      let buf = "";
      const cleanupListeners = () => {
        clearTimeout(timer);
        child.stdout.off("data", onData);
        child.off("exit", onExit);
      };
      const onData = (chunk) => {
        buf += chunk.toString("utf8");
        const m = buf.match(/listening on (http:\/\/127\.0\.0\.1:\d+\/)/);
        if (m) {
          cleanupListeners();
          resolve(m[1]);
        }
      };
      const onExit = (code, sig) => {
        cleanupListeners();
        reject(new Error(`${name} syzweft-desktop exited prematurely (code=${code}, sig=${sig})`));
      };
      const timer = setTimeout(() => {
        cleanupListeners();
        reject(new Error(`Timeout waiting for ${name} syzweft-desktop stdout`));
      }, 20000);
      child.stdout.on("data", onData);
      child.once("exit", onExit);
    });

    const context = await this.browser.newContext({ viewport, colorScheme });
    if (permissions) {
      await context.grantPermissions(permissions, { origin: new URL(url).origin });
    }
    this.contexts.push(context);
    const page = await context.newPage();
    page.on("pageerror", (err) => this.errors.push(`${name}: ${err.message}`));
    page.setDefaultTimeout(20000);
    await page.goto(url, { waitUntil: "domcontentloaded" });
    const token = await page.evaluate(() => (typeof TOKEN === "string" ? TOKEN : null)).catch(() => null);

    return { name, stateDir, url, token, child, context, page, viewport };
  }

  async restartPeer(peer, opts = {}) {
    if (peer.context) await peer.context.close().catch(() => {});
    if (peer.child && peer.child.exitCode === null && peer.child.signalCode === null) {
      peer.child.kill("SIGTERM");
      await once(peer.child, "exit").catch(() => {});
    }
    const bin = resolveDesktopBinary(this.profile);
    const child = spawn(bin, ["--no-open", "--port", "0", "--state", peer.stateDir], {
      stdio: ["ignore", "pipe", "pipe"],
    });
    this.children.push(child);
    const url = await new Promise((resolve, reject) => {
      let buf = "";
      const cleanupListeners = () => {
        clearTimeout(timer);
        child.stdout.off("data", onData);
        child.off("exit", onExit);
      };
      const onData = (chunk) => {
        buf += chunk.toString("utf8");
        const m = buf.match(/listening on (http:\/\/127\.0\.0\.1:\d+\/)/);
        if (m) {
          cleanupListeners();
          resolve(m[1]);
        }
      };
      const onExit = (code, sig) => {
        cleanupListeners();
        reject(new Error(`${peer.name} syzweft-desktop exited prematurely during restart (code=${code}, sig=${sig})`));
      };
      const timer = setTimeout(() => {
        cleanupListeners();
        reject(new Error(`Timeout restarting ${peer.name}`));
      }, 20000);
      child.stdout.on("data", onData);
      child.once("exit", onExit);
    });
    const vp = opts.viewport || peer.viewport || { width: 1280, height: 800 };
    const context = await this.browser.newContext({
      viewport: vp,
      colorScheme: opts.colorScheme || "dark",
    });
    this.contexts.push(context);
    const page = await context.newPage();
    page.on("pageerror", (err) => this.errors.push(`${peer.name}: ${err.message}`));
    page.setDefaultTimeout(20000);
    await page.goto(url, { waitUntil: "domcontentloaded" });
    const token = await page.evaluate(() => (typeof TOKEN === "string" ? TOKEN : null)).catch(() => null);
    peer.url = url;
    peer.token = token;
    peer.child = child;
    peer.context = context;
    peer.page = page;
    peer.viewport = vp;
    return peer;
  }

  async unlockNewPeer(peer, passphrase, { directOnly = true, relayUrl = "" } = {}) {
    const { page } = peer;
    const passLoc = await locate(page, "passphrase-input", this.mode);
    await passLoc.waitFor({ state: "visible" });
    const confLoc = await locate(page, "confirm-input", this.mode);
    await confLoc.waitFor({ state: "visible" });

    if (directOnly || relayUrl) {
      const connSummary = await locate(page, "connection-settings", this.mode);
      if (await connSummary.isVisible()) {
        await connSummary.click();
      }
      if (directOnly) {
        const directBox = await locate(page, "direct-checkbox", this.mode);
        if (!(await directBox.isChecked())) await directBox.check();
      }
      if (relayUrl) {
        const relayInput = await locate(page, "relay-url-input", this.mode);
        await relayInput.fill(relayUrl);
      }
    }

    await passLoc.fill(passphrase);
    await confLoc.fill(passphrase);
    const submit = await locate(page, "unlock-submit", this.mode);
    await submit.click();
    const list = await locate(page, "chat-list", this.mode);
    await list.waitFor({ state: "visible" });
  }

  async unlockExistingPeer(peer, passphrase) {
    const { page } = peer;
    const passLoc = await locate(page, "passphrase-input", this.mode);
    await passLoc.waitFor({ state: "visible" });
    await passLoc.fill(passphrase);
    const submit = await locate(page, "unlock-submit", this.mode);
    await submit.click();
    const list = await locate(page, "chat-list", this.mode);
    await list.waitFor({ state: "visible" });
  }

  async apiCall(peer, endpoint, body = null) {
    return peer.page.evaluate(
      async ({ endpoint, body }) => {
        const res = await fetch(endpoint, {
          method: body === null ? "GET" : "POST",
          headers: {
            "X-Syzweft-Token": TOKEN,
            ...(body !== null ? { "Content-Type": "application/json" } : {}),
          },
          body: body !== null ? JSON.stringify(body) : undefined,
        });
        const text = await res.text();
        let data = null;
        try {
          data = text ? JSON.parse(text) : null;
        } catch {
          data = text;
        }
        return { status: res.status, ok: res.ok, data };
      },
      { endpoint, body }
    );
  }

  async pairPeers(alice, bob, bobLabelForAlice = "Alice", aliceLabelForBob = "") {
    const shareRes = await this.apiCall(alice, "/api/chat", { action: "share_invite" });
    assert.equal(shareRes.status, 200, `share_invite failed: ${JSON.stringify(shareRes)}`);
    const link = shareRes.data.link;
    assert.ok(link && link.startsWith("syzweft://invite/"), `invalid invite link: ${link}`);

    const pairRes = await this.apiCall(bob, "/api/chat", {
      action: "pair",
      invite: link,
      label: bobLabelForAlice,
    });
    assert.equal(pairRes.status, 200, `pair failed: ${JSON.stringify(pairRes)}`);
    // Wait until both snapshots reflect each other
    const deadline = Date.now() + 15000;
    let aliceSnap, bobSnap;
    while (Date.now() < deadline) {
      aliceSnap = (await this.apiCall(alice, "/api/chat", { action: "snapshot" })).data;
      bobSnap = (await this.apiCall(bob, "/api/chat", { action: "snapshot" })).data;
      const aHasB = aliceSnap.contacts?.some((c) => c.id === bobSnap.device_id);
      const bHasA = bobSnap.contacts?.some((c) => c.id === aliceSnap.device_id);
      if (aHasB && bHasA) {
        if (aliceLabelForBob) {
          const renRes = await this.apiCall(alice, "/api/chat", {
            action: "rename",
            peer: bobSnap.device_id,
            label: aliceLabelForBob,
          });
          assert.equal(renRes.status, 200, `rename failed: ${JSON.stringify(renRes)}`);
        }
        await alice.page.evaluate(() => typeof refreshChat === "function" && refreshChat()).catch(() => {});
        await bob.page.evaluate(() => typeof refreshChat === "function" && refreshChat()).catch(() => {});
        return { link, aliceId: aliceSnap.device_id, bobId: bobSnap.device_id };
      }
      await new Promise((r) => setTimeout(r, 150));
    }
    throw new Error("Timed out waiting for pair sync between peers");
  }

  async openChatByLabel(peer, labelSubstring) {
    const { page } = peer;
    const row = page
      .locator('[data-testid="chat-row"], #chat-contacts > button, #chat-contacts > .self-row')
      .filter({ hasText: labelSubstring })
      .first();
    await row.waitFor({ state: "visible" });
    await row.click();
    const input = await locate(page, "composer-input", this.mode);
    await input.waitFor({ state: "visible" });
  }

  async sendMessageUI(peer, text) {
    const { page } = peer;
    const input = await locate(page, "composer-input", this.mode);
    await input.fill(text);
    await input.press("Enter");
  }

  async waitMessageText(peer, text, timeout = 15000) {
    const stream = await locate(peer.page, "message-stream", this.mode);
    await stream.getByText(text).first().waitFor({ state: "visible", timeout });
  }

  async makePngBuffer(page, width, height) {
    const b64 = await page.evaluate(
      ({ width, height }) => {
        const c = document.createElement("canvas");
        c.width = width;
        c.height = height;
        const ctx = c.getContext("2d");
        ctx.fillStyle = "#18181f";
        ctx.fillRect(0, 0, width, height);
        ctx.fillStyle = "#a4162e";
        ctx.fillRect(Math.floor(width * 0.2), Math.floor(height * 0.2), Math.floor(width * 0.6), Math.floor(height * 0.6));
        return c.toDataURL("image/png").split(",")[1];
      },
      { width, height }
    );
    return Buffer.from(b64, "base64");
  }

  async captureScreenshot(page, filename) {
    if (!this.screenshotsDir) return null;
    mkdirSync(this.screenshotsDir, { recursive: true });
    const outPath = path.join(this.screenshotsDir, filename);
    await page.screenshot({ path: outPath });
    return outPath;
  }

  async cleanup() {
    for (const ctx of this.contexts) {
      await ctx.close().catch(() => {});
    }
    await Promise.all(
      this.children.map(async (child) => {
        if (child.exitCode === null && child.signalCode === null) {
          child.kill("SIGTERM");
          const exited = await Promise.race([
            once(child, "exit").then(() => true),
            new Promise((r) => setTimeout(() => r(false), 3000)),
          ]);
          if (!exited && child.exitCode === null) {
            child.kill("SIGKILL");
            await once(child, "exit").catch(() => {});
          }
        }
      })
    );
    rmSync(this.root, { recursive: true, force: true });
  }
}

async function chooseAttachment(page, mode) {
  await (await locate(page, "composer-attach", mode)).click();
  const file = page.locator('#chat-attach-menu [data-category="file"]');
  if (await file.count()) await file.click(); // Earlier baseline opens the picker directly.
}

function hexId(tag) {
  return require("crypto").createHash("sha256").update(String(tag)).digest("hex").slice(0, 32);
}

module.exports = {
  REPO_ROOT,
  CHROMIUM_ARGS,
  HOOKS,
  TestCluster,
  locate,
  chooseAttachment,
  hexId,
  resolvePlaywright,
  resolveChromium,
  resolveDesktopBinary,
};
