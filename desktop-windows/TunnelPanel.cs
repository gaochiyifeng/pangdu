using System;
using System.Diagnostics;
using System.Drawing;
using System.Linq;
using System.Windows.Forms;

namespace Pangdu.Link
{
    internal sealed partial class PairingWindow
    {
        private HostIdentity tunnelIdentity;
        private TunnelService tunnelService;
        private TunnelPreferences tunnelPrefs;
        private AiControlHub aiControlHub;
        private LanBeacon tunnelBeacon;
        private Image tunnelHomeQr;

        internal bool IsTunnelPrimary { get { return tunnelIdentity != null && tunnelService != null; } }
        internal AiControlHub AiControl { get { return aiControlHub; } }

        internal string ActiveHostFingerprint()
        {
            if (tunnelIdentity != null &&
                (!PhoneProof.ValidHost(local == null ? "" : local.Fingerprint) ||
                 (tunnelService != null && (tunnelService.DirectRunning || tunnelService.RelayEnabled))))
                return tunnelIdentity.Fingerprint;
            if (local != null && PhoneProof.ValidHost(local.Fingerprint)) return local.Fingerprint;
            return tunnelIdentity != null ? tunnelIdentity.Fingerprint : "";
        }

        internal string BuildBeaconPayload()
        {
            if (tunnelIdentity == null || tunnelService == null || !tunnelService.DirectRunning) return "";
            string lanIp = LanNetwork.BestLanAddress();
            if (lanIp.Length == 0) return "";
            string altIp = LanNetwork.AltLanAddress(lanIp);
            return Frames.Json(new {
                type = "pangdu-beacon-v1",
                v = 1,
                name = Environment.MachineName,
                user = Environment.UserName,
                host = lanIp,
                altHost = altIp,
                port = tunnelService.BoundPort,
                fingerprint = tunnelIdentity.Fingerprint,
                nativeP2pId = NativeRemoteBridge.GetNativeId(),
                mode = "tunnel",
                relay = tunnelService.RelayEnabled ? tunnelService.RelayUrl : "",
                relayOnline = tunnelService.RelayConnected
            });
        }

        internal void RefreshTunnelHomeQr()
        {
            if (tunnelIdentity == null || tunnelService == null) return;
            try
            {
                string lanIp = LanNetwork.BestLanAddress();
                string altIp = LanNetwork.AltLanAddress(lanIp);
                string hostAddr = lanIp.Length > 0 ? lanIp : Environment.MachineName;
                var card = new ConnectionCard {
                    Name = Environment.MachineName,
                    User = Environment.UserName,
                    Host = hostAddr,
                    Alternate = altIp,
                    Port = tunnelService.DirectRunning ? tunnelService.BoundPort : tunnelPrefs.DirectPort,
                    Fingerprint = tunnelIdentity.Fingerprint,
                    Mode = "tunnel",
                    Relay = tunnelService.RelayEnabled ? tunnelService.RelayUrl : ""
                };
                var next = card.Render(194);
                var old = tunnelHomeQr;
                tunnelHomeQr = next;
                if (old != null) old.Dispose();
            }
            catch { }
        }

        private void InitTunnelRuntime()
        {
            try
            {
                tunnelIdentity = HostIdentity.LoadOrCreate();
                tunnelPrefs = TunnelPreferences.Load();
                aiControlHub = new AiControlHub(() => tunnelPrefs, () => { if (tunnelPrefs != null) tunnelPrefs.Save(); });
                aiControlHub.Changed += delegate {
                    if (!IsDisposed && IsHandleCreated)
                    {
                        try { BeginInvoke((Action)delegate { SyncModernShell(); }); }
                        catch { }
                    }
                };
                tunnelService = new TunnelService(tunnelIdentity, PhoneTrust.Current(), null, null, aiControlHub);
                tunnelService.StateChanged += delegate {
                    if (!IsDisposed && IsHandleCreated)
                    {
                        try
                        {
                            BeginInvoke((Action)delegate {
                                RefreshTunnelHomeQr();
                                if (home != null) home.Sync();
                                SyncModernShell();
                            });
                        }
                        catch { }
                    }
                };
                if (tunnelPrefs.DirectEnabled)
                {
                    try { tunnelService.StartDirect(tunnelPrefs.DirectPort); }
                    catch { try { tunnelService.StartDirect(0); } catch { } }
                }
                if (tunnelPrefs.RelayEnabled && tunnelPrefs.RelayUrl.Length > 0)
                {
                    try { tunnelService.StartRelay(tunnelPrefs.RelayUrl); } catch { }
                }
                try
                {
                    tunnelBeacon = new LanBeacon(BuildBeaconPayload);
                    tunnelBeacon.Start();
                }
                catch { }
                // Silently sync the single unified password & ensure the hidden 60FPS + Audio P2P
                // background kernel is ready (ZERO second window, ZERO separate password!).
                try
                {
                    var autoAccept = tunnelPrefs.RemoteDesktopAutoAccept;
                    var unifiedPw = tunnelPrefs.AccessPassword;
                    var deviceCode = PairingWindow.DeviceDigits(tunnelIdentity.Fingerprint);
                    var primaryNode = tunnelPrefs.RelayPool != null ? tunnelPrefs.RelayPool.ActivePrimary() : null;
                    var warmThread = new System.Threading.Thread(delegate() {
                        try
                        {
                            if (PangduStreamHostBridge.IsInstalled && autoAccept)
                            {
                                PangduStreamHostBridge.EnsureRunning(deviceCode, unifiedPw, primaryNode, restartIfChanged: true);
                            }
                            if (NativeRemoteBridge.IsInstalled)
                            {
                                NativeRemoteBridge.SyncUnifiedPassword(unifiedPw, restartHostIfChanged: true, preferredNode: primaryNode);
                                if (autoAccept && !NativeRemoteBridge.IsHostRunning())
                                    NativeRemoteBridge.EnsureHostRunningBackground(primaryNode);
                                NativeRemoteBridge.GetNativeId(true);
                            }
                            if (!IsDisposed && IsHandleCreated)
                            {
                                try { BeginInvoke((Action)delegate { SyncModernShell(); }); }
                                catch { }
                            }
                        }
                        catch { }
                    }) { IsBackground = true, Name = "pangdu-native-host-warm" };
                    warmThread.Start();
                }
                catch { }
                RefreshTunnelHomeQr();
                if (home != null) home.Sync();
            }
            catch { /* Tunnel remains opt-in if local profile storage is unavailable. */ }
        }

        private void DisposeTunnelRuntime()
        {
            PangduStreamHostBridge.Stop();
            NativeRemoteBridge.StopHostBackground(onlyIfStartedByUs: true);
            if (tunnelBeacon != null)
            {
                tunnelBeacon.Dispose();
                tunnelBeacon = null;
            }
            if (tunnelService != null)
            {
                tunnelService.Dispose();
                tunnelService = null;
            }
            if (tunnelHomeQr != null)
            {
                tunnelHomeQr.Dispose();
                tunnelHomeQr = null;
            }
        }

        private void ShowTunnel()
        {
            if (tunnelIdentity == null)
            {
                try
                {
                    tunnelIdentity = HostIdentity.LoadOrCreate();
                    tunnelPrefs = TunnelPreferences.Load();
                    tunnelService = new TunnelService(tunnelIdentity, PhoneTrust.Current());
                }
                catch
                {
                    MessageBox.Show(DialogOwner, "无法读取本机身份目录，请检查当前用户权限。", "免配置配对与连接");
                    return;
                }
            }

            using (var page = Page("胖嘟连接助手 · 免配置扫码配对与跨网中继", 660))
            using (var timer = new Timer { Interval = 250 })
            {
                page.ClientSize = new Size(760, 660);
                page.BackColor = Color.FromArgb(246, 245, 252);
                var watch = Stopwatch.StartNew();
                var store = PhoneTrust.Current();
                PhoneInvitation invite = null;
                string shown = null;

                Caption(page, "免配置扫码配对 · 同网 / 热点 / 跨网通用", 24, 14, 520, 32, 14.5F, Ink, true);
                Caption(page, "无需 OpenSSH、无需管理员权限、无需输入 Windows 密码。打开即自动生成 5 分钟有效配对码。",
                    24, 46, 712, 24, 9.5F, Muted);

                string lanIp = LanNetwork.BestLanAddress();
                string devCode = DeviceDigits(tunnelIdentity.Fingerprint);
                string codeText = devCode.Length == 9
                    ? devCode.Substring(0, 3) + " " + devCode.Substring(3, 3) + " " + devCode.Substring(6)
                    : devCode;

                var infoBox = new Panel { Bounds = new Rectangle(24, 78, 712, 154), BackColor = Color.White };
                page.Controls.Add(infoBox);
                Caption(infoBox, "本机免配置设备码", 16, 12, 145, 24, 9.5F, Muted);
                Caption(infoBox, codeText, 165, 8, 220, 32, 14, Purple, true);
                Caption(infoBox, "电脑身份 " + tunnelIdentity.Fingerprint, 16, 40, 680, 22, 8.5F, Muted);

                var directStatus = Caption(infoBox, "", 16, 68, 510, 26, 9.5F, Ink, true);
                var directToggle = ActionButton(infoBox, "", 542, 64, 152, false);
                directToggle.Height = 32;

                Caption(infoBox, "跨网加密中继", 16, 110, 98, 28, 9.5F, Ink, true);
                var relayBox = new TextBox {
                    Bounds = new Rectangle(118, 110, 412, 26), ForeColor = Ink,
                    Text = tunnelPrefs.RelayUrl.Length > 0 ? tunnelPrefs.RelayUrl : TunnelPreferences.DefaultRelayHint
                };
                infoBox.Controls.Add(relayBox);
                var relayToggle = ActionButton(infoBox, "", 542, 106, 152, true);
                relayToggle.Height = 32;

                var relayNote = Caption(page, "", 24, 238, 712, 24, 9F, Muted);

                var qr = new PictureBox {
                    Bounds = new Rectangle(24, 268, 276, 276), BackColor = Color.White,
                    SizeMode = PictureBoxSizeMode.CenterImage, AccessibleName = "免配置配对码"
                };
                page.Controls.Add(qr);
                var tip = Caption(page, "正在生成免配置配对码…", 30, 314, 264, 180, 10.5F, Purple, true);
                tip.TextAlign = ContentAlignment.MiddleCenter;
                tip.BringToFront();

                Caption(page, "已授权手机（免配置加密通道）", 322, 268, 280, 28, 11, Ink, true);
                var devices = new ListBox {
                    Bounds = new Rectangle(322, 300, 414, 144), ForeColor = Ink,
                    Font = new Font("Consolas", 10F), IntegralHeight = false
                };
                page.Controls.Add(devices);
                var revokeBtn = ActionButton(page, "撤销选中手机并立即断连", 322, 452, 234, false);
                revokeBtn.Enabled = false;

                var statusLabel = Caption(page, "", 322, 496, 414, 62, 9.5F, Muted);
                var genBtn = ActionButton(page, "刷新配对码", 24, 560, 148, true);
                var approveBtn = ActionButton(page, "批准配对", 184, 560, 128, true);
                var rejectBtn = ActionButton(page, "拒绝", 324, 560, 88, false);
                var closeBtn = ActionButton(page, "完成并关闭", 604, 560, 132, false);
                closeBtn.DialogResult = DialogResult.Cancel;
                page.CancelButton = closeBtn;
                approveBtn.Enabled = rejectBtn.Enabled = false;

                Action refreshDevices = delegate {
                    devices.Items.Clear();
                    foreach (var id in store.Devices().Where(id => store.Has(id, tunnelIdentity.Fingerprint)).OrderBy(x => x))
                        devices.Items.Add(id);
                    revokeBtn.Enabled = false;
                };

                Action syncStatus = delegate {
                    lanIp = LanNetwork.BestLanAddress();
                    directStatus.Text = tunnelService.DirectRunning
                        ? "同网/热点直连已就绪 · " + (lanIp.Length > 0 ? lanIp : "127.0.0.1") + ":" + tunnelService.BoundPort + "（UDP 发现广播中）"
                        : "同网/热点直连已关闭";
                    directToggle.Text = tunnelService.DirectRunning ? "停止直连" : "开启直连";
                    relayToggle.Text = tunnelService.RelayEnabled ? "停止中继" : "开启跨网中继";
                    relayNote.Text = "中继状态：" + tunnelService.RelayStatus +
                        (LanNetwork.HasProxyVirtualAdapter() ? "（已自动避开 Clash 虚拟网卡）" : "");
                };

                Action clearInvite = delegate {
                    if (invite != null) invite.Dispose();
                    invite = null;
                    shown = null;
                    tunnelService.SetPairingInvite("");
                    var old = qr.Image; qr.Image = null;
                    if (old != null) old.Dispose();
                    approveBtn.Enabled = rejectBtn.Enabled = false;
                    tip.Visible = true;
                };

                Action generateInvite = delegate {
                    clearInvite();
                    try
                    {
                        if (!tunnelService.DirectRunning && !tunnelService.RelayEnabled)
                        {
                            tunnelService.StartDirect(tunnelPrefs.DirectPort);
                            tunnelPrefs.DirectEnabled = true;
                            tunnelPrefs.Save();
                        }
                        lanIp = LanNetwork.BestLanAddress();
                        string altIp = LanNetwork.AltLanAddress(lanIp);
                        string hostAddr = lanIp.Length > 0 ? lanIp : Environment.MachineName;
                        var card = new ConnectionCard {
                            Name = Environment.MachineName,
                            User = Environment.UserName,
                            Host = hostAddr,
                            Alternate = altIp,
                            Port = tunnelService.DirectRunning ? tunnelService.BoundPort : tunnelPrefs.DirectPort,
                            Fingerprint = tunnelIdentity.Fingerprint,
                            Mode = "tunnel",
                            Relay = tunnelService.RelayEnabled ? tunnelService.RelayUrl : ""
                        };
                        invite = new PhoneInvitation(tunnelIdentity.Fingerprint, store, () => watch.ElapsedMilliseconds);
                        tunnelService.SetPairingInvite(invite.Code);
                        qr.Image = card.Render(qr.Width - 12, invite.Code);
                        tip.Visible = false;
                        statusLabel.Text = "用手机「设备 → 扫码添加」直接对准左侧二维码（同网、热点、4G/5G 跨网均可直接配对）。";
                        syncStatus();
                    }
                    catch (Exception ex)
                    {
                        clearInvite();
                        tip.Text = "未能生成配对码";
                        statusLabel.Text = "未能生成配对码：" + ex.Message;
                    }
                };

                devices.SelectedIndexChanged += delegate { revokeBtn.Enabled = devices.SelectedItem != null; };

                directToggle.Click += delegate {
                    try
                    {
                        if (tunnelService.DirectRunning) { tunnelService.StopDirect(); tunnelPrefs.DirectEnabled = false; }
                        else { tunnelService.StartDirect(tunnelPrefs.DirectPort); tunnelPrefs.DirectEnabled = true; }
                        tunnelPrefs.Save();
                        RefreshTunnelHomeQr();
                        if (home != null) home.Sync();
                        generateInvite();
                    }
                    catch (Exception ex) { statusLabel.Text = "直连操作失败：" + ex.Message; }
                };

                relayToggle.Click += delegate {
                    try
                    {
                        if (tunnelService.RelayEnabled)
                        {
                            tunnelService.StopRelay();
                            tunnelPrefs.RelayEnabled = false;
                            tunnelPrefs.Save();
                        }
                        else
                        {
                            string url = TunnelPreferences.NormalizeRelayUrl(relayBox.Text);
                            if (url.Length == 0) throw new FormatException("请先填写中继地址");
                            tunnelPrefs.RelayUrl = url;
                            tunnelPrefs.RelayEnabled = true;
                            tunnelPrefs.Save();
                            tunnelService.StartRelay(url);
                        }
                        RefreshTunnelHomeQr();
                        if (home != null) home.Sync();
                        generateInvite();
                    }
                    catch (Exception ex) { statusLabel.Text = ex.Message; }
                };

                revokeBtn.Click += delegate {
                    string id = devices.SelectedItem as string;
                    if (id == null) return;
                    if (MessageBox.Show(page, "撤销手机 " + id.Substring(0, 12) + " 的配对授权？\n会立即断开该手机的加密连接并同步撤销中继权限。",
                        "撤销配对", MessageBoxButtons.YesNo, MessageBoxIcon.Question, MessageBoxDefaultButton.Button2) != DialogResult.Yes)
                        return;
                    store.Revoke(id);
                    refreshDevices();
                    statusLabel.Text = "已撤销 " + id.Substring(0, 12) + " 并断开其活动会话。";
                };

                genBtn.Click += delegate { generateInvite(); };
                approveBtn.Click += delegate { if (shown != null && invite != null) invite.Decide(shown, true); };
                rejectBtn.Click += delegate { if (shown != null && invite != null) invite.Decide(shown, false); };

                timer.Tick += delegate {
                    syncStatus();
                    if (invite == null) return;
                    long sec = (invite.Remaining + 999) / 1000;
                    if (invite.Closed || sec == 0)
                    {
                        bool accepted = invite.Accepted;
                        clearInvite();
                        refreshDevices();
                        if (accepted)
                        {
                            tunnelService.SyncRelayPolicy();
                            if (home != null) home.Sync();
                        }
                        tip.Text = accepted ? "配对成功 ✓" : sec == 0 ? "配对码已过期" : "已拒绝配对";
                        statusLabel.Text = accepted
                            ? "绑定完成！手机以后无需 OpenSSH 或密码，同网/热点/跨网均可自动连接。"
                            : "点「刷新配对码」可重新生成。";
                        return;
                    }
                    shown = invite.Pending;
                    if (shown != null)
                    {
                        tip.Text = "收到手机配对请求\n" + shown.Substring(0, 12) + "\n核对一致后点下方「批准配对」";
                        tip.Visible = true;
                        approveBtn.Enabled = rejectBtn.Enabled = true;
                    }
                    statusLabel.Text = (shown == null ? "等待手机扫码中… 剩余 " : "确认手机编号一致后点「批准配对」。剩余 ") + sec + " 秒";
                };

                refreshDevices();
                generateInvite();
                timer.Start();
                try { page.ShowDialog(DialogOwner); }
                finally { timer.Stop(); clearInvite(); RefreshTunnelHomeQr(); if (home != null) home.Sync(); }
            }
        }
    }
}
