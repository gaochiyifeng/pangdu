using System;
using System.Collections.Generic;
using System.ComponentModel;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Net.WebSockets;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text;
using System.Threading;
using Microsoft.Win32.SafeHandles;

namespace Pangdu.Link
{
    // Scoped interactive ConPTY PowerShell bound to one authenticated tunnel stream.
    // Closing the stream or revoking the paired phone kills the entire job tree immediately.
    internal sealed class TunnelShell : IDisposable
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

        private readonly object gate = new object();
        private IntPtr console, job;
        private FileStream toPty, fromPty;
        private volatile bool closed;

        internal static TunnelShell StartPowerShell(int cols, int rows, TunnelStream stream)
        {
            string ps = Path.Combine(Environment.SystemDirectory, @"WindowsPowerShell\v1.0\powershell.exe");
            string home = Environment.GetFolderPath(Environment.SpecialFolder.UserProfile);
            return new TunnelShell(ps, " -NoLogo -NoProfile", Directory.Exists(home) ? home : Environment.SystemDirectory, cols, rows, stream);
        }

        internal static TunnelShell StartProgram(string program, string flags, string workingDirectory, int cols, int rows, TunnelStream stream)
        {
            return new TunnelShell(program, flags ?? "", workingDirectory, cols, rows, stream);
        }

        private TunnelShell(string program, string flags, string workingDirectory, int cols, int rows, TunnelStream stream)
        {
            short w = (short)Math.Max(20, Math.Min(400, cols));
            short h = (short)Math.Max(6, Math.Min(200, rows));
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
                Launch(program, flags, workingDirectory);

                new Thread(delegate() {
                    try
                    {
                        byte[] buf = new byte[4096];
                        int n;
                        while (!closed && (n = fromPty.Read(buf, 0, buf.Length)) > 0)
                            stream.Write(buf, 0, n);
                    }
                    catch { }
                    finally { Dispose(); stream.Dispose(); }
                }) { IsBackground = true }.Start();

                new Thread(delegate() {
                    try
                    {
                        byte[] buf = new byte[4096];
                        int n;
                        while (!closed && (n = stream.Read(buf, 0, buf.Length)) > 0)
                        {
                            toPty.Write(buf, 0, n);
                            toPty.Flush();
                        }
                    }
                    catch { }
                    finally { Dispose(); }
                }) { IsBackground = true }.Start();
            }
            catch
            {
                Dispose();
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
            if (h == IntPtr.Zero) throw new IOException();
            var buf = new byte[IntPtr.Size == 8 ? 144 : 112];
            BitConverter.GetBytes(killOnJobClose).CopyTo(buf, 16);
            var pin = GCHandle.Alloc(buf, GCHandleType.Pinned);
            try
            {
                if (SetInformationJobObject(h, 9, pin.AddrOfPinnedObject(), (uint)buf.Length)) return h;
                CloseHandle(h);
                throw new IOException();
            }
            finally { pin.Free(); }
        }

        private void Launch(string program, string flags, string workingDirectory)
        {
            IntPtr size = IntPtr.Zero;
            InitializeProcThreadAttributeList(IntPtr.Zero, 1, 0, ref size);
            IntPtr list = Marshal.AllocHGlobal(size);
            try
            {
                if (!InitializeProcThreadAttributeList(list, 1, 0, ref size) ||
                    !UpdateProcThreadAttribute(list, 0, (IntPtr)0x00020016, console, (IntPtr)IntPtr.Size, IntPtr.Zero, IntPtr.Zero))
                    throw new Win32Exception();
                var info = new StartupInfoEx { cb = Marshal.SizeOf(typeof(StartupInfoEx)), attributes = list };
                ProcessInfo proc;
                string home = Environment.GetFolderPath(Environment.SpecialFolder.UserProfile);
                string dir = (!String.IsNullOrEmpty(workingDirectory) && Directory.Exists(workingDirectory))
                    ? workingDirectory
                    : (Directory.Exists(home) ? home : Environment.SystemDirectory);
                if (!CreateProcess(program, new StringBuilder("\"" + program + "\"" + flags),
                    IntPtr.Zero, IntPtr.Zero, false, 0x00080000, IntPtr.Zero,
                    dir, ref info, out proc))
                    throw new Win32Exception();
                try
                {
                    AssignProcessToJobObject(job, proc.process);
                }
                finally
                {
                    CloseHandle(proc.thread);
                    CloseHandle(proc.process);
                }
            }
            finally
            {
                DeleteProcThreadAttributeList(list);
                Marshal.FreeHGlobal(list);
            }
        }

        internal void Resize(int cols, int rows)
        {
            lock (gate)
            {
                if (closed || console == IntPtr.Zero) return;
                short w = (short)Math.Max(20, Math.Min(400, cols));
                short h = (short)Math.Max(6, Math.Min(200, rows));
                ResizePseudoConsole(console, new Coord { Width = w, Height = h });
            }
        }

        public void Dispose()
        {
            lock (gate)
            {
                if (closed) return;
                closed = true;
                if (toPty != null) { try { toPty.Dispose(); } catch { } toPty = null; }
                if (fromPty != null) { try { fromPty.Dispose(); } catch { } fromPty = null; }
                if (console != IntPtr.Zero) { ClosePseudoConsole(console); console = IntPtr.Zero; }
                if (job != IntPtr.Zero) { CloseHandle(job); job = IntPtr.Zero; }
            }
        }
    }

    // Zero-config encrypted transport service: runs an optional local LAN TCP listener and an
    // optional outbound WSS blind relay control client, dispatching authenticated logical streams
    // directly to existing Pangdu pipes and ConPTY shell without OpenSSH Server.
    internal sealed class TunnelService : IDisposable
    {
        private readonly object gate = new object();
        private readonly HostIdentity identity;
        private readonly PhoneTrust trust;
        private readonly Func<int, string> agentPipeResolver;
        private readonly Func<string> inventoryProvider;
        private readonly AiControlHub aiControl;
        private readonly HashSet<TunnelSession> sessions = new HashSet<TunnelSession>();

        private TcpListener tcpListener;
        private volatile bool directRunning;
        private volatile int boundPort;

        private volatile bool relayEnabled;
        private volatile string relayUrl = "";
        private volatile bool allowLoopbackRelay;
        private volatile string relayStatus = "未开启";
        private volatile bool relayConnected;
        private volatile bool relayPreferNoProxy;
        private volatile bool relayUsePhysical;
        private volatile string activePairHash = "";
        private PhysicalBypass.IRelayWebSocket controlSocket;
        private CancellationTokenSource relayCancel;
        private readonly SemaphoreSlim controlSendLock = new SemaphoreSlim(1, 1);
        private volatile bool disposed;

        static TunnelService()
        {
            Program.EnableModernTls();
        }

        internal HostIdentity Identity { get { return identity; } }
        internal AiControlHub AiControl { get { return aiControl; } }
        internal bool DirectRunning { get { return directRunning; } }
        internal int BoundPort { get { return boundPort; } }
        internal bool RelayEnabled { get { return relayEnabled; } }
        internal bool RelayConnected { get { return relayConnected; } }
        internal string RelayUrl { get { return relayUrl; } }
        internal string RelayStatus { get { return relayStatus; } }

        internal event Action StateChanged;

        internal TunnelService(HostIdentity identity, PhoneTrust trust,
            Func<int, string> agentPipeResolver = null, Func<string> inventoryProvider = null,
            AiControlHub aiControl = null)
        {
            this.identity = identity;
            this.trust = trust;
            this.agentPipeResolver = agentPipeResolver ?? AgentHost.PipeFor;
            this.inventoryProvider = inventoryProvider ?? (() => AgentProgram.Inventory(Environment.GetEnvironmentVariable("PATH")));
            this.aiControl = aiControl ?? new AiControlHub();
            PhoneTrust.Revoked += OnPhoneRevoked;
        }

        internal static string PairHash(string inviteCode)
        {
            if (String.IsNullOrEmpty(inviteCode)) return "";
            return PhoneProof.Hash(Encoding.ASCII.GetBytes("pangdu-relay-pair-v1|" + inviteCode));
        }

        private void NotifyChanged()
        {
            var h = StateChanged;
            if (h != null) try { h(); } catch { }
        }

        internal int StartDirect(int port, IPAddress bindAddress = null)
        {
            lock (gate)
            {
                if (disposed) throw new ObjectDisposedException("TunnelService");
                if (directRunning) return boundPort;
                var addr = bindAddress ?? IPAddress.Any;
                var listener = new TcpListener(addr, port);
                listener.Start(16);
                tcpListener = listener;
                boundPort = ((IPEndPoint)listener.LocalEndpoint).Port;
                directRunning = true;
                new Thread(() => AcceptLoop(listener)) { IsBackground = true }.Start();
            }
            NotifyChanged();
            return boundPort;
        }

        internal void StopDirect()
        {
            TcpListener old;
            lock (gate)
            {
                directRunning = false;
                boundPort = 0;
                old = tcpListener;
                tcpListener = null;
            }
            if (old != null) try { old.Stop(); } catch { }
            NotifyChanged();
        }

        private void AcceptLoop(TcpListener listener)
        {
            while (directRunning && !disposed)
            {
                try
                {
                    var tcp = listener.AcceptTcpClient();
                    tcp.NoDelay = true;
                    new Thread(() => HandleTcpClient(tcp)) { IsBackground = true }.Start();
                }
                catch { if (!directRunning || disposed) break; }
            }
        }

        private void HandleTcpClient(TcpClient tcp)
        {
            using (tcp)
            using (var pipe = new StreamFramePipe(tcp.GetStream()))
                HandlePipe(pipe);
        }

        private void HandlePipe(IFramePipe pipe)
        {
            TunnelSession session = null;
            var shells = new Dictionary<int, TunnelShell>();
            try
            {
                session = TunnelSession.AcceptServer(pipe, identity);
                lock (gate)
                {
                    if (disposed || sessions.Count >= 16) { session.Dispose(); return; }
                    sessions.Add(session);
                }
                session.StreamOpened += (streamId, channel, cols, rows, stream) =>
                    new Thread(() => DispatchChannel(session, shells, streamId, channel, cols, rows, stream)) { IsBackground = true }.Start();
                session.StreamResized += (streamId, cols, rows) => {
                    TunnelShell sh;
                    lock (shells) shells.TryGetValue(streamId, out sh);
                    if (sh != null) sh.Resize(cols, rows);
                };
                session.RunReadLoop();
            }
            catch { }
            finally
            {
                lock (shells)
                {
                    foreach (var sh in shells.Values) sh.Dispose();
                    shells.Clear();
                }
                if (session != null)
                {
                    lock (gate) sessions.Remove(session);
                    session.Dispose();
                }
            }
        }

        private bool IsSessionAuthorized(TunnelSession session)
        {
            string id = session.PhoneId;
            if (String.IsNullOrEmpty(id)) return false;
            if (id == "access-granted") return true;
            return trust.Has(id, identity.Fingerprint);
        }

        private void DispatchChannel(TunnelSession session, Dictionary<int, TunnelShell> shells,
            int streamId, string channel, int cols, int rows, TunnelStream stream)
        {
            try
            {
                if (channel == "pair-phone")
                {
                    string pairedId;
                    if (PhoneProof.RunStream(true, stream, stream, identity.Fingerprint, trust, out pairedId) &&
                        !String.IsNullOrEmpty(pairedId))
                    {
                        session.PhoneId = pairedId;
                        SyncRelayPolicy();
                    }
                    return;
                }
                if (channel == "verify-phone")
                {
                    string verifiedId;
                    if (PhoneProof.RunStream(false, stream, stream, identity.Fingerprint, trust, out verifiedId) &&
                        !String.IsNullOrEmpty(verifiedId))
                        session.PhoneId = verifiedId;
                    return;
                }
                if (channel == "auth-access")
                {
                    bool enrolled;
                    if (aiControl.HandleAuthAccess(stream, session, identity, trust, out enrolled) && enrolled)
                        SyncRelayPolicy();
                    return;
                }
                if (channel == "acp-1" || channel == "acp-2")
                {
                    int slot = channel == "acp-1" ? 1 : 2;
                    AgentHost.Forward(agentPipeResolver(slot), stream, stream);
                    return;
                }
                if (channel == "transfer-file")
                {
                    TransferPipe.Forward(stream, stream);
                    return;
                }
                if (!IsSessionAuthorized(session)) return;

                if (channel == "inventory")
                {
                    byte[] bytes = Frames.Utf8.GetBytes(inventoryProvider() + "\n");
                    stream.Write(bytes, 0, bytes.Length);
                    return;
                }
                if (channel == "workspace")
                {
                    aiControl.HandleWorkspace(stream);
                    return;
                }
                if (channel == "exec")
                {
                    aiControl.HandleExec(stream, session.PhoneId);
                    return;
                }
                if (channel == "fs")
                {
                    aiControl.HandleFs(stream, session.PhoneId);
                    return;
                }
                if (channel == "ai-task")
                {
                    aiControl.HandleAiTask(stream, session.PhoneId);
                    return;
                }
                if (channel == "agent-live")
                {
                    aiControl.HandleAgentLive(stream, session.PhoneId);
                    return;
                }
                if (channel == "shell-launch")
                {
                    var sh = aiControl.HandleShellLaunch(stream, cols, rows, session.PhoneId);
                    lock (shells) shells[streamId] = sh;
                    return;
                }
                if (channel == "host-terminal")
                {
                    TerminalView.Watch(TerminalView.Name, stream, stream);
                    return;
                }
                if (channel == "clipboard")
                {
                    aiControl.HandleClipboard(stream, session.PhoneId);
                    return;
                }
                if (channel == "screenshot")
                {
                    aiControl.HandleScreenshot(stream, session.PhoneId);
                    return;
                }
                if (channel == "shell")
                {
                    var sh = TunnelShell.StartPowerShell(cols, rows, stream);
                    lock (shells) shells[streamId] = sh;
                    // TunnelShell owns the lifetime of stream via its background threads.
                    return;
                }
            }
            catch { }
            finally
            {
                bool keepOpen;
                lock (shells) keepOpen = shells.ContainsKey(streamId);
                if (!keepOpen) stream.Dispose();
            }
        }

        private void OnPhoneRevoked(string revokedId)
        {
            TunnelSession[] targets;
            lock (gate)
                targets = sessions.Where(s => String.Equals(s.PhoneId, revokedId, StringComparison.Ordinal)).ToArray();
            foreach (var s in targets) s.Dispose();
            SyncRelayPolicy();
        }

        internal void SetPairingInvite(string inviteCode)
        {
            activePairHash = PairHash(inviteCode);
            SyncRelayPolicy();
        }

        internal void StartRelay(string url, bool allowLoopback = false)
        {
            string normalized = TunnelPreferences.NormalizeRelayUrl(url, allowLoopback);
            if (normalized.Length == 0) throw new FormatException("请输入中继地址");
            StopRelay();
            lock (gate)
            {
                if (disposed) throw new ObjectDisposedException("TunnelService");
                relayUrl = normalized;
                allowLoopbackRelay = allowLoopback;
                relayEnabled = true;
                relayConnected = false;
                relayStatus = "正在连接中继…";
                relayCancel = new CancellationTokenSource();
                var token = relayCancel.Token;
                new Thread(() => RelayControlLoop(normalized, allowLoopback, token)) { IsBackground = true }.Start();
            }
            NotifyChanged();
        }

        internal void StopRelay()
        {
            CancellationTokenSource cts;
            PhysicalBypass.IRelayWebSocket ws;
            lock (gate)
            {
                relayEnabled = false;
                relayConnected = false;
                relayStatus = "未开启";
                cts = relayCancel; relayCancel = null;
                ws = controlSocket; controlSocket = null;
            }
            if (cts != null) { try { cts.Cancel(); } catch { } cts.Dispose(); }
            if (ws != null) try { ws.Dispose(); } catch { }
            NotifyChanged();
        }

        private string[] AllowedPhones()
        {
            try
            {
                return trust.Devices().Where(id => trust.Has(id, identity.Fingerprint)).OrderBy(id => id).ToArray();
            }
            catch { return new string[0]; }
        }

        private string BuildControlMessage(string type, string prefix)
        {
            long ts = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
            string nonce = PhoneProof.RandomCode();
            string[] phones = AllowedPhones();
            string pairHash = activePairHash ?? "";
            string deviceCode = PairingWindow.DeviceDigits(identity.Fingerprint);
            string accessHash = TunnelPreferences.AccessHash(deviceCode, aiControl.Prefs.AccessPassword);
            string v2Prefix = prefix.EndsWith("-v1", StringComparison.Ordinal)
                ? prefix.Substring(0, prefix.Length - 3) + "-v2"
                : prefix;
            string signed = v2Prefix + "\n" + identity.HostId + "\n" + ts + "\n" + nonce + "\n" +
                String.Join(",", phones) + "\n" + pairHash + "\n" + deviceCode + "\n" + accessHash;
            string sig = Convert.ToBase64String(identity.Sign(Frames.Utf8.GetBytes(signed)));
            string authToken = PortalRelayTicketManager.GetTicketOrEmpty(allowRefresh: true);
            if (type == "register")
            {
                return Frames.Json(new {
                    type = "register",
                    authToken = authToken,
                    hostId = identity.HostId,
                    pub = Convert.ToBase64String(identity.PublicPoint),
                    ts = ts,
                    nonce = nonce,
                    phones = phones,
                    pairHash = pairHash,
                    deviceCode = deviceCode,
                    accessHash = accessHash,
                    sig = sig
                });
            }
            return Frames.Json(new {
                type = "update",
                authToken = authToken,
                ts = ts,
                nonce = nonce,
                phones = phones,
                pairHash = pairHash,
                deviceCode = deviceCode,
                accessHash = accessHash,
                sig = sig
            });
        }

        internal void SyncRelayPolicy()
        {
            PhysicalBypass.IRelayWebSocket ws;
            lock (gate) ws = controlSocket;
            if (ws == null || !relayConnected) return;
            new Thread(delegate() {
                try
                {
                    controlSendLock.Wait();
                    try
                    {
                        if (ws.IsOpen)
                        {
                            ws.SendText(BuildControlMessage("update", "pangdu-relay-update-v1"), CancellationToken.None);
                        }
                    }
                    finally { controlSendLock.Release(); }
                }
                catch { }
            }) { IsBackground = true }.Start();
        }

        private static string SummarizeRelayError(Exception ex)
        {
            Exception cur = ex;
            while (cur.InnerException != null) cur = cur.InnerException;
            string msg = (cur.Message ?? "").ToLowerInvariant();
            if (msg.Contains("ssl") || msg.Contains("tls") || msg.Contains("安全通道")) return "TLS 握手异常";
            if (msg.Contains("timeout") || msg.Contains("超时")) return "连接超时";
            if (msg.Contains("proxy") || msg.Contains("代理")) return "系统代理受阻";
            if (msg.Contains("name") || msg.Contains("解析") || msg.Contains("host")) return "域名解析失败";
            if (msg.Contains("rejected") || msg.Contains("403") || msg.Contains("404")) return "中继拒绝注册";
            return "网络波动";
        }

        private void SendControlText(PhysicalBypass.IRelayWebSocket ws, string json, CancellationToken token)
        {
            controlSendLock.Wait(token);
            try
            {
                if (ws.IsOpen)
                    ws.SendText(json, token);
            }
            finally { controlSendLock.Release(); }
        }

        private static string ReceiveText(PhysicalBypass.IRelayWebSocket ws, CancellationToken token, int limit = 16384)
        {
            return ws.ReceiveText(token, limit);
        }

        private void RelayControlLoop(string baseUrl, bool allowLoopback, CancellationToken token)
        {
            Program.EnableModernTls();
            int backoffMs = 1500;
            int attempt = 0;
            while (!token.IsCancellationRequested && relayEnabled && !disposed)
            {
                PhysicalBypass.IRelayWebSocket ws = null;
                Timer pingTimer = null;
                string lastReason = "网络波动";
                int mode = attempt % 3; // 0: physical NIC (bypass Clash TUN), 1: no-proxy, 2: system proxy
                bool tryPhys = (mode == 0);
                bool noProxy = (mode != 2);
                attempt++;
                try
                {
                    Uri uri = TunnelPreferences.RelayWebSocketUri(baseUrl, "/v1/relay/pc", allowLoopback);
                    bool usedPhysical;
                    ws = PhysicalBypass.ConnectRelayWebSocket(uri, tryPhys, noProxy, token, out usedPhysical);
                    SendControlText(ws, BuildControlMessage("register", "pangdu-relay-pc-v1"), token);
                    string regReply = ReceiveText(ws, token);
                    var regParsed = regReply != null ? Frames.Parse(regReply) : null;
                    if (regParsed == null || regParsed.Text("type") != "registered")
                    {
                        string errCode = regParsed != null ? regParsed.Text("code") : "";
                        if (String.Equals(errCode, "AUTH_REQUIRED", StringComparison.OrdinalIgnoreCase))
                        {
                            lastReason = "需登录邮箱账号启用官方中转";
                            relayStatus = "使用官方中转需先登录胖嘟邮箱账号（局域网直连免登录）";
                            NotifyChanged();
                        }
                        else if (String.Equals(errCode, "DEVICE_CODE_IN_USE", StringComparison.OrdinalIgnoreCase))
                        {
                            lastReason = "设备码已被其他账号在线占用";
                            relayStatus = "该设备码已被其他账号在线占用";
                            NotifyChanged();
                        }
                        throw new IOException("Relay rejected registration: " + errCode);
                    }

                    lock (gate) { controlSocket = ws; }
                    relayUsePhysical = usedPhysical;
                    relayPreferNoProxy = noProxy;
                    relayConnected = true;
                    relayStatus = usedPhysical ? "已连接中继 · 物理直连绕过 VPN" : "已连接中继 · 仅密文转发";
                    backoffMs = 1500;
                    attempt = 0;
                    NotifyChanged();

                    pingTimer = new Timer(_ => {
                        try
                        {
                            SendControlText(ws, "{\"type\":\"ping\"}", token);
                            ws.SendPing(token);
                        }
                        catch { }
                    }, null, 20000, 20000);

                    while (!token.IsCancellationRequested && ws.IsOpen)
                    {
                        string text = ReceiveText(ws, token);
                        if (text == null) break;
                        var msg = Frames.Parse(text);
                        string kind = msg.Text("type");
                        if (kind == "incoming")
                        {
                            string ticket = msg.Text("ticket");
                            string secret = msg.Text("secret");
                            new Thread(() => AcceptRelayedStream(baseUrl, allowLoopback, ticket, secret, token))
                                { IsBackground = true }.Start();
                        }
                    }
                }
                catch (Exception ex)
                {
                    lastReason = SummarizeRelayError(ex);
                }
                finally
                {
                    if (pingTimer != null) pingTimer.Dispose();
                    lock (gate) { if (controlSocket == ws) controlSocket = null; }
                    relayConnected = false;
                    if (ws != null) try { ws.Dispose(); } catch { }
                    if (relayEnabled && !token.IsCancellationRequested)
                    {
                        relayStatus = "中继断开（" + lastReason + "），等待重连…";
                        NotifyChanged();
                        token.WaitHandle.WaitOne(backoffMs);
                        backoffMs = Math.Min(30000, backoffMs * 2);
                    }
                }
            }
        }

        private void AcceptRelayedStream(string baseUrl, bool allowLoopback, string ticket, string secret, CancellationToken token)
        {
            PhysicalBypass.IRelayWebSocket dataWs = null;
            try
            {
                Uri uri = TunnelPreferences.RelayWebSocketUri(baseUrl, "/v1/relay/accept/" + ticket, allowLoopback);
                bool usedPhys;
                dataWs = PhysicalBypass.ConnectRelayWebSocket(uri, relayUsePhysical, relayPreferNoProxy, token, out usedPhys);
                dataWs.SendText(Frames.Json(new { type = "accept", secret = secret }), token);
                string readyText = ReceiveText(dataWs, token, 1024);
                if (readyText == null || Frames.Parse(readyText).Text("type") != "ready")
                {
                    dataWs.Dispose();
                    return;
                }
                using (var pipe = new WebSocketFramePipe(dataWs))
                {
                    dataWs = null;
                    HandlePipe(pipe);
                }
            }
            catch { if (dataWs != null) try { dataWs.Dispose(); } catch { } }
        }

        public void Dispose()
        {
            if (disposed) return;
            disposed = true;
            PhoneTrust.Revoked -= OnPhoneRevoked;
            StopRelay();
            StopDirect();
            aiControl.Dispose();
            TunnelSession[] active;
            lock (gate)
            {
                active = sessions.ToArray();
                sessions.Clear();
            }
            foreach (var s in active) s.Dispose();
            controlSendLock.Dispose();
        }
    }
}
