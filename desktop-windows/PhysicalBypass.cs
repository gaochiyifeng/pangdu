using System;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.IO;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Security;
using System.Net.Sockets;
using System.Net.WebSockets;
using System.Security.Cryptography;
using System.Text;
using System.Threading;

namespace Pangdu.Link
{
    /// <summary>
    /// Kernel-level Windows physical-NIC socket pinning (Winsock IP_UNICAST_IF) and
    /// zero-dependency physical UDP/53 DNS resolver that bypasses Clash/Mihomo TUN
    /// default routes and Fake-IP (198.18.0.0/15) DNS hijacking without modifying Clash.
    /// </summary>
    internal static class PhysicalBypass
    {
        private const SocketOptionName IpUnicastIf = (SocketOptionName)31; // IPPROTO_IP / IP_UNICAST_IF (network byte order)
        private static readonly IPEndPoint[] PublicDnsServers = {
            new IPEndPoint(IPAddress.Parse("223.5.5.5"), 53),
            new IPEndPoint(IPAddress.Parse("119.29.29.29"), 53)
        };
        private static readonly ConcurrentDictionary<string, Tuple<IPAddress, DateTime>> DnsCache =
            new ConcurrentDictionary<string, Tuple<IPAddress, DateTime>>(StringComparer.OrdinalIgnoreCase);

        internal static bool IsClashFakeIpv4(IPAddress ip)
        {
            if (ip == null || ip.AddressFamily != AddressFamily.InterNetwork) return false;
            byte[] b = ip.GetAddressBytes();
            return b.Length == 4 && b[0] == 198 && (b[1] == 18 || b[1] == 19);
        }

        internal static bool TryGetPrimaryPhysicalIPv4(out IPAddress physIp, out int ifIndex)
        {
            physIp = null;
            ifIndex = 0;
            try
            {
                var preferred = LanNetwork.PreferredLanAddresses();
                IPAddress target = preferred != null && preferred.Count > 0 ? IPAddress.Parse(preferred[0].Value) : null;
                foreach (var nic in NetworkInterface.GetAllNetworkInterfaces())
                {
                    if (nic.OperationalStatus != OperationalStatus.Up) continue;
                    if (nic.NetworkInterfaceType == NetworkInterfaceType.Loopback) continue;
                    string n = ((nic.Name ?? "") + " " + (nic.Description ?? "")).ToLowerInvariant();
                    if (n.Contains("clash") || n.Contains("mihomo") || n.Contains("wintun") || n.Contains("tailscale") ||
                        n.Contains("wireguard") || n.Contains("hyper-v") || n.Contains("vmware") || n.Contains("virtual") ||
                        n == "meta" || n.StartsWith("meta ")) continue;
                    var props = nic.GetIPProperties();
                    var v4Props = props.GetIPv4Properties();
                    if (v4Props == null || v4Props.Index <= 0) continue;
                    foreach (var ua in props.UnicastAddresses)
                    {
                        var addr = ua.Address;
                        if (addr.AddressFamily != AddressFamily.InterNetwork) continue;
                        if (IPAddress.IsLoopback(addr) || IsClashFakeIpv4(addr)) continue;
                        byte[] b = addr.GetAddressBytes();
                        if (b[0] == 169 && b[1] == 254) continue;
                        if (b[0] == 100 && (b[1] & 0xC0) == 64) continue;
                        if (target != null && addr.Equals(target))
                        {
                            physIp = addr;
                            ifIndex = v4Props.Index;
                            return true;
                        }
                        if (physIp == null)
                        {
                            physIp = addr;
                            ifIndex = v4Props.Index;
                        }
                    }
                }
            }
            catch { }
            return physIp != null && ifIndex > 0;
        }

        internal static bool ApplyPhysicalUnicastIf(Socket sock, out IPAddress boundIp)
        {
            boundIp = null;
            if (sock == null) return false;
            IPAddress phys;
            int ifIdx;
            if (!TryGetPrimaryPhysicalIPv4(out phys, out ifIdx)) return false;
            try
            {
                int optNetOrder = IPAddress.HostToNetworkOrder(ifIdx);
                sock.SetSocketOption(SocketOptionLevel.IP, IpUnicastIf, optNetOrder);
                boundIp = phys;
                return true;
            }
            catch
            {
                return false;
            }
        }

        internal static UdpClient CreatePhysicalUdpClient()
        {
            IPAddress phys;
            int ifIdx;
            if (TryGetPrimaryPhysicalIPv4(out phys, out ifIdx))
            {
                try
                {
                    var udp = new UdpClient(AddressFamily.InterNetwork);
                    int optNetOrder = IPAddress.HostToNetworkOrder(ifIdx);
                    udp.Client.SetSocketOption(SocketOptionLevel.IP, IpUnicastIf, optNetOrder);
                    udp.Client.Bind(new IPEndPoint(phys, 0));
                    return udp;
                }
                catch { }
            }
            return new UdpClient(AddressFamily.InterNetwork);
        }

        internal static TcpClient ConnectPhysicalTcp(string host, int port, int timeoutMs)
        {
            IPAddress target = ResolveIPv4Physical(host, Math.Min(950, Math.Max(400, timeoutMs)));
            if (target == null) return null;
            var tcp = new TcpClient(AddressFamily.InterNetwork);
            try
            {
                tcp.NoDelay = true;
                IPAddress phys;
                if (ApplyPhysicalUnicastIf(tcp.Client, out phys))
                {
                    try { tcp.Client.Bind(new IPEndPoint(phys, 0)); } catch { }
                }
                if (!tcp.ConnectAsync(target, port).Wait(Math.Max(300, timeoutMs)) || !tcp.Connected)
                {
                    tcp.Close();
                    return null;
                }
                return tcp;
            }
            catch
            {
                try { tcp.Close(); } catch { }
                return null;
            }
        }

        internal static IPAddress ResolveIPv4Physical(string host, int timeoutMs = 950)
        {
            string clean = (host ?? "").Trim().Trim('[', ']');
            if (clean.Length == 0) return null;
            IPAddress literal;
            if (IPAddress.TryParse(clean, out literal))
            {
                if (literal.AddressFamily == AddressFamily.InterNetwork && !IsClashFakeIpv4(literal))
                    return literal;
                return null;
            }
            if (String.Equals(clean, "localhost", StringComparison.OrdinalIgnoreCase))
                return IPAddress.Loopback;

            Tuple<IPAddress, DateTime> cached;
            if (DnsCache.TryGetValue(clean, out cached) && DateTime.UtcNow < cached.Item2)
                return cached.Item1;

            // Fast path 1: physical UDP/53 (short 350ms probe; instant ~25ms when port 53 isn't hijacked).
            try
            {
                int udpTimeout = Math.Min(350, Math.Max(200, timeoutMs));
                ushort txId = (ushort)(Guid.NewGuid().GetHashCode() & 0xFFFF);
                byte[] query = BuildDnsQueryA(txId, clean);
                if (query != null)
                {
                    using (var udp = CreatePhysicalUdpClient())
                    {
                        udp.Client.ReceiveTimeout = udpTimeout;
                        foreach (var srv in PublicDnsServers)
                        {
                            try { udp.Send(query, query.Length, srv); } catch { }
                        }
                        var deadline = DateTime.UtcNow.AddMilliseconds(udpTimeout);
                        while (DateTime.UtcNow < deadline)
                        {
                            try
                            {
                                var from = new IPEndPoint(IPAddress.Any, 0);
                                byte[] rx = udp.Receive(ref from);
                                IPAddress ans = ParseDnsResponseA(rx, txId);
                                if (ans != null)
                                {
                                    DnsCache[clean] = Tuple.Create(ans, DateTime.UtcNow.AddMinutes(10));
                                    return ans;
                                }
                            }
                            catch { break; }
                        }
                    }
                }
            }
            catch { }

            // Fast path 2: Physical DoH over TCP/443 (Alibaba 223.5.5.5 & Tencent 1.12.12.12).
            // Completely immune to Clash/Mihomo TUN `dns-hijack: any:53` and ISP port-53 blocking!
            IPAddress dohAns = ResolveIPv4ViaPhysicalDoH(clean, Math.Max(1800, timeoutMs));
            if (dohAns != null)
            {
                DnsCache[clean] = Tuple.Create(dohAns, DateTime.UtcNow.AddMinutes(10));
                return dohAns;
            }

            try
            {
                foreach (var ip in Dns.GetHostAddresses(clean))
                {
                    if (ip.AddressFamily == AddressFamily.InterNetwork && !IsClashFakeIpv4(ip))
                        return ip;
                }
            }
            catch { }
            return null;
        }

        private static readonly string[] PublicDoHServers = { "223.5.5.5", "1.12.12.12" };

        private static IPAddress ResolveIPv4ViaPhysicalDoH(string host, int timeoutMs)
        {
            string safeHost = Uri.EscapeDataString(host);
            int perServerMs = Math.Max(1200, Math.Min(2500, timeoutMs));
            foreach (string dohIpStr in PublicDoHServers)
            {
                IPAddress dohIp;
                if (!IPAddress.TryParse(dohIpStr, out dohIp)) continue;
                var tcp = new TcpClient(AddressFamily.InterNetwork);
                try
                {
                    tcp.NoDelay = true;
                    IPAddress phys;
                    if (ApplyPhysicalUnicastIf(tcp.Client, out phys))
                    {
                        try { tcp.Client.Bind(new IPEndPoint(phys, 0)); } catch { }
                    }
                    if (!tcp.ConnectAsync(dohIp, 443).Wait(perServerMs) || !tcp.Connected)
                        continue;
                    tcp.ReceiveTimeout = perServerMs;
                    tcp.SendTimeout = perServerMs;
                    using (var ssl = new SslStream(tcp.GetStream(), false))
                    {
                        ssl.ReadTimeout = perServerMs;
                        ssl.WriteTimeout = perServerMs;
                        ssl.AuthenticateAsClient(dohIpStr);
                        string req = "GET /resolve?name=" + safeHost + "&type=1 HTTP/1.1\r\n" +
                            "Host: " + dohIpStr + "\r\nAccept: application/dns-json\r\nAccept-Encoding: identity\r\nConnection: close\r\n\r\n";
                        byte[] rawReq = Encoding.ASCII.GetBytes(req);
                        ssl.Write(rawReq, 0, rawReq.Length);
                        ssl.Flush();
                        byte[] leftover;
                        string headBlock = ReadHttpHeaderBlock(ssl, out leftover);
                        int status;
                        Dictionary<string, string> hdrs;
                        ParseHttpHeaderBlock(headBlock, out status, out hdrs);
                        if (status != 200) continue;
                        byte[] bodyBytes = ReadHttpBodyBytes(ssl, leftover, hdrs, 65536);
                        string json = Encoding.UTF8.GetString(bodyBytes);
                        IPAddress parsed = ExtractFirstIpv4FromDoHJson(json);
                        if (parsed != null) return parsed;
                    }
                }
                catch { }
                finally
                {
                    try { tcp.Close(); } catch { }
                }
            }
            return null;
        }

        private static IPAddress ExtractFirstIpv4FromDoHJson(string json)
        {
            if (String.IsNullOrEmpty(json)) return null;
            int idx = json.IndexOf("\"Answer\"", StringComparison.OrdinalIgnoreCase);
            if (idx < 0) return null;
            int pos = idx;
            while (pos < json.Length)
            {
                int dIdx = json.IndexOf("\"data\"", pos, StringComparison.OrdinalIgnoreCase);
                if (dIdx < 0) break;
                int colon = json.IndexOf(':', dIdx + 6);
                if (colon < 0) break;
                int q1 = json.IndexOf('"', colon + 1);
                if (q1 < 0) break;
                int q2 = json.IndexOf('"', q1 + 1);
                if (q2 < 0) break;
                string cand = json.Substring(q1 + 1, q2 - q1 - 1).Trim();
                IPAddress ip;
                if (IPAddress.TryParse(cand, out ip) &&
                    ip.AddressFamily == AddressFamily.InterNetwork &&
                    !IPAddress.IsLoopback(ip) &&
                    !IsClashFakeIpv4(ip))
                {
                    return ip;
                }
                pos = q2 + 1;
            }
            return null;
        }

        private static byte[] BuildDnsQueryA(ushort txId, string host)
        {
            string[] labels = host.TrimEnd('.').Split('.');
            if (labels.Length == 0) return null;
            int total = 12 + 1 + 4;
            foreach (var lbl in labels)
            {
                if (lbl.Length == 0 || lbl.Length > 63) return null;
                total += 1 + lbl.Length;
            }
            byte[] buf = new byte[total];
            buf[0] = (byte)(txId >> 8);
            buf[1] = (byte)(txId & 0xFF);
            buf[2] = 0x01; // RD=1
            buf[5] = 0x01; // QDCOUNT=1
            int off = 12;
            foreach (var lbl in labels)
            {
                byte[] raw = Encoding.ASCII.GetBytes(lbl);
                buf[off++] = (byte)raw.Length;
                Buffer.BlockCopy(raw, 0, buf, off, raw.Length);
                off += raw.Length;
            }
            buf[off++] = 0;
            buf[off++] = 0; buf[off++] = 1; // QTYPE=A
            buf[off++] = 0; buf[off++] = 1; // QCLASS=IN
            return buf;
        }

        private static int SkipDnsName(byte[] pkt, int off)
        {
            while (off < pkt.Length)
            {
                byte l = pkt[off];
                if (l == 0) return off + 1;
                if ((l & 0xC0) == 0xC0) return off + 2 <= pkt.Length ? off + 2 : -1;
                if ((l & 0xC0) != 0) return -1;
                off += 1 + l;
            }
            return -1;
        }

        private static IPAddress ParseDnsResponseA(byte[] pkt, ushort expectedTx)
        {
            if (pkt == null || pkt.Length < 12) return null;
            ushort tx = (ushort)((pkt[0] << 8) | pkt[1]);
            if (tx != expectedTx) return null;
            ushort flags = (ushort)((pkt[2] << 8) | pkt[3]);
            if ((flags & 0x8000) == 0 || (flags & 0x000F) != 0) return null;
            int qd = (pkt[4] << 8) | pkt[5];
            int an = (pkt[6] << 8) | pkt[7];
            int off = 12;
            for (int i = 0; i < qd; i++)
            {
                off = SkipDnsName(pkt, off);
                if (off < 0 || off + 4 > pkt.Length) return null;
                off += 4;
            }
            for (int i = 0; i < an; i++)
            {
                off = SkipDnsName(pkt, off);
                if (off < 0 || off + 10 > pkt.Length) return null;
                int rrType = (pkt[off] << 8) | pkt[off + 1];
                int rrClass = (pkt[off + 2] << 8) | pkt[off + 3];
                int rdLen = (pkt[off + 8] << 8) | pkt[off + 9];
                off += 10;
                if (off + rdLen > pkt.Length) return null;
                if (rrType == 1 && rrClass == 1 && rdLen == 4)
                {
                    var ip = new IPAddress(new byte[] { pkt[off], pkt[off + 1], pkt[off + 2], pkt[off + 3] });
                    if (!IPAddress.IsLoopback(ip) && !IsClashFakeIpv4(ip))
                        return ip;
                }
                off += rdLen;
            }
            return null;
        }

        internal static bool IsLoopbackUri(Uri uri)
        {
            if (uri == null) return false;
            string h = (uri.Host ?? "").Trim().Trim('[', ']');
            if (String.Equals(h, "localhost", StringComparison.OrdinalIgnoreCase)) return true;
            IPAddress ip;
            return IPAddress.TryParse(h, out ip) && IPAddress.IsLoopback(ip);
        }

        internal sealed class PhysicalHttpResponse
        {
            internal int StatusCode;
            internal byte[] Body = new byte[0];
            internal Dictionary<string, string> Headers = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        }

        internal sealed class PhysicalHttpStreamResponse : IDisposable
        {
            internal int StatusCode;
            internal long ContentLength = -1;
            internal Stream BodyStream;
            private readonly TcpClient tcp;
            private readonly Stream transport;

            internal PhysicalHttpStreamResponse(int statusCode, long contentLength, Stream bodyStream, TcpClient tcpClient, Stream transportStream)
            {
                StatusCode = statusCode;
                ContentLength = contentLength;
                BodyStream = bodyStream;
                tcp = tcpClient;
                transport = transportStream;
            }

            public void Dispose()
            {
                try { if (BodyStream != null && !ReferenceEquals(BodyStream, transport)) BodyStream.Dispose(); } catch { }
                try { if (transport != null) transport.Dispose(); } catch { }
                try { if (tcp != null) tcp.Close(); } catch { }
            }
        }

        private static Stream OpenPhysicalTransport(Uri uri, int timeoutMs, out TcpClient tcp)
        {
            tcp = null;
            if (uri == null || IsLoopbackUri(uri)) return null;
            int port = uri.Port > 0 ? uri.Port : (uri.Scheme == "https" || uri.Scheme == "wss" ? 443 : 80);
            tcp = ConnectPhysicalTcp(uri.Host, port, timeoutMs);
            if (tcp == null) return null;
            try
            {
                tcp.ReceiveTimeout = timeoutMs;
                tcp.SendTimeout = timeoutMs;
                Stream ns = tcp.GetStream();
                ns.ReadTimeout = timeoutMs;
                ns.WriteTimeout = timeoutMs;
                if (String.Equals(uri.Scheme, "https", StringComparison.OrdinalIgnoreCase) ||
                    String.Equals(uri.Scheme, "wss", StringComparison.OrdinalIgnoreCase))
                {
                    var ssl = new SslStream(ns, false);
                    ssl.AuthenticateAsClient(uri.Host);
                    ssl.ReadTimeout = timeoutMs;
                    ssl.WriteTimeout = timeoutMs;
                    return ssl;
                }
                return ns;
            }
            catch
            {
                try { tcp.Close(); } catch { }
                tcp = null;
                return null;
            }
        }

        private static string ReadHttpHeaderBlock(Stream stream, out byte[] leftover)
        {
            using (var ms = new MemoryStream())
            {
                byte[] buf = new byte[4096];
                while (ms.Length < 65536)
                {
                    int n = stream.Read(buf, 0, buf.Length);
                    if (n <= 0) throw new EndOfStreamException("Connection closed during HTTP headers");
                    ms.Write(buf, 0, n);
                    byte[] arr = ms.ToArray();
                    int endIdx = FindHeaderTerminator(arr);
                    if (endIdx >= 0)
                    {
                        int bodyStart = endIdx + 4;
                        leftover = new byte[arr.Length - bodyStart];
                        if (leftover.Length > 0) Buffer.BlockCopy(arr, bodyStart, leftover, 0, leftover.Length);
                        return Encoding.ASCII.GetString(arr, 0, endIdx);
                    }
                }
                throw new InvalidDataException("HTTP headers too large");
            }
        }

        private static int FindHeaderTerminator(byte[] buf)
        {
            for (int i = 0; i <= buf.Length - 4; i++)
            {
                if (buf[i] == '\r' && buf[i + 1] == '\n' && buf[i + 2] == '\r' && buf[i + 3] == '\n')
                    return i;
            }
            return -1;
        }

        private static void ParseHttpHeaderBlock(string block, out int statusCode, out Dictionary<string, string> headers)
        {
            headers = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
            statusCode = 0;
            string[] lines = block.Split(new[] { "\r\n" }, StringSplitOptions.None);
            if (lines.Length == 0) throw new InvalidDataException("Empty HTTP response");
            string[] statusParts = lines[0].Split(new[] { ' ' }, StringSplitOptions.RemoveEmptyEntries);
            if (statusParts.Length < 2 || !Int32.TryParse(statusParts[1], out statusCode))
                throw new InvalidDataException("Invalid HTTP status line: " + lines[0]);
            for (int i = 1; i < lines.Length; i++)
            {
                int colon = lines[i].IndexOf(':');
                if (colon <= 0) continue;
                string k = lines[i].Substring(0, colon).Trim();
                string v = lines[i].Substring(colon + 1).Trim();
                headers[k] = v;
            }
        }

        private sealed class PrefixedStream : Stream
        {
            private readonly Stream inner;
            private readonly byte[] prefix;
            private int pos;
            private long remaining;

            internal PrefixedStream(Stream innerStream, byte[] initialBytes, long contentLength)
            {
                inner = innerStream;
                prefix = initialBytes ?? new byte[0];
                remaining = contentLength;
            }

            public override bool CanRead { get { return true; } }
            public override bool CanSeek { get { return false; } }
            public override bool CanWrite { get { return false; } }
            public override long Length { get { throw new NotSupportedException(); } }
            public override long Position { get { throw new NotSupportedException(); } set { throw new NotSupportedException(); } }
            public override void Flush() { }
            public override long Seek(long offset, SeekOrigin origin) { throw new NotSupportedException(); }
            public override void SetLength(long value) { throw new NotSupportedException(); }
            public override void Write(byte[] buffer, int offset, int count) { throw new NotSupportedException(); }

            public override int Read(byte[] buffer, int offset, int count)
            {
                if (remaining == 0) return 0;
                int allowed = remaining > 0 ? (int)Math.Min(count, remaining) : count;
                if (pos < prefix.Length)
                {
                    int take = Math.Min(allowed, prefix.Length - pos);
                    Buffer.BlockCopy(prefix, pos, buffer, offset, take);
                    pos += take;
                    if (remaining > 0) remaining -= take;
                    return take;
                }
                int n = inner.Read(buffer, offset, allowed);
                if (n > 0 && remaining > 0) remaining -= n;
                return n;
            }
        }

        private static byte[] ReadHttpBodyBytes(Stream stream, byte[] leftover, Dictionary<string, string> headers, int maxBytes)
        {
            string te;
            if (headers.TryGetValue("Transfer-Encoding", out te) && te.IndexOf("chunked", StringComparison.OrdinalIgnoreCase) >= 0)
            {
                using (var src = new PrefixedStream(stream, leftover, -1))
                using (var dst = new MemoryStream())
                {
                    while (true)
                    {
                        string sizeLine = ReadAsciiLine(src, 128);
                        if (sizeLine == null) break;
                        int semi = sizeLine.IndexOf(';');
                        if (semi >= 0) sizeLine = sizeLine.Substring(0, semi);
                        int chunkLen = Convert.ToInt32(sizeLine.Trim(), 16);
                        if (chunkLen == 0) break;
                        if (dst.Length + chunkLen > maxBytes) throw new InvalidDataException("Chunked response too large");
                        byte[] chunk = new byte[chunkLen];
                        ReadExactBytes(src, chunk, 0, chunkLen);
                        dst.Write(chunk, 0, chunkLen);
                        ReadAsciiLine(src, 16); // trailing CRLF
                    }
                    return dst.ToArray();
                }
            }

            long contentLen = -1;
            string clStr;
            if (headers.TryGetValue("Content-Length", out clStr))
                Int64.TryParse(clStr.Trim(), out contentLen);
            if (contentLen > maxBytes) throw new InvalidDataException("HTTP body exceeds limit");

            using (var src = new PrefixedStream(stream, leftover, contentLen))
            using (var dst = new MemoryStream())
            {
                byte[] buf = new byte[16384];
                int n;
                while ((n = src.Read(buf, 0, buf.Length)) > 0)
                {
                    if (dst.Length + n > maxBytes) throw new InvalidDataException("HTTP body exceeds limit");
                    dst.Write(buf, 0, n);
                }
                return dst.ToArray();
            }
        }

        private static string ReadAsciiLine(Stream s, int maxLen)
        {
            var sb = new StringBuilder();
            while (sb.Length < maxLen)
            {
                int b = s.ReadByte();
                if (b < 0) return sb.Length > 0 ? sb.ToString() : null;
                if (b == '\n') break;
                if (b != '\r') sb.Append((char)b);
            }
            return sb.ToString();
        }

        private static void ReadExactBytes(Stream s, byte[] buf, int offset, int count)
        {
            int got = 0;
            while (got < count)
            {
                int n = s.Read(buf, offset + got, count - got);
                if (n <= 0) throw new EndOfStreamException("Unexpected EOF");
                got += n;
            }
        }

        private static string FormatHostHeader(Uri uri)
        {
            bool defPort = (uri.Scheme == "https" && uri.Port == 443) || (uri.Scheme == "http" && uri.Port == 80) ||
                (uri.Scheme == "wss" && uri.Port == 443) || (uri.Scheme == "ws" && uri.Port == 80) || uri.Port <= 0;
            return defPort ? uri.Host : (uri.Host + ":" + uri.Port);
        }

        /// <summary>
        /// Performs an HTTP/1.1 request over a physical-NIC pinned TCP+TLS socket (IP_UNICAST_IF +
        /// physical UDP/53 DNS), bypassing Clash/Mihomo TUN routes and Fake-IP hijacking.
        /// Returns null for loopback URIs or if physical TCP could not connect (allowing fallback).
        /// </summary>
        internal static PhysicalHttpResponse SendPhysicalHttp(string method, string url, Dictionary<string, string> headers, byte[] body, int timeoutMs = 15000)
        {
            Uri uri;
            if (!Uri.TryCreate(url, UriKind.Absolute, out uri) || IsLoopbackUri(uri)) return null;
            TcpClient tcp;
            Stream transport = OpenPhysicalTransport(uri, timeoutMs, out tcp);
            if (transport == null) return null;
            try
            {
                var req = new StringBuilder();
                req.Append(method).Append(' ').Append(uri.PathAndQuery).Append(" HTTP/1.1\r\n");
                req.Append("Host: ").Append(FormatHostHeader(uri)).Append("\r\n");
                req.Append("Accept-Encoding: identity\r\n");
                req.Append("Connection: close\r\n");
                if (headers != null)
                {
                    foreach (var kv in headers)
                    {
                        if (!String.IsNullOrEmpty(kv.Key) && kv.Value != null)
                            req.Append(kv.Key).Append(": ").Append(kv.Value).Append("\r\n");
                    }
                }
                if (body != null)
                    req.Append("Content-Length: ").Append(body.Length).Append("\r\n");
                req.Append("\r\n");

                byte[] headBytes = Encoding.ASCII.GetBytes(req.ToString());
                transport.Write(headBytes, 0, headBytes.Length);
                if (body != null && body.Length > 0)
                    transport.Write(body, 0, body.Length);
                transport.Flush();

                byte[] leftover;
                string headBlock = ReadHttpHeaderBlock(transport, out leftover);
                int statusCode;
                Dictionary<string, string> respHeaders;
                ParseHttpHeaderBlock(headBlock, out statusCode, out respHeaders);
                byte[] respBody = ReadHttpBodyBytes(transport, leftover, respHeaders, 8 * 1024 * 1024);
                return new PhysicalHttpResponse { StatusCode = statusCode, Body = respBody, Headers = respHeaders };
            }
            catch
            {
                return null;
            }
            finally
            {
                try { transport.Dispose(); } catch { }
                try { if (tcp != null) tcp.Close(); } catch { }
            }
        }

        internal static PhysicalHttpStreamResponse OpenPhysicalHttpDownload(string url, Dictionary<string, string> headers, int timeoutMs = 30000)
        {
            Uri uri;
            if (!Uri.TryCreate(url, UriKind.Absolute, out uri) || IsLoopbackUri(uri)) return null;
            TcpClient tcp;
            Stream transport = OpenPhysicalTransport(uri, timeoutMs, out tcp);
            if (transport == null) return null;
            try
            {
                var req = new StringBuilder();
                req.Append("GET ").Append(uri.PathAndQuery).Append(" HTTP/1.1\r\n");
                req.Append("Host: ").Append(FormatHostHeader(uri)).Append("\r\n");
                req.Append("Accept-Encoding: identity\r\n");
                req.Append("Connection: close\r\n");
                if (headers != null)
                {
                    foreach (var kv in headers)
                    {
                        if (!String.IsNullOrEmpty(kv.Key) && kv.Value != null)
                            req.Append(kv.Key).Append(": ").Append(kv.Value).Append("\r\n");
                    }
                }
                req.Append("\r\n");
                byte[] headBytes = Encoding.ASCII.GetBytes(req.ToString());
                transport.Write(headBytes, 0, headBytes.Length);
                transport.Flush();

                byte[] leftover;
                string headBlock = ReadHttpHeaderBlock(transport, out leftover);
                int statusCode;
                Dictionary<string, string> respHeaders;
                ParseHttpHeaderBlock(headBlock, out statusCode, out respHeaders);
                string te;
                if (respHeaders.TryGetValue("Transfer-Encoding", out te) && te.IndexOf("chunked", StringComparison.OrdinalIgnoreCase) >= 0)
                {
                    // Chunked downloads fall back cleanly to HttpWebRequest
                    try { transport.Dispose(); } catch { }
                    try { tcp.Close(); } catch { }
                    return null;
                }
                long contentLen = -1;
                string clStr;
                if (respHeaders.TryGetValue("Content-Length", out clStr))
                    Int64.TryParse(clStr.Trim(), out contentLen);
                transport.ReadTimeout = 120000;
                return new PhysicalHttpStreamResponse(statusCode, contentLen, new PrefixedStream(transport, leftover, contentLen), tcp, transport);
            }
            catch
            {
                try { transport.Dispose(); } catch { }
                try { if (tcp != null) tcp.Close(); } catch { }
                return null;
            }
        }

        internal interface IRelayWebSocket : IDisposable
        {
            bool IsOpen { get; }
            void SendText(string text, CancellationToken token);
            string ReceiveText(CancellationToken token, int maxBytes = 16384);
            void SendBinary(byte[] payload, CancellationToken token);
            byte[] ReceiveBinary(CancellationToken token, int maxBytes);
            void SendPing(CancellationToken token);
        }

        internal sealed class ManagedRelayWebSocket : IRelayWebSocket
        {
            private readonly ClientWebSocket ws;
            internal ManagedRelayWebSocket(ClientWebSocket socket) { ws = socket; }
            public bool IsOpen { get { return ws != null && ws.State == WebSocketState.Open; } }

            public void SendText(string text, CancellationToken token)
            {
                byte[] data = Encoding.UTF8.GetBytes(text);
                ws.SendAsync(new ArraySegment<byte>(data), WebSocketMessageType.Text, true, token).GetAwaiter().GetResult();
            }

            public string ReceiveText(CancellationToken token, int maxBytes = 16384)
            {
                using (var ms = new MemoryStream())
                {
                    byte[] buf = new byte[4096];
                    while (true)
                    {
                        var res = ws.ReceiveAsync(new ArraySegment<byte>(buf), token).GetAwaiter().GetResult();
                        if (res.MessageType == WebSocketMessageType.Close) return null;
                        if (res.MessageType != WebSocketMessageType.Text) throw new InvalidDataException("Expected text WS frame");
                        if (ms.Length + res.Count > maxBytes) throw new InvalidDataException("Control frame too large");
                        ms.Write(buf, 0, res.Count);
                        if (res.EndOfMessage) return Encoding.UTF8.GetString(ms.ToArray());
                    }
                }
            }

            public void SendBinary(byte[] payload, CancellationToken token)
            {
                ws.SendAsync(new ArraySegment<byte>(payload), WebSocketMessageType.Binary, true, token).GetAwaiter().GetResult();
            }

            public byte[] ReceiveBinary(CancellationToken token, int maxBytes)
            {
                using (var ms = new MemoryStream())
                {
                    byte[] chunk = new byte[16384];
                    while (true)
                    {
                        var res = ws.ReceiveAsync(new ArraySegment<byte>(chunk), token).GetAwaiter().GetResult();
                        if (res.MessageType == WebSocketMessageType.Close) return null;
                        if (res.MessageType != WebSocketMessageType.Binary) throw new InvalidDataException("Expected binary WS frame");
                        if (ms.Length + res.Count > maxBytes) throw new InvalidDataException("Oversized WS frame");
                        ms.Write(chunk, 0, res.Count);
                        if (res.EndOfMessage) return ms.ToArray();
                    }
                }
            }

            public void SendPing(CancellationToken token)
            {
                // ClientWebSocket handles protocol-level keepalive pings automatically; caller also sends JSON ping.
            }

            public void Dispose()
            {
                try
                {
                    if (ws.State == WebSocketState.Open)
                        ws.CloseOutputAsync(WebSocketCloseStatus.NormalClosure, "", CancellationToken.None).Wait(500);
                }
                catch { }
                try { ws.Dispose(); } catch { }
            }
        }

        /// <summary>
        /// Minimal RFC 6455 client WebSocket over PhysicalBypass.ConnectPhysicalTcp + SslStream so
        /// configured WSS relay endpoints bypass Clash/Mihomo TUN default routes at kernel level.
        /// </summary>
        internal sealed class PhysicalWebSocket : IRelayWebSocket
        {
            private readonly TcpClient tcp;
            private readonly Stream stream;
            private readonly Stream readStream;
            private readonly object writeGate = new object();
            private readonly RNGCryptoServiceProvider rng = new RNGCryptoServiceProvider();
            private volatile bool open = true;

            private PhysicalWebSocket(TcpClient tcpClient, Stream transport, byte[] leftover)
            {
                tcp = tcpClient;
                stream = transport;
                readStream = leftover != null && leftover.Length > 0 ? (Stream)new PrefixedStream(transport, leftover, -1) : transport;
            }

            public bool IsOpen { get { return open && tcp.Connected; } }

            internal static PhysicalWebSocket Connect(Uri uri, int timeoutMs, CancellationToken token)
            {
                if (uri == null || IsLoopbackUri(uri)) return null;
                TcpClient tcp;
                Stream transport = OpenPhysicalTransport(uri, timeoutMs, out tcp);
                if (transport == null) return null;
                try
                {
                    byte[] keyRaw = new byte[16];
                    using (var r = new RNGCryptoServiceProvider()) r.GetBytes(keyRaw);
                    string wsKey = Convert.ToBase64String(keyRaw);

                    var req = new StringBuilder();
                    req.Append("GET ").Append(uri.PathAndQuery).Append(" HTTP/1.1\r\n");
                    req.Append("Host: ").Append(FormatHostHeader(uri)).Append("\r\n");
                    req.Append("Upgrade: websocket\r\n");
                    req.Append("Connection: Upgrade\r\n");
                    req.Append("Sec-WebSocket-Key: ").Append(wsKey).Append("\r\n");
                    req.Append("Sec-WebSocket-Version: 13\r\n\r\n");
                    byte[] reqBytes = Encoding.ASCII.GetBytes(req.ToString());
                    transport.Write(reqBytes, 0, reqBytes.Length);
                    transport.Flush();

                    byte[] leftover;
                    string headBlock = ReadHttpHeaderBlock(transport, out leftover);
                    int statusCode;
                    Dictionary<string, string> headers;
                    ParseHttpHeaderBlock(headBlock, out statusCode, out headers);
                    if (statusCode != 101)
                        throw new IOException("WebSocket upgrade failed with HTTP " + statusCode);

                    string expectedAccept;
                    using (var sha1 = SHA1.Create())
                        expectedAccept = Convert.ToBase64String(sha1.ComputeHash(Encoding.ASCII.GetBytes(wsKey + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11")));
                    string actualAccept;
                    if (!headers.TryGetValue("Sec-WebSocket-Accept", out actualAccept) ||
                        !String.Equals(actualAccept.Trim(), expectedAccept, StringComparison.Ordinal))
                        throw new IOException("Invalid Sec-WebSocket-Accept");

                    // Clear handshake timeout so long-lived control/data streams block cleanly until closed or cancelled.
                    tcp.ReceiveTimeout = 0;
                    tcp.SendTimeout = 15000;
                    transport.ReadTimeout = Timeout.Infinite;
                    transport.WriteTimeout = 15000;
                    return new PhysicalWebSocket(tcp, transport, leftover);
                }
                catch
                {
                    try { transport.Dispose(); } catch { }
                    try { tcp.Close(); } catch { }
                    return null;
                }
            }

            private void SendFrameRaw(byte opcode, byte[] payload)
            {
                if (payload == null) payload = new byte[0];
                int len = payload.Length;
                int headerLen = 2 + (len < 126 ? 0 : (len <= 65535 ? 2 : 8)) + 4;
                byte[] frame = new byte[headerLen + len];
                frame[0] = (byte)(0x80 | (opcode & 0x0F));
                int off = 2;
                if (len < 126)
                {
                    frame[1] = (byte)(0x80 | len);
                }
                else if (len <= 65535)
                {
                    frame[1] = (byte)(0x80 | 126);
                    frame[2] = (byte)(len >> 8);
                    frame[3] = (byte)(len & 0xFF);
                    off = 4;
                }
                else
                {
                    frame[1] = (byte)(0x80 | 127);
                    ulong ulen = (ulong)len;
                    for (int i = 0; i < 8; i++) frame[2 + i] = (byte)((ulen >> (56 - i * 8)) & 0xFF);
                    off = 10;
                }
                byte[] mask = new byte[4];
                lock (writeGate)
                {
                    if (!open) throw new IOException("PhysicalWebSocket closed");
                    rng.GetBytes(mask);
                    Buffer.BlockCopy(mask, 0, frame, off, 4);
                    off += 4;
                    for (int i = 0; i < len; i++) frame[off + i] = (byte)(payload[i] ^ mask[i & 3]);
                    stream.Write(frame, 0, frame.Length);
                    stream.Flush();
                }
            }

            private bool ReadMessage(byte expectedOpcode, int maxBytes, CancellationToken token, out byte[] message)
            {
                message = null;
                using (token.Register(() => Dispose()))
                using (var ms = new MemoryStream())
                {
                    bool started = false;
                    byte[] hdr = new byte[2];
                    while (true)
                    {
                        try { ReadExactBytes(readStream, hdr, 0, 2); }
                        catch (EndOfStreamException) { open = false; return false; }

                        bool fin = (hdr[0] & 0x80) != 0;
                        byte opcode = (byte)(hdr[0] & 0x0F);
                        bool masked = (hdr[1] & 0x80) != 0;
                        long payloadLen = hdr[1] & 0x7F;
                        if (payloadLen == 126)
                        {
                            byte[] ext = new byte[2];
                            ReadExactBytes(readStream, ext, 0, 2);
                            payloadLen = (ext[0] << 8) | ext[1];
                        }
                        else if (payloadLen == 127)
                        {
                            byte[] ext = new byte[8];
                            ReadExactBytes(readStream, ext, 0, 8);
                            payloadLen = 0;
                            for (int i = 0; i < 8; i++) payloadLen = (payloadLen << 8) | ext[i];
                        }
                        if (payloadLen < 0 || payloadLen > maxBytes + 128)
                            throw new InvalidDataException("Oversized WS frame");

                        byte[] maskKey = null;
                        if (masked)
                        {
                            maskKey = new byte[4];
                            ReadExactBytes(readStream, maskKey, 0, 4);
                        }
                        byte[] data = payloadLen > 0 ? new byte[(int)payloadLen] : new byte[0];
                        if (payloadLen > 0) ReadExactBytes(readStream, data, 0, (int)payloadLen);
                        if (masked)
                        {
                            for (int i = 0; i < data.Length; i++) data[i] = (byte)(data[i] ^ maskKey[i & 3]);
                        }

                        if (opcode == 0x8) // Close
                        {
                            open = false;
                            return false;
                        }
                        if (opcode == 0x9) // Ping -> reply Pong immediately
                        {
                            try { SendFrameRaw(0xA, data); } catch { }
                            continue;
                        }
                        if (opcode == 0xA) // Pong
                        {
                            continue;
                        }
                        if (!started)
                        {
                            if (opcode != expectedOpcode) throw new InvalidDataException("Unexpected WS opcode " + opcode);
                            started = true;
                        }
                        else if (opcode != 0x0)
                        {
                            throw new InvalidDataException("Expected WS continuation frame");
                        }
                        if (ms.Length + data.Length > maxBytes)
                            throw new InvalidDataException("WS message exceeds maxBytes");
                        if (data.Length > 0) ms.Write(data, 0, data.Length);
                        if (fin)
                        {
                            message = ms.ToArray();
                            return true;
                        }
                    }
                }
            }

            public void SendText(string text, CancellationToken token) { SendFrameRaw(0x1, Encoding.UTF8.GetBytes(text)); }
            public string ReceiveText(CancellationToken token, int maxBytes = 16384)
            {
                byte[] msg;
                return ReadMessage(0x1, maxBytes, token, out msg) ? Encoding.UTF8.GetString(msg) : null;
            }
            public void SendBinary(byte[] payload, CancellationToken token) { SendFrameRaw(0x2, payload); }
            public byte[] ReceiveBinary(CancellationToken token, int maxBytes)
            {
                byte[] msg;
                return ReadMessage(0x2, maxBytes, token, out msg) ? msg : null;
            }
            public void SendPing(CancellationToken token) { SendFrameRaw(0x9, new byte[0]); }

            public void Dispose()
            {
                if (!open) return;
                open = false;
                try { SendFrameRaw(0x8, new byte[0]); } catch { }
                try { stream.Dispose(); } catch { }
                try { tcp.Close(); } catch { }
                try { rng.Dispose(); } catch { }
            }
        }

        internal static IRelayWebSocket ConnectRelayWebSocket(Uri uri, bool tryPhysicalFirst, bool noProxy, CancellationToken token, out bool usedPhysical)
        {
            usedPhysical = false;
            if (tryPhysicalFirst && !IsLoopbackUri(uri))
            {
                var phys = PhysicalWebSocket.Connect(uri, 8000, token);
                if (phys != null)
                {
                    usedPhysical = true;
                    return phys;
                }
            }
            var cws = new ClientWebSocket();
            try
            {
                cws.Options.KeepAliveInterval = TimeSpan.FromSeconds(20);
                if (noProxy) cws.Options.Proxy = null;
                cws.ConnectAsync(uri, token).GetAwaiter().GetResult();
                return new ManagedRelayWebSocket(cws);
            }
            catch
            {
                try { cws.Dispose(); } catch { }
                throw;
            }
        }
    }
}
