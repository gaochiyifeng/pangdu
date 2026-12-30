(() => {
  'use strict';
  const page = document.body.dataset.page;
  const el = id => document.getElementById(id);
  const accessKey = 'pangdu_access';
  const refreshKey = 'pangdu_refresh';
  const safeOrigin = window.isSecureContext && ['http:', 'https:'].includes(location.protocol);
  const notice = (message, kind = 'error') => {
    const node = el('alertBox');
    node.textContent = message;
    node.hidden = !message;
    node.dataset.kind = kind;
  };

  // Keep password fields private by default, including after the tab is hidden.
  for (const input of document.querySelectorAll('input[type="password"]')) {
    const wrap = document.createElement('div');
    wrap.className = 'password-control';
    const button = document.createElement('button');
    button.type = 'button';
    button.className = 'show-password';
    button.setAttribute('aria-controls', input.id);
    button.setAttribute('aria-label', '显示' + input.labels[0].textContent);
    button.innerHTML = '<svg aria-hidden="true" viewBox="0 0 24 24" width="19" height="19" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round"><path d="M2 12Q12-4 22 12Q12 28 2 12Z"/><circle cx="12" cy="12" r="3"/><path class="cross" d="M4 4l16 16"/></svg>';
    const reveal = on => {
      input.type = on ? 'text' : 'password';
      button.setAttribute('aria-pressed', String(on));
      button.title = on ? '隐藏密码' : '显示密码';
    };
    reveal(false);
    button.onclick = () => reveal(input.type === 'password');
    document.addEventListener('visibilitychange', () => { if (document.hidden) reveal(false); });
    input.before(wrap);
    wrap.append(input, button);
  }

  async function request(path, { method = 'GET', payload, access } = {}) {
    if (!safeOrigin) throw new Error('请从使用 HTTPS 的胖嘟官网打开此页。');
    const headers = { Accept: 'application/json' };
    if (access) headers.Authorization = `Bearer ${access}`;
    if (payload !== undefined) headers['Content-Type'] = 'application/json';
    let response;
    try {
      response = await fetch(`api/v1${path}`, {
        method, headers, body: payload === undefined ? undefined : JSON.stringify(payload),
        credentials: 'omit', cache: 'no-store', redirect: 'error', signal: AbortSignal.timeout(15000)
      });
    } catch { throw new Error('连接账号服务失败，请检查网络后重试。'); }
    if (!response.headers.get('content-type')?.includes('application/json')) {
      throw new Error('此地址未连接账号服务，请从胖嘟官网进入。');
    }
    const data = await response.json();
    if (!response.ok) {
      const error = new Error(data?.message || data?.error?.message || data?.detail?.message || `请求失败（${response.status}）。`);
      error.status = response.status;
      throw error;
    }
    return data;
  }

  function remember(data) {
    if (!data?.access || !data?.refresh) throw new Error('登录服务没有返回有效凭证，请重新登录。');
    sessionStorage.setItem(accessKey, data.access);
    localStorage.setItem(refreshKey, data.refresh);
    if (data.user) sessionStorage.setItem('pangdu_user', JSON.stringify(data.user));
    return data.access;
  }
  function forget() {
    localStorage.removeItem(refreshKey);
    sessionStorage.removeItem(accessKey);
    sessionStorage.removeItem('pangdu_user');
  }
  function bind(formId, callback) {
    el(formId).addEventListener('submit', async event => {
      event.preventDefault();
      const button = event.target.querySelector('[type="submit"]');
      if (button.disabled) return;
      button.disabled = true;
      button.form.setAttribute('aria-busy', 'true');
      const label = button.textContent;
      button.textContent = '正在提交…';
      notice('');
      try { await callback(); }
      catch (error) { notice(error.message); }
      finally {
        button.disabled = false;
        button.textContent = label;
        button.form.removeAttribute('aria-busy');
      }
    });
  }

  let widget;
  let emailVerifyRequired = true;
  async function challenge() {
    const config = await request('/site-config');
    emailVerifyRequired = config.email_verification_required !== false;
    const wl = Array.isArray(config.email_suffix_whitelist) ? config.email_suffix_whitelist : [];
    if (page === 'register') {
      if (!emailVerifyRequired) {
        if (el('codeRow')) el('codeRow').hidden = true;
        if (el('code')) el('code').required = false;
        if (el('regLede')) el('regLede').textContent = '创建普通账号后即可使用官方中转，也可提交内测申请等待管理员逐个发放。';
      } else if (wl.length && el('regLede')) {
        el('regLede').textContent = `需邮箱验证码注册（支持 ${wl.join(' / ')}）；登录后可使用官方中转并申请内测。`;
      }
    }
    if (!config.turnstile_site_key) return;
    const box = document.createElement('div');
    document.querySelector('.account-panel .fields [type="submit"]').before(box);
    await new Promise((resolve,reject)=>{
      const script = document.createElement('script');
      script.src = 'https://challenges.cloudflare.com/turnstile/v0/api.js?render=explicit';
      script.onload = resolve;
      script.onerror = () => reject(new Error('人机验证暂时无法加载，请刷新后重试。'));
      document.head.append(script);
    });
    widget = window.turnstile.render(box,{sitekey:config.turnstile_site_key, size:'flexible'});
  }
  const proofReady = safeOrigin && ['login','register'].includes(page)
    ? challenge().catch(error=>{ notice(error.message); return error; }) : Promise.resolve();
  async function submit(path, payload) {
    const unavailable=await proofReady;
    if (unavailable) throw unavailable;
    if (widget!==undefined) {
      payload.turnstile=window.turnstile.getResponse(widget);
      if(!payload.turnstile) throw new Error('请先完成人机验证。');
    }
    try { return await request(path, { method: 'POST', payload }); }
    finally { if(widget!==undefined) window.turnstile.reset(widget); }
  }
  if (!safeOrigin && page !== 'account') {
    notice('请在胖嘟 HTTPS 官网办理账号操作。', 'info');
    document.querySelectorAll('.fields :is(input,button)').forEach(field => field.disabled = true);
  }
  if (page === 'login') {
    if (safeOrigin && location.hash === '#password-changed') notice('密码已更新，请用新密码登录。', 'info');
    bind('loginForm', async () => {
      const data = await submit('/auth/login', {
        email: el('email').value.trim(), password: el('password').value, totp: el('totp').value.trim()
      });
      if (data.need_totp) {
        el('totpGroup').hidden = false;
        el('totp').required = true;
        el('totp').focus();
        notice('请输入验证器中的 6 位动态码。', 'info');
        return;
      }
      remember(data);
      location.assign('account.html');
    });
  }
  if (page === 'register') {
    const send = el('btnSendCode');
    send.addEventListener('click', async () => {
      if (!el('email').reportValidity() || send.disabled) return;
      send.disabled = true;
      try {
        const result = await submit('/auth/code', { email: el('email').value.trim(), purpose: 'register' });
        if (result.sent !== true) throw new Error('服务未确认验证码已发出，请重试。');
        notice('验证码已发送，请检查邮箱。', 'info');
        const deadline = Date.now() + (Number(result.cooldown) || 60) * 1000;
        const countdown = () => {
          const seconds = Math.ceil((deadline - Date.now()) / 1000);
          send.textContent = seconds > 0 ? `${seconds} 秒后重发` : '重新发送';
          send.disabled = seconds > 0;
          if (seconds > 0) setTimeout(countdown, 1000);
        };
        countdown();
        el("code").focus();
      } catch (error) { send.disabled = false; notice(error.message); }
    });
    bind('regForm', async () => {
      const data = await submit('/auth/register', {
        email: el('email').value.trim(),
        code: emailVerifyRequired ? el('code').value.trim() : '',
        password: el('password').value,
        nickname: el('nickname').value.trim()
      });
      remember(data);
      location.assign('account.html');
    });
  }
  if (page === 'reset') {
    const token = new URLSearchParams(location.search).get('token');
    el('requestView').hidden = Boolean(token);
    el('confirmView').hidden = !token;
    bind('requestForm', async () => {
      const result = await request('/auth/reset', { method: 'POST', payload: { email: el('email').value.trim() } });
      if (result.sent !== true) throw new Error('服务未确认重置申请，请重试。');
      notice('申请已收到。如果该邮箱已注册，请在 30 分钟内使用邮件中的链接。', 'info');
    });
    bind('confirmForm', async () => {
      const result = await request('/auth/reset/confirm', { method: 'POST', payload: { token, password: el('newPassword').value } });
      if (result.ok !== true) throw new Error('服务未确认密码已修改，请重试。');
      forget();
      location.replace('login.html#password-changed');
    });
  }

  if (page !== 'account') return;
  let refreshJob;
  async function renew(previous) {
    if (refreshJob) return refreshJob;
    const rotate = async () => {
      const latest = localStorage.getItem(refreshKey);
      if (!latest) throw new Error('请重新登录。');
      // A rotation can invalidate the old token across tabs. Acquire the lock before reading it.
      try { return remember(await request('/auth/refresh', { method: 'POST', payload: { refresh: latest } })); }
      catch (error) {
        if ([401, 403].includes(error.status) && localStorage.getItem(refreshKey) === latest) {
          forget();
          location.replace('login.html');
        }
        throw error;
      }
    };
    const cached = sessionStorage.getItem(accessKey);
    if (cached && cached !== previous) return cached;
    refreshJob = navigator.locks ? navigator.locks.request('pangdu.account.refresh', rotate) : rotate();
    try { return await refreshJob; } finally { refreshJob = null; }
  }
  async function authenticated(path, options = {}) {
    const access = sessionStorage.getItem(accessKey) || await renew();
    try { return await request(path, { ...options, access }); }
    catch (error) {
      if (error.status !== 401) throw error;
      const nextAccess = await renew(access);
      return request(path, { ...options, access: nextAccess });
    }
  }
  async function renderSessions() {
    const list = el('sessionList');
    const data = await authenticated('/auth/me/sessions');
    if (!Array.isArray(data.sessions)) throw new Error('未能读取设备列表。');
    list.replaceChildren();
    for (const session of data.sessions) {
      const row = document.createElement('div');
      row.className = 'device-row';
      const details = document.createElement('div');
      const label = document.createElement('strong');
      label.textContent = session.user_agent || '设备信息未提供';
      const meta = document.createElement('small');
      const time = new Date(session.created_at);
      meta.textContent = [session.ip, Number.isNaN(+time) ? '' : time.toLocaleString('zh-CN', { hour12: false })].filter(Boolean).join(' · ');
      details.append(label, meta);
      const button = document.createElement('button');
      button.type = 'button';
      button.className = 'text-action';
      button.textContent = '停止续期';
      button.addEventListener('click', async () => {
        button.disabled = true;
        try {
          const result = await authenticated(`/auth/me/sessions/${encodeURIComponent(session.id)}`, { method: 'DELETE' });
          if (result.ok !== true) throw new Error('服务未确认设备已撤销。');
          await renderSessions();
          notice('该设备的登录凭证将不再续期。', 'info');
        } catch (error) { notice(error.message); button.disabled = false; }
      });
      row.append(details, button);
      list.append(row);
    }
    if (!list.children.length) list.textContent = '暂无可续期的设备。';
  }
  async function downloadBeta(rel, button) {
    if (!rel.requiresAuthDownload) {
      window.open(rel.downloadUrl, '_blank', 'noopener');
      return;
    }
    button.disabled = true;
    const orig = button.textContent;
    button.textContent = '下载中…';
    try {
      const access = sessionStorage.getItem(accessKey) || await renew();
      const resp = await fetch(rel.downloadPath, {
        headers: { Authorization: `Bearer ${access}` },
        credentials: 'omit', cache: 'no-store', redirect: 'error'
      });
      if (!resp.ok) throw new Error(`下载失败（HTTP ${resp.status}）`);
      const blob = await resp.blob();
      const url = URL.createObjectURL(blob);
      const a = document.createElement('a');
      a.href = url;
      a.download = rel.fileName || `pangdu-${rel.platform}-${rel.versionName}`;
      document.body.append(a);
      a.click();
      a.remove();
      setTimeout(() => URL.revokeObjectURL(url), 10000);
      notice(`已开始下载 ${rel.versionName}（SHA-256 前缀 ${rel.sha256.slice(0, 12)}）。`, 'info');
    } catch (error) { notice(error.message); }
    finally { button.disabled = false; button.textContent = orig; }
  }
  async function renderBetaReleases(user) {
    const list = el('betaReleasesList');
    const appBox = el('betaAppStatus');
    const applyForm = el('betaApplyForm');
    if (!list) return;

    const [betaData, appData] = await Promise.all([
      authenticated('/beta/list'),
      authenticated('/auth/me/beta/application').catch(() => ({ application: null }))
    ]);
    const items = Array.isArray(betaData.items) ? betaData.items : [];
    const latestApp = appData?.application || null;
    const platNames = { android: 'Android', windows: 'Windows', macos: 'macOS', ios: 'iOS', all: '全平台' };

    if (appBox) {
      appBox.replaceChildren();
      if (user.role !== 'admin') {
        const statusP = document.createElement('p');
        if (latestApp?.status === 'pending') {
          statusP.textContent = `状态：已提交内测申请（${platNames[latestApp.platform] || latestApp.platform}），正在等待管理员审核并发放内测版。`;
        } else if (latestApp?.status === 'approved') {
          statusP.textContent = `状态：管理员已批准你的内测申请。${latestApp.adminNote ? '附言：' + latestApp.adminNote : ''}`;
        } else if (latestApp?.status === 'rejected') {
          statusP.textContent = `状态：上次内测申请未通过。${latestApp.adminNote ? '原因：' + latestApp.adminNote : ''} 你可以补充信息重新申请。`;
        } else {
          statusP.textContent = '状态：当前为普通稳定版账号。如需体验内测版，请在下方提交申请，待管理员审核后逐个发送给你。';
        }
        appBox.append(statusP);
      }
    }
    if (applyForm) {
      const canApply = user.role !== 'admin' && latestApp?.status !== 'pending';
      applyForm.hidden = !canApply;
    }

    list.replaceChildren();
    if (!items.length) {
      const p = document.createElement('p');
      p.textContent = user.role === 'admin'
        ? '你当前尚未上架内测包，可进入「管理后台 → 内测下发」上传或登记。'
        : '管理员暂未向你发放可下载的内测包。';
      list.append(p);
      return;
    }
    for (const rel of items) {
      const row = document.createElement('div');
      row.className = 'device-row';
      const details = document.createElement('div');
      const label = document.createElement('strong');
      label.textContent = `${platNames[rel.platform] || rel.platform} 内测版 ${rel.versionName} (build ${rel.versionCode})`;
      const meta = document.createElement('small');
      const mb = rel.sizeBytes > 0 ? `${(rel.sizeBytes / 1048576).toFixed(1)} MB · ` : '';
      meta.textContent = `${mb}${rel.notes || '管理员定向发放版本'}`;
      details.append(label, meta);
      const button = document.createElement('button');
      button.type = 'button';
      button.className = 'text-action';
      button.textContent = '下载内测包';
      button.addEventListener('click', () => downloadBeta(rel, button));
      row.append(details, button);
      list.append(row);
    }
  }
  async function openAccount() {
    if (!safeOrigin || (!sessionStorage.getItem(accessKey) && !localStorage.getItem(refreshKey))) return;
    const { user } = await authenticated('/auth/me');
    if (!user || !user.email) throw new Error('未能读取账号资料。');
    el('profEmail').textContent = user.email;
    el('profNickname').textContent = user.nickname || '未设置';
    el('profRole').textContent = user.role === 'admin' ? '管理员' : '普通账号';
    if (el('profTrack')) el('profTrack').textContent = user.role === 'admin' ? '管理员（永久默认最新内测版）' : '稳定通道（内测由管理员逐个发送）';
    el('adminLink').hidden = user.role !== 'admin';
    el('memberView').hidden = false;
    el('guestView').hidden = true;
    try { await renderBetaReleases(user); }
    catch (error) { if (el('betaReleasesList')) el('betaReleasesList').textContent = error.message; }
    try { await renderSessions(); }
    catch (error) { el('sessionList').textContent = error.message; }
  }
  if (el('betaApplyForm')) {
    bind('betaApplyForm', async () => {
      const result = await authenticated('/auth/me/beta/apply', {
        method: 'POST',
        payload: {
          platform: el('betaApplyPlatform').value,
          deviceInfo: el('betaApplyDevice').value.trim(),
          reason: el('betaApplyReason').value.trim()
        }
      });
      if (!result.ok) throw new Error('内测申请提交失败。');
      el('betaApplyReason').value = '';
      notice('内测申请已提交！请等待管理员审核并向你发送内测版。', 'info');
      await openAccount();
    });
  }
  if (el('betaRedeemForm')) {
    bind('betaRedeemForm', async () => {
      const code = el('betaInviteInput').value.trim().toUpperCase();
      const result = await authenticated('/auth/me/beta/redeem', { method: 'POST', payload: { code } });
      if (!result.ok) throw new Error('邀请码兑换失败。');
      el('betaInviteInput').value = '';
      notice(result.alreadyMember ? '你已经是内测成员。' : '已加入内测通道！正在拉取专属内测包…', 'info');
      await openAccount();
    });
  }
  if (el('btnLeaveBeta')) {
    el('btnLeaveBeta').addEventListener('click', async () => {
      try {
        await authenticated('/auth/me/beta/leave', { method: 'POST', payload: {} });
        notice('已切回稳定通道。', 'info');
        await openAccount();
      } catch (error) { notice(error.message); }
    });
  }
  bind('pwdForm', async () => {
    const result = await authenticated('/auth/me/password', { method: 'POST', payload: { old: el('oldPwd').value, new: el('newPwd').value } });
    if (!result.ok) throw new Error('密码修改没有完成，请重试。');
    forget();
    location.replace('login.html#password-changed');
  });
  el('btnLogout').addEventListener('click', async event => {
    const button = event.currentTarget;
    button.disabled = true;
    try {
      const refresh = localStorage.getItem(refreshKey);
      if (refresh) {
        const data = await request('/auth/logout', { method: 'POST', payload: { refresh } });
        if (!data.ok) throw new Error('服务未确认退出，请重试。');
      }
      forget();
      location.replace('login.html');
    } catch (error) { notice(error.message); button.disabled = false; }
  });
  openAccount().catch(error => notice(error.message));
})();
