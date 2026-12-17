"use strict";

const assert = require("node:assert/strict");
const { existsSync, readFileSync, writeFileSync } = require("node:fs");
const path = require("node:path");
const { locate, hexId } = require("./desktop_helpers.cjs");
const { auditViewportOverflow, auditSettingsNoModalSprawl } = require("./r1_audit.cjs");
const { setupUnlockedPair, PASS } = require("./desktop_t1_t2_part1.cjs");

async function setupGroup3Peers(c) {
  const [alice, bob, cara] = await Promise.all([
    c.spawnPeer("alice"),
    c.spawnPeer("bob"),
    c.spawnPeer("cara"),
  ]);
  await Promise.all([
    c.unlockNewPeer(alice, PASS),
    c.unlockNewPeer(bob, PASS),
    c.unlockNewPeer(cara, PASS),
  ]);
  const p1 = await c.pairPeers(alice, bob, "Alice", "Bob");
  const p2 = await c.pairPeers(alice, cara, "Alice", "Cara");
  const gRes = await c.apiCall(alice, "/api/chat", {
    action: "create_group",
    label: "Core Squad",
    members: [p1.bobId, p2.bobId],
  });
  assert.equal(gRes.status, 200);
  const groupId = gRes.data.group;
  // Wait for group to sync to bob and cara
  const deadline = Date.now() + 15000;
  while (Date.now() < deadline) {
    const sb = (await c.apiCall(bob, "/api/chat", { action: "snapshot" })).data;
    const sc = (await c.apiCall(cara, "/api/chat", { action: "snapshot" })).data;
    if (sb.groups?.some((g) => g.id === groupId) && sc.groups?.some((g) => g.id === groupId)) {
      await Promise.all([
        alice.page.evaluate(() => typeof refreshChat === "function" && refreshChat()).catch(() => {}),
        bob.page.evaluate(() => typeof refreshChat === "function" && refreshChat()).catch(() => {}),
        cara.page.evaluate(() => typeof refreshChat === "function" && refreshChat()).catch(() => {}),
      ]);
      return { alice, bob, cara, aliceId: p1.aliceId, bobId: p1.bobId, caraId: p2.bobId, groupId };
    }
    await new Promise((r) => setTimeout(r, 150));
  }
  throw new Error("Timed out waiting for 3-peer group sync");
}

function makePart2Tests() {
  return {
    // ---------------- F11: Attachments, Resumable Transfers & Telemetry ----------------
    "T1-F11-01": async (c) => {
      const { alice } = await setupUnlockedPair(c);
      const src = path.join(c.root, "Trip notes.txt");
      writeFileSync(src, "Attachment review payload");
      await alice.page.route("**/api/pick", (route) => route.fulfill({ json: { path: src, size: 25 } }));
      await c.openChatByLabel(alice, "Bob");
      await alice.page.locator("#chat-attach, [data-testid='composer-attach']").first().click();
      const strip = await locate(alice.page, "attachment-preview-strip", c.mode);
      await strip.waitFor({ state: "visible" });
      await strip.getByText("Trip notes.txt").waitFor({ state: "visible" });
    },
    "T1-F11-02": async (c) => {
      const { alice, bob } = await setupUnlockedPair(c);
      const src = path.join(c.root, "doc.txt");
      const dst = path.join(c.root, "saved-doc.txt");
      const content = "Exact E2E transfer bytes 123456";
      writeFileSync(src, content);
      await alice.page.route("**/api/pick", (route) => route.fulfill({ json: { path: src, size: content.length } }));
      await bob.page.route("**/api/pick", (route) => route.fulfill({ json: { path: dst } }));
      await c.openChatByLabel(alice, "Bob");
      await c.openChatByLabel(bob, "Alice");
      await alice.page.locator("#chat-attach, [data-testid='composer-attach']").first().click();
      await alice.page.locator("#chat-confirm-send, [data-testid='attachment-preview-strip'] button").filter({ hasText: /send/i }).first().click();
      const saveBtn = bob.page.locator(".chat-log .chat-save, [data-testid='message-item'] button").filter({ hasText: /save/i }).first();
      await saveBtn.waitFor({ state: "visible" });
      await saveBtn.click();
      await bob.page.getByText(/saved/i).first().waitFor({ state: "visible" });
      assert.equal(readFileSync(dst, "utf8"), content);
    },
    "T1-F11-03": async (c) => {
      const { alice, bob, aliceId, bobId } = await setupUnlockedPair(c);
      const SIZE = 48 * 1024 * 1024;
      const bigFile = path.join(c.root, "telemetry.bin");
      const dstFile = path.join(c.root, "telemetry-recv.bin");
      writeFileSync(bigFile, Buffer.alloc(SIZE, 0x5a));
      await c.openChatByLabel(alice, "Bob");
      await c.openChatByLabel(bob, "Alice");

      const snapshots = [];
      const uiTexts = [];
      let polling = true;
      const tStart = Date.now();
      const pollLoop = (async () => {
        while (polling) {
          const [aSnap, bSnap, uiTxt] = await Promise.all([
            c.apiCall(alice, "/api/chat", { action: "snapshot" }).catch(() => null),
            c.apiCall(bob, "/api/chat", { action: "snapshot" }).catch(() => null),
            alice.page.locator('[data-testid="transfer-list"], #chat-transfers').first().textContent().catch(() => ""),
          ]);
          for (const t of aSnap?.data?.transfers || []) snapshots.push({ side: "alice", elapsedMs: Date.now() - tStart, ...t });
          for (const t of bSnap?.data?.transfers || []) snapshots.push({ side: "bob", elapsedMs: Date.now() - tStart, ...t });
          if (uiTxt && uiTxt.trim()) uiTexts.push(uiTxt.trim());
          await new Promise((r) => setTimeout(r, 20));
        }
      })();

      const att = await c.apiCall(alice, "/api/chat", { action: "attach_file", peer: bobId, path: bigFile });
      assert.equal(att.status, 200, `attach_file failed: ${JSON.stringify(att)}`);
      await c.waitMessageText(bob, "telemetry.bin", 20000);
      const saveRes = await c.apiCall(bob, "/api/chat", { action: "save_file", peer: aliceId, id: att.data.id, path: dstFile });
      polling = false;
      await pollLoop;
      assert.equal(saveRes.status, 200, `save_file failed: ${JSON.stringify(saveRes)}`);

      assert.ok(snapshots.length > 0, "Expected non-empty active transfer telemetry snapshots during 48 MiB transfer");
      const validEntries = snapshots.filter(
        (t) => typeof t.phase === "string" && t.phase.length > 0 && t.total === SIZE && Number.isFinite(t.bytes) && t.bytes >= 0 && t.bytes <= t.total
      );
      assert.ok(validEntries.length > 0, `Missing valid phase/bytes/total telemetry fields: ${JSON.stringify(snapshots.slice(0, 5))}`);
      const hasResumable = validEntries.some((t) => (t.phase === "Sending" || t.phase === "Receiving") && t.resumable === true);
      assert.ok(hasResumable, `Expected resumable=true on Sending/Receiving transfer telemetry: ${JSON.stringify(validEntries.slice(0, 8))}`);
      const hasRateOrUi =
        validEntries.some((t) => Number.isFinite(t.bytes_per_sec) && t.bytes_per_sec > 0) ||
        uiTexts.some((txt) => /%|\/s|mib|kib|bytes|sending|receiving|encrypting/i.test(txt));
      if (Date.now() - tStart >= 250) {
        assert.ok(hasRateOrUi, `Expected UI transfer bar telemetry or bytes_per_sec when elapsed >= 250ms; snapshots=${JSON.stringify(validEntries.slice(0, 5))}`);
      }
    },
    "T1-F11-04": async (c) => {
      const { alice, bob, aliceId, bobId } = await setupUnlockedPair(c);
      const SIZE = 64 * 1024 * 1024;
      const src = path.join(c.root, "cancel-target.bin");
      const dst = path.join(c.root, "cancel-saved.bin");
      writeFileSync(src, Buffer.alloc(SIZE, 0x3c));
      const att = await c.apiCall(alice, "/api/chat", { action: "attach_file", peer: bobId, path: src });
      assert.equal(att.status, 200, `attach_file failed: ${JSON.stringify(att)}`);
      await c.openChatByLabel(bob, "Alice");
      await c.waitMessageText(bob, "cancel-target.bin", 20000);

      const savePromise = c.apiCall(bob, "/api/chat", { action: "save_file", peer: aliceId, id: att.data.id, path: dst });
      let activeId = null;
      const deadline = Date.now() + 15000;
      while (Date.now() < deadline && !activeId) {
        const snap = (await c.apiCall(bob, "/api/chat", { action: "snapshot" })).data;
        if (snap?.transfers?.length > 0) {
          activeId = snap.transfers[0].id;
          break;
        }
        await new Promise((r) => setTimeout(r, 15));
      }
      assert.ok(activeId, "Failed to observe active transfer in Bob's snapshot before completion");
      const cancelBtn = (await locate(bob.page, "transfer-cancel", c.mode)).first();
      let cancelRes;
      if ((await cancelBtn.count()) > 0 && (await cancelBtn.isVisible())) {
        await cancelBtn.click();
        cancelRes = { status: 200, data: { cancelled: true } };
      } else {
        cancelRes = await c.apiCall(bob, "/api/chat", { action: "cancel_transfer", id: activeId });
      }
      assert.equal(cancelRes.status, 200, `cancel_transfer failed: ${JSON.stringify(cancelRes)}`);
      assert.equal(cancelRes.data?.cancelled, true, `Expected cancelled=true: ${JSON.stringify(cancelRes)}`);
      const saveRes = await savePromise;
      assert.notEqual(saveRes.status, 200, "save_file should abort with non-200 after cancel_transfer");
      assert.equal(existsSync(dst), false, "Cancelled transfer must not leave finalized destination file");
      const afterSnap = (await c.apiCall(bob, "/api/chat", { action: "snapshot" })).data;
      assert.equal((afterSnap.transfers || []).some((t) => t.id === activeId), false, "Cancelled transfer still in active transfers");
      assert.equal((afterSnap.failed_transfers || []).some((t) => t.id === activeId), false, "Cancelled transfer must not enter failed_transfers");
    },
    "T2-F11-04": async (c) => {
      const { alice } = await setupUnlockedPair(c);
      await alice.page.route("**/api/pick", (route) => route.fulfill({ json: { path: null, size: null } }));
      await c.openChatByLabel(alice, "Bob");
      await alice.page.locator("#chat-attach, [data-testid='composer-attach']").first().click();
      assert.equal(await (await locate(alice.page, "message-item", c.mode)).count(), 0);
    },
    "T2-F11-05": async (c) => {
      const { alice, bob, bobId } = await setupUnlockedPair(c);
      await c.apiCall(bob, "/api/chat/lock", {});
      await c.openChatByLabel(alice, "Bob");
      await c.apiCall(alice, "/api/chat", { action: "send", peer: bobId, id: hexId("off-q-1"), text: "Queued offline", reply_to: null });
      await alice.page.evaluate(() => typeof refreshChat === "function" && refreshChat()).catch(() => {});
      await c.waitMessageText(alice, "Queued offline");
      const res = await c.apiCall(alice, "/api/chat", { action: "retry_message", target: bobId, id: hexId("off-q-1") });
      assert.equal(res.status, 200);
      await c.apiCall(alice, "/api/chat", { action: "cancel_message", target: bobId, id: hexId("off-q-1") });
      await alice.page.evaluate(() => typeof refreshChat === "function" && refreshChat()).catch(() => {});
      assert.equal(await (await locate(alice.page, "message-stream", c.mode)).getByText("Queued offline").count(), 0);
    },

    // ---------------- F12: Message Composer & Keyboard/IME Sync ----------------
    "T1-F12-01": async (c) => {
      const { alice } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      const mic = await locate(alice.page, "composer-mic", c.mode);
      const send = await locate(alice.page, "composer-send", c.mode);
      const input = await locate(alice.page, "composer-input", c.mode);
      assert.equal(await mic.isVisible(), true);
      if (c.mode === "full") {
        assert.equal(await send.isVisible(), false, "Empty composer should hide Send until text is typed (R2)");
      }
      await input.fill("Morphing");
      assert.equal(await send.isVisible(), true);
      if (c.mode === "full") {
        assert.equal(await mic.isVisible(), false, "Mic should morph to Send while text is present (R2)");
      }
    },
    "T1-F12-02": async (c) => {
      const { alice } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      const input = await locate(alice.page, "composer-input", c.mode);
      await input.fill("Enter sends now");
      await input.press("Enter");
      assert.equal(await input.inputValue(), "");
      await c.waitMessageText(alice, "Enter sends now");
    },
    "T1-F12-03": async (c) => {
      const { alice } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      const input = await locate(alice.page, "composer-input", c.mode);
      const h1 = await input.evaluate((el) => el.clientHeight);
      await input.fill("Line 1");
      for (let i = 2; i <= 4; i++) {
        await input.press("Shift+Enter");
        await input.type(`Line ${i}`);
      }
      const h4 = await input.evaluate((el) => el.clientHeight);
      assert.ok(h4 > h1 * 1.5, `Expected multiline composer expansion (${h1} -> ${h4})`);
    },
    "T1-F12-04": async (c) => {
      const { alice } = await setupUnlockedPair(c);
      const src = path.join(c.root, "inline.txt");
      writeFileSync(src, "inline-strip");
      await alice.page.route("**/api/pick", (route) => route.fulfill({ json: { path: src, size: 12 } }));
      await c.openChatByLabel(alice, "Bob");
      await alice.page.locator("#chat-attach, [data-testid='composer-attach']").first().click();
      if (c.mode === "full") {
        assert.equal(await alice.page.locator("dialog[open]").count(), 0, "Inline attachment strip must not use modal dialog");
      }
      await (await locate(alice.page, "attachment-preview-strip", c.mode)).waitFor({ state: "visible" });
    },
    "T1-F12-05": async (c) => {
      const { alice } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      const input = await locate(alice.page, "composer-input", c.mode);
      await input.fill("keep draft");
      await alice.page.keyboard.press("Control+k");
      const search = await locate(alice.page, "chat-search", c.mode);
      assert.equal(await search.evaluate((el) => el === document.activeElement), true);
    },
    "T2-F12-01": async (c) => {
      const { alice } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      const input = await locate(alice.page, "composer-input", c.mode);
      const h1 = await input.evaluate((el) => el.clientHeight);
      await input.fill("1");
      for (let i = 2; i <= 9; i++) {
        await input.press("Shift+Enter");
        await input.type(String(i));
      }
      const h9 = await input.evaluate((el) => el.clientHeight);
      assert.ok(h9 <= h1 * 6.5, `Composer grew uncapped (${h1} -> ${h9})`);
      const headerVisible = await (await locate(alice.page, "thread-header", c.mode)).isVisible();
      assert.equal(headerVisible, true);
    },
    "T2-F12-02": async (c) => {
      const { alice } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      const input = await locate(alice.page, "composer-input", c.mode);
      const h1 = await input.evaluate((el) => el.clientHeight);
      await input.fill("A\nB\nC\nD");
      await input.evaluate((el) => el.dispatchEvent(new Event("input", { bubbles: true })));
      await input.fill("");
      await input.evaluate((el) => el.dispatchEvent(new Event("input", { bubbles: true })));
      const hAfter = await input.evaluate((el) => el.clientHeight);
      assert.ok(Math.abs(hAfter - h1) <= 4, `Composer did not shrink back (${h1} -> ${hAfter})`);
    },
    "T2-F12-03": async (c) => {
      const { alice } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      const input = await locate(alice.page, "composer-input", c.mode);
      await input.fill("Unsent draft for Bob");
      await alice.page.locator('[data-testid="chat-row"][data-self="true"], #chat-contacts .self-row').first().click();
      assert.equal(await input.inputValue(), "");
      await c.openChatByLabel(alice, "Bob");
      assert.equal(await input.inputValue(), "Unsent draft for Bob");
    },
    "T2-F12-04": async (c) => {
      const { alice, bob } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      await c.openChatByLabel(bob, "Alice");
      const input = await locate(alice.page, "composer-input", c.mode);
      await input.click();
      const text = "Fast typing verification 1234567890";
      await input.type(text, { delay: 10 });
      assert.equal(await input.inputValue(), text);
      await bob.page.getByText(/typing/i).first().waitFor({ state: "visible", timeout: 10000 });
    },
    "T2-F12-05": async (c) => {
      const { alice } = await setupUnlockedPair(c, { aViewport: { width: 320, height: 760 } });
      await c.openChatByLabel(alice, "Bob");
      const ov = await auditViewportOverflow(alice.page);
      assert.ok(ov.ok, `Narrow 320px composer overflow: ${JSON.stringify(ov)}`);
    },

    // ---------------- F13: Navigable Settings & Privacy ----------------
    "T1-F13-01": async (c) => {
      const alice = await c.spawnPeer("alice");
      await c.unlockNewPeer(alice, PASS);
      await alice.page.locator('#chat-settings, [data-testid="nav-rail"] button:has-text("Settings")').first().click();
      const res = await auditSettingsNoModalSprawl(alice.page);
      assert.ok(res.ok, `Settings must be navigable view with >=3 groups and 0 stacked <dialog>s: ${JSON.stringify(res)}`);
    },
    "T1-F13-02": async (c) => {
      const { alice, bob } = await setupUnlockedPair(c);
      const avatarPng = await c.makePngBuffer(alice.page, 96, 96);
      const avatarUri = "data:image/png;base64," + avatarPng.toString("base64");
      const res = await c.apiCall(alice, "/api/chat", {
        action: "set_profile",
        name: "Alice Renamed",
        bio: "Device-first tester",
        handle: "@alice_e2e",
        avatar: avatarUri,
      });
      assert.equal(res.status, 200);
      await c.openChatByLabel(bob, "Alice");
      await bob.page.waitForFunction(async () => {
        const s = await fetch("/api/chat", {
          method: "POST",
          headers: { "X-Syzweft-Token": TOKEN, "Content-Type": "application/json" },
          body: JSON.stringify({ action: "snapshot" }),
        }).then((r) => r.json());
        return s.contacts.some((x) => x.handle === "@alice_e2e");
      });
    },
    "T1-F13-03": async (c) => {
      const alice = await c.spawnPeer("alice");
      await c.unlockNewPeer(alice, PASS);
      await c.apiCall(alice, "/api/chat", { action: "set_privacy", privacy: { typing: false, receipts: false } });
      await c.apiCall(alice, "/api/chat/lock", {});
      await alice.page.reload({ waitUntil: "domcontentloaded" });
      await c.unlockExistingPeer(alice, PASS);
      const snap = (await c.apiCall(alice, "/api/chat", { action: "snapshot" })).data;
      assert.equal(snap.privacy.typing, false);
      assert.equal(snap.privacy.receipts, false);
    },
    "T1-F13-04": async (c) => {
      const { alice, bobId } = await setupUnlockedPair(c);
      await c.apiCall(alice, "/api/chat", { action: "set_blocked", peer: bobId, blocked: true });
      await alice.page.locator('#chat-settings, [data-testid="nav-rail"] button:has-text("Settings")').first().click();
      await alice.page.locator('#chat-open-blocked, [data-testid="settings-view"] button:has-text("Blocked")').first().click();
      await alice.page.getByText("Bob").first().waitFor({ state: "visible" });
      await alice.page.getByRole("button", { name: /unblock/i }).first().click();
      const snap = (await c.apiCall(alice, "/api/chat", { action: "snapshot" })).data;
      assert.equal(snap.blocked_contacts.length, 0);
    },
    "T1-F13-05": async (c) => {
      const alice = await c.spawnPeer("alice", { permissions: ["clipboard-read", "clipboard-write"] });
      await c.unlockNewPeer(alice, PASS);
      const devId = (await c.apiCall(alice, "/api/chat", { action: "snapshot" })).data.device_id;
      await alice.page.locator('#chat-settings, [data-testid="nav-rail"] button:has-text("Settings")').first().click();
      await alice.page.locator('#chat-copy-id, [data-testid="settings-view"] button:has-text("Copy")').first().click();
      const clip = await alice.page.evaluate(() => navigator.clipboard.readText());
      assert.equal(clip, devId);
    },
    "T2-F13-01": async (c) => {
      const alice = await c.spawnPeer("alice");
      await c.unlockNewPeer(alice, PASS);
      await alice.page.locator('#chat-settings, [data-testid="nav-rail"] button:has-text("Settings")').first().click();
      await alice.page.locator('#chat-open-blocked, [data-testid="settings-view"] button:has-text("Blocked")').first().click();
      await alice.page.getByText(/no blocked|none|empty/i).first().waitFor({ state: "visible" });
    },
    "T2-F13-02": async (c) => {
      const { alice, bob, aliceId } = await setupUnlockedPair(c);
      await c.apiCall(bob, "/api/chat", { action: "set_privacy", privacy: { typing: true, receipts: false } });
      await c.openChatByLabel(alice, "Bob");
      await c.sendMessageUI(alice, "No read receipt expected");
      await c.openChatByLabel(bob, "Alice");
      await c.waitMessageText(bob, "No read receipt expected");
      await c.apiCall(bob, "/api/chat", { action: "mark_read", target: aliceId, through: 1 });
      await new Promise((r) => setTimeout(r, 800));
      const snap = (await c.apiCall(alice, "/api/chat", { action: "snapshot" })).data;
      const bobContact = snap.contacts.find((x) => x.label === "Bob");
      assert.ok(!bobContact?.read_by, "read_by should not advance when receipts=false");
    },
    "T2-F13-03": async (c) => {
      const alice = await c.spawnPeer("alice");
      await c.unlockNewPeer(alice, PASS);
      const badAvatar = await c.apiCall(alice, "/api/chat", {
        action: "set_profile",
        name: "Alice",
        bio: "",
        handle: "",
        avatar: "data:text/plain;base64,notanimage",
      });
      assert.equal(badAvatar.status, 400);
    },
    "T2-F13-04": async (c) => {
      const alice = await c.spawnPeer("alice");
      await c.unlockNewPeer(alice, PASS);
      const badBio = await c.apiCall(alice, "/api/chat", {
        action: "set_profile",
        name: "Alice",
        bio: "B".repeat(161),
        handle: "@alice_ok",
        avatar: null,
      });
      assert.equal(badBio.status, 400, "Bio > 160 chars must be rejected with 400");
      const badHandle = await c.apiCall(alice, "/api/chat", {
        action: "set_profile",
        name: "Alice",
        bio: "Short bio",
        handle: "@" + "h".repeat(33),
        avatar: null,
      });
      assert.equal(badHandle.status, 400, "Handle > 32 chars must be rejected with 400");
      const okRes = await c.apiCall(alice, "/api/chat", {
        action: "set_profile",
        name: "A".repeat(64),
        bio: "B".repeat(160),
        handle: "@" + "h".repeat(32),
        avatar: null,
      });
      assert.equal(okRes.status, 200, `Exact max boundary profile must succeed: ${JSON.stringify(okRes)}`);
      const snap = (await c.apiCall(alice, "/api/chat", { action: "snapshot" })).data;
      assert.equal(snap.profile.handle, "@" + "h".repeat(32));
      assert.equal(snap.profile.bio, "B".repeat(160));
    },
    "T2-F13-05": async (c) => {
      for (const vp of [{ width: 1280, height: 800 }, { width: 320, height: 760 }]) {
        const p = await c.spawnPeer(`vp_${vp.width}`, { viewport: vp });
        await c.unlockNewPeer(p, PASS);
        await p.page.locator('#chat-settings, [data-testid="nav-rail"] button:has-text("Settings")').first().click();
        assert.ok((await auditViewportOverflow(p.page)).ok);
        await p.page.keyboard.press("Escape");
      }
    },

    // ---------------- F14: Device-First Network & E2EE Disclosure ----------------
    "T1-F14-01": async (c) => {
      const alice = await c.spawnPeer("alice");
      await c.unlockNewPeer(alice, PASS, { directOnly: true });
      const net = await locate(alice.page, "network-status", c.mode);
      await net.waitFor({ state: "visible" });
      assert.match(await net.textContent(), /direct only|online/i);
    },
    "T1-F14-02": async (c) => {
      const alice = await c.spawnPeer("alice");
      await c.unlockNewPeer(alice, PASS, { directOnly: true });
      const details = await locate(alice.page, "network-details", c.mode);
      await details.first().click();
      await alice.page.getByText(/direct|relay|x25519|device/i).first().waitFor({ state: "visible" });
    },
    "T1-F14-03": async (c) => {
      const alice = await c.spawnPeer("alice");
      await c.unlockNewPeer(alice, PASS, { directOnly: true });
      const netJson = JSON.parse(readFileSync(path.join(alice.stateDir, "chat-network.json"), "utf8"));
      assert.equal(netJson.direct_only, true);
    },
    "T1-F14-04": async (c) => {
      const alice = await c.spawnPeer("alice");
      await c.unlockNewPeer(alice, PASS, { directOnly: false, relayUrl: "https://relay.example.invalid/" });
      const netJson = JSON.parse(readFileSync(path.join(alice.stateDir, "chat-network.json"), "utf8"));
      assert.equal(netJson.direct_only, false);
      assert.equal(netJson.relay_url, "https://relay.example.invalid/");
    },
    "T1-F14-05": async (c) => {
      const { alice, bob, bobId } = await setupUnlockedPair(c);
      await c.apiCall(bob, "/api/chat/lock", {});
      await c.openChatByLabel(alice, "Bob");
      await c.sendMessageUI(alice, "Catch up after peer returns");
      await c.waitMessageText(alice, "Catch up after peer returns");
      await c.restartPeer(bob);
      await c.unlockExistingPeer(bob, PASS);
      await c.openChatByLabel(bob, "Alice");
      await c.waitMessageText(bob, "Catch up after peer returns");
    },
    "T2-F14-04": async (c) => {
      const { alice, bob } = await setupUnlockedPair(c, { directOnly: true });
      await c.apiCall(bob, "/api/chat/lock", {});
      await c.openChatByLabel(alice, "Bob");
      await c.sendMessageUI(alice, "Unreachable peer test");
      await c.waitMessageText(alice, "Unreachable peer test");
      const net = (await locate(alice.page, "network-status", c.mode)).first();
      await net.waitFor({ state: "visible" });
      assert.match((await net.textContent()) || "", /direct only|offline/i);
      assert.notEqual(await net.getAttribute("data-network"), "internet");
      const delivery = (await locate(alice.page, "delivery-status", c.mode)).last();
      await delivery.waitFor({ state: "visible" });
      const dAttr = (await delivery.getAttribute("data-delivery")) || "";
      const dText =
        (await delivery.getAttribute("aria-label")) ||
        (await delivery.getAttribute("title")) ||
        (await delivery.textContent()) ||
        "";
      assert.ok(dAttr === "queued" || /queued/i.test(dText), `Expected queued status indicator, got data-delivery=${dAttr} label=${dText}`);
      const input = (await locate(alice.page, "composer-input", c.mode)).first();
      assert.equal(await input.isEditable(), true);
      assert.equal(c.errors.length, 0);
    },

    // ---------------- F15: Call History ----------------
    "T1-F15-01": async (c) => {
      const { alice, bob } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      await c.openChatByLabel(bob, "Alice");
      await alice.page.locator("#chat-voice-call, [data-testid='voice-call-btn']").first().click();
      await bob.page.locator(".media-panel, [data-testid='call-panel']").getByText("Accept").click();
      await alice.page.locator("[data-ui='timer']").getByText("0:01").waitFor({ state: "visible" });
      await bob.page.locator("[data-ui='close']").click();
      await alice.page.locator("[data-ui='close']").click();
      await alice.page.locator('[data-filter="calls"], [data-testid="nav-calls"]').first().click();
      await alice.page.locator(".call-card, [data-testid='call-row']").first().waitFor({ state: "visible" });
    },
    "T1-F15-02": async (c) => {
      const { alice, bob } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      await alice.page.locator("#chat-voice-call, [data-testid='voice-call-btn']").first().click();
      await bob.page.locator(".media-panel, [data-testid='call-panel']").getByRole("button", { name: /decline|close/i }).last().click();
      await alice.page.locator("[data-ui='close']").click();
      await alice.page.locator('[data-filter="calls"], [data-testid="nav-calls"]').first().click();
      await alice.page.getByText(/declined|missed/i).first().waitFor({ state: "visible" });
    },
    "T1-F15-03": async (c) => {
      const { alice, bob } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      await c.openChatByLabel(bob, "Alice");
      await alice.page.locator("#chat-voice-call, [data-testid='voice-call-btn']").first().click();
      await bob.page.locator(".media-panel, [data-testid='call-panel']").getByText("Accept").click();
      await alice.page.locator("[data-ui='timer']").getByText("0:01").waitFor({ state: "visible" });
      await bob.page.locator("[data-ui='close']").click();
      await alice.page.locator("[data-ui='close']").click();
      await (await locate(alice.page, "message-stream", c.mode)).locator(".call-card, [data-testid='call-card']").first().waitFor({ state: "visible" });
    },
    "T1-F15-04": async (c) => {
      const { alice, bob } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      await alice.page.locator("#chat-voice-call, [data-testid='voice-call-btn']").first().click();
      await bob.page.locator(".media-panel, [data-testid='call-panel']").getByText("Accept").click();
      await alice.page.locator("[data-ui='timer']").getByText("0:01").waitFor({ state: "visible" });
      await bob.page.locator("[data-ui='close']").click();
      await alice.page.locator("[data-ui='close']").click();
      await alice.page.locator('[data-filter="calls"], [data-testid="nav-calls"]').first().click();
      await alice.page.locator(".call-card, [data-testid='call-row']").first().click();
      await (await locate(alice.page, "composer-input", c.mode)).waitFor({ state: "visible" });
    },
    "T1-F15-05": async (c) => {
      const { alice, bob } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      await alice.page.locator("#chat-voice-call, [data-testid='voice-call-btn']").first().click();
      await bob.page.locator(".media-panel, [data-testid='call-panel']").getByText("Accept").click();
      await alice.page.locator("[data-ui='timer']").getByText("0:01").waitFor({ state: "visible" });
      await bob.page.locator("[data-ui='close']").click();
      await alice.page.locator("[data-ui='close']").click();
      await alice.page.locator('[data-filter="calls"], [data-testid="nav-calls"]').first().click();
      await (await locate(alice.page, "chat-search", c.mode)).fill("Bob");
      await alice.page.locator(".call-card, [data-testid='call-row']").first().waitFor({ state: "visible" });
    },
    "T2-F15-01": async (c) => {
      const alice = await c.spawnPeer("alice");
      await c.unlockNewPeer(alice, PASS);
      await alice.page.locator('[data-filter="calls"], [data-testid="nav-calls"]').first().click();
      await alice.page.getByText(/no recent calls/i).first().waitFor({ state: "visible" });
    },
    "T2-F15-02": async (c) => {
      const { alice, bob } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      await alice.page.locator("#chat-voice-call, [data-testid='voice-call-btn']").first().click();
      await bob.page.locator(".media-panel, [data-testid='call-panel']").waitFor({ state: "visible" });
      await alice.page.locator("[data-ui='close']").click();
      await bob.page.locator('[data-filter="calls"], [data-testid="nav-calls"]').first().click();
      await bob.page.getByText(/missed/i).first().waitFor({ state: "visible" });
    },
    "T2-F15-03": async (c) => {
      const { alice, bob, groupId } = await setupGroup3Peers(c);
      await c.openChatByLabel(alice, "Core Squad");
      await alice.page.locator("#chat-voice-call, [data-testid='voice-call-btn']").first().click();
      await bob.page.locator(".media-panel, [data-testid='call-panel']").getByText("Accept").click();
      await alice.page.locator("[data-ui='timer']").getByText("0:01").waitFor({ state: "visible" });
      await alice.page.locator("[data-ui='close']").click();
      await bob.page.locator("[data-ui='close']").click().catch(() => {});
      await alice.page.locator('[data-filter="calls"], [data-testid="nav-calls"]').first().click();
      await alice.page.getByText("Core Squad").first().waitFor({ state: "visible" });
    },
    "T2-F15-04": async (c) => {
      const { alice, bob, bobId } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      await alice.page.locator("#chat-voice-call, [data-testid='voice-call-btn']").first().click();
      await bob.page.locator(".media-panel, [data-testid='call-panel']").getByText("Accept").click();
      await alice.page.locator("[data-ui='timer']").getByText("0:01").waitFor({ state: "visible" });
      await bob.page.locator("[data-ui='close']").click();
      await alice.page.locator("[data-ui='close']").click();
      await c.apiCall(alice, "/api/chat", { action: "delete_contact", target: bobId });
      await alice.page.evaluate(() => typeof refreshChat === "function" && refreshChat()).catch(() => {});
      await alice.page.locator('[data-filter="calls"], [data-testid="nav-calls"]').first().click();
      assert.equal(await alice.page.locator(".call-card, [data-testid='call-row']").filter({ hasText: "Bob" }).count(), 0);
    },
    "T2-F15-05": async (c) => {
      const { alice, bob } = await setupUnlockedPair(c, { aViewport: { width: 320, height: 760 } });
      await c.openChatByLabel(alice, "Bob");
      await alice.page.locator("#chat-voice-call, [data-testid='voice-call-btn']").first().click();
      await bob.page.locator(".media-panel, [data-testid='call-panel']").getByText("Accept").click();
      await alice.page.locator("[data-ui='timer']").getByText("0:01").waitFor({ state: "visible" });
      await bob.page.locator("[data-ui='close']").click();
      await alice.page.locator("[data-ui='close']").click();
      await alice.page.locator('#chat-back, [aria-label="Back to chats"]').first().click();
      await alice.page.locator('[data-filter="calls"], [data-testid="nav-calls"]').first().click();
      assert.ok((await auditViewportOverflow(alice.page)).ok);
    },

    // ---------------- F16: Incoming & Active Calls (WebRTC) ----------------
    "T1-F16-01": async (c) => {
      const { alice, bob } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      await alice.page.locator("#chat-voice-call, [data-testid='voice-call-btn']").first().click();
      await bob.page.locator(".media-panel, [data-testid='call-panel']").getByText("Accept").click();
      await alice.page.locator("[data-ui='timer']").getByText("0:01").waitFor({ state: "visible" });
      await bob.page.locator("[data-ui='timer']").getByText("0:01").waitFor({ state: "visible" });
      await bob.page.locator("[data-ui='close']").click();
      await alice.page.locator(".media-panel, [data-testid='call-panel']").getByText("Call ended.").waitFor({ state: "visible" });
      await alice.page.locator("[data-ui='close']").click();
    },
    "T1-F16-02": async (c) => {
      const { alice, bob } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      await alice.page.locator("#chat-video-call, [data-testid='video-call-btn']").first().click();
      await bob.page.locator(".media-panel, [data-testid='call-panel']").getByText("Accept").click();
      await alice.page.waitForFunction(() => document.querySelector(".remote video, [data-ui='streams'] video")?.videoWidth > 0);
      await bob.page.locator("[data-ui='close']").click();
      await alice.page.locator("[data-ui='close']").click();
    },
    "T1-F16-03": async (c) => {
      const { alice, bob } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      await alice.page.locator("#chat-voice-call, [data-testid='voice-call-btn']").first().click();
      await bob.page.locator(".media-panel, [data-testid='call-panel']").getByText("Accept").click();
      const mute = alice.page.locator("[data-ui='mute']");
      await mute.waitFor({ state: "visible" });
      await mute.click();
      assert.match((await mute.getAttribute("aria-label")) || "", /unmute/i);
      await mute.click();
      assert.match((await mute.getAttribute("aria-label")) || "", /^mute/i);
      await bob.page.locator("[data-ui='close']").click();
      await alice.page.locator("[data-ui='close']").click();
    },
    "T1-F16-04": async (c) => {
      const { alice, bob } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      await alice.page.locator("#chat-video-call, [data-testid='video-call-btn']").first().click();
      await bob.page.locator(".media-panel, [data-testid='call-panel']").getByText("Accept").click();
      const cam = alice.page.locator("[data-ui='camera']");
      await cam.waitFor({ state: "visible" });
      await cam.click();
      assert.match((await cam.getAttribute("aria-label")) || "", /on/i);
      await cam.click();
      await bob.page.locator("[data-ui='close']").click();
      await alice.page.locator("[data-ui='close']").click();
    },
    "T1-F16-05": async (c) => {
      const { alice, bob } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      await alice.page.locator("#chat-voice-call, [data-testid='voice-call-btn']").first().click();
      await bob.page.locator(".media-panel, [data-testid='call-panel']").getByRole("button", { name: /decline|close/i }).last().click();
      await alice.page.locator(".media-panel, [data-testid='call-panel']").getByText(/call ended|declined/i).waitFor({ state: "visible" });
      await alice.page.locator("[data-ui='close']").click();
    },
    "T2-F16-01": async (c) => {
      const { alice, aliceId, bobId } = await setupUnlockedPair(c);
      const assertCallDisabled = async (label) => {
        for (const key of ["voice-call-btn", "video-call-btn"]) {
          const btn = await locate(alice.page, key, c.mode);
          if ((await btn.count()) > 0 && (await btn.first().isVisible())) {
            assert.equal(await btn.first().isEnabled(), false, `${key} must be hidden or disabled on ${label}`);
          }
        }
      };
      await alice.page.locator('[data-testid="chat-row"][data-self="true"], #chat-contacts .self-row').first().click();
      await (await locate(alice.page, "composer-input", c.mode)).first().waitFor({ state: "visible" });
      await assertCallDisabled("self-chat");
      const selfRoom = await c.apiCall(alice, "/api/chat", { action: "call_room", target: aliceId });
      assert.equal(selfRoom.status, 400, "call_room on self must fail with 400");

      await c.apiCall(alice, "/api/chat", { action: "set_blocked", peer: bobId, blocked: true });
      await alice.page.evaluate(() => typeof refreshChat === "function" && refreshChat()).catch(() => {});
      await alice.page.locator('[data-testid="chat-row"], #chat-contacts > button').filter({ hasText: "Bob" }).first().click();
      await (await locate(alice.page, "blocked-banner", c.mode)).first().waitFor({ state: "visible" });
      await assertCallDisabled("blocked contact");
      const blkRoom = await c.apiCall(alice, "/api/chat", { action: "call_room", target: bobId });
      assert.equal(blkRoom.status, 400, "call_room on blocked peer must fail with 400");
    },
    "T2-F16-02": async (c) => {
      const { alice } = await setupUnlockedPair(c);
      await alice.page.addInitScript(() => {
        navigator.mediaDevices.getUserMedia = () => Promise.reject(new DOMException("Mic denied", "NotAllowedError"));
      });
      await alice.page.reload({ waitUntil: "domcontentloaded" });
      await c.unlockExistingPeer(alice, PASS);
      await c.openChatByLabel(alice, "Bob");
      await alice.page.locator("#chat-voice-call, [data-testid='voice-call-btn']").first().click();
      await alice.page.locator("[data-ui='status']").getByText(/permission|denied|microphone|error|unavailable/i).waitFor({ state: "visible" });
    },
    "T2-F16-03": async (c) => {
      const { alice, bob } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      await alice.page.locator("#chat-voice-call, [data-testid='voice-call-btn']").first().click();
      await bob.page.locator(".media-panel, [data-testid='call-panel']").waitFor({ state: "visible" });
      await alice.page.locator("[data-ui='close']").click();
      await bob.page.locator(".media-panel, [data-testid='call-panel']").waitFor({ state: "hidden", timeout: 10000 }).catch(async () => {
        await bob.page.locator("[data-ui='status']").getByText(/ended|missed/i).waitFor({ state: "visible" });
      });
    },
    "T2-F16-04": async (c) => {
      const { alice, bob, caraId, groupId } = await setupGroup3Peers(c);
      await c.openChatByLabel(alice, "Core Squad");
      await alice.page.locator("#chat-video-call, [data-testid='video-call-btn']").first().click();
      await bob.page.locator(".media-panel, [data-testid='call-panel']").getByText("Accept").click();
      await alice.page.locator("[data-ui='timer']").getByText("0:01").waitFor({ state: "visible" });
      const det = (await c.apiCall(alice, "/api/chat", { action: "group_details", group: groupId })).data;
      await c.apiCall(alice, "/api/chat", {
        action: "manage_group",
        group: groupId,
        revision: det.revision,
        change: { type: "remove", member: caraId },
      });
      for (const peer of [alice, bob]) {
        await peer.page
          .locator("[data-ui='status']")
          .getByText(/membership changed|no longer available|ended/i)
          .waitFor({ state: "visible", timeout: 15000 });
        assert.equal(await peer.page.locator("[data-ui='mute']").isVisible(), false, `${peer.name} mute must hide after stopCall()`);
        const closeBtn = peer.page.locator("[data-ui='close']");
        assert.match((await closeBtn.textContent()) || "", /close/i);
        await closeBtn.click();
      }
    },
    "T2-F16-05": async (c) => {
      const { alice, bob } = await setupUnlockedPair(c, { aViewport: { width: 320, height: 760 } });
      await c.openChatByLabel(alice, "Bob");
      await alice.page.locator("#chat-voice-call, [data-testid='voice-call-btn']").first().click();
      await bob.page.locator(".media-panel, [data-testid='call-panel']").getByText("Accept").click();
      await alice.page.locator("[data-ui='timer']").getByText("0:01").waitFor({ state: "visible" });
      assert.ok((await auditViewportOverflow(alice.page)).ok);
      await bob.page.locator("[data-ui='close']").click();
      await alice.page.locator("[data-ui='close']").click();
    },

    // ---------------- F17: Contact Profiles & Moderation ----------------
    "T1-F17-01": async (c) => {
      const { alice } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      await alice.page.locator("#chat-peer-trigger, [data-testid='thread-header'] button").first().click();
      const pv = await locate(alice.page, "contact-profile-view", c.mode);
      await pv.waitFor({ state: "visible" });
      await pv.getByText("Bob").first().waitFor({ state: "visible" });
    },
    "T1-F17-02": async (c) => {
      const { alice, bobId } = await setupUnlockedPair(c);
      await c.apiCall(alice, "/api/chat", { action: "rename", peer: bobId, label: "Bob Work" });
      await alice.page.evaluate(() => typeof refreshChat === "function" && refreshChat()).catch(() => {});
      await c.openChatByLabel(alice, "Bob Work");
    },
    "T1-F17-03": async (c) => {
      const { alice } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      await alice.page.locator("#chat-peer-trigger, [data-testid='thread-header'] button").first().click();
      const pv = await locate(alice.page, "contact-profile-view", c.mode);
      await pv.getByRole("button", { name: /mute/i }).first().click();
      const snap = (await c.apiCall(alice, "/api/chat", { action: "snapshot" })).data;
      assert.equal(snap.contacts[0].muted, true);
    },
    "T1-F17-04": async (c) => {
      const { alice } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      await alice.page.locator("#chat-peer-trigger, [data-testid='thread-header'] button").first().click();
      await alice.page.getByRole("button", { name: /block contact/i }).first().click();
      await alice.page.getByRole("button", { name: /^confirm$/i }).click().catch(() => {});
      await (await locate(alice.page, "blocked-banner", c.mode)).waitFor({ state: "visible" });
      await alice.page.getByRole("button", { name: /unblock/i }).first().click();
      await (await locate(alice.page, "composer-input", c.mode)).waitFor({ state: "visible" });
    },
    "T1-F17-05": async (c) => {
      const { alice, bobId } = await setupUnlockedPair(c);
      const res = await c.apiCall(alice, "/api/chat", {
        action: "report_contact",
        target: bobId,
        reason: "Spam",
        note: "E2E report verification",
        block_and_delete: true,
      });
      assert.equal(res.status, 200);
      const snap = (await c.apiCall(alice, "/api/chat", { action: "snapshot" })).data;
      assert.equal(snap.contacts.length, 0);
      assert.ok(snap.reports_count >= 1);
    },
    "T2-F17-01": async (c) => {
      const { alice, bobId } = await setupUnlockedPair(c);
      await c.apiCall(alice, "/api/chat", { action: "set_muted", target: bobId, muted: true });
      await c.apiCall(alice, "/api/chat/lock", {});
      await alice.page.reload({ waitUntil: "domcontentloaded" });
      await c.unlockExistingPeer(alice, PASS);
      const snap = (await c.apiCall(alice, "/api/chat", { action: "snapshot" })).data;
      assert.equal(snap.contacts[0].muted, true);
    },
    "T2-F17-02": async (c) => {
      const { alice, bobId } = await setupUnlockedPair(c);
      await c.apiCall(alice, "/api/chat", { action: "set_blocked", peer: bobId, blocked: true });
      const res = await c.apiCall(alice, "/api/chat", { action: "send", peer: bobId, id: hexId("blk-1"), text: "Blocked", reply_to: null });
      assert.equal(res.status, 400);
    },
    "T2-F17-03": async (c) => {
      const { alice, bobId } = await setupUnlockedPair(c);
      await c.apiCall(alice, "/api/chat", { action: "rename", peer: bobId, label: "" });
      const snap = (await c.apiCall(alice, "/api/chat", { action: "snapshot" })).data;
      assert.ok(snap.contacts[0].label.length > 0);
    },
    "T2-F17-04": async (c) => {
      const { alice, bobId } = await setupUnlockedPair(c);
      await c.apiCall(alice, "/api/chat", { action: "delete_contact", target: bobId });
      const snap = (await c.apiCall(alice, "/api/chat", { action: "snapshot" })).data;
      assert.equal(snap.contacts.length, 0);
    },
    "T2-F17-05": async (c) => {
      const { alice, bobId } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      await alice.page.locator("#chat-peer-trigger, [data-testid='thread-header'] button").first().click();
      await alice.page.getByRole("button", { name: /report contact/i }).first().click();
      for (const chip of ["Spam", "Harassment", "Impersonation", "Abuse"]) {
        await alice.page.getByText(chip, { exact: true }).first().waitFor({ state: "visible" });
      }
      await alice.page.getByText("Abuse", { exact: true }).first().click();
      const noteBox = alice.page.locator("#chat-report-note, [data-testid='report-note']").or(alice.page.getByLabel(/details/i)).first();
      await noteBox.waitFor({ state: "visible" });
      assert.equal(await noteBox.getAttribute("maxlength"), "300");
      await noteBox.click();
      await noteBox.pressSequentially("R".repeat(305));
      assert.equal((await noteBox.inputValue()).length, 300, "UI report textarea must enforce maxlength=300");
      const blockToggle = alice.page.getByLabel(/block/i).first();
      if (await blockToggle.isChecked()) await blockToggle.uncheck();
      await alice.page.getByRole("button", { name: /submit report/i }).first().click();
      await alice.page.waitForFunction(async () => {
        const s = await fetch("/api/chat", {
          method: "POST",
          headers: { "X-Syzweft-Token": TOKEN, "Content-Type": "application/json" },
          body: JSON.stringify({ action: "snapshot" }),
        }).then((r) => r.json());
        return (s.reports_count || 0) >= 1;
      });

      const emptyReason = await c.apiCall(alice, "/api/chat", {
        action: "report_contact",
        target: bobId,
        reason: "",
        note: "Missing reason",
        block_and_delete: false,
      });
      assert.equal(emptyReason.status, 400);
      const tooLongApi = await c.apiCall(alice, "/api/chat", {
        action: "report_contact",
        target: bobId,
        reason: "Abuse",
        note: "R".repeat(401),
        block_and_delete: false,
      });
      assert.equal(tooLongApi.status, 400);
      const okApi = await c.apiCall(alice, "/api/chat", {
        action: "report_contact",
        target: bobId,
        reason: "Abuse",
        note: "R".repeat(300),
        block_and_delete: false,
      });
      assert.equal(okApi.status, 200);
    },

    // ---------------- F18: Group Creation & Management ----------------
    "T1-F18-01": async (c) => {
      const { bob, cara } = await setupGroup3Peers(c);
      await c.openChatByLabel(bob, "Core Squad");
      await c.openChatByLabel(cara, "Core Squad");
    },
    "T1-F18-02": async (c) => {
      const { alice, bob, cara } = await setupGroup3Peers(c);
      await c.openChatByLabel(alice, "Core Squad");
      await c.openChatByLabel(bob, "Core Squad");
      await c.openChatByLabel(cara, "Core Squad");
      await c.sendMessageUI(alice, "Group broadcast test");
      await c.waitMessageText(bob, "Group broadcast test");
      await c.waitMessageText(cara, "Group broadcast test");
    },
    "T1-F18-03": async (c) => {
      const { alice } = await setupGroup3Peers(c);
      await c.openChatByLabel(alice, "Core Squad");
      await alice.page.locator("#chat-peer-trigger, [data-testid='thread-header'] button").first().click();
      const gv = await locate(alice.page, "group-info-view", c.mode);
      await gv.waitFor({ state: "visible" });
      await gv.getByText(/owner/i).first().waitFor({ state: "visible" });
    },
    "T1-F18-04": async (c) => {
      const { alice, bob, bobId, groupId } = await setupGroup3Peers(c);
      const dev = await c.spawnPeer("dev");
      await c.unlockNewPeer(dev, PASS);
      const { bobId: devId } = await c.pairPeers(alice, dev, "Alice", "Dev");

      let det = (await c.apiCall(alice, "/api/chat", { action: "group_details", group: groupId })).data;
      await c.apiCall(alice, "/api/chat", { action: "manage_group", group: groupId, revision: det.revision, change: { type: "set_admin", member: bobId, enabled: true } });
      await new Promise((r) => setTimeout(r, 500));
      det = (await c.apiCall(bob, "/api/chat", { action: "group_details", group: groupId })).data;
      await c.apiCall(bob, "/api/chat", { action: "manage_group", group: groupId, revision: det.revision, change: { type: "rename", label: "Renamed Squad" } });
      det = (await c.apiCall(alice, "/api/chat", { action: "group_details", group: groupId })).data;
      await c.apiCall(alice, "/api/chat", { action: "manage_group", group: groupId, revision: det.revision, change: { type: "add", member: devId } });
      await c.openChatByLabel(dev, "Renamed Squad");
    },
    "T1-F18-05": async (c) => {
      const { alice, bob, cara, caraId, groupId } = await setupGroup3Peers(c);
      const det = (await c.apiCall(alice, "/api/chat", { action: "group_details", group: groupId })).data;
      await c.apiCall(alice, "/api/chat", { action: "manage_group", group: groupId, revision: det.revision, change: { type: "remove", member: caraId } });
      await new Promise((r) => setTimeout(r, 500));
      await cara.page.evaluate(() => typeof refreshChat === "function" && refreshChat()).catch(() => {});
      await cara.page.locator('[data-testid="chat-row"], #chat-contacts > button').filter({ hasText: "Core Squad" }).first().click();
      await (await locate(cara.page, "group-inactive-banner", c.mode)).waitFor({ state: "visible" });
      await c.apiCall(bob, "/api/chat", { action: "manage_group", group: groupId, revision: det.revision + 1, change: { type: "leave" } });
    },
    "T2-F18-01": async (c) => {
      const { alice, bobId } = await setupUnlockedPair(c);
      const bad = await c.apiCall(alice, "/api/chat", { action: "create_group", label: "TooSmall", members: [bobId] });
      assert.equal(bad.status, 400);
    },
    "T2-F18-02": async (c) => {
      const { bob, groupId } = await setupGroup3Peers(c);
      const det = (await c.apiCall(bob, "/api/chat", { action: "group_details", group: groupId })).data;
      const nonAdminRename = await c.apiCall(bob, "/api/chat", {
        action: "manage_group",
        group: groupId,
        revision: det.revision,
        change: { type: "rename", label: "Unauthorized" },
      });
      assert.equal(nonAdminRename.status, 400);
    },
    "T2-F18-03": async (c) => {
      const { alice, cara, caraId, groupId } = await setupGroup3Peers(c);
      const det = (await c.apiCall(alice, "/api/chat", { action: "group_details", group: groupId })).data;
      await c.apiCall(alice, "/api/chat", { action: "manage_group", group: groupId, revision: det.revision, change: { type: "remove", member: caraId } });
      const postRemove = await c.apiCall(cara, "/api/chat", { action: "send_group", group: groupId, id: hexId("rm-1"), text: "Should fail", reply_to: null });
      assert.equal(postRemove.status, 400);
    },
    "T2-F18-04": async (c) => {
      const { alice, groupId } = await setupGroup3Peers(c);
      await c.apiCall(alice, "/api/chat", { action: "send_group", group: groupId, id: hexId("secret-pre"), text: "Pre-join private", reply_to: null });
      const dev = await c.spawnPeer("dev");
      await c.unlockNewPeer(dev, PASS);
      const { bobId: devId } = await c.pairPeers(alice, dev, "Alice", "Dev");
      const det = (await c.apiCall(alice, "/api/chat", { action: "group_details", group: groupId })).data;
      await c.apiCall(alice, "/api/chat", { action: "manage_group", group: groupId, revision: det.revision, change: { type: "add", member: devId } });
      await c.openChatByLabel(dev, "Core Squad");
      assert.equal(await (await locate(dev.page, "message-stream", c.mode)).getByText("Pre-join private").count(), 0);
    },
    "T2-F18-05": async (c) => {
      const { alice, bob, cara, groupId } = await setupGroup3Peers(c);
      const src = path.join(c.root, "grp.txt");
      const outB = path.join(c.root, "bob-grp.txt");
      const outC = path.join(c.root, "cara-grp.txt");
      writeFileSync(src, "Group shared attachment bytes");
      const att = await c.apiCall(alice, "/api/chat", { action: "attach_group_file", group: groupId, path: src });
      assert.equal(att.status, 200);
      await c.openChatByLabel(bob, "Core Squad");
      await c.openChatByLabel(cara, "Core Squad");
      await c.waitMessageText(bob, "grp.txt");
      await c.waitMessageText(cara, "grp.txt");
      const aliceId = (await c.apiCall(alice, "/api/chat", { action: "snapshot" })).data.device_id;
      await c.apiCall(bob, "/api/chat", { action: "save_group_file", group: groupId, author: aliceId, id: att.data.id, path: outB });
      await c.apiCall(cara, "/api/chat", { action: "save_group_file", group: groupId, author: aliceId, id: att.data.id, path: outC });
      assert.equal(readFileSync(outB, "utf8"), "Group shared attachment bytes");
      assert.equal(readFileSync(outC, "utf8"), "Group shared attachment bytes");
    },

    // ---------------- F19: Shared Media Gallery ----------------
    "T1-F19-01": async (c) => {
      const { alice } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      await alice.page.locator("#chat-thread-menu summary, [data-testid='thread-options']").first().click();
      await alice.page.locator("#chat-shared, [data-testid='open-shared-media']").first().click();
      await (await locate(alice.page, "shared-media-view", c.mode)).waitFor({ state: "visible" });
    },
    "T1-F19-02": async (c) => {
      const { alice } = await setupUnlockedPair(c);
      const png = await c.makePngBuffer(alice.page, 240, 240);
      const fp = path.join(c.root, "gal.png");
      writeFileSync(fp, png);
      await alice.page.route("**/api/pick", (route) => route.fulfill({ json: { path: fp, size: png.length } }));
      await c.openChatByLabel(alice, "Bob");
      await alice.page.locator("#chat-attach, [data-testid='composer-attach']").first().click();
      await alice.page.locator("#chat-confirm-send, [data-testid='attachment-preview-strip'] button").filter({ hasText: /send/i }).first().click();
      await alice.page.locator("#chat-thread-menu summary, [data-testid='thread-options']").first().click();
      await alice.page.locator("#chat-shared, [data-testid='open-shared-media']").first().click();
      await alice.page.locator(".gallery img, [data-testid='shared-media-view'] img").first().waitFor({ state: "visible" });
    },
    "T1-F19-03": async (c) => {
      const { alice } = await setupUnlockedPair(c);
      const clip = await alice.page.evaluate(async () => {
        const s = await navigator.mediaDevices.getUserMedia({ video: true });
        const r = new MediaRecorder(s, { mimeType: "video/webm" });
        const d = new Promise((res) => { r.ondataavailable = (e) => res(e.data); });
        r.start(); await new Promise((w) => setTimeout(w, 800)); r.stop();
        s.getTracks().forEach((t) => t.stop());
        return Array.from(new Uint8Array(await (await d).arrayBuffer()));
      });
      const fp = path.join(c.root, "gal.webm");
      writeFileSync(fp, Buffer.from(clip));
      await alice.page.route("**/api/pick", (route) => route.fulfill({ json: { path: fp, size: clip.length } }));
      await c.openChatByLabel(alice, "Bob");
      await alice.page.locator("#chat-attach, [data-testid='composer-attach']").first().click();
      await alice.page.locator("#chat-confirm-send, [data-testid='attachment-preview-strip'] button").filter({ hasText: /send/i }).first().click();
      await alice.page.locator("#chat-thread-menu summary, [data-testid='thread-options']").first().click();
      await alice.page.locator("#chat-shared, [data-testid='open-shared-media']").first().click();
      await alice.page.locator(".gallery-tabs, [data-testid='shared-media-view']").getByText("Videos").click();
      await alice.page.locator(".gallery video, [data-testid='shared-media-view'] video").first().waitFor({ state: "visible" });
    },
    "T1-F19-04": async (c) => {
      const { alice } = await setupUnlockedPair(c);
      const fp = path.join(c.root, "spec.pdf");
      writeFileSync(fp, "%PDF-1.4\n%test");
      await alice.page.route("**/api/pick", (route) => route.fulfill({ json: { path: fp, size: 14 } }));
      await c.openChatByLabel(alice, "Bob");
      await alice.page.locator("#chat-attach, [data-testid='composer-attach']").first().click();
      await alice.page.locator("#chat-confirm-send, [data-testid='attachment-preview-strip'] button").filter({ hasText: /send/i }).first().click();
      await alice.page.locator("#chat-thread-menu summary, [data-testid='thread-options']").first().click();
      await alice.page.locator("#chat-shared, [data-testid='open-shared-media']").first().click();
      await alice.page.locator(".gallery-tabs, [data-testid='shared-media-view']").getByText("Docs").click();
      await (await locate(alice.page, "shared-media-view", c.mode)).getByText("spec.pdf").first().waitFor({ state: "visible" });
    },
    "T1-F19-05": async (c) => {
      const { alice } = await setupUnlockedPair(c);
      const png = await c.makePngBuffer(alice.page, 200, 200);
      const fp = path.join(c.root, "gal-lb.png");
      writeFileSync(fp, png);
      await alice.page.route("**/api/pick", (route) => route.fulfill({ json: { path: fp, size: png.length } }));
      await c.openChatByLabel(alice, "Bob");
      await alice.page.locator("#chat-attach, [data-testid='composer-attach']").first().click();
      await alice.page.locator("#chat-confirm-send, [data-testid='attachment-preview-strip'] button").filter({ hasText: /send/i }).first().click();
      await alice.page.locator("#chat-thread-menu summary, [data-testid='thread-options']").first().click();
      await alice.page.locator("#chat-shared, [data-testid='open-shared-media']").first().click();
      await alice.page.locator(".gallery img, [data-testid='shared-media-view'] img").first().click();
      await (await locate(alice.page, "media-lightbox", c.mode)).waitFor({ state: "visible" });
    },
    "T2-F19-01": async (c) => {
      const { alice } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      await alice.page.locator("#chat-thread-menu summary, [data-testid='thread-options']").first().click();
      await alice.page.locator("#chat-shared, [data-testid='open-shared-media']").first().click();
      await (await locate(alice.page, "shared-media-view", c.mode)).getByText(/no photos|no shared|empty/i).first().waitFor({ state: "visible" });
    },
    "T2-F19-02": async (c) => {
      const alice = await c.spawnPeer("alice");
      await c.unlockNewPeer(alice, PASS);
      await alice.page.locator("#chat-quick-files, [data-testid='nav-rail'] button:has-text('Files')").first().click();
      await alice.page.getByText(/no files|shared media|pair|start/i).first().waitFor({ state: "visible" });
    },
    "T2-F19-03": async (c) => {
      const { alice, aliceId, bobId } = await setupUnlockedPair(c);
      const png = await c.makePngBuffer(alice.page, 100, 100);
      const fp = path.join(c.root, "delgal.png");
      writeFileSync(fp, png);
      await alice.page.route("**/api/pick", (route) => route.fulfill({ json: { path: fp, size: png.length } }));
      await c.openChatByLabel(alice, "Bob");
      await alice.page.locator("#chat-attach, [data-testid='composer-attach']").first().click();
      await alice.page.locator("#chat-confirm-send, [data-testid='attachment-preview-strip'] button").filter({ hasText: /send/i }).first().click();
      const conv = (await c.apiCall(alice, "/api/chat", { action: "conversation", peer: bobId })).data;
      const msgId = conv.messages[0].id;
      await c.apiCall(alice, "/api/chat", { action: "delete_local_message", target: bobId, id: msgId, author: aliceId });
      await alice.page.locator("#chat-thread-menu summary, [data-testid='thread-options']").first().click();
      await alice.page.locator("#chat-shared, [data-testid='open-shared-media']").first().click();
      assert.equal(await alice.page.locator(".gallery img, [data-testid='shared-media-view'] img").count(), 0);
    },
    "T2-F19-04": async (c) => {
      const { alice, bobId } = await setupUnlockedPair(c);
      const fp = path.join(c.root, "first.png");
      writeFileSync(fp, await c.makePngBuffer(alice.page, 80, 80));
      await c.apiCall(alice, "/api/chat", { action: "attach_file", peer: bobId, path: fp });
      for (let i = 0; i < 125; i++) {
        await c.apiCall(alice, "/api/chat", { action: "send", peer: bobId, id: hexId(`p-${i}`), text: `Msg ${i}`, reply_to: null });
      }
      await c.openChatByLabel(alice, "Bob");
      await alice.page.locator("#chat-thread-menu summary, [data-testid='thread-options']").first().click();
      await alice.page.locator("#chat-shared, [data-testid='open-shared-media']").first().click();
      await alice.page.locator(".gallery img, [data-testid='shared-media-view'] img").first().waitFor({ state: "visible" });
    },
    "T2-F19-05": async (c) => {
      const { alice } = await setupUnlockedPair(c, { aViewport: { width: 320, height: 760 } });
      await c.openChatByLabel(alice, "Bob");
      await alice.page.locator("#chat-thread-menu summary, [data-testid='thread-options']").first().click();
      await alice.page.locator("#chat-shared, [data-testid='open-shared-media']").first().click();
      assert.ok((await auditViewportOverflow(alice.page)).ok);
    },

    // ---------------- F20: Direct File Tools ----------------
    "T1-F20-03": async (c) => {
      const alice = await c.spawnPeer("alice");
      await c.unlockNewPeer(alice, PASS);
      if (c.mode === "full") {
        const nav = (await locate(alice.page, "nav-rail", c.mode)).first();
        await nav.getByRole("button", { name: /settings/i }).first().click();
        await (await locate(alice.page, "settings-view", c.mode)).first().waitFor({ state: "visible" });
        await alice.page.getByRole("button", { name: /developer & file tools|file tools|tools/i }).first().click();
      } else {
        await alice.page.locator("#chat-settings").first().click();
        await alice.page.locator("#chat-preferences").waitFor({ state: "visible" });
        await alice.page.locator("#chat-tools").first().click();
      }
      await (await locate(alice.page, "tools-view", c.mode)).first().waitFor({ state: "visible" });

      const tabs = [
        { tab: "send", label: /send/i, viewSel: "#view-send, [data-testid='tools-view']" },
        { tab: "receive", label: /receive/i, viewSel: "#view-receive, [data-testid='tools-view']" },
        { tab: "outbox", label: /outbox/i, viewSel: "#view-outbox, [data-testid='tools-view']" },
        { tab: "identity", label: /device|identity/i, viewSel: "#view-identity, [data-testid='tools-view']" },
      ];
      for (const vp of [{ width: 1280, height: 800 }, { width: 320, height: 760 }]) {
        await alice.page.setViewportSize(vp);
        for (const t of tabs) {
          const tabBtn = alice.page
            .locator(`[data-tab="${t.tab}"], [data-testid="tools-view"] [role="tab"]`)
            .filter({ hasText: t.label })
            .first();
          const btn = (await tabBtn.count()) > 0 ? tabBtn : alice.page.locator(`[data-tab="${t.tab}"]`).first();
          await btn.waitFor({ state: "visible" });
          await btn.click();
          await alice.page.locator(t.viewSel).first().waitFor({ state: "visible" });
          const ov = await auditViewportOverflow(alice.page);
          assert.ok(ov.ok, `Overflow in ${t.tab} view at ${vp.width}x${vp.height}: ${JSON.stringify(ov)}`);
        }
      }
    },
  };
}

module.exports = { makePart2Tests, setupGroup3Peers };
