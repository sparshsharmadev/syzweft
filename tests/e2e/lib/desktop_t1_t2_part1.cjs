"use strict";

const assert = require("node:assert/strict");
const { readFileSync, writeFileSync } = require("node:fs");
const path = require("node:path");
const { locate, hexId } = require("./desktop_helpers.cjs");
const { auditAestheticR1, auditViewportOverflow, auditMessageGrouping } = require("./r1_audit.cjs");

const PASS = "correct-horse-e2e-vault";

async function setupUnlockedPair(c, { aViewport = { width: 1280, height: 800 }, bViewport = { width: 1280, height: 800 }, directOnly = true } = {}) {
  const [alice, bob] = await Promise.all([
    c.spawnPeer("alice", { viewport: aViewport }),
    c.spawnPeer("bob", { viewport: bViewport }),
  ]);
  await Promise.all([
    c.unlockNewPeer(alice, PASS, { directOnly }),
    c.unlockNewPeer(bob, PASS, { directOnly }),
  ]);
  const ids = await c.pairPeers(alice, bob, "Alice", "Bob");
  return { alice, bob, ...ids };
}

function makePart1Tests() {
  return {
    // ---------------- F1: Visual Design System & Dark-Only AMOLED ----------------
    "T1-F01-01": async (c) => {
      const alice = await c.spawnPeer("alice");
      const r1 = await auditAestheticR1(alice.page);
      await c.captureScreenshot(alice.page, "1280-unlock.png");
      assert.ok(r1.ok, `Unlock R1 failed: ${r1.violations.join(" | ")}`);
    },
    "T1-F01-02": async (c) => {
      const alice = await c.spawnPeer("alice");
      await c.unlockNewPeer(alice, PASS);
      const r1 = await auditAestheticR1(alice.page);
      assert.ok(r1.ok, `Workspace R1 failed: ${r1.violations.join(" | ")}`);
      assert.equal(r1.metrics.allAroundBorders, 0, "Decorative card borders detected");
    },
    "T1-F01-03": async (c) => {
      const alice = await c.spawnPeer("alice");
      await c.unlockNewPeer(alice, PASS);
      const r1 = await auditAestheticR1(alice.page);
      assert.equal(r1.metrics.gradientHits, 0, `Gradients found: ${r1.metrics.gradientHits}`);
      assert.equal(r1.metrics.backdropHits, 0, `backdrop-filter found: ${r1.metrics.backdropHits}`);
      assert.equal(r1.metrics.shadowHits, 0, `Decorative shadows found: ${r1.metrics.shadowHits}`);
    },
    "T1-F01-04": async (c) => {
      const alice = await c.spawnPeer("alice");
      await c.unlockNewPeer(alice, PASS);
      const r1 = await auditAestheticR1(alice.page);
      assert.equal(r1.metrics.chromeEmojiCount, 0, `Emoji/raw-glyph UI chrome: ${r1.violations.join(" | ")}`);
    },
    "T1-F01-05": async (c) => {
      const alice = await c.spawnPeer("alice", { colorScheme: "light" });
      const r1Pre = await auditAestheticR1(alice.page);
      assert.ok(r1Pre.ok, `Unlock under colorScheme=light failed R1: ${r1Pre.violations.join(" | ")}`);
      await c.unlockNewPeer(alice, PASS);
      const r1Post = await auditAestheticR1(alice.page);
      assert.ok(r1Post.ok, `Workspace under colorScheme=light failed R1: ${r1Post.violations.join(" | ")}`);
      assert.equal(r1Post.metrics.lightToggleCount, 0, "Light mode toggle must not exist");
    },
    "T2-F01-01": async (c) => {
      const alice = await c.spawnPeer("alice", { viewport: { width: 320, height: 760 } });
      const ov1 = await auditViewportOverflow(alice.page);
      assert.ok(ov1.ok, `Unlock 320x760 overflow: ${JSON.stringify(ov1)}`);
      await c.unlockNewPeer(alice, PASS);
      const ov2 = await auditViewportOverflow(alice.page);
      assert.ok(ov2.ok, `Inbox 320x760 overflow: ${JSON.stringify(ov2)}`);
      await c.captureScreenshot(alice.page, "320-inbox.png");
    },
    "T2-F01-02": async (c) => {
      const alice = await c.spawnPeer("alice", { viewport: { width: 1280, height: 800 } });
      await c.unlockNewPeer(alice, PASS);
      const ov = await auditViewportOverflow(alice.page);
      assert.ok(ov.ok, `1280x800 clipped/overflow: ${JSON.stringify(ov)}`);
    },
    "T2-F01-03": async (c) => {
      const { alice, bob } = await setupUnlockedPair(c, { aViewport: { width: 320, height: 760 } });
      const longName = "VeryLongPeerDisplayName".repeat(3).slice(0, 64);
      await c.apiCall(alice, "/api/chat", { action: "rename", peer: (await c.apiCall(bob, "/api/chat", { action: "snapshot" })).data.device_id, label: longName });
      await alice.page.evaluate(() => typeof refreshChat === "function" && refreshChat()).catch(() => {});
      await c.openChatByLabel(alice, longName.slice(0, 12));
      const ov = await auditViewportOverflow(alice.page);
      assert.ok(ov.ok, `64-char name caused overflow at 320px: ${JSON.stringify(ov)}`);
    },
    "T2-F01-04": async (c) => {
      const { alice } = await setupUnlockedPair(c);
      const png = await c.makePngBuffer(alice.page, 180, 180);
      await c.apiCall(alice, "/api/chat", { action: "snapshot" });
      const dt = await alice.page.evaluateHandle((b64) => {
        const d = new DataTransfer();
        d.items.add(new File([Uint8Array.from(atob(b64), (ch) => ch.charCodeAt(0))], "r1-box.png", { type: "image/png" }));
        return d;
      }, png.toString("base64"));
      await c.openChatByLabel(alice, "Bob");
      await (await locate(alice.page, "message-stream", c.mode)).dispatchEvent("drop", { dataTransfer: dt });
      const strip = await locate(alice.page, "attachment-preview-strip", c.mode);
      await strip.waitFor({ state: "visible" });
      const sendBtn = alice.page.locator("#chat-confirm-send, [data-testid='attachment-preview-strip'] button").filter({ hasText: /send/i }).first();
      await sendBtn.waitFor({ state: "visible" });
      await sendBtn.click();
      const img = alice.page.locator(".preview-card img, [data-testid='message-item'] img").first();
      await img.waitFor({ state: "visible" });
      await img.click();
      await (await locate(alice.page, "media-lightbox", c.mode)).waitFor({ state: "visible" });
      const r1 = await auditAestheticR1(alice.page, { expectCrimson: false });
      assert.equal(r1.metrics.forbiddenTokens.length, 0, `Forbidden tokens in lightbox: ${r1.metrics.forbiddenTokens}`);
      await alice.page.keyboard.press("Escape");
      const voiceBtn = (await locate(alice.page, "voice-call-btn", c.mode)).first();
      await voiceBtn.waitFor({ state: "visible" });
      await voiceBtn.click();
      await (await locate(alice.page, "call-panel", c.mode)).first().waitFor({ state: "visible" });
      const r1Call = await auditAestheticR1(alice.page, { expectCrimson: false });
      assert.equal(r1Call.metrics.forbiddenTokens.length, 0, `Forbidden tokens in WebRTC call surface: ${r1Call.metrics.forbiddenTokens}`);
      await (await locate(alice.page, "call-close", c.mode)).first().click();
    },
    "T2-F01-05": async (c) => {
      const alice = await c.spawnPeer("alice");
      await alice.page.emulateMedia({ reducedMotion: "reduce" });
      await c.unlockNewPeer(alice, PASS);
      await alice.page.keyboard.press("Tab");
      const r1 = await auditAestheticR1(alice.page);
      assert.ok(r1.ok, `Reduced-motion / focus R1 failed: ${r1.violations.join(" | ")}`);
    },

    // ---------------- F2: Vault Unlock, Setup & Biometrics ----------------
    "T1-F02-01": async (c) => {
      const alice = await c.spawnPeer("alice");
      const pass = await locate(alice.page, "passphrase-input", c.mode);
      const conf = await locate(alice.page, "confirm-input", c.mode);
      const meter = await locate(alice.page, "passphrase-meter", c.mode);
      assert.ok(await pass.isVisible());
      assert.ok(await conf.isVisible());
      assert.ok(await meter.isVisible());
    },
    "T1-F02-02": async (c) => {
      const alice = await c.spawnPeer("alice");
      const pass = await locate(alice.page, "passphrase-input", c.mode);
      const meter = await locate(alice.page, "passphrase-meter", c.mode);
      await pass.fill("short");
      const lowTxt = await meter.textContent();
      assert.match(lowTxt, /5\s*\/\s*12|weak|short/i);
      await pass.fill(PASS);
      const readyTxt = await meter.textContent();
      assert.match(readyTxt, /ready|strong|good/i);
    },
    "T1-F02-03": async (c) => {
      const alice = await c.spawnPeer("alice");
      const pass = await locate(alice.page, "passphrase-input", c.mode);
      const rev = await locate(alice.page, "reveal-passphrase", c.mode);
      assert.equal(await pass.getAttribute("type"), "password");
      await rev.click();
      assert.equal(await pass.getAttribute("type"), "text");
      await rev.click();
      assert.equal(await pass.getAttribute("type"), "password");
    },
    "T1-F02-04": async (c) => {
      const alice = await c.spawnPeer("alice");
      await c.unlockNewPeer(alice, PASS);
      const st = await c.apiCall(alice, "/api/status");
      assert.equal(st.data.has_identity, true);
    },
    "T1-F02-05": async (c) => {
      const alice = await c.spawnPeer("alice");
      await c.unlockNewPeer(alice, PASS);
      const lockRes = await c.apiCall(alice, "/api/chat/lock", {});
      assert.equal(lockRes.status, 200);
      await alice.page.reload({ waitUntil: "domcontentloaded" });
      const conf = await locate(alice.page, "confirm-input", c.mode);
      assert.equal(await conf.isVisible(), false, "Confirm field must be hidden on returning unlock");
      await c.unlockExistingPeer(alice, PASS);
    },
    "T2-F02-01": async (c) => {
      const alice = await c.spawnPeer("alice");
      const pass = await locate(alice.page, "passphrase-input", c.mode);
      const conf = await locate(alice.page, "confirm-input", c.mode);
      const sub = await locate(alice.page, "unlock-submit", c.mode);
      await pass.fill("too-short");
      await conf.fill("too-short");
      if (await sub.isEnabled()) {
        await sub.click();
        const err = await locate(alice.page, "unlock-error", c.mode);
        assert.match((await err.textContent()) || "", /12|short/i);
      } else {
        assert.equal(await sub.isEnabled(), false);
      }
    },
    "T2-F02-02": async (c) => {
      const alice = await c.spawnPeer("alice");
      const pass = await locate(alice.page, "passphrase-input", c.mode);
      const conf = await locate(alice.page, "confirm-input", c.mode);
      const sub = await locate(alice.page, "unlock-submit", c.mode);
      await pass.fill(PASS);
      await conf.fill("different-passphrase-123");
      await sub.click();
      const err = await locate(alice.page, "unlock-error", c.mode);
      await err.waitFor({ state: "visible" });
      assert.match(await err.textContent(), /match/i);
    },
    "T2-F02-03": async (c) => {
      const alice = await c.spawnPeer("alice");
      await c.unlockNewPeer(alice, PASS);
      await c.apiCall(alice, "/api/chat/lock", {});
      await alice.page.reload({ waitUntil: "domcontentloaded" });
      const pass = await locate(alice.page, "passphrase-input", c.mode);
      const sub = await locate(alice.page, "unlock-submit", c.mode);
      await pass.fill("wrong-passphrase-attempt");
      await sub.click();
      const err = await locate(alice.page, "unlock-error", c.mode);
      await err.waitFor({ state: "visible" });
      const chatRes = await c.apiCall(alice, "/api/chat", { action: "snapshot" });
      assert.equal(chatRes.status, 423);
    },
    "T2-F02-04": async (c) => {
      const alice = await c.spawnPeer("alice");
      const pass = await locate(alice.page, "passphrase-input", c.mode);
      const sub = await locate(alice.page, "unlock-submit", c.mode);
      await pass.fill("   ");
      assert.equal(await sub.isEnabled(), false);
    },

    // ---------------- F3: Onboarding & Pairing ----------------
    "T1-F03-01": async (c) => {
      const alice = await c.spawnPeer("alice");
      await c.unlockNewPeer(alice, PASS);
      await alice.page.getByRole("button", { name: /invite someone/i }).first().waitFor({ state: "visible" });
      await alice.page.getByRole("button", { name: /i have a link/i }).first().waitFor({ state: "visible" });
    },
    "T1-F03-02": async (c) => {
      const alice = await c.spawnPeer("alice");
      await c.unlockNewPeer(alice, PASS);
      const respPromise = alice.page.waitForResponse((r) => r.url().endsWith("/api/chat") && r.request().postDataJSON()?.action === "share_invite");
      await alice.page.getByRole("button", { name: /invite someone/i }).first().click();
      const { link } = await (await respPromise).json();
      assert.ok(link.startsWith("syzweft://invite/"));
      const qr = await locate(alice.page, "invite-qr", c.mode);
      await qr.waitFor({ state: "visible" });
      const nonBlank = await qr.evaluate((canvas) => {
        const ctx = canvas.getContext("2d");
        const data = ctx.getImageData(0, 0, canvas.width, canvas.height).data;
        let dark = 0, light = 0;
        for (let i = 0; i < data.length; i += 4) {
          if (data[i] < 50) dark++; else if (data[i] > 200) light++;
        }
        return dark > 10 && light > 10;
      });
      assert.ok(nonBlank, "QR canvas appeared blank");
    },
    "T1-F03-03": async (c) => {
      const alice = await c.spawnPeer("alice", { permissions: ["clipboard-read", "clipboard-write"] });
      await c.unlockNewPeer(alice, PASS);
      await alice.page.getByRole("button", { name: /invite someone/i }).first().click();
      await alice.page.getByRole("button", { name: /copy invite link/i }).click();
      const clip = await alice.page.evaluate(() => navigator.clipboard.readText());
      assert.ok(clip.startsWith("syzweft://invite/"), `Clipboard missing invite: ${clip}`);
    },
    "T1-F03-04": async (c) => {
      const [alice, bob] = await Promise.all([c.spawnPeer("alice"), c.spawnPeer("bob")]);
      await Promise.all([c.unlockNewPeer(alice, PASS), c.unlockNewPeer(bob, PASS)]);
      const { link } = (await c.apiCall(alice, "/api/chat", { action: "share_invite" })).data;
      await bob.page.getByRole("button", { name: /i have a link/i }).first().click();
      await bob.page.getByPlaceholder(/invite link/i).fill(link);
      await bob.page.getByPlaceholder(/sidebar|appear/i).fill("Alice Paired");
      await bob.page.getByRole("button", { name: /^connect$/i }).click();
      await c.openChatByLabel(bob, "Alice Paired");
    },
    "T1-F03-05": async (c) => {
      const alice = await c.spawnPeer("alice");
      await c.unlockNewPeer(alice, PASS);
      const respPromise = alice.page.waitForResponse((r) => r.url().endsWith("/api/chat") && r.request().postDataJSON()?.action === "share_invite");
      await alice.page.getByRole("button", { name: /invite someone/i }).first().click();
      const { link } = await (await respPromise).json();
      const qr = await locate(alice.page, "invite-qr", c.mode);
      await qr.waitFor({ state: "visible" });
      const decoded = await alice.page.evaluate(async () => {
        const src = document.querySelector("[data-testid='invite-qr'], #chat-share-qr");
        const c640 = document.createElement("canvas");
        c640.width = 640; c640.height = 480;
        const ctx = c640.getContext("2d");
        ctx.fillStyle = "#ffffff";
        ctx.fillRect(0, 0, 640, 480);
        ctx.drawImage(src, 120, 40, 400, 400);
        const rgba = ctx.getImageData(0, 0, 640, 480).data;
        const luma = new Uint8Array(640 * 480);
        for (let i = 0; i < luma.length; i++) luma[i] = rgba[4 * i + 1];
        const res = await fetch("/api/chat/scan", { method: "POST", headers: { "X-Syzweft-Token": TOKEN }, body: luma });
        return res.json();
      });
      assert.equal(decoded, link);
    },
    "T2-F03-01": async (c) => {
      const [alice, bob, cara] = await Promise.all([c.spawnPeer("alice"), c.spawnPeer("bob"), c.spawnPeer("cara")]);
      await Promise.all([c.unlockNewPeer(alice, PASS), c.unlockNewPeer(bob, PASS), c.unlockNewPeer(cara, PASS)]);
      const { link } = (await c.apiCall(alice, "/api/chat", { action: "share_invite" })).data;
      const r1 = await c.apiCall(bob, "/api/chat", { action: "pair", invite: link, label: "Alice" });
      assert.equal(r1.status, 200);
      const r2 = await c.apiCall(cara, "/api/chat", { action: "pair", invite: link, label: "Alice" });
      assert.equal(r2.status, 400);
    },
    "T2-F03-02": async (c) => {
      const alice = await c.spawnPeer("alice");
      await c.unlockNewPeer(alice, PASS);
      const bad = await c.apiCall(alice, "/api/chat", { action: "pair", invite: "syzweft://invite/not-valid", label: "Bad" });
      assert.equal(bad.status, 400);
    },
    "T2-F03-03": async (c) => {
      const alice = await c.spawnPeer("alice");
      await c.unlockNewPeer(alice, PASS);
      await alice.page.addInitScript(() => {
        navigator.mediaDevices.getUserMedia = () => Promise.reject(new DOMException("Permission denied", "NotAllowedError"));
      });
      await alice.page.reload({ waitUntil: "domcontentloaded" });
      await c.unlockExistingPeer(alice, PASS);
      const newChatBtn = (await locate(alice.page, "new-chat-btn", c.mode)).first();
      await newChatBtn.waitFor({ state: "visible" });
      await newChatBtn.click();
      const scanBtn = (await locate(alice.page, "scan-qr-btn", c.mode)).first();
      await scanBtn.waitFor({ state: "visible" });
      await scanBtn.click();
      await alice.page.getByText(/camera access|paste an invite/i).first().waitFor({ state: "visible" });
      const pasteInput = alice.page.getByPlaceholder(/invite link/i).first();
      await pasteInput.waitFor({ state: "visible" });
      assert.equal(await pasteInput.isEditable(), true, "Paste invite input must remain editable on camera denial");
    },
    "T2-F03-05": async (c) => {
      const [alice, bob] = await Promise.all([c.spawnPeer("alice"), c.spawnPeer("bob")]);
      await Promise.all([c.unlockNewPeer(alice, PASS), c.unlockNewPeer(bob, PASS)]);
      const { link } = (await c.apiCall(alice, "/api/chat", { action: "share_invite" })).data;
      const maxLabel = "N".repeat(64);
      const p1 = await c.apiCall(bob, "/api/chat", { action: "pair", invite: link, label: maxLabel });
      assert.equal(p1.status, 200);
      const snap = (await c.apiCall(bob, "/api/chat", { action: "snapshot" })).data;
      assert.equal(snap.contacts[0].label, maxLabel);
    },

    // ---------------- F4: Chat List & Navigation ----------------
    "T1-F04-01": async (c) => {
      const alice = await c.spawnPeer("alice");
      await c.unlockNewPeer(alice, PASS);
      const nav = (await locate(alice.page, "nav-rail", c.mode)).first();
      await nav.waitFor({ state: "visible" });

      // 1. Calls
      const callsBtn = (await locate(alice.page, "nav-calls", c.mode)).first();
      await callsBtn.waitFor({ state: "visible" });
      await callsBtn.click();
      await (await locate(alice.page, "calls-view", c.mode)).first().waitFor({ state: "visible" });

      // 2. Files / Shared Media
      if (c.mode === "full") {
        const filesBtn = nav.getByRole("button", { name: /files/i }).first();
        await filesBtn.waitFor({ state: "visible" });
        await filesBtn.click();
        const sharedOrTools = alice.page.locator('[data-testid="shared-media-view"], [data-testid="tools-view"]').first();
        await sharedOrTools.waitFor({ state: "visible" });
      } else {
        const filesBtn = alice.page.locator("#chat-quick-files").first();
        await filesBtn.waitFor({ state: "visible" });
        await filesBtn.click();
        await alice.page.locator("#chat-library").waitFor({ state: "visible" });
        await alice.page.keyboard.press("Escape");
      }

      // 3. Settings
      if (c.mode === "full") {
        const settingsBtn = nav.getByRole("button", { name: /settings/i }).first();
        await settingsBtn.waitFor({ state: "visible" });
        await settingsBtn.click();
        await (await locate(alice.page, "settings-view", c.mode)).first().waitFor({ state: "visible" });
      } else {
        await alice.page.locator("#chat-settings").first().click();
        await alice.page.locator("#chat-preferences").waitFor({ state: "visible" });
        await alice.page.keyboard.press("Escape");
      }

      // 4. Chats
      const chatsBtn = nav.getByRole("button", { name: /^chats$/i }).first();
      await chatsBtn.waitFor({ state: "visible" });
      await chatsBtn.click();
      await (await locate(alice.page, "chat-list", c.mode)).first().waitFor({ state: "visible" });

      // 5. Lock
      const lockBtn =
        c.mode === "full"
          ? nav.getByRole("button", { name: /lock/i }).first()
          : alice.page.locator("#chat-rail-lock").first();
      await lockBtn.waitFor({ state: "visible" });
      await lockBtn.click();
      await (await locate(alice.page, "passphrase-input", c.mode)).first().waitFor({ state: "visible" });
    },
    "T1-F04-02": async (c) => {
      const { alice } = await setupUnlockedPair(c);
      const row = (await locate(alice.page, "chat-row", c.mode)).filter({ hasText: "Bob" }).first();
      await row.waitFor({ state: "visible" });
      const box = await row.boundingBox();
      assert.ok(box && box.height >= 40 && box.height <= 96, `Unexpected row height: ${JSON.stringify(box)}`);
    },
    "T1-F04-03": async (c) => {
      const { alice, bob } = await setupUnlockedPair(c);
      await c.openChatByLabel(bob, "Alice");
      await c.sendMessageUI(bob, "Unread ping for Alice");
      const badge = alice.page.locator('[data-testid="unread-badge"], .unread-badge').first();
      await badge.waitFor({ state: "visible", timeout: 15000 });
      await c.openChatByLabel(alice, "Bob");
      await c.waitMessageText(alice, "Unread ping for Alice");
      await badge.waitFor({ state: "hidden", timeout: 10000 }).catch(async () => {
        assert.equal(await badge.count(), 0);
      });
    },
    "T1-F04-04": async (c) => {
      const { alice } = await setupUnlockedPair(c);
      const search = await locate(alice.page, "chat-search", c.mode);
      await alice.page.keyboard.press("Control+k");
      assert.equal(await search.evaluate((el) => el === document.activeElement), true);
      await search.fill("Bob");
      await (await locate(alice.page, "chat-row", c.mode)).filter({ hasText: "Bob" }).first().waitFor({ state: "visible" });
    },
    "T1-F04-05": async (c) => {
      const alice = await c.spawnPeer("alice");
      await c.unlockNewPeer(alice, PASS);
      const selfRow = alice.page.locator('[data-testid="chat-row"][data-self="true"], #chat-contacts .self-row').first();
      await selfRow.click();
      await c.sendMessageUI(alice, "Self note persisted");
      await c.waitMessageText(alice, "Self note persisted");
      await c.apiCall(alice, "/api/chat/lock", {});
      await alice.page.reload({ waitUntil: "domcontentloaded" });
      await c.unlockExistingPeer(alice, PASS);
      await alice.page.locator('[data-testid="chat-row"][data-self="true"], #chat-contacts .self-row').first().click();
      await c.waitMessageText(alice, "Self note persisted");
    },
    "T2-F04-01": async (c) => {
      const alice = await c.spawnPeer("alice");
      await c.unlockNewPeer(alice, PASS);
      await alice.page.getByText(/external conversations|invite someone|say hello/i).first().waitFor({ state: "visible" });
    },
    "T2-F04-02": async (c) => {
      const { alice } = await setupUnlockedPair(c);
      const search = await locate(alice.page, "chat-search", c.mode);
      await search.fill("zzz-no-such-contact-999");
      await alice.page.getByText(/no matching chats/i).first().waitFor({ state: "visible" });
    },
    "T2-F04-03": async (c) => {
      const { alice } = await setupUnlockedPair(c);
      const unreadFilter = alice.page.locator('[data-filter="unread"], [data-testid="filter-unread"]').first();
      await unreadFilter.click();
      await alice.page.getByText(/caught up|no unread/i).first().waitFor({ state: "visible" });
    },
    "T2-F04-04": async (c) => {
      const { alice } = await setupUnlockedPair(c, { aViewport: { width: 320, height: 760 } });
      await c.openChatByLabel(alice, "Bob");
      assert.ok((await auditViewportOverflow(alice.page)).ok);
      await alice.page.getByRole("button", { name: /back to chats/i }).first().click();
      await (await locate(alice.page, "chat-list", c.mode)).waitFor({ state: "visible" });
    },
    "T2-F04-05": async (c) => {
      const { alice, bob } = await setupUnlockedPair(c);
      await c.openChatByLabel(bob, "Alice");
      await c.sendMessageUI(bob, "Persist unread badge");
      await alice.page.locator('[data-testid="unread-badge"], .unread-badge').first().waitFor({ state: "visible" });
      await c.apiCall(alice, "/api/chat/lock", {});
      await alice.page.reload({ waitUntil: "domcontentloaded" });
      await c.unlockExistingPeer(alice, PASS);
      await alice.page.locator('[data-testid="unread-badge"], .unread-badge').first().waitFor({ state: "visible" });
    },

    // ---------------- F5: Conversation Stream & Message Grouping ----------------
    "T1-F05-01": async (c) => {
      const { alice, bob } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      await c.openChatByLabel(bob, "Alice");
      await c.sendMessageUI(alice, "Burst 1");
      await c.sendMessageUI(alice, "Burst 2");
      await c.sendMessageUI(alice, "Burst 3");
      await c.waitMessageText(bob, "Burst 3");
      await c.sendMessageUI(bob, "Reply turn");
      await c.waitMessageText(alice, "Reply turn");
      const grp = await auditMessageGrouping(alice.page);
      assert.ok(grp.ok, `Grouping failed: ${JSON.stringify(grp)}`);
    },
    "T1-F05-02": async (c) => {
      const { alice } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      await c.sendMessageUI(alice, "Day header msg");
      await (await locate(alice.page, "message-stream", c.mode)).getByText(/today/i).first().waitFor({ state: "visible" });
    },
    "T1-F05-03": async (c) => {
      const { alice } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      await c.sendMessageUI(alice, "Meta check");
      await (await locate(alice.page, "message-timestamp", c.mode)).first().waitFor({ state: "visible" });
    },
    "T1-F05-04": async (c) => {
      const { alice, bobId } = await setupUnlockedPair(c);
      for (let i = 1; i <= 35; i++) {
        await c.apiCall(alice, "/api/chat", { action: "send", peer: bobId, id: hexId(`m-${i}`), text: `Scroll item ${i}`, reply_to: null });
      }
      await c.openChatByLabel(alice, "Bob");
      await c.waitMessageText(alice, "Scroll item 35");
      const stream = await locate(alice.page, "message-stream", c.mode);
      await stream.evaluate((el) => { el.scrollTop = 0; el.dispatchEvent(new Event("scroll")); });
      const jump = await locate(alice.page, "scroll-to-latest", c.mode);
      await jump.waitFor({ state: "visible" });
      await jump.click();
      await alice.page.waitForFunction(() => {
        const el = document.querySelector('[data-testid="message-stream"], #chat-log');
        return el.scrollHeight - el.scrollTop - el.clientHeight < 60;
      });
    },
    "T1-F05-05": async (c) => {
      const { alice, bobId } = await setupUnlockedPair(c);
      for (let i = 1; i <= 65; i++) {
        await c.apiCall(alice, "/api/chat", { action: "send", peer: bobId, id: hexId(`pg-${i}`), text: `Paginated msg ${i}`, reply_to: null });
      }
      await c.openChatByLabel(alice, "Bob");
      await c.waitMessageText(alice, "Paginated msg 65");
      const earlier = alice.page.getByRole("button", { name: /earlier messages/i }).first();
      await earlier.waitFor({ state: "visible" });
      await earlier.click();
      await c.waitMessageText(alice, "Paginated msg 1");
    },
    "T2-F05-01": async (c) => {
      const { alice } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      const items = await (await locate(alice.page, "message-item", c.mode)).count();
      assert.equal(items, 0);
    },
    "T2-F05-02": async (c) => {
      const { alice, bob } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      await c.openChatByLabel(bob, "Alice");
      await c.sendMessageUI(alice, "A1");
      await c.sendMessageUI(alice, "A2");
      await c.sendMessageUI(alice, "A3");
      await c.waitMessageText(bob, "A3");
      await c.sendMessageUI(bob, "B1");
      await c.waitMessageText(alice, "B1");
      const grp = await auditMessageGrouping(alice.page);
      assert.ok(grp.ok, `Expected turn separation and side consistency, got ${JSON.stringify(grp)}`);
    },
    "T2-F05-03": async (c) => {
      const { alice, bobId } = await setupUnlockedPair(c);
      await c.apiCall(alice, "/api/chat", { action: "set_blocked", peer: bobId, blocked: true });
      await alice.page.evaluate(() => typeof refreshChat === "function" && refreshChat()).catch(() => {});
      await alice.page.locator('[data-testid="chat-row"], #chat-contacts > button').filter({ hasText: "Bob" }).first().click();
      await (await locate(alice.page, "blocked-banner", c.mode)).waitFor({ state: "visible" });
      assert.equal(await (await locate(alice.page, "composer-input", c.mode)).isVisible(), false);
    },
    "T2-F05-04": async (c) => {
      const [alice, bob, cara] = await Promise.all([c.spawnPeer("alice"), c.spawnPeer("bob"), c.spawnPeer("cara")]);
      await Promise.all([c.unlockNewPeer(alice, PASS), c.unlockNewPeer(bob, PASS), c.unlockNewPeer(cara, PASS)]);
      const { bobId } = await c.pairPeers(alice, bob, "Alice", "Bob");
      const { bobId: caraId } = await c.pairPeers(alice, cara, "Alice", "Cara");
      const g = (await c.apiCall(alice, "/api/chat", { action: "create_group", label: "KickGroup", members: [bobId, caraId] })).data;
      await c.apiCall(bob, "/api/chat", { action: "snapshot" });
      await new Promise((r) => setTimeout(r, 600));
      const det = (await c.apiCall(alice, "/api/chat", { action: "group_details", group: g.group })).data;
      await c.apiCall(alice, "/api/chat", {
        action: "manage_group",
        group: g.group,
        revision: det.revision,
        change: { type: "remove", member: bobId },
      });
      await bob.page.evaluate(() => typeof refreshChat === "function" && refreshChat()).catch(() => {});
      await bob.page.locator('[data-testid="chat-row"], #chat-contacts > button').filter({ hasText: "KickGroup" }).first().click();
      await (await locate(bob.page, "group-inactive-banner", c.mode)).waitFor({ state: "visible" });
    },
    "T2-F05-05": async (c) => {
      const { alice, bob, bobId } = await setupUnlockedPair(c);
      for (let i = 1; i <= 35; i++) {
        await c.apiCall(alice, "/api/chat", { action: "send", peer: bobId, id: hexId(`sc-${i}`), text: `Line ${i}`, reply_to: null });
      }
      await c.openChatByLabel(alice, "Bob");
      await c.openChatByLabel(bob, "Alice");
      await c.waitMessageText(alice, "Line 35");
      const stream = await locate(alice.page, "message-stream", c.mode);
      await stream.evaluate((el) => { el.scrollTop = 40; });
      const topBefore = await stream.evaluate((el) => el.scrollTop);
      await c.sendMessageUI(bob, "New arrival while scrolled up");
      await c.waitMessageText(alice, "New arrival while scrolled up");
      const topAfter = await stream.evaluate((el) => el.scrollTop);
      assert.ok(Math.abs(topAfter - topBefore) < 80, `Scroll jumped from ${topBefore} to ${topAfter}`);
    },

    // ---------------- F6: Core Messaging, Edits & Deletions ----------------
    "T1-F06-01": async (c) => {
      const { alice, bob } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      await c.openChatByLabel(bob, "Alice");
      await c.sendMessageUI(alice, "Hello UTF-8 🚀 café");
      await c.waitMessageText(bob, "Hello UTF-8 🚀 café");
    },
    "T1-F06-02": async (c) => {
      const { alice, bob, bobId } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      await c.openChatByLabel(bob, "Alice");
      await c.apiCall(alice, "/api/chat", { action: "send", peer: bobId, id: hexId("edit-1"), text: "Original text", reply_to: null });
      await c.waitMessageText(bob, "Original text");
      const aliceId = (await c.apiCall(alice, "/api/chat", { action: "snapshot" })).data.device_id;
      await c.apiCall(alice, "/api/chat", {
        action: "mutate_message",
        target: bobId,
        message: { author: aliceId, id: hexId("edit-1") },
        change: { type: "edit", text: "Edited text" },
      });
      await c.waitMessageText(bob, "Edited text");
      await (await locate(bob.page, "message-stream", c.mode)).getByText(/edited/i).first().waitFor({ state: "visible" });
    },
    "T1-F06-03": async (c) => {
      const { alice, bob, bobId } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      await c.openChatByLabel(bob, "Alice");
      await c.apiCall(alice, "/api/chat", { action: "send", peer: bobId, id: hexId("del-1"), text: "Delete me everywhere", reply_to: null });
      await c.waitMessageText(bob, "Delete me everywhere");
      const aliceId = (await c.apiCall(alice, "/api/chat", { action: "snapshot" })).data.device_id;
      await c.apiCall(alice, "/api/chat", {
        action: "mutate_message",
        target: bobId,
        message: { author: aliceId, id: hexId("del-1") },
        change: { type: "delete" },
      });
      await c.waitMessageText(bob, "Message deleted");
    },
    "T1-F06-04": async (c) => {
      const { alice, bob, bobId } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      await c.openChatByLabel(bob, "Alice");
      await c.apiCall(alice, "/api/chat", { action: "send", peer: bobId, id: hexId("loc-1"), text: "Delete only on Alice", reply_to: null });
      await c.waitMessageText(bob, "Delete only on Alice");
      const aliceId = (await c.apiCall(alice, "/api/chat", { action: "snapshot" })).data.device_id;
      await c.apiCall(alice, "/api/chat", { action: "delete_local_message", target: bobId, id: hexId("loc-1"), author: aliceId });
      await alice.page.evaluate(() => typeof refreshChat === "function" && refreshChat()).catch(() => {});
      await bob.page.evaluate(() => typeof refreshChat === "function" && refreshChat()).catch(() => {});
      assert.equal(await (await locate(alice.page, "message-stream", c.mode)).getByText("Delete only on Alice").count(), 0);
      await c.waitMessageText(bob, "Delete only on Alice");
    },
    "T1-F06-05": async (c) => {
      const { alice, bobId } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      await c.sendMessageUI(alice, "Will be cleared");
      await c.waitMessageText(alice, "Will be cleared");
      await c.apiCall(alice, "/api/chat", { action: "clear_chat", target: bobId });
      await alice.page.evaluate(() => typeof refreshChat === "function" && refreshChat()).catch(() => {});
      assert.equal(await (await locate(alice.page, "message-stream", c.mode)).getByText("Will be cleared").count(), 0);
    },
    "T2-F06-01": async (c) => {
      const { alice } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      const input = await locate(alice.page, "composer-input", c.mode);
      await input.fill("    ");
      await input.press("Enter");
      assert.equal(await (await locate(alice.page, "message-item", c.mode)).count(), 0);
    },
    "T2-F06-02": async (c) => {
      const { alice, bob, bobId } = await setupUnlockedPair(c);
      const exact4096 = "x".repeat(4096);
      const okRes = await c.apiCall(alice, "/api/chat", { action: "send", peer: bobId, id: hexId("b4096"), text: exact4096, reply_to: null });
      assert.equal(okRes.status, 200);
      await c.openChatByLabel(bob, "Alice");
      await c.waitMessageText(bob, exact4096.slice(0, 64));
      const tooBig = await c.apiCall(alice, "/api/chat", { action: "send", peer: bobId, id: hexId("b4097"), text: "y".repeat(4097), reply_to: null });
      assert.equal(tooBig.status, 400);
    },
    "T2-F06-03": async (c) => {
      const { alice, bob, aliceId, bobId } = await setupUnlockedPair(c);
      await c.apiCall(alice, "/api/chat", { action: "send", peer: bobId, id: hexId("own-1"), text: "Alice owns this", reply_to: null });
      await c.openChatByLabel(bob, "Alice");
      await c.waitMessageText(bob, "Alice owns this");
      const hijackedEdit = await c.apiCall(bob, "/api/chat", {
        action: "mutate_message",
        target: aliceId,
        message: { author: aliceId, id: hexId("own-1") },
        change: { type: "edit", text: "Hijacked" },
      });
      assert.equal(hijackedEdit.status, 400);
    },
    "T2-F06-04": async (c) => {
      const { alice, aliceId, bobId } = await setupUnlockedPair(c);
      await c.apiCall(alice, "/api/chat", { action: "send", peer: bobId, id: hexId("d-e-1"), text: "Temp", reply_to: null });
      await c.apiCall(alice, "/api/chat", { action: "mutate_message", target: bobId, message: { author: aliceId, id: hexId("d-e-1") }, change: { type: "delete" } });
      const editDeleted = await c.apiCall(alice, "/api/chat", {
        action: "mutate_message",
        target: bobId,
        message: { author: aliceId, id: hexId("d-e-1") },
        change: { type: "edit", text: "Too late" },
      });
      assert.equal(editDeleted.status, 400);
    },
    "T2-F06-05": async (c) => {
      const { alice, bob, bobId } = await setupUnlockedPair(c);
      await c.apiCall(bob, "/api/chat/lock", {});
      await c.openChatByLabel(alice, "Bob");
      await c.apiCall(alice, "/api/chat", { action: "send", peer: bobId, id: hexId("q-cancel"), text: "Cancel queued", reply_to: null });
      await c.apiCall(alice, "/api/chat", { action: "send", peer: bobId, id: hexId("q-keep"), text: "Deliver queued", reply_to: null });
      await c.apiCall(alice, "/api/chat", { action: "cancel_message", target: bobId, id: hexId("q-cancel") });
      await c.restartPeer(alice);
      await c.unlockExistingPeer(alice, PASS);
      await c.restartPeer(bob);
      await c.unlockExistingPeer(bob, PASS);
      await c.openChatByLabel(bob, "Alice");
      await c.waitMessageText(bob, "Deliver queued");
      assert.equal(await (await locate(bob.page, "message-stream", c.mode)).getByText("Cancel queued").count(), 0);
    },

    // ---------------- F7: Swipe-to-Reply & Contextual Actions ----------------
    "T1-F07-01": async (c) => {
      const { alice, bobId } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      await c.sendMessageUI(alice, "Reply target message");
      await c.waitMessageText(alice, "Reply target message");
      await alice.page.locator('[data-testid="message-item"], #chat-log .msg').first().click({ button: "right" }).catch(async () => {});
      const optBtn = alice.page.locator('#chat-log .msg .msg-more, [data-testid="message-actions"]').first();
      if (await optBtn.isVisible().catch(() => false)) await optBtn.click();
      await alice.page.getByRole("button", { name: /^reply$/i }).first().click();
      await (await locate(alice.page, "reply-draft", c.mode)).waitFor({ state: "visible" });
    },
    "T1-F07-02": async (c) => {
      const { alice, bob, aliceId, bobId } = await setupUnlockedPair(c);
      await c.apiCall(alice, "/api/chat", { action: "send", peer: bobId, id: hexId("orig-r"), text: "Root quote text", reply_to: null });
      await c.apiCall(alice, "/api/chat", { action: "send", peer: bobId, id: hexId("rep-r"), text: "Quoted response", reply_to: { author: aliceId, id: hexId("orig-r") } });
      await c.openChatByLabel(bob, "Alice");
      await c.waitMessageText(bob, "Quoted response");
      await (await locate(bob.page, "reply-quote", c.mode)).getByText("Root quote text").first().waitFor({ state: "visible" });
    },
    "T1-F07-03": async (c) => {
      const { alice, aliceId, bobId } = await setupUnlockedPair(c);
      await c.apiCall(alice, "/api/chat", { action: "send", peer: bobId, id: hexId("jump-orig"), text: "Anchor message", reply_to: null });
      for (let i = 0; i < 30; i++) {
        await c.apiCall(alice, "/api/chat", { action: "send", peer: bobId, id: hexId(`pad-${i}`), text: `Pad ${i}`, reply_to: null });
      }
      await c.apiCall(alice, "/api/chat", { action: "send", peer: bobId, id: hexId("jump-rep"), text: "Jump from here", reply_to: { author: aliceId, id: hexId("jump-orig") } });
      await c.openChatByLabel(alice, "Bob");
      await c.waitMessageText(alice, "Jump from here");
      const pre = await alice.page.evaluate(() => {
        const st = document.querySelector('[data-testid="message-stream"], #chat-log');
        const items = [...document.querySelectorAll('[data-testid="message-item"], #chat-log .msg')];
        const anchor = items.find((el) => el.textContent.includes("Anchor message") && !el.textContent.includes("Jump from here"));
        if (!st || !anchor) return null;
        const sr = st.getBoundingClientRect();
        const ar = anchor.getBoundingClientRect();
        return { scrollTop: st.scrollTop, anchorBottom: ar.bottom, streamTop: sr.top };
      });
      assert.ok(pre && pre.anchorBottom <= pre.streamTop + 4, `Expected Anchor message initially scrolled above viewport: ${JSON.stringify(pre)}`);
      await (await locate(alice.page, "reply-quote", c.mode)).first().click();
      await alice.page.waitForFunction((prevTop) => {
        const st = document.querySelector('[data-testid="message-stream"], #chat-log');
        const items = [...document.querySelectorAll('[data-testid="message-item"], #chat-log .msg')];
        const anchor = items.find((el) => el.textContent.includes("Anchor message") && !el.textContent.includes("Jump from here"));
        if (!st || !anchor) return false;
        const sr = st.getBoundingClientRect();
        const ar = anchor.getBoundingClientRect();
        return st.scrollTop < prevTop && ar.bottom > sr.top + 4 && ar.top < sr.bottom - 4;
      }, pre.scrollTop);
    },
    "T1-F07-04": async (c) => {
      const [alice, bob] = await Promise.all([
        c.spawnPeer("alice", { permissions: ["clipboard-read", "clipboard-write"] }),
        c.spawnPeer("bob"),
      ]);
      await Promise.all([c.unlockNewPeer(alice, PASS), c.unlockNewPeer(bob, PASS)]);
      await c.pairPeers(alice, bob, "Alice", "Bob");
      await c.openChatByLabel(alice, "Bob");
      await c.sendMessageUI(alice, "Copy this exact sentence");
      await c.waitMessageText(alice, "Copy this exact sentence");
      const optBtn = alice.page.locator('#chat-log .msg .msg-more, [data-testid="message-actions"]').first();
      if (await optBtn.isVisible().catch(() => false)) await optBtn.click();
      await alice.page.getByRole("button", { name: /copy text/i }).first().click();
      const copied = await alice.page.evaluate(() => navigator.clipboard.readText());
      assert.equal(copied, "Copy this exact sentence");
    },
    "T1-F07-05": async (c) => {
      const { alice, bobId } = await setupUnlockedPair(c);
      await c.apiCall(alice, "/api/chat", { action: "send", peer: bobId, id: hexId("ms-1"), text: "Multi 1", reply_to: null });
      await c.apiCall(alice, "/api/chat", { action: "send", peer: bobId, id: hexId("ms-2"), text: "Multi 2", reply_to: null });
      await c.openChatByLabel(alice, "Bob");
      await c.waitMessageText(alice, "Multi 1");
      await c.waitMessageText(alice, "Multi 2");
      const m1 = (await locate(alice.page, "message-item", c.mode)).filter({ hasText: "Multi 1" }).first();
      const m2 = (await locate(alice.page, "message-item", c.mode)).filter({ hasText: "Multi 2" }).first();
      const bar = (await locate(alice.page, "multi-select-bar", c.mode)).first();
      const selectToggle = await locate(alice.page, "message-select-toggle", c.mode);
      if ((await selectToggle.count()) > 0 && (await selectToggle.first().isVisible())) {
        await selectToggle.first().click();
      } else {
        const optBtn = (await locate(alice.page, "message-actions", c.mode)).first();
        await optBtn.waitFor({ state: "visible" });
        await optBtn.click();
        await alice.page.getByRole("button", { name: /^select/i }).first().click();
      }
      await bar.waitFor({ state: "visible" });
      const barInitial = (await bar.textContent()) || "";
      if (!/\b1\b/.test(barInitial)) await m1.click();
      await m2.click();
      await bar.getByText(/\b2\b/).first().waitFor({ state: "visible" });
      await bar.getByRole("button", { name: /delete/i }).first().click();
      const confirmBtn = alice.page.getByRole("button", { name: /^confirm$|^delete/i });
      if ((await confirmBtn.count()) > 0 && (await confirmBtn.first().isVisible())) {
        await confirmBtn.first().click();
      }
      const stream = await locate(alice.page, "message-stream", c.mode);
      await alice.page.waitForFunction(() => {
        const s = document.querySelector('[data-testid="message-stream"], #chat-log');
        return s && !s.textContent.includes("Multi 1") && !s.textContent.includes("Multi 2");
      });
      assert.equal(await stream.getByText("Multi 1").count(), 0);
      assert.equal(await stream.getByText("Multi 2").count(), 0);
      await bar.waitFor({ state: "hidden" });
    },
    "T2-F07-01": async (c) => {
      const { alice } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      await c.sendMessageUI(alice, "Quote draft");
      await c.waitMessageText(alice, "Quote draft");
      await alice.page.locator('#chat-log .msg .msg-more, [data-testid="message-actions"]').first().click();
      await alice.page.getByRole("button", { name: /^reply$/i }).first().click();
      await (await locate(alice.page, "reply-draft", c.mode)).waitFor({ state: "visible" });
      await alice.page.getByRole("button", { name: /cancel reply/i }).first().click();
      assert.equal(await (await locate(alice.page, "reply-draft", c.mode)).isVisible(), false);
    },
    "T2-F07-02": async (c) => {
      const { alice, aliceId, bobId } = await setupUnlockedPair(c);
      await c.apiCall(alice, "/api/chat", { action: "send", peer: bobId, id: hexId("del-orig"), text: "Will vanish", reply_to: null });
      await c.apiCall(alice, "/api/chat", { action: "send", peer: bobId, id: hexId("del-rep"), text: "Reply to deleted", reply_to: { author: aliceId, id: hexId("del-orig") } });
      await c.apiCall(alice, "/api/chat", { action: "mutate_message", target: bobId, message: { author: aliceId, id: hexId("del-orig") }, change: { type: "delete" } });
      await c.openChatByLabel(alice, "Bob");
      await c.waitMessageText(alice, "Reply to deleted");
    },
    "T2-F07-03": async (c) => {
      const { alice, aliceId, bobId } = await setupUnlockedPair(c);
      await c.apiCall(alice, "/api/chat", { action: "send", peer: aliceId, id: hexId("self-m"), text: "Private self note", reply_to: null });
      const cross = await c.apiCall(alice, "/api/chat", { action: "send", peer: bobId, id: hexId("x-rep"), text: "Cross chat quote", reply_to: { author: aliceId, id: hexId("self-m") } });
      assert.equal(cross.status, 400);
    },
    "T2-F07-04": async (c) => {
      const [alice, bob, cara] = await Promise.all([c.spawnPeer("alice"), c.spawnPeer("bob"), c.spawnPeer("cara")]);
      await Promise.all([c.unlockNewPeer(alice, PASS), c.unlockNewPeer(bob, PASS), c.unlockNewPeer(cara, PASS)]);
      const { bobId } = await c.pairPeers(alice, bob, "Alice", "Bob");
      const { bobId: caraId } = await c.pairPeers(alice, cara, "Alice", "Cara");
      const dev = await c.spawnPeer("dev");
      await c.unlockNewPeer(dev, PASS);
      const { bobId: devId } = await c.pairPeers(alice, dev, "Alice", "Dev");

      const g = (await c.apiCall(alice, "/api/chat", { action: "create_group", label: "NewcomerGrp", members: [bobId, caraId] })).data;
      await c.apiCall(alice, "/api/chat", { action: "send_group", group: g.group, id: hexId("pre-1"), text: "Pre-join secret", reply_to: null });
      const det = (await c.apiCall(alice, "/api/chat", { action: "group_details", group: g.group })).data;
      await c.apiCall(alice, "/api/chat", { action: "manage_group", group: g.group, revision: det.revision, change: { type: "add", member: devId } });
      const aliceId = (await c.apiCall(alice, "/api/chat", { action: "snapshot" })).data.device_id;
      await c.apiCall(alice, "/api/chat", { action: "send_group", group: g.group, id: hexId("post-rep"), text: "Post-join ref", reply_to: { author: aliceId, id: hexId("pre-1") } });
      await c.openChatByLabel(dev, "NewcomerGrp");
      await c.waitMessageText(dev, "Post-join ref");
    },
    "T2-F07-05": async (c) => {
      const { alice, aliceId, bobId } = await setupUnlockedPair(c, { aViewport: { width: 320, height: 760 } });
      const longText = "LongQuotedBody ".repeat(25);
      await c.apiCall(alice, "/api/chat", { action: "send", peer: bobId, id: hexId("lq-1"), text: longText, reply_to: null });
      await c.apiCall(alice, "/api/chat", { action: "send", peer: bobId, id: hexId("lq-2"), text: "Short reply", reply_to: { author: aliceId, id: hexId("lq-1") } });
      await c.openChatByLabel(alice, "Bob");
      await c.waitMessageText(alice, "Short reply");
      assert.ok((await auditViewportOverflow(alice.page)).ok);
    },

    // ---------------- F8: Message Reactions ----------------
    "T1-F08-01": async (c) => {
      const { alice } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      await c.sendMessageUI(alice, "React picker check");
      await c.waitMessageText(alice, "React picker check");
      await alice.page.locator('#chat-log .msg .msg-more, [data-testid="message-actions"]').first().click();
      const choices = await alice.page.locator('#chat-reaction-choices button, [data-testid="reaction-picker"] button').allTextContents();
      assert.deepEqual(choices.map((s) => s.trim()), ["👍", "❤️", "😂", "😮", "😢", "🙏"]);
    },
    "T1-F08-02": async (c) => {
      const { alice, bob } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      await c.openChatByLabel(bob, "Alice");
      await c.sendMessageUI(alice, "React target");
      await c.waitMessageText(bob, "React target");
      await alice.page.locator('#chat-log .msg .msg-more, [data-testid="message-actions"]').first().click();
      await alice.page.locator('#chat-reaction-choices button, [data-testid="reaction-picker"] button').filter({ hasText: "❤️" }).click();
      await (await locate(bob.page, "message-reactions", c.mode)).getByText("❤️").first().waitFor({ state: "visible" });
    },
    "T1-F08-03": async (c) => {
      const { alice, bob } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      await c.openChatByLabel(bob, "Alice");
      await c.sendMessageUI(alice, "Toggle react");
      await c.waitMessageText(alice, "Toggle react");
      await alice.page.locator('#chat-log .msg .msg-more, [data-testid="message-actions"]').first().click();
      await alice.page.locator('#chat-reaction-choices button, [data-testid="reaction-picker"] button').filter({ hasText: "👍" }).click();
      const badge = (await locate(alice.page, "message-reactions", c.mode)).locator("button").filter({ hasText: "👍" }).first();
      await badge.waitFor({ state: "visible" });
      await badge.click();
      await badge.waitFor({ state: "hidden" }).catch(async () => assert.equal(await badge.count(), 0));
    },
    "T1-F08-04": async (c) => {
      const { alice } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      await c.sendMessageUI(alice, "Replace react");
      await c.waitMessageText(alice, "Replace react");
      await alice.page.locator('#chat-log .msg .msg-more, [data-testid="message-actions"]').first().click();
      await alice.page.locator('#chat-reaction-choices button, [data-testid="reaction-picker"] button').filter({ hasText: "👍" }).click();
      await alice.page.locator('#chat-log .msg .msg-more, [data-testid="message-actions"]').first().click();
      await alice.page.locator('#chat-reaction-choices button, [data-testid="reaction-picker"] button').filter({ hasText: "😂" }).click();
      await (await locate(alice.page, "message-reactions", c.mode)).getByText("😂").first().waitFor({ state: "visible" });
      assert.equal(await (await locate(alice.page, "message-reactions", c.mode)).getByText("👍").count(), 0);
    },
    "T1-F08-05": async (c) => {
      const [alice, bob, cara] = await Promise.all([c.spawnPeer("alice"), c.spawnPeer("bob"), c.spawnPeer("cara")]);
      await Promise.all([c.unlockNewPeer(alice, PASS), c.unlockNewPeer(bob, PASS), c.unlockNewPeer(cara, PASS)]);
      const { bobId } = await c.pairPeers(alice, bob, "Alice", "Bob");
      const { bobId: caraId } = await c.pairPeers(alice, cara, "Alice", "Cara");
      const g = (await c.apiCall(alice, "/api/chat", { action: "create_group", label: "ReactGroup", members: [bobId, caraId] })).data;
      await c.apiCall(alice, "/api/chat", { action: "send_group", group: g.group, id: hexId("gr-1"), text: "Group react msg", reply_to: null });
      await c.openChatByLabel(bob, "ReactGroup");
      await c.waitMessageText(bob, "Group react msg");
      const aliceId = (await c.apiCall(alice, "/api/chat", { action: "snapshot" })).data.device_id;
      await c.apiCall(bob, "/api/chat", { action: "mutate_message", target: g.group, message: { author: aliceId, id: hexId("gr-1") }, change: { type: "react", emoji: "😮" } });
      await c.openChatByLabel(alice, "ReactGroup");
      await (await locate(alice.page, "message-reactions", c.mode)).getByText("😮").first().waitFor({ state: "visible" });
    },
    "T2-F08-01": async (c) => {
      const { alice, aliceId, bobId } = await setupUnlockedPair(c);
      await c.apiCall(alice, "/api/chat", { action: "send", peer: bobId, id: hexId("bad-r"), text: "Hi", reply_to: null });
      const res = await c.apiCall(alice, "/api/chat", { action: "mutate_message", target: bobId, message: { author: aliceId, id: hexId("bad-r") }, change: { type: "react", emoji: "💩" } });
      assert.equal(res.status, 400);
    },
    "T2-F08-02": async (c) => {
      const { alice, aliceId, bobId } = await setupUnlockedPair(c);
      await c.apiCall(alice, "/api/chat", { action: "send", peer: bobId, id: hexId("del-r"), text: "Gone", reply_to: null });
      await c.apiCall(alice, "/api/chat", { action: "mutate_message", target: bobId, message: { author: aliceId, id: hexId("del-r") }, change: { type: "delete" } });
      const res = await c.apiCall(alice, "/api/chat", { action: "mutate_message", target: bobId, message: { author: aliceId, id: hexId("del-r") }, change: { type: "react", emoji: "👍" } });
      assert.equal(res.status, 400);
    },
    "T2-F08-03": async (c) => {
      const { alice } = await setupUnlockedPair(c, { aViewport: { width: 320, height: 760 } });
      await c.openChatByLabel(alice, "Bob");
      await c.sendMessageUI(alice, "Narrow reaction check");
      await c.waitMessageText(alice, "Narrow reaction check");
      await alice.page.locator('#chat-log .msg .msg-more, [data-testid="message-actions"]').first().click();
      await alice.page.locator('#chat-reaction-choices button, [data-testid="reaction-picker"] button').filter({ hasText: "🙏" }).click();
      assert.ok((await auditViewportOverflow(alice.page)).ok);
    },
    "T2-F08-04": async (c) => {
      const { alice, bob, aliceId, bobId } = await setupUnlockedPair(c);
      await c.apiCall(alice, "/api/chat", { action: "send", peer: bobId, id: hexId("multi-r"), text: "Both react", reply_to: null });
      await c.openChatByLabel(alice, "Bob");
      await c.openChatByLabel(bob, "Alice");
      await c.waitMessageText(bob, "Both react");
      await c.apiCall(alice, "/api/chat", { action: "mutate_message", target: bobId, message: { author: aliceId, id: hexId("multi-r") }, change: { type: "react", emoji: "👍" } });
      await c.apiCall(bob, "/api/chat", { action: "mutate_message", target: aliceId, message: { author: aliceId, id: hexId("multi-r") }, change: { type: "react", emoji: "👍" } });
      await (await locate(alice.page, "message-reactions", c.mode)).getByText(/👍.*2|2/).first().waitFor({ state: "visible" });
    },
    "T2-F08-05": async (c) => {
      const { alice, aliceId, bobId } = await setupUnlockedPair(c);
      await c.apiCall(alice, "/api/chat", { action: "send", peer: bobId, id: hexId("pers-r"), text: "Persist react", reply_to: null });
      await c.apiCall(alice, "/api/chat", { action: "mutate_message", target: bobId, message: { author: aliceId, id: hexId("pers-r") }, change: { type: "react", emoji: "😢" } });
      await c.apiCall(alice, "/api/chat/lock", {});
      await alice.page.reload({ waitUntil: "domcontentloaded" });
      await c.unlockExistingPeer(alice, PASS);
      await c.openChatByLabel(alice, "Bob");
      await (await locate(alice.page, "message-reactions", c.mode)).getByText("😢").first().waitFor({ state: "visible" });
    },

    // ---------------- F9: Voice Notes ----------------
    "T1-F09-01": async (c) => {
      const { alice } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      await (await locate(alice.page, "composer-mic", c.mode)).click();
      await (await locate(alice.page, "voice-recorder", c.mode)).waitFor({ state: "visible" });
      await alice.page.locator(".recording canvas, [data-testid='voice-recorder'] canvas").first().waitFor({ state: "visible" });
      await alice.page.getByRole("button", { name: /cancel/i }).first().click();
    },
    "T1-F09-02": async (c) => {
      const { alice } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      await (await locate(alice.page, "composer-mic", c.mode)).click();
      await (await locate(alice.page, "voice-recorder", c.mode)).waitFor({ state: "visible" });
      await alice.page.getByRole("button", { name: /cancel/i }).first().click();
      assert.equal(await (await locate(alice.page, "voice-player", c.mode)).count(), 0);
    },
    "T1-F09-03": async (c) => {
      const { alice, bob } = await setupUnlockedPair(c);
      await c.openChatByLabel(bob, "Alice");
      await c.openChatByLabel(alice, "Bob");
      await (await locate(bob.page, "composer-mic", c.mode)).click();
      await bob.page.locator(".recording time, [data-testid='voice-recorder'] time").getByText("0:01").waitFor({ state: "visible" });
      await bob.page.locator(".recording, [data-testid='voice-recorder']").getByRole("button", { name: /send/i }).click();
      await (await locate(alice.page, "voice-player", c.mode)).first().waitFor({ state: "visible" });
    },
    "T1-F09-04": async (c) => {
      const { alice, bob } = await setupUnlockedPair(c);
      await c.openChatByLabel(bob, "Alice");
      await c.openChatByLabel(alice, "Bob");
      await (await locate(bob.page, "composer-mic", c.mode)).click();
      await bob.page.locator(".recording time, [data-testid='voice-recorder'] time").getByText("0:01").waitFor({ state: "visible" });
      await bob.page.locator(".recording, [data-testid='voice-recorder']").getByRole("button", { name: /send/i }).click();
      await (await locate(alice.page, "voice-player", c.mode)).first().waitFor({ state: "visible" });
      await alice.page.locator(".voice-play, [data-testid='voice-player'] button").first().click();
      await alice.page.locator(".wave .heard, [data-testid='voice-waveform'] [data-heard='true']").first().waitFor({ state: "visible" });
    },
    "T1-F09-05": async (c) => {
      const { alice, bob } = await setupUnlockedPair(c);
      await c.openChatByLabel(bob, "Alice");
      await c.openChatByLabel(alice, "Bob");
      await (await locate(bob.page, "composer-mic", c.mode)).click();
      await bob.page.locator(".recording time, [data-testid='voice-recorder'] time").getByText("0:02").waitFor({ state: "visible" });
      await bob.page.locator(".recording, [data-testid='voice-recorder']").getByRole("button", { name: /send/i }).click();
      await (await locate(alice.page, "voice-player", c.mode)).first().waitFor({ state: "visible" });
      await alice.page.locator(".voice-play, [data-testid='voice-player'] button").first().click();
      await alice.page.locator(".wave .heard, [data-testid='voice-waveform'] [data-heard='true']").first().waitFor({ state: "visible" });
      const wave = await locate(alice.page, "voice-waveform", c.mode);
      const box = await wave.first().boundingBox();
      await alice.page.mouse.click(box.x + box.width * 0.7, box.y + box.height / 2);
      await alice.page.locator(".voice-play, [data-testid='voice-player'] button").first().click();
    },
    "T2-F09-01": async (c) => {
      const alice = await c.spawnPeer("alice");
      await alice.page.addInitScript(() => {
        navigator.mediaDevices.getUserMedia = () => Promise.reject(new DOMException("Mic blocked", "NotAllowedError"));
      });
      await alice.page.reload({ waitUntil: "domcontentloaded" });
      await c.unlockNewPeer(alice, PASS);
      await alice.page.locator('[data-testid="chat-row"][data-self="true"], #chat-contacts .self-row').first().click();
      await (await locate(alice.page, "composer-mic", c.mode)).click();
      await alice.page.getByText(/couldn’t record|couldn't record|microphone/i).first().waitFor({ state: "visible" });
    },
    "T2-F09-02": async (c) => {
      const { alice, aliceId } = await setupUnlockedPair(c);
      const emptyVoice = await c.apiCall(alice, "/api/chat", {
        action: "voice_send",
        target: aliceId,
        note: { format: "webm", duration_ms: 200 },
        data: "",
      });
      assert.equal(emptyVoice.status, 400);
    },
    "T2-F09-03": async (c) => {
      const { alice, aliceId } = await setupUnlockedPair(c);
      const badPlay = await c.apiCall(alice, "/api/chat", {
        action: "voice_play",
        target: aliceId,
        author: null,
        id: "nonexistent-voice-id",
        outgoing: true,
      });
      assert.equal(badPlay.status, 400);
    },
    "T2-F09-04": async (c) => {
      const { alice, bob } = await setupUnlockedPair(c);
      await c.openChatByLabel(bob, "Alice");
      await c.openChatByLabel(alice, "Bob");
      for (let i = 0; i < 2; i++) {
        await (await locate(bob.page, "composer-mic", c.mode)).click();
        await bob.page.locator(".recording time, [data-testid='voice-recorder'] time").getByText("0:01").waitFor({ state: "visible" });
        await bob.page.locator(".recording, [data-testid='voice-recorder']").getByRole("button", { name: /send/i }).click();
      }
      const plays = alice.page.locator(".voice-play, [data-testid='voice-player'] button");
      await plays.nth(1).waitFor({ state: "visible" });
      await plays.nth(0).click();
      await plays.nth(1).click();
      assert.match((await plays.nth(0).getAttribute("aria-label")) || "", /play/i);
    },
    "T2-F09-05": async (c) => {
      const { alice } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      await (await locate(alice.page, "composer-mic", c.mode)).click();
      await (await locate(alice.page, "voice-recorder", c.mode)).waitFor({ state: "visible" });
      await c.apiCall(alice, "/api/chat/lock", {});
      await alice.page.reload({ waitUntil: "domcontentloaded" });
      await (await locate(alice.page, "passphrase-input", c.mode)).waitFor({ state: "visible" });
    },

    // ---------------- F10: Inline Media & Lightbox ----------------
    "T1-F10-01": async (c) => {
      const { alice, bob } = await setupUnlockedPair(c);
      const png = await c.makePngBuffer(alice.page, 320, 240);
      await c.openChatByLabel(alice, "Bob");
      await c.openChatByLabel(bob, "Alice");
      const dt = await alice.page.evaluateHandle((b64) => {
        const d = new DataTransfer();
        d.items.add(new File([Uint8Array.from(atob(b64), (ch) => ch.charCodeAt(0))], "drop.png", { type: "image/png" }));
        return d;
      }, png.toString("base64"));
      await alice.page.dispatchEvent("#chat-log, [data-testid='message-stream']", "drop", { dataTransfer: dt });
      await alice.page.locator("#chat-confirm-send, [data-testid='attachment-preview-strip'] button").filter({ hasText: /send/i }).first().click();
      await bob.page.waitForFunction(() => document.querySelector(".preview-card img, [data-testid='message-item'] img")?.naturalWidth === 320);
    },
    "T1-F10-02": async (c) => {
      const { alice, bob } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      await c.openChatByLabel(bob, "Alice");
      for (const [name, w, h] of [["portrait.png", 180, 360], ["landscape.png", 400, 200]]) {
        const buf = await c.makePngBuffer(alice.page, w, h);
        const fpath = path.join(c.root, name);
        writeFileSync(fpath, buf);
        await alice.page.unroute("**/api/pick").catch(() => {});
        await alice.page.route("**/api/pick", (route) => route.fulfill({ json: { path: fpath, size: buf.length } }));
        await alice.page.locator("#chat-attach, [data-testid='composer-attach']").first().click();
        await alice.page.locator("#chat-confirm-send, [data-testid='attachment-preview-strip'] button").filter({ hasText: /send/i }).first().click();
      }
      await bob.page.waitForFunction(() => document.querySelectorAll(".preview-card img, [data-testid='message-item'] img").length >= 2);
      const ratios = await bob.page.evaluate(() =>
        [...document.querySelectorAll(".preview-card img, [data-testid='message-item'] img")].map((img) => {
          const r = img.getBoundingClientRect();
          const nat = img.naturalWidth / img.naturalHeight;
          const ren = r.width / r.height;
          return Math.abs(ren - nat) / nat;
        })
      );
      for (const err of ratios) assert.ok(err <= 0.05, `Aspect distortion >5%: ${ratios}`);
    },
    "T1-F10-03": async (c) => {
      const { alice } = await setupUnlockedPair(c);
      const buf = await c.makePngBuffer(alice.page, 300, 200);
      const fpath = path.join(c.root, "lb.png");
      writeFileSync(fpath, buf);
      await alice.page.route("**/api/pick", (route) => route.fulfill({ json: { path: fpath, size: buf.length } }));
      await c.openChatByLabel(alice, "Bob");
      await alice.page.locator("#chat-attach, [data-testid='composer-attach']").first().click();
      await alice.page.locator("#chat-confirm-send, [data-testid='attachment-preview-strip'] button").filter({ hasText: /send/i }).first().click();
      const img = alice.page.locator(".preview-card img, [data-testid='message-item'] img").first();
      await img.waitFor({ state: "visible" });
      await img.click();
      const lb = await locate(alice.page, "media-lightbox", c.mode);
      await lb.waitFor({ state: "visible" });
      await lb.getByRole("button", { name: /zoom/i }).click();
      await lb.getByRole("link", { name: /download/i }).waitFor({ state: "visible" });
      await alice.page.keyboard.press("Escape");
    },
    "T1-F10-04": async (c) => {
      const { alice, bob } = await setupUnlockedPair(c);
      const clip = await alice.page.evaluate(async () => {
        const stream = await navigator.mediaDevices.getUserMedia({ video: true });
        const rec = new MediaRecorder(stream, { mimeType: "video/webm" });
        const data = new Promise((res) => { rec.ondataavailable = (e) => res(e.data); });
        rec.start();
        await new Promise((r) => setTimeout(r, 900));
        rec.stop();
        stream.getTracks().forEach((t) => t.stop());
        return Array.from(new Uint8Array(await (await data).arrayBuffer()));
      });
      const vpath = path.join(c.root, "clip.webm");
      writeFileSync(vpath, Buffer.from(clip));
      await alice.page.route("**/api/pick", (route) => route.fulfill({ json: { path: vpath, size: clip.length } }));
      await c.openChatByLabel(alice, "Bob");
      await c.openChatByLabel(bob, "Alice");
      await alice.page.locator("#chat-attach, [data-testid='composer-attach']").first().click();
      await alice.page.locator("#chat-confirm-send, [data-testid='attachment-preview-strip'] button").filter({ hasText: /send/i }).first().click();
      await bob.page.waitForFunction(() => document.querySelector(".preview-card video, [data-testid='message-item'] video")?.videoWidth > 0);
      await bob.page.locator(".preview-card:has(video), [data-testid='message-item']:has(video)").first().click();
      await bob.page.waitForFunction(() => document.querySelector(".lightbox video, [data-testid='media-lightbox'] video")?.currentTime > 0);
    },
    "T2-F10-03": async (c) => {
      const { alice, bob } = await setupUnlockedPair(c);
      const largeBuf = Buffer.alloc(16 * 1024 * 1024 + 4096, 0x41);
      const fpath = path.join(c.root, "huge.png");
      writeFileSync(fpath, largeBuf);
      await alice.page.route("**/api/pick", (route) => route.fulfill({ json: { path: fpath, size: largeBuf.length } }));
      await c.openChatByLabel(alice, "Bob");
      await c.openChatByLabel(bob, "Alice");
      await alice.page.locator("#chat-attach, [data-testid='composer-attach']").first().click();
      await alice.page.locator("#chat-confirm-send, [data-testid='attachment-preview-strip'] button").filter({ hasText: /send/i }).first().click();
      await bob.page.getByText(/tap to load|load/i).first().waitFor({ state: "visible", timeout: 20000 });
      assert.equal(await bob.page.locator(".preview-card img, [data-testid='message-item'] img").count(), 0);
    },
    "T2-F10-04": async (c) => {
      const { alice } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      const dt = await alice.page.evaluateHandle(() => {
        const d = new DataTransfer();
        d.items.add(new File(["a"], "one.txt", { type: "text/plain" }));
        d.items.add(new File(["b"], "two.txt", { type: "text/plain" }));
        return d;
      });
      await alice.page.dispatchEvent("#chat-log, [data-testid='message-stream']", "drop", { dataTransfer: dt });
      await alice.page.getByText(/one file at a time/i).first().waitFor({ state: "visible" });
    },
    "T2-F10-05": async (c) => {
      const { alice } = await setupUnlockedPair(c);
      const corruptPath = path.join(c.root, "corrupt.png");
      writeFileSync(corruptPath, Buffer.from("NOT_A_REAL_PNG_BYTES"));
      await alice.page.route("**/api/pick", (route) => route.fulfill({ json: { path: corruptPath, size: 21 } }));
      await c.openChatByLabel(alice, "Bob");
      await alice.page.locator("#chat-attach, [data-testid='composer-attach']").first().click();
      await alice.page.locator("#chat-confirm-send, [data-testid='attachment-preview-strip'] button").filter({ hasText: /send/i }).first().click();
      await alice.page.getByText(/preview unavailable|retry|download corrupt\.png/i).first().waitFor({ state: "visible" });
    },
  };
}

module.exports = { makePart1Tests, setupUnlockedPair, PASS };
