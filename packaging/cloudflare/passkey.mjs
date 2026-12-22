import {generateRegistrationOptions, generateAuthenticationOptions,
  verifyRegistrationResponse, verifyAuthenticationResponse} from "@simplewebauthn/server";
import page from "./passkey.html";

const headers={"Cache-Control":"no-store","Referrer-Policy":"no-referrer","X-Content-Type-Options":"nosniff"};
export function passkeyPage() {
  const nonce=crypto.randomUUID();
  return new Response(page.replaceAll("__NONCE__",nonce),{headers:{...headers,
    "Content-Type":"text/html; charset=utf-8",
    "Content-Security-Policy":`default-src 'none'; script-src 'nonce-${nonce}'; style-src 'nonce-${nonce}'; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'`}});
}
const json=(body,status=200)=>Response.json(body,{status,headers});
const denied=()=>json({error:"Verification expired or unavailable. Start again in Syzweft."},403);
const token=()=>crypto.randomUUID().replaceAll("-","");
const hash=async s=>Array.from(new Uint8Array(await crypto.subtle.digest("SHA-256",new TextEncoder().encode(s))),b=>b.toString(16).padStart(2,"0")).join("");

export function initPasskeys(sql) {
  sql.exec("CREATE TABLE IF NOT EXISTS passkeys(handle TEXT PRIMARY KEY,credential TEXT NOT NULL)");
  sql.exec("CREATE TABLE IF NOT EXISTS ceremonies(ticket TEXT PRIMARY KEY,handle TEXT NOT NULL,data TEXT NOT NULL,expires INTEGER NOT NULL)");
  sql.exec("CREATE INDEX IF NOT EXISTS ceremony_expiry ON ceremonies(expires)");
}
export function credential(sql,id) {
  const row=sql.exec("SELECT credential FROM passkeys WHERE handle=?",id).toArray()[0];
  return row ? JSON.parse(row.credential) : null;
}
function save(sql,id,key,data) {
  sql.exec("INSERT INTO ceremonies VALUES(?,?,?,?)",key,id,JSON.stringify(data),Date.now()+180000);
}
export function take(sql,id,key) {
  const row=sql.exec("DELETE FROM ceremonies WHERE ticket=? AND handle=? AND expires>? RETURNING data",key,id,Date.now()).toArray()[0];
  return row && JSON.parse(row.data);
}
export async function proof(req) {
  const code=req.headers.get("X-Passkey") || "";
  return /^[a-f0-9]{32}$/.test(code) ? "code-"+await hash(code) : "";
}
export async function passkeyRequest(req,store) {
  const {sql}=store, url=new URL(req.url), id=req.headers.get("X-Account");
  if(req.headers.get("Origin")!==url.origin || req.headers.get("Content-Type")!=="application/json")return denied();
  const body=await req.json();
  const rpID=url.hostname;
  await store.scheduleCleanup();
  let key=credential(sql,id);
  if(url.pathname==="/v1/passkey/start"){
    const signup=body.mode==="create", enroll=body.mode==="enroll";
    if(!["create","enroll","login"].includes(body.mode))return denied();
    if(signup && sql.exec("SELECT 1 FROM identities WHERE handle=?",id).toArray().length)
      return json({error:"Username unavailable. Choose another or log in."},409);
    if(enroll && key)return json({error:"A passkey is already registered."},409);
    const options=signup || enroll
      ? await generateRegistrationOptions({rpID,rpName:"Syzweft",userName:"Syzweft",userID:crypto.getRandomValues(new Uint8Array(32)),
        authenticatorSelection:{residentKey:"required",userVerification:"required"},attestationType:"none",supportedAlgorithmIDs:[-7,-257]})
      : await generateAuthenticationOptions({rpID,userVerification:"required"});
    const ticket=token();
    save(sql,id,ticket,{mode:body.mode,challenge:options.challenge,origin:url.origin});
    return json({ticket,options});
  }
  if(!/^[a-f0-9]{32}$/.test(body.ticket))return denied();
  const session=take(sql,id,body.ticket);
  if(!session || session.origin!==url.origin)return denied();
  const expected={response:body.response,expectedOrigin:url.origin,expectedRPID:rpID,
    expectedChallenge:session.challenge,requireUserVerification:true};
  if(session.mode!=="login" && !session.pending) {
    if(key)return denied();
    const result=await verifyRegistrationResponse(expected);
    if(!result.verified)return denied();
    const c=result.registrationInfo.credential;
    const pending={id:c.id,publicKey:Array.from(c.publicKey),counter:c.counter};
    // Also require a signed assertion from the newly created credential.
    const options=await generateAuthenticationOptions({rpID,userVerification:"required",allowCredentials:[{id:c.id}]});
    const ticket=token();
    save(sql,id,ticket,{mode:session.mode,pending,challenge:options.challenge,origin:url.origin});
    return json({ticket,options});
  }
  key=session.pending || key;
  if(!key || key.id!==body.response?.id)return denied();
  const result=await verifyAuthenticationResponse({...expected,credential:{...key,publicKey:new Uint8Array(key.publicKey)}});
  if(!result.verified)return denied();
  key.counter=result.authenticationInfo.newCounter;
  if(session.mode==="login") {
    const current=credential(sql,id);
    if(!current || current.id!==key.id || (current.counter && current.counter>=key.counter))return denied();
    sql.exec("UPDATE passkeys SET credential=? WHERE handle=?",JSON.stringify(key),id);
  }
  const code=token();
  save(sql,id,"code-"+await hash(code),{mode:session.mode,key});
  return json({code});
}
