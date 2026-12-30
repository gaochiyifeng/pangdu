// Pangdu Admin Console Controller
(function() {
  let access = sessionStorage.getItem('pangdu_access');
  const refresh = localStorage.getItem('pangdu_refresh');
  const userStr = sessionStorage.getItem('pangdu_user');
  let currentUser = userStr ? JSON.parse(userStr) : null;

  async function ensureAdmin() {
    if (access) return access;
    if (!refresh) {
      window.location.href = 'login.html';
      return null;
    }
    try {
      const res = await fetch('/pangdu/api/v1/auth/refresh', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ refresh })
      });
      if (!res.ok) throw new Error();
      const data = await res.json();
      access = data.access;
      sessionStorage.setItem('pangdu_access', access);
      localStorage.setItem('pangdu_refresh', data.refresh);
      return access;
    } catch {
      window.location.href = 'login.html';
      return null;
    }
  }

  async function api(path, opts = {}) {
    const token = await ensureAdmin();
    opts.headers = opts.headers || {};
    opts.headers['Authorization'] = `Bearer ${token}`;
    if (opts.body && typeof opts.body === 'object' && !(opts.body instanceof FormData)) {
      opts.headers['Content-Type'] = 'application/json';
      opts.body = JSON.stringify(opts.body);
    }
    const res = await fetch('/pangdu/api/v1' + path, opts);
    if (res.status === 401) {
      sessionStorage.removeItem('pangdu_access');
      window.location.href = 'login.html';
      throw new Error('Unauthorized');
    }
    if (res.status === 403) {
      const err = await res.json().catch(() => ({}));
      if (err.code === 'step_up_required' || err.error?.code === 'step_up_required') {
        window.promptStepUp();
        throw new Error('Step-up required');
      }
    }
    return res;
  }

  // Navigation Tabs
  const navItems = document.querySelectorAll('.nav-item');
  const tabContents = document.querySelectorAll('.tab-content');
  const pageTitle = document.getElementById('pageTitle');

  navItems.forEach(item => {
    item.addEventListener('click', (e) => {
      e.preventDefault();
      const tab = item.dataset.tab;
      navItems.forEach(n => n.classList.remove('active'));
      item.classList.add('active');
      tabContents.forEach(c => c.style.display = 'none');
      const target = document.getElementById(`tab-${tab}`);
      if (target) target.style.display = 'block';
      pageTitle.textContent = item.textContent;
      loadTab(tab);
    });
  });

  function loadTab(tab) {
    if (tab === 'dashboard') loadDashboard();
    else if (tab === 'users') loadUsers();
    else if (tab === 'feedback') loadFeedback();
    else if (tab === 'releases') loadReleases();
    else if (tab === 'announcements') loadAnnouncements();
    else if (tab === 'audit') loadAudit();
    else if (tab === 'settings') loadSettings();
  }

  // 1. Dashboard
  async function loadDashboard() {
    try {
      const res = await api('/admin/stats');
      const data = await res.json();
      document.getElementById('statUsers').textContent = data.totalUsers ?? 0;
      document.getElementById('statTodayUsers').textContent = data.newUsersToday ?? 0;
      document.getElementById('statFeedback').textContent = data.pendingFeedback ?? 0;
      const dlCount = Object.values(data.downloads || {}).reduce((a, b) => a + b, 0);
      document.getElementById('statDownloads').textContent = dlCount;
    } catch (e) {
      console.error(e);
    }
  }

  // 2. Users
  let userPage = 1;
  async function loadUsers(q = '') {
    try {
      const res = await api(`/admin/users?page=${userPage}&q=${encodeURIComponent(q)}`);
      const { items, total } = await res.json();
      const tbody = document.getElementById('usersTbody');
      document.getElementById('userCount').textContent = `共 ${total} 名用户`;
      if (!items || items.length === 0) {
        tbody.innerHTML = '<tr><td colspan="7" class="empty-state">暂无数据</td></tr>';
        return;
      }
      tbody.innerHTML = items.map(u => `
        <tr>
          <td><code style="font-size:0.75rem;">${u.id}</code></td>
          <td>${u.email}</td>
          <td>${u.nickname || '-'}</td>
          <td><span class="badge ${u.role === 'admin' ? 'badge-purple' : ''}">${u.role}</span></td>
          <td><span class="badge ${u.status === 'active' ? 'badge-success' : 'badge-danger'}">${u.status === 'active' ? '正常' : '已封禁'}</span></td>
          <td>${u.created_at ? u.created_at.slice(0, 10) : '-'}</td>
          <td>
            <button class="btn-act" onclick="toggleUserStatus('${u.id}', '${u.status}')">
              ${u.status === 'active' ? '封禁' : '解封'}
            </button>
            <button class="btn-act" onclick="forceUserLogout('${u.id}')">强制下线</button>
          </td>
        </tr>
      `).join('');
    } catch (e) {
      console.error(e);
    }
  }

  document.getElementById('userSearch')?.addEventListener('input', (e) => {
    userPage = 1;
    loadUsers(e.target.value.trim());
  });

  window.toggleUserStatus = async function(id, current) {
    const next = current === 'active' ? 'disabled' : 'active';
    if (!confirm(`确定要${next === 'disabled' ? '封禁' : '解封'}该用户吗？`)) return;
    try {
      const res = await api(`/admin/users/${id}`, { method: 'PATCH', body: { status: next } });
      if (res.ok) loadUsers();
    } catch (e) { console.error(e); }
  };

  window.forceUserLogout = async function(id) {
    if (!confirm('确定强制下线该用户的所有会话吗？')) return;
    try {
      const res = await api(`/admin/users/${id}`, { method: 'PATCH', body: { forceLogout: true } });
      if (res.ok) alert('用户已强制下线');
    } catch (e) { console.error(e); }
  };

  // 3. Feedback
  async function loadFeedback() {
    try {
      const status = document.getElementById('feedbackFilterStatus').value;
      const q = document.getElementById('feedbackSearch').value.trim();
      const res = await api(`/admin/feedback?status=${status}&q=${encodeURIComponent(q)}`);
      const data = await res.json();
      const container = document.getElementById('feedbackContainer');
      const items = data.items || [];
      if (items.length === 0) {
        container.innerHTML = '<div class="empty-state">暂无符合条件的反馈</div>';
        return;
      }
      container.innerHTML = items.map(fb => `
        <div class="admin-item">
          <div class="admin-item-header">
            <span><strong>${fb.id}</strong> · [${fb.kind}] · 来自 ${fb.platform || 'Android'}</span>
            <span class="badge ${fb.status === 'done' ? 'badge-success' : 'badge-purple'}">${fb.status}</span>
          </div>
          <div class="admin-message">${fb.message}</div>
          <div class="admin-meta">联系方式: ${fb.contact || '未留'} · 时间: ${fb.createdAt || fb.created_at}</div>
          <div class="form-row" style="margin-top:1rem;">
            <select id="sel-stat-${fb.id}" style="max-width:140px;">
              <option value="received" ${fb.status === 'received' ? 'selected' : ''}>待处理</option>
              <option value="in_progress" ${fb.status === 'in_progress' ? 'selected' : ''}>跟进中</option>
              <option value="planned" ${fb.status === 'planned' ? 'selected' : ''}>已计划</option>
              <option value="done" ${fb.status === 'done' ? 'selected' : ''}>已完成</option>
              <option value="declined" ${fb.status === 'declined' ? 'selected' : ''}>已谢绝</option>
            </select>
            <input type="text" id="reply-${fb.id}" value="${fb.reply || ''}" placeholder="给用户的公开回复…" style="flex:1;">
            <button class="button primary small" onclick="replyFeedback('${fb.id}')">保存回复</button>
          </div>
        </div>
      `).join('');
    } catch (e) { console.error(e); }
  }

  window.replyFeedback = async function(id) {
    const status = document.getElementById(`sel-stat-${id}`).value;
    const reply = document.getElementById(`reply-${id}`).value;
    try {
      const res = await api(`/admin/feedback/${id}`, { method: 'PATCH', body: { status, reply } });
      if (res.ok) alert('回复已保存！');
    } catch (e) { console.error(e); }
  };

  document.getElementById('feedbackFilterStatus')?.addEventListener('change', loadFeedback);
  document.getElementById('feedbackSearch')?.addEventListener('input', loadFeedback);

  // 4. Releases
  async function loadReleases() {
    try {
      const res = await api('/admin/releases');
      const { releases } = await res.json();
      const tbody = document.getElementById('releasesTbody');
      if (!releases || releases.length === 0) {
        tbody.innerHTML = '<tr><td colspan="4" class="empty-state">暂无发布记录</td></tr>';
        return;
      }
      tbody.innerHTML = releases.map(r => `
        <tr>
          <td><strong>${r.version}</strong></td>
          <td>${r.channel}</td>
          <td><code style="font-size:0.75rem;">${r.sha256}</code></td>
          <td>${r.published_at.slice(0, 10)}</td>
        </tr>
      `).join('');
    } catch (e) { console.error(e); }
  }

  window.publishRelease = async function() {
    const version = document.getElementById('relVersion').value.trim();
    const sha256 = document.getElementById('relSha256').value.trim();
    const notes = document.getElementById('relNotes').value.trim();
    if (!version || !sha256) return alert('请填写版本号和 SHA-256！');
    try {
      const res = await api('/admin/releases', { method: 'PUT', body: { version, sha256, notes } });
      if (res.ok) {
        alert('新版本发布成功！');
        loadReleases();
      }
    } catch (e) { console.error(e); }
  };

  // 5. Announcements
  async function loadAnnouncements() {
    try {
      const res = await api('/admin/announcements');
      const { announcements } = await res.json();
      const box = document.getElementById('annContainer');
      if (!announcements || announcements.length === 0) {
        box.innerHTML = '<div class="empty-state">暂无公告</div>';
        return;
      }
      box.innerHTML = announcements.map(a => `
        <div class="admin-item">
          <div class="admin-item-header">
            <strong>${a.title}</strong>
            <button class="btn-act danger" onclick="deleteAnnouncement('${a.id}')">删除</button>
          </div>
          <div style="font-size:0.875rem;margin:0.5rem 0;">${a.body}</div>
          <div class="admin-meta">发布时间: ${a.created_at} ${a.popup ? '· [App 弹窗]' : ''}</div>
        </div>
      `).join('');
    } catch (e) { console.error(e); }
  }

  window.createAnnouncement = async function() {
    const title = document.getElementById('annTitle').value.trim();
    const body = document.getElementById('annBody').value.trim();
    const popup = document.getElementById('annPopup').checked;
    if (!title || !body) return alert('请填写标题和内容');
    try {
      const res = await api('/admin/announcements', { method: 'POST', body: { title, body, popup } });
      if (res.ok) {
        alert('公告已发布');
        document.getElementById('annTitle').value = '';
        document.getElementById('annBody').value = '';
        loadAnnouncements();
      }
    } catch (e) { console.error(e); }
  };

  window.deleteAnnouncement = async function(id) {
    if (!confirm('确定删除该公告吗？')) return;
    try {
      const res = await api(`/admin/announcements/${id}`, { method: 'DELETE' });
      if (res.ok) loadAnnouncements();
    } catch (e) { console.error(e); }
  };

  // 6. Audit
  async function loadAudit() {
    try {
      const res = await api('/admin/audit');
      const { items } = await res.json();
      const tbody = document.getElementById('auditTbody');
      if (!items || items.length === 0) {
        tbody.innerHTML = '<tr><td colspan="6" class="empty-state">暂无日志</td></tr>';
        return;
      }
      tbody.innerHTML = items.map(l => `
        <tr>
          <td>${l.id}</td>
          <td>${l.actor}</td>
          <td><strong>${l.action}</strong></td>
          <td>${l.target}</td>
          <td>${l.ip}</td>
          <td>${l.at ? l.at.slice(0, 19).replace('T', ' ') : '-'}</td>
        </tr>
      `).join('');
    } catch (e) { console.error(e); }
  }

  // 7. Settings
  async function loadSettings() {
    try {
      const res = await api('/admin/settings');
      const { settings } = await res.json();
      if (settings.site_name) document.getElementById('setSiteName').value = settings.site_name;
      if (settings.registration_open) document.getElementById('setRegOpen').value = settings.registration_open;
    } catch (e) { console.error(e); }
  }

  window.saveSettings = async function() {
    const site_name = document.getElementById('setSiteName').value.trim();
    const registration_open = document.getElementById('setRegOpen').value;
    try {
      const res = await api('/admin/settings', { method: 'PUT', body: { site_name, registration_open } });
      if (res.ok) alert('设置已更新');
    } catch (e) { console.error(e); }
  };

  // Step-Up Modal
  window.promptStepUp = function() {
    document.getElementById('stepUpModal').style.display = 'flex';
    document.getElementById('stepUpTotp').focus();
  };

  window.closeStepUpModal = function() {
    document.getElementById('stepUpModal').style.display = 'none';
  };

  window.submitStepUp = async function() {
    const totp = document.getElementById('stepUpTotp').value.trim();
    if (!totp) return;
    try {
      const res = await api('/admin/step-up', { method: 'POST', body: { totp } });
      const data = await res.json();
      if (res.ok && data.ok) {
        closeStepUpModal();
        document.getElementById('stepUpStatus').className = 'badge badge-success';
        document.getElementById('stepUpStatus').textContent = '二次验证：已解锁 (15分钟)';
        alert('二次验证已通过，15分钟内可执行敏感操作。');
      } else {
        alert(data.message || '动态验证码错误');
      }
    } catch (e) { console.error(e); }
  };

  // Logout
  document.getElementById('adminLogout')?.addEventListener('click', (e) => {
    e.preventDefault();
    sessionStorage.removeItem('pangdu_access');
    sessionStorage.removeItem('pangdu_user');
    window.location.href = 'login.html';
  });

  // Init
  loadDashboard();
})();
