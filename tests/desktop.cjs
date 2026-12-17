// Run after cargo build --release --bin syzweft-desktop with Playwright and Chromium installed.
const { chromium } = require("playwright");
const { spawn } = require("node:child_process");
const { once } = require("node:events");
const { mkdtempSync, rmSync, writeFileSync, readFileSync } = require("node:fs");
const { tmpdir } = require("node:os");
const { join } = require("node:path");
const assert = require("node:assert/strict");

async function smoke() {
  const browser = await chromium.launch({ executablePath: process.env.CHROMIUM, args:["--use-fake-device-for-media-stream","--use-fake-ui-for-media-stream","--mute-audio"] });
  const root = mkdtempSync(join(tmpdir(), "syzweft-test-"));
  const children = [];
  const errors = [];
  const secret = "test device passphrase";

  async function setup(name, width, colorScheme) {
    const exe = process.platform === "win32" ? "syzweft-desktop.exe" : "syzweft-desktop";
    const child = spawn(join("target", process.env.SYZWEFT_PROFILE || "release", exe), ["--no-open", "--state", join(root, name)],
      { stdio: ["ignore", "pipe", "inherit"] });
    children.push(child);
    const [line] = await once(child.stdout, "data");
    const url = String(line).trim().split(" ").pop();
    const page = await browser.newPage({ viewport: { width, height: 760 }, colorScheme });
    page.on("pageerror", error => errors.push(error.message));
    page.setDefaultTimeout(20000);
    await page.goto(url);
    await page.waitForSelector("#chat-confirm");
    assert(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
    assert.equal(await page.getAttribute("html","data-theme"),"dark");
    if (process.env.SYZWEFT_SCREENSHOTS) await page.screenshot({path:"target/setup-" + name + ".png"});
    await page.fill("#chat-pass", secret);
    await page.click("#chat-reveal");
    await page.fill("#chat-confirm", "mismatch");
    await page.click("#chat-unlock-submit");
    await page.getByText(/don’t match/).waitFor();
    await page.fill("#chat-confirm", secret);
    await page.click(".chat-network-setting summary");
    await page.check("#chat-direct");
    await page.click("#chat-unlock-submit");
    await page.waitForSelector("#chat-panel");
    return page;
  }

  try {
    const a = await setup("desktop", 1120, "dark");
    const b = await setup("compact", 320, "light");
    const pending = a.waitForResponse(r => r.url().endsWith("/api/chat") &&
      r.request().postDataJSON().action === "share_invite");
    await a.click("#chat-empty-share");
    const { link } = await (await pending).json();
    await a.waitForSelector("#chat-share-dialog[open]");
    await a.keyboard.press("Escape");
    await b.click(".compact-start button:last-child");
    await b.fill("#chat-invite", link);
    await b.fill("#chat-name", "Test desktop");
    await b.click("#chat-add button");
    await b.fill("#chat-text", "hello syzweft");
    await b.press("#chat-text", "Enter");
    await a.click("#chat-contacts button");
    const received = a.locator("#chat-log").getByText("hello syzweft");
    await received.waitFor();
    await a.click('[data-filter="groups"]');
    await a.getByText("No groups yet.").waitFor();
    await a.click('[data-filter="all"]');
    const source = join(root, "Trip notes.txt");
    const saved = join(root, "download.txt");
    const contents = "Syzweft transfer test";
    writeFileSync(source, contents);
    // Only the native chooser is stubbed. The app reads and transfers the actual file.
    await b.route("**/api/pick", route => route.fulfill({json: { path:source, size:contents.length }}));
    await a.route("**/api/pick", route => route.fulfill({json: { path:saved }}));
    await b.click("#chat-attach");
    await b.locator("#chat-attachment-strip").getByText("Trip notes.txt").waitFor();
    await b.keyboard.press("Escape");
    await b.click("#chat-attach");
    await b.click("#chat-confirm-send");
    await a.locator(".chat-log .chat-save").waitFor();
    await a.click("#chat-settings");
    await a.click("#chat-files");
    await a.click("#chat-file-list .file-row");
    await a.click("#chat-file-list .chat-save");
    await a.locator("#chat-file-list").getByText("Saved").waitFor();
    assert.equal(readFileSync(saved, "utf8"), contents);
    await a.keyboard.press("Escape");
    const png = await b.evaluate(() => {
      const c = document.createElement("canvas");
      c.width = 360; c.height = 270;
      const ctx = c.getContext("2d");
      const sky = ctx.createLinearGradient(0,0,360,270);
      sky.addColorStop(0,"#003146"); sky.addColorStop(1,"#f49672");
      ctx.fillStyle = sky; ctx.fillRect(0,0,360,270);
      ctx.fillStyle = "#ffdaa3"; ctx.beginPath(); ctx.arc(240,142,48,0,Math.PI*2); ctx.fill();
      ctx.fillStyle = "#062f40"; ctx.fillRect(0,171,360,100);
      return c.toDataURL().split(",")[1];
    });
    async function attach(name,bytes) {
      const path = join(root,name);
      writeFileSync(path,bytes);
      await b.unroute("**/api/pick");
      await b.route("**/api/pick",route => route.fulfill({json:{path,size:bytes.length}}));
      await b.click("#chat-attach");
      await b.click("#chat-confirm-send");
    }
    const dropped = await b.evaluateHandle(data => {
      const dt = new DataTransfer();
      dt.items.add(new File([Uint8Array.from(atob(data),c=>c.charCodeAt(0))],"Sunset.png",{type:"image/png"}));
      return dt;
    },png);
    await b.dispatchEvent("#chat-log","drop",{dataTransfer:dropped});
    await b.locator("#chat-attachment-strip").getByText("Sunset.png").waitFor();
    await b.click("#chat-confirm-send");
    for (const page of [a,b]) await page.waitForFunction(() => document.querySelector("#chat-log .preview-card img")?.naturalWidth === 360);
    const image = a.locator("#chat-log .preview-card img");
    const url = await image.getAttribute("src");
    const response = await a.request.get(new URL(url,a.url()).href,{headers:{Range:"bytes=1-4"}});
    assert.equal(response.status(),206);
    assert.deepEqual(await response.body(),Buffer.from(png,"base64").subarray(1,5));
    assert.equal((await a.request.get(new URL(url,a.url()).href,{headers:{Range:"bytes=99999999-"}})).status(),416);
    await image.click();
    await a.locator(".lightbox").getByText("Zoom").click();
    await a.locator(".lightbox img.zoom").waitFor();
    await a.keyboard.press("Escape");
    const clip = await b.evaluate(async () => {
      const stream = await navigator.mediaDevices.getUserMedia({video:true});
      const recorder = new MediaRecorder(stream,{mimeType:"video/webm"});
      const data = new Promise(resolve => recorder.ondataavailable = e => resolve(e.data));
      recorder.start();
      await new Promise(resolve => setTimeout(resolve,1100));
      recorder.stop();
      stream.getTracks().forEach(t => t.stop());
      return Array.from(new Uint8Array(await (await data).arrayBuffer()));
    });
    await attach("test.webm",Buffer.from(clip));
    await a.waitForFunction(() => document.querySelector(".preview-card video")?.videoWidth > 0);
    await a.locator(".preview-card:has(video)").click();
    await a.waitForFunction(() => document.querySelector(".lightbox video")?.currentTime > 0);
    await a.keyboard.press("Escape");
    await a.click("#chat-thread-menu summary");
    await a.click("#chat-shared");
    await a.locator(".gallery img").waitFor();
    await a.locator(".gallery-tabs").getByText("Videos").click();
    await a.locator(".gallery video").waitFor();
    await a.keyboard.press("Escape");
    await b.click("#chat-voice-note");
    await b.locator(".recording").getByText("Cancel").click();
    await b.click("#chat-voice-note");
    await b.locator(".recording time").getByText("0:01").waitFor();
    await b.locator(".recording").getByText("Send").click();
    await a.click(".voice-play");
    await a.locator(".wave .heard").first().waitFor();
    await a.click(".voice-play");
    if (process.env.SYZWEFT_SCREENSHOTS) {
      await a.screenshot({path:"target/consumer-media.png"});
      await b.screenshot({path:"target/consumer-compact.png"});
    }
    console.log("Verified inline media, authenticated byte ranges, gallery and voice transfer.");
    for (const kind of ["voice","video"]) {
      await a.click("#chat-" + kind + "-call");
      await b.locator(".media-panel").getByText("Accept").click();
      for (const page of [a,b]) await page.locator(".media-panel [data-ui=timer]").getByText("0:01").waitFor();
      if (kind === "video") await a.waitForFunction(() => document.querySelector(".remote video")?.videoWidth > 0);
      if (process.env.SYZWEFT_SCREENSHOTS) await a.screenshot({path:"target/consumer-" + kind + ".png"});
      await b.click(".media-panel [data-ui=close]");
      await a.locator(".media-panel").getByText("Call ended.").waitFor();
      await a.click(".media-panel [data-ui=close]");
    }
    await a.click('[data-filter="calls"]');
    await a.locator("#chat-contacts .call-card").nth(1).waitFor();
    await a.click('[data-filter="all"]');
    console.log("Verified two-peer voice and video calls with synthetic devices.");
    assert.equal(await a.locator("#theme-btn, #unlock-theme-btn, .theme-toggle").count(), 0);
    assert.equal(await a.getAttribute("html","data-theme"),"dark");
    if (process.env.SYZWEFT_SCREENSHOTS) {await a.waitForTimeout(200);await a.screenshot({path:"target/consumer-dark.png"});}
    await a.click("#chat-settings");
    await a.click("#chat-tools");
    for (const tab of ["send", "receive", "outbox", "identity", "chat"]) {
      await a.click(`[data-tab="${tab}"]`);
      await a.waitForSelector(`#view-${tab}.active`);
      assert(await a.locator(".main").evaluate(el => el.scrollWidth <= el.clientWidth));
    }
    await a.fill("#chat-text", "private draft");
    await a.keyboard.press("Control+k");
    assert(await a.locator("#chat-search").evaluate(e => e === document.activeElement));
    await a.click("#chat-settings");
    await a.click("#chat-lock");
    await a.waitForSelector("#chat-pass");
    assert(await a.isHidden("#chat-confirm"));
    assert.equal((await a.request.get(new URL(url,a.url()).href)).status(),404);
    await a.fill("#chat-pass", secret);
    await a.click("#chat-unlock-submit");
    await a.click("#chat-contacts button");
    await received.waitFor();
    assert.equal(await a.inputValue("#chat-text"), "");
    assert.deepEqual(errors, []);
    console.log("Desktop pairing, delivery, lock and reopen passed.");
  } finally {
    await browser.close();
    await Promise.all(children.map(async child => {
      if (child.exitCode === null && child.signalCode === null && child.kill()) await once(child, "exit");
    }));
    rmSync(root, { recursive: true, force: true });
  }
}

smoke().catch(error => { console.error(error); process.exitCode = 1; });
