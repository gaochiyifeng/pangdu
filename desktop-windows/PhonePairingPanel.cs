using System;
using System.Diagnostics;
using System.Drawing;
using System.Collections.Generic;
using System.Linq;
using System.IO;
using System.Windows.Forms;

namespace Pangdu.Link
{
    internal sealed partial class PairingWindow
    {
        internal sealed class PhoneRow
        {
            internal string Id;
            internal bool Paired, Login, LoginUnknown, PairingUnknown;
            public override string ToString()
            {
                string state = Login ? (Paired ? "配对+SSH" : PairingUnknown ? "SSH·配对待核" : "仅 SSH")
                    : LoginUnknown ? "配对·SSH 待核" : "配对";
                return Id.Substring(0, 12) + "  " + state;
            }
        }

        private void ManagePhones()
        {
            using (var page = Page("胖嘟连接助手 · 配对手机", 574))
            using (var timer = new Timer { Interval = 250 })
            {
                var watch = Stopwatch.StartNew();
                var store = PhoneTrust.Current();
                PhoneInvitation invite = null;
                string shown = null, listenerNote = "";
                Caption(page, "配对手机", 22, 12, 158, 36, 15, Ink, true);
                var check = ActionButton(page, "连接检查", 194, 12, 130, false);
                var book = ActionButton(page, PresenceLabel(), 336, 12, 179, false);
                book.Click += delegate { ShowPresence(page, store); };
                Caption(page, "首次使用先点「连接检查」。应用配对与 SSH 登录独立授权。\n撤销配对不会移除公钥，移除公钥也不会断开已有 SSH 登录。",
                    24, 50, 490, 48, 10, Muted);
                var qr = new PictureBox { Bounds = new Rectangle(20, 106, 274, 274),
                    AccessibleName = "一次性配对码", SizeMode = PictureBoxSizeMode.CenterImage };
                page.Controls.Add(qr);
                var tip = Caption(page, "点击「生成配对码」后，用胖嘟扫一扫。\n核对手机标识一致再批准。", 24, 142, 266, 194, 11, Purple, true);
                tip.TextAlign = ContentAlignment.MiddleCenter;
                tip.BringToFront();
                Caption(page, "手机与授权", 310, 106, 118, 28, 11, Ink, true);
                var reload = ActionButton(page, "刷新", 431, 101, 84, false);
                var devices = new ListBox { Bounds = new Rectangle(310, 141, 205, 136),
                    AccessibleName = "手机与授权", HorizontalScrollbar = true, IntegralHeight = false,
                    ForeColor = Ink, Font = new Font("Consolas", 10F) };
                page.Controls.Add(devices);
                var revoke = ActionButton(page, "撤销应用配对", 310, 283, 205, false);
                var removeLogin = ActionButton(page, "移除 SSH 登录公钥", 310, 335, 205, false);
                Func<string, bool> confirmKey = text => MessageBox.Show(page, text, "确认 SSH 登录授权",
                    MessageBoxButtons.YesNo, MessageBoxIcon.Warning, MessageBoxDefaultButton.Button2) == DialogResult.Yes;
                var status = Caption(page, "", 24, 388, 491, 58, 10, Muted);
                // Keep inspection warnings separate from countdowns and action results, even for an empty list.
                var warning = Caption(page, "", 24, 447, 491, 56, 10, Color.Maroon);
                var start = ActionButton(page, "生成配对码", 22, 513, 145, true);
                var approve = ActionButton(page, "批准配对", 179, 513, 115, true);
                var reject = ActionButton(page, "拒绝", 306, 513, 90, false);
                var close = ActionButton(page, "关闭", 405, 513, 110, false);
                close.DialogResult = DialogResult.Cancel;
                page.CancelButton = close;
                approve.Enabled = reject.Enabled = false;
                Action refresh = delegate {
                    devices.Items.Clear();
                    var paired = new HashSet<string>();
                    bool pairingUnknown = false;
                    try { paired.UnionWith(store.Devices()); }
                    catch (Exception) { pairingUnknown = true; }
                    string loginWarning;
                    var login = new HashSet<string>(PhoneLoginStore.Current().ManagedIds(out loginWarning));
                    warning.Text = (pairingUnknown ? "无法完整读取配对列表。\n" : "") + loginWarning;
                    foreach (string id in paired.Union(login).OrderBy(x => x))
                        devices.Items.Add(new PhoneRow { Id = id, Paired = paired.Contains(id), Login = login.Contains(id),
                            LoginUnknown = loginWarning != null && !login.Contains(id),
                            PairingUnknown = pairingUnknown && !paired.Contains(id) });
                    revoke.Enabled = removeLogin.Enabled = false;
                };
                reload.Click += delegate { refresh(); };
                Action clear = delegate {
                    if (invite != null) invite.Dispose();
                    invite = null;
                    shown = null;
                    var old = qr.Image;
                    qr.Image = null;
                    if (old != null) old.Dispose();
                    approve.Enabled = reject.Enabled = false;
                    check.Enabled = true;
                    tip.Visible = true;
                };
                check.Click += delegate {
                    using (var guide = ConnectionGuide(LocalInfo.Read, MatchingPhones, null, true))
                        guide.ShowDialog(page);
                };
                devices.SelectedIndexChanged += delegate {
                    var row = devices.SelectedItem as PhoneRow;
                    revoke.Enabled = row != null && row.Paired;
                    removeLogin.Enabled = row != null && row.Login;
                };
                removeLogin.Click += delegate {
                    var row = devices.SelectedItem as PhoneRow;
                    if (row == null || !row.Login) return;
                    try
                    {
                        string result = PhoneLoginStore.Current().Remove(row.Id, confirmKey);
                        refresh();
                        status.Text = result;
                    }
                    catch (Exception) { refresh(); status.Text = "未能确认公钥是否移除，请核对 SSH 授权文件。"; }
                };
                revoke.Click += delegate {
                    var row = devices.SelectedItem as PhoneRow;
                    if (row == null || !row.Paired) return;
                    var id = row.Id;
                    if (id == null || MessageBox.Show(page, "撤销手机 " + id.Substring(0, 12) +
                        " 的应用配对？\n会同时结束本机正在进行的桌面共享，其他手机需重新确认。\n" +
                        (Hosting ? "撤销会断开该手机已接入的所有智能体会话，本机任务继续。再次接入须重开对应托管。\n" : "") +
                        "撤销配对不会移除 SSH 公钥或断开已有 SSH 登录。" +
                        (row.LoginUnknown ? "\n该手机的 SSH 授权待核，请手动核对。" :
                         row.Login ? "\n如需移除公钥，请另点「移除 SSH 登录公钥」。" : ""), "撤销配对", MessageBoxButtons.YesNo,
                        MessageBoxIcon.Question, MessageBoxDefaultButton.Button2) != DialogResult.Yes) return;
                    try
                    {
                        store.Revoke(id);
                        if (presence != null) presence.Revoke(id);
                        refresh();
                        status.Text = "配对已撤销。SSH 授权和已有 SSH 登录不受影响。";
                    }
                    catch (Exception) { status.Text = "撤销失败，请检查当前用户目录。"; }
                };
                start.Click += delegate {
                    clear();
                    try
                    {
                        var current = LocalInfo.Read();
                        if (!String.Equals(user.Text.Trim(), current.UserName, StringComparison.OrdinalIgnoreCase))
                            throw new FormatException("请使用当前 Windows 用户名。");
                        if (!current.SshRunning) throw new FormatException(current.Service + "，请点「连接检查」。");
                        if (!PhoneProof.ValidHost(current.Fingerprint) || local.Fingerprint != current.Fingerprint)
                            throw new FormatException("请点「连接检查」，刷新并核对本机 SSH 公钥指纹。");
                        if (PhoneSetup.Current().Check() != HelperState.Match)
                            throw new FormatException("请点「连接检查」，核对默认登录目录中的手机助手。");
                        var card = current.Card(Selected(host), Selected(alternate), ConnectionCard.ReadPort(port.Text));
                        var endpoint = current.CheckListeners(card.Host, card.Alternate, card.Port);
                        listenerNote = endpoint.Confirmed ? "" : endpoint.Detail + "\n";
                        invite = new PhoneInvitation(card.Fingerprint, store, () => watch.ElapsedMilliseconds);
                        qr.Image = card.Render(qr.Width, invite.Code);
                        tip.Visible = false;
                        check.Enabled = false;
                        start.Text = "重新生成";
                        status.Text = listenerNote + "仅供本人扫码，5 分钟内有效。";
                    }
                    catch (Exception error)
                    {
                        clear();
                        tip.Text = "配对码未生成";
                        status.Text = error is FormatException ? error.Message : "请检查本机连接信息后重试。";
                    }
                };
                approve.Click += delegate { if (shown != null && invite != null) invite.Decide(shown, true); };
                reject.Click += delegate { if (shown != null && invite != null) invite.Decide(shown, false); };
                timer.Tick += delegate {
                    book.Text = PresenceLabel();
                    if (invite == null) return;
                    long seconds = (invite.Remaining + 999) / 1000;
                    if (invite.Closed || seconds == 0)
                    {
                        bool accepted = invite.Accepted;
                        string login = invite.LoginBlob;
                        string phone = invite.Pending;
                        clear();
                        refresh();
                        tip.Text = accepted ? "已完成配对" : seconds == 0 ? "配对码已过期" : "未批准配对";
                        status.Text = accepted ? "配对成功。下次连接仍需 SSH 登录。" : "请重新生成配对码后再试。";
                        if (accepted && login != null && phone != null)
                        {
                            timer.Stop();
                            try
                            {
                                string result = PhoneLoginStore.Current().Add(phone, login, confirmKey);
                                refresh();
                                status.Text = result;
                            }
                            catch (Exception) { refresh(); status.Text = "已配对，请手动核对 SSH 密钥授权。"; }
                            finally { timer.Start(); }
                        }
                        return;
                    }
                    shown = invite.Pending;
                    if (shown != null)
                    {
                        tip.Text = "请与手机核对标识\n" + shown.Substring(0, 12) +
                            (invite.LoginPrint == null ? "" : "\n\n手机公钥指纹\n" + invite.LoginPrint + "\n密钥登录稍后单独确认");
                        tip.Visible = true;
                        approve.Enabled = reject.Enabled = true;
                    }
                    status.Text = (shown == null ? listenerNote + "请用本人手机扫码。剩余 " : "仅在两端标识一致时批准。剩余 ") +
                        seconds.ToString() + " 秒";
                };
                refresh();
                timer.Start();
                try { page.ShowDialog(DialogOwner); }
                finally { timer.Stop(); clear(); }
            }
        }
    }
}
