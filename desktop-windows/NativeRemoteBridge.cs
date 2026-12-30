using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text;
using System.Text.RegularExpressions;

namespace Pangdu.Link
{
    /// <summary>
    /// Internal headless bridge between the single desktop app (`pangdu-link.exe`) and the hidden
    /// native PangduStream v1 60FPS + Audio P2P runtime (`.runtime\video\PangduRemote.exe`).
    /// - Users NEVER see a second app, second password, or second main window.
    /// - Automatically syncs the single unified `AccessPassword` into `%APPDATA%\胖嘟远程\config\胖嘟远程.toml`
    ///   and ensures full-permission unattended options in `胖嘟远程2.toml`.
    /// - Runs headless `--server` silently in background and applies cold-launch relay node selection
    ///   (`%LOCALAPPDATA%\PangduNetworks\next.json`) — NEVER switches relay servers mid-connection.
    /// </summary>
    internal static class NativeRemoteBridge
    {
        private static readonly object idGate = new object();
        private static readonly HashSet<int> viewerPids = new HashSet<int>();
        private static readonly Dictionary<string, IntPtr> heldTrayMutexes = new Dictionary<string, IntPtr>(StringComparer.OrdinalIgnoreCase);
        private static string cachedNativeId = "";
        private static DateTime cachedAt = DateTime.MinValue;
        private static bool startedDaemonByUs;
        private static string lastSyncedLanIp = "";

        private delegate bool EnumWindowsProc(IntPtr hWnd, IntPtr lParam);
        [DllImport("user32.dll")] private static extern bool EnumWindows(EnumWindowsProc lpEnumFunc, IntPtr lParam);
        [DllImport("user32.dll")] private static extern bool IsWindowVisible(IntPtr hWnd);
        [DllImport("user32.dll")] private static extern uint GetWindowThreadProcessId(IntPtr hWnd, out uint lpdwProcessId);
        [DllImport("user32.dll")] private static extern bool ShowWindow(IntPtr hWnd, int nCmdShow);
        [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
        private static extern IntPtr CreateMutexW(IntPtr lpMutexAttributes, bool bInitialOwner, string lpName);
        [DllImport("kernel32.dll")]
        private static extern bool CloseHandle(IntPtr hObject);
        [DllImport("kernel32.dll", SetLastError = true)]
        private static extern IntPtr OpenProcess(uint dwDesiredAccess, bool bInheritHandle, int dwProcessId);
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
                    // UNICODE_STRING: ushort Length, ushort MaximumLength, [4-byte pad on x64], IntPtr Buffer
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

        /// <summary>
        /// Pre-emptively holds PangduStream's single-instance tray mutex (`Local\&lt;appName&gt;_tray`) so any
        /// `PangduRemote.exe --tray` spawned by the hidden 60FPS engine immediately exits in &lt;1ms without
        /// ever creating a duplicate blue-ring icon in the Windows system tray! Also terminates any pre-existing `--tray` process.
        /// </summary>
        internal static void SuppressNativeTrayIcons(RelayServerNode preferredNode = null)
        {
            var names = new HashSet<string>(StringComparer.OrdinalIgnoreCase) {
                "Local\\胖嘟远程_tray",
                "Local\\PangduStream_tray"
            };
            string appName = ResolveAppName(preferredNode);
            if (!String.IsNullOrEmpty(appName)) names.Add("Local\\" + appName + "_tray");
            // Guard built-in regional profile tray mutexes so zero blue-ring tray icon can ever appear!
            foreach (string idSrv in new[] { RelayNodePool.DefaultSgIdServer, RelayNodePool.DefaultMyIdServer, RelayNodePool.DefaultUsIdServer })
            {
                if (String.IsNullOrWhiteSpace(idSrv) || String.IsNullOrWhiteSpace(RelayNodePool.DefaultPublicKey)) continue;
                string h = ComputeSha256Hex(idSrv + "\n" + RelayNodePool.DefaultPublicKey).Substring(0, 24);
                names.Add("Local\\胖嘟远程-" + h + "_tray");
            }

            lock (idGate)
            {
                foreach (string mutexName in names)
                {
                    if (heldTrayMutexes.ContainsKey(mutexName)) continue;
                    try
                    {
                        IntPtr h = CreateMutexW(IntPtr.Zero, false, mutexName);
                        if (h != IntPtr.Zero) heldTrayMutexes[mutexName] = h;
                    }
                    catch { }
                }
            }

            // Clean up any pre-existing stray `--tray` process (never kills `--server` or `--connect`)
            try
            {
                foreach (var p in Process.GetProcessesByName("PangduRemote"))
                {
                    try
                    {
                        string cmd = TryReadProcessCommandLine(p.Id);
                        if (cmd.IndexOf("--tray", StringComparison.OrdinalIgnoreCase) >= 0)
                            p.Kill();
                    }
                    catch { }
                    finally { p.Dispose(); }
                }
            }
            catch { }
        }

        internal static void ReleaseTraySuppressionMutexes()
        {
            lock (idGate)
            {
                foreach (var kv in heldTrayMutexes)
                {
                    try { if (kv.Value != IntPtr.Zero) CloseHandle(kv.Value); } catch { }
                }
                heldTrayMutexes.Clear();
            }
        }

        /// <summary>
        /// Silently hides PangduStream's redundant `--cm` incoming-connection popup window (the blue-ring window)
        /// WITHOUT killing the process, AND ensures zero `--tray` blue-ring tray icon ever appears!
        /// Never hides user-launched `--connect` viewer windows.
        /// </summary>
        internal static bool HideRedundantCmWindows(RelayServerNode preferredNode = null)
        {
            bool cmDetected = false;
            try
            {
                SuppressNativeTrayIcons(preferredNode);
                var procs = Process.GetProcessesByName("PangduRemote");
                if (procs.Length == 0) return false;
                var candidatePids = new HashSet<int>();
                lock (idGate)
                {
                    foreach (var p in procs)
                    {
                        try
                        {
                            if (viewerPids.Contains(p.Id)) continue;
                            string cmd = TryReadProcessCommandLine(p.Id);
                            if (cmd.IndexOf("--connect", StringComparison.OrdinalIgnoreCase) >= 0) continue;
                            candidatePids.Add(p.Id);
                        }
                        catch { }
                        finally { p.Dispose(); }
                    }
                }
                if (candidatePids.Count == 0) return false;
                EnumWindows((hWnd, lParam) => {
                    uint pid;
                    GetWindowThreadProcessId(hWnd, out pid);
                    if (candidatePids.Contains((int)pid))
                    {
                        cmDetected = true;
                        if (IsWindowVisible(hWnd))
                            ShowWindow(hWnd, 0); // SW_HIDE: keeps IPC alive, zero second window or taskbar icon!
                    }
                    return true;
                }, IntPtr.Zero);
            }
            catch { }
            return cmDetected;
        }

        internal static string FindExecutable()
        {
            string baseDir = AppDomain.CurrentDomain.BaseDirectory;
            var candidates = new List<string> {
                Path.Combine(baseDir, ".runtime", "video", "PangduRemote.exe"),
                Path.Combine(baseDir, "runtime", "video", "PangduRemote.exe"),
                Path.Combine(baseDir, "native-remote", "PangduRemote.exe"),
                Path.Combine(baseDir, "Remote", "PangduRemote.exe"),
                Path.Combine(baseDir, "PangduRemote.exe")
            };
#if !PANGDU_OPENSOURCE
            candidates.Add(@".\.runtime\video\PangduRemote.exe");
            candidates.Add(@".\native-remote\PangduRemote.exe");
            candidates.Add(Path.GetFullPath(Path.Combine(baseDir, @"..\..\..\交付\胖嘟-v0.014-双机首测-rc6\Remote\PangduRemote.exe")));
#endif
            foreach (var c in candidates)
            {
                try { if (File.Exists(c)) return c; } catch { }
            }
            return "";
        }

        internal static bool IsInstalled { get { return FindExecutable().Length > 0; } }

        internal static bool IsHostRunning()
        {
            try { return Process.GetProcessesByName("PangduRemote").Length > 0; }
            catch { return false; }
        }

        internal static string GetNativeId(bool forceRefresh = false)
        {
            lock (idGate)
            {
                if (!forceRefresh && cachedNativeId.Length >= 6 && (DateTime.UtcNow - cachedAt).TotalSeconds < 45)
                    return cachedNativeId;
            }
            string exe = FindExecutable();
            if (exe.Length == 0) return "";
            try
            {
                var psi = new ProcessStartInfo {
                    FileName = exe,
                    Arguments = "--get-id",
                    WorkingDirectory = Path.GetDirectoryName(exe),
                    UseShellExecute = false,
                    CreateNoWindow = true,
                    RedirectStandardOutput = true,
                    RedirectStandardError = true
                };
                using (var proc = Process.Start(psi))
                {
                    if (proc == null) return "";
                    string raw = proc.StandardOutput.ReadToEnd().Trim();
                    proc.WaitForExit(3500);
                    string digits = new string(raw.Where(char.IsDigit).ToArray());
                    if (digits.Length >= 6 && digits.Length <= 10)
                    {
                        lock (idGate)
                        {
                            cachedNativeId = digits;
                            cachedAt = DateTime.UtcNow;
                        }
                        return digits;
                    }
                }
            }
            catch { }
            return cachedNativeId;
        }

        internal static string FormatNineDigits(string raw)
        {
            string d = new string((raw ?? "").Where(char.IsDigit).ToArray());
            if (d.Length == 9) return d.Substring(0, 3) + " " + d.Substring(3, 3) + " " + d.Substring(6, 3);
            return d;
        }

        internal static string ResolveAppName(RelayServerNode node)
        {
            if (node == null) return "胖嘟远程";
            if (node.Id == "us2" && node.IdServer == RelayNodePool.DefaultUsIdServer &&
                node.RelayServer == RelayNodePool.DefaultUsRelay && node.PublicKey == RelayNodePool.DefaultPublicKey)
                return "胖嘟远程";
            string id = (node.IdServer ?? "").Trim();
            string key = (node.PublicKey ?? "").Trim();
            if (id.Length == 0 || key.Length != 44) return "胖嘟远程";
            string hash = ComputeSha256Hex(id + "\n" + key);
            return "胖嘟远程-" + hash.Substring(0, 24);
        }

        private static string NativeConfigDir(string appName)
        {
            return Path.Combine(
                Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData),
                appName, "config");
        }

        private static string EscapeTomlBasicString(string s)
        {
            var sb = new StringBuilder(s.Length + 8);
            foreach (char ch in s)
            {
                if (ch == '\\') sb.Append("\\\\");
                else if (ch == '"') sb.Append("\\\"");
                else if (ch == '\r' || ch == '\n' || ch == '\t') continue;
                else sb.Append(ch);
            }
            return sb.ToString();
        }

        internal static string ComputeSha256Hex(string text)
        {
            using (var sha = SHA256.Create())
            {
                byte[] b = sha.ComputeHash(Frames.Utf8.GetBytes(text ?? ""));
                return BitConverter.ToString(b).Replace("-", "").ToLowerInvariant();
            }
        }

        /// <summary>
        /// Pure file-level helper (also unit-tested in isolation) that writes the unified unattended
        /// password into `<appName>.toml` and ensures full-control options in `<appName>2.toml`.
        /// PangduStream v1 `Config::load()` + `server/connection.rs` validates plaintext permanent
        /// password cleanly via `validate_password_plain` and accepts both password & click approval.
        /// </summary>
        internal static bool ApplyUnifiedPasswordToConfigDir(string configDir, string plainPassword, string appName = "胖嘟远程")
        {
            string pw = (plainPassword ?? "").Trim();
            if (pw.Length < 4 || pw.Length > 64) return false;
            if (String.IsNullOrWhiteSpace(appName)) appName = "胖嘟远程";
            Directory.CreateDirectory(configDir);

            string mainToml = Path.Combine(configDir, appName + ".toml");
            string optToml = Path.Combine(configDir, appName + "2.toml");
            string pwLine = "password = \"" + EscapeTomlBasicString(pw) + "\"";

            // 1. Update or insert `password = "..."` in the top-level section of 胖嘟远程.toml
            if (File.Exists(mainToml))
            {
                var lines = File.ReadAllLines(mainToml, Frames.Utf8).ToList();
                bool replaced = false;
                int firstSection = lines.Count;
                for (int i = 0; i < lines.Count; i++)
                {
                    string trim = lines[i].Trim();
                    if (trim.StartsWith("[")) { firstSection = i; break; }
                    if (Regex.IsMatch(trim, @"^password\s*="))
                    {
                        lines[i] = pwLine;
                        replaced = true;
                        break;
                    }
                }
                if (!replaced) lines.Insert(firstSection, pwLine);
                File.WriteAllLines(mainToml, lines, Frames.Utf8);
            }
            else
            {
                File.WriteAllText(mainToml, pwLine + "\n", Frames.Utf8);
            }

            // 2. Ensure `<appName>2.toml` [options] enables full control + LAN direct TCP (21118) + GPU hwcodec + 60FPS
            //    and replaces any Clash/TUN virtual IP (198.18.x.x) in local-ip-addr with the real physical LAN IPv4!
            var optMap = new Dictionary<string, string> {
                { "access-mode", "full" },
                { "verification-method", "use-both-passwords" },
                { "approve-mode", "both" },
                { "direct-server", "Y" },
                { "enable-hwcodec", "Y" },
                { "custom-fps", "60" },
                { "ice-servers", "stun:stun.miwifi.com:3478,stun:stun.chat.bilibili.com:3478,stun:stun.cloudflare.com:3478,stun:stun.nextcloud.com:443" }
            };
            try
            {
                var realAddrs = LanNetwork.PreferredLanAddresses();
                if (realAddrs != null && realAddrs.Count > 0 && !String.IsNullOrWhiteSpace(realAddrs[0].Value))
                    optMap["local-ip-addr"] = realAddrs[0].Value;
            }
            catch { }
            EnsureTomlOptions(optToml, optMap);

            // 3. Ensure `<appName>_local.toml` [options] explicitly turns ON UDP/TCP/IPv6 + WebRTC ICE P2P hole-punching!
            // (PangduStream v1 defaults enable-udp-punch & enable-webrtc to 'N' on self-hosted servers unless set in LocalConfig!)
            string localToml = Path.Combine(configDir, appName + "_local.toml");
            EnsureTomlOptions(localToml, new Dictionary<string, string> {
                { "enable-udp-punch", "Y" },
                { "enable-tcp-punch", "Y" },
                { "enable-ipv6-punch", "Y" },
                { "enable-webrtc", "Y" },
                { "relay-fallback-delay", "3.5" },
                { "enable-hwcodec", "Y" }
            });
            return true;
        }

        private static void EnsureTomlOptions(string tomlPath, Dictionary<string, string> desired)
        {
            var lines = File.Exists(tomlPath)
                ? File.ReadAllLines(tomlPath, Frames.Utf8).ToList()
                : new List<string>();
            int optStart = -1;
            int optEnd = lines.Count;
            for (int i = 0; i < lines.Count; i++)
            {
                string trim = lines[i].Trim();
                if (trim == "[options]") { optStart = i; continue; }
                if (optStart >= 0 && trim.StartsWith("[")) { optEnd = i; break; }
            }
            if (optStart < 0)
            {
                if (lines.Count > 0 && lines[lines.Count - 1].Trim().Length > 0) lines.Add("");
                lines.Add("[options]");
                foreach (var kv in desired)
                    lines.Add(kv.Key + " = '" + kv.Value + "'");
            }
            else
            {
                var remaining = new Dictionary<string, string>(desired);
                for (int i = optStart + 1; i < optEnd; i++)
                {
                    string trim = lines[i].Trim();
                    foreach (var kv in desired)
                    {
                        if (Regex.IsMatch(trim, @"^" + Regex.Escape(kv.Key) + @"\s*="))
                        {
                            lines[i] = kv.Key + " = '" + kv.Value + "'";
                            remaining.Remove(kv.Key);
                            break;
                        }
                    }
                }
                int insertAt = optEnd;
                foreach (var kv in remaining)
                {
                    lines.Insert(insertAt++, kv.Key + " = '" + kv.Value + "'");
                }
            }
            File.WriteAllLines(tomlPath, lines, Frames.Utf8);
        }

        /// <summary>
        /// Synchronizes the single desktop `AccessPassword` into the hidden 60FPS engine config
        /// (both the active custom-relay profile `胖嘟远程-<hash>` AND the default `胖嘟远程` profile).
        /// Only restarts the background `--server` if the password/profile actually changed and requested.
        /// </summary>
        internal static bool SyncUnifiedPassword(string plainPassword, bool restartHostIfChanged = false, RelayServerNode preferredNode = null)
        {
            string pw = (plainPassword ?? "").Trim();
            if (pw.Length < 4 || !IsInstalled) return false;
            try
            {
                // Queue node profile BEFORE reading/initializing config so active.json promotes to the exact profile!
                if (preferredNode != null && !IsHostRunning())
                {
                    string ignored;
                    QueueServerProfileForNextLaunch(preferredNode, out ignored);
                }

                string appName = ResolveAppName(preferredNode);
                string cfgDir = NativeConfigDir(appName);
                string mainToml = Path.Combine(cfgDir, appName + ".toml");
                if (!File.Exists(mainToml))
                {
                    // Let the headless binary initialize its own enc_id and key_pair for this exact profile!
                    GetNativeId(true);
                }

                string markerDir = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "PangduNetworks");
                Directory.CreateDirectory(markerDir);
                string markerPath = Path.Combine(markerDir, "pw-sync.sha256");
                string curLanIp = "";
                try
                {
                    var realAddrs = LanNetwork.PreferredLanAddresses();
                    if (realAddrs != null && realAddrs.Count > 0) curLanIp = realAddrs[0].Value ?? "";
                }
                catch { }
                string newHash = ComputeSha256Hex("v6-roam-lan-ip|" + appName + "|" + curLanIp + "|" + pw);
                string oldHash = File.Exists(markerPath) ? File.ReadAllText(markerPath, Frames.Utf8).Trim() : "";

                bool fileHasPassword = File.Exists(mainToml) && File.ReadAllText(mainToml, Frames.Utf8).Contains("password =");
                if (oldHash == newHash && fileHasPassword)
                {
                    lastSyncedLanIp = curLanIp;
                    return true;
                }

                bool wasRunning = IsHostRunning();
                if (restartHostIfChanged && wasRunning)
                    StopHostBackground();

                ApplyUnifiedPasswordToConfigDir(cfgDir, pw, appName);
                // Also keep default profile synced in case the user later falls back to default US node
                if (appName != "胖嘟远程")
                    ApplyUnifiedPasswordToConfigDir(NativeConfigDir("胖嘟远程"), pw, "胖嘟远程");
                File.WriteAllText(markerPath, newHash, Frames.Utf8);
                lastSyncedLanIp = curLanIp;

                if (restartHostIfChanged && wasRunning)
                    EnsureHostRunningBackground(preferredNode);
                return true;
            }
            catch
            {
                return false;
            }
        }

        /// <summary>
        /// Lightweight Wi-Fi roaming sync: if the PC moves to a different subnet (e.g. 30.x -> 192.168.1.100),
        /// immediately updates `local-ip-addr` in the active 60FPS profile without disrupting any active session.
        /// </summary>
        internal static void SyncLocalLanIpIfChanged(RelayServerNode preferredNode = null)
        {
            if (!IsInstalled) return;
            try
            {
                var realAddrs = LanNetwork.PreferredLanAddresses();
                string curLanIp = (realAddrs != null && realAddrs.Count > 0) ? (realAddrs[0].Value ?? "").Trim() : "";
                if (curLanIp.Length == 0 || String.Equals(curLanIp, lastSyncedLanIp, StringComparison.Ordinal))
                    return;
                string appName = ResolveAppName(preferredNode);
                var update = new Dictionary<string, string> { { "local-ip-addr", curLanIp } };
                string activeDir = NativeConfigDir(appName);
                if (Directory.Exists(activeDir))
                    EnsureTomlOptions(Path.Combine(activeDir, appName + "2.toml"), update);
                if (appName != "胖嘟远程")
                {
                    string defDir = NativeConfigDir("胖嘟远程");
                    if (Directory.Exists(defDir))
                        EnsureTomlOptions(Path.Combine(defDir, "胖嘟远程2.toml"), update);
                }
                lastSyncedLanIp = curLanIp;
            }
            catch { }
        }

        /// <summary>
        /// Writes `%LOCALAPPDATA%\PangduNetworks\next.json` so the next cold start of the hidden
        /// 60FPS runtime adopts the selected relay server. Never interrupts an active connection!
        /// </summary>
        internal static bool QueueServerProfileForNextLaunch(RelayServerNode node, out string statusMessage)
        {
            statusMessage = "";
            if (node == null) { statusMessage = "无效服务器节点"; return false; }
            try
            {
                string dir = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "PangduNetworks");
                Directory.CreateDirectory(dir);
                string nextPath = Path.Combine(dir, "next.json");
                string payload;
                if (node.Id == "us2" && node.IdServer == RelayNodePool.DefaultUsIdServer &&
                    node.RelayServer == RelayNodePool.DefaultUsRelay && node.PublicKey == RelayNodePool.DefaultPublicKey)
                {
                    payload = Frames.Json(new { v = 1, kind = "home" });
                }
                else
                {
                    payload = Frames.Json(new {
                        v = 1,
                        kind = "custom",
                        id = node.IdServer,
                        relay = node.RelayServer,
                        key = node.PublicKey
                    });
                }
                File.WriteAllText(nextPath, payload, Frames.Utf8);
                statusMessage = IsHostRunning()
                    ? "已保存为下次连接的首选节点（当前连接中不中断、不切换）"
                    : "已设为内置 60FPS 内核首选节点（下次启动自动生效）";
                return true;
            }
            catch (Exception ex)
            {
                statusMessage = "写入内置 60FPS 节点配置失败：" + ex.Message;
                return false;
            }
        }

        /// <summary>
        /// Silently ensures the hidden 60FPS + Audio P2P host daemon (`--server`) is running in
        /// the background with ZERO second window and ZERO second tray icon.
        /// </summary>
        internal static bool EnsureHostRunningBackground(RelayServerNode preferredNode = null)
        {
            SuppressNativeTrayIcons(preferredNode);
            if (IsHostRunning()) return true;
            string exe = FindExecutable();
            if (exe.Length == 0) return false;
            try
            {
                if (preferredNode != null)
                {
                    string ignored;
                    QueueServerProfileForNextLaunch(preferredNode, out ignored);
                }
                Process.Start(new ProcessStartInfo {
                    FileName = exe,
                    Arguments = "--server",
                    WorkingDirectory = Path.GetDirectoryName(exe),
                    UseShellExecute = false,
                    CreateNoWindow = true,
                    WindowStyle = ProcessWindowStyle.Hidden
                });
                startedDaemonByUs = true;
                return true;
            }
            catch
            {
                return false;
            }
        }

        internal static void StopHostBackground(bool onlyIfStartedByUs = false)
        {
            if (onlyIfStartedByUs && !startedDaemonByUs) return;
            try
            {
                foreach (var p in Process.GetProcessesByName("PangduRemote"))
                {
                    try
                    {
                        string cmd = TryReadProcessCommandLine(p.Id);
                        // Stop headless background daemon (--server / --tray / --cm), never kill an active outgoing --connect viewer
                        if (cmd.IndexOf("--connect", StringComparison.OrdinalIgnoreCase) < 0)
                            p.Kill();
                    }
                    catch { }
                    finally { p.Dispose(); }
                }
                startedDaemonByUs = false;
            }
            catch { }
        }

        /// <summary>
        /// Opens a pure 60FPS + Audio remote desktop viewer window directly to another PC's 9-digit ID
        /// (never opens a second main home UI).
        /// </summary>
        internal static bool LaunchStandaloneViewer(string targetNativeId, out string error)
        {
            error = "";
            string exe = FindExecutable();
            if (exe.Length == 0)
            {
                error = "未找到内置 60FPS 远控内核，请检查完整桌面包目录。";
                return false;
            }
            string digits = new string((targetNativeId ?? "").Where(char.IsDigit).ToArray());
            if (digits.Length < 6 || digits.Length > 10)
            {
                error = "请输入目标电脑的 9 位设备码。";
                return false;
            }
            try
            {
                var proc = Process.Start(new ProcessStartInfo {
                    FileName = exe,
                    Arguments = "--connect " + digits,
                    WorkingDirectory = Path.GetDirectoryName(exe),
                    UseShellExecute = true
                });
                if (proc != null)
                {
                    lock (idGate) viewerPids.Add(proc.Id);
                }
                return true;
            }
            catch (Exception ex)
            {
                error = "打开 60FPS 远程桌面窗口失败：" + ex.Message;
                return false;
            }
        }

        internal static bool HasValidNativeIdFormat(string value)
        {
            string d = new string((value ?? "").Where(char.IsDigit).ToArray());
            return Regex.IsMatch(d, @"^[0-9]{6,10}$");
        }

        private const string FirewallRuleTcp21118 = "Pangdu Direct 60FPS (TCP 21118)";
        private const string FirewallRuleTcp21128 = "Pangdu Stream 60FPS (TCP 21128)";
        private const string FirewallRuleTcp21120 = "Pangdu Tunnel Direct (TCP 21120)";
        private const string FirewallRuleUdp21121 = "Pangdu LAN Discovery (UDP 21121)";
        private const string FirewallRuleUdp21116 = "Pangdu P2P Punch (UDP 21116)";

        internal static bool HasInboundFirewallRules()
        {
            try
            {
                var psi = new ProcessStartInfo {
                    FileName = Path.Combine(Environment.SystemDirectory, "netsh.exe"),
                    Arguments = "advfirewall firewall show rule name=\"" + FirewallRuleTcp21128 + "\"",
                    UseShellExecute = false,
                    CreateNoWindow = true,
                    RedirectStandardOutput = true,
                    RedirectStandardError = true
                };
                using (var p = Process.Start(psi))
                {
                    if (p == null) return false;
                    string output = p.StandardOutput.ReadToEnd();
                    p.WaitForExit(2500);
                    return p.ExitCode == 0 && output.IndexOf("21128", StringComparison.Ordinal) >= 0;
                }
            }
            catch { return false; }
        }

        /// <summary>
        /// Requests a single Windows UAC prompt to add inbound Defender Firewall rules for TCP 21128 (PangduStream 60FPS LAN direct),
        /// TCP 21118 (legacy direct), TCP 21120 (encrypted control tunnel), UDP 21121 (LanBeacon discovery), and UDP 21116 (P2P NAT punch)!
        /// </summary>
        internal static bool RequestAllowFirewallPorts(out string message)
        {
            message = "";
            try
            {
                string cmd =
                    "netsh advfirewall firewall delete rule name=\"" + FirewallRuleTcp21128 + "\" >nul 2>&1 & " +
                    "netsh advfirewall firewall delete rule name=\"" + FirewallRuleTcp21118 + "\" >nul 2>&1 & " +
                    "netsh advfirewall firewall delete rule name=\"" + FirewallRuleTcp21120 + "\" >nul 2>&1 & " +
                    "netsh advfirewall firewall delete rule name=\"Pangdu LAN Discovery (UDP 21120)\" >nul 2>&1 & " +
                    "netsh advfirewall firewall delete rule name=\"" + FirewallRuleUdp21121 + "\" >nul 2>&1 & " +
                    "netsh advfirewall firewall delete rule name=\"" + FirewallRuleUdp21116 + "\" >nul 2>&1 & " +
                    "netsh advfirewall firewall add rule name=\"" + FirewallRuleTcp21128 + "\" dir=in action=allow protocol=TCP localport=21128 profile=any & " +
                    "netsh advfirewall firewall add rule name=\"" + FirewallRuleTcp21118 + "\" dir=in action=allow protocol=TCP localport=21118 profile=any & " +
                    "netsh advfirewall firewall add rule name=\"" + FirewallRuleTcp21120 + "\" dir=in action=allow protocol=TCP localport=21120 profile=any & " +
                    "netsh advfirewall firewall add rule name=\"" + FirewallRuleUdp21121 + "\" dir=in action=allow protocol=UDP localport=21121 profile=any & " +
                    "netsh advfirewall firewall add rule name=\"" + FirewallRuleUdp21116 + "\" dir=in action=allow protocol=UDP localport=21116 profile=any";
                var psi = new ProcessStartInfo {
                    FileName = Path.Combine(Environment.SystemDirectory, "cmd.exe"),
                    Arguments = "/c " + cmd,
                    UseShellExecute = true,
                    Verb = "runas",
                    WindowStyle = ProcessWindowStyle.Hidden
                };
                using (var p = Process.Start(psi))
                {
                    if (p == null) { message = "未能拉起管理员授权窗口"; return false; }
                    p.WaitForExit(15000);
                    if (p.ExitCode == 0)
                    {
                        message = "已放行 Windows 防火墙端口（TCP 21128/21120 + UDP 21121）！同网/热点与 P2P 直连已畅通。";
                        return true;
                    }
                    message = "防火墙规则写入返回码 " + p.ExitCode;
                    return false;
                }
            }
            catch (System.ComponentModel.Win32Exception)
            {
                message = "已取消管理员授权，防火墙规则未更改。";
                return false;
            }
            catch (Exception ex)
            {
                message = "放行失败：" + ex.Message;
                return false;
            }
        }
    }
}
