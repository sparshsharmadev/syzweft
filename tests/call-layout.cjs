// Exercise the Android WebView markup without accessing a camera or contacting a peer.
const assert = require("node:assert/strict");
const { chromium } = require("playwright");
const { join } = require("node:path");

async function test() {
  const browser = await chromium.launch({ executablePath: process.env.CHROMIUM });
  try {
    const page = await browser.newPage({ reducedMotion: "reduce" });
    const errors = [];
    page.on("pageerror", e => errors.push(e.message));
    await page.route("**/*", route => {
      const file = new URL(route.request().url()).pathname.slice(1);
      return ["media.html", "media.css", "media.js", "tokens.css", "Inter.ttf"].includes(file)
        ? route.fulfill({ path: join("ui", file) }) : route.fulfill({ body: "" });
    });
    await page.goto("https://layout.test/media.html");
    await page.evaluate(() => {
      window.SyzweftMediaBridge = { speaker: () => true };
      window.call = new SyzweftMedia(async () => ({}));
      call.capture = async () => new MediaStream();
    });
    for (const mode of ["incoming", "voice", "video"]) {
      await page.evaluate(async mode => {
        const room = { label: "Ananya Mukherjee", peers: ["test"] };
        if (mode === "incoming") {
          await call.incoming({ label: room.label, signal: { video: true } });
        } else {
          call.open("call", room.label);
          await call.activate(room, "sample", mode === "video");
          call.status(mode === "voice" ? "Voice call" : "Video call");
          call.ui.timer.textContent = "2:48";
          if (mode === "video") call.addStream(new MediaStream(), room.label, false);
        }
        await document.fonts.ready;
      }, mode);
      for (const [width, height] of [[274, 450], [320, 560], [390, 844], [740, 340]]) {
        await page.setViewportSize({ width, height });
        const fits = await page.evaluate(() => {
          const rects = [...document.querySelectorAll(".media-actions button:not([hidden]) .media-ico")]
            .map(el => el.getBoundingClientRect());
          return rects.length >= 2 && rects.every((r, i) => r.left >= 0 && r.right <= innerWidth &&
            r.top >= 0 && r.bottom <= innerHeight && r.width >= 47 && (!i || r.left >= rects[i-1].right));
        });
        assert(fits, mode + " at " + width + "px");
        if (width === 390 && mode !== "video" && process.env.SYZWEFT_LAYOUT_DIR)
          await page.screenshot({ path: join(process.env.SYZWEFT_LAYOUT_DIR, "phone-" + mode + ".png") });
      }
      await page.evaluate(() => call.close());
    }
    assert.deepEqual(errors, []);
    console.log("Incoming, voice and video controls fit at four phone sizes.");
  } finally { await browser.close(); }
}
test().catch(error => { console.error(error); process.exitCode = 1; });
