// Local Wrangler only. Simulate an interrupted upload and two independent readers.
import assert from "node:assert/strict";
import {createHash, randomBytes, generateKeyPairSync, sign} from "node:crypto";
const random = () => randomBytes(32).toString("hex");
const hash = x => createHash("sha256").update(x).digest("hex");
const account = random(), writer = hash(random()), token = hash("syzweft/upload/1/"+writer);
const login = {"X-Account":account,Authorization:"Bearer "+random()};
const read = {"X-Bucket":hash(token),"X-Object":random()};
const upload = {...read,"X-Account":account,Authorization:"Bearer "+token};
async function call(op,headers,body="",expected=200){
  const res = await fetch("http://127.0.0.1:8879/v1/"+op,{method:"POST",redirect:"error",headers,body});
  assert.equal(res.status,expected,op+" returned "+res.status);
  assert.match(res.headers.get("cache-control"),/no-store/);
  return Buffer.from(await res.arrayBuffer());
}
await call("create",login,randomBytes(72));
await call("profile",{...login,"X-Writer":writer});
const block = 4*1024*1024, size = block+73;
const first = randomBytes(block+40), last = randomBytes(73+40);
function device(){
  const {publicKey,privateKey}=generateKeyPairSync("ed25519");
  return {id:publicKey.export({type:"spki",format:"der"}).subarray(-32).toString("hex"),privateKey};
}
const a=device(),b=device(),pc=device(),laptop=device();
const begin = {...upload,"X-Size":size,"X-Source":a.id,"X-Target":b.id};
function saved(owner,device,linked,status=200,object=read,revision="1",alter={}){
  const stamp=String(Math.floor(Date.now()/1000));
  const fields=[object["X-Bucket"],object["X-Object"],owner.id,device.id,linked,revision,stamp];
  const payload=["syzweft/file-saved/1",...fields].join("\n");
  return call("files/saved",{...object,"X-Owner":owner.id,"X-Signer":device.id,
    "X-Linked":linked,"X-Revision":revision,"X-Time":stamp,
    "X-Signature":sign(null,Buffer.from(payload),device.privateKey).toString("hex"),...alter},"",status);
}
await call("files/begin",{...begin,"X-Account":random()},"",401);
await call("files/begin",{...begin,"X-Size":512*1024*1024+1},"",413);
assert.equal(String(await call("files/begin",begin)),"0");
await call("files/put",{...read,"X-Offset":0},last,401);
await call("files/put",{...upload,"X-Offset":block},last,409);
await call("files/put",{...upload,"X-Offset":0},first);
await call("files/get",{...read,"X-Offset":0},"",409);
assert.equal(Number(await call("files/begin",begin)),block);
assert.equal(Number(await call("files/put",{...upload,"X-Offset":block},last)),size);
// No sender credentials or further uploads are needed.
for(let i=0;i<2;i++){
  assert.deepEqual(await call("files/get",{...read,"X-Offset":0}),first);
  assert.deepEqual(await call("files/get",{...read,"X-Offset":block}),last);
}
await call("files/get",{...read,"X-Object":random(),"X-Offset":0},"",404);
await saved(a,a,pc.id,401,read,"1",{"X-Linked":"-"});
await saved(a,a,pc.id);
await saved(a,a,pc.id);
await saved(b,laptop,laptop.id);
await saved(b,b,laptop.id);
await saved(a,laptop,laptop.id,409);
assert.deepEqual(await call("files/get",{...read,"X-Offset":block}),last);
assert.equal(String(await saved(a,pc,pc.id)),"removed");
await call("files/get",{...read,"X-Offset":block},"",404);
await call("files/begin",begin,"",410);
assert.equal(String(await saved(a,pc,pc.id)),"removed");
// Unlink a missing companion. A stale primary cannot bypass the new roster.
const other={...read,"X-Object":random()};
await call("files/begin",{...begin,...other,"X-Size":0});
await saved(a,a,pc.id,200,other,"2");
await saved(b,b,"-",200,other);
await saved(a,a,"-",409,other,"1");
assert.equal(String(await saved(a,a,"-",200,other,"3")),"removed");
console.log("Resume, independent reads, signed receipts, unlink and deletion passed");
