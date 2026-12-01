const {chromium}=require('playwright-core'),fs=require('node:fs'),crypto=require('node:crypto'),path=require('node:path'),assert=require('node:assert/strict');
const root=path.resolve(__dirname,'../..'),fixtureDir=path.join(root,'client/target/login-keyboard-fixture');
const fixture=JSON.parse(fs.readFileSync(path.join(fixtureDir,'fixture.json')));
const out=path.join(root,'client/target/recordings/login-keyboard');fs.mkdirSync(out,{recursive:true});
const delay=ms=>new Promise(r=>setTimeout(r,ms));
(async()=>{
 const cert=new crypto.X509Certificate(fs.readFileSync(path.join(fixtureDir,'tls.crt'))),pin=crypto.createHash('sha256').update(cert.publicKey.export({type:'spki',format:'der'})).digest('base64');
 const browser=await chromium.launch({executablePath:'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',headless:true,args:['--ignore-certificate-errors-spki-list='+pin]});
 const context=await browser.newContext({viewport:{width:620,height:900},serviceWorkers:'block',recordVideo:{dir:out,size:{width:620,height:900}}});
 const page=await context.newPage();page.setDefaultTimeout(20000);const errors=[];page.on('pageerror',e=>errors.push(String(e)));
 const state=()=>page.evaluate(()=>{const e=document.activeElement;return {tag:e.tagName,type:e.type,label:e.getAttribute('aria-label'),placeholder:e.getAttribute('placeholder')};});
 async function field(name){const b=await page.getByRole('textbox',{name,exact:true}).first().boundingBox();assert.ok(b);await page.mouse.click(b.x+30,b.y+b.height/2);await page.locator('input:focus,textarea:focus').waitFor();await delay(300);}
 try{
 await page.goto(fixture.origin);await page.getByText('Service reachable',{exact:true}).first().waitFor({state:'attached'});
 await field('Username');assert.equal((await state()).type,'text');
 await page.keyboard.type('keyboard-user');await page.keyboard.press('Tab');await delay(500);assert.equal((await state()).type,'password');
 await page.keyboard.type('synthetic-keyboard-only');
 await page.keyboard.press('Shift+Tab');await page.waitForFunction(()=>document.activeElement.type==='text');assert.equal(await page.locator('input:focus').inputValue(),'keyboard-user');
 console.log('PASS Username → Tab → Password → Shift-Tab → Username; editor text preserved');
 await page.keyboard.press('Shift+Tab');await page.waitForFunction(()=>document.activeElement.type==='url');
 await page.keyboard.press('Tab');await page.waitForFunction(()=>document.activeElement.getAttribute('aria-label')==='Username');
 assert.equal(await page.locator('input:focus').inputValue(),'keyboard-user');
 console.log('PASS reverse to Service address and forward after readiness check');
 await page.keyboard.press('Tab');await page.waitForFunction(()=>document.activeElement.type==='password');
 assert.equal(await page.locator('input:focus').inputValue(),'','address editing cleared the old password');
 await page.keyboard.type('synthetic-keyboard-only');await page.keyboard.press('Shift+Tab');await page.waitForFunction(()=>document.activeElement.getAttribute('aria-label')==='Username');
 await page.keyboard.press('Tab');await page.waitForFunction(()=>document.activeElement.type==='password');
 assert.equal(await page.locator('input:focus').inputValue(),'synthetic-keyboard-only');
 console.log('PASS password preserved between credential fields, cleared only by address editing');
 await page.keyboard.press('Tab');await page.waitForFunction(()=>!document.activeElement.matches('input,textarea'));
 console.log('PASS Tab leaves Password for the enabled Sign in action without submitting');
 await page.screenshot({path:path.join(out,'browser-login.png')});
 await field('Username');await page.locator('input:focus').fill(fixture.username);
 await page.keyboard.press('Tab');await page.waitForFunction(()=>document.activeElement.type==='password');
 await page.locator('input:focus').fill(fixture.password);await page.keyboard.press('Tab');
 await page.waitForFunction(()=>!document.activeElement.matches('input,textarea'));
 const signIn=await page.getByRole('button',{name:'Sign in',exact:true}).boundingBox();
 await page.mouse.click(signIn.x+signIn.width/2,signIn.y+signIn.height/2);
 await page.getByRole('button',{name:'Play Morning Circuit',exact:true}).waitFor();
 assert.equal(await page.evaluate(()=>window.normalBiasLoginKeyboard.active),false);
 console.log('PASS actual advertised sign-in succeeds; keyboard interception deactivates outside LoginForm');
 assert.equal(errors.length,0,errors.join('\n'));await delay(1200);
 const v=page.video();await context.close();await v.saveAs(path.join(out,'browser.webm'));await v.delete();
 }catch(error){console.log('failure focus',await state());await page.screenshot({path:path.join(out,'failure.png')});throw error;}finally{await browser.close();}
})().catch(e=>{console.error(e);process.exitCode=1});
