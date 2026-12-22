// Run with Playwright after building both the desktop client and the backup host.
const {chromium} = require("playwright");
const {spawn} = require("node:child_process");
const {once} = require("node:events");
const fs = require("node:fs");
const {join} = require("node:path");
const assert = require("node:assert/strict");

(async () => {
  const browser = await chromium.launch({executablePath: process.env.CHROMIUM});
  const root = fs.mkdtempSync(join(require("node:os").tmpdir(), "syzweft-recovery-"));
  const children = [];
  const password = "private example phrase";
  async function launch(binary, args) {
    const child = spawn(join("target", process.env.SYZWEFT_PROFILE || "release", binary), args,
      {stdio:["ignore","pipe","inherit"]});
    children.push(child);
    const [line] = await Promise.race([
      once(child.stdout, "data"),
      once(child, "exit").then(([code]) => { throw new Error(binary + " exited before startup (" + code + ")"); })
    ]);
    return String(line).trim();
  }
  try {
    const host = join(root,"host");
    process.env.SYZWEFT_BETA_SIGNUPS="1";
    process.env.SYZWEFT_ACCOUNT_SERVER=""; // exercise invite-only private mode
    await launch("syzweft-backup", [host,"--direct"]);
    const address = fs.readFileSync(join(host,"address"),"utf8");
    const code = fs.readFileSync(join(host,"signup-code"),"utf8");
    for (const managed of [false,true]) {
      if (managed) process.env.SYZWEFT_ACCOUNT_SERVER=address;
      let device;
      for (const fresh of [false,true]) {
        if (fresh) {
          const server = children.find(child => child.exitCode === null && !child.killed);
          const exited = once(server, "exit");
          server.kill();
          await exited;
          await launch("syzweft-backup", [host,"--direct"]);
          assert.equal(fs.readFileSync(join(host,"address"),"utf8"),address,
            "Restart changed the saved direct host address");
        }
        const url = await launch("syzweft-desktop", ["--no-open","--state",join(root,String(managed),fresh?"new":"old")]);
        const page = await browser.newPage();
        page.on("pageerror", console.error);
        page.setDefaultTimeout(30000);
        await page.goto(url.split(" ").pop());
        await page.click(".chat-network-setting > summary");
        await page.click(".connection-options summary");
        await page.check("#chat-direct");
        if (!fresh && !managed) await page.click("#chat-local-only");
        if (!fresh && !managed) await page.waitForSelector("#chat-confirm");
        else await page.keyboard.press("Escape");

        if (fresh) {
          await page.click("#chat-sign-in");
        } else if (managed) {
          await page.click("#chat-create-account");
        } else {
          await page.fill("#chat-pass",password);
          await page.fill("#chat-confirm",password);
          await page.click("#chat-unlock-submit");
          await page.waitForSelector("#chat-panel");
          await page.click("#chat-settings");
          device = await page.textContent("#chat-settings-device-id");
          assert(device.length>16);
          await page.click("#chat-account");
        }
        await page.fill('#chat-recovery input[name=account]',managed?"new_user":"test_account");
        if (!managed) await page.fill('#chat-recovery input[name=server]',fresh ? address : code);
        else {
          assert(!await page.isVisible('#chat-recovery input[name=server]'));
        }
        await page.click("#chat-secret-eye");
        assert.equal(await page.getAttribute("#chat-secret","type"),"text");
        await page.click("#chat-secret-eye");
        if (managed && !fresh) {
          await page.fill("#chat-secret","too short");
          await page.click("#chat-recovery-submit");
          await page.getByText(/at least 12 characters/i).first().waitFor();
        }
        await page.fill('#chat-recovery input[name=secret]',password);
        await page.click("#chat-recovery-submit");
        if (managed && !fresh) {
          await page.waitForSelector("#chat-panel");
          await page.click("#chat-settings");
          device = await page.textContent("#chat-settings-device-id");
          assert(device.length>16);
        } else if (fresh) {
          await page.waitForSelector("#chat-panel");
          await page.click("#chat-settings");
          assert.equal(await page.textContent("#chat-settings-device-id"),device);
          await page.click('[data-tab="chat"]');
          await page.click("#chat-rail-lock");
          await page.click(".chat-network-setting > summary");
          await page.click("#chat-local-only");
          await page.waitForSelector("#chat-pass");
          await page.fill("#chat-pass",password);
          await page.click("#chat-unlock-submit");
          await page.waitForSelector("#chat-panel");
          await page.click("#chat-settings");
          assert.equal(await page.textContent("#chat-settings-device-id"),device);
        } else {
          await page.locator("#chat-recovery-status").filter({hasText: /Up to date/}).waitFor();
        }
        await page.close();
        children.at(-1).kill();
      }
      console.log("Recovered original device ID on a fresh desktop install", {managed});
    }
  } finally {
    children.forEach(p => p.kill());
    await browser.close();
    fs.rmSync(root,{recursive:true,force:true});
  }
})().catch(error => {console.error(error); process.exitCode=1;});
