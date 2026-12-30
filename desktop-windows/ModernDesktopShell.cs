using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Drawing.Text;
using System.IO;
using System.Linq;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Text;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace Pangdu.Link
{
    internal sealed partial class PairingWindow
    {
        private ModernDesktopShell modernShell;

        [DllImport("dwmapi.dll")]
        private static extern int DwmSetWindowAttribute(IntPtr hwnd, int attr, ref int attrValue, int attrSize);

        private static void ApplyCrispTitleBarNow(Form form)
        {
            try
            {
                if (form == null || form.IsDisposed || !form.IsHandleCreated) return;
                // DWMWA_USE_IMMERSIVE_DARK_MODE = 20: force light chrome so title buttons stay crisp dark
                int lightMode = 0;
                DwmSetWindowAttribute(form.Handle, 20, ref lightMode, 4);
                // DWMWA_WINDOW_CORNER_PREFERENCE = 33: DWMWCP_ROUND (2)
                int roundCorner = 2;
                DwmSetWindowAttribute(form.Handle, 33, ref roundCorner, 4);
                // DWMWA_BORDER_COLOR = 34: ultra-soft lavender-pearl (#E4E0F0 in BGR = 0x00F0E0E4)
                int borderColor = 0x00F0E0E4;
                DwmSetWindowAttribute(form.Handle, 34, ref borderColor, 4);
                // DWMWA_CAPTION_COLOR = 35 (Windows 11): airy off-white (#F6F5FA in BGR = 0x00FAF5F6)
                int captionColor = 0x00FAF5F6;
                DwmSetWindowAttribute(form.Handle, 35, ref captionColor, 4);
                // DWMWA_TEXT_COLOR = 36: deep ink (#1E1B2E in BGR = 0x002E1B1E)
                int textColor = 0x002E1B1E;
                DwmSetWindowAttribute(form.Handle, 36, ref textColor, 4);
            }
            catch { }
        }

        internal static void ApplyCrispTitleBar(Form form)
        {
            if (form == null || form.IsDisposed) return;
            if (form.IsHandleCreated)
            {
                ApplyCrispTitleBarNow(form);
            }
            else
            {
                form.HandleCreated += delegate { ApplyCrispTitleBarNow(form); };
            }
            form.Shown += delegate { ApplyCrispTitleBarNow(form); };
        }

        internal static Image LoadBrandDogImage()
        {
            try
            {
                using (var stream = Assembly.GetExecutingAssembly().GetManifestResourceStream("pangdu-dog.png"))
                {
                    if (stream == null) return null;
                    using (var temp = Image.FromStream(stream))
                        return new Bitmap(temp);
                }
            }
            catch { return null; }
        }

        private void InitModernShell()
        {
            if (modernShell != null) return;
            float dpi = CreateGraphics().DpiX / 96f;
            if (dpi < 1f) dpi = 1f;
            FormBorderStyle = FormBorderStyle.Sizable;
            MaximizeBox = true;
            Text = "胖嘟桌面版 · 免配置加密连接中心";
            ClientSize = new Size((int)Math.Round(1080 * dpi), (int)Math.Round(700 * dpi));
            MinimumSize = new Size((int)Math.Round(900 * dpi), (int)Math.Round(580 * dpi));
            BackColor = Color.FromArgb(247, 247, 250);
            modernShell = new ModernDesktopShell(this) { Dock = DockStyle.Fill, Name = "ModernDesktopShell" };
            Controls.Add(modernShell);
            modernShell.BringToFront();
            if (home != null) home.Visible = false;
            HandleCreated += delegate { ApplyCrispTitleBar(this); };
            if (IsHandleCreated) ApplyCrispTitleBar(this);
            var area = Screen.FromControl(this).WorkingArea;
            Location = new Point(
                Math.Max(area.Left, area.Left + (area.Width - Width) / 2),
                Math.Max(area.Top, area.Top + (area.Height - Height) / 2));
        }

        private void SyncModernShell()
        {
            if (modernShell != null && !modernShell.IsDisposed)
                modernShell.SyncAll();
        }

        private void DisposeModernShell()
        {
            if (modernShell != null)
            {
                modernShell.Shutdown();
                modernShell = null;
            }
        }
    }

    /// <summary>
    /// Airy, slim-chrome, content-first Per-Monitor DPI V2 desktop UI for Pangdu Link.
    /// Every multi-column card uses real TableLayoutPanel geometry so high-DPI text NEVER overlaps buttons.
    /// </summary>
    internal sealed class ModernDesktopShell : UserControl
    {
        private static readonly Color BgCanvas = Color.FromArgb(247, 247, 250);
        private static readonly Color BgSidebar = Color.FromArgb(242, 241, 248);
        private static readonly Color BorderSubtle = Color.FromArgb(232, 230, 242);
        private static readonly Color InkDark = Color.FromArgb(28, 24, 48);
        private static readonly Color InkMuted = Color.FromArgb(108, 104, 130);
        private static readonly Color BrandPurple = Color.FromArgb(91, 63, 217);
        private static readonly Color BrandPurpleLight = Color.FromArgb(237, 232, 255);
        private static readonly Color Emerald = Color.FromArgb(14, 150, 96);
        private static readonly Color EmeraldBg = Color.FromArgb(228, 248, 238);
        private static readonly Color Amber = Color.FromArgb(196, 114, 18);
        private static readonly Color AmberBg = Color.FromArgb(255, 244, 224);
        private static readonly Color DangerRed = Color.FromArgb(204, 52, 68);
        private static readonly Color TermBg = Color.FromArgb(17, 16, 28);
        private static readonly Color TermFg = Color.FromArgb(230, 236, 255);

        [DllImport("user32.dll", CharSet = CharSet.Unicode)]
        private static extern IntPtr SendMessage(IntPtr hWnd, int msg, IntPtr wParam, string lParam);

        private readonly PairingWindow app;
        private readonly float scale;
        private readonly Image dogLogo;
        private readonly Panel sidebar;
        private readonly Panel contentHost;
        private readonly NavItemButton[] navButtons;
        private readonly Panel[] pages;
        private int activeTab;

        // Live pairing invitation
        private readonly Stopwatch inviteWatch = Stopwatch.StartNew();
        private readonly Timer liveTimer = new Timer { Interval = 300 };
        private PhoneInvitation liveInvite;
        private string pendingPhoneId;
        private Image liveQrBitmap;
        private bool showPasswordPlain = true;

        // Sidebar
        private Label sidebarStatusBadge, sidebarPairedSummary;

        // Tab 0: Dashboard
        private HeroCard heroCard;
        private Panel approvalBanner, firewallBanner;
        private Label approvalTitle, approvalSub, firewallBannerLabel;
        private CrispButton approveBtn, rejectBtn, btnBannerAllowFw;
        private FeatureTileCard tilePeer, tileDesktop, tileTerminal, tileFiles;

        // Tab 1: Unified Remote Desktop (Host Status + Files + Connect to Another PC)
        private TextBox peerTargetInput, peerPasswordInput;
        private Label peerConnectStatus, monitorsListLabel, nativeHostIdLabel, nativeEngineStatusLabel;
        private Label lanPeersEmptyLabel, savedPeersEmptyLabel;
        private CrispButton btnPeerConnect, btnPeerQuickCmd, btnPeerScan, btnPeerRemoveSaved;
        private ListBox lanPeersList, savedPeersList;
        private List<DiscoveredLanPeer> discoveredLanPeers = new List<DiscoveredLanPeer>();
        private bool lanScanning;

        // Tab 2: AI Commander + Full-Height Dark IDE Multi-Instance Workbench
        private Label aiMasterStatus;
        private CrispButton btnAiMasterToggle, btnAiKillAll, btnAgentPermMode, btnPopoutTerm, btnStopSelectedTerm;
        private CrispButton btnCommanderConfig, btnWorkerSplitCycle, btnActiveWorkspace, btnCopyResumeQuick;
        private FlowLayoutPanel commanderFeedFlow, liveSessionTabsFlow;
        private TextBox commanderInputBox, liveTermOutput, liveTermInput;
        private Panel workerGridHost;
        private Label liveTermHeader;
        private string activeWorkspacePath = "";
        private string selectedLiveSessionId = "";
        private int workerSplitCount = 1; // 1 = 单屏 | 2 = 2分屏 | 4 = 4宫格
        private string lastTabsSignature = "";
        private string lastCommanderSignature = "";
        private string lastTermRenderSignature = "";
        private int lastLiveOutputLen = -1;

        // Tab 3: IPv4 Direct & 3-Region Self-Configurable Relay Pool (matches desktop.html 1:1!)
        private Label netDirectLabel, netRelayLabel, netAdaptersLabel, netPairedHeader, pairPageStatus, relayPoolHintLabel;
        private TextBox relayUrlInput, accessPasswordEdit;
        private CrispToggle toggleDirectSwitch, toggleRelaySwitch;
        private RoutePipelineBanner routeBanner;
        private FlowLayoutPanel relayNodesFlow, pairedPhonesFlow;
        private CrispButton btnProbeRelayPool, btnProbeIpv6, btnAllowFirewall, btnSidebarAccount, btnNetAccountLogin;
        private Label sidebarAccountMeta;
        private PictureBox pairPageQrBox;
        private bool probingRelays;
        private bool probingIpv6;
        private bool firewallChecked;
        private bool autoProbedNetworkTab;
        private DateTime lastHostWatchdogCheck = DateTime.MinValue;
        private string liveNatSummary = "";
        private string lastRelayNodesSig = "";
        private string lastPairedPhonesSig = "";

        // Tab 4: Background Storage Data (Rev 3 D7)
        private TextBox storageJsonBox;

        // Tab 5: Settings & Security
        private CrispButton btnStartupToggle, btnAutoPairToggle, btnToggleLegacySsh;
        private Panel legacySshBody;

        internal ModernDesktopShell(PairingWindow owner)
        {
            app = owner;
            using (var g = owner.CreateGraphics()) scale = Math.Max(1f, g.DpiX / 96f);
            dogLogo = PairingWindow.LoadBrandDogImage();

            DoubleBuffered = true;
            AutoScaleMode = AutoScaleMode.None;
            BackColor = BgCanvas;
            Font = UiFont(10f);

            // Slim 184px sidebar so main content gets maximum real estate!
            sidebar = new Panel {
                Dock = DockStyle.Left,
                Width = S(184),
                BackColor = BgSidebar
            };
            sidebar.Paint += (s, e) => {
                using (var pen = new Pen(BorderSubtle, 1f))
                    e.Graphics.DrawLine(pen, sidebar.Width - 1, 0, sidebar.Width - 1, sidebar.Height);
            };

            // Thin 14px outer chrome padding -> big spacious main content
            contentHost = new Panel {
                Dock = DockStyle.Fill,
                BackColor = BgCanvas,
                Padding = new Padding(S(16), S(12), S(16), S(12))
            };

            Controls.Add(contentHost);
            Controls.Add(sidebar);

            navButtons = BuildSidebar();
            pages = new[] {
                BuildDashboardPage(),
                BuildRemoteConnectPcPage(),
                BuildAgentsTerminalPage(),
                BuildNetworkPairingPage(),
                BuildSystemSettingsPage()
            };
            foreach (var p in pages)
            {
                p.Dock = DockStyle.Fill;
                p.Visible = false;
                contentHost.Controls.Add(p);
            }

            SwitchTab(0);
            RefreshLiveInvite();
            HandleCreated += delegate { ScanLanPeersAsync(); CheckFirewallStatusAsync(); };
            if (IsHandleCreated) { ScanLanPeersAsync(); CheckFirewallStatusAsync(); }
            SyncAll();

            liveTimer.Tick += delegate { OnTick(); };
            liveTimer.Start();
        }

        private int S(float logicalPx) { return (int)Math.Round(logicalPx * scale); }

        private Font UiFont(float pt, bool bold = false, string family = "Microsoft YaHei UI")
        {
            return new Font(family, pt * scale, bold ? FontStyle.Bold : FontStyle.Regular, GraphicsUnit.Pixel);
        }

        internal void SwitchTab(int index)
        {
            if (index < 0 || index >= pages.Length) return;
            activeTab = index;
            for (int i = 0; i < pages.Length; i++)
            {
                pages[i].Visible = (i == index);
                navButtons[i].Active = (i == index);
                navButtons[i].Invalidate();
            }
            if (index == 1) ScanLanPeersAsync();
            if (index == 3)
            {
                if (!firewallChecked) CheckFirewallStatusAsync();
                if (!autoProbedNetworkTab) { autoProbedNetworkTab = true; ProbeRelayPoolAsync(); }
            }
            SyncAll();
        }

        private NavItemButton[] BuildSidebar()
        {
            var brandPanel = new Panel {
                Bounds = new Rectangle(S(12), S(12), S(160), S(44)),
                BackColor = Color.Transparent
            };
            brandPanel.Paint += (s, e) => {
                var g = e.Graphics;
                g.SmoothingMode = SmoothingMode.AntiAlias;
                g.InterpolationMode = InterpolationMode.HighQualityBicubic;
                g.TextRenderingHint = TextRenderingHint.ClearTypeGridFit;
                if (dogLogo != null)
                    g.DrawImage(dogLogo, new Rectangle(0, S(2), S(38), S(38)));
                else
                    FillRoundedRect(g, BrandPurple, new Rectangle(0, S(2), S(38), S(38)), S(10));
                using (var fTitle = UiFont(15.5f, true))
                using (var fSub = UiFont(10.5f))
                using (var bInk = new SolidBrush(InkDark))
                using (var bMuted = new SolidBrush(InkMuted))
                {
                    g.DrawString("胖嘟桌面版", fTitle, bInk, S(46), S(2));
                    g.DrawString("v0.014 · 唯一 60FPS", fSub, bMuted, S(46), S(23));
                }
            };
            sidebar.Controls.Add(brandPanel);

            sidebarStatusBadge = new Label {
                Bounds = new Rectangle(S(12), S(64), S(160), S(24)),
                Font = UiFont(10.8f, true),
                ForeColor = Emerald,
                BackColor = EmeraldBg,
                TextAlign = ContentAlignment.MiddleCenter,
                Text = "● 连接服务就绪"
            };
            RoundRegion(sidebarStatusBadge, S(8));
            sidebar.Controls.Add(sidebarStatusBadge);

            var navSpecs = new[] {
                Tuple.Create("连接总览", 0),
                Tuple.Create("远程桌面", 5),
                Tuple.Create("AI 总指挥", 2),
                Tuple.Create("网络与加速", 1),
                Tuple.Create("设置与安全", 4)
            };
            var btns = new NavItemButton[navSpecs.Length];
            int y = S(96);
            for (int i = 0; i < navSpecs.Length; i++)
            {
                int idx = i;
                var b = new NavItemButton(scale) {
                    Bounds = new Rectangle(S(10), y, S(164), S(35)),
                    Text = navSpecs[i].Item1,
                    IconKind = navSpecs[i].Item2
                };
                b.Click += delegate { SwitchTab(idx); };
                sidebar.Controls.Add(b);
                btns[i] = b;
                y += S(38);
            }

            var acctCard = new RoundedPanel(S(11), Color.White, BorderSubtle) {
                Bounds = new Rectangle(S(10), y + S(10), S(164), S(74)),
                Padding = new Padding(S(8), S(7), S(8), S(8))
            };
            sidebarAccountMeta = new Label {
                Dock = DockStyle.Top,
                Height = S(22),
                Font = UiFont(10.2f, true),
                ForeColor = InkMuted,
                BackColor = Color.White,
                TextAlign = ContentAlignment.MiddleLeft,
                AutoEllipsis = true,
                Text = "未登录胖嘟账号"
            };
            btnSidebarAccount = new CrispButton(scale, true) {
                Dock = DockStyle.Bottom,
                Height = S(30),
                Text = "登录账号 / 内测更新"
            };
            btnSidebarAccount.Click += delegate { OpenAccountLoginDialog(); };
            acctCard.Controls.Add(btnSidebarAccount);
            acctCard.Controls.Add(sidebarAccountMeta);
            sidebar.Controls.Add(acctCard);
            SyncAccountSidebarUi();

            var footerWrap = new Panel {
                Dock = DockStyle.Bottom,
                Height = S(128),
                Padding = new Padding(S(10), S(4), S(10), S(12)),
                BackColor = Color.Transparent
            };
            var footerCard = new RoundedPanel(S(12), Color.White, BorderSubtle) {
                Dock = DockStyle.Fill,
                Padding = new Padding(S(10), S(8), S(10), S(10))
            };
            footerWrap.Controls.Add(footerCard);
            sidebar.Controls.Add(footerWrap);

            var btnMinimizeTray = new CrispButton(scale, false) {
                Dock = DockStyle.Bottom,
                Height = S(30),
                Text = "最小化到托盘"
            };
            btnMinimizeTray.Click += delegate { app.WindowState = FormWindowState.Minimized; };

            sidebarPairedSummary = new Label {
                Dock = DockStyle.Fill,
                Font = UiFont(10.5f),
                ForeColor = InkMuted,
                Text = "检测已授权手机…",
                BackColor = Color.White
            };
            var pcNameLbl = new Label {
                Dock = DockStyle.Top,
                Height = S(20),
                Font = UiFont(12f, true),
                ForeColor = InkDark,
                Text = Environment.MachineName,
                AutoEllipsis = true,
                BackColor = Color.White
            };
            footerCard.Controls.Add(sidebarPairedSummary);
            footerCard.Controls.Add(pcNameLbl);
            footerCard.Controls.Add(btnMinimizeTray);

            return btns;
        }

        private Panel NewScrollPage()
        {
            return new Panel {
                AutoScroll = true,
                BackColor = BgCanvas
            };
        }

        private Panel BuildCompactHeader(string title, string subtitle)
        {
            var box = new Panel {
                Dock = DockStyle.Top,
                Height = S(46),
                BackColor = BgCanvas,
                Margin = new Padding(0)
            };
            var sub = new Label {
                Dock = DockStyle.Bottom,
                Height = S(18),
                Font = UiFont(11.2f),
                ForeColor = InkMuted,
                Text = subtitle,
                AutoEllipsis = true
            };
            var ttl = new Label {
                Dock = DockStyle.Top,
                Height = S(26),
                Font = UiFont(18.5f, true),
                ForeColor = InkDark,
                Text = title,
                AutoEllipsis = true
            };
            box.Controls.Add(sub);
            box.Controls.Add(ttl);
            return box;
        }

        // Helper: Zero-overlap 2-column grid (Col 0 = 100% fluid text, Col 1 = fixed right actions)
        private TableLayoutPanel CreateTwoColGrid(int rightColWidthPx)
        {
            var t = new TableLayoutPanel {
                Dock = DockStyle.Fill,
                ColumnCount = 2,
                RowCount = 1,
                BackColor = Color.Transparent,
                Margin = new Padding(0),
                Padding = new Padding(0)
            };
            t.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100f));
            t.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, rightColWidthPx));
            t.RowStyles.Add(new RowStyle(SizeType.Percent, 100f));
            return t;
        }

        // Helper: Modern soft rounded input field with native Win32 placeholder & crisp vertical centering
        private RoundedPanel WrapModernInput(TextBox tb, Padding margin, string placeholder = "")
        {
            var fill = Color.FromArgb(247, 246, 252);
            var idleBorder = Color.FromArgb(224, 220, 238);
            tb.BorderStyle = BorderStyle.None;
            tb.BackColor = fill;
            tb.ForeColor = InkDark;
            tb.Dock = DockStyle.None;
            tb.Anchor = AnchorStyles.Left | AnchorStyles.Right;
            var wrap = new RoundedPanel(S(10), fill, idleBorder) {
                Dock = DockStyle.Fill,
                Height = S(34),
                Margin = margin,
                Cursor = Cursors.IBeam
            };
            Action centerTb = delegate {
                int padX = S(11);
                int h = tb.PreferredHeight;
                tb.Bounds = new Rectangle(padX, Math.Max(2, (wrap.ClientSize.Height - h) / 2), Math.Max(20, wrap.ClientSize.Width - padX * 2), h);
            };
            wrap.Controls.Add(tb);
            wrap.Layout += delegate { centerTb(); };
            wrap.Resize += delegate { centerTb(); };
            wrap.Click += delegate { tb.Focus(); };
            tb.Enter += delegate { wrap.BorderColor = BrandPurple; };
            tb.Leave += delegate { wrap.BorderColor = idleBorder; };
            if (!String.IsNullOrEmpty(placeholder))
            {
                Action applyCue = delegate {
                    try { if (tb.IsHandleCreated) SendMessage(tb.Handle, 0x1501, new IntPtr(1), placeholder); }
                    catch { }
                };
                tb.HandleCreated += delegate { applyCue(); };
                if (tb.IsHandleCreated) applyCue();
            }
            return wrap;
        }

        // Helper: Modern borderless card list with soft rounded rows & centered empty state (zero Win98 square box!)
        private RoundedPanel WrapModernList(ListBox lb, string emptyHint, out Label emptyLbl, int rowHeightPx = 34)
        {
            var bg = Color.FromArgb(248, 248, 252);
            lb.BorderStyle = BorderStyle.None;
            lb.BackColor = bg;
            lb.ForeColor = InkDark;
            lb.Dock = DockStyle.Fill;
            lb.IntegralHeight = false;
            lb.DrawMode = DrawMode.OwnerDrawFixed;
            lb.ItemHeight = S(rowHeightPx);
            lb.DrawItem += (s, e) => {
                if (e.Index < 0 || e.Index >= lb.Items.Count) return;
                e.Graphics.SmoothingMode = SmoothingMode.AntiAlias;
                using (var bgBrush = new SolidBrush(bg))
                    e.Graphics.FillRectangle(bgBrush, e.Bounds);
                bool sel = (e.State & DrawItemState.Selected) != 0;
                var cardRect = new Rectangle(e.Bounds.X + S(2), e.Bounds.Y + S(2), Math.Max(4, e.Bounds.Width - S(4)), Math.Max(4, e.Bounds.Height - S(4)));
                Color rowFill = sel ? BrandPurpleLight : Color.White;
                Color rowBorder = sel ? Color.FromArgb(186, 170, 245) : Color.FromArgb(236, 234, 244);
                using (var path = RoundedRectPath(cardRect, S(8)))
                using (var fillBrush = new SolidBrush(rowFill))
                using (var pen = new Pen(rowBorder, 1f))
                {
                    e.Graphics.FillPath(fillBrush, path);
                    e.Graphics.DrawPath(pen, path);
                }
                string text = Convert.ToString(lb.Items[e.Index]) ?? "";
                var textRect = new Rectangle(cardRect.X + S(10), cardRect.Y, Math.Max(4, cardRect.Width - S(20)), cardRect.Height);
                TextRenderer.DrawText(
                    e.Graphics,
                    text,
                    lb.Font,
                    textRect,
                    sel ? BrandPurple : InkDark,
                    TextFormatFlags.Left | TextFormatFlags.VerticalCenter | TextFormatFlags.EndEllipsis | TextFormatFlags.NoPrefix);
            };

            var wrap = new RoundedPanel(S(11), bg, Color.FromArgb(234, 232, 244)) {
                Dock = DockStyle.Fill,
                Padding = new Padding(S(6))
            };
            wrap.Controls.Add(lb);

            emptyLbl = null;
            if (!String.IsNullOrEmpty(emptyHint))
            {
                emptyLbl = new Label {
                    Dock = DockStyle.Fill,
                    BackColor = bg,
                    ForeColor = InkMuted,
                    Font = UiFont(11.2f),
                    TextAlign = ContentAlignment.MiddleCenter,
                    Text = emptyHint,
                    Padding = new Padding(S(14))
                };
                wrap.Controls.Add(emptyLbl);
                emptyLbl.BringToFront();
            }
            return wrap;
        }

        private RoundedPanel WrapModernTextArea(TextBox tb, bool darkCode = false)
        {
            var bg = darkCode ? TermBg : Color.FromArgb(248, 248, 252);
            var fg = darkCode ? Color.FromArgb(214, 232, 255) : InkDark;
            var bd = darkCode ? Color.FromArgb(46, 44, 72) : Color.FromArgb(234, 232, 244);
            tb.BorderStyle = BorderStyle.None;
            tb.BackColor = bg;
            tb.ForeColor = fg;
            tb.Dock = DockStyle.Fill;
            var wrap = new RoundedPanel(S(11), bg, bd) {
                Dock = DockStyle.Fill,
                Padding = new Padding(S(12), S(10), S(12), S(10))
            };
            wrap.Controls.Add(tb);
            return wrap;
        }

        private static string PrettyFormatJson(string json)
        {
            if (String.IsNullOrEmpty(json)) return "";
            var sb = new StringBuilder(json.Length * 2);
            bool inStr = false;
            bool esc = false;
            int indent = 0;
            for (int i = 0; i < json.Length; i++)
            {
                char ch = json[i];
                if (inStr)
                {
                    sb.Append(ch);
                    if (esc) esc = false;
                    else if (ch == '\\') esc = true;
                    else if (ch == '"') inStr = false;
                    continue;
                }
                if (ch == '"') { inStr = true; sb.Append(ch); }
                else if (ch == '{' || ch == '[')
                {
                    sb.Append(ch);
                    // Keep empty {} or [] inline
                    if (i + 1 < json.Length && (json[i + 1] == '}' || json[i + 1] == ']')) continue;
                    indent++;
                    sb.Append("\r\n").Append(' ', indent * 2);
                }
                else if (ch == '}' || ch == ']')
                {
                    if (i > 0 && (json[i - 1] == '{' || json[i - 1] == '[')) { sb.Append(ch); continue; }
                    indent = Math.Max(0, indent - 1);
                    sb.Append("\r\n").Append(' ', indent * 2).Append(ch);
                }
                else if (ch == ',')
                {
                    sb.Append(",\r\n").Append(' ', indent * 2);
                }
                else if (ch == ':')
                {
                    sb.Append(": ");
                }
                else if (!Char.IsWhiteSpace(ch))
                {
                    sb.Append(ch);
                }
            }
            return sb.ToString();
        }

        // ==================== TAB 0: 连接总览 ====================
        private Panel BuildDashboardPage()
        {
            var page = new Panel { BackColor = BgCanvas };

            var header = BuildCompactHeader("连接总览", "本机设备码、无人值守密码与免点确认二维码一屏直达，手机/电脑随时免同意连入");

            // Big fluid body
            var body = new TableLayoutPanel {
                Dock = DockStyle.Fill,
                ColumnCount = 1,
                RowCount = 4,
                BackColor = BgCanvas,
                Padding = new Padding(0, S(8), 0, 0)
            };
            body.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100f));
            body.RowStyles.Add(new RowStyle(SizeType.Absolute, S(242)));
            body.RowStyles.Add(new RowStyle(SizeType.AutoSize));
            body.RowStyles.Add(new RowStyle(SizeType.AutoSize));
            body.RowStyles.Add(new RowStyle(SizeType.Percent, 100f));

            heroCard = new HeroCard(scale) { Dock = DockStyle.Fill, Margin = new Padding(0, 0, 0, S(8)) };
            heroCard.CopyCodeClicked += delegate { CopyDeviceCode(); };
            heroCard.CopyPasswordClicked += delegate { CopyAccessPassword(); };
            heroCard.TogglePasswordVisibilityClicked += delegate { showPasswordPlain = !showPasswordPlain; SyncAll(); };
            heroCard.EditPasswordClicked += delegate { PromptEditAccessPassword(); };
            heroCard.RefreshQrClicked += delegate { RefreshLiveInvite(); };
            heroCard.NetworkSettingsClicked += delegate { SwitchTab(3); };

            // Auto-hiding homepage 1-click Firewall Acceleration Ribbon (shown ONLY if ports 21118/21120 aren't allowed yet!)
            firewallBanner = new RoundedPanel(S(11), AmberBg, Color.FromArgb(242, 198, 118)) {
                Dock = DockStyle.Top,
                Height = S(44),
                Margin = new Padding(0, 0, 0, S(8)),
                Padding = new Padding(S(14), S(6), S(10), S(6)),
                Visible = false
            };
            var fwGrid = CreateTwoColGrid(S(154));
            firewallBannerLabel = new Label {
                Dock = DockStyle.Fill, Font = UiFont(11.4f, true), ForeColor = Color.FromArgb(135, 68, 8),
                TextAlign = ContentAlignment.MiddleLeft, AutoEllipsis = true,
                Text = "本机直连端口（21118/21120）尚未放行，同 Wi-Fi 易绕中继 —— 放行后立享 2ms 满速直连"
            };
            btnBannerAllowFw = new CrispButton(scale, true) { Dock = DockStyle.Fill, Text = "一键放行直连" };
            btnBannerAllowFw.PrimaryColor = Amber;
            btnBannerAllowFw.Click += delegate { AllowFirewallPortsAsync(); };
            fwGrid.Controls.Add(firewallBannerLabel, 0, 0);
            fwGrid.Controls.Add(btnBannerAllowFw, 1, 0);
            firewallBanner.Controls.Add(fwGrid);

            // Optional manual pairing banner (hidden by default since 0-click auto-approve is ON!)
            approvalBanner = new RoundedPanel(S(12), AmberBg, Color.FromArgb(242, 198, 118)) {
                Dock = DockStyle.Top,
                Height = S(62),
                Margin = new Padding(0, 0, 0, S(10)),
                Padding = new Padding(S(14), S(8), S(14), S(8)),
                Visible = false
            };
            var banGrid = CreateTwoColGrid(S(216));
            var banLeft = new Panel { Dock = DockStyle.Fill, BackColor = Color.Transparent };
            approvalTitle = new Label { Dock = DockStyle.Top, Height = S(22), Font = UiFont(13f, true), ForeColor = Color.FromArgb(135, 68, 8) };
            approvalSub = new Label { Dock = DockStyle.Fill, Font = UiFont(11f), ForeColor = Color.FromArgb(148, 84, 16) };
            banLeft.Controls.Add(approvalSub);
            banLeft.Controls.Add(approvalTitle);
            var banRight = new FlowLayoutPanel { Dock = DockStyle.Fill, FlowDirection = FlowDirection.RightToLeft, WrapContents = false, BackColor = Color.Transparent, Padding = new Padding(0, S(6), 0, 0) };
            rejectBtn = new CrispButton(scale, false) { Size = new Size(S(76), S(32)), Text = "拒绝", Margin = new Padding(S(6), 0, 0, 0) };
            rejectBtn.Click += delegate { if (pendingPhoneId != null && liveInvite != null) liveInvite.Decide(pendingPhoneId, false); };
            approveBtn = new CrispButton(scale, true) { Size = new Size(S(116), S(32)), Text = "批准配对" };
            approveBtn.PrimaryColor = Emerald;
            approveBtn.Click += delegate { if (pendingPhoneId != null && liveInvite != null) liveInvite.Decide(pendingPhoneId, true); };
            banRight.Controls.Add(rejectBtn);
            banRight.Controls.Add(approveBtn);
            banGrid.Controls.Add(banLeft, 0, 0);
            banGrid.Controls.Add(banRight, 1, 0);
            approvalBanner.Controls.Add(banGrid);

            // Spacious 2x2 quick action grid filling the rest of the screen
            var grid = new TableLayoutPanel {
                Dock = DockStyle.Fill,
                ColumnCount = 2,
                RowCount = 2,
                BackColor = Color.Transparent,
                Margin = new Padding(0)
            };
            grid.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 50f));
            grid.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 50f));
            grid.RowStyles.Add(new RowStyle(SizeType.Percent, 50f));
            grid.RowStyles.Add(new RowStyle(SizeType.Percent, 50f));

            tilePeer = new FeatureTileCard(scale, "远程桌面（主控 / 被控）", "内置 60FPS + 桌面音频内核后台自动就绪 · 也可一键连别的电脑", 4, BrandPurple) {
                Dock = DockStyle.Fill, Margin = new Padding(0, 0, S(7), S(7))
            };
            tilePeer.Click += delegate { SwitchTab(1); };

            tileTerminal = new FeatureTileCard(scale, "AI 总指挥终端", "可选 API/本机账号总指挥 · 1/2/4分屏多开 · 写入原生 CLI 历史", 2, Emerald) {
                Dock = DockStyle.Fill, Margin = new Padding(S(7), 0, 0, S(7))
            };
            tileTerminal.Click += delegate { SwitchTab(2); };

            tileDesktop = new FeatureTileCard(scale, "官方中转与直连加速", "登录邮箱启用官方中转 · 优先局域网 / IPv6 直连", 0, Color.FromArgb(14, 132, 168)) {
                Dock = DockStyle.Fill, Margin = new Padding(0, S(7), S(7), 0)
            };
            tileDesktop.Click += delegate { SwitchTab(3); };

            tileFiles = new FeatureTileCard(scale, "双向加密文件互传", "手机 ↔ 电脑直传文件、目录读写与剪贴板同步", 1, Color.FromArgb(217, 119, 6)) {
                Dock = DockStyle.Fill, Margin = new Padding(S(7), S(7), 0, 0)
            };
            tileFiles.Click += delegate { app.OpenFileTransfer(); };

            grid.Controls.Add(tilePeer, 0, 0);
            grid.Controls.Add(tileTerminal, 1, 0);
            grid.Controls.Add(tileDesktop, 0, 1);
            grid.Controls.Add(tileFiles, 1, 1);

            body.Controls.Add(heroCard, 0, 0);
            body.Controls.Add(firewallBanner, 0, 1);
            body.Controls.Add(approvalBanner, 0, 2);
            body.Controls.Add(grid, 0, 3);

            page.Controls.Add(body);
            page.Controls.Add(header);
            return page;
        }

        // ==================== TAB 1: 统一远程桌面（本机被控状态 + 连接另一台电脑 + 文件互传） ====================
        private Panel BuildRemoteConnectPcPage()
        {
            var page = new Panel { BackColor = BgCanvas };
            var header = BuildCompactHeader("远程桌面（60FPS · 一体化主控与被控）", "内置 60FPS + 音频内核已随本软件自动运行且共用同一套密码；既可被手机秒连，也可直接远控另一台电脑");

            var body = new TableLayoutPanel {
                Dock = DockStyle.Fill,
                ColumnCount = 1,
                RowCount = 3,
                BackColor = BgCanvas,
                Padding = new Padding(0, S(8), 0, 0)
            };
            body.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100f));
            body.RowStyles.Add(new RowStyle(SizeType.Absolute, S(112)));
            body.RowStyles.Add(new RowStyle(SizeType.Absolute, S(136)));
            body.RowStyles.Add(new RowStyle(SizeType.Percent, 100f));

            // Top Slim Card: Local Host 60FPS Status (Zero second app / Zero second password!)
            var hostCard = new RoundedPanel(S(14), Color.White, BorderSubtle) {
                Dock = DockStyle.Fill,
                Margin = new Padding(0, 0, 0, S(8)),
                Padding = new Padding(S(16), S(10), S(16), S(10))
            };
            var hostGrid = CreateTwoColGrid(S(246));
            var hostLeft = new TableLayoutPanel { Dock = DockStyle.Fill, ColumnCount = 1, RowCount = 3, BackColor = Color.White, Padding = new Padding(0, 0, S(10), 0) };
            hostLeft.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100f));
            hostLeft.RowStyles.Add(new RowStyle(SizeType.Absolute, S(26)));
            hostLeft.RowStyles.Add(new RowStyle(SizeType.Absolute, S(22)));
            hostLeft.RowStyles.Add(new RowStyle(SizeType.Percent, 100f));

            nativeHostIdLabel = new Label {
                Dock = DockStyle.Fill, Font = UiFont(13f, true), ForeColor = InkDark, AutoEllipsis = true,
                Text = "本机 60FPS 远控内核：正在自动就绪…"
            };
            nativeEngineStatusLabel = new Label {
                Dock = DockStyle.Fill, Font = UiFont(11f), ForeColor = Emerald, AutoEllipsis = true,
                Text = "● 已与本机连接密码自动同步，无需另开软件或重复设密码。"
            };
            monitorsListLabel = new Label {
                Dock = DockStyle.Fill, Font = UiFont(10.8f), ForeColor = InkMuted, AutoEllipsis = true
            };
            hostLeft.Controls.Add(nativeHostIdLabel, 0, 0);
            hostLeft.Controls.Add(nativeEngineStatusLabel, 0, 1);
            hostLeft.Controls.Add(monitorsListLabel, 0, 2);

            var hostRight = new FlowLayoutPanel {
                Dock = DockStyle.Fill, FlowDirection = FlowDirection.RightToLeft, WrapContents = true,
                BackColor = Color.White, Padding = new Padding(0, S(10), 0, 0)
            };
            var btnOpenFilesQuick = new CrispButton(scale, false) { Size = new Size(S(96), S(32)), Text = "传文件", Margin = new Padding(0, 0, 0, S(6)) };
            btnOpenFilesQuick.Click += delegate { app.OpenFileTransfer(); };
            var btnCopyNativeIdQuick = new CrispButton(scale, false) { Size = new Size(S(112), S(32)), Text = "复制设备码", Margin = new Padding(S(6), 0, 0, S(6)) };
            btnCopyNativeIdQuick.Click += delegate { CopyDeviceCode(); };
            hostRight.Controls.Add(btnOpenFilesQuick);
            hostRight.Controls.Add(btnCopyNativeIdQuick);
            hostGrid.Controls.Add(hostLeft, 0, 0);
            hostGrid.Controls.Add(hostRight, 1, 0);
            hostCard.Controls.Add(hostGrid);

            // Middle Quick Connect Card (Control Another PC)
            var connCard = new RoundedPanel(S(14), Color.White, BorderSubtle) {
                Dock = DockStyle.Fill,
                Margin = new Padding(0, 0, 0, S(8)),
                Padding = new Padding(S(16), S(10), S(16), S(10))
            };
            var connStack = new TableLayoutPanel {
                Dock = DockStyle.Fill,
                ColumnCount = 1,
                RowCount = 3,
                BackColor = Color.White
            };
            connStack.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100f));
            connStack.RowStyles.Add(new RowStyle(SizeType.Absolute, S(40)));
            connStack.RowStyles.Add(new RowStyle(SizeType.Absolute, S(42)));
            connStack.RowStyles.Add(new RowStyle(SizeType.Percent, 100f));

            var inputsRow = new TableLayoutPanel {
                Dock = DockStyle.Fill, ColumnCount = 4, RowCount = 1, BackColor = Color.White
            };
            inputsRow.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, S(104)));
            inputsRow.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 58f));
            inputsRow.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, S(84)));
            inputsRow.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 42f));
            inputsRow.RowStyles.Add(new RowStyle(SizeType.Percent, 100f));

            inputsRow.Controls.Add(new Label {
                Dock = DockStyle.Fill, Text = "设备码或 IP：", Font = UiFont(12f, true), ForeColor = InkDark, TextAlign = ContentAlignment.MiddleLeft
            }, 0, 0);
            peerTargetInput = new TextBox { Font = UiFont(12f, false, "Consolas") };
            inputsRow.Controls.Add(WrapModernInput(peerTargetInput, new Padding(0, S(1), S(14), S(1)), "9 位设备码或局域网 IP（如 192.168.1.102）"), 1, 0);

            inputsRow.Controls.Add(new Label {
                Dock = DockStyle.Fill, Text = "连接密码：", Font = UiFont(12f, true), ForeColor = InkDark, TextAlign = ContentAlignment.MiddleLeft
            }, 2, 0);
            peerPasswordInput = new TextBox { Font = UiFont(12f, false, "Consolas") };
            peerPasswordInput.KeyDown += (s, e) => { if (e.KeyCode == Keys.Enter) { e.SuppressKeyPress = true; ConnectToRemotePc(false); } };
            inputsRow.Controls.Add(WrapModernInput(peerPasswordInput, new Padding(0, S(1), 0, S(1)), "输入对方连接密码"), 3, 0);

            var btnRow = new FlowLayoutPanel {
                Dock = DockStyle.Fill, FlowDirection = FlowDirection.LeftToRight, WrapContents = false, BackColor = Color.White, Padding = new Padding(0, S(3), 0, 0)
            };
            btnPeerConnect = new CrispButton(scale, true) { Size = new Size(S(198), S(33)), Text = "连接对方 60FPS 远程桌面", Margin = new Padding(0, 0, S(8), 0) };
            btnPeerConnect.Click += delegate { ConnectToRemotePc(false); };
            var btnControlPhone = new CrispButton(scale, false) { Size = new Size(S(152), S(33)), Text = "控制手机 (PC→手机)", Margin = new Padding(0, 0, S(8), 0) };
            btnControlPhone.Click += delegate { OpenPhoneRemoteDialog(); };
            btnPeerQuickCmd = new CrispButton(scale, false) { Size = new Size(S(126), S(33)), Text = "快捷执行命令", Margin = new Padding(0, 0, S(8), 0) };
            btnPeerQuickCmd.Click += delegate { ConnectToRemotePc(true); };
            btnRow.Controls.AddRange(new Control[] { btnPeerConnect, btnControlPhone, btnPeerQuickCmd });

            peerConnectStatus = new Label {
                Dock = DockStyle.Fill, Font = UiFont(11f), ForeColor = InkMuted, TextAlign = ContentAlignment.MiddleLeft, AutoEllipsis = true,
                Text = "输入对方电脑的 9 位设备码（或局域网 IP）+ 连接密码，直接打开高清 60FPS 远程桌面。"
            };

            connStack.Controls.Add(inputsRow, 0, 0);
            connStack.Controls.Add(btnRow, 0, 1);
            connStack.Controls.Add(peerConnectStatus, 0, 2);
            connCard.Controls.Add(connStack);

            // Bottom split: Left = Auto-discovered LAN PCs, Right = Saved Remote PCs
            var split = new TableLayoutPanel {
                Dock = DockStyle.Fill, ColumnCount = 2, RowCount = 1, BackColor = BgCanvas
            };
            split.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 50f));
            split.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 50f));
            split.RowStyles.Add(new RowStyle(SizeType.Percent, 100f));

            var lanCard = new RoundedPanel(S(14), Color.White, BorderSubtle) {
                Dock = DockStyle.Fill, Margin = new Padding(0, 0, S(6), S(4)), Padding = new Padding(S(14), S(10), S(14), S(12))
            };
            var lanHead = new Panel { Dock = DockStyle.Top, Height = S(30), BackColor = Color.White };
            btnPeerScan = new CrispButton(scale, false) { Dock = DockStyle.Right, Width = S(96), Text = "重新扫描" };
            btnPeerScan.Click += delegate { ScanLanPeersAsync(); };
            lanHead.Controls.Add(new Label { Dock = DockStyle.Fill, Font = UiFont(13f, true), ForeColor = InkDark, Text = "局域网发现的电脑（双击填入）", TextAlign = ContentAlignment.MiddleLeft });
            lanHead.Controls.Add(btnPeerScan);

            lanPeersList = new ListBox { Font = UiFont(11.4f, false, "Consolas") };
            lanPeersList.DoubleClick += delegate { FillFromSelectedLanPeer(); };
            lanPeersList.SelectedIndexChanged += delegate { FillFromSelectedLanPeer(); };
            var lanPad = new Panel { Dock = DockStyle.Fill, Padding = new Padding(0, S(8), 0, 0), BackColor = Color.White };
            lanPad.Controls.Add(WrapModernList(lanPeersList, "暂未发现同网其他胖嘟电脑\n可直接输入上方 9 位设备码 + 密码跨网直连", out lanPeersEmptyLabel, 36));
            lanCard.Controls.Add(lanPad);
            lanCard.Controls.Add(lanHead);

            var savedCard = new RoundedPanel(S(14), Color.White, BorderSubtle) {
                Dock = DockStyle.Fill, Margin = new Padding(S(6), 0, 0, S(4)), Padding = new Padding(S(14), S(10), S(14), S(12))
            };
            var savedHead = new Panel { Dock = DockStyle.Top, Height = S(30), BackColor = Color.White };
            btnPeerRemoveSaved = new CrispButton(scale, false) { Dock = DockStyle.Right, Width = S(74), Text = "移除", Enabled = false };
            btnPeerRemoveSaved.AccentForeColor = DangerRed;
            btnPeerRemoveSaved.Click += delegate { RemoveSelectedSavedPeer(); };
            savedHead.Controls.Add(new Label { Dock = DockStyle.Fill, Font = UiFont(13f, true), ForeColor = InkDark, Text = "常用电脑（双击直接重连）", TextAlign = ContentAlignment.MiddleLeft });
            savedHead.Controls.Add(btnPeerRemoveSaved);

            savedPeersList = new ListBox { Font = UiFont(11.4f, false, "Consolas") };
            savedPeersList.SelectedIndexChanged += delegate {
                btnPeerRemoveSaved.Enabled = savedPeersList.SelectedIndex >= 0;
                FillFromSelectedSavedPeer(false);
            };
            savedPeersList.DoubleClick += delegate { FillFromSelectedSavedPeer(true); };
            var savedPad = new Panel { Dock = DockStyle.Fill, Padding = new Padding(0, S(8), 0, 0), BackColor = Color.White };
            savedPad.Controls.Add(WrapModernList(savedPeersList, "暂无常用电脑\n连接过的电脑会自动保存在这里，双击直接重连", out savedPeersEmptyLabel, 36));
            savedCard.Controls.Add(savedPad);
            savedCard.Controls.Add(savedHead);

            split.Controls.Add(lanCard, 0, 0);
            split.Controls.Add(savedCard, 1, 0);

            body.Controls.Add(hostCard, 0, 0);
            body.Controls.Add(connCard, 0, 1);
            body.Controls.Add(split, 0, 2);

            page.Controls.Add(body);
            page.Controls.Add(header);
            return page;
        }

        // ==================== TAB 2: AI 总指挥终端与全高深色多开工作台 ====================
        private Panel BuildAgentsTerminalPage()
        {
            var page = new Panel { BackColor = BgCanvas };
            var header = BuildCompactHeader("AI 总指挥终端与多开工作台", "左侧用本机已登录 Claude Code 或云端 API 真实统筹派活，右侧全高深色终端实时直播输出并计入原生 CLI 历史");

            var body = new TableLayoutPanel {
                Dock = DockStyle.Fill, ColumnCount = 1, RowCount = 2, BackColor = BgCanvas,
                Padding = new Padding(0, S(6), 0, 0)
            };
            body.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100f));
            body.RowStyles.Add(new RowStyle(SizeType.Absolute, S(48))); // Slim top toolbar (workspace + tools drawer + perm + kill)
            body.RowStyles.Add(new RowStyle(SizeType.Percent, 100f));   // Full-height split: Commander Chat + Dark IDE Terminal Matrix

            // Row 0: Slim AI Master & Workspace Toolbar
            var ctrlCard = new RoundedPanel(S(12), Color.White, BorderSubtle) {
                Dock = DockStyle.Fill, Margin = new Padding(0, 0, 0, S(6)), Padding = new Padding(S(12), S(5), S(12), S(5))
            };
            var ctrlGrid = CreateTwoColGrid(S(548));
            aiMasterStatus = new Label {
                Dock = DockStyle.Fill, Font = UiFont(11.8f, true), ForeColor = Emerald,
                TextAlign = ContentAlignment.MiddleLeft, AutoEllipsis = true,
                Text = "● AI 总指挥就绪"
            };
            var ctrlBtns = new FlowLayoutPanel {
                Dock = DockStyle.Fill, FlowDirection = FlowDirection.RightToLeft, WrapContents = false, BackColor = Color.White, Padding = new Padding(0, S(2), 0, 0)
            };
            btnAiKillAll = new CrispButton(scale, true) { Size = new Size(S(86), S(28)), Text = "■ 全部急停", Margin = new Padding(S(5), 0, 0, 0) };
            btnAiKillAll.PrimaryColor = DangerRed;
            btnAiKillAll.Click += delegate {
                if (app.AiControl == null) return;
                int n = app.AiControl.KillAllActiveJobs() + app.AiControl.LiveAgents.KillAll();
                SyncAll();
                if (n > 0) MessageBox.Show(app, "已立即终止 " + n + " 个正在运行的终端/Agent 任务。", "一键急停");
            };
            btnAiMasterToggle = new CrispButton(scale, false) { Size = new Size(S(70), S(28)), Text = "暂停 AI", Margin = new Padding(S(5), 0, 0, 0) };
            btnAiMasterToggle.Click += delegate { if (app.AiControl != null) { app.AiControl.AiTerminalEnabled = !app.AiControl.AiTerminalEnabled; SyncAll(); } };
            btnAgentPermMode = new CrispButton(scale, false) { Size = new Size(S(106), S(28)), Text = "Agent：全权 ↻", Margin = new Padding(S(5), 0, 0, 0) };
            btnAgentPermMode.Click += delegate {
                if (app.TunnelPrefs == null || app.AiControl == null) return;
                string cur = TunnelPreferences.NormalizeAgentPermission(app.TunnelPrefs.AgentPermissionMode);
                app.TunnelPrefs.AgentPermissionMode = cur == "full" ? "workspace" : cur == "workspace" ? "readonly" : "full";
                app.AiControl.NotifyExternalChange();
                SyncAll();
            };
            var btnToolsDrawer = new CrispButton(scale, false) { Size = new Size(S(88), S(28)), Text = "工具与目录", Margin = new Padding(S(5), 0, 0, 0) };
            btnToolsDrawer.Click += delegate { OpenToolsAndWorkspacesDrawer(); };
            btnActiveWorkspace = new CrispButton(scale, false) { Size = new Size(S(140), S(28)), Text = "目录：Desktop ▾", Margin = new Padding(S(5), 0, 0, 0) };
            btnActiveWorkspace.AccentForeColor = BrandPurple;
            btnActiveWorkspace.Click += delegate { ShowWorkspaceQuickMenu(); };
            ctrlBtns.Controls.AddRange(new Control[] { btnAiKillAll, btnAiMasterToggle, btnAgentPermMode, btnToolsDrawer, btnActiveWorkspace });
            ctrlGrid.Controls.Add(aiMasterStatus, 0, 0);
            ctrlGrid.Controls.Add(ctrlBtns, 1, 0);
            ctrlCard.Controls.Add(ctrlGrid);

            // Row 1: Full-Height Split Left Commander Chat (37%) + Right Dark IDE Terminal Matrix (63%)
            var orchSplit = new TableLayoutPanel {
                Dock = DockStyle.Fill, ColumnCount = 2, RowCount = 1, BackColor = BgCanvas, Margin = new Padding(0)
            };
            orchSplit.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 37f));
            orchSplit.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 63f));
            orchSplit.RowStyles.Add(new RowStyle(SizeType.Percent, 100f));

            // Left: Real AI Commander Chat & Feedback Cards
            var cmdCard = new RoundedPanel(S(14), Color.White, BorderSubtle) {
                Dock = DockStyle.Fill, Margin = new Padding(0, 0, S(8), S(2)), Padding = new Padding(S(12), S(10), S(12), S(10))
            };
            var cmdLayout = new TableLayoutPanel { Dock = DockStyle.Fill, ColumnCount = 1, RowCount = 4, BackColor = Color.White };
            cmdLayout.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100f));
            cmdLayout.RowStyles.Add(new RowStyle(SizeType.Absolute, S(36))); // Commander Engine Selector
            cmdLayout.RowStyles.Add(new RowStyle(SizeType.Percent, 100f));   // Spacious Messages + Feedback Cards
            cmdLayout.RowStyles.Add(new RowStyle(SizeType.Absolute, S(36))); // Clean Honest Quick Pills
            cmdLayout.RowStyles.Add(new RowStyle(SizeType.Absolute, S(40))); // Input + Send

            btnCommanderConfig = new CrispButton(scale, false) {
                Dock = DockStyle.Fill, Text = "总指挥：本机账号 · Claude Code ▾", Margin = new Padding(0, 0, 0, S(5))
            };
            btnCommanderConfig.AccentForeColor = BrandPurple;
            btnCommanderConfig.Click += delegate { OpenCommanderConfigDialog(); };

            var feedWrap = new RoundedPanel(S(11), Color.FromArgb(248, 248, 252), Color.FromArgb(236, 234, 244)) {
                Dock = DockStyle.Fill, Margin = new Padding(0, S(2), 0, S(4)), Padding = new Padding(S(6))
            };
            commanderFeedFlow = new FlowLayoutPanel {
                Dock = DockStyle.Fill, FlowDirection = FlowDirection.TopDown, WrapContents = false, AutoScroll = true,
                BackColor = Color.FromArgb(248, 248, 252), Padding = new Padding(S(2))
            };
            commanderFeedFlow.SizeChanged += delegate {
                int w = Math.Max(S(180), commanderFeedFlow.ClientSize.Width - S(22));
                foreach (Control c in commanderFeedFlow.Controls) c.Width = w;
            };
            feedWrap.Controls.Add(commanderFeedFlow);

            var cmdQuickRow = new FlowLayoutPanel { Dock = DockStyle.Fill, FlowDirection = FlowDirection.LeftToRight, WrapContents = false, BackColor = Color.White, Padding = new Padding(0, S(3), 0, S(2)) };
            var btnQuickClaude = new CrispButton(scale, false) { Size = new Size(S(84), S(28)), Text = "＋ Claude", Margin = new Padding(0, 0, S(5), 0) };
            btnQuickClaude.Click += delegate { StartLocalLiveSession("claude", CurrentWorkspaceDir()); };
            var btnQuickPs = new CrispButton(scale, false) { Size = new Size(S(84), S(28)), Text = "＋ PowerShell", Margin = new Padding(0, 0, S(5), 0) };
            btnQuickPs.Click += delegate { StartLocalLiveSession("powershell", CurrentWorkspaceDir()); };
            var btnQuickCfg = new CrispButton(scale, false) { Size = new Size(S(72), S(28)), Text = "API / 账号" };
            btnQuickCfg.Click += delegate { OpenCommanderConfigDialog(); };
            cmdQuickRow.Controls.AddRange(new Control[] { btnQuickClaude, btnQuickPs, btnQuickCfg });

            var cmdInGrid = CreateTwoColGrid(S(72));
            commanderInputBox = new TextBox { Font = UiFont(11.4f) };
            commanderInputBox.KeyDown += (s, e) => { if (e.KeyCode == Keys.Enter) { e.SuppressKeyPress = true; DispatchCommanderText(commanderInputBox.Text); commanderInputBox.Text = ""; } };
            var btnCmdSend = new CrispButton(scale, true) { Dock = DockStyle.Fill, Text = "派活", Margin = new Padding(0, S(1), 0, S(1)) };
            btnCmdSend.Click += delegate { DispatchCommanderText(commanderInputBox.Text); commanderInputBox.Text = ""; };
            cmdInGrid.Controls.Add(WrapModernInput(commanderInputBox, new Padding(0, S(1), S(6), S(1)), "发任务给总指挥（如：检查当前项目代码结构）…"), 0, 0);
            cmdInGrid.Controls.Add(btnCmdSend, 1, 0);

            cmdLayout.Controls.Add(btnCommanderConfig, 0, 0);
            cmdLayout.Controls.Add(feedWrap, 0, 1);
            cmdLayout.Controls.Add(cmdQuickRow, 0, 2);
            cmdLayout.Controls.Add(cmdInGrid, 0, 3);
            cmdCard.Controls.Add(cmdLayout);

            // Right: Full-Height Dark IDE Multi-Instance Terminal Matrix (Zero scrollbar-chopped tabs!)
            var termCard = new RoundedPanel(S(14), Color.White, BorderSubtle) {
                Dock = DockStyle.Fill, Margin = new Padding(S(2), 0, 0, S(2)), Padding = new Padding(S(12), S(10), S(12), S(10))
            };
            var termLayout = new TableLayoutPanel { Dock = DockStyle.Fill, ColumnCount = 1, RowCount = 3, BackColor = Color.White };
            termLayout.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100f));
            termLayout.RowStyles.Add(new RowStyle(SizeType.Absolute, S(36))); // Crisp non-scrolling pill tabs + fixed actions
            termLayout.RowStyles.Add(new RowStyle(SizeType.Percent, 100f));   // Dark IDE Terminal Frame (built-in dark info bar + 1/2/4 output)
            termLayout.RowStyles.Add(new RowStyle(SizeType.Absolute, S(40))); // Direct input + y + Ctrl+C + Stop

            var tabStripGrid = CreateTwoColGrid(S(216));
            liveSessionTabsFlow = new FlowLayoutPanel {
                Dock = DockStyle.Fill, FlowDirection = FlowDirection.LeftToRight, WrapContents = false, AutoScroll = false,
                BackColor = Color.White, Padding = new Padding(0, S(2), 0, S(2))
            };
            var tabActions = new FlowLayoutPanel {
                Dock = DockStyle.Fill, FlowDirection = FlowDirection.RightToLeft, WrapContents = false,
                BackColor = Color.White, Padding = new Padding(0, S(2), 0, S(2))
            };
            btnPopoutTerm = new CrispButton(scale, false) { Size = new Size(S(58), S(28)), Text = "↗ 弹出", Enabled = false, Margin = new Padding(S(4), 0, 0, 0) };
            btnPopoutTerm.Click += delegate { PopoutSelectedLiveSession(); };
            var btnNewTerm = new CrispButton(scale, true) { Size = new Size(S(68), S(28)), Text = "＋ 多开", Margin = new Padding(S(4), 0, 0, 0) };
            btnNewTerm.Click += delegate { ShowNewLiveAgentMenu(); };
            btnWorkerSplitCycle = new CrispButton(scale, false) { Size = new Size(S(74), S(28)), Text = "▢ 单屏 ↻" };
            btnWorkerSplitCycle.Click += delegate {
                workerSplitCount = workerSplitCount == 1 ? 2 : workerSplitCount == 2 ? 4 : 1;
                btnWorkerSplitCycle.Text = workerSplitCount == 4 ? "⊞ 4宫格 ↻" : workerSplitCount == 2 ? "▦ 2分屏 ↻" : "▢ 单屏 ↻";
                lastTermRenderSignature = "";
                SyncAll();
            };
            tabActions.Controls.Add(btnPopoutTerm);
            tabActions.Controls.Add(btnNewTerm);
            tabActions.Controls.Add(btnWorkerSplitCycle);
            tabStripGrid.Controls.Add(liveSessionTabsFlow, 0, 0);
            tabStripGrid.Controls.Add(tabActions, 1, 0);

            // Unified Dark IDE Frame with integrated dark top status bar + copy resume button!
            var termShellWrap = new RoundedPanel(S(12), TermBg, Color.FromArgb(46, 44, 72)) {
                Dock = DockStyle.Fill, Margin = new Padding(0, S(5), 0, S(7)), Padding = new Padding(S(12), S(8), S(12), S(10))
            };
            var termDarkTop = new Panel { Dock = DockStyle.Top, Height = S(28), BackColor = TermBg };
            btnCopyResumeQuick = new CrispButton(scale, false) {
                Dock = DockStyle.Right, Width = S(92), Text = "复制续聊", Visible = false
            };
            btnCopyResumeQuick.Click += delegate {
                if (app.AiControl == null || String.IsNullOrEmpty(selectedLiveSessionId)) return;
                var s = app.AiControl.LiveAgents.Find(selectedLiveSessionId);
                if (s != null && !String.IsNullOrEmpty(s.ResumeCommand))
                {
                    Clipboard.SetText(s.ResumeCommand);
                    MessageBox.Show(app, "已复制原生续聊命令：\n" + s.ResumeCommand, "本机续聊");
                }
            };
            liveTermHeader = new Label {
                Dock = DockStyle.Fill, Font = UiFont(10.6f), ForeColor = Color.FromArgb(164, 172, 206),
                BackColor = TermBg, TextAlign = ContentAlignment.MiddleLeft, AutoEllipsis = true,
                Text = "左侧给总指挥发任务，或点右上「＋ 多开」启动本机已安装的 Claude Code / PowerShell 实时终端"
            };
            termDarkTop.Controls.Add(liveTermHeader);
            termDarkTop.Controls.Add(btnCopyResumeQuick);
            var termDarkSep = new Panel { Dock = DockStyle.Top, Height = 1, BackColor = Color.FromArgb(38, 36, 58), Margin = new Padding(0, S(4), 0, S(6)) };
            var termBodyPad = new Panel { Dock = DockStyle.Fill, BackColor = TermBg, Padding = new Padding(0, S(6), 0, 0) };
            workerGridHost = new Panel { Dock = DockStyle.Fill, BackColor = TermBg };
            liveTermOutput = new TextBox {
                Dock = DockStyle.Fill, Multiline = true, ReadOnly = true, ScrollBars = ScrollBars.Vertical,
                BackColor = TermBg, ForeColor = TermFg, Font = UiFont(11.4f, false, "Consolas"), BorderStyle = BorderStyle.None,
                Text = "胖嘟 AI 多开终端就绪。\r\n\r\n• 左侧直接给总指挥下达任务（默认调用本机已登录 Claude Code，支持 --resume 写入 ~/.claude 原生历史）\r\n• 右上角「＋ 多开」可同时启动多个隔离终端，并支持单屏 / 2分屏 / 4宫格同屏盯控"
            };
            workerGridHost.Controls.Add(liveTermOutput);
            termBodyPad.Controls.Add(workerGridHost);
            termShellWrap.Controls.Add(termBodyPad);
            termShellWrap.Controls.Add(termDarkSep);
            termShellWrap.Controls.Add(termDarkTop);

            var inputRow = CreateTwoColGrid(S(268));
            liveTermInput = new TextBox { Font = UiFont(11.4f, false, "Consolas") };
            liveTermInput.KeyDown += (s, e) => { if (e.KeyCode == Keys.Enter) { e.SuppressKeyPress = true; SendLiveTerminalInput(); } };
            var inputBtns = new FlowLayoutPanel { Dock = DockStyle.Fill, FlowDirection = FlowDirection.RightToLeft, WrapContents = false, BackColor = Color.White, Padding = new Padding(0, S(2), 0, S(1)) };
            btnStopSelectedTerm = new CrispButton(scale, false) { Size = new Size(S(60), S(34)), Text = "■ 停", Enabled = false, Margin = new Padding(S(6), 0, 0, 0) };
            btnStopSelectedTerm.AccentForeColor = DangerRed;
            btnStopSelectedTerm.Click += delegate { KillSelectedLiveSession(); };
            var btnCtrlC = new CrispButton(scale, false) { Size = new Size(S(60), S(34)), Text = "Ctrl+C", Margin = new Padding(S(6), 0, 0, 0) };
            btnCtrlC.Click += delegate { SendCtrlCToSelectedSession(); };
            var btnQuickY = new CrispButton(scale, false) { Size = new Size(S(46), S(34)), Text = "y ↵", Margin = new Padding(S(6), 0, 0, 0) };
            btnQuickY.Click += delegate {
                if (app.AiControl != null && !String.IsNullOrEmpty(selectedLiveSessionId))
                    app.AiControl.Commander.ReplyFeedback(selectedLiveSessionId, true);
            };
            var btnSendInput = new CrispButton(scale, true) { Size = new Size(S(74), S(34)), Text = "发送 ↵" };
            btnSendInput.Click += delegate { SendLiveTerminalInput(); };
            inputBtns.Controls.AddRange(new Control[] { btnStopSelectedTerm, btnCtrlC, btnQuickY, btnSendInput });
            inputRow.Controls.Add(WrapModernInput(liveTermInput, new Padding(0, S(2), S(8), S(1)), "直接往当前终端发命令或回复…"), 0, 0);
            inputRow.Controls.Add(inputBtns, 1, 0);

            termLayout.Controls.Add(tabStripGrid, 0, 0);
            termLayout.Controls.Add(termShellWrap, 0, 1);
            termLayout.Controls.Add(inputRow, 0, 2);
            termCard.Controls.Add(termLayout);

            orchSplit.Controls.Add(cmdCard, 0, 0);
            orchSplit.Controls.Add(termCard, 1, 0);

            body.Controls.Add(ctrlCard, 0, 0);
            body.Controls.Add(orchSplit, 0, 1);

            page.Controls.Add(body);
            page.Controls.Add(header);
            return page;
        }

        // ==================== TAB 3: IPv4 直连加速与中继服务器池（1:1 对齐交互原型） ====================
        private Panel BuildNetworkPairingPage()
        {
            var page = new Panel { BackColor = BgCanvas };
            var header = BuildCompactHeader("官方中转与直连加速", "登录胖嘟邮箱账号启用官方中转；优先局域网 / IPv6 点对点直连，也支持添加自建节点");

            var body = new TableLayoutPanel {
                Dock = DockStyle.Fill, ColumnCount = 1, RowCount = 4, BackColor = BgCanvas, Padding = new Padding(0, S(6), 0, 0)
            };
            body.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100f));
            body.RowStyles.Add(new RowStyle(SizeType.Absolute, S(42)));  // Action pills row (全部测速 + 添加自定义服务器 + 扫码弹窗)
            body.RowStyles.Add(new RowStyle(SizeType.Absolute, S(84)));  // Visual IPv4 3-stage Route Pipeline Banner!
            body.RowStyles.Add(new RowStyle(SizeType.Absolute, S(132))); // 2 sleek Toggle Switch cards (IPv4直连 + 跨网盲密文中继)
            body.RowStyles.Add(new RowStyle(SizeType.Percent, 100f));    // Stacked Server Node Cards (with inline 设为首选 + toggle + ×) + compact QR side panel

            // Row 0: Clean pill action strip
            var topActions = new FlowLayoutPanel {
                Dock = DockStyle.Fill, FlowDirection = FlowDirection.LeftToRight, WrapContents = false, BackColor = BgCanvas, Padding = new Padding(0, S(2), 0, S(4))
            };
            btnNetAccountLogin = new CrispButton(scale, true) { Size = new Size(S(130), S(34)), Text = "登录账号 / 更新", Margin = new Padding(0, 0, S(8), 0) };
            btnNetAccountLogin.Click += delegate { OpenAccountLoginDialog(); };
            btnProbeRelayPool = new CrispButton(scale, false) { Size = new Size(S(88), S(34)), Text = "全部测速", Margin = new Padding(0, 0, S(8), 0) };
            btnProbeRelayPool.Click += delegate { ProbeRelayPoolAsync(); };
            btnProbeIpv6 = new CrispButton(scale, false) { Size = new Size(S(132), S(34)), Text = "IPv6/v4 打洞检测", Margin = new Padding(0, 0, S(8), 0) };
            btnProbeIpv6.Click += delegate { ProbeDirectPunchCapabilityAsync(); };
            var btnAddRelay = new CrispButton(scale, false) { Size = new Size(S(132), S(34)), Text = "＋ 添加自定义服务器", Margin = new Padding(0, 0, S(8), 0) };
            btnAddRelay.Click += delegate { OpenAddRelayNodeDialog(); };
            btnAllowFirewall = new CrispButton(scale, false) { Size = new Size(S(112), S(34)), Text = "放行直连端口", Margin = new Padding(0, 0, S(4), 0) };
            btnAllowFirewall.Click += delegate { AllowFirewallPortsAsync(); };
            relayPoolHintLabel = new Label {
                AutoSize = true, Font = UiFont(10.8f), ForeColor = InkMuted, Padding = new Padding(S(6), S(9), 0, 0),
                Text = "登录启用官方中转 · 优先直连打洞"
            };
            topActions.Controls.AddRange(new Control[] { btnNetAccountLogin, btnProbeRelayPool, btnProbeIpv6, btnAddRelay, btnAllowFirewall, relayPoolHintLabel });

            // Row 1: Visual IPv4 3-Stage Route Pipeline Diagram (1:1 desktop.html!)
            routeBanner = new RoutePipelineBanner(scale) { Dock = DockStyle.Fill, Margin = new Padding(0, 0, 0, S(8)) };

            // Row 2: Two clean toggle cards (IPv4 Direct + Cross-Network Relay)
            var togglesCard = new RoundedPanel(S(14), Color.White, BorderSubtle) {
                Dock = DockStyle.Fill, Margin = new Padding(0, 0, 0, S(8)), Padding = new Padding(S(16), S(8), S(16), S(8))
            };
            var tRows = new TableLayoutPanel { Dock = DockStyle.Fill, ColumnCount = 1, RowCount = 3, BackColor = Color.White };
            tRows.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100f));
            tRows.RowStyles.Add(new RowStyle(SizeType.Percent, 48f));
            tRows.RowStyles.Add(new RowStyle(SizeType.Absolute, S(8)));
            tRows.RowStyles.Add(new RowStyle(SizeType.Percent, 52f));

            var dGrid = CreateTwoColGrid(S(64));
            var dLeft = new Panel { Dock = DockStyle.Fill, BackColor = Color.White };
            netAdaptersLabel = new Label { Dock = DockStyle.Bottom, Height = S(18), Font = UiFont(10.5f), ForeColor = InkMuted, AutoEllipsis = true, Text = "正在检测本机局域网与热点网卡…" };
            netDirectLabel = new Label { Dock = DockStyle.Fill, Font = UiFont(12.2f, true), ForeColor = InkDark, AutoEllipsis = true, TextAlign = ContentAlignment.MiddleLeft, Text = "优先 IPv4 直连加速（同网 + 公网 IPv4 UDP 打洞）" };
            dLeft.Controls.Add(netDirectLabel);
            dLeft.Controls.Add(netAdaptersLabel);
            var dRight = new Panel { Dock = DockStyle.Fill, BackColor = Color.White };
            toggleDirectSwitch = new CrispToggle(scale) { Location = new Point(S(8), S(10)) };
            toggleDirectSwitch.Toggled += delegate { ToggleDirectTunnel(); };
            dRight.Controls.Add(toggleDirectSwitch);
            dRight.Resize += delegate { toggleDirectSwitch.Location = new Point(Math.Max(0, (dRight.ClientSize.Width - toggleDirectSwitch.Width) / 2), Math.Max(0, (dRight.ClientSize.Height - toggleDirectSwitch.Height) / 2)); };
            dGrid.Controls.Add(dLeft, 0, 0);
            dGrid.Controls.Add(dRight, 1, 0);

            var sepLine = new Panel { Dock = DockStyle.Top, Height = 1, BackColor = BorderSubtle, Margin = new Padding(0, S(3), 0, S(3)) };

            var rGrid = CreateTwoColGrid(S(64));
            var rLeft = new TableLayoutPanel { Dock = DockStyle.Fill, ColumnCount = 2, RowCount = 1, BackColor = Color.White };
            rLeft.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 52f));
            rLeft.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 48f));
            rLeft.RowStyles.Add(new RowStyle(SizeType.Percent, 100f));
            var rMeta = new Panel { Dock = DockStyle.Fill, BackColor = Color.White, Padding = new Padding(0, 0, S(10), 0) };
            netRelayLabel = new Label { Dock = DockStyle.Bottom, Height = S(18), Font = UiFont(10.5f), ForeColor = InkMuted, AutoEllipsis = true, Text = "登录邮箱账号后自动启用官方中转（仅盲密文转发）" };
            rMeta.Controls.Add(new Label { Dock = DockStyle.Fill, Font = UiFont(12.2f, true), ForeColor = InkDark, Text = "官方中转（需登录账号 · 端到端加密）", TextAlign = ContentAlignment.MiddleLeft, AutoEllipsis = true });
            rMeta.Controls.Add(netRelayLabel);
            relayUrlInput = new TextBox { Font = UiFont(10.8f, false, "Consolas") };
            rLeft.Controls.Add(rMeta, 0, 0);
            rLeft.Controls.Add(WrapModernInput(relayUrlInput, new Padding(0, S(6), S(12), S(6)), BrandDefaults.RelayHintUrl), 1, 0);
            var rRight = new Panel { Dock = DockStyle.Fill, BackColor = Color.White };
            toggleRelaySwitch = new CrispToggle(scale) { Location = new Point(S(8), S(12)) };
            toggleRelaySwitch.Toggled += delegate { ToggleRelayTunnel(); };
            rRight.Controls.Add(toggleRelaySwitch);
            rRight.Resize += delegate { toggleRelaySwitch.Location = new Point(Math.Max(0, (rRight.ClientSize.Width - toggleRelaySwitch.Width) / 2), Math.Max(0, (rRight.ClientSize.Height - toggleRelaySwitch.Height) / 2)); };
            rGrid.Controls.Add(rLeft, 0, 0);
            rGrid.Controls.Add(rRight, 1, 0);

            tRows.Controls.Add(dGrid, 0, 0);
            tRows.Controls.Add(sepLine, 0, 1);
            tRows.Controls.Add(rGrid, 0, 2);
            togglesCard.Controls.Add(tRows);

            // Row 3: Bottom split (Left = Stacked Modern Server Node Cards, Right = Compact QR & Unified Password)
            var bottomSplit = new TableLayoutPanel { Dock = DockStyle.Fill, ColumnCount = 2, RowCount = 1, BackColor = BgCanvas };
            bottomSplit.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100f));
            bottomSplit.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, S(258)));
            bottomSplit.RowStyles.Add(new RowStyle(SizeType.Percent, 100f));

            var poolWrap = new Panel { Dock = DockStyle.Fill, BackColor = BgCanvas, Padding = new Padding(0, 0, S(8), 0) };
            var poolHead = new Label {
                Dock = DockStyle.Top, Height = S(26), Font = UiFont(13f, true), ForeColor = InkDark,
                Text = "中继与 P2P 服务器节点（可自配 · 卡片直点切换）", TextAlign = ContentAlignment.MiddleLeft
            };
            relayNodesFlow = new FlowLayoutPanel {
                Dock = DockStyle.Fill, FlowDirection = FlowDirection.TopDown, WrapContents = false, AutoScroll = true,
                BackColor = BgCanvas, Padding = new Padding(0, S(4), S(4), S(4))
            };
            relayNodesFlow.SizeChanged += delegate {
                int w = Math.Max(S(260), relayNodesFlow.ClientSize.Width - S(18));
                foreach (Control c in relayNodesFlow.Controls) c.Width = w;
            };
            poolWrap.Controls.Add(relayNodesFlow);
            poolWrap.Controls.Add(poolHead);

            var qrCard = new RoundedPanel(S(14), Color.White, BorderSubtle) {
                Dock = DockStyle.Fill, Margin = new Padding(S(2), 0, 0, S(4)), Padding = new Padding(S(12), S(10), S(12), S(10))
            };
            var qrHead = new Label { Dock = DockStyle.Top, Height = S(22), Font = UiFont(12.5f, true), ForeColor = InkDark, Text = "扫码配对与统一密码" };
            pairPageQrBox = new PictureBox { Dock = DockStyle.Fill, BackColor = Color.White, SizeMode = PictureBoxSizeMode.Zoom };
            pairPageStatus = new Label { Dock = DockStyle.Bottom, Height = S(18), Font = UiFont(10.2f), ForeColor = InkMuted, TextAlign = ContentAlignment.MiddleCenter };

            var pwEditRow = new TableLayoutPanel { Dock = DockStyle.Bottom, Height = S(44), ColumnCount = 2, RowCount = 1, BackColor = Color.White, Padding = new Padding(0, S(4), 0, S(6)) };
            pwEditRow.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100f));
            pwEditRow.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, S(64)));
            pwEditRow.RowStyles.Add(new RowStyle(SizeType.Percent, 100f));
            accessPasswordEdit = new TextBox { Font = UiFont(11f, false, "Consolas") };
            var btnSavePw = new CrispButton(scale, true) { Dock = DockStyle.Fill, Text = "改密码", Margin = new Padding(S(6), 0, 0, 0) };
            btnSavePw.Click += delegate { SaveAccessPasswordFromInput(); };
            pwEditRow.Controls.Add(WrapModernInput(accessPasswordEdit, new Padding(0), "统一连接密码"), 0, 0);
            pwEditRow.Controls.Add(btnSavePw, 1, 0);

            var btnRefreshPairQr = new CrispButton(scale, false) { Dock = DockStyle.Bottom, Height = S(30), Text = "刷新 5 分钟扫码" };
            btnRefreshPairQr.Click += delegate { RefreshLiveInvite(); };

            qrCard.Controls.Add(pairPageQrBox);
            qrCard.Controls.Add(pairPageStatus);
            qrCard.Controls.Add(pwEditRow);
            qrCard.Controls.Add(btnRefreshPairQr);
            qrCard.Controls.Add(qrHead);

            bottomSplit.Controls.Add(poolWrap, 0, 0);
            bottomSplit.Controls.Add(qrCard, 1, 0);

            body.Controls.Add(topActions, 0, 0);
            body.Controls.Add(routeBanner, 0, 1);
            body.Controls.Add(togglesCard, 0, 2);
            body.Controls.Add(bottomSplit, 0, 3);

            page.Controls.Add(body);
            page.Controls.Add(header);
            return page;
        }

        // ==================== TAB 4: 后台存储数据（现代授权手机卡片 + 美化高亮 JSON！） ====================
        private Panel BuildStorageDataPage()
        {
            var page = new Panel { BackColor = BgCanvas };
            var header = BuildCompactHeader("后台存储数据中心", "已授权手机白名单、节点池与总指挥配置快照统一收纳于此，主界面保持清爽无框");

            var split = new TableLayoutPanel { Dock = DockStyle.Fill, ColumnCount = 2, RowCount = 1, BackColor = BgCanvas, Padding = new Padding(0, S(8), 0, 0) };
            split.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 44f));
            split.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 56f));
            split.RowStyles.Add(new RowStyle(SizeType.Percent, 100f));

            var phonesCard = new RoundedPanel(S(14), Color.White, BorderSubtle) {
                Dock = DockStyle.Fill, Margin = new Padding(0, 0, S(6), S(4)), Padding = new Padding(S(14), S(12), S(14), S(12))
            };
            netPairedHeader = new Label { Dock = DockStyle.Top, Height = S(26), Font = UiFont(13.5f, true), ForeColor = InkDark, Text = "已授权手机白名单" };
            pairedPhonesFlow = new FlowLayoutPanel {
                Dock = DockStyle.Fill, FlowDirection = FlowDirection.TopDown, WrapContents = false, AutoScroll = true,
                BackColor = Color.White, Padding = new Padding(0, S(8), 0, S(4))
            };
            pairedPhonesFlow.SizeChanged += delegate {
                int w = Math.Max(S(200), pairedPhonesFlow.ClientSize.Width - S(18));
                foreach (Control c in pairedPhonesFlow.Controls) c.Width = w;
            };
            phonesCard.Controls.Add(pairedPhonesFlow);
            phonesCard.Controls.Add(netPairedHeader);

            var jsonCard = new RoundedPanel(S(14), Color.White, BorderSubtle) {
                Dock = DockStyle.Fill, Margin = new Padding(S(6), 0, 0, S(4)), Padding = new Padding(S(14), S(12), S(14), S(12))
            };
            var jHead = new Panel { Dock = DockStyle.Top, Height = S(30), BackColor = Color.White };
            var btnCopyJson = new CrispButton(scale, false) { Dock = DockStyle.Right, Width = S(104), Text = "复制 JSON" };
            btnCopyJson.Click += delegate {
                if (storageJsonBox != null && storageJsonBox.Text.Length > 0)
                {
                    Clipboard.SetText(storageJsonBox.Text);
                    MessageBox.Show(app, "已复制后台存储快照 JSON（已自动脱敏密钥）。", "已复制");
                }
            };
            jHead.Controls.Add(new Label { Dock = DockStyle.Fill, Font = UiFont(13.5f, true), ForeColor = InkDark, Text = "运行时状态与配置 JSON（脱敏）", TextAlign = ContentAlignment.MiddleLeft });
            jHead.Controls.Add(btnCopyJson);
            storageJsonBox = new TextBox {
                Multiline = true, ReadOnly = true, ScrollBars = ScrollBars.Vertical,
                Font = UiFont(10.8f, false, "Consolas")
            };
            var jPad = new Panel { Dock = DockStyle.Fill, Padding = new Padding(0, S(8), 0, 0), BackColor = Color.White };
            jPad.Controls.Add(WrapModernTextArea(storageJsonBox, darkCode: true));
            jsonCard.Controls.Add(jPad);
            jsonCard.Controls.Add(jHead);

            split.Controls.Add(phonesCard, 0, 0);
            split.Controls.Add(jsonCard, 1, 0);
            page.Controls.Add(split);
            page.Controls.Add(header);
            return page;
        }

        // ==================== TAB 5: 设置与安全 ====================
        private Panel BuildSystemSettingsPage()
        {
            var page = new Panel { BackColor = BgCanvas };
            var header = BuildCompactHeader("系统设置与安全", "开机自启、免手动确认配对开关、更新检查与可选的旧版 OpenSSH 兼容入口");

            var scroll = NewScrollPage();
            scroll.Dock = DockStyle.Fill;
            scroll.Padding = new Padding(0, S(8), 0, 0);

            // Card 1: Maintenance & Pairing Policy
            var sysCard = new RoundedPanel(S(14), Color.White, BorderSubtle) {
                Dock = DockStyle.Top, Height = S(224), Padding = new Padding(S(16), S(14), S(16), S(12))
            };
            var btnGrid = new TableLayoutPanel {
                Dock = DockStyle.Fill, ColumnCount = 3, RowCount = 3, BackColor = Color.White
            };
            btnGrid.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 33.3f));
            btnGrid.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 33.3f));
            btnGrid.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 33.4f));
            btnGrid.RowStyles.Add(new RowStyle(SizeType.Absolute, S(46)));
            btnGrid.RowStyles.Add(new RowStyle(SizeType.Absolute, S(46)));
            btnGrid.RowStyles.Add(new RowStyle(SizeType.Absolute, S(46)));

            btnStartupToggle = new CrispButton(scale, false) { Dock = DockStyle.Fill, Margin = new Padding(0, 0, S(8), S(8)), Text = "开机登录自动启动" };
            btnStartupToggle.Click += delegate { app.OpenToggleLogin(); SyncAll(); };

            btnAutoPairToggle = new CrispButton(scale, false) { Dock = DockStyle.Fill, Margin = new Padding(S(4), 0, S(4), S(8)), Text = "扫码配对：自动通过" };
            btnAutoPairToggle.Click += delegate {
                if (app.TunnelPrefs == null) return;
                app.TunnelPrefs.RequireManualPairApproval = !app.TunnelPrefs.RequireManualPairApproval;
                app.TunnelPrefs.Save();
                SyncAll();
            };

            var btnUpdates = new CrispButton(scale, false) { Dock = DockStyle.Fill, Margin = new Padding(S(8), 0, 0, S(8)), Text = "检查电脑助手更新" };
            btnUpdates.Click += delegate { app.OpenUpdates(); };

            var btnDiag = new CrispButton(scale, false) { Dock = DockStyle.Fill, Margin = new Padding(0, 0, S(8), S(8)), Text = "本地连接诊断" };
            btnDiag.Click += delegate { app.OpenDiagnostics(); };

            var btnPresence = new CrispButton(scale, false) { Dock = DockStyle.Fill, Margin = new Padding(S(4), 0, S(4), S(8)), Text = "自建地址簿配置" };
            btnPresence.Click += delegate { app.OpenPresence(); };

            var btnGuide = new CrispButton(scale, false) { Dock = DockStyle.Fill, Margin = new Padding(S(8), 0, 0, S(8)), Text = "新手使用指南" };
            btnGuide.Click += delegate { app.OpenWelcomeGuide(); };

            var btnUninstall = new CrispButton(scale, false) { Dock = DockStyle.Fill, Margin = new Padding(0, 0, S(8), S(8)), Text = "清理与卸载指引" };
            btnUninstall.Click += delegate { app.OpenUninstallGuide(); };

            var btnDataSnapshot = new CrispButton(scale, false) { Dock = DockStyle.Fill, Margin = new Padding(S(4), 0, S(4), S(8)), Text = "已授权设备与诊断数据" };
            btnDataSnapshot.Click += delegate { OpenStorageSnapshotDialog(); };

            btnGrid.Controls.Add(btnStartupToggle, 0, 0);
            btnGrid.Controls.Add(btnAutoPairToggle, 1, 0);
            btnGrid.Controls.Add(btnUpdates, 2, 0);
            btnGrid.Controls.Add(btnDiag, 0, 1);
            btnGrid.Controls.Add(btnPresence, 1, 1);
            btnGrid.Controls.Add(btnGuide, 2, 1);
            btnGrid.Controls.Add(btnUninstall, 0, 2);
            btnGrid.Controls.Add(btnDataSnapshot, 1, 2);

            var sysTip = new Label {
                Dock = DockStyle.Bottom, Height = S(30), Font = UiFont(11.2f), ForeColor = InkMuted,
                Text = "提示：点击右上角最小化自动收纳至系统托盘继续保持后台在线；彻底退出请右键托盘图标选择「退出」。"
            };
            var sysTtl = new Label { Dock = DockStyle.Top, Height = S(28), Font = UiFont(14f, true), ForeColor = InkDark, Text = "常规设置与安全策略" };
            sysCard.Controls.Add(btnGrid);
            sysCard.Controls.Add(sysTip);
            sysCard.Controls.Add(sysTtl);

            // Card 2: Collapsible Legacy OpenSSH Compatibility (collapsed by default!)
            var spacer = new Panel { Dock = DockStyle.Top, Height = S(12), BackColor = BgCanvas };
            var sshCard = new RoundedPanel(S(14), Color.White, BorderSubtle) {
                Dock = DockStyle.Top, Height = S(58), Padding = new Padding(S(16), S(10), S(16), S(10))
            };
            var sshHead = CreateTwoColGrid(S(120));
            sshHead.Dock = DockStyle.Top;
            sshHead.Height = S(34);
            sshHead.Controls.Add(new Label {
                Dock = DockStyle.Fill, Font = UiFont(13f, true), ForeColor = InkMuted, TextAlign = ContentAlignment.MiddleLeft,
                Text = "高级 · 传统 OpenSSH 兼容模式（日常免配置连接不需要）"
            }, 0, 0);
            btnToggleLegacySsh = new CrispButton(scale, false) { Dock = DockStyle.Fill, Text = "展开 ▾" };
            btnToggleLegacySsh.Click += delegate {
                bool show = !legacySshBody.Visible;
                legacySshBody.Visible = show;
                sshCard.Height = show ? S(142) : S(58);
                btnToggleLegacySsh.Text = show ? "收起 ▴" : "展开 ▾";
            };
            sshHead.Controls.Add(btnToggleLegacySsh, 1, 0);

            legacySshBody = new Panel { Dock = DockStyle.Fill, Visible = false, BackColor = Color.White, Padding = new Padding(0, S(8), 0, 0) };
            var sshBtns = new FlowLayoutPanel { Dock = DockStyle.Bottom, Height = S(38), FlowDirection = FlowDirection.LeftToRight, BackColor = Color.White };
            var btnSshCheck = new CrispButton(scale, false) { Size = new Size(S(168), S(34)), Text = "OpenSSH 连接检查", Margin = new Padding(0, 0, S(8), 0) };
            btnSshCheck.Click += delegate { app.OpenLegacyCheckConnection(); };
            var btnSshAdv = new CrispButton(scale, false) { Size = new Size(S(168), S(34)), Text = "OpenSSH 高级设置" };
            btnSshAdv.Click += delegate { app.ShowAdvanced(true); };
            sshBtns.Controls.AddRange(new Control[] { btnSshCheck, btnSshAdv });
            legacySshBody.Controls.Add(sshBtns);
            legacySshBody.Controls.Add(new Label {
                Dock = DockStyle.Top, Height = S(26), Font = UiFont(11.2f), ForeColor = InkMuted,
                Text = "胖嘟默认走内置免配置端到端加密通道，完全不需要安装或开启 Windows OpenSSH Server。"
            });

            sshCard.Controls.Add(legacySshBody);
            sshCard.Controls.Add(sshHead);

            scroll.Controls.Add(sshCard);
            scroll.Controls.Add(spacer);
            scroll.Controls.Add(sysCard);

            page.Controls.Add(scroll);
            page.Controls.Add(header);
            return page;
        }

        // ==================== ACTIONS & LOGIC ====================

        private void ScanLanPeersAsync()
        {
            if (lanScanning || app.TunnelIdentity == null) return;
            lanScanning = true;
            string myFp = app.TunnelIdentity.Fingerprint;
            if (btnPeerScan != null) btnPeerScan.Text = "扫描中…";
            Task.Run(() => {
                try { return LanPeerScanner.ScanOnce(myFp, 750); }
                catch { return new List<DiscoveredLanPeer>(); }
            }).ContinueWith(t => {
                lanScanning = false;
                if (IsDisposed || !IsHandleCreated) return;
                try
                {
                    BeginInvoke((Action)delegate {
                        discoveredLanPeers = t.Result ?? new List<DiscoveredLanPeer>();
                        if (btnPeerScan != null) btnPeerScan.Text = "重新扫描";
                        if (lanPeersList != null)
                        {
                            lanPeersList.BeginUpdate();
                            lanPeersList.Items.Clear();
                            foreach (var p in discoveredLanPeers)
                                lanPeersList.Items.Add(p.Name + "  (" + p.Host + ":" + p.Port + ")  · 设备码 " + p.DeviceCode + (p.RelayOnline ? " · 跨网在线" : ""));
                            lanPeersList.EndUpdate();
                            if (lanPeersEmptyLabel != null) lanPeersEmptyLabel.Visible = discoveredLanPeers.Count == 0;
                        }
                    });
                }
                catch { }
            });
        }

        private void FillFromSelectedLanPeer()
        {
            if (lanPeersList == null || discoveredLanPeers.Count == 0) return;
            int idx = lanPeersList.SelectedIndex;
            if (idx < 0 || idx >= discoveredLanPeers.Count) return;
            var peer = discoveredLanPeers[idx];
            peerTargetInput.Text = peer.Host + ":" + peer.Port;
            var saved = app.TunnelPrefs != null
                ? app.TunnelPrefs.RemotePeers.FirstOrDefault(p => p.DeviceCode == peer.DeviceCode || p.Host == peer.Host)
                : null;
            if (saved != null && !String.IsNullOrEmpty(saved.AccessPassword))
                peerPasswordInput.Text = saved.AccessPassword;
            peerConnectStatus.ForeColor = BrandPurple;
            peerConnectStatus.Text = "已选中局域网电脑 " + peer.Name + "（" + peer.Host + "），输入对方连接密码即可秒开全屏远程桌面。";
        }

        private void FillFromSelectedSavedPeer(bool connectImmediately)
        {
            if (app.TunnelPrefs == null || savedPeersList == null) return;
            int idx = savedPeersList.SelectedIndex;
            if (idx < 0 || idx >= app.TunnelPrefs.RemotePeers.Count) return;
            var p = app.TunnelPrefs.RemotePeers[idx];
            peerTargetInput.Text = !String.IsNullOrEmpty(p.DeviceCode) ? p.DeviceCode : p.Host;
            peerPasswordInput.Text = p.AccessPassword ?? "";
            if (connectImmediately) ConnectToRemotePc(false);
        }

        private void RemoveSelectedSavedPeer()
        {
            if (app.TunnelPrefs == null || savedPeersList == null) return;
            int idx = savedPeersList.SelectedIndex;
            if (idx < 0 || idx >= app.TunnelPrefs.RemotePeers.Count) return;
            app.TunnelPrefs.RemotePeers.RemoveAt(idx);
            app.TunnelPrefs.Save();
            SyncAll();
        }

        private void OpenPhoneRemoteDialog()
        {
            string savedTarget = "";
            string savedPw = "";
            string cachePath = Path.Combine(
                Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
                "Pangdu", "link", "last-phone-remote.txt");
            try
            {
                if (File.Exists(cachePath))
                {
                    string[] lines = File.ReadAllLines(cachePath, Encoding.UTF8);
                    if (lines.Length >= 1) savedTarget = (lines[0] ?? "").Trim();
                    if (lines.Length >= 2) savedPw = (lines[1] ?? "").Trim();
                }
            }
            catch { }

            using (var dlg = new Form {
                Text = "电脑控手机（PC→手机 · 免 Root）",
                Size = new Size(S(480), S(310)),
                StartPosition = FormStartPosition.CenterParent,
                FormBorderStyle = FormBorderStyle.FixedDialog,
                MaximizeBox = false,
                MinimizeBox = false,
                BackColor = BgCanvas,
                Font = UiFont(11.5f)
            })
            {
                PairingWindow.ApplyCrispTitleBar(dlg);
                var card = new RoundedPanel(S(14), Color.White, BorderSubtle) {
                    Dock = DockStyle.Fill,
                    Padding = new Padding(S(18), S(16), S(18), S(16))
                };
                var outer = new Panel { Dock = DockStyle.Fill, Padding = new Padding(S(14)), BackColor = BgCanvas };
                outer.Controls.Add(card);
                dlg.Controls.Add(outer);

                var tip = new Label {
                    Dock = DockStyle.Top, Height = S(42), Font = UiFont(10.8f), ForeColor = InkMuted,
                    Text = "在手机胖嘟「设备 → 电脑控手机」点击开启后，输入手机显示的 9 位设备码（或局域网 IP）与密码，即可实时投屏并用鼠标键盘操控手机。"
                };
                var lblCode = new Label { Dock = DockStyle.Top, Height = S(24), Font = UiFont(11.2f, true), ForeColor = InkDark, Text = "手机设备码 或 局域网 IP：" };
                var tbCode = new TextBox { Font = UiFont(11.5f, false, "Consolas"), Text = savedTarget };
                var codeWrap = WrapModernInput(tbCode, new Padding(0, S(2), 0, S(10)), "如 738 492 105 或 192.168.1.88");
                codeWrap.Dock = DockStyle.Top;
                codeWrap.Height = S(42);

                var lblPw = new Label { Dock = DockStyle.Top, Height = S(24), Font = UiFont(11.2f, true), ForeColor = InkDark, Text = "手机控制密码：" };
                var tbPw = new TextBox { Font = UiFont(11.5f, false, "Consolas"), Text = savedPw };
                var pwWrap = WrapModernInput(tbPw, new Padding(0, S(2), 0, S(10)), "输入手机端显示的 6 位密码");
                pwWrap.Dock = DockStyle.Top;
                pwWrap.Height = S(42);

                var footer = new FlowLayoutPanel {
                    Dock = DockStyle.Bottom, Height = S(38), FlowDirection = FlowDirection.RightToLeft,
                    WrapContents = false, BackColor = Color.White
                };
                var btnGo = new CrispButton(scale, true) { Size = new Size(S(136), S(34)), Text = "立即控制手机", Margin = new Padding(S(8), 0, 0, 0) };
                var btnCancel = new CrispButton(scale, false) { Size = new Size(S(84), S(34)), Text = "取消" };
                btnCancel.Click += delegate { dlg.DialogResult = DialogResult.Cancel; dlg.Close(); };

                Action doConnect = () => {
                    string t = (tbCode.Text ?? "").Trim();
                    string p = (tbPw.Text ?? "").Trim();
                    if (t.Length == 0 || p.Length < 4)
                    {
                        MessageBox.Show(dlg, "请输入手机 9 位设备码（或局域网 IP）及至少 4 位密码。", "电脑控手机");
                        return;
                    }
                    try
                    {
                        Directory.CreateDirectory(Path.GetDirectoryName(cachePath));
                        File.WriteAllLines(cachePath, new[] { t, p }, Encoding.UTF8);
                    }
                    catch { }
                    dlg.DialogResult = DialogResult.OK;
                    dlg.Close();
                    var viewer = new PhoneRemoteWindow(t, p);
                    viewer.Show(this);
                };
                btnGo.Click += delegate { doConnect(); };
                tbPw.KeyDown += (s, e) => { if (e.KeyCode == Keys.Enter) { e.SuppressKeyPress = true; doConnect(); } };

                footer.Controls.Add(btnGo);
                footer.Controls.Add(btnCancel);

                card.Controls.Add(footer);
                card.Controls.Add(pwWrap);
                card.Controls.Add(lblPw);
                card.Controls.Add(codeWrap);
                card.Controls.Add(lblCode);
                card.Controls.Add(tip);
                dlg.ShowDialog(this);
            }
        }

        private void ConnectToRemotePc(bool quickCommandOnly)
        {
            string target = peerTargetInput.Text.Trim();
            string pw = peerPasswordInput.Text.Trim();
            if (target.Length == 0) { peerConnectStatus.ForeColor = DangerRed; peerConnectStatus.Text = "请输入对方 9 位设备码或局域网 IP"; return; }

            string digits = new string(target.Where(Char.IsDigit).ToArray());
            var lanMatch = discoveredLanPeers.FirstOrDefault(p => p.DeviceCode == digits || p.NativeP2pId == digits || p.Host == target || (p.Host + ":" + p.Port) == target);
            var savedMatch = app.TunnelPrefs != null
                ? app.TunnelPrefs.RemotePeers.FirstOrDefault(p => p.DeviceCode == digits || p.NativeP2pId == digits || p.Host == target || (p.Host + ":" + p.Port) == target)
                : null;

            if (pw.Length < 4 && savedMatch != null && !String.IsNullOrEmpty(savedMatch.AccessPassword))
            {
                pw = savedMatch.AccessPassword.Trim();
                peerPasswordInput.Text = pw;
            }
            if (pw.Length < 4)
            {
                peerConnectStatus.ForeColor = DangerRed;
                peerConnectStatus.Text = "请输入对方电脑的 4 位以上连接密码";
                return;
            }

            string relayUrl = app.TunnelPrefs != null && app.TunnelPrefs.RelayUrl.Length > 0
                ? app.TunnelPrefs.RelayUrl : TunnelPreferences.DefaultRelayHint;
            string lanHintHost = lanMatch != null ? lanMatch.Host : (savedMatch != null ? savedMatch.Host : "");
            int lanHintPort = lanMatch != null ? lanMatch.Port : (savedMatch != null ? savedMatch.Port : TunnelPreferences.DefaultDirectPort);
            string displayTitle = lanMatch != null && !String.IsNullOrEmpty(lanMatch.Name) ? lanMatch.Name
                : (savedMatch != null && !String.IsNullOrEmpty(savedMatch.Name) ? savedMatch.Name : "");

            // Native PangduStream v1 60FPS Graphical PC-to-PC Remote Desktop Viewer (Windows -> Windows / macOS)
            if (!quickCommandOnly)
            {
                var pool = app.TunnelPrefs != null ? app.TunnelPrefs.RelayPool : null;
                var primaryNode = pool != null ? pool.ActivePrimary() : null;
                string streamTarget = target;
                if (!PangduStreamHostBridge.LooksLikeDirectAddress(target))
                {
                    if (lanMatch != null && !String.IsNullOrEmpty(lanMatch.NativeP2pId)) streamTarget = lanMatch.NativeP2pId;
                    else if (savedMatch != null && !String.IsNullOrEmpty(savedMatch.NativeP2pId)) streamTarget = savedMatch.NativeP2pId;
                    else if (digits.Length >= 6) streamTarget = digits;
                }

                btnPeerConnect.Enabled = false;
                btnPeerQuickCmd.Enabled = false;
                peerConnectStatus.ForeColor = Amber;
                peerConnectStatus.Text = "正在端到端加密连接对方 60FPS 远程桌面：" + target + "…";

                Task.Run(() => PangduStreamHostBridge.LaunchPcViewer(streamTarget, pw, lanHintHost, primaryNode, pool, displayTitle)).ContinueWith(t => {
                    if (IsDisposed || !IsHandleCreated) return;
                    BeginInvoke((Action)delegate {
                        btnPeerConnect.Enabled = true;
                        btnPeerQuickCmd.Enabled = true;
                        if (t.IsFaulted)
                        {
                            var ex = t.Exception != null ? t.Exception.GetBaseException() : null;
                            peerConnectStatus.ForeColor = DangerRed;
                            peerConnectStatus.Text = "连接失败：" + (ex != null ? ex.Message : "未知错误");
                            return;
                        }
                        var res = t.Result;
                        if (!res.Ok)
                        {
                            peerConnectStatus.ForeColor = DangerRed;
                            peerConnectStatus.Text = "连接失败：" + res.Error;
                            return;
                        }
                        string routeZh = PangduStreamHostBridge.RouteDisplayNameZh(res.Route);
                        peerConnectStatus.ForeColor = Emerald;
                        peerConnectStatus.Text = "● 已打开 60FPS 远程桌面窗口 → " + res.HostName + "（" + routeZh + "）";
                        if (app.TunnelPrefs != null)
                        {
                            string savedHost = lanHintHost;
                            if (String.IsNullOrEmpty(savedHost) && PangduStreamHostBridge.LooksLikeDirectAddress(target))
                            {
                                int colon = target.LastIndexOf(':');
                                savedHost = (colon > 0 && target.IndexOf(':') == colon) ? target.Substring(0, colon) : target;
                            }
                            string savedCode = !PangduStreamHostBridge.LooksLikeDirectAddress(streamTarget) ? digits
                                : (lanMatch != null ? lanMatch.DeviceCode : (savedMatch != null ? savedMatch.DeviceCode : ""));
                            app.TunnelPrefs.UpsertPeer(new SavedRemotePeer {
                                Name = !String.IsNullOrEmpty(res.HostName) ? res.HostName : (displayTitle.Length > 0 ? displayTitle : target),
                                DeviceCode = savedCode,
                                NativeP2pId = savedCode,
                                Host = savedHost,
                                Port = lanHintPort > 0 ? lanHintPort : TunnelPreferences.DefaultDirectPort,
                                Fingerprint = savedMatch != null ? savedMatch.Fingerprint : "",
                                Relay = relayUrl,
                                AccessPassword = pw
                            });
                            app.TunnelPrefs.Save();
                            SyncAll();
                        }
                    });
                });
                return;
            }

            btnPeerConnect.Enabled = false;
            btnPeerQuickCmd.Enabled = false;
            peerConnectStatus.ForeColor = Amber;
            peerConnectStatus.Text = "正在加密握手并打开远程命令通道：" + target + "…";

            Task.Run(() => PeerConnector.Connect(target, pw, relayUrl, lanHintHost, lanHintPort)).ContinueWith(t => {
                if (IsDisposed || !IsHandleCreated) return;
                BeginInvoke((Action)delegate {
                    btnPeerConnect.Enabled = true;
                    btnPeerQuickCmd.Enabled = true;
                    if (t.IsFaulted)
                    {
                        var ex = t.Exception != null ? t.Exception.GetBaseException() : null;
                        peerConnectStatus.ForeColor = DangerRed;
                        peerConnectStatus.Text = "连接失败：" + (ex != null ? ex.Message : "未知错误");
                        return;
                    }
                    var conn = t.Result;
                    peerConnectStatus.ForeColor = Emerald;
                    peerConnectStatus.Text = "● 已连上 " + conn.HostName + "（" + conn.Route + "）";
                    if (app.TunnelPrefs != null)
                    {
                        app.TunnelPrefs.UpsertPeer(new SavedRemotePeer {
                            Name = conn.HostName,
                            DeviceCode = conn.DeviceCode,
                            NativeP2pId = conn.NativeP2pId,
                            Host = conn.HostAddress.Length > 0 ? conn.HostAddress : lanHintHost,
                            Port = conn.Port > 0 ? conn.Port : TunnelPreferences.DefaultDirectPort,
                            Fingerprint = conn.Fingerprint,
                            Relay = relayUrl,
                            AccessPassword = pw
                        });
                        app.TunnelPrefs.Save();
                        SyncAll();
                    }
                    using (conn)
                        RunQuickPeerCommandModal(conn);
                });
            });
        }

        private void RunQuickPeerCommandModal(PeerConnection conn)
        {
            using (var dlg = new Form {
                Text = "远程命令 · " + conn.HostName + " (" + conn.Route + ")",
                Size = new Size(S(640), S(420)),
                StartPosition = FormStartPosition.CenterParent,
                BackColor = BgCanvas
            })
            {
                PairingWindow.ApplyCrispTitleBar(dlg);
                var input = new TextBox { Dock = DockStyle.Top, Font = UiFont(11.5f, false, "Consolas"), Text = "hostname; Get-Location" };
                var runBtn = new CrispButton(scale, true) { Dock = DockStyle.Top, Height = S(34), Text = "在对方电脑执行 PowerShell" };
                var output = new TextBox {
                    Dock = DockStyle.Fill, Multiline = true, ReadOnly = true, ScrollBars = ScrollBars.Vertical,
                    BackColor = TermBg, ForeColor = TermFg, Font = UiFont(11.5f, false, "Consolas")
                };
                runBtn.Click += delegate {
                    string cmd = input.Text.Trim();
                    if (cmd.Length == 0) return;
                    runBtn.Enabled = false;
                    output.Text = "执行中…";
                    Task.Run(() => {
                        using (var s = conn.Session.OpenClientStream(conn.NextStreamId(), "exec"))
                        {
                            byte[] req = Frames.Utf8.GetBytes(Frames.Json(new { command = cmd, shell = "powershell", timeoutSec = 30 }) + "\n");
                            s.Write(req, 0, req.Length);
                            var m = Frames.Parse(PhoneProof.Read(s, 131072));
                            return (m.Text("stdout") + "\r\n" + m.Text("stderr")).Trim() + "\r\n\r\n[exitCode=" + m.Number("exitCode") + "]";
                        }
                    }).ContinueWith(rt => {
                        if (dlg.IsDisposed) return;
                        dlg.BeginInvoke((Action)delegate {
                            output.Text = rt.IsFaulted ? "失败：" + rt.Exception.GetBaseException().Message : rt.Result;
                            runBtn.Enabled = true;
                        });
                    });
                };
                dlg.Controls.Add(output);
                dlg.Controls.Add(runBtn);
                dlg.Controls.Add(input);
                dlg.ShowDialog(app);
            }
        }

        private void OpenStorageSnapshotDialog()
        {
            using (var dlg = new Form {
                Text = "已授权设备白名单与运行快照（脱敏）",
                Size = new Size(S(820), S(520)),
                StartPosition = FormStartPosition.CenterParent,
                BackColor = BgCanvas
            })
            {
                PairingWindow.ApplyCrispTitleBar(dlg);
                var storageView = BuildStorageDataPage();
                storageView.Dock = DockStyle.Fill;
                storageView.Padding = new Padding(S(12));
                dlg.Controls.Add(storageView);
                lastPairedPhonesSig = "";
                if (app.TunnelPrefs != null && storageJsonBox != null)
                {
                    string fp = app.ActiveHostFingerprint();
                    string code = PairingWindow.DeviceDigits(fp);
                    string nativeId = NativeRemoteBridge.GetNativeId();
                    var store = PhoneTrust.Current();
                    var pairedIds = store.Devices().Where(id => store.Has(id, fp)).OrderBy(x => x).ToArray();
                    SyncPairedPhoneCards(pairedIds);
                    storageJsonBox.Text = PrettyFormatJson(Frames.Json(new {
                        host = Environment.MachineName,
                        nativeEngine = "native-60fps-p2p",
                        nativeP2pId = nativeId,
                        deviceCode = code,
                        pairedPhones = pairedIds,
                        commander = app.TunnelPrefs.Commander.ToDto(),
                        relayPool = app.TunnelPrefs.RelayPool.ToDto(),
                        workspaces = app.TunnelPrefs.EffectiveWorkspaces().ToArray()
                    }));
                }
                dlg.ShowDialog(app);
            }
        }

        private void CheckFirewallStatusAsync()
        {
            firewallChecked = true;
            Task.Run(() => NativeRemoteBridge.HasInboundFirewallRules()).ContinueWith(t => {
                if (IsDisposed || !IsHandleCreated) return;
                bool ok = !t.IsFaulted && t.Result;
                try
                {
                    BeginInvoke((Action)delegate {
                        if (btnAllowFirewall != null)
                        {
                            btnAllowFirewall.Text = ok ? "✓ 端口已放行" : "放行直连端口";
                            btnAllowFirewall.AccentForeColor = ok ? Emerald : BrandPurple;
                        }
                        if (firewallBanner != null) firewallBanner.Visible = !ok;
                    });
                }
                catch { }
            });
        }

        private void AllowFirewallPortsAsync()
        {
            if (btnAllowFirewall != null) { btnAllowFirewall.Enabled = false; btnAllowFirewall.Text = "正在授权…"; }
            if (btnBannerAllowFw != null) { btnBannerAllowFw.Enabled = false; btnBannerAllowFw.Text = "正在授权…"; }
            Task.Run(() => {
                string msg;
                bool ok = NativeRemoteBridge.RequestAllowFirewallPorts(out msg);
                return Tuple.Create(ok, msg);
            }).ContinueWith(t => {
                if (IsDisposed || !IsHandleCreated) return;
                try
                {
                    BeginInvoke((Action)delegate {
                        bool ok = !t.IsFaulted && t.Result.Item1;
                        string msg = t.IsFaulted ? "放行失败" : t.Result.Item2;
                        if (btnAllowFirewall != null)
                        {
                            btnAllowFirewall.Enabled = true;
                            btnAllowFirewall.Text = ok ? "✓ 端口已放行" : "放行直连端口";
                            btnAllowFirewall.AccentForeColor = ok ? Emerald : BrandPurple;
                        }
                        if (btnBannerAllowFw != null)
                        {
                            btnBannerAllowFw.Enabled = true;
                            btnBannerAllowFw.Text = ok ? "✓ 已放行" : "一键放行直连";
                        }
                        if (firewallBanner != null) firewallBanner.Visible = !ok;
                        if (relayPoolHintLabel != null)
                        {
                            relayPoolHintLabel.ForeColor = ok ? Emerald : Amber;
                            relayPoolHintLabel.Text = msg;
                        }
                    });
                }
                catch { }
            });
        }

        private void SyncUnifiedPasswordAsync(string newPw)
        {
            var node = app.TunnelPrefs != null && app.TunnelPrefs.RelayPool != null ? app.TunnelPrefs.RelayPool.ActivePrimary() : null;
            string code = app.TunnelIdentity != null ? PairingWindow.DeviceDigits(app.TunnelIdentity.Fingerprint) : "";
            Task.Run(() => {
                if (PangduStreamHostBridge.IsInstalled)
                    PangduStreamHostBridge.EnsureRunning(code, newPw, node, restartIfChanged: true);
                NativeRemoteBridge.SyncUnifiedPassword(newPw, restartHostIfChanged: true, preferredNode: node);
            });
        }

        private string CurrentWorkspaceDir()
        {
            if (!String.IsNullOrWhiteSpace(activeWorkspacePath) && Directory.Exists(activeWorkspacePath))
                return activeWorkspacePath;
            if (app.TunnelPrefs != null)
            {
                var ws = app.TunnelPrefs.EffectiveWorkspaces();
                if (ws.Count > 0) return ws[0];
            }
            return Environment.GetFolderPath(Environment.SpecialFolder.UserProfile);
        }

        private void ShowWorkspaceQuickMenu()
        {
            if (app.TunnelPrefs == null) return;
            var menu = new ContextMenuStrip { ShowImageMargin = false, BackColor = Color.White, Font = UiFont(11f) };
            string cur = CurrentWorkspaceDir();
            foreach (var w in app.TunnelPrefs.EffectiveWorkspaces())
            {
                string path = w;
                bool active = String.Equals(path, cur, StringComparison.OrdinalIgnoreCase);
                menu.Items.Add((active ? "✓ " : "   ") + path, null, delegate { activeWorkspacePath = path; SyncAll(); });
            }
            menu.Items.Add(new ToolStripSeparator());
            menu.Items.Add("＋ 添加项目目录…", null, delegate { AddProjectWorkspace(); });
            menu.Items.Add("管理本机 AI 工具与目录…", null, delegate { OpenToolsAndWorkspacesDrawer(); });
            menu.Show(Cursor.Position);
        }

        private void OpenToolsAndWorkspacesDrawer()
        {
            if (app.TunnelPrefs == null || app.AiControl == null) return;
            using (var dlg = new Form {
                Text = "本机 AI 工具与项目目录管理",
                Size = new Size(S(740), S(460)),
                MinimumSize = new Size(S(600), S(380)),
                StartPosition = FormStartPosition.CenterParent,
                BackColor = BgCanvas
            })
            {
                PairingWindow.ApplyCrispTitleBar(dlg);
                var split = new TableLayoutPanel { Dock = DockStyle.Fill, ColumnCount = 2, RowCount = 1, BackColor = BgCanvas, Padding = new Padding(S(14)) };
                split.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 50f));
                split.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 50f));
                split.RowStyles.Add(new RowStyle(SizeType.Percent, 100f));

                var agCard = new RoundedPanel(S(12), Color.White, BorderSubtle) { Dock = DockStyle.Fill, Margin = new Padding(0, 0, S(6), 0), Padding = new Padding(S(12), S(10), S(12), S(10)) };
                var agHead = new Panel { Dock = DockStyle.Top, Height = S(32), BackColor = Color.White };
                var btnAddAg = new CrispButton(scale, false) { Dock = DockStyle.Right, Width = S(98), Text = "＋ 自定义 CLI" };
                agHead.Controls.Add(new Label { Dock = DockStyle.Fill, Font = UiFont(12.5f, true), ForeColor = InkDark, Text = "本机 AI 工具（双击启动）", TextAlign = ContentAlignment.MiddleLeft });
                agHead.Controls.Add(btnAddAg);
                var agList = new ListBox { Font = UiFont(11f, false, "Consolas") };
                var discovered = new List<AgentProgram.DiscoveredAgent>();
                Action refreshAgents = delegate {
                    discovered = AgentProgram.DiscoverAllAgents(Environment.GetEnvironmentVariable("PATH"), app.TunnelPrefs.CustomAgents.ToArray())
                        .OrderByDescending(x => x.Installed).ThenBy(x => x.Kind != "agent").ToList();
                    agList.BeginUpdate();
                    agList.Items.Clear();
                    foreach (var a in discovered)
                        agList.Items.Add((a.Installed ? "✓ " : "○ ") + a.Name + (a.Installed ? ("  (" + Path.GetFileName(a.Path) + ")") : "  (未安装)"));
                    agList.EndUpdate();
                };
                refreshAgents();
                btnAddAg.Click += delegate { AddCustomAgentFile(); refreshAgents(); };
                agList.DoubleClick += delegate {
                    int idx = agList.SelectedIndex;
                    if (idx >= 0 && idx < discovered.Count && discovered[idx].Installed)
                    {
                        dlg.Close();
                        StartLocalLiveSession(discovered[idx].Id, CurrentWorkspaceDir());
                    }
                };
                Label unusedAg;
                var agPad = new Panel { Dock = DockStyle.Fill, Padding = new Padding(0, S(8), 0, 0), BackColor = Color.White };
                agPad.Controls.Add(WrapModernList(agList, "", out unusedAg, 34));
                agCard.Controls.Add(agPad);
                agCard.Controls.Add(agHead);

                var wsCard = new RoundedPanel(S(12), Color.White, BorderSubtle) { Dock = DockStyle.Fill, Margin = new Padding(S(6), 0, 0, 0), Padding = new Padding(S(12), S(10), S(12), S(10)) };
                var wsHead = new Panel { Dock = DockStyle.Top, Height = S(32), BackColor = Color.White };
                var wsBtns = new FlowLayoutPanel { Dock = DockStyle.Right, Width = S(160), FlowDirection = FlowDirection.RightToLeft, WrapContents = false, BackColor = Color.White };
                var btnRemWs = new CrispButton(scale, false) { Size = new Size(S(58), S(28)), Text = "移除", Enabled = false, Margin = new Padding(S(6), 0, 0, 0) };
                btnRemWs.AccentForeColor = DangerRed;
                var btnAddWs = new CrispButton(scale, true) { Size = new Size(S(88), S(28)), Text = "＋ 添加目录" };
                wsBtns.Controls.Add(btnRemWs);
                wsBtns.Controls.Add(btnAddWs);
                wsHead.Controls.Add(new Label { Dock = DockStyle.Fill, Font = UiFont(12.5f, true), ForeColor = InkDark, Text = "项目目录（双击设为当前）", TextAlign = ContentAlignment.MiddleLeft });
                wsHead.Controls.Add(wsBtns);
                var wsList = new ListBox { Font = UiFont(11f, false, "Consolas") };
                Action refreshWs = delegate {
                    wsList.BeginUpdate();
                    wsList.Items.Clear();
                    foreach (var w in app.TunnelPrefs.EffectiveWorkspaces()) wsList.Items.Add(w);
                    wsList.EndUpdate();
                    btnRemWs.Enabled = false;
                };
                refreshWs();
                wsList.SelectedIndexChanged += delegate { btnRemWs.Enabled = wsList.SelectedIndex >= 0; };
                wsList.DoubleClick += delegate {
                    string sel = wsList.SelectedItem as string;
                    if (!String.IsNullOrEmpty(sel)) { activeWorkspacePath = sel; SyncAll(); dlg.Close(); }
                };
                btnAddWs.Click += delegate { AddProjectWorkspace(); refreshWs(); };
                btnRemWs.Click += delegate {
                    string sel = wsList.SelectedItem as string;
                    if (!String.IsNullOrEmpty(sel) && app.TunnelPrefs.RemoveWorkspace(sel))
                    {
                        app.AiControl.NotifyExternalChange();
                        refreshWs();
                        SyncAll();
                    }
                };
                Label unusedWs;
                var wsPad = new Panel { Dock = DockStyle.Fill, Padding = new Padding(0, S(8), 0, 0), BackColor = Color.White };
                wsPad.Controls.Add(WrapModernList(wsList, "", out unusedWs, 34));
                wsCard.Controls.Add(wsPad);
                wsCard.Controls.Add(wsHead);

                split.Controls.Add(agCard, 0, 0);
                split.Controls.Add(wsCard, 1, 0);
                dlg.Controls.Add(split);
                dlg.ShowDialog(app);
            }
        }

        private void DispatchCommanderText(string text)
        {
            if (app.AiControl == null || String.IsNullOrWhiteSpace(text)) return;
            string cwd = CurrentWorkspaceDir();
            try
            {
                app.AiControl.Commander.Dispatch(text, cwd, "desktop");
                var latest = app.AiControl.LiveAgents.Snapshot().FirstOrDefault();
                if (latest != null) selectedLiveSessionId = latest.Id;
                lastTabsSignature = "";
                lastCommanderSignature = "";
                lastTermRenderSignature = "";
                SyncAll();
            }
            catch (Exception ex)
            {
                MessageBox.Show(app, "总指挥派发失败：" + ex.Message, "AI 总指挥");
            }
        }

        private void OpenCommanderConfigDialog()
        {
            if (app.AiControl == null || app.TunnelPrefs == null) return;
            var cfg = app.TunnelPrefs.Commander;
            using (var dlg = new Form {
                Text = "选定总指挥 · API / 本机账号接入与原生历史",
                Size = new Size(S(500), S(420)),
                FormBorderStyle = FormBorderStyle.FixedDialog,
                MinimizeBox = false, MaximizeBox = false,
                StartPosition = FormStartPosition.CenterParent,
                BackColor = Color.White
            })
            {
                PairingWindow.ApplyCrispTitleBar(dlg);
                var stack = new TableLayoutPanel { Dock = DockStyle.Fill, ColumnCount = 1, RowCount = 9, Padding = new Padding(S(16)) };
                stack.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100f));

                var rbRow = new FlowLayoutPanel { Dock = DockStyle.Fill, Height = S(30), FlowDirection = FlowDirection.LeftToRight };
                var rbApi = new RadioButton { Text = "云端 API 模型（自动同步手机）", AutoSize = true, Checked = cfg.Mode != "local_cli", Margin = new Padding(0, 0, S(14), 0) };
                var rbCli = new RadioButton { Text = "本机已登录 CLI 账号（免额外 API 费）", AutoSize = true, Checked = cfg.Mode == "local_cli" };
                rbRow.Controls.AddRange(new Control[] { rbApi, rbCli });

                var modelBox = new ComboBox { Dock = DockStyle.Fill, DropDownStyle = ComboBoxStyle.DropDown };
                modelBox.Items.AddRange(new object[] { "GPT-6.3 Astra", "Claude Opus 4.5", "Gemini 3 Pro", "Codex Auto Review", "DeepSeek R2" });
                modelBox.Text = cfg.ApiModel;

                var urlBox = new TextBox { Dock = DockStyle.Fill, Text = cfg.ApiBaseUrl, Font = UiFont(10.5f, false, "Consolas") };
                var keyBox = new TextBox { Dock = DockStyle.Fill, Text = cfg.ApiKey, UseSystemPasswordChar = true, Font = UiFont(10.5f, false, "Consolas") };

                var cliBox = new ComboBox { Dock = DockStyle.Fill, DropDownStyle = ComboBoxStyle.DropDownList };
                cliBox.Items.AddRange(new object[] { "claude", "codex", "antigravity", "gemini" });
                cliBox.SelectedItem = cliBox.Items.Contains(cfg.LocalCliTool) ? cfg.LocalCliTool : "claude";

                var chkFb = new CheckBox { Text = "子终端完成 / 报错 / 等待 y/n 时自动回报总指挥并推手机", AutoSize = true, Checked = cfg.AutoFeedback };
                var chkHist = new CheckBox { Text = "对话计入桌面端 Claude Code / Codex 原生历史（支持 --resume 续聊）", AutoSize = true, Checked = cfg.SyncNativeCliHistory };

                var saveBtn = new CrispButton(scale, true) { Dock = DockStyle.Right, Width = S(156), Height = S(34), Text = "保存并同步手机" };
                saveBtn.Click += delegate {
                    app.AiControl.Commander.UpdateConfig(
                        rbCli.Checked ? "local_cli" : "api",
                        modelBox.Text, urlBox.Text, keyBox.Text,
                        cliBox.SelectedItem != null ? cliBox.SelectedItem.ToString() : "claude",
                        chkFb.Checked, chkHist.Checked);
                    dlg.DialogResult = DialogResult.OK;
                    dlg.Close();
                };

                Func<string, Control, Panel> field = (lbl, ctrl) => {
                    var p = new Panel { Dock = DockStyle.Fill, Height = S(46) };
                    p.Controls.Add(new Label { Dock = DockStyle.Top, Height = S(18), Font = UiFont(10f), ForeColor = InkMuted, Text = lbl });
                    ctrl.Dock = DockStyle.Bottom;
                    p.Controls.Add(ctrl);
                    return p;
                };

                stack.Controls.Add(rbRow);
                stack.Controls.Add(field("API 总指挥模型（云端 API 模式）：", modelBox));
                stack.Controls.Add(field("API 接口地址（OpenAI 兼容 / 中转站）：", urlBox));
                stack.Controls.Add(field("API Key（本地 DPAPI 加密存储）：", keyBox));
                stack.Controls.Add(field("本机已登录 CLI 账号（本机账号模式）：", cliBox));
                stack.Controls.Add(chkFb);
                stack.Controls.Add(chkHist);
                var foot = new Panel { Dock = DockStyle.Fill, Height = S(38) };
                foot.Controls.Add(saveBtn);
                stack.Controls.Add(foot);
                dlg.Controls.Add(stack);
                if (dlg.ShowDialog(app) == DialogResult.OK) SyncAll();
            }
        }

        private void ProbeDirectPunchCapabilityAsync()
        {
            if (probingIpv6) return;
            probingIpv6 = true;
            if (btnProbeIpv6 != null) btnProbeIpv6.Text = "检测中…";
            if (relayPoolHintLabel != null) { relayPoolHintLabel.ForeColor = InkMuted; relayPoolHintLabel.Text = "正在检测本机公网 IPv6 与 IPv4 打洞能力…"; }
            Task.Run(() => {
                var globalV6 = new List<string>();
                var ulaV6 = new List<string>();
                try
                {
                    foreach (var nic in System.Net.NetworkInformation.NetworkInterface.GetAllNetworkInterfaces())
                    {
                        if (nic.OperationalStatus != System.Net.NetworkInformation.OperationalStatus.Up) continue;
                        if (nic.NetworkInterfaceType == System.Net.NetworkInformation.NetworkInterfaceType.Loopback) continue;
                        string n = ((nic.Name ?? "") + " " + (nic.Description ?? "")).ToLowerInvariant();
                        if (n.Contains("clash") || n.Contains("mihomo") || n.Contains("wintun") || n.Contains("hyper-v") || n.Contains("vmware") || n.Contains("virtual")) continue;
                        foreach (var ua in nic.GetIPProperties().UnicastAddresses)
                        {
                            var ip = ua.Address;
                            if (ip.AddressFamily != System.Net.Sockets.AddressFamily.InterNetworkV6) continue;
                            if (ip.IsIPv6LinkLocal || ip.IsIPv6Multicast || System.Net.IPAddress.IsLoopback(ip)) continue;
                            byte[] b = ip.GetAddressBytes();
                            if (b.Length != 16) continue;
                            string s = ip.ToString();
                            int pct = s.IndexOf('%');
                            if (pct > 0) s = s.Substring(0, pct);
                            if ((b[0] & 0xE0) == 0x20 && !(b[0] == 0x20 && b[1] == 0x01 && b[2] == 0x00 && b[3] == 0x00) && !(b[0] == 0x20 && b[1] == 0x02))
                            {
                                if (!globalV6.Contains(s)) globalV6.Add(s);
                            }
                            else if ((b[0] & 0xFE) == 0xFC)
                            {
                                if (!ulaV6.Contains(s)) ulaV6.Add(s);
                            }
                        }
                    }
                }
                catch { }

                int v6Rtt = -1;
                if (globalV6.Count > 0)
                {
                    try
                    {
                        var sw = System.Diagnostics.Stopwatch.StartNew();
                        using (var sock = new System.Net.Sockets.TcpClient(System.Net.Sockets.AddressFamily.InterNetworkV6))
                        {
                            if (sock.ConnectAsync("2400:3200::1", 53).Wait(1500) && sock.Connected)
                                v6Rtt = Math.Max(1, (int)sw.ElapsedMilliseconds);
                        }
                    }
                    catch { }
                }

                string nat = "";
                try { nat = RelayNodePool.ProbeDirectNatSummary() ?? ""; } catch { }
                return new Tuple<List<string>, List<string>, int, string>(globalV6, ulaV6, v6Rtt, nat);
            }).ContinueWith(t => {
                probingIpv6 = false;
                if (IsDisposed || !IsHandleCreated) return;
                try
                {
                    var res = t.Result;
                    BeginInvoke((Action)delegate {
                        if (btnProbeIpv6 != null) btnProbeIpv6.Text = "IPv6/v4 打洞检测";
                        bool hasV6 = res.Item1.Count > 0;
                        string v6Line = hasV6
                            ? "公网 IPv6 就绪：" + res.Item1[0] + (res.Item3 > 0 ? "（外网 " + res.Item3 + "ms，手机 5G 可免中继直连打洞！）" : "（本机已分公网 IPv6）")
                            : (res.Item2.Count > 0
                                ? "无公网 IPv6（当前仅内网 ULA：" + res.Item2[0] + "，无法跨网 IPv6 直连）"
                                : "当前网络未分配公网 IPv6（切家用宽带/开启路由器 IPv6 即可零中继打洞）");
                        string natLine = String.IsNullOrWhiteSpace(res.Item4) ? "IPv4 NAT 探测未返回" : res.Item4;
                        if (relayPoolHintLabel != null)
                        {
                            relayPoolHintLabel.ForeColor = hasV6 ? Emerald : InkMuted;
                            relayPoolHintLabel.Text = hasV6 ? ("✓ " + v6Line) : (v6Line + " · " + natLine);
                        }
                        MessageBox.Show(
                            this,
                            "【本机 IPv6 状态】\r\n" + v6Line + "\r\n\r\n【本机 IPv4 NAT 与打洞状态】\r\n" + natLine + "\r\n\r\n【说明】\r\n• 手机在「设备」页点击「🎯打洞」即可提前协调 IPv6 + IPv4 双向打洞，打通后自动保活并在点击远控时 0.3 秒直连秒开。\r\n• 未打通时完全保持原状，自动由多地中继兜底。",
                            "IPv6 / IPv4 直连打洞体检报告",
                            MessageBoxButtons.OK,
                            hasV6 ? MessageBoxIcon.Information : MessageBoxIcon.Warning
                        );
                    });
                }
                catch { }
            });
        }

        private void ProbeRelayPoolAsync()
        {
            if (probingRelays || app.TunnelPrefs == null) return;
            probingRelays = true;
            if (btnProbeRelayPool != null) btnProbeRelayPool.Text = "实测中…";
            if (relayPoolHintLabel != null) { relayPoolHintLabel.ForeColor = InkMuted; relayPoolHintLabel.Text = "正在实测 NAT 类型 + 当前已授权中转节点真实延迟…"; }
            var pool = app.TunnelPrefs.RelayPool;
            Task.Run(() => {
                var natTask = Task.Run(() => RelayNodePool.ProbeDirectNatSummary());
                pool.ProbeAllNodes();
                try { liveNatSummary = natTask.Wait(3500) ? natTask.Result : ""; } catch { liveNatSummary = ""; }
            }).ContinueWith(t => {
                probingRelays = false;
                if (IsDisposed || !IsHandleCreated) return;
                try
                {
                    BeginInvoke((Action)delegate {
                        if (btnProbeRelayPool != null) btnProbeRelayPool.Text = "全部测速";
                        if (relayPoolHintLabel != null && !String.IsNullOrWhiteSpace(liveNatSummary))
                        {
                            relayPoolHintLabel.ForeColor = Emerald;
                            relayPoolHintLabel.Text = "✓ " + liveNatSummary;
                        }
                        app.TunnelPrefs.Save();
                        lastRelayNodesSig = "";
                        SyncAll();
                    });
                }
                catch { }
            });
        }

        private void SetRelayNodePrimary(string nodeId)
        {
            if (app.TunnelPrefs == null) return;
            var node = app.TunnelPrefs.RelayPool.Nodes.FirstOrDefault(n => n.Id == nodeId);
            if (node == null) return;
            app.TunnelPrefs.RelayPool.SetPrimary(node.Id);
            string msg;
            NativeRemoteBridge.QueueServerProfileForNextLaunch(node, out msg);
            if (PangduStreamHostBridge.IsInstalled && app.TunnelIdentity != null)
            {
                string code = PairingWindow.DeviceDigits(app.TunnelIdentity.Fingerprint);
                string pw = app.TunnelPrefs.AccessPassword ?? "";
                Task.Run(() => PangduStreamHostBridge.EnsureRunning(code, pw, node, restartIfChanged: true));
                msg = "已切换首选节点为「" + node.Name + "」，纯自研 PangduStream 正在同步注册。";
            }
            app.TunnelPrefs.Save();
            if (relayPoolHintLabel != null) { relayPoolHintLabel.ForeColor = Emerald; relayPoolHintLabel.Text = "✓ " + msg; }
            lastRelayNodesSig = "";
            SyncAll();
        }

        private void ToggleRelayNodeEnabled(string nodeId)
        {
            if (app.TunnelPrefs == null) return;
            var node = app.TunnelPrefs.RelayPool.Nodes.FirstOrDefault(n => n.Id == nodeId);
            if (node == null) return;
            if (node.Enabled && app.TunnelPrefs.RelayPool.Nodes.Count(n => n.Enabled) <= 1) return;
            node.Enabled = !node.Enabled;
            if (!node.Enabled && node.IsPrimary)
            {
                var next = app.TunnelPrefs.RelayPool.Nodes.FirstOrDefault(n => n.Enabled);
                if (next != null) app.TunnelPrefs.RelayPool.SetPrimary(next.Id);
            }
            app.TunnelPrefs.Save();
            lastRelayNodesSig = "";
            SyncAll();
        }

        private void RemoveRelayNode(string nodeId)
        {
            if (app.TunnelPrefs == null) return;
            if (app.TunnelPrefs.RelayPool.RemoveNode(nodeId))
            {
                app.TunnelPrefs.Save();
                lastRelayNodesSig = "";
                SyncAll();
            }
        }

        private void OpenAddRelayNodeDialog()
        {
            if (app.TunnelPrefs == null) return;
            using (var dlg = new Form {
                Text = "添加自定义中继与 P2P 服务器",
                ClientSize = new Size(S(480), S(456)),
                FormBorderStyle = FormBorderStyle.FixedDialog,
                MinimizeBox = false, MaximizeBox = false,
                StartPosition = FormStartPosition.CenterParent,
                AutoScaleMode = AutoScaleMode.None,
                BackColor = BgCanvas,
                Font = UiFont(11f)
            })
            {
                PairingWindow.ApplyCrispTitleBar(dlg);
                var root = new Panel { Dock = DockStyle.Fill, Padding = new Padding(S(18), S(16), S(18), S(14)), BackColor = BgCanvas };
                dlg.Controls.Add(root);

                var card = new RoundedPanel(S(14), Color.White, BorderSubtle) {
                    Dock = DockStyle.Fill,
                    Padding = new Padding(S(16), S(14), S(16), S(12))
                };
                int innerW = S(480 - 36 - 34);
                var stack = new FlowLayoutPanel {
                    Dock = DockStyle.Fill,
                    FlowDirection = FlowDirection.TopDown,
                    WrapContents = false,
                    BackColor = Color.White
                };

                var tbName = new TextBox { Font = UiFont(11.2f), Text = "自建节点" };
                var tbId = new TextBox { Font = UiFont(11f, false, "Consolas"), Text = "" };
                var tbRelay = new TextBox { Font = UiFont(11f, false, "Consolas"), Text = "" };
                var tbKey = new TextBox { Font = UiFont(10.5f, false, "Consolas"), Text = "" };
                var tbCtrl = new TextBox { Font = UiFont(11f, false, "Consolas"), Text = TunnelPreferences.DefaultRelayHint };

                Func<string, TextBox, string, Panel> field = (lbl, tb, ph) => {
                    var p = new Panel { Width = innerW, Height = S(64), Margin = new Padding(0, 0, 0, S(4)), BackColor = Color.White };
                    p.Controls.Add(new Label { Location = new Point(0, S(2)), Size = new Size(innerW, S(20)), Font = UiFont(10.5f, true), ForeColor = InkMuted, Text = lbl });
                    var inpHost = new Panel { Location = new Point(0, S(24)), Size = new Size(innerW, S(36)), BackColor = Color.White };
                    inpHost.Controls.Add(WrapModernInput(tb, new Padding(0), ph));
                    p.Controls.Add(inpHost);
                    return p;
                };

                stack.Controls.Add(field("节点名称", tbName, "例如：东京加速节点 / 家庭自建节点"));
                stack.Controls.Add(field("P2P 信令协调地址 (host:21126)", tbId, "例如：relay.example.com:21126"));
                stack.Controls.Add(field("60FPS 视频中继地址 (host:21127)", tbRelay, "例如：relay.example.com:21127"));
                stack.Controls.Add(field("服务器公钥 Key（新引擎可留空）", tbKey, "可选，44 位 Base64 公钥"));
                stack.Controls.Add(field("跨网控制盲中继 URL（可选）", tbCtrl, "例如：https://relay.example.com/pangdu-relay"));
                card.Controls.Add(stack);

                var foot = new Panel { Dock = DockStyle.Bottom, Height = S(46), Padding = new Padding(0, S(10), 0, 0), BackColor = BgCanvas };
                var btnOk = new CrispButton(scale, true) { Dock = DockStyle.Right, Width = S(120), Text = "添加节点" };
                var btnCancel = new CrispButton(scale, false) { Dock = DockStyle.Right, Width = S(88), Text = "取消", Margin = new Padding(0, 0, S(8), 0) };
                var footGap = new Panel { Dock = DockStyle.Right, Width = S(8), BackColor = BgCanvas };
                btnCancel.Click += delegate { dlg.DialogResult = DialogResult.Cancel; dlg.Close(); };
                btnOk.Click += delegate {
                    try
                    {
                        app.TunnelPrefs.RelayPool.AddCustom(tbName.Text, "自建", tbId.Text, tbRelay.Text, tbKey.Text, tbCtrl.Text);
                        app.TunnelPrefs.Save();
                        dlg.DialogResult = DialogResult.OK;
                        dlg.Close();
                    }
                    catch (Exception ex) { MessageBox.Show(dlg, ex.Message, "格式校验"); }
                };
                foot.Controls.Add(btnCancel);
                foot.Controls.Add(footGap);
                foot.Controls.Add(btnOk);

                root.Controls.Add(card);
                root.Controls.Add(foot);
                dlg.Shown += delegate { dlg.ActiveControl = btnOk; };
                if (dlg.ShowDialog(app) == DialogResult.OK) SyncAll();
            }
        }

        private void ShowNewLiveAgentMenu()
        {
            if (app.AiControl == null) return;
            var menu = new ContextMenuStrip { ShowImageMargin = false, BackColor = Color.White, Font = UiFont(11f) };
            string cwd = CurrentWorkspaceDir();
            var custom = app.TunnelPrefs != null ? app.TunnelPrefs.CustomAgents.ToArray() : new string[0];
            var installed = AgentProgram.DiscoverAllAgents(Environment.GetEnvironmentVariable("PATH"), custom)
                .Where(a => a.Installed).ToList();
            if (installed.Count == 0)
            {
                menu.Items.Add("启动 PowerShell 实时终端", null, delegate { StartLocalLiveSession("powershell", cwd); });
            }
            else
            {
                foreach (var a in installed)
                {
                    var ag = a;
                    menu.Items.Add("启动 " + ag.Name + " 实时终端", null, delegate { StartLocalLiveSession(ag.Id, cwd); });
                }
            }
            menu.Show(Cursor.Position);
        }

        private void StartLocalLiveSession(string agentId, string cwd)
        {
            if (app.AiControl == null) return;
            try
            {
                // Verify requested AI CLI is actually installed before spawning (never silently fake it with PowerShell!)
                string norm = (agentId ?? "powershell").Trim().ToLowerInvariant();
                bool isShell = norm == "powershell" || norm == "pwsh" || norm == "cmd" || norm == "gitbash";
                if (!isShell)
                {
                    var custom = app.TunnelPrefs != null ? app.TunnelPrefs.CustomAgents.ToArray() : new string[0];
                    bool hasTool = AgentProgram.DiscoverAllAgents(Environment.GetEnvironmentVariable("PATH"), custom)
                        .Any(a => a.Installed && String.Equals(a.Id, norm, StringComparison.OrdinalIgnoreCase));
                    if (!hasTool)
                    {
                        MessageBox.Show(app, "本机尚未检测到 " + agentId + "，请先安装或点击「工具与目录」选择已安装的本机 AI 工具。", "未检测到工具");
                        return;
                    }
                }
                string perm = app.TunnelPrefs != null ? app.TunnelPrefs.AgentPermissionMode : "full";
                var sess = app.AiControl.LiveAgents.StartInteractive(agentId, cwd, perm, "local");
                selectedLiveSessionId = sess.Id;
                lastTabsSignature = "";
                lastTermRenderSignature = "";
                SyncAll();
                if (liveTermInput != null) liveTermInput.Focus();
            }
            catch (Exception ex)
            {
                MessageBox.Show(app, "启动实时终端失败：" + ex.Message, "AI 直播终端");
            }
        }

        private void SendLiveTerminalInput()
        {
            if (app.AiControl == null || liveTermInput == null) return;
            string text = liveTermInput.Text;
            liveTermInput.Text = "";
            if (!String.IsNullOrEmpty(selectedLiveSessionId))
            {
                var sess = app.AiControl.LiveAgents.Find(selectedLiveSessionId);
                if (sess != null && sess.CanSendInput)
                {
                    sess.WriteInput(text + "\r");
                    return;
                }
            }
            string cmd = text.Trim();
            if (cmd.Length == 0) return;
            string cwd = CurrentWorkspaceDir();
            Task.Run(() => app.AiControl.ExecuteLocalCommand(cmd, cwd, "powershell", 30, ""));
        }

        private void SendCtrlCToSelectedSession()
        {
            if (app.AiControl == null || String.IsNullOrEmpty(selectedLiveSessionId)) return;
            var sess = app.AiControl.LiveAgents.Find(selectedLiveSessionId);
            if (sess != null) sess.WriteInput("\u0003");
        }

        private void KillSelectedLiveSession()
        {
            if (app.AiControl == null || String.IsNullOrEmpty(selectedLiveSessionId)) return;
            app.AiControl.LiveAgents.Kill(selectedLiveSessionId);
            SyncAll();
        }

        private void PopoutSelectedLiveSession()
        {
            if (app.AiControl == null || String.IsNullOrEmpty(selectedLiveSessionId)) return;
            var sess = app.AiControl.LiveAgents.Find(selectedLiveSessionId);
            if (sess == null) return;
            var pop = new LiveTerminalPopoutForm(sess);
            pop.Show(app);
        }

        private void AddProjectWorkspace()
        {
            if (app.TunnelPrefs == null || app.AiControl == null) return;
            using (var dlg = new FolderBrowserDialog { Description = "选择要同步给手机的项目文件夹" })
            {
                if (dlg.ShowDialog(app) == DialogResult.OK && !String.IsNullOrWhiteSpace(dlg.SelectedPath))
                {
                    if (app.TunnelPrefs.AddWorkspace(dlg.SelectedPath))
                    {
                        activeWorkspacePath = dlg.SelectedPath;
                        app.AiControl.NotifyExternalChange();
                        SyncAll();
                    }
                }
            }
        }

        private void AddCustomAgentFile()
        {
            if (app.TunnelPrefs == null || app.AiControl == null) return;
            using (var dlg = new OpenFileDialog {
                Title = "选择本机 AI 命令行程序（.exe / .cmd / .bat）",
                Filter = "命令行程序 (*.exe;*.cmd;*.bat)|*.exe;*.cmd;*.bat|所有文件 (*.*)|*.*"
            })
            {
                if (dlg.ShowDialog(app) == DialogResult.OK && !String.IsNullOrWhiteSpace(dlg.FileName))
                {
                    if (app.TunnelPrefs.AddCustomAgent(dlg.FileName))
                    {
                        app.AiControl.NotifyExternalChange();
                        SyncAll();
                    }
                }
            }
        }

        private void CopyDeviceCode()
        {
            string fp = app.ActiveHostFingerprint();
            string code = PairingWindow.DeviceDigits(fp);
            if (code.Length == 0) return;
            try { Clipboard.SetText(code); heroCard.FlashCopied("设备码已复制 ✓"); } catch { }
        }

        private void CopyAccessPassword()
        {
            if (app.TunnelPrefs == null || String.IsNullOrEmpty(app.TunnelPrefs.AccessPassword)) return;
            try { Clipboard.SetText(app.TunnelPrefs.AccessPassword); heroCard.FlashCopied("密码已复制 ✓"); } catch { }
        }

        private void PromptEditAccessPassword()
        {
            if (app.TunnelPrefs == null) return;
            using (var dlg = new Form {
                Text = "修改本机无人值守连接密码",
                ClientSize = new Size(S(420), S(168)),
                FormBorderStyle = FormBorderStyle.FixedDialog,
                MaximizeBox = false, MinimizeBox = false,
                StartPosition = FormStartPosition.CenterParent,
                AutoScaleMode = AutoScaleMode.None,
                BackColor = BgCanvas,
                Font = UiFont(11f)
            })
            {
                PairingWindow.ApplyCrispTitleBar(dlg);
                var root = new Panel { Dock = DockStyle.Fill, Padding = new Padding(S(16)), BackColor = BgCanvas };
                var card = new RoundedPanel(S(14), Color.White, BorderSubtle) { Dock = DockStyle.Fill, Padding = new Padding(S(16), S(14), S(16), S(14)) };
                var lbl = new Label { Location = new Point(S(16), S(14)), Size = new Size(S(356), S(22)), Font = UiFont(11.2f, true), ForeColor = InkDark, Text = "设置 4~32 位连接密码（自动同步跨网中继）：" };
                var box = new TextBox { Font = UiFont(12f, false, "Consolas"), Text = app.TunnelPrefs.AccessPassword };
                var boxHost = new Panel { Location = new Point(S(16), S(42)), Size = new Size(S(356), S(36)), BackColor = Color.White };
                boxHost.Controls.Add(WrapModernInput(box, new Padding(0), "输入 4~32 位连接密码"));
                var btnRand = new CrispButton(scale, false) { Location = new Point(S(16), S(88)), Size = new Size(S(108), S(32)), Text = "随机生成" };
                btnRand.Click += delegate { box.Text = TunnelPreferences.GenerateEasyPassword(); };
                var btnOk = new CrispButton(scale, true) { Location = new Point(S(264), S(88)), Size = new Size(S(108), S(32)), Text = "保存生效" };
                btnOk.Click += delegate {
                    string v = box.Text.Trim();
                    if (v.Length < 4 || v.Length > 32) { MessageBox.Show(dlg, "密码长度需在 4~32 位之间。"); return; }
                    app.TunnelPrefs.AccessPassword = v;
                    app.TunnelPrefs.NativeP2pPassword = "";
                    app.TunnelPrefs.Save();
                    if (app.TunnelService != null) app.TunnelService.SyncRelayPolicy();
                    SyncUnifiedPasswordAsync(v);
                    dlg.DialogResult = DialogResult.OK;
                    dlg.Close();
                };
                card.Controls.AddRange(new Control[] { lbl, boxHost, btnRand, btnOk });
                root.Controls.Add(card);
                dlg.Controls.Add(root);
                dlg.Shown += delegate { dlg.ActiveControl = btnOk; };
                if (dlg.ShowDialog(app) == DialogResult.OK) SyncAll();
            }
        }

        private void SaveAccessPasswordFromInput()
        {
            if (app.TunnelPrefs == null || accessPasswordEdit == null) return;
            string v = accessPasswordEdit.Text.Trim();
            if (v.Length < 4 || v.Length > 32)
            {
                MessageBox.Show(app, "连接密码长度需在 4~32 位之间。", "连接密码");
                return;
            }
            app.TunnelPrefs.AccessPassword = v;
            app.TunnelPrefs.NativeP2pPassword = "";
            app.TunnelPrefs.Save();
            if (app.TunnelService != null) app.TunnelService.SyncRelayPolicy();
            SyncUnifiedPasswordAsync(v);
            SyncAll();
            heroCard.FlashCopied("新密码已同步生效 ✓");
        }

        private void RefreshLiveInvite()
        {
            if (app.TunnelIdentity == null || app.TunnelService == null) return;
            ClearLiveInvite();
            try
            {
                if (!app.TunnelService.DirectRunning && !app.TunnelService.RelayEnabled)
                {
                    try { app.TunnelService.StartDirect(app.TunnelPrefs.DirectPort); } catch { }
                }
                string lanIp = LanNetwork.BestLanAddress();
                string meshIp = LanNetwork.BestMeshAddress();
                string altIp = LanNetwork.AltLanAddress(lanIp);
                if (meshIp.Length > 0 && !String.Equals(meshIp, lanIp, StringComparison.OrdinalIgnoreCase))
                    altIp = meshIp;
                string hostAddr = lanIp.Length > 0 ? lanIp : (meshIp.Length > 0 ? meshIp : Environment.MachineName);
                var card = new ConnectionCard {
                    Name = Environment.MachineName,
                    User = Environment.UserName,
                    Host = hostAddr,
                    Alternate = altIp,
                    Port = app.TunnelService.DirectRunning ? app.TunnelService.BoundPort : app.TunnelPrefs.DirectPort,
                    Fingerprint = app.TunnelIdentity.Fingerprint,
                    Mode = "tunnel",
                    Relay = app.TunnelService.RelayEnabled ? app.TunnelService.RelayUrl : ""
                };
                liveInvite = new PhoneInvitation(app.TunnelIdentity.Fingerprint, PhoneTrust.Current(), () => inviteWatch.ElapsedMilliseconds);
                app.TunnelService.SetPairingInvite(liveInvite.Code);
                liveQrBitmap = card.Render(S(184), liveInvite.Code);
                heroCard.SetQr(liveQrBitmap, "扫一扫 0 点击自动配对");
                if (pairPageQrBox != null) pairPageQrBox.Image = liveQrBitmap;
                if (pairPageStatus != null) pairPageStatus.Text = "有效配对码已就绪 · 手机扫即连";
            }
            catch (Exception ex)
            {
                heroCard.SetQr(null, "暂未生成：" + ex.Message);
            }
        }

        private void ClearLiveInvite()
        {
            if (liveInvite != null) { liveInvite.Dispose(); liveInvite = null; }
            pendingPhoneId = null;
            if (app.TunnelService != null) app.TunnelService.SetPairingInvite("");
            if (pairPageQrBox != null) pairPageQrBox.Image = null;
            if (heroCard != null) heroCard.SetQr(null, "正在生成配对码…");
            if (liveQrBitmap != null) { liveQrBitmap.Dispose(); liveQrBitmap = null; }
            if (approvalBanner != null) approvalBanner.Visible = false;
        }

        private void ToggleDirectTunnel()
        {
            if (app.TunnelService == null || app.TunnelPrefs == null) return;
            try
            {
                if (app.TunnelService.DirectRunning) { app.TunnelService.StopDirect(); app.TunnelPrefs.DirectEnabled = false; }
                else { app.TunnelService.StartDirect(app.TunnelPrefs.DirectPort); app.TunnelPrefs.DirectEnabled = true; }
                app.TunnelPrefs.Save();
                RefreshLiveInvite();
                SyncAll();
            }
            catch (Exception ex) { MessageBox.Show(app, "切换直连失败：" + ex.Message, "胖嘟桌面版"); }
        }

        private void ToggleRelayTunnel()
        {
            if (app.TunnelService == null || app.TunnelPrefs == null) return;
            try
            {
                if (app.TunnelService.RelayEnabled)
                {
                    app.TunnelService.StopRelay();
                    app.TunnelPrefs.RelayEnabled = false;
                    app.TunnelPrefs.Save();
                }
                else
                {
                    string url = TunnelPreferences.NormalizeRelayUrl(relayUrlInput.Text);
                    if (url.Length == 0) throw new FormatException("请先填写 https:// 中继地址");
                    app.TunnelPrefs.RelayUrl = url;
                    app.TunnelPrefs.RelayEnabled = true;
                    app.TunnelPrefs.Save();
                    app.TunnelService.StartRelay(url);
                }
                RefreshLiveInvite();
                SyncAll();
            }
            catch (Exception ex) { MessageBox.Show(app, ex.Message, "跨网加密中继"); }
        }

        private void RevokePhone(string id)
        {
            if (String.IsNullOrEmpty(id)) return;
            if (MessageBox.Show(app, "确定撤销手机 " + id.Substring(0, Math.Min(12, id.Length)) + " 的授权吗？\n会立即断开该手机的活动连接并同步撤回中继权限。",
                "撤销手机授权", MessageBoxButtons.YesNo, MessageBoxIcon.Question, MessageBoxDefaultButton.Button2) != DialogResult.Yes)
                return;
            PhoneTrust.Current().Revoke(id);
            if (app.TunnelService != null) app.TunnelService.SyncRelayPolicy();
            lastPairedPhonesSig = "";
            SyncAll();
        }

        internal void OpenAccountLoginDialog()
        {
            try
            {
                ShowModernAccountDialog();
            }
            catch (Exception ex)
            {
                MessageBox.Show(app, "打开账号窗口失败：" + ex.Message, "胖嘟账号", MessageBoxButtons.OK, MessageBoxIcon.Warning);
            }
            SyncAccountSidebarUi();
            lastRelayNodesSig = "";
            SyncAll();
            try
            {
                var sess = new PortalBetaClient().LoadSession();
                if (sess != null && sess.IsSignedIn) ProbeRelayPoolAsync();
            }
            catch { }
        }

        private void ShowModernAccountDialog()
        {
            var betaClient = new PortalBetaClient();
            PortalBetaSession session = betaClient.LoadSession();
            PortalBetaReleaseInfo latestBeta = null;
            PortalWindowsStableRelease latestStable = null;
            PortalBetaApplicationInfo latestApp = null;
            bool busy = false;
            bool registerMode = false;
            bool showServerRow = String.IsNullOrWhiteSpace(session.PortalBaseUrl);
            bool needTotpInput = false;

            using (var dlg = new Form {
                Text = "胖嘟账号与一键更新",
                ClientSize = new Size(S(560), S(560)),
                FormBorderStyle = FormBorderStyle.FixedDialog,
                MinimizeBox = false,
                MaximizeBox = false,
                StartPosition = FormStartPosition.CenterParent,
                AutoScaleMode = AutoScaleMode.None,
                BackColor = BgCanvas,
                Font = UiFont(11f)
            })
            {
                PairingWindow.ApplyCrispTitleBar(dlg);

                var root = new Panel {
                    Dock = DockStyle.Fill,
                    Padding = new Padding(S(18), S(16), S(18), S(14)),
                    BackColor = BgCanvas
                };
                dlg.Controls.Add(root);

                // ===== 1. Account Card =====
                var acctCard = new RoundedPanel(S(14), Color.White, BorderSubtle) {
                    Dock = DockStyle.Top,
                    AutoSize = true,
                    AutoSizeMode = AutoSizeMode.GrowAndShrink,
                    Padding = new Padding(S(16), S(14), S(16), S(14)),
                    Margin = new Padding(0, 0, 0, S(12))
                };

                var acctStack = new FlowLayoutPanel {
                    Dock = DockStyle.Top,
                    FlowDirection = FlowDirection.TopDown,
                    WrapContents = false,
                    AutoSize = true,
                    AutoSizeMode = AutoSizeMode.GrowAndShrink,
                    BackColor = Color.White
                };
                int cardInnerW = S(560 - 36 - 34);

                // Header row inside account card
                var acctHead = new Panel {
                    Width = cardInnerW,
                    Height = S(46),
                    Margin = new Padding(0, 0, 0, S(8)),
                    BackColor = Color.White
                };
                var lblTitle = new Label {
                    Location = new Point(0, S(1)),
                    Size = new Size(cardInnerW - S(190), S(24)),
                    Font = UiFont(14.5f, true),
                    ForeColor = InkDark,
                    AutoEllipsis = true,
                    Text = "登录胖嘟账号"
                };
                var lblSub = new Label {
                    Location = new Point(0, S(26)),
                    Size = new Size(cardInnerW - S(190), S(18)),
                    Font = UiFont(10.8f),
                    ForeColor = InkMuted,
                    AutoEllipsis = true,
                    Text = "未登录 · 可直接检查官网正式版"
                };
                var btnToggleServer = new CrispButton(scale, false) {
                    Size = new Size(S(86), S(30)),
                    Location = new Point(cardInnerW - S(178), S(8)),
                    Text = "改服务器"
                };
                var btnLogout = new CrispButton(scale, false) {
                    Size = new Size(S(84), S(30)),
                    Location = new Point(cardInnerW - S(84), S(8)),
                    Text = "退出登录"
                };
                acctHead.Controls.Add(lblTitle);
                acctHead.Controls.Add(lblSub);
                acctHead.Controls.Add(btnToggleServer);
                acctHead.Controls.Add(btnLogout);
                acctStack.Controls.Add(acctHead);

                // Optional server URL row (hidden by default for clean UI)
                var serverRow = new Panel {
                    Width = cardInnerW,
                    Height = S(38),
                    Margin = new Padding(0, 0, 0, S(8)),
                    BackColor = Color.White,
                    Visible = showServerRow
                };
                var serverBox = new TextBox { Font = UiFont(11f, false, "Consolas"), Text = session.PortalBaseUrl };
                serverRow.Controls.Add(WrapModernInput(serverBox, new Padding(0), "账号服务器 HTTPS 地址（如 " + BrandDefaults.PortalHintUrl + "）"));
                acctStack.Controls.Add(serverRow);

                // Auth Form (shown ONLY when signed out)
                var authPanel = new FlowLayoutPanel {
                    Width = cardInnerW,
                    FlowDirection = FlowDirection.TopDown,
                    WrapContents = false,
                    AutoSize = true,
                    AutoSizeMode = AutoSizeMode.GrowAndShrink,
                    Margin = new Padding(0),
                    BackColor = Color.White
                };
                var modeRow = new Panel { Width = cardInnerW, Height = S(34), Margin = new Padding(0, 0, 0, S(8)), BackColor = Color.White };
                var btnTabLogin = new CrispButton(scale, true) { Bounds = new Rectangle(0, 0, S(104), S(30)), Text = "账号登录" };
                var btnTabReg = new CrispButton(scale, false) { Bounds = new Rectangle(S(112), 0, S(104), S(30)), Text = "注册新账号" };
                modeRow.Controls.Add(btnTabLogin);
                modeRow.Controls.Add(btnTabReg);
                authPanel.Controls.Add(modeRow);

                var emailWrapHost = new Panel { Width = cardInnerW, Height = S(38), Margin = new Padding(0, 0, 0, S(8)), BackColor = Color.White };
                var emailBox = new TextBox { Font = UiFont(11.5f), Text = session.Email };
                emailWrapHost.Controls.Add(WrapModernInput(emailBox, new Padding(0), "邮箱地址（如 name@example.com）"));
                authPanel.Controls.Add(emailWrapHost);

                var pwdWrapHost = new Panel { Width = cardInnerW, Height = S(38), Margin = new Padding(0, 0, 0, S(8)), BackColor = Color.White };
                var pwdBox = new TextBox { Font = UiFont(11.5f), UseSystemPasswordChar = true };
                pwdWrapHost.Controls.Add(WrapModernInput(pwdBox, new Padding(0), "密码（注册至少 8 位且包含字母与数字）"));
                authPanel.Controls.Add(pwdWrapHost);

                var totpWrapHost = new Panel { Width = cardInnerW, Height = S(38), Margin = new Padding(0, 0, 0, S(8)), BackColor = Color.White, Visible = false };
                var totpBox = new TextBox { Font = UiFont(11.5f, false, "Consolas"), MaxLength = 6 };
                totpWrapHost.Controls.Add(WrapModernInput(totpBox, new Padding(0), "6 位二次验证器动态码"));
                authPanel.Controls.Add(totpWrapHost);

                var btnAuthSubmit = new CrispButton(scale, true) {
                    Width = cardInnerW,
                    Height = S(36),
                    Margin = new Padding(0, S(2), 0, S(2)),
                    Text = "登录并激活官方中转"
                };
                authPanel.Controls.Add(btnAuthSubmit);
                acctStack.Controls.Add(authPanel);

                // Signed-In Panel (Admin banner OR regular user beta-apply row)
                var signedPanel = new Panel {
                    Width = cardInnerW,
                    Height = S(42),
                    Margin = new Padding(0, S(2), 0, S(2)),
                    BackColor = Color.White,
                    Visible = false
                };
                var adminBar = new RoundedPanel(S(10), BrandPurpleLight, Color.FromArgb(221, 214, 254)) {
                    Dock = DockStyle.Fill,
                    Padding = new Padding(S(12), S(5), S(8), S(5)),
                    Visible = false
                };
                var btnAdminWeb = new CrispButton(scale, true) {
                    Dock = DockStyle.Right,
                    Width = S(128),
                    Text = "打开管理员后台"
                };
                var lblAdminTip = new Label {
                    Dock = DockStyle.Fill,
                    Font = UiFont(11f, true),
                    ForeColor = BrandPurple,
                    BackColor = BrandPurpleLight,
                    TextAlign = ContentAlignment.MiddleLeft,
                    AutoEllipsis = true,
                    Text = "管理员通道 · 自动下发多节点加速池与最新内测版"
                };
                adminBar.Controls.Add(lblAdminTip);
                adminBar.Controls.Add(btnAdminWeb);

                var applyBar = new Panel { Dock = DockStyle.Fill, BackColor = Color.White, Visible = false };
                var reasonBox = new TextBox { Font = UiFont(11f), MaxLength = 200 };
                var btnApply = new CrispButton(scale, false) {
                    Dock = DockStyle.Right,
                    Width = S(116),
                    Text = "提交内测申请"
                };
                var reasonPad = new Panel { Dock = DockStyle.Fill, Padding = new Padding(0, S(2), S(8), S(2)), BackColor = Color.White };
                reasonPad.Controls.Add(WrapModernInput(reasonBox, new Padding(0), "填写设备与用途说明（可选），提交后由管理员审批发放内测版"));
                applyBar.Controls.Add(reasonPad);
                applyBar.Controls.Add(btnApply);

                signedPanel.Controls.Add(adminBar);
                signedPanel.Controls.Add(applyBar);
                acctStack.Controls.Add(signedPanel);

                acctCard.Controls.Add(acctStack);

                // ===== 2. Update Card =====
                var updCard = new RoundedPanel(S(14), Color.White, BorderSubtle) {
                    Dock = DockStyle.Fill,
                    Padding = new Padding(S(16), S(14), S(16), S(14))
                };

                var updHead = new Panel {
                    Dock = DockStyle.Top,
                    Height = S(40),
                    BackColor = Color.White
                };
                var btnCheckUpd = new CrispButton(scale, false) {
                    Size = new Size(S(92), S(32)),
                    Location = new Point(cardInnerW - S(226), S(4)),
                    Text = "检查更新"
                };
                var btnInstallUpd = new CrispButton(scale, true) {
                    Size = new Size(S(126), S(32)),
                    Location = new Point(cardInnerW - S(126), S(4)),
                    Text = "一键更新重启"
                };
                var lblUpdTitle = new Label {
                    Location = new Point(0, S(1)),
                    Size = new Size(cardInnerW - S(236), S(22)),
                    Font = UiFont(13.5f, true),
                    ForeColor = InkDark,
                    Text = "软件版本与一键更新"
                };
                var lblUpdCur = new Label {
                    Location = new Point(0, S(22)),
                    Size = new Size(cardInnerW - S(236), S(16)),
                    Font = UiFont(10.2f),
                    ForeColor = InkMuted,
                    Text = "当前桌面端：v" + WindowsRelease.CurrentName + "（第 " + WindowsRelease.CurrentBatch + " 批）"
                };
                updHead.Controls.Add(lblUpdTitle);
                updHead.Controls.Add(lblUpdCur);
                updHead.Controls.Add(btnCheckUpd);
                updHead.Controls.Add(btnInstallUpd);

                var lblUpdBanner = new Label {
                    Dock = DockStyle.Top,
                    Height = S(26),
                    Font = UiFont(11f, true),
                    ForeColor = BrandPurple,
                    BackColor = Color.White,
                    TextAlign = ContentAlignment.MiddleLeft,
                    AutoEllipsis = true,
                    Text = "正在检查最新正式版与内测通道…"
                };

                var infoBg = Color.FromArgb(248, 247, 253);
                var infoScroll = new Panel {
                    Dock = DockStyle.Fill,
                    AutoScroll = true,
                    BackColor = infoBg,
                    Padding = new Padding(S(2), S(2), S(2), S(2))
                };
                var infoBox = new Label {
                    AutoSize = true,
                    MaximumSize = new Size(cardInnerW - S(34), 0),
                    Font = UiFont(11f),
                    ForeColor = InkDark,
                    BackColor = infoBg,
                    Text = "支持直接在桌面端内检查、校验 SHA-256 并自动覆盖重启升级，无需手动去官网下载。"
                };
                infoScroll.Controls.Add(infoBox);
                var infoCard = new RoundedPanel(S(11), infoBg, Color.FromArgb(234, 230, 245)) {
                    Dock = DockStyle.Fill,
                    Padding = new Padding(S(12), S(10), S(10), S(10))
                };
                infoCard.Controls.Add(infoScroll);
                var infoPad = new Panel {
                    Dock = DockStyle.Fill,
                    Padding = new Padding(0, S(6), 0, 0),
                    BackColor = Color.White
                };
                infoPad.Controls.Add(infoCard);

                updCard.Controls.Add(infoPad);
                updCard.Controls.Add(lblUpdBanner);
                updCard.Controls.Add(updHead);

                // ===== 3. Footer =====
                var footer = new Panel {
                    Dock = DockStyle.Bottom,
                    Height = S(46),
                    Padding = new Padding(0, S(10), 0, 0),
                    BackColor = BgCanvas
                };
                var btnClose = new CrispButton(scale, false) {
                    Dock = DockStyle.Right,
                    Width = S(96),
                    Text = "关闭"
                };
                btnClose.Click += delegate { dlg.DialogResult = DialogResult.OK; dlg.Close(); };
                var lblFootNote = new Label {
                    Dock = DockStyle.Fill,
                    Font = UiFont(10.2f),
                    ForeColor = InkMuted,
                    BackColor = BgCanvas,
                    TextAlign = ContentAlignment.MiddleLeft,
                    Text = "官方中转端到端加密 · 零密码上云 · 更新包强制 SHA-256 校验"
                };
                footer.Controls.Add(lblFootNote);
                footer.Controls.Add(btnClose);

                var spacer = new Panel { Dock = DockStyle.Top, Height = S(12), BackColor = BgCanvas };
                root.Controls.Add(updCard);
                root.Controls.Add(spacer);
                root.Controls.Add(acctCard);
                root.Controls.Add(footer);

                Func<bool> hasAnyUpdate = delegate {
                    bool betaNew = latestBeta != null && latestBeta.VersionCode > WindowsRelease.CurrentBatch;
                    bool stableNew = latestStable != null && latestStable.Batch > WindowsRelease.CurrentBatch;
                    return betaNew || stableNew;
                };

                Func<string> formatAppNote = delegate {
                    if (latestApp == null) return "";
                    string st = latestApp.Status == "pending" ? "待管理员审核发放"
                        : latestApp.Status == "approved" ? "管理员已批准"
                        : latestApp.Status == "rejected" ? "上次申请未通过（可重新提交）" : latestApp.Status;
                    string line = "\r\n当前内测申请状态：" + st;
                    if (!String.IsNullOrWhiteSpace(latestApp.AdminNote)) line += "（备注：" + latestApp.AdminNote + "）";
                    return line;
                };

                Action refreshUi = delegate {
                    bool signed = session != null && session.IsSignedIn;
                    bool isAdmin = signed && String.Equals(session.Role, "admin", StringComparison.OrdinalIgnoreCase);

                    if (signed)
                    {
                        lblTitle.Text = session.Email;
                        string roleTag = isAdmin
                            ? "● 管理员账号 · 内测通道已激活"
                            : (session.IsBetaEligible
                                ? "● 已获批内测账号 · 内测通道已激活"
                                : "● 普通稳定版账号 · 官方中转已启用");
                        if (!isAdmin && latestApp != null && latestApp.Status == "pending")
                            roleTag += "（内测申请待审）";
                        lblSub.Text = roleTag;
                        lblSub.ForeColor = isAdmin ? BrandPurple : Emerald;
                    }
                    else
                    {
                        lblTitle.Text = registerMode ? "注册胖嘟账号" : "登录胖嘟账号";
                        lblSub.Text = "登录后自动启用官方中转与同账号电脑发现；未登录也可直接更新正式版";
                        lblSub.ForeColor = InkMuted;
                    }

                    btnLogout.Visible = signed;
                    btnToggleServer.Location = new Point(signed ? (cardInnerW - S(178)) : (cardInnerW - S(86)), S(8));
                    btnToggleServer.Text = showServerRow ? "收起地址" : "改服务器";
                    serverRow.Visible = showServerRow;
                    serverBox.ReadOnly = signed;

                    authPanel.Visible = !signed;
                    signedPanel.Visible = signed;
                    adminBar.Visible = signed && isAdmin;
                    applyBar.Visible = signed && !isAdmin;

                    btnTabLogin.PrimaryColor = !registerMode ? BrandPurple : InkMuted;
                    btnTabReg.PrimaryColor = registerMode ? BrandPurple : InkMuted;
                    btnTabLogin.Enabled = !busy;
                    btnTabReg.Enabled = !busy;
                    btnAuthSubmit.Text = registerMode ? (busy ? "注册中…" : "注册并登录账号") : (busy ? "登录中…" : "登录并激活官方中转");
                    btnAuthSubmit.Enabled = !busy;
                    totpWrapHost.Visible = !signed && !registerMode && needTotpInput;

                    btnLogout.Enabled = !busy && signed;
                    btnAdminWeb.Enabled = !busy && isAdmin && !String.IsNullOrWhiteSpace(session.PortalBaseUrl);
                    bool canApply = signed && !isAdmin && !session.IsBetaEligible && (latestApp == null || latestApp.Status != "pending");
                    btnApply.Enabled = !busy && canApply;
                    btnApply.Text = (latestApp != null && latestApp.Status == "pending") ? "申请审核中"
                        : (session != null && session.IsBetaEligible ? "已获批内测" : "提交内测申请");
                    reasonBox.ReadOnly = !canApply;

                    btnCheckUpd.Enabled = !busy && !String.IsNullOrWhiteSpace(serverBox.Text);
                    btnInstallUpd.Enabled = !busy && hasAnyUpdate();
                };

                Func<Task> runUpdateCheck = async delegate {
                    if (busy || dlg.IsDisposed) return;
                    busy = true;
                    lblUpdBanner.ForeColor = BrandPurple;
                    lblUpdBanner.Text = "正在检查官网正式版与内测通道…";
                    refreshUi();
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
                            lblUpdBanner.ForeColor = BrandPurple;
                            lblUpdBanner.Text = "发现新内测版：" + latestBeta.VersionName + "（第 " + latestBeta.VersionCode + " 批" + mb + "）";
                            infoBox.Text = (latestBeta.Forced ? "【重点内测更新】" : "【内测通道新版本】") +
                                latestBeta.VersionName + "（第 " + latestBeta.VersionCode + " 批" + mb + "）\r\n" +
                                "SHA-256: " + latestBeta.Sha256 + "\r\n\r\n" +
                                latestBeta.Notes + formatAppNote();
                        }
                        else if (stableCode > WindowsRelease.CurrentBatch)
                        {
                            string mb = latestStable.SizeBytes > 0 ? " · " + (latestStable.SizeBytes / 1048576.0).ToString("0.00") + " MB" : "";
                            lblUpdBanner.ForeColor = Emerald;
                            lblUpdBanner.Text = "发现官网正式版更新：v" + latestStable.Version + "（第 " + latestStable.Batch + " 批" + mb + "）";
                            infoBox.Text = "【官网正式版】v" + latestStable.Version + "（第 " + latestStable.Batch + " 批" + mb + "）\r\n" +
                                "SHA-256: " + latestStable.Sha256 + "\r\n\r\n" +
                                latestStable.Notes + formatAppNote();
                        }
                        else if (latestBeta != null || latestStable != null)
                        {
                            string verDesc = latestBeta != null
                                ? ("内测版 " + latestBeta.VersionName + "（第 " + latestBeta.VersionCode + " 批）")
                                : ("官网正式版 v" + latestStable.Version + "（第 " + latestStable.Batch + " 批）");
                            lblUpdBanner.ForeColor = Emerald;
                            lblUpdBanner.Text = "✓ 当前第 " + WindowsRelease.CurrentBatch + " 批已是最新版本";
                            infoBox.Text = "服务器当前最新为：" + verDesc + "。\r\n" +
                                (latestStable != null ? ("\r\n" + latestStable.Notes) : "") + formatAppNote();
                        }
                        else
                        {
                            lblUpdBanner.ForeColor = DangerRed;
                            lblUpdBanner.Text = "暂时无法连接更新服务器";
                            infoBox.Text = "请检查网络或点击右上角「改服务器」核对 HTTPS 地址（如 " + BrandDefaults.PortalHintUrl + "）。" + formatAppNote();
                        }
                    }
                    catch (Exception ex)
                    {
                        if (!dlg.IsDisposed)
                        {
                            lblUpdBanner.ForeColor = DangerRed;
                            lblUpdBanner.Text = "检查更新失败";
                            infoBox.Text = ex.Message;
                        }
                    }
                    finally
                    {
                        busy = false;
                        if (!dlg.IsDisposed) refreshUi();
                    }
                };

                Func<Task<string>> syncRelayAndHeartbeat = async delegate {
                    string relaySyncLine = "";
                    try
                    {
                        var ticketRes = await Task.Run(() => PortalRelayTicketManager.RefreshAndSync(app.TunnelPrefs != null ? app.TunnelPrefs.RelayPool : null, force: true));
                        if (ticketRes != null)
                        {
                            if (app.TunnelPrefs != null) app.TunnelPrefs.Save();
                            relaySyncLine = "\r\n✓ 官方中转已鉴权激活（可用节点：" + ticketRes.Nodes.Count + " 个）。";
                            var pri = app.TunnelPrefs != null ? app.TunnelPrefs.RelayPool.ActivePrimary() : null;
                            string devCode = app.TunnelIdentity != null ? PairingWindow.DeviceDigits(app.TunnelIdentity.Fingerprint) : "";
                            string pw = app.TunnelPrefs != null ? (app.TunnelPrefs.AccessPassword ?? "") : "";
                            if (pri != null && pw.Length >= 4)
                                await Task.Run(() => PangduStreamHostBridge.EnsureRunning(devCode, pw, pri, restartIfChanged: true));
                            if (!String.IsNullOrEmpty(devCode))
                            {
                                var addrs = LanNetwork.PreferredLanAddresses();
                                var v4s = new List<string>();
                                var v6s = new List<string>();
                                for (int ai = 0; ai < addrs.Count; ai++)
                                {
                                    string v = addrs[ai].Value;
                                    if (v.Contains(":")) { if (v6s.Count < 6) v6s.Add(v); }
                                    else { if (v4s.Count < 8) v4s.Add(v); }
                                }
                                string meshSnap = LanNetwork.BestMeshAddress();
                                string hostIdSnap = app.TunnelIdentity != null ? (app.TunnelIdentity.Fingerprint ?? "") : "";
                                bool hbSent = await Task.Run(() => PortalRelayTicketManager.ReportHeartbeatIfDue(
                                    devCode, Environment.MachineName, v4s.ToArray(), v6s.ToArray(),
                                    meshSnap, 21128, 21120, hostIdSnap, WindowsRelease.CurrentName + "-b" + WindowsRelease.CurrentBatch, force: true));
                                if (hbSent) relaySyncLine += "\r\n✓ 已同步到账号名下电脑列表，手机登录同账号可直接发现。";
                            }
                        }
                    }
                    catch { }
                    return relaySyncLine;
                };

                btnToggleServer.Click += delegate { showServerRow = !showServerRow; refreshUi(); };
                btnTabLogin.Click += delegate { registerMode = false; refreshUi(); };
                btnTabReg.Click += delegate { registerMode = true; needTotpInput = false; refreshUi(); };
                btnAdminWeb.Click += delegate {
                    if (session != null && !String.IsNullOrWhiteSpace(session.PortalBaseUrl))
                        try { Process.Start(session.PortalBaseUrl + "/admin.html#beta"); } catch { }
                };

                btnAuthSubmit.Click += async delegate {
                    if (busy) return;
                    busy = true; refreshUi();
                    lblUpdBanner.ForeColor = BrandPurple;
                    lblUpdBanner.Text = registerMode ? "正在注册账号…" : "正在登录并激活官方中转…";
                    try
                    {
                        string srv = serverBox.Text, mail = emailBox.Text, pwd = pwdBox.Text, code = totpBox.Text;
                        if (registerMode)
                        {
                            var cfg = await Task.Run(() => betaClient.FetchSiteConfig(srv));
                            if (dlg.IsDisposed) return;
                            if (cfg.EmailVerificationRequired)
                            {
                                string clean = betaClient.NormalizeBaseUrl(srv);
                                try { Process.Start(clean + "/register.html"); } catch { }
                                lblUpdBanner.ForeColor = BrandPurple;
                                lblUpdBanner.Text = "已打开官网邮箱验证码注册页";
                                infoBox.Text = "该服务器要求邮箱验证码，已为你打开官网注册页。\r\n完成注册后请回到这里直接登录即可激活官方中转。";
                                return;
                            }
                            session = await Task.Run(() => betaClient.Register(srv, mail, pwd, "", ""));
                            if (dlg.IsDisposed) return;
                            pwdBox.Text = "";
                            registerMode = false;
                            string syncLine = await syncRelayAndHeartbeat();
                            if (dlg.IsDisposed) return;
                            busy = false;
                            await runUpdateCheck();
                            if (!dlg.IsDisposed && !String.IsNullOrEmpty(syncLine)) infoBox.Text = "注册并登录成功！" + syncLine + "\r\n\r\n" + infoBox.Text;
                            return;
                        }
                        else
                        {
                            PortalBetaSession nextSess = null;
                            bool ok = await Task.Run(() => betaClient.Login(srv, mail, pwd, code, out nextSess));
                            if (dlg.IsDisposed) return;
                            if (!ok)
                            {
                                needTotpInput = true;
                                lblUpdBanner.ForeColor = BrandPurple;
                                lblUpdBanner.Text = "需要 6 位二次验证动态码";
                                infoBox.Text = "该账号启用了二次验证，请在上方输入 6 位验证器动态码后重新点击登录。";
                                return;
                            }
                            session = nextSess;
                            pwdBox.Text = "";
                            totpBox.Text = "";
                            needTotpInput = false;
                            string syncLine = await syncRelayAndHeartbeat();
                            if (dlg.IsDisposed) return;
                            busy = false;
                            await runUpdateCheck();
                            if (!dlg.IsDisposed && !String.IsNullOrEmpty(syncLine)) infoBox.Text = "登录成功！" + syncLine + "\r\n\r\n" + infoBox.Text;
                            return;
                        }
                    }
                    catch (Exception ex)
                    {
                        if (!dlg.IsDisposed)
                        {
                            lblUpdBanner.ForeColor = DangerRed;
                            lblUpdBanner.Text = registerMode ? "注册失败" : "登录失败";
                            infoBox.Text = ex.Message;
                        }
                    }
                    finally
                    {
                        busy = false;
                        if (!dlg.IsDisposed) refreshUi();
                    }
                };

                btnApply.Click += async delegate {
                    if (busy) return;
                    busy = true; refreshUi();
                    lblUpdBanner.ForeColor = BrandPurple;
                    lblUpdBanner.Text = "正在向管理员提交内测申请…";
                    try
                    {
                        string reason = reasonBox.Text;
                        string osInfo = "Windows " + Environment.OSVersion.Version.ToString() + " (" + Environment.MachineName + ")";
                        latestApp = await Task.Run(() => betaClient.ApplyForBeta("windows", osInfo, reason));
                        if (dlg.IsDisposed) return;
                        reasonBox.Text = "";
                        lblUpdBanner.ForeColor = Emerald;
                        lblUpdBanner.Text = "✓ 内测申请已提交，等待管理员审批发放";
                        infoBox.Text = "申请已提交！管理员在后台批准并发送 Windows 内测包后，点右上角「检查更新」即可一键升级。" + formatAppNote();
                    }
                    catch (Exception ex)
                    {
                        if (!dlg.IsDisposed)
                        {
                            lblUpdBanner.ForeColor = DangerRed;
                            lblUpdBanner.Text = "提交申请失败";
                            infoBox.Text = ex.Message;
                        }
                    }
                    finally { busy = false; if (!dlg.IsDisposed) refreshUi(); }
                };

                btnCheckUpd.Click += async delegate { await runUpdateCheck(); };

                btnInstallUpd.Click += async delegate {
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
                    lblUpdBanner.ForeColor = BrandPurple;
                    lblUpdBanner.Text = "正在下载 " + label + " 并校验 SHA-256…";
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
                            lblUpdBanner.Text = "正在静默覆盖并重启到 " + label + "…";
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
                                    lblUpdBanner.ForeColor = Emerald;
                                    lblUpdBanner.Text = "✓ 更新包已保存到本机";
                                    infoBox.Text = label + " 已通过 SHA-256 校验并保存到：\r\n" + picker.FileName;
                                }
                                else
                                {
                                    try { if (File.Exists(tempZip)) File.Delete(tempZip); } catch { }
                                    lblUpdBanner.Text = "已取消保存";
                                }
                            }
                        }
                        else
                        {
                            try { if (File.Exists(tempZip)) File.Delete(tempZip); } catch { }
                            lblUpdBanner.Text = "已取消本次更新";
                        }
                    }
                    catch (Exception ex)
                    {
                        try { if (File.Exists(tempZip)) File.Delete(tempZip); } catch { }
                        if (!dlg.IsDisposed)
                        {
                            lblUpdBanner.ForeColor = DangerRed;
                            lblUpdBanner.Text = "下载或自动更新失败";
                            infoBox.Text = ex.Message;
                        }
                    }
                    finally { busy = false; if (!dlg.IsDisposed) refreshUi(); }
                };

                btnLogout.Click += async delegate {
                    if (busy) return;
                    busy = true; refreshUi();
                    try
                    {
                        await Task.Run(() => betaClient.Logout());
                        PortalRelayTicketManager.Clear();
                        if (app.TunnelPrefs != null)
                        {
                            app.TunnelPrefs.RelayPool.Nodes = RelayNodePool.CreateDefaultNodes();
                            app.TunnelPrefs.Save();
                        }
                        if (dlg.IsDisposed) return;
                        session = betaClient.LoadSession();
                        latestBeta = null;
                        latestApp = null;
                        lblUpdBanner.ForeColor = InkMuted;
                        lblUpdBanner.Text = "已退出账号（仍可随时检查官网正式版更新）";
                    }
                    finally { busy = false; if (!dlg.IsDisposed) refreshUi(); }
                };

                refreshUi();
                dlg.Shown += async delegate {
                    dlg.ActiveControl = btnClose;
                    await runUpdateCheck();
                };
                dlg.ShowDialog(app);
            }
        }

        private void SyncAccountSidebarUi()
        {
            if (sidebarAccountMeta == null || btnSidebarAccount == null) return;
            try
            {
                var sess = new PortalBetaClient().LoadSession();
                if (sess != null && sess.IsSignedIn)
                {
                    bool isAdmin = String.Equals(sess.Role, "admin", StringComparison.OrdinalIgnoreCase);
                    string tag = isAdmin ? "管理员" : (sess.IsBetaEligible ? "内测" : "已登录");
                    sidebarAccountMeta.Text = "● " + tag + " · " + sess.Email;
                    sidebarAccountMeta.ForeColor = Emerald;
                    btnSidebarAccount.Text = "账号与内测更新";
                    if (btnNetAccountLogin != null) btnNetAccountLogin.Text = "账号(" + tag + ") / 更新";
                }
                else
                {
                    sidebarAccountMeta.Text = "○ 未登录胖嘟账号";
                    sidebarAccountMeta.ForeColor = InkMuted;
                    btnSidebarAccount.Text = "登录账号 / 内测更新";
                    if (btnNetAccountLogin != null) btnNetAccountLogin.Text = "登录账号 / 更新";
                }
            }
            catch { }
        }

        private void OnTick()
        {
            if (IsDisposed) return;
            // Silently absorb any legacy helper popup & tray icon so only ONE Pangdu app/icon ever exists!
            var priNode = app.TunnelPrefs != null && app.TunnelPrefs.RelayPool != null ? app.TunnelPrefs.RelayPool.ActivePrimary() : null;
            NativeRemoteBridge.HideRedundantCmWindows(priNode);
            // Lightweight 10s self-healing watchdog: keep hidden 60FPS P2P/21118 host daemon alive AND sync LAN IP on Wi-Fi roam!
            if ((DateTime.UtcNow - lastHostWatchdogCheck).TotalSeconds >= 10.0)
            {
                lastHostWatchdogCheck = DateTime.UtcNow;
                var nodeSnap = priNode;
                string pwSnap = app.TunnelPrefs != null ? (app.TunnelPrefs.AccessPassword ?? "") : "";
                string codeSnap = app.TunnelIdentity != null ? PairingWindow.DeviceDigits(app.TunnelIdentity.Fingerprint) : "";
                bool autoAcceptSnap = app.TunnelPrefs == null || app.TunnelPrefs.RemoteDesktopAutoAccept;
                Task.Run(() => {
                    try
                    {
                        var ticketRes = PortalRelayTicketManager.RefreshAndSync(app.TunnelPrefs != null ? app.TunnelPrefs.RelayPool : null, force: false);
                        if (ticketRes != null && app.TunnelPrefs != null)
                        {
                            nodeSnap = app.TunnelPrefs.RelayPool.ActivePrimary();
                            app.TunnelPrefs.Save();
                            if (PangduStreamHostBridge.IsInstalled && autoAcceptSnap && pwSnap.Length >= 4)
                                PangduStreamHostBridge.EnsureRunning(codeSnap, pwSnap, nodeSnap, restartIfChanged: true);
                            try
                            {
                                if (!IsDisposed && IsHandleCreated)
                                    BeginInvoke((Action)delegate { lastRelayNodesSig = ""; SyncAll(); ProbeRelayPoolAsync(); });
                            }
                            catch { }
                        }
                        if (!String.IsNullOrEmpty(codeSnap))
                        {
                            var addrs = LanNetwork.PreferredLanAddresses();
                            var v4s = new List<string>();
                            var v6s = new List<string>();
                            for (int ai = 0; ai < addrs.Count; ai++)
                            {
                                string v = addrs[ai].Value;
                                if (v.Contains(":")) { if (v6s.Count < 6) v6s.Add(v); }
                                else { if (v4s.Count < 8) v4s.Add(v); }
                            }
                            string meshSnap = LanNetwork.BestMeshAddress();
                            string hostIdSnap = app.TunnelIdentity != null ? (app.TunnelIdentity.Fingerprint ?? "") : "";
                            PortalRelayTicketManager.ReportHeartbeatIfDue(
                                codeSnap,
                                Environment.MachineName,
                                v4s.ToArray(),
                                v6s.ToArray(),
                                meshSnap,
                                21128,
                                21120,
                                hostIdSnap,
                                WindowsRelease.CurrentName + "-b" + WindowsRelease.CurrentCode.ToString(System.Globalization.CultureInfo.InvariantCulture),
                                force: ticketRes != null);
                        }
                    }
                    catch { }
                    if (PangduStreamHostBridge.IsInstalled && autoAcceptSnap && pwSnap.Length >= 4 && !PangduStreamHostBridge.IsRunning())
                    {
                        PangduStreamHostBridge.EnsureRunning(codeSnap, pwSnap, nodeSnap, restartIfChanged: false);
                    }
                    NativeRemoteBridge.SyncLocalLanIpIfChanged(nodeSnap);
                    if (NativeRemoteBridge.IsInstalled && !NativeRemoteBridge.IsHostRunning())
                    {
                        if (pwSnap.Length >= 4) NativeRemoteBridge.SyncUnifiedPassword(pwSnap, false, nodeSnap);
                        NativeRemoteBridge.EnsureHostRunningBackground(nodeSnap);
                    }
                });
            }
            if (liveInvite != null)
            {
                long sec = (liveInvite.Remaining + 999) / 1000;
                if (liveInvite.Closed || sec <= 0)
                {
                    bool accepted = liveInvite.Accepted;
                    ClearLiveInvite();
                    if (accepted)
                    {
                        if (app.TunnelService != null) app.TunnelService.SyncRelayPolicy();
                        SyncAll();
                        RefreshLiveInvite();
                        heroCard.SetQrCaption("已配对成功 ✓ · 自动刷新");
                    }
                    else
                    {
                        RefreshLiveInvite();
                    }
                    return;
                }
                pendingPhoneId = liveInvite.Pending;
                if (pendingPhoneId != null)
                {
                    // 0-Click Auto-Approve when RequireManualPairApproval == false (default!)
                    if (app.TunnelPrefs == null || !app.TunnelPrefs.RequireManualPairApproval)
                    {
                        liveInvite.Decide(pendingPhoneId, true);
                        pendingPhoneId = null;
                        heroCard.FlashCopied("新手机已自动配对 ✓");
                    }
                    else
                    {
                        string shortId = pendingPhoneId.Substring(0, Math.Min(12, pendingPhoneId.Length));
                        approvalTitle.Text = "收到手机配对请求 · 编号 " + shortId;
                        approvalSub.Text = "核对一致后点击右侧批准（剩余 " + sec + " 秒）";
                        approvalBanner.Visible = true;
                        if (activeTab != 0) SwitchTab(0);
                    }
                }
                else
                {
                    if (approvalBanner != null && approvalBanner.Visible) approvalBanner.Visible = false;
                    heroCard.SetQrCaption("扫一扫自动配对 · " + sec + "s");
                    if (pairPageStatus != null) pairPageStatus.Text = "手机扫一扫自动配对 · 剩余 " + sec + " 秒";
                }
            }
            SyncAll();
        }

        internal void SyncAll()
        {
            if (IsDisposed || app.TunnelService == null || app.TunnelIdentity == null) return;
            var svc = app.TunnelService;
            string fp = app.TunnelIdentity.Fingerprint;
            string code = PairingWindow.DeviceDigits(fp);
            var addrs = LanNetwork.PreferredLanAddresses();
            string lanIp = addrs.Count > 0 ? addrs[0].Value : "";
            var store = PhoneTrust.Current();
            var pairedIds = store.Devices().Where(id => store.Has(id, fp)).OrderBy(x => x).ToArray();
            string accessPw = app.TunnelPrefs != null ? (app.TunnelPrefs.AccessPassword ?? "") : "";

            bool online = svc.DirectRunning || svc.RelayConnected;
            sidebarStatusBadge.Text = svc.DirectRunning && svc.RelayConnected
                ? "● 直连与跨网均在线"
                : svc.DirectRunning ? "● 同网/热点直连在线"
                : svc.RelayConnected ? "● 跨网中继在线" : "● 待开启连接";
            sidebarStatusBadge.ForeColor = online ? Emerald : Amber;
            sidebarStatusBadge.BackColor = online ? EmeraldBg : AmberBg;

            sidebarPairedSummary.Text = pairedIds.Length > 0
                ? "已授权 " + pairedIds.Length + " 台手机\n同网/跨网随时连"
                : "尚未配对手机\n扫码或输密码直连";

            heroCard.UpdateState(
                code,
                accessPw,
                showPasswordPlain,
                lanIp.Length > 0 ? lanIp + ":" + svc.BoundPort : "等待局域网",
                svc.DirectRunning,
                svc.RelayConnected,
                svc.RelayEnabled,
                pairedIds.Length
            );

            // Sync Saved Remote Peers list (Tab 1)
            if (savedPeersList != null && app.TunnelPrefs != null)
            {
                var lines = app.TunnelPrefs.RemotePeers.Select(p =>
                    (p.Name.Length > 0 ? p.Name : p.Host) +
                    (p.DeviceCode.Length == 9 ? "  [" + p.DeviceCode + "]" : "") +
                    (p.Host.Length > 0 ? "  · " + p.Host : "")
                ).ToArray();
                if (savedPeersList.Items.Count != lines.Length || !lines.SequenceEqual(savedPeersList.Items.Cast<string>()))
                {
                    int keep = savedPeersList.SelectedIndex;
                    savedPeersList.BeginUpdate();
                    savedPeersList.Items.Clear();
                    foreach (var l in lines) savedPeersList.Items.Add(l);
                    if (keep >= 0 && keep < lines.Length) savedPeersList.SelectedIndex = keep;
                    savedPeersList.EndUpdate();
                }
                if (savedPeersEmptyLabel != null) savedPeersEmptyLabel.Visible = lines.Length == 0;
            }

            // Network page sync (Tab 3 — matches desktop.html 1:1!)
            netDirectLabel.Text = svc.DirectRunning
                ? "优先 IPv4 直连加速（同网 + 公网 IPv4 UDP 打洞 · 端口 " + svc.BoundPort + "）"
                : "优先 IPv4 直连加速（当前已暂停）";
            netDirectLabel.ForeColor = InkDark;
            string addrList = addrs.Count > 0
                ? "已就绪网卡：" + String.Join("  ·  ", addrs.Take(3).Select(a => a.Value + " (" + a.Label + ")"))
                : "当前未检测到可用局域网或热点网卡";
            if (LanNetwork.HasProxyVirtualAdapter()) addrList += "  ·  已自动避开虚拟网卡";
            netAdaptersLabel.Text = addrList;
            if (toggleDirectSwitch != null) toggleDirectSwitch.Checked = svc.DirectRunning;

            netRelayLabel.Text = svc.RelayConnected ? "● 跨网盲密文中继在线 · 自动同步手机" : svc.RelayEnabled ? "◌ " + svc.RelayStatus : "○ 跨网中继未开启";
            netRelayLabel.ForeColor = svc.RelayConnected ? Emerald : svc.RelayEnabled ? Amber : InkMuted;
            if (toggleRelaySwitch != null) toggleRelaySwitch.Checked = svc.RelayEnabled;
            if (!relayUrlInput.Focused && String.IsNullOrEmpty(relayUrlInput.Text))
                relayUrlInput.Text = app.TunnelPrefs.RelayUrl.Length > 0 ? app.TunnelPrefs.RelayUrl : TunnelPreferences.DefaultRelayHint;
            if (accessPasswordEdit != null && !accessPasswordEdit.Focused && accessPasswordEdit.Text != accessPw)
                accessPasswordEdit.Text = accessPw;

            if (routeBanner != null && app.TunnelPrefs != null)
            {
                var pri = app.TunnelPrefs.RelayPool.ActivePrimary();
                string priLabel = pri != null
                    ? (pri.LastPingMs > 0 ? "3. 首选承接 · " + pri.LastPingMs + " ms" : "3. 首选承接 · " + pri.Region)
                    : "3. 首选承接 · SG";
                routeBanner.UpdateState(lanIp.Length > 0 ? lanIp : "127.0.0.1", svc.DirectRunning, svc.RelayConnected, priLabel);
            }

            if (netPairedHeader != null && !netPairedHeader.IsDisposed)
                netPairedHeader.Text = "已授权手机白名单（" + pairedIds.Length + " 台）";
            if (pairedPhonesFlow != null && !pairedPhonesFlow.IsDisposed)
                SyncPairedPhoneCards(pairedIds);

            // AI Commander + Multi-Instance Worker Matrix sync (Tab 2)
            var hub = app.AiControl;
            var prefs = app.TunnelPrefs;
            if (hub != null && prefs != null)
            {
                bool aiOn = hub.AiTerminalEnabled;
                int runningJobs = hub.ActiveJobCount + hub.LiveAgents.RunningCount;
                if (aiMasterStatus != null)
                {
                    aiMasterStatus.Text = !aiOn
                        ? "○ AI 权限已暂停"
                        : runningJobs > 0
                            ? "● 运行中 · " + runningJobs + " 个终端"
                            : "● AI 总指挥就绪";
                    aiMasterStatus.ForeColor = !aiOn ? DangerRed : runningJobs > 0 ? Amber : Emerald;
                }
                if (btnCommanderConfig != null) btnCommanderConfig.Text = "总指挥：" + prefs.Commander.BadgeText() + " ▾";
                if (btnAiMasterToggle != null) btnAiMasterToggle.Text = aiOn ? "暂停 AI" : "开启 AI";
                if (btnAiKillAll != null) btnAiKillAll.Enabled = runningJobs > 0;
                if (btnAgentPermMode != null)
                {
                    string am = TunnelPreferences.NormalizeAgentPermission(prefs.AgentPermissionMode);
                    btnAgentPermMode.Text = "Agent：" + (am == "full" ? "全权" : am == "readonly" ? "只读" : "工作区") + " ↻";
                }
                if (btnActiveWorkspace != null)
                {
                    string curWs = CurrentWorkspaceDir();
                    string leaf = Path.GetFileName(curWs.TrimEnd('\\'));
                    if (String.IsNullOrEmpty(leaf)) leaf = curWs;
                    if (leaf.Length > 14) leaf = leaf.Substring(0, 13) + "…";
                    btnActiveWorkspace.Text = "目录：" + leaf + " ▾";
                }

                SyncCommanderFeed(hub);
                SyncLiveTerminalTabs(hub);

                // Relay Pool modern stacked cards sync (Tab 3)
                SyncRelayNodeCards(prefs);

                // Unified Native 60FPS Host status sync (Zero duplicate second 9-digit ID shown to user!)
                bool streamInstalled = PangduStreamHostBridge.IsInstalled;
                bool streamRunning = PangduStreamHostBridge.IsRunning();
                bool nativeInstalled = streamInstalled || NativeRemoteBridge.IsInstalled;
                bool nativeRunning = streamRunning || NativeRemoteBridge.IsHostRunning();
                if (nativeHostIdLabel != null)
                    nativeHostIdLabel.Text = streamInstalled
                        ? "本机 60FPS 纯自研内核 (PangduStream)：" + (streamRunning ? "● 后台运行中 · 共用首页设备码与密码" : "○ 待命中")
                        : nativeInstalled
                            ? "本机 60FPS 被控内核：" + (nativeRunning ? "● 后台运行中 · 共用首页设备码与密码" : "○ 待命中")
                            : "本机 60FPS 被控内核：未检测到内置运行库";
                if (nativeEngineStatusLabel != null)
                {
                    nativeEngineStatusLabel.Text = streamInstalled
                        ? "● 100% 原创 DXGI+硬编 H.264 60FPS 引擎，共用首页密码；手机点「60FPS 远控」自动免同意秒进。"
                        : nativeInstalled
                            ? "● 与首页连接密码完全合一，无需另开软件或重复设密码；手机点「60FPS 远控」自动免同意秒进。"
                            : "请使用完整桌面包（需包含内置 .runtime\\stream 运行库）。";
                    nativeEngineStatusLabel.ForeColor = nativeInstalled ? Emerald : DangerRed;
                }

                if (tileDesktop != null)
                {
                    var pNode = prefs.RelayPool.ActivePrimary();
                    tileDesktop.Subtitle = "当前首选：" + (pNode != null ? pNode.Name : "新加坡") + " · 连接中绝不中途切换";
                }
                if (tileTerminal != null)
                    tileTerminal.Subtitle = runningJobs > 0
                        ? "正在并发运行 " + runningJobs + " 个多开终端 · 点此查看或指挥"
                        : "总指挥 (" + prefs.Commander.BadgeText() + ") · 支持多开与原生续聊";
                if (tilePeer != null)
                    tilePeer.Subtitle = (nativeRunning ? "● 本机 60FPS 已就绪" : "本机 60FPS 待命中") +
                        (discoveredLanPeers.Count > 0 ? " · 局域网发现 " + discoveredLanPeers.Count + " 台电脑" : " · 也可连另一台电脑");
            }

            var screens = Screen.AllScreens;
            if (monitorsListLabel != null)
                monitorsListLabel.Text = "显示器（" + screens.Length + " 块）：" +
                    String.Join("  |  ", screens.Select((sc, idx) =>
                        "屏" + (idx + 1) + " " + sc.Bounds.Width + "×" + sc.Bounds.Height + (sc.Primary ? "(主)" : "")));

            if (btnStartupToggle != null) btnStartupToggle.Text = app.StartupLabelText;
            if (btnAutoPairToggle != null && app.TunnelPrefs != null)
                btnAutoPairToggle.Text = app.TunnelPrefs.RequireManualPairApproval ? "扫码配对：需手动批准" : "扫码配对：0点击自动通过";
        }

        private void SyncRelayNodeCards(TunnelPreferences prefs)
        {
            if (relayNodesFlow == null || prefs == null) return;
            var nodes = prefs.RelayPool.Nodes;
            string sig = String.Join("|", nodes.Select(n => n.Id + ":" + n.IsPrimary + ":" + n.Enabled + ":" + n.LastPingMs + ":" + n.LastStatus));
            if (sig == lastRelayNodesSig) return;
            lastRelayNodesSig = sig;

            int cardW = Math.Max(S(280), relayNodesFlow.ClientSize.Width - S(18));
            relayNodesFlow.SuspendLayout();
            relayNodesFlow.Controls.Clear();
            foreach (var item in nodes)
            {
                var node = item;
                var card = new RoundedPanel(S(13), Color.White, node.IsPrimary ? Color.FromArgb(196, 182, 248) : BorderSubtle) {
                    Width = cardW, Height = S(84), Margin = new Padding(0, 0, 0, S(8)), Padding = new Padding(S(14), S(10), S(12), S(8))
                };
                int rightW = S(56) + ((!node.IsPrimary && node.Enabled) ? S(76) : 0) + (!node.BuiltIn ? S(34) : 0);
                var grid = CreateTwoColGrid(rightW);

                var left = new Panel { Dock = DockStyle.Fill, BackColor = Color.White };
                var topLine = new FlowLayoutPanel { Dock = DockStyle.Top, Height = S(25), FlowDirection = FlowDirection.LeftToRight, WrapContents = false, BackColor = Color.White };
                topLine.Controls.Add(new Label {
                    AutoSize = true, Font = UiFont(11.6f, true),
                    ForeColor = node.Enabled ? Emerald : InkMuted,
                    Text = "●", Margin = new Padding(0, S(1), S(4), 0)
                });
                topLine.Controls.Add(new Label {
                    AutoSize = true, Font = UiFont(11.8f, true), ForeColor = InkDark,
                    Text = node.Name, Margin = new Padding(0, S(1), S(6), 0)
                });
                var roleTag = new Label {
                    AutoSize = true, Font = UiFont(9.6f, true),
                    ForeColor = node.IsPrimary ? BrandPurple : Emerald,
                    BackColor = node.IsPrimary ? BrandPurpleLight : EmeraldBg,
                    Text = node.IsPrimary ? " 首选主节点 " : " 热备承接 ",
                    Padding = new Padding(S(3), S(2), S(3), S(2)),
                    Margin = new Padding(0, S(2), S(5), 0)
                };
                RoundRegion(roleTag, S(6));
                topLine.Controls.Add(roleTag);

                string pingTxt = node.LastPingMs > 0 ? (" 实测 " + node.LastPingMs + " ms ") : (node.LastStatus.IndexOf("不可达", StringComparison.Ordinal) >= 0 ? " 暂不可达 " : " 待测速 ");
                var pingTag = new Label {
                    AutoSize = true, Font = UiFont(9.4f, false, "Consolas"),
                    ForeColor = node.LastPingMs > 0 ? (node.LastPingMs < 200 ? Emerald : InkMuted) : (node.LastStatus.IndexOf("不可达", StringComparison.Ordinal) >= 0 ? DangerRed : InkMuted),
                    BackColor = node.LastPingMs > 0 && node.LastPingMs < 200 ? EmeraldBg : Color.FromArgb(242, 241, 248),
                    Text = pingTxt, Padding = new Padding(S(3), S(2), S(3), S(2)),
                    Margin = new Padding(0, S(2), 0, 0)
                };
                RoundRegion(pingTag, S(6));
                topLine.Controls.Add(pingTag);

                bool isOfficialMasked = node.BuiltIn
                    || String.Equals(node.Id, "official", StringComparison.OrdinalIgnoreCase)
                    || String.Equals(node.Region, "OFFICIAL", StringComparison.OrdinalIgnoreCase);
                string subText = isOfficialMasked
                    ? (String.IsNullOrWhiteSpace(node.IdServer)
                        ? "请先登录胖嘟邮箱账号以自动下发官方中转与信令通道"
                        : "官方加密通道（已鉴权 · 隐藏节点地址 · 优先 IPv6/局域网直连）")
                    : ("P2P: " + node.IdServer + "  ·  视频中继: " + node.RelayServer);
                var subLine = new Label {
                    Dock = DockStyle.Bottom, Height = S(20), Font = UiFont(10.2f, false, "Consolas"), ForeColor = InkMuted, AutoEllipsis = true,
                    Text = subText
                };
                bool unreachable = node.LastPingMs <= 0 && node.LastStatus.IndexOf("不可达", StringComparison.Ordinal) >= 0;
                string regionPrefix = String.Equals(node.Region, "OFFICIAL", StringComparison.OrdinalIgnoreCase)
                    ? "官方加密通道 · "
                    : (node.Region + " 区域 · ");
                var descLine = new Label {
                    Dock = DockStyle.Fill, Font = UiFont(10.4f), ForeColor = !node.Enabled || unreachable ? DangerRed : InkMuted, AutoEllipsis = true,
                    Text = node.Enabled ? (regionPrefix + (String.IsNullOrWhiteSpace(node.LastStatus) ? "待实测真实转发延迟" : node.LastStatus)) : "已停用（点击右侧开关重新启用）"
                };
                left.Controls.Add(descLine);
                left.Controls.Add(subLine);
                left.Controls.Add(topLine);

                var right = new FlowLayoutPanel {
                    Dock = DockStyle.Fill, FlowDirection = FlowDirection.RightToLeft, WrapContents = false,
                    BackColor = Color.White, Padding = new Padding(0, S(14), 0, 0)
                };
                if (!node.BuiltIn)
                {
                    var btnX = new CrispButton(scale, false) { Size = new Size(S(28), S(28)), Text = "×", Margin = new Padding(S(6), 0, 0, 0) };
                    btnX.AccentForeColor = DangerRed;
                    btnX.Click += delegate { RemoveRelayNode(node.Id); };
                    right.Controls.Add(btnX);
                }
                var sw = new CrispToggle(scale) { Checked = node.Enabled, Margin = new Padding(S(6), S(2), 0, 0) };
                sw.Toggled += delegate { ToggleRelayNodeEnabled(node.Id); };
                right.Controls.Add(sw);
                if (!node.IsPrimary && node.Enabled)
                {
                    var btnPri = new CrispButton(scale, false) { Size = new Size(S(74), S(28)), Text = "设为首选" };
                    btnPri.Click += delegate { SetRelayNodePrimary(node.Id); };
                    right.Controls.Add(btnPri);
                }

                grid.Controls.Add(left, 0, 0);
                grid.Controls.Add(right, 1, 0);
                card.Controls.Add(grid);
                relayNodesFlow.Controls.Add(card);
            }
            relayNodesFlow.ResumeLayout();
        }

        private void SyncPairedPhoneCards(string[] pairedIds)
        {
            if (pairedPhonesFlow == null) return;
            string sig = String.Join("|", pairedIds);
            if (sig == lastPairedPhonesSig) return;
            lastPairedPhonesSig = sig;

            int cardW = Math.Max(S(200), pairedPhonesFlow.ClientSize.Width - S(18));
            pairedPhonesFlow.SuspendLayout();
            pairedPhonesFlow.Controls.Clear();
            if (pairedIds.Length == 0)
            {
                pairedPhonesFlow.Controls.Add(new Label {
                    Width = cardW, Height = S(110), Font = UiFont(11.4f), ForeColor = InkMuted,
                    TextAlign = ContentAlignment.MiddleCenter,
                    Text = "暂无已授权手机\n用手机扫首页二维码或输统一密码即可自动授权"
                });
            }
            else
            {
                foreach (var rawId in pairedIds)
                {
                    string phoneId = rawId;
                    string shortId = phoneId.Length > 22
                        ? phoneId.Substring(0, 12) + " … " + phoneId.Substring(phoneId.Length - 8)
                        : phoneId;
                    var card = new RoundedPanel(S(11), Color.FromArgb(248, 248, 252), Color.FromArgb(234, 232, 244)) {
                        Width = cardW, Height = S(64), Margin = new Padding(0, 0, 0, S(8)), Padding = new Padding(S(12), S(9), S(10), S(9))
                    };
                    var g = CreateTwoColGrid(S(88));
                    var left = new Panel { Dock = DockStyle.Fill, BackColor = Color.FromArgb(248, 248, 252) };
                    left.Controls.Add(new Label {
                        Dock = DockStyle.Bottom, Height = S(20), Font = UiFont(10.4f, false, "Consolas"), ForeColor = InkMuted, AutoEllipsis = true,
                        Text = shortId
                    });
                    left.Controls.Add(new Label {
                        Dock = DockStyle.Top, Height = S(22), Font = UiFont(11.6f, true), ForeColor = InkDark, AutoEllipsis = true,
                        Text = "● 已授权胖嘟手机（免确认直连）"
                    });
                    var btnRev = new CrispButton(scale, false) { Size = new Size(S(78), S(28)), Text = "撤销授权", Location = new Point(S(6), S(8)) };
                    btnRev.AccentForeColor = DangerRed;
                    btnRev.Click += delegate { RevokePhone(phoneId); };
                    var right = new Panel { Dock = DockStyle.Fill, BackColor = Color.FromArgb(248, 248, 252) };
                    right.Controls.Add(btnRev);
                    g.Controls.Add(left, 0, 0);
                    g.Controls.Add(right, 1, 0);
                    card.Controls.Add(g);
                    pairedPhonesFlow.Controls.Add(card);
                }
            }
            pairedPhonesFlow.ResumeLayout();
        }

        private void SyncCommanderFeed(AiControlHub hub)
        {
            if (commanderFeedFlow == null) return;
            var msgs = hub.Commander.SnapshotMessages();
            string sig = String.Join("|", msgs.Select(m => m.Id + ":" + (m.Text ?? "").Length + ":" + String.Join(",", m.FeedbackCards.Select(c => c.State))));
            if (sig == lastCommanderSignature) return;
            lastCommanderSignature = sig;

            int cardW = Math.Max(S(200), commanderFeedFlow.ClientSize.Width - S(24));
            commanderFeedFlow.SuspendLayout();
            commanderFeedFlow.Controls.Clear();
            foreach (var m in msgs.Skip(Math.Max(0, msgs.Length - 14)))
            {
                var box = new RoundedPanel(S(10), m.Role == "user" ? BrandPurpleLight : Color.White, BorderSubtle) {
                    Width = cardW, AutoSize = true, Margin = new Padding(0, 0, 0, S(6)), Padding = new Padding(S(8))
                };
                var stack = new FlowLayoutPanel { Dock = DockStyle.Fill, FlowDirection = FlowDirection.TopDown, WrapContents = false, AutoSize = true, BackColor = Color.Transparent };
                stack.Controls.Add(new Label {
                    AutoSize = true, MaximumSize = new Size(cardW - S(20), 0),
                    Font = UiFont(10.6f, m.Role == "user"), ForeColor = m.Role == "user" ? BrandPurple : InkDark,
                    Text = (m.Role == "user" ? "我：" : "总指挥：") + m.Text
                });
                foreach (var fc in m.FeedbackCards)
                {
                    var card = fc;
                    var fBox = new Panel {
                        Width = cardW - S(22), AutoSize = true, Padding = new Padding(S(6)),
                        BackColor = card.State == "wait" ? AmberBg : EmeraldBg, Margin = new Padding(0, S(4), 0, 0)
                    };
                    var fStack = new FlowLayoutPanel { Dock = DockStyle.Fill, FlowDirection = FlowDirection.TopDown, WrapContents = false, AutoSize = true, BackColor = Color.Transparent };
                    fStack.Controls.Add(new Label {
                        AutoSize = true, MaximumSize = new Size(cardW - S(36), 0), Font = UiFont(10.2f, true),
                        ForeColor = card.State == "wait" ? Amber : Emerald, Text = card.Title
                    });
                    if (!String.IsNullOrEmpty(card.NativeResumeCmd))
                    {
                        fStack.Controls.Add(new Label {
                            AutoSize = true, MaximumSize = new Size(cardW - S(36), 0), Font = UiFont(9.2f, false, "Consolas"),
                            ForeColor = InkMuted, Text = "续聊：" + card.NativeResumeCmd
                        });
                    }
                    var fBtns = new FlowLayoutPanel { AutoSize = true, FlowDirection = FlowDirection.LeftToRight, WrapContents = true, BackColor = Color.Transparent, Margin = new Padding(0, S(4), 0, 0) };
                    if (card.State == "wait")
                    {
                        var bYes = new CrispButton(scale, true) { Size = new Size(S(74), S(22)), Text = "✓ 同意 y", Margin = new Padding(0, 0, S(4), 0) };
                        bYes.Click += delegate { hub.Commander.ReplyFeedback(card.SessionId, true); SyncAll(); };
                        var bNo = new CrispButton(scale, false) { Size = new Size(S(64), S(22)), Text = "✕ 拒绝", Margin = new Padding(0, 0, S(4), 0) };
                        bNo.AccentForeColor = DangerRed;
                        bNo.Click += delegate { hub.Commander.ReplyFeedback(card.SessionId, false); SyncAll(); };
                        fBtns.Controls.AddRange(new Control[] { bYes, bNo });
                    }
                    var bFocus = new CrispButton(scale, false) { Size = new Size(S(56), S(22)), Text = "聚焦", Margin = new Padding(0, 0, S(4), 0) };
                    bFocus.Click += delegate { selectedLiveSessionId = card.SessionId; lastTabsSignature = ""; lastTermRenderSignature = ""; SyncAll(); };
                    fBtns.Controls.Add(bFocus);
                    if (!String.IsNullOrEmpty(card.NativeResumeCmd))
                    {
                        var bRes = new CrispButton(scale, false) { Size = new Size(S(76), S(22)), Text = "↗ 本机续聊" };
                        bRes.Click += delegate { Clipboard.SetText(card.NativeResumeCmd); MessageBox.Show(app, "已复制续聊命令，在桌面任意终端粘贴即可无缝接着聊：\n\n" + card.NativeResumeCmd, "桌面原生续聊"); };
                        fBtns.Controls.Add(bRes);
                    }
                    fStack.Controls.Add(fBtns);
                    fBox.Controls.Add(fStack);
                    stack.Controls.Add(fBox);
                }
                box.Controls.Add(stack);
                commanderFeedFlow.Controls.Add(box);
            }
            commanderFeedFlow.ResumeLayout();
            if (commanderFeedFlow.Controls.Count > 0)
                commanderFeedFlow.ScrollControlIntoView(commanderFeedFlow.Controls[commanderFeedFlow.Controls.Count - 1]);
        }

        private void SyncLiveTerminalTabs(AiControlHub hub)
        {
            if (liveSessionTabsFlow == null || workerGridHost == null) return;
            var liveList = hub.LiveAgents.Snapshot();
            if (!String.IsNullOrEmpty(selectedLiveSessionId) && !liveList.Any(s => s.Id == selectedLiveSessionId))
                selectedLiveSessionId = "";

            string sig = selectedLiveSessionId + "|" + workerSplitCount + "|" + String.Join(",", liveList.Select(s => s.Id + ":" + s.State));
            if (sig != lastTabsSignature)
            {
                lastTabsSignature = sig;
                liveSessionTabsFlow.SuspendLayout();
                liveSessionTabsFlow.Controls.Clear();

                int availW = Math.Max(S(240), liveSessionTabsFlow.ClientSize.Width);
                int usedW = 0;

                var sumTab = new CrispButton(scale, String.IsNullOrEmpty(selectedLiveSessionId)) {
                    Size = new Size(S(58), S(28)), Text = "总览", Margin = new Padding(0, 0, S(5), 0)
                };
                sumTab.Click += delegate { selectedLiveSessionId = ""; lastTabsSignature = ""; lastTermRenderSignature = ""; SyncAll(); };
                liveSessionTabsFlow.Controls.Add(sumTab);
                usedW += S(63);

                // Ensure selected session is ALWAYS visible first right beside 总览
                var ordered = liveList.ToList();
                if (!String.IsNullOrEmpty(selectedLiveSessionId))
                {
                    int idx = ordered.FindIndex(x => x.Id == selectedLiveSessionId);
                    if (idx > 0)
                    {
                        var chosen = ordered[idx];
                        ordered.RemoveAt(idx);
                        ordered.Insert(0, chosen);
                    }
                }

                foreach (var s in ordered.Take(8))
                {
                    var sess = s;
                    bool sel = sess.Id == selectedLiveSessionId;
                    string dot = sess.State == "running" ? "● " : sess.State == "done" ? "✓ " : "■ ";
                    string txt = dot + sess.Label;
                    int pillW = Math.Max(S(70), Math.Min(S(104), TextRenderer.MeasureText(txt, UiFont(11.2f, true)).Width + S(16)));
                    if (usedW + pillW > availW - S(2)) break;
                    var tb = new CrispButton(scale, sel) {
                        Size = new Size(pillW, S(28)),
                        Text = txt,
                        Margin = new Padding(0, 0, S(4), 0)
                    };
                    if (!sel && sess.State == "running") tb.AccentForeColor = Emerald;
                    tb.Click += delegate { selectedLiveSessionId = sess.Id; lastTabsSignature = ""; lastTermRenderSignature = ""; lastLiveOutputLen = -1; SyncAll(); };
                    liveSessionTabsFlow.Controls.Add(tb);
                    usedW += pillW + S(4);
                }
                liveSessionTabsFlow.ResumeLayout();
            }

            if (btnCopyResumeQuick != null)
            {
                var curS = !String.IsNullOrEmpty(selectedLiveSessionId) ? hub.LiveAgents.Find(selectedLiveSessionId) : null;
                btnCopyResumeQuick.Visible = curS != null && !String.IsNullOrEmpty(curS.ResumeCommand);
            }

            // Multi-pane 2-split / 4-quad monitoring when >1 sessions exist and split mode > 1
            if (workerSplitCount > 1 && liveList.Length > 0)
            {
                var panes = liveList.Take(workerSplitCount).ToArray();
                string mSig = "grid:" + workerSplitCount + ":" + String.Join(",", panes.Select(p => p.Id + ":" + p.State + ":" + p.Snapshot(64000).Length));
                if (mSig != lastTermRenderSignature)
                {
                    lastTermRenderSignature = mSig;
                    workerGridHost.SuspendLayout();
                    workerGridHost.Controls.Clear();
                    var grid = new TableLayoutPanel { Dock = DockStyle.Fill, BackColor = Color.FromArgb(30, 29, 46), ColumnCount = 2, RowCount = workerSplitCount == 4 ? 2 : 1 };
                    grid.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 50f));
                    grid.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 50f));
                    if (workerSplitCount == 4) { grid.RowStyles.Add(new RowStyle(SizeType.Percent, 50f)); grid.RowStyles.Add(new RowStyle(SizeType.Percent, 50f)); }
                    else grid.RowStyles.Add(new RowStyle(SizeType.Percent, 100f));

                    for (int i = 0; i < panes.Length; i++)
                    {
                        var pSess = panes[i];
                        var pCard = new Panel { Dock = DockStyle.Fill, BackColor = TermBg, Margin = new Padding(2) };
                        var pTop = new Panel { Dock = DockStyle.Top, Height = S(24), BackColor = Color.FromArgb(26, 25, 42), Padding = new Padding(S(6), 0, S(4), 0) };
                        var pLbl = new Label { Dock = DockStyle.Fill, Font = UiFont(10f, true), ForeColor = pSess.State == "running" ? Color.FromArgb(132, 245, 198) : Color.FromArgb(200, 200, 220), TextAlign = ContentAlignment.MiddleLeft, Text = pSess.Label + " · " + pSess.NativeSessionId };
                        var pRes = new Button { Dock = DockStyle.Right, Width = S(58), FlatStyle = FlatStyle.Flat, BackColor = Color.FromArgb(46, 42, 74), ForeColor = Color.FromArgb(165, 180, 252), Font = UiFont(9f), Text = "续聊" };
                        pRes.FlatAppearance.BorderSize = 0;
                        pRes.Click += delegate { if (!String.IsNullOrEmpty(pSess.ResumeCommand)) { Clipboard.SetText(pSess.ResumeCommand); MessageBox.Show(app, "已复制续聊命令：\n" + pSess.ResumeCommand, "本机续聊"); } };
                        pTop.Controls.Add(pLbl);
                        pTop.Controls.Add(pRes);
                        var pOut = new TextBox {
                            Dock = DockStyle.Fill, Multiline = true, ReadOnly = true, ScrollBars = ScrollBars.Vertical,
                            BackColor = TermBg, ForeColor = TermFg, Font = UiFont(10.2f, false, "Consolas"), BorderStyle = BorderStyle.None,
                            Text = pSess.Snapshot(32000).Replace("\n", "\r\n")
                        };
                        pOut.SelectionStart = pOut.Text.Length;
                        pOut.ScrollToCaret();
                        pCard.Controls.Add(pOut);
                        pCard.Controls.Add(pTop);
                        grid.Controls.Add(pCard, i % 2, i / 2);
                    }
                    workerGridHost.Controls.Add(grid);
                    workerGridHost.ResumeLayout();
                }
                liveTermHeader.Text = "正在 " + (workerSplitCount == 4 ? "4宫格" : "2分屏") + " 并发监控 " + panes.Length + " 个多开终端（点每个终端右上「续聊」复制原生 --resume 命令）";
                btnPopoutTerm.Enabled = !String.IsNullOrEmpty(selectedLiveSessionId);
                btnStopSelectedTerm.Enabled = !String.IsNullOrEmpty(selectedLiveSessionId);
                return;
            }

            if (workerGridHost.Controls.Count != 1 || workerGridHost.Controls[0] != liveTermOutput)
            {
                workerGridHost.SuspendLayout();
                workerGridHost.Controls.Clear();
                workerGridHost.Controls.Add(liveTermOutput);
                workerGridHost.ResumeLayout();
            }

            if (!String.IsNullOrEmpty(selectedLiveSessionId))
            {
                var sess = hub.LiveAgents.Find(selectedLiveSessionId);
                if (sess != null)
                {
                    btnPopoutTerm.Enabled = true;
                    btnStopSelectedTerm.Enabled = sess.State == "running";
                    string stText = sess.State == "running" ? "运行中 " + sess.ElapsedSec + "s" : sess.State == "done" ? "已完成" : "已结束";
                    liveTermHeader.Text = "● [" + sess.Label + "]  " + sess.Cwd + "  ·  " + stText +
                        (sess.ResumeCommand.Length > 0 ? "  ·  续聊：" + sess.ResumeCommand : "");
                    string snap = sess.Snapshot(64000);
                    string rSig = sess.Id + ":" + snap.Length + ":" + sess.State;
                    if (rSig != lastTermRenderSignature || snap.Length != lastLiveOutputLen)
                    {
                        lastTermRenderSignature = rSig;
                        lastLiveOutputLen = snap.Length;
                        liveTermOutput.Text = snap.Length > 0 ? snap.Replace("\n", "\r\n") : "（等待 " + sess.Label + " 输出…）";
                        liveTermOutput.SelectionStart = liveTermOutput.Text.Length;
                        liveTermOutput.ScrollToCaret();
                    }
                    return;
                }
            }

            btnPopoutTerm.Enabled = false;
            btnStopSelectedTerm.Enabled = false;
            var entries = hub.SnapshotEntries();
            liveTermHeader.Text = "总览汇总（最近 " + entries.Length + " 条 · 左侧给总指挥发一句话或点「＋ 多开」即可并发执行）";
            string eSig = "sum:" + entries.Length + ":" + (entries.Length > 0 ? entries[entries.Length - 1].State + entries[entries.Length - 1].DurationMs : "0");
            if (eSig != lastTermRenderSignature && entries.Length > 0)
            {
                lastTermRenderSignature = eSig;
                var sb = new StringBuilder();
                foreach (var en in entries.Reverse().Take(28))
                {
                    string icon = en.State == "running" ? "▶" : en.State == "done" ? "✓" : en.State == "blocked" ? "⊘" : "✗";
                    sb.Append('[').Append(en.StartedAt.ToString("HH:mm:ss")).Append("] ")
                      .Append(icon).Append(' ').Append(en.Agent).Append(" · ").Append(en.Summary);
                    if (en.DurationMs > 0) sb.Append(" (").Append(en.DurationMs).Append("ms)");
                    sb.Append("\r\n");
                    if (!String.IsNullOrWhiteSpace(en.Preview))
                    {
                        string oneLine = en.Preview.Replace("\r\n", " ").Replace("\n", " ").Trim();
                        if (oneLine.Length > 140) oneLine = oneLine.Substring(0, 140) + "…";
                        sb.Append("    ↳ ").Append(oneLine).Append("\r\n");
                    }
                }
                liveTermOutput.Text = sb.ToString();
            }
        }

        internal void Shutdown()
        {
            liveTimer.Stop();
            liveTimer.Dispose();
            ClearLiveInvite();
            if (dogLogo != null) dogLogo.Dispose();
        }

        // ==================== CRISP DPI-NATIVE CONTROLS ====================

        private static GraphicsPath RoundedRectPath(Rectangle r, int radius)
        {
            var p = new GraphicsPath();
            int d = Math.Max(2, radius * 2);
            p.AddArc(r.X, r.Y, d, d, 180, 90);
            p.AddArc(r.Right - d, r.Y, d, d, 270, 90);
            p.AddArc(r.Right - d, r.Bottom - d, d, d, 0, 90);
            p.AddArc(r.X, r.Bottom - d, d, d, 90, 90);
            p.CloseFigure();
            return p;
        }

        private static void FillRoundedRect(Graphics g, Color color, Rectangle r, int radius)
        {
            using (var p = RoundedRectPath(r, radius))
            using (var b = new SolidBrush(color))
                g.FillPath(b, p);
        }

        private static void RoundRegion(Control c, int radius)
        {
            c.Resize += delegate {
                if (c.Width > 0 && c.Height > 0)
                {
                    using (var p = RoundedRectPath(new Rectangle(0, 0, c.Width, c.Height), radius))
                        c.Region = new Region(p);
                }
            };
            if (c.Width > 0 && c.Height > 0)
            {
                using (var p = RoundedRectPath(new Rectangle(0, 0, c.Width, c.Height), radius))
                    c.Region = new Region(p);
            }
        }

        private sealed class CrispToggle : Control
        {
            private readonly float sc;
            private bool isChecked;
            internal event EventHandler Toggled;
            internal bool Checked
            {
                get { return isChecked; }
                set { if (isChecked != value) { isChecked = value; Invalidate(); } }
            }
            internal CrispToggle(float scale)
            {
                sc = scale;
                SetStyle(ControlStyles.SupportsTransparentBackColor | ControlStyles.AllPaintingInWmPaint | ControlStyles.UserPaint | ControlStyles.OptimizedDoubleBuffer, true);
                Size = new Size((int)Math.Round(44 * sc), (int)Math.Round(24 * sc));
                DoubleBuffered = true;
                Cursor = Cursors.Hand;
                BackColor = Color.Transparent;
            }
            protected override void OnClick(EventArgs e)
            {
                base.OnClick(e);
                if (Toggled != null) Toggled(this, EventArgs.Empty);
            }
            protected override void OnPaint(PaintEventArgs e)
            {
                var g = e.Graphics;
                g.SmoothingMode = SmoothingMode.AntiAlias;
                var track = new Rectangle(1, 1, Width - 3, Height - 3);
                Color bg = isChecked ? BrandPurple : Color.FromArgb(212, 209, 226);
                using (var p = RoundedRectPath(track, track.Height / 2))
                using (var b = new SolidBrush(bg))
                    g.FillPath(b, p);
                int pad = Math.Max(2, (int)Math.Round(3 * sc));
                int knobD = track.Height - pad * 2;
                int knobX = isChecked ? (track.Right - pad - knobD) : (track.Left + pad);
                using (var b = new SolidBrush(Color.White))
                    g.FillEllipse(b, knobX, track.Top + pad, knobD, knobD);
            }
        }

        private sealed class RoutePipelineBanner : Control
        {
            private readonly float sc;
            private string lanIp = "127.0.0.1";
            private bool directOk = true;
            private bool relayOk;
            private string primaryNodeText = "3. 首选承接 · SG";

            internal RoutePipelineBanner(float scale)
            {
                sc = scale;
                SetStyle(ControlStyles.SupportsTransparentBackColor | ControlStyles.AllPaintingInWmPaint | ControlStyles.UserPaint | ControlStyles.OptimizedDoubleBuffer, true);
                DoubleBuffered = true;
                BackColor = Color.Transparent;
            }
            private int S(float v) { return (int)Math.Round(v * sc); }
            internal void UpdateState(string ip, bool direct, bool relay, string priLabel)
            {
                if (lanIp == ip && directOk == direct && relayOk == relay && primaryNodeText == priLabel) return;
                lanIp = ip; directOk = direct; relayOk = relay; primaryNodeText = priLabel;
                Invalidate();
            }
            protected override void OnPaint(PaintEventArgs e)
            {
                var g = e.Graphics;
                g.SmoothingMode = SmoothingMode.AntiAlias;
                g.TextRenderingHint = TextRenderingHint.ClearTypeGridFit;
                var outer = new Rectangle(0, 0, Width - 1, Height - 1);
                using (var path = RoundedRectPath(outer, S(14)))
                using (var bg = new SolidBrush(Color.FromArgb(241, 240, 251)))
                using (var bd = new Pen(Color.FromArgb(228, 224, 244), 1f))
                {
                    g.FillPath(bg, path);
                    g.DrawPath(bd, path);
                }

                int padX = S(18);
                int cy = Height / 2;
                int boxH = S(38);
                int boxY = cy - boxH / 2;
                int count = 4;
                int gap = S(28);
                int boxW = Math.Max(S(110), (Width - padX * 2 - gap * (count - 1)) / count);

                string[] labels = {
                    "本机 " + lanIp,
                    directOk ? "1. IPv4 直连 · 在线" : "1. IPv4 直连 · 待开启",
                    "2. IPv4 UDP 打洞",
                    primaryNodeText
                };
                Color[] borders = {
                    BorderSubtle,
                    directOk ? Emerald : BorderSubtle,
                    Color.FromArgb(182, 168, 242),
                    relayOk ? BrandPurple : Color.FromArgb(182, 168, 242)
                };

                using (var f = new Font("Microsoft YaHei UI", 11.4f * sc, FontStyle.Bold, GraphicsUnit.Pixel))
                using (var fmt = new StringFormat { Alignment = StringAlignment.Center, LineAlignment = StringAlignment.Center, Trimming = StringTrimming.EllipsisCharacter, FormatFlags = StringFormatFlags.NoWrap })
                {
                    for (int i = 0; i < count; i++)
                    {
                        int x = padX + i * (boxW + gap);
                        if (i < count - 1)
                        {
                            using (var pen = new Pen(i == 0 && directOk ? Emerald : Color.FromArgb(148, 128, 228), 2f))
                                g.DrawLine(pen, x + boxW + S(3), cy, x + boxW + gap - S(3), cy);
                        }
                        var r = new Rectangle(x, boxY, boxW, boxH);
                        using (var p = RoundedRectPath(r, S(10)))
                        using (var wb = new SolidBrush(Color.White))
                        using (var wp = new Pen(borders[i], i == 1 && directOk ? 1.8f : 1.1f))
                        {
                            g.FillPath(wb, p);
                            g.DrawPath(wp, p);
                        }
                        using (var tb = new SolidBrush(i == 1 && directOk ? Emerald : InkDark))
                            g.DrawString(labels[i], f, tb, r, fmt);
                    }
                }
            }
        }

        private sealed class RoundedPanel : Panel
        {
            private readonly int radius;
            private readonly Color fill;
            private Color border;
            internal Color BorderColor
            {
                get { return border; }
                set { if (border != value) { border = value; Invalidate(); } }
            }
            internal RoundedPanel(int radius, Color fill, Color border)
            {
                this.radius = radius;
                this.fill = fill;
                this.border = border;
                DoubleBuffered = true;
                BackColor = Color.Transparent;
            }
            protected override void OnPaint(PaintEventArgs e)
            {
                var g = e.Graphics;
                g.SmoothingMode = SmoothingMode.AntiAlias;
                var rect = new Rectangle(0, 0, Width - 1, Height - 1);
                using (var p = RoundedRectPath(rect, radius))
                using (var b = new SolidBrush(fill))
                using (var pen = new Pen(border, 1f))
                {
                    g.FillPath(b, p);
                    g.DrawPath(pen, p);
                }
            }
        }

        private sealed class CrispButton : Control
        {
            private readonly float sc;
            private readonly bool primary;
            private bool hovered;
            internal Color PrimaryColor = BrandPurple;
            internal Color AccentForeColor = BrandPurple;

            internal CrispButton(float scale, bool primary)
            {
                sc = scale;
                this.primary = primary;
                DoubleBuffered = true;
                Cursor = Cursors.Hand;
                TabStop = true;
            }
            private int S(float v) { return (int)Math.Round(v * sc); }
            protected override void OnMouseEnter(EventArgs e) { hovered = true; Invalidate(); base.OnMouseEnter(e); }
            protected override void OnMouseLeave(EventArgs e) { hovered = false; Invalidate(); base.OnMouseLeave(e); }
            protected override void OnEnabledChanged(EventArgs e) { Invalidate(); base.OnEnabledChanged(e); }
            protected override void OnTextChanged(EventArgs e) { Invalidate(); base.OnTextChanged(e); }
            protected override void OnPaint(PaintEventArgs e)
            {
                var g = e.Graphics;
                g.SmoothingMode = SmoothingMode.AntiAlias;
                g.TextRenderingHint = TextRenderingHint.ClearTypeGridFit;
                var rect = new Rectangle(0, 0, Width - 1, Height - 1);
                Color bg, fg, bd;
                if (!Enabled)
                {
                    bg = Color.FromArgb(242, 241, 247);
                    fg = Color.FromArgb(165, 160, 180);
                    bd = BorderSubtle;
                }
                else if (primary)
                {
                    bg = hovered ? ControlPaint.Light(PrimaryColor, 0.14f) : PrimaryColor;
                    fg = Color.White;
                    bd = bg;
                }
                else
                {
                    bg = hovered ? BrandPurpleLight : Color.White;
                    fg = AccentForeColor;
                    bd = hovered ? BrandPurple : BorderSubtle;
                }
                using (var p = RoundedRectPath(rect, S(9)))
                using (var b = new SolidBrush(bg))
                using (var pen = new Pen(bd, 1f))
                {
                    g.FillPath(b, p);
                    g.DrawPath(pen, p);
                }
                using (var f = new Font("Microsoft YaHei UI", 11.6f * sc, FontStyle.Bold, GraphicsUnit.Pixel))
                using (var b = new SolidBrush(fg))
                using (var fmt = new StringFormat { Alignment = StringAlignment.Center, LineAlignment = StringAlignment.Center, Trimming = StringTrimming.EllipsisCharacter, FormatFlags = StringFormatFlags.NoWrap })
                {
                    g.DrawString(Text, f, b, rect, fmt);
                }
            }
        }

        private sealed class NavItemButton : Control
        {
            private readonly float sc;
            private bool hovered;
            internal bool Active;
            internal int IconKind;

            internal NavItemButton(float scale)
            {
                sc = scale;
                DoubleBuffered = true;
                Cursor = Cursors.Hand;
                TabStop = true;
            }
            private int S(float v) { return (int)Math.Round(v * sc); }
            protected override void OnMouseEnter(EventArgs e) { hovered = true; Invalidate(); base.OnMouseEnter(e); }
            protected override void OnMouseLeave(EventArgs e) { hovered = false; Invalidate(); base.OnMouseLeave(e); }
            protected override void OnPaint(PaintEventArgs e)
            {
                var g = e.Graphics;
                g.SmoothingMode = SmoothingMode.AntiAlias;
                g.TextRenderingHint = TextRenderingHint.ClearTypeGridFit;
                var rect = new Rectangle(0, 0, Width - 1, Height - 1);
                if (Active) FillRoundedRect(g, BrandPurple, rect, S(10));
                else if (hovered) FillRoundedRect(g, Color.FromArgb(232, 227, 248), rect, S(10));
                Color fg = Active ? Color.White : InkDark;
                DrawNavIcon(g, fg, IconKind, S(12), (Height - S(16)) / 2, S(16));
                using (var f = new Font("Microsoft YaHei UI", 12.5f * sc, Active ? FontStyle.Bold : FontStyle.Regular, GraphicsUnit.Pixel))
                using (var b = new SolidBrush(fg))
                using (var fmt = new StringFormat { LineAlignment = StringAlignment.Center })
                    g.DrawString(Text, f, b, new RectangleF(S(36), 0, Width - S(40), Height), fmt);
            }

            private static void DrawNavIcon(Graphics g, Color c, int kind, int x, int y, int sz)
            {
                using (var pen = new Pen(c, Math.Max(1.5f, sz / 10f)) { StartCap = LineCap.Round, EndCap = LineCap.Round, LineJoin = LineJoin.Round })
                {
                    float u = sz / 18f;
                    if (kind == 0)
                    {
                        g.DrawRectangle(pen, x + 1 * u, y + 1 * u, 6.5f * u, 6.5f * u);
                        g.DrawRectangle(pen, x + 10.5f * u, y + 1 * u, 6.5f * u, 6.5f * u);
                        g.DrawRectangle(pen, x + 1 * u, y + 10.5f * u, 6.5f * u, 6.5f * u);
                        g.DrawRectangle(pen, x + 10.5f * u, y + 10.5f * u, 6.5f * u, 6.5f * u);
                    }
                    else if (kind == 1)
                    {
                        g.DrawEllipse(pen, x + 1.5f * u, y + 1.5f * u, 15 * u, 15 * u);
                        g.DrawLine(pen, x + 1.5f * u, y + 9 * u, x + 16.5f * u, y + 9 * u);
                        g.DrawEllipse(pen, x + 5.5f * u, y + 1.5f * u, 7 * u, 15 * u);
                    }
                    else if (kind == 2)
                    {
                        g.DrawLines(pen, new[] { new PointF(x + 2 * u, y + 4 * u), new PointF(x + 8 * u, y + 9 * u), new PointF(x + 2 * u, y + 14 * u) });
                        g.DrawLine(pen, x + 9.5f * u, y + 14 * u, x + 16.5f * u, y + 14 * u);
                    }
                    else if (kind == 3)
                    {
                        g.DrawRectangle(pen, x + 1 * u, y + 2 * u, 16 * u, 10.5f * u);
                        g.DrawLine(pen, x + 9 * u, y + 12.5f * u, x + 9 * u, y + 16 * u);
                        g.DrawLine(pen, x + 5 * u, y + 16 * u, x + 13 * u, y + 16 * u);
                    }
                    else if (kind == 5) // PC-to-PC connect arrow
                    {
                        g.DrawRectangle(pen, x + 1 * u, y + 2.5f * u, 11 * u, 8.5f * u);
                        g.DrawRectangle(pen, x + 6 * u, y + 7.5f * u, 11 * u, 8.5f * u);
                    }
                    else
                    {
                        g.DrawEllipse(pen, x + 5.5f * u, y + 5.5f * u, 7 * u, 7 * u);
                        g.DrawEllipse(pen, x + 1.8f * u, y + 1.8f * u, 14.4f * u, 14.4f * u);
                    }
                }
            }
        }

        private sealed class FeatureTileCard : Control
        {
            private readonly float sc;
            private readonly int iconKind;
            private readonly Color tint;
            private bool hovered;
            private string titleText, subText;

            internal string Subtitle
            {
                get { return subText; }
                set { if (subText != value) { subText = value; Invalidate(); } }
            }

            internal FeatureTileCard(float scale, string title, string subtitle, int iconKind, Color tint)
            {
                sc = scale;
                titleText = title;
                subText = subtitle;
                this.iconKind = iconKind;
                this.tint = tint;
                DoubleBuffered = true;
                Cursor = Cursors.Hand;
                TabStop = true;
            }
            private int S(float v) { return (int)Math.Round(v * sc); }
            protected override void OnMouseEnter(EventArgs e) { hovered = true; Invalidate(); base.OnMouseEnter(e); }
            protected override void OnMouseLeave(EventArgs e) { hovered = false; Invalidate(); base.OnMouseLeave(e); }
            protected override void OnPaint(PaintEventArgs e)
            {
                var g = e.Graphics;
                g.SmoothingMode = SmoothingMode.AntiAlias;
                g.TextRenderingHint = TextRenderingHint.ClearTypeGridFit;
                var rect = new Rectangle(0, 0, Width - 1, Height - 1);
                using (var p = RoundedRectPath(rect, S(14)))
                using (var b = new SolidBrush(hovered ? Color.FromArgb(252, 250, 255) : Color.White))
                using (var pen = new Pen(hovered ? tint : BorderSubtle, hovered ? 1.5f : 1f))
                {
                    g.FillPath(b, p);
                    g.DrawPath(pen, p);
                }

                var badgeRect = new Rectangle(S(18), S(20), S(42), S(42));
                FillRoundedRect(g, Color.FromArgb(26, tint), badgeRect, S(12));
                using (var pen = new Pen(tint, Math.Max(1.8f, 2f * sc)) { StartCap = LineCap.Round, EndCap = LineCap.Round, LineJoin = LineJoin.Round })
                {
                    float x = badgeRect.X + S(11), y = badgeRect.Y + S(12), u = sc;
                    if (iconKind == 0)
                    {
                        g.DrawRectangle(pen, x, y, 20 * u, 13 * u);
                        g.DrawLine(pen, x + 10 * u, y + 13 * u, x + 10 * u, y + 18 * u);
                        g.DrawLine(pen, x + 5 * u, y + 18 * u, x + 15 * u, y + 18 * u);
                    }
                    else if (iconKind == 1)
                    {
                        g.DrawLines(pen, new[] { new PointF(x + 1 * u, y + 5 * u), new PointF(x + 19 * u, y + 5 * u), new PointF(x + 14 * u, y + 1 * u) });
                        g.DrawLines(pen, new[] { new PointF(x + 19 * u, y + 13 * u), new PointF(x + 1 * u, y + 13 * u), new PointF(x + 6 * u, y + 17 * u) });
                    }
                    else if (iconKind == 2)
                    {
                        g.DrawLines(pen, new[] { new PointF(x + 2 * u, y + 3 * u), new PointF(x + 9 * u, y + 9 * u), new PointF(x + 2 * u, y + 15 * u) });
                        g.DrawLine(pen, x + 11 * u, y + 15 * u, x + 19 * u, y + 15 * u);
                    }
                    else
                    {
                        g.DrawRectangle(pen, x, y, 13 * u, 10 * u);
                        g.DrawRectangle(pen, x + 7 * u, y + 7 * u, 13 * u, 10 * u);
                    }
                }

                using (var fTitle = new Font("Microsoft YaHei UI", 15f * sc, FontStyle.Bold, GraphicsUnit.Pixel))
                using (var fSub = new Font("Microsoft YaHei UI", 12f * sc, FontStyle.Regular, GraphicsUnit.Pixel))
                using (var fArrow = new Font("Segoe UI", 20f * sc, FontStyle.Regular, GraphicsUnit.Pixel))
                using (var bInk = new SolidBrush(InkDark))
                using (var bMut = new SolidBrush(InkMuted))
                {
                    g.DrawString(titleText, fTitle, bInk, S(72), S(20));
                    g.DrawString(subText, fSub, bMut, new RectangleF(S(72), S(48), Width - S(104), Height - S(58)));
                    g.DrawString("›", fArrow, bMut, Width - S(28), S(16));
                }
            }
        }

        private sealed class HeroCard : Control
        {
            private readonly float sc;
            private string deviceCode = "--- --- ---", passwordPlain = "", endpointText = "", qrCaption = "正在生成配对码…", toastText = "";
            private bool showPw = true, directOk, relayOk, relayEnabled;
            private int pairedCount;
            private Image qrImage;
            private Rectangle rectCopyCode, rectCopyPw, rectEyePw, rectEditPw, rectRefresh, rectManage;

            internal event EventHandler CopyCodeClicked;
            internal event EventHandler CopyPasswordClicked;
            internal event EventHandler TogglePasswordVisibilityClicked;
            internal event EventHandler EditPasswordClicked;
            internal event EventHandler RefreshQrClicked;
            internal event EventHandler NetworkSettingsClicked;

            internal HeroCard(float scale)
            {
                sc = scale;
                DoubleBuffered = true;
                Cursor = Cursors.Default;
            }
            private int S(float v) { return (int)Math.Round(v * sc); }

            internal void SetQr(Image img, string caption) { qrImage = img; qrCaption = caption; Invalidate(); }
            internal void SetQrCaption(string caption) { if (qrCaption != caption) { qrCaption = caption; Invalidate(); } }

            internal void FlashCopied(string message)
            {
                toastText = message;
                Invalidate();
                var t = new Timer { Interval = 1800 };
                t.Tick += delegate { t.Dispose(); if (!IsDisposed) { toastText = ""; Invalidate(); } };
                t.Start();
            }

            internal void UpdateState(string code, string pw, bool showPassword, string ep, bool direct, bool relayOnline, bool relayOn, int paired)
            {
                string formatted = code != null && code.Length == 9
                    ? code.Substring(0, 3) + " " + code.Substring(3, 3) + " " + code.Substring(6)
                    : "--- --- ---";
                if (formatted == deviceCode && pw == passwordPlain && showPassword == showPw && ep == endpointText &&
                    direct == directOk && relayOnline == relayOk && relayOn == relayEnabled && paired == pairedCount)
                    return;
                deviceCode = formatted;
                passwordPlain = pw ?? "";
                showPw = showPassword;
                endpointText = ep;
                directOk = direct;
                relayOk = relayOnline;
                relayEnabled = relayOn;
                pairedCount = paired;
                Invalidate();
            }

            protected override void OnMouseMove(MouseEventArgs e)
            {
                bool hit = rectCopyCode.Contains(e.Location) || rectCopyPw.Contains(e.Location) ||
                    rectEyePw.Contains(e.Location) || rectEditPw.Contains(e.Location) ||
                    rectRefresh.Contains(e.Location) || rectManage.Contains(e.Location);
                Cursor = hit ? Cursors.Hand : Cursors.Default;
                base.OnMouseMove(e);
            }

            protected override void OnMouseClick(MouseEventArgs e)
            {
                if (rectCopyCode.Contains(e.Location) && CopyCodeClicked != null) CopyCodeClicked(this, EventArgs.Empty);
                else if (rectCopyPw.Contains(e.Location) && CopyPasswordClicked != null) CopyPasswordClicked(this, EventArgs.Empty);
                else if (rectEyePw.Contains(e.Location) && TogglePasswordVisibilityClicked != null) TogglePasswordVisibilityClicked(this, EventArgs.Empty);
                else if (rectEditPw.Contains(e.Location) && EditPasswordClicked != null) EditPasswordClicked(this, EventArgs.Empty);
                else if (rectRefresh.Contains(e.Location) && RefreshQrClicked != null) RefreshQrClicked(this, EventArgs.Empty);
                else if (rectManage.Contains(e.Location) && NetworkSettingsClicked != null) NetworkSettingsClicked(this, EventArgs.Empty);
                base.OnMouseClick(e);
            }

            protected override void OnPaint(PaintEventArgs e)
            {
                var g = e.Graphics;
                g.SmoothingMode = SmoothingMode.AntiAlias;
                g.TextRenderingHint = TextRenderingHint.ClearTypeGridFit;
                var rect = new Rectangle(0, 0, Width - 1, Height - 1);
                using (var path = RoundedRectPath(rect, S(18)))
                using (var grad = new LinearGradientBrush(rect, Color.FromArgb(44, 28, 110), Color.FromArgb(108, 72, 222), 18f))
                {
                    var state = g.Save();
                    g.SetClip(path);
                    g.FillRectangle(grad, rect);
                    using (var wave = new Pen(Color.FromArgb(20, 255, 255, 255), 1.4f))
                        for (int i = 0; i < 14; i++)
                            g.DrawBezier(wave, Width * 0.32f + i * S(6), Height + S(20), Width * 0.58f, Height * 0.85f - i * S(4), Width * 0.52f + i * S(5), S(10), Width * 0.82f + i * S(4), -S(20));
                    g.Restore(state);
                }

                // Status pills
                int px = S(22), py = S(16);
                px += DrawPill(g, directOk ? "● 同网直连" : "○ 直连未开", directOk ? Color.FromArgb(92, 242, 186) : Color.FromArgb(220, 210, 245), px, py) + S(7);
                px += DrawPill(g, relayOk ? "● 跨网在线" : relayEnabled ? "◌ 中继重连中" : "○ 跨网未开", relayOk ? Color.FromArgb(92, 242, 186) : Color.FromArgb(255, 224, 138), px, py) + S(7);
                px += DrawPill(g, "已授权 " + pairedCount + " 台手机", Color.White, px, py) + S(7);
                if (toastText.Length > 0) DrawPill(g, toastText, Color.FromArgb(92, 242, 186), px, py);

                using (var fCap = new Font("Microsoft YaHei UI", 11.5f * sc, FontStyle.Regular, GraphicsUnit.Pixel))
                using (var fCode = new Font("Segoe UI", 38f * sc, FontStyle.Bold, GraphicsUnit.Pixel))
                using (var fPw = new Font("Consolas", 15.5f * sc, FontStyle.Bold, GraphicsUnit.Pixel))
                using (var fSmall = new Font("Microsoft YaHei UI", 11.2f * sc, FontStyle.Bold, GraphicsUnit.Pixel))
                using (var bLilac = new SolidBrush(Color.FromArgb(228, 218, 255)))
                using (var bWhite = new SolidBrush(Color.White))
                using (var fmtC = new StringFormat { Alignment = StringAlignment.Center, LineAlignment = StringAlignment.Center })
                {
                    g.DrawString("本机免配置设备码 · " + endpointText, fCap, bLilac, S(22), S(48));
                    g.DrawString(deviceCode, fCode, bWhite, S(20), S(66));

                    rectCopyCode = new Rectangle(S(292), S(78), S(68), S(30));
                    FillRoundedRect(g, Color.FromArgb(48, 255, 255, 255), rectCopyCode, S(8));
                    g.DrawString("复制", fSmall, bWhite, rectCopyCode, fmtC);

                    // Unattended Access Password Row
                    g.DrawString("无人值守密码：", fCap, bLilac, S(22), S(132));
                    string pwDisplay = showPw ? passwordPlain : new string('•', Math.Max(6, passwordPlain.Length));
                    g.DrawString(pwDisplay, fPw, bWhite, S(114), S(130));

                    rectEyePw = new Rectangle(S(224), S(128), S(52), S(26));
                    FillRoundedRect(g, Color.FromArgb(42, 255, 255, 255), rectEyePw, S(7));
                    g.DrawString(showPw ? "隐藏" : "显示", fSmall, bWhite, rectEyePw, fmtC);

                    rectCopyPw = new Rectangle(S(282), S(128), S(52), S(26));
                    FillRoundedRect(g, Color.FromArgb(42, 255, 255, 255), rectCopyPw, S(7));
                    g.DrawString("复制", fSmall, bWhite, rectCopyPw, fmtC);

                    rectEditPw = new Rectangle(S(340), S(128), S(62), S(26));
                    FillRoundedRect(g, Color.FromArgb(42, 255, 255, 255), rectEditPw, S(7));
                    g.DrawString("改密码", fSmall, bWhite, rectEditPw, fmtC);

                    // Action buttons
                    rectRefresh = new Rectangle(S(22), S(178), S(138), S(36));
                    FillRoundedRect(g, Color.White, rectRefresh, S(10));
                    using (var bPurp = new SolidBrush(BrandPurple))
                        g.DrawString("刷新扫码配对码", fSmall, bPurp, rectRefresh, fmtC);

                    rectManage = new Rectangle(S(170), S(178), S(138), S(36));
                    FillRoundedRect(g, Color.FromArgb(44, 255, 255, 255), rectManage, S(10));
                    g.DrawString("配对与线路管理 ›", fSmall, bWhite, rectManage, fmtC);
                }

                // Right crisp QR card (integer NearestNeighbor!)
                int qrBoxSize = S(182);
                int qrX = Width - qrBoxSize - S(22);
                int qrY = S(16);
                FillRoundedRect(g, Color.White, new Rectangle(qrX, qrY, qrBoxSize, qrBoxSize), S(14));
                if (qrImage != null)
                {
                    var saved = g.Save();
                    g.InterpolationMode = InterpolationMode.NearestNeighbor;
                    g.PixelOffsetMode = PixelOffsetMode.Half;
                    int pad = S(8);
                    g.DrawImage(qrImage, new Rectangle(qrX + pad, qrY + pad, qrBoxSize - pad * 2, qrBoxSize - pad * 2));
                    g.Restore(saved);
                }
                using (var fQrCap = new Font("Microsoft YaHei UI", 10.8f * sc, FontStyle.Regular, GraphicsUnit.Pixel))
                using (var bWhite = new SolidBrush(Color.FromArgb(240, 234, 255)))
                using (var fmt = new StringFormat { Alignment = StringAlignment.Center, LineAlignment = StringAlignment.Center, Trimming = StringTrimming.EllipsisCharacter, FormatFlags = StringFormatFlags.NoWrap })
                    g.DrawString(qrCaption, fQrCap, bWhite, new RectangleF(qrX - S(16), qrY + qrBoxSize + S(6), qrBoxSize + S(32), S(22)), fmt);
            }

            private int DrawPill(Graphics g, string text, Color textColor, int x, int y)
            {
                using (var f = new Font("Microsoft YaHei UI", 10.8f * sc, FontStyle.Bold, GraphicsUnit.Pixel))
                {
                    var sz = g.MeasureString(text, f);
                    int w = (int)Math.Ceiling(sz.Width) + S(16);
                    int h = S(22);
                    FillRoundedRect(g, Color.FromArgb(40, 255, 255, 255), new Rectangle(x, y, w, h), h / 2);
                    using (var b = new SolidBrush(textColor))
                    using (var fmt = new StringFormat { Alignment = StringAlignment.Center, LineAlignment = StringAlignment.Center })
                        g.DrawString(text, f, b, new RectangleF(x, y, w, h), fmt);
                    return w;
                }
            }
        }
    }
}
