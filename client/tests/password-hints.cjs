// Actual rendered-pixel regression: a canvas hint must not remain under a secure editor.
const {chromium}=require('playwright-core');
const fs=require('node:fs'),path=require('node:path'),crypto=require('node:crypto'),assert=require('node:assert/strict');
const {PNG}=require(path.join(path.dirname(require.resolve('playwright-core/package.json')),'lib/utilsBundle.js'));
const root=path.resolve(__dirname,'../..'),dir=path.join(root,'client/target/login-keyboard-fixture');
const fixture=JSON.parse(fs.readFileSync(path.join(dir,'fixture.json')));
const out=path.join(root,'client/target/recordings/password-hints');fs.mkdirSync(out,{recursive:true});
const wait=ms=>new Promise(r=>setTimeout(r,ms));
(async()=>{
 const cert=new crypto.X509Certificate(fs.readFileSync(path.join(dir,'tls.crt')));
 const pin=crypto.createHash('sha256').update(cert.publicKey.export({type:'spki',format:'der'})).digest('base64');
 const browser=await chromium.launch({executablePath:'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',headless:true,args:['--ignore-certificate-errors-spki-list='+pin]});
 const context=await browser.newContext({viewport:{width:620,height:900},serviceWorkers:'block',recordVideo:{dir:out,size:{width:620,height:900}}});
 const page=await context.newPage();page.setDefaultTimeout(20000);
 async function box(name){return await page.getByRole('textbox',{name,exact:true}).first().boundingBox();}
 async function focus(name){const b=await box(name);assert.ok(b,name);await page.mouse.click(b.x+30,b.y+b.height/2);await page.locator('input:focus,textarea:focus').waitFor();await wait(350);}
 async function amber(name){const b=await box(name);assert.ok(b,name);const png=PNG.sync.read(await page.screenshot({clip:{x:b.x+8,y:b.y+8,width:b.width-16,height:b.height-16}}));let n=0;for(let i=0;i<png.data.length;i+=4){const [r,g,b]=png.data.subarray(i,i+3);if(r>135&&g>100&&r>g&&g>b*1.5&&r-b>60)n++;}return n;}
 async function check(name,blurName){
  assert.ok(await amber(name)>10,name+' empty unfocused hint visible');
  await focus(name);assert.equal(await amber(name),0,name+' empty focused hint hidden');await wait(600);
  await page.keyboard.type('Synthetic-mask-only');await wait(400);
  assert.equal(await amber(name),0,name+' typed hint hidden');
  await page.screenshot({path:path.join(out,name.replaceAll(' ','-')+'-typing.png')});await wait(700);
  await focus(name);await page.keyboard.press('Meta+a');await page.keyboard.press('Backspace');await wait(350);assert.equal(await amber(name),0,name+' cleared active hint hidden');
  await focus(blurName);await wait(350);assert.ok(await amber(name)>10,name+' empty blurred hint restored');
  console.log('PASS '+name+': empty/typing/clear/blur rendered hint lifecycle');
 }
 try{
  await page.goto(fixture.origin);await page.getByText('Service reachable',{exact:true}).first().waitFor({state:'attached'});await wait(600);
  await check('Password','Username');
  await wait(1200);
  const video=page.video();await context.close();await video.saveAs(path.join(out,'password-hints.webm'));await video.delete();
 }catch(e){await page.screenshot({path:path.join(out,'failure.png')});throw e;}finally{await browser.close();}
})().catch(e=>{console.error(e);process.exitCode=1;});
