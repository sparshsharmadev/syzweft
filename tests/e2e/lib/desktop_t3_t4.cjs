"use strict";

const assert = require("node:assert/strict");
const { readFileSync, writeFileSync } = require("node:fs");
const path = require("node:path");
const { locate, hexId } = require("./desktop_helpers.cjs");
const {
  auditAestheticR1,
  auditViewportOverflow,
  auditMessageGrouping,
  auditSettingsNoModalSprawl,
} = require("./r1_audit.cjs");
const { setupUnlockedPair, PASS } = require("./desktop_t1_t2_part1.cjs");
const { setupGroup3Peers } = require("./desktop_t1_t2_part2.cjs");

function makeTier3And4Tests() {
  return {
    // ---------------- Tier 3: Pairwise Cross-Feature Combinations ----------------
    "T3-01": async (c) => {
      const alice = await c.spawnPeer("alice");
      await c.unlockNewPeer(alice, PASS);
      await alice.page.locator('#chat-settings, [data-testid="nav-rail"] button:has-text("Settings")').first().click();
      const s = await auditSettingsNoModalSprawl(alice.page);
      assert.ok(s.ok, `Settings modal sprawl: ${JSON.stringify(s)}`);
      const r1 = await auditAestheticR1(alice.page);
      assert.ok(r1.ok, `Settings R1 failed: ${r1.violations.join(" | ")}`);
      assert.ok((await auditViewportOverflow(alice.page)).ok);
    },
    "T3-02": async (c) => {
      const alice = await c.spawnPeer("alice");
      await c.unlockNewPeer(alice, PASS, { directOnly: true, relayUrl: "https://relay.example.invalid/" });
      const netJson = JSON.parse(readFileSync(path.join(alice.stateDir, "chat-network.json"), "utf8"));
      assert.equal(netJson.direct_only, true);
      assert.equal(netJson.relay_url, "https://relay.example.invalid/");
      const net = await locate(alice.page, "network-status", c.mode);
      assert.match(await net.textContent(), /direct/i);
    },
    "T3-03": async (c) => {
      const [alice, bob] = await Promise.all([c.spawnPeer("alice"), c.spawnPeer("bob")]);
      await Promise.all([c.unlockNewPeer(alice, PASS), c.unlockNewPeer(bob, PASS)]);
      await alice.page.getByRole("button", { name: /invite someone/i }).first().waitFor({ state: "visible" });
      await c.pairPeers(alice, bob, "Alice", "Bob");
      await c.openChatByLabel(alice, "Bob");
    },
    "T3-04": async (c) => {
      const [alice, bob, cara] = await Promise.all([c.spawnPeer("alice"), c.spawnPeer("bob"), c.spawnPeer("cara")]);
      await Promise.all([c.unlockNewPeer(alice, PASS), c.unlockNewPeer(bob, PASS), c.unlockNewPeer(cara, PASS)]);
      await c.pairPeers(alice, bob, "Alice", "Bob");
      await c.pairPeers(alice, cara, "Alice", "Cara");
      await c.openChatByLabel(alice, "Bob");
      await c.openChatByLabel(cara, "Alice");
      await c.sendMessageUI(cara, "Cara 1");
      await c.sendMessageUI(cara, "Cara 2");
      await c.sendMessageUI(cara, "Cara 3");
      await alice.page.locator('[data-testid="unread-badge"], .unread-badge').first().waitFor({ state: "visible" });
      await c.openChatByLabel(alice, "Cara");
      await c.waitMessageText(alice, "Cara 3");
      await c.sendMessageUI(alice, "Turn back");
      await c.waitMessageText(cara, "Turn back");
    },
    "T3-05": async (c) => {
      const { alice, bobId } = await setupUnlockedPair(c);
      for (let i = 1; i <= 30; i++) {
        await c.apiCall(alice, "/api/chat", { action: "send", peer: bobId, id: hexId(`s-${i}`), text: `Msg ${i}`, reply_to: null });
      }
      await c.openChatByLabel(alice, "Bob");
      await c.waitMessageText(alice, "Msg 30");
      const stream = await locate(alice.page, "message-stream", c.mode);
      await stream.evaluate((el) => { el.scrollTop = 20; });
      const topBefore = await stream.evaluate((el) => el.scrollTop);
      const input = await locate(alice.page, "composer-input", c.mode);
      await input.fill("L1");
      for (let i = 2; i <= 4; i++) {
        await input.press("Shift+Enter");
        await input.type(`L${i}`);
      }
      const topAfter = await stream.evaluate((el) => el.scrollTop);
      assert.ok(Math.abs(topAfter - topBefore) < 80, `Scroll jumped ${topBefore} -> ${topAfter}`);
    },
    "T3-06": async (c) => {
      const { alice, bob, aliceId, bobId } = await setupUnlockedPair(c);
      await c.apiCall(alice, "/api/chat", { action: "send", peer: bobId, id: hexId("e-orig"), text: "Pre-edit quote", reply_to: null });
      for (let i = 0; i < 30; i++) {
        await c.apiCall(alice, "/api/chat", { action: "send", peer: bobId, id: hexId(`e-pad-${i}`), text: `Edit pad ${i}`, reply_to: null });
      }
      await c.apiCall(alice, "/api/chat", { action: "send", peer: bobId, id: hexId("e-rep"), text: "Reply to edited", reply_to: { author: aliceId, id: hexId("e-orig") } });
      await c.apiCall(alice, "/api/chat", { action: "mutate_message", target: bobId, message: { author: aliceId, id: hexId("e-orig") }, change: { type: "edit", text: "Post-edit quote" } });
      await c.openChatByLabel(bob, "Alice");
      await c.waitMessageText(bob, "Reply to edited");
      const replyItem = (await locate(bob.page, "message-item", c.mode)).filter({ hasText: "Reply to edited" }).first();
      await replyItem.locator('[data-testid="reply-quote"], .reply-quote').getByText("Post-edit quote").first().waitFor({ state: "visible" });
      const pre = await bob.page.evaluate(() => {
        const st = document.querySelector('[data-testid="message-stream"], #chat-log');
        const items = [...document.querySelectorAll('[data-testid="message-item"], #chat-log .msg')];
        const orig = items.find((el) => el.textContent.includes("Post-edit quote") && !el.textContent.includes("Reply to edited"));
        if (!st || !orig) return null;
        const sr = st.getBoundingClientRect();
        const or = orig.getBoundingClientRect();
        return { scrollTop: st.scrollTop, origBottom: or.bottom, streamTop: sr.top };
      });
      assert.ok(pre && pre.origBottom <= pre.streamTop + 4, `Expected edited original scrolled above viewport: ${JSON.stringify(pre)}`);
      await replyItem.locator('[data-testid="reply-quote"], .reply-quote').first().click();
      await bob.page.waitForFunction((prevTop) => {
        const st = document.querySelector('[data-testid="message-stream"], #chat-log');
        const items = [...document.querySelectorAll('[data-testid="message-item"], #chat-log .msg')];
        const orig = items.find((el) => el.textContent.includes("Post-edit quote") && !el.textContent.includes("Reply to edited"));
        if (!st || !orig) return false;
        const sr = st.getBoundingClientRect();
        const or = orig.getBoundingClientRect();
        return st.scrollTop < prevTop && or.bottom > sr.top + 4 && or.top < sr.bottom - 4;
      }, pre.scrollTop);
    },
    "T3-07": async (c) => {
      const { alice, bob, aliceId, bobId } = await setupUnlockedPair(c);
      await c.apiCall(alice, "/api/chat", { action: "send", peer: bobId, id: hexId("re-1"), text: "Initial", reply_to: null });
      await c.apiCall(alice, "/api/chat", { action: "mutate_message", target: bobId, message: { author: aliceId, id: hexId("re-1") }, change: { type: "react", emoji: "❤️" } });
      await c.apiCall(alice, "/api/chat", { action: "mutate_message", target: bobId, message: { author: aliceId, id: hexId("re-1") }, change: { type: "edit", text: "Edited after react" } });
      await c.openChatByLabel(bob, "Alice");
      await c.waitMessageText(bob, "Edited after react");
      await c.apiCall(alice, "/api/chat", { action: "mutate_message", target: bobId, message: { author: aliceId, id: hexId("re-1") }, change: { type: "delete" } });
      await c.waitMessageText(bob, "Message deleted");
    },
    "T3-08": async (c) => {
      const { alice, aliceId, bobId } = await setupUnlockedPair(c);
      await c.apiCall(alice, "/api/chat", { action: "send", peer: bobId, id: hexId("b1"), text: "Batch 1", reply_to: null });
      await c.apiCall(alice, "/api/chat", { action: "send", peer: bobId, id: hexId("b2"), text: "Batch 2", reply_to: { author: aliceId, id: hexId("b1") } });
      await c.apiCall(alice, "/api/chat", { action: "mutate_message", target: bobId, message: { author: aliceId, id: hexId("b1") }, change: { type: "react", emoji: "👍" } });
      await c.apiCall(alice, "/api/chat", { action: "mutate_message", target: bobId, message: { author: aliceId, id: hexId("b2") }, change: { type: "react", emoji: "❤️" } });
      await c.openChatByLabel(alice, "Bob");
      await c.waitMessageText(alice, "Batch 1");
      await c.waitMessageText(alice, "Batch 2");
      await (await locate(alice.page, "message-reactions", c.mode)).getByText("👍").first().waitFor({ state: "visible" });
      await (await locate(alice.page, "message-reactions", c.mode)).getByText("❤️").first().waitFor({ state: "visible" });

      const m1 = (await locate(alice.page, "message-item", c.mode)).filter({ hasText: "Batch 1" }).first();
      const m2 = (await locate(alice.page, "message-item", c.mode)).filter({ hasText: "Batch 2" }).first();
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
      if (!/\b1\b/.test((await bar.textContent()) || "")) await m1.click();
      await m2.click();
      await bar.getByText(/\b2\b/).first().waitFor({ state: "visible" });
      await bar.getByRole("button", { name: /delete/i }).first().click();
      const confirmBtn = alice.page.getByRole("button", { name: /^confirm$|^delete/i });
      if ((await confirmBtn.count()) > 0 && (await confirmBtn.first().isVisible())) {
        await confirmBtn.first().click();
      }
      await alice.page.waitForFunction(() => document.querySelectorAll('[data-testid="message-item"], #chat-log .msg').length === 0);
      assert.equal(await (await locate(alice.page, "message-item", c.mode)).count(), 0);
      const conv = (await c.apiCall(alice, "/api/chat", { action: "conversation", peer: bobId })).data;
      assert.equal(conv.messages.length, 0);
    },
    "T3-09": async (c) => {
      const { alice, bob } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      await c.openChatByLabel(bob, "Alice");
      const input = (await locate(alice.page, "composer-input", c.mode)).first();
      await input.fill("Draft kept across voice cancel");
      await alice.page.locator('[data-testid="chat-row"][data-self="true"], #chat-contacts .self-row').first().click();
      await input.waitFor({ state: "visible" });
      assert.equal(await input.inputValue(), "");
      await (await locate(alice.page, "composer-mic", c.mode)).first().click();
      const rec = (await locate(alice.page, "voice-recorder", c.mode)).first();
      await rec.waitFor({ state: "visible" });
      await rec.getByRole("button", { name: /cancel/i }).click();
      await c.openChatByLabel(alice, "Bob");
      assert.equal(await input.inputValue(), "Draft kept across voice cancel");
      await input.fill("");
      await (await locate(alice.page, "composer-mic", c.mode)).first().click();
      await alice.page.locator(".recording time, [data-testid='voice-recorder'] time").getByText("0:01").waitFor({ state: "visible" });
      await (await locate(alice.page, "voice-recorder", c.mode)).first().getByRole("button", { name: /send/i }).click();
      await (await locate(bob.page, "voice-player", c.mode)).first().waitFor({ state: "visible" });
    },
    "T3-10": async (c) => {
      const { alice, bob } = await setupUnlockedPair(c);
      const png = await c.makePngBuffer(alice.page, 180, 360);
      const docPath = path.join(c.root, "notes.pdf");
      writeFileSync(docPath, "%PDF-1.4\n1 0 obj\n<<>>\nendobj");
      await c.openChatByLabel(alice, "Bob");
      await c.openChatByLabel(bob, "Alice");
      const dt = await alice.page.evaluateHandle((b64) => {
        const d = new DataTransfer();
        d.items.add(new File([Uint8Array.from(atob(b64), (ch) => ch.charCodeAt(0))], "p.png", { type: "image/png" }));
        return d;
      }, png.toString("base64"));
      await alice.page.dispatchEvent("#chat-log, [data-testid='message-stream']", "drop", { dataTransfer: dt });
      await alice.page.locator("#chat-confirm-send, [data-testid='attachment-preview-strip'] button").filter({ hasText: /send/i }).first().click();
      await bob.page.waitForFunction(() => document.querySelector(".preview-card img, [data-testid='message-item'] img")?.naturalWidth === 180);
      const src = await bob.page.locator(".preview-card img, [data-testid='message-item'] img").first().getAttribute("src");
      const r206 = await bob.page.request.get(new URL(src, bob.url).href, { headers: { Range: "bytes=0-3" } });
      assert.equal(r206.status(), 206);
    },
    "T3-11": async (c) => {
      const { alice } = await setupUnlockedPair(c);
      const pngPath = path.join(c.root, "p.png");
      const docPath = path.join(c.root, "d.pdf");
      writeFileSync(pngPath, await c.makePngBuffer(alice.page, 180, 180));
      writeFileSync(docPath, "%PDF-1.4\n%doc");
      const { bobId } = { bobId: (await c.apiCall(alice, "/api/chat", { action: "snapshot" })).data.contacts[0].id };
      await c.apiCall(alice, "/api/chat", { action: "attach_file", peer: bobId, path: pngPath });
      await c.apiCall(alice, "/api/chat", { action: "attach_file", peer: bobId, path: docPath });
      await c.openChatByLabel(alice, "Bob");
      await alice.page.locator("#chat-thread-menu summary, [data-testid='thread-options']").first().click();
      await alice.page.locator("#chat-shared, [data-testid='open-shared-media']").first().click();
      await alice.page.locator(".gallery img, [data-testid='shared-media-view'] img").first().click();
      await (await locate(alice.page, "media-lightbox", c.mode)).waitFor({ state: "visible" });
      await alice.page.keyboard.press("Escape");
      await alice.page.locator(".gallery-tabs, [data-testid='shared-media-view']").getByText("Docs").click();
      await (await locate(alice.page, "shared-media-view", c.mode)).getByText("d.pdf").waitFor({ state: "visible" });
    },
    "T3-12": async (c) => {
      const { alice, bob, bobId } = await setupUnlockedPair(c, { directOnly: true });
      const src = path.join(c.root, "offline-catchup.txt");
      const dst = path.join(c.root, "bob-catchup.txt");
      writeFileSync(src, "Offline attachment payload");
      await c.apiCall(bob, "/api/chat/lock", {});
      await c.apiCall(alice, "/api/chat", { action: "send", peer: bobId, id: hexId("q-txt"), text: "Offline queued msg", reply_to: null });
      const att = await c.apiCall(alice, "/api/chat", { action: "attach_file", peer: bobId, path: src });
      assert.equal(att.status, 200);
      await c.restartPeer(bob);
      await c.unlockExistingPeer(bob, PASS);
      await c.openChatByLabel(bob, "Alice");
      await c.waitMessageText(bob, "Offline queued msg");
      await c.waitMessageText(bob, "offline-catchup.txt");
      const aliceId = (await c.apiCall(alice, "/api/chat", { action: "snapshot" })).data.device_id;
      await c.apiCall(bob, "/api/chat", { action: "save_file", peer: aliceId, id: att.data.id, path: dst });
      assert.equal(readFileSync(dst, "utf8"), "Offline attachment payload");
    },
    "T3-14": async (c) => {
      const { alice, bob, aliceId } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      await c.openChatByLabel(bob, "Alice");
      const input = await locate(alice.page, "composer-input", c.mode);
      await input.type("Typing check", { delay: 10 });
      await bob.page.getByText(/typing/i).first().waitFor({ state: "visible", timeout: 10000 });
      await input.press("Enter");
      await c.waitMessageText(bob, "Typing check");
      await c.apiCall(bob, "/api/chat", { action: "set_privacy", privacy: { typing: false, receipts: false } });
      await c.sendMessageUI(alice, "Unread after receipts off");
      await c.waitMessageText(bob, "Unread after receipts off");
      await c.apiCall(bob, "/api/chat", { action: "mark_read", target: aliceId, through: 2 });
      const snap = (await c.apiCall(alice, "/api/chat", { action: "snapshot" })).data;
      assert.ok((snap.contacts[0].read_by || 0) < 2);
    },
    "T3-15": async (c) => {
      const { alice } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      await alice.page.locator("#chat-peer-trigger, [data-testid='thread-header'] button").first().click();
      await alice.page.getByRole("button", { name: /block contact/i }).first().click();
      await alice.page.getByRole("button", { name: /^confirm$/i }).click().catch(() => {});
      await alice.page.locator('#chat-settings, [data-testid="nav-rail"] button:has-text("Settings")').first().click();
      await alice.page.locator('#chat-open-blocked, [data-testid="settings-view"] button:has-text("Blocked")').first().click();
      await alice.page.getByRole("button", { name: /unblock/i }).first().click();
      await alice.page.keyboard.press("Escape").catch(() => {});
      await (await locate(alice.page, "composer-input", c.mode)).waitFor({ state: "visible" });
    },
    "T3-16": async (c) => {
      const { alice, bob } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      await alice.page.locator("#chat-voice-call, [data-testid='voice-call-btn']").first().click();
      await bob.page.locator(".media-panel, [data-testid='call-panel']").getByText("Accept").click();
      await alice.page.locator("[data-ui='timer']").getByText("0:01").waitFor({ state: "visible" });
      await bob.page.locator("[data-ui='close']").click();
      await alice.page.locator("[data-ui='close']").click();

      await alice.page.locator("#chat-video-call, [data-testid='video-call-btn']").first().click();
      await bob.page.locator(".media-panel, [data-testid='call-panel']").getByRole("button", { name: /decline|close/i }).last().click();
      await alice.page.locator("[data-ui='close']").click();
      await alice.page.locator('[data-filter="calls"], [data-testid="nav-calls"]').first().click();
      assert.equal(await alice.page.locator(".call-card, [data-testid='call-row']").count(), 2);
    },
    "T3-17": async (c) => {
      const { alice, bob, cara, caraId, groupId } = await setupGroup3Peers(c);
      await c.openChatByLabel(alice, "Core Squad");
      await alice.page.locator("#chat-video-call, [data-testid='video-call-btn']").first().click();
      await bob.page.locator(".media-panel, [data-testid='call-panel']").getByText("Accept").click();
      await alice.page.locator("[data-ui='timer']").getByText("0:01").waitFor({ state: "visible" });
      const det = (await c.apiCall(alice, "/api/chat", { action: "group_details", group: groupId })).data;
      await c.apiCall(alice, "/api/chat", { action: "manage_group", group: groupId, revision: det.revision, change: { type: "remove", member: caraId } });
      for (const peer of [alice, bob]) {
        await peer.page
          .locator("[data-ui='status']")
          .getByText(/membership changed|no longer available|ended/i)
          .waitFor({ state: "visible", timeout: 15000 });
        assert.equal(await peer.page.locator("[data-ui='mute']").isVisible(), false, `${peer.name} mute must hide on call abort`);
        assert.equal(await peer.page.locator("[data-ui='camera']").isVisible(), false, `${peer.name} camera must hide on call abort`);
        const closeBtn = peer.page.locator("[data-ui='close']");
        assert.match((await closeBtn.textContent()) || "", /close/i);
        await closeBtn.click();
      }
      const caraRoom = await c.apiCall(cara, "/api/chat", { action: "call_room", target: groupId });
      assert.equal(caraRoom.status, 400, "Removed member must receive 400 on call_room");
    },
    "T3-18": async (c) => {
      const { alice, bob, bobId } = await setupUnlockedPair(c);
      await c.apiCall(alice, "/api/chat", { action: "set_muted", target: bobId, muted: true });
      await c.apiCall(alice, "/api/chat", { action: "rename", peer: bobId, label: "Bob Muted" });
      await c.openChatByLabel(bob, "Alice");
      await c.sendMessageUI(bob, "Ping while muted");
      await c.openChatByLabel(alice, "Bob Muted");
      await c.waitMessageText(alice, "Ping while muted");
    },
    "T3-19": async (c) => {
      const { alice, bob, cara, groupId } = await setupGroup3Peers(c);
      await c.apiCall(alice, "/api/chat", { action: "send_group", group: groupId, id: hexId("pre-j"), text: "Pre-join msg", reply_to: null });
      const dev = await c.spawnPeer("dev");
      await c.unlockNewPeer(dev, PASS);
      const { bobId: devId } = await c.pairPeers(alice, dev, "Alice", "Dev");
      const det = (await c.apiCall(alice, "/api/chat", { action: "group_details", group: groupId })).data;
      await c.apiCall(alice, "/api/chat", { action: "manage_group", group: groupId, revision: det.revision, change: { type: "add", member: devId } });
      await c.openChatByLabel(dev, "Core Squad");
      await c.apiCall(alice, "/api/chat", { action: "send_group", group: groupId, id: hexId("post-j"), text: "Post-join msg", reply_to: null });
      await c.waitMessageText(dev, "Post-join msg");
      assert.equal(await (await locate(dev.page, "message-stream", c.mode)).getByText("Pre-join msg").count(), 0);
    },
    "T3-20": async (c) => {
      const { alice, bob, cara, aliceId, groupId } = await setupGroup3Peers(c);
      const imgPath = path.join(c.root, "grp-img.png");
      writeFileSync(imgPath, await c.makePngBuffer(alice.page, 200, 100));
      const att = await c.apiCall(alice, "/api/chat", { action: "attach_group_file", group: groupId, path: imgPath });
      assert.equal(att.status, 200);
      await c.openChatByLabel(bob, "Core Squad");
      await c.openChatByLabel(cara, "Core Squad");
      await bob.page.waitForFunction(() => document.querySelector(".preview-card img, [data-testid='message-item'] img")?.naturalWidth === 200);
      await cara.page.waitForFunction(() => document.querySelector(".preview-card img, [data-testid='message-item'] img")?.naturalWidth === 200);
      const outB = path.join(c.root, "b.png");
      const outC = path.join(c.root, "c.png");
      await c.apiCall(bob, "/api/chat", { action: "save_group_file", group: groupId, author: aliceId, id: att.data.id, path: outB });
      await c.apiCall(cara, "/api/chat", { action: "save_group_file", group: groupId, author: aliceId, id: att.data.id, path: outC });
      assert.deepEqual(readFileSync(outB), readFileSync(outC));
    },
    "T3-21": async (c) => {
      const { alice, bobId } = await setupUnlockedPair(c);
      const fp = path.join(c.root, "t321.png");
      writeFileSync(fp, await c.makePngBuffer(alice.page, 120, 120));
      await alice.page.route("**/api/pick", (route) => route.fulfill({ json: { path: fp, size: readFileSync(fp).length } }));
      await c.openChatByLabel(alice, "Bob");
      await alice.page.locator("#chat-attach, [data-testid='composer-attach']").first().click();
      await alice.page.locator("#chat-confirm-send, [data-testid='attachment-preview-strip'] button").filter({ hasText: /send/i }).first().click();
      await alice.page.waitForFunction(() => document.querySelector(".preview-card img, [data-testid='message-item'] img")?.naturalWidth === 120);
      const src = await alice.page.locator(".preview-card img, [data-testid='message-item'] img").first().getAttribute("src");
      await c.apiCall(alice, "/api/chat/lock", {});
      assert.equal((await alice.page.request.get(new URL(src, alice.url).href)).status(), 404);
      await alice.page.reload({ waitUntil: "domcontentloaded" });
      await c.unlockExistingPeer(alice, PASS);
      await c.openChatByLabel(alice, "Bob");
      await alice.page.waitForFunction(() => document.querySelector(".preview-card img, [data-testid='message-item'] img")?.naturalWidth === 120);
    },

    // ---------------- Tier 4: Real-World Multi-Step User Journeys ----------------
    "T4-01": async (c) => {
      const [alice, bob] = await Promise.all([
        c.spawnPeer("alice", { viewport: { width: 1280, height: 800 }, colorScheme: "light" }),
        c.spawnPeer("bob", { viewport: { width: 320, height: 760 }, colorScheme: "dark" }),
      ]);
      const r1Unlock = await auditAestheticR1(alice.page);
      assert.ok(r1Unlock.ok, `T4-01 Unlock R1 failed: ${r1Unlock.violations.join(" | ")}`);
      assert.ok((await auditViewportOverflow(alice.page)).ok);
      assert.ok((await auditViewportOverflow(bob.page)).ok);

      await Promise.all([c.unlockNewPeer(alice, PASS), c.unlockNewPeer(bob, PASS)]);
      await c.pairPeers(alice, bob, "Alice", "Bob");
      await c.openChatByLabel(alice, "Bob");
      await c.openChatByLabel(bob, "Alice");
      await c.sendMessageUI(alice, "First message");
      await c.sendMessageUI(alice, "Second grouped");
      await c.sendMessageUI(alice, "Third grouped");
      await c.waitMessageText(bob, "Third grouped");
      await c.sendMessageUI(bob, "Bob reply");
      await c.waitMessageText(alice, "Bob reply");
      assert.ok((await auditMessageGrouping(alice.page)).ok);
      await c.captureScreenshot(alice.page, "1280-thread-t4-01.png");
      await c.captureScreenshot(bob.page, "320-thread-t4-01.png");
    },
    "T4-02": async (c) => {
      const { alice, bob, bobId } = await setupUnlockedPair(c);
      const src = path.join(c.root, "t402.txt");
      const dst = path.join(c.root, "t402-saved.txt");
      writeFileSync(src, "T4-02 catch-up transfer bytes");
      await c.apiCall(bob, "/api/chat/lock", {});
      await c.apiCall(alice, "/api/chat", { action: "send", peer: bobId, id: hexId("t402-m"), text: "Offline T4-02", reply_to: null });
      const att = await c.apiCall(alice, "/api/chat", { action: "attach_file", peer: bobId, path: src });
      await c.restartPeer(alice);
      await c.unlockExistingPeer(alice, PASS);
      await c.restartPeer(bob);
      await c.unlockExistingPeer(bob, PASS);
      await c.openChatByLabel(bob, "Alice");
      await c.waitMessageText(bob, "Offline T4-02");
      const aliceId = (await c.apiCall(alice, "/api/chat", { action: "snapshot" })).data.device_id;
      await c.apiCall(bob, "/api/chat", { action: "save_file", peer: aliceId, id: att.data.id, path: dst });
      assert.equal(readFileSync(dst, "utf8"), "T4-02 catch-up transfer bytes");
    },
    "T4-03": async (c) => {
      const { alice, bob } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      await c.openChatByLabel(bob, "Alice");
      for (const [name, w, h] of [["p.png", 180, 360], ["l.png", 400, 200]]) {
        const fp = path.join(c.root, name);
        writeFileSync(fp, await c.makePngBuffer(alice.page, w, h));
        await alice.page.route("**/api/pick", (route) => route.fulfill({ json: { path: fp, size: readFileSync(fp).length } }));
        await alice.page.locator("#chat-attach, [data-testid='composer-attach']").first().click();
        await alice.page.locator("#chat-confirm-send, [data-testid='attachment-preview-strip'] button").filter({ hasText: /send/i }).first().click();
        await alice.page.unroute("**/api/pick");
      }
      await bob.page.waitForFunction(() => document.querySelectorAll(".preview-card img, [data-testid='message-item'] img").length >= 2);
      await (await locate(bob.page, "composer-mic", c.mode)).click();
      await bob.page.locator(".recording time, [data-testid='voice-recorder'] time").getByText("0:01").waitFor({ state: "visible" });
      await bob.page.locator(".recording, [data-testid='voice-recorder']").getByRole("button", { name: /send/i }).click();
      await (await locate(alice.page, "voice-player", c.mode)).first().waitFor({ state: "visible" });
      await alice.page.locator(".voice-play, [data-testid='voice-player'] button").first().click();
      await alice.page.locator(".wave .heard, [data-testid='voice-waveform'] [data-heard='true']").first().waitFor({ state: "visible" });
      await alice.page.locator(".voice-play, [data-testid='voice-player'] button").first().click();
      await alice.page.locator("#chat-thread-menu summary, [data-testid='thread-options']").first().click();
      await alice.page.locator("#chat-shared, [data-testid='open-shared-media']").first().click();
      await alice.page.locator(".gallery img, [data-testid='shared-media-view'] img").first().click();
      await (await locate(alice.page, "media-lightbox", c.mode)).waitFor({ state: "visible" });
      await c.captureScreenshot(alice.page, "1280-lightbox-t4-03.png");
    },
    "T4-04": async (c) => {
      const { alice, bob, cara, bobId, caraId, groupId } = await setupGroup3Peers(c);
      const dev = await c.spawnPeer("dev");
      await c.unlockNewPeer(dev, PASS);
      const { bobId: devId } = await c.pairPeers(alice, dev, "Alice", "Dev");

      await c.openChatByLabel(alice, "Core Squad");
      await c.openChatByLabel(bob, "Core Squad");
      await c.sendMessageUI(alice, "Squad launch");
      await c.waitMessageText(bob, "Squad launch");

      let det = (await c.apiCall(alice, "/api/chat", { action: "group_details", group: groupId })).data;
      await c.apiCall(alice, "/api/chat", { action: "manage_group", group: groupId, revision: det.revision, change: { type: "set_admin", member: bobId, enabled: true } });
      await new Promise((r) => setTimeout(r, 400));
      det = (await c.apiCall(bob, "/api/chat", { action: "group_details", group: groupId })).data;
      await c.apiCall(bob, "/api/chat", { action: "manage_group", group: groupId, revision: det.revision, change: { type: "rename", label: "Renamed T4" } });
      det = (await c.apiCall(alice, "/api/chat", { action: "group_details", group: groupId })).data;
      await c.apiCall(alice, "/api/chat", { action: "manage_group", group: groupId, revision: det.revision, change: { type: "add", member: devId } });
      det = (await c.apiCall(bob, "/api/chat", { action: "group_details", group: groupId })).data;
      await c.apiCall(bob, "/api/chat", { action: "manage_group", group: groupId, revision: det.revision, change: { type: "remove", member: caraId } });
      await new Promise((r) => setTimeout(r, 500));
      await cara.page.evaluate(() => typeof refreshChat === "function" && refreshChat()).catch(() => {});
      await cara.page.locator('[data-testid="chat-row"], #chat-contacts > button').filter({ hasText: "Renamed T4" }).first().click();
      await (await locate(cara.page, "group-inactive-banner", c.mode)).waitFor({ state: "visible" });
      await c.apiCall(dev, "/api/chat", { action: "manage_group", group: groupId, revision: det.revision + 1, change: { type: "leave" } });
    },
    "T4-05": async (c) => {
      const { alice, bob, aliceId, bobId } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      await c.openChatByLabel(bob, "Alice");
      const input = await locate(alice.page, "composer-input", c.mode);
      await input.type("Live typing indicator", { delay: 10 });
      await bob.page.getByText(/typing/i).first().waitFor({ state: "visible", timeout: 10000 });
      await input.press("Enter");
      await c.waitMessageText(bob, "Live typing indicator");

      const conv = (await c.apiCall(alice, "/api/chat", { action: "conversation", peer: bobId })).data;
      const mid = conv.messages[0].id;
      await c.apiCall(alice, "/api/chat", { action: "mutate_message", target: bobId, message: { author: aliceId, id: mid }, change: { type: "react", emoji: "❤️" } });
      await (await locate(bob.page, "message-reactions", c.mode)).getByText("❤️").first().waitFor({ state: "visible" });
      await c.apiCall(alice, "/api/chat", { action: "mutate_message", target: bobId, message: { author: aliceId, id: mid }, change: { type: "edit", text: "Edited T4-05" } });
      await c.waitMessageText(bob, "Edited T4-05");
      await c.apiCall(alice, "/api/chat", { action: "mutate_message", target: bobId, message: { author: aliceId, id: mid }, change: { type: "delete" } });
      await c.waitMessageText(bob, "Message deleted");
    },
    "T4-06": async (c) => {
      const { alice, bob } = await setupUnlockedPair(c);
      await c.openChatByLabel(alice, "Bob");
      await alice.page.locator("#chat-voice-call, [data-testid='voice-call-btn']").first().click();
      await bob.page.locator(".media-panel, [data-testid='call-panel']").getByText("Accept").click();
      await alice.page.locator("[data-ui='timer']").getByText("0:01").waitFor({ state: "visible" });
      await bob.page.locator("[data-ui='close']").click();
      await alice.page.locator("[data-ui='close']").click();

      await bob.page.locator("#chat-video-call, [data-testid='video-call-btn']").first().click();
      await alice.page.locator(".media-panel, [data-testid='call-panel']").getByText("Accept").click();
      await bob.page.waitForFunction(() => document.querySelector(".remote video, [data-ui='streams'] video")?.videoWidth > 0);
      await alice.page.locator("[data-ui='mute']").click();
      await alice.page.locator("[data-ui='camera']").click();
      await alice.page.locator("[data-ui='close']").click();
      await bob.page.locator("[data-ui='close']").click();

      await alice.page.locator('[data-filter="calls"], [data-testid="nav-calls"]').first().click();
      assert.equal(await alice.page.locator(".call-card, [data-testid='call-row']").count(), 2);
      await c.captureScreenshot(alice.page, "1280-calls-t4-06.png");
    },
    "T4-07": async (c) => {
      const { alice, bob, bobId } = await setupUnlockedPair(c);
      await c.apiCall(alice, "/api/chat", { action: "set_profile", name: "Alice Pro", bio: "Verified", handle: "@apro", avatar: null });
      await c.apiCall(bob, "/api/chat", { action: "rename", peer: (await c.apiCall(alice, "/api/chat", { action: "snapshot" })).data.device_id, label: "Alice Nick" });
      await c.apiCall(alice, "/api/chat", { action: "set_blocked", peer: bobId, blocked: true });
      await c.apiCall(alice, "/api/chat", { action: "set_blocked", peer: bobId, blocked: false });
      await c.apiCall(bob, "/api/chat", {
        action: "report_contact",
        target: (await c.apiCall(alice, "/api/chat", { action: "snapshot" })).data.device_id,
        reason: "Spam",
        note: "T4-07 audit",
        block_and_delete: true,
      });
      const bSnap = (await c.apiCall(bob, "/api/chat", { action: "snapshot" })).data;
      assert.equal(bSnap.contacts.length, 0);
    },
    "T4-09": async (c) => {
      const { alice, bob } = await setupUnlockedPair(c, { aViewport: { width: 320, height: 760 }, bViewport: { width: 1280, height: 800 } });
      assert.ok((await auditAestheticR1(alice.page)).ok);
      assert.ok((await auditViewportOverflow(alice.page)).ok);
      await c.openChatByLabel(alice, "Bob");
      assert.ok((await auditViewportOverflow(alice.page)).ok);
      const input = await locate(alice.page, "composer-input", c.mode);
      await input.fill("L1\nL2\nL3");
      assert.ok((await auditViewportOverflow(alice.page)).ok);
      await input.press("Enter");
      await alice.page.locator('#chat-settings, [data-testid="nav-rail"] button:has-text("Settings")').first().click();
      assert.ok((await auditSettingsNoModalSprawl(alice.page)).ok);
      assert.ok((await auditViewportOverflow(alice.page)).ok);
      await c.captureScreenshot(alice.page, "320-settings-t4-09.png");
    },
    "T4-10": async (c) => {
      const { alice, bobId } = await setupUnlockedPair(c);
      const fp = path.join(c.root, "lock-check.png");
      writeFileSync(fp, await c.makePngBuffer(alice.page, 100, 100));
      await alice.page.route("**/api/pick", (route) => route.fulfill({ json: { path: fp, size: readFileSync(fp).length } }));
      await c.openChatByLabel(alice, "Bob");
      await alice.page.locator("#chat-attach, [data-testid='composer-attach']").first().click();
      await alice.page.locator("#chat-confirm-send, [data-testid='attachment-preview-strip'] button").filter({ hasText: /send/i }).first().click();
      await alice.page.waitForFunction(() => document.querySelector(".preview-card img, [data-testid='message-item'] img")?.naturalWidth === 100);
      const src = await alice.page.locator(".preview-card img, [data-testid='message-item'] img").first().getAttribute("src");
      await (await locate(alice.page, "composer-input", c.mode)).fill("secret unsent draft");
      await c.apiCall(alice, "/api/chat/lock", {});
      assert.equal((await c.apiCall(alice, "/api/chat", { action: "snapshot" })).status, 423);
      assert.equal((await alice.page.request.get(new URL(src, alice.url).href)).status(), 404);
      const badTok = await alice.page.request.get(new URL("/api/status", alice.url).href, { headers: { "X-Syzweft-Token": "bad" } });
      assert.equal(badTok.status(), 401);
      await alice.page.reload({ waitUntil: "domcontentloaded" });
      await c.unlockExistingPeer(alice, PASS);
      await c.openChatByLabel(alice, "Bob");
      assert.equal(await (await locate(alice.page, "composer-input", c.mode)).inputValue(), "");
    },
  };
}

module.exports = { makeTier3And4Tests };
