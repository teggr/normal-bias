/* Checks release-brand integration against a disposable loopback API and actual generated client. */
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const os = require('node:os');
const net = require('node:net');
const crypto = require('node:crypto');
const {spawn} = require('node:child_process');
const {chromium} = require('playwright-core');
const repo=path.resolve(__dirname,'../..');
const out=path.join(repo,'client/target/recordings/branding');
const work=fs.mkdtempSync(path.join(os.tmpdir(),'normal-bias-branding-'));
const delay=ms=>new Promise(r=>setTimeout(r,ms));
let server,browser,log;
(async()=>{
 fs.mkdirSync(out,{recursive:true});
 const port=await new Promise(resolve=>{const s=net.createServer();s.listen(0,'127.0.0.1',()=>{const p=s.address().port;s.close(()=>resolve(p));});});
 const origin='http://127.0.0.1:'+port;
 log=fs.openSync(path.join(work,'api.log'),'w');
 server=spawn('java',['-jar',path.join(repo,'api/target/normal-bias-api-0.1.1-SNAPSHOT.jar'),
  '--server.port='+port,'--normalbias.auth.mode=demo','--normalbias.artwork.background-enabled=false',
  '--normalbias.data-dir='+path.join(work,'data'),
  '--spring.web.resources.static-locations=file:'+path.join(repo,'client/target/web/')],{stdio:['ignore',log,log]});
 for(let i=0;i<150;i++){try{if((await fetch(origin+'/api/tracks')).ok)break;}catch{}if(i===149)throw Error('API startup timeout');await delay(200);}
 browser=await chromium.launch({executablePath:process.env.CHROMIUM_PATH||'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',headless:true});
 const context=await browser.newContext({viewport:{width:1120,height:800},serviceWorkers:'allow',recordVideo:{dir:out,size:{width:1120,height:800}}});
 // Give the real loading shell a readable moment in the silent recording.
 await context.route('**/translated_app.js',async route=>{await delay(4500);await route.continue();});
 const page=await context.newPage();const errors=[];page.on('pageerror',e=>errors.push(String(e)));
 await page.goto(origin,{waitUntil:'domcontentloaded'});
 const splash=page.locator('#cn1-splash');await splash.waitFor({state:'visible'});
 assert.equal(await page.locator('title').textContent(),'Normal Bias');
 assert.equal(await page.locator('link[rel="icon"]').count(),2);
 assert.equal(await page.locator('link[rel="apple-touch-icon"]').getAttribute('href'),'icons/apple-touch-icon.png');
 assert.equal(await page.locator('meta[name="theme-color"]').getAttribute('content'),'#202124');
 assert.equal(await page.evaluate(()=>getComputedStyle(document.documentElement).getPropertyValue('--cn1-splash-background').trim()),'#202124');
 await page.screenshot({path:path.join(out,'splash.png')});
 await page.getByText('Your library is empty. Upload some MP3s to begin.',{exact:true}).first().waitFor({timeout:60000});
 await splash.waitFor({state:'hidden'});
 const manifest=await (await fetch(origin+'/manifest.json')).json();
 assert.equal(manifest.name,'Normal Bias');assert.equal(manifest.icons.length,4);
 assert.deepEqual(new Set(manifest.icons.map(i=>i.purpose)),new Set(['any','maskable']));
 for(const icon of manifest.icons){
  const response=await fetch(origin+'/'+icon.src);assert.equal(response.status,200);
  const bytes=Buffer.from(await response.arrayBuffer());assert.equal(bytes.readUInt32BE(16),parseInt(icon.sizes));assert.equal(bytes.readUInt32BE(20),parseInt(icon.sizes));
 }
 const favicon=await fetch(origin+'/favicon.ico');assert.equal(favicon.status,200);
 const ico=Buffer.from(await favicon.arrayBuffer());assert.equal(ico.readUInt16LE(2),1);assert.equal(ico.readUInt16LE(4),3);
 const worker=await(await fetch(origin+'/sw.js')).text();const meta=JSON.parse(worker.match(/self\.cn1Pwa = (\{.*?\});/s)[1]);
 const digest=crypto.createHash('sha256');for(const asset of meta.assets){digest.update(asset);digest.update(fs.readFileSync(path.join(repo,'client/target/web',asset)));}
 assert.equal(meta.version,digest.digest('hex'));
 for(const asset of ['favicon.ico','icons/favicon-32.png',...manifest.icons.map(i=>i.src)])assert.ok(meta.assets.includes(asset));
 await page.evaluate(()=>navigator.serviceWorker.ready);
 await page.waitForFunction(async()=>{for(const key of await caches.keys()){const cache=await caches.open(key);if(await cache.match(new URL('icons/icon-512.png',location.href).href))return true;}return false;},null,{timeout:30000});
 await page.reload({waitUntil:'domcontentloaded'});
 await page.getByText('Your library is empty. Upload some MP3s to begin.',{exact:true}).first().waitFor({timeout:30000});
 assert.equal(errors.length,0,errors.join('\n'));
 await page.screenshot({path:path.join(out,'library.png')});
 await delay(4000);
 const video=page.video();await context.close();await video.saveAs(path.join(out,'branding.webm'));await video.delete();
 console.log('PASS: actual branded splash, client startup/reload, favicon/Apple links, 4 manifest images, 3-frame ICO, complete cache hash, icon cached by real service worker, no browser errors.');
 console.log('Silent recording: '+path.join(out,'branding.webm'));
})().catch(e=>{console.error(e);process.exitCode=1;}).finally(async()=>{
 if(browser)await browser.close();
 if(server&&server.exitCode===null){server.kill('SIGTERM');await new Promise(r=>server.once('exit',r));}
 if(log!==undefined)fs.closeSync(log);
 fs.rmSync(work,{recursive:true,force:true});
});
