// Against a disposable local Wrangler instance only.
import assert from "node:assert/strict";
import { randomBytes } from "node:crypto";
const hex = () => randomBytes(32).toString("hex");
const name=hex(), proof=hex(), sealed=randomBytes(72);
async function post(op, status, body="", handle=name, password=proof) {
  const res=await fetch("http://127.0.0.1:8879/v1/"+op,{
    method:"POST",body,headers:{"X-Account":handle,"Authorization":"Bearer "+password}
  });
  assert.match(res.headers.get("cache-control"), /no-store/);
  if (status === 429) assert.equal(res.headers.get("retry-after"),"60");
  assert.equal(res.status,status,op+" returned "+res.status);
  return Buffer.from(await res.arrayBuffer());
}
for (const op of ["put","read","commit","claim"]) await post(op,404,"test");
await post("create",413,randomBytes(73));
await post("login",413,sealed);
await post("login",401,"","raw_username");
await post("login",401);
assert.deepEqual(await post("create",200,sealed),sealed);
await post("create",409,randomBytes(72));
assert.deepEqual(await post("login",200),sealed);
for(let i=0;i<6;i++) await post("login",401,"",name,hex());
await post("login",429);
const second=hex(), key=hex(), secondSealed=randomBytes(72);
assert.deepEqual(await post("create",200,secondSealed,second,key),secondSealed);
await post("login",401,"",second,proof);
assert.deepEqual(await post("login",200,"",second,key),secondSealed);
console.log("Identity, size, unique registration, authentication, cache, throttling and rejected storage routes passed");
