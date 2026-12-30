(() => {
  'use strict';
  const api = '/pangdu/api/v1';
  const $ = id => document.getElementById(id);
  const statusNames = {received:'已收到', planned:'已列入计划', in_progress:'处理中', done:'已完成', declined:'暂不采纳'};
  const receiptKey = 'pangdu.feedback.receipt.v1';
  let submitIdentity = null;
  let currentLookup = null;
  let latestReceipt = null;
  function state(id, message, error = false) { $(id).textContent = message; $(id).classList.toggle('error', error); }
  async function request(path, options = {}) {
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), 15000);
    try {
      const response = await fetch(path, {...options, signal: controller.signal, cache:'no-store', credentials:'omit', redirect:'error'});
      let data;
      try { data = await response.json(); }
      catch (_) { throw new Error(response.status === 429 ? '请求较频繁，请稍后再试。' : '服务器暂时无法处理，请稍后重试。'); }
      if (!response.ok) throw new Error(data.error?.message || '暂时无法完成，请稍后重试。');
      return data;
    } catch (e) {
      if (e.name === 'AbortError') throw new Error('连接超时，内容仍保留，请重试。');
      if (e instanceof TypeError) throw new Error('无法连接服务器，请检查网络后重试。');
      throw e;
    } finally { clearTimeout(timer); }
  }
  function releaseUrl(raw, area) {
    const value = new URL(raw, location.origin);
    if (value.protocol !== 'https:' || value.origin !== location.origin || !value.pathname.startsWith('/pangdu-updates/' + area + '/') || value.username || value.password || value.search || value.hash) throw new Error('发布链接校验失败。');
    return value.href;
  }
  async function loadRelease() {
    try {
      const data = await request('/pangdu-updates/latest.json');
      if (!Number.isInteger(data.versionCode) || data.versionCode < 1 || typeof data.versionName !== 'string' || data.versionName.length > 40 || !Number.isSafeInteger(data.sizeBytes) || data.sizeBytes <= 0 || !/^[a-f0-9]{64}$/i.test(data.sha256 || '') || data.packageName !== 'cn.pocket.assistant') throw new Error('发布信息不完整，暂时无法下载。');
      const link = releaseUrl(data.apkUrl, 'apks');
      $('release-version').textContent = 'v' + data.versionName;
      $('notes-version').textContent = 'v' + data.versionName;
      $('release-size').textContent = (data.sizeBytes / 1e6).toFixed(1) + ' MB · ARM64';
      $('release-notes').textContent = typeof data.notes === 'string' && data.notes.trim() ? data.notes : '本次发布未提供更新说明。';
      $('apk-download').href = link;
      $('apk-download').removeAttribute('aria-disabled');
      $('release-state').textContent = 'Android 12+ · 支持直接覆盖升级';
      // Source archives are optional; never synthesize a link that may not exist.
      if (data.sourceUrl) {
        try { $('release-source').href = releaseUrl(data.sourceUrl, 'sources'); $('release-source').hidden = false; } catch (_) {}
      }
    } catch (e) {
      $('release-version').textContent = '暂未获取版本';
      $('release-state').textContent = e.message + ' 刷新页面可重试。';
      $('release-notes').textContent = '无法获取更新说明，请稍后刷新。';
    }
  }
  async function loadHistory() {
    try {
      const data = await request('releases.json');
      $('release-history').replaceChildren();
      for (const release of data.releases || []) {
        const article = document.createElement('article'); article.className = 'history-item';
        const title = document.createElement('strong'); title.textContent = 'v' + release.version + ' · ' + release.date;
        const notes = document.createElement('p'); notes.textContent = release.notes;
        article.append(title, notes); $('release-history').append(article);
      }
    } catch (_) { $('release-history').textContent = '暂时无法加载历史版本。'; }
  }
  $('year').textContent = String(new Date().getFullYear());
  loadRelease(); loadHistory();
  const form = $('feedback-form');
  const field = name => form.elements.namedItem(name);
  field('message').addEventListener('input', () => { $('message-count').textContent = field('message').value.length + ' / 4000'; });
  form.addEventListener('submit', async event => {
    event.preventDefault();
    const message = field('message').value.trim();
    if (message.length < 10 || message.length > 4000) { state('feedback-state','请写下 10–4000 字的反馈内容。',true); return; }
    const payload = {kind:field('kind').value, message, contact:field('contact').value.trim(), platform:'web', appVersion:field('appVersion').value.trim(), osVersion:field('includeSystem').checked ? String(navigator.userAgentData?.platform || navigator.platform || '').slice(0,80) : ''};
    const canonical = JSON.stringify(payload);
    if (!submitIdentity || submitIdentity.payload !== canonical) submitIdentity = {payload:canonical, id:crypto.randomUUID()};
    payload.clientRequestId = submitIdentity.id;
    $('submit-feedback').disabled = true; state('feedback-state','正在发送…');
    try {
      const result = await request(api + '/feedback', {method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(payload)});
      latestReceipt = {id:result.id, token:result.lookupToken};
      $('receipt-id').value = result.id; $('receipt-token').value = result.lookupToken;
      $('lookup-id').value = result.id; $('lookup-token').value = result.lookupToken;
      $('feedback-receipt').hidden = false; state('feedback-state','发送成功，查询凭证已显示在下方。');
      if (field('saveReceipt').checked) {
        try { localStorage.setItem(receiptKey,JSON.stringify(latestReceipt)); }
        catch (_) { state('feedback-state','已发送；浏览器不允许本地保存，请复制下面的查询凭证。'); }
      }
    } catch (e) { state('feedback-state',e.message,true); }
    finally { $('submit-feedback').disabled = false; }
  });
  field('saveReceipt').addEventListener('change', () => { if (!field('saveReceipt').checked) { try { localStorage.removeItem(receiptKey); } catch (_) {} } });
  $('copy-receipt').addEventListener('click', async () => {
    if (!latestReceipt) return;
    try { await navigator.clipboard.writeText('胖嘟反馈编号：' + latestReceipt.id + '\n查询凭证：' + latestReceipt.token + '\n查询页面：' + location.origin + '/pangdu/#lookup'); state('feedback-state','已复制，请妥善保管。'); }
    catch (_) { state('feedback-state','无法自动复制，请选中编号与凭证手动复制。',true); }
  });
  try {
    const saved = JSON.parse(localStorage.getItem(receiptKey) || 'null');
    if (saved && /^PD-[0-9]{8}-[A-F0-9]{16}$/.test(saved.id) && /^[A-Za-z0-9_-]{43}$/.test(saved.token)) { $('lookup-id').value = saved.id; $('lookup-token').value = saved.token; field('saveReceipt').checked = true; }
  } catch (_) {}
  $('lookup-form').addEventListener('submit', async event => {
    event.preventDefault(); currentLookup = null; $('lookup-result').hidden = true;
    const id = $('lookup-id').value.trim(); const token = $('lookup-token').value.trim();
    if (!/^PD-[0-9]{8}-[A-F0-9]{16}$/.test(id) || !/^[A-Za-z0-9_-]{43}$/.test(token)) { state('lookup-state','请检查反馈编号与查询凭证是否完整。',true); return; }
    const button = event.currentTarget.querySelector('button[type="submit"]'); button.disabled = true;
    state('lookup-state','正在查询…');
    try {
      const result = await request(api + '/feedback/' + encodeURIComponent(id), {headers:{Authorization:'Bearer ' + token}});
      currentLookup = {id,token}; $('lookup-status').textContent = statusNames[result.status] || result.status;
      $('lookup-date').textContent = '最近更新：' + new Date(result.updatedAt).toLocaleString('zh-CN');
      $('lookup-reply').textContent = result.reply || '暂时还没有回复。'; $('lookup-result').hidden = false; state('lookup-state','');
    } catch (e) { state('lookup-state',e.message,true); }
    finally { button.disabled = false; }
  });
  $('withdraw-feedback').addEventListener('click', async () => {
    if (!currentLookup || !confirm('确定撤回这条反馈？反馈内容和联系方式将从服务中删除，之后无法再查询。')) return;
    const target = currentLookup; $('withdraw-feedback').disabled = true;
    try {
      await request(api + '/feedback/' + encodeURIComponent(target.id), {method:'DELETE',headers:{Authorization:'Bearer ' + target.token}});
      currentLookup = null; $('lookup-result').hidden = true; state('lookup-state','已撤回并删除这条反馈。');
      if (latestReceipt?.id === target.id) { latestReceipt = null; $('feedback-receipt').hidden = true; submitIdentity = null; }
      try { const saved = JSON.parse(localStorage.getItem(receiptKey) || 'null'); if (saved?.id === target.id) localStorage.removeItem(receiptKey); } catch (_) {}
    } catch (e) { state('lookup-state',e.message,true); }
    finally { $('withdraw-feedback').disabled = false; }
  });
})();
