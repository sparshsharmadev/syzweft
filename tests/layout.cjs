// Run from the repo root. Requests are intercepted so no personal profile or peer is needed.
const assert = require("node:assert/strict");
const { readFileSync } = require("node:fs");
const { join } = require("node:path");
const { chromium } = require("playwright");
const { auditAestheticR1 } = require("./e2e/lib/r1_audit.cjs");

const read = file => readFileSync(join("ui", file), "utf8");
const html = read("desktop.html")
  .replace("/* SYZWEFT_DESIGN */", () => read("desktop.css"))
  .replace("/* SYZWEFT_INLINE */", () => read("inline.js"));
const tokens = read("tokens.css");
for (const file of ["desktop.css", "media.css", "desktop.html", "inline.js"]) {
  for (const [, name] of read(file).matchAll(/var\((--[\w-]+)/g)) {
    assert(tokens.includes(name + ":"), file + " references undefined token " + name);
  }
}

// Android VectorDrawable paths should remain exact copies of the original brand artwork.
for (const [source, drawables] of [
  ["constellation-s.svg", ["chat_brand", "syzweft_icon"]],
  ["syzweft-logo-white.svg", ["chat_wordmark"]],
]) {
  const svg = readFileSync(join("website/assets", source), "utf8");
  const path = svg.match(/ d="([^"]+)"/)[1];
  const [x, y] = svg.match(/viewBox="(\d+) (\d+)/).slice(1);
  for (const drawable of drawables) {
    const xml = readFileSync(join("hardware/android/res/drawable", drawable + ".xml"), "utf8");
    assert(xml.includes(`android:pathData="${path}"`), drawable + " differs from " + source);
    assert(xml.includes(`android:translateX="-${x}" android:translateY="-${y}"`), drawable + " origin");
  }
}

const now = Date.parse("2026-12-18T17:30:00Z") / 1000;
const messages = [
  "Are we still heading out tomorrow?", "Yep, I checked the train times.",
  "There’s one at 7:40 and another at 8:15. The later one gets us there just before lunch.",
  "8:15 works for me", "Coffee first?", "Definitely ☕",
  "I’ll grab the tickets tonight. Can you send me the address for the cabin?",
  "Sure, I’ll send it when I get home.", "Meet by the south entrance?", "Perfect. I’ll be there at 8.",
].map((text, i) => ({
  text, id: String(10 + i).padStart(32, "0"), outgoing: [1, 2, 5, 6, 9].includes(i),
  time: now - 550 + 55 * i, delivered: i < 9,
}));
const contacts = [
  ["Ananya Mukherjee"], ["Rohan Mehta", "I can bring the camera", 3],
  ["Mira", "See you in ten"], ["Kabir S.", "That sounds good to me"],
  ["Nisha Patel", "Does Saturday still work?", 1], ["Dev Arora", "Voice note"],
  ["Alex Chen", "I’ll send the files tomorrow"], ["Ankit", "Okay!"],
].map(([label, text, unread = 0], i) => ({
  id: String(i + 1).repeat(64), label, unread,
  last: text ? { text, time: now - 850 * i } : messages.at(-1),
}));
const target = {author:contacts[0].id, id:messages[8].id};
messages[9].reply_to = target;
const quotes = { [target.author + ":" + target.id]: {target, text:messages[8].text} };
const snapshot = {
  contacts, network: "direct", device_id: "e".repeat(64), privacy: { receipts: true },
  groups: [{ label: "Weekend crew", members: 5, id: "a".repeat(32), unread: 6,
    last: { text: "Mira: I found a place to stay", time: now - 1600 } }],
  self_chat: { label: "You", id: "e".repeat(64), is_self: true },
  calls: [], transfers: [], failed_transfers: [],
};

async function run() {
  const browser = await chromium.launch({ executablePath: process.env.CHROMIUM });
  try {
    const page = await browser.newPage({ reducedMotion: "reduce", timezoneId: "UTC", locale: "en-US" });
    const errors = [];
    page.on("pageerror", e => errors.push(e.message));
    page.setDefaultTimeout(5000);
    await page.clock.setFixedTime(new Date(now * 1000));
    await page.route("**/*", route => {
      const req = route.request();
      const path = new URL(req.url()).pathname.slice(1);
      if (!path) return route.fulfill({ body: html, contentType: "text/html" });
      if (path === "brand.svg") return route.fulfill({ path: "website/assets/constellation-s.svg" });
      if (path === "wordmark.svg") return route.fulfill({ path: "website/assets/syzweft-logo-white.svg" });
      if (["Inter.ttf", "tokens.css", "media.css", "media.js", "icons.js"].includes(path)) {
        return route.fulfill({ path: join("ui", path) });
      }
      const action = req.postDataJSON()?.action;
      if (action === "snapshot") return route.fulfill({ json: snapshot });
      if (action === "conversation") {
        if (req.postDataJSON().peer === snapshot.device_id)
          return route.fulfill({ json: { messages: [], end: 0, active: true, quotes: {}, typing: [] } });
        return route.fulfill({ json: { messages, end: messages.length, active: true, quotes, typing: [] } });
      }
      if (action === "send") return route.fulfill({ json: { error: "Test rejection" } });
      return route.fulfill({ json: {} });
    });
    const capture = async name => {
      if (process.env.SYZWEFT_LAYOUT_DIR) {
        await page.mouse.move(0, 0);
        await page.screenshot({ path: join(process.env.SYZWEFT_LAYOUT_DIR, name + ".png") });
      }
    };
    await page.setViewportSize({ width: 390, height: 800 });
    await page.goto("https://layout.test/");
    const row = page.locator("#chat-contacts button").first();
    await row.waitFor();
    await page.evaluate(() => document.fonts.ready);
    const black = async selector => assert.equal(await page.locator(selector).evaluate(el =>
      getComputedStyle(el).backgroundColor), "rgb(0, 0, 0)", selector + " must stay true black");
    for (const selector of ["body", ".app-shell", ".inbox", ".app-bar"]) await black(selector);
    await capture("inbox");
    // Count starts, even on slower test machines where a transition can finish between frames.
    await page.evaluate(() => {
      const animate = Element.prototype.animate;
      window.threadEntries = 0;
      Element.prototype.animate = function (...args) {
        if (this.id === "chat-thread") window.threadEntries++;
        return animate.apply(this, args);
      };
    });
    await page.click('[data-filter="unread"]');
    assert.equal(await page.locator("#chat-contacts button").count(), 3);
    await page.click('[data-filter="groups"]');
    assert.equal(await page.locator("#chat-contacts button").count(), 1);
    await page.click('[data-filter="all"]');
    await row.click();
    const queued = page.locator('[data-delivery="queued"]');
    await queued.waitFor();
    const quote = page.locator(".reply-quote").first();
    assert.equal(await quote.locator("small").innerText(), messages[8].text);
    assert((await quote.innerText()).includes(contacts[0].label));
    for (const selector of ["#chat-thread", ".thread-header", ".composer-dock"]) await black(selector);
    assert.equal(await page.evaluate(() => window.threadEntries), 0, "Reduced motion must skip entry");
    assert.equal(await queued.getAttribute("aria-label"), "Queued");
    for (const width of [1280, 900, 801, 800, 799, 721, 720, 390, 320]) {
      await page.setViewportSize({ width, height: 800 });
      if (width === 1280 || width === 390) {
        const audit = await auditAestheticR1(page);
        assert.deepEqual(audit.violations, [], `Visual audit at ${width}px`);
      }
      await page.locator("#chat-log").evaluate(log => { log.scrollTop = log.scrollHeight; });
      const metrics = await page.evaluate(() => {
        const thread = document.querySelector("#chat-thread");
        const name = document.querySelector("#chat-peer");
        const composer = document.querySelector("#chat-send").getBoundingClientRect();
        return {
          width: thread.clientWidth, overflow: thread.scrollWidth - thread.clientWidth,
          clipped: name.scrollWidth > name.clientWidth || name.scrollHeight > name.clientHeight + 1,
          inputVisible: composer.top > 0 && composer.bottom <= innerHeight,
        };
      });
      assert(metrics.width >= Math.min(width, 420), "Conversation too narrow at " + width);
      assert.equal(metrics.overflow, 0);
      assert(!metrics.clipped, "Name clipped at " + width);
      assert(metrics.inputVisible);
      assert.equal(await page.isVisible(".nav-list"), width > 800);
      assert.equal(await page.isVisible("#chat-compact-call"), width <= 480);
      await capture("after-" + width);
      if (width === 1280 || width === 320) {
        await page.click("#chat-attach");
        assert.equal(await page.locator(".attach-choice:visible").count(), 4);
        const bounds = await page.locator("#chat-attach-menu").boundingBox();
        assert(bounds.x >= 0 && bounds.x + bounds.width <= width);
        if (width === 1280) await capture("attachments");
        await page.keyboard.press("Escape");
        assert(!await page.isVisible("#chat-attach-menu"));
        await page.click("#chat-peer-trigger");
        if (width === 1280) await capture("contact");
        await page.keyboard.press("Escape");
      }
    }
    await page.click("#chat-compact-call summary");
    assert(await page.isVisible('[data-call="video"]'));
    assert(await page.isVisible('[data-call="voice"]'));
    await page.keyboard.press("Escape");
    await queued.click();
    assert(await page.isVisible("#chat-message-cancel"));
    assert(await page.isVisible("#chat-message-retry"));
    await page.click("#chat-message-reply");
    const draft = "I’ll bring coffee.\nSee you there!";
    await page.fill("#chat-text", draft);
    await page.setViewportSize({ width: 390, height: 490 });
    await page.locator("#chat-log").evaluate(log => { log.scrollTop = log.scrollHeight; });
    await capture("reply");
    await page.click("#chat-composer-send");
    await page.getByText("Test rejection").waitFor();
    assert.equal(await page.inputValue("#chat-text"), draft);
    assert(await page.isVisible("#chat-reply-draft"));
    const log = page.locator("#chat-log");
    await log.evaluate(el => { el.scrollTop = 60; });
    await page.click("#chat-back");
    await page.emulateMedia({ reducedMotion: "no-preference" });
    await row.click();
    await queued.waitFor();
    for (const selector of ["#chat-thread", ".thread-header", ".composer-dock"]) await black(selector);
    assert.equal(await page.inputValue("#chat-text"), draft);
    assert(await page.isVisible("#chat-reply-draft"));
    assert(Math.abs((await log.evaluate(el => el.scrollTop)) - 60) <= 2, "Reading position lost");
    messages.at(-1).delivered = true;
    await queued.waitFor({ state: "detached" });
    assert.equal(await page.evaluate(() => window.threadEntries), 1, "Receipts must not replay entry");
    await page.emulateMedia({ reducedMotion: "reduce" });
    assert(Math.abs((await log.evaluate(el => el.scrollTop)) - 60) <= 2, "Receipt moved the reader");
    await page.click("#chat-back");
    await page.setViewportSize({ width: 390, height: 840 });
    await page.click("#chat-settings");
    await capture("settings");
    await page.setViewportSize({width:1280, height:800});
    await page.click(".wordmark");
    await row.click();
    await page.click("#chat-sidebar");
    assert(!await page.isVisible(".inbox"));
    await page.click("#chat-sidebar");
    assert(await page.isVisible(".inbox"));
    await page.click(".self-row");
    await page.locator(".notes-welcome").waitFor();
    await capture("notes");
    await page.getByRole("button", {name:"Add a file"}).click();
    assert(await page.isVisible("#chat-attach-menu"));
    await page.keyboard.press("Escape");
    await page.getByRole("button", {name:"Write a note"}).click();
    assert(await page.locator("#chat-text").evaluate(el => el === document.activeElement));
    assert.deepEqual(errors, []);
    console.log("Token references, nine widths, call menu, queue actions, motion preferences, draft recovery and scroll passed.");
  } finally {
    await browser.close();
  }
}
run().catch(error => { console.error(error); process.exitCode = 1; });
