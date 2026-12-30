using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Net.Sockets;
using System.Text.RegularExpressions;

namespace Pangdu.Link
{
    internal sealed class RelayServerNode
    {
        internal string Id = "";
        internal string Name = "";
        internal string Region = "";
        internal string IdServer = RelayNodePool.DefaultIdServer;
        internal string RelayServer = RelayNodePool.DefaultSgRelay;
        internal string PublicKey = RelayNodePool.DefaultPublicKey;
        internal string ControlRelayUrl = TunnelPreferences.DefaultRelayHint;
        internal bool Enabled = true;
        internal bool IsPrimary;
        internal bool BuiltIn;
        internal int LastPingMs = -1;
        internal string LastStatus = "未测速";

        internal object ToDto()
        {
            return new {
                id = Id,
                name = Name,
                region = Region,
                idServer = IdServer,
                relayServer = RelayServer,
                publicKey = PublicKey,
                controlRelayUrl = ControlRelayUrl,
                enabled = Enabled,
                isPrimary = IsPrimary,
                builtIn = BuiltIn,
                lastPingMs = LastPingMs,
                lastStatus = LastStatus
            };
        }
    }

    /// <summary>
    /// Relay & P2P server pool.
    /// Security hardening: ZERO private node IPs or legacy keys are hardcoded in client binaries.
    /// Logged-in users receive authorized nodes dynamically from Portal (/api/v1/relay/ticket):
    /// regular users see ONLY "官方中转"; admin/beta accounts dynamically receive their private pool.
    /// </summary>
    internal sealed class RelayNodePool
    {
        internal const string DefaultIdServer = "";
        internal const string DefaultSgIdServer = "";
        internal const string DefaultMyIdServer = "";
        internal const string DefaultUsIdServer = "";
        internal const string DefaultSgRelay = "";
        internal const string DefaultMyRelay = "";
        internal const string DefaultUsRelay = "";
        internal const string DefaultPublicKey = "";

        internal bool AutoFailoverOnDial = true;
        internal bool PreferIpv4Direct = true;
        internal List<RelayServerNode> Nodes = new List<RelayServerNode>();

        internal static List<RelayServerNode> CreateDefaultNodes()
        {
#if PANGDU_OPENSOURCE
            return new List<RelayServerNode>();
#else
            return new List<RelayServerNode> {
                new RelayServerNode {
                    Id = "official",
                    Name = "官方中转",
                    Region = "OFFICIAL",
                    IdServer = "",
                    RelayServer = "",
                    PublicKey = "",
                    ControlRelayUrl = TunnelPreferences.DefaultRelayHint,
                    Enabled = true,
                    IsPrimary = true,
                    BuiltIn = true,
                    LastStatus = "请先登录胖嘟邮箱账号以启用官方中转"
                }
            };
#endif
        }

        internal bool ApplyAuthorizedNodes(List<RelayServerNode> authorized)
        {
            if (authorized == null || authorized.Count == 0) return false;
            var customs = Nodes.Where(n => !n.BuiltIn).ToList();
            var curPrimary = Nodes.FirstOrDefault(n => n.IsPrimary);
            string prevPrimaryId = curPrimary != null ? curPrimary.Id : "";
            var merged = new List<RelayServerNode>();
            foreach (var n in authorized)
            {
                if (n == null) continue;
                n.BuiltIn = true;
                n.Enabled = true;
                n.IsPrimary = String.Equals(n.Id, prevPrimaryId, StringComparison.OrdinalIgnoreCase);
                merged.Add(n);
            }
            foreach (var c in customs)
            {
                c.IsPrimary = String.Equals(c.Id, prevPrimaryId, StringComparison.OrdinalIgnoreCase);
                merged.Add(c);
            }
            if (!merged.Any(n => n.IsPrimary && n.Enabled) && merged.Count > 0)
            {
                merged[0].IsPrimary = true;
                merged[0].Enabled = true;
            }
            Nodes = merged;
            return true;
        }

        internal RelayNodePool()
        {
            Nodes = CreateDefaultNodes();
        }

        internal static bool IsValidHostPort(string value)
        {
            if (String.IsNullOrWhiteSpace(value) || value.Length > 260) return false;
            int colon = value.LastIndexOf(':');
            if (colon <= 0 || colon >= value.Length - 1) return false;
            string host = value.Substring(0, colon).Trim();
            int port;
            if (!Int32.TryParse(value.Substring(colon + 1).Trim(), out port) || port < 1 || port > 65535) return false;
            return Regex.IsMatch(host, @"^[A-Za-z0-9._-]+$");
        }

        internal static bool IsValidPublicKey(string value)
        {
            string k = (value ?? "").Trim();
            return k.Length == 44 && Regex.IsMatch(k, @"^[A-Za-z0-9+/]{43}=$");
        }

        internal RelayServerNode ActivePrimary()
        {
            var hit = Nodes.FirstOrDefault(n => n.Enabled && n.IsPrimary);
            if (hit != null) return hit;
            hit = Nodes.FirstOrDefault(n => n.Enabled);
            if (hit != null) return hit;
            if (Nodes.Count == 0) Nodes = CreateDefaultNodes();
            return Nodes.Count > 0 ? Nodes[0] : null;
        }

        internal bool SetPrimary(string nodeId)
        {
            var hit = Nodes.FirstOrDefault(n => String.Equals(n.Id, nodeId, StringComparison.OrdinalIgnoreCase));
            if (hit == null) return false;
            foreach (var n in Nodes) n.IsPrimary = (n == hit);
            hit.Enabled = true;
            return true;
        }

        internal RelayServerNode AddCustom(string name, string region, string idServer, string relayServer, string publicKey, string controlRelayUrl)
        {
            string cleanName = (name ?? "").Trim();
            string cleanId = (idServer ?? "").Trim();
            string cleanRelay = (relayServer ?? "").Trim();
            string cleanKey = String.IsNullOrWhiteSpace(publicKey) ? DefaultPublicKey : publicKey.Trim();
            string cleanCtrl = String.IsNullOrWhiteSpace(controlRelayUrl)
                ? TunnelPreferences.DefaultRelayHint
                : TunnelPreferences.NormalizeRelayUrl(controlRelayUrl);

            if (cleanName.Length == 0) cleanName = "自建节点 " + (Nodes.Count + 1);
            if (!IsValidHostPort(cleanId)) throw new FormatException("P2P 信令地址格式无效，应为 host:port（如 relay.example.com:21126）");
            if (!IsValidHostPort(cleanRelay)) throw new FormatException("视频中继地址格式无效，应为 host:port（如 relay.example.com:21127）");
            if (cleanKey.Length > 0 && !IsValidPublicKey(cleanKey)) throw new FormatException("公钥格式无效，需留空或填写 44 位 Base64 公钥");

            var node = new RelayServerNode {
                Id = "custom-" + Guid.NewGuid().ToString("N").Substring(0, 6),
                Name = cleanName,
                Region = String.IsNullOrWhiteSpace(region) ? "自建" : region.Trim().ToUpperInvariant(),
                IdServer = cleanId,
                RelayServer = cleanRelay,
                PublicKey = cleanKey,
                ControlRelayUrl = cleanCtrl,
                Enabled = true,
                IsPrimary = Nodes.Count == 0,
                BuiltIn = false,
                LastStatus = "已添加（下次连接可用）"
            };
            Nodes.Add(node);
            return node;
        }

        // One-click import from `server/install.sh` QR / setup URI:
        // pangdu://setup?name=MyNode&region=CN&id=host:21116&relay=host:21117&key=...&control=https://host/pangdu-relay
        internal RelayServerNode ImportSetupUri(string setupUri, bool makePrimary = true)
        {
            string raw = (setupUri ?? "").Trim();
            if (!raw.StartsWith("pangdu://setup?", StringComparison.OrdinalIgnoreCase))
                throw new FormatException("无效的配置导入链接，应以 pangdu://setup? 开头");
            string query = raw.Substring("pangdu://setup?".Length);
            var map = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
            foreach (string part in query.Split(new[] { '&' }, StringSplitOptions.RemoveEmptyEntries))
            {
                int eq = part.IndexOf('=');
                if (eq <= 0) continue;
                string k = Uri.UnescapeDataString(part.Substring(0, eq).Replace("+", " "));
                string v = Uri.UnescapeDataString(part.Substring(eq + 1).Replace("+", " "));
                map[k] = v;
            }
            string name = map.ContainsKey("name") ? map["name"] : "自建节点";
            string region = map.ContainsKey("region") ? map["region"] : "SELF";
            string idServer = map.ContainsKey("id") ? map["id"] : "";
            string relayServer = map.ContainsKey("relay") ? map["relay"] : "";
            string pubKey = map.ContainsKey("key") ? map["key"] : "";
            string controlUrl = map.ContainsKey("control") ? map["control"] : "";
            var added = AddCustom(name, region, idServer, relayServer, pubKey, controlUrl);
            if (makePrimary) SetPrimary(added.Id);
            return added;
        }

        internal bool RemoveNode(string nodeId)
        {
            if (Nodes.Count <= 1) return false;
            int removed = Nodes.RemoveAll(n => String.Equals(n.Id, nodeId, StringComparison.OrdinalIgnoreCase));
            if (removed > 0 && !Nodes.Any(n => n.IsPrimary && n.Enabled))
                Nodes[0].IsPrimary = true;
            return removed > 0;
        }

        private static bool ReadExact(NetworkStream stream, byte[] buf, int count)
        {
            int off = 0;
            while (off < count)
            {
                int r = stream.Read(buf, off, count - off);
                if (r <= 0) return false;
                off += r;
            }
            return true;
        }

        internal static bool IsLoopbackOrPrivateHost(string hostPort)
        {
            if (String.IsNullOrWhiteSpace(hostPort)) return false;
            int idx = hostPort.LastIndexOf(':');
            string h = (idx > 0 ? hostPort.Substring(0, idx) : hostPort).Trim();
            return h == "127.0.0.1" || h.Equals("localhost", StringComparison.OrdinalIgnoreCase)
                || h.StartsWith("192.168.") || h.StartsWith("10.")
                || h.StartsWith("172.16.") || h.StartsWith("172.17.") || h.StartsWith("172.18.") || h.StartsWith("172.19.")
                || h.StartsWith("172.2") || h.StartsWith("172.30.") || h.StartsWith("172.31.");
        }

        /// <summary>
        /// Real application-layer RTT probe for PangduStream v1 signaling server (:21126 JSON ping/pong).
        /// Immune to fake 1ms TCP SYN ACKs from local Clash/Mihomo/TUN proxy adapters!
        /// </summary>
        internal static bool ProbePangduStreamSignalPing(string host, int port, out int medianRttMs, int timeoutMs = 4500)
        {
            medianRttMs = -1;
            int sigPort = port == 21127 ? 21126 : port;
            try
            {
                using (var cli = PhysicalBypass.ConnectPhysicalTcp(host, sigPort, timeoutMs))
                {
                    if (cli == null) return false;
                    cli.NoDelay = true;
                    cli.ReceiveTimeout = timeoutMs;
                    cli.SendTimeout = timeoutMs;
                    var ns = cli.GetStream();
                    var reader = new System.IO.StreamReader(ns, System.Text.Encoding.UTF8, false, 1024, true);
                    byte[] warm = System.Text.Encoding.UTF8.GetBytes("{\"type\":\"ping\",\"ts\":0}\n");
                    ns.Write(warm, 0, warm.Length);
                    ns.Flush();
                    string warmResp = reader.ReadLine();
                    if (String.IsNullOrEmpty(warmResp) || warmResp.IndexOf("pong", StringComparison.OrdinalIgnoreCase) < 0)
                        return false;

                    var samples = new List<int>(3);
                    for (int r = 1; r <= 3; r++)
                    {
                        byte[] req = System.Text.Encoding.UTF8.GetBytes("{\"type\":\"ping\",\"ts\":" + r + "}\n");
                        var sw = Stopwatch.StartNew();
                        ns.Write(req, 0, req.Length);
                        ns.Flush();
                        string line = reader.ReadLine();
                        sw.Stop();
                        if (String.IsNullOrEmpty(line) || line.IndexOf("pong", StringComparison.OrdinalIgnoreCase) < 0)
                            return false;
                        samples.Add(Math.Max(1, (int)sw.ElapsedMilliseconds));
                    }
                    samples.Sort();
                    medianRttMs = samples[1];
                    return true;
                }
            }
            catch { return false; }
        }

        /// <summary>
        /// Real end-to-end application-layer RTT probe.
        /// Uses PangduStream v1 JSON ping/pong for :21126/:21127 (or key-less) nodes, and legacy 2-peer relay echo otherwise.
        /// Immune to fake 1ms TCP SYN ACKs from local Clash/Mihomo/TUN proxy adapters!
        /// </summary>
        internal static bool ProbeRealRelayMetrics(string hostPort, string publicKey, out int medianRttMs, out int speedKbps, int timeoutMs = 4500)
        {
            medianRttMs = -1;
            speedKbps = 0;
            if (!IsValidHostPort(hostPort)) return false;
            int idx = hostPort.LastIndexOf(':');
            string host = hostPort.Substring(0, idx);
            int port = Int32.Parse(hostPort.Substring(idx + 1));
            if (port == 21126 || port == 21127 || String.IsNullOrWhiteSpace(publicKey))
            {
                return ProbePangduStreamSignalPing(host, port, out medianRttMs, timeoutMs);
            }
            string keyStr = IsValidPublicKey(publicKey) ? publicKey.Trim() : DefaultPublicKey;

            byte[] uidBytes = System.Text.Encoding.ASCII.GetBytes(Guid.NewGuid().ToString("D"));
            byte[] keyBytes = System.Text.Encoding.ASCII.GetBytes(keyStr);
            byte[] rr = new byte[2 + uidBytes.Length + 2 + keyBytes.Length];
            rr[0] = 18; rr[1] = (byte)uidBytes.Length;
            Buffer.BlockCopy(uidBytes, 0, rr, 2, uidBytes.Length);
            rr[2 + uidBytes.Length] = 50; rr[3 + uidBytes.Length] = (byte)keyBytes.Length;
            Buffer.BlockCopy(keyBytes, 0, rr, 4 + uidBytes.Length, keyBytes.Length);
            byte[] msg = new byte[3 + rr.Length];
            msg[0] = 146; msg[1] = 1; msg[2] = (byte)rr.Length;
            Buffer.BlockCopy(rr, 0, msg, 3, rr.Length);
            ushort hdr = (ushort)(msg.Length * 4 + 1);
            byte[] hello = new byte[2 + msg.Length];
            hello[0] = (byte)(hdr & 0xFF);
            hello[1] = (byte)((hdr >> 8) & 0xFF);
            Buffer.BlockCopy(msg, 0, hello, 2, msg.Length);

            try
            {
                using (var a = PhysicalBypass.ConnectPhysicalTcp(host, port, timeoutMs))
                using (var b = PhysicalBypass.ConnectPhysicalTcp(host, port, timeoutMs))
                {
                    if (a == null || b == null) return false;
                    a.NoDelay = true; b.NoDelay = true;
                    a.ReceiveTimeout = timeoutMs; a.SendTimeout = timeoutMs;
                    b.ReceiveTimeout = timeoutMs; b.SendTimeout = timeoutMs;
                    var sa = a.GetStream();
                    var sb = b.GetStream();
                    sa.Write(hello, 0, hello.Length);
                    sb.Write(hello, 0, hello.Length);

                    // Pairing sync (16B) so relay match-up latency doesn't skew steady-state RTT
                    byte[] sync = new byte[16];
                    byte[] syncIn = new byte[16];
                    sync[0] = 0x5A; sync[15] = 0xA5;
                    sa.Write(sync, 0, sync.Length);
                    if (!ReadExact(sb, syncIn, syncIn.Length) || syncIn[0] != 0x5A || syncIn[15] != 0xA5) return false;

                    // 3 steady-state 64B echo rounds -> median real application-layer RTT
                    byte[] ping = new byte[64];
                    byte[] recvB = new byte[64];
                    byte[] recvA = new byte[64];
                    var samples = new List<int>(3);
                    for (int r = 0; r < 3; r++)
                    {
                        for (int i = 0; i < 64; i++) ping[i] = (byte)(i * 3 + 7 + r);
                        var sw = Stopwatch.StartNew();
                        sa.Write(ping, 0, ping.Length);
                        if (!ReadExact(sb, recvB, 64)) return false;
                        sb.Write(recvB, 0, 64);
                        if (!ReadExact(sa, recvA, 64)) return false;
                        sw.Stop();
                        if (recvA[0] != ping[0] || recvA[63] != ping[63]) return false;
                        samples.Add(Math.Max(1, (int)sw.ElapsedMilliseconds));
                    }
                    samples.Sort();
                    medianRttMs = samples[1];

                    // Quick 32KB one-way burst to gauge real video relay bandwidth
                    try
                    {
                        const int burstSize = 32768;
                        byte[] burst = new byte[burstSize];
                        byte[] burstIn = new byte[burstSize];
                        burst[0] = 0x42; burst[burstSize - 1] = 0x24;
                        var swBw = Stopwatch.StartNew();
                        var writeTask = System.Threading.Tasks.Task.Run(() => sa.Write(burst, 0, burstSize));
                        bool okBw = ReadExact(sb, burstIn, burstSize);
                        writeTask.Wait(timeoutMs);
                        swBw.Stop();
                        if (okBw && burstIn[0] == 0x42 && burstIn[burstSize - 1] == 0x24 && swBw.ElapsedMilliseconds > 0)
                        {
                            speedKbps = (int)Math.Min(999999, (burstSize * 8L) / Math.Max(1L, swBw.ElapsedMilliseconds));
                        }
                    }
                    catch { }
                    return true;
                }
            }
            catch { return false; }
        }

        internal static int ProbeRealRelayRttMs(string hostPort, string publicKey, int timeoutMs = 4500)
        {
            int rtt, kbps;
            return ProbeRealRelayMetrics(hostPort, publicKey, out rtt, out kbps, timeoutMs) ? rtt : -1;
        }

        internal static int ProbeTcpMs(string hostPort, int timeoutMs = 2200)
        {
            return ProbeRealRelayRttMs(hostPort, DefaultPublicKey, Math.Max(timeoutMs, 3800));
        }

        /// <summary>
        /// Real STUN probe bound directly to the physical LAN IPv4 (bypassing Clash TUN) to classify NAT
        /// and verify linear port increment delta on the user's actual gateway.
        /// </summary>
        internal static string ProbeDirectNatSummary()
        {
            try
            {
                using (var udp = PhysicalBypass.CreatePhysicalUdpClient())
                {
                    udp.Client.ReceiveTimeout = 1600;
                    var mapped1 = QueryStunOnce(udp, "stun.chat.bilibili.com", 3478);
                    var mapped2 = QueryStunOnce(udp, "stun.cloudflare.com", 3478);
                    if (mapped1 == null && mapped2 == null)
                        return "UDP 直连探测受限（将自动走 IPv6 直连或自建中继）";
                    if (mapped1 != null && mapped2 != null)
                    {
                        if (!mapped1.Address.Equals(mapped2.Address))
                            return "运营商多出口 IP 池 CGNAT（" + mapped1.Address + " / " + mapped2.Address + " · 建议开启路由器 IPv6 实现免中继直连）";
                        if (mapped1.Port == mapped2.Port)
                            return "公网 " + mapped1.Address + " · 圆锥型 NAT（IPv4 UDP 极速直连就绪）";
                        int delta = mapped2.Port - mapped1.Port;
                        string deltaText = Math.Abs(delta) <= 48 ? ("线性步长 " + (delta >= 0 ? "+" : "") + delta) : "随机端口";
                        return "公网 " + mapped1.Address + " · 对称型 NAT（" + deltaText + " · 已开启 48 并发反向交叉打洞 + IPv6 直连）";
                    }
                    var one = mapped1 ?? mapped2;
                    return "公网 " + one.Address + ":" + one.Port + " · UDP 直连通路已就绪";
                }
            }
            catch
            {
                return "已启用 48 并发反向交叉打洞 + IPv6 物理网卡直出";
            }
        }

        private static System.Net.IPEndPoint QueryStunOnce(UdpClient udp, string host, int port)
        {
            try
            {
                var ipv4 = PhysicalBypass.ResolveIPv4Physical(host, 950);
                if (ipv4 == null) return null;
                byte[] tx = new byte[20];
                tx[0] = 0x00; tx[1] = 0x01; // Binding Request
                tx[4] = 0x21; tx[5] = 0x12; tx[6] = 0xA4; tx[7] = 0x42; // RFC 5389 magic cookie
                var rng = new Random(Guid.NewGuid().GetHashCode());
                for (int i = 8; i < 20; i++) tx[i] = (byte)rng.Next(256);
                udp.Send(tx, tx.Length, new System.Net.IPEndPoint(ipv4, port));
                var remote = new System.Net.IPEndPoint(System.Net.IPAddress.Any, 0);
                byte[] rx = udp.Receive(ref remote);
                if (rx == null || rx.Length < 20) return null;
                int pos = 20;
                while (pos + 4 <= rx.Length)
                {
                    int attrType = (rx[pos] << 8) | rx[pos + 1];
                    int attrLen = (rx[pos + 2] << 8) | rx[pos + 3];
                    pos += 4;
                    if (pos + attrLen > rx.Length) break;
                    if ((attrType == 0x0020 || attrType == 0x0001) && attrLen >= 8 && rx[pos + 1] == 0x01)
                    {
                        int p = (rx[pos + 2] << 8) | rx[pos + 3];
                        byte[] ipBytes = new byte[4];
                        Buffer.BlockCopy(rx, pos + 4, ipBytes, 0, 4);
                        if (attrType == 0x0020)
                        {
                            p ^= 0x2112;
                            ipBytes[0] ^= 0x21; ipBytes[1] ^= 0x12; ipBytes[2] ^= 0xA4; ipBytes[3] ^= 0x42;
                        }
                        return new System.Net.IPEndPoint(new System.Net.IPAddress(ipBytes), p);
                    }
                    pos += (attrLen + 3) & ~3;
                }
            }
            catch { }
            return null;
        }

        internal void ProbeAllNodes()
        {
            var snap = Nodes.ToArray();
            var tasks = snap.Select(n => System.Threading.Tasks.Task.Run(() => {
                int ms, kbps;
                bool ok = ProbeRealRelayMetrics(n.RelayServer, n.PublicKey, out ms, out kbps, 4500);
                n.LastPingMs = ok ? ms : -1;
                if (!ok)
                {
                    n.LastStatus = "实测暂不可达（转发超时）";
                }
                else
                {
                    string bw = kbps >= 1000 ? (" · " + (kbps / 1000.0).ToString("0.0") + " Mbps")
                        : kbps > 0 ? (" · " + kbps + " Kbps") : "";
                    string tier = ms < 160 ? "极速转发" : ms < 360 ? "可用转发" : "跨洋中继";
                    n.LastStatus = "实测" + tier + " " + ms + " ms" + bw;
                }
            })).ToArray();
            System.Threading.Tasks.Task.WaitAll(tasks);
        }

        internal object ToDto()
        {
            var pri = ActivePrimary();
            return new {
                preferIpv4Direct = PreferIpv4Direct,
                autoFailoverOnDial = AutoFailoverOnDial,
                neverSwitchMidSession = true,
                primaryId = pri != null ? pri.Id : "",
                nodes = Nodes.Select(n => n.ToDto()).ToArray()
            };
        }

        internal static RelayNodePool FromList(object rawNodes, bool autoFailover, bool preferIpv4)
        {
            var pool = new RelayNodePool {
                AutoFailoverOnDial = autoFailover,
                PreferIpv4Direct = preferIpv4,
                Nodes = new List<RelayServerNode>()
            };
            var arr = rawNodes as object[];
            if (arr != null)
            {
                foreach (var item in arr)
                {
                    var d = item as Dictionary<string, object>;
                    if (d == null) continue;
                    string nodeId = String.IsNullOrWhiteSpace(d.Text("id")) ? Guid.NewGuid().ToString("N").Substring(0, 6) : d.Text("id");
                    bool isBuiltIn = d.ContainsKey("builtIn") && d["builtIn"] is bool && (bool)d["builtIn"];
                    string idSrv = d.Text("idServer");
                    string relSrv = d.Text("relayServer");
                    // Strip ONLY legacy pre-hardening built-in private node entries (:32116/:21116 or legacy publicKey),
                    // while preserving fresh server-issued :21126 authorized nodes from /api/v1/relay/ticket!
                    bool isLegacyPort = idSrv.EndsWith(":32116", StringComparison.Ordinal)
                        || idSrv.EndsWith(":21116", StringComparison.Ordinal)
                        || !String.IsNullOrWhiteSpace(d.Text("publicKey"));
                    if (isBuiltIn && isLegacyPort && (String.Equals(nodeId, "sg3", StringComparison.OrdinalIgnoreCase)
                        || String.Equals(nodeId, "my1", StringComparison.OrdinalIgnoreCase)
                        || String.Equals(nodeId, "us2", StringComparison.OrdinalIgnoreCase)))
                        continue;
                    bool isOfficialPlaceholder = String.Equals(nodeId, "official", StringComparison.OrdinalIgnoreCase);
                    if (!isOfficialPlaceholder && (!IsValidHostPort(idSrv) || !IsValidHostPort(relSrv))) continue;
                    string pk = d.Text("publicKey");
                    if (!IsValidPublicKey(pk)) pk = "";
                    int cachedPing = d.ContainsKey("lastPingMs") ? d.Number("lastPingMs") : -1;
                    string cachedStatus = d.Text("lastStatus");
                    // Invalidate stale fake <=20ms Clash-TUN TCP-SYN cached pings from pre-Batch-64 installs!
                    if (cachedPing > 0 && cachedPing <= 20 && !IsLoopbackOrPrivateHost(relSrv) && cachedStatus.IndexOf("实测", StringComparison.Ordinal) < 0)
                    {
                        cachedPing = -1;
                        cachedStatus = "待实测真实转发延迟";
                    }
                    pool.Nodes.Add(new RelayServerNode {
                        Id = nodeId,
                        Name = String.IsNullOrWhiteSpace(d.Text("name")) ? relSrv : d.Text("name"),
                        Region = d.Text("region"),
                        IdServer = idSrv,
                        RelayServer = relSrv,
                        PublicKey = pk,
                        ControlRelayUrl = String.IsNullOrWhiteSpace(d.Text("controlRelayUrl")) ? TunnelPreferences.DefaultRelayHint : d.Text("controlRelayUrl"),
                        Enabled = !d.ContainsKey("enabled") || (d["enabled"] is bool && (bool)d["enabled"]),
                        IsPrimary = d.ContainsKey("isPrimary") && d["isPrimary"] is bool && (bool)d["isPrimary"],
                        BuiltIn = d.ContainsKey("builtIn") && d["builtIn"] is bool && (bool)d["builtIn"],
                        LastPingMs = cachedPing,
                        LastStatus = String.IsNullOrWhiteSpace(cachedStatus) ? "待实测真实转发延迟" : cachedStatus
                    });
                }
            }
            if (pool.Nodes.Count == 0) pool.Nodes = CreateDefaultNodes();
            if (!pool.Nodes.Any(n => n.IsPrimary && n.Enabled))
            {
                var first = pool.Nodes.FirstOrDefault(n => n.Enabled) ?? pool.Nodes[0];
                first.IsPrimary = true;
                first.Enabled = true;
            }
            return pool;
        }
    }
}
