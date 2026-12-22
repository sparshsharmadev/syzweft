// Run with a clean dev.syzweft.e2etest install using the adjacent SigningTest.java.
const {chromium} = require("playwright");
const {spawn,execFileSync} = require("node:child_process");
const {once} = require("node:events");
const {mkdtempSync,rmSync,writeFileSync,readFileSync,readdirSync} = require("node:fs");
const {join} = require("node:path");
const assert = require("node:assert/strict");
(async()=>{
  const dir=mkdtempSync(join(require("node:os").tmpdir(),"syz-link-"));
  const browser=await chromium.launch({executablePath:process.env.CHROMIUM,args:["--use-fake-device-for-media-stream","--use-fake-ui-for-media-stream","--mute-audio"]});
  const host=spawn("target/debug/syzweft-desktop",["--state",dir,"--no-open"]);
  let second;
  try {
    const [line]=await once(host.stdout,"data");
    const page=await browser.newPage();
    page.on("pageerror",console.error);
    page.setDefaultTimeout(45000);
    await page.goto(String(line).trim().split(" ").pop());
    await page.waitForSelector("#chat-create-account");
    await page.click(".chat-network-setting > summary");
    await page.click(".connection-options summary");
    await page.check("#chat-direct");

    await page.keyboard.press("Escape");
    await page.click("#chat-sign-in");
    await page.click("#chat-link-phone");
    const unlock = async () => {
      await page.fill("#chat-device-pass","test laptop password");
      await page.click("#chat-device-submit");
    };
    await page.waitForSelector("#chat-companion-qr");
    const pixels=await page.$eval("#chat-companion-qr",c=>
      Array.from(c.getContext("2d").getImageData(0,0,c.width,c.height).data.filter((v,i)=>i%4===0)));
    execFileSync("adb",["shell","run-as dev.syzweft.e2etest sh -c 'mkdir -p files && cat > files/qr'"],{input:Buffer.from(pixels)});
    second=spawn("target/debug/syzweft-desktop",["--state",join(dir,"peer"),"--no-open"]);
    const [start]=await once(second.stdout,"data");
    const recipient=await browser.newPage();
    recipient.setDefaultTimeout(20000);
    await recipient.goto(String(start).trim().split(" ").pop());
    await recipient.click(".chat-network-setting > summary");
    await recipient.click(".connection-options summary");
    await recipient.check("#chat-direct");
    await recipient.click("#chat-local-only");

    for(const field of ["pass","confirm"]) await recipient.fill("#chat-"+field,"test contact password");
    await recipient.click("#chat-unlock-submit");
    const invite=recipient.waitForResponse(r=>r.url().endsWith("/api/chat")&&r.request().postDataJSON().action==="share_invite");
    await recipient.click("#chat-empty-share");
    const {link}=await (await invite).json();
    await recipient.keyboard.press("Escape");
    execFileSync("adb",["shell","run-as dev.syzweft.e2etest sh -c 'cat > files/contact'"],{input:Buffer.from(link)});
    const phone=spawn("adb",["shell","am","instrument","-w","dev.syzweft.e2etest/dev.syzweft.signingtest.SigningTest"]);
    const done=once(phone,"exit");
    let result="";
    phone.stdout.on("data",buf=>{result+=buf;console.log(String(buf));});
    await unlock();
    await page.waitForSelector("body.persistent-pc");
    const sandbox=cmd=>execFileSync("adb",["shell","run-as dev.syzweft.e2etest "+cmd],{encoding:"utf8"});
    // Wait for all three encrypted local copies before locking Android.
    const linked = readFileSync(join(dir,"linked-current"),"utf8").trim();
    const out = join(dir,linked,"chat-files","outgoing");
    const copies = () => {
      try { return readdirSync(out,{recursive:true}).filter(name=>name.endsWith(".age")).length; }
      catch(error) { if(error.code==="ENOENT") return 0; throw error; }
    };
    for(let n=0;n<120 && copies()<3;n++) await page.waitForTimeout(200);
    assert.equal(copies(),3,"Phone files did not sync");
    sandbox("touch files/synced");
    for(let i=0;i<50 && !sandbox("ls files").includes("background");i++) await page.waitForTimeout(150);
    assert(sandbox("ls files").includes("background"));
    await page.click("#chat-rail-lock");
    await page.click(".chat-network-setting > summary");
    await page.click("#chat-saved-link");
    await unlock();
    await page.waitForSelector("body.persistent-pc");
    await page.click("#chat-contacts .self-row");
    for(let i=1;i<=3;i++){
      await page.locator("#chat-log .file-attachment-row").filter({hasText:"phone-"+i+".txt"}).locator(".open-document").click();
      await page.locator(".reader pre").waitFor();
      assert.equal(await page.locator(".reader pre").textContent(),"phone payload "+i);
      await page.getByRole("button",{name:"Close document"}).click();
    }
    console.log("Read all three phone files from disk while Android was locked");
    const path=join(dir,"desktop.txt");
    writeFileSync(path,"desktop payload");
    await page.route("**/api/pick",r=>r.fulfill({json:{path,size:15}}));
    await page.click("#chat-attach");
    await page.click('#chat-attach-menu [data-category="file"]');
    await page.click("#chat-confirm-send");
    await page.locator("#chat-log .chat-file-name").filter({hasText:"desktop.txt"}).waitFor();
    await page.fill("#chat-text","from desktop");
    await page.press("#chat-text","Enter");
    await page.locator("#chat-log").getByText("from desktop",{exact:true}).waitFor();
    sandbox("touch files/desktop-sent");
    // Some phones suspend the test process while the UI is closed.
    const reply = page.locator("#chat-log").getByText("from phone");
    if (!await reply.isVisible()) {
      await Promise.race([reply.waitFor(),page.waitForTimeout(3500)]);
      if (!await reply.isVisible() && phone.exitCode === null)
        execFileSync("adb",["shell","am","start","-n","dev.syzweft.e2etest/dev.syzweft.signingtest.ChatActivity"]);
    }
    await reply.waitFor();
    sandbox("touch files/received");
    // Wake the isolated instrumentation app on phones which freeze background tasks.
    if (!await Promise.race([done.then(()=>true),page.waitForTimeout(3000).then(()=>false)])) {
      execFileSync("adb",["shell","am","start","-n","dev.syzweft.e2etest/dev.syzweft.signingtest.ChatActivity"]);
    }
    await done;
    assert.match(result,/result=OK/);
    await page.waitForSelector("body.persistent-pc");
    console.log("Android verified the PC attachment and exchanged messages after reconnect");
    await page.click("#chat-settings");
    await page.click("#chat-open-my-profile");
    await page.keyboard.press("Escape");
    await page.click('[data-tab="chat"]');
    await page.locator("#chat-contacts button").filter({hasText:"Call test"}).first().click();
    for(const kind of ["voice","video"]){
      await page.click("#chat-"+kind+"-call");
      await recipient.locator(".media-panel").getByText("Accept").click();
      for(const p of [page,recipient])await p.locator(".media-panel [data-ui=timer]").getByText("0:01").waitFor();
      if(kind==="video")await page.waitForFunction(()=>document.querySelector(".remote video")?.videoWidth>0);
      await recipient.click(".media-panel [data-ui=close]");
      await page.locator(".media-panel").getByText("Call ended.").waitFor();
      await page.click(".media-panel [data-ui=close]");
      console.log("Linked PC call passed",kind);
    }
  } finally {
    second?.kill();
    host.kill();
    await browser.close();
    rmSync(dir,{recursive:true,force:true});
  }
})().catch(e=>{console.error(e);process.exitCode=1});
