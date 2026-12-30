using System;
using System.Drawing;
using System.IO;
using System.Runtime.InteropServices;
using System.Text;
using System.Windows.Forms;
using Microsoft.Win32.SafeHandles;

namespace Pangdu.Link
{
    // Owned by the UI thread. An assistant keeps its two fixed grants together even when
    // one process exits or a phone disconnects. Never let a second window bypass the checks.
    internal sealed class HostedAgents : IDisposable
    {
        private readonly AgentHost[] hosts = new AgentHost[2];
        private readonly System.Threading.EventWaitHandle owner;
        private readonly string fixture;

        internal HostedAgents(string testPrefix = null)
        {
            if (testPrefix != null && !testPrefix.StartsWith("Pangdu.Fixture.", StringComparison.Ordinal))
                throw new ArgumentException("testPrefix");
            fixture = testPrefix;
            bool created;
            owner = new System.Threading.EventWaitHandle(false, System.Threading.EventResetMode.ManualReset,
                @"Global\" + (fixture ?? AgentHost.PipeName) + ".Owner", out created);
            if (!created)
            {
                owner.Dispose();
                throw new InvalidOperationException("请在已开启托管的助手窗口中管理两个会话。");
            }
        }

        internal AgentHost Get(int slot)
        {
            if (slot != 1 && slot != 2) throw new ArgumentOutOfRangeException("slot");
            return hosts[slot - 1];
        }

        internal AgentHost Live(int slot)
        {
            var host = Get(slot);
            return host != null && !host.Finished ? host : null;
        }

        // Compare the resolved volume and directory names, including junctions, short names,
        // substituted drives and nested projects. This is a grant check, not a filesystem sandbox.
        [DllImport("kernel32.dll", CharSet = CharSet.Unicode)]
        private static extern SafeFileHandle CreateFile(string name, uint access, FileShare share,
            IntPtr security, uint mode, uint flags, IntPtr template);
        [DllImport("kernel32.dll", CharSet = CharSet.Unicode)]
        private static extern uint GetFinalPathNameByHandle(SafeFileHandle handle, StringBuilder path, uint size, uint flags);

        private static string DirectoryKey(string folder)
        {
            const uint openExisting = 3, backupSemantics = 0x02000000, volumeGuid = 1;
            using (var handle = CreateFile(AgentHost.LocalFolder(folder), 0, FileShare.ReadWrite | FileShare.Delete,
                IntPtr.Zero, openExisting, backupSemantics, IntPtr.Zero))
            {
                if (handle.IsInvalid) throw new IOException();
                var full = new StringBuilder(32768);
                uint length = GetFinalPathNameByHandle(handle, full, (uint)full.Capacity, volumeGuid);
                if (length == 0 || length >= full.Capacity) throw new IOException();
                return full.ToString().TrimEnd('\\') + "\\";
            }
        }

        internal AgentHost Start(int slot, AgentProgram program, string folder, bool save, PhoneTrust trust, string pin)
        {
            if (Get(slot) != null || owner.SafeWaitHandle.IsClosed) throw new InvalidOperationException("请先停止原会话。");
            var other = Live(3 - slot);
            if (other != null)
            {
                if (program.ProductId == other.Program.ProductId)
                    throw new InvalidOperationException("请为两个会话选择不同的智能体。");
                string left = DirectoryKey(folder), right = DirectoryKey(other.Folder);
                if (left.StartsWith(right, StringComparison.OrdinalIgnoreCase) ||
                    right.StartsWith(left, StringComparison.OrdinalIgnoreCase))
                    throw new InvalidOperationException("请选择两个独立项目，工作目录不能相同或互相包含。");
            }
            string pipe = fixture == null ? AgentHost.PipeFor(slot) : fixture + "." + slot;
            return hosts[slot - 1] = new AgentHost(program, folder, pipe, save, trust, pin, slot);
        }

        internal void End(int slot)
        {
            var target = Get(slot);
            if (target != null) target.Dispose();
            hosts[slot - 1] = null;
        }

        public void Dispose()
        {
            End(1);
            End(2);
            owner.Dispose();
        }
    }

    internal sealed partial class PairingWindow
    {
        private readonly Button agentsButton;
        private readonly Timer sessionStatus = new Timer { Interval = 400 };
        private HostedAgents hosted;
        private AgentHost LiveAgent(int slot) { return hosted == null ? null : hosted.Live(slot); }
        private bool Hosting { get { return LiveAgent(1) != null || LiveAgent(2) != null; } }

        private void EndSession(int slot)
        {
            if (hosted == null || hosted.Get(slot) == null) return;
            hosted.End(slot);
            hint.Text = "智能体 " + slot + " 已停止。";
            diagnostics.Add(DesktopEvent.Ended);
            if (hosted.Get(1) == null && hosted.Get(2) == null)
            {
                hosted.Dispose();
                hosted = null;
                sessionStatus.Stop();
            }
            DrawState();
        }

        private void UpdateSession()
        {
            for (int slot = 1; hosted != null && slot <= 2; slot++)
                if (hosted.Get(slot) != null && hosted.Get(slot).Finished) EndSession(slot);
            DrawState();
        }

        private void ShowAgents()
        {
            if (Hosting) { ViewSessions(); return; }
            ShowAgent(1);
        }

        private void ShowAgent(int slot, Form owner = null)
        {
            if (owner == null || owner.IsDisposed) owner = DialogOwner;
            UpdateSession();
            if (LiveAgent(slot) != null) return;
            var programs = AgentProgram.Discover(Environment.GetEnvironmentVariable("PATH"));
            if (programs.Count == 0)
            {
                MessageBox.Show(owner, "未发现可用工具。请安装 Codex、Claude Code、Google Antigravity 或 ACP 程序，确认可在终端使用后重启助手。", "智能体会话");
                return;
            }
            var other = LiveAgent(3 - slot);
            if (other != null) programs.RemoveAll(p => p.ProductId == other.Program.ProductId);
            if (programs.Count == 0)
            {
                MessageBox.Show(owner, "已发现的智能体正在托管。要同时处理两个项目，请安装另一款受支持的智能体。", "智能体会话");
                return;
            }

            using (var dialog = new Form { Text = "允许手机使用智能体 " + slot, ClientSize = new Size(524, 408),
                Font = Font, StartPosition = FormStartPosition.CenterParent, BackColor = Color.White,
                MinimizeBox = false, MaximizeBox = false, FormBorderStyle = FormBorderStyle.FixedDialog })
            {
                Caption(dialog, "选择本机检测到的程序 · 登录状态未核实", 22, 12, 480, 28, 10, Ink, true);
                var options = new ComboBox { Bounds = new Rectangle(24,44,476,28), DropDownStyle = ComboBoxStyle.DropDownList };
                dialog.Controls.Add(options);
                var path = new TextBox { Bounds = new Rectangle(24,78,476,26), ReadOnly = true, BorderStyle = BorderStyle.None,
                    BackColor = Color.White, ForeColor = Muted, AccessibleName = "程序路径" };
                dialog.Controls.Add(path);
                options.SelectedIndexChanged += delegate { path.Text = ((AgentProgram)options.SelectedItem).FileName; };
                foreach (var program in programs) options.Items.Add(program);
                options.SelectedIndex = 0;
                Caption(dialog, "电脑工作目录", 22, 110, 470, 24, 10, Ink, true);
                var folder = new TextBox { Bounds = new Rectangle(24,144,352,28), ReadOnly = true, AccessibleName = "工作目录" };
                dialog.Controls.Add(folder);
                var selectFolder = ActionButton(dialog, "选择文件夹", 390, 139, 110, false);
                selectFolder.Click += delegate {
                    using (var select = new FolderBrowserDialog { Description = "选择允许智能体使用的工作目录", ShowNewFolderButton = false })
                        if (select.ShowDialog(dialog) == DialogResult.OK) folder.Text = select.SelectedPath;
                };
                Caption(dialog, "两个会话需选择不同智能体和独立项目。请先在电脑登录。每个会话仅首台接入的已配对手机可接回。撤销配对会断开手机，本机任务继续。换手机须重开托管。命令行版每次独立提问，仅启用读取工具。程序可访问目录外文件，内容可能发给模型服务。",
                    22, 182, 476, 108, 10, Muted);
                var save = new CheckBox { Text = "将命令行答复另存为项目中的 Markdown 文件", Bounds = new Rectangle(24, 294, 474, 32),
                    Checked = false, ForeColor = Ink };
                dialog.Controls.Add(save);
                var start = ActionButton(dialog, "允许并启动", 368, 351, 132, true);
                Action refresh = delegate {
                    var selected = (AgentProgram)options.SelectedItem;
                    save.Visible = selected.SingleTurn && !selected.TerminalOnly;
                    start.Enabled = folder.Text.Length != 0 && !selected.TerminalOnly;
                    selectFolder.Enabled = !selected.TerminalOnly;
                    start.Text = selected.TerminalOnly ? "仅本机终端" : "允许并启动";
                };
                options.SelectedIndexChanged += delegate { save.Checked = false; refresh(); };
                folder.TextChanged += delegate { refresh(); };
                refresh();
                start.Click += async delegate {
                    try
                    {
                        var agent = (AgentProgram)options.SelectedItem;
                        if (agent.TerminalOnly) return;
                        if (agent.CheckHelp)
                        {
                            options.Enabled = start.Enabled = selectFolder.Enabled = save.Enabled = false;
                            start.Text = "正在核对参数";
                            bool supported = await System.Threading.Tasks.Task.Run(() => AgentHost.CheckSelectedProgram(agent));
                            if (dialog.IsDisposed || !dialog.Visible) return;
                            if (!supported)
                            {
                                MessageBox.Show(dialog, "未能从此版本的帮助信息确认所需参数，未开启托管。请在本机终端核对命令或更新程序。", "托管能力未确认");
                                return;
                            }
                        }
                        string activePin = ActiveHostFingerprint();
                        bool tunnelReady = tunnelIdentity != null && tunnelService != null &&
                            (tunnelService.DirectRunning || tunnelService.RelayEnabled) &&
                            activePin == tunnelIdentity.Fingerprint && MatchingPhones(activePin) > 0;
                        if (!tunnelReady)
                        {
                            var info = LocalInfo.Read();
                            if (!info.SshRunning || !PhoneProof.ValidHost(info.Fingerprint) || local.Fingerprint != info.Fingerprint ||
                                MatchingPhones(info.Fingerprint) == 0)
                            {
                                MessageBox.Show(dialog, "请先通过「直连与中继」免配置配对手机，或点「连接检查」核对 OpenSSH 服务后配对。", "请先配对手机");
                                return;
                            }
                            activePin = info.Fingerprint;
                        }
                        UpdateSession();
                        var sessions = hosted ?? new HostedAgents();
                        try
                        {
                            var host = sessions.Start(slot, agent, folder.Text, save.Checked && agent.SingleTurn,
                                PhoneTrust.Current(), activePin);
                            lastAgents[slot - 1] = host.Journal;
                            hosted = sessions;
                        }
                        finally { if (hosted == null) sessions.Dispose(); }
                        diagnostics.Add(DesktopEvent.Started);
                        sessionStatus.Start();
                        UpdateSession();
                        dialog.DialogResult = DialogResult.OK;
                    }
                    catch (InvalidOperationException problem)
                    {
                        if (dialog.IsDisposed) return;
                        diagnostics.Add(DesktopEvent.Failed);
                        MessageBox.Show(dialog, problem.Message, "智能体会话");
                    }
                    catch (Exception)
                    {
                        if (dialog.IsDisposed) return;
                        diagnostics.Add(DesktopEvent.Failed);
                        MessageBox.Show(dialog, "无法启动。请检查本机程序、工作目录及该会话是否已在其他窗口中运行。", "智能体会话");
                    }
                    finally
                    {
                        if (!dialog.IsDisposed)
                        {
                            options.Enabled = save.Enabled = true;
                            refresh();
                        }
                    }
                };
                var cancel = ActionButton(dialog, "取消", 256, 351, 100, false);
                cancel.DialogResult = DialogResult.Cancel;
                dialog.CancelButton = cancel;
                if (dialog.ShowDialog(owner) == DialogResult.OK && LiveAgent(slot) != null)
                    hint.Text = "智能体 " + slot + " 已启动，请在手机选择相同编号。";
            }
        }
    }
}
