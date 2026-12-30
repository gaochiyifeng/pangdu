using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Net.WebSockets;
using System.Security.Cryptography;
using System.Threading;

namespace Pangdu.Link
{
    internal sealed class DiscoveredLanPeer
    {
        internal string Name = "";
        internal string User = "";
        internal string Host = "";
        internal int Port = TunnelPreferences.DefaultDirectPort;
        internal string Fingerprint = "";
        internal string DeviceCode = "";
        internal string NativeP2pId = "";
        internal string Relay = "";
        internal bool RelayOnline;
    }

    internal sealed class PeerConnection : IDisposable
    {
        internal TunnelSession Session;
        internal string Route = "";
        internal string HostName = "";
        internal string UserName = "";
        internal string Fingerprint = "";
        internal string DeviceCode = "";
        internal string NativeP2pId = "";
        internal string HostAddress = "";
        internal int Port;
        private int nextStreamId = 2;

        internal int NextStreamId() { return Interlocked.Increment(ref nextStreamId); }

        public void Dispose()
        {
            if (Session != null) { try { Session.Dispose(); } catch { } }
        }
    }

    internal static class LanPeerScanner
    {
        internal static List<DiscoveredLanPeer> ScanOnce(string selfFingerprint, int waitMs = 700)
        {
            var found = new Dictionary<string, DiscoveredLanPeer>(StringComparer.OrdinalIgnoreCase);
            using (var udp = new UdpClient(0))
            {
                udp.EnableBroadcast = true;
                udp.Client.ReceiveTimeout = 180;
                byte[] probe = Frames.Utf8.GetBytes(LanBeacon.ProbePayload);
                foreach (var bcast in LanNetwork.BroadcastAddresses())
                {
                    try { udp.Send(probe, probe.Length, new IPEndPoint(bcast, LanBeacon.DiscoveryPort)); }
                    catch { }
                }
                var sw = Stopwatch.StartNew();
                while (sw.ElapsedMilliseconds < waitMs)
                {
                    try
                    {
                        var remote = new IPEndPoint(IPAddress.Any, 0);
                        byte[] data = udp.Receive(ref remote);
                        if (data == null || data.Length < 10 || data.Length > 2048) continue;
                        var map = Frames.Parse(Frames.Utf8.GetString(data));
                        if (map.Text("type") != "pangdu-beacon-v1") continue;
                        string fp = map.Text("fingerprint");
                        if (String.IsNullOrEmpty(fp) || fp == selfFingerprint) continue;
                        string host = map.Text("host");
                        if (String.IsNullOrEmpty(host)) host = remote.Address.ToString();
                        int port = map.ContainsKey("port") ? map.Number("port") : TunnelPreferences.DefaultDirectPort;
                        found[fp] = new DiscoveredLanPeer {
                            Name = map.Text("name"),
                            User = map.Text("user"),
                            Host = host,
                            Port = port,
                            Fingerprint = fp,
                            DeviceCode = PairingWindow.DeviceDigits(fp),
                            NativeP2pId = map.ContainsKey("nativeP2pId") ? map.Text("nativeP2pId") : "",
                            Relay = map.Text("relay"),
                            RelayOnline = map.ContainsKey("relayOnline") && map["relayOnline"] is bool && (bool)map["relayOnline"]
                        };
                    }
                    catch (SocketException) { }
                    catch { }
                }
            }
            return found.Values.OrderBy(p => p.Name, StringComparer.OrdinalIgnoreCase).ToList();
        }
    }

    /// <summary>
    /// PC-to-PC E2EE control & AI tunnel connector (IPv4 Direct LAN first, blind WSS relay fallback).
    /// Also exchanges the target PC's Native 60FPS P2P ID so standalone 60FPS remote windows launch in 1 click.
    /// (All JPEG remote desktop code has been permanently removed.)
    /// </summary>
    internal static class PeerConnector
    {
        private static string ReadJsonLine(Stream s, int limit)
        {
            using (var ms = new MemoryStream())
            {
                byte[] b = new byte[1];
                while (ms.Length < limit)
                {
                    int n = s.Read(b, 0, 1);
                    if (n <= 0) break;
                    if (b[0] == (byte)'\n') break;
                    ms.WriteByte(b[0]);
                }
                return Frames.Utf8.GetString(ms.ToArray()).Trim();
            }
        }

        private static string ReceiveWsText(ClientWebSocket ws, CancellationToken ct)
        {
            using (var ms = new MemoryStream())
            {
                byte[] buf = new byte[4096];
                while (true)
                {
                    var r = ws.ReceiveAsync(new ArraySegment<byte>(buf), ct).GetAwaiter().GetResult();
                    if (r.MessageType == WebSocketMessageType.Close) return null;
                    if (r.MessageType != WebSocketMessageType.Text) throw new IOException("Expected relay text reply");
                    ms.Write(buf, 0, r.Count);
                    if (r.EndOfMessage) return Frames.Utf8.GetString(ms.ToArray());
                }
            }
        }

        private static IFramePipe OpenTcpDirect(string host, int port, int timeoutMs)
        {
            var tcp = new TcpClient();
            try
            {
                var ar = tcp.BeginConnect(host, port, null, null);
                if (!ar.AsyncWaitHandle.WaitOne(timeoutMs))
                    throw new TimeoutException("局域网 IPv4 直连超时");
                tcp.EndConnect(ar);
                tcp.NoDelay = true;
                return new StreamFramePipe(tcp.GetStream());
            }
            catch
            {
                try { tcp.Close(); } catch { }
                throw;
            }
        }

        private static IFramePipe OpenRelayAccess(string relayUrl, string deviceCode9, string password, bool allowLoopback = false)
        {
            Program.EnableModernTls();
            string accessHash = TunnelPreferences.AccessHash(deviceCode9, password);
            if (accessHash.Length != 64)
                throw new InvalidOperationException("需要 9 位设备码与至少 4 位连接密码才能走跨网免同意连接");

            Exception lastErr = null;
            for (int attempt = 0; attempt < 3; attempt++)
            {
                PhysicalBypass.IRelayWebSocket ws = null;
                try
                {
                    using (var cts = new CancellationTokenSource(12000))
                    {
                        Uri uri = TunnelPreferences.RelayWebSocketUri(relayUrl, "/v1/relay/phone", allowLoopback);
                        bool usedPhys;
                        ws = PhysicalBypass.ConnectRelayWebSocket(uri, attempt == 0, attempt != 2, cts.Token, out usedPhys);
                        long ts = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
                        string nonce = PhoneProof.RandomCode();
                        string req = Frames.Json(new {
                            type = "access",
                            deviceCode = deviceCode9,
                            accessHash = accessHash,
                            ts = ts,
                            nonce = nonce
                        });
                        ws.SendText(req, cts.Token);
                        string replyText = ws.ReceiveText(cts.Token, 16384);
                        if (String.IsNullOrEmpty(replyText)) throw new IOException("中继未响应");
                        var map = Frames.Parse(replyText);
                        if (map.Text("type") != "ready")
                        {
                            string code = map.Text("code");
                            if (code == "HOST_OFFLINE") throw new IOException("目标电脑当前不在线或未开启跨网中继");
                            if (code == "UNAUTHORIZED") throw new IOException("目标电脑密码不匹配或未开启密码直连");
                            if (code == "TIMEOUT") throw new IOException("目标电脑未及时响应连接请求");
                            throw new IOException("中继连接失败：" + (code.Length > 0 ? code : replyText));
                        }
                        return new WebSocketFramePipe(ws);
                    }
                }
                catch (Exception ex)
                {
                    lastErr = ex;
                    if (ws != null) try { ws.Dispose(); } catch { }
                    if (ex is IOException && (ex.Message.Contains("不在线") || ex.Message.Contains("密码不匹配")))
                        throw;
                }
            }
            throw lastErr ?? new IOException("跨网中继连接失败");
        }

        private static PeerConnection AuthenticateOverPipe(IFramePipe pipe, string password, string routeLabel, string hostAddr, int port)
        {
            TunnelSession session = null;
            try
            {
                session = TunnelSession.ConnectClientUnpinned(pipe);
                new Thread(() => session.RunReadLoop()) { IsBackground = true }.Start();
                using (var auth = session.OpenClientStream(1, "auth-access"))
                {
                    string chalLine = ReadJsonLine(auth, 8192);
                    if (chalLine.Length == 0) throw new IOException("目标电脑未响应密码验证");
                    var chalMap = Frames.Parse(chalLine);
                    if (chalMap.ContainsKey("ok") && chalMap["ok"] is bool && !(bool)chalMap["ok"])
                        throw new IOException(chalMap.Text("message"));
                    string challenge = chalMap.Text("challenge");
                    string fp = chalMap.Text("fingerprint");
                    if (String.IsNullOrEmpty(challenge) || String.IsNullOrEmpty(fp))
                        throw new IOException("目标电脑握手返回异常");
                    string proofHex;
                    using (var hmac = new HMACSHA256(Frames.Utf8.GetBytes(password.Trim())))
                        proofHex = BitConverter.ToString(hmac.ComputeHash(Frames.Utf8.GetBytes("pangdu-access-v1|" + challenge + "|" + fp))).Replace("-", "").ToLowerInvariant();
                    byte[] proofBytes = Frames.Utf8.GetBytes(Frames.Json(new { proof = proofHex }) + "\n");
                    auth.Write(proofBytes, 0, proofBytes.Length);
                    auth.Flush();
                    string resLine = ReadJsonLine(auth, 8192);
                    if (resLine.Length == 0) throw new IOException("密码校验超时");
                    var resMap = Frames.Parse(resLine);
                    if (!(resMap.ContainsKey("ok") && resMap["ok"] is bool && (bool)resMap["ok"]))
                        throw new IOException(resMap.ContainsKey("message") ? resMap.Text("message") : "连接密码错误");
                    return new PeerConnection {
                        Session = session,
                        Route = routeLabel,
                        HostName = resMap.Text("host"),
                        UserName = resMap.Text("user"),
                        Fingerprint = fp,
                        DeviceCode = resMap.Text("deviceCode"),
                        NativeP2pId = resMap.ContainsKey("nativeP2pId") ? resMap.Text("nativeP2pId") : "",
                        HostAddress = hostAddr,
                        Port = port
                    };
                }
            }
            catch
            {
                if (session != null) try { session.Dispose(); } catch { }
                try { pipe.Dispose(); } catch { }
                throw;
            }
        }

        internal static PeerConnection Connect(string targetRaw, string password, string relayUrl,
            string lanHintHost = "", int lanHintPort = TunnelPreferences.DefaultDirectPort, bool allowLoopbackRelay = false)
        {
            string target = (targetRaw ?? "").Trim();
            string pw = (password ?? "").Trim();
            if (target.Length == 0) throw new InvalidOperationException("请输入对方电脑的 9 位设备码或局域网 IP");
            if (pw.Length < 4) throw new InvalidOperationException("请输入至少 4 位的对方连接密码");

            string digits = new string(target.Where(char.IsDigit).ToArray());
            bool isDeviceCode = digits.Length == 9 && target.All(c => char.IsDigit(c) || c == ' ' || c == '-');

            if (!isDeviceCode)
            {
                string host = target;
                int port = TunnelPreferences.DefaultDirectPort;
                int colon = target.LastIndexOf(':');
                if (colon > 0 && colon < target.Length - 1 && !target.EndsWith("]"))
                {
                    int p;
                    if (Int32.TryParse(target.Substring(colon + 1), out p) && p >= 1 && p <= 65535)
                    {
                        host = target.Substring(0, colon).Trim('[', ']');
                        port = p;
                    }
                }
                var pipe = OpenTcpDirect(host, port, 4500);
                return AuthenticateOverPipe(pipe, pw, "IPv4 直连加速 (" + host + ":" + port + ")", host, port);
            }

            if (!String.IsNullOrWhiteSpace(lanHintHost))
            {
                try
                {
                    var lanPipe = OpenTcpDirect(lanHintHost, lanHintPort > 0 ? lanHintPort : TunnelPreferences.DefaultDirectPort, 2200);
                    return AuthenticateOverPipe(lanPipe, pw, "同网 IPv4 直连 (" + lanHintHost + ")", lanHintHost, lanHintPort);
                }
                catch { }
            }

            string cleanRelay = String.IsNullOrWhiteSpace(relayUrl) ? TunnelPreferences.DefaultRelayHint : relayUrl;
            var relayPipe = OpenRelayAccess(cleanRelay, digits, pw, allowLoopbackRelay);
            return AuthenticateOverPipe(relayPipe, pw, "跨网盲密文中继", "", 0);
        }
    }
}
