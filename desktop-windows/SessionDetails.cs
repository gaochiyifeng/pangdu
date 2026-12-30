using System;
using System.Drawing;
using System.Windows.Forms;

namespace Pangdu.Link
{
    // The identity is the live operation, never a window handle, phone code or history item.
    internal sealed class SessionSlot
    {
        internal readonly string Name, StopLabel, Question;
        internal readonly int StartSlot;
        internal readonly string Folder;
        private readonly Func<object> current;
        private readonly Func<string> status;
        private readonly Action stop;

        internal SessionSlot(string name, string stopLabel, string question,
            Func<object> operation, Func<string> describe, Action end, int startSlot = 0, string folder = null)
        {
            Name = name; StopLabel = stopLabel; Question = question;
            current = operation; status = describe; stop = end;
            StartSlot = startSlot; Folder = folder;
        }

        internal object Current { get { return current(); } }
        internal string Summary { get { return status(); } }

        internal bool TryStop(object shown, Func<bool> confirm)
        {
            // The nested Windows message loop can service disconnects while confirmation is open.
            if (shown == null || !ReferenceEquals(shown, current()) || !confirm() ||
                !ReferenceEquals(shown, current())) return false;
            stop();
            return true;
        }
    }

    internal sealed partial class PairingWindow
    {
        private readonly SessionJournal[] lastAgents = new SessionJournal[2];
        private SessionJournal lastTerminal;
        private TerminalWindow terminalWindow;
        private Form sessionDetails;

        private static string StopQuestion(int slot, AgentHost host)
        {
            return "停止智能体 " + slot + " · " + host.Program + "？\n" + host.Folder +
                "\n\n该项目未完成的任务会中止，手机将无法接回。其他会话继续运行。";
        }

        private void StopWithConfirmation(int slot)
        {
            var target = LiveAgent(slot);
            if (target == null) return;
            if (MessageBox.Show(sessionDetails ?? this, StopQuestion(slot, target),
                "停止托管会话", MessageBoxButtons.YesNo, MessageBoxIcon.Warning,
                MessageBoxDefaultButton.Button2) == DialogResult.Yes &&
                LiveAgent(slot) == target) EndSession(slot);
        }

        private SessionSlot AgentRow(int slot)
        {
            var agent = LiveAgent(slot);
            if (agent == null)
                return new SessionSlot("智能体 " + slot, "启动托管", "", () => null,
                    () => "选择程序和工作目录", delegate {}, slot);
            return new SessionSlot("智能体 " + slot, "停止托管", StopQuestion(slot, agent),
                () => LiveAgent(slot) == agent ? agent : null,
                () => agent.Finished ? "已停止" : agent.Program + "\r\n" + agent.Status,
                () => EndSession(slot), 0, agent.Folder);
        }

        private void ReturnToSession()
        {
            if (sessionDetails != null && !sessionDetails.IsDisposed) { sessionDetails.Activate(); return; }
            if (terminalWindow != null && !terminalWindow.IsDisposed) { terminalWindow.Activate(); return; }
            if (transferWindow != null && !transferWindow.IsDisposed) { transferWindow.Activate(); return; }
            if (!Visible) RestoreWindow();
            ViewSessions();
        }

        private void ViewSessions()
        {
            if (sessionDetails != null) { sessionDetails.Activate(); return; }
            Form parent = (Form)terminalWindow ?? (Form)transferWindow ?? DialogOwner;
            UpdateSession();
            var terminal = terminalWindow;
            var transfer = transferWindow;
            var items = new[] {
                AgentRow(1), AgentRow(2),
                new SessionSlot("本机终端", "结束终端", "结束本机终端并断开手机？正在运行的任务可能中止。",
                    () => terminal != null && terminalWindow == terminal ? terminal.LiveConsole : null,
                    () => terminal == null ? "未启动" : terminal.Summary, () => terminal.EndFromOverview()),
                new SessionSlot("远程桌面 60FPS", "查看状态", "",
                    () => null,
                    () => NativeRemoteBridge.IsHostRunning() ? "内置 60FPS 内核后台就绪" : "自动待命中",
                    delegate { ChooseMonitor(); }),
                new SessionSlot("文件互传", "取消传输", "取消本次文件传输？已完成的文件不会被删除。",
                    () => transfer != null && transferWindow == transfer && transfer.Pending ? transfer : null,
                    () => transfer == null ? "未开启" : transfer.Summary, () => transfer.CancelFromOverview())
            };
            int start = 0;
            using (var page = CreateSessionPage(lastAgents[0], lastAgents[1],
                terminal == null ? lastTerminal : terminal.Journal, items))
            {
                sessionDetails = page;
                try { if (page.ShowDialog(parent) == DialogResult.Retry) start = (int)page.Tag; }
                finally { sessionDetails = null; }
            }
            if (start != 0) ShowAgent(start, parent);
        }

        internal static Form CreateSessionPage(SessionJournal agent, SessionJournal second, SessionJournal terminal, SessionSlot[] items)
        {
            var page = Page("胖嘟连接助手 · 会话动态", 572);
            Caption(page, "会话动态", 22, 9, 181, 39, 15, Ink, true);
            var subtitle = Caption(page, "", 194, 14, 320, 32, 9, Muted);
            subtitle.TextAlign = ContentAlignment.MiddleRight;
            var updates = new Action[items.Length];
            var folders = new ToolTip();
            page.Disposed += delegate { folders.Dispose(); };
            for (int i = 0; i < items.Length; ++i)
            {
                var item = items[i];
                int y = 58 + i * 49;
                Caption(page, item.Name, 24, y, 90, 36, 10, Ink, true);
                var detail = Caption(page, "", 119, y - 3, 269, 42, 9, Muted);
                if (item.Folder != null)
                {
                    detail.AccessibleDescription = item.Folder;
                    folders.SetToolTip(detail, item.Folder);
                }
                var end = ActionButton(page, item.StopLabel, 396, y, 117, false);
                end.ForeColor = item.StartSlot == 0 ? Color.Firebrick : Purple;
                end.AccessibleName = item.Name + " · " + item.StopLabel;
                object displayed = null;
                updates[i] = delegate {
                    displayed = item.Current;
                    detail.Text = item.Summary;
                    end.Enabled = displayed != null || item.StartSlot != 0;
                    detail.ForeColor = displayed != null ? Purple : Muted;
                };
                end.Click += delegate {
                    if (item.StartSlot != 0)
                    {
                        page.Tag = item.StartSlot;
                        page.DialogResult = DialogResult.Retry;
                        return;
                    }
                    if (item.TryStop(displayed, () => MessageBox.Show(page, item.Question,
                        item.StopLabel, MessageBoxButtons.YesNo, MessageBoxIcon.Warning,
                        MessageBoxDefaultButton.Button2) == DialogResult.Yes))
                        page.DialogResult = DialogResult.OK;
                };
            }
            Caption(page, "最近记录", 24, 305, 489, 30, 10, Ink, true);
            var history = new TextBox { ReadOnly = true, Multiline = true, ScrollBars = ScrollBars.Vertical,
                BackColor = Color.FromArgb(246,245,251), ForeColor = Ink, BorderStyle = BorderStyle.None,
                Bounds = new Rectangle(25, 340, 487, 95), AccessibleName = "最近会话状态" };
            page.Controls.Add(history);
            var help = Caption(page, "", 23, 441, 490, 65, 9, Muted);
            var clear = ActionButton(page, "清空动态", 24, 516, 110, false);
            clear.Click += delegate {
                if (agent != null) agent.Clear();
                if (second != null) second.Clear();
                if (terminal != null) terminal.Clear();
            };
            var back = ActionButton(page, "返回", 398, 516, 115, true);
            back.DialogResult = DialogResult.Cancel;
            page.CancelButton = back;
            var timer = new Timer { Interval = 400 };
            int previousAgent = -1, previousSecond = -1, previousTerminal = -1;
            bool previousLive = false, first = true;
            Action refresh = delegate {
                foreach (var update in updates) update();
                bool active = items[0].Current != null || items[1].Current != null;
                int a = agent == null ? 0 : agent.Revision;
                int b = terminal == null ? 0 : terminal.Revision;
                int c = second == null ? 0 : second.Revision;
                if (!first && previousAgent == a && previousSecond == c && previousTerminal == b && previousLive == active) return;
                first = false; previousLive = active; previousAgent = a; previousSecond = c; previousTerminal = b;
                subtitle.Text = active ? "将鼠标移到智能体状态上查看工作目录" : "仅显示当前助手管理的会话";
                string[] one = agent == null ? new string[0] : agent.Recent();
                string[] two = second == null ? new string[0] : second.Recent();
                string[] three = terminal == null ? new string[0] : terminal.Recent();
                clear.Enabled = one.Length > 0 || two.Length > 0 || three.Length > 0;
                history.Text = !clear.Enabled ? "暂无记录" : (one.Length == 0 ? "" :
                    "智能体 1\r\n" + String.Join("\r\n", one) + "\r\n\r\n") + (two.Length == 0 ? "" :
                    "智能体 2\r\n" + String.Join("\r\n", two) + "\r\n\r\n") + (three.Length == 0 ? "" :
                    "本机终端\r\n" + String.Join("\r\n", three));
                history.SelectionStart = 0;
                help.Text = active ? "关闭此页不会停止任务。请在手机上选择相同编号、智能体和目录。两个会话分别确认权限，旧版手机只能使用智能体 1。" :
                    "只保留每个智能体和本机终端最近一次会话的状态变化。关闭助手会清空记录，已结束的会话不能恢复。";
            };
            refresh();
            timer.Tick += delegate { refresh(); };
            page.Shown += delegate { timer.Start(); };
            page.Disposed += delegate { timer.Dispose(); };
            return page;
        }
    }
}
