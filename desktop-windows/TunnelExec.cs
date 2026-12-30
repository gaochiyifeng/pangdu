using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Runtime.InteropServices;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading;

namespace Pangdu.Link
{
    internal sealed class AiActivityEntry
    {
        internal string Id;
        internal DateTime StartedAt;
        internal string PhoneShort;
        internal string Kind;       // "exec" | "fs" | "ai-task" | "shell" | "local"
        internal string Agent;      // "powershell" | "cmd" | "claude" | "codex" | ...
        internal string Permission; // "readonly" | "workspace" | "full" | ""
        internal string Cwd;
        internal string Summary;
        internal string State;      // "running" | "done" | "failed" | "killed" | "blocked"
        internal int ExitCode;
        internal long DurationMs;
        internal string Preview;
    }

    internal sealed class AiControlHub : IDisposable
    {
        [DllImport("kernel32.dll", CharSet = CharSet.Unicode)]
        private static extern IntPtr CreateJobObject(IntPtr attributes, string name);
        [DllImport("kernel32.dll")]
        private static extern bool SetInformationJobObject(IntPtr job, int infoClass, IntPtr data, uint size);
        [DllImport("kernel32.dll")]
        private static extern bool AssignProcessToJobObject(IntPtr job, IntPtr process);
        [DllImport("kernel32.dll")]
        private static extern bool CloseHandle(IntPtr handle);

        private sealed class ActiveJob
        {
            private readonly object gate = new object();
            private IntPtr handle;
            internal volatile bool Killed;
            internal ActiveJob(IntPtr job) { handle = job; }
            internal void Kill()
            {
                Killed = true;
                Release();
            }
            internal void Release()
            {
                IntPtr h;
                lock (gate) { h = handle; handle = IntPtr.Zero; }
                if (h != IntPtr.Zero) try { CloseHandle(h); } catch { }
            }
        }

        private readonly object gate = new object();
        private readonly List<AiActivityEntry> entries = new List<AiActivityEntry>();
        private readonly HashSet<ActiveJob> activeJobs = new HashSet<ActiveJob>();
        private readonly Func<TunnelPreferences> prefsProvider;
        private readonly Action prefsSaver;
        private readonly LiveAgentHub liveAgents;
        private readonly CommanderHub commander;

        internal event Action Changed;

        internal AiControlHub(Func<TunnelPreferences> prefsProvider = null, Action prefsSaver = null)
        {
            this.prefsProvider = prefsProvider ?? (() => new TunnelPreferences());
            this.prefsSaver = prefsSaver ?? (() => { });
            this.commander = new CommanderHub(this);
            this.commander.Changed += Notify;
            this.liveAgents = new LiveAgentHub(this);
            this.liveAgents.Changed += Notify;
        }

        internal LiveAgentHub LiveAgents { get { return liveAgents; } }
        internal CommanderHub Commander { get { return commander; } }

        internal TunnelPreferences Prefs { get { return prefsProvider() ?? new TunnelPreferences(); } }

        internal bool AiTerminalEnabled
        {
            get { return Prefs.AiTerminalEnabled; }
            set
            {
                var p = Prefs;
                p.AiTerminalEnabled = value;
                if (!value) KillAllActiveJobs();
                try { prefsSaver(); } catch { }
                Notify();
            }
        }

        internal bool RemoteDesktopEnabled
        {
            get { return Prefs.RemoteDesktopAutoAccept; }
            set
            {
                var p = Prefs;
                p.RemoteDesktopAutoAccept = value;
                try { prefsSaver(); } catch { }
                Notify();
            }
        }

        internal void NotifyExternalChange()
        {
            try { prefsSaver(); } catch { }
            Notify();
        }

        internal int ActiveJobCount
        {
            get { lock (gate) return activeJobs.Count; }
        }

        internal AiActivityEntry[] SnapshotEntries()
        {
            lock (gate)
            {
                return entries.Select(e => new AiActivityEntry {
                    Id = e.Id, StartedAt = e.StartedAt, PhoneShort = e.PhoneShort,
                    Kind = e.Kind, Agent = e.Agent, Permission = e.Permission,
                    Cwd = e.Cwd, Summary = e.Summary, State = e.State,
                    ExitCode = e.ExitCode, DurationMs = e.DurationMs, Preview = e.Preview
                }).ToArray();
            }
        }

        internal void ClearEntries()
        {
            lock (gate) entries.Clear();
            Notify();
        }

        internal int KillAllActiveJobs()
        {
            ActiveJob[] list;
            lock (gate)
            {
                list = activeJobs.ToArray();
                activeJobs.Clear();
            }
            foreach (var j in list) j.Kill();
            if (list.Length > 0) Notify();
            return list.Length;
        }

        private void Notify()
        {
            var h = Changed;
            if (h != null) try { h(); } catch { }
        }

        private AiActivityEntry BeginEntry(string phoneId, string kind, string agent, string perm, string cwd, string summary)
        {
            var entry = new AiActivityEntry {
                Id = Guid.NewGuid().ToString("N").Substring(0, 10),
                StartedAt = DateTime.Now,
                PhoneShort = String.IsNullOrEmpty(phoneId) ? "本机" : phoneId.Substring(0, Math.Min(8, phoneId.Length)),
                Kind = kind,
                Agent = agent ?? "",
                Permission = perm ?? "",
                Cwd = cwd ?? "",
                Summary = (summary ?? "").Replace("\r", " ").Replace("\n", " ").Trim(),
                State = "running",
                ExitCode = -1,
                DurationMs = 0,
                Preview = ""
            };
            if (entry.Summary.Length > 200) entry.Summary = entry.Summary.Substring(0, 200) + "…";
            lock (gate)
            {
                entries.Add(entry);
                if (entries.Count > 120) entries.RemoveRange(0, entries.Count - 120);
            }
            Notify();
            return entry;
        }

        private void UpdateEntry(AiActivityEntry entry, string state, int exitCode, long durationMs, string preview)
        {
            lock (gate)
            {
                if (state != null) entry.State = state;
                entry.ExitCode = exitCode;
                entry.DurationMs = durationMs;
                if (preview != null)
                {
                    entry.Preview = preview.Length > 2000 ? preview.Substring(preview.Length - 2000) : preview;
                }
            }
            Notify();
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

        // Hard safety checks: always protect Pangdu's own identity keys, SSH private keys,
        // Windows SAM, and catastrophic disk/OS wipes.
        private static readonly Regex HardBlockedCommand = new Regex(
            @"(?i)(\bformat\s+[a-z]:|\bdiskpart\b|\bbcdedit\b|\bcipher\s+/w\b|rm\s+-rf\s+/(?:\s|$)|rd\s+/s\s+/q\s+[a-z]:\\(?:\s|$)|remove-item\b[^\r\n]*-recurse[^\r\n]*[a-z]:\\(?:windows|program files)?(?:\s|$)|host-identity\.dpapi|pangdu-update-keys|system32\\config\\sam)",
            RegexOptions.CultureInvariant);

        internal static bool IsHardBlockedCommand(string cmd)
        {
            return !String.IsNullOrEmpty(cmd) && HardBlockedCommand.IsMatch(cmd);
        }

        internal static bool IsProtectedPath(string rawPath)
        {
            if (String.IsNullOrWhiteSpace(rawPath)) return true;
            try
            {
                string full = Path.GetFullPath(rawPath.Trim());
                string lower = full.ToLowerInvariant();
                string localApp = (Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData) ?? "").ToLowerInvariant();
                if (localApp.Length > 0 && lower.StartsWith(Path.Combine(localApp, @"pangdu\link").ToLowerInvariant()))
                    return true;
                if (lower.Contains(".pangdu-update-keys")) return true;
                if (lower.Contains(@"\windows\system32\config\")) return true;
                if (lower.EndsWith(@"\.ssh\id_rsa") || lower.EndsWith(@"\.ssh\id_ed25519") ||
                    lower.EndsWith(@"\.ssh\id_ecdsa") || lower.EndsWith(@"\.ssh\id_dsa"))
                    return true;
                return false;
            }
            catch { return true; }
        }

        private string ResolveWorkingDirectory(string requested)
        {
            if (!String.IsNullOrWhiteSpace(requested))
            {
                try
                {
                    string full = Path.GetFullPath(requested.Trim());
                    if (Directory.Exists(full)) return full;
                }
                catch { }
            }
            var ws = Prefs.EffectiveWorkspaces();
            if (ws.Count > 0 && Directory.Exists(ws[0])) return ws[0];
            string home = Environment.GetFolderPath(Environment.SpecialFolder.UserProfile);
            return Directory.Exists(home) ? home : Environment.SystemDirectory;
        }

        private static string ReadJsonLine(Stream stream, int maxBytes)
        {
            using (var ms = new MemoryStream())
            {
                byte[] buf = new byte[4096];
                while (ms.Length < maxBytes)
                {
                    int n = stream.Read(buf, 0, Math.Min(buf.Length, maxBytes - (int)ms.Length));
                    if (n <= 0) break;
                    int nl = Array.IndexOf(buf, (byte)'\n', 0, n);
                    if (nl >= 0)
                    {
                        ms.Write(buf, 0, nl);
                        break;
                    }
                    ms.Write(buf, 0, n);
                }
                return Frames.Utf8.GetString(ms.ToArray()).Trim();
            }
        }

        private static void WriteJsonLine(Stream stream, object obj)
        {
            byte[] data = Frames.Utf8.GetBytes(Frames.Json(obj) + "\n");
            stream.Write(data, 0, data.Length);
            stream.Flush();
        }

        internal object BuildWorkspacePayload()
        {
            var prefs = Prefs;
            var agents = AgentProgram.DiscoverAllAgents(Environment.GetEnvironmentVariable("PATH"), prefs.CustomAgents);
            var drives = new List<object>();
            foreach (var d in DriveInfo.GetDrives())
            {
                try
                {
                    if (!d.IsReady) continue;
                    if (d.DriveType != DriveType.Fixed && d.DriveType != DriveType.Removable) continue;
                    drives.Add(new {
                        name = d.Name,
                        label = d.VolumeLabel ?? "",
                        freeGb = Math.Round(d.AvailableFreeSpace / 1073741824.0, 1)
                    });
                }
                catch { }
            }
            string streamCode = PangduStreamHostBridge.CurrentDeviceCode;
            string nativeId = NativeRemoteBridge.GetNativeId();
            bool streamInstalled = PangduStreamHostBridge.IsInstalled;
            string advertisedNativeId = streamInstalled
                ? (!String.IsNullOrEmpty(streamCode) ? streamCode : nativeId)
                : nativeId;
            var primaryRelay = prefs.RelayPool.ActivePrimary();
            return new {
                ok = true,
                host = Environment.MachineName,
                user = Environment.UserName,
                os = "Windows",
                homeDir = Environment.GetFolderPath(Environment.SpecialFolder.UserProfile),
                desktopDir = Environment.GetFolderPath(Environment.SpecialFolder.DesktopDirectory),
                aiEnabled = prefs.AiTerminalEnabled,
                remoteDesktopAutoAccept = prefs.RemoteDesktopAutoAccept,
#if PANGDU_OPENSOURCE
                remoteEngine = "pangdu-stream-v1",
                streamPort = PangduStreamHostBridge.DefaultStreamPort,
                nativeP2pReady = PangduStreamHostBridge.IsInstalled,
                nativeP2pRunning = PangduStreamHostBridge.IsRunning(),
#else
                remoteEngine = streamInstalled ? "pangdu-stream-v1" : "native-60fps-p2p",
                streamPort = PangduStreamHostBridge.DefaultStreamPort,
                nativeP2pReady = streamInstalled || (NativeRemoteBridge.IsInstalled && nativeId.Length >= 6),
                nativeP2pRunning = streamInstalled ? PangduStreamHostBridge.IsRunning() : NativeRemoteBridge.IsHostRunning(),
#endif
                lanIp = LanNetwork.BestLanAddress(),
                meshIp = LanNetwork.BestMeshAddress(),
                nativeP2pId = advertisedNativeId,
                nativeP2pPassword = !String.IsNullOrWhiteSpace(prefs.AccessPassword) ? prefs.AccessPassword : prefs.NativeP2pPassword,
                nativeIdServer = primaryRelay != null ? primaryRelay.IdServer : RelayNodePool.DefaultIdServer,
                nativeRelayServer = primaryRelay != null ? primaryRelay.RelayServer : RelayNodePool.DefaultSgRelay,
                nativePublicKey = primaryRelay != null ? primaryRelay.PublicKey : RelayNodePool.DefaultPublicKey,
                relayPool = prefs.RelayPool.ToDto(),
                commander = prefs.Commander.ToDto(),
                aiPermissionMode = TunnelPreferences.NormalizeAiPermission(prefs.AiPermissionMode),
                agentPermissionMode = TunnelPreferences.NormalizeAgentPermission(prefs.AgentPermissionMode),
                activeJobs = ActiveJobCount,
                drives = drives.ToArray(),
                workspaces = prefs.EffectiveWorkspaces().ToArray(),
                agents = agents.Select(a => new {
                    id = a.Id,
                    name = a.Name,
                    path = a.Path,
                    kind = a.Kind,
                    installed = a.Installed,
                    supportsPermissions = a.SupportsPermissions,
                    version = a.Version
                }).ToArray()
            };
        }

        internal void HandleWorkspace(TunnelStream stream)
        {
            WriteJsonLine(stream, BuildWorkspacePayload());
        }

        // Unattended password authentication inside E2EE tunnel (zero click on PC!)
        // Optionally auto-enrolls a phone's 3072-bit RSA modulus into PhoneTrust so future reconnects need no password.
        internal bool HandleAuthAccess(TunnelStream stream, TunnelSession session, HostIdentity identity, PhoneTrust trust, out bool enrolled)
        {
            enrolled = false;
            string expectedPw = (Prefs.AccessPassword ?? "").Trim();
            if (expectedPw.Length < 4)
            {
                WriteJsonLine(stream, new { ok = false, code = "no_password", message = "目标电脑未设置连接密码" });
                return false;
            }
            string challenge = PhoneProof.RandomCode();
            WriteJsonLine(stream, new {
                challenge = challenge,
                host = Environment.MachineName,
                user = Environment.UserName,
                fingerprint = identity.Fingerprint,
                deviceCode = PairingWindow.DeviceDigits(identity.Fingerprint)
            });
            string line = ReadJsonLine(stream, 8192);
            if (line.Length == 0) return false;
            var req = Frames.Parse(line);
            string proofHex = req.Text("proof").Trim().ToLowerInvariant();
            string expectedHex;
            using (var hmac = new System.Security.Cryptography.HMACSHA256(Frames.Utf8.GetBytes(expectedPw)))
                expectedHex = BitConverter.ToString(hmac.ComputeHash(Frames.Utf8.GetBytes("pangdu-access-v1|" + challenge + "|" + identity.Fingerprint))).Replace("-", "").ToLowerInvariant();

            if (!ConstantTimeEquals(proofHex, expectedHex))
            {
                WriteJsonLine(stream, new { ok = false, code = "wrong_password", message = "连接密码不正确，请核对电脑端显示的连接密码" });
                return false;
            }

            string enrolledPhoneId = "";
            if (req.ContainsKey("phoneModulus") && !String.IsNullOrWhiteSpace(req.Text("phoneModulus")))
            {
                try
                {
                    byte[] mod = Convert.FromBase64String(req.Text("phoneModulus").Trim());
                    if (mod.Length == 384)
                    {
                        enrolledPhoneId = PhoneProof.Hash(mod);
                        trust.Approve(enrolledPhoneId, identity.Fingerprint);
                        enrolled = true;
                    }
                }
                catch { }
            }

            session.PhoneId = enrolledPhoneId.Length > 0 ? enrolledPhoneId : "access-granted";
            var entry = BeginEntry(session.PhoneId, "auth", "access-password", "full", "", "免同意密码直连认证通过");
            UpdateEntry(entry, "done", 0, 1, enrolled ? "已自动加入白名单" : "电脑互控临时全权会话");
            WriteJsonLine(stream, new {
                ok = true,
                host = Environment.MachineName,
                user = Environment.UserName,
                fingerprint = identity.Fingerprint,
                deviceCode = PairingWindow.DeviceDigits(identity.Fingerprint),
                nativeP2pId = PangduStreamHostBridge.IsInstalled
                    ? PairingWindow.DeviceDigits(identity.Fingerprint)
                    : NativeRemoteBridge.GetNativeId(),
                phoneId = enrolledPhoneId,
                enrolled = enrolled
            });
            return true;
        }

        private static bool ConstantTimeEquals(string a, string b)
        {
            if (a == null || b == null || a.Length != b.Length) return false;
            int diff = 0;
            for (int i = 0; i < a.Length; i++) diff |= a[i] ^ b[i];
            return diff == 0;
        }

        // Bidirectional STA clipboard sync over E2EE tunnel
        internal void HandleClipboard(TunnelStream stream, string phoneId)
        {
            string line = ReadJsonLine(stream, 262144);
            if (line.Length == 0) { WriteJsonLine(stream, new { ok = false, message = "空剪贴板请求" }); return; }
            var req = Frames.Parse(line);
            string action = req.Text("action").ToLowerInvariant();
            string resultText = "";
            string err = null;
            var done = new ManualResetEventSlim(false);
            var sta = new Thread(delegate() {
                try
                {
                    if (action == "set")
                    {
                        string text = req.Text("text");
                        if (text.Length > 131072) throw new InvalidOperationException("剪贴板文本超过 128 KB");
                        System.Windows.Forms.Clipboard.SetText(text);
                        resultText = text;
                    }
                    else
                    {
                        resultText = System.Windows.Forms.Clipboard.ContainsText()
                            ? System.Windows.Forms.Clipboard.GetText()
                            : "";
                        if (resultText.Length > 65536) resultText = resultText.Substring(0, 65536);
                    }
                }
                catch (Exception ex) { err = ex.Message; }
                finally { done.Set(); }
            });
            sta.SetApartmentState(ApartmentState.STA);
            sta.IsBackground = true;
            sta.Start();
            done.Wait(3000);
            if (err != null) WriteJsonLine(stream, new { ok = false, message = err });
            else WriteJsonLine(stream, new { ok = true, action = action, text = resultText });
        }

        // One-shot PC screenshot for Chat AI `pc_screenshot` (with real cursor included)
        internal void HandleScreenshot(TunnelStream stream, string phoneId)
        {
            string line = ReadJsonLine(stream, 4096);
            int monitor = 0;
            int maxW = 1280;
            if (line.Length > 0)
            {
                try
                {
                    var req = Frames.Parse(line);
                    if (req.ContainsKey("monitor")) monitor = req.Number("monitor");
                    if (req.ContainsKey("maxWidth")) maxW = Math.Max(480, Math.Min(1920, req.Number("maxWidth")));
                }
                catch { }
            }
            int w, h, actualMon;
            byte[] jpeg = AiScreenCapture.CaptureSingleFrameForAi(monitor, maxW, 74L, out w, out h, out actualMon);
            if (jpeg == null || jpeg.Length == 0)
            {
                WriteJsonLine(stream, new { ok = false, message = "抓取电脑屏幕失败（可能处于锁屏界面）" });
                return;
            }
            var e = BeginEntry(phoneId, "screenshot", "desktop", "", "", "AI 抓取电脑屏幕（显示器 " + (actualMon + 1) + "）");
            UpdateEntry(e, "done", 0, 1, w + "x" + h + " (" + jpeg.Length + " B)");
            WriteJsonLine(stream, new {
                ok = true,
                monitor = actualMon,
                width = w,
                height = h,
                mime = "image/jpeg",
                dataBase64 = Convert.ToBase64String(jpeg)
            });
        }

        // Local synchronous command execution (also powers the desktop AI console quick-test input)
        internal Dictionary<string, object> ExecuteLocalCommand(string command, string cwd, string shell, int timeoutSec, string phoneId, TunnelStream cancelStream = null)
        {
            string cmd = (command ?? "").Trim();
            string resolvedCwd = ResolveWorkingDirectory(cwd);
            string kind = String.IsNullOrEmpty(phoneId) ? "local" : "exec";
            string shellKind = String.Equals(shell, "cmd", StringComparison.OrdinalIgnoreCase) ? "cmd" : "powershell";

            if (cmd.Length == 0 || cmd.Length > 32768)
                return new Dictionary<string, object> { { "ok", false }, { "code", "invalid_command" }, { "message", "命令为空或过长" } };

            if (!String.IsNullOrEmpty(phoneId) && !AiTerminalEnabled)
            {
                var b = BeginEntry(phoneId, kind, shellKind, "", resolvedCwd, cmd);
                UpdateEntry(b, "blocked", -1, 0, "电脑端已暂停 AI 远程终端权限");
                return new Dictionary<string, object> { { "ok", false }, { "code", "ai_disabled" }, { "message", "电脑端已暂停 AI 远程终端权限，请在胖嘟桌面版重新开启" } };
            }

            if (IsHardBlockedCommand(cmd))
            {
                var b = BeginEntry(phoneId, kind, shellKind, "", resolvedCwd, cmd);
                UpdateEntry(b, "blocked", -1, 0, "已拦截高危破坏或密钥读取命令");
                return new Dictionary<string, object> { { "ok", false }, { "code", "hard_blocked" }, { "message", "安全策略已拦截该高危系统破坏或密钥读取命令" } };
            }

            int clampedTimeout = Math.Max(5, Math.Min(300, timeoutSec > 0 ? timeoutSec : 45));
            var entry = BeginEntry(phoneId, kind, shellKind, "", resolvedCwd, cmd);
            var sw = Stopwatch.StartNew();

            ProcessStartInfo psi;
            if (shellKind == "cmd")
            {
                psi = new ProcessStartInfo {
                    FileName = Path.Combine(Environment.SystemDirectory, "cmd.exe"),
                    Arguments = "/d /s /c \"chcp 65001>nul & " + cmd.Replace("\"", "\\\"") + "\"",
                    WorkingDirectory = resolvedCwd,
                    UseShellExecute = false,
                    CreateNoWindow = true,
                    RedirectStandardInput = true,
                    RedirectStandardOutput = true,
                    RedirectStandardError = true,
                    StandardOutputEncoding = Encoding.UTF8,
                    StandardErrorEncoding = Encoding.UTF8
                };
            }
            else
            {
                string wrapped = "$ProgressPreference='SilentlyContinue'\n" +
                    "[Console]::InputEncoding=[Console]::OutputEncoding=[System.Text.Encoding]::UTF8\n" +
                    "$OutputEncoding=[System.Text.Encoding]::UTF8\n" + cmd;
                string encoded = Convert.ToBase64String(Encoding.Unicode.GetBytes(wrapped));
                psi = new ProcessStartInfo {
                    FileName = Path.Combine(Environment.SystemDirectory, @"WindowsPowerShell\v1.0\powershell.exe"),
                    Arguments = "-NoLogo -NoProfile -NonInteractive -ExecutionPolicy Bypass -EncodedCommand " + encoded,
                    WorkingDirectory = resolvedCwd,
                    UseShellExecute = false,
                    CreateNoWindow = true,
                    RedirectStandardInput = true,
                    RedirectStandardOutput = true,
                    RedirectStandardError = true,
                    StandardOutputEncoding = Encoding.UTF8,
                    StandardErrorEncoding = Encoding.UTF8
                };
            }

            var job = new ActiveJob(MakeKillOnCloseJob());
            lock (gate) activeJobs.Add(job);
            bool timedOut = false;
            bool truncated = false;
            int exitCode = -1;
            var stdoutSb = new StringBuilder();
            var stderrSb = new StringBuilder();

            using (var proc = new Process { StartInfo = psi })
            using (var doneEvent = new ManualResetEventSlim(false))
            using (var timeoutTimer = new Timer(_ => {
                if (!doneEvent.IsSet) { timedOut = true; job.Kill(); }
            }, null, clampedTimeout * 1000, Timeout.Infinite))
            {
                try
                {
                    if (!proc.Start()) throw new IOException("启动终端进程失败");
                    AssignProcessToJobObject(GetJobHandleUnsafe(job), proc.Handle);
                    try { proc.StandardInput.Close(); } catch { }

                    // Cancel immediately if the phone closes the stream while command is running
                    if (cancelStream != null)
                    {
                        new Thread(delegate() {
                            try
                            {
                                byte[] tmp = new byte[64];
                                while (!doneEvent.IsSet && cancelStream.Read(tmp, 0, tmp.Length) > 0) { }
                            }
                            catch { }
                            if (!doneEvent.IsSet) job.Kill();
                        }) { IsBackground = true }.Start();
                    }

                    var tOut = new Thread(() => DrainBounded(proc.StandardOutput, stdoutSb, 32768, ref truncated)) { IsBackground = true };
                    var tErr = new Thread(() => DrainBounded(proc.StandardError, stderrSb, 16384, ref truncated)) { IsBackground = true };
                    tOut.Start();
                    tErr.Start();

                    proc.WaitForExit();
                    tOut.Join(2000);
                    tErr.Join(2000);
                    exitCode = proc.ExitCode;
                }
                catch (Exception ex)
                {
                    if (stderrSb.Length == 0) stderrSb.Append(ex.Message);
                }
                finally
                {
                    doneEvent.Set();
                    lock (gate) activeJobs.Remove(job);
                    job.Release();
                }
            }

            sw.Stop();
            string stdout = stdoutSb.ToString();
            string stderr = stderrSb.ToString();
            string state = job.Killed ? (timedOut ? "failed" : "killed") : (exitCode == 0 ? "done" : "failed");
            string preview = (stdout.Length > 0 ? stdout : stderr).Trim();
            UpdateEntry(entry, state, exitCode, sw.ElapsedMilliseconds, preview);

            return new Dictionary<string, object> {
                { "ok", !timedOut && !job.Killed && exitCode == 0 },
                { "exitCode", exitCode },
                { "stdout", stdout },
                { "stderr", stderr },
                { "cwd", resolvedCwd },
                { "shell", shellKind },
                { "durationMs", sw.ElapsedMilliseconds },
                { "timedOut", timedOut },
                { "killed", job.Killed && !timedOut },
                { "truncated", truncated }
            };
        }

        // Reflection-free safe handle access helper inside ActiveJob pattern
        private static IntPtr GetJobHandleUnsafe(ActiveJob job)
        {
            var field = typeof(ActiveJob).GetField("handle", System.Reflection.BindingFlags.Instance | System.Reflection.BindingFlags.NonPublic);
            return field != null ? (IntPtr)field.GetValue(job) : IntPtr.Zero;
        }

        private static void DrainBounded(StreamReader reader, StringBuilder sb, int maxChars, ref bool truncated)
        {
            try
            {
                char[] buf = new char[2048];
                int n;
                while ((n = reader.Read(buf, 0, buf.Length)) > 0)
                {
                    lock (sb)
                    {
                        int room = maxChars - sb.Length;
                        if (room > 0)
                        {
                            sb.Append(buf, 0, Math.Min(n, room));
                            if (n > room) truncated = true;
                        }
                        else truncated = true;
                    }
                }
            }
            catch { }
        }

        internal void HandleExec(TunnelStream stream, string phoneId)
        {
            string line = ReadJsonLine(stream, 65536);
            if (line.Length == 0)
            {
                WriteJsonLine(stream, new { ok = false, code = "empty", message = "未收到执行请求" });
                return;
            }
            var req = Frames.Parse(line);
            string command = req.Text("command");
            string cwd = req.Text("cwd");
            string shell = req.Text("shell");
            int timeoutSec = req.ContainsKey("timeoutSec") ? req.Number("timeoutSec") : 45;
            var res = ExecuteLocalCommand(command, cwd, shell, timeoutSec, phoneId, stream);
            WriteJsonLine(stream, res);
        }

        internal void HandleFs(TunnelStream stream, string phoneId)
        {
            string line = ReadJsonLine(stream, 6 * 1024 * 1024);
            if (line.Length == 0)
            {
                WriteJsonLine(stream, new { ok = false, code = "empty", message = "未收到文件请求" });
                return;
            }
            var req = Frames.Parse(line);
            string action = req.Text("action").ToLowerInvariant();
            string path = req.Text("path");

            if (!AiTerminalEnabled && action != "drives" && action != "list_dir")
            {
                WriteJsonLine(stream, new { ok = false, code = "ai_disabled", message = "电脑端已暂停 AI 远程操作权限" });
                return;
            }

            try
            {
                switch (action)
                {
                    case "drives":
                    {
                        var drives = DriveInfo.GetDrives()
                            .Where(d => { try { return d.IsReady && (d.DriveType == DriveType.Fixed || d.DriveType == DriveType.Removable); } catch { return false; } })
                            .Select(d => new { name = d.Name, label = d.VolumeLabel ?? "", freeGb = Math.Round(d.AvailableFreeSpace / 1073741824.0, 1) })
                            .ToArray();
                        WriteJsonLine(stream, new { ok = true, drives = drives, workspaces = Prefs.EffectiveWorkspaces().ToArray() });
                        return;
                    }
                    case "list_dir":
                    {
                        string target = String.IsNullOrWhiteSpace(path) ? ResolveWorkingDirectory("") : Path.GetFullPath(path.Trim());
                        if (IsProtectedPath(target))
                        {
                            WriteJsonLine(stream, new { ok = false, code = "protected_path", message = "安全策略禁止访问该受保护目录" });
                            return;
                        }
                        if (!Directory.Exists(target))
                        {
                            WriteJsonLine(stream, new { ok = false, code = "not_found", message = "目录不存在：" + target });
                            return;
                        }
                        int limit = req.ContainsKey("maxEntries") ? Math.Max(10, Math.Min(300, req.Number("maxEntries"))) : 120;
                        var di = new DirectoryInfo(target);
                        var items = new List<object>();
                        foreach (var sub in di.EnumerateDirectories().OrderBy(d => d.Name, StringComparer.OrdinalIgnoreCase))
                        {
                            if (items.Count >= limit) break;
                            if (IsProtectedPath(sub.FullName)) continue;
                            items.Add(new { name = sub.Name, path = sub.FullName, isDir = true, size = 0L, modified = sub.LastWriteTimeUtc.ToString("yyyy-MM-dd HH:mm") });
                        }
                        foreach (var f in di.EnumerateFiles().OrderBy(f => f.Name, StringComparer.OrdinalIgnoreCase))
                        {
                            if (items.Count >= limit) break;
                            if (IsProtectedPath(f.FullName)) continue;
                            items.Add(new { name = f.Name, path = f.FullName, isDir = false, size = f.Length, modified = f.LastWriteTimeUtc.ToString("yyyy-MM-dd HH:mm") });
                        }
                        string parent = di.Parent != null ? di.Parent.FullName : "";
                        WriteJsonLine(stream, new { ok = true, path = di.FullName, parent = parent, entries = items.ToArray() });
                        return;
                    }
                    case "mkdir":
                    {
                        string target = Path.GetFullPath(path.Trim());
                        if (IsProtectedPath(target)) { WriteJsonLine(stream, new { ok = false, code = "protected_path", message = "禁止在此路径创建目录" }); return; }
                        var e = BeginEntry(phoneId, "fs", "mkdir", "", target, "新建目录 " + target);
                        Directory.CreateDirectory(target);
                        UpdateEntry(e, "done", 0, 1, "已创建 " + target);
                        WriteJsonLine(stream, new { ok = true, path = target });
                        return;
                    }
                    case "add_workspace":
                    {
                        string target = Path.GetFullPath(path.Trim());
                        if (!Directory.Exists(target)) { WriteJsonLine(stream, new { ok = false, message = "目录不存在" }); return; }
                        Prefs.AddWorkspace(target);
                        try { prefsSaver(); } catch { }
                        Notify();
                        WriteJsonLine(stream, new { ok = true, workspaces = Prefs.EffectiveWorkspaces().ToArray() });
                        return;
                    }
                    case "set_prefs":
                    {
                        var p = Prefs;
                        if (req.ContainsKey("aiPermissionMode")) p.AiPermissionMode = TunnelPreferences.NormalizeAiPermission(req.Text("aiPermissionMode"));
                        if (req.ContainsKey("agentPermissionMode")) p.AgentPermissionMode = TunnelPreferences.NormalizeAgentPermission(req.Text("agentPermissionMode"));
                        try { prefsSaver(); } catch { }
                        Notify();
                        WriteJsonLine(stream, new { ok = true, aiPermissionMode = p.AiPermissionMode, agentPermissionMode = p.AgentPermissionMode });
                        return;
                    }
                    case "read_file":
                    {
                        string target = Path.GetFullPath(path.Trim());
                        if (IsProtectedPath(target)) { WriteJsonLine(stream, new { ok = false, code = "protected_path", message = "安全策略禁止读取该受保护文件" }); return; }
                        if (!File.Exists(target)) { WriteJsonLine(stream, new { ok = false, code = "not_found", message = "文件不存在：" + target }); return; }
                        int startLine = req.ContainsKey("startLine") ? Math.Max(1, req.Number("startLine")) : 1;
                        int endLine = req.ContainsKey("endLine") ? Math.Max(startLine, req.Number("endLine")) : startLine + 249;
                        var sb = new StringBuilder();
                        int lineNo = 0;
                        bool truncated = false;
                        using (var reader = new StreamReader(target, Encoding.UTF8, true))
                        {
                            string l;
                            while ((l = reader.ReadLine()) != null)
                            {
                                lineNo++;
                                if (lineNo < startLine) continue;
                                if (lineNo > endLine) { truncated = true; break; }
                                if (sb.Length + l.Length + 2 > 32768) { truncated = true; break; }
                                if (sb.Length > 0) sb.Append('\n');
                                sb.Append(l);
                            }
                        }
                        var e = BeginEntry(phoneId, "fs", "read_file", "", Path.GetDirectoryName(target) ?? "", "读取 " + Path.GetFileName(target));
                        UpdateEntry(e, "done", 0, 1, "已读取 " + sb.Length + " 字符");
                        WriteJsonLine(stream, new { ok = true, path = target, startLine = startLine, totalReadLines = lineNo, truncated = truncated, content = sb.ToString() });
                        return;
                    }
                    case "write_file":
                    {
                        string target = Path.GetFullPath(path.Trim());
                        if (IsProtectedPath(target)) { WriteJsonLine(stream, new { ok = false, code = "protected_path", message = "安全策略禁止写入该受保护路径" }); return; }
                        string content = req.Text("content");
                        if (content.Length > 262144) { WriteJsonLine(stream, new { ok = false, message = "单次写入内容超过 256 KB 上限" }); return; }
                        bool append = req.ContainsKey("append") && req["append"] is bool && (bool)req["append"];
                        string dir = Path.GetDirectoryName(target);
                        if (!String.IsNullOrEmpty(dir)) Directory.CreateDirectory(dir);
                        var e = BeginEntry(phoneId, "fs", "write_file", "", dir ?? "", (append ? "追加 " : "写入 ") + Path.GetFileName(target));
                        if (append) File.AppendAllText(target, content, Frames.Utf8);
                        else File.WriteAllText(target, content, Frames.Utf8);
                        UpdateEntry(e, "done", 0, 1, "已写入 " + content.Length + " 字符");
                        WriteJsonLine(stream, new { ok = true, path = target, bytes = Frames.Utf8.GetByteCount(content) });
                        return;
                    }
                    case "upload_b64":
                    {
                        string target = Path.GetFullPath(path.Trim());
                        if (IsProtectedPath(target)) { WriteJsonLine(stream, new { ok = false, code = "protected_path", message = "安全策略禁止上传到此路径" }); return; }
                        string b64 = req.Text("dataBase64");
                        byte[] raw = Convert.FromBase64String(b64);
                        if (raw.Length > 4 * 1024 * 1024) { WriteJsonLine(stream, new { ok = false, message = "直传文件超过 4 MB 限制，请使用文件互传通道" }); return; }
                        string dir = Path.GetDirectoryName(target);
                        if (!String.IsNullOrEmpty(dir)) Directory.CreateDirectory(dir);
                        var e = BeginEntry(phoneId, "fs", "upload", "", dir ?? "", "传入文件 " + Path.GetFileName(target));
                        File.WriteAllBytes(target, raw);
                        UpdateEntry(e, "done", 0, 1, "已保存 " + raw.Length + " 字节");
                        WriteJsonLine(stream, new { ok = true, path = target, bytes = raw.Length });
                        return;
                    }
                    default:
                        WriteJsonLine(stream, new { ok = false, code = "unknown_action", message = "不支持的文件动作：" + action });
                        return;
                }
            }
            catch (Exception ex)
            {
                WriteJsonLine(stream, new { ok = false, code = "fs_error", message = ex.Message });
            }
        }

        // Builds CLI invocation arguments for any discovered AI coding agent + permission level.
        internal static ProcessStartInfo BuildAgentStartInfo(AgentProgram.DiscoveredAgent agent, string cwd, string permission, string prompt, out bool passPromptViaStdin)
        {
            string perm = TunnelPreferences.NormalizeAgentPermission(permission);
            passPromptViaStdin = true;
            string args;
            switch (agent.Id)
            {
                case "claude":
                    if (perm == "readonly")
                        args = "--print --output-format text --no-session-persistence --permission-mode plan --tools Read Glob Grep";
                    else if (perm == "full")
                        args = "--print --output-format text --no-session-persistence --dangerously-skip-permissions";
                    else
                        args = "--print --output-format text --no-session-persistence --permission-mode acceptEdits";
                    break;
                case "codex":
                    if (perm == "readonly")
                        args = "exec --sandbox read-only --ephemeral --skip-git-repo-check -";
                    else if (perm == "full")
                        args = "exec --dangerously-bypass-approvals-and-sandbox --skip-git-repo-check -";
                    else
                        args = "exec --sandbox workspace-write --full-auto --skip-git-repo-check -";
                    break;
                case "gemini":
                    args = perm == "full" ? "--yolo -p \"\"" : "-p \"\"";
                    break;
                case "qwen":
                    args = perm == "full" ? "--yolo -p \"\"" : "-p \"\"";
                    break;
                case "opencode":
                    passPromptViaStdin = false;
                    args = "run " + QuoteArg(prompt);
                    break;
                case "aider":
                    passPromptViaStdin = false;
                    args = "--no-pretty --no-auto-commits " +
                        (perm == "readonly" ? "--chat-mode ask " : "--yes-always ") +
                        "--message " + QuoteArg(prompt);
                    break;
                case "qoder":
                    passPromptViaStdin = false;
                    args = (perm == "full" ? "--yolo " : "") + "-p " + QuoteArg(prompt);
                    break;
                case "kimi":
                    args = "-p \"\"";
                    break;
                case "cursor":
                    passPromptViaStdin = false;
                    args = (perm == "full" ? "--force " : "") + "-p " + QuoteArg(prompt);
                    break;
                default:
                    args = "";
                    break;
            }
            bool shim = agent.Path.EndsWith(".cmd", StringComparison.OrdinalIgnoreCase) ||
                agent.Path.EndsWith(".bat", StringComparison.OrdinalIgnoreCase);
            return new ProcessStartInfo {
                FileName = shim ? Path.Combine(Environment.SystemDirectory, "cmd.exe") : agent.Path,
                Arguments = shim ? "/d /s /c \"\"" + agent.Path + "\" " + args + "\"" : args,
                WorkingDirectory = cwd,
                UseShellExecute = false,
                CreateNoWindow = true,
                RedirectStandardInput = true,
                RedirectStandardOutput = true,
                RedirectStandardError = true,
                StandardOutputEncoding = Encoding.UTF8,
                StandardErrorEncoding = Encoding.UTF8
            };
        }

        private static string QuoteArg(string text)
        {
            if (text == null) return "\"\"";
            string safe = text.Replace("\r", " ").Replace("\n", " ").Replace("\"", "\\\"");
            return "\"" + safe + "\"";
        }

        // Direct Qoder-style AI Agent dispatch with real-time NDJSON progress streaming.
        internal void HandleAiTask(TunnelStream stream, string phoneId)
        {
            string line = ReadJsonLine(stream, 65536);
            if (line.Length == 0)
            {
                WriteJsonLine(stream, new { type = "done", ok = false, code = "empty", message = "未收到派活请求" });
                return;
            }
            var req = Frames.Parse(line);
            string agentId = req.Text("agent").Trim().ToLowerInvariant();
            string prompt = req.Text("prompt").Trim();
            string cwd = ResolveWorkingDirectory(req.Text("cwd"));
            string perm = TunnelPreferences.NormalizeAgentPermission(req.ContainsKey("permission") ? req.Text("permission") : Prefs.AgentPermissionMode);
            int timeoutSec = req.ContainsKey("timeoutSec") ? Math.Max(30, Math.Min(1200, req.Number("timeoutSec"))) : 480;

            if (!AiTerminalEnabled)
            {
                WriteJsonLine(stream, new { type = "done", ok = false, code = "ai_disabled", message = "电脑端已暂停 AI 远程操控权限" });
                return;
            }
            if (prompt.Length == 0 || prompt.Length > 24000)
            {
                WriteJsonLine(stream, new { type = "done", ok = false, code = "invalid_prompt", message = "任务描述不能为空且不超过 24000 字" });
                return;
            }
            if (IsHardBlockedCommand(prompt))
            {
                WriteJsonLine(stream, new { type = "done", ok = false, code = "hard_blocked", message = "安全策略拦截了高危系统破坏或密钥读取指令" });
                return;
            }

            var discovered = AgentProgram.DiscoverAllAgents(Environment.GetEnvironmentVariable("PATH"), Prefs.CustomAgents);
            var target = discovered.FirstOrDefault(a => a.Installed && a.Kind == "agent" &&
                String.Equals(a.Id, agentId, StringComparison.OrdinalIgnoreCase));
            if (target == null && String.IsNullOrEmpty(agentId))
                target = discovered.FirstOrDefault(a => a.Installed && a.Kind == "agent");
            if (target == null)
            {
                var installedNames = discovered.Where(a => a.Installed && a.Kind == "agent").Select(a => a.Id).ToArray();
                WriteJsonLine(stream, new {
                    type = "done", ok = false, code = "agent_not_installed",
                    message = "电脑上未检测到 " + (agentId.Length > 0 ? agentId : "任何 AI 命令行工具") +
                        (installedNames.Length > 0 ? "（当前已装：" + String.Join(", ", installedNames) + "）" : "，请改用 pc_run_command 直接操控终端")
                });
                return;
            }

            var entry = BeginEntry(phoneId, "ai-task", target.Id, perm, cwd, "[" + target.Name + "] " + prompt);
            var sw = Stopwatch.StartNew();
            object streamLock = new object();
            Action<object> sendLine = delegate(object payload) {
                lock (streamLock)
                {
                    try { WriteJsonLine(stream, payload); } catch { }
                }
            };

            bool viaStdin;
            var psi = BuildAgentStartInfo(target, cwd, perm, prompt, out viaStdin);
            var job = new ActiveJob(MakeKillOnCloseJob());
            lock (gate) activeJobs.Add(job);
            var liveMirror = liveAgents.RegisterExternal(entry.Id, target.Id, target.Name, cwd, perm, "ai-task", prompt, () => job.Kill());
            liveMirror.AppendOutput("$ " + target.Name + " (" + cwd + ")\n> " + prompt + "\n\n");
            sendLine(new { type = "started", taskId = entry.Id, sessionId = liveMirror.Id, agent = target.Id, agentName = target.Name, cwd = cwd, permission = perm });
            bool timedOut = false;
            int exitCode = -1;
            var outBuf = new StringBuilder();
            var errBuf = new StringBuilder();

            using (var proc = new Process { StartInfo = psi })
            using (var doneEvent = new ManualResetEventSlim(false))
            using (var timer = new Timer(_ => {
                if (!doneEvent.IsSet) { timedOut = true; job.Kill(); }
            }, null, timeoutSec * 1000, Timeout.Infinite))
            {
                try
                {
                    if (!proc.Start()) throw new IOException("启动 " + target.Name + " 失败");
                    AssignProcessToJobObject(GetJobHandleUnsafe(job), proc.Handle);
                    if (viaStdin)
                    {
                        try
                        {
                            using (var writer = new StreamWriter(proc.StandardInput.BaseStream, Frames.Utf8, 4096, false))
                                writer.Write(prompt);
                        }
                        catch { }
                    }
                    else
                    {
                        try { proc.StandardInput.Close(); } catch { }
                    }

                    // Cancel immediately if phone closes stream
                    new Thread(delegate() {
                        try
                        {
                            byte[] tmp = new byte[64];
                            while (!doneEvent.IsSet && stream.Read(tmp, 0, tmp.Length) > 0) { }
                        }
                        catch { }
                        if (!doneEvent.IsSet) job.Kill();
                    }) { IsBackground = true }.Start();

                    Action<StreamReader, StringBuilder, string> pump = delegate(StreamReader r, StringBuilder acc, string label) {
                        try
                        {
                            char[] buf = new char[1024];
                            int n;
                            while ((n = r.Read(buf, 0, buf.Length)) > 0)
                            {
                                string chunk = new string(buf, 0, n);
                                lock (acc)
                                {
                                    if (acc.Length < 48000) acc.Append(chunk.Length > 48000 - acc.Length ? chunk.Substring(0, 48000 - acc.Length) : chunk);
                                }
                                UpdateEntry(entry, "running", -1, sw.ElapsedMilliseconds, outBuf.ToString());
                                liveMirror.AppendOutput(chunk);
                                sendLine(new { type = "chunk", stream = label, text = chunk });
                            }
                        }
                        catch { }
                    };

                    var tOut = new Thread(() => pump(proc.StandardOutput, outBuf, "stdout")) { IsBackground = true };
                    var tErr = new Thread(() => pump(proc.StandardError, errBuf, "stderr")) { IsBackground = true };
                    tOut.Start();
                    tErr.Start();
                    proc.WaitForExit();
                    tOut.Join(2000);
                    tErr.Join(2000);
                    exitCode = proc.ExitCode;
                }
                catch (Exception ex)
                {
                    if (errBuf.Length == 0) errBuf.Append(ex.Message);
                }
                finally
                {
                    doneEvent.Set();
                    lock (gate) activeJobs.Remove(job);
                    job.Release();
                }
            }

            sw.Stop();
            string output = outBuf.ToString().Trim();
            string errText = errBuf.ToString().Trim();
            bool ok = !timedOut && !job.Killed && exitCode == 0;
            string state = job.Killed ? (timedOut ? "failed" : "killed") : (ok ? "done" : "failed");
            UpdateEntry(entry, state, exitCode, sw.ElapsedMilliseconds, output.Length > 0 ? output : errText);
            liveMirror.Complete(state, exitCode);

            sendLine(new {
                type = "done",
                ok = ok,
                taskId = entry.Id,
                agent = target.Id,
                agentName = target.Name,
                cwd = cwd,
                permission = perm,
                exitCode = exitCode,
                output = output,
                stderr = errText,
                durationMs = sw.ElapsedMilliseconds,
                timedOut = timedOut,
                killed = job.Killed && !timedOut
            });
        }

        // Resolves program & arguments for an interactive ConPTY mapped terminal session.
        // When nativeSessionId is supplied for Claude Code, passes `--session-id` so conversations land natively in ~/.claude!
        // When initialPrompt is supplied for an installed AI CLI (claude/codex/gemini), passes it cleanly as a CLI argument
        // instead of blindly typing natural language into PowerShell!
        internal void ResolveInteractiveLaunch(string agentId, string cwd, string permission, string nativeSessionId,
            out string program, out string flags, out string resolvedCwd, string initialPrompt = "")
        {
            resolvedCwd = ResolveWorkingDirectory(cwd);
            string id = (agentId ?? "powershell").Trim().ToLowerInvariant();
            string perm = TunnelPreferences.NormalizeAgentPermission(permission);
            var all = AgentProgram.DiscoverAllAgents(Environment.GetEnvironmentVariable("PATH"), Prefs.CustomAgents);
            var hit = all.FirstOrDefault(a => a.Installed && String.Equals(a.Id, id, StringComparison.OrdinalIgnoreCase));

            if (hit == null || id == "powershell")
            {
                program = Path.Combine(Environment.SystemDirectory, @"WindowsPowerShell\v1.0\powershell.exe");
                flags = " -NoLogo -NoProfile";
                return;
            }
            if (id == "pwsh")
            {
                program = hit.Path;
                flags = " -NoLogo -NoProfile";
                return;
            }
            if (id == "cmd")
            {
                program = hit.Path;
                flags = " /K chcp 65001";
                return;
            }
            if (id == "gitbash")
            {
                program = hit.Path;
                flags = " --login -i";
                return;
            }

            // Launch AI CLI inside PowerShell so .cmd shims, UTF-8, and native CLI session history persist cleanly
            string promptClean = (initialPrompt ?? "").Replace("\r", " ").Replace("\n", " ").Trim();
            string psPromptEscaped = promptClean.Replace("'", "''");
            string agentFlags = "";
            bool isPrintTask = false;
            if (id == "claude")
            {
                agentFlags = perm == "readonly" ? " --permission-mode plan" : perm == "full" ? " --dangerously-skip-permissions" : " --permission-mode acceptEdits";
                if (!String.IsNullOrWhiteSpace(nativeSessionId))
                    agentFlags += " --session-id " + nativeSessionId;
                if (promptClean.Length > 0)
                {
                    agentFlags += " -p '" + psPromptEscaped + "'";
                    isPrintTask = true;
                }
            }
            else if (id == "codex")
            {
                agentFlags = perm == "readonly" ? " --sandbox read-only" : perm == "full" ? " --dangerously-bypass-approvals-and-sandbox" : " --sandbox workspace-write";
                if (promptClean.Length > 0)
                {
                    agentFlags = " exec" + agentFlags + " '" + psPromptEscaped + "'";
                    isPrintTask = true;
                }
            }
            else if (id == "gemini")
            {
                if (perm == "full") agentFlags = " --yolo";
                if (promptClean.Length > 0)
                {
                    agentFlags += " -p '" + psPromptEscaped + "'";
                    isPrintTask = true;
                }
            }
            else if (promptClean.Length > 0)
            {
                agentFlags += " '" + psPromptEscaped + "'";
            }

            program = Path.Combine(Environment.SystemDirectory, @"WindowsPowerShell\v1.0\powershell.exe");
            string exitFlag = isPrintTask ? "" : " -NoExit";
            flags = " -NoLogo -NoProfile" + exitFlag + " -Command \"[Console]::OutputEncoding=[Text.UTF8Encoding]::UTF8; & '" + hit.Path.Replace("'", "''") + "'" + agentFlags + "\"";
        }

        internal TunnelShell HandleShellLaunch(TunnelStream stream, int cols, int rows, string phoneId)
        {
            string line = ReadJsonLine(stream, 8192);
            string agentId = "powershell";
            string cwd = "";
            string perm = Prefs.AgentPermissionMode;
            if (line.Length > 0)
            {
                try
                {
                    var req = Frames.Parse(line);
                    if (req.ContainsKey("agent")) agentId = req.Text("agent");
                    if (req.ContainsKey("cwd")) cwd = req.Text("cwd");
                    if (req.ContainsKey("permission")) perm = req.Text("permission");
                }
                catch { }
            }
            string prog, flags, resolvedCwd;
            ResolveInteractiveLaunch(agentId, cwd, perm, "", out prog, out flags, out resolvedCwd);
            var e = BeginEntry(phoneId, "shell", agentId, perm, resolvedCwd, "开启映射终端：" + agentId);
            UpdateEntry(e, "done", 0, 1, "工作目录 " + resolvedCwd);
            return TunnelShell.StartProgram(prog, flags, resolvedCwd, cols, rows, stream);
        }

        internal void HandleAgentLive(TunnelStream stream, string phoneId)
        {
            string line = ReadJsonLine(stream, 65536);
            if (line.Length == 0)
            {
                WriteJsonLine(stream, new { ok = false, message = "空请求" });
                return;
            }
            var req = Frames.Parse(line);
            string action = req.Text("action").Trim().ToLowerInvariant();

            if (action == "list")
            {
                var list = liveAgents.Snapshot().Select(s => s.ToSummaryObject()).ToArray();
                WriteJsonLine(stream, new { ok = true, sessions = list, commander = commander.Config.ToDto() });
                return;
            }
            if (action == "commander_state")
            {
                WriteJsonLine(stream, commander.BuildStateDto());
                return;
            }
            if (action == "commander_config_set")
            {
                commander.UpdateConfig(
                    req.ContainsKey("mode") ? req.Text("mode") : null,
                    req.ContainsKey("apiModel") ? req.Text("apiModel") : null,
                    req.ContainsKey("apiBaseUrl") ? req.Text("apiBaseUrl") : null,
                    req.ContainsKey("apiKey") ? req.Text("apiKey") : null,
                    req.ContainsKey("localCliTool") ? req.Text("localCliTool") : null,
                    req.ContainsKey("autoFeedback") && req["autoFeedback"] is bool ? (bool?)req["autoFeedback"] : null,
                    req.ContainsKey("syncNativeCliHistory") && req["syncNativeCliHistory"] is bool ? (bool?)req["syncNativeCliHistory"] : null);
                WriteJsonLine(stream, new { ok = true, config = commander.Config.ToDto() });
                return;
            }
            if (action == "commander_dispatch")
            {
                if (!AiTerminalEnabled)
                {
                    WriteJsonLine(stream, new { ok = false, code = "ai_disabled", message = "电脑端已暂停 AI 远程权限" });
                    return;
                }
                string text = req.Text("text");
                string cwd = req.Text("cwd");
                var reply = commander.Dispatch(text, cwd, "phone");
                WriteJsonLine(stream, new {
                    ok = reply != null,
                    reply = reply != null ? reply.ToDto() : null,
                    sessions = liveAgents.Snapshot().Select(s => s.ToSummaryObject()).ToArray()
                });
                return;
            }
            if (action == "feedback_reply")
            {
                string sid = req.Text("id");
                bool approve = !req.ContainsKey("approve") || (req["approve"] is bool && (bool)req["approve"]);
                bool ok = commander.ReplyFeedback(sid, approve);
                WriteJsonLine(stream, new { ok = ok, id = sid, approve = approve });
                return;
            }
            if (action == "relay_pool_get")
            {
                WriteJsonLine(stream, new { ok = true, relayPool = Prefs.RelayPool.ToDto() });
                return;
            }
            if (action == "relay_pool_set")
            {
                bool af = !req.ContainsKey("autoFailoverOnDial") || (req["autoFailoverOnDial"] is bool && (bool)req["autoFailoverOnDial"]);
                bool ip4 = !req.ContainsKey("preferIpv4Direct") || (req["preferIpv4Direct"] is bool && (bool)req["preferIpv4Direct"]);
                if (req.ContainsKey("nodes"))
                    Prefs.RelayPool = RelayNodePool.FromList(req["nodes"], af, ip4);
                else
                {
                    Prefs.RelayPool.AutoFailoverOnDial = af;
                    Prefs.RelayPool.PreferIpv4Direct = ip4;
                }
                if (req.ContainsKey("primaryId") && !String.IsNullOrWhiteSpace(req.Text("primaryId")))
                    Prefs.RelayPool.SetPrimary(req.Text("primaryId"));
                string note;
                NativeRemoteBridge.QueueServerProfileForNextLaunch(Prefs.RelayPool.ActivePrimary(), out note);
                if (PangduStreamHostBridge.IsInstalled && !String.IsNullOrEmpty(PangduStreamHostBridge.CurrentDeviceCode))
                {
                    var node = Prefs.RelayPool.ActivePrimary();
                    string code = PangduStreamHostBridge.CurrentDeviceCode;
                    string pw = Prefs.AccessPassword ?? "";
                    System.Threading.Tasks.Task.Run(() => PangduStreamHostBridge.EnsureRunning(code, pw, node, restartIfChanged: true));
                }
                NotifyExternalChange();
                WriteJsonLine(stream, new { ok = true, message = note, relayPool = Prefs.RelayPool.ToDto() });
                return;
            }
            if (action == "kill_all")
            {
                int n = liveAgents.KillAll();
                WriteJsonLine(stream, new { ok = true, killed = n });
                return;
            }
            if (action == "kill")
            {
                string id = req.Text("id");
                bool ok = liveAgents.Kill(id);
                WriteJsonLine(stream, new { ok = ok, id = id });
                return;
            }
            if (action == "input")
            {
                string id = req.Text("id");
                string text = req.Text("text");
                var s = liveAgents.Find(id);
                bool ok = s != null && s.WriteInput(text);
                WriteJsonLine(stream, new { ok = ok, id = id });
                return;
            }
            if (action == "start")
            {
                if (!AiTerminalEnabled)
                {
                    WriteJsonLine(stream, new { ok = false, code = "ai_disabled", message = "电脑端已暂停 AI 远程权限" });
                    return;
                }
                string agent = req.Text("agent");
                string cwd = req.Text("cwd");
                string perm = req.ContainsKey("permission") ? req.Text("permission") : Prefs.AgentPermissionMode;
                string prompt = req.Text("prompt");
                int cols = req.ContainsKey("cols") ? req.Number("cols") : 104;
                int rows = req.ContainsKey("rows") ? req.Number("rows") : 32;
                bool keepStream = req.ContainsKey("stream") && req["stream"] is bool && (bool)req["stream"];
                var sess = liveAgents.StartInteractive(agent, cwd, perm, "phone", prompt, cols, rows);
                var e = BeginEntry(phoneId, "shell", sess.AgentId, sess.Permission, sess.Cwd, "开启实时 Agent 终端：" + sess.AgentName);
                UpdateEntry(e, "done", 0, 1, "会话 " + sess.Id);
                if (!keepStream)
                {
                    WriteJsonLine(stream, new { ok = true, session = sess.ToSummaryObject() });
                    return;
                }
                PumpLiveSession(stream, sess);
                return;
            }
            if (action == "attach")
            {
                string id = req.Text("id");
                var sess = liveAgents.Find(id);
                if (sess == null)
                {
                    WriteJsonLine(stream, new { ok = false, code = "not_found", message = "未找到该 Agent 终端会话" });
                    return;
                }
                PumpLiveSession(stream, sess);
                return;
            }
            WriteJsonLine(stream, new { ok = false, message = "未知动作：" + action });
        }

        private static void PumpLiveSession(TunnelStream stream, LiveAgentSession sess)
        {
            object writeLock = new object();
            Action<object> emit = delegate(object payload) {
                lock (writeLock)
                {
                    try { WriteJsonLine(stream, payload); } catch { }
                }
            };
            string snap;
            using (sess.Subscribe(
                chunk => emit(new { type = "chunk", text = chunk }),
                (st, code) => emit(new { type = "exit", state = st, exitCode = code }),
                out snap))
            {
                emit(new { type = "snapshot", ok = true, session = sess.ToSummaryObject(), output = snap });
                // Read interactive input / resize / kill frames from client until stream closes
                while (true)
                {
                    string cmdLine = ReadJsonLine(stream, 32768);
                    if (cmdLine.Length == 0) break;
                    try
                    {
                        var msg = Frames.Parse(cmdLine);
                        string kind = msg.Text("type");
                        if (kind == "input") sess.WriteInput(msg.Text("text"));
                        else if (kind == "resize") sess.Resize(msg.Number("cols"), msg.Number("rows"));
                        else if (kind == "kill") sess.Kill();
                    }
                    catch { }
                }
            }
        }

        public void Dispose()
        {
            liveAgents.Dispose();
            KillAllActiveJobs();
        }
    }
}
