// Local Wrangler only. Simulate a sender disconnecting before the first pull.
import assert from "node:assert/strict";
import { createHash, generateKeyPairSync, randomBytes, sign } from "node:crypto";

const hex = () => randomBytes(32).toString("hex");
const digest = value => createHash("sha256").update(value).digest("hex");
function device() {
  const {publicKey, privateKey} = generateKeyPairSync("ed25519");
  return {id:publicKey.export({type:"spki",format:"der"}).subarray(-32).toString("hex"), privateKey};
}
const alice = device(), bob = device();
const account = hex(), login = hex(), writer = hex(), mid = hex();
const credentials = {"X-Account":account, Authorization:"Bearer "+login};
async function call(path, headers, body, expected=200) {
  const res = await fetch("http://127.0.0.1:8879/v1/"+path, {
    method:"POST", redirect:"error", headers, body
  });
  assert.equal(res.status, expected, path+" returned "+res.status);
  assert.match(res.headers.get("cache-control"), /no-store/);
  return Buffer.from(await res.arrayBuffer());
}
function mail(user, op, body="", expected=200, messageId=mid) {
  const stamp = String(Math.floor(Date.now()/1000));
  const id = ["send","ring"].includes(op) ? messageId : "";
  const message = ["syzweft-mail-v1",op,bob.id,user.id,stamp,id,digest(body)].join("\n");
  const signature = sign(null, Buffer.from(message), user.privateKey).toString("hex");
  const headers = {"X-Mailbox":bob.id,"X-Signer":user.id,"X-Time":stamp,
    "X-Message":id,"X-Signature":signature};
  if (op==="register") Object.assign(headers, {"X-Account":account, Authorization:"Bearer "+writer});
  return call("mail/"+op, headers, body, expected);
}
await call("create", credentials, randomBytes(72));
await call("profile", {...credentials, "X-Writer":digest(writer)}, "");
await call("save", {"X-Account":account,Authorization:"Bearer "+writer,
  "X-Endpoint":bob.id,"X-Revision":"1"}, randomBytes(128));
const binding = randomBytes(256), packet = randomBytes(1024);
await mail(bob, "register", binding);
assert.equal(String(await call("find", {"X-Account":account}, "")), bob.id);
assert.deepEqual(await mail(alice, "key"), binding);
await mail(alice, "pull", "", 401);
await mail(alice, "push", mid+"\n"+"a".repeat(120), 401);
await mail(alice, "ring", randomBytes(256), 401);
if (process.env.TEST_PUSH) {
  await mail(bob, "push", "invalid", 401);
  assert.equal(String(await mail(bob, "push", hex()+"\n"+"a".repeat(120))), "ok");
  await mail(alice, "ring", randomBytes(256), 401);
}
for (let i=0;i<2;i++) assert.equal(String(await mail(alice,"send",packet)), "queued");
// No sender operations during delivery. A lost pull response must be retryable.
for (let i=0;i<2;i++) assert.deepEqual(JSON.parse(await mail(bob,"pull")),
  [[alice.id,mid,packet.toString("base64")]]);
await mail(bob,"ack",JSON.stringify([[alice.id,mid,true]]));
assert.deepEqual(JSON.parse(await mail(bob,"pull")), []);
assert.deepEqual(JSON.parse(await mail(alice,"status",JSON.stringify([mid]))), ["saved"]);
assert.equal(String(await mail(alice,"send",packet)), "saved");
assert.deepEqual(JSON.parse(await mail(bob,"pull")), []);
console.log("Offline handoff, access control, retries and acknowledgement passed");

await mail(alice,"recent","",401);
const burst = device(), ids = Array.from({length:12},hex);
for (const id of ids) await mail(burst,"send",packet,200,id);
await mail(burst,"send",packet,429,hex());
await mail(burst,"send",packet,200,ids[0]);
assert.deepEqual(JSON.parse(await mail(bob,"recent")).map(row=>row[1]),ids.slice(-8));
assert.deepEqual(JSON.parse(await mail(bob,"pull")).map(row=>row[1]),ids.slice(0,8));
console.log("Burst throttling, retry exemption and newest-first preview window passed");
