using System;
using System.Net.NetworkInformation;
using System.Windows.Forms;

namespace Pangdu.Link
{
    internal sealed partial class PairingWindow
    {
        private LanDiscovery lan;
        private Button lanToggle;

        private void DiscoveryControls()
        {
            lanToggle = ActionButton(this, "允许同网发现", 300, 17, 164, false);
            lanToggle.Click += delegate { ToggleDiscovery(); };
            Disposed += delegate { StopDiscovery(); };
        }

        private void ToggleDiscovery()
        {
                if (lan != null) { StopDiscovery(); return; }
                ushort number;
                if (!UInt16.TryParse(port.Text, out number) || number == 0 || String.IsNullOrEmpty(local.Fingerprint))
                {
                    MessageBox.Show(DialogOwner, "请先启用 OpenSSH，刷新电脑指纹并核对 SSH 端口。", "同网发现");
                    return;
                }
                if (MessageBox.Show(DialogOwner, "同网设备可看到胖嘟的设备标识、本机地址和 SSH 端口。仅在可信网络开启。登录仍需授权。\n\n关闭助手或切换网络会停止发现。",
                    "允许同网发现？", MessageBoxButtons.YesNo, MessageBoxIcon.Question,
                    MessageBoxDefaultButton.Button2) != DialogResult.Yes) return;
                LanDiscovery current = null;
                current = new LanDiscovery(delegate(LanDiscovery.Phase state) {
                    PostDiscovery(delegate { if (current == lan) DrawDiscovery(state); });
                });
                try
                {
                    lan = current;
                    DrawDiscovery(LanDiscovery.Phase.Starting);
                    NetworkChange.NetworkAddressChanged += AddressChanged;
                    current.Start(local.Fingerprint, Selected(host), number);
                }
                catch (Exception ex)
                {
                    current.Dispose();
                    DrawDiscovery(LanDiscovery.Phase.Off);
                    MessageBox.Show(DialogOwner, ex is FormatException ? ex.Message :
                        "Windows 无法发布同网服务。仍可扫码或手动连接。", "同网发现");
                }
        }

        private void AddressChanged(object sender, EventArgs args)
        {
            PostDiscovery(delegate { StopDiscovery(); });
        }

        private void PostDiscovery(Action action)
        {
            try { if (IsHandleCreated && !IsDisposed) BeginInvoke(action); }
            catch (InvalidOperationException) { /* Window closed while Windows completed the request. */ }
        }

        private void StopDiscovery()
        {
            if (lan == null) return;
            NetworkChange.NetworkAddressChanged -= AddressChanged;
            if (!IsDisposed) DrawDiscovery(LanDiscovery.Phase.Stopping);
            lan.Dispose();
        }

        private void DrawDiscovery(LanDiscovery.Phase state)
        {
            if (IsDisposed || lanToggle.IsDisposed) return;
            if (state == LanDiscovery.Phase.Off || state == LanDiscovery.Phase.Failed)
            {
                NetworkChange.NetworkAddressChanged -= AddressChanged;
                lan = null;
            }
            lanToggle.Enabled = state != LanDiscovery.Phase.Stopping;
            lanToggle.Text = state == LanDiscovery.Phase.Starting ? "正在开启 · 取消" :
                state == LanDiscovery.Phase.Stopping ? "正在关闭…" :
                state == LanDiscovery.Phase.Published ? "停止同网发现" :
                state == LanDiscovery.Phase.StopFailed ? "重试关闭发现" : "允许同网发现";
            if (state == LanDiscovery.Phase.Failed)
                MessageBox.Show(DialogOwner, "同网发现未能开启。请检查本机网络、刷新后重试。", "同网发现");
            if (state == LanDiscovery.Phase.StopFailed)
                MessageBox.Show(DialogOwner, "Windows 未确认撤销，请重试或退出助手停止发布。", "同网发现");
        }
    }
}
