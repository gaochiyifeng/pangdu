using System;
using System.Diagnostics;
using System.IO;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;
using System.Threading;

namespace Pangdu.Link
{
    internal static class TunnelChecks
    {
        private static int passed;

        private static void Check(bool condition, string message)
        {
            if (!condition) throw new InvalidOperationException("TunnelCheck failed: " + message);
            passed++;
        }

        private static string SignPhone(RSACryptoServiceProvider rsa, string challenge, string code, string host)
        {
            var pub = rsa.ExportParameters(false);
            string text = "pangdu-phone-v1\n" + challenge + "\n" + code + "\n" + host;
            byte[] sig = rsa.SignData(Frames.Utf8.GetBytes(text), "SHA256");
            return Frames.Json(new {
                modulus = Convert.ToBase64String(pub.Modulus),
                signature = Convert.ToBase64String(sig),
                code = code,
                host = host
            });
        }

        internal static void Test(string folder)
        {
            passed = 0;

            // 1. LanNetwork virtual adapter filtering (adapted from remote-ai MIT)
            Check(LanNetwork.IsVirtualAdapter("Clash", "Meta TUN"), "Clash adapter filtered");
            Check(LanNetwork.IsVirtualAdapter("vEthernet (WSL)", "Hyper-V Virtual Ethernet"), "vEthernet filtered");
            Check(!LanNetwork.IsVirtualAdapter("WLAN", "Intel Wi-Fi 6E"), "Real Wi-Fi allowed");
            Check(LanNetwork.UsableLanIpv4(IPAddress.Parse("192.168.1.50"), "WLAN", "Intel Wi-Fi", NetworkInterfaceType.Wireless80211), "LAN IPv4 usable");
            Check(!LanNetwork.UsableLanIpv4(IPAddress.Parse("198.18.0.1"), "Clash", "Wintun", NetworkInterfaceType.Ethernet), "Benchmark/Clash IP rejected");
            Check(!LanNetwork.UsableLanIpv4(IPAddress.Parse("169.254.1.2"), "WLAN", "Intel", NetworkInterfaceType.Wireless80211), "Link-local IP rejected");

            // 2. HostIdentity persistence & ECDSA P-256 verification
            string idPath = Path.Combine(folder, "host-id-" + Guid.NewGuid().ToString("N") + ".dpapi");
            var first = HostIdentity.LoadOrCreate(idPath);
            var reloaded = HostIdentity.LoadOrCreate(idPath);
            Check(first.Fingerprint == reloaded.Fingerprint && PhoneProof.ValidHost(first.Fingerprint), "DPAPI identity reload");
            Check(first.HostId == reloaded.HostId && first.HostId.Length == 64, "HostId stable");
            byte[] msg = Encoding.UTF8.GetBytes("pangdu-host-identity-check");
            byte[] sig = first.Sign(msg);
            Check(sig.Length == 64 && HostIdentity.Verify(first.PublicPoint, msg, sig), "ECDSA P-256 sign/verify");
            Check(!HostIdentity.Verify(first.PublicPoint, Encoding.UTF8.GetBytes("tampered"), sig), "ECDSA tamper reject");
            File.Delete(idPath);

            // 3. TunnelPreferences relay URL normalization
            Check(TunnelPreferences.NormalizeRelayUrl("https://relay.example.com/pangdu-relay/") == "https://relay.example.com/pangdu-relay", "Relay HTTPS normalize");
            Check(TunnelPreferences.RelayWebSocketUri("https://relay.example.com/pangdu-relay", "/v1/relay/pc").AbsoluteUri == "wss://relay.example.com/pangdu-relay/v1/relay/pc", "Relay WSS URI");
            bool badRejected = false;
            try { TunnelPreferences.NormalizeRelayUrl("http://example.com/relay"); }
            catch (FormatException) { badRejected = true; }
            Check(badRejected, "Non-HTTPS relay rejected");

            // 4. ConnectionCard tunnel JSON
            var tCard = new ConnectionCard {
                Name = "TestPC", User = "Alice", Host = "192.168.1.50", Port = 21120,
                Fingerprint = first.Fingerprint, Mode = "tunnel", Relay = "https://relay.example.com/pangdu-relay"
            };
            string tJson = tCard.ToJson(PhoneProof.RandomCode());
            Check(tJson.Contains("\"mode\":\"tunnel\"") && tJson.Contains("\"relay\":\"https://relay.example.com/pangdu-relay\""), "Tunnel QR JSON fields");

            // 5. Full E2EE loopback tunnel: identity check, pairing, verify, inventory, and per-phone revocation
            string trustDir = Path.Combine(folder, "tunnel-trust-" + Guid.NewGuid().ToString("N"));
            var trust = new PhoneTrust(trustDir);
            var hostId = HostIdentity.CreateEphemeral();
            var testPrefs = new TunnelPreferences { AccessPassword = "pangdu56pw" };
            var testHub = new AiControlHub(() => testPrefs, () => { });
            using (var service = new TunnelService(hostId, trust, null, () => "{\"agents\":[{\"id\":\"CODEX\",\"version\":\"1.0\"}]}", testHub))
            {
                int port = service.StartDirect(0, IPAddress.Loopback);
                Check(port > 0 && service.DirectRunning, "Tunnel loopback listener started");

                // 5a. Empty expected fingerprint stops at TOFU check
                using (var tcp = new TcpClient("127.0.0.1", port))
                using (var pipe = new StreamFramePipe(tcp.GetStream()))
                {
                    bool tofuStopped = false;
                    try { TunnelSession.ConnectClient(pipe, ""); }
                    catch (TunnelIdentityException ex) { tofuStopped = !ex.Changed && ex.ActualFingerprint == hostId.Fingerprint; }
                    Check(tofuStopped, "TOFU stops before encryption when unpinned");
                }

                // 5b. Wrong pinned fingerprint stops with Changed=true
                using (var tcp = new TcpClient("127.0.0.1", port))
                using (var pipe = new StreamFramePipe(tcp.GetStream()))
                {
                    bool changedStopped = false;
                    try { TunnelSession.ConnectClient(pipe, "SHA256:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"); }
                    catch (TunnelIdentityException ex) { changedStopped = ex.Changed && ex.ActualFingerprint == hostId.Fingerprint; }
                    Check(changedStopped, "Changed fingerprint rejected");
                }

                // 5c. Pairing over E2EE stream + sequential verify + inventory on same tunnel
                using (var phoneA = new RSACryptoServiceProvider(3072, new CspParameters(24) { Flags = CspProviderFlags.CreateEphemeralKey }))
                using (var phoneB = new RSACryptoServiceProvider(3072, new CspParameters(24) { Flags = CspProviderFlags.CreateEphemeralKey }))
                {
                    phoneA.PersistKeyInCsp = false;
                    phoneB.PersistKeyInCsp = false;
                    string idA = PhoneProof.Hash(phoneA.ExportParameters(false).Modulus);
                    string idB = PhoneProof.Hash(phoneB.ExportParameters(false).Modulus);
                    var sw = Stopwatch.StartNew();
                    using (var invite = new PhoneInvitation(hostId.Fingerprint, trust, () => sw.ElapsedMilliseconds))
                    {
                        new Thread(delegate() {
                            while (!invite.Closed)
                            {
                                if (invite.Pending == idA) { invite.Decide(idA, true); break; }
                                Thread.Sleep(10);
                            }
                        }) { IsBackground = true }.Start();

                        using (var tcp = new TcpClient("127.0.0.1", port))
                        using (var pipe = new StreamFramePipe(tcp.GetStream()))
                        using (var client = TunnelSession.ConnectClient(pipe, hostId.Fingerprint))
                        {
                            new Thread(() => client.RunReadLoop()) { IsBackground = true }.Start();
                            using (var pairStream = client.OpenClientStream(1, "pair-phone"))
                            {
                                string chal = PhoneProof.Read(pairStream, 32);
                                PhoneProof.Write(pairStream, SignPhone(phoneA, chal, invite.Code, hostId.Fingerprint));
                                Check(PhoneProof.Read(pairStream, 68) == "OK " + idA, "E2EE pairing accepted");
                            }
                            // Open second sequential stream on same E2EE tunnel: inventory
                            using (var invStream = client.OpenClientStream(2, "inventory"))
                            {
                                string inv = PhoneProof.Read(invStream, 4096);
                                Check(inv.Contains("CODEX"), "E2EE inventory stream returned agents");
                            }
                            // 5c-2. Workspace discovery over E2EE stream
                            using (var wsStream = client.OpenClientStream(3, "workspace"))
                            {
                                string wsLine = PhoneProof.Read(wsStream, 32768);
                                var wsMap = Frames.Parse(wsLine);
                                Check((bool)wsMap["ok"] && (bool)wsMap["aiEnabled"], "E2EE workspace reports ok & aiEnabled");
                                Check(wsMap.Text("aiPermissionMode") == "smart" && wsMap.Text("agentPermissionMode") == "workspace", "Conservative safe default permissions reported across all builds");
                                Check(!(bool)wsMap["remoteDesktopAutoAccept"], "Default requires remote desktop approval across all builds");
                            }
                            // 5c-3. Direct PowerShell exec over E2EE stream
                            using (var execStream = client.OpenClientStream(4, "exec"))
                            {
                                PhoneProof.Write(execStream, Frames.Json(new { command = "Write-Output 'PANGDU_E2EE_EXEC_OK'", shell = "powershell", timeoutSec = 20 }));
                                string execLine = PhoneProof.Read(execStream, 32768);
                                var execMap = Frames.Parse(execLine);
                                Check((bool)execMap["ok"] && execMap.Number("exitCode") == 0 && execMap.Text("stdout").Contains("PANGDU_E2EE_EXEC_OK"), "E2EE PowerShell exec succeeded");
                            }
                            // 5c-4. Hard safety blocks catastrophic command
                            using (var badStream = client.OpenClientStream(5, "exec"))
                            {
                                PhoneProof.Write(badStream, Frames.Json(new { command = "format c: /y", shell = "cmd" }));
                                string badLine = PhoneProof.Read(badStream, 4096);
                                var badMap = Frames.Parse(badLine);
                                Check(!(bool)badMap["ok"] && badMap.Text("code") == "hard_blocked", "Catastrophic disk format hard blocked");
                            }
                            // 5c-5. E2EE FS mkdir, write, read, list_dir, upload_b64, and protected path check
                            string fsTestDir = Path.Combine(folder, "fs-e2ee-" + Guid.NewGuid().ToString("N"));
                            string fsTestFile = Path.Combine(fsTestDir, "hello.txt");
                            using (var fsMk = client.OpenClientStream(6, "fs"))
                            {
                                PhoneProof.Write(fsMk, Frames.Json(new { action = "mkdir", path = fsTestDir }));
                                Check((bool)Frames.Parse(PhoneProof.Read(fsMk, 4096))["ok"], "E2EE fs mkdir");
                            }
                            using (var fsW = client.OpenClientStream(7, "fs"))
                            {
                                PhoneProof.Write(fsW, Frames.Json(new { action = "write_file", path = fsTestFile, content = "line1\nline2-pangdu" }));
                                Check((bool)Frames.Parse(PhoneProof.Read(fsW, 4096))["ok"], "E2EE fs write_file");
                            }
                            using (var fsR = client.OpenClientStream(8, "fs"))
                            {
                                PhoneProof.Write(fsR, Frames.Json(new { action = "read_file", path = fsTestFile, startLine = 1, endLine = 10 }));
                                var rMap = Frames.Parse(PhoneProof.Read(fsR, 8192));
                                Check((bool)rMap["ok"] && rMap.Text("content").Contains("line2-pangdu"), "E2EE fs read_file");
                            }
                            using (var fsU = client.OpenClientStream(9, "fs"))
                            {
                                string b64 = Convert.ToBase64String(Encoding.UTF8.GetBytes("binary-upload-test"));
                                PhoneProof.Write(fsU, Frames.Json(new { action = "upload_b64", path = Path.Combine(fsTestDir, "up.bin"), dataBase64 = b64 }));
                                Check((bool)Frames.Parse(PhoneProof.Read(fsU, 4096))["ok"], "E2EE fs upload_b64");
                            }
                            using (var fsBad = client.OpenClientStream(10, "fs"))
                            {
                                string protectedPath = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), @"Pangdu\link\host-identity.dpapi");
                                PhoneProof.Write(fsBad, Frames.Json(new { action = "read_file", path = protectedPath }));
                                var bMap = Frames.Parse(PhoneProof.Read(fsBad, 4096));
                                Check(!(bool)bMap["ok"] && bMap.Text("code") == "protected_path", "Protected Pangdu identity path blocked");
                            }
                            try { Directory.Delete(fsTestDir, true); } catch { }
                            // 5c-6. Zero-JPEG verification: legacy fast-desktop channel must stay closed & workspace exposes native-60fps-p2p + relayPool + commander
                            using (var wsCheck = client.OpenClientStream(20, "workspace"))
                            {
                                var ws2 = Frames.Parse(PhoneProof.Read(wsCheck, 65536));
#if PANGDU_OPENSOURCE
                                Check(ws2.Text("remoteEngine") == "pangdu-stream-v1", "Open-source workspace advertises clean-room pangdu-stream-v1 engine");
#else
                                Check(ws2.Text("remoteEngine") == "pangdu-stream-v1" || ws2.Text("remoteEngine") == "native-60fps-p2p", "Workspace advertises 60FPS engine");
#endif
                                Check(ws2.ContainsKey("relayPool") && ws2.ContainsKey("commander"), "Workspace exposes relayPool and commander");
                            }
                            using (var legacyJpeg = client.OpenClientStream(21, "fast-desktop"))
                            {
                                byte[] probe = new byte[8];
                                Check(legacyJpeg.Read(probe, 0, probe.Length) == 0, "Legacy JPEG fast-desktop channel is permanently removed");
                            }
                            // 5c-7. One-shot AI screenshot channel returns valid JPEG with cursor
                            using (var shotStream = client.OpenClientStream(12, "screenshot"))
                            {
                                PhoneProof.Write(shotStream, Frames.Json(new { monitor = 0, maxWidth = 800 }));
                                var sMap = Frames.Parse(PhoneProof.Read(shotStream, 2 * 1024 * 1024));
                                Check((bool)sMap["ok"] && sMap.Number("width") > 0, "E2EE screenshot returns ok & width");
                                byte[] shotJpeg = Convert.FromBase64String(sMap.Text("dataBase64"));
                                Check(shotJpeg.Length > 200 && shotJpeg[0] == 0xFF && shotJpeg[1] == 0xD8, "E2EE screenshot is valid JPEG");
                            }
                            // 5c-8. LiveAgentHub persistent session: start, list, input, kill
                            string liveId = "";
                            using (var startLive = client.OpenClientStream(13, "agent-live"))
                            {
                                PhoneProof.Write(startLive, Frames.Json(new { action = "start", agent = "powershell", prompt = "Write-Output 'PANGDU_LIVE_AGENT_OK'" }));
                                var lMap = Frames.Parse(PhoneProof.Read(startLive, 32768));
                                Check((bool)lMap["ok"], "agent-live start returns ok");
                                var sessObj = lMap["session"] as System.Collections.Generic.Dictionary<string, object>;
                                Check(sessObj != null && sessObj.Text("id").Length > 0, "agent-live returned session id");
                                liveId = sessObj.Text("id");
                            }
                            using (var listLive = client.OpenClientStream(14, "agent-live"))
                            {
                                PhoneProof.Write(listLive, Frames.Json(new { action = "list" }));
                                string listRaw = PhoneProof.Read(listLive, 65536);
                                Check(listRaw.Contains(liveId), "agent-live list includes active session");
                            }
                            using (var killLive = client.OpenClientStream(15, "agent-live"))
                            {
                                PhoneProof.Write(killLive, Frames.Json(new { action = "kill", id = liveId }));
                                var kMap = Frames.Parse(PhoneProof.Read(killLive, 4096));
                                Check((bool)kMap["ok"], "agent-live kill succeeded");
                            }
                        }
                    }

                    // 5c-9. Unattended PC-to-PC password auth-access (wrong password rejected, right password succeeds with ZERO clicks)
                    string devDigits = PairingWindow.DeviceDigits(hostId.Fingerprint);
                    Check(TunnelPreferences.AccessHash(devDigits, "pangdu56pw").Length == 64, "AccessHash produces 64-hex SHA256");
                    bool wrongPwRejected = false;
                    try
                    {
                        using (var badConn = PeerConnector.Connect("127.0.0.1:" + port, "wrongpw99", "")) { }
                    }
                    catch (IOException) { wrongPwRejected = true; }
                    Check(wrongPwRejected, "Wrong access password rejected by auth-access");

                    using (var peerConn = PeerConnector.Connect("127.0.0.1:" + port, "pangdu56pw", ""))
                    {
                        Check(peerConn.Fingerprint == hostId.Fingerprint && peerConn.DeviceCode == devDigits, "PeerConnector password auth succeeded with 0 clicks");
                        using (var execPeer = peerConn.Session.OpenClientStream(peerConn.NextStreamId(), "exec"))
                        {
                            PhoneProof.Write(execPeer, Frames.Json(new { command = "Write-Output 'PC2PC_OK'", shell = "powershell" }));
                            var pMap = Frames.Parse(PhoneProof.Read(execPeer, 16384));
                            Check((bool)pMap["ok"] && pMap.Text("stdout").Contains("PC2PC_OK"), "PC-to-PC password session can execute commands");
                        }
                    }

                    // 5d. Per-phone revocation disconnects phoneA immediately without touching phoneB
                    trust.Approve(idB, hostId.Fingerprint);
                    using (var tcpA = new TcpClient("127.0.0.1", port))
                    using (var pipeA = new StreamFramePipe(tcpA.GetStream()))
                    using (var cliA = TunnelSession.ConnectClient(pipeA, hostId.Fingerprint))
                    using (var tcpB = new TcpClient("127.0.0.1", port))
                    using (var pipeB = new StreamFramePipe(tcpB.GetStream()))
                    using (var cliB = TunnelSession.ConnectClient(pipeB, hostId.Fingerprint))
                    {
                        new Thread(() => cliA.RunReadLoop()) { IsBackground = true }.Start();
                        new Thread(() => cliB.RunReadLoop()) { IsBackground = true }.Start();
                        using (var sA = cliA.OpenClientStream(1, "verify-phone"))
                        {
                            string c = PhoneProof.Read(sA, 32);
                            PhoneProof.Write(sA, SignPhone(phoneA, c, "", hostId.Fingerprint));
                            Check(PhoneProof.Read(sA, 68) == "OK " + idA, "Phone A verified");
                        }
                        using (var sB = cliB.OpenClientStream(1, "verify-phone"))
                        {
                            string c = PhoneProof.Read(sB, 32);
                            PhoneProof.Write(sB, SignPhone(phoneB, c, "", hostId.Fingerprint));
                            Check(PhoneProof.Read(sB, 68) == "OK " + idB, "Phone B verified");
                        }
                        trust.Revoke(idA);
                        Thread.Sleep(150);
                        bool aDropped = false;
                        try
                        {
                            using (var sA2 = cliA.OpenClientStream(2, "inventory"))
                            {
                                string line = PhoneProof.Read(sA2, 4096);
                                aDropped = String.IsNullOrEmpty(line);
                            }
                        }
                        catch { aDropped = true; }
                        Check(aDropped, "Revoked Phone A session terminated");
                        using (var sB2 = cliB.OpenClientStream(2, "inventory"))
                        {
                            string line = PhoneProof.Read(sB2, 4096);
                            Check(line.Contains("CODEX"), "Unrelated Phone B stays connected");
                        }
                    }
                }
            }

            // 8. UDP LanBeacon responds to pangdu-probe-v1 on loopback with valid non-secret JSON
            using (var beacon = new LanBeacon(() => Frames.Json(new {
                type = "pangdu-beacon-v1", v = 1, name = "BeaconPC", user = "tester",
                host = "192.168.137.1", port = 21120, fingerprint = hostId.Fingerprint, mode = "tunnel"
            }), 0, IPAddress.Loopback))
            {
                beacon.Start();
                using (var probe = new System.Net.Sockets.UdpClient())
                {
                    probe.Client.ReceiveTimeout = 2000;
                    byte[] req = Frames.Utf8.GetBytes(LanBeacon.ProbePayload);
                    probe.Send(req, req.Length, new IPEndPoint(IPAddress.Loopback, beacon.BoundPort));
                    var from = new IPEndPoint(IPAddress.Any, 0);
                    byte[] resp = probe.Receive(ref from);
                    var map = Frames.Parse(Frames.Utf8.GetString(resp));
                    Check(map.Text("type") == "pangdu-beacon-v1", "UDP beacon type matches");
                    Check(map.Text("host") == "192.168.137.1" && map.Number("port") == 21120, "UDP beacon carries hotspot IP & port");
                    Check(map.Text("fingerprint") == hostId.Fingerprint, "UDP beacon carries host fingerprint");
                }
            }

            Console.WriteLine("Tunnel PASS: {0} checks (LanNetwork, LanBeacon, DPAPI HostIdentity, E2EE direct, pairing, per-phone revoke)", passed);
        }

        // Cross-language interop server harness invoked only by LinkChecks.exe --serve-interop [relayUrl]
        internal static int ServeInterop(string[] args)
        {
            string relayUrl = args.Length >= 2 ? args[1] : "";
            string tempDir = Path.Combine(Path.GetTempPath(), "pangdu-interop-" + Guid.NewGuid().ToString("N"));
            Directory.CreateDirectory(tempDir);
            var trust = new PhoneTrust(Path.Combine(tempDir, "phones"));
            var hostId = HostIdentity.CreateEphemeral();
            var interopPrefs = new TunnelPreferences { AccessPassword = "interop56pw" };
            var interopHub = new AiControlHub(() => interopPrefs, () => { });
            var sw = Stopwatch.StartNew();
            using (var service = new TunnelService(hostId, trust, null, () => "{\"agents\":[{\"id\":\"CODEX\",\"version\":\"0.179\"}]}", interopHub))
            using (var invite = new PhoneInvitation(hostId.Fingerprint, trust, () => sw.ElapsedMilliseconds))
            {
                int port = service.StartDirect(0, IPAddress.Loopback);
                service.SetPairingInvite(invite.Code);
                if (!String.IsNullOrEmpty(relayUrl))
                {
                    service.StartRelay(relayUrl, allowLoopback: true);
                    for (int i = 0; i < 60 && !service.RelayConnected; i++) Thread.Sleep(100);
                    if (!service.RelayConnected) { Console.Error.WriteLine("Relay failed to connect"); return 2; }
                }
                new Thread(delegate() {
                    while (!invite.Closed)
                    {
                        string pending = invite.Pending;
                        if (pending != null) { invite.Decide(pending, true); break; }
                        Thread.Sleep(15);
                    }
                }) { IsBackground = true }.Start();

                Console.WriteLine(Frames.Json(new {
                    port = port,
                    fingerprint = hostId.Fingerprint,
                    hostId = hostId.HostId,
                    deviceCode = PairingWindow.DeviceDigits(hostId.Fingerprint),
                    accessPassword = interopPrefs.AccessPassword,
                    invite = invite.Code,
                    relayConnected = service.RelayConnected
                }));
                Console.Out.Flush();

                string cmd;
                while ((cmd = Console.ReadLine()) != null)
                {
                    if (cmd == "quit") break;
                    if (cmd.StartsWith("revoke ", StringComparison.Ordinal))
                    {
                        trust.Revoke(cmd.Substring(7).Trim());
                        Console.WriteLine("REVOKED");
                        Console.Out.Flush();
                    }
                }
            }
            try { Directory.Delete(tempDir, true); } catch { }
            return 0;
        }
    }
}
