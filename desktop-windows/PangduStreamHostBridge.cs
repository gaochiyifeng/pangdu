using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text;
using System.Threading;

namespace Pangdu.Link
{
    /// <summary>
    /// Single-entry headless bridge for Pangdu's clean-room native 60FPS engine (`pangdu-stream-host.exe` +
    /// `pangdu-stream-cap.exe`). Zero second window, zero duplicate tray icon, unified access password.
    /// Automatically maps legacy `:32116`/`:21116` and `:32117`/`:21117` node endpoints to PangduStream
    /// `:21126` (signaling+STUN) and `:21127` (blind E2EE relay).
    /// </summary>
    internal static class PangduStreamHostBridge
    {
        internal const int DefaultStreamPort = 21128;
        internal const int DefaultSignalPort = 21126;
        internal const int DefaultRelayPort = 21127;

        private static readonly object gate = new object();
        private static readonly HashSet<int> viewerPids = new HashSet<int>();
        private static Process hostProcess;
        private static StreamWriter logWriter;
        private static string lastLaunchKey = "";
        private static string currentDeviceCode = "";

        [DllImport("kernel32.dll", SetLastError = true)]
        private static extern IntPtr OpenProcess(uint dwDesiredAccess, bool bInheritHandle, int dwProcessId);
        [DllImport("kernel32.dll")]
        private static extern bool CloseHandle(IntPtr hObject);
        [DllImport("ntdll.dll")]
        private static extern int NtQueryInformationProcess(IntPtr processHandle, int processInformationClass, IntPtr processInformation, uint processInformationLength, out uint returnLength);

        private static string TryReadProcessCommandLine(int pid)
        {
            const uint PROCESS_QUERY_LIMITED_INFORMATION = 0x1000;
            const int ProcessCommandLineInformation = 60;
            IntPtr hProc = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, false, pid);
            if (hProc == IntPtr.Zero) return "";
            try
            {
                uint needed = 0;
                uint bufLen = 1024;
                IntPtr buf = Marshal.AllocHGlobal((int)bufLen);
                try
                {
                    int st = NtQueryInformationProcess(hProc, ProcessCommandLineInformation, buf, bufLen, out needed);
                    if (st != 0 && needed > bufLen && needed <= 32768)
                    {
                        Marshal.FreeHGlobal(buf);
                        bufLen = needed + 64;
                        buf = Marshal.AllocHGlobal((int)bufLen);
                        st = NtQueryInformationProcess(hProc, ProcessCommandLineInformation, buf, bufLen, out needed);
                    }
                    if (st != 0) return "";
                    ushort byteLen = (ushort)Marshal.ReadInt16(buf, 0);
                    IntPtr strPtr = Marshal.ReadIntPtr(buf, IntPtr.Size);
                    if (byteLen == 0 || strPtr == IntPtr.Zero) return "";
                    return Marshal.PtrToStringUni(strPtr, byteLen / 2) ?? "";
                }
                finally { Marshal.FreeHGlobal(buf); }
            }
            catch { return ""; }
            finally { CloseHandle(hProc); }
        }

        private static bool IsViewerProcess(int pid)
        {
            if (viewerPids.Contains(pid)) return true;
            string cmd = TryReadProcessCommandLine(pid);
            if (cmd.Length == 0) return false;
            return cmd.IndexOf(" -view", StringComparison.OrdinalIgnoreCase) >= 0 ||
                   cmd.IndexOf("--view-pipe", StringComparison.OrdinalIgnoreCase) >= 0 ||
                   cmd.IndexOf("--view-self-test", StringComparison.OrdinalIgnoreCase) >= 0;
        }

        internal static string CurrentDeviceCode
        {
            get { lock (gate) { return currentDeviceCode; } }
        }

        internal static string LogFilePath
        {
            get
            {
                string dir = Path.Combine(
                    Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
                    "Pangdu", "link");
                return Path.Combine(dir, "stream-host.log");
            }
        }

        internal static string FindHostExe()
        {
            string baseDir = AppDomain.CurrentDomain.BaseDirectory;
            var candidates = new List<string> {
                Path.Combine(baseDir, ".runtime", "stream", "pangdu-stream-host.exe"),
                Path.Combine(baseDir, "stream", "pangdu-stream-host.exe"),
                Path.Combine(baseDir, "pangdu-stream-host.exe"),
                Path.GetFullPath(Path.Combine(baseDir, @"..\..\..\pangdu-stream\net-engine\bin\pangdu-stream-host.exe"))
            };
            foreach (string c in candidates)
            {
                try { if (File.Exists(c)) return c; } catch { }
            }
            return "";
        }

        internal static string FindCaptureExe()
        {
            string baseDir = AppDomain.CurrentDomain.BaseDirectory;
            var candidates = new List<string> {
                Path.Combine(baseDir, ".runtime", "stream", "pangdu-stream-cap.exe"),
                Path.Combine(baseDir, "stream", "pangdu-stream-cap.exe"),
                Path.Combine(baseDir, "pangdu-stream-cap.exe"),
                Path.GetFullPath(Path.Combine(baseDir, @"..\..\..\pangdu-stream\win-capture\bin\pangdu-stream-cap.exe"))
            };
            foreach (string c in candidates)
            {
                try { if (File.Exists(c)) return c; } catch { }
            }
            return "";
        }

        internal static bool IsInstalled { get { return FindHostExe().Length > 0 && FindCaptureExe().Length > 0; } }

        internal static bool IsRunning()
        {
            lock (gate)
            {
                try { return hostProcess != null && !hostProcess.HasExited; }
                catch { return false; }
            }
        }

        internal static string MapStreamEndpoint(string raw, string legacyPort, int streamPort)
        {
            string s = (raw ?? "").Trim();
            if (s.Length == 0) return "";
            int colon = s.LastIndexOf(':');
            if (colon <= 0) return s + ":" + streamPort;
            string host = s.Substring(0, colon).Trim();
            string port = s.Substring(colon + 1).Trim();
            if (host.Length == 0) return "";
            if (port == legacyPort || port == "21116" || port == "21117" || port == "32116" || port == "32117" || port.Length == 0)
                return host + ":" + streamPort;
            return s;
        }

        private const string RevokedLegacyPasswordSha256 = "D3EE7763249AF95D30A30EEF3966AF75785356ABA684CD1D9F10E90BC80F61E2";

        private static bool IsRevokedLegacyPassword(string pw)
        {
            using (var sha = SHA256.Create())
            {
                byte[] b = sha.ComputeHash(Encoding.UTF8.GetBytes((pw ?? "").Trim().ToLowerInvariant()));
                return String.Equals(BitConverter.ToString(b).Replace("-", ""), RevokedLegacyPasswordSha256, StringComparison.OrdinalIgnoreCase);
            }
        }

        private static string HashLaunchKey(string deviceCode, string password, string server, string extraServers, string relay, int port)
        {
            using (var sha = SHA256.Create())
            {
                byte[] b = sha.ComputeHash(Encoding.UTF8.GetBytes(
                    (deviceCode ?? "") + "|" + (password ?? "") + "|" + (server ?? "") + "|" + (extraServers ?? "") + "|" + (relay ?? "") + "|" + port));
                return BitConverter.ToString(b).Replace("-", "");
            }
        }

        private static void KillOrphansLocked()
        {
            foreach (string procName in new[] { "pangdu-stream-host", "pangdu-stream-cap" })
            {
                try
                {
                    foreach (var p in Process.GetProcessesByName(procName))
                    {
                        try
                        {
                            if (p.HasExited) continue;
                            // Never kill active PC-to-PC remote viewer windows when restarting the local host daemon.
                            if (IsViewerProcess(p.Id)) continue;
                            p.Kill();
                        }
                        catch { }
                        finally { p.Dispose(); }
                    }
                }
                catch { }
            }
        }

        private static void CloseLogLocked()
        {
            try { if (logWriter != null) { logWriter.Flush(); logWriter.Dispose(); } } catch { }
            logWriter = null;
        }

        internal static bool EnsureRunning(
            string deviceCode,
            string password,
            RelayServerNode primaryNode,
            bool restartIfChanged = false,
            int listenPort = DefaultStreamPort)
        {
            string hostExe = FindHostExe();
            string capExe = FindCaptureExe();
            if (hostExe.Length == 0 || capExe.Length == 0) return false;
            string pw = (password ?? "").Trim();
            if (pw.Length < 4 || IsRevokedLegacyPassword(pw)) return false;
            string code = String.IsNullOrWhiteSpace(deviceCode) ? "000000000" : deviceCode.Trim();
            string serverAddr = primaryNode != null ? MapStreamEndpoint(primaryNode.IdServer, "32116", DefaultSignalPort) : "";
            string relayAddr = primaryNode != null ? MapStreamEndpoint(primaryNode.RelayServer, "32117", DefaultRelayPort) : "";
            var extraList = new List<string>();
            var seenSig = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
            if (serverAddr.Length > 0) seenSig.Add(serverAddr);
            try
            {
                var pool = TunnelPreferences.Load().RelayPool;
                if (pool != null && pool.Nodes != null)
                {
                    foreach (var n in pool.Nodes)
                    {
                        if (n == null || !n.Enabled) continue;
                        string rawEp = !String.IsNullOrWhiteSpace(n.IdServer) ? n.IdServer : n.RelayServer;
                        string mapped = MapStreamEndpoint(rawEp, "32116", DefaultSignalPort);
                        if (mapped.Length > 0 && seenSig.Add(mapped))
                        {
                            if (serverAddr.Length == 0) serverAddr = mapped;
                            else extraList.Add(mapped);
                        }
                    }
                }
            }
            catch { }
            string extraServersCsv = String.Join(",", extraList.ToArray());
            string authFile = PortalRelayTicketManager.TicketFilePath;
            string launchKey = HashLaunchKey(code, pw, serverAddr, extraServersCsv, relayAddr, listenPort);

            lock (gate)
            {
                currentDeviceCode = code;
                bool alive = false;
                try { alive = hostProcess != null && !hostProcess.HasExited; } catch { alive = false; }
                if (alive && (!restartIfChanged || lastLaunchKey == launchKey))
                    return true;

                StopLocked();
                KillOrphansLocked();

                var args = new List<string> {
                    "-listen", ":" + listenPort,
                    "-device-code", code,
                    "-password-stdin",
                    "-host-name", Environment.MachineName,
                    "-cap-exe", capExe
                };
                if (serverAddr.Length > 0)
                {
                    args.Add("-server");
                    args.Add(serverAddr);
                }
                if (extraServersCsv.Length > 0)
                {
                    args.Add("-extra-servers");
                    args.Add(extraServersCsv);
                }
                if (relayAddr.Length > 0)
                {
                    args.Add("-relay");
                    args.Add(relayAddr);
                }
                if (!String.IsNullOrWhiteSpace(authFile))
                {
                    args.Add("-auth-token-file");
                    args.Add(authFile);
                }

                try
                {
                    string logPath = LogFilePath;
                    Directory.CreateDirectory(Path.GetDirectoryName(logPath));
                    logWriter = new StreamWriter(new FileStream(logPath, FileMode.Create, FileAccess.Write, FileShare.ReadWrite), Encoding.UTF8) {
                        AutoFlush = true
                    };
                }
                catch { logWriter = null; }

                var psi = new ProcessStartInfo {
                    FileName = hostExe,
                    Arguments = QuoteArgs(args),
                    WorkingDirectory = Path.GetDirectoryName(hostExe),
                    UseShellExecute = false,
                    CreateNoWindow = true,
                    WindowStyle = ProcessWindowStyle.Hidden,
                    RedirectStandardInput = true,
                    RedirectStandardError = true,
                    RedirectStandardOutput = true,
                    StandardOutputEncoding = Encoding.UTF8,
                    StandardErrorEncoding = Encoding.UTF8
                };
                try
                {
                    var proc = new Process { StartInfo = psi, EnableRaisingEvents = false };
                    proc.OutputDataReceived += (s, e) => WriteLogLine(e.Data);
                    proc.ErrorDataReceived += (s, e) => WriteLogLine(e.Data);
                    if (!proc.Start())
                    {
                        proc.Dispose();
                        return false;
                    }
                    try
                    {
                        byte[] pwBytes = new UTF8Encoding(false).GetBytes(pw + "\n");
                        proc.StandardInput.BaseStream.Write(pwBytes, 0, pwBytes.Length);
                        proc.StandardInput.BaseStream.Flush();
                        Array.Clear(pwBytes, 0, pwBytes.Length);
                        proc.StandardInput.Close();
                    }
                    catch
                    {
                        try { if (!proc.HasExited) proc.Kill(); } catch { }
                        proc.Dispose();
                        return false;
                    }
                    proc.BeginOutputReadLine();
                    proc.BeginErrorReadLine();
                    hostProcess = proc;
                    lastLaunchKey = launchKey;
                    return true;
                }
                catch (Exception ex)
                {
                    WriteLogLine("[bridge] start failed: " + ex.Message);
                    return false;
                }
            }
        }

        private static void WriteLogLine(string line)
        {
            if (line == null) return;
            lock (gate)
            {
                try { if (logWriter != null) logWriter.WriteLine(line); } catch { }
            }
        }

        private static void StopLocked()
        {
            try
            {
                if (hostProcess != null && !hostProcess.HasExited) hostProcess.Kill();
            }
            catch { }
            try { if (hostProcess != null) hostProcess.Dispose(); } catch { }
            hostProcess = null;
            CloseLogLocked();
        }

        internal static void Stop()
        {
            lock (gate)
            {
                StopLocked();
                KillOrphansLocked();
                lastLaunchKey = "";
            }
        }

        internal sealed class ViewerLaunchResult
        {
            internal bool Ok;
            internal string HostName = "";
            internal string Route = "";
            internal string Endpoint = "";
            internal string Error = "";
        }

        internal static string NormalizeDirectStreamEndpoint(string raw)
        {
            string s = (raw ?? "").Trim();
            if (s.Length == 0) return "";
            // Handle bracketed IPv6 [addr] or [addr]:port
            if (s.StartsWith("[", StringComparison.Ordinal))
            {
                int close = s.IndexOf(']');
                if (close > 0)
                {
                    string hostPart = s.Substring(0, close + 1);
                    string rest = s.Substring(close + 1).Trim();
                    if (rest.StartsWith(":", StringComparison.Ordinal) && rest.Length > 1)
                    {
                        string portStr = rest.Substring(1).Trim();
                        if (portStr == "21120" || portStr == "21118" || portStr == "0")
                            return hostPart + ":" + DefaultStreamPort;
                        return hostPart + ":" + portStr;
                    }
                    return hostPart + ":" + DefaultStreamPort;
                }
            }
            // Bare IPv6 without brackets (more than one colon)
            int firstColon = s.IndexOf(':');
            int lastColon = s.LastIndexOf(':');
            if (firstColon >= 0 && firstColon != lastColon)
                return "[" + s + "]:" + DefaultStreamPort;

            if (lastColon > 0)
            {
                string host = s.Substring(0, lastColon).Trim();
                string port = s.Substring(lastColon + 1).Trim();
                if (host.Length == 0) return "";
                if (port.Length == 0 || port == "21120" || port == "21118" || port == "0")
                    return host + ":" + DefaultStreamPort;
                return host + ":" + port;
            }
            return s + ":" + DefaultStreamPort;
        }

        internal static bool LooksLikeDirectAddress(string raw)
        {
            string s = (raw ?? "").Trim();
            if (s.Length == 0) return false;
            return s.IndexOf('.') >= 0 || s.IndexOf(':') >= 0 || s.Any(char.IsLetter);
        }

        internal static List<string> BuildViewerArgs(
            string target,
            string lanHintHost,
            RelayServerNode primaryNode,
            RelayNodePool pool,
            string capExe,
            string authFile,
            string displayTitle = "",
            string preset = "")
        {
            var args = new List<string> {
                "-view",
                "-password-stdin",
                "-viewer-exe", capExe
            };

            string cleanTarget = (target ?? "").Trim();
            string digits = new string(cleanTarget.Where(char.IsDigit).ToArray());
            bool isDirect = LooksLikeDirectAddress(cleanTarget);

            if (isDirect)
            {
                string directEp = NormalizeDirectStreamEndpoint(cleanTarget);
                if (directEp.Length > 0)
                {
                    args.Add("-direct");
                    args.Add(directEp);
                }
            }
            else
            {
                if (!String.IsNullOrWhiteSpace(lanHintHost))
                {
                    string hintEp = NormalizeDirectStreamEndpoint(lanHintHost);
                    if (hintEp.Length > 0)
                    {
                        args.Add("-direct");
                        args.Add(hintEp);
                    }
                }
                if (digits.Length > 0)
                {
                    args.Add("-device-code");
                    args.Add(digits);
                }
            }

            if (!isDirect)
            {
                string serverAddr = primaryNode != null ? MapStreamEndpoint(primaryNode.IdServer, "32116", DefaultSignalPort) : "";
                string relayAddr = primaryNode != null ? MapStreamEndpoint(primaryNode.RelayServer, "32117", DefaultRelayPort) : "";
                var extraList = new List<string>();
                var seenSig = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
                if (serverAddr.Length > 0) seenSig.Add(serverAddr);
                if (pool != null && pool.Nodes != null)
                {
                    foreach (var n in pool.Nodes)
                    {
                        if (n == null || !n.Enabled) continue;
                        string rawEp = !String.IsNullOrWhiteSpace(n.IdServer) ? n.IdServer : n.RelayServer;
                        string mapped = MapStreamEndpoint(rawEp, "32116", DefaultSignalPort);
                        if (mapped.Length > 0 && seenSig.Add(mapped))
                        {
                            if (serverAddr.Length == 0) serverAddr = mapped;
                            else extraList.Add(mapped);
                        }
                    }
                }
                if (serverAddr.Length > 0)
                {
                    args.Add("-server");
                    args.Add(serverAddr);
                }
                if (extraList.Count > 0)
                {
                    args.Add("-extra-servers");
                    args.Add(String.Join(",", extraList.ToArray()));
                }
                if (relayAddr.Length > 0)
                {
                    args.Add("-relay");
                    args.Add(relayAddr);
                }
                if (!String.IsNullOrWhiteSpace(authFile))
                {
                    args.Add("-auth-token-file");
                    args.Add(authFile);
                }
            }

            if (!String.IsNullOrWhiteSpace(displayTitle))
            {
                args.Add("-title");
                args.Add(displayTitle.Trim());
            }
            if (!String.IsNullOrWhiteSpace(preset))
            {
                args.Add("-preset");
                args.Add(preset.Trim());
            }
            return args;
        }

        internal static string FormatViewerError(string raw)
        {
            string s = (raw ?? "").Trim();
            if (s.Length == 0) return "无法连接对方电脑，请检查设备码、密码与网络状态。";
            string low = s.ToLowerInvariant();
            if (low.Contains("authentication rejected") || low.Contains("wrong_password") || low.Contains("invalid_password") || low.Contains("bad_auth"))
                return "对方连接密码不正确，请核对后重试。";
            if (low.Contains("host_offline") || low.Contains("not_found") || low.Contains("offline"))
                return "对方电脑当前不在线或未开启远程桌面（请确认对方胖嘟已启动并上线）。";
            if (low.Contains("auth_required") || low.Contains("invalid_token") || low.Contains("expired"))
                return "请先在「账号」页登录胖嘟账号以启用官方跨网中转，或在「设置」页配置自建中继。";
            if (low.Contains("either directaddr or serveraddr"))
                return "尚未配置跨网中转服务器：请先登录胖嘟账号启用官方中转，或直接输入局域网 IP 连接。";
            if (low.Contains("connection refused") || low.Contains("actively refused"))
                return "对方电脑拒绝了连接，请确认对方胖嘟已开启远程桌面且放行 21128 端口。";
            if (low.Contains("i/o timeout") || low.Contains("deadline exceeded") || low.Contains("timed out"))
                return "连接超时，请检查对方是否在线或双方网络/防火墙状态。";
            return s;
        }

        internal static string RouteDisplayNameZh(string route)
        {
            switch ((route ?? "").Trim().ToLowerInvariant())
            {
                case "lan":
                case "loopback": return "局域网直连";
                case "mesh": return "Mesh 直连";
                case "p2p_v6": return "IPv6 直连";
                case "p2p_udp": return "P2P 直连";
                case "relay_udp": return "UDP 加速中继";
                case "relay": return "加密中继";
                default: return String.IsNullOrWhiteSpace(route) ? "已连接" : route;
            }
        }

        /// <summary>
        /// Launches Pangdu's native Windows 60FPS graphical remote desktop viewer (`pangdu-stream-host.exe -view`
        /// + `pangdu-stream-cap.exe --view-pipe`), passing the access password exclusively via stdin (`-password-stdin`).
        /// Blocks cleanly until connected or error (call from a background Task).
        /// </summary>
        internal static ViewerLaunchResult LaunchPcViewer(
            string target,
            string password,
            string lanHintHost,
            RelayServerNode primaryNode,
            RelayNodePool pool,
            string displayTitle = "")
        {
            var res = new ViewerLaunchResult();
            string hostExe = FindHostExe();
            string capExe = FindCaptureExe();
            if (hostExe.Length == 0 || capExe.Length == 0)
            {
                res.Error = "未找到内置 60FPS 远程引擎组件（pangdu-stream-host.exe / pangdu-stream-cap.exe），请检查程序目录。";
                return res;
            }
            string pw = (password ?? "").Trim();
            if (pw.Length < 4)
            {
                res.Error = "请输入对方电脑的 4 位以上连接密码。";
                return res;
            }
            string cleanTarget = (target ?? "").Trim();
            if (cleanTarget.Length == 0)
            {
                res.Error = "请输入对方 9 位设备码或局域网 IP。";
                return res;
            }

            if (pool == null)
            {
                try { pool = TunnelPreferences.Load().RelayPool; } catch { }
            }
            string authFile = PortalRelayTicketManager.TicketFilePath;
            var args = BuildViewerArgs(cleanTarget, lanHintHost, primaryNode, pool, capExe, authFile, displayTitle);

            var psi = new ProcessStartInfo {
                FileName = hostExe,
                Arguments = QuoteArgs(args),
                WorkingDirectory = Path.GetDirectoryName(hostExe),
                UseShellExecute = false,
                CreateNoWindow = true,
                WindowStyle = ProcessWindowStyle.Hidden,
                RedirectStandardInput = true,
                RedirectStandardError = true,
                RedirectStandardOutput = true,
                StandardOutputEncoding = Encoding.UTF8,
                StandardErrorEncoding = Encoding.UTF8
            };

            var doneEvent = new ManualResetEventSlim(false);
            string errLine = "";
            string lastStderr = "";
            Process proc = null;
            try
            {
                proc = new Process { StartInfo = psi, EnableRaisingEvents = true };
                proc.ErrorDataReceived += (s, e) => {
                    if (e.Data == null) return;
                    string line = e.Data.Trim();
                    if (line.Length == 0) return;
                    lastStderr = line;
                    if (line.StartsWith("PANGDU_VIEWER_CONNECTED:", StringComparison.Ordinal))
                    {
                        string body = line.Substring("PANGDU_VIEWER_CONNECTED:".Length).Trim();
                        try
                        {
                            var jss = new System.Web.Script.Serialization.JavaScriptSerializer();
                            var dict = jss.Deserialize<Dictionary<string, object>>(body);
                            if (dict != null)
                            {
                                object v;
                                if (dict.TryGetValue("host", out v) && v != null) res.HostName = v.ToString();
                                if (dict.TryGetValue("route", out v) && v != null) res.Route = v.ToString();
                                if (dict.TryGetValue("endpoint", out v) && v != null) res.Endpoint = v.ToString();
                            }
                        }
                        catch { }
                        res.Ok = true;
                        doneEvent.Set();
                    }
                    else if (line.StartsWith("PANGDU_VIEWER_ERROR:", StringComparison.Ordinal))
                    {
                        errLine = line.Substring("PANGDU_VIEWER_ERROR:".Length).Trim();
                        doneEvent.Set();
                    }
                };
                proc.OutputDataReceived += (s, e) => { };
                proc.Exited += (s, e) => {
                    try
                    {
                        lock (gate) viewerPids.Remove(proc.Id);
                    }
                    catch { }
                    doneEvent.Set();
                };

                if (!proc.Start())
                {
                    proc.Dispose();
                    res.Error = "启动远程桌面播放器进程失败。";
                    return res;
                }
                lock (gate) viewerPids.Add(proc.Id);

                try
                {
                    byte[] pwBytes = new UTF8Encoding(false).GetBytes(pw + "\n");
                    proc.StandardInput.BaseStream.Write(pwBytes, 0, pwBytes.Length);
                    proc.StandardInput.BaseStream.Flush();
                    Array.Clear(pwBytes, 0, pwBytes.Length);
                    proc.StandardInput.Close();
                }
                catch
                {
                    try { if (!proc.HasExited) proc.Kill(); } catch { }
                    lock (gate) { try { viewerPids.Remove(proc.Id); } catch { } }
                    proc.Dispose();
                    res.Error = "向播放器进程安全传递密码失败。";
                    return res;
                }

                proc.BeginOutputReadLine();
                proc.BeginErrorReadLine();

                doneEvent.Wait(15000);
                if (res.Ok)
                {
                    if (String.IsNullOrEmpty(res.HostName)) res.HostName = displayTitle.Length > 0 ? displayTitle : cleanTarget;
                    return res;
                }

                if (!proc.HasExited)
                {
                    try { proc.Kill(); } catch { }
                }
                lock (gate) { try { viewerPids.Remove(proc.Id); } catch { } }
                string rawErr = errLine.Length > 0 ? errLine : lastStderr;
                res.Error = FormatViewerError(rawErr);
                try { proc.Dispose(); } catch { }
                return res;
            }
            catch (Exception ex)
            {
                if (proc != null)
                {
                    try { if (!proc.HasExited) proc.Kill(); } catch { }
                    try { proc.Dispose(); } catch { }
                }
                res.Error = "打开远程桌面窗口失败：" + ex.Message;
                return res;
            }
            finally
            {
                doneEvent.Dispose();
            }
        }

        private static string QuoteArgs(List<string> args)
        {
            var parts = new string[args.Count];
            for (int i = 0; i < args.Count; i++)
            {
                string a = args[i] ?? "";
                parts[i] = (a.IndexOfAny(new[] { ' ', '\t', '"' }) >= 0)
                    ? "\"" + a.Replace("\"", "\\\"") + "\""
                    : a;
            }
            return String.Join(" ", parts);
        }
    }
}
