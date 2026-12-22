// Local Wrangler only. Use synthetic credentials and ciphertext.
import { randomBytes, createHash } from "node:crypto";
import assert from "node:assert/strict";
const hex=()=>randomBytes(32).toString("hex");
const handle=hex(), login=hex(), writer=hex(), endpoint=hex();
const verify=createHash("sha256").update(writer).digest("hex");
const identity=randomBytes(72), profile=randomBytes(2048);
async function call(op,proof,status,body="",extra={}){
  const headers={"X-Account":handle,...extra};
  if(proof)headers.Authorization="Bearer "+proof;
  const result=await fetch("http://127.0.0.1:8879/v1/"+op,{method:"POST",headers,body});
  assert.equal(result.status,status,op+" returned "+result.status);
  assert.match(result.headers.get("cache-control"),/no-store/);
  return Buffer.from(await result.arrayBuffer());
}
await call("create",login,200,identity);
await call("profile",login,200,"",{"X-Writer":verify});
await call("find",null,404);
await call("save",hex(),401,profile,{"X-Revision":1});
await call("save",writer,413,randomBytes(40961),{"X-Revision":1});
await call("save",writer,200,profile,{"X-Endpoint":endpoint,"X-Revision":1});
assert.equal(String(await call("find",null,200)),endpoint);
assert.deepEqual(await call("profile",login,200,"",{"X-Writer":verify}),profile);
await call("login",writer,401);
await call("save",writer,200,profile,{"X-Revision":2});
await call("save",writer,409,profile,{"X-Endpoint":endpoint,"X-Revision":1});
await call("find",null,404);
assert.deepEqual(await call("login",login,200),identity);
console.log("Profile recovery, writer isolation, stale updates and opt-in lookup passed");
