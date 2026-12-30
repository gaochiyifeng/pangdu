using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Security.Cryptography;
using System.Text;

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
        private static Process hostProcess;
        private static StreamWriter logWriter;
        private static string lastLaunchKey = "";
        private static string currentDeviceCode = "";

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
                        try { if (!p.HasExited) p.Kill(); }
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
