using System;
using System.IO;
using System.Linq;

namespace Pangdu.Link
{
    internal static class NativeAndCommanderChecks
    {
        private static int passed;
        private static void Assert(bool ok, string msg)
        {
            if (!ok) throw new InvalidOperationException("NativeAndCommanderChecks failed: " + msg);
            passed++;
        }

        internal static void Test(string folder)
        {
            passed = 0;

            // 1. RelayNodePool defaults + custom node add/remove + one-click pangdu://setup import
            var pool = new RelayNodePool();
            string sampleKey = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=";
#if PANGDU_OPENSOURCE
            Assert(pool.Nodes.Count == 0 && pool.ActivePrimary() == null, "Open-source build has zero built-in personal relay nodes");
            var imported = pool.ImportSetupUri("pangdu://setup?name=SelfHost&region=CN&id=relay.example.com:21116&relay=relay.example.com:21117&key=" + Uri.EscapeDataString(sampleKey) + "&control=https%3A%2F%2Frelay.example.com%2Fpangdu-relay");
            Assert(pool.Nodes.Count == 1 && pool.ActivePrimary().Id == imported.Id && imported.IdServer == "relay.example.com:21116", "Open-source setup URI imports self-hosted server cleanly");
            var custom = pool.AddCustom("备用测试", "JP", "jp.example.com:21116", "jp.example.com:21117", sampleKey, "https://jp.example.com/pangdu-relay");
            Assert(pool.Nodes.Count == 2 && custom.RelayServer == "jp.example.com:21117", "Custom relay node added");
            Assert(pool.SetPrimary(custom.Id) && pool.ActivePrimary().Id == custom.Id, "Primary relay node switchable for next dial");
            Assert(pool.RemoveNode(custom.Id) && pool.Nodes.Count == 1 && pool.ActivePrimary().Enabled, "Custom node removed cleanly");
#else
            Assert(pool.Nodes.Count == 1, "1 abstracted official placeholder node before login");
            Assert(pool.ActivePrimary().Id == "official" && pool.ActivePrimary().Name == "官方中转" && pool.ActivePrimary().IdServer == "" && pool.ActivePrimary().RelayServer == "", "Zero hardcoded bare IPs or private keys in official build");

            var custom = pool.AddCustom("东京测试", "JP", "jp.example.com:21126", "jp.example.com:21127", "", "https://jp.example.com/pangdu-relay");
            Assert(pool.Nodes.Count == 2 && custom.RelayServer == "jp.example.com:21127", "Custom relay node added");
            Assert(pool.SetPrimary(custom.Id) && pool.ActivePrimary().Id == custom.Id, "Primary relay node switchable for next dial");
            Assert(pool.RemoveNode(custom.Id) && pool.Nodes.Count == 1 && pool.ActivePrimary().Enabled, "Custom node removed cleanly");
            var authNodes = new System.Collections.Generic.List<RelayServerNode> {
                new RelayServerNode { Id = "official", Name = "官方中转", Region = "OFFICIAL", IdServer = "sg.example.com:21126", RelayServer = "sg.example.com:21127", IsPrimary = true, BuiltIn = true }
            };
            Assert(pool.ApplyAuthorizedNodes(authNodes) && pool.ActivePrimary().IdServer == "sg.example.com:21126", "Server-authorized official node applied dynamically");
            var imported = pool.ImportSetupUri("pangdu://setup?name=SelfHost&region=CN&id=relay.example.com:21116&relay=relay.example.com:21117&key=" + Uri.EscapeDataString(sampleKey) + "&control=https%3A%2F%2Frelay.example.com%2Fpangdu-relay", false);
            Assert(imported.IdServer == "relay.example.com:21116" && pool.RemoveNode(imported.Id), "One-click setup URI import works alongside official pool");
#endif

            // 1b. Tailscale/Headscale RFC 6598 100.64.0.0/10 detection, LLM secret redaction, and PowerShell prose guard
            Assert(LanNetwork.IsValidCgnatMeshIpv4("100.64.0.1") && LanNetwork.IsValidCgnatMeshIpv4("100.127.255.254"), "RFC 6598 Tailscale/Headscale Mesh IPv4 accepted");
            Assert(!LanNetwork.IsValidCgnatMeshIpv4("192.168.1.100") && !LanNetwork.IsValidCgnatMeshIpv4("198.18.0.1") && !LanNetwork.IsValidCgnatMeshIpv4("100.128.0.1"), "Non-mesh IPv4 rejected");
            string fakeSk = "sk" + "-secret1234567890abcdef";
            string redacted = CommanderHub.SanitizeSecretsForLlm("Use Bearer abcdefgh123456 with " + fakeSk + " and password=MyVpsPass99!");
            Assert(!redacted.Contains("abcdefgh123456") && !redacted.Contains(fakeSk) && !redacted.Contains("MyVpsPass99!"), "Cloud LLM sanitizer strips tokens, API keys, and passwords");
            Assert(CommanderHub.IsLikelyNaturalLanguageProse("让 Claude 和 Codex 并发检查项目状态"), "Chinese natural language prose blocked from bare PowerShell");
            Assert(!CommanderHub.IsLikelyNaturalLanguageProse("git status --short") && !CommanderHub.IsLikelyNaturalLanguageProse("Get-ChildItem -Path ."), "Valid PowerShell commands allowed");

            // 2. TunnelPreferences persists CommanderConfig & RelayNodePool safely
            string prefPath = Path.Combine(folder, "prefs-b57-" + Guid.NewGuid().ToString("N") + ".json");
            var prefs = new TunnelPreferences { AccessPassword = "test57pw", NativeP2pPassword = "native57pw" };
            prefs.Commander.Mode = "local_cli";
            prefs.Commander.LocalCliTool = "codex";
            prefs.Commander.SyncNativeCliHistory = true;
            prefs.Save(prefPath);
            var reloaded = TunnelPreferences.Load(prefPath);
            Assert(reloaded.Commander.Mode == "local_cli" && reloaded.Commander.LocalCliTool == "codex", "Commander config persisted");
            Assert(reloaded.NativeP2pPassword == "native57pw", "Native 60FPS password DPAPI persisted");
#if PANGDU_OPENSOURCE
            Assert(reloaded.RelayPool.Nodes.Count == 0, "Open-source RelayNodePool stays empty until user configures a server");
#else
            Assert(reloaded.RelayPool.Nodes.Count == 1 && reloaded.RelayPool.Nodes[0].Id == "official", "Official RelayNodePool persisted cleanly");
#endif
            try { File.Delete(prefPath); } catch { }

            // 3. CommanderHub multi-instance numbering, native session IDs, and y/n feedback cards
            var hub = new AiControlHub(() => reloaded, () => { });
            string receivedInput = "";
            var s1 = hub.LiveAgents.RegisterExternal("s1", "claude", "Claude Code", folder, "full", "commander", "task1", () => { }, txt => receivedInput = txt);
            var s2 = hub.LiveAgents.RegisterExternal("s2", "claude", "Claude Code", folder, "full", "commander", "task2", () => { }, txt => { });
            Assert(s1.Label == "Claude #1" && s2.Label == "Claude #2", "Multi-instance auto-numbering works");
            Assert(s1.ResumeCommand.StartsWith("claude --resume ", StringComparison.Ordinal), "Claude native --resume command generated");

            s1.AppendOutput("Do you want to proceed? (y/n)");
            var waitMsg = hub.Commander.SnapshotMessages().LastOrDefault(m => m.FeedbackCards.Any(c => c.State == "wait"));
            Assert(waitMsg != null, "Worker y/n prompt auto-emits Commander feedback card");
            Assert(hub.Commander.ReplyFeedback("s1", true) && receivedInput == "y\r", "Feedback card approval pipes y to worker");
            s1.Complete("done", 0);
            Assert(hub.Commander.SnapshotMessages().Any(m => m.FeedbackCards.Any(c => c.State == "done" && c.SessionId == "s1")), "Worker completion emits feedback card");
            hub.Dispose();

            // 4. NativeRemoteBridge formatting, hidden single-password TOML sync & zero-JPEG check
            Assert(NativeRemoteBridge.FormatNineDigits("241498194") == "241 498 194", "Native 9-digit formatting");
            Assert(NativeRemoteBridge.HasValidNativeIdFormat("241 498 194") && !NativeRemoteBridge.HasValidNativeIdFormat("123"), "Native ID validator");
            string appName = NativeRemoteBridge.ResolveAppName(pool.ActivePrimary());
#if PANGDU_OPENSOURCE
            string expectedApp = "胖嘟远程-" + NativeRemoteBridge.ComputeSha256Hex("relay.example.com:21116\n" + sampleKey).Substring(0, 24);
            Assert(appName == expectedApp, "Open-source profile-scoped appName matches custom self-hosted node hash");
#else
            Assert(appName == "胖嘟远程", "Official PangduStream profile uses clean base appName");
#endif
            string tomlDir = Path.Combine(folder, "native-cfg-" + Guid.NewGuid().ToString("N"));
            Directory.CreateDirectory(tomlDir);
            File.WriteAllText(Path.Combine(tomlDir, appName + ".toml"), "enc_id = '00abc'\npassword = 'old'\nsalt = 'xyz'\n\n[keys_confirmed]\n\"k\" = true\n", Frames.Utf8);
            File.WriteAllText(Path.Combine(tomlDir, appName + "2.toml"), "serial = 0\n\n[options]\nlocal-ip-addr = '192.168.1.2'\n", Frames.Utf8);
            Assert(NativeRemoteBridge.ApplyUnifiedPasswordToConfigDir(tomlDir, "Unified99!", appName), "Unified password written to profile-scoped native config");
            string mainText = File.ReadAllText(Path.Combine(tomlDir, appName + ".toml"), Frames.Utf8);
            string optText = File.ReadAllText(Path.Combine(tomlDir, appName + "2.toml"), Frames.Utf8);
            string localText = File.ReadAllText(Path.Combine(tomlDir, appName + "_local.toml"), Frames.Utf8);
            Assert(mainText.Contains("password = \"Unified99!\"") && mainText.Contains("enc_id = '00abc'") && mainText.Contains("[keys_confirmed]"), "Main TOML preserves identity and updates unified password");
            Assert(optText.Contains("access-mode = 'full'") && optText.Contains("direct-server = 'Y'") && optText.Contains("custom-fps = '60'"), "Options TOML enables unattended full access, LAN direct 21118, and 60FPS");
            Assert(localText.Contains("enable-udp-punch = 'Y'") && localText.Contains("enable-tcp-punch = 'Y'"), "Local TOML explicitly enables UDP/TCP P2P hole-punching");
            try { Directory.Delete(tomlDir, true); } catch { }

            // 5. Honest Commander badge (never claims active Cloud API when ApiKey empty) & Tray mutex suppression lifecycle
            var emptyApiCfg = new CommanderConfig { Mode = "api", ApiKey = "", LocalCliTool = "claude" };
            Assert(!emptyApiCfg.HasRealCloudApiKey() && emptyApiCfg.BadgeText().Contains("未填 API Key"), "Commander badge honestly discloses missing API key");
            var realApiCfg = new CommanderConfig { Mode = "api", ApiBaseUrl = "https://api.example.com/v1", ApiKey = "sk-test-123456", ApiModel = "GPT-6.3 Astra" };
            Assert(realApiCfg.HasRealCloudApiKey() && realApiCfg.BadgeText() == "API · GPT-6.3 Astra", "Commander badge activates Cloud API mode only with real key");
            NativeRemoteBridge.SuppressNativeTrayIcons(pool.ActivePrimary());
            NativeRemoteBridge.ReleaseTraySuppressionMutexes();

            // 6. PangduStreamHostBridge native PC-to-PC graphical viewer launcher checks
            Assert(PangduStreamHostBridge.NormalizeDirectStreamEndpoint("192.168.1.50") == "192.168.1.50:21128", "Bare IPv4 maps to stream port 21128");
            Assert(PangduStreamHostBridge.NormalizeDirectStreamEndpoint("192.168.1.50:21120") == "192.168.1.50:21128", "Control tunnel port 21120 remaps to stream port 21128");
            Assert(PangduStreamHostBridge.NormalizeDirectStreamEndpoint("127.0.0.1:29999") == "127.0.0.1:29999", "Custom direct stream port preserved");
            Assert(PangduStreamHostBridge.NormalizeDirectStreamEndpoint("2001:db8::1") == "[2001:db8::1]:21128", "Bare IPv6 bracketed with port 21128");
            Assert(PangduStreamHostBridge.LooksLikeDirectAddress("192.168.1.102") && !PangduStreamHostBridge.LooksLikeDirectAddress("508 769 757"), "Direct address vs 9-digit device code detection");
            var viewPool = new RelayNodePool();
            var vn1 = viewPool.AddCustom("N1", "SG", "203.0.113.10:21126", "203.0.113.10:21127", "", "");
            viewPool.AddCustom("N2", "US", "198.51.100.20:21126", "198.51.100.20:21127", "", "");
            var viewArgs = PangduStreamHostBridge.BuildViewerArgs("508 769 757", "192.168.1.50:21120", vn1, viewPool, @"C:\bin\pangdu-stream-cap.exe", @"C:\cfg\ticket", "PC-A");
            string joinedViewArgs = String.Join(" ", viewArgs.ToArray());
            Assert(viewArgs.Contains("-view") && viewArgs.Contains("-password-stdin") && !joinedViewArgs.Contains("-password "), "Viewer launcher uses -view and -password-stdin with zero CLI password");
            Assert(joinedViewArgs.Contains("-direct 192.168.1.50:21128") && joinedViewArgs.Contains("-device-code 508769757"), "Viewer launcher combines LAN direct hint and 9-digit code");
            Assert(joinedViewArgs.Contains("-server 203.0.113.10:21126") && joinedViewArgs.Contains("-extra-servers 198.51.100.20:21126") && joinedViewArgs.Contains("-auth-token-file"), "Viewer launcher forwards multi-node signaling failover and auth ticket file");
            Assert(PangduStreamHostBridge.FormatViewerError("signaling dial_peer failed (host_offline): not found").Contains("不在线"), "Viewer error formatter translates host_offline");
            Assert(PangduStreamHostBridge.FormatViewerError("authentication rejected (bad_auth): invalid").Contains("密码不正确"), "Viewer error formatter translates bad password");
            Assert(PangduStreamHostBridge.FormatViewerError("signaling dial_peer failed (auth_required): token").Contains("登录胖嘟账号"), "Viewer error formatter translates auth_required");

            Console.WriteLine("NativeAndCommander PASS: {0} checks (3-region RelayPool, Unified Single-Password Sync, Tray Mutex Suppress, Real Commander, PC Viewer Bridge)", passed);
        }
    }
}
