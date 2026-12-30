using System;
using System.Diagnostics;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Net;
using System.Windows.Forms;

namespace Pangdu.Link
{
    internal sealed partial class PairingWindow
    {
        internal static string DeviceDigits(string fingerprint)
        {
            if (String.IsNullOrEmpty(fingerprint)) return "";
            long seed = Int64.Parse(LanDiscovery.Label(fingerprint).Substring(3,12),
                NumberStyles.AllowHexSpecifier, CultureInfo.InvariantCulture);
            return (100000000L + seed % 900000000L).ToString(CultureInfo.InvariantCulture);
        }
        private HomeSurface home;
        private Control[] advanced;
        private Button backHome;
        private bool helperVerified;
        private Action returnToCheck;

        private bool HasPinnedCode
        {
            get { return local != null && PhoneProof.ValidHost(local.Fingerprint) && image.Image != null; }
        }

        private static int MatchingPhones(string fingerprint)
        {
            var store = PhoneTrust.Current();
            return store.Devices().Count(id => store.Has(id, fingerprint));
        }

        private void CheckConnection()
        {
            DialogResult action;
            using (var guide = ConnectionGuide(LocalInfo.Read, MatchingPhones))
                action = guide.ShowDialog(this);
            // Only follow an explicit selection. The existing dialogs retain their own approvals.
            if (action == DialogResult.Retry) EditConnectionSettings(CheckConnection);
            else if (action == DialogResult.Yes) ManagePhones();
            else if (action == DialogResult.OK) ChooseMonitor();
        }

        // Keep the user's address and port intact. A mapping may intentionally differ from sshd.
        private Control ConnectionField()
        {
            int number;
            try { number = ConnectionCard.ReadPort(port.Text); }
            catch (FormatException) { return port; }
            string primary = Selected(host), backup = Selected(alternate);
            if (primary.Length == 0) return host;
            if (primary == backup) return alternate;
            if (!local.SshRunning || local.ListenerDenied || local.SshListeners == null ||
                local.WaitingForListener || ListenerConfirmed) return null;
            if (!local.SshListeners.Any(ep => ep.Port == number)) return port;
            if (!local.CheckListeners(primary, "", number).Confirmed) return host;
            return backup.Length == 0 ? null : alternate;
        }

        internal void EditConnectionSettings(Action recheck)
        {
            var field = ConnectionField();
            ShowAdvanced(true);
            returnToCheck = recheck;
            backHome.Text = "‹   返回连接检查";
            if (field == null) return;
            ActiveControl = field;
            if (field == port) port.SelectAll();
        }

        private static string SshAdvice(LocalInfo info)
        {
            if (info.ListenerDenied) return "读取权限不足，请联系管理员核对 OpenSSH 服务及监听端口。";
            if (info.SshChanging) return info.Service + "，请等待状态更新，无需重复操作。";
            if (info.Service == "OpenSSH 已暂停") return "点「系统服务」，右键 OpenSSH SSH Server，选择「继续」。";
            if (info.SshRunning) return "登录权限尚未验证。请用本人账号登录。";
            if (info.Service == "OpenSSH 未运行") return "点「系统服务」，右键 OpenSSH SSH Server，选择「启动」。";
            if (info.Service == "未检测到 OpenSSH 服务") return "点「可选功能」，搜索并添加 OpenSSH 服务器，完成后回到这里。";
            return "点「系统服务」核对 OpenSSH SSH Server，必要时联系管理员。";
        }

        private static void OpenSshSettings(IWin32Window owner, bool missing)
        {
            try
            {
                var system = Environment.SystemDirectory;
                var settings = missing
                    ? new ProcessStartInfo("ms-settings:optionalfeatures") { UseShellExecute = true }
                    : new ProcessStartInfo(Path.Combine(system, "mmc.exe"),
                        "\"" + Path.Combine(system, "services.msc") + "\"") { UseShellExecute = false };
                using (Process.Start(settings)) { }
            }
            catch (Exception)
            {
                MessageBox.Show(owner, missing ? "请打开 Windows 设置，搜索「可选功能」，添加 OpenSSH 服务器。" :
                    "请在开始菜单搜索「服务」，找到 OpenSSH SSH Server。", "请手动打开系统设置");
            }
        }

        // Readers are injected so the same page can be tested with no access to a real account.
        internal Form ConnectionGuide(Func<LocalInfo> read, Func<string, int> countPaired,
            PhoneSetup setup = null, bool fromPairing = false, Action<IWin32Window, bool> openSettings = null,
            Timer poll = null, Func<string, bool> confirmHelper = null)
        {
            if (setup == null) setup = PhoneSetup.Current();
            var page = Page("胖嘟远程 · 连接检查", 598);
            if (confirmHelper == null)
                confirmHelper = message => MessageBox.Show(page, message, "准备手机助手",
                    MessageBoxButtons.YesNo, MessageBoxIcon.Question, MessageBoxDefaultButton.Button2) == DialogResult.Yes;
            page.ClientSize = new Size(732, 598);
            page.BackColor = Color.FromArgb(246,247,252);
            page.StartPosition = FormStartPosition.CenterParent;
            var step = Caption(page, "", 24, 16, 80, 29, 10, Purple, true);
            step.Name = "GuideStep";
            step.TextAlign = ContentAlignment.MiddleCenter;
            var title = Caption(page, "", 116, 12, 464, 37, 15, Ink, true);
            title.Name = "GuideTitle";
            var next = Caption(page, "", 24, 49, 560, 28, 9.5F, Muted);
            next.Name = "GuideNext";
            var refresh = ActionButton(page, "刷新检查", 592, 23, 116, false);
            refresh.Name = "GuideRefresh";
            var ok = Color.FromArgb(18,112,84);
            var attention = Color.FromArgb(154,73,16);
            var labels = new[] { "Windows 账号", "OpenSSH", "手机助手", "普通连接码", "同网发现", "跨网找回", "手机配对", "共享桌面" };
            var keys = new[] { "Account","Service","Helper","Code","Lan","Wan","Pair","Share" };
            var values = new Label[labels.Length];
            var details = new Label[labels.Length];
            for (int i=0; i<labels.Length; i++)
            {
                int y = 82 + i*51 + (i >= 4 ? 34 : 0);
                var row = new Panel { Bounds = new Rectangle(24,y,684,50), BackColor = Color.White };
                page.Controls.Add(row);
                Caption(row,labels[i],14,3,116,44,10,Ink,true);
                values[i] = Caption(row,"",134,3,129,44,9.5F,Muted,true);
                values[i].Name = "Check" + keys[i];
                values[i].AutoEllipsis = true;
                details[i] = Caption(row,"",267,2,i == 1 || i == 2 ? 289 : 405,46,9.5F,Muted);
                details[i].Name = "Detail" + keys[i];
            }
            var system = ActionButton(values[1].Parent, "", 562, 7, 112, false);
            system.Name = "GuideSystem";
            var helper = ActionButton(values[2].Parent, "", 562, 7, 112, false);
            helper.Name = "GuideHelper";
            var hostKey = Caption(page,"",36,286,658,33,9.5F,Purple);
            hostKey.Name = "GuideFingerprint";
            var back = ActionButton(page, "返回首页", 24, 541, 128, false);
            back.Name = "GuideBack";
            back.DialogResult = DialogResult.Cancel;
            page.CancelButton = back;
            var waiting = Caption(page, "", 162, 535, 138, 50, 9, Muted);
            waiting.Name = "GuideWaiting";
            waiting.TextAlign = ContentAlignment.MiddleCenter;
            var advancedButton = ActionButton(page, "高级设置", 306, 541, 126, false);
            advancedButton.Name = "GuideAdvanced";
            advancedButton.DialogResult = DialogResult.Retry;
            var pair = ActionButton(page, "配对手机", 444, 541, 126, true);
            pair.Name = "GuidePair";
            pair.DialogResult = DialogResult.Yes;
            var share = ActionButton(page, "共享桌面", 582, 541, 126, false);
            share.DialogResult = DialogResult.OK;
            advancedButton.Visible = share.Visible = pair.Visible = !fromPairing;
            var helperState = HelperState.Unavailable;

            Action<Button> highlight = primary => {
                foreach (var button in new[] { refresh, system, helper, advancedButton, pair, back })
                {
                    button.BackColor = button == primary ? Purple : Color.White;
                    button.ForeColor = button == primary ? Color.White : Purple;
                    button.AccessibleDescription = button == primary ? "当前建议操作" : "";
                }
            };
            Action<int,string,string,Color> show = delegate(int index,string value,string advice,Color color) {
                values[index].Text = value;
                values[index].ForeColor = color;
                values[index].AccessibleName = labels[index] + "，" + value;
                details[index].Text = advice;
            };
            Action update = delegate {
                bool account = !String.IsNullOrWhiteSpace(local.UserName);
                bool ssh = local.SshRunning;
                bool fingerprint = PhoneProof.ValidHost(local.Fingerprint);
                bool ordinary = image.Image != null;
                bool pinned = HasPinnedCode;
                helperState = setup.Check();
                bool installed = helperState == HelperState.Match;
                bool missing = helperState == HelperState.Missing;
                bool manual = account && pinned && ssh && installed;
                bool ready = manual && ListenerConfirmed;
                helperVerified = installed;
                home.Sync();
                string address = Selected(host);
                System.Net.IPAddress parsed;
                bool hostname = address.Length != 0 && !System.Net.IPAddress.TryParse(address, out parsed);
                bool visible = lan != null && lan.State == LanDiscovery.Phase.Published;
                int paired = -1;
                if (fingerprint)
                {
                    try { paired = countPaired(local.Fingerprint); }
                    catch (System.IO.IOException) { }
                    catch (UnauthorizedAccessException) { }
                    catch (System.Text.DecoderFallbackException) { }
                }

                bool absent = local.Service == "未检测到 OpenSSH 服务";
                bool stopped = local.Service == "OpenSSH 未运行";
                bool paused = local.Service == "OpenSSH 已暂停";
                int stage = !account || !ssh ? 1 : !pinned || !ListenerConfirmed ? 2 : 3;
                var field = stage == 2 && (!ordinary || fingerprint) ? ConnectionField() : null;
                step.Text = ready ? "已完成" : stage + " / 3";
                step.AccessibleName = ready ? "本机三步检查已完成" : "第 " + stage + " 步，共 3 步";
                step.BackColor = ready ? Color.FromArgb(225,246,236) : Color.FromArgb(236,231,255);
                step.ForeColor = ready ? ok : Purple;
                title.Text = !account ? "请核对 Windows 账号" :
                    absent ? "添加 OpenSSH 服务器" : stopped ? "启动 OpenSSH 服务" :
                    paused ? "继续 OpenSSH 服务" : local.SshChanging ? "等待服务状态更新" :
                    !ssh ? "核对 OpenSSH 服务状态" : !ordinary ? "请检查连接信息" :
                    !fingerprint ? "尚未读取电脑指纹" :
                    local.WaitingForListener ? "等待 OpenSSH 开始监听" :
                    field == port ? "核对 SSH 端口" : field == host ? "核对首选地址" :
                    field == alternate ? "核对备用地址" : !ListenerConfirmed ? "核对 SSH 监听状态" :
                    !installed ? (missing ? "还需准备手机助手" : "请核对登录目录中的助手") : "本机检查通过";
                next.Text = !account ? "请使用本人的 Windows 账号登录，再刷新检查。" :
                    !ssh ? SshAdvice(local) :
                    fromPairing && field != null ? "返回配对并关闭配对窗口，再到首页「高级设置」核对地址与端口。" :
                    !ordinary ? status.Text.Replace("\n", "，") + "。请在「高级设置」核对。" :
                    !pinned ? "尚未读到 ECDSA 主机公钥。首次启动请稍候，仍无指纹请联系管理员。" :
                    !ListenerConfirmed ? listener.Advice :
                    !installed ? (missing ? "点「准备助手」，确认将当前程序复制到本人的默认 SSH 登录目录。" :
                        "点「查看详情」核对位置。处理后请刷新检查。") :
                    fromPairing ? "请返回配对，生成配对码后用手机扫码。尚未验证网络和登录权限。" :
                    paired > 0 ? "已配对的手机可直接选择电脑登录。新增手机才需配对。尚未验证网络和登录权限。" :
                    "两端连同一可信网络，点「配对手机」生成配对码。尚未验证网络和登录权限。";
                title.ForeColor = ready ? Ink : attention;
                hostKey.Text = fingerprint ? "本机 SSH 指纹     " + local.Fingerprint :
                    "暂时无法核对本机 SSH 指纹，请先检查 OpenSSH 配置。";
                show(0, account ? local.UserName : "未读取", account ?
                    "手机登录用此用户名。普通扫码会自动填入。" : "登录本人账号，点「刷新检查」重新读取。", account ? ok : attention);
                show(1, listener != null ? listener.Label : ssh ? "服务运行中" : local.Service == "OpenSSH 未运行" ? "未运行" :
                    local.SshChanging || local.Service == "OpenSSH 已暂停" ? local.Service.Substring("OpenSSH ".Length) :
                    local.Service == "未检测到 OpenSSH 服务" ? "未检测到服务" : "状态未知",
                    absent ? "请选择服务器。安装会新增入站规则，请与管理员核对，仅限可信网络。" :
                    stopped || paused ? "仅打开系统服务。完成操作后返回此窗口，助手会自动复查。" :
                    listener != null ? listener.Detail : SshAdvice(local), ListenerConfirmed ? ok : attention);
                system.Text = absent ? "可选功能" : "系统服务";
                system.Enabled = true;
                show(2, installed ? "同版已核对" : missing ? "尚未复制" :
                    helperState == HelperState.Conflict ? "文件不同" : helperState == HelperState.Unsafe ? "路径或权限异常" :
                    helperState == HelperState.Unsupported ? "需独立助手" : "无法核对",
                    installed ? "默认登录目录与当前助手版本一致。自定义目录需另行核对。" :
                    missing ? "配对、互传和电脑 AI 需要助手。普通 SSH 终端可单独使用。" :
                    helperState == HelperState.Conflict ? "已保留同名文件。先核对来源并移走旧文件，再刷新检查。" :
                    helperState == HelperState.Unsupported ? "请从桌面包打开独立的 pangdu-link.exe 进行检查。" :
                    "请检查本机目录、链接和读写权限，再刷新检查。", installed ? ok : attention);
                helper.Text = missing ? "准备助手" : "查看详情";
                helper.Enabled = account;
                show(3, pinned ? "已包含 SSH 指纹" : ordinary ? "未包含指纹" : "暂不可用",
                    pinned ? "扫码只保存电脑信息。指纹不一致时请停止登录。" :
                    ordinary ? "未读到 ECDSA 公钥。请确认服务已配置，再刷新检查。" :
                    status.Text.Replace("\n","，") + "。可在「高级设置」检查地址与端口。", pinned ? ok : attention);
                show(4, visible ? "已开启" : lan == null ? "未开启" : lanToggle.Text, address.Length == 0 ?
                    "先连接 Wi-Fi 或网线，再刷新本机地址。" :
                    hostname ? "当前使用主机名，手机需能解析。也可在高级设置选 IP 地址。" :
                    visible ? "在手机上输入首页九位设备码，核对电脑身份后登录。" :
                    "普通扫码无需开启。用设备码查找时，在首页点「允许同网发现」。", visible ? ok : Muted);
                bool publishing = presence != null && presence.Active;
                show(5, publishing ? (presence.Stopping ? "正在停止" : presence.Retrying ? "重试中" : "已开启发布") : "未开启",
                    "在「配对手机 → 自建地址簿」找回地址。仍需直连。", Purple);
                show(6, paired < 0 ? "待核对" : paired == 0 ? "未配对" : "已配对 " + paired + " 台",
                    paired < 0 && fingerprint ? "无法读取配对记录，请在「配对手机」检查或刷新重试。" :
                    !fingerprint ? "读取本机指纹后才能检查已配对的手机。" :
                    paired > 0 ? "可在「配对手机」查看或撤销。每次连接仍需通过 SSH 登录。" :
                    "如需传文件，用手机扫单独生成的配对码，核对手机标识后批准。", paired > 0 ? ok : Muted);
                show(7, IsTunnelPrimary && NativeRemoteBridge.IsHostRunning() ? "原生 60FPS 引擎运行中" : "尚未开启",
                    "唯一原生 60FPS + 音频 P2P 引擎（已永久移除 JPEG）。", Muted);
                // An external port mapping or a name only the phone resolves may still work.
                share.Enabled = manual;
                back.Text = fromPairing ? "返回配对" : ready && paired == 0 ? "回首页扫码" : "返回首页";
                highlight(!account || local.SshChanging ? refresh : !ssh ? system :
                    stage == 2 ? (field == null ? refresh : fromPairing ? back : advancedButton) :
                    !installed ? helper : fromPairing || paired > 0 ? back : pair);
            };
            // Watch only the visible setup flow. A settings launch is never proof that the
            // service is present, running or reachable. Unchanged polls do not recopy or hash files.
            if (poll == null) poll = new Timer();
            poll.Interval = 3000;
            int remaining = 0;
            string observedService = null, observedKey = null;
            IPEndPoint[] observedListeners = null;
            bool observedDenied = false;
            Action observe = delegate {
                observedService = local.Service;
                observedKey = local.Fingerprint;
                observedListeners = local.SshListeners;
                observedDenied = local.ListenerDenied;
            };
            bool checkOnReturn = false;
            Action stopWaiting = delegate {
                poll.Stop();
                remaining = 0;
                waiting.Text = "";
            };
            Action startWaiting = delegate {
                observe();
                remaining = 40;
                waiting.Text = "每 3 秒自动检查\n最多 2 分钟";
                poll.Start();
            };
            Action<bool> reload = delegate(bool automatic) {
                try
                {
                    var current = read();
                    if (current == null) throw new IOException();
                    if (automatic && current.Service == observedService && current.Fingerprint == observedKey &&
                        current.ListenerDenied == observedDenied && (current.SshListeners == observedListeners ||
                        (current.SshListeners != null && observedListeners != null &&
                         current.SshListeners.SequenceEqual(observedListeners)))) return;
                    Bind(current);
                    diagnostics.Add(DesktopEvent.Refreshed);
                    update();
                    bool settling = local.SshChanging || local.WaitingForListener ||
                        (local.SshRunning && !PhoneProof.ValidHost(local.Fingerprint));
                    if (!settling) stopWaiting();
                    else if (!automatic) startWaiting();
                    else observe();
                }
                catch (Exception)
                {
                    stopWaiting();
                    step.Text = "待复查";
                    step.AccessibleName = "刷新未完成，请重试";
                    step.BackColor = Color.FromArgb(236,231,255);
                    step.ForeColor = Purple;
                    highlight(refresh);
                    title.Text = "刷新未完成";
                    title.ForeColor = attention;
                    next.Text = "以下保留上次检查结果。请核对本机账号和网络后重试。";
                    share.Enabled = system.Enabled = helper.Enabled = false;
                    back.Text = fromPairing ? "返回配对" : "返回首页";
                    helperVerified = false;
                    home.Sync();
                }
            };
            poll.Tick += delegate {
                if (remaining <= 0) return;
                --remaining;
                reload(true);
                if (remaining == 0 && poll.Enabled)
                {
                    stopWaiting();
                    waiting.Text = "自动检查已结束\n可点「刷新检查」";
                }
            };
            page.FormClosed += delegate { stopWaiting(); };
            page.Disposed += delegate { poll.Dispose(); };
            refresh.Click += delegate { reload(false); };
            page.Shown += delegate { reload(false); };
            page.Activated += delegate {
                if (!checkOnReturn) return;
                checkOnReturn = false;
                reload(false);
                if (system.Enabled && !local.SshRunning && !poll.Enabled) startWaiting();
            };
            system.Click += delegate {
                bool missing = local.Service == "未检测到 OpenSSH 服务";
                checkOnReturn = true;
                startWaiting();
                if (openSettings == null) OpenSshSettings(page, missing);
                else openSettings(page, missing);
            };
            helper.Click += delegate {
                if (helperState != HelperState.Missing)
                {
                    MessageBox.Show(page, details[2].Text + "\n\n当前程序\n" + Application.ExecutablePath +
                        "\n\n默认登录目录中的助手\n" + setup.Destination +
                        "\n\n手机从 SSH 登录后的初始目录调用 .\\pangdu-link.exe。请只使用本人账号和可信程序。",
                        "手机助手 · " + values[2].Text);
                    return;
                }
                stopWaiting();
                var result = setup.Check(confirmHelper);
                reload(false);
                if (result == HelperState.Unavailable)
                    MessageBox.Show(page, "无法完成复制或校验。请检查磁盘空间和用户目录权限，关闭占用文件的程序后刷新重试。",
                        "助手尚未就绪");
            };
            update();
            return page;
        }

        internal void ShowAdvanced(bool show)
        {
            SuspendLayout();
            returnToCheck = null;
            backHome.Text = "‹   返回连接首页";
            foreach (Control view in advanced) view.Visible=show;
            if (modernShell != null)
            {
                modernShell.Visible = !show;
                home.Visible = false;
            }
            else
            {
                home.Visible = !show;
            }
            backHome.Visible=show;
            if(show) {
                backHome.BringToFront();
                backHome.Focus();
            } else if (modernShell != null) {
                modernShell.BringToFront();
                modernShell.SyncAll();
                modernShell.Focus();
            } else {
                home.BringToFront();
                home.Invalidate();
                home.Focus();
            }
            ResumeLayout(true);
        }

        private void BuildHome()
        {
            advanced=Controls.Cast<Control>().ToArray();
            // In the secondary view the original settings controls remain keyboard accessible.
            foreach (var c in advanced.OfType<Label>().Where(v=>v.Top<80)) c.Text="";
            backHome=ActionButton(this,"‹   返回连接首页",25,25,173,false);
            backHome.Click+=delegate{
                Action resume = returnToCheck;
                ShowAdvanced(false);
                if (resume != null) resume();
            };
            home=new HomeSurface(this) { Dock=DockStyle.Fill, Name="DeviceHome",
                AccessibleName="胖嘟远程连接", TabStop=true };
            Controls.Add(home);
            lanToggle.TextChanged+=delegate{home.Sync();};
            lanToggle.EnabledChanged+=delegate{home.Sync();};
            running.TextChanged+=delegate{home.Invalidate();};
            ShowAdvanced(false);
        }

        private sealed class HomeSurface:UserControl
        {
            private readonly PairingWindow app;
            private readonly Tile discover, copy, check;
            private static readonly Color Canvas=Color.FromArgb(246,247,252);
            private static readonly Color TextColor=Color.FromArgb(33,32,59);
            private static readonly Color Lilac=Color.FromArgb(234,229,255);

            internal HomeSurface(PairingWindow owner)
            {
                app=owner;
                Size=new Size(812,596);
                BackColor=Canvas;
                DoubleBuffered=true;
                AutoScaleMode=AutoScaleMode.None;
                check=Add(508,22,134,40,"连接检查","",10,delegate{
                    if(app.IsTunnelPrimary) app.ShowTunnel();
                    else app.CheckConnection();
                });
                Add(647,22,129,39,"高级设置","",7,delegate{app.ShowAdvanced(true);});
                discover=Add(57,286,163,44,"允许同网发现","",1,delegate{
                    if(app.IsTunnelPrimary) app.ShowTunnel();
                    else app.ToggleDiscovery();
                });
                copy=Add(365,175,58,39,"复制","",8,delegate{
                    var fp = app.IsTunnelPrimary ? app.tunnelIdentity.Fingerprint : app.local.Fingerprint;
                    var code=DeviceDigits(fp);
                    if(code.Length==0)return;
                    try {
                        Clipboard.SetText(code);
                        copy.Text="已复制"; copy.Invalidate();
                        var timer=new Timer{Interval=1800};
                        timer.Tick+=delegate {timer.Dispose(); if(!copy.IsDisposed){copy.Text="复制";copy.Invalidate();}};
                        timer.Start();
                    } catch(System.Runtime.InteropServices.ExternalException) {
                        MessageBox.Show(app,"剪贴板暂时不可用，请手动输入设备码。","复制设备码");
                    }
                });
                Add(231,286,150,44,"配对手机","",2,delegate{
                    if(app.IsTunnelPrimary) app.ShowTunnel();
                    else app.ManagePhones();
                });
                Add(392,286,146,44,"直连与中继","",2,delegate{app.ShowTunnel();});
                Add(34,412,177,100,"共享桌面","选择显示器",3,delegate{app.ChooseMonitor();});
                Add(223,412,177,100,"文件互传","发送或接收",4,delegate{app.ShowFileTransfer();});
                Add(412,412,177,100,"本机终端","继续上次工作",5,delegate{app.ShowDesktopConsole();});
                Add(601,412,177,100,"智能体会话","连接电脑工具",6,delegate{app.ShowAgents();});
                Add(32,535,137,36,"会话动态","",9,delegate{app.ReturnToSession();});
                Add(656,535,122,36,"使用指南","",9,delegate{
                    using(var guide=Welcome(false))guide.ShowDialog(app);
                });
                Sync();
            }
            internal void Sync(){
                if(IsDisposed)return;
                if(app.IsTunnelPrimary){
                    bool directOk = app.tunnelService.DirectRunning;
                    bool relayOk = app.tunnelService.RelayConnected;
                    check.Text = "连接状态";
                    check.Ready = directOk || relayOk;
                    check.Note = directOk ? "免配置直连就绪" : "待开启直连";
                    check.AccessibleDescription = check.Note;
                    discover.Enabled = true;
                    discover.Text = "免配置扫码配对";
                    copy.Enabled = true;
                    AccessibleDescription = "胖嘟免配置直连助手 · " + Environment.MachineName + " · 本机设备码 " + DeviceDigits(app.tunnelIdentity.Fingerprint);
                    Invalidate(true);
                    return;
                }
                bool ok=app.HasPinnedCode;
                check.Text="连接检查";
                check.Ready=ok && app.local.SshRunning && app.ListenerConfirmed && app.helperVerified;
                check.Note=check.Ready ? "本机检查通过，尚未验证登录" : "待检查";
                check.AccessibleDescription=check.Note;
                discover.Enabled=app.lanToggle.Enabled && ((ok && app.local.SshRunning)||app.lan!=null);
                discover.Text=app.lanToggle.Text;
                copy.Enabled=ok;
                AccessibleDescription=(app.local==null?"":"Windows 用户名 "+app.local.UserName+" · "+app.local.Service+" · ")+
                    (ok?"本机设备码 "+DeviceDigits(app.local.Fingerprint):"需要配置连接");
                Invalidate(true);
            }
            private Tile Add(int x,int y,int w,int h,string name,string desc,int kind,Action action)
            {
                var baseRect=new Rectangle(x,y,w,h);
                var tile=new Tile{Bounds=baseRect,DesignBounds=baseRect,Text=name,Note=desc,Kind=kind,Cursor=Cursors.Hand,
                    FlatStyle=FlatStyle.Flat,BackColor=Canvas,AccessibleDescription=desc,TabStop=true};
                tile.Click+=delegate{action();};
                Controls.Add(tile);
                return tile;
            }
            protected override void OnResize(EventArgs e)
            {
                base.OnResize(e);
                if(Width<=0||Height<=0)return;
                float sx=Width/812f, sy=Height/596f;
                foreach(var c in Controls.OfType<Tile>())
                {
                    var r=c.DesignBounds;
                    c.Bounds=new Rectangle(
                        (int)Math.Round(r.X*sx), (int)Math.Round(r.Y*sy),
                        Math.Max(1,(int)Math.Round(r.Width*sx)), Math.Max(1,(int)Math.Round(r.Height*sy)));
                }
            }
            private static GraphicsPath Round(Rectangle rect,int r){
                var p=new GraphicsPath();int d=r*2;
                p.AddArc(rect.X,rect.Y,d,d,180,90);p.AddArc(rect.Right-d,rect.Y,d,d,270,90);
                p.AddArc(rect.Right-d,rect.Bottom-d,d,d,0,90);p.AddArc(rect.X,rect.Bottom-d,d,d,90,90);
                p.CloseFigure();return p;
            }
            private static void Box(Graphics g,Color c,int x,int y,int w,int h,int r){
                using(var p=Round(new Rectangle(x,y,w,h),r))
                using(var b=new SolidBrush(c))g.FillPath(b,p);
            }
            private static void Txt(Graphics g,string value,int x,int y,int w,int h,float size,Color c,
                bool bold=false,bool center=false,string face="Microsoft YaHei UI")
            {
                using(var f=new Font(face,size,bold?FontStyle.Bold:FontStyle.Regular,GraphicsUnit.Pixel))
                using(var brush=new SolidBrush(c))
                using(var fmt=new StringFormat{LineAlignment=StringAlignment.Center,Alignment=center?StringAlignment.Center:StringAlignment.Near,
                    Trimming=StringTrimming.EllipsisCharacter,FormatFlags=StringFormatFlags.NoWrap})
                    g.DrawString(value,f,brush,new RectangleF(x,y,w,h),fmt);
            }
            private static void Lines(Graphics g,Color color,int icon,int x,int y){
                using(var p=new Pen(color,2f){StartCap=LineCap.Round,EndCap=LineCap.Round,LineJoin=LineJoin.Round}){
                    var s=g.Save();g.TranslateTransform(x,y);
                    if(icon==3) {
                        using(var shape=Round(new Rectangle(0,0,22,15),3))g.DrawPath(p,shape);
                        g.DrawLine(p,11,15,11,20);g.DrawLine(p,6,20,16,20);
                    } else if(icon==4) {
                        g.DrawLines(p,new[]{new Point(1,6),new Point(20,6),new Point(15,1)});
                        g.DrawLines(p,new[]{new Point(21,15),new Point(2,15),new Point(7,20)});
                    } else if(icon==5) {
                        g.DrawLines(p,new[]{new Point(2,3),new Point(9,10),new Point(2,17)});
                        g.DrawLine(p,12,17,21,17);
                    } else if(icon==6){
                        g.DrawPolygon(p,new[]{new Point(10,0),new Point(13,7),new Point(20,10),new Point(13,13),
                            new Point(10,20),new Point(7,13),new Point(0,10),new Point(7,7)});
                        g.DrawLine(p,20,0,20,4);g.DrawLine(p,18,2,22,2);
                    }
                    g.Restore(s);
                }
            }
            private sealed class Tile:Button
            {
                internal Rectangle DesignBounds;
                internal int Kind;
                internal string Note;
                internal bool Ready;
                protected override void OnPaint(PaintEventArgs e)
                {
                    var g=e.Graphics;
                    g.SmoothingMode=SmoothingMode.AntiAlias;
                    g.TextRenderingHint=System.Drawing.Text.TextRenderingHint.AntiAliasGridFit;
                    float sx=DesignBounds.Width>0?(float)Width/DesignBounds.Width:1f;
                    float sy=DesignBounds.Height>0?(float)Height/DesignBounds.Height:1f;
                    g.ScaleTransform(sx,sy);
                    int dw=DesignBounds.Width>0?DesignBounds.Width:Width;
                    int dh=DesignBounds.Height>0?DesignBounds.Height:Height;
                    bool over=Visible&&Enabled&&ClientRectangle.Contains(PointToClient(Cursor.Position));
                    bool tile=Kind>=3&&Kind<=6;
                    var bg=Kind==1?Color.White:Kind==2||Kind==8?Color.FromArgb(102,77,195):
                        Kind==10?Lilac:tile?Color.White:Canvas;
                    var fg=Kind==2||Kind==8?Color.White:Kind==1?Purple:TextColor;
                    if(over)bg=Kind==2||Kind==8?Color.FromArgb(124,100,231):Lilac;
                    if(Kind==1||Kind==2||Kind==8){
                        // The parent paints the same gradient behind rounded children.
                        var s=g.Save();g.TranslateTransform(-DesignBounds.X,-DesignBounds.Y);Gradient(g);g.Restore(s);
                    }else g.Clear(Canvas);
                    Box(g,bg,0,0,dw-1,dh-1,tile?16:10);
                    if(tile){
                        Lines(g,Purple,Kind,18,15);
                        Txt(g,Text,15,42,dw-25,26,16,TextColor,true);
                        Txt(g,Note,15,67,dw-25,22,13,Muted);
                        Txt(g,"›",dw-33,8,19,32,23,Muted,false,true,"Segoe UI");
                    }else if(Kind==10){
                        Box(g,Ready?Color.FromArgb(25,150,99):Color.FromArgb(201,101,24),16,16,8,8,4);
                        Txt(g,Text+"  ›",30,0,91,dh,14,Purple,true,true);
                    }else Txt(g,Text,0,0,dw,dh,Kind==8?12:14,Enabled?fg:Muted,Kind==1||Kind==2,true);
                    if(Focused&&ShowFocusCues)ControlPaint.DrawFocusRectangle(g,new Rectangle(5,5,dw-10,dh-10));
                }
            }
            private static void Gradient(Graphics g)
            {
                var rect=new Rectangle(33,91,745,273);
                using(var path=Round(rect,24))
                using(var brush=new LinearGradientBrush(rect,Color.FromArgb(53,32,121),Color.FromArgb(124,84,228),17f)){
                    var state=g.Save();g.SetClip(path,CombineMode.Intersect);
                    g.FillRectangle(brush,rect);
                    using(var line=new Pen(Color.FromArgb(19,244,236,255),1.3f))
                        for(int i=0;i<21;i++)g.DrawBezier(line,285+i*5,395,545+i,370-i*4,397+i*5,87,642+i*3,38);
                    g.Restore(state);
                }
            }
            protected override void OnPaint(PaintEventArgs e)
            {
                base.OnPaint(e);
                var g=e.Graphics;
                g.SmoothingMode=SmoothingMode.AntiAlias;
                g.TextRenderingHint=System.Drawing.Text.TextRenderingHint.AntiAliasGridFit;
                g.ScaleTransform(Width/812f,Height/596f);
                Box(g,Purple,34,21,42,42,13);
                using(var pen=new Pen(Color.White,3.5f){StartCap=LineCap.Round,EndCap=LineCap.Round}){
                    g.DrawLine(pen,48,53,48,34);g.DrawArc(pen,42,31,18,17,222,264);
                    g.DrawLine(pen,57,53,64,46);
                }
                Txt(g,"胖嘟远程",86,17,125,49,21,TextColor,true);
                if(app.IsTunnelPrimary){
                    string lanIp = LanNetwork.BestLanAddress();
                    bool directOk = app.tunnelService.DirectRunning;
                    bool relayOk = app.tunnelService.RelayConnected;
                    int paired = 0;
                    try { paired = MatchingPhones(app.tunnelIdentity.Fingerprint); } catch { }
                    Txt(g, Environment.MachineName + " · 免配置加密模式", 214, 13, 286, 28, 14, TextColor, true);
                    string netSummary = (directOk ? ("直连 " + (lanIp.Length > 0 ? lanIp : "就绪") + ":" + app.tunnelService.BoundPort) : "直连未开")
                        + " · " + (relayOk ? "跨网中继在线" : app.tunnelService.RelayEnabled ? "中继连接中" : "中继未开");
                    Txt(g, netSummary, 214, 41, 286, 24, 12, directOk || relayOk ? Color.FromArgb(18, 128, 86) : Muted);
                    Gradient(g);
                    Txt(g,"本机免配置设备码",55,116,148,30,15,Lilac,true);
                    Box(g, directOk || relayOk ? Color.FromArgb(93,238,186) : Color.FromArgb(186,173,229), 208, 128, 8, 8, 4);
                    Txt(g, directOk ? "同网/热点自动发现中 · 免 OpenSSH" : "点下方开启直连或中继", 222, 116, 310, 30, 12.5F, Lilac);
                    var code = DeviceDigits(app.tunnelIdentity.Fingerprint);
                    Txt(g, code.Substring(0,3)+" "+code.Substring(3,3)+" "+code.Substring(6), 53, 152, 310, 78, 44, Color.White, true, false, "Segoe UI");
                    Txt(g, paired > 0
                        ? ("已授权 " + paired + " 台手机 · 同网/热点/跨网均可免密直接连接")
                        : "点下方「免配置扫码配对」用手机扫一扫，无需 OpenSSH 或密码", 55, 232, 480, 34, 13.5F, Lilac);
                    Box(g,Color.White,551,110,202,203,17);
                    var tqr = app.tunnelHomeQr;
                    if(tqr!=null){
                        var saved=g.Save();g.InterpolationMode=InterpolationMode.NearestNeighbor;
                        g.PixelOffsetMode=PixelOffsetMode.Half;
                        g.DrawImage(tqr,new Rectangle(555,114,194,194));
                        g.Restore(saved);
                    }else Txt(g,"正在生成二维码",551,110,202,203,14,Muted,false,true);
                    Txt(g,"免配置连接码 · 点左侧配对码绑定",536,315,232,39,12.5F,Color.White,false,true);
                    Txt(g,"常用功能",34,373,200,36,16,TextColor,true);
                    Txt(g,"端到端加密 · 传统 OpenSSH 在高级设置",480,372,298,38,12.5F,Muted,false,true);
                    Txt(g,app.running.Text.StartsWith("托管中")?"电脑上有任务正在运行":(paired > 0 ? "已配对 " + paired + " 台手机（点「直连与中继」管理或撤权）" : ""),177,532,470,41,12.5F,Muted,false,true);
                    return;
                }
                Txt(g,"Windows 用户名   "+app.user.Text,214,13,284,30,15,TextColor,true);
                Txt(g,app.local==null?"正在读取 OpenSSH 状态":app.local.Service,214,42,284,25,13,
                    app.local!=null && app.local.SshRunning?Muted:Color.FromArgb(157,72,22));
                bool valid=app.HasPinnedCode;
                bool live=app.lan!=null && app.lan.State==LanDiscovery.Phase.Published;
                Gradient(g);
                Txt(g,"本机设备码",55,119,110,31,16,Lilac,true);
                Box(g,live?Color.FromArgb(93,238,186):Color.FromArgb(186,173,229),168,131,7,7,3);
                Txt(g,live?"同网可见":app.lan==null?"同网发现已关闭":app.lanToggle.Text,181,119,230,31,13,Lilac);
                if(valid){
                    var code=DeviceDigits(app.local.Fingerprint);
                    Txt(g,code.Substring(0,3)+" "+code.Substring(3,3)+" "+code.Substring(6),53,153,343,84,48,Color.White,true,false,"Segoe UI");
                }else Txt(g,"等待电脑配置",53,163,302,66,31,Color.White,true);
                Txt(g,!valid?"点上方「连接检查」，查看缺少的条件与下一步":
                    !app.local.SshRunning?"OpenSSH 暂不可用，请点上方「连接检查」":
                    !app.ListenerConfirmed?"SSH 监听信息待核对，请点上方「连接检查」":
                    !app.helperVerified?"首次配对或传文件，先点上方「连接检查」核对助手":
                    live?"在手机输入设备码，核对完整 SSH 指纹后登录":"在手机「我的电脑」点「扫码添加」，登录前核对指纹",55,230,480,35,15,Lilac);
                Box(g,Color.White,551,110,202,203,17);
                var qr=app.image.Image;
                if(qr!=null){
                    var saved=g.Save();g.InterpolationMode=InterpolationMode.NearestNeighbor;
                    g.PixelOffsetMode=PixelOffsetMode.Half;
                    g.DrawImage(qr,new Rectangle(555,114,194,194));
                    g.Restore(saved);
                }else Txt(g,"暂无连接码",551,110,202,203,15,Muted,false,true);
                Txt(g,qr==null?"先完成连接检查":valid?"普通扫码 · 保存电脑信息":"未含指纹 · 仅存书签",536,315,232,39,14,Color.White,false,true);
                Txt(g,"常用功能",34,373,200,36,16,TextColor,true);
                Txt(g,"连接和控制均需本人确认",519,372,258,38,13,Muted,false,true);
                Txt(g,app.running.Text.StartsWith("托管中")?"电脑上有任务正在运行":"",177,532,470,41,13,Muted,false,true);
            }
        }
    }
}
