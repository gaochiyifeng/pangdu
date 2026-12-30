using System;
using System.Drawing;
using System.Drawing.Imaging;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Web.Script.Serialization;
using System.Windows.Forms;

namespace Pangdu.Link
{
    // Artificial fixtures, plus ephemeral listeners bound strictly to loopback. No SSH connection.
    internal static class Checks
    {
        private const string Encoded = "AAAAE2VjZHNhLXNoYTItbmlzdHAyNTYAAAAIbmlzdHAyNTYAAABBBAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8gISIjJCUmJygpKissLS4vMDEyMzQ1Njc4OTo7PD0+P0A=";
        private const string Fingerprint = "SHA256:GIU4ybieeLjdOEuH/yYndvEe5hnX23ys7LuuE//Wdr0";
        private static int checks;
        private static string folder;

        private static void Assert(bool value, string failure)
        {
            if (!value) throw new InvalidOperationException(failure);
            ++checks;
        }

        private static void Invalid(Action action, string name)
        {
            try { action(); }
            catch (FormatException) { ++checks; return; }
            throw new Exception("Accepted bad input " + name);
        }

        private static void CreateOffscreenHandles(Control root)
        {
            GC.KeepAlive(root.Handle);
            foreach (Control child in root.Controls) CreateOffscreenHandles(child);
        }

        private static void HomeChecks(PairingWindow form, Control[] fields)
        {
            var all = form.Controls.Cast<Control>().Concat(fields).ToArray();
            var rows = new[] { new[] { "配对手机", "已保存的电脑", "共享桌面" },
                new[] { "允许同网发现", "文件互传", "本机终端", "智能体会话" } };
            foreach (var row in rows)
            {
                var actions = row.Select(label => form.Controls.OfType<Button>().Single(b => b.Text == label)).ToArray();
                Assert(actions.All(b => b.Enabled && b.TabStop && form.ClientRectangle.Contains(b.Bounds)),
                    "An action is missing or outside the window");
                Assert(actions.All(b => form.Controls.Cast<Control>().All(c => c == b || c.Name=="DeviceHome" || !c.Bounds.IntersectsWith(b.Bounds))),
                    "An action overlaps other home controls");
            }
            Assert(rows[0].All(label => all.Single(c => c.Text == label).Bottom < form.Controls.OfType<Panel>().Min(p => p.Top)),
                "Primary actions should precede the settings");
            Assert(fields.OfType<TextBox>().Single(b => !b.ReadOnly).AccessibleName == "SSH 端口",
                "Only the SSH port should be editable");
            Assert(fields.OfType<TextBox>().Single(b => b.AccessibleName == "Windows 用户名").Text == "小王" &&
                fields.OfType<TextBox>().Single(b => b.AccessibleName.Contains("主机名")).Text == "WORK-PC",
                "Windows user must stay separate from the host address");
            Assert(all.All(c => !(c is WebBrowser) && !(c is LinkLabel) && !c.Text.Contains("21118")) &&
                all.Any(c => c.Text.Contains("扫码只保存电脑信息")), "The connection code must stay local and distinguish pairing");
            using (var page = PairingWindow.SavedComputersPage())
            {
                CreateOffscreenHandles(page);
                Assert(page.Controls.OfType<Label>().Any(c => c.Text.Contains("列表保存在手机上")) &&
                    page.Controls.OfType<Button>().Any(b => b.Text == "配对手机" && b.DialogResult == DialogResult.Retry) &&
                    page.Controls.OfType<Button>().Any(b => b.Text == "共享桌面" && b.DialogResult == DialogResult.OK) &&
                    page.CancelButton != null, "Missing phone bookmark instructions or local actions");
                using (var bitmap = new Bitmap(page.Width, page.Height))
                {
                    page.DrawToBitmap(bitmap, new Rectangle(Point.Empty, bitmap.Size));
                    bitmap.Save(Path.Combine(folder, "saved-computers.png"), ImageFormat.Png);
                }
            }
        }

        private static void ListenerChecks()
        {
            int pid;
            using (var process = System.Diagnostics.Process.GetCurrentProcess()) pid = process.Id;
            foreach (var address in new[] { IPAddress.Loopback, IPAddress.IPv6Loopback })
            {
                if (address.Equals(IPAddress.IPv6Loopback) && !Socket.OSSupportsIPv6) continue;
                var listener = new TcpListener(address, 0);
                IPEndPoint local;
                try
                {
                    listener.Start();
                    local = (IPEndPoint)listener.LocalEndpoint;
                    Assert(TcpListeners.ForProcess(pid).Contains(local), "Native TCP listener address, port or PID mismatch");
                    Assert(!TcpListeners.ForProcess(Int32.MaxValue).Contains(local), "Native listener attributed to wrong PID");
                }
                finally { listener.Stop(); }
                Assert(!TcpListeners.ForProcess(pid).Contains(local), "Closed listener still shown");
            }

            const string primary = "192.0.2.10", backup = "192.0.2.11", ipv6 = "2001:db8::9";
            var info = new LocalInfo { Service = "OpenSSH 正在运行" };
            foreach (var ip in new[] { primary, backup, ipv6 }) info.Addresses.Add(new AddressOption(ip, "test"));
            Assert(!info.CheckListeners(primary, "", 22).Confirmed, "Unavailable table treated as listening");
            info.ListenerDenied = true;
            Assert(info.CheckListeners(primary, "", 22).Label.Contains("权限"), "Missing listener access warning");
            info.ListenerDenied = false;
            info.SshListeners = new IPEndPoint[0];
            Assert(info.WaitingForListener && !info.CheckListeners(primary, "", 22).Confirmed, "Empty PID listener table");
            info.SshListeners = new[] { new IPEndPoint(IPAddress.Loopback, 22) };
            Assert(!info.CheckListeners(primary, "", 22).Confirmed, "Loopback binding treated as LAN");
            info.SshListeners = new[] { new IPEndPoint(IPAddress.Parse(primary), 2222) };
            Assert(info.CheckListeners(primary, "", 2222).Confirmed &&
                !info.CheckListeners(primary, "", 22).Confirmed, "Custom SSH port");
            Assert(info.CheckListeners(primary, backup, 2222).Label.Contains("备用") &&
                info.CheckListeners(backup, primary, 2222).Label.Contains("首选"), "Both configured addresses must match");
            info.SshListeners = new[] { new IPEndPoint(IPAddress.Any, 2222) };
            Assert(info.CheckListeners(primary, backup, 2222).Confirmed &&
                !info.CheckListeners(primary, ipv6, 2222).Confirmed, "IPv4 wildcard family");
            Assert(!info.CheckListeners("192.0.2.99", "", 2222).Confirmed, "Nonlocal address matched wildcard");
            Assert(!info.CheckListeners("WORK-PC", "", 2222).Confirmed &&
                !info.CheckListeners(primary, "WORK-PC", 2222).Confirmed, "Hostname cannot be verified without DNS");
            info.SshListeners = new[] { new IPEndPoint(IPAddress.IPv6Any, 2222) };
            Assert(info.CheckListeners(ipv6, "", 2222).Confirmed &&
                !info.CheckListeners(primary, "", 2222).Confirmed, "IPv6 wildcard family");
        }

        private static void GuideChecks(LocalInfo info)
        {
            var next = new LocalInfo { ComputerName = "WORK-PC", UserName = "小王",
                Service = "OpenSSH 未运行", Fingerprint = Fingerprint, SshListeners = new IPEndPoint[0] };
            next.Addresses.Add(new AddressOption("192.168.1.22", "Wi-Fi"));
            int records = 2, reads = 0;
            int approvals = 0;
            bool? settingsTarget = null;
            var poll = new Timer();
            var setup = PhoneSetupChecks.Fixture(folder);
            Assert(setup.Check(message => true) == HelperState.Match, "Unable to prepare synthetic profile");
            using (var form = new PairingWindow(info, false))
            using (var page = form.ConnectionGuide(delegate {
                reads++;
                if (next == null) throw new IOException();
                return next;
            }, key => {
                if (key != Fingerprint) throw new InvalidOperationException("Wrong host key");
                if (records < 0) throw new IOException();
                return records;
            }, setup, false, (owner, missing) => settingsTarget = missing, poll, message => {
                ++approvals;
                Assert(message.Contains(setup.Destination), "The copy prompt must identify the destination");
                return false;
            }))
            {
                CreateOffscreenHandles(page);
                Func<string, string> label = id => page.Controls.Find(id, true).Single().Text;
                Action<string, string> step = (number, action) => {
                    var buttons = new[] { "GuideBack", "GuidePair", "GuideAdvanced", "GuideSystem", "GuideHelper", "GuideRefresh" }
                        .Select(key => page.Controls.Find(key, true).Single()).ToArray();
                    var selected = buttons.Single(b => b.AccessibleDescription == "当前建议操作");
                    Assert(label("GuideStep") == number && selected.Name == action && selected.Enabled &&
                        selected.ForeColor == Color.White && buttons.Count(b => b.BackColor == selected.BackColor) == 1,
                        "Wrong setup step or primary action: " + number + " " + action);
                    Assert(new[] { "GuideStep", "GuideNext", "GuideTitle" }.All(key => {
                        var line = page.Controls[key];
                        return TextRenderer.MeasureText(line.Text, line.Font, Size.Empty, TextFormatFlags.SingleLine).Width <= line.Width;
                    }), "Setup header wraps: " + label("GuideNext"));
                };
                var homeCheck = form.Controls["DeviceHome"].Controls.OfType<Button>().Single(b => b.Text == "连接检查");
                var share = page.Controls.OfType<Button>().Single(b=>b.Text=="共享桌面");
                var refresh = page.Controls["GuideRefresh"];
                Action<Control> click = button => typeof(Button).GetMethod("OnClick",
                    System.Reflection.BindingFlags.Instance | System.Reflection.BindingFlags.NonPublic)
                    .Invoke(button, new object[]{EventArgs.Empty});
                Action update = () => click(refresh);
                Action tick = () => typeof(Timer).GetMethod("OnTick",
                    System.Reflection.BindingFlags.Instance | System.Reflection.BindingFlags.NonPublic)
                    .Invoke(poll, new object[]{EventArgs.Empty});
                Action settings = () => click(page.Controls.Find("GuideSystem", true).Single());
                step("已完成", "GuideBack");
                Assert(label("GuideNext").Contains("已配对") && label("GuideNext").Contains("新增"),
                    "Avoid requesting a fresh pairing for an already paired phone");
                Assert(reads == 0 && label("CheckAccount") == "小王" && label("CheckPair") == "已配对 2 台",
                    "Account or matching phone count missing");
                Assert(label("GuideFingerprint").Contains(Fingerprint) && label("DetailService").Contains("权限尚未验证"),
                    "Local readiness must not imply login authorization");
                Assert(label("GuideTitle") == "本机检查通过" && label("CheckHelper") == "同版已核对" &&
                    label("GuideNext").Contains("尚未验证") && homeCheck.AccessibleDescription.Contains("尚未验证登录"),
                    "Do not imply network or login success");
                Assert(share.Enabled && label("CheckLan")=="未开启" && label("CheckWan")=="未开启" &&
                    label("CheckShare")=="尚未开启" && page.AcceptButton==null, "Unexpected default action");
                Assert(page.Controls.Cast<Control>().All(c => page.ClientRectangle.Contains(c.Bounds) &&
                    page.Controls.Cast<Control>().All(b => c==b || !c.Bounds.IntersectsWith(b.Bounds))), "Guide layout");
                Assert(page.Controls.OfType<Panel>().All(row => row.Controls.Cast<Control>().All(c =>
                    row.ClientRectangle.Contains(c.Bounds) && row.Controls.Cast<Control>().All(other =>
                        c == other || !c.Bounds.IntersectsWith(other.Bounds)))), "Guide row actions overlap");
                using (var bitmap = new Bitmap(page.Width, page.Height))
                {
                    page.DrawToBitmap(bitmap, new Rectangle(Point.Empty,bitmap.Size));
                    bitmap.Save(Path.Combine(folder,"connection-guide.png"),ImageFormat.Png);
                }
                records = 0;
                update();
                step("1 / 3", "GuideSystem");
                Assert(label("GuideTitle").Contains("启动") && label("DetailService").Contains("自动复查"),
                    "Stopped service should offer startup and return instructions");
                Assert(reads == 1 && !share.Enabled && label("GuideNext").Contains("启动") && label("GuideSystem") == "系统服务" &&
                    label("CheckPair")=="未配对", "Stopped service advice");
                next.Service = "未检测到 OpenSSH 服务";
                update();
                step("1 / 3", "GuideSystem");
                Assert(label("GuideTitle").Contains("添加") && settingsTarget == null, "No automatic settings launch");
                Assert(label("GuideNext").Contains("可选功能") && label("GuideSystem") == "可选功能" &&
                    label("DetailService").Contains("可信网络") && homeCheck.AccessibleDescription == "待检查",
                    "Missing service advice");
                settings();
                Assert(settingsTarget == true && poll.Enabled && label("GuideWaiting").Contains("自动检查") &&
                    !share.Enabled && label("GuideNext").Contains("服务器"), "Installing a client alone is not sufficient");
                next.Service = "OpenSSH 未运行";
                tick();
                Assert(!poll.Enabled && label("GuideSystem") == "系统服务" && label("GuideNext").Contains("启动") &&
                    !share.Enabled, "Detect newly installed but stopped server");
                settings();
                Assert(settingsTarget == false && poll.Enabled, "Offer system services for an installed server");
                next.Service = "OpenSSH 正在启动";
                next.Fingerprint = "";
                int beforeReturn = reads;
                typeof(Form).GetMethod("OnActivated", System.Reflection.BindingFlags.Instance |
                    System.Reflection.BindingFlags.NonPublic).Invoke(page, new object[]{EventArgs.Empty});
                Assert(reads == beforeReturn + 1, "Returning from system settings triggers an immediate read");
                step("1 / 3", "GuideRefresh");
                Assert(poll.Enabled && label("CheckService") == "正在启动" && !share.Enabled &&
                    homeCheck.AccessibleDescription == "待检查", "Pending service must not look stopped or ready");
                next.Service = "OpenSSH 正在运行";
                tick();
                step("2 / 3", "GuideRefresh");
                Assert(poll.Enabled && !share.Enabled && label("GuideNext").Contains("公钥"),
                    "Running without a readable key must wait");
                next.Fingerprint = Fingerprint;
                tick();
                step("2 / 3", "GuideRefresh");
                Assert(poll.Enabled && label("CheckService") == "尚未监听" && label("GuideTitle") != "本机检查通过" &&
                    homeCheck.AccessibleDescription == "待检查", "A running service must begin listening before success");
                next.SshListeners = new[] { new IPEndPoint(IPAddress.Any, 22) };
                tick();
                step("已完成", "GuidePair");
                Assert(!poll.Enabled && share.Enabled && label("GuideWaiting") == "" &&
                    label("GuideNext").Contains("尚未验证") && label("CheckService") == "已监听 22",
                    "Detect listener arrival with unchanged service and key");
                var fields = form.Controls.OfType<Panel>().SelectMany(p => p.Controls.Cast<Control>()).ToArray();
                var port = fields.OfType<TextBox>().Single(box => box.AccessibleName == "SSH 端口");
                var qr = fields.OfType<PictureBox>().Single();
                port.Text = "2222";
                Assert(homeCheck.AccessibleDescription == "待检查", "Editing invalidates previous readiness immediately");
                update();
                Assert(label("CheckService") == "端口待核对" && label("GuideNext").Contains("映射") &&
                    homeCheck.AccessibleDescription == "待检查" && qr.Image != null && share.Enabled,
                    "Port mapping remains available for manual use without a false success");
                step("2 / 3", "GuideAdvanced");
                int returns = 0;
                form.EditConnectionSettings(() => ++returns);
                Assert(form.ActiveControl == port && port.SelectedText == "2222", "Focus port without changing it");
                click(form.Controls.OfType<Button>().Single(b => b.Text.Contains("返回连接检查")));
                Assert(returns == 1 && port.Text == "2222", "Explicit return reopens check and preserves a custom port");
                form.ShowAdvanced(true);
                click(form.Controls.OfType<Button>().Single(b => b.Text.Contains("返回连接首页")));
                Assert(returns == 1, "Ordinary advanced settings must not reopen the guide");
                next.SshListeners = new[] { new IPEndPoint(IPAddress.Any, 2222) };
                update();
                Assert(label("GuideTitle") == "本机检查通过" && label("CheckService") == "已监听 2222",
                    "Ready on the configured SSH port");
                next.Addresses.Add(new AddressOption(next.ComputerName, "主机名"));
                update();
                var alternate = fields.OfType<PairingWindow.AddressPicker>().Single(box => box.AccessibleName == "备用地址");
                alternate.SelectedItem = alternate.Items.Single(option => option.Value == next.ComputerName);
                update();
                Assert(label("CheckService") == "主机名待核对" && label("DetailService").Contains("备用") &&
                    label("GuideNext").Contains("解析") && homeCheck.AccessibleDescription == "待检查" &&
                    share.Enabled && qr.Image != null, "Hostname backup can be used manually but is not verified");
                step("2 / 3", "GuideAdvanced");
                form.EditConnectionSettings(() => ++returns);
                Assert(form.ActiveControl == alternate && label("GuideTitle").Contains("备用"), "Focus the backup picker");
                click(form.Controls.OfType<Button>().Single(b => b.Text.Contains("返回连接检查")));
                using (var nested = form.ConnectionGuide(() => next, k => 0, setup, true, (owner, missing) => {
                    throw new InvalidOperationException("Nested guide must not open settings automatically");
                }))
                {
                    Assert(nested.Controls["GuideBack"].AccessibleDescription == "当前建议操作" &&
                        nested.Controls["GuideNext"].Text.Contains("返回配对"), "Nested check must offer a reachable action");
                }
                alternate.SelectedItem = alternate.Items[0];
                update();
                Assert(label("GuideTitle") == "本机检查通过", "Removed unverified backup still prevents readiness");
                next.SshListeners = new IPEndPoint[0];
                update();
                Assert(label("CheckService") == "尚未监听" && poll.Enabled && homeCheck.AccessibleDescription == "待检查",
                    "Refresh detects disappearance even when service and fingerprint are unchanged");
                next.SshListeners = null;
                next.ListenerDenied = true;
                tick();
                Assert(label("CheckService") == "读取权限不足" && label("GuideTitle") != "本机检查通过" &&
                    homeCheck.AccessibleDescription == "待检查", "Losing listener access clears previous readiness");
                next.ListenerDenied = false;
                next.SshListeners = new[] { new IPEndPoint(IPAddress.Any, 22) };
                port.Text = "22";
                next.Service = "OpenSSH 已暂停";
                update();
                Assert(!poll.Enabled && !share.Enabled && label("GuideNext").Contains("继续"), "Resume a paused service");
                next.Service = "OpenSSH 正在停止";
                update();
                Assert(!share.Enabled && poll.Enabled && label("CheckService") == "正在停止", "Stopping never shows ready");
                for (int i = 0; i < 40; ++i) tick();
                int afterTimeout = reads;
                tick();
                Assert(reads == afterTimeout && !poll.Enabled && !share.Enabled && label("GuideWaiting").Contains("已结束"),
                    "Automatic checks are bounded, with manual retry available");
                next.Service = "无法读取 OpenSSH 状态";
                update();
                step("1 / 3", "GuideSystem");
                settingsTarget = null;
                settings();
                Assert(label("CheckService") == "状态未知" && label("GuideSystem") == "系统服务" &&
                    settingsTarget == false && !label("GuideTitle").Contains("添加"),
                    "Access denied must not be interpreted as a missing component");
                next.Service = "OpenSSH 正在运行";
                next.Fingerprint = "";
                update();
                Assert(!share.Enabled && label("CheckCode")=="未包含指纹" && label("CheckPair")=="待核对" &&
                    !label("GuideFingerprint").Contains(Fingerprint), "Stale host key");
                next.Fingerprint = Fingerprint;
                records = -1;
                update();
                Assert(share.Enabled && label("DetailPair").Contains("无法读取"), "Unreadable phone store");
                File.Delete(setup.Destination);
                records = 0;
                next.Service = "未检测到 OpenSSH 服务";
                next.Fingerprint = "";
                update();
                Assert(label("GuideSystem") == "可选功能" && label("GuideHelper") == "准备助手" &&
                    !share.Enabled && !File.Exists(setup.Destination), "Clean Windows guidance");
                using (var bitmap = new Bitmap(page.Width, page.Height))
                {
                    page.DrawToBitmap(bitmap, new Rectangle(Point.Empty, bitmap.Size));
                    bitmap.Save(Path.Combine(folder, "connection-first-run.png"), ImageFormat.Png);
                }
                next.Service = "OpenSSH 正在运行";
                next.Fingerprint = Fingerprint;
                update();
                Assert(!share.Enabled && label("GuideHelper") == "准备助手" && label("GuideNext").Contains("准备助手") &&
                    !File.Exists(setup.Destination) && homeCheck.AccessibleDescription == "待检查", "Inspection must not install a helper");
                step("3 / 3", "GuideHelper");
                Assert(approvals == 0, "Inspection cannot ask to install anything");
                click(page.Controls.Find("GuideHelper", true).Single());
                Assert(approvals == 1 && !File.Exists(setup.Destination), "Declining preparation must not write");
                step("3 / 3", "GuideHelper");
                File.WriteAllText(setup.Destination, "foreign");
                update();
                Assert(!share.Enabled && label("CheckHelper") == "文件不同" && label("GuideHelper") == "查看详情" &&
                    File.ReadAllText(setup.Destination) == "foreign", "Foreign helper must be preserved");
                next.Addresses.Clear();
                update();
                Assert(!share.Enabled && label("GuideNext").Contains("地址"), "Missing address advice");
                next.UserName = "";
                update();
                Assert(label("CheckAccount")=="未读取" && label("GuideTitle").Contains("账号"), "Missing user");
                next = null;
                update();
                step("待复查", "GuideRefresh");
                Assert(!share.Enabled && label("GuideTitle")=="刷新未完成", "Read error");
            }
        }

        private static void DesktopChecks()
        {
            string isolated = Path.Combine(Path.GetFullPath(folder), "test-login-" + Guid.NewGuid().ToString("N"));
            Directory.CreateDirectory(isolated);
            var shortcut = new LoginShortcut(isolated, Application.ExecutablePath);
            Assert(shortcut.State() == ShortcutState.Off && Directory.GetFiles(isolated).Length == 0, "Not opt-in");
            Assert(shortcut.Change(ShortcutState.Off, true), "Failed to add fixture shortcut");
            Assert(Directory.GetFiles(isolated).Length == 1 && shortcut.State() == ShortcutState.Enabled, "Shortcut status");
            Assert(!shortcut.Change(ShortcutState.Off, false), "Stale shortcut state");
            var other = new LoginShortcut(isolated, Path.Combine(isolated, "other.exe"));
            Assert(other.State() == ShortcutState.Conflict && !other.Change(ShortcutState.Conflict, false),
                "Foreign shortcut must not be removed");
            Assert(shortcut.Change(ShortcutState.Enabled, false) && Directory.GetFiles(isolated).Length == 0,
                "Failed to remove owned shortcut");
            Assert(new LoginShortcut("", Application.ExecutablePath).State() == ShortcutState.Unavailable, "Missing folder");
            Directory.Delete(isolated, false);
            var info = new LocalInfo { Service = "private-service", UserName = "private-user",
                ComputerName = "private-pc", Fingerprint = "private-key" };
            info.Addresses.Add(new AddressOption("private-host", "private-label"));
            var log = new LocalDiagnostics();
            for (int i = 0; i < 24; i++) log.Add(DesktopEvent.Opened);
            string contents = log.Describe(info, false, ShortcutState.Off);
            Assert(!contents.Contains("private-"), "Diagnostic exposure");
            Assert(contents.Split(new [] { "打开助手" }, StringSplitOptions.None).Length == 21, "Bounded events");
            log.Clear();
            Assert(log.Describe(info, true, ShortcutState.Enabled).Contains("暂无记录"), "Clear diagnostics");
            using (var page = PairingWindow.Welcome(true))
            {
                Assert(page.CancelButton != null && page.Controls.OfType<PictureBox>().Count() == 0, "Unexpected QR on startup");
                CreateOffscreenHandles(page);
                using (var bitmap = new Bitmap(page.Width, page.Height))
                {
                    page.DrawToBitmap(bitmap, new Rectangle(0, 0, page.Width, page.Height));
                    bitmap.Save(Path.Combine(folder, "welcome.png"), ImageFormat.Png);
                }
            }
            using (var page = PairingWindow.DiagnosticsPage(log, info, true, ShortcutState.Off))
                Assert(!page.Controls.OfType<TextBox>().Single().Text.Contains("private-"), "Diagnostic UI exposure");
            var journal = new SessionJournal();
            for (int i = 0; i < 45; ++i) journal.Mark(SessionEvent.Requested);
            Assert(journal.Recent().Length == 40, "Session event cap");
            journal.Clear();
            Assert(journal.Recent().Length == 0 && journal.Status.Contains("正在处理"), "Clear cannot cancel work");
            journal.Mark(SessionEvent.Started);
            journal.Mark(SessionEvent.Connected);
            journal.Mark(SessionEvent.Requested);
            journal.Mark(SessionEvent.Permission);
            journal.Mark(SessionEvent.Disconnected);
            var terminal = new SessionJournal();
            terminal.Mark(SessionEvent.TerminalStarted);
            terminal.Mark(SessionEvent.ReadOnly);
            terminal.Mark(SessionEvent.TerminalStopped);
            bool stopCalled = false;
            object running = new object(), sharing = new object(), stale = new object();
            bool shareEnded = false;
            var items = new[] {
                new SessionSlot("智能体 1", "停止托管", "", () => running, () => "Codex\r\n" + journal.Status, () => stopCalled = true, 0, @"C:\Project A"),
                new SessionSlot("智能体 2", "启动托管", "", () => null, () => "选择程序和工作目录", delegate {}, 2),
                new SessionSlot("本机终端", "结束终端", "", () => null, () => "未启动", () => stopCalled = true),
                new SessionSlot("共享桌面", "结束共享", "", () => sharing, () => "等待核对查看请求", () => shareEnded = true),
                new SessionSlot("文件互传", "取消传输", "", () => null, () => "未开启", () => stopCalled = true)
            };
            using (var page = PairingWindow.CreateSessionPage(journal, null, terminal, items))
            {
                CreateOffscreenHandles(page);
                var buttons = page.Controls.OfType<Button>().ToArray();
                Assert(buttons.Single(b => b.Text == "启动托管").Enabled &&
                    buttons.Single(b => b.Text == "启动托管").AccessibleName.Contains("智能体 2"), "Separate slot two launch");
                Assert(buttons.Single(b => b.Text == "停止托管").Enabled &&
                    buttons.Single(b => b.Text == "结束共享").Enabled, "Live host and pending share have distinct stop actions");
                Assert(!buttons.Single(b => b.Text == "结束终端").Enabled &&
                    !buttons.Single(b => b.Text == "取消传输").Enabled, "A window or old log cannot enable a stop action");
                Assert(page.Controls.OfType<Label>().Any(l => l.Text == "等待核对查看请求"), "Pending share identified");
                Assert(page.Controls.Cast<Control>().All(c => page.ClientRectangle.Contains(c.Bounds)), "Session page bounds");
                Assert(buttons.All(b => page.Controls.Cast<Control>().All(c => b == c || !c.Bounds.IntersectsWith(b.Bounds))),
                    "Session controls must not overlap");
                var lines = page.Controls.OfType<TextBox>().Single();
                Assert(lines.ReadOnly && lines.Text.Contains("允许手机只读查看") && lines.Text.Contains("等待手机确认权限"),
                    "Read-only combined session view");
                using (var bitmap = new Bitmap(page.Width, page.Height))
                {
                    page.DrawToBitmap(bitmap, new Rectangle(0, 0, page.Width, page.Height));
                    bitmap.Save(Path.Combine(folder, "sessions.png"), ImageFormat.Png);
                }
            }
            Assert(!stopCalled, "Opening or closing the history page must not stop a session");
            Assert(!items[0].TryStop(running, () => false) && !stopCalled, "Cancelled confirmation keeps the agent");
            Assert(!items[2].TryStop(null, () => true) && !stopCalled, "No action for an absent terminal");
            Assert(!items[3].TryStop(stale, () => true) && !shareEnded, "No action on stale selection");
            Assert(!items[3].TryStop(sharing, delegate { sharing = new object(); return true; }) && !shareEnded,
                "A confirmation cannot stop the replacement session");
            Assert(items[3].TryStop(sharing, () => true) && shareEnded && !stopCalled, "End only selected session");
            Assert(!items[0].TryStop(running, delegate { running = null; return true; }) && !stopCalled,
                "Do not end a session that already disconnected");
            journal.Mark(SessionEvent.Stopped);
            journal.Mark(SessionEvent.Resumed);
            Assert(journal.Status == "会话已停止", "Cannot resume a closed session");
            using (var page = PairingWindow.CreateSessionPage(journal, null, terminal, items))
                Assert(!page.Controls.OfType<Button>().Single(button => button.Text == "停止托管").Enabled,
                    "No action on past sessions");
            var second = new SessionJournal();
            second.Mark(SessionEvent.Started);
            object secondAgent = new object();
            items[1] = new SessionSlot("智能体 2", "停止托管", "", () => secondAgent, () => second.Status, () => secondAgent = null);
            using (var page = PairingWindow.CreateSessionPage(journal, second, terminal, items))
            {
                Assert(page.Controls.OfType<Button>().Single(b => b.AccessibleName == "智能体 2 · 停止托管").Enabled &&
                    page.Controls.OfType<TextBox>().Single().Text.Contains("智能体 2\r\n"), "Second slot and journal survive first");
                Assert(items[1].TryStop(secondAgent, () => true) && secondAgent == null && !stopCalled, "Stop the second slot only");
            }
        }

        private static void WriteFixture(string name, ConnectionCard payload)
        {
            string json = payload.ToJson();
            var data = new JavaScriptSerializer().Deserialize<System.Collections.Generic.Dictionary<string, object>>(json);
            Assert((int)data["v"] == 1 && (string)data["type"] == "pangdu-pc", "Unexpected header");
            Assert(data.Count == (payload.Alternate == "" ? 8 : 9), "Undeclared QR fields");
            Assert((string)data["user"] == payload.User && (string)data["name"] == payload.Name, "UTF-8 user data");
            Assert((string)data["host"] == payload.Host && (string)data["fingerprint"] == payload.Fingerprint &&
                (int)data["port"] == payload.Port && (int)data["desktopPort"] == payload.DesktopPort, "Invalid endpoint");
            Assert(payload.Alternate == "" ? !data.ContainsKey("altHost") : (string)data["altHost"] == payload.Alternate,
                "Unexpected backup");
            string path = Path.Combine(folder, name);
            File.WriteAllText(path + ".json", json, new UTF8Encoding(false));
            using (var bitmap = payload.Render(290)) bitmap.Save(path + ".png", ImageFormat.Png);
        }

        [STAThread]
        public static void Main(string[] args)
        {
            if (args.Length == 1 && args[0] == "test-transfer-interrupt")
            {
                try { FileTransferChecks.InterruptChild(); }
                catch (Exception error) { Console.WriteLine(error); Environment.ExitCode = 1; }
                return;
            }
            if (args.Length >= 1 && args[0] == "--serve-interop")
            {
                Environment.ExitCode = TunnelChecks.ServeInterop(args);
                return;
            }
            if (args.Length == 2 && args[0] == "test-forward" && args[1].StartsWith("Pangdu.Fixture."))
            {
                Environment.ExitCode = AgentHost.Forward(args[1], Console.OpenStandardInput(), Console.OpenStandardOutput());
                return;
            }
            folder = args[0];
            Program.Initialize();
            ListenerChecks();
            foreach (var bad in new[] { "127.0.0.1", "169.254.1.2", "192.168.1.500", "01.0.0.8", "224.0.0.1",
                "0.0.0.0", "localhost", "::", "::1", "fe80::1", "ff05::2", "::ffff:0a00:0001", "[fd12::5]",
                "user@pc", "http://desktop", "pc:22", "abc..def", "-pc", "ab\n", "pc/desk", "a#test", "%1" })
                Assert(!ConnectionCard.IsAddress(bad), "Bad address accepted " + bad);
            foreach (var host in new[] { "192.168.1.22", "10.1.2.3", "fd01::4", "2001:db8::5", "DESK", "lab-pc.local" })
                Assert(ConnectionCard.IsAddress(host), "Valid address rejected " + host);
            foreach (var port in new[] { "0", "65536", "-1", "a", "0x22", "1.2", "" })
                Invalid(delegate { ConnectionCard.ReadPort(port); }, "port");
            Assert(ConnectionCard.ReadPort("65535") == 65535, "Maximum port invalid");
            Assert(ConnectionCard.PublicFingerprint("ecdsa-sha2-nistp256 " + Encoded + " display comment") == Fingerprint,
                "SHA256 fingerprint mismatch");
            foreach (var invalid in new[] { "", "ssh-ed25519 " + Encoded, "ecdsa-sha2-nistp384 " + Encoded,
                "ecdsa-sha2-nistp256 YQ==", "ecdsa-sha2-nistp256 /not-base64" })
                Assert(ConnectionCard.PublicFingerprint(invalid) == "", "Malformed key accepted");

            var local = new LocalInfo {
                ComputerName = "WORK-PC", UserName = "小王", Service = "OpenSSH 正在运行", Fingerprint = "",
                SshListeners = new[] { new IPEndPoint(IPAddress.Any, 22) }
            };
            var card = local.Card("192.168.1.22", "", 22);
            Assert(card.Name == "小王" && card.User == "小王", "System name missing from connection code");
            WriteFixture("lan", card);
            local.Fingerprint = Fingerprint;
            card = local.Card("192.168.1.22", local.ComputerName, 22);
            WriteFixture("pinned", card);
            card.Host = "2001:db8::52";
            card.Alternate = "192.168.1.22";
            card.Port = 2222;
            card.DesktopPort = 21119;
            WriteFixture("ipv6", card);
            card.Host = local.ComputerName;
            card.Alternate = "fd01:10::2";
            WriteFixture("dns", card);
            card.Alternate = card.Host;
            Invalid(delegate { card.ToJson(); }, "duplicate host");
            card.Alternate = "";
            card.Fingerprint = "SHA256:short";
            Invalid(delegate { card.ToJson(); }, "fingerprint");
            card.Fingerprint = "";
            foreach (var bad in new[] { "", "user/", "name\nx", "user:email", "\u202euser", new String('x', 101) })
            {
                card.User = bad;
                Invalid(delegate { card.ToJson(); }, "user");
            }

            local.Addresses.Add(new AddressOption("192.168.1.22", "Wi-Fi"));
            local.Addresses.Add(new AddressOption(local.ComputerName, "主机名"));
            GuideChecks(local);
            using (var form = new PairingWindow(local, false))
            {
                CreateOffscreenHandles(form);
                var home = form.Controls.Find("DeviceHome", false).Single();
                Assert(PairingWindow.DeviceDigits(Fingerprint)=="626590814","Device code differs from Android");
                Assert(home.AccessibleDescription.Contains(PairingWindow.DeviceDigits(Fingerprint)), "Device number missing");
                Assert(home.AccessibleDescription.Contains("小王") && home.AccessibleDescription.Contains("OpenSSH 正在运行"),
                    "Home must explain the current Windows user and SSH status");
                Assert(home.Controls.OfType<Button>().Any(b=>b.Text=="高级设置"), "No advanced panel");
                Assert(home.Controls.OfType<Button>().Single(b=>b.Text=="连接检查").AccessibleDescription == "待检查",
                    "Unverified helper must not be shown as ready");
                Assert(!home.Controls.OfType<TextBox>().Any(), "Manual IP inputs visible by default");
                Assert(home.Controls.Cast<Control>().All(c=>home.ClientRectangle.Contains(c.Bounds) &&
                    home.Controls.Cast<Control>().All(b => b==c || !b.Bounds.IntersectsWith(c.Bounds))), "Dashboard overlap");
                form.ShowAdvanced(true);
                var controls = form.Controls.OfType<Panel>().SelectMany(panel => panel.Controls.Cast<Control>()).ToArray();
                HomeChecks(form, controls);
                var image = controls.OfType<PictureBox>().Single();
                Assert(image.Image != null, "No form QR");
                var backup = controls.OfType<PairingWindow.AddressPicker>().Single(box => box.AccessibleName == "备用地址");
                backup.SelectedItem = backup.Items[2];
                Assert(image.Image == null, "Stale QR when changing address");
                form.RefreshImage();
                Assert(image.Image != null, "Valid backup rejected");
                image.Image.Save(Path.Combine(folder, "screen.png"), ImageFormat.Png);
                form.ShowAdvanced(false);
                using (var preview=new Bitmap(home.Width,home.Height)) {
                    home.DrawToBitmap(preview,home.ClientRectangle);
                    preview.Save(Path.Combine(folder, "native-home.png"),ImageFormat.Png);
                }
                form.ShowAdvanced(true);
                using (var bitmap = new Bitmap(form.Width, form.Height))
                {
                    form.DrawToBitmap(bitmap, new Rectangle(0, 0, form.Width, form.Height));
                    bitmap.Save(Path.Combine(folder, "desktop.png"), ImageFormat.Png);
                    bitmap.Save(Path.Combine(folder, "advanced.png"), ImageFormat.Png);
                }
                var port = controls.OfType<TextBox>().Single(box => box.AccessibleName == "SSH 端口");
                port.Text = "0";
                Assert(image.Image == null, "Stale QR when editing port");
                form.RefreshImage();
                Assert(image.Image == null, "Invalid port");
                port.Text = "22";
                form.RefreshImage();
                Assert(image.Image != null, "Failed to recover from invalid port");
            }
            local.Service = "OpenSSH 未运行";
            using (var form = new PairingWindow(local, false))
            {
                var home = form.Controls.Find("DeviceHome", false).Single();
                Assert(home.AccessibleDescription.Contains("OpenSSH 未运行") &&
                    !home.Controls.OfType<Button>().Single(b => b.Text == "允许同网发现").Enabled, "Stopped SSH shown as ready");
            }
            local.Addresses.Clear();
            using (var form = new PairingWindow(local, false))
                Assert(form.Controls.OfType<Panel>().SelectMany(p => p.Controls.OfType<PictureBox>()).Single().Image == null,
                    "Unexpected offline QR");
            try {
                DesktopChecks();
                PhoneSetupChecks.Test(folder);
                PhonePairingChecks.Test(folder);
                PresenceChecks.Test(folder);
                LanDiscoveryChecks.Test();
                Console.WriteLine("Windows PASS: {0} checks (synthetic fixtures and loopback listeners)", checks);
                AgentChecks.Test(folder);
                TerminalChecks.Test(folder);
                FileTransferChecks.Test(folder);
                UpdateChecks.Test(folder);
                NativeAndCommanderChecks.Test(folder);
                TunnelChecks.Test(folder);
            }
            catch (Exception error) { Console.WriteLine(error); Environment.ExitCode = 1; }
        }
    }
}
