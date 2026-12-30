using System;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Windows.Forms;

namespace Pangdu.Link
{
    internal sealed partial class PairingWindow
    {
        private readonly LocalDiagnostics diagnostics = new LocalDiagnostics();
        private LoginShortcut login;
        private Label running;
        private Button startup;

        private static Form Page(string title, int height)
        {
            var form = new Form {
                Text = title, ClientSize = new Size(538, height), BackColor = Color.White,
                MinimizeBox = false, MaximizeBox = false, Font = new Font("Microsoft YaHei UI", 10F),
                StartPosition = FormStartPosition.CenterScreen, FormBorderStyle = FormBorderStyle.FixedDialog
            };
            PairingWindow.ApplyCrispTitleBar(form);
            return form;
        }

        internal static Form Welcome(bool atLogin)
        {
            var page = Page("胖嘟连接助手 · 使用指引", 404);
            Caption(page, atLogin ? "登录后，按需连接手机" : "第一次用手机连接电脑", 24, 17, 489, 38, 16, Ink, true);
            Caption(page, "1    在首页点「连接检查」", 24, 67, 490, 26, 11, Purple, true);
            Caption(page, "先连同一可信网络，核对 Windows 账号和 OpenSSH 服务。要配对或传文件，请按提示准备手机助手。", 24, 93, 490, 48, 10, Ink);
            Caption(page, "2    扫码保存，再核对指纹登录", 24, 151, 490, 26, 11, Purple, true);
            Caption(page, "在手机「我的电脑」点「扫码添加」，扫首页普通码。确认两端 SSH 指纹完全一致后，用有登录权限的账号连接。", 24, 177, 490, 48, 10, Ink);
            Caption(page, "3    按需授权", 24, 235, 490, 26, 11, Purple, true);
            Caption(page, "文件互传或跨网找回需另扫「配对手机」里的配对码，核对手机标识后在电脑批准。跨网仍需直连。共享桌面需逐次确认，控制另行批准。", 24, 262, 490, 62, 10, Ink);
            if (atLogin)
            {
                var exit = ActionButton(page, "退出", 278, 345, 98, false);
                exit.DialogResult = DialogResult.Cancel;
                page.CancelButton = exit;
            }
            var open = ActionButton(page, atLogin ? "显示连接码" : "知道了", 386, 345, 126, true);
            open.DialogResult = DialogResult.OK;
            page.AcceptButton = open;
            return page;
        }

        internal static Form DiagnosticsPage(LocalDiagnostics log, LocalInfo info, bool session, ShortcutState state)
        {
            var dialog = Page("胖嘟连接助手 · 本地诊断", 456);
            var summary = new TextBox {
                ReadOnly = true, Multiline = true, ScrollBars = ScrollBars.Vertical, BorderStyle = BorderStyle.None,
                BackColor = Color.FromArgb(247, 245, 252), ForeColor = Ink, Bounds = new Rectangle(24, 24, 490, 300),
                Text = log.Describe(info, session, state), AccessibleName = "本机状态和本次记录"
            };
            dialog.Controls.Add(summary);
            Caption(dialog, "只保留最近 20 条状态，退出即清空。不会上传、读取对话或记录账号及地址。", 22, 330, 490, 55, 9, Muted);
            ActionButton(dialog, "清空记录", 24, 395, 106, false).Click += delegate {
                log.Clear(); summary.Text = log.Describe(info, session, state);
            };
            var close = ActionButton(dialog, "关闭", 410, 395, 104, true);
            close.DialogResult = DialogResult.OK;
            dialog.CancelButton = close;
            return dialog;
        }

        private void ShowDiagnostics()
        {
            using (var dialog = DiagnosticsPage(diagnostics, local, Hosting, LoginState()))
                dialog.ShowDialog(this);
        }

        private ShortcutState LoginState() { return login == null ? ShortcutState.Off : login.State(); }

        private void DrawState()
        {
            var first = LiveAgent(1);
            var second = LiveAgent(2);
            bool active = first != null || second != null;
            string summary = (first == null ? "" : "1 · " + first.Status) +
                (first != null && second != null ? "   " : "") +
                (second == null ? "" : "2 · " + second.Status);
            Text = "胖嘟连接助手" + (active ? "  ·  " + summary : "");
            agentsButton.Text = active ? "管理智能体会话" : "智能体会话";
            running.Text = active ? "托管中 · 查看动态" : "会话动态  ›";
            running.ForeColor = active ? Purple : Muted;
            if (tray != null) tray.Text = active ? "胖嘟 · " + summary : "胖嘟连接助手 · 无托管任务";
        }

        private void DrawStartup()
        {
            var state = LoginState();
            startup.Text = state == ShortcutState.Enabled ? "登录启动 · 已添加" :
                state == ShortcutState.Off ? "登录启动 · 关闭" : "登录启动 · 检查";
        }

        private void ToggleLogin()
        {
            if (login == null) return;
            var state = login.State();
            if (state != ShortcutState.Off && state != ShortcutState.Enabled)
            {
                MessageBox.Show(this, "无法确认当前用户的启动快捷方式。请在文件资源管理器输入 shell:startup，检查同名文件。助手不会覆盖或移除其他文件。", "检查登录启动");
                DrawStartup();
                return;
            }
            bool add = state == ShortcutState.Off;
            string note = add
                ? "是否在当前用户的启动文件夹中添加快捷方式？\n\n登录 Windows 后只显示使用指引。连接码、终端和智能体都不会自动开启。可以在这里随时关闭。"
                : "移除此助手的启动快捷方式？\n\n不会停止本次运行。";
            if (MessageBox.Show(this, note, "登录启动", MessageBoxButtons.YesNo, MessageBoxIcon.Question,
                MessageBoxDefaultButton.Button2) != DialogResult.Yes) return;
            if (login.Change(state, add)) diagnostics.Add(add ? DesktopEvent.StartupAdded : DesktopEvent.StartupRemoved);
            else MessageBox.Show(this, "没有完成更改。请检查启动文件夹是否允许写入或同名项目是否已经变化。", "登录启动");
            DrawStartup();
        }

        private void UninstallGuide()
        {
            if (login == null) return;
            var state = login.State();
            var note = "这是便携程序。继续后将停止所有智能体会话、退出助手并在资源管理器中选中程序文件。\n\n" +
                (state == ShortcutState.Enabled ? "同时移除本程序为当前用户添加的启动快捷方式。\n\n" :
                state == ShortcutState.Off ? "" : "启动快捷方式状态不明，保留同名文件。请在 shell:startup 中自行核对。\n\n") +
                "退出后请仅删除选中的程序。如曾准备手机助手，请核对并另行移除本人复制的 %USERPROFILE%\\pangdu-link.exe。手机书签、SSH 授权和工作文件需单独管理。";
            if (MessageBox.Show(this, note, "退出并定位卸载文件", MessageBoxButtons.OKCancel, MessageBoxIcon.Information,
                MessageBoxDefaultButton.Button2) != DialogResult.OK) return;
            if (state == ShortcutState.Enabled && !login.Change(state, false))
            {
                MessageBox.Show(this, "移除启动快捷方式失败，请先检查登录启动设置。", "尚未退出");
                DrawStartup(); return;
            }
            DrawStartup();
            try
            {
                string explorer = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.Windows), "explorer.exe");
                using (Process.Start(explorer, "/select,\"" + Application.ExecutablePath + "\"")) { }
            }
            catch (Exception)
            {
                MessageBox.Show(this, "无法打开资源管理器。退出后请手动定位程序文件。\n" + Application.ExecutablePath, "卸载指引");
            }
            EndSession(1);
            EndSession(2);
            Close();
        }

        private void DesktopControls(bool real)
        {
            if (real)
                login = new LoginShortcut(Environment.GetFolderPath(Environment.SpecialFolder.Startup), Application.ExecutablePath);
            running = Caption(this, "", 28, 547, 119, 32, 9, Muted);
            running.Cursor = Cursors.Hand;
            running.TabStop = true;
            running.Click += delegate { ViewSessions(); };
            SetupUpdates(real);
            startup = ActionButton(this, "", 358, 545, 142, false);
            startup.Click += delegate { ToggleLogin(); };
            ActionButton(this, "使用指引", 253, 545, 97, false).Click += delegate {
                using (var dialog = Welcome(false)) dialog.ShowDialog(this);
            };
            ActionButton(this, "本地诊断", 508, 545, 99, false).Click += delegate { ShowDiagnostics(); };
            ActionButton(this, "卸载指引", 615, 545, 97, false).Click += delegate { UninstallGuide(); };
            ActionButton(this, "退出", 720, 545, 64, false).Click += delegate { Close(); };
            diagnostics.Add(DesktopEvent.Opened);
            DrawState();
            DrawStartup();
            FormClosing += delegate(object sender, FormClosingEventArgs args) {
                if (!Modal && args.CloseReason == CloseReason.UserClosing && tray != null && !allowRealExit)
                {
                    // Like ToDesk / WeChat: clicking X hides cleanly into system tray to keep PC online for remote control!
                    args.Cancel = true;
                    Hide();
                    diagnostics.Add(DesktopEvent.Minimized);
                    if (!closeToTrayNotified)
                    {
                        closeToTrayNotified = true;
                        try
                        {
                            tray.ShowBalloonTip(2800, "胖嘟仍在后台保持远程在线",
                                "点右上角 × 已自动缩进系统托盘；如需彻底关闭，请右键托盘图标选「完全退出胖嘟」。",
                                ToolTipIcon.Info);
                        }
                        catch { }
                    }
                    return;
                }
                if (!Modal && args.CloseReason == CloseReason.UserClosing && Hosting &&
                    MessageBox.Show(this, "退出助手会结束所有托管的智能体任务。要保留任务，请取消并最小化窗口。",
                        "确认退出", MessageBoxButtons.YesNo, MessageBoxIcon.Question, MessageBoxDefaultButton.Button2) != DialogResult.Yes)
                    args.Cancel = true;
            };
        }
    }
}
