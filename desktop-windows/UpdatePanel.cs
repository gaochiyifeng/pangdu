using System;
using System.Drawing;
using System.IO;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace Pangdu.Link
{
    internal sealed class UpdateSchedule
    {
        private readonly string file;
        internal bool Enabled { get; private set; }
        internal long Last { get; private set; }
        internal UpdateSchedule(string directory, bool trusted)
        {
            if (!trusted) return;
            file = Path.Combine(directory, "daily-update.txt");
            long value;
            if (File.Exists(file) && new FileInfo(file).Length <= 32 && Int64.TryParse(File.ReadAllText(file), out value) && value >= 0)
            {
                Enabled = true;
                Last = value;
            }
        }
        internal bool Due(long now) { return Enabled && (Last == 0 || now - Last >= 86400 || now < Last); }
        internal void Set(bool enabled, long last)
        {
            if (file == null) throw new InvalidOperationException();
            if (enabled)
            {
                Directory.CreateDirectory(Path.GetDirectoryName(file));
                File.WriteAllText(file, last.ToString(System.Globalization.CultureInfo.InvariantCulture));
            }
            else if (Enabled) File.Delete(file);
            Enabled = enabled;
            Last = last;
        }
    }

    internal sealed partial class PairingWindow
    {
        private readonly Timer checkDaily = new Timer { Interval = 60000 };
        private UpdateSchedule schedule;
        private Button updates;
        private WindowsRelease available;
        private bool fetching;

        private void SetupUpdates(bool desktop)
        {
            updates = ActionButton(this, "检查更新", 151, 545, 94, false);
            updates.Click += delegate { ShowUpdates(); };
            if (!desktop || !WindowsRelease.Available) return;
            try
            {
                schedule = new UpdateSchedule(Path.Combine(Environment.GetFolderPath(
                    Environment.SpecialFolder.LocalApplicationData), "Pangdu", "link"), true);
            }
            catch (Exception) { return; }
            checkDaily.Tick += delegate { DailyTick(); };
            Shown += delegate { checkDaily.Start(); DailyTick(); };
        }

        private async void DailyTick()
        {
            if (schedule == null || !schedule.Due(WindowsRelease.Now) || !WindowsRelease.Available || fetching) return;
            try
            {
                schedule.Set(true, WindowsRelease.Now);
                fetching = true;
                var item = await Task.Run(() => WindowsRelease.Check());
                if (IsDisposed || !schedule.Enabled || item.Code <= WindowsRelease.CurrentCode) return;
                available = item;
                updates.Text = "有新版本";
                if (tray != null) tray.ShowBalloonTip(5000, "胖嘟连接助手有新版本", "打开「检查更新」查看详情并选择是否下载。",
                    ToolTipIcon.Info);
            }
            catch (Exception) { /* No background prompts for network failures. Manual checks show the failure. */ }
            finally { fetching = false; }
        }

        private void ShowUpdates()
        {
            if (!WindowsRelease.Available)
            {
                ShowBetaAccountDialog(this);
                return;
            }
            using (var page = Page("胖嘟连接助手 · 检查更新", 396))
            {
                Caption(page, "当前版本  " + WindowsRelease.CurrentName, 24, 16, 490, 38, 14, Ink, true);
                var daily = new CheckBox { Text = "助手运行时每天检查一次", Bounds = new Rectangle(26, 65, 477, 32),
                    Checked = schedule != null && schedule.Enabled, Enabled = schedule != null && WindowsRelease.Available };
                page.Controls.Add(daily);
                var note = new TextBox { Bounds = new Rectangle(25,108,485,152), ReadOnly = true, Multiline = true,
                    ScrollBars = ScrollBars.Vertical, BorderStyle = BorderStyle.None, BackColor = Color.White, ForeColor = Ink };
                page.Controls.Add(note);
                Caption(page, "仅检查官方签名更新。下载需要你确认，助手不会自动安装或替换文件。", 23,264,490,48,9,Muted);
                var manual = ActionButton(page, "检查更新", 24, 333, 108, true);
                var save = ActionButton(page, "保存更新包", 140, 333, 114, false);
                var betaBtn = ActionButton(page, "内测账号通道", 262, 333, 134, false);
                var close = ActionButton(page, "关闭", 406, 333, 108, false);
                close.DialogResult = DialogResult.OK;
                page.CancelButton = close;
                betaBtn.Click += delegate { ShowBetaAccountDialog(page); };
                WindowsRelease release = available;
                Action show = delegate {
                    if (release != null && release.Expires <= WindowsRelease.Now) release = null;
                    save.Enabled = release != null && release.Code > WindowsRelease.CurrentCode && WindowsRelease.Available;
                    manual.Enabled = WindowsRelease.Available && !fetching;
                    note.Text = !WindowsRelease.Available ? "内测版尚未配置正式更新公钥。联网检查和下载已关闭。" :
                        fetching ? "正在检查更新，请稍后再试。" :
                        release == null ? "点击「检查更新」查询可用版本。" :
                        save.Enabled ? "可更新到 " + release.Version + "\r\n\r\n" + release.Notes : "当前版本已是最新。";
                };
                show();
                daily.Click += delegate {
                    try
                    {
                        schedule.Set(daily.Checked, daily.Checked ? 0 : WindowsRelease.Now);
                        if (daily.Checked) DailyTick();
                    }
                    catch (Exception) { daily.Checked = schedule.Enabled; note.Text = "无法保存偏好，请检查程序数据目录。"; }
                };
                var refresh = new Timer { Interval = 500 };
                bool waitingForBackground = fetching;
                refresh.Tick += delegate {
                    if (waitingForBackground && !fetching)
                    {
                        waitingForBackground = false;
                        release = available;
                        show();
                    }
                };
                refresh.Start();
                page.FormClosed += delegate { refresh.Dispose(); };
                manual.Click += async delegate {
                    if (fetching || !WindowsRelease.Available) return;
                    fetching = true;
                    manual.Enabled = save.Enabled = false;
                    note.Text = "正在核对官方签名…";
                    try
                    {
                        release = await Task.Run(() => WindowsRelease.Check());
                        if (page.IsDisposed) return;
                        available = release;
                        fetching = false;
                        updates.Text = release.Code > WindowsRelease.CurrentCode ? "有新版本" : "检查更新";
                        show();
                    }
                    catch (Exception)
                    {
                        if (!page.IsDisposed)
                        {
                            note.Text = "无法获取有效的签名更新，请检查网络和系统时间。";
                            manual.Enabled = true;
                        }
                    }
                    finally { fetching = false; }
                };
                save.Click += async delegate {
                    if (fetching || !WindowsRelease.Available || release == null) return;
                    using (var picker = new SaveFileDialog { FileName = Path.GetFileName(release.Address),
                        Filter = "ZIP 压缩包|*.zip", OverwritePrompt = false })
                    {
                        if (picker.ShowDialog(page) != DialogResult.OK) return;
                        var path = picker.FileName;
                        if (File.Exists(path)) { note.Text = "目标文件已存在，请选择新的文件名。"; return; }
                        manual.Enabled = save.Enabled = false;
                        fetching = true;
                        note.Text = "正在下载并核对文件…";
                        try
                        {
                            await Task.Run(() => release.Download(path));
                            if (!page.IsDisposed) note.Text = "更新包已通过校验。请先结束会话并退出助手，再手动解压和更新。";
                        }
                        catch (Exception)
                        {
                            if (!page.IsDisposed) note.Text = "无法保存经验证的更新包。请检查网络、时间及保存目录。";
                        }
                        finally { fetching = false; if (!page.IsDisposed) manual.Enabled = true; }
                    }
                };
                try { page.ShowDialog(this); }
                finally { refresh.Dispose(); }
            }
        }

        internal void ShowBetaAccountDialog(IWin32Window owner)
        {
            if (modernShell != null && !modernShell.IsDisposed)
            {
                modernShell.OpenAccountLoginDialog();
                return;
            }
            var betaClient = new PortalBetaClient();
            PortalBetaSession session = betaClient.LoadSession();
            PortalBetaReleaseInfo latestBeta = null;
            PortalWindowsStableRelease latestStable = null;
            PortalBetaApplicationInfo latestApp = null;
            bool busy = false;

            using (var dlg = Page("胖嘟账号与一键更新 · 当前第 " + WindowsRelease.CurrentBatch + " 批", 554))
            {
                var statusLbl = Caption(dlg, "", 24, 14, 490, 32, 11, Ink, true);
                Caption(dlg, "账号服务器（HTTPS）", 24, 50, 152, 22, 9, Muted);
                var serverBox = new TextBox { Bounds = new Rectangle(180, 48, 332, 24), Text = session.PortalBaseUrl };
                Caption(dlg, "账号邮箱", 24, 82, 152, 22, 9, Muted);
                var emailBox = new TextBox { Bounds = new Rectangle(180, 80, 332, 24), Text = session.Email };
                Caption(dlg, "密码（登录 / 注册）", 24, 114, 152, 22, 9, Muted);
                var pwdBox = new TextBox { Bounds = new Rectangle(180, 112, 186, 24), UseSystemPasswordChar = true };
                Caption(dlg, "动态码(可选)", 374, 114, 78, 22, 9, Muted);
                var totpBox = new TextBox { Bounds = new Rectangle(454, 112, 58, 24), MaxLength = 6 };
                Caption(dlg, "申请说明（可选）", 24, 146, 152, 22, 9, Muted);
                var reasonBox = new TextBox { Bounds = new Rectangle(180, 144, 218, 24), MaxLength = 200 };
                var applyBtn = ActionButton(dlg, "提交内测申请", 404, 140, 108, false);
                Caption(dlg, "无需手动去官网：未登录可检查正式版，登录后自动同步官方中转与内测更新。", 24, 180, 488, 22, 9, Muted);

                var loginBtn = ActionButton(dlg, "登录账号", 24, 218, 86, true);
                var registerBtn = ActionButton(dlg, "注册账号", 116, 218, 86, false);
                var checkBtn = ActionButton(dlg, "检查更新", 208, 218, 92, false);
                var downloadBtn = ActionButton(dlg, "一键更新重启", 306, 218, 118, true);
                var logoutBtn = ActionButton(dlg, "退出", 430, 218, 82, false);

                var infoBox = new TextBox {
                    Bounds = new Rectangle(24, 266, 488, 206),
                    ReadOnly = true, Multiline = true, ScrollBars = ScrollBars.Vertical,
                    BorderStyle = BorderStyle.FixedSingle, BackColor = Color.White, ForeColor = Ink
                };
                var adminWebBtn = ActionButton(dlg, "打开管理员后台", 24, 484, 148, false);
                var closeBtn = ActionButton(dlg, "关闭", 404, 484, 108, false);
                closeBtn.DialogResult = DialogResult.OK;
                dlg.CancelButton = closeBtn;
                dlg.Controls.AddRange(new Control[] { serverBox, emailBox, pwdBox, totpBox, reasonBox, infoBox });

                Func<bool> hasAnyUpdate = delegate {
                    bool betaNew = latestBeta != null && latestBeta.VersionCode > WindowsRelease.CurrentBatch;
                    bool stableNew = latestStable != null && latestStable.Batch > WindowsRelease.CurrentBatch;
                    return betaNew || stableNew;
                };

                Action refreshUi = delegate {
                    bool signed = session != null && session.IsSignedIn;
                    bool isAdmin = signed && String.Equals(session.Role, "admin", StringComparison.OrdinalIgnoreCase);
                    string appSuffix = "";
                    if (signed && !isAdmin && latestApp != null)
                    {
                        if (latestApp.Status == "pending") appSuffix = " · 申请待审";
                        else if (latestApp.Status == "approved") appSuffix = " · 已批准";
                        else if (latestApp.Status == "rejected") appSuffix = " · 未通过";
                    }
                    string trackText = !signed ? "未登录（可直接点「检查更新」升级官网正式版）"
                        : session.Email + " · " + (isAdmin
                            ? "管理员（登录后直接查收内测更新）"
                            : (session.IsBetaEligible ? "管理员已批准内测 (beta)" : "普通稳定版账号 (stable)" + appSuffix));
                    statusLbl.Text = trackText;
                    loginBtn.Enabled = !busy && !signed;
                    registerBtn.Enabled = !busy && !signed;
                    logoutBtn.Enabled = !busy && signed;
                    checkBtn.Enabled = !busy && !String.IsNullOrWhiteSpace(serverBox.Text);
                    applyBtn.Enabled = !busy && signed && !isAdmin && (latestApp == null || latestApp.Status != "pending");
                    downloadBtn.Enabled = !busy && hasAnyUpdate();
                    adminWebBtn.Visible = isAdmin && !String.IsNullOrWhiteSpace(session.PortalBaseUrl);
                    adminWebBtn.Enabled = !busy && isAdmin;
                    serverBox.ReadOnly = emailBox.ReadOnly = pwdBox.ReadOnly = totpBox.ReadOnly = signed;
                    reasonBox.ReadOnly = !signed || isAdmin || (latestApp != null && latestApp.Status == "pending");
                };

                Func<string> formatAppNote = delegate {
                    if (latestApp == null) return "";
                    string state = latestApp.Status == "pending" ? "待管理员审核发放"
                        : latestApp.Status == "approved" ? "管理员已批准"
                        : latestApp.Status == "rejected" ? "上次申请未通过（可重新提交）" : latestApp.Status;
                    string line = "\r\n当前内测申请状态：" + state;
                    if (!String.IsNullOrWhiteSpace(latestApp.AdminNote)) line += "（管理员备注：" + latestApp.AdminNote + "）";
                    return line;
                };

                infoBox.Text = session.IsSignedIn
                    ? "已登录胖嘟账号。点击「检查内测包」查看管理员是否已为你发放 Windows 内测版本；普通用户也可先提交内测申请。"
                    : "仅管理员可发放内测版。\r\n注册普通账号后请点击「提交内测申请」，等待管理员在后台批准并发送内测包，再点击「检查内测包」校验 SHA-256 下载。";
                refreshUi();

                adminWebBtn.Click += delegate {
                    if (session != null && !String.IsNullOrWhiteSpace(session.PortalBaseUrl))
                    {
                        try { System.Diagnostics.Process.Start(session.PortalBaseUrl + "/admin.html#beta"); } catch { }
                    }
                };

                registerBtn.Click += async delegate {
                    if (busy) return;
                    busy = true; refreshUi();
                    infoBox.Text = "正在注册普通稳定版账号…";
                    try
                    {
                        string srv = serverBox.Text, mail = emailBox.Text, pwd = pwdBox.Text;
                        var cfg = await Task.Run(() => betaClient.FetchSiteConfig(srv));
                        if (dlg.IsDisposed) return;
                        if (cfg.EmailVerificationRequired)
                        {
                            string clean = betaClient.NormalizeBaseUrl(srv);
                            try { System.Diagnostics.Process.Start(clean + "/register.html"); } catch { }
                            infoBox.Text = "该服务器要求邮箱验证码，已为你打开官网注册页。\r\n完成注册后请返回此处登录，再点击「提交内测申请」等待管理员发放。";
                        }
                        else
                        {
                            session = await Task.Run(() => betaClient.Register(srv, mail, pwd, "", ""));
                            if (dlg.IsDisposed) return;
                            pwdBox.Text = "";
                            totpBox.Text = "";
                            latestApp = null;
                            latestBeta = null;
                            string regRelayLine = "";
                            try
                            {
                                var ticketRes = await Task.Run(() => PortalRelayTicketManager.RefreshAndSync(tunnelPrefs != null ? tunnelPrefs.RelayPool : null, force: true));
                                if (ticketRes != null)
                                {
                                    if (tunnelPrefs != null) tunnelPrefs.Save();
                                    regRelayLine = "\r\n官方中转已自动鉴权激活（可用节点：" + ticketRes.Nodes.Count + " 个）。";
                                    var pri = tunnelPrefs != null ? tunnelPrefs.RelayPool.ActivePrimary() : null;
                                    string devCode = tunnelIdentity != null ? DeviceDigits(tunnelIdentity.Fingerprint) : "";
                                    string pw = tunnelPrefs != null ? (tunnelPrefs.AccessPassword ?? "") : "";
                                    if (pri != null && pw.Length >= 4)
                                        await Task.Run(() => PangduStreamHostBridge.EnsureRunning(devCode, pw, pri, restartIfChanged: true));
                                    if (!String.IsNullOrEmpty(devCode))
                                    {
                                        var addrs = LanNetwork.PreferredLanAddresses();
                                        var v4s = new System.Collections.Generic.List<string>();
                                        var v6s = new System.Collections.Generic.List<string>();
                                        for (int ai = 0; ai < addrs.Count; ai++)
                                        {
                                            string v = addrs[ai].Value;
                                            if (v.Contains(":")) { if (v6s.Count < 6) v6s.Add(v); }
                                            else { if (v4s.Count < 8) v4s.Add(v); }
                                        }
                                        string meshSnap = LanNetwork.BestMeshAddress();
                                        string hostIdSnap = tunnelIdentity != null ? (tunnelIdentity.Fingerprint ?? "") : "";
                                        bool hbSent = await Task.Run(() => PortalRelayTicketManager.ReportHeartbeatIfDue(
                                            devCode, Environment.MachineName, v4s.ToArray(), v6s.ToArray(),
                                            meshSnap, 21128, 21120, hostIdSnap, WindowsRelease.CurrentName, force: true));
                                        if (hbSent) regRelayLine += "\r\n本机已同步到账号设备列表，手机登录同账号可直接发现。";
                                    }
                                }
                            }
                            catch { }
                            infoBox.Text = "普通稳定版账号已注册并登录！" + regRelayLine + "\r\n如需体验内测版，请在上方「申请说明」填写设备/用途后点击「提交内测申请」。";
                        }
                    }
                    catch (Exception ex) { if (!dlg.IsDisposed) infoBox.Text = ex.Message; }
                    finally { busy = false; if (!dlg.IsDisposed) refreshUi(); }
                };

                loginBtn.Click += async delegate {
                    if (busy) return;
                    busy = true; refreshUi();
                    infoBox.Text = "正在登录账号…";
                    try
                    {
                        string srv = serverBox.Text, mail = emailBox.Text, pwd = pwdBox.Text, code = totpBox.Text;
                        PortalBetaSession nextSession = null;
                        bool ok = await Task.Run(() => betaClient.Login(srv, mail, pwd, code, out nextSession));
                        if (dlg.IsDisposed) return;
                        if (!ok)
                        {
                            infoBox.Text = "该账号启用了二次验证，请在右侧「动态码」框输入 6 位验证器动态码后重新点击登录。";
                            totpBox.Focus();
                        }
                        else
                        {
                            session = nextSession;
                            pwdBox.Text = "";
                            totpBox.Text = "";
                            string relaySyncLine = "";
                            try
                            {
                                var ticketRes = await Task.Run(() => PortalRelayTicketManager.RefreshAndSync(tunnelPrefs != null ? tunnelPrefs.RelayPool : null, force: true));
                                if (ticketRes != null)
                                {
                                    if (tunnelPrefs != null) tunnelPrefs.Save();
                                    relaySyncLine = "\r\n官方中转已鉴权激活（可用节点：" + ticketRes.Nodes.Count + " 个）。";
                                    var pri = tunnelPrefs != null ? tunnelPrefs.RelayPool.ActivePrimary() : null;
                                    string devCode = tunnelIdentity != null ? DeviceDigits(tunnelIdentity.Fingerprint) : "";
                                    string pw = tunnelPrefs != null ? (tunnelPrefs.AccessPassword ?? "") : "";
                                    if (pri != null && pw.Length >= 4)
                                        await Task.Run(() => PangduStreamHostBridge.EnsureRunning(devCode, pw, pri, restartIfChanged: true));
                                    if (!String.IsNullOrEmpty(devCode))
                                    {
                                        var addrs = LanNetwork.PreferredLanAddresses();
                                        var v4s = new System.Collections.Generic.List<string>();
                                        var v6s = new System.Collections.Generic.List<string>();
                                        for (int ai = 0; ai < addrs.Count; ai++)
                                        {
                                            string v = addrs[ai].Value;
                                            if (v.Contains(":")) { if (v6s.Count < 6) v6s.Add(v); }
                                            else { if (v4s.Count < 8) v4s.Add(v); }
                                        }
                                        string meshSnap = LanNetwork.BestMeshAddress();
                                        string hostIdSnap = tunnelIdentity != null ? (tunnelIdentity.Fingerprint ?? "") : "";
                                        bool hbSent = await Task.Run(() => PortalRelayTicketManager.ReportHeartbeatIfDue(
                                            devCode, Environment.MachineName, v4s.ToArray(), v6s.ToArray(),
                                            meshSnap, 21128, 21120, hostIdSnap, WindowsRelease.CurrentName, force: true));
                                        if (hbSent) relaySyncLine += "\r\n本机已同步到账号设备列表，手机登录同账号可直接发现。";
                                    }
                                }
                            }
                            catch { }
                            var check = await Task.Run(() => betaClient.CheckBeta(WindowsRelease.CurrentBatch));
                            try { latestStable = await Task.Run(() => betaClient.FetchWindowsStableRelease(srv)); } catch { latestStable = null; }
                            try { latestApp = await Task.Run(() => betaClient.FetchMyApplication()); } catch { latestApp = null; }
                            if (dlg.IsDisposed) return;
                            session = betaClient.LoadSession();
                            latestBeta = check.Release;
                            string updLine;
                            if (check.UpdateAvailable && check.Release != null && check.Release.VersionCode > WindowsRelease.CurrentBatch)
                                updLine = "登录成功！发现管理员下发的内测更新 " + check.Release.VersionName + "（第 " + check.Release.VersionCode + " 批），点「一键更新重启」即可直接升级。\r\n\r\n" + check.Release.Notes;
                            else if (latestStable != null && latestStable.Batch > WindowsRelease.CurrentBatch)
                                updLine = "登录成功！发现官网正式版更新 v" + latestStable.Version + "（第 " + latestStable.Batch + " 批），点「一键更新重启」即可直接升级。\r\n\r\n" + latestStable.Notes;
                            else
                                updLine = "登录成功！当前桌面端（第 " + WindowsRelease.CurrentBatch + " 批）已是最新版本。";
                            infoBox.Text = updLine + relaySyncLine + formatAppNote();
                        }
                    }
                    catch (Exception ex) { if (!dlg.IsDisposed) infoBox.Text = ex.Message; }
                    finally { busy = false; if (!dlg.IsDisposed) refreshUi(); }
                };

                applyBtn.Click += async delegate {
                    if (busy) return;
                    busy = true; refreshUi();
                    infoBox.Text = "正在向管理员提交内测申请…";
                    try
                    {
                        string reason = reasonBox.Text;
                        string osInfo = "Windows " + Environment.OSVersion.Version.ToString() + " (" + Environment.MachineName + ")";
                        latestApp = await Task.Run(() => betaClient.ApplyForBeta("windows", osInfo, reason));
                        if (dlg.IsDisposed) return;
                        reasonBox.Text = "";
                        infoBox.Text = "内测申请已提交（状态：待管理员审核）。\r\n管理员批准并发送 Windows 内测包后，点击「检查内测包」即可校验 SHA-256 下载。";
                    }
                    catch (Exception ex) { if (!dlg.IsDisposed) infoBox.Text = ex.Message; }
                    finally { busy = false; if (!dlg.IsDisposed) refreshUi(); }
                };

                checkBtn.Click += async delegate {
                    if (busy) return;
                    busy = true; refreshUi();
                    infoBox.Text = "正在检查官网正式版与内测通道更新…";
                    try
                    {
                        string srv = serverBox.Text;
                        latestStable = null;
                        latestBeta = null;
                        try { latestStable = await Task.Run(() => betaClient.FetchWindowsStableRelease(srv)); } catch { latestStable = null; }
                        PortalBetaCheckResult check = null;
                        if (session != null && session.IsSignedIn)
                        {
                            try { check = await Task.Run(() => betaClient.CheckBeta(WindowsRelease.CurrentBatch)); } catch { check = null; }
                            try { latestApp = await Task.Run(() => betaClient.FetchMyApplication()); } catch { }
                        }
                        if (dlg.IsDisposed) return;
                        session = betaClient.LoadSession();
                        latestBeta = check != null ? check.Release : null;

                        int betaCode = (check != null && check.UpdateAvailable && latestBeta != null) ? latestBeta.VersionCode : 0;
                        int stableCode = latestStable != null ? latestStable.Batch : 0;

                        if (betaCode > WindowsRelease.CurrentBatch && betaCode >= stableCode)
                        {
                            string mb = latestBeta.SizeBytes > 0 ? " · " + (latestBeta.SizeBytes / 1048576.0).ToString("0.00") + " MB" : "";
                            infoBox.Text = (latestBeta.Forced ? "【重点内测更新】" : "【内测通道新版本】") +
                                latestBeta.VersionName + "（第 " + latestBeta.VersionCode + " 批" + mb + "）\r\n" +
                                "SHA-256: " + latestBeta.Sha256 + "\r\n点击「一键更新重启」自动校验并热更新，无需去官网下载。\r\n\r\n" +
                                latestBeta.Notes + formatAppNote();
                        }
                        else if (stableCode > WindowsRelease.CurrentBatch)
                        {
                            string mb = latestStable.SizeBytes > 0 ? " · " + (latestStable.SizeBytes / 1048576.0).ToString("0.00") + " MB" : "";
                            infoBox.Text = "【官网正式版新版本】v" + latestStable.Version + "（第 " + latestStable.Batch + " 批" + mb + "）\r\n" +
                                "SHA-256: " + latestStable.Sha256 + "\r\n点击「一键更新重启」自动校验并热更新，无需去官网下载。\r\n\r\n" +
                                latestStable.Notes + formatAppNote();
                        }
                        else if (latestBeta != null || latestStable != null)
                        {
                            string verDesc = latestBeta != null
                                ? ("内测版 " + latestBeta.VersionName + "（第 " + latestBeta.VersionCode + " 批）")
                                : ("官网正式版 v" + latestStable.Version + "（第 " + latestStable.Batch + " 批）");
                            infoBox.Text = "当前桌面端（第 " + WindowsRelease.CurrentBatch + " 批）已是最新，服务器当前最新为：" + verDesc + "。" + formatAppNote();
                        }
                        else
                        {
                            infoBox.Text = "暂时无法获取更新清单，请检查网络或确认服务器地址（https://portal.example.com/pangdu）。" + formatAppNote();
                        }
                    }
                    catch (Exception ex) { if (!dlg.IsDisposed) infoBox.Text = ex.Message; }
                    finally { busy = false; if (!dlg.IsDisposed) refreshUi(); }
                };

                downloadBtn.Click += async delegate {
                    if (busy || !hasAnyUpdate()) return;
                    bool useBeta = latestBeta != null && latestBeta.VersionCode > WindowsRelease.CurrentBatch
                        && (latestStable == null || latestBeta.VersionCode >= latestStable.Batch);
                    string label = useBeta
                        ? ("内测版 " + latestBeta.VersionName + "（第 " + latestBeta.VersionCode + " 批）")
                        : ("正式版 v" + latestStable.Version + "（第 " + latestStable.Batch + " 批）");
                    string fileName = useBeta
                        ? (String.IsNullOrWhiteSpace(latestBeta.FileName) ? "pangdu-windows-" + latestBeta.VersionName + ".zip" : latestBeta.FileName)
                        : latestStable.FileName;
                    string tempZip = Path.Combine(Path.GetTempPath(), "pangdu-dl-" + Guid.NewGuid().ToString("N").Substring(0, 10) + "-" + fileName);

                    busy = true; refreshUi();
                    infoBox.Text = "正在下载 " + label + " 并校验 SHA-256，请稍候…";
                    try
                    {
                        if (useBeta)
                            await Task.Run(() => betaClient.DownloadVerifiedBeta(latestBeta, tempZip));
                        else
                            await Task.Run(() => betaClient.DownloadVerifiedZip(latestStable.Url, false, latestStable.Sha256, latestStable.SizeBytes, tempZip));
                        if (dlg.IsDisposed) return;

                        var choice = MessageBox.Show(dlg,
                            label + " 已下载并通过 SHA-256 安全校验！\n\n点击「是」立即自动覆盖更新并重启胖嘟桌面端；\n点击「否」改用另存 ZIP 手动解压。",
                            "胖嘟一键更新", MessageBoxButtons.YesNoCancel, MessageBoxIcon.Information);
                        if (choice == DialogResult.Yes)
                        {
                            infoBox.Text = "正在自动解压并准备重启到 " + label + "…";
                            PortalBetaClient.ApplyVerifiedZipUpdateAndRestart(tempZip);
                            dlg.DialogResult = DialogResult.OK;
                            dlg.Close();
                            Application.Exit();
                            return;
                        }
                        else if (choice == DialogResult.No)
                        {
                            using (var picker = new SaveFileDialog { FileName = fileName, Filter = "ZIP 压缩包|*.zip|所有文件|*.*", OverwritePrompt = true })
                            {
                                if (picker.ShowDialog(dlg) == DialogResult.OK)
                                {
                                    if (File.Exists(picker.FileName)) File.Delete(picker.FileName);
                                    File.Move(tempZip, picker.FileName);
                                    infoBox.Text = label + " 已保存到：\r\n" + picker.FileName;
                                }
                                else
                                {
                                    try { if (File.Exists(tempZip)) File.Delete(tempZip); } catch { }
                                    infoBox.Text = "已取消保存更新包。";
                                }
                            }
                        }
                        else
                        {
                            try { if (File.Exists(tempZip)) File.Delete(tempZip); } catch { }
                            infoBox.Text = "已取消本次更新。";
                        }
                    }
                    catch (Exception ex)
                    {
                        try { if (File.Exists(tempZip)) File.Delete(tempZip); } catch { }
                        if (!dlg.IsDisposed) infoBox.Text = "下载或自动更新失败：" + ex.Message;
                    }
                    finally { busy = false; if (!dlg.IsDisposed) refreshUi(); }
                };

                logoutBtn.Click += async delegate {
                    if (busy) return;
                    busy = true; refreshUi();
                    try
                    {
                        await Task.Run(() => betaClient.Logout());
                        PortalRelayTicketManager.Clear();
                        if (tunnelPrefs != null)
                        {
                            tunnelPrefs.RelayPool.Nodes = RelayNodePool.CreateDefaultNodes();
                            tunnelPrefs.Save();
                        }
                        if (dlg.IsDisposed) return;
                        session = betaClient.LoadSession();
                        latestBeta = null;
                        latestStable = null;
                        latestApp = null;
                        infoBox.Text = "已退出胖嘟账号。";
                    }
                    finally { busy = false; if (!dlg.IsDisposed) refreshUi(); }
                };

                dlg.ShowDialog(owner);
            }
        }
    }
}
