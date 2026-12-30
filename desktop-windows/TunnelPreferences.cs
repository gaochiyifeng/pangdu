using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Security.Cryptography;
using System.Text;
using System.Text.RegularExpressions;

namespace Pangdu.Link
{
    internal sealed class SavedRemotePeer
    {
        internal string Name = "";
        internal string DeviceCode = "";
        internal string NativeP2pId = "";
        internal string Host = "";
        internal int Port = TunnelPreferences.DefaultDirectPort;
        internal string Fingerprint = "";
        internal string Relay = TunnelPreferences.DefaultRelayHint;
        internal string AccessPassword = "";
    }

    // User preferences for zero-config direct TCP listener, blind WSS relay, unattended access password,
    // AI commander + multi-instance terminals, configurable 3-region relay pool, and PC-to-PC native 60FPS peers.
    internal sealed class TunnelPreferences
    {
        internal const int DefaultDirectPort = 21120;
        internal const string DefaultRelayHint = BrandDefaults.ControlRelayUrl;

        internal int DirectPort = DefaultDirectPort;
        internal bool DirectEnabled = true;
        internal string RelayUrl = DefaultRelayHint;
        internal bool RelayEnabled = BrandDefaults.ControlRelayUrl.Length > 0;

        // Unattended access password (allows Phone or another PC to connect over LAN or Relay with ZERO clicks!)
        internal string AccessPassword = "";
        internal string NativeP2pPassword = ""; // Optional permanent password for 0-click native 60FPS P2P viewer

        // Conservative security defaults across ALL builds (manual pairing approval, prompt before remote control,
        // smart AI permission, workspace-scoped agent). Existing user preferences in tunnel.json are preserved.
        internal bool RequireManualPairApproval = true;
        internal bool AiTerminalEnabled = true;
        internal bool RemoteDesktopAutoAccept = false;
        internal string AiPermissionMode = "smart";         // "free" | "smart" | "strict"
        internal string AgentPermissionMode = "workspace";  // "full" | "workspace" | "readonly"
        internal CommanderConfig Commander = new CommanderConfig();
        internal RelayNodePool RelayPool = new RelayNodePool();
        internal List<string> Workspaces = new List<string>();
        internal List<string> CustomAgents = new List<string>();
        internal List<SavedRemotePeer> RemotePeers = new List<SavedRemotePeer>();

        internal static string DefaultPath
        {
            get
            {
                string home = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
                if (String.IsNullOrWhiteSpace(home)) throw new IOException();
                return Path.Combine(home, "Pangdu", "link", "tunnel.json");
            }
        }

        internal static string GenerateEasyPassword()
        {
            const string alphabet = "abcdefghjkmnpqrstuvwxyz23456789";
            byte[] raw = new byte[8];
            using (var rng = RandomNumberGenerator.Create()) rng.GetBytes(raw);
            var sb = new StringBuilder(8);
            for (int i = 0; i < 8; i++) sb.Append(alphabet[raw[i] % alphabet.Length]);
            return sb.ToString();
        }

        internal static string AccessHash(string deviceCode, string password)
        {
            string code = (deviceCode ?? "").Replace(" ", "").Trim();
            string pw = (password ?? "").Trim();
            if (code.Length != 9 || pw.Length < 4) return "";
            return PhoneProof.Hash(Frames.Utf8.GetBytes("pangdu-relay-access-v1|" + code + "|" + pw));
        }

        internal static string NormalizeAiPermission(string raw)
        {
            switch ((raw ?? "").Trim().ToLowerInvariant())
            {
                case "free": return "free";
                case "strict": return "strict";
                default: return "smart";
            }
        }

        internal static string NormalizeAgentPermission(string raw)
        {
            switch ((raw ?? "").Trim().ToLowerInvariant())
            {
                case "full": return "full";
                case "readonly": return "readonly";
                default: return "workspace";
            }
        }

        internal static string NormalizeRelayUrl(string raw, bool allowLoopback = false)
        {
            string value = (raw ?? "").Trim().TrimEnd('/');
            if (value.Length == 0) return "";
            if (value.Length > 300) throw new FormatException("中继地址过长");
            Uri uri;
            if (!Uri.TryCreate(value, UriKind.Absolute, out uri))
                throw new FormatException("请输入有效的中继地址，例如 " + BrandDefaults.RelayHintUrl);
            if (allowLoopback && (uri.Scheme == Uri.UriSchemeHttp || uri.Scheme == Uri.UriSchemeHttps) &&
                uri.IsLoopback && uri.Query.Length == 0 && uri.Fragment.Length == 0)
                return value;
            if (uri.Scheme != Uri.UriSchemeHttps || uri.IsLoopback || uri.UserInfo.Length > 0 ||
                uri.Query.Length > 0 || uri.Fragment.Length > 0 || !uri.Host.Contains(".") ||
                !Regex.IsMatch(uri.AbsolutePath, @"\A(?:/[A-Za-z0-9._-]{1,64})*\z"))
                throw new FormatException("中继地址需为 https://域名 或 https://域名/路径");
            return value;
        }

        internal static Uri RelayWebSocketUri(string normalizedBase, string suffix, bool allowLoopback = false)
        {
            string clean = NormalizeRelayUrl(normalizedBase, allowLoopback);
            if (clean.Length == 0) throw new FormatException("未配置中继地址");
            string wsBase = clean.StartsWith("https://", StringComparison.OrdinalIgnoreCase)
                ? "wss://" + clean.Substring(8)
                : "ws://" + clean.Substring(7);
            return new Uri(wsBase + suffix);
        }

        internal List<string> EffectiveWorkspaces()
        {
            var seen = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
            var list = new List<string>();
            Action<string> add = delegate(string p) {
                if (String.IsNullOrWhiteSpace(p)) return;
                try
                {
                    string full = Path.GetFullPath(p.Trim()).TrimEnd('\\');
                    if (full.Length == 2 && full[1] == ':') full += "\\";
                    if (Directory.Exists(full) && seen.Add(full)) list.Add(full);
                }
                catch { }
            };
            foreach (var w in Workspaces) add(w);
            if (list.Count == 0)
            {
                add(Environment.GetFolderPath(Environment.SpecialFolder.DesktopDirectory));
                add(Environment.GetFolderPath(Environment.SpecialFolder.MyDocuments));
                add(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile));
            }
            return list;
        }

        internal bool AddWorkspace(string folder)
        {
            if (String.IsNullOrWhiteSpace(folder)) return false;
            try
            {
                string full = Path.GetFullPath(folder.Trim()).TrimEnd('\\');
                if (full.Length == 2 && full[1] == ':') full += "\\";
                if (!Directory.Exists(full)) return false;
                if (Workspaces.Any(w => String.Equals(w, full, StringComparison.OrdinalIgnoreCase))) return false;
                if (Workspaces.Count >= 32) return false;
                Workspaces.Insert(0, full);
                return true;
            }
            catch { return false; }
        }

        internal bool RemoveWorkspace(string folder)
        {
            if (String.IsNullOrWhiteSpace(folder)) return false;
            return Workspaces.RemoveAll(w => String.Equals(w, folder.Trim(), StringComparison.OrdinalIgnoreCase)) > 0;
        }

        internal bool AddCustomAgent(string exePath)
        {
            if (String.IsNullOrWhiteSpace(exePath)) return false;
            try
            {
                string full = Path.GetFullPath(exePath.Trim());
                if (!File.Exists(full)) return false;
                if (CustomAgents.Any(a => String.Equals(a, full, StringComparison.OrdinalIgnoreCase))) return false;
                if (CustomAgents.Count >= 16) return false;
                CustomAgents.Add(full);
                return true;
            }
            catch { return false; }
        }

        internal void UpsertPeer(SavedRemotePeer peer)
        {
            if (peer == null) return;
            RemotePeers.RemoveAll(p =>
                (!String.IsNullOrEmpty(peer.DeviceCode) && p.DeviceCode == peer.DeviceCode) ||
                (!String.IsNullOrEmpty(peer.Host) && String.Equals(p.Host, peer.Host, StringComparison.OrdinalIgnoreCase)));
            RemotePeers.Insert(0, peer);
            if (RemotePeers.Count > 24) RemotePeers.RemoveRange(24, RemotePeers.Count - 24);
        }

        private static string ProtectSecret(string plain)
        {
            if (String.IsNullOrEmpty(plain)) return "";
            try
            {
                byte[] enc = ProtectedData.Protect(Frames.Utf8.GetBytes(plain), null, DataProtectionScope.CurrentUser);
                return "dpapi:" + Convert.ToBase64String(enc);
            }
            catch { return plain; }
        }

        private static string UnprotectSecret(string raw)
        {
            if (String.IsNullOrEmpty(raw)) return "";
            if (!raw.StartsWith("dpapi:", StringComparison.Ordinal)) return raw;
            try
            {
                byte[] dec = ProtectedData.Unprotect(Convert.FromBase64String(raw.Substring(6)), null, DataProtectionScope.CurrentUser);
                return Frames.Utf8.GetString(dec);
            }
            catch { return ""; }
        }

        internal static TunnelPreferences Load(string path = null)
        {
            var prefs = new TunnelPreferences();
            string target = path ?? DefaultPath;
            bool needSave = false;
            try
            {
                if (File.Exists(target) && (File.GetAttributes(target) & FileAttributes.ReparsePoint) == 0)
                {
                    var map = Frames.Parse(File.ReadAllText(target, Frames.Utf8));
                    if (map.ContainsKey("directPort"))
                    {
                        int p = map.Number("directPort");
                        if (p >= 1 && p <= 65535) prefs.DirectPort = p;
                    }
                    if (map.ContainsKey("directEnabled") && map["directEnabled"] is bool)
                        prefs.DirectEnabled = (bool)map["directEnabled"];
                    if (map.ContainsKey("relayUrl"))
                        prefs.RelayUrl = NormalizeRelayUrl(map.Text("relayUrl"));
                    if (map.ContainsKey("relayEnabled") && map["relayEnabled"] is bool)
                        prefs.RelayEnabled = (bool)map["relayEnabled"] && prefs.RelayUrl.Length > 0;
                    if (map.ContainsKey("accessPassword"))
                        prefs.AccessPassword = UnprotectSecret(map.Text("accessPassword"));
                    if (map.ContainsKey("nativeP2pPassword"))
                        prefs.NativeP2pPassword = UnprotectSecret(map.Text("nativeP2pPassword"));
                    if (map.ContainsKey("requireManualPairApproval") && map["requireManualPairApproval"] is bool)
                        prefs.RequireManualPairApproval = (bool)map["requireManualPairApproval"];
                    if (map.ContainsKey("aiTerminalEnabled") && map["aiTerminalEnabled"] is bool)
                        prefs.AiTerminalEnabled = (bool)map["aiTerminalEnabled"];
                    if (map.ContainsKey("remoteDesktopAutoAccept") && map["remoteDesktopAutoAccept"] is bool)
                        prefs.RemoteDesktopAutoAccept = (bool)map["remoteDesktopAutoAccept"];
                    if (map.ContainsKey("aiPermissionMode"))
                        prefs.AiPermissionMode = NormalizeAiPermission(map.Text("aiPermissionMode"));
                    if (map.ContainsKey("agentPermissionMode"))
                        prefs.AgentPermissionMode = NormalizeAgentPermission(map.Text("agentPermissionMode"));
                    if (map.ContainsKey("commander") && map["commander"] is Dictionary<string, object>)
                    {
                        var cd = (Dictionary<string, object>)map["commander"];
                        prefs.Commander = new CommanderConfig {
                            Mode = cd.Text("mode") == "local_cli" ? "local_cli" : "api",
                            ApiModel = cd.Text("apiModel") ?? "",
                            ApiBaseUrl = cd.Text("apiBaseUrl") ?? "",
                            ApiKey = UnprotectSecret(cd.Text("apiKey")),
                            LocalCliTool = String.IsNullOrWhiteSpace(cd.Text("localCliTool")) ? "claude" : cd.Text("localCliTool"),
                            AutoFeedback = !cd.ContainsKey("autoFeedback") || (cd["autoFeedback"] is bool && (bool)cd["autoFeedback"]),
                            SyncNativeCliHistory = !cd.ContainsKey("syncNativeCliHistory") || (cd["syncNativeCliHistory"] is bool && (bool)cd["syncNativeCliHistory"])
                        };
                    }
                    if (map.ContainsKey("relayPool") && map["relayPool"] is Dictionary<string, object>)
                    {
                        var rp = (Dictionary<string, object>)map["relayPool"];
                        bool af = !rp.ContainsKey("autoFailoverOnDial") || (rp["autoFailoverOnDial"] is bool && (bool)rp["autoFailoverOnDial"]);
                        bool ip4 = !rp.ContainsKey("preferIpv4Direct") || (rp["preferIpv4Direct"] is bool && (bool)rp["preferIpv4Direct"]);
                        prefs.RelayPool = RelayNodePool.FromList(rp.ContainsKey("nodes") ? rp["nodes"] : null, af, ip4);
                    }
                    if (map.ContainsKey("workspaces") && map["workspaces"] is object[])
                    {
                        foreach (object item in (object[])map["workspaces"])
                        {
                            string s = item as string;
                            if (!String.IsNullOrWhiteSpace(s) && prefs.Workspaces.Count < 32)
                                prefs.Workspaces.Add(s.Trim());
                        }
                    }
                    if (map.ContainsKey("customAgents") && map["customAgents"] is object[])
                    {
                        foreach (object item in (object[])map["customAgents"])
                        {
                            string s = item as string;
                            if (!String.IsNullOrWhiteSpace(s) && prefs.CustomAgents.Count < 16)
                                prefs.CustomAgents.Add(s.Trim());
                        }
                    }
                    if (map.ContainsKey("remotePeers") && map["remotePeers"] is object[])
                    {
                        foreach (object item in (object[])map["remotePeers"])
                        {
                            var d = item as Dictionary<string, object>;
                            if (d == null) continue;
                            prefs.RemotePeers.Add(new SavedRemotePeer {
                                Name = d.Text("name"),
                                DeviceCode = d.Text("deviceCode"),
                                NativeP2pId = d.ContainsKey("nativeP2pId") ? d.Text("nativeP2pId") : "",
                                Host = d.Text("host"),
                                Port = d.ContainsKey("port") ? d.Number("port") : DefaultDirectPort,
                                Fingerprint = d.Text("fingerprint"),
                                Relay = d.Text("relay"),
                                AccessPassword = UnprotectSecret(d.Text("accessPassword"))
                            });
                        }
                    }
                }
            }
            catch { }
            if (String.IsNullOrWhiteSpace(prefs.AccessPassword) || prefs.AccessPassword.Length < 4)
            {
                prefs.AccessPassword = GenerateEasyPassword();
                needSave = true;
            }
            if (needSave) { try { prefs.Save(target); } catch { } }
            return prefs;
        }

        internal void Save(string path = null)
        {
            string target = path ?? DefaultPath;
            string dir = Path.GetDirectoryName(target);
            if (!String.IsNullOrEmpty(dir)) Directory.CreateDirectory(dir);
            if (String.IsNullOrWhiteSpace(AccessPassword) || AccessPassword.Length < 4)
                AccessPassword = GenerateEasyPassword();
            string json = Frames.Json(new {
                directPort = DirectPort,
                directEnabled = DirectEnabled,
                relayUrl = RelayUrl,
                relayEnabled = RelayEnabled && RelayUrl.Length > 0,
                accessPassword = ProtectSecret(AccessPassword),
                nativeP2pPassword = ProtectSecret(NativeP2pPassword),
                requireManualPairApproval = RequireManualPairApproval,
                aiTerminalEnabled = AiTerminalEnabled,
                remoteDesktopAutoAccept = RemoteDesktopAutoAccept,
                aiPermissionMode = NormalizeAiPermission(AiPermissionMode),
                agentPermissionMode = NormalizeAgentPermission(AgentPermissionMode),
                commander = new {
                    mode = Commander.Mode,
                    apiModel = Commander.ApiModel,
                    apiBaseUrl = Commander.ApiBaseUrl,
                    apiKey = ProtectSecret(Commander.ApiKey),
                    localCliTool = Commander.LocalCliTool,
                    autoFeedback = Commander.AutoFeedback,
                    syncNativeCliHistory = Commander.SyncNativeCliHistory
                },
                relayPool = RelayPool.ToDto(),
                workspaces = Workspaces.ToArray(),
                customAgents = CustomAgents.ToArray(),
                remotePeers = RemotePeers.Select(p => new {
                    name = p.Name,
                    deviceCode = p.DeviceCode,
                    nativeP2pId = p.NativeP2pId,
                    host = p.Host,
                    port = p.Port,
                    fingerprint = p.Fingerprint,
                    relay = p.Relay,
                    accessPassword = ProtectSecret(p.AccessPassword)
                }).ToArray()
            });
            File.WriteAllText(target, json, Frames.Utf8);
        }
    }
}
