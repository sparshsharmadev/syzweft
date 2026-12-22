// Account identity, encrypted profile and optional exact-match directory. Never log headers or request bodies.
import {passkeyPage, passkeyRequest, initPasskeys, take, proof as passkeyProof, credential} from "./passkey.mjs";
import { notifyAndroid } from "./push.mjs";
import { DurableObject } from "cloudflare:workers";

const headers = {"Cache-Control":"private, no-store", "Content-Type":"application/octet-stream"};
const reply = (body, status = 200) => new Response(body, {status, headers});
const denied = () => reply("Check your username and password.", 401);
const busy = () => new Response("Too many attempts. Wait a minute and try again.", {
  status:429, headers:{...headers,"Retry-After":"60"}
});
const encoder = new TextEncoder();
// XChaCha20-Poly1305 nonce + encrypted identity seed + tag.
const SEALED_ID = 24 + 32 + 16;


const throttle = seconds => new Response("Rate limit reached", {
  status:429, headers:{...headers,"Retry-After":String(Math.max(1,Math.ceil(seconds)))}
});

// Cloudflare supplies the address. Group temporary IPv6 addresses by /64.
// Only a short-lived opaque key is stored, never the address or chat contents.
function signupNetwork(ip) {
  if (!ip.includes(":")) return ip;
  const [left,right=""] = ip.toLowerCase().split("::");
  const a=left ? left.split(":") : [], b=right ? right.split(":") : [];
  return [...a,...Array(Math.max(0,8-a.length-b.length)).fill("0"),...b]
    .slice(0,4).map(x=>parseInt(x,16).toString(16)).join(":");
}
async function signupGuard(env,ip) {
  const network=signupNetwork(ip);
  const shard=(await crypto.subtle.digest("SHA-256",encoder.encode(network)));
  return [env.ACCOUNTS.getByName("signup-limits-"+(new Uint8Array(shard)[0]%32)),network];
}

// Short-lived ciphertext queue, sharded by the destination's public device ID.
// Verify authorization before doing any storage work. No request body logging.
const hex64 = /^[a-f0-9]{64}$/;
const bytes = hex => Uint8Array.from(hex.match(/../g), s => parseInt(s,16));
const hex = data => Array.from(new Uint8Array(data),v=>v.toString(16).padStart(2,"0")).join("");
const week = 7*86400;
async function mailRequest(req,env,op,ip) {
  const box = req.headers.get("X-Mailbox") || "";
  const size = Number(req.headers.get("Content-Length") ?? (req.body===null ? 0 : -1));
  if (!hex64.test(box) || !["register","key","send","pull","recent","ack","status","push","ring"].includes(op)) return denied();
  const max = {push:1024,ring:3680,register:8192,key:0,send:40960,pull:0,recent:0,ack:2048,status:4096}[op];
  if (!(size>=0 && size<=max) || req.headers.has("Content-Encoding")) return reply("Invalid size",413);
  if (!(await env.MAIL.limit({key:ip})).success) return busy();
  // Mail has its own shard space. Existing account lookup keys stay stable.
  const store=env.ACCOUNTS.getByName("inbox-v1-"+box.slice(0,4));
  if(op==="key")return store.fetch(req);
  const sender=req.headers.get("X-Signer") || "";
  const stamp=req.headers.get("X-Time") || "";
  const id=req.headers.get("X-Message") || "";
  const signature=req.headers.get("X-Signature") || "";
  if(!hex64.test(sender) || !/^[a-f0-9]{128}$/.test(signature) ||
      !/^\d{10}$/.test(stamp) || Math.abs(Date.now()/1000-Number(stamp))>180 ||
      (["send","ring"].includes(op) ? !hex64.test(id) : id!=="") ||
      (["register","pull","recent","ack","push"].includes(op) && sender!==box)) return denied();
  const body=await req.arrayBuffer();
  if(body.byteLength!==size) return reply("Invalid size",413);
  const digest=hex(await crypto.subtle.digest("SHA-256",body));
  const message=encoder.encode(["syzweft-mail-v1",op,box,sender,stamp,id,digest].join("\n"));
  const key=await crypto.subtle.importKey("raw",bytes(sender),"Ed25519",false,["verify"]);
  if(!await crypto.subtle.verify("Ed25519",key,bytes(signature),message)) return denied();
  if(op==="send") {
    // Charge a verified signer across all recipient shards, once per envelope.
    const guard=env.ACCOUNTS.getByName("message-limits-"+sender.slice(0,2));
    const wait=await guard.chargeMessage(sender,box,id);
    if(wait)return throttle(wait);
  }
  if(op==="register") {
    const account=req.headers.get("X-Account") || "";
    const token=req.headers.get("Authorization") || "";
    if(!hex64.test(account)||!/^Bearer [a-f0-9]{64}$/.test(token))return denied();
    const writer=hex(await crypto.subtle.digest("SHA-256",encoder.encode(token.slice(7))));
    const auth=env.ACCOUNTS.getByName("identity-v1-"+(parseInt(account[0],16)%4));
    if(!await auth.authorizeMailbox(account,writer,box))return denied();
  }
  return store.fetch(new Request(req.url,{method:"POST",body,headers:{
    "X-Mailbox":box,"X-Signer":sender,"X-Message":id
  }}));
}

export default {
  async fetch(req, env) {
    try {
      const url = new URL(req.url);
      if (url.pathname === "/health" && req.method === "GET") return reply("syzweft-identity-v1");
      const op=url.pathname;
      if(op==="/passkey" && req.method==="GET")return passkeyPage();
      if(["/v1/passkey/start","/v1/passkey/finish","/v1/passkey/enroll"].includes(op)){
        const id=req.headers.get("X-Account"), ip=req.headers.get("CF-Connecting-IP") || "local";
        const size=Number(req.headers.get("Content-Length")??-1);
        if(req.method!=="POST" || !hex64.test(id||"") || size<0 || size>24576 || req.headers.has("Content-Encoding"))return denied();
        if(!(await env.REQUESTS.limit({key:ip})).success || !(await env.PROFILES.limit({key:"key/"+ip})).success)return busy();
        return await env.ACCOUNTS.getByName("identity-v1-"+(parseInt(id[0],16)%4)).fetch(req);
      }
      if(op.startsWith("/v1/files/") && req.method==="POST" && !url.search)
        return await fileRequest(req,env,op.slice(10));
      if(op.startsWith("/v1/mail/") && req.method==="POST" && !url.search) {
        const ip=req.headers.get("CF-Connecting-IP") || "local";
        if(!(await env.REQUESTS.limit({key:ip})).success)return busy();
        return await mailRequest(req,env,op.slice(9),ip);
      }
      const create = op === "/v1/create";
      if (req.method !== "POST" || !["/v1/create","/v1/login","/v1/profile","/v1/save","/v1/find"].includes(op) || url.search)
        return reply("Unknown request",404);
      const ip = req.headers.get("CF-Connecting-IP") || "local";
      if (!(await env.REQUESTS.limit({key:ip})).success) return busy();
      const id = req.headers.get("X-Account") || "";
      const auth = req.headers.get("Authorization") || "";
      if (!/^[a-f0-9]{64}$/.test(id) || (op !== "/v1/find" && !/^Bearer [a-f0-9]{64}$/.test(auth))) return denied();
      const size = Number(req.headers.get("Content-Length") ?? (req.body === null ? 0 : -1));
      if ((op === "/v1/save" ? !(size >= 40 && size <= 40960) : size !== (create ? SEALED_ID : 0)) || req.headers.has("Content-Encoding"))
        return reply("Invalid request size",413);
      const limiter = create ? env.SIGNUPS : op === "/v1/login" ? env.LOGINS : env.PROFILES;
      if (!(await limiter.limit({key:ip})).success) return busy();
      const shard = parseInt(id[0],16) % 4;
      const identity = env.ACCOUNTS.getByName("identity-v1-" + shard);
      if(!create) return await identity.fetch(req);
      const [guard,network]=await signupGuard(env,ip);
      const slot=await guard.reserveSignup(network);
      if(slot.wait)return throttle(slot.wait);
      const result=await identity.fetch(req);
      if(!result.ok) await guard.releaseSignup(slot.ticket);
      return result;
    } catch {
      return reply("Account service unavailable.",503);
    }
  }
};

export class Accounts extends DurableObject {
  constructor(ctx,env) {
    super(ctx,env);
    this.sql = ctx.storage.sql;
    this.sql.exec(`CREATE TABLE IF NOT EXISTS identities (
      handle TEXT PRIMARY KEY, verifier BLOB NOT NULL CHECK(length(verifier)=32),
      sealed BLOB NOT NULL CHECK(length(sealed)=72))`);
    this.sql.exec(`CREATE TABLE IF NOT EXISTS profiles (
      handle TEXT PRIMARY KEY, writer TEXT NOT NULL, revision INTEGER NOT NULL DEFAULT 0,
      picture BLOB, endpoint TEXT)`);
    this.sql.exec("CREATE TABLE IF NOT EXISTS mail_owners(handle TEXT PRIMARY KEY,box TEXT UNIQUE NOT NULL)");
    this.sql.exec("CREATE TABLE IF NOT EXISTS mail_keys(box TEXT PRIMARY KEY,recipient BLOB NOT NULL)");
    this.sql.exec(`CREATE TABLE IF NOT EXISTS mail(box TEXT NOT NULL,sender TEXT NOT NULL,id TEXT NOT NULL,
      packet BLOB,expires INTEGER NOT NULL,state TEXT NOT NULL,PRIMARY KEY(box,sender,id))`);
    this.sql.exec("CREATE INDEX IF NOT EXISTS mail_expiry ON mail(expires)");
    this.sql.exec("CREATE INDEX IF NOT EXISTS mail_queue ON mail(box,state)");
    this.sql.exec("CREATE TABLE IF NOT EXISTS push_devices(box TEXT PRIMARY KEY,device TEXT UNIQUE NOT NULL,route TEXT NOT NULL,updated INTEGER NOT NULL,last_ring INTEGER DEFAULT 0,last_hint INTEGER DEFAULT 0)");
    initPasskeys(this.sql);
    this.sql.exec("CREATE TABLE IF NOT EXISTS failed_login(handle TEXT PRIMARY KEY,n INTEGER NOT NULL,until_ms INTEGER NOT NULL)");
    this.sql.exec("CREATE TABLE IF NOT EXISTS quotas(ticket TEXT PRIMARY KEY,actor TEXT NOT NULL,created INTEGER NOT NULL,expires INTEGER NOT NULL)");
    this.sql.exec("CREATE INDEX IF NOT EXISTS quotas_actor ON quotas(actor,created)");
    this.sql.exec("CREATE INDEX IF NOT EXISTS quotas_expiry ON quotas(expires)");
  }

  async scheduleCleanup() {
    if(await this.ctx.storage.getAlarm()===null) await this.ctx.storage.setAlarm(Date.now()+3600000);
  }
  async reserveSignup(network) {
    await this.scheduleCleanup();
    // A private per-shard salt prevents trivial network-address lookups.
    let salt=await this.ctx.storage.get("network-salt");
    if(!salt) {
      salt=await this.ctx.blockConcurrencyWhile(async()=>{
        const old=await this.ctx.storage.get("network-salt");
        if(old)return old;
        const fresh=crypto.randomUUID();
        await this.ctx.storage.put("network-salt",fresh);
        return fresh;
      });
    }
    const actor=hex(await crypto.subtle.digest("SHA-256",encoder.encode(salt+"/"+network)));
    const now=Date.now(), ticket=crypto.randomUUID();
    // No await between checking and reserving. Failed duplicate registrations refund the slot.
    const [row]=this.sql.exec("SELECT count(*) AS n,min(expires) AS first FROM quotas WHERE actor=? AND expires>?",actor,now).toArray();
    if(row.n>=5)return {wait:Math.ceil((row.first-now)/1000)};
    this.sql.exec("INSERT INTO quotas VALUES(?,?,?,?)",ticket,actor,now,now+86400000);
    return {ticket};
  }
  async releaseSignup(ticket) {
    this.sql.exec("DELETE FROM quotas WHERE ticket=?",ticket);
  }
  async chargeMessage(sender,box,id) {
    await this.scheduleCleanup();
    const ticket=hex(await crypto.subtle.digest("SHA-256",encoder.encode(sender+"/"+box+"/"+id)));
    const now=Date.now();
    if(this.sql.exec("SELECT 1 FROM quotas WHERE ticket=? AND expires>?",ticket,now).toArray().length) return 0;
    const [row]=this.sql.exec("SELECT count(*) AS n,sum(created>?) AS burst,min(expires) AS first FROM quotas WHERE actor=? AND expires>?",now-5000,sender,now).toArray();
    if(row.n>=45)return Math.ceil((row.first-now)/1000);
    if(row.burst>=12)return 5;
    this.sql.exec("INSERT OR REPLACE INTO quotas VALUES(?,?,?,?)",ticket,sender,now,now+60000);
    return 0;
  }

  async authorizeUpload(account, proof) {
    const [profile]=this.sql.exec("SELECT writer FROM profiles WHERE handle=?",account).toArray();
    if(!profile)return false;
    const expected=await crypto.subtle.digest("SHA-256",encoder.encode("syzweft/upload/1/"+profile.writer));
    return crypto.subtle.timingSafeEqual(expected,bytes(proof));
  }
  async authorizeMailbox(account,writer,box) {
    const [user]=this.sql.exec("SELECT writer,endpoint FROM profiles WHERE handle=?",account).toArray();
    if(!user || (user.endpoint && user.endpoint!==box) ||
        !crypto.subtle.timingSafeEqual(encoder.encode(user.writer),encoder.encode(writer)))return false;
    this.sql.exec("INSERT OR IGNORE INTO mail_owners(handle,box) VALUES(?,?)",account,box);
    return this.sql.exec("SELECT box FROM mail_owners WHERE handle=?",account).toArray()[0]?.box===box;
  }
  async alarm() {
    const now=Math.floor(Date.now()/1000);
    this.sql.exec("DELETE FROM ceremonies WHERE expires<=?",Date.now());
    this.sql.exec("DELETE FROM failed_login WHERE until_ms<=?",Date.now());
    this.sql.exec("DELETE FROM quotas WHERE expires<=?",Date.now());
    this.sql.exec("DELETE FROM mail WHERE expires<=?",now);
    this.sql.exec("DELETE FROM push_devices WHERE updated<=?",now-90*86400);
    if (this.sql.exec("SELECT 1 FROM ceremonies LIMIT 1").toArray().length ||
        this.sql.exec("SELECT 1 FROM failed_login LIMIT 1").toArray().length ||
        this.sql.exec("SELECT 1 FROM quotas LIMIT 1").toArray().length ||
        this.sql.exec("SELECT 1 FROM mail LIMIT 1").toArray().length)
      await this.ctx.storage.setAlarm(Date.now()+3600000);
    else if (this.sql.exec("SELECT 1 FROM push_devices LIMIT 1").toArray().length)
      await this.ctx.storage.setAlarm(Date.now()+86400000);
  }
  async push(box,device,data) {
    try {
      const outcome=await notifyAndroid(this.env.FCM_SENDER,device,data);
      if(outcome==="expired")this.sql.exec("DELETE FROM push_devices WHERE box=? AND device=?",box,device);
      return outcome==="sent";
    } catch { return false; }
  }
  async mail(req,op) {
    const box=req.headers.get("X-Mailbox");
    const sender=req.headers.get("X-Signer");
    const id=req.headers.get("X-Message");
    const body=await req.arrayBuffer();
    const now=Math.floor(Date.now()/1000);
    if(op==="register") {
      if(body.byteLength<128)return denied();
      this.sql.exec("INSERT OR REPLACE INTO mail_keys(box,recipient) VALUES(?,?)",box,body);
      return reply(null);
    }
    if(op==="push") {
      // The authenticated mailbox owner alone can change its destination.
      if(!this.env.FCM_SENDER || !this.sql.exec("SELECT 1 FROM mail_keys WHERE box=?",box).toArray().length)
        return reply("Unavailable",404);
      const [route,device,extra]=new TextDecoder().decode(body).split("\n");
      if(!hex64.test(route) || extra!==undefined || !/^[A-Za-z0-9_:\-]{32,900}$/.test(device||""))return denied();
      if(await this.ctx.storage.getAlarm()===null)await this.ctx.storage.setAlarm(Date.now()+86400000);
      this.sql.exec("INSERT OR REPLACE INTO push_devices(box,device,route,updated) VALUES(?,?,?,?)",box,device,route,now);
      return reply("ok");
    }
    if(op==="ring") {
      // Require the dedicated route shared with paired peers. The phone
      // independently verifies the signed envelope and checks block/mute state.
      const [row]=this.sql.exec("SELECT device,last_ring FROM push_devices WHERE box=? AND route=? AND updated>?",box,id,now-90*86400).toArray();
      if(!row || body.byteLength<128)return denied();
      const wire=new Uint8Array(body);
      const packet=new TextDecoder("utf-8",{fatal:true}).decode(wire.subarray(0,-64));
      if(!packet.startsWith("syzweft locked delivery v1\0"))return denied();
      const envelope=JSON.parse(packet.slice(packet.indexOf("\0")+1));
      if(envelope.sender!==sender || envelope.target!==box || envelope.mailbox!==id ||
          !Number.isInteger(envelope.created) || Math.abs(now-envelope.created)>45 ||
          !(envelope.kind?.Ring || envelope.kind?.End))return denied();
      if(row.last_ring===now && !envelope.kind.End)return busy();
      this.sql.exec("UPDATE push_devices SET last_ring=? WHERE box=?",now,box);
      const ok=await this.push(box,row.device,{packet,sig:btoa(String.fromCharCode(...wire.subarray(-64)))});
      return ok?reply("sent"):reply("Unavailable",503);
    }
    if(op==="key" || op==="send") {
      const [row]=this.sql.exec("SELECT recipient FROM mail_keys WHERE box=?",box).toArray();
      if(!row)return reply("Unavailable",404);
      if(op==="key")return reply(row.recipient);
    }
    if(op==="send") {
      if(body.byteLength<128)return denied();
      const alarm=await this.ctx.storage.getAlarm();
      if(alarm===null || alarm>Date.now()+3600000)await this.ctx.storage.setAlarm(Date.now()+3600000);
      this.sql.exec("DELETE FROM mail WHERE box=? AND expires<=?",box,now);
      const [old]=this.sql.exec("SELECT state FROM mail WHERE box=? AND sender=? AND id=?",box,sender,id).toArray();
      if(old)return reply(old.state);
      const [count]=this.sql.exec("SELECT count(*) AS total,sum(sender=?) AS own FROM mail WHERE box=? AND state='queued'",sender,box).toArray();
      if(count.total>=256 || count.own>=48)return busy();
      this.sql.exec("INSERT INTO mail(box,sender,id,packet,expires,state) VALUES(?,?,?,?,?,'queued')",box,sender,id,body,now+week);
      const [dest]=this.sql.exec("SELECT device,last_hint FROM push_devices WHERE box=? AND updated>?",box,now-90*86400).toArray();
      if(dest) {
        // Each inbox hint can represent a burst. Coalesce nearby sends,
        // including the last message, instead of dropping same-second updates.
        this.pendingHints ??= new Map();
        const hintKey=box+"/"+sender;
        const previous=this.pendingHints.get(hintKey);
        if(previous && previous.device===dest.device) {previous.sender=sender;return reply("queued");}
        const hint={device:dest.device,sender};
        this.pendingHints.set(hintKey,hint);
        // Device-specific digests let the phone apply its local privacy settings.
        this.ctx.waitUntil((async()=>{
          await new Promise(resolve=>setTimeout(resolve,180));
          if(this.pendingHints.get(hintKey)!==hint)return;
          this.pendingHints.delete(hintKey);
          const tag=async value=>hex(await crypto.subtle.digest("SHA-256",encoder.encode(dest.device+"/"+value)));
          await this.push(box,dest.device,{inbox:await tag(box),source:await tag(hint.sender)});
        })());
      }
      return reply("queued");
    }
    if(op==="recent") {
      // Preview the newest batch without changing oldest-first delivery or receipts.
      const rows=this.sql.exec("SELECT sender,id,packet FROM mail WHERE box=? AND state='queued' AND expires>? ORDER BY rowid DESC LIMIT 8",box,now).toArray();
      return reply(JSON.stringify(rows.reverse().map(r=>[r.sender,r.id,btoa(String.fromCharCode(...new Uint8Array(r.packet)))])));
    }
    if(op==="pull") {
      const rows=this.sql.exec("SELECT sender,id,packet FROM mail WHERE box=? AND state='queued' AND expires>? ORDER BY rowid LIMIT 8",box,now).toArray();
      return reply(JSON.stringify(rows.map(r=>[r.sender,r.id,btoa(String.fromCharCode(...new Uint8Array(r.packet)))])));
    }
    const items=JSON.parse(new TextDecoder().decode(body));
    if(!Array.isArray(items)||items.length>48)return denied();
    if(op==="ack") {
      for(const [from,mid,saved] of items){
        if(!hex64.test(from)||!hex64.test(mid)||typeof saved!=="boolean")return denied();
        this.sql.exec("UPDATE mail SET packet=NULL,state=?,expires=? WHERE box=? AND sender=? AND id=? AND state='queued'",
          saved?"saved":"rejected",now+week,box,from,mid);
      }
      return reply(null);
    }
    if(op!=="status"||!items.every(v=>hex64.test(v)))return denied();
    return reply(JSON.stringify(items.map(mid=>this.sql.exec(
      "SELECT state FROM mail WHERE box=? AND sender=? AND id=? AND expires>?",box,sender,mid,now
    ).toArray()[0]?.state || "expired")));
  }

  async fetch(req) {
    const op = new URL(req.url).pathname;
    if(op.startsWith("/v1/mail/"))return this.mail(req,op.slice(9));
    const create = op === "/v1/create";
    const id = req.headers.get("X-Account");
    if(op==="/v1/passkey/enroll"){
      const auth=req.headers.get("Authorization")||"";
      if(!/^Bearer [a-f0-9]{64}$/.test(auth))return denied();
      const writer=hex(await crypto.subtle.digest("SHA-256",encoder.encode(auth.slice(7))));
      const ticket=await passkeyProof(req);
      const [profile]=this.sql.exec("SELECT writer FROM profiles WHERE handle=?",id).toArray();
      if(!profile || !crypto.subtle.timingSafeEqual(encoder.encode(writer),encoder.encode(profile.writer)))return denied();
      if(credential(this.sql,id))return reply(null,409);
      const session=take(this.sql,id,ticket);
      if(session?.mode!=="enroll")return reply(null,428);
      this.sql.exec("INSERT INTO passkeys VALUES(?,?)",id,JSON.stringify(session.key));
      return reply(null);
    }
    if(op.startsWith("/v1/passkey/")){
      try {return await passkeyRequest(req,this);}
      catch{return Response.json({error:"Passkey check failed. Start again in Syzweft."},{status:403,headers:{"Cache-Control":"no-store"}});}
    }
    if(op === "/v1/find") {
      const [row]=this.sql.exec("SELECT endpoint FROM profiles WHERE handle=?",id).toArray();
      return row?.endpoint ? reply(row.endpoint) : reply("Not listed",404);
    }
    const proof = req.headers.get("Authorization").slice(7);
    const verifier = await crypto.subtle.digest("SHA-256", encoder.encode(proof));
    const sealed = await req.arrayBuffer();
    if (op === "/v1/save") {
      const endpoint=req.headers.get("X-Endpoint") || null;
      const revision=Number(req.headers.get("X-Revision"));
      if(sealed.byteLength < 40 || sealed.byteLength > 40960 ||
          !Number.isSafeInteger(revision) || revision < 1 ||
          (endpoint && !/^[a-f0-9]{64}$/.test(endpoint))) return reply("Invalid profile",400);
      const [profile]=this.sql.exec("SELECT writer,revision FROM profiles WHERE handle=?",id).toArray();
      if(!profile || !crypto.subtle.timingSafeEqual(encoder.encode(profile.writer),
          encoder.encode(Array.from(new Uint8Array(verifier),x=>x.toString(16).padStart(2,"0")).join("")))) return denied();
      if(revision < profile.revision) return reply("Newer profile available",409);
      if(revision > profile.revision) this.sql.exec(
        "UPDATE profiles SET picture=?,endpoint=?,revision=? WHERE handle=?",sealed,endpoint,revision,id);
      return reply(null);
    }
    if (sealed.byteLength !== (create ? SEALED_ID : 0)) return reply("Invalid request size",413);
    const ticket=await passkeyProof(req);
    await this.scheduleCleanup();
    // No awaits between checking the counter and completing the SQL operation.
    const now = Date.now();
    const [window]=this.sql.exec("SELECT n,until_ms FROM failed_login WHERE handle=? AND until_ms>?",id,now).toArray();
    const count=window?.n || 0;
    if (count >= 6) return busy();
    if (create) {
      // Bound signup bursts across edge locations, even from rotating IPs.
      this.sql.exec("DELETE FROM quotas WHERE expires<=?",now);
      if (this.sql.exec("SELECT count(*) AS n FROM quotas WHERE actor='signup'").one().n >= 30) return busy();
      const localFixture=["127.0.0.1","localhost"].includes(new URL(req.url).hostname) && this.env.LOCAL_FIXTURES==="yes";
      const setup=take(this.sql,id,ticket);
      if(!localFixture && setup?.mode!=="create")return reply(null,428);
      const inserted = this.sql.exec(
        "INSERT INTO identities VALUES(?,?,?) ON CONFLICT(handle) DO NOTHING RETURNING handle",
        id, verifier, sealed).toArray();
      if (!inserted.length) return reply("Username unavailable",409);
      this.sql.exec("INSERT INTO quotas VALUES(?, 'signup', ?, ?)",crypto.randomUUID(),now,now+60000);
      if(setup?.mode==="create")this.sql.exec("INSERT INTO passkeys VALUES(?,?)",id,JSON.stringify(setup.key));
      this.sql.exec("DELETE FROM failed_login WHERE handle=?",id);
      return reply(sealed);
    }
    const [user] = this.sql.exec("SELECT verifier,sealed FROM identities WHERE handle=?", id).toArray();
    if (!user || !crypto.subtle.timingSafeEqual(verifier,user.verifier)) {
      if(user)this.sql.exec("INSERT OR REPLACE INTO failed_login VALUES(?,?,?)",id,count+1,window?.until_ms||now+60000);
      return denied();
    }
    if(op==="/v1/login" && credential(this.sql,id)){
      const verified=take(this.sql,id,ticket);
      if(verified?.mode!=="login")return reply(null,428);
    }
    if(window)this.sql.exec("DELETE FROM failed_login WHERE handle=?",id);
    if(op === "/v1/profile"){
      // A profile writer can never sign in or retrieve the encrypted account key.
      const writer=req.headers.get("X-Writer") || "";
      if(!/^[a-f0-9]{64}$/.test(writer))return reply("Invalid writer",400);
      const [saved]=this.sql.exec("SELECT picture,writer FROM profiles WHERE handle=?", id).toArray();
      if(!saved) this.sql.exec("INSERT INTO profiles(handle,writer) VALUES(?,?)",id,writer);
      else if(saved.writer!==writer) return denied();
      return reply(saved?.picture ?? null);
    }
    return reply(user.sealed);
  }
}

// A random-looking object reference is the read capability. Only encrypted chat
// envelopes carry the decryption key. A separate scoped token authorizes writes.
// A download request alone is never a receipt. Only a primary can specify
// the linked device, which must independently sign its own local-save receipt.
async function verifyReceipt(req,bucket,object) {
  const fields=["X-Owner","X-Signer","X-Linked","X-Revision","X-Time","X-Signature"]
    .map(k=>req.headers.get(k)||"");
  const [owner,signer,linked,revision,time,sig]=fields;
  if(!hex64.test(owner)||!hex64.test(signer)||!/^[a-f0-9]{128}$/.test(sig)||
      !/^\d{10}$/.test(time)||Math.abs(Date.now()/1000-Number(time))>180||
      !/^(0|[1-9][0-9]{0,14})$/.test(revision)||
      (linked!=="-" && (!hex64.test(linked)||linked===owner))||
      (owner!==signer && linked!==signer))return false;
  const payload=encoder.encode(["syzweft/file-saved/1",bucket,object,...fields.slice(0,5)].join("\n"));
  const key=await crypto.subtle.importKey("raw",bytes(signer),"Ed25519",false,["verify"]);
  return crypto.subtle.verify("Ed25519",key,bytes(sig),payload);
}

const MiB = 1024*1024, partSize = 4*MiB, maxFile = 512*MiB;
async function fileRequest(req,env,op) {
  const bucket = req.headers.get("X-Bucket") || "";
  const object = req.headers.get("X-Object") || "";
  const length = Number(req.headers.get("Content-Length") ?? (req.body===null ? 0 : -1));
  if (!["begin","put","get","saved"].includes(op) || !hex64.test(bucket) || !hex64.test(object)
      || req.headers.has("Content-Encoding") || !Number.isSafeInteger(length)
      || (op==="put" ? length<=40 || length>partSize+40 : length!==0)) return reply("Invalid transfer",400);
  const ip = req.headers.get("CF-Connecting-IP") || "local";
  if (!(await env.TRANSFERS.limit({key:ip})).success) return busy();
  if (op==="saved") {
    if(!await verifyReceipt(req,bucket,object))return denied();
  } else if (op!=="get") {
    const token = req.headers.get("Authorization") || "";
    if (!/^Bearer [a-f0-9]{64}$/.test(token))return denied();
    const proof = token.slice(7);
    if (hex(await crypto.subtle.digest("SHA-256",encoder.encode(proof)))!==bucket) return denied();
    if (op==="begin") {
      const source=req.headers.get("X-Source")||"",target=req.headers.get("X-Target")||"";
      if(!hex64.test(source)||!hex64.test(target)||source===target)return denied();
      const account = req.headers.get("X-Account") || "";
      if (!hex64.test(account))return denied();
      const shard = env.ACCOUNTS.getByName("identity-v1-"+(parseInt(account[0],16)%4));
      if (!await shard.authorizeUpload(account,proof)) return denied();
    }
  }
  return env.PARCELS.getByName("files-v1-"+bucket).fetch(req);
}

export class Parcels extends DurableObject {
  constructor(ctx,env) {
    super(ctx,env);
    this.sql = ctx.storage.sql;
    this.sql.exec(`CREATE TABLE IF NOT EXISTS files (
      id TEXT PRIMARY KEY, size INTEGER NOT NULL, offset INTEGER NOT NULL, expires INTEGER NOT NULL)`);
    this.sql.exec("CREATE INDEX IF NOT EXISTS file_expiry ON files(expires)");
    this.sql.exec("CREATE TABLE IF NOT EXISTS copies(id TEXT PRIMARY KEY,source TEXT,target TEXT,proofs TEXT)");
    this.sql.exec("CREATE TABLE IF NOT EXISTS completed(id TEXT PRIMARY KEY,expires INTEGER)");
    this.sql.exec("CREATE INDEX IF NOT EXISTS completed_expiry ON completed(expires)");
    this.sql.exec(`CREATE TABLE IF NOT EXISTS chunks (
      id TEXT, part INTEGER, seq INTEGER, data BLOB NOT NULL, PRIMARY KEY(id,part,seq))`);
  }
  remove(id) {
    this.sql.exec("DELETE FROM chunks WHERE id=?",id);
    this.sql.exec("DELETE FROM files WHERE id=?",id);
    this.sql.exec("DELETE FROM copies WHERE id=?",id);
  }
  prune(now) {
    this.ctx.storage.transactionSync(()=>{
      this.sql.exec("DELETE FROM completed WHERE expires<=?",now);
      for(const {id} of this.sql.exec("SELECT id FROM files WHERE expires<=?",now).toArray())
        this.remove(id);
    });
  }
  async alarm() {
    this.prune(Date.now());
    if (this.sql.exec("SELECT id FROM files UNION ALL SELECT id FROM completed LIMIT 1").toArray().length)
      await this.ctx.storage.setAlarm(Date.now()+3600000);
  }
  saved(req,id,now) {
    const [row]=this.sql.exec("SELECT source,target,proofs FROM copies WHERE id=?",id).toArray();
    const owner=req.headers.get("X-Owner"), signer=req.headers.get("X-Signer");
    if(!row || (owner!==row.source && owner!==row.target))return denied();
    const state=JSON.parse(row.proofs);
    const side=state[owner]??={early:[]};
    const revision=Number(req.headers.get("X-Revision")),linked=req.headers.get("X-Linked");
    if(owner===signer) {
      if(side.revision>revision || (side.revision===revision && side.linked!==linked))
        return reply("Stale device list",409);
      side.revision=revision;
      side.linked=linked;
      side.early=side.early.filter(p=>p.revision>revision || (p.revision===revision && p.signer===linked));
    } else {
      // A companion can finish first. It cannot declare itself linked.
      if(side.revision>revision || (side.revision===revision && side.linked!==signer))
        return reply("Unlinked",409);
      if(!side.early.some(p=>p.signer===signer && p.revision===revision)){
        if(side.early.length>=4)return busy();
        side.early.push({signer,revision});
      }
    }
    const ready=[row.source,row.target].every(key=>{
      const s=state[key];
      return s?.linked==="-" || s?.early.some(p=>p.signer===s.linked && p.revision===s.revision);
    });
    if(!ready){
      this.sql.exec("UPDATE copies SET proofs=? WHERE id=?",JSON.stringify(state),id);
      return reply("waiting");
    }
    this.ctx.storage.transactionSync(()=>{
      this.remove(id);
      // An upload retry following a lost response must not resurrect the file.
      this.sql.exec("INSERT INTO completed VALUES(?,?)",id,now+14*86400000);
    });
    return reply("removed");
  }
  async fetch(req) {
    const op = new URL(req.url).pathname.slice(10);
    const id = req.headers.get("X-Object");
    const pos = Number(req.headers.get("X-Offset") ?? -1);
    const body = op==="put" ? new Uint8Array(await req.arrayBuffer()) : null;
    if (op==="begin" && await this.ctx.storage.getAlarm()===null)
      await this.ctx.storage.setAlarm(Date.now()+3600000);
    const now = Date.now();
    if (op==="begin") this.prune(now);
    if ((op==="begin" || op==="saved") &&
        this.sql.exec("SELECT 1 FROM completed WHERE id=? AND expires>?",id,now).toArray().length)
      return op==="saved" ? reply("removed") : reply("Already delivered",410);
    const [row] = this.sql.exec("SELECT size,offset FROM files WHERE id=? AND expires>?",id,now).toArray();
    if (op==="begin") {
      const size = Number(req.headers.get("X-Size") ?? -1);
      if (!Number.isSafeInteger(size) || size<0 || size>maxFile) return reply("Too large",413);
      const source=req.headers.get("X-Source"),target=req.headers.get("X-Target");
      if (row) {
        const [prior]=this.sql.exec("SELECT source,target FROM copies WHERE id=?",id).toArray();
        if(prior?.source!==source || prior?.target!==target)return denied();
        if (size!==row.size) return reply("Size changed",409);
        if (row.offset===size) this.sql.exec("UPDATE files SET expires=? WHERE id=?",now+14*86400000,id);
        return reply(String(row.offset));
      }
      const [used] = this.sql.exec("SELECT count(*) AS n,coalesce(sum(size),0) AS total FROM files").toArray();
      if (used.n>=1024 || used.total+size>768*MiB) return reply("Storage full",507);
      this.ctx.storage.transactionSync(()=>{
        this.sql.exec("INSERT INTO files VALUES(?,?,0,?)",id,size,now+(size ? 1 : 14)*86400000);
        this.sql.exec("INSERT INTO copies VALUES(?,?,?,?)",id,source,target,"{}");
      });
      return reply("0");
    }
    if(op==="saved"){
      if(!row)return reply("Unavailable",404);
      if(row.size!==row.offset)return reply("Incomplete",409);
      return this.saved(req,id,now);
    }
    if (!row || !Number.isSafeInteger(pos) || pos<0 || pos>=row.size || pos%partSize!==0)
      return reply("Unavailable",404);
    if (op==="get") {
      if (row.offset!==row.size) return reply("Incomplete",409);
      const rows = this.sql.exec("SELECT data FROM chunks WHERE id=? AND part=? ORDER BY seq",id,pos).toArray();
      return reply(new Blob(rows.map(r=>r.data)));
    }
    const end = Math.min(pos+partSize,row.size);
    if (op!=="put" || body.length!==end-pos+40 || pos!==row.offset) return reply("Wrong part",409);
    // Keep individual SQLite rows below the row-size limit. Advance the cursor
    // atomically with the data so a dropped response can resume via begin.
    this.ctx.storage.transactionSync(()=>{
      for(let i=0;i<body.length;i+=MiB)
        this.sql.exec("INSERT INTO chunks VALUES(?,?,?,?)",id,pos,i,body.slice(i,i+MiB).buffer);
      this.sql.exec("UPDATE files SET offset=?,expires=? WHERE id=?",end,now+(end===row.size?14:1)*86400000,id);
    });
    return reply(String(end));
  }
}
