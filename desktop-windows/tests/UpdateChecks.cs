using System;
using System.Collections.Generic;
using System.IO;
using System.IO.Compression;
using System.Net;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;
using System.Threading;

namespace Pangdu.Link
{
    internal static class UpdateChecks
    {
        private const long Now = 1827777777;
        private static int count;
        private static void Check(bool ok, string note)
        {
            if (!ok) throw new Exception("Windows update test: " + note);
            count++;
        }
        private static void Denied(Action action)
        {
            try { action(); }
            catch (Exception) { count++; return; }
            throw new Exception("Unexpectedly accepted update");
        }
        private static byte[] Archive(string name)
        {
            using (var data = new MemoryStream())
            {
                using (var zip = new ZipArchive(data, ZipArchiveMode.Create, true))
                    foreach (var entry in new[] {name,"INSTALL.txt","THIRD_PARTY_NOTICES.txt","LICENSE","NOTICE"})
                        using (var writer = new StreamWriter(zip.CreateEntry(entry).Open()))
                            writer.Write("Synthetic UTF8 text only · 测试");
                return data.ToArray();
            }
        }
        private static byte[] Manifest(RSACryptoServiceProvider signer, byte[] archive, string change, object value)
        {
            string digest;
            using (var sha = SHA256.Create()) digest = BitConverter.ToString(sha.ComputeHash(archive)).Replace("-", "").ToLowerInvariant();
            var metadata = new Dictionary<string, object> {
                { "schemaVersion", 1 }, { "channel", "windows" }, { "keyId", "offline" },
                { "issuedAt", Now-10 }, { "expiresAt", Now+3600 }, { "product", "pangdu-link" },
                { "versionCode", 15 }, { "versionName", "0.015" },
                { "url", WindowsRelease.Root + "files/pangdu-link-0.015-" + digest.Substring(0,12) + ".zip" },
                { "sha256", digest }, { "sizeBytes", archive.Length }, { "notes", "中文 · 测试 \"更新\"\n第二行" }
            };
            if (change != null) metadata[change] = value;
            using (var output = new MemoryStream())
            {
                foreach (var pair in metadata)
                {
                    byte[] bytes = Encoding.UTF8.GetBytes(Convert.ToString(pair.Value, System.Globalization.CultureInfo.InvariantCulture));
                    for (int shift = 24; shift >= 0; shift-=8) output.WriteByte((byte)(bytes.Length >> shift));
                    output.Write(bytes, 0, bytes.Length);
                }
                metadata.Add("signature", Convert.ToBase64String(signer.SignData(output.ToArray(), "SHA256")));
            }
            return Encoding.UTF8.GetBytes(Frames.Json(metadata));
        }

        internal static void Test(string directory)
        {
            string path = Path.Combine(directory, "test-update-" + Guid.NewGuid().ToString("N"));
            Directory.CreateDirectory(path);
            Check(!WindowsRelease.Available, "Internal build must have no production trust");
            Denied(delegate { new UpdateSchedule(path, false).Set(true, 0); });
            var schedule = new UpdateSchedule(path, true);
            Check(!schedule.Due(Now), "Default off");
            schedule.Set(true, Now);
            Check(!schedule.Due(Now+86399) && schedule.Due(Now+86400), "Daily interval");
            var loaded = new UpdateSchedule(path, true);
            Check(loaded.Enabled && loaded.Last == Now && !new UpdateSchedule(path, false).Enabled, "Persistence and trust");
            loaded.Set(false, Now);
            Check(!new UpdateSchedule(path, true).Enabled, "Disable");

            using (var signer = new RSACryptoServiceProvider(3072, new CspParameters(24) { Flags = CspProviderFlags.CreateEphemeralKey }))
            {
                signer.PersistKeyInCsp = false;
                var trusted = new Dictionary<string,RSAParameters> { { "offline", signer.ExportParameters(false) } };
                var zip = Archive("pangdu-link.exe");
                var bytes = Manifest(signer, zip, null, null);
                var release = WindowsRelease.Verify(bytes, trusted, Now);
                Check(release.Version == "0.015" && release.Notes.Contains("第二行"), "Signing");
                Denied(delegate { WindowsRelease.Verify(bytes, trusted, Now+3600); });
                Denied(delegate { WindowsRelease.Verify(bytes, new Dictionary<string,RSAParameters>(), Now); });
                Denied(delegate { WindowsRelease.Verify(Encoding.UTF8.GetBytes(Encoding.UTF8.GetString(bytes).Replace("第二行","改写")), trusted, Now); });
                Denied(delegate { WindowsRelease.Verify(Encoding.UTF8.GetBytes("{\"channel\":\"windows\"," + Encoding.UTF8.GetString(bytes).Substring(1)), trusted, Now); });
                foreach (var bad in new Dictionary<string,object> {
                    { "schemaVersion", 2 }, { "versionCode", 13 }, { "versionName", "../0.015" }, { "product", "other" },
                    { "url", "https://example.invalid/other.zip" }, { "channel", "stable" }, { "issuedAt", Now + 301 },
                    { "expiresAt", Now + 32 * 86400 }, { "sizeBytes", 104857601 }, { "notes", "" }, { "sha256", "01234" }
                })
                    Denied(delegate { WindowsRelease.Verify(Manifest(signer, zip, bad.Key, bad.Value), trusted, Now); });

                var target = Path.Combine(path, "sample.zip");
                Denied(delegate { release.SaveVerified(new MemoryStream(zip, 0, zip.Length - 1), target, () => Now); });
                var modified = (byte[])zip.Clone(); modified[10] ^= 1;
                Denied(delegate { release.SaveVerified(new MemoryStream(modified), target, () => Now); });
                Denied(delegate { release.SaveVerified(new MemoryStream(zip), target, () => Now+3600); });
                Denied(delegate { release.SaveVerified(new MemoryStream(zip), target + ".exe", () => Now); });
                var invalid = Archive("../outside");
                var invalidRelease = WindowsRelease.Verify(Manifest(signer, invalid, null, null), trusted, Now);
                Denied(delegate { invalidRelease.SaveVerified(new MemoryStream(invalid), target, () => Now); });
                Check(Directory.GetFiles(path).Length == 0, "No partial or invalid file");
                release.SaveVerified(new MemoryStream(zip), target, () => Now);
                Denied(delegate { release.SaveVerified(new MemoryStream(zip), target, () => Now); });
                Check(new FileInfo(target).Length == zip.Length && Directory.GetFiles(path).Length == 1, "Valid ZIP only");
                File.Delete(target);
            }
            Directory.Delete(path, false);

            string betaDir = Path.Combine(directory, "test-beta-" + Guid.NewGuid().ToString("N"));
            Directory.CreateDirectory(betaDir);
            var betaClient = new PortalBetaClient(betaDir);
            Check(!betaClient.LoadSession().IsSignedIn, "Beta session defaults signed out");
            Denied(delegate { betaClient.NormalizeBaseUrl("http://evil.example.com/pangdu"); });
            Check(betaClient.NormalizeBaseUrl("https://portal.example.com/pangdu/") == "https://portal.example.com/pangdu", "HTTPS normalize");
            betaClient.SaveSession(new PortalBetaSession {
                PortalBaseUrl = "https://portal.example.com/pangdu",
                AccessToken = "acc-test", RefreshToken = "ref-test",
                Email = "tester@example.com", Role = "user", ReleaseTrack = "beta"
            });
            var loadedBeta = betaClient.LoadSession();
            Check(loadedBeta.IsSignedIn && loadedBeta.IsBetaEligible && loadedBeta.Email == "tester@example.com", "DPAPI beta session roundtrip");
            betaClient.ClearAuthKeepBaseUrl();
            var clearedBeta = betaClient.LoadSession();
            Check(!clearedBeta.IsSignedIn && clearedBeta.PortalBaseUrl == "https://portal.example.com/pangdu", "Logout keeps base URL");

            // Loopback HTTP check for site-config + register (stable) + beta apply + fetchMyApplication
            var listener = new TcpListener(IPAddress.Loopback, 0);
            listener.Start();
            int port = ((IPEndPoint)listener.LocalEndpoint).Port;
            bool runLoop = true;
            var srvThread = new Thread(delegate() {
                while (runLoop)
                {
                    TcpClient cli = null;
                    try { cli = listener.AcceptTcpClient(); }
                    catch { break; }
                    try
                    {
                        using (cli)
                        using (var ns = cli.GetStream())
                        {
                            ns.ReadTimeout = 3000;
                            byte[] buf = new byte[8192];
                            var sbReq = new StringBuilder();
                            int contentLen = 0;
                            int headerEnd = -1;
                            while (sbReq.Length < 16384)
                            {
                                int n = ns.Read(buf, 0, buf.Length);
                                if (n <= 0) break;
                                sbReq.Append(Encoding.UTF8.GetString(buf, 0, n));
                                string cur = sbReq.ToString();
                                if (headerEnd < 0)
                                {
                                    headerEnd = cur.IndexOf("\r\n\r\n", StringComparison.Ordinal);
                                    if (headerEnd >= 0)
                                    {
                                        string[] hlines = cur.Substring(0, headerEnd).Split(new [] { "\r\n" }, StringSplitOptions.RemoveEmptyEntries);
                                        for (int hi = 0; hi < hlines.Length; hi++)
                                        {
                                            if (hlines[hi].StartsWith("Content-Length:", StringComparison.OrdinalIgnoreCase))
                                                Int32.TryParse(hlines[hi].Substring("Content-Length:".Length).Trim(), out contentLen);
                                        }
                                    }
                                }
                                if (headerEnd >= 0)
                                {
                                    int bodyBytes = Encoding.UTF8.GetByteCount(cur.Substring(headerEnd + 4));
                                    if (bodyBytes >= contentLen) break;
                                }
                            }
                            string req = sbReq.ToString();
                            string first = req.Split('\n')[0];
                            string pathOnly = first.Split(' ').Length > 1 ? first.Split(' ')[1] : "";
                            string status = "200 OK";
                            string body = "{}";
                            if (pathOnly == "/pangdu/api/v1/site-config")
                            {
                                body = "{\"email_verification_required\":false,\"beta_apply_enabled\":true}";
                            }
                            else if (pathOnly == "/pangdu/api/v1/auth/register")
                            {
                                body = "{\"access\":\"acc-reg\",\"refresh\":\"ref-reg\",\"user\":{\"id\":\"usr_w1\",\"email\":\"win@example.com\",\"nickname\":\"\",\"role\":\"user\",\"release_track\":\"stable\"}}";
                            }
                            else if (pathOnly == "/pangdu/api/v1/auth/me/beta/apply")
                            {
                                status = "201 Created";
                                body = "{\"ok\":true,\"application\":{\"id\":\"bapp_w1\",\"platform\":\"windows\",\"deviceInfo\":\"Win11\",\"reason\":\"test\",\"status\":\"pending\",\"adminNote\":\"\",\"assignedReleaseId\":\"\",\"createdAt\":\"2026-12-28T00:00:00Z\",\"reviewedAt\":\"\"}}";
                            }
                            else if (pathOnly == "/pangdu/api/v1/auth/me/beta/application")
                            {
                                body = "{\"releaseTrack\":\"stable\",\"role\":\"user\",\"application\":{\"id\":\"bapp_w1\",\"platform\":\"windows\",\"deviceInfo\":\"Win11\",\"reason\":\"test\",\"status\":\"pending\",\"adminNote\":\"\",\"assignedReleaseId\":\"\",\"createdAt\":\"2026-12-28T00:00:00Z\",\"reviewedAt\":\"\"}}";
                            }
                            else if (pathOnly == "/pangdu/releases/releases.json")
                            {
                                body = "{\"releases\":[{\"version\":\"0.014\",\"channel\":\"stable\",\"batch\":99,\"date\":\"2026-12-29\",\"windows\":{\"url\":\"http://127.0.0.1:" + port + "/pangdu/releases/test.zip\",\"sizeBytes\":4,\"sha256\":\"9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08\"},\"notes\":\"stable test\"}]}";
                            }
                            else if (pathOnly == "/pangdu/releases/test.zip")
                            {
                                body = "test";
                            }
                            else if (pathOnly == "/pangdu/api/v1/relay/ticket")
                            {
                                body = "{\"ok\":true,\"ticket\":\"pdt1.test.sig\",\"expiresAt\":1799999999,\"ttlSeconds\":900,\"tier\":\"official\",\"controlRelayUrl\":\"https://relay.example.com/pangdu-relay\",\"nodes\":[{\"id\":\"official\",\"name\":\"官方中转\",\"region\":\"OFFICIAL\",\"signalAddr\":\"198.51.100.10:21126\",\"relayAddr\":\"198.51.100.10:21127\",\"idServer\":\"198.51.100.10:21126\",\"relayServer\":\"198.51.100.10:21127\",\"udpRelayPort\":21129,\"controlRelayUrl\":\"https://relay.example.com/pangdu-relay\",\"enabled\":true,\"isPrimary\":true,\"builtIn\":true}]}";
                            }
                            else if (pathOnly == "/pangdu/api/v1/devices/heartbeat")
                            {
                                if (req.IndexOf("password", StringComparison.OrdinalIgnoreCase) >= 0)
                                {
                                    status = "400 Bad Request";
                                    body = "{\"error\":{\"code\":\"password_forbidden\",\"message\":\"no password\"}}";
                                }
                                else
                                {
                                    body = "{\"ok\":true,\"device_code\":\"123456789\",\"last_seen_at\":1798500000,\"online_ttl_sec\":180}";
                                }
                            }
                            byte[] payload = Encoding.UTF8.GetBytes(body);
                            byte[] head = Encoding.ASCII.GetBytes("HTTP/1.1 " + status + "\r\nContent-Type: application/json\r\nContent-Length: " + payload.Length + "\r\nConnection: close\r\n\r\n");
                            ns.Write(head, 0, head.Length);
                            ns.Write(payload, 0, payload.Length);
                            ns.Flush();
                            try { cli.Client.Shutdown(SocketShutdown.Send); } catch { }
                        }
                    }
                    catch { }
                }
            }) { IsBackground = true };
            srvThread.Start();
            try
            {
                var loopClient = new PortalBetaClient(betaDir, allowLoopbackHttp: true);
                string loopBase = "http://127.0.0.1:" + port + "/pangdu";
                var cfg = loopClient.FetchSiteConfig(loopBase);
                Check(!cfg.EmailVerificationRequired && cfg.BetaApplyEnabled, "Loopback site-config");
                var reg = loopClient.Register(loopBase, "win@example.com", "Pass1234", "");
                Check(reg.IsSignedIn && reg.ReleaseTrack == "stable" && !reg.IsBetaEligible, "Register starts on stable");
                var app = loopClient.ApplyForBeta("windows", "Win11", "test");
                Check(app.Id == "bapp_w1" && app.Status == "pending", "Windows beta apply pending");
                var fetchedApp = loopClient.FetchMyApplication();
                Check(fetchedApp != null && fetchedApp.Id == "bapp_w1" && fetchedApp.Status == "pending", "Windows fetch application");
                var stableRel = loopClient.FetchWindowsStableRelease(loopBase);
                Check(stableRel != null && stableRel.Batch == 99 && stableRel.SizeBytes == 4, "Windows FetchWindowsStableRelease parses releases.json");
                string dlZip = Path.Combine(betaDir, "verified.zip");
                loopClient.DownloadVerifiedZip(stableRel.Url, false, stableRel.Sha256, stableRel.SizeBytes, dlZip);
                Check(File.Exists(dlZip) && File.ReadAllText(dlZip) == "test", "Windows DownloadVerifiedZip checks SHA-256");
                var ticket = loopClient.FetchRelayTicket();
                Check(ticket != null && ticket.Ticket == "pdt1.test.sig" && ticket.Nodes.Count == 1
                    && ticket.Nodes[0].IdServer == "198.51.100.10:21126"
                    && ticket.Nodes[0].RelayServer == "198.51.100.10:21127",
                    "Windows FetchRelayTicket deserializes ArrayList nodes cleanly");
                bool hbOk = loopClient.ReportDeviceHeartbeat(
                    "123 456 789", "WIN-TEST-PC", new [] { "192.168.1.9" }, new string[0], "100.64.0.9", 21128, 21120, "fp1234", "0.014-b80");
                Check(hbOk, "Windows account device heartbeat (zero password)");
            }
            finally
            {
                runLoop = false;
                try { listener.Stop(); } catch { }
            }

            Directory.Delete(betaDir, true);

            // PDSR1 (PC -> Phone E2EE reverse control) loopback + crypto round-trip check
            byte[] hNonce = new byte[32];
            byte[] cNonce = new byte[32];
            for (int i = 0; i < 32; i++) { hNonce[i] = (byte)(i + 1); cNonce[i] = (byte)(i + 33); }
            byte[] macGood = PdsrProtocol.ComputeAuthMac("ab3k9m", hNonce, cNonce);
            byte[] macBad = PdsrProtocol.ComputeAuthMac("wrong1", hNonce, cNonce);
            Check(PdsrProtocol.ConstantTimeEquals(macGood, PdsrProtocol.ComputeAuthMac("ab3k9m", hNonce, cNonce)), "PDSR1 auth MAC deterministic");
            Check(!PdsrProtocol.ConstantTimeEquals(macGood, macBad), "PDSR1 rejects wrong password MAC");
            byte[] pEnc, pMac;
            PdsrProtocol.DeriveSessionKeys("ab3k9m", hNonce, cNonce, out pEnc, out pMac);
            var pCipher = new PdsrProtocol.Cipher(pEnc, pMac);
            using (var ms = new MemoryStream())
            {
                byte[] cmdBytes = Encoding.UTF8.GetBytes("{\"cmd\":\"tap\",\"x\":0.5,\"y\":0.5}");
                pCipher.WriteFrame(ms, PdsrProtocol.DirPcToPhone, 0, PdsrProtocol.MsgControl, cmdBytes);
                ms.Position = 0;
                byte[] outPay;
                byte outType = pCipher.ReadFrame(ms, PdsrProtocol.DirPcToPhone, 0, out outPay);
                Check(outType == PdsrProtocol.MsgControl && Encoding.UTF8.GetString(outPay) == "{\"cmd\":\"tap\",\"x\":0.5,\"y\":0.5}",
                    "PDSR1 encrypted frame round-trip");
            }
            bool tamperThrown = false;
            try
            {
                byte[] body = pCipher.EncryptFrame(PdsrProtocol.DirPhoneToPc, 2, PdsrProtocol.MsgHello, Encoding.UTF8.GetBytes("ok"));
                body[20] ^= 0xFF;
                byte[] ignored;
                pCipher.DecryptFrame(PdsrProtocol.DirPhoneToPc, 2, body, out ignored);
            }
            catch (IOException) { tamperThrown = true; }
            Check(tamperThrown, "PDSR1 rejects tampered frame");

            Console.WriteLine("Windows update PASS: {0} checks (ephemeral key, synthetic archive, offline + beta session + PDSR1)", count);
        }
    }
}
