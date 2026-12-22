// Local Wrangler only. Run in a fresh storage directory without LOCAL_FIXTURES.
const { chromium } = require('playwright');
const assert=require('node:assert/strict');
const {randomBytes,createHash}=require('node:crypto');
const origin='http://localhost:8879', user='qa_'+randomBytes(4).toString('hex');
const account=createHash('sha256').update('syzweft/handle/1/'+origin+'/'+user).digest('hex');
const bearer=randomBytes(32).toString('hex'), sealed=randomBytes(72);
async function check(op,code,status) {
 const response=await fetch(origin+'/v1/'+op,{method:'POST',headers:{'X-Account':account,Authorization:'Bearer '+bearer,'X-Passkey':code},body:op==='create'?sealed:''});
 assert.equal(response.status,status,op);
 if(status===200)assert.deepEqual(Buffer.from(await response.arrayBuffer()),sealed);
}
(async()=>{
 const browser=await chromium.launch({executablePath:process.env.CHROMIUM,args:['--no-sandbox']});
 try{
 const page=await browser.newPage();
 const cdp=await page.context().newCDPSession(page);
 await cdp.send("WebAuthn.enable");
 await cdp.send("WebAuthn.addVirtualAuthenticator",{options:{protocol:"ctap2",transport:"internal",hasResidentKey:true,hasUserVerification:true,isUserVerified:true,automaticPresenceSimulation:true}});
 async function ceremony(mode) {
   await page.goto('about:blank');
   await page.goto(origin+'/passkey#'+mode+'/'+user);
   await page.click('#go',{timeout:5000});
   if(mode!=='login')await page.getByText("Confirm passkey",{exact:true}).click({timeout:6000});
   await page.waitForFunction(()=>document.querySelector('#code').value.length===32,null,{timeout:6000});
   return await page.locator('#code').textContent();
 }
 try{
 let signup;
 if(process.env.TEST_LEGACY){
   await check('create','',200);
   await check('login','',200);
   const writer=randomBytes(32).toString('hex');
   const headers={'X-Account':account,Authorization:'Bearer '+bearer,'X-Writer':createHash('sha256').update(writer).digest('hex')};
   assert.equal((await fetch(origin+'/v1/profile',{method:'POST',headers,body:''})).status,200);
   signup=await ceremony('enroll');
   const enroll=async token=>(await fetch(origin+'/v1/passkey/enroll',{method:'POST',headers:{'X-Account':account,Authorization:'Bearer '+token,'X-Passkey':signup},body:''})).status;
   assert.equal(await enroll(bearer),401);
   assert.equal(await enroll(writer),200);
   assert.equal(await enroll(writer),409);
 } else {
   await check('create','',428);
   signup=await ceremony('create');
   await check('create',signup,200);
 }
 await check('login','',428);
 await check('login',signup,428);
 const code=await ceremony('login');
 await check('login',code,200);
 await check('login',code,428);
 console.log('Verified registration, required assertion, login and replay rejection');
 } catch(e){console.error(await page.locator('#msg').textContent({timeout:1000}).catch(()=>''));throw e;}
 }finally{await browser.close()}
})().catch(e=>{console.error(e.message);process.exitCode=1});
