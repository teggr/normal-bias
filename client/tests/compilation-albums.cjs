/* Server-defined compilation albums exercised through the actual generated Java client. */
const assert = require('node:assert/strict');
const {spawn, spawnSync} = require('node:child_process');
const fs = require('node:fs'), os = require('node:os'), path = require('node:path'), net = require('node:net');
const {chromium} = require('playwright-core');
const root = path.resolve(__dirname, '../..');
const out = path.join(root, 'client/target/recordings/compilation-albums');
const work = fs.mkdtempSync(path.join(os.tmpdir(), 'nb-compilation-'));
const album = 'Addicted To Bass 2012';
let server, browser;
const delay = ms => new Promise(r => setTimeout(r, ms));
async function until(check, label) { for (let i=0; i<200; i++) { if (await check()) return; await delay(100); } throw Error('Timeout: '+label); }
async function click(page, name) {
 const button = page.getByRole('button', {name, exact:true}).first(); await button.waitFor();
 const box = await button.boundingBox(); assert.ok(box, name);
 await page.mouse.click(box.x+box.width/2, box.y+box.height/2); await delay(550);
}
function command(program, args) { const r = spawnSync(program, args, {encoding:'utf8'}); assert.equal(r.status, 0, r.stderr); }
(async () => {
 fs.mkdirSync(out, {recursive:true});
 const port = await new Promise(r => { const s=net.createServer(); s.listen(0,'127.0.0.1',()=>{const p=s.address().port;s.close(()=>r(p));}); });
 const origin = 'http://127.0.0.1:'+port;
 const log = fs.openSync(path.join(out, 'api.log'), 'w');
 server = spawn('java', ['-jar', path.join(root,'api/target/normal-bias-api-0.1.3.jar'), '--server.address=127.0.0.1', '--server.port='+port,
  '--normalbias.auth.mode=demo', '--normalbias.artwork.background-enabled=false', '--normalbias.data-dir='+path.join(work,'data'),
  '--spring.web.resources.static-locations=file:'+path.join(root,'client/target/web/')], {stdio:['ignore',log,log]});
 await until(async()=>{try{return (await fetch(origin+'/api/tracks')).ok;}catch{return false;}}, 'service');
 command('ffmpeg', ['-v','error','-f','lavfi','-i','anullsrc=r=44100:cl=mono','-t','1','-c:a','libmp3lame',path.join(work,'base.mp3')]);
 for (let i=0; i<31; i++) {
  const file=path.join(work,i+'.mp3');
  command('ffmpeg',['-v','error','-i',path.join(work,'base.mp3'),'-c','copy','-metadata','title=Compilation song '+String(i).padStart(2,'0'),
   '-metadata','artist=Performer '+String(i).padStart(2,'0'),'-metadata','album='+album,file]);
  assert.equal((await fetch(origin+'/api/tracks?filename='+i+'.mp3',{method:'POST',headers:{'Content-Type':'audio/mpeg'},body:fs.readFileSync(file)})).status,201);
 }
 const groups=await (await fetch(origin+'/api/library/albums')).json();
 assert.equal(groups.total,1); assert.equal(groups.items[0].trackCount,31);
 browser=await chromium.launch({executablePath:process.env.CHROMIUM_PATH||'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',headless:true});
 const context=await browser.newContext({viewport:{width:390,height:844},serviceWorkers:'block'});
 const page=await context.newPage(); const errors=[]; page.on('pageerror',e=>errors.push(String(e)));
 await page.goto(origin); await page.getByRole('button',{name:'Albums',exact:true}).waitFor();
 const stop=await require('./capture-silent.cjs').start(page,out);
 await click(page,'Albums');
 await page.getByRole('button',{name:'Open '+album,exact:true}).waitFor();
 assert.equal(await page.getByRole('button',{name:'Open '+album,exact:true}).count(),1);
 await page.getByText('Various artists · 31 songs',{exact:true}).first().waitFor();
 await page.screenshot({path:path.join(out,'collected-album.png')}); await delay(1800);
 await click(page,'Open '+album);
 await page.getByText('31 songs',{exact:true}).first().waitFor();
 for(const title of ['Compilation song 00','Compilation song 01']) await page.getByRole('button',{name:'Play '+title,exact:true}).waitFor();
 await page.screenshot({path:path.join(out,'complete-album.png')}); await delay(1800);
 await click(page,'Back to Albums'); await click(page,'Artists'); await click(page,'Open Performer 00');
 await page.getByRole('button',{name:'Open '+album,exact:true}).waitFor();
 await page.getByText('Various artists · 31 songs',{exact:true}).first().waitFor();
 await delay(1200); await click(page,'Open '+album); await page.getByText('31 songs',{exact:true}).first().waitFor();
 await click(page,'Queue album'); await page.getByText('Album queued: 31 tracks added.',{exact:true}).first().waitFor();
 await page.screenshot({path:path.join(out,'queued-complete-album.png')}); await delay(1500);
 await click(page,'Now Playing'); await click(page,'Library');
 await page.getByText('31 songs',{exact:true}).first().waitFor();
 await page.getByRole('button',{name:'Play Compilation song 01',exact:true}).waitFor();
 await click(page,'Back to Performer 00'); await page.getByRole('button',{name:'Queue artist',exact:true}).waitFor();
 await click(page,'Back to Artists'); await click(page,'All songs');
 await click(page,'Open album for Compilation song 00'); await page.getByText('31 songs',{exact:true}).first().waitFor();
 await delay(1600); await stop();
 assert.deepEqual(errors,[]);
 fs.writeFileSync(path.join(out,'result.json'),JSON.stringify({result:'PASS',tracks:31,albums:1,checks:['server membership','single album row','complete contents','artist navigation','31-track queue across pages','player-to-library restoration','back navigation','song album shortcut'],recording:'silent browsing; no playback'},null,2));
 console.log('PASS: server-defined compilation album, navigation and complete paginated queue; '+out);
})().catch(e=>{console.error(e);process.exitCode=1;}).finally(async()=>{
 if(browser) await browser.close();
 if(server) { server.kill('SIGTERM'); await new Promise(r=>server.once('exit',r)); }
 fs.rmSync(work,{recursive:true,force:true});
});
