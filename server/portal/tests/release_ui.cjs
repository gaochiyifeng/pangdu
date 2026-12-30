// Dedicated browser profile, no server or external requests. TestClient provides
// the real application and HTML assets over a local stdio pipe.
const assert = require('node:assert/strict');
const {spawn} = require('node:child_process');
const {createInterface} = require('node:readline');
const {createHash} = require('node:crypto');
const {readFile} = require('node:fs/promises');
const {join} = require('node:path');
const {chromium} = require('playwright');
const fixture = spawn(process.env.PORTAL_PYTHON || 'python', ['-B',join(__dirname,'release_browser_fixture.py')],
  {stdio:['pipe','pipe','inherit'], windowsHide:true});
const records = createInterface({input:fixture.stdout})[Symbol.asyncIterator]();
async function receive(){
  const line = await records.next();
  if(line.done) throw Error('Fixture not available');
  return JSON.parse(line.value);
}
let serial = Promise.resolve();
function exchange(job){
  serial = serial.then(async()=>{
    fixture.stdin.write(JSON.stringify(job)+'\n');
    return receive();
  });
  return serial;
}
const click = (page,selector)=>page.locator(selector).click();
const seen = (page,text)=>page.getByText(text,{exact:false}).first().waitFor();
const action = key=>'[data-release-action="'+key+'"]';
let stage='startup', count=0;
function pass(text){ console.log('PASS',++count,text); stage=text; }

async function run(){
  const info = await receive();
  const errors=[];
  const browser = await chromium.launch({
    headless:true,executablePath:process.env.PORTAL_CHROME || undefined,
    args:['--disable-background-networking','--no-proxy-server','--host-resolver-rules=MAP * ~NOTFOUND']
  });
  console.log('Browser',browser.version());
  try {
    async function isolated(width){
      const context=await browser.newContext({viewport:{width,height:900},locale:'zh-CN',serviceWorkers:'block'});
      await context.route('**/*', async route=>{
        try{
          const req=route.request(), url=new URL(req.url());
          if(url.origin!==info.origin){errors.push('external URL blocked');return route.abort();}
          const headers=Object.fromEntries(Object.entries(req.headers()).filter(([k])=>
            ['accept','authorization','content-type','origin','range','user-agent'].includes(k)));
          const result=await exchange({method:req.method(),path:url.pathname+url.search,
            headers,body:req.postDataBuffer()?.toString('base64')||''});
          await route.fulfill({status:result.status,headers:result.headers,body:Buffer.from(result.body,'base64')});
        }catch{errors.push('route failure');await route.abort().catch(()=>{});}
      });
      const page=await context.newPage();
      page.setDefaultTimeout(6000);
      page.on('pageerror',()=>errors.push('script failure'));
      return page;
    }
    const maker=await isolated(1440), checker=await isolated(390), guest=await isolated(360);
    async function fits(page){
      const overflow=await page.evaluate(()=>document.documentElement.scrollWidth-window.innerWidth);
      assert.ok(overflow<=1,'horizontal overflow '+overflow);
    }
    async function login(page,i){
      await page.goto(info.origin+'/admin.html#releases');
      await page.fill('#loginEmail',info.accounts[i].email);
      await page.fill('#loginPassword',info.accounts[i].password);
      await page.fill('#loginTotp',await exchange({code:i}));
      await click(page,'#adminLoginForm button[type=submit]');
      await page.locator('#releaseForm').waitFor();
      await fits(page);
    }
    async function refresh(page){
      const done=page.waitForResponse(r=>r.url().endsWith('/admin/releases')&&r.request().method()==='GET');
      await click(page,'#refreshView');
      assert.equal((await done).status(),200);
      await page.locator('#releaseForm').waitFor();
      await fits(page);
    }
    async function confirm(page,i,expected){
      await page.locator('#confirmation[open]').waitFor();
      if(await page.isVisible('#stepCode')) await page.fill('#stepCode',await exchange({code:i}));
      const done=page.waitForResponse(r=>r.url().includes('/admin/releases')&&r.request().method()!=='GET');
      await click(page,'#confirmAction');
      assert.equal((await done).status(),expected);
      if(expected===200){
        await page.locator('#confirmation').waitFor({state:'hidden'});
        await page.locator('#releaseForm').waitFor();
      }else if(expected===409){
        await page.locator('#confirmation').waitFor({state:'hidden'});
        await seen(page,'操作未生效，已重新查询发布状态');
        assert.equal(await page.locator(action('approve')).count(),0);
        await page.locator(action('request')).waitFor();
      }else{
        await page.locator('#codeError:not(:empty)').waitFor();
        await click(page,'#cancelAction');
      }
    }
    async function change(page,i,kind,expected=200){
      stage=kind;
      await click(page,action(kind));
      await confirm(page,i,expected);
    }
    async function userPage(available,paused=false){
      stage='download page';
      await guest.goto(info.origin+'/download.html');
      const root=guest.locator('[data-release-panel="page"][aria-busy="false"]');
      await root.waitFor();
      const link=root.locator('[data-release="link"]');
      assert.equal(await link.isVisible(),available);
      assert.equal(Boolean(await link.getAttribute('href')),available);
      await fits(guest);
      if(paused) await seen(guest,'已暂停下载');
      if(available) {
        const [download]=await Promise.all([guest.waitForEvent('download'),link.click()]);
        const digest=createHash('sha256').update(await readFile(await download.path())).digest('hex');
        assert.equal(digest,info.digest);
        await download.delete();
      }
    }
    await login(maker,0);await login(checker,1);
    pass('two independent named operators on desktop and mobile');
    await userPage(false);pass('no unapproved download');
    await maker.fill('#relVersion',info.version);await maker.fill('#relSha',info.digest);
    await click(maker,'#releaseForm button[type=submit]');await confirm(maker,0,200);
    await seen(maker,'版本和校验值一致');await userPage(false);pass('registration alone cannot publish');
    await change(maker,0,'request');await seen(maker,'等待另一位管理员复核');
    assert.equal(await maker.locator(action('approve')).count(),0);
    await userPage(false);pass('requester cannot approve their own release');
    await refresh(checker);await change(checker,1,'approve');
    await userPage(true);pass('reviewer approves and guest downloads matching bytes');
    await change(checker,1,'pause');
    await userPage(false,true);pass('one operator pauses availability');
    await refresh(maker);await change(maker,0,'request');
    await userPage(false,true);pass('resume awaits separate approval');
    await refresh(checker);await change(maker,0,'cancel');
    await change(checker,1,'approve',409);await userPage(false,true);pass('stale approval rejected after withdrawal');
    pass('review page reloads current state and removes stale action');
    await change(maker,0,'request');await refresh(checker);await change(checker,1,'approve');
    await userPage(true);pass('resumed user download matches the signed fixture');
    await click(maker,'[data-view=audit]');await seen(maker,'复核并恢复下载');
    await seen(maker,'取消复核申请');await seen(maker,'暂停正式版下载');pass('audit entries visible');
    await click(maker,'[data-view=feedback]');await seen(maker,'这是一条用于浏览器演练的合成反馈');
    pass('synthetic feedback available');
    stage='support login';
    await guest.goto(info.origin+'/admin.html#feedback');
    await guest.fill('#loginEmail',info.accounts[2].email);
    await guest.fill('#loginPassword',info.accounts[2].password);
    await guest.fill('#loginTotp',await exchange({code:2}));
    const supportLogin=guest.waitForResponse(response=>response.url().endsWith('/auth/login'));
    const supportAccess=guest.waitForResponse(response=>response.url().endsWith('/admin/access'));
    await click(guest,'#adminLoginForm button[type=submit]');
    console.log('Support auth responses',(await supportLogin).status(),(await supportAccess).status());
    await guest.waitForFunction(()=>document.querySelector('#operatorSub')?.textContent.includes('只读客服')||Boolean(document.querySelector('#loginError')?.textContent.trim()));
    console.log('Support login state',await guest.locator('#operatorSub').innerText().catch(()=>''),await guest.locator('#loginError').innerText().catch(()=>''));
    await guest.locator('[data-view=feedback][aria-current=page]').waitFor();
    console.log('Support nav state',await guest.locator('[data-view=users]').evaluate(node=>({hidden:node.hidden,display:getComputedStyle(node).display,role:document.querySelector('#operatorSub')?.textContent})));
    assert.equal(await guest.locator('[data-view=users]').isVisible(),false,'support hides user management');
    assert.equal(await guest.locator('[data-view=stats]').isVisible(),false,'support hides statistics');
    stage='support feedback detail';
    await guest.locator('tr[data-record]').first().click();
    await guest.locator('#drawer[open]').waitFor();
    assert.equal(await guest.locator('#ticketForm').count(),0,'support has no feedback edit form');
    await seen(guest,'只读客服权限');
    assert.equal(await guest.getByText('客服不可见内部备注。',{exact:false}).count(),0,'support response omits internal memo');
    stage='support route guard';
    await guest.evaluate(()=>{location.hash='#users';});
    await guest.waitForFunction(()=>location.hash==='#feedback');
    pass('support role hides management views and presents feedback read-only');
    assert.deepEqual(errors,[]);pass('no page errors or non-fixture destinations');
  } finally {await browser.close();}
}
run().catch(e=>{
  // Omit Playwright input values and network details from output.
  console.error('Failed near',stage,e.name,String(e.message).split('\n')[0].slice(0,110),e.stack?.split('\n')[1]?.trim()||'');
  process.exitCode=1;
}).finally(()=>fixture.stdin.end('{"finish":true}\n'));
