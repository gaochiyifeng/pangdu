using System;
using System.Drawing;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Windows.Forms;

#if !PANGDU_LIVE_UNIFIED
[assembly: AssemblyTitle("胖嘟连接助手")]
[assembly: AssemblyProduct("Pangdu Link")]
[assembly: AssemblyVersion("0.0.14.0")]
[assembly: AssemblyInformationalVersion("0.014")]
[assembly: AssemblyCopyright("Copyright (c) 2026 胖嘟 (Pangdu) · GNU GPL-3.0 / 自主商业双许可")]
#endif

namespace Pangdu.Link
{
    internal static class Program
    {
        private static readonly object qrLock = new object();
        private static bool qrRegistered;
        private static Assembly qrAssembly;

        internal static void RegisterQr()
        {
            lock (qrLock)
            {
                if (qrRegistered) return;
                AppDomain.CurrentDomain.AssemblyResolve += ResolveQr;
                qrRegistered = true;
            }
        }

        private static Assembly ResolveQr(object sender, ResolveEventArgs args)
        {
            if (new AssemblyName(args.Name).Name != "QRCoder") return null;
            lock (qrLock)
            {
                if (qrAssembly != null) return qrAssembly;
                using (var stream = Assembly.GetExecutingAssembly().GetManifestResourceStream("QRCoder.dll"))
                {
                    if (stream == null) return null;
                    using (var reader = new System.IO.BinaryReader(stream))
                        qrAssembly = Assembly.Load(reader.ReadBytes((int)stream.Length));
                }
                return qrAssembly;
            }
        }

        [DllImport("user32.dll")]
        private static extern bool SetProcessDpiAwarenessContext(IntPtr value);
        [DllImport("shcore.dll")]
        private static extern int SetProcessDpiAwareness(int value);
        [DllImport("user32.dll")]
        private static extern bool SetProcessDPIAware();

        internal static void EnableHighDpi()
        {
            try { if (SetProcessDpiAwarenessContext((IntPtr)(-4))) return; } catch { }
            try { if (SetProcessDpiAwareness(2) == 0) return; } catch { }
            try { SetProcessDPIAware(); } catch { }
        }

        internal static void EnableModernTls()
        {
            try
            {
                System.Net.ServicePointManager.SecurityProtocol |=
                    System.Net.SecurityProtocolType.Tls12;
            }
            catch { }
            try
            {
                // TLS 1.3 (0x3000 = 12288) on Windows 10 2004+ / Windows 11
                System.Net.ServicePointManager.SecurityProtocol |=
                    (System.Net.SecurityProtocolType)12288;
            }
            catch { }
        }

        internal static void Initialize()
        {
            EnableModernTls();
            RegisterQr();
            Application.EnableVisualStyles();
            Application.SetCompatibleTextRenderingDefault(false);
        }

        [STAThread]
        internal static int Main(string[] args)
        {
            EnableModernTls();
            EnableHighDpi();
            if (args.Length == 1 && (args[0] == "--pair-phone" || args[0] == "--verify-phone"))
                return PhoneProof.Run(args[0] == "--pair-phone");
            if (args.Length == 1 && args[0] == "--transfer-file") return TransferPipe.Forward();
            if (args.Length == 1 && args[0] == "--view-terminal")
                return TerminalView.Watch(TerminalView.Name, Console.OpenStandardOutput());
            if (args.Length == 1 && args[0] == "--host-terminal")
                return TerminalView.Watch(TerminalView.Name, Console.OpenStandardOutput(), Console.OpenStandardInput());
            if (args.Length == 1 && args[0] == "--inventory")
            {
                using (var stdout = new System.IO.StreamWriter(Console.OpenStandardOutput(), Frames.Utf8))
                    stdout.WriteLine(AgentProgram.Inventory(Environment.GetEnvironmentVariable("PATH")));
                return 0;
            }
            int slot = AgentHost.CommandSlot(args);
            if (slot != 0)
                return AgentHost.Forward(AgentHost.PipeFor(slot), Console.OpenStandardInput(), Console.OpenStandardOutput());
            bool welcome = args.Length == 1 && args[0] == LoginShortcut.Argument;
            if (args.Length != 0 && !welcome) return 2;
            Initialize();
            using (var form = new PairingWindow(LocalInfo.Read(), true))
            {
                form.RestorePresence();
                if (welcome)
                {
                    // Silent login auto-start directly into system tray (zero morning popup clutter!)
                    form.StartSilentlyInTray();
                }
                Application.Run(form);
            }
            return 0;
        }
    }

    internal sealed partial class PairingWindow : Form
    {
        private static readonly Color Ink = Color.FromArgb(36, 32, 53);
        private static readonly Color Muted = Color.FromArgb(96, 90, 115);
        private static readonly Color Purple = Color.FromArgb(94, 52, 184);
        private readonly TextBox name, user, port;
        private readonly AddressPicker host, alternate;
        private readonly Label service, status, hint;
        private readonly TextBox identity;
        private readonly PictureBox image;
        private readonly Timer debounce = new Timer { Interval = 180 };
        private readonly NotifyIcon tray;
        private bool allowRealExit;
        private bool closeToTrayNotified;
        private bool startHiddenInTray;
        private LocalInfo local;
        private ListenerCheck listener;
        private bool ListenerConfirmed { get { return listener != null && listener.Confirmed; } }
        private bool binding;

        // In the unified shell the phone settings form stays hidden until opened.
        private Form DialogOwner { get { return !Visible && Owner != null ? Owner : this; } }

        internal PairingWindow(LocalInfo info, bool enableTray)
        {
            SuspendLayout();
            Text = "胖嘟连接助手";
            ClientSize = new Size(812, 596);
            BackColor = Color.FromArgb(246, 245, 251);
            Font = new Font("Microsoft YaHei UI", 10F);
            ForeColor = Ink;
            AutoScaleDimensions = new SizeF(96, 96);
            AutoScaleMode = AutoScaleMode.Dpi;
            StartPosition = FormStartPosition.CenterScreen;
            FormBorderStyle = FormBorderStyle.FixedSingle;
            MaximizeBox = false;
            DoubleBuffered = true;
            Icon = Icon.ExtractAssociatedIcon(Application.ExecutablePath) ?? SystemIcons.Application;

            Caption(this, "我的电脑", 24, 13, 250, 36, 17, Ink, true);
            Caption(this, "在手机胖嘟侧栏打开「我的电脑」", 26, 50, 255, 24, 10, Muted);
            var pair = ActionButton(this, "配对手机", 289, 23, 150, true);
            HeaderIcon(pair, delegate(Graphics g, Pen p) {
                g.DrawRectangle(p, 2, 2, 11, 17);
                g.DrawLine(p, 6, 16, 9, 16);
                g.DrawLine(p, 16, 10, 22, 10);
                g.DrawLine(p, 19, 7, 19, 13);
            });
            pair.Click += delegate { ManagePhones(); };
            var saved = ActionButton(this, "已保存的电脑", 451, 23, 171, false);
            saved.AccessibleDescription = "在手机上查找已保存的电脑，或管理本机已配对的手机";
            HeaderIcon(saved, delegate(Graphics g, Pen p) {
                g.DrawLines(p, new[] { new Point(5, 19), new Point(5, 3), new Point(17, 3),
                    new Point(17, 19), new Point(11, 15), new Point(5, 19) });
            });
            saved.Click += delegate { ShowSavedComputers(); };
            var share = ActionButton(this, "共享桌面", 634, 23, 150, false);
            HeaderIcon(share, delegate(Graphics g, Pen p) {
                g.DrawRectangle(p, 2, 3, 18, 12);
                g.DrawLine(p, 11, 15, 11, 19);
                g.DrawLine(p, 6, 19, 16, 19);
            });
            share.Click += delegate { ChooseMonitor(); };

            var left = new Panel { BackColor = Color.White, Bounds = new Rectangle(28, 90, 394, 382) };
            var right = new Panel { BackColor = Color.White, Bounds = new Rectangle(438, 90, 346, 382) };
            Controls.Add(left);
            Controls.Add(right);
            Caption(left, "本机信息", 18, 12, 80, 32, 12, Ink, true);
            service = Caption(left, "", 101, 12, 179, 32, 9, Muted);
            var refresh = ActionButton(left, "刷新信息", 284, 12, 90, false);
            refresh.Height = 32;
            refresh.BackColor = Color.FromArgb(246, 243, 255);
            refresh.Click += delegate { Bind(LocalInfo.Read()); DrawStartup(); diagnostics.Add(DesktopEvent.Refreshed); };
            name = Input(left, "本机主机名（备用地址）", 20, 354, 54, info.ComputerName, 253);
            name.ReadOnly = true;
            host = AddressInput(left, "首选地址", 114);
            alternate = AddressInput(left, "备用地址", 176);
            user = Input(left, "Windows 用户名", 20, 237, 238, info.UserName, 100);
            user.ReadOnly = true;
            port = Input(left, "SSH 端口", 272, 102, 238, "22", 5);
            Caption(left, "电脑的 SSH 指纹", 20, 302, 350, 24, 9, Muted);
            identity = new TextBox {
                BackColor = Color.White, ForeColor = Ink, ReadOnly = true, BorderStyle = BorderStyle.None,
                Bounds = new Rectangle(21, 331, 350, 30), Font = new Font("Consolas", 8.5F),
                AccessibleName = "电脑的 SSH 指纹"
            };
            left.Controls.Add(identity);

            Caption(right, "普通连接码", 18, 12, 310, 28, 12, Ink, true).TextAlign = ContentAlignment.MiddleCenter;
            Caption(right, "扫码只保存电脑信息，配对请点上方「配对手机」", 9, 42, 328, 24, 9, Muted)
                .TextAlign = ContentAlignment.MiddleCenter;
            image = new PictureBox {
                Bounds = new Rectangle(28, 60, 290, 290),
                SizeMode = PictureBoxSizeMode.CenterImage, AccessibleName = "电脑连接码"
            };
            right.Controls.Add(image);
            status = Caption(right, "", 28, 132, 290, 92, 11, Purple, true);
            status.TextAlign = ContentAlignment.MiddleCenter;
            status.BringToFront();
            hint = Caption(right, "", 10, 348, 326, 22, 9, Muted);
            hint.TextAlign = ContentAlignment.MiddleCenter;
            DiscoveryControls();
            lanToggle.Bounds = new Rectangle(28, 488, 180, 40);
            var files = ActionButton(this, "文件互传", 220, 488, 180, false);
            files.Height = 40;
            files.Click += delegate { ShowFileTransfer(); };
            var terminal = ActionButton(this, "本机终端", 412, 488, 180, false);
            terminal.Height = 40;
            terminal.Click += delegate { ShowDesktopConsole(); };
            agentsButton = ActionButton(this, "智能体会话", 604, 488, 180, false);
            agentsButton.Height = 40;
            agentsButton.Click += delegate { ShowAgents(); };
            sessionStatus.Tick += delegate { UpdateSession(); };
            DesktopControls(enableTray);
            debounce.Tick += delegate { RefreshImage(); };
            port.TextChanged += Editing;
            host.SelectedIndexChanged += Editing;
            alternate.SelectedIndexChanged += Editing;
            if (enableTray)
            {
                var menu = new ContextMenuStrip {
                    ShowImageMargin = false,
                    BackColor = Color.White,
                    ForeColor = Ink,
                    Font = new Font("Microsoft YaHei UI", 9.5f),
                    Padding = new Padding(4, 6, 4, 6),
                    Renderer = new ModernMenuRenderer()
                };
                var stateItem = new ToolStripMenuItem("胖嘟桌面版 · 连接就绪") {
                    Enabled = false,
                    Font = new Font("Microsoft YaHei UI", 9.2f, FontStyle.Bold),
                    ForeColor = Purple,
                    Padding = new Padding(6, 4, 14, 4)
                };
                var openItem = MakeTrayMenuItem("打开胖嘟主界面", delegate { RestoreWindow(); });
                var copyCodeItem = MakeTrayMenuItem("复制 9 位设备码", delegate {
                    if (tunnelIdentity != null) Clipboard.SetText(DeviceDigits(tunnelIdentity.Fingerprint));
                });
                var copyPwItem = MakeTrayMenuItem("复制统一连接密码", delegate {
                    string pw = tunnelPrefs != null ? (tunnelPrefs.AccessPassword ?? "") : "";
                    if (pw.Length > 0) Clipboard.SetText(pw);
                });
                var cmdItem = MakeTrayMenuItem("打开 AI 总指挥终端", delegate {
                    RestoreWindow();
                    if (modernShell != null && !modernShell.IsDisposed) modernShell.SwitchTab(2);
                });
                var stopAiItem = MakeTrayMenuItem("全部急停 AI 终端", delegate {
                    if (AiControl != null) { AiControl.KillAllActiveJobs(); AiControl.LiveAgents.KillAll(); }
                });
                var startItem = MakeTrayMenuItem("开机自动启动", delegate { ToggleLogin(); });
                var updateItem = MakeTrayMenuItem("检查版本更新", delegate { RestoreWindow(); ShowUpdates(); });
                var exitItem = MakeTrayMenuItem("完全退出胖嘟", delegate {
                    allowRealExit = true;
                    PangduStreamHostBridge.Stop();
                    NativeRemoteBridge.StopHostBackground(false);
                    Close();
                });
                exitItem.ForeColor = Color.FromArgb(196, 48, 66);

                menu.Items.Add(stateItem);
                menu.Items.Add(new ToolStripSeparator());
                menu.Items.Add(openItem);
                menu.Items.Add(copyCodeItem);
                menu.Items.Add(copyPwItem);
                menu.Items.Add(cmdItem);
                menu.Items.Add(stopAiItem);
                menu.Items.Add(new ToolStripSeparator());
                menu.Items.Add(startItem);
                menu.Items.Add(updateItem);
                menu.Items.Add(new ToolStripSeparator());
                menu.Items.Add(exitItem);

                menu.Opening += delegate {
                    DrawStartup();
                    bool directOn = tunnelService != null && tunnelService.DirectRunning;
                    bool relayOn = tunnelService != null && tunnelService.RelayConnected;
                    stateItem.Text = directOn && relayOn ? "● 胖嘟桌面版 · 直连与跨网均在线"
                        : directOn ? "● 胖嘟桌面版 · 同网直连在线"
                        : relayOn ? "● 胖嘟桌面版 · 跨网中继在线" : "○ 胖嘟桌面版 · 待就绪";
                    int aiRunning = AiControl != null ? (AiControl.ActiveJobCount + AiControl.LiveAgents.RunningCount) : 0;
                    stopAiItem.Enabled = aiRunning > 0;
                    stopAiItem.Text = aiRunning > 0 ? ("全部急停 AI 终端（" + aiRunning + " 个运行中）") : "全部急停 AI 终端";
                    startItem.Text = startup != null && startup.Text.Contains("已开启") ? "✓ 开机自动启动（已开启）" : "○ 开机自动启动（已关闭）";
                };
                tray = new NotifyIcon { Text = "胖嘟桌面版 · 一体化免配置远控与 AI 中心", Icon = Icon, ContextMenuStrip = menu, Visible = true };
                tray.DoubleClick += delegate { RestoreWindow(); };
                Resize += delegate {
                    if (WindowState == FormWindowState.Minimized) { diagnostics.Add(DesktopEvent.Minimized); Hide(); }
                };
            }
            BuildHome();
            ResumeLayout(true);
            Bind(info);
            if (enableTray)
            {
                InitTunnelRuntime();
                InitModernShell();
            }
        }

        // Clean internal bridges for ModernDesktopShell
        internal HostIdentity TunnelIdentity { get { return tunnelIdentity; } }
        internal TunnelService TunnelService { get { return tunnelService; } }
        internal TunnelPreferences TunnelPrefs { get { return tunnelPrefs; } }
        internal bool IsTerminalOpen { get { return terminalWindow != null; } }
        internal bool IsSharingDesktop { get { return PangduStreamHostBridge.IsRunning() || NativeRemoteBridge.IsHostRunning(); } }
        internal string StartupLabelText { get { return startup != null && !String.IsNullOrEmpty(startup.Text) ? startup.Text : "开机登录自动启动"; } }
        internal bool IsSlotRunning(int slot) { return LiveAgent(slot) != null; }
        internal string SlotSummary(int slot)
        {
            var host = LiveAgent(slot);
            if (host == null) return "空闲 · 点右侧选择工具与工作目录";
            return host.Program.ToString() + " 运行中 · " + host.Status;
        }
        internal void OpenChooseMonitor() { ChooseMonitor(); }
        private void ChooseMonitor()
        {
            if (modernShell != null && !modernShell.IsDisposed)
            {
                modernShell.SwitchTab(1);
                return;
            }
            if (NativeRemoteBridge.IsInstalled)
                NativeRemoteBridge.EnsureHostRunningBackground(tunnelPrefs != null && tunnelPrefs.RelayPool != null ? tunnelPrefs.RelayPool.ActivePrimary() : null);
            else
                MessageBox.Show(DialogOwner, "未找到内置 60FPS 远控内核，请确认完整桌面包目录。", "远程桌面");
        }
        internal void OpenFileTransfer() { ShowFileTransfer(); }
        internal void OpenDesktopConsole() { ShowDesktopConsole(); }
        internal void OpenAgents() { ShowAgents(); }
        internal void OpenAgentSlot(int slot) { ShowAgent(slot, this); }
        internal void StopAgentSlot(int slot) { StopWithConfirmation(slot); }
        internal void OpenReturnToSession() { ReturnToSession(); }
        internal void OpenTunnelDialog() { ShowTunnel(); }
        internal void OpenToggleLogin() { ToggleLogin(); }
        internal void OpenUpdates() { ShowUpdates(); }
        internal void OpenDiagnostics() { ShowDiagnostics(); }
        internal void OpenPresence() { ShowPresence(this, PhoneTrust.Current()); }
        internal void OpenWelcomeGuide() { using (var g = Welcome(false)) g.ShowDialog(this); }
        internal void OpenUninstallGuide() { UninstallGuide(); }
        internal void OpenLegacyCheckConnection() { CheckConnection(); }

        private static void HeaderIcon(Button button, Action<Graphics, Pen> draw)
        {
            var icon = new Bitmap(28, 22);
            using (var g = Graphics.FromImage(icon))
            using (var pen = new Pen(button.ForeColor, 1.7f))
            {
                g.SmoothingMode = System.Drawing.Drawing2D.SmoothingMode.AntiAlias;
                pen.LineJoin = System.Drawing.Drawing2D.LineJoin.Round;
                draw(g, pen);
            }
            button.Height = 46;
            button.TextImageRelation = TextImageRelation.ImageBeforeText;
            button.Image = icon;
            button.Disposed += delegate { icon.Dispose(); };
        }

        internal static Form SavedComputersPage()
        {
            var page = Page("胖嘟连接助手 · 已保存的电脑", 325);
            Caption(page, "在手机上查看已保存的电脑", 24, 18, 490, 38, 15, Ink, true);
            Caption(page, "胖嘟侧栏   ›   我的电脑   ›   已保存的电脑", 24, 64, 490, 40, 11, Purple, true);
            Caption(page, "点选电脑即可连接。列表保存在手机上，首次添加时请点「扫码添加」，扫描电脑主窗口的普通连接码。", 24, 110, 490, 62, 10, Ink);
            Caption(page, "管理已配对的手机", 24, 178, 490, 30, 11, Ink, true);
            Caption(page, "点「配对手机」可以添加手机、查看本机已批准的手机或撤销配对。", 24, 210, 490, 44, 10, Muted);
            var close = ActionButton(page, "返回", 24, 267, 90, false);
            close.DialogResult = DialogResult.Cancel;
            page.CancelButton = close;
            ActionButton(page, "配对手机", 266, 267, 116, false).DialogResult = DialogResult.Retry;
            ActionButton(page, "共享桌面", 394, 267, 120, true).DialogResult = DialogResult.OK;
            return page;
        }

        private void ShowSavedComputers()
        {
            DialogResult result;
            using (var page = SavedComputersPage()) result = page.ShowDialog(this);
            if (result == DialogResult.Retry) ManagePhones();
            else if (result == DialogResult.OK) ChooseMonitor();
        }

        private static Label Caption(Control parent, string value, int x, int y, int width, int height,
            float size, Color color, bool bold = false)
        {
            var label = new Label {
                Text = value, Bounds = new Rectangle(x, y, width, height), ForeColor = color,
                Font = new Font("Microsoft YaHei UI", size, bold ? FontStyle.Bold : FontStyle.Regular),
                TextAlign = ContentAlignment.MiddleLeft, UseMnemonic = false
            };
            parent.Controls.Add(label);
            return label;
        }

        private static Button ActionButton(Control parent, string title, int x, int y, int width, bool primary)
        {
            var button = new Button {
                Text = title, Bounds = new Rectangle(x, y, width, 36), FlatStyle = FlatStyle.Flat,
                BackColor = primary ? Purple : Color.White, ForeColor = primary ? Color.White : Purple,
                Cursor = Cursors.Hand
            };
            button.FlatAppearance.BorderSize = 0;
            parent.Controls.Add(button);
            return button;
        }

        private static TextBox Input(Control parent, string title, int x, int width, int y, string value, int limit)
        {
            Caption(parent, title, x, y, width, 21, 9, Muted);
            var box = new TextBox {
                AccessibleName = title, Bounds = new Rectangle(x, y+22, width, 26),
                Text = value, MaxLength = limit, ForeColor = Ink
            };
            parent.Controls.Add(box);
            return box;
        }

        internal sealed class AddressPicker : Button
        {
            internal readonly System.Collections.Generic.List<AddressOption> Items =
                new System.Collections.Generic.List<AddressOption>();
            private AddressOption current;
            private readonly ContextMenuStrip choices = new ContextMenuStrip();
            internal event EventHandler SelectedIndexChanged;
            internal AddressOption SelectedItem
            {
                get { return current; }
                set
                {
                    current = value;
                    Text = current == null ? "未找到可用地址" : current.ToString();
                    if (SelectedIndexChanged != null) SelectedIndexChanged(this, EventArgs.Empty);
                }
            }

            internal void ResetOptions()
            {
                Items.Clear();
                SelectedItem = null;
                while (choices.Items.Count > 0) choices.Items[0].Dispose();
            }

            protected override void OnClick(EventArgs e)
            {
                if (Items.Count == 0) return;
                if (choices.Items.Count == 0)
                {
                    choices.MinimumSize = new Size(Width, 0);
                    foreach (var option in Items)
                    {
                        var entry = new ToolStripMenuItem(option.ToString().Replace("&", "&&"));
                        entry.Click += delegate { SelectedItem = option; };
                        choices.Items.Add(entry);
                    }
                }
                for (int i = 0; i < Items.Count; ++i)
                    ((ToolStripMenuItem)choices.Items[i]).Checked = Items[i] == current;
                choices.Show(this, new Point(0, Height));
            }

            protected override void OnPaint(PaintEventArgs e)
            {
                base.OnPaint(e);
                int x = ClientSize.Width - 12, y = ClientSize.Height / 2;
                e.Graphics.FillPolygon(Brushes.DimGray, new[] {
                    new Point(x-4,y-2), new Point(x+4,y-2), new Point(x,y+2)
                });
            }

            protected override void Dispose(bool disposing)
            {
                if (disposing) choices.Dispose();
                base.Dispose(disposing);
            }
        }

        private static AddressPicker AddressInput(Control parent, string title, int y)
        {
            Caption(parent, title, 20, y, 354, 21, 9, Muted);
            var box = new AddressPicker {
                AccessibleName = title, Bounds = new Rectangle(20, y+22, 354, 28), ForeColor = Ink,
                TextAlign = ContentAlignment.MiddleLeft, UseMnemonic = false, FlatStyle = FlatStyle.Flat,
                Cursor = Cursors.Hand, AutoEllipsis = true, Padding = new Padding(0,0,18,0)
            };
            box.FlatAppearance.BorderColor = Color.FromArgb(174, 170, 192);
            parent.Controls.Add(box);
            return box;
        }

        private static string Selected(AddressPicker control)
        {
            var option = control.SelectedItem;
            return option == null ? "" : option.Value;
        }

        private void Bind(LocalInfo info)
        {
            if (local != null && info.Fingerprint != local.Fingerprint)
            {
                StopDiscovery();
                if (presence != null) presence.Stop();
            }
            local = info;
            binding = true;
            name.Text = info.ComputerName;
            user.Text = info.UserName;
            string primary = Selected(host), backup = Selected(alternate);
            host.ResetOptions();
            alternate.ResetOptions();
            alternate.Items.Add(new AddressOption("", "不使用备用地址"));
            foreach (var item in info.Addresses)
            {
                host.Items.Add(item);
                alternate.Items.Add(item);
                if (item.Value == primary) host.SelectedItem = item;
                if (item.Value == backup) alternate.SelectedItem = item;
            }
            if (host.SelectedItem == null && host.Items.Count > 0) host.SelectedItem = host.Items[0];
            if (alternate.SelectedItem == null || Selected(host) == Selected(alternate)) alternate.SelectedItem = alternate.Items[0];
            service.Text = info.Service;
            identity.Text = info.Fingerprint.Length == 0 ? "未读取到 ECDSA 公钥" : info.Fingerprint;
            binding = false;
            RefreshImage();
        }

        private void Editing(object sender, EventArgs e)
        {
            if (binding) return;
            if (sender == host || sender == port) StopDiscovery();
            if (sender == port && presence != null) presence.Stop();
            debounce.Stop();
            ClearImage();
            helperVerified = false;
            if (home != null) home.Sync();
            status.Visible = false;
            debounce.Start();
        }

        private void ClearImage()
        {
            Image previous = image.Image;
            image.Image = null;
            listener = null;
            if (previous != null) previous.Dispose();
        }

        internal void RefreshImage()
        {
            debounce.Stop();
            ClearImage();
            try
            {
                if (host.SelectedItem == null) throw new FormatException("未找到可用地址\n请联网后刷新");
                var card = local.Card(Selected(host), Selected(alternate), ConnectionCard.ReadPort(port.Text));
                image.Image = card.Render(Math.Min(image.Width, image.Height));
                status.Visible = false;
                if (local.SshRunning) listener = local.CheckListeners(card.Host, card.Alternate, card.Port);
                System.Net.IPAddress address;
                hint.Text = listener != null && !listener.Confirmed
                    ? listener.Label + "，请点「连接检查」。"
                    : !System.Net.IPAddress.TryParse(card.Host, out address)
                    ? "手机需能解析主机名。连接失败时可选 IP 地址。"
                    : local.Fingerprint.Length == 0
                    ? "登录前请在电脑上确认 SSH 指纹。"
                    : "仅供本人扫码。首次登录请核对 SSH 指纹。";
            }
            catch (FormatException ex)
            {
                status.Text = ex.Message;
                status.Visible = true;
                hint.Text = "信息修正后，连接码会自动更新。";
            }
            if(home!=null)home.Sync();
        }

        internal void StartSilentlyInTray()
        {
            startHiddenInTray = true;
            WindowState = FormWindowState.Minimized;
            ShowInTaskbar = false;
            Opacity = 0;
            Shown += delegate {
                if (!startHiddenInTray) return;
                startHiddenInTray = false;
                Hide();
                Opacity = 1;
                ShowInTaskbar = true;
            };
        }

        private void RestoreWindow()
        {
            if (sessionDetails != null) { sessionDetails.Activate(); return; }
            if (terminalWindow != null) { terminalWindow.Activate(); return; }
            if (transferWindow != null) { transferWindow.Activate(); return; }
            diagnostics.Add(DesktopEvent.Restored);
            startHiddenInTray = false;
            Opacity = 1;
            ShowInTaskbar = true;
            Show();
            WindowState = FormWindowState.Normal;
            Bind(LocalInfo.Read());
            DrawStartup();
            Activate();
        }

        protected override void Dispose(bool disposing)
        {
            if (disposing)
            {
                DisposeModernShell();
                DisposeTunnelRuntime();
                if (hosted != null) hosted.Dispose();
                if (presence != null) presence.Dispose();
                checkDaily.Dispose();
                sessionStatus.Dispose();
                debounce.Dispose();
                if (image != null) ClearImage();
                if (tray != null)
                {
                    tray.Visible = false;
                    tray.ContextMenuStrip.Dispose();
                    tray.Dispose();
                }
                NativeRemoteBridge.ReleaseTraySuppressionMutexes();
            }
            base.Dispose(disposing);
        }

        private static ToolStripMenuItem MakeTrayMenuItem(string text, EventHandler onClick)
        {
            var item = new ToolStripMenuItem(text) { Padding = new Padding(6, 5, 14, 5) };
            item.Click += onClick;
            return item;
        }

        private sealed class ModernMenuColorTable : ProfessionalColorTable
        {
            public override Color ToolStripDropDownBackground { get { return Color.White; } }
            public override Color MenuBorder { get { return Color.FromArgb(224, 220, 238); } }
            public override Color MenuItemBorder { get { return Color.FromArgb(212, 202, 248); } }
            public override Color MenuItemSelected { get { return Color.FromArgb(237, 232, 255); } }
            public override Color ImageMarginGradientBegin { get { return Color.White; } }
            public override Color ImageMarginGradientMiddle { get { return Color.White; } }
            public override Color ImageMarginGradientEnd { get { return Color.White; } }
            public override Color SeparatorDark { get { return Color.FromArgb(236, 234, 244); } }
            public override Color SeparatorLight { get { return Color.White; } }
        }

        private sealed class ModernMenuRenderer : ToolStripProfessionalRenderer
        {
            internal ModernMenuRenderer() : base(new ModernMenuColorTable()) { RoundedEdges = true; }
            protected override void OnRenderItemText(ToolStripItemTextRenderEventArgs e)
            {
                if (e.Item.Selected && e.Item.Enabled && e.TextColor == Ink)
                    e.TextColor = Purple;
                base.OnRenderItemText(e);
            }
        }
    }
}
