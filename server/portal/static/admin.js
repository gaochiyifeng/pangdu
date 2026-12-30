(() => {
  'use strict';
  const el = id => document.getElementById(id);
  const views = {feedback:'用户反馈', users:'用户管理', stats:'数据总览', beta:'内测下发', releases:'版本登记', announcements:'系统公告', audit:'审计日志', settings:'站点设置'};
  const intros = {
    feedback:['反馈工作台','管理员可处理反馈；只读客服可查看反馈详情，不可修改状态或回复。'],
    users:['管理账号','查看注册资料与登录状态，指定内测员或管理账号访问权限。'],
    stats:['查看使用情况','了解注册人数、待跟进反馈和各版本下载请求。'],
    beta:['定向下发内测版本','管理员登录后可直接上传安装包、审批内测申请并定向发放，支持随时暂停与撤回。'],
    releases:['登记应用版本','记录版本号、渠道、安装包校验值和更新说明。'],
    announcements:['撰写站点公告','保存公告草稿，查看已登记公告和状态。'],
    audit:['追溯管理操作','按时间查看操作记录、执行者和关联对象。'],
    settings:['核对站点设置','查看服务端已保存的配置。']
  };
  const ticketStates = {received:'待处理', in_progress:'跟进中', planned:'已计划', done:'已完成', declined:'已谢绝'};
  const userStates = {active:'正常', disabled:'已停用'};
  const betaPlatforms = {android:'Android', windows:'Windows', macos:'macOS', ios:'iOS', all:'全平台'};
  const betaTargetLabels = {admin_only:'仅管理员自测', specific:'管理员永久默认 + 手动逐个发送'};
  const betaStatusLabels = {draft:'草稿', active:'已上架', paused:'已暂停', revoked:'已撤回'};
  const betaAppStates = {pending:'待管理员审核', approved:'已批准发放', rejected:'已拒绝'};
  const kinds = {bug:'使用问题', feature:'功能建议', other:'其他反馈'};
  const actionLabels = {create_admin:'建立管理员',create_user:'创建用户账号',update_feedback:'处理反馈',delete_feedback:'删除反馈',login:'登录', force_logout:'强制下线', update_user_status:'变更账号状态', update_user_track:'变更内测资格', publish_release:'登记版本', create_beta_release:'上架内测(直链)', upload_beta_release:'上传内测包', update_beta_release:'调整内测状态', delete_beta_release:'删除内测包', create_beta_invite:'生成内测邀请码', revoke_beta_invite:'作废内测邀请码', redeem_beta_invite:'兑换内测码', leave_beta_track:'退出内测组', apply_beta:'提交内测申请', approve_beta_application:'批准并发送内测', reject_beta_application:'拒绝内测申请', send_beta_to_user:'定向发送内测版', revoke_beta_grant:'撤回定向发送', create_announcement:'保存公告', delete_announcement:'删除公告', update_setting:'保存参数'};
  const results = el('results'), drawer = el('drawer'), confirmation = el('confirmation');
  Object.assign(actionLabels,{pause_release:'暂停正式版下载',resume_release:'复核并恢复下载',
    request_release:'提交正式版复核',approve_release:'复核并发布正式版',cancel_release:'取消复核申请',
    pause_canary_release:'暂停灰度更新',request_canary_release:'提交灰度复核',
    approve_canary_release:'复核并开放灰度',cancel_canary_release:'取消灰度复核'});
  let current = 'feedback', page = 1, queryRun = 0, records = [], selected = null;
  let serviceReady = false, session = null, verifiedUntil = 0, pending = null, timer, searchTimer;
  let challengeKey = '', challengeLoader, widgetId;
  const secure = location.protocol === 'https:' && window.isSecureContext;
  const safe = value => String(value ?? '').replace(/[&<>"']/g, c => ({'&':'&amp;', '<':'&lt;', '>':'&gt;', '"':'&quot;', "'":'&#39;'}[c]));
  const icon = (name, size=17) => window.pdIcon(name, size);
  const date = value => { const d = new Date(value); return value && Number.isFinite(+d) ? d.toLocaleString('zh-CN', {hour12:false}) : '未记录'; };
  const info = rows => `<dl class="record-info">${rows.map(([k,v])=>`<dt>${safe(k)}</dt><dd>${safe(v)}</dd>`).join('')}</dl>`;
  const options = (obj, active) => Object.entries(obj).map(([key,name])=>`<option value="${safe(key)}"${active===key?' selected':''}>${safe(name)}</option>`).join('');
  const template = id => el(id).content.cloneNode(true);
  const listView = () => current === 'feedback' || current === 'users';
  function notice(message) { clearTimeout(timer); el('notice').textContent=message; timer=setTimeout(()=>el('notice').textContent='',5000); }
  function table(headings, rows) {
    return `<div class="data-scroll"><table class="results-table${headings.length<=2?' compact-table':''}"><thead><tr>${headings.map(h=>`<th scope="col">${safe(h)}</th>`).join('')}</tr></thead><tbody>${rows.map(row=>`<tr>${row.map(cell=>`<td>${safe(cell)}</td>`).join('')}</tr>`).join('')}</tbody></table></div>`;
  }
  function state(title, detail, action='') {
    el('filterToolbar').hidden=true; el('listFoot').textContent=''; el('summary').textContent='';
    results.innerHTML=`<div class="empty"><strong>${safe(title)}</strong><p>${safe(detail)}</p>${action}</div>`;
  }
  function header() {
    el('envBadgeText').textContent = session ? '已验证' : serviceReady ? '待登录' : '未连接';
    el('envBadge').toggleAttribute('data-ready', Boolean(session)); el('logoutBtn').hidden=!session;
    el('refreshView').hidden=!session || current==='announcements';
    document.body.classList.toggle('signed-in',Boolean(session));
    el('operatorName').textContent=session?.name || '未登录';
    el('operatorSub').textContent=!session?'等待验证':session.role==='support'?'只读客服 · 仅查看反馈':'管理员 · 可管理';
    document.querySelectorAll('.rail-nav a').forEach(a=>{a.hidden=Boolean(session && !session.canManage && a.dataset.view!=='feedback');});
  }
  function endSession() {
    session=null; verifiedUntil=0; records=[]; selected=null; pending=null; queryRun++;
    if(confirmation.open) confirmation.close(); if(drawer.open) drawer.close(); header();
  }
  async function request(path, {method='GET', payload, rawBody, extraHeaders, token=session?.access || '', timeoutMs=10000}={}) {
    if(!secure || (!serviceReady && path!=='/health')) throw new Error('请从 HTTPS 管理服务打开。');
    const headers={Accept:'application/json', ...(extraHeaders || {})};
    if(token) headers.Authorization=`Bearer ${token}`;
    let body;
    if(rawBody!==undefined) {
      headers['Content-Type']='application/octet-stream';
      body=rawBody;
    } else if(payload!==undefined) {
      headers['Content-Type']='application/json';
      body=JSON.stringify(payload);
    }
    let response, data;
    try {
      response=await fetch(`api/v1${path}`, {method,headers,body,cache:'no-store',redirect:'error',credentials:'omit',signal:AbortSignal.timeout(timeoutMs)});
      if(!response.headers.get('content-type')?.includes('application/json')) throw new Error();
      data=await response.json();
    } catch { throw new Error('未收到后台响应，请检查连接后重试。'); }
    if(!response.ok) {
      const err = new Error(data?.error?.message || data?.message || `请求失败（${response.status}）`);
      err.status=response.status; err.code=data?.error?.code || data?.code; throw err;
    }
    if(!data || typeof data!=='object' || Array.isArray(data)) throw new Error('后台响应格式不正确。');
    return data;
  }
  function toBase64Utf8(obj) {
    const bytes = new TextEncoder().encode(JSON.stringify(obj));
    let bin = '';
    for (let i = 0; i < bytes.length; i++) bin += String.fromCharCode(bytes[i]);
    return btoa(bin);
  }
  function requireOk(data) { if(data?.ok!==true) throw new Error('后台未确认操作结果，请刷新核对。'); }
  function arrayField(data, key) { if(!Array.isArray(data[key])) throw new Error('后台列表格式不正确。'); return data[key]; }
  function accessIntro() {
    if (!el('accessPurpose')) return;
    el('accessPurpose').textContent = intros[current][0];
    el('accessSummary').textContent = intros[current][1];
  }
  function showLogin(message='') {
    state('管理员登录',''); results.replaceChildren(template('loginTemplate'));
    accessIntro();
    el('loginError').textContent=message;
    el('accessHint').textContent=secure?'刷新或关闭页面后需要重新登录。':'本地查看仅供预览。请在 HTTPS 管理站点登录。';
    if (!secure) results.querySelectorAll('input,button').forEach(control=>control.disabled=true);
    if(secure && challengeKey) mountChallenge();
  }
  async function mountChallenge() {
    const node=el('challenge'); if(!node) return; node.hidden=false; widgetId=undefined;
    try {
      if(!challengeLoader) challengeLoader=new Promise((resolve,reject)=>{ const script=document.createElement('script'); script.src='https://challenges.cloudflare.com/turnstile/v0/api.js?render=explicit'; script.onload=resolve; script.onerror=()=>{challengeLoader=null;reject(new Error());}; document.head.append(script); });
      await challengeLoader; if(node.isConnected) widgetId=window.turnstile.render(node,{sitekey:challengeKey,size:'flexible'});
    } catch { if(node.isConnected) node.textContent='人机验证暂时无法载入，请刷新后重试。'; }
  }
  async function connect() {
    if(!secure) { header(); showLogin(); return; }
    state('正在连接后台','正在检查管理服务。');
    try {
      requireOk(await request('/health',{token:''})); serviceReady=true;
      const config=await request('/site-config',{token:''}); challengeKey=typeof config.turnstile_site_key==='string'?config.turnstile_site_key:'';
      header(); showLogin();
    } catch(err) { serviceReady=false; header(); state('后台尚未连接',err.message,'<button type="button" id="retryConnect" class="secondary-button">重新连接</button>'); }
  }
  async function login(form) {
    if(!secure || !serviceReady) return;
    const buttons=results.querySelectorAll('button[type="submit"]');
    if (Array.from(buttons).some(button=>button.disabled)) return;
    buttons.forEach(button=>button.disabled=true);
    el('loginError').textContent='正在验证…';
    let candidate;
    try {
      if(form.id==='bearerForm') candidate={access:el('loginBearer').value.trim(), name:'管理令牌', bearer:true};
      else {
        const proof=widgetId===undefined ? '' : window.turnstile.getResponse(widgetId);
        if(challengeKey && !proof) throw new Error('请先完成人机验证。');
        const data=await request('/auth/login',{method:'POST',payload:{email:el('loginEmail').value.trim(),password:el('loginPassword').value,totp:(el('loginTotp')?.value || '').trim(),turnstile:proof},token:''});
        if(data.need_totp) {
          if(el('loginTotpWrap')) el('loginTotpWrap').hidden=false;
          el('loginTotp')?.focus();
          throw new Error('请输入管理员验证器中的动态码。');
        }
        if(typeof data.access!=='string' || !data.access) throw new Error('未收到有效的登录凭证。');
        candidate={access:data.access,refresh:data.refresh,name:data.user?.nickname || data.user?.email || '管理账号',id:data.user?.id};
        if(!['admin','support'].includes(data.user?.role)) throw new Error('当前账号没有管理工作台权限。');
      }
      const accessCheck=await request('/admin/access',{token:candidate.access});
      if(!['admin','support'].includes(accessCheck.role) || typeof accessCheck.canManage!=='boolean' ||
          (accessCheck.role==='admin')!==accessCheck.canManage) throw new Error('未能验证管理工作台权限。');
      candidate.role=accessCheck.role; candidate.canManage=accessCheck.canManage; candidate.totpRequired=Boolean(accessCheck.totpRequired);
      session=candidate; verifiedUntil=0; header();
      if(!session.canManage && current!=='feedback') { location.hash='#feedback'; return; }
      await load();
    } catch(err) {
      if(candidate?.refresh) { try { await request('/auth/logout',{method:'POST',payload:{refresh:candidate.refresh},token:''}); } catch {} }
      if(el('loginError')) el('loginError').textContent=err.message;
      if(widgetId!==undefined && window.turnstile) window.turnstile.reset(widgetId);
    } finally { buttons.forEach(button=>button.disabled=false); }
  }
  function drawList(data) {
    records=arrayField(data,'items');
    if(!Number.isInteger(data.total)||!Number.isInteger(data.pageSize)||data.pageSize<1) throw new Error('后台分页资料不完整。');
    const feedback=current==='feedback', noun=feedback?'条反馈':'个账号';
    el('summary').textContent=`共 ${data.total} ${noun}`; el('filterToolbar').hidden=false;
    if(!records.length) {
      const filtered=el('statusFilter').value || el('searchInput').value;
      results.innerHTML=`<div class="empty">${icon(filtered?'search':feedback?'inbox':'users',32)}<strong>${filtered?'没有匹配的记录':feedback?'暂无用户反馈':'暂无用户记录'}</strong>${filtered?'<button class="secondary-button" type="button" id="clearFilters">清空筛选</button>':''}</div>`;
    }
    else {
      const rows=records.map(r=>{
        const title=feedback?r.message:r.nickname || r.email, subtitle=feedback?`${kinds[r.kind] || '反馈'} · ${r.id}`:r.email;
        const labels=feedback?ticketStates:userStates;
        const roleTag = r.role==='admin'?'管理员（永久内测）':'普通稳定版用户';
        const extra=feedback?r.platform:roleTag;
        const symbol = feedback ? `<span class="type-icon ${safe(r.kind)}">${icon(r.kind==='feature'?'sparkles':r.kind==='bug'?'circle-alert':'inbox')}</span>` : `<span class="user-icon" aria-hidden="true">${safe(Array.from(title || '用')[0].toUpperCase())}</span>`;
        return `<tr data-record="${safe(r.id)}"><td><button type="button" class="row-open" data-record="${safe(r.id)}">${symbol}<span class="row-copy"><strong>${safe(title)}</strong><span class="row-sub">${safe(subtitle)}</span></span></button></td><td class="col-status"><span class="pill ${safe(r.status)}">${safe(labels[r.status] || r.status)}</span></td><td class="col-source">${safe(extra)}</td><td class="col-date time-text">${safe(date(feedback?r.createdAt:r.created_at))}</td></tr>`;
      });
      results.innerHTML=`<table class="results-table"><thead><tr><th>${feedback?'反馈内容':'用户'}</th><th class="col-status">状态</th><th class="col-source">${feedback?'来源':'角色'}</th><th class="col-date">${feedback?'提交时间':'注册时间'}</th></tr></thead><tbody>${rows.join('')}</tbody></table>`;
    }
    pagination(data.total > data.pageSize || page>1, page*data.pageSize < data.total);
  }
  function pagination(show,next) {
    el('listFoot').innerHTML=show?`第 ${page} 页　<button type="button" class="secondary-button" data-page="-1" ${page<=1?'disabled':''}>上一页</button>　<button type="button" class="secondary-button" data-page="1" ${next?'':'disabled'}>下一页</button>`:'';
  }
  function drawSection(data) {
    let body='', extra=''; const noRows = label => `<p class="form-status">${safe(label)}</p>`;
    switch(current) {
      case 'stats': {
        const counts=Object.entries(data.downloads || {});
        if(![data.totalUsers,data.newUsersToday,data.pendingFeedback].every(Number.isInteger) || !data.downloads) throw new Error('后台统计资料不完整。');
        el('summary').textContent='今日新增按 UTC 统计，下载量仅统计官方下载入口的请求。';
        const metrics=[['注册用户',data.totalUsers,'users','users'],['今日新增',data.newUsersToday,'chart-no-axes-column',''],['待跟进反馈',data.pendingFeedback,'inbox','feedback']];
        body='<div class="metrics">'+metrics.map(([name,count,symbol,link])=>{
          const content=`<small>${icon(symbol)}${name}</small><strong>${count.toLocaleString('zh-CN')}</strong>`;
          return link?`<a href="#${link}">${content}</a>`:`<div>${content}</div>`;
        }).join('')+'</div><h2>各版本下载请求</h2>'+(counts.length?table(['版本','请求次数'],counts):noRows('暂无下载入口请求记录。')); break;
      }
      case 'beta': {
        const list = arrayField(data, 'releases');
        const apps = Array.isArray(data.applications) ? data.applications : [];
        const grants = Array.isArray(data.grants) ? data.grants : [];
        const activeReleases = list.filter(r => r.status === 'active');
        const pendingApps = Number(data.pendingApplications ?? apps.filter(a => a.status === 'pending').length);
        el('summary').textContent = `管理员永久默认自动获取全部生效内测版 · 普通用户仅限逐个定向发送 · ${pendingApps} 条待审核申请 · ${activeReleases.length} 个生效内测包`;
        const metrics = [
          ['待审批内测申请', pendingApps, 'inbox', ''],
          ['生效内测包', activeReleases.length, 'sparkles', ''],
          ['已获内测成员（含管理员）', data.testerCount ?? 0, 'users', 'users'],
          ['活跃总用户', data.totalActiveUsers ?? 0, 'chart-no-axes-column', 'users']
        ];
        body = '<div class="metrics">' + metrics.map(([name, count, symbol, link]) => {
          const content = `<small>${icon(symbol)}${name}</small><strong>${Number(count).toLocaleString('zh-CN')}</strong>`;
          return link ? `<a href="#${link}">${content}</a>` : `<div>${content}</div>`;
        }).join('') + '</div>';

        const buildAppRelOptions = platform => {
          const preferred = activeReleases.find(r => r.platform === platform) || activeReleases[0];
          const opts = activeReleases.map(r =>
            `<option value="${safe(r.id)}"${preferred && preferred.id === r.id ? ' selected' : ''}>${safe(betaPlatforms[r.platform] || r.platform)} · ${safe(r.versionName)} (b${safe(r.versionCode)})</option>`
          ).join('');
          return opts + '<option value="">仅标记批准（稍后手动发送）</option>';
        };

        body += '<h2>用户内测申请审批（普通用户只能申请，由你选定版本逐个发送）</h2>';
        if (apps.length) {
          body += '<div class="data-scroll"><table class="results-table"><thead><tr><th>申请人 / 设备与说明</th><th>申请平台</th><th>状态</th><th>管理员审批与发放</th></tr></thead><tbody>' +
            apps.map(a => {
              const pillCls = a.status === 'approved' ? 'done' : a.status === 'pending' ? 'in_progress' : 'declined';
              const actionHtml = a.status === 'pending'
                ? `<div class="beta-actions-cell">
                    <select class="app-rel-select" data-app-rel="${safe(a.id)}">${buildAppRelOptions(a.platform)}</select>
                    <button type="button" class="inline-action" data-app-decision="approve" data-app-id="${safe(a.id)}" data-app-email="${safe(a.email)}">批准并发送</button>
                    <button type="button" class="inline-action" data-app-decision="reject" data-app-id="${safe(a.id)}" data-app-email="${safe(a.email)}">拒绝</button>
                  </div>`
                : `<span class="row-sub">${safe(a.adminNote || (a.status === 'approved' ? '已批准发放' : '已拒绝'))} · ${safe(date(a.reviewedAt))}</span>`;
              return `<tr>
                <td><strong>${safe(a.nickname || a.email)}</strong> <span class="row-sub">${safe(a.email)}</span><div class="row-sub">${safe([a.deviceInfo, a.reason].filter(Boolean).join(' · ') || '未填写设备说明')} · ${safe(date(a.createdAt))}</div></td>
                <td>${safe(betaPlatforms[a.platform] || a.platform)}</td>
                <td><span class="pill ${pillCls}">${safe(betaAppStates[a.status] || a.status)}</span></td>
                <td>${actionHtml}</td>
              </tr>`;
            }).join('') + '</tbody></table></div>';
        } else {
          body += noRows('暂无用户内测申请。普通用户注册登录官网「我的账号」或客户端后，只能提交申请等待你定向发送。');
        }

        body += '<h2>已上架内测版本（管理员永久自动可见）</h2>';
        if (list.length) {
          body += '<div class="data-scroll"><table class="results-table"><thead><tr><th>平台 / 版本</th><th>发放规则</th><th>状态与统计</th><th>操作</th></tr></thead><tbody>' +
            list.map(r => {
              const sizeMb = r.sizeBytes > 0 ? ` · ${(r.sizeBytes / 1048576).toFixed(1)} MB` : '';
              const targetDesc = (betaTargetLabels[r.targetMode] || '管理员永久默认 + 手动逐个发送') + (r.targetMode === 'specific' && r.targetUsers?.length ? `（预设 ${r.targetUsers.length} 人）` : '');
              const statsText = `管理员默认可见 · 已定向发 ${r.stats?.granted ?? 0} 人 · 已查 ${r.stats?.checked ?? 0} · 已下 ${r.stats?.downloaded ?? 0}`;
              const toggleAction = r.status === 'active' ? 'pause' : 'activate';
              const toggleLabel = r.status === 'active' ? '暂停' : '恢复下发';
              return `<tr>
                <td><strong>${safe(betaPlatforms[r.platform] || r.platform)} · ${safe(r.versionName)}</strong> (build ${safe(r.versionCode)}${safe(sizeMb)})<div class="row-sub">SHA256 ${safe((r.sha256 || '').slice(0, 14))}… · ${safe(r.notes || '无说明')}</div></td>
                <td>${safe(targetDesc)}${r.forced ? '<div class="row-sub">醒目提醒</div>' : ''}</td>
                <td><span class="pill ${safe(r.status === 'active' ? 'done' : r.status === 'paused' ? 'in_progress' : 'declined')}">${safe(betaStatusLabels[r.status] || r.status)}</span><div class="row-sub">${safe(statsText)}</div></td>
                <td class="beta-actions-cell">
                  <button type="button" class="inline-action" data-beta-op="${toggleAction}" data-beta-id="${safe(r.id)}" data-beta-label="${safe(r.versionName)}">${toggleLabel}</button>
                  ${r.status !== 'revoked' ? `<button type="button" class="inline-action" data-beta-op="revoke" data-beta-id="${safe(r.id)}" data-beta-label="${safe(r.versionName)}">撤回</button>` : ''}
                  <button type="button" class="inline-action" data-beta-op="delete" data-beta-id="${safe(r.id)}" data-beta-label="${safe(r.versionName)}">删除</button>
                </td>
              </tr>`;
            }).join('') + '</tbody></table></div>';
        } else {
          body += noRows('尚未上架任何内测版本，可在下方直接上传安装包或填写直链。');
        }
        body += '<h2>已定向发送记录（仅这些普通账号可下载对应版本）</h2>';
        if (grants.length) {
          body += '<div class="data-scroll"><table class="results-table"><thead><tr><th>接收账号</th><th>已发版本</th><th>附言 / 时间</th><th>操作</th></tr></thead><tbody>' +
            grants.map(g => `<tr>
              <td><strong>${safe(g.nickname || g.email)}</strong> <span class="row-sub">${safe(g.email)}</span></td>
              <td>${safe(betaPlatforms[g.platform] || g.platform)} · ${safe(g.versionName)} (b${safe(g.versionCode)})</td>
              <td>${safe(g.note || '—')} <div class="row-sub">${safe(date(g.grantedAt))}</div></td>
              <td class="beta-actions-cell">
                <button type="button" class="inline-action" data-revoke-grant-rel="${safe(g.releaseId)}" data-revoke-grant-user="${safe(g.userId)}" data-revoke-grant-email="${safe(g.email)}">撤回权限</button>
              </td>
            </tr>`).join('') + '</tbody></table></div>';
        } else {
          body += noRows('尚未向任何普通用户定向发送过内测包（当前仅管理员本人自动可见）。');
        }
        extra = 'betaTemplate';
        results.innerHTML = `<div class="admin-section">${body}</div>`;
        results.firstElementChild.append(template(extra));
        const sendSel = el('sendReleaseSelect');
        if (sendSel) {
          sendSel.innerHTML = activeReleases.length
            ? activeReleases.map(r => `<option value="${safe(r.id)}">${safe(betaPlatforms[r.platform] || r.platform)} · ${safe(r.versionName)} (build ${safe(r.versionCode)})</option>`).join('')
            : '<option value="">请先在左侧上架至少 1 个内测版本</option>';
        }
        return;
      }
      case 'releases': {
        const list=arrayField(data,'releases');
        const channel=location.pathname.startsWith('/pangdu/')?'旧版兼容渠道':'正式渠道';
        el('summary').textContent=data.published ? channel+' · '+data.published.versionName+' · SHA-256 '+data.published.sha256.slice(0,12)+'…' : channel+'暂无可验证的安装包。登记资料不会发布新版。';
        if (data.control) {
          const c=data.control, app=c.candidate;
          const comparison={match:'版本和校验值一致',missing:'此版本尚未登记',mismatch:'校验值与登记资料不一致',unavailable:'暂时无法校验安装包'};
          if(c.paused) el('summary').textContent='Android 正式版已暂停下载，旧版和 Windows 通道不受影响。';
          body=info([['清单版本',app?app.versionName+' · '+app.versionCode:'无有效清单'],
            ['清单公钥',app?app.keyId+' · 有效至 '+date(app.expiresAt*1000):'未验证'],
            ['文件 SHA-256',app?.sha256 || '未验证'],['清单摘要',c.manifest || '未验证'],
            ['签名更新说明',app?.notes || '未验证'],['对照登记',comparison[c.registration] || '请刷新后核对']]);
          if(app && !data.published && !c.paused) el('summary').textContent='Android 正式版尚未通过双人复核，暂不提供下载。';
          if(c.pending) {
            body+=info([['申请人',c.pending.requester],['申请有效期',date(c.pending.expiresAt*1000)]]);
            body+=noRows(!c.pending.valid?'申请已失效，请取消后重新提交。':c.pending.own?'已提交，等待另一位管理员复核。':'请核对清单、文件和登记资料后再决定。');
          }
          if(c.canManage) {
            const button=(action,title)=>`<button class="secondary-button" type="button" data-release-action="${action}" data-revision="${safe(c.revision)}" data-manifest="${safe(c.manifest)}">${safe(title)}</button>`;
            if(!c.paused) body+=button('pause','暂停正式版下载');
            if(!data.published && c.registration==='match') {
              if(!c.pending) body+=button('request',c.paused?'申请恢复下载':'申请发布');
              else if(c.pending.valid && !c.pending.own) body+=button('approve',c.paused?'复核并恢复下载':'复核并发布');
            } else if(!data.published) body+=noRows('请先核对有效签名清单，并登记与安装包一致的版本和 SHA-256。');
            if(c.pending) body+=button('cancel','取消复核申请');
          } else body+=noRows('请使用具名管理员账号登录主站申请、复核或暂停下载。');
          if(c.canary) {
            const g=c.canary;
            const comparisonText=comparison[g.registration] || '请刷新后核对';
            body+='<h2>Android 小范围灰度</h2>';
            body+=info([['候选清单',g.candidate?g.candidate.versionName+' · '+g.candidate.versionCode:'未配置或无效'],
              ['灰度组数',`${g.bucketCount} / 100（默认 0，全量稳定版）`],['候选 SHA-256',g.candidate?.sha256 || '未验证'],
              ['候选摘要',g.manifest || '未验证'],['登记核对',comparisonText],['灰度状态',g.paused?'已暂停':'已通过复核']]);
            if(g.bucketCount===0) body+=noRows('当前没有开放灰度组；配置为 0 时所有客户端均收到稳定版。');
            if(g.pending) {
              body+=info([['灰度申请人',g.pending.requester],['申请有效期',date(g.pending.expiresAt*1000)]]);
              body+=noRows(!g.pending.valid?'灰度申请已失效，请取消后重新提交。':g.pending.own?'等待另一位管理员复核灰度候选。':'请核对灰度签名清单、文件及登记后复核。');
            }
            if(g.canManage) {
              const canaryButton=(action,title)=>`<button class="secondary-button" type="button" data-release-action="canary-${action}" data-revision="${safe(g.revision)}" data-manifest="${safe(g.manifest)}">${safe(title)}</button>`;
              if(!g.paused) body+=canaryButton('pause','暂停灰度更新');
              if(!g.published && g.registration==='match') {
                if(!g.pending) body+=canaryButton('request',g.paused?'申请开放灰度':'申请灰度复核');
                else if(g.pending.valid && !g.pending.own) body+=canaryButton('approve','复核并开放灰度');
              }
              if(g.pending) body+=canaryButton('cancel','取消灰度申请');
            }
          }
        }
        body+=list.length?table(['版本','渠道','SHA-256','说明','登记时间'],list.map(r=>[r.version,r.channel,r.sha256,r.notes,date(r.published_at)])):noRows('暂无版本登记。'); extra='releaseTemplate'; break;
      }
      case 'announcements': {
        const list=arrayField(data,'announcements'); el('summary').textContent='在后台保存公告草稿，可在此查看已登记的内容与状态。';
        body=list.length?table(['标题','正文','状态','创建时间'],list.map(r=>[r.title,r.body,r.status==='draft'?'草稿':r.status,date(r.created_at)])):noRows('暂无公告记录。'); extra='announcementTemplate'; break;
      }
      case 'audit': {
        const list=arrayField(data,'items'); el('summary').textContent='查看管理操作、执行者与关联对象。';
        body=list.length?table(['时间','操作','执行者','对象','IP'],list.map(r=>[date(r.at),actionLabels[r.action] || r.action,r.actor,r.target,r.ip || '未记录'])):noRows('本页暂无审计记录。'); pagination(page>1 || list.length===50,list.length===50); break;
      }
      case 'settings': {
        if(!data.settings || typeof data.settings!=='object' || Array.isArray(data.settings)) throw new Error('后台参数格式不正确。');
        const entries=Object.entries(data.settings); el('summary').textContent='仅显示已保存的参数，实际启用状态以页面为准。';
        body=entries.length?table(['参数名','已保存的值'],entries):noRows('尚无已保存参数。'); break;
      }
    }
    results.innerHTML=`<div class="admin-section">${body}</div>`; if(extra) results.firstElementChild.append(template(extra));
  }
  async function load() {
    if(!session) return;
    const run=++queryRun, path=current; el('refreshView').hidden=current==='announcements'; el('filterToolbar').hidden=!listView(); el('listFoot').textContent=''; records=[];
    results.innerHTML='<div class="empty" role="status">正在读取…</div>';
    const params=new URLSearchParams();
    if(listView()) { params.set('page',String(page)); if(el('statusFilter').value) params.set('status',el('statusFilter').value); if(el('searchInput').value.trim()) params.set('q',el('searchInput').value.trim()); }
    if(path==='audit') params.set('page',String(page));
    const apiPath = path === 'beta' ? '/admin/beta/releases' : `/admin/${path}`;
    try { const data=await request(`${apiPath}${params.size?'?'+params:''}`); if(run!==queryRun) return; if(listView()) drawList(data); else drawSection(data); }
    catch(err) { if(run!==queryRun) return; if(err.status===401 || err.status===403) { endSession(); showLogin(err.message); } else state('读取失败',err.message,'<button id="retryLoad" type="button" class="secondary-button">重试</button>'); }
  }
  function route() {
    let name=location.hash.slice(1); name=Object.hasOwn(views,name)?name:'feedback';
    if(session && !session.canManage && name!=='feedback') { location.hash='#feedback'; name='feedback'; }
    current=name; page=1;
    if(drawer.open) drawer.close(); if(confirmation.open) confirmation.close(); selected=null; pending=null; clearTimeout(searchTimer);
    el('viewTitle').textContent=views[current]; document.title=`${views[current]} · 胖嘟管理工作台`;
    document.querySelectorAll('.rail-nav a').forEach(a=>a.dataset.view===current?a.setAttribute('aria-current','page'):a.removeAttribute('aria-current'));
    const activeNav=document.querySelector('.rail-nav a[aria-current]');
    if(activeNav && activeNav.parentElement.scrollWidth>activeNav.parentElement.clientWidth) activeNav.scrollIntoView({block:'nearest',inline:'nearest'});
    el('statusFilter').innerHTML='<option value="">全部状态</option>'+options(current==='feedback'?ticketStates:userStates);
    el('searchInput').value=''; el('searchInput').placeholder=current==='users'?'搜索邮箱或昵称':'搜索编号或反馈内容'; el('searchInput').setAttribute('aria-label',el('searchInput').placeholder);
    if(session) load(); else { el('filterToolbar').hidden=true; accessIntro(); }
  }
  function openRecord(id) {
    const row=records.find(r=>r.id===id); if(!row || !session) return; selected=row;
    const detail=el('detail');
    if(current==='feedback') {
      el('drawerSection').textContent='反馈详情';
      if(session.canManage) {
        detail.innerHTML=`<form id="ticketForm" class="detail-form"><div class="detail-body"><h2 id="drawerTitle">${safe(kinds[row.kind] || '其他反馈')}</h2><p class="record-meta">${safe(row.id)}</p>${info([['来源',row.platform],['提交时间',date(row.createdAt)],['联系方式',row.contact || '未填写']])}<h3>反馈原文</h3><p class="message-body">${safe(row.message)}</p><div class="edit-section"><label for="editStatus">处理状态</label><select id="editStatus">${options(ticketStates,row.status)}</select><label for="editReply">公开回复<span class="label-note">提交人可凭回执查看</span></label><textarea id="editReply" maxlength="4000">${safe(row.reply)}</textarea><label for="editMemo">内部备注<span class="label-note">仅管理员可见</span></label><textarea id="editMemo" maxlength="4000">${safe(row.memo)}</textarea></div><p class="form-status" id="detailStatus" role="status"></p></div><footer class="drawer-actions"><button type="button" data-dismiss class="secondary-button">取消</button><button type="submit" class="primary-button">保存处理结果</button></footer></form>`;
      } else {
        detail.innerHTML=`<div class="detail-body"><h2 id="drawerTitle">${safe(kinds[row.kind] || '其他反馈')}</h2><p class="record-meta">${safe(row.id)}</p>${info([['来源',row.platform],['提交时间',date(row.createdAt)],['联系方式',row.contact || '未填写']])}<h3>反馈原文</h3><p class="message-body">${safe(row.message)}</p><h3>公开回复</h3><p class="message-body">${safe(row.reply || '暂未回复。')}</p><p class="form-status">只读客服权限：可查看反馈，不可修改状态、回复或内部备注。</p></div>`;
      }
    } else {
      el('drawerSection').textContent='用户详情';
      const disable=row.status==='active';
      detail.innerHTML=`<div class="detail-body"><h2 id="drawerTitle">${safe(row.nickname || row.email)}</h2><p class="record-meta">${safe(row.id)}</p>${info([['邮箱',row.email],['角色',row.role==='admin'?'管理员':'普通用户'],['更新通道',row.role==='admin'?'管理员（永久默认最新内测版）':'稳定版（内测需在「内测下发」逐个发送）'],['状态',userStates[row.status] || row.status],['注册时间',date(row.created_at)],['最近登录',date(row.last_login_at)]])}<h3>账号操作</h3><div class="user-actions"><button type="button" class="inline-action" data-action="${disable?'disable':'enable'}">${disable?'停用账号':'启用账号'}</button><button type="button" class="inline-action" data-action="logout">强制下线</button></div></div>`;
    }
    if(!drawer.open) drawer.showModal();
  }
  function confirmChange(job) {
    if(!session) return; pending=job;
    el('confirmTitle').textContent=job.title; el('confirmText').textContent=job.text;
    const needCode = Boolean(session.totpRequired) && verifiedUntil <= Date.now();
    el('codeError').textContent=''; el('stepCode').value=''; el('codeArea').hidden=!needCode;
    el('stepCode').required=needCode && !session.bearer; el('stepCode').disabled=!needCode;
    el('codeHint').textContent=session.bearer?'账号令牌请填写验证器动态码。管理密钥可留空，由后台核验。':'输入管理员验证器中的 6 位动态验证码。';
    el('confirmAction').disabled=false; confirmation.showModal();
  }
  async function completeChange(event) {
    event.preventDefault(); const job=pending; if(!job || !session || el('confirmAction').disabled) return;
    el('confirmAction').disabled=true; el('codeError').textContent='';
    try {
      if(session.totpRequired && verifiedUntil<=Date.now()) {
        const data=await request('/admin/step-up',{method:'POST',payload:{totp:el('stepCode').value.trim()}}); requireOk(data);
        verifiedUntil=Number.isInteger(data.validSeconds) && data.validSeconds>0 ? Date.now()+Math.min(900,data.validSeconds)*1000 : 0;
      }
      if(pending!==job) return;
      const reqOpts = job.rawFile
        ? { method: job.method, rawBody: job.rawFile, extraHeaders: { 'X-Beta-Meta': toBase64Utf8(job.meta) }, timeoutMs: 300000 }
        : { method: job.method, payload: job.payload };
      const data=await request(job.path, reqOpts); requireOk(data);
      if(pending!==job) return;
      if(confirmation.open) confirmation.close(); if(drawer.open) drawer.close(); selected=null; pending=null;
      await load(); notice(job.success);
    } catch(err) {
      if (pending!==job) return;
      if(err.status===401) { endSession(); showLogin(err.message); return; }
      if(job.path.includes('/admin/releases') && (err.status===409 || err.status===503)) {
        pending=null;
        if(confirmation.open) confirmation.close();
        await load();
        notice('操作未生效，已重新查询发布状态。请核对后再操作。');
        return;
      }
      if(err.code==='step_up_required') {
        session.totpRequired=true; verifiedUntil=0;
        el('codeArea').hidden=false; el('stepCode').disabled=false; el('stepCode').required=!session.bearer;
      }
      el('codeError').textContent=err.message;
    } finally { el('confirmAction').disabled=false; }
  }
  el('detail').addEventListener('click',event=>{
    if(event.target.closest('[data-dismiss]')) return drawer.close();
    const button=event.target.closest('[data-action]'); if(!button || !selected || !session) return;
    const action=button.dataset.action, row=selected;
    const jobs={disable:['停用账号','停用此账号并撤销现有会话。',{status:'disabled',forceLogout:true}],enable:['启用账号','恢复此账号的登录权限。',{status:'active'}],logout:['强制下线','撤销此账号已有的登录会话。',{forceLogout:true}],beta:['设为内测员','该账号登录后将自动收到下发给内测组的安装包。',{releaseTrack:'beta'}],unbeta:['移出内测组','该账号将切回稳定版通道，不再接收内测组定向包。',{releaseTrack:'stable'}]};
    const [title,text,payload]=jobs[action];
    confirmChange({title:`${title} · ${row.nickname || row.email}`,text,path:`/admin/users/${encodeURIComponent(row.id)}`,method:'PATCH',payload,success:`已完成${title}。`});
  });
  el('detail').addEventListener('submit',async event=>{
    event.preventDefault(); if(event.target.id!=='ticketForm' || !selected || !session?.canManage) return;
    const id=selected.id, button=event.target.querySelector('[type=submit]'); button.disabled=true;
    const payload={status:el('editStatus').value,reply:el('editReply').value.trim(),memo:el('editMemo').value.trim()};
    try {
      const data=await request(`/admin/feedback/${encodeURIComponent(id)}`,{method:'PATCH',payload});
      if(data.id!==id || data.status!==payload.status) throw new Error('后台未确认处理结果。');
      drawer.close(); await load(); notice('处理状态、公开回复和内部备注已保存。');
    } catch(err) { if(err.status===401) {endSession(); showLogin(err.message);} else if(el('detailStatus')) el('detailStatus').textContent=err.message; }
    finally { button.disabled=false; }
  });
  results.addEventListener('submit',async event=>{
    event.preventDefault(); const form=event.target;
    if(['adminLoginForm','bearerForm'].includes(form.id)) return login(form);
    if(!session) return;
    if(form.id==='betaPushForm') {
      const platform = el('betaPlatform').value;
      const targetMode = el('betaAdminOnly')?.checked ? 'admin_only' : 'specific';
      const versionName = el('betaVersionName').value.trim();
      const versionCode = Number(el('betaVersionCode').value);
      const notes = el('betaNotes').value.trim();
      const forced = Boolean(el('betaForced').checked);
      const targetUsers = targetMode === 'specific' ? (el('betaTargetUsers')?.value.trim() || '') : '';
      const sourceType = el('betaSourceType').value;
      if (!versionName || !Number.isInteger(versionCode) || versionCode < 1) { notice('请填写有效的版本号和正整数构建号。'); return; }
      if (sourceType === 'upload') {
        const file = el('betaFile')?.files?.[0];
        if (!file) { notice('请选择要上传的安装包文件。'); return; }
        if (file.size > 200 * 1024 * 1024) { notice('安装包超过 200 MB 上限。'); return; }
        const meta = { platform, versionName, versionCode, notes, targetMode, targetUsers, forced, status: 'active', fileName: file.name };
        return confirmChange({
          title: `上传并下发内测版 · ${betaPlatforms[platform] || platform} ${versionName}`,
          text: `即将上传 ${file.name}（${(file.size / 1048576).toFixed(1)} MB）并下发给「${betaTargetLabels[targetMode] || targetMode}」。`,
          path: '/admin/beta/upload', method: 'POST', rawFile: file, meta,
          success: `内测版 ${versionName} 已上传并下发！`
        });
      } else {
        const downloadUrl = el('betaDownloadUrl').value.trim();
        const sha256 = el('betaSha256').value.trim().toLowerCase();
        const sizeBytes = Number(el('betaSizeBytes').value) || 0;
        if (!downloadUrl.startsWith('https://') || !/^[0-9a-f]{64}$/.test(sha256)) { notice('请填写有效的 HTTPS 下载地址和 64 位 SHA-256。'); return; }
        return confirmChange({
          title: `下发内测版 · ${betaPlatforms[platform] || platform} ${versionName}`,
          text: `将通过直链下发给「${betaTargetLabels[targetMode] || targetMode}」。`,
          path: '/admin/beta/releases', method: 'POST',
          payload: { platform, versionName, versionCode, downloadUrl, sha256, sizeBytes, notes, targetMode, targetUsers, forced, status: 'active' },
          success: `内测版 ${versionName} 已下发！`
        });
      }
    }
    if(form.id==='betaSendForm') {
      const releaseId = el('sendReleaseSelect')?.value || '';
      const user = el('sendTargetUser').value.trim().toLowerCase();
      const note = el('sendNote').value.trim();
      if (!releaseId || !user) { notice('请先选择已上架的内测版本并填写目标用户邮箱或 ID。'); return; }
      return confirmChange({
        title: `定向发送内测版 · ${user}`,
        text: `即将向 ${user} 发放所选内测版本，该用户登录 App 或官网后即可下载校验。`,
        path: '/admin/beta/grants', method: 'POST',
        payload: { releaseId, user, note },
        success: `已向 ${user} 发送内测版本！`
      });
    }
    if(form.id==='betaCreateUserForm') {
      const email = el('newUserEmail').value.trim().toLowerCase();
      const password = el('newUserPwd').value;
      const nickname = el('newUserNick').value.trim();
      if (!email || password.length < 8) { notice('请填写有效邮箱和至少 8 位密码（含字母和数字）。'); return; }
      return confirmChange({
        title: `创建普通账号 · ${email}`,
        text: `将直接开通普通稳定版账号 ${email}（如需内测，请再用上方表单逐个定向发送内测包）。`,
        path: '/admin/users', method: 'POST',
        payload: { email, password, nickname, releaseTrack: 'stable' },
        success: `账号 ${email} 已创建，可直接登录！`
      });
    }
    if(form.id==='betaInviteForm') {
      const code = el('inviteCode').value.trim().toUpperCase();
      const label = el('inviteLabel').value.trim();
      const maxUses = Number(el('inviteMaxUses').value) || 20;
      const expiresDays = Number(el('inviteExpiresDays').value);
      return confirmChange({
        title: '生成内测邀请码',
        text: `将生成可用 ${maxUses} 次的内测邀请码${code ? `（${code}）` : '（随机）'}。`,
        path: '/admin/beta/invites', method: 'POST',
        payload: { code, label, maxUses, expiresDays: Number.isFinite(expiresDays) ? expiresDays : 30 },
        success: '内测邀请码已生成。'
      });
    }
    if(form.id==='releaseForm') {
      const version=el('relVersion').value.trim(),channel=el('relChannel').value.trim();
      if(!version || !channel) { notice('请填写版本号和渠道。'); return; }
      const payload={version,channel,sha256:el('relSha').value.trim().toLowerCase(),notes:el('relNotes').value.trim()};
      confirmChange({title:'确认登记版本',text:`保存 ${version}（${channel}）的版本资料。同版本号的既有记录将被更新。`,path:'/admin/releases',method:'PUT',payload,success:'版本资料已登记。'});
    }
    if(form.id==='annForm') {
      const title=el('annTitle').value.trim(),body=el('annBody').value.trim();
      if(!title || !body) { notice('请填写公告标题和正文。'); return; }
      const button=form.querySelector('button'); button.disabled=true;
      try {
        const data=await request('/admin/announcements',{method:'POST',payload:{title,body,status:'draft'}});
        if(typeof data.id!=='string' || !data.id) throw new Error('未收到草稿编号，请刷新后核对。');
        await load(); notice('公告草稿已保存。');
      } catch(err) { if(err.status===401) {endSession();showLogin(err.message);} else notice(err.message); } finally {button.disabled=false;}
    }
  });
  results.addEventListener('change', event => {
    if (event.target.id === 'betaAdminOnly') {
      const wrap = el('betaTargetsWrap');
      if (wrap) wrap.hidden = Boolean(event.target.checked);
    }
    if (event.target.id === 'betaSourceType') {
      const isUpload = event.target.value === 'upload';
      if (el('betaFileWrap')) el('betaFileWrap').hidden = !isUpload;
      if (el('betaUrlWrap')) el('betaUrlWrap').hidden = isUpload;
    }
  });
  results.addEventListener('click',event=>{
    const revokeGrant = event.target.closest('[data-revoke-grant-rel]');
    if (revokeGrant) {
      const relId = revokeGrant.dataset.revokeGrantRel;
      const uid = revokeGrant.dataset.revokeGrantUser;
      const email = revokeGrant.dataset.revokeGrantEmail || uid;
      return confirmChange({
        title: `撤回定向发放 · ${email}`,
        text: `撤回后 ${email} 将立即无法再看到或下载该内测包（不影响管理员）。`,
        path: `/admin/beta/grants/${encodeURIComponent(relId)}/${encodeURIComponent(uid)}`,
        method: 'DELETE',
        success: `已撤回 ${email} 的内测下载权限。`
      });
    }
    const appDec = event.target.closest('[data-app-decision]');
    if (appDec) {
      const decision = appDec.dataset.appDecision;
      const appId = appDec.dataset.appId;
      const email = appDec.dataset.appEmail || appId;
      const sel = results.querySelector(`[data-app-rel="${CSS.escape(appId)}"]`);
      const releaseId = sel ? sel.value : '';
      const isApprove = decision === 'approve';
      return confirmChange({
        title: isApprove ? `批准并发送内测 · ${email}` : `拒绝内测申请 · ${email}`,
        text: isApprove
          ? `批准 ${email} 的内测申请${releaseId ? '，并立即定向发送所选内测版本' : '（暂不绑定安装包，稍后可手动发送）'}。`
          : `拒绝 ${email} 的内测申请（该用户将继续停留在稳定版通道）。`,
        path: `/admin/beta/applications/${encodeURIComponent(appId)}/review`,
        method: 'POST',
        payload: {
          decision,
          releaseId: isApprove ? releaseId : '',
          grantTesterTrack: false,
          adminNote: isApprove ? (releaseId ? '管理员已批准并向你定向发送专属内测版' : '管理员已批准申请，请等待定向发送内测包') : '暂未通过本次内测名额审核'
        },
        success: isApprove ? `已批准并向 ${email} 发放内测！` : `已拒绝 ${email} 的申请。`
      });
    }
    const copyBtn = event.target.closest('[data-copy-code]');
    if (copyBtn) {
      navigator.clipboard?.writeText(copyBtn.dataset.copyCode).then(() => notice(`已复制邀请码：${copyBtn.dataset.copyCode}`)).catch(() => notice(copyBtn.dataset.copyCode));
      return;
    }
    const revokeInv = event.target.closest('[data-revoke-invite]');
    if (revokeInv) {
      const code = revokeInv.dataset.revokeInvite;
      return confirmChange({
        title: `作废邀请码 · ${code}`, text: '作废后新用户将无法再使用此邀请码加入内测组（已加入的不受影响）。',
        path: `/admin/beta/invites/${encodeURIComponent(code)}`, method: 'DELETE', success: `已作废邀请码 ${code}。`
      });
    }
    const betaBtn = event.target.closest('[data-beta-op]');
    if (betaBtn) {
      const op = betaBtn.dataset.betaOp, id = betaBtn.dataset.betaId, lbl = betaBtn.dataset.betaLabel || id;
      if (op === 'delete') {
        return confirmChange({
          title: `删除内测版 · ${lbl}`, text: '将永久删除该内测记录及服务器上的对应安装包文件。',
          path: `/admin/beta/releases/${encodeURIComponent(id)}`, method: 'DELETE', success: `已删除内测版 ${lbl}。`
        });
      }
      const map = { pause: ['paused', '暂停下发', '暂停后客户端将无法继续检测和下载此内测包。'], activate: ['active', '恢复下发', '恢复后符合条件的内测账号可继续收到此版本。'], revoke: ['revoked', '紧急撤回', '撤回后立即停止分发该版本。'] };
      const [statusVal, titleOp, desc] = map[op];
      return confirmChange({
        title: `${titleOp} · ${lbl}`, text: desc,
        path: `/admin/beta/releases/${encodeURIComponent(id)}`, method: 'PATCH', payload: { status: statusVal },
        success: `已${titleOp} ${lbl}。`
      });
    }
    const availability=event.target.closest('[data-release-action]');
    if(availability && !availability.disabled && current==='releases'){
      const action=availability.dataset.releaseAction;
      const jobs={
        pause:['立即暂停正式版的更新检查、下载入口和直链，并取消待复核申请。已开始的传输和其他通道不受影响。','已暂停正式版下载。'],
        request:['本次仅提交申请。另一位管理员须在申请有效期内复核当前签名清单。','已提交，等待另一位管理员复核。'],
        approve:['确认已核对本次签名清单、文件和登记内容。通过后将开放正式版及可用历史版本下载。','已通过复核并开放下载。'],
        cancel:['取消本次申请。现有下载状态保持不变。','已取消申请。'],
        'canary-pause':['立即暂停小范围灰度更新。正式版和旧版渠道不受影响。','已暂停灰度更新。'],
        'canary-request':['仅提交本次灰度候选申请。另一位管理员必须复核相同的签名清单和登记资料。','已提交灰度申请，等待另一位管理员复核。'],
        'canary-approve':['确认已核对本次灰度签名清单、安装包及登记资料。仅配置的匿名桶会收到候选。','已复核并开放配置的灰度组。'],
        'canary-cancel':['取消本次灰度申请。当前稳定版状态保持不变。','已取消灰度申请。']
      };
      const [text,success]=jobs[action];
      const canary=action.startsWith('canary-');
      const operation=canary?action.slice(7):action;
      return confirmChange({title:availability.textContent,text,
        path:canary?'/admin/releases/canary/availability':'/admin/releases/availability', method:'POST',
        payload:{action:operation,revision:Number(availability.dataset.revision),manifest:availability.dataset.manifest},success});
    }
    if(event.target.closest('#clearFilters')) { el('searchInput').value=''; el('statusFilter').value=''; page=1; clearTimeout(searchTimer); return load(); }
    if(event.target.closest('#retryConnect')) return connect(); if(event.target.closest('#retryLoad')) return load();
    const row=event.target.closest('[data-record]'); if(row) openRecord(row.dataset.record);
  });
  el('refreshView').onclick=()=>{clearTimeout(searchTimer); load();};
  el('listFoot').addEventListener('click',event=>{const button=event.target.closest('[data-page]'); if(button&&!button.disabled){page+=Number(button.dataset.page);load();}});
  el('statusFilter').addEventListener('change',()=>{page=1;load();});
  el('searchInput').addEventListener('input',()=>{clearTimeout(searchTimer);page=1;searchTimer=setTimeout(load,220);});
  el('confirmForm').addEventListener('submit',completeChange);
  el('cancelAction').onclick=()=>confirmation.close(); el('closeDrawer').onclick=()=>drawer.close();
  confirmation.addEventListener('close',()=>{pending=null;el('stepCode').value='';});
  drawer.addEventListener('close',()=>{selected=null;el('detail').replaceChildren();});
  el('logoutBtn').onclick=async()=>{
    const prior=session; endSession(); showLogin();
    if(prior?.refresh) { try {requireOk(await request('/auth/logout',{method:'POST',payload:{refresh:prior.refresh},token:''}));} catch {notice('本页已退出，后台未确认会话注销。');return;} }
    notice('已退出此工作台。');
  };
  document.querySelectorAll('[data-icon]').forEach(node=>node.innerHTML=icon(node.dataset.icon));
  if(secure) { try {localStorage.removeItem('pangdu_admin_token_v1');localStorage.removeItem('pangdu_admin_user_v1');} catch {} }
  window.addEventListener('hashchange',route); route(); connect();
})();
