// Copyright (c) 2026 Pangdu (胖嘟). Dual-licensed under GNU GPL-3.0-only OR Pangdu Commercial License (see LICENSE and NOTICE).
// Clean-room PDSR1 (PangduStream Reverse v1) E2EE protocol & client for PC -> Phone remote control.

using System;
using System.Collections;
using System.Collections.Generic;
using System.Drawing;
using System.IO;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;
using System.Threading;
using System.Web.Script.Serialization;

namespace Pangdu.Link
{
    internal sealed class PhoneHelloInfo
    {
        public string DeviceName = "Android 手机";
        public int ScreenW = 1080;
        public int ScreenH = 2400;
        public bool A11yReady;
        public string CaptureMode = "mediaProjection";
        public string RouteLabel = "";
    }

    internal static class PdsrProtocol
    {
        internal static readonly byte[] Magic = Encoding.ASCII.GetBytes("PDSR1");
        internal const int DefaultPhonePort = 21130;
        internal const int MaxFrameBytes = 8 * 1024 * 1024;

        internal const byte MsgHello = 0x01;
        internal const byte MsgJpeg = 0x02;
        internal const byte MsgControl = 0x03;
        internal const byte MsgPing = 0x04;
        internal const byte MsgPong = 0x05;
        internal const byte MsgStatus = 0x06;

        internal const byte DirPhoneToPc = 0x01;
        internal const byte DirPcToPhone = 0x02;

        internal static byte[] RandomBytes(int len)
        {
            byte[] buf = new byte[len];
            using (var rng = RandomNumberGenerator.Create()) rng.GetBytes(buf);
            return buf;
        }

        private static byte[] HmacSha256(byte[] key, params byte[][] parts)
        {
            int total = 0;
            for (int i = 0; i < parts.Length; i++) total += parts[i].Length;
            byte[] combined = new byte[total];
            int off = 0;
            for (int i = 0; i < parts.Length; i++)
            {
                Buffer.BlockCopy(parts[i], 0, combined, off, parts[i].Length);
                off += parts[i].Length;
            }
            using (var hmac = new HMACSHA256(key))
            {
                return hmac.ComputeHash(combined);
            }
        }

        internal static byte[] ComputeAuthMac(string password, byte[] hostNonce, byte[] clientNonce)
        {
            return HmacSha256(
                Encoding.UTF8.GetBytes(password ?? ""),
                Encoding.ASCII.GetBytes("PDSR1-AUTH"),
                hostNonce,
                clientNonce
            );
        }

        internal static void DeriveSessionKeys(string password, byte[] hostNonce, byte[] clientNonce, out byte[] encKey, out byte[] macKey)
        {
            byte[] keyBytes = Encoding.UTF8.GetBytes(password ?? "");
            encKey = HmacSha256(keyBytes, Encoding.ASCII.GetBytes("PDSR1-ENC"), hostNonce, clientNonce);
            macKey = HmacSha256(keyBytes, Encoding.ASCII.GetBytes("PDSR1-MAC"), hostNonce, clientNonce);
        }

        internal static bool ConstantTimeEquals(byte[] a, byte[] b)
        {
            if (a == null || b == null || a.Length != b.Length) return false;
            int diff = 0;
            for (int i = 0; i < a.Length; i++) diff |= (a[i] ^ b[i]);
            return diff == 0;
        }

        private static byte[] BuildHeader(long seq, byte direction)
        {
            byte[] h = new byte[9];
            ulong u = unchecked((ulong)seq);
            for (int i = 0; i < 8; i++) h[i] = (byte)((u >> (56 - i * 8)) & 0xFF);
            h[8] = direction;
            return h;
        }

        internal static void WriteInt32BE(Stream s, int v)
        {
            byte[] b = new byte[4];
            b[0] = (byte)((v >> 24) & 0xFF);
            b[1] = (byte)((v >> 16) & 0xFF);
            b[2] = (byte)((v >> 8) & 0xFF);
            b[3] = (byte)(v & 0xFF);
            s.Write(b, 0, 4);
        }

        internal static int ReadInt32BE(Stream s)
        {
            byte[] b = ReadExact(s, 4);
            return (b[0] << 24) | (b[1] << 16) | (b[2] << 8) | b[3];
        }

        internal static byte[] ReadExact(Stream s, int len)
        {
            byte[] buf = new byte[len];
            int got = 0;
            while (got < len)
            {
                int n = s.Read(buf, got, len - got);
                if (n <= 0) throw new EndOfStreamException("PDSR1 connection closed");
                got += n;
            }
            return buf;
        }

        internal sealed class Cipher
        {
            private readonly byte[] encKey;
            private readonly byte[] macKey;

            internal Cipher(byte[] encKey, byte[] macKey)
            {
                this.encKey = encKey;
                this.macKey = macKey;
            }

            internal byte[] EncryptFrame(byte direction, long seq, byte msgType, byte[] payload)
            {
                int payLen = payload != null ? payload.Length : 0;
                byte[] plain = new byte[1 + payLen];
                plain[0] = msgType;
                if (payLen > 0) Buffer.BlockCopy(payload, 0, plain, 1, payLen);

                byte[] iv = RandomBytes(16);
                byte[] ct;
                using (var aes = Aes.Create())
                {
                    aes.KeySize = 256;
                    aes.BlockSize = 128;
                    aes.Mode = CipherMode.CBC;
                    aes.Padding = PaddingMode.PKCS7;
                    aes.Key = encKey;
                    aes.IV = iv;
                    using (var enc = aes.CreateEncryptor())
                    {
                        ct = enc.TransformFinalBlock(plain, 0, plain.Length);
                    }
                }

                byte[] tag = HmacSha256(macKey, BuildHeader(seq, direction), iv, ct);
                byte[] body = new byte[16 + ct.Length + 32];
                Buffer.BlockCopy(iv, 0, body, 0, 16);
                Buffer.BlockCopy(ct, 0, body, 16, ct.Length);
                Buffer.BlockCopy(tag, 0, body, 16 + ct.Length, 32);
                return body;
            }

            internal byte DecryptFrame(byte expectedDirection, long expectedSeq, byte[] body, out byte[] payload)
            {
                if (body == null || body.Length < 64) throw new IOException("PDSR1 frame too short");
                int ctLen = body.Length - 16 - 32;
                byte[] iv = new byte[16];
                byte[] ct = new byte[ctLen];
                byte[] tag = new byte[32];
                Buffer.BlockCopy(body, 0, iv, 0, 16);
                Buffer.BlockCopy(body, 16, ct, 0, ctLen);
                Buffer.BlockCopy(body, 16 + ctLen, tag, 0, 32);

                byte[] expectedTag = HmacSha256(macKey, BuildHeader(expectedSeq, expectedDirection), iv, ct);
                if (!ConstantTimeEquals(tag, expectedTag))
                    throw new IOException("PDSR1 HMAC verification failed");

                byte[] plain;
                using (var aes = Aes.Create())
                {
                    aes.KeySize = 256;
                    aes.BlockSize = 128;
                    aes.Mode = CipherMode.CBC;
                    aes.Padding = PaddingMode.PKCS7;
                    aes.Key = encKey;
                    aes.IV = iv;
                    using (var dec = aes.CreateDecryptor())
                    {
                        plain = dec.TransformFinalBlock(ct, 0, ct.Length);
                    }
                }
                if (plain.Length == 0) throw new IOException("PDSR1 empty plaintext");
                byte msgType = plain[0];
                payload = new byte[plain.Length - 1];
                if (payload.Length > 0) Buffer.BlockCopy(plain, 1, payload, 0, payload.Length);
                return msgType;
            }

            internal void WriteFrame(Stream s, byte direction, long seq, byte msgType, byte[] payload)
            {
                byte[] body = EncryptFrame(direction, seq, msgType, payload);
                WriteInt32BE(s, body.Length);
                s.Write(body, 0, body.Length);
                s.Flush();
            }

            internal byte ReadFrame(Stream s, byte expectedDirection, long expectedSeq, out byte[] payload)
            {
                int len = ReadInt32BE(s);
                if (len < 64 || len > MaxFrameBytes) throw new IOException("PDSR1 invalid length: " + len);
                byte[] body = ReadExact(s, len);
                return DecryptFrame(expectedDirection, expectedSeq, body, out payload);
            }
        }
    }

    internal sealed class PhoneRemoteClient : IDisposable
    {
        private readonly object writeLock = new object();
        private TcpClient tcp;
        private NetworkStream stream;
        private PdsrProtocol.Cipher cipher;
        private long sendSeq;
        private volatile bool closed;
        private Thread readThread;

        internal event Action<PhoneHelloInfo> HelloReceived;
        internal event Action<Bitmap, int, int> FrameReceived;
        internal event Action<string, bool> StatusReceived;
        internal event Action<string> Disconnected;

        internal static bool LooksLikeIp(string raw)
        {
            if (String.IsNullOrWhiteSpace(raw)) return false;
            System.Net.IPAddress ip;
            string host = raw.Trim();
            int colon = host.LastIndexOf(':');
            if (colon > 0 && host.IndexOf(':') == colon) host = host.Substring(0, colon);
            return System.Net.IPAddress.TryParse(host, out ip);
        }

        private static TcpClient ConnectTcp(string host, int port, int timeoutMs)
        {
            var client = new TcpClient();
            try
            {
                client.NoDelay = true;
                var ar = client.BeginConnect(host, port, null, null);
                if (!ar.AsyncWaitHandle.WaitOne(timeoutMs, false))
                {
                    client.Close();
                    throw new TimeoutException("连接超时 " + host + ":" + port);
                }
                client.EndConnect(ar);
                return client;
            }
            catch
            {
                try { client.Close(); } catch { }
                throw;
            }
        }

        private static List<string> CollectSignalingServers()
        {
            var list = new List<string>();
            var seen = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
            try
            {
                var pool = TunnelPreferences.Load().RelayPool;
                if (pool != null && pool.Nodes != null)
                {
                    var enabled = new List<RelayServerNode>();
                    foreach (var n in pool.Nodes) if (n != null && n.Enabled) enabled.Add(n);
                    enabled.Sort((a, b) => {
                        int pa = a.IsPrimary ? 0 : 1;
                        int pb = b.IsPrimary ? 0 : 1;
                        if (pa != pb) return pa.CompareTo(pb);
                        int ma = a.LastPingMs > 0 ? a.LastPingMs : int.MaxValue;
                        int mb = b.LastPingMs > 0 ? b.LastPingMs : int.MaxValue;
                        return ma.CompareTo(mb);
                    });
                    foreach (var n in enabled)
                    {
                        string raw = !String.IsNullOrWhiteSpace(n.IdServer) ? n.IdServer : n.RelayServer;
                        string ep = PangduStreamHostBridge.MapStreamEndpoint(raw, "32116", PangduStreamHostBridge.DefaultSignalPort);
                        if (ep.Length > 0 && seen.Add(ep)) list.Add(ep);
                    }
                }
            }
            catch { }
            return list;
        }

        private static bool ParseHostPort(string raw, int defaultPort, out string host, out int port)
        {
            host = "";
            port = defaultPort;
            string s = (raw ?? "").Trim();
            if (s.Length == 0) return false;
            int idx = s.LastIndexOf(':');
            if (idx > 0 && idx < s.Length - 1)
            {
                int p;
                if (int.TryParse(s.Substring(idx + 1), out p) && p > 0 && p <= 65535)
                {
                    host = s.Substring(0, idx).Trim();
                    port = p;
                    return host.Length > 0;
                }
            }
            host = s;
            return true;
        }

        internal void Connect(string targetCodeOrIp, string password, Action<string> onProgress)
        {
            string target = (targetCodeOrIp ?? "").Trim();
            string pw = (password ?? "").Trim();
            if (target.Length == 0) throw new ArgumentException("请输入手机 9 位设备码或局域网 IP");
            if (pw.Length < 4) throw new ArgumentException("请输入至少 4 位连接密码");

            TcpClient conn = null;
            string routeLabel = "";

            if (LooksLikeIp(target))
            {
                string ipHost;
                int ipPort;
                ParseHostPort(target, PdsrProtocol.DefaultPhonePort, out ipHost, out ipPort);
                if (onProgress != null) onProgress("正在局域网直连手机 " + ipHost + ":" + ipPort + "…");
                conn = ConnectTcp(ipHost, ipPort, 3000);
                routeLabel = "局域网直连 " + ipHost;
            }
            else
            {
                string digits = "";
                foreach (char ch in target) if (char.IsDigit(ch)) digits += ch;
                if (digits.Length < 6) throw new ArgumentException("设备码格式无效，请输入手机显示的 9 位设备码");

                var servers = CollectSignalingServers();
                if (servers.Count == 0)
                    throw new IOException("未配置可用信令节点，请先登录胖嘟邮箱账号以启用官方中转，或直接输入手机局域网 IP");

                string authToken = "";
                try
                {
                    if (File.Exists(PortalRelayTicketManager.TicketFilePath))
                        authToken = (File.ReadAllText(PortalRelayTicketManager.TicketFilePath, Encoding.UTF8) ?? "").Trim();
                }
                catch { }

                var jss = new JavaScriptSerializer();
                string lastErr = "手机当前未开启「电脑控手机」或未在线";

                for (int i = 0; i < servers.Count; i++)
                {
                    string sigHost;
                    int sigPort;
                    if (!ParseHostPort(servers[i], PangduStreamHostBridge.DefaultSignalPort, out sigHost, out sigPort)) continue;
                    if (onProgress != null)
                        onProgress("正在通过信令节点寻找手机 (" + (i + 1) + "/" + servers.Count + ")…");
                    try
                    {
                        using (var sig = ConnectTcp(sigHost, sigPort, 4500))
                        {
                            sig.ReceiveTimeout = 5000;
                            sig.SendTimeout = 5000;
                            var ns = sig.GetStream();
                            var req = new Dictionary<string, object> {
                                { "type", "dial_peer" },
                                { "deviceCode", digits },
                                { "clientName", Environment.MachineName },
                                { "preferRelay", true }
                            };
                            if (authToken.Length > 0) req["authToken"] = authToken;
                            byte[] reqBytes = Encoding.UTF8.GetBytes(jss.Serialize(req) + "\n");
                            ns.Write(reqBytes, 0, reqBytes.Length);
                            ns.Flush();

                            using (var sr = new StreamReader(ns, Encoding.UTF8, false, 4096, true))
                            {
                                string line = sr.ReadLine();
                                if (String.IsNullOrWhiteSpace(line)) { lastErr = "信令无响应"; continue; }
                                var resp = jss.Deserialize<Dictionary<string, object>>(line.Trim());
                                bool ok = resp != null && resp.ContainsKey("ok") && Convert.ToBoolean(resp["ok"]);
                                if (!ok)
                                {
                                    lastErr = (resp != null && resp.ContainsKey("message") && resp["message"] != null)
                                        ? resp["message"].ToString()
                                        : "手机当前未在线";
                                    continue;
                                }

                                int phoneListenPort = PdsrProtocol.DefaultPhonePort;
                                if (resp.ContainsKey("listenPort") && resp["listenPort"] != null)
                                {
                                    int lp = Convert.ToInt32(resp["listenPort"]);
                                    if (lp > 0 && lp <= 65535) phoneListenPort = lp;
                                }

                                // Tier 1: Try LAN direct IP returned by signaling!
                                if (resp.ContainsKey("lanIps") && resp["lanIps"] is IEnumerable)
                                {
                                    foreach (object item in (IEnumerable)resp["lanIps"])
                                    {
                                        string lanIp = item != null ? item.ToString().Trim() : "";
                                        if (lanIp.Length == 0 || lanIp.StartsWith("127.")) continue;
                                        try
                                        {
                                            if (onProgress != null) onProgress("发现手机局域网地址 " + lanIp + "，尝试直连…");
                                            conn = ConnectTcp(lanIp, phoneListenPort, 700);
                                            routeLabel = "局域网直连 " + lanIp;
                                            break;
                                        }
                                        catch { }
                                    }
                                }
                                if (conn != null) break;

                                // Tier 2: Blind E2EE Relay (:21127)
                                string relayToken = resp.ContainsKey("relayToken") && resp["relayToken"] != null ? resp["relayToken"].ToString().Trim() : "";
                                int relayPort = PangduStreamHostBridge.DefaultRelayPort;
                                if (resp.ContainsKey("relayPort") && resp["relayPort"] != null)
                                {
                                    int rp = Convert.ToInt32(resp["relayPort"]);
                                    if (rp > 0 && rp <= 65535) relayPort = rp;
                                }
                                string relayHost = sigHost;
                                if (resp.ContainsKey("relayAddr") && resp["relayAddr"] != null)
                                {
                                    string ra = resp["relayAddr"].ToString().Trim();
                                    int c = ra.IndexOf(':');
                                    string rh = c > 0 ? ra.Substring(0, c).Trim() : ra;
                                    if (rh.Length > 0) relayHost = rh;
                                }
                                if (relayToken.Length == 0) { lastErr = "信令未返回中继令牌"; continue; }

                                if (onProgress != null) onProgress("正在建立端到端加密中继通道…");
                                var relayConn = ConnectTcp(relayHost, relayPort, 6000);
                                byte[] hello = Encoding.ASCII.GetBytes("RELAY " + relayToken + "\n");
                                relayConn.GetStream().Write(hello, 0, hello.Length);
                                relayConn.GetStream().Flush();
                                conn = relayConn;
                                routeLabel = "官方加密中继";
                                break;
                            }
                        }
                    }
                    catch (Exception ex)
                    {
                        lastErr = ex.Message;
                    }
                }

                if (conn == null) throw new IOException(lastErr);
            }

            try
            {
                if (onProgress != null) onProgress("正在进行 PDSR1 端到端双向加密握手…");
                conn.ReceiveTimeout = 10000;
                conn.SendTimeout = 10000;
                var ns = conn.GetStream();

                byte[] magic = PdsrProtocol.ReadExact(ns, 5);
                if (!PdsrProtocol.ConstantTimeEquals(magic, PdsrProtocol.Magic))
                    throw new IOException("远端协议不匹配（非胖嘟电脑控手机服务）");
                byte[] hostNonce = PdsrProtocol.ReadExact(ns, 32);
                byte[] clientNonce = PdsrProtocol.RandomBytes(32);
                byte[] authMac = PdsrProtocol.ComputeAuthMac(pw, hostNonce, clientNonce);
                ns.Write(clientNonce, 0, 32);
                ns.Write(authMac, 0, 32);
                ns.Flush();

                byte[] ack = PdsrProtocol.ReadExact(ns, 1);
                if (ack[0] != 1) throw new UnauthorizedAccessException("手机连接密码错误，请核对手机端显示的密码");

                byte[] encKey;
                byte[] macKey;
                PdsrProtocol.DeriveSessionKeys(pw, hostNonce, clientNonce, out encKey, out macKey);
                cipher = new PdsrProtocol.Cipher(encKey, macKey);
                conn.ReceiveTimeout = 0;
                conn.SendTimeout = 10000;
                tcp = conn;
                stream = ns;
                sendSeq = 0;
                closed = false;

                readThread = new Thread(() => ReadLoop(routeLabel)) { IsBackground = true, Name = "PhoneRemoteRead" };
                readThread.Start();
            }
            catch
            {
                try { conn.Close(); } catch { }
                throw;
            }
        }

        private void ReadLoop(string routeLabel)
        {
            long recvSeq = 0;
            var jss = new JavaScriptSerializer();
            string reason = "连接已断开";
            try
            {
                while (!closed)
                {
                    byte[] payload;
                    byte msgType = cipher.ReadFrame(stream, PdsrProtocol.DirPhoneToPc, recvSeq++, out payload);
                    if (msgType == PdsrProtocol.MsgHello)
                    {
                        var info = new PhoneHelloInfo { RouteLabel = routeLabel };
                        try
                        {
                            var d = jss.Deserialize<Dictionary<string, object>>(Encoding.UTF8.GetString(payload));
                            if (d != null)
                            {
                                if (d.ContainsKey("deviceName") && d["deviceName"] != null) info.DeviceName = d["deviceName"].ToString();
                                if (d.ContainsKey("screenW") && d["screenW"] != null) info.ScreenW = Convert.ToInt32(d["screenW"]);
                                if (d.ContainsKey("screenH") && d["screenH"] != null) info.ScreenH = Convert.ToInt32(d["screenH"]);
                                if (d.ContainsKey("a11yReady") && d["a11yReady"] != null) info.A11yReady = Convert.ToBoolean(d["a11yReady"]);
                                if (d.ContainsKey("captureMode") && d["captureMode"] != null) info.CaptureMode = d["captureMode"].ToString();
                            }
                        }
                        catch { }
                        var h = HelloReceived;
                        if (h != null) h(info);
                    }
                    else if (msgType == PdsrProtocol.MsgJpeg && payload.Length > 4)
                    {
                        int w = (payload[0] << 8) | payload[1];
                        int h = (payload[2] << 8) | payload[3];
                        Bitmap bmp = null;
                        using (var ms = new MemoryStream(payload, 4, payload.Length - 4, false))
                        using (var tmp = Image.FromStream(ms, false, false))
                        {
                            bmp = new Bitmap(tmp);
                        }
                        var cb = FrameReceived;
                        if (cb != null) cb(bmp, w, h);
                        else bmp.Dispose();
                    }
                    else if (msgType == PdsrProtocol.MsgStatus)
                    {
                        string msg = "";
                        bool a11y = true;
                        try
                        {
                            var d = jss.Deserialize<Dictionary<string, object>>(Encoding.UTF8.GetString(payload));
                            if (d != null)
                            {
                                if (d.ContainsKey("message") && d["message"] != null) msg = d["message"].ToString();
                                if (d.ContainsKey("a11yReady") && d["a11yReady"] != null) a11y = Convert.ToBoolean(d["a11yReady"]);
                            }
                        }
                        catch { }
                        var sc = StatusReceived;
                        if (sc != null) sc(msg, a11y);
                    }
                }
            }
            catch (Exception ex)
            {
                if (!closed) reason = ex.Message;
            }
            finally
            {
                bool wasClosed = closed;
                closed = true;
                try { if (tcp != null) tcp.Close(); } catch { }
                if (!wasClosed)
                {
                    var dcb = Disconnected;
                    if (dcb != null) dcb(reason);
                }
            }
        }

        private void SendControlDict(Dictionary<string, object> cmd)
        {
            if (closed || stream == null || cipher == null) return;
            try
            {
                var jss = new JavaScriptSerializer();
                byte[] payload = Encoding.UTF8.GetBytes(jss.Serialize(cmd));
                lock (writeLock)
                {
                    if (closed) return;
                    cipher.WriteFrame(stream, PdsrProtocol.DirPcToPhone, sendSeq++, PdsrProtocol.MsgControl, payload);
                }
            }
            catch
            {
                Dispose();
            }
        }

        internal void SendTap(double nx, double ny)
        {
            SendControlDict(new Dictionary<string, object> { { "cmd", "tap" }, { "x", nx }, { "y", ny } });
        }

        internal void SendLongPress(double nx, double ny)
        {
            SendControlDict(new Dictionary<string, object> { { "cmd", "longpress" }, { "x", nx }, { "y", ny } });
        }

        internal void SendSwipe(double nx1, double ny1, double nx2, double ny2, int durationMs)
        {
            SendControlDict(new Dictionary<string, object> {
                { "cmd", "swipe" }, { "x1", nx1 }, { "y1", ny1 }, { "x2", nx2 }, { "y2", ny2 }, { "ms", durationMs }
            });
        }

        internal void SendKey(string action)
        {
            SendControlDict(new Dictionary<string, object> { { "cmd", "key" }, { "action", action } });
        }

        internal void SendText(string value)
        {
            if (String.IsNullOrEmpty(value)) return;
            SendControlDict(new Dictionary<string, object> { { "cmd", "text" }, { "value", value } });
        }

        internal void SendQuality(bool hd)
        {
            SendControlDict(new Dictionary<string, object> { { "cmd", "quality" }, { "level", hd ? "hd" : "smooth" } });
        }

        public void Dispose()
        {
            closed = true;
            try { if (stream != null) stream.Close(); } catch { }
            try { if (tcp != null) tcp.Close(); } catch { }
            stream = null;
            tcp = null;
        }
    }
}
