// High-priority data messages only. Never send chat content or names to FCM.
let access;
const enc = new TextEncoder();
const b64url = bytes => btoa(String.fromCharCode(...bytes)).replaceAll("+","-").replaceAll("/","_").replace(/=+$/,"");
const part = value => b64url(enc.encode(JSON.stringify(value)));
async function token(secret) {
  const now = Math.floor(Date.now()/1000);
  if (access && access.exp > now + 90) return access.value;
  const account = JSON.parse(secret);
  const key = await crypto.subtle.importKey("pkcs8",
    Uint8Array.from(atob(account.private_key.replace(/-----[^-]+-----|\s/g,"")), c=>c.charCodeAt(0)),
    {name:"RSASSA-PKCS1-v1_5",hash:"SHA-256"},false,["sign"]);
  const endpoint = "https://oauth2.googleapis.com/token";
  const claims = part({alg:"RS256",typ:"JWT"})+"."+part({
    iss:account.client_email,scope:"https://www.googleapis.com/auth/firebase.messaging",
    aud:endpoint,iat:now,exp:now+3600
  });
  const signature = await crypto.subtle.sign("RSASSA-PKCS1-v1_5",key,enc.encode(claims));
  const res = await fetch(endpoint,{method:"POST",body:new URLSearchParams({
    grant_type:"urn:ietf:params:oauth:grant-type:jwt-bearer",
    assertion:claims+"."+b64url(new Uint8Array(signature))
  }),signal:AbortSignal.timeout(4500)});
  if(!res.ok) throw Error("Push authentication unavailable");
  const result = await res.json();
  access = {value:result.access_token,exp:now+result.expires_in};
  return access.value;
}

export async function notifyAndroid(secret,device,data) {
  const bearer = await token(secret);
  const android = {priority:"high",ttl:data.packet ? "30s" : "3600s"};
  if(!data.packet) android.collapse_key="inbox-"+data.source.slice(0,16);
  const res = await fetch("https://fcm.googleapis.com/v1/projects/syzweft/messages:send",{
    method:"POST",headers:{"Content-Type":"application/json",Authorization:"Bearer "+bearer},
    body:JSON.stringify({message:{token:device,android,data}}),signal:AbortSignal.timeout(5000)
  });
  if(res.status===401) access=null;
  if(res.status===404 && (await res.json()).error?.details?.some(d=>d.errorCode==="UNREGISTERED"))return "expired";
  return res.ok ? "sent" : "failed";
}
