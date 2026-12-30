using System;
using System.Drawing;
using System.Linq;
using System.Windows.Forms;

namespace Pangdu.Link
{
    internal sealed partial class PairingWindow
    {
        private Presence presence;
        private PresencePreferences presencePreferences = null;
        private string presenceNotice;

        // Called by Program.Main only, never from window creation or an SSH subcommand.
        internal void RestorePresence()
        {
#if !TERMINAL_TESTS
            try
            {
                presencePreferences = new PresencePreferences(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData));
                presence = presencePreferences.Restore(local, PhoneTrust.Current(), LocalInfo.Read, null);
                if (presence != null)
                {
                    binding = true;
                    try { port.Text = presence.Port.ToString(System.Globalization.CultureInfo.InvariantCulture); }
                    finally { binding = false; }
                    RefreshImage();
                }
            }
            catch (Exception) { presenceNotice = "未能恢复自建地址簿，请检查本机配对和设置。"; }
#endif
        }

        private string PresenceLabel()
        {
            if (presence == null || !presence.Active) return "自建地址簿";
            return "自建地址簿 · " + (presence.Stopping ? "停止中" : presence.Retrying ? "重试中" : "已开启");
        }

        private void ShowPresence(Form owner, PhoneTrust store)
        {
            using (var page = Page("胖嘟连接助手 · 自建地址簿", 592))
            using (var timer = new Timer { Interval = 250 })
            {
                Caption(page, "跨网找回这台电脑", 22, 12, 490, 36, 15, Ink, true);
                Caption(page, "每 30 秒向指定服务发送电脑标识、所选手机标识、公网 IP 和 SSH 端口。没有公网 IP 时仅更新在线状态。不会上传账号或主机名。",
                    24, 51, 491, 55, 10, Muted);
                string fingerprint = local.Fingerprint;
                var machine = Input(page, "本机标识 · 供自建服务配置", 24, 490, 112,
                    PhoneProof.ValidHost(fingerprint) ? Presence.HostId(fingerprint) : "请先刷新本机 SSH 指纹", 64);
                machine.Font = new Font("Consolas", 9F);
                machine.ReadOnly = true;
                var address = Input(page, "自建服务地址 · https://域名 或 https://域名:端口", 24, 490, 170,
                    presence == null ? "" : presence.Origin.GetLeftPart(UriPartial.Authority), 268);
                var key = Input(page, "发布密钥 · 64 位十六进制", 24, 490, 229, "", 128);
                key.UseSystemPasswordChar = true;
                Caption(page, "允许查询的本人手机", 24, 288, 490, 24, 10, Ink, true);
                var devices = new CheckedListBox {
                    Bounds = new Rectangle(24, 316, 490, 92), AccessibleName = "允许查询的本人手机",
                    CheckOnClick = true, IntegralHeight = false, HorizontalScrollbar = true,
                    ForeColor = Ink, Font = new Font("Consolas", 10F)
                };
                page.Controls.Add(devices);
                var resume = new CheckBox {
                    Text = "下次自动开启 · 用当前 Windows 账户加密保存配置和密钥",
                    Bounds = new Rectangle(24, 414, 490, 30), ForeColor = Ink,
                    Checked = presence != null && presence.Remembered, Enabled = presencePreferences != null
                };
                page.Controls.Add(resume);
                var detail = Caption(page, "", 24, 446, 490, 43, 10, Purple);
                Caption(page, "退出助手停止本次发布，记录 90 秒后失效。手动停止会删除保存的配置。", 24, 492, 490, 30, 9, Muted);
                var close = ActionButton(page, "返回", 24, 535, 103, false);
                close.DialogResult = DialogResult.Cancel;
                page.CancelButton = close;
                var toggle = ActionButton(page, "本次开启", 350, 535, 164, true);
                string error = presenceNotice;
                try
                {
                    foreach (var id in store.Devices().Where(id => store.Has(id, fingerprint)).OrderBy(id => id))
                        devices.Items.Add(id, presence != null && presence.Active && presence.Includes(id));
                }
                catch (Exception) { devices.Items.Clear(); error = "无法读取配对资料，请返回后重新打开。"; }
                Action draw = delegate {
                    bool on = presence != null && presence.Active;
                    bool stopping = on && presence.Stopping;
                    bool cleanup = presence != null && presence.CleanupFailed;
                    if (on) resume.Checked = presence.Remembered;
                    resume.Enabled = !cleanup && !stopping && presencePreferences != null;
                    toggle.Text = stopping ? "正在停止…" : cleanup ? "重试清除配置" : on ?
                        (presence.Remembered ? "停止并清除" : "停止发布") : resume.Checked ? "保存并开启" : "本次开启";
                    toggle.Enabled = on ? !stopping : cleanup || devices.Items.Count != 0;
                    address.Enabled = key.Enabled = devices.Enabled = !on;
                    detail.Text = cleanup ? "未能清除自动开启配置，请检查当前用户目录后重试。" : error ?? (presence != null ? presence.Status :
                        devices.Items.Count == 0 ? "请先完成本人手机的配对。" : "默认关闭。仅向你信任的自建服务发布。");
                };
                resume.Click += delegate {
                    error = null;
                    if (presence != null && presence.Active)
                    {
                        try { presence.SetRemembered(resume.Checked ? presencePreferences : null); }
                        catch (Exception) { error = "无法更改自动开启设置，请检查本机配对和用户目录。"; }
                    }
                    draw();
                };
                toggle.Click += delegate {
                    error = presenceNotice = null;
                    if (presence != null && (presence.Active || presence.CleanupFailed))
                    {
                        presence.Stop();
                        resume.Checked = presence.Remembered;
                        draw();
                        return;
                    }
                    try
                    {
                        var info = LocalInfo.Read();
                        if (info.Fingerprint != fingerprint) throw new FormatException("SSH 指纹已变化，请刷新后重新配对。");
                        if (!info.SshRunning) throw new FormatException(info.Service + "，请启动后重试。");
                        presence = new Presence(address.Text.Trim(), key.Text, fingerprint, ConnectionCard.ReadPort(port.Text),
                            store, devices.CheckedItems.Cast<string>().ToArray(), remember: resume.Checked ? presencePreferences : null);
                        key.Clear();
                        key.ClearUndo();
                    }
                    catch (FormatException ex) { error = ex.Message; }
                    catch (Exception) { error = "无法开启，请检查手机配对和自建服务配置。"; }
                    draw();
                };
                draw();
                timer.Tick += delegate { draw(); };
                timer.Start();
                try { page.ShowDialog(owner); }
                finally { timer.Stop(); key.Clear(); key.ClearUndo(); }
            }
        }
    }
}
