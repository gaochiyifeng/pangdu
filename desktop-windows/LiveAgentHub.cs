using System;
using System.Collections.Generic;
using System.ComponentModel;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Linq;
using System.Runtime.InteropServices;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading;
using System.Windows.Forms;
using Microsoft.Win32.SafeHandles;

namespace Pangdu.Link
{
    /// <summary>
    /// Persistent, multi-subscriber live terminal session for any AI Agent (Claude / Codex / Gemini / PowerShell / etc.).
    /// Phone and Desktop can simultaneously watch live output, send interactive input (y / Enter / Ctrl+C / prompts),
    /// disconnect & re-attach without interrupting the running agent, or kill the entire process tree in 1 click.
    /// </summary>
    internal sealed class LiveAgentSession : IDisposable
    {
        [StructLayout(LayoutKind.Sequential)]
        private struct Coord { public short Width, Height; }
        [StructLayout(LayoutKind.Sequential)]
        private struct StartupInfoEx
        {
            public int cb;
            public IntPtr reserved, desktop, title;
            public int x, y, width, height, columns, rows, attribute, flags;
            public short show, reservedSize;
            public IntPtr reserved2, stdin, stdout, stderr, attributes;
        }
        [StructLayout(LayoutKind.Sequential)]
        private struct ProcessInfo { public IntPtr process, thread; public int processId, threadId; }

        [DllImport("kernel32.dll", SetLastError = true)]
        private static extern bool CreatePipe(out SafeFileHandle read, out SafeFileHandle write, IntPtr security, int size);
        [DllImport("kernel32.dll")]
        private static extern int CreatePseudoConsole(Coord size, SafeFileHandle input, SafeFileHandle output, int flags, out IntPtr console);
        [DllImport("kernel32.dll")]
        private static extern int ResizePseudoConsole(IntPtr console, Coord size);
        [DllImport("kernel32.dll")]
        private static extern void ClosePseudoConsole(IntPtr console);
        [DllImport("kernel32.dll", SetLastError = true)]
        private static extern bool InitializeProcThreadAttributeList(IntPtr list, int count, int flags, ref IntPtr size);
        [DllImport("kernel32.dll", SetLastError = true)]
        private static extern bool UpdateProcThreadAttribute(IntPtr list, int flags, IntPtr attribute, IntPtr value,
            IntPtr length, IntPtr previous, IntPtr result);
        [DllImport("kernel32.dll", SetLastError = true)]
        private static extern void DeleteProcThreadAttributeList(IntPtr list);
        [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
        private static extern bool CreateProcess(string application, StringBuilder arguments, IntPtr security,
            IntPtr threadSecurity, bool inherit, int flags, IntPtr env, string dir, ref StartupInfoEx info, out ProcessInfo process);
        [DllImport("kernel32.dll", CharSet = CharSet.Unicode)]
        private static extern IntPtr CreateJobObject(IntPtr attributes, string name);
        [DllImport("kernel32.dll")]
        private static extern bool SetInformationJobObject(IntPtr job, int infoClass, IntPtr data, uint size);
        [DllImport("kernel32.dll")]
        private static extern bool AssignProcessToJobObject(IntPtr job, IntPtr process);
        [DllImport("kernel32.dll")]
        private static extern bool CloseHandle(IntPtr handle);
        [DllImport("kernel32.dll")]
        private static extern uint WaitForSingleObject(IntPtr handle, uint ms);
        [DllImport("kernel32.dll")]
        private static extern bool GetExitCodeProcess(IntPtr handle, out uint exitCode);

        private static readonly Regex AnsiEscape = new Regex(
            @"\x1B(?:\][^\x07\x1B]*(?:\x07|\x1B\\)|\[[0-9;?]*[A-Za-z]|[()#][A-Za-z0-9]|[=>])",
            RegexOptions.Compiled);

        internal readonly string Id;
        internal readonly string AgentId;
        internal readonly string AgentName;
        internal readonly string Label;
        internal readonly string NativeSessionId;
        internal readonly string ResumeCommand;
        internal readonly string NativeHistoryNote;
        internal readonly string Cwd;
        internal readonly string Permission;
        internal readonly string Source; // "phone" | "local" | "ai-task" | "commander"
        internal readonly string PromptSummary;
        internal readonly DateTime StartedAt = DateTime.Now;
        private readonly Stopwatch watch = Stopwatch.StartNew();

        private readonly object gate = new object();
        private readonly StringBuilder buffer = new StringBuilder(8192);
        private readonly List<Subscriber> subscribers = new List<Subscriber>();
        private readonly Action externalKill;
        private readonly Action<string> externalInput;
        private readonly Action onChanged;
        private readonly Action<LiveAgentSession, string> onChunkHook;
        private readonly Action<LiveAgentSession, string, int> onExitHook;

        private IntPtr console, job;
        private FileStream toPty, fromPty;
        private volatile string state = "running"; // "running" | "done" | "killed" | "failed"
        private volatile int exitCode = -1;
        private volatile bool closed;

        internal string State { get { return state; } }
        internal int ExitCode { get { return exitCode; } }
        internal long ElapsedSec { get { return watch.ElapsedMilliseconds / 1000; } }
        internal bool CanSendInput { get { return state == "running" && (toPty != null || externalInput != null); } }

        private sealed class Subscriber : IDisposable
        {
            private readonly LiveAgentSession owner;
            internal readonly Action<string> OnChunk;
            internal readonly Action<string, int> OnExit;
            private volatile bool removed;

            internal Subscriber(LiveAgentSession owner, Action<string> onChunk, Action<string, int> onExit)
            {
                this.owner = owner;
                OnChunk = onChunk;
                OnExit = onExit;
            }
            public void Dispose()
            {
                if (removed) return;
                removed = true;
                owner.RemoveSubscriber(this);
            }
        }

        // Constructor for mirrored external tasks (e.g., Chat AI `ai-task`)
        internal LiveAgentSession(string id, string agentId, string agentName, string label,
            string nativeSessionId, string resumeCommand, string nativeHistoryNote,
            string cwd, string permission, string source, string promptSummary,
            Action externalKill, Action<string> externalInput, Action onChanged,
            Action<LiveAgentSession, string> onChunkHook = null,
            Action<LiveAgentSession, string, int> onExitHook = null)
        {
            Id = String.IsNullOrEmpty(id) ? Guid.NewGuid().ToString("N").Substring(0, 10) : id;
            AgentId = agentId ?? "agent";
            AgentName = String.IsNullOrEmpty(agentName) ? AgentId : agentName;
            Label = String.IsNullOrEmpty(label) ? AgentName : label;
            NativeSessionId = nativeSessionId ?? "";
            ResumeCommand = resumeCommand ?? "";
            NativeHistoryNote = nativeHistoryNote ?? "";
            Cwd = cwd ?? "";
            Permission = permission ?? "full";
            Source = source ?? "phone";
            PromptSummary = CompactPrompt(promptSummary);
            this.externalKill = externalKill;
            this.externalInput = externalInput;
            this.onChanged = onChanged;
            this.onChunkHook = onChunkHook;
            this.onExitHook = onExitHook;
        }

        // Factory for real interactive ConPTY sessions (with multi-instance label + native CLI session tracking)
        internal static LiveAgentSession StartConPty(string agentId, string agentName, string label,
            string nativeSessionId, string resumeCommand, string nativeHistoryNote,
            string program, string flags, string cwd, string permission, string source,
            string prompt, int cols, int rows, Action onChanged,
            Action<LiveAgentSession, string> onChunkHook = null,
            Action<LiveAgentSession, string, int> onExitHook = null)
        {
            var s = new LiveAgentSession(null, agentId, agentName, label, nativeSessionId, resumeCommand, nativeHistoryNote,
                cwd, permission, source, prompt, null, null, onChanged, onChunkHook, onExitHook);
            s.LaunchConPty(program, flags, cwd, cols, rows, prompt);
            return s;
        }

        private static string CompactPrompt(string text)
        {
            string clean = (text ?? "").Replace("\r", " ").Replace("\n", " ").Trim();
            return clean.Length > 120 ? clean.Substring(0, 120) + "…" : clean;
        }

        internal static string CleanTerminalText(string raw)
        {
            if (String.IsNullOrEmpty(raw)) return "";
            string stripped = AnsiEscape.Replace(raw, "");
            // Normalize lone CR overwrites cleanly without dropping CRLF
            stripped = stripped.Replace("\r\n", "\n").Replace("\r", "\n");
            var sb = new StringBuilder(stripped.Length);
            for (int i = 0; i < stripped.Length; i++)
            {
                char ch = stripped[i];
                if (ch == '\n' || ch == '\t' || ch >= 0x20) sb.Append(ch);
            }
            return sb.ToString();
        }

        private void LaunchConPty(string program, string flags, string workingDirectory, int cols, int rows, string initialPrompt)
        {
            short w = (short)Math.Max(40, Math.Min(240, cols));
            short h = (short)Math.Max(12, Math.Min(100, rows));
            SafeFileHandle inServer = null, inLocal = null, outServer = null, outLocal = null;
            try
            {
                if (!CreatePipe(out inServer, out inLocal, IntPtr.Zero, 0) ||
                    !CreatePipe(out outLocal, out outServer, IntPtr.Zero, 0))
                    throw new Win32Exception();
                Marshal.ThrowExceptionForHR(CreatePseudoConsole(new Coord { Width = w, Height = h },
                    inServer, outServer, 0, out console));
                toPty = new FileStream(inLocal, FileAccess.Write, 4096, false);
                fromPty = new FileStream(outLocal, FileAccess.Read, 4096, false);
                inLocal = outLocal = null;
                job = MakeKillOnCloseJob();

                IntPtr size = IntPtr.Zero;
                InitializeProcThreadAttributeList(IntPtr.Zero, 1, 0, ref size);
                IntPtr list = Marshal.AllocHGlobal(size);
                ProcessInfo proc;
                try
                {
                    if (!InitializeProcThreadAttributeList(list, 1, 0, ref size) ||
                        !UpdateProcThreadAttribute(list, 0, (IntPtr)0x00020016, console, (IntPtr)IntPtr.Size, IntPtr.Zero, IntPtr.Zero))
                        throw new Win32Exception();
                    var info = new StartupInfoEx { cb = Marshal.SizeOf(typeof(StartupInfoEx)), attributes = list };
                    string home = Environment.GetFolderPath(Environment.SpecialFolder.UserProfile);
                    string dir = (!String.IsNullOrEmpty(workingDirectory) && Directory.Exists(workingDirectory))
                        ? workingDirectory
                        : (Directory.Exists(home) ? home : Environment.SystemDirectory);
                    if (!CreateProcess(program, new StringBuilder("\"" + program + "\"" + (flags ?? "")),
                        IntPtr.Zero, IntPtr.Zero, false, 0x00080000, IntPtr.Zero, dir, ref info, out proc))
                        throw new Win32Exception();
                }
                finally
                {
                    DeleteProcThreadAttributeList(list);
                    Marshal.FreeHGlobal(list);
                }

                AssignProcessToJobObject(job, proc.process);
                CloseHandle(proc.thread);
                IntPtr procHandle = proc.process;

                // Reader thread pumps ConPTY output into ring buffer + live subscribers
                new Thread(delegate() {
                    try
                    {
                        byte[] raw = new byte[4096];
                        var decoder = Encoding.UTF8.GetDecoder();
                        char[] chars = new char[4096];
                        int n;
                        while (!closed && (n = fromPty.Read(raw, 0, raw.Length)) > 0)
                        {
                            int cLen = decoder.GetChars(raw, 0, n, chars, 0, false);
                            if (cLen > 0) AppendOutput(new string(chars, 0, cLen));
                        }
                    }
                    catch { }
                    finally
                    {
                        uint code = 0;
                        try
                        {
                            WaitForSingleObject(procHandle, 1500);
                            GetExitCodeProcess(procHandle, out code);
                        }
                        catch { }
                        finally { CloseHandle(procHandle); }
                        if (state == "running")
                            Complete(code == 0 ? "done" : "failed", (int)code);
                        CleanupNative();
                    }
                }) { IsBackground = true, Name = "LiveAgentPty-" + Id }.Start();

                if (!String.IsNullOrWhiteSpace(initialPrompt))
                {
                    new Thread(delegate() {
                        Thread.Sleep(450);
                        try { WriteInput(initialPrompt.Trim() + "\r"); } catch { }
                    }) { IsBackground = true }.Start();
                }
            }
            catch
            {
                CleanupNative();
                throw;
            }
            finally
            {
                if (inServer != null) inServer.Dispose();
                if (outServer != null) outServer.Dispose();
                if (inLocal != null) inLocal.Dispose();
                if (outLocal != null) outLocal.Dispose();
            }
        }

        private static IntPtr MakeKillOnCloseJob()
        {
            const int killOnJobClose = 0x2000;
            IntPtr h = CreateJobObject(IntPtr.Zero, null);
            if (h == IntPtr.Zero) throw new IOException("CreateJobObject failed");
            var buf = new byte[IntPtr.Size == 8 ? 144 : 112];
            BitConverter.GetBytes(killOnJobClose).CopyTo(buf, 16);
            var pin = GCHandle.Alloc(buf, GCHandleType.Pinned);
            try
            {
                if (SetInformationJobObject(h, 9, pin.AddrOfPinnedObject(), (uint)buf.Length)) return h;
                CloseHandle(h);
                throw new IOException("SetInformationJobObject failed");
            }
            finally { pin.Free(); }
        }

        internal void AppendOutput(string rawText)
        {
            string clean = CleanTerminalText(rawText);
            if (clean.Length == 0) return;
            Subscriber[] snap;
            lock (gate)
            {
                buffer.Append(clean);
                if (buffer.Length > 200000)
                    buffer.Remove(0, buffer.Length - 180000);
                snap = subscribers.ToArray();
            }
            foreach (var sub in snap)
            {
                try { if (sub.OnChunk != null) sub.OnChunk(clean); }
                catch { }
            }
            if (onChunkHook != null) try { onChunkHook(this, clean); } catch { }
        }

        internal void Complete(string finalState, int code)
        {
            Subscriber[] snap;
            lock (gate)
            {
                if (state != "running") return;
                state = finalState ?? "done";
                exitCode = code;
                watch.Stop();
                snap = subscribers.ToArray();
            }
            foreach (var sub in snap)
            {
                try { if (sub.OnExit != null) sub.OnExit(state, code); }
                catch { }
            }
            if (onExitHook != null) try { onExitHook(this, state, code); } catch { }
            NotifyChanged();
        }

        internal bool WriteInput(string text)
        {
            if (String.IsNullOrEmpty(text) || state != "running") return false;
            if (externalInput != null)
            {
                try { externalInput(text); return true; }
                catch { return false; }
            }
            lock (gate)
            {
                if (toPty == null || closed) return false;
                try
                {
                    byte[] bytes = Frames.Utf8.GetBytes(text);
                    toPty.Write(bytes, 0, bytes.Length);
                    toPty.Flush();
                    return true;
                }
                catch { return false; }
            }
        }

        internal void Resize(int cols, int rows)
        {
            lock (gate)
            {
                if (closed || console == IntPtr.Zero) return;
                short w = (short)Math.Max(40, Math.Min(240, cols));
                short h = (short)Math.Max(12, Math.Min(100, rows));
                try { ResizePseudoConsole(console, new Coord { Width = w, Height = h }); }
                catch { }
            }
        }

        internal string Snapshot(int maxChars = 64000)
        {
            lock (gate)
            {
                if (buffer.Length <= maxChars) return buffer.ToString();
                return buffer.ToString(buffer.Length - maxChars, maxChars);
            }
        }

        internal string TailPreview(int maxLines = 3)
        {
            string snap = Snapshot(2048);
            if (snap.Length == 0) return "";
            var lines = snap.Split('\n')
                .Select(l => l.Trim())
                .Where(l => l.Length > 0)
                .ToArray();
            if (lines.Length == 0) return "";
            int start = Math.Max(0, lines.Length - maxLines);
            var list = new List<string>();
            for (int i = start; i < lines.Length; i++)
            {
                string l = lines[i];
                list.Add(l.Length > 100 ? l.Substring(0, 100) + "…" : l);
            }
            return String.Join("\n", list);
        }

        internal IDisposable Subscribe(Action<string> onChunk, Action<string, int> onExit, out string initialSnapshot)
        {
            var sub = new Subscriber(this, onChunk, onExit);
            lock (gate)
            {
                initialSnapshot = buffer.ToString();
                subscribers.Add(sub);
            }
            return sub;
        }

        private void RemoveSubscriber(Subscriber sub)
        {
            lock (gate) subscribers.Remove(sub);
        }

        internal void Kill()
        {
            bool wasRunning = (state == "running");
            if (externalKill != null)
            {
                try { externalKill(); } catch { }
            }
            CleanupNative();
            if (wasRunning) Complete("killed", -1);
        }

        internal object ToSummaryObject()
        {
            return new {
                id = Id,
                agentId = AgentId,
                agentName = AgentName,
                label = Label,
                nativeSessionId = NativeSessionId,
                resumeCommand = ResumeCommand,
                nativeHistoryNote = NativeHistoryNote,
                cwd = Cwd,
                permission = Permission,
                source = Source,
                prompt = PromptSummary,
                state = state,
                exitCode = exitCode,
                elapsedSec = ElapsedSec,
                canInput = CanSendInput,
                tailPreview = TailPreview(3)
            };
        }

        private void CleanupNative()
        {
            lock (gate)
            {
                if (closed) return;
                closed = true;
                if (toPty != null) { try { toPty.Dispose(); } catch { } toPty = null; }
                if (fromPty != null) { try { fromPty.Dispose(); } catch { } fromPty = null; }
                if (console != IntPtr.Zero) { try { ClosePseudoConsole(console); } catch { } console = IntPtr.Zero; }
                if (job != IntPtr.Zero) { try { CloseHandle(job); } catch { } job = IntPtr.Zero; }
            }
        }

        private void NotifyChanged()
        {
            if (onChanged != null) try { onChanged(); } catch { }
        }

        public void Dispose() { Kill(); }
    }

    internal sealed class LiveAgentHub : IDisposable
    {
        private readonly object gate = new object();
        private readonly List<LiveAgentSession> sessions = new List<LiveAgentSession>();
        private readonly Dictionary<string, int> instanceCounters = new Dictionary<string, int>(StringComparer.OrdinalIgnoreCase);
        private readonly AiControlHub owner;

        internal event Action Changed;

        internal LiveAgentHub(AiControlHub owner)
        {
            this.owner = owner;
        }

        private void Notify()
        {
            var h = Changed;
            if (h != null) try { h(); } catch { }
        }

        private string NextInstanceLabel(string agentId, string displayName)
        {
            lock (gate)
            {
                int n;
                instanceCounters.TryGetValue(agentId, out n);
                n++;
                instanceCounters[agentId] = n;
                string shortName = agentId == "powershell" ? "PS"
                    : agentId == "claude" ? "Claude"
                    : agentId == "codex" ? "Codex"
                    : agentId == "gemini" ? "Gemini"
                    : displayName;
                return shortName + " #" + n;
            }
        }

        internal LiveAgentSession RegisterExternal(string id, string agentId, string agentName, string cwd,
            string permission, string source, string prompt, Action onKill, Action<string> onInput = null)
        {
            string normId = String.IsNullOrWhiteSpace(agentId) ? "agent" : agentId.Trim().ToLowerInvariant();
            string label = NextInstanceLabel(normId, agentName);
            string nativeId = normId == "claude" ? Guid.NewGuid().ToString() : normId + "-" + Guid.NewGuid().ToString("N").Substring(0, 6);
            string resumeCmd = normId == "claude" ? ("claude --resume " + nativeId)
                : normId == "codex" ? "codex resume --last" : "";
            string histNote = normId == "claude" ? "写入 ~/.claude 原生历史"
                : normId == "codex" ? "写入 ~/.codex 原生历史" : "ConPTY 实时会话";
            var s = new LiveAgentSession(id, normId, agentName, label, nativeId, resumeCmd, histNote,
                cwd, permission, source, prompt, onKill, onInput, Notify,
                (sess, chunk) => owner.Commander.OnWorkerChunk(sess, chunk),
                (sess, st, code) => owner.Commander.OnWorkerCompleted(sess, st, code));
            AddSession(s);
            return s;
        }

        internal LiveAgentSession StartInteractive(string agentId, string cwd, string permission, string source,
            string prompt = "", int cols = 108, int rows = 34)
        {
            string id = String.IsNullOrWhiteSpace(agentId) ? "powershell" : agentId.Trim().ToLowerInvariant();
            bool syncNative = owner.Prefs.Commander.SyncNativeCliHistory;
            bool isShell = id == "powershell" || id == "pwsh" || id == "cmd" || id == "gitbash";
            string nativeId = id == "claude" ? Guid.NewGuid().ToString() : id + "-" + Guid.NewGuid().ToString("N").Substring(0, 6);
            string prog, flags, resolvedCwd;
            // Pass initial prompt directly on CLI command line for AI CLIs (so it NEVER gets dumped as raw Chinese into PowerShell!)
            string cliPrompt = isShell ? "" : (prompt ?? "");
            string ptyPipePrompt = isShell ? (prompt ?? "") : "";
            owner.ResolveInteractiveLaunch(id, cwd, permission, syncNative ? nativeId : "", out prog, out flags, out resolvedCwd, cliPrompt);
            string name = id == "powershell" ? "PowerShell" : id == "cmd" ? "CMD" :
                id.Substring(0, 1).ToUpperInvariant() + id.Substring(1);
            string label = NextInstanceLabel(id, name);
            string resumeCmd = id == "claude" && syncNative ? ("claude --resume " + nativeId)
                : id == "codex" && syncNative ? "codex resume --last"
                : "powershell -NoExit -Command \"Set-Location '" + resolvedCwd.Replace("'", "''") + "'\"";
            string histNote = id == "claude" && syncNative ? "已计入桌面 ~/.claude 原生历史"
                : id == "codex" && syncNative ? "已计入桌面 ~/.codex 原生历史"
                : "ConPTY 多开隔离终端";
            var s = LiveAgentSession.StartConPty(id, name, label, nativeId, resumeCmd, histNote, prog, flags, resolvedCwd,
                TunnelPreferences.NormalizeAgentPermission(permission), source, ptyPipePrompt, cols, rows, Notify,
                (sess, chunk) => owner.Commander.OnWorkerChunk(sess, chunk),
                (sess, st, code) => owner.Commander.OnWorkerCompleted(sess, st, code));
            if (!String.IsNullOrWhiteSpace(cliPrompt))
                s.AppendOutput("> " + label + " 收到任务：" + cliPrompt + "\n");
            AddSession(s);
            return s;
        }

        private void AddSession(LiveAgentSession s)
        {
            lock (gate)
            {
                sessions.Insert(0, s);
                while (sessions.Count > 24)
                {
                    var oldest = sessions[sessions.Count - 1];
                    if (oldest.State == "running") break;
                    sessions.RemoveAt(sessions.Count - 1);
                }
            }
            Notify();
        }

        internal LiveAgentSession[] Snapshot()
        {
            lock (gate) return sessions.ToArray();
        }

        internal LiveAgentSession Find(string id)
        {
            if (String.IsNullOrEmpty(id)) return null;
            lock (gate) return sessions.FirstOrDefault(s => String.Equals(s.Id, id, StringComparison.OrdinalIgnoreCase));
        }

        internal bool Kill(string id)
        {
            var s = Find(id);
            if (s == null) return false;
            s.Kill();
            Notify();
            return true;
        }

        internal int KillAll()
        {
            LiveAgentSession[] running;
            lock (gate) running = sessions.Where(s => s.State == "running").ToArray();
            foreach (var s in running) s.Kill();
            if (running.Length > 0) Notify();
            return running.Length;
        }

        internal int RunningCount
        {
            get { lock (gate) return sessions.Count(s => s.State == "running"); }
        }

        public void Dispose() { KillAll(); }
    }

    /// <summary>
    /// Standalone pop-out window for watching & interacting with a LiveAgentSession on a second monitor.
    /// </summary>
    internal sealed class LiveTerminalPopoutForm : Form
    {
        private readonly LiveAgentSession session;
        private readonly TextBox outputBox;
        private readonly TextBox inputBox;
        private readonly Label statusLabel;
        private readonly Button stopBtn;
        private IDisposable subscription;

        internal LiveTerminalPopoutForm(LiveAgentSession session)
        {
            this.session = session;
            Text = "胖嘟 Agent 终端 · " + session.AgentName + " (" + session.Cwd + ")";
            Size = new Size(920, 600);
            MinimumSize = new Size(560, 360);
            StartPosition = FormStartPosition.CenterScreen;
            BackColor = Color.FromArgb(18, 17, 28);
            PairingWindow.ApplyCrispTitleBar(this);

            var topBar = new Panel { Dock = DockStyle.Top, Height = 40, BackColor = Color.FromArgb(26, 24, 42), Padding = new Padding(12, 6, 12, 6) };
            statusLabel = new Label {
                Dock = DockStyle.Fill,
                ForeColor = Color.FromArgb(132, 245, 198),
                Font = new Font("Microsoft YaHei UI", 9.5f, FontStyle.Bold),
                TextAlign = ContentAlignment.MiddleLeft,
                Text = "● " + session.AgentName + " · " + session.Cwd
            };
            stopBtn = new Button {
                Dock = DockStyle.Right,
                Width = 96,
                Text = "■ 停止终端",
                FlatStyle = FlatStyle.Flat,
                BackColor = Color.FromArgb(196, 48, 66),
                ForeColor = Color.White,
                Font = new Font("Microsoft YaHei UI", 8.8f, FontStyle.Bold),
                Enabled = session.State == "running"
            };
            stopBtn.FlatAppearance.BorderSize = 0;
            stopBtn.Click += delegate { session.Kill(); };
            topBar.Controls.Add(statusLabel);
            topBar.Controls.Add(stopBtn);

            outputBox = new TextBox {
                Dock = DockStyle.Fill,
                Multiline = true,
                ReadOnly = true,
                ScrollBars = ScrollBars.Vertical,
                BackColor = Color.FromArgb(16, 15, 25),
                ForeColor = Color.FromArgb(230, 236, 255),
                Font = new Font("Consolas", 10.5f),
                BorderStyle = BorderStyle.None
            };

            var bottomBar = new Panel { Dock = DockStyle.Bottom, Height = 42, BackColor = Color.FromArgb(26, 24, 42), Padding = new Padding(10, 6, 10, 6) };
            inputBox = new TextBox {
                Dock = DockStyle.Fill,
                BackColor = Color.FromArgb(36, 33, 56),
                ForeColor = Color.White,
                Font = new Font("Consolas", 10.5f),
                BorderStyle = BorderStyle.FixedSingle
            };
            var sendBtn = new Button {
                Dock = DockStyle.Right,
                Width = 82,
                Text = "发送 ↵",
                FlatStyle = FlatStyle.Flat,
                BackColor = Color.FromArgb(95, 56, 206),
                ForeColor = Color.White,
                Font = new Font("Microsoft YaHei UI", 9f, FontStyle.Bold)
            };
            sendBtn.FlatAppearance.BorderSize = 0;
            Action sendNow = delegate {
                string t = inputBox.Text;
                inputBox.Text = "";
                session.WriteInput(t + "\r");
            };
            sendBtn.Click += delegate { sendNow(); };
            inputBox.KeyDown += (s, e) => { if (e.KeyCode == Keys.Enter) { e.SuppressKeyPress = true; sendNow(); } };
            bottomBar.Controls.Add(inputBox);
            bottomBar.Controls.Add(sendBtn);

            Controls.Add(outputBox);
            Controls.Add(bottomBar);
            Controls.Add(topBar);

            string snap;
            subscription = session.Subscribe(
                chunk => AppendSafe(chunk),
                (st, code) => UpdateExitSafe(st, code),
                out snap);
            outputBox.Text = snap.Replace("\n", "\r\n");
            outputBox.SelectionStart = outputBox.Text.Length;
            outputBox.ScrollToCaret();

            FormClosed += delegate { if (subscription != null) { subscription.Dispose(); subscription = null; } };
        }

        private void AppendSafe(string chunk)
        {
            if (IsDisposed || !IsHandleCreated) return;
            try
            {
                BeginInvoke((Action)delegate {
                    if (IsDisposed) return;
                    outputBox.AppendText(chunk.Replace("\n", "\r\n"));
                });
            }
            catch { }
        }

        private void UpdateExitSafe(string st, int code)
        {
            if (IsDisposed || !IsHandleCreated) return;
            try
            {
                BeginInvoke((Action)delegate {
                    if (IsDisposed) return;
                    statusLabel.Text = (st == "done" ? "✓ 已完成" : st == "killed" ? "■ 已手动终止" : "✗ 异常结束") + " (exit=" + code + ") · " + session.AgentName;
                    statusLabel.ForeColor = st == "done" ? Color.FromArgb(132, 245, 198) : Color.FromArgb(255, 168, 128);
                    stopBtn.Enabled = false;
                });
            }
            catch { }
        }
    }
}
