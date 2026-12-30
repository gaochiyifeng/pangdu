#if PANGDU_LIVE_UNIFIED
using System;
using System.Drawing.Imaging;
using System.IO;
using System.Windows.Forms;

namespace Pangdu.Link
{
    // The process entry point alone may dispatch existing SSH/CLI arguments.
    // The WebView's action interface does not expose the command line.
    internal static class LiveBridge
    {
        internal static int Dispatch(string[] args)
        {
            return args != null && args.Length == 1 ? Program.Main(args) : 2;
        }

        internal static void Initialize() { Program.RegisterQr(); }
    }

    internal sealed class LivePanel : IDisposable
    {
        private readonly Form owner;
        private readonly Func<LocalInfo> read;
        private readonly Func<string, int> count;
        private PairingWindow panel;
        private bool opening, disposed;

        internal LivePanel(Form owner) : this(owner, LocalInfo.Read, PairingWindow.CountPaired) { }

        internal LivePanel(Form owner, Func<LocalInfo> read, Func<string, int> count)
        {
            if (owner == null) throw new ArgumentNullException("owner");
            this.owner = owner;
            this.read = read;
            this.count = count;
            owner.Disposed += OwnerDisposed;
        }

        private PairingWindow Current()
        {
            if (disposed || owner.IsDisposed || owner.Disposing) throw new ObjectDisposedException("LivePanel");
            if (owner.InvokeRequired) throw new InvalidOperationException("请在本机主窗口操作。");
            if (panel == null)
            {
                // No tray, automatic update, presence restoration, invitation or listener.
                panel = new PairingWindow(read(), false);
                panel.AttachLive(owner);
            }
            else if (!opening) panel.RefreshLive(read());
            return panel;
        }

        internal object Snapshot()
        {
            return Current().LiveSnapshot(count);
        }

        internal void Open(string action)
        {
            if (opening || disposed || owner.IsDisposed || owner.Disposing || owner.InvokeRequired ||
                !owner.Visible || !owner.Enabled || owner.WindowState == FormWindowState.Minimized) return;
            switch (action)
            {
                case "guide": case "check": case "advanced": case "lan": case "pair":
                case "share": case "files": case "terminal": case "agents": case "sessions":
                    break;
                default: return;
            }
            var current = Current();
            opening = true;
            try { current.OpenLive(action, read, count); }
            finally { opening = false; }
        }

        private void OwnerDisposed(object sender, EventArgs e) { Dispose(); }

        public void Dispose()
        {
            if (disposed) return;
            disposed = true;
            owner.Disposed -= OwnerDisposed;
            if (panel != null && !panel.IsDisposed) panel.CloseLive();
            panel = null;
        }
    }

    internal sealed partial class PairingWindow
    {
        internal static int CountPaired(string fingerprint) { return MatchingPhones(fingerprint); }

        internal void CloseLive()
        {
            // A sharing bar deliberately has no owner while the main window is
            // hidden. Close it explicitly if the shell exits during a modal loop.
            try
            {
                if (sessionDetails != null) sessionDetails.Dispose();
                if (sharing != null) sharing.Dispose();
                if (terminalWindow != null) terminalWindow.Dispose();
                if (transferWindow != null) transferWindow.Dispose();
            }
            finally { Dispose(); }
        }

        internal void AttachLive(Form owner)
        {
            Owner = owner;
            StartPosition = FormStartPosition.CenterParent;
            Text = "胖嘟远程 · 手机连接设置";
            backHome.Text = "‹   返回首页";
            backHome.DialogResult = DialogResult.Cancel;
            // Startup shortcuts, upgrades and uninstall belong to the outer program.
            advanced = Array.FindAll(advanced, item =>
                item != startup && item != updates && item.Text != "卸载指引" && item.Text != "退出");
            // LAN publication callbacks use the panel's message queue while it is hidden.
            if (!IsHandleCreated) CreateHandle();
        }

        internal void RefreshLive(LocalInfo info)
        {
            Bind(info);
            if (!IsHandleCreated) CreateHandle();
        }

        internal object LiveSnapshot(Func<string, int> countPaired)
        {
            string qr = "";
            if (image.Image != null)
            {
                // RefreshImage renders the v1 ConnectionCard without any invitation secret.
                using (var png = new MemoryStream())
                {
                    image.Image.Save(png, ImageFormat.Png);
                    qr = "data:image/png;base64," + Convert.ToBase64String(png.ToArray());
                }
            }
            int matched = 0;
            bool validHost = PhoneProof.ValidHost(local.Fingerprint);
            if (validHost)
            {
                try { matched = countPaired(local.Fingerprint); }
                catch (IOException) { }
                catch (UnauthorizedAccessException) { }
                catch (System.Text.DecoderFallbackException) { }
            }
            // Read the asynchronous DNS-SD state once so the flag and code agree.
            // Android looks up the SSH-derived service label, not the desktop peer ID.
            var phase = lan == null ? LanDiscovery.Phase.Off : lan.State;
            bool published = phase == LanDiscovery.Phase.Published;
            return new {
                username = local.UserName ?? "",
                ssh = local.Service ?? "无法读取 OpenSSH 状态",
                qr = qr,
                lan = published,
                lanPending = phase == LanDiscovery.Phase.Starting || phase == LanDiscovery.Phase.Stopping,
                lanCode = published && validHost ? DeviceDigits(local.Fingerprint) : "",
                paired = matched
            };
        }

        internal void OpenLive(string action, Func<LocalInfo> read, Func<string, int> count)
        {
            switch (action)
            {
                case "guide":
                    using (var page = Welcome(false)) page.ShowDialog(DialogOwner);
                    return;
                case "check":
                    DialogResult answer;
                    using (var page = ConnectionGuide(read, count)) answer = page.ShowDialog(DialogOwner);
                    if (answer == DialogResult.Yes) goto case "pair";
                    if (answer == DialogResult.OK) goto case "share";
                    if (answer == DialogResult.Retry) goto case "advanced";
                    return;
                case "advanced":
                    ShowAdvanced(true);
                    try { ShowDialog(Owner); }
                    finally { if (!IsDisposed && !Disposing && !IsHandleCreated) CreateHandle(); }
                    return;
                case "lan":
                    if (lan == null && (!HasPinnedCode || !local.SshRunning)) goto case "check";
                    if (lanToggle.Enabled) ToggleDiscovery();
                    return;
                case "pair": ManagePhones(); return;
                case "share": ChooseMonitor(); return;
                case "files": ShowFileTransfer(); return;
                case "terminal": ShowDesktopConsole(); return;
                case "agents": ShowAgents(); return;
                case "sessions": ViewSessions(); return;
            }
        }
    }
}
#endif
