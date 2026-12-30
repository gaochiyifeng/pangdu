using System;
using System.Drawing;
using System.IO;
using System.Windows.Forms;
using Microsoft.Win32;

namespace Pangdu.Link
{
    internal sealed partial class PairingWindow
    {
        private void ShowDesktopConsole()
        {
            if (terminalWindow != null) { terminalWindow.Activate(); return; }
            using (var window = new TerminalWindow(ViewSessions))
            {
                terminalWindow = window;
                try { window.ShowDialog(DialogOwner); }
                finally
                {
                    if (window.Journal != null) lastTerminal = window.Journal;
                    terminalWindow = null;
                }
            }
        }
    }

    internal sealed class TerminalWindow : Form
    {
        private readonly Label note;
        private readonly Button start, send, interrupt, accept, decline, clear, revoke, input;
        private readonly TextBox screen, local;
        private readonly CheckBox recent;
        private readonly Timer update = new Timer { Interval = 160 };
        private DesktopConsole console;
        private TerminalView viewer;
        private string challenge;
        private long rendered = -1;
        private bool exiting;
        private bool shared, writable;
        internal SessionJournal Journal { get; private set; }
        internal object LiveConsole { get { return viewer != null && !viewer.Stopped && console != null &&
            !console.Closed && !exiting ? console : null; } }
        internal string Summary
        {
            get
            {
                if (LiveConsole == null) return "未启动";
                if (viewer.Challenge != null) return "等待核对查看请求";
                if (!viewer.Sharing) return "本机运行 · 未分享";
                return viewer.CanInput ? "已允许手机输入" :
                    viewer.InputRequest != null ? "手机只读 · 申请输入" : "手机只读";
            }
        }
        internal void EndFromOverview() { if (LiveConsole != null) End(); }

        private Button ActionButton(string label, int x, int y, int width, Action action)
        {
            var b = new Button { Bounds = new Rectangle(x, y, width, 34), Text = label,
                FlatStyle = FlatStyle.Flat, ForeColor = Color.FromArgb(87,51,159),
                BackColor = Color.White, Cursor = Cursors.Hand };
            b.FlatAppearance.BorderColor = Color.FromArgb(218,211,232);
            b.Click += delegate { action(); };
            Controls.Add(b);
            return b;
        }

        internal TerminalWindow(Action sessions = null)
        {
            Text = "胖嘟 · 本机终端";
            Font = new Font("Microsoft YaHei UI", 10F);
            ClientSize = new Size(834, 540);
            BackColor = Color.FromArgb(246,245,251);
            StartPosition = FormStartPosition.CenterParent;
            FormBorderStyle = FormBorderStyle.FixedDialog;
            MinimizeBox = MaximizeBox = false;
            note = new Label { Bounds = new Rectangle(18, 10, 527, 45), TextAlign = ContentAlignment.MiddleLeft,
                ForeColor = Color.FromArgb(72,46,131), Text = "在电脑启动独立 PowerShell。手机每次查看都需你核对并允许。" };
            Controls.Add(note);
            ActionButton("会话动态", 552, 14, 107, delegate { if (sessions != null) sessions(); }).Enabled = sessions != null;
            start = ActionButton("启动本机终端", 670, 14, 145, StartStop);
            screen = new TextBox { Bounds = new Rectangle(18, 62, 797, 282), Multiline = true,
                ReadOnly = true, ScrollBars = ScrollBars.Vertical, WordWrap = true,
                BackColor = Color.FromArgb(29,25,41), ForeColor = Color.White, AccessibleName = "终端文字输出",
                Font = new Font("Consolas", 10.5F), BorderStyle = BorderStyle.FixedSingle };
            Controls.Add(screen);
            local = new TextBox { Bounds = new Rectangle(18,359,564,30), MaxLength = 4096,
                AccessibleName = "仅在此电脑输入", Enabled = false };
            Controls.Add(local);
            send = ActionButton("本机输入", 593, 355, 106, EnterText);
            interrupt = ActionButton("中断", 710, 355, 105, delegate { if (console != null) console.EnterLocal("\u0003"); });
            local.KeyDown += delegate(object sender, KeyEventArgs e) {
                if (e.KeyCode == Keys.Enter) { e.SuppressKeyPress = true; EnterText(); }
            };
            Controls.Add(new Label { Bounds = new Rectangle(18,395,627,50), TextAlign = ContentAlignment.MiddleLeft,
                ForeColor = Color.FromArgb(83,72,111), Text = "手机默认只读。输入需另行允许，请勿输入密码或密钥。\n断开后终端继续运行，清空会断开手机，关闭窗口会结束终端。" });
            input = ActionButton("允许手机输入", 656, 402, 159, ToggleInput);
            Deactivate += delegate { if (viewer != null && viewer.CanInput) viewer.RevokeInput(); };
            SystemEvents.SessionSwitch += SessionChanged;
            SystemEvents.PowerModeChanged += PowerChanged;
            recent = new CheckBox { Text = "同时分享近期输出（最多 2 MB）", Bounds = new Rectangle(18,463,265,36) };
            Controls.Add(recent);
            accept = ActionButton("允许查看", 286, 463, 115, delegate { Decide(true); });
            decline = ActionButton("拒绝", 411, 463, 88, delegate { Decide(false); });
            revoke = ActionButton("断开手机", 509, 463, 137, delegate { if (viewer != null) viewer.Revoke(); RefreshState(); });
            clear = ActionButton("清空本机显示", 656, 463, 159, delegate {
                if (viewer != null) viewer.Clear();
                screen.Clear(); local.Clear(); RefreshState();
            });
            update.Tick += delegate { RefreshState(); };
            RefreshState();
            FormClosing += delegate(object sender, FormClosingEventArgs e) {
                if (!exiting && console != null && !console.Closed && e.CloseReason == CloseReason.UserClosing &&
                    !ConfirmEnd()) { e.Cancel = true; return; }
                End();
            };
        }

        private void SessionChanged(object sender, SessionSwitchEventArgs args)
        {
            var view = viewer;
            if (view != null) view.Revoke();
        }

        private void PowerChanged(object sender, PowerModeChangedEventArgs args)
        {
            var view = viewer;
            if (args.Mode == PowerModes.Suspend && view != null) view.Revoke();
        }

        private bool ConfirmEnd()
        {
            return MessageBox.Show(this, "停止本机终端并断开手机？正在运行的任务可能中止。",
                "结束终端", MessageBoxButtons.OKCancel, MessageBoxIcon.Warning,
                MessageBoxDefaultButton.Button2) == DialogResult.OK;
        }

        private void Decide(bool yes)
        {
            if (viewer == null || !Visible || !ContainsFocus) return;
            if (viewer.Decide(challenge, yes, recent.Checked) && !yes) Journal.Mark(SessionEvent.Refused);
            RefreshState();
        }

        private void StartStop()
        {
            if (console != null)
            {
                if (ConfirmEnd()) End();
                return;
            }
            try
            {
                viewer = new TerminalView(TerminalView.Name);
                console = DesktopConsole.StartPowerShell(viewer.Append);
                Journal = new SessionJournal();
                Journal.Mark(SessionEvent.TerminalStarted);
                start.Text = "停止本机终端";
                rendered = -1;
                update.Start();
                RefreshState();
                local.Focus();
            }
            catch (Exception)
            {
                End();
                note.Text = "无法启动。需要 Windows 10 1809 及以上版本，并且只能打开一个共享终端。";
            }
        }

        private void ToggleInput()
        {
            if (viewer == null || !Visible || !ContainsFocus) return;
            if (viewer.CanInput) viewer.RevokeInput();
            else
            {
                var source = viewer;
                string request = source.InputRequest;
                if (request == null) return;
                var answer = MessageBox.Show(this, "允许已核对的手机向终端 " + source.SessionLabel +
                    " 输入并执行命令？\n命令会使用你的 Windows 账户权限。切换电脑窗口、断开或闲置 5 分钟后自动撤销输入。",
                    "允许本次手机输入？", MessageBoxButtons.YesNo, MessageBoxIcon.Warning, MessageBoxDefaultButton.Button2);
                if (viewer != source || source.InputRequest != request) return;
                if (answer == DialogResult.Yes && ContainsFocus) source.DecideInput(request, console);
                else source.RevokeInput();
            }
            RefreshState();
        }

        private void EnterText()
        {
            if (console == null || !Visible || !ContainsFocus) return;
            if (console.EnterLocal(local.Text + "\r")) local.Clear();
            local.Focus();
        }

        private void RefreshState()
        {
            if (viewer != null && (viewer.Stopped || console == null || console.Closed)) { End(); return; }
            bool open = viewer != null;
            local.Enabled = send.Enabled = clear.Enabled = interrupt.Enabled = open;
            revoke.Enabled = open && viewer.Sharing;
            bool enabled = open && viewer.CanInput;
            bool requested = open && viewer.InputRequest != null;
            input.Enabled = enabled || requested;
            input.Text = enabled ? "撤销手机输入" : "允许手机输入";
            if (enabled != writable && Journal != null)
            {
                writable = enabled;
                Journal.Mark(enabled ? SessionEvent.InputAllowed : SessionEvent.InputRevoked);
            }
            if (shared != revoke.Enabled && Journal != null)
            {
                shared = revoke.Enabled;
                Journal.Mark(shared ? SessionEvent.ReadOnly : SessionEvent.ReadingEnded);
            }
            string code = open ? viewer.Challenge : null;
            if (challenge != code) recent.Checked = false;
            challenge = code;
            accept.Enabled = decline.Enabled = recent.Enabled = code != null;
            if (!open) return;
            note.Text = "终端 " + viewer.SessionLabel + "  ·  " +
                (code != null ? "请比对手机核对码  " + code + "  ·  60 秒内有效"
                : enabled ? "手机可输入命令 · 切换窗口或闲置 5 分钟自动撤销"
                : requested ? "手机申请输入 · 请选择是否允许"
                : viewer.Sharing ? "手机正在只读查看 · 可随时断开" : "本机运行中 · 未向手机分享");
            Text = enabled ? "胖嘟 · 已允许手机输入" : viewer.Sharing ? "胖嘟 · 手机正在查看本机终端" : "胖嘟 · 本机终端";
            var revision = viewer.Position;
            if (revision == rendered) return;
            rendered = revision;
            screen.Text = viewer.Latest(64000).Replace("\n", "\r\n");
            screen.SelectionStart = screen.TextLength;
            screen.ScrollToCaret();
        }

        private void End()
        {
            update.Stop();
            if (Journal != null) Journal.Mark(SessionEvent.TerminalStopped);
            shared = writable = false;
            if (viewer != null) viewer.Dispose();
            if (console != null) console.Dispose();
            viewer = null; console = null;
            screen.Clear(); local.Clear();
            start.Text = "启动本机终端";
            note.Text = "本机终端已停止 · 已断开手机并清空本次记录";
            Text = "胖嘟 · 本机终端";
            RefreshState();
        }

        protected override void Dispose(bool disposing)
        {
            if (disposing && !exiting)
            {
                exiting = true;
                SystemEvents.SessionSwitch -= SessionChanged;
                SystemEvents.PowerModeChanged -= PowerChanged;
                if (viewer != null) viewer.Dispose();
                if (console != null) console.Dispose();
                update.Dispose();
            }
            base.Dispose(disposing);
        }
    }
}
