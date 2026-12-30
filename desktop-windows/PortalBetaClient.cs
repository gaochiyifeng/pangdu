using System;
using System.Collections.Generic;
using System.Globalization;
using System.IO;
using System.Net;
using System.Security.Cryptography;
using System.Text;
using System.Web.Script.Serialization;

namespace Pangdu.Link
{
    internal sealed class PortalBetaSession
    {
        internal string PortalBaseUrl = PortalBetaClient.DefaultPortalBase;
        internal string AccessToken = "";
        internal string RefreshToken = "";
        internal string Email = "";
        internal string Nickname = "";
        internal string Role = "user";
        internal string ReleaseTrack = "stable";

        internal bool IsSignedIn
        {
            get { return !String.IsNullOrWhiteSpace(PortalBaseUrl) && (!String.IsNullOrEmpty(AccessToken) || !String.IsNullOrEmpty(RefreshToken)); }
        }

        internal bool IsBetaEligible
        {
            get { return String.Equals(Role, "admin", StringComparison.OrdinalIgnoreCase) || String.Equals(ReleaseTrack, "beta", StringComparison.OrdinalIgnoreCase); }
        }
    }

    internal sealed class PortalBetaReleaseInfo
    {
        internal string Id = "";
        internal string Platform = "windows";
        internal string VersionName = "";
        internal int VersionCode;
        internal string Sha256 = "";
        internal long SizeBytes;
        internal string FileName = "";
        internal string DownloadUrl = "";
        internal string DownloadPath = "";
        internal bool RequiresAuthDownload;
        internal string Notes = "";
        internal bool Forced;
    }

    internal sealed class PortalSiteConfig
    {
        internal bool EmailVerificationRequired = true;
        internal bool BetaApplyEnabled = true;
    }

    internal sealed class PortalBetaApplicationInfo
    {
        internal string Id = "";
        internal string Platform = "windows";
        internal string DeviceInfo = "";
        internal string Reason = "";
        internal string Status = "";
        internal string AdminNote = "";
        internal string AssignedReleaseId = "";
        internal string CreatedAt = "";
        internal string ReviewedAt = "";
    }

    internal sealed class PortalBetaCheckResult
    {
        internal bool Eligible;
        internal bool UpdateAvailable;
        internal string ReleaseTrack = "stable";
        internal string Role = "user";
        internal PortalBetaReleaseInfo Release;
    }

    internal sealed class PortalWindowsStableRelease
    {
        internal string Version = "";
        internal int Batch;
        internal string Date = "";
        internal string Url = "";
        internal string Sha256 = "";
        internal long SizeBytes;
        internal string Notes = "";
        internal string FileName
        {
            get
            {
                try
                {
                    var u = new Uri(Url);
                    string seg = Path.GetFileName(u.AbsolutePath);
                    if (!String.IsNullOrWhiteSpace(seg)) return seg;
                }
                catch { }
                return "pangdu-link-" + Version + "-b" + Batch + "-windows.zip";
            }
        }
    }

    internal sealed class PortalRelayTicketResult
    {
        internal string Ticket = "";
        internal long ExpiresAt;
        internal int TtlSeconds = 900;
        internal string Tier = "official";
        internal string ControlRelayUrl = "";
        internal List<RelayServerNode> Nodes = new List<RelayServerNode>();
    }

    internal static class PortalRelayTicketManager
    {
        private static readonly object Gate = new object();
        private static string cachedTicket = "";
        private static long cachedExpiresAt;
        private static long lastAttemptUnix;
        private static string cachedTier = "";
        private static long lastHeartbeatUnix;

        internal static string TicketFilePath
        {
            get
            {
                string dir = Path.Combine(
                    Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
                    "Pangdu", "link");
                return Path.Combine(dir, ".relay-ticket");
            }
        }

        internal static string CachedTier { get { lock (Gate) { return cachedTier; } } }

        internal static void Clear()
        {
            lock (Gate)
            {
                cachedTicket = "";
                cachedExpiresAt = 0;
                lastAttemptUnix = 0;
                cachedTier = "";
                lastHeartbeatUnix = 0;
            }
            try { if (File.Exists(TicketFilePath)) File.Delete(TicketFilePath); } catch { }
        }

        internal static string GetTicketOrEmpty(bool allowRefresh = true)
        {
            long now = DateTimeOffset.UtcNow.ToUnixTimeSeconds();
            lock (Gate)
            {
                if (!String.IsNullOrEmpty(cachedTicket) && cachedExpiresAt > now + 120)
                    return cachedTicket;
                if (!allowRefresh || now - lastAttemptUnix < 15)
                    return cachedTicket;
                lastAttemptUnix = now;
            }
            try
            {
                var client = new PortalBetaClient();
                var sess = client.LoadSession();
                if (!sess.IsSignedIn) return "";
                var res = client.FetchRelayTicket();
                Store(res);
                return res.Ticket;
            }
            catch
            {
                lock (Gate) { return cachedTicket; }
            }
        }

        internal static PortalRelayTicketResult RefreshAndSync(RelayNodePool pool, bool force = false)
        {
            long now = DateTimeOffset.UtcNow.ToUnixTimeSeconds();
            if (!force)
            {
                lock (Gate)
                {
                    if (!String.IsNullOrEmpty(cachedTicket) && cachedExpiresAt > now + 180)
                        return null;
                }
            }
            var client = new PortalBetaClient();
            var sess = client.LoadSession();
            if (!sess.IsSignedIn) return null;
            var res = client.FetchRelayTicket();
            Store(res);
            if (pool != null && res.Nodes != null && res.Nodes.Count > 0)
            {
                pool.ApplyAuthorizedNodes(res.Nodes);
            }
            return res;
        }

        internal static bool ReportHeartbeatIfDue(
            string deviceCode,
            string hostName,
            string[] lanIps,
            string[] lanIpv6s,
            string meshIp,
            int streamPort,
            int controlPort,
            string hostId,
            string appVersion,
            bool force = false)
        {
            if (String.IsNullOrWhiteSpace(deviceCode)) return false;
            long now = DateTimeOffset.UtcNow.ToUnixTimeSeconds();
            lock (Gate)
            {
                if (!force && now - lastHeartbeatUnix < 45) return false;
                lastHeartbeatUnix = now;
            }
            try
            {
                var client = new PortalBetaClient();
                var sess = client.LoadSession();
                if (!sess.IsSignedIn) return false;
                return client.ReportDeviceHeartbeat(
                    deviceCode, hostName, lanIps, lanIpv6s, meshIp, streamPort, controlPort, hostId, appVersion);
            }
            catch
            {
                return false;
            }
        }

        private static void Store(PortalRelayTicketResult res)
        {
            if (res == null || String.IsNullOrEmpty(res.Ticket)) return;
            lock (Gate)
            {
                cachedTicket = res.Ticket;
                cachedExpiresAt = res.ExpiresAt;
                cachedTier = res.Tier ?? "";
                lastAttemptUnix = DateTimeOffset.UtcNow.ToUnixTimeSeconds();
            }
            try
            {
                string path = TicketFilePath;
                string dir = Path.GetDirectoryName(path);
                if (!String.IsNullOrEmpty(dir)) Directory.CreateDirectory(dir);
                File.WriteAllText(path, res.Ticket + "\n", new UTF8Encoding(false));
            }
            catch { }
        }
    }

    internal sealed class PortalBetaClient
    {
        internal const string DefaultPortalBase = BrandDefaults.PortalBaseUrl;
        private static readonly UTF8Encoding Utf8 = new UTF8Encoding(false, true);
        private static readonly JavaScriptSerializer Json = new JavaScriptSerializer { MaxJsonLength = 1024 * 1024 };
        private static readonly object RefreshGate = new object();
        private readonly string storePath;
        private readonly bool allowLoopbackHttp;

        internal PortalBetaClient(string dataDir = null, bool allowLoopbackHttp = false)
        {
            string dir = dataDir ?? Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Pangdu", "link");
            storePath = Path.Combine(dir, "portal-beta-session.dat");
            this.allowLoopbackHttp = allowLoopbackHttp;
        }

        internal PortalBetaSession LoadSession()
        {
            try
            {
                if (!File.Exists(storePath)) return new PortalBetaSession();
                byte[] cipher = File.ReadAllBytes(storePath);
                byte[] plain = ProtectedData.Unprotect(cipher, null, DataProtectionScope.CurrentUser);
                var map = Json.Deserialize<Dictionary<string, object>>(Utf8.GetString(plain));
                if (map == null) return new PortalBetaSession();
                string baseUrl = ReadStr(map, "portalBaseUrl");
                return new PortalBetaSession {
                    PortalBaseUrl = String.IsNullOrWhiteSpace(baseUrl) ? DefaultPortalBase : baseUrl,
                    AccessToken = ReadStr(map, "accessToken"),
                    RefreshToken = ReadStr(map, "refreshToken"),
                    Email = ReadStr(map, "email"),
                    Nickname = ReadStr(map, "nickname"),
                    Role = ReadStr(map, "role", "user"),
                    ReleaseTrack = ReadStr(map, "releaseTrack", "stable")
                };
            }
            catch
            {
                return new PortalBetaSession();
            }
        }

        internal void SaveSession(PortalBetaSession session)
        {
            string dir = Path.GetDirectoryName(storePath);
            if (!String.IsNullOrEmpty(dir)) Directory.CreateDirectory(dir);
            string serialized = Json.Serialize(new Dictionary<string, object> {
                { "portalBaseUrl", (session.PortalBaseUrl ?? "").Trim().TrimEnd('/') },
                { "accessToken", session.AccessToken ?? "" },
                { "refreshToken", session.RefreshToken ?? "" },
                { "email", session.Email ?? "" },
                { "nickname", session.Nickname ?? "" },
                { "role", session.Role ?? "user" },
                { "releaseTrack", session.ReleaseTrack ?? "stable" }
            });
            byte[] cipher = ProtectedData.Protect(Utf8.GetBytes(serialized), null, DataProtectionScope.CurrentUser);
            File.WriteAllBytes(storePath, cipher);
        }

        internal void ClearAuthKeepBaseUrl()
        {
            var cur = LoadSession();
            SaveSession(new PortalBetaSession { PortalBaseUrl = cur.PortalBaseUrl });
        }

        internal string NormalizeBaseUrl(string raw)
        {
            string clean = (raw ?? "").Trim().TrimEnd('/');
            Uri uri;
            if (!Uri.TryCreate(clean, UriKind.Absolute, out uri))
                throw new InvalidOperationException("请填写完整的账号服务器 HTTPS 地址。");
            bool loopback = allowLoopbackHttp && uri.Scheme == Uri.UriSchemeHttp && (uri.Host == "127.0.0.1" || uri.Host == "::1");
            if (uri.Scheme != Uri.UriSchemeHttps && !loopback)
                throw new InvalidOperationException("账号服务器必须使用 HTTPS 地址。");
            if (!String.IsNullOrEmpty(uri.UserInfo) || !String.IsNullOrEmpty(uri.Query) || !String.IsNullOrEmpty(uri.Fragment))
                throw new InvalidOperationException("服务器地址不能包含账号信息或查询参数。");
            return clean;
        }

        internal PortalSiteConfig FetchSiteConfig(string baseUrl)
        {
            string cleanBase = NormalizeBaseUrl(baseUrl);
            var resp = SendJson("GET", cleanBase + "/api/v1/site-config", null, null);
            return new PortalSiteConfig {
                EmailVerificationRequired = resp.ContainsKey("email_verification_required") ? ReadBool(resp, "email_verification_required") : true,
                BetaApplyEnabled = resp.ContainsKey("beta_apply_enabled") ? ReadBool(resp, "beta_apply_enabled") : true
            };
        }

        internal PortalBetaSession Register(string baseUrl, string email, string password, string nickname = "", string code = "")
        {
            string cleanBase = NormalizeBaseUrl(baseUrl);
            var resp = SendJson("POST", cleanBase + "/api/v1/auth/register", new Dictionary<string, object> {
                { "email", (email ?? "").Trim().ToLowerInvariant() },
                { "password", password ?? "" },
                { "nickname", (nickname ?? "").Trim() },
                { "code", (code ?? "").Trim() }
            }, null);
            string access = ReadStr(resp, "access");
            string refresh = ReadStr(resp, "refresh");
            var user = resp.ContainsKey("user") ? resp["user"] as Dictionary<string, object> : null;
            if (String.IsNullOrEmpty(access) || String.IsNullOrEmpty(refresh) || user == null)
                throw new InvalidOperationException("注册服务未返回有效凭证。");
            var session = new PortalBetaSession {
                PortalBaseUrl = cleanBase,
                AccessToken = access,
                RefreshToken = refresh,
                Email = ReadStr(user, "email", email),
                Nickname = ReadStr(user, "nickname", nickname),
                Role = ReadStr(user, "role", "user"),
                ReleaseTrack = ReadStr(user, "release_track", "stable")
            };
            SaveSession(session);
            return session;
        }

        internal PortalBetaApplicationInfo ApplyForBeta(string platform, string deviceInfo, string reason)
        {
            var resp = AuthenticatedJson("POST", "/auth/me/beta/apply", new Dictionary<string, object> {
                { "platform", String.IsNullOrWhiteSpace(platform) ? "windows" : platform.Trim().ToLowerInvariant() },
                { "deviceInfo", (deviceInfo ?? "").Trim() },
                { "reason", (reason ?? "").Trim() }
            });
            var app = resp.ContainsKey("application") ? resp["application"] as Dictionary<string, object> : null;
            if (app == null) throw new InvalidOperationException("服务器未返回申请记录。");
            return ParseApplication(app);
        }

        internal PortalBetaApplicationInfo FetchMyApplication()
        {
            var resp = AuthenticatedJson("GET", "/auth/me/beta/application", null);
            var cur = LoadSession();
            string track = ReadStr(resp, "releaseTrack", cur.ReleaseTrack);
            string role = ReadStr(resp, "role", cur.Role);
            if (track != cur.ReleaseTrack || role != cur.Role)
            {
                cur.ReleaseTrack = track;
                cur.Role = role;
                SaveSession(cur);
            }
            var app = resp.ContainsKey("application") ? resp["application"] as Dictionary<string, object> : null;
            return app == null ? null : ParseApplication(app);
        }

        private static PortalBetaApplicationInfo ParseApplication(Dictionary<string, object> app)
        {
            return new PortalBetaApplicationInfo {
                Id = ReadStr(app, "id"),
                Platform = ReadStr(app, "platform", "windows"),
                DeviceInfo = ReadStr(app, "deviceInfo"),
                Reason = ReadStr(app, "reason"),
                Status = ReadStr(app, "status"),
                AdminNote = ReadStr(app, "adminNote"),
                AssignedReleaseId = ReadStr(app, "assignedReleaseId"),
                CreatedAt = ReadStr(app, "createdAt"),
                ReviewedAt = ReadStr(app, "reviewedAt")
            };
        }

        internal bool Login(string baseUrl, string email, string password, string totp, out PortalBetaSession session)
        {
            session = null;
            string cleanBase = NormalizeBaseUrl(baseUrl);
            var resp = SendJson("POST", cleanBase + "/api/v1/auth/login", new Dictionary<string, object> {
                { "email", (email ?? "").Trim().ToLowerInvariant() },
                { "password", password ?? "" },
                { "totp", (totp ?? "").Trim() }
            }, null);
            if (ReadBool(resp, "need_totp")) return false;
            string access = ReadStr(resp, "access");
            string refresh = ReadStr(resp, "refresh");
            var user = resp.ContainsKey("user") ? resp["user"] as Dictionary<string, object> : null;
            if (String.IsNullOrEmpty(access) || String.IsNullOrEmpty(refresh) || user == null)
                throw new InvalidOperationException("登录服务未返回有效凭证。");
            session = new PortalBetaSession {
                PortalBaseUrl = cleanBase,
                AccessToken = access,
                RefreshToken = refresh,
                Email = ReadStr(user, "email", email),
                Nickname = ReadStr(user, "nickname"),
                Role = ReadStr(user, "role", "user"),
                ReleaseTrack = ReadStr(user, "release_track", "stable")
            };
            SaveSession(session);
            return true;
        }

        internal void Logout()
        {
            var cur = LoadSession();
            if (!String.IsNullOrWhiteSpace(cur.PortalBaseUrl) && !String.IsNullOrEmpty(cur.RefreshToken))
            {
                try
                {
                    SendJson("POST", NormalizeBaseUrl(cur.PortalBaseUrl) + "/api/v1/auth/logout",
                        new Dictionary<string, object> { { "refresh", cur.RefreshToken } }, null);
                }
                catch { }
            }
            ClearAuthKeepBaseUrl();
        }

        internal PortalBetaSession RedeemInvite(string code)
        {
            string clean = (code ?? "").Trim().ToUpperInvariant();
            if (clean.Length < 4) throw new InvalidOperationException("请输入有效的内测邀请码。");
            AuthenticatedJson("POST", "/auth/me/beta/redeem", new Dictionary<string, object> { { "code", clean } });
            return FetchMe();
        }

        internal PortalBetaSession LeaveBeta()
        {
            AuthenticatedJson("POST", "/auth/me/beta/leave", new Dictionary<string, object>());
            return FetchMe();
        }

        internal PortalBetaSession FetchMe()
        {
            var resp = AuthenticatedJson("GET", "/auth/me", null);
            var user = resp.ContainsKey("user") ? resp["user"] as Dictionary<string, object> : null;
            if (user == null) throw new InvalidOperationException("未能读取账号资料。");
            var cur = LoadSession();
            cur.Email = ReadStr(user, "email", cur.Email);
            cur.Nickname = ReadStr(user, "nickname", cur.Nickname);
            cur.Role = ReadStr(user, "role", cur.Role);
            cur.ReleaseTrack = ReadStr(user, "release_track", "stable");
            SaveSession(cur);
            return cur;
        }

        internal PortalBetaCheckResult CheckBeta(int currentVersionCode)
        {
            var resp = AuthenticatedJson("GET", "/beta/check?platform=windows&versionCode=" + currentVersionCode.ToString(CultureInfo.InvariantCulture), null);
            var cur = LoadSession();
            string track = ReadStr(resp, "releaseTrack", cur.ReleaseTrack);
            string role = ReadStr(resp, "role", cur.Role);
            if (track != cur.ReleaseTrack || role != cur.Role)
            {
                cur.ReleaseTrack = track;
                cur.Role = role;
                SaveSession(cur);
            }
            PortalBetaReleaseInfo info = null;
            var rel = resp.ContainsKey("release") ? resp["release"] as Dictionary<string, object> : null;
            if (rel != null)
            {
                info = new PortalBetaReleaseInfo {
                    Id = ReadStr(rel, "id"),
                    Platform = ReadStr(rel, "platform", "windows"),
                    VersionName = ReadStr(rel, "versionName"),
                    VersionCode = ReadInt(rel, "versionCode"),
                    Sha256 = ReadStr(rel, "sha256").ToLowerInvariant(),
                    SizeBytes = ReadLong(rel, "sizeBytes"),
                    FileName = ReadStr(rel, "fileName"),
                    DownloadUrl = ReadStr(rel, "downloadUrl"),
                    DownloadPath = ReadStr(rel, "downloadPath"),
                    RequiresAuthDownload = ReadBool(rel, "requiresAuthDownload"),
                    Notes = ReadStr(rel, "notes"),
                    Forced = ReadBool(rel, "forced")
                };
            }
            return new PortalBetaCheckResult {
                Eligible = ReadBool(resp, "eligible"),
                UpdateAvailable = ReadBool(resp, "updateAvailable"),
                ReleaseTrack = track,
                Role = role,
                Release = info
            };
        }

        internal PortalRelayTicketResult FetchRelayTicket()
        {
            var resp = AuthenticatedJson("POST", "/relay/ticket", new Dictionary<string, object>());
            var result = new PortalRelayTicketResult {
                Ticket = ReadStr(resp, "ticket"),
                ExpiresAt = ReadLong(resp, "expiresAt"),
                TtlSeconds = ReadInt(resp, "ttlSeconds"),
                Tier = ReadStr(resp, "tier", "official"),
                ControlRelayUrl = ReadStr(resp, "controlRelayUrl")
            };
            object rawNodes;
            if (resp.TryGetValue("nodes", out rawNodes) && rawNodes is System.Collections.IEnumerable && !(rawNodes is string))
            {
                foreach (var obj in (System.Collections.IEnumerable)rawNodes)
                {
                    var d = obj as Dictionary<string, object>;
                    if (d == null) continue;
                    string sigAddr = ReadStr(d, "signalAddr", ReadStr(d, "idServer"));
                    string relAddr = ReadStr(d, "relayAddr", ReadStr(d, "relayServer"));
                    string ctrlUrl = ReadStr(d, "controlRelayUrl", result.ControlRelayUrl);
                    result.Nodes.Add(new RelayServerNode {
                        Id = ReadStr(d, "id", "official"),
                        Name = ReadStr(d, "name", "官方中转"),
                        Region = ReadStr(d, "region", "OFFICIAL"),
                        IdServer = sigAddr,
                        RelayServer = relAddr,
                        PublicKey = "",
                        ControlRelayUrl = String.IsNullOrWhiteSpace(ctrlUrl) ? TunnelPreferences.DefaultRelayHint : ctrlUrl,
                        Enabled = true,
                        IsPrimary = ReadBool(d, "isPrimary"),
                        BuiltIn = true,
                        LastStatus = "已鉴权可用（登录账号自动下发）"
                    });
                }
            }
            return result;
        }

        internal bool ReportDeviceHeartbeat(
            string deviceCode,
            string hostName,
            string[] lanIps,
            string[] lanIpv6s,
            string meshIp,
            int streamPort,
            int controlPort,
            string hostId,
            string appVersion)
        {
            string digits = "";
            if (!String.IsNullOrEmpty(deviceCode))
            {
                for (int i = 0; i < deviceCode.Length; i++)
                    if (Char.IsDigit(deviceCode[i])) digits += deviceCode[i];
            }
            if (digits.Length < 6) return false;
            var sess = LoadSession();
            if (!sess.IsSignedIn) return false;
            var payload = new Dictionary<string, object> {
                { "device_code", digits },
                { "host_name", String.IsNullOrWhiteSpace(hostName) ? Environment.MachineName : hostName.Trim() },
                { "platform", "windows" },
                { "app_version", appVersion ?? "" },
                { "lan_ips", lanIps ?? new string[0] },
                { "lan_ipv6s", lanIpv6s ?? new string[0] },
                { "mesh_ip", meshIp ?? "" },
                { "stream_port", streamPort > 0 ? streamPort : 21128 },
                { "control_port", controlPort > 0 ? controlPort : 21120 },
                { "host_id", hostId ?? "" }
            };
            var resp = AuthenticatedJson("POST", "/devices/heartbeat", payload);
            return ReadBool(resp, "ok");
        }

        internal PortalWindowsStableRelease FetchWindowsStableRelease(string portalBaseUrl = null)
        {
            var cur = LoadSession();
            string rawBase = !String.IsNullOrWhiteSpace(portalBaseUrl) ? portalBaseUrl : cur.PortalBaseUrl;
            if (String.IsNullOrWhiteSpace(rawBase)) rawBase = DefaultPortalBase;
            string cleanBase = NormalizeBaseUrl(rawBase);
            var resp = SendJson("GET", cleanBase + "/releases/releases.json", null, null);
            object rawList;
            if (!resp.TryGetValue("releases", out rawList) || !(rawList is System.Collections.IEnumerable) || rawList is string)
                return null;
            PortalWindowsStableRelease fallback = null;
            foreach (var item in (System.Collections.IEnumerable)rawList)
            {
                var d = item as Dictionary<string, object>;
                if (d == null) continue;
                var win = d.ContainsKey("windows") ? d["windows"] as Dictionary<string, object> : null;
                if (win == null) continue;
                string url = ReadStr(win, "url");
                string sha = ReadStr(win, "sha256").ToLowerInvariant();
                long size = ReadLong(win, "sizeBytes");
                int batch = ReadInt(d, "batch");
                if (String.IsNullOrWhiteSpace(url) || sha.Length != 64 || size <= 0 || batch <= 0) continue;
                Uri uri;
                if (!Uri.TryCreate(url, UriKind.Absolute, out uri)) continue;
                bool loopback = allowLoopbackHttp && uri.Scheme == Uri.UriSchemeHttp && (uri.Host == "127.0.0.1" || uri.Host == "::1");
                if (uri.Scheme != Uri.UriSchemeHttps && !loopback) continue;
                var parsed = new PortalWindowsStableRelease {
                    Version = ReadStr(d, "version", WindowsRelease.CurrentName),
                    Batch = batch,
                    Date = ReadStr(d, "date"),
                    Url = url,
                    Sha256 = sha,
                    SizeBytes = size,
                    Notes = ReadStr(d, "notes")
                };
                string ch = ReadStr(d, "channel", "stable");
                if (String.Equals(ch, "stable", StringComparison.OrdinalIgnoreCase)) return parsed;
                if (fallback == null) fallback = parsed;
            }
            return fallback;
        }

        internal void DownloadVerifiedZip(string url, bool sendAuth, string expectedSha256, long expectedSize, string targetPath)
        {
            if (String.IsNullOrWhiteSpace(url) || String.IsNullOrWhiteSpace(expectedSha256) || expectedSha256.Length != 64)
                throw new InvalidOperationException("更新包校验资料不完整。");
            Uri uri;
            if (!Uri.TryCreate(url, UriKind.Absolute, out uri)) throw new InvalidOperationException("下载地址无效。");
            bool loopback = allowLoopbackHttp && uri.Scheme == Uri.UriSchemeHttp && (uri.Host == "127.0.0.1" || uri.Host == "::1");
            if (uri.Scheme != Uri.UriSchemeHttps && !loopback) throw new InvalidOperationException("更新包必须使用 HTTPS 下载。");

            string dir = Path.GetDirectoryName(Path.GetFullPath(targetPath));
            if (!String.IsNullOrEmpty(dir)) Directory.CreateDirectory(dir);
            string temp = Path.Combine(dir, ".pangdu-upd-" + Guid.NewGuid().ToString("N") + ".part");
            bool moved = false;
            try
            {
                using (var response = OpenDownload(url, sendAuth))
                using (var input = response.GetResponseStream())
                using (var sink = new FileStream(temp, FileMode.CreateNew, FileAccess.ReadWrite, FileShare.None))
                using (var sha = SHA256.Create())
                {
                    byte[] buffer = new byte[65536];
                    long total = 0;
                    int count;
                    while ((count = input.Read(buffer, 0, buffer.Length)) > 0)
                    {
                        total += count;
                        if (total > 200L * 1024 * 1024 || (expectedSize > 0 && total > expectedSize))
                            throw new InvalidDataException("下载体积超出声明大小。");
                        sink.Write(buffer, 0, count);
                    }
                    if (expectedSize > 0 && total != expectedSize)
                        throw new InvalidDataException("更新包下载不完整。");
                    sink.Position = 0;
                    string actual = BitConverter.ToString(sha.ComputeHash(sink)).Replace("-", "").ToLowerInvariant();
                    if (!String.Equals(actual, expectedSha256, StringComparison.OrdinalIgnoreCase))
                        throw new InvalidDataException("更新包 SHA-256 校验不一致，已自动丢弃。");
                }
                if (File.Exists(targetPath)) File.Delete(targetPath);
                File.Move(temp, targetPath);
                moved = true;
            }
            finally
            {
                if (!moved) { try { if (File.Exists(temp)) File.Delete(temp); } catch { } }
            }
        }

        internal static void ApplyVerifiedZipUpdateAndRestart(string verifiedZipPath)
        {
            if (String.IsNullOrWhiteSpace(verifiedZipPath) || !File.Exists(verifiedZipPath))
                throw new InvalidOperationException("找不到已校验的更新压缩包。");
            string installDir = AppDomain.CurrentDomain.BaseDirectory.TrimEnd('\\', '/');
            if (String.IsNullOrWhiteSpace(installDir) || !Directory.Exists(installDir))
                throw new InvalidOperationException("无法定位当前程序目录。");

            string guid = Guid.NewGuid().ToString("N").Substring(0, 12);
            string stageDir = Path.Combine(Path.GetTempPath(), "pangdu-upd-stage-" + guid);
            Directory.CreateDirectory(stageDir);
            string fullStage = Path.GetFullPath(stageDir).TrimEnd('\\') + "\\";
            bool hasExe = false;
            using (var zipStream = File.OpenRead(verifiedZipPath))
            using (var archive = new System.IO.Compression.ZipArchive(zipStream, System.IO.Compression.ZipArchiveMode.Read))
            {
                foreach (var entry in archive.Entries)
                {
                    if (String.IsNullOrEmpty(entry.Name)) continue;
                    string rel = entry.FullName.Replace('/', '\\').TrimStart('\\');
                    string dest = Path.GetFullPath(Path.Combine(stageDir, rel));
                    if (!dest.StartsWith(fullStage, StringComparison.OrdinalIgnoreCase))
                        throw new InvalidDataException("更新压缩包包含非法路径。");
                    string parent = Path.GetDirectoryName(dest);
                    if (!String.IsNullOrEmpty(parent)) Directory.CreateDirectory(parent);
                    using (var src = entry.Open())
                    using (var dst = new FileStream(dest, FileMode.Create, FileAccess.Write, FileShare.None))
                        src.CopyTo(dst);
                    if (String.Equals(rel, "pangdu-link.exe", StringComparison.OrdinalIgnoreCase))
                        hasExe = true;
                }
            }
            if (!hasExe)
            {
                try { Directory.Delete(stageDir, true); } catch { }
                throw new InvalidDataException("更新压缩包中缺少 pangdu-link.exe，已取消替换。");
            }

            string scriptPath = Path.Combine(Path.GetTempPath(), "pangdu-apply-" + guid + ".ps1");
            int myPid = System.Diagnostics.Process.GetCurrentProcess().Id;
            Func<string, string> esc = s => "'" + (s ?? "").Replace("'", "''") + "'";
            string ps =
                "$ErrorActionPreference = 'SilentlyContinue'\r\n" +
                "$parentPid = " + myPid + "\r\n" +
                "$stage = " + esc(stageDir) + "\r\n" +
                "$target = " + esc(installDir) + "\r\n" +
                "$zipFile = " + esc(verifiedZipPath) + "\r\n" +
                "for ($i = 0; $i -lt 60; $i++) {\r\n" +
                "  if (-not (Get-Process -Id $parentPid -ErrorAction SilentlyContinue)) { break }\r\n" +
                "  Start-Sleep -Milliseconds 250\r\n" +
                "}\r\n" +
                "Get-Process -Name 'pangdu-stream-host','pangdu-stream-cap' -ErrorAction SilentlyContinue | Stop-Process -Force\r\n" +
                "Start-Sleep -Milliseconds 350\r\n" +
                "$files = Get-ChildItem -Path $stage -Recurse -File\r\n" +
                "foreach ($f in $files) {\r\n" +
                "  $rel = $f.FullName.Substring($stage.Length).TrimStart('\\')\r\n" +
                "  $dst = Join-Path $target $rel\r\n" +
                "  $dir = Split-Path $dst -Parent\r\n" +
                "  if ($dir -and -not (Test-Path $dir)) { New-Item -ItemType Directory -Path $dir -Force | Out-Null }\r\n" +
                "  for ($try = 0; $try -lt 8; $try++) {\r\n" +
                "    try { Copy-Item -Path $f.FullName -Destination $dst -Force -ErrorAction Stop; break }\r\n" +
                "    catch { Start-Sleep -Milliseconds 300 }\r\n" +
                "  }\r\n" +
                "}\r\n" +
                "$exe = Join-Path $target 'pangdu-link.exe'\r\n" +
                "if (Test-Path $exe) { Start-Process -FilePath $exe -WorkingDirectory $target }\r\n" +
                "Remove-Item -Path $stage -Recurse -Force -ErrorAction SilentlyContinue\r\n" +
                "Remove-Item -Path $zipFile -Force -ErrorAction SilentlyContinue\r\n" +
                "Remove-Item -Path $MyInvocation.MyCommand.Path -Force -ErrorAction SilentlyContinue\r\n";
            File.WriteAllText(scriptPath, ps, new UTF8Encoding(true));

            var psi = new System.Diagnostics.ProcessStartInfo {
                FileName = "powershell.exe",
                Arguments = "-NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File \"" + scriptPath + "\"",
                UseShellExecute = false,
                CreateNoWindow = true,
                WorkingDirectory = Path.GetTempPath()
            };
            System.Diagnostics.Process.Start(psi);
        }

        internal void DownloadVerifiedBeta(PortalBetaReleaseInfo release, string targetPath)
        {
            if (release == null || String.IsNullOrEmpty(release.Sha256))
                throw new InvalidOperationException("内测版本资料不完整。");
            var session = LoadSession();
            if (!session.IsSignedIn) throw new InvalidOperationException("请先登录胖嘟账号。");
            string url = ResolveDownloadUrl(session.PortalBaseUrl, release);
            Uri uri;
            if (!Uri.TryCreate(url, UriKind.Absolute, out uri)) throw new InvalidOperationException("下载地址无效。");
            bool loopback = allowLoopbackHttp && uri.Scheme == Uri.UriSchemeHttp && (uri.Host == "127.0.0.1" || uri.Host == "::1");
            if (uri.Scheme != Uri.UriSchemeHttps && !loopback) throw new InvalidOperationException("内测包必须使用 HTTPS 下载。");

            string dir = Path.GetDirectoryName(Path.GetFullPath(targetPath));
            if (!String.IsNullOrEmpty(dir)) Directory.CreateDirectory(dir);
            string temp = Path.Combine(dir, ".pangdu-beta-" + Guid.NewGuid().ToString("N") + ".part");
            bool moved = false;
            try
            {
                using (var response = OpenDownload(url, release.RequiresAuthDownload))
                using (var input = response.GetResponseStream())
                using (var sink = new FileStream(temp, FileMode.CreateNew, FileAccess.ReadWrite, FileShare.None))
                using (var sha = SHA256.Create())
                {
                    byte[] buffer = new byte[65536];
                    long total = 0;
                    int count;
                    while ((count = input.Read(buffer, 0, buffer.Length)) > 0)
                    {
                        total += count;
                        if (total > 200L * 1024 * 1024 || (release.SizeBytes > 0 && total > release.SizeBytes))
                            throw new InvalidDataException("下载体积超出声明大小。");
                        sink.Write(buffer, 0, count);
                    }
                    if (release.SizeBytes > 0 && total != release.SizeBytes)
                        throw new InvalidDataException("内测包下载不完整。");
                    sink.Position = 0;
                    string actual = BitConverter.ToString(sha.ComputeHash(sink)).Replace("-", "").ToLowerInvariant();
                    if (!String.Equals(actual, release.Sha256, StringComparison.OrdinalIgnoreCase))
                        throw new InvalidDataException("内测包 SHA-256 校验不一致，已自动丢弃。");
                }
                if (File.Exists(targetPath)) File.Delete(targetPath);
                File.Move(temp, targetPath);
                moved = true;
                try
                {
                    AuthenticatedJson("POST", "/beta/receipt", new Dictionary<string, object> {
                        { "releaseId", release.Id },
                        { "action", "downloaded" },
                        { "versionCode", release.VersionCode }
                    });
                }
                catch { }
            }
            finally
            {
                if (!moved && File.Exists(temp))
                {
                    try { File.Delete(temp); } catch { }
                }
            }
        }

        private string ResolveDownloadUrl(string baseUrl, PortalBetaReleaseInfo release)
        {
            if (!release.RequiresAuthDownload) return release.DownloadUrl;
            var uri = new Uri(NormalizeBaseUrl(baseUrl));
            string origin = uri.GetLeftPart(UriPartial.Authority);
            return !String.IsNullOrEmpty(release.DownloadPath) && release.DownloadPath.StartsWith("/", StringComparison.Ordinal)
                ? origin + release.DownloadPath
                : release.DownloadUrl;
        }

        private HttpWebResponse OpenDownload(string url, bool sendAuth)
        {
            var session = LoadSession();
            for (int attempt = 0; attempt < 2; attempt++)
            {
                var req = (HttpWebRequest)WebRequest.Create(url);
                req.Method = "GET";
                req.AllowAutoRedirect = false;
                req.KeepAlive = false;
                req.Timeout = 30000;
                req.ReadWriteTimeout = 120000;
                if (sendAuth && !String.IsNullOrEmpty(session.AccessToken))
                    req.Headers["Authorization"] = "Bearer " + session.AccessToken;
                try
                {
                    var resp = (HttpWebResponse)req.GetResponse();
                    if (resp.StatusCode != HttpStatusCode.OK)
                    {
                        resp.Close();
                        throw new InvalidOperationException("下载返回异常状态：" + (int)resp.StatusCode);
                    }
                    return resp;
                }
                catch (WebException ex)
                {
                    var errResp = ex.Response as HttpWebResponse;
                    if (errResp != null && errResp.StatusCode == HttpStatusCode.Unauthorized && sendAuth && attempt == 0 && !String.IsNullOrEmpty(session.RefreshToken))
                    {
                        errResp.Close();
                        session = RefreshSession(session.AccessToken);
                        continue;
                    }
                    if (errResp != null)
                    {
                        var code = errResp.StatusCode;
                        errResp.Close();
                        if (code == HttpStatusCode.Forbidden)
                            throw new InvalidOperationException("当前账号无权下载此内测包，或管理员已暂停下发。");
                        throw new InvalidOperationException("下载失败（HTTP " + (int)code + "）。");
                    }
                    throw new InvalidOperationException("无法连接内测下载服务器。");
                }
            }
            throw new InvalidOperationException("登录状态失效，请重新登录。");
        }

        private Dictionary<string, object> AuthenticatedJson(string method, string endpoint, Dictionary<string, object> body)
        {
            var session = LoadSession();
            if (!session.IsSignedIn) throw new InvalidOperationException("请先登录胖嘟账号。");
            string url = NormalizeBaseUrl(session.PortalBaseUrl) + "/api/v1" + endpoint;
            try
            {
                return SendJson(method, url, body, session.AccessToken);
            }
            catch (HttpStatusException ex)
            {
                if (ex.StatusCode == 401 && !String.IsNullOrEmpty(session.RefreshToken))
                {
                    session = RefreshSession(session.AccessToken);
                    return SendJson(method, url, body, session.AccessToken);
                }
                throw new InvalidOperationException(ex.Message);
            }
        }

        private PortalBetaSession RefreshSession(string failedAccessToken = null)
        {
            lock (RefreshGate)
            {
                var cur = LoadSession();
                if (!String.IsNullOrEmpty(failedAccessToken) &&
                    !String.IsNullOrEmpty(cur.AccessToken) &&
                    !String.Equals(cur.AccessToken, failedAccessToken, StringComparison.Ordinal))
                {
                    return cur;
                }
                if (String.IsNullOrEmpty(cur.RefreshToken))
                {
                    ClearAuthKeepBaseUrl();
                    throw new InvalidOperationException("登录已过期，请重新登录。");
                }
                try
                {
                    var resp = SendJson("POST", NormalizeBaseUrl(cur.PortalBaseUrl) + "/api/v1/auth/refresh",
                        new Dictionary<string, object> { { "refresh", cur.RefreshToken } }, null);
                    cur.AccessToken = ReadStr(resp, "access");
                    cur.RefreshToken = ReadStr(resp, "refresh");
                    if (String.IsNullOrEmpty(cur.AccessToken) || String.IsNullOrEmpty(cur.RefreshToken))
                        throw new InvalidOperationException("令牌刷新失败。");
                    SaveSession(cur);
                    return cur;
                }
                catch (HttpStatusException ex)
                {
                    if (ex.StatusCode == 401 || ex.StatusCode == 403)
                    {
                        ClearAuthKeepBaseUrl();
                        throw new InvalidOperationException("登录凭证已失效，请重新登录。");
                    }
                    throw new InvalidOperationException("暂时无法连接账号服务，保留登录状态稍后重试。");
                }
            }
        }

        private Dictionary<string, object> SendJson(string method, string url, Dictionary<string, object> payload, string bearer)
        {
            byte[] bodyBytes = payload != null ? Utf8.GetBytes(Json.Serialize(payload)) : null;
            var physHeaders = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase) {
                { "Accept", "application/json" }
            };
            if (!String.IsNullOrEmpty(bearer)) physHeaders["Authorization"] = "Bearer " + bearer;
            if (bodyBytes != null) physHeaders["Content-Type"] = "application/json";

            // Try physical-NIC pinned HTTPS first (bypasses Clash Verge TUN default routes & Fake-IP DNS).
            // Automatically returns null for loopback test servers or if physical direct TCP cannot connect.
            var physResp = PhysicalBypass.SendPhysicalHttp(method, url, physHeaders, bodyBytes, 15000);
            if (physResp != null)
            {
                string raw = Utf8.GetString(physResp.Body ?? new byte[0]);
                if (physResp.StatusCode >= 200 && physResp.StatusCode < 300)
                {
                    var obj = Json.Deserialize<Dictionary<string, object>>(raw);
                    return obj ?? new Dictionary<string, object>();
                }
                string errMsg = "请求失败（HTTP " + physResp.StatusCode + "）。";
                try
                {
                    var obj = Json.Deserialize<Dictionary<string, object>>(raw);
                    errMsg = ExtractError(obj, errMsg);
                }
                catch { }
                throw new HttpStatusException(physResp.StatusCode, errMsg);
            }

            var req = (HttpWebRequest)WebRequest.Create(url);
            req.Method = method;
            req.Accept = "application/json";
            req.AllowAutoRedirect = false;
            req.KeepAlive = false;
            req.Timeout = 15000;
            req.ReadWriteTimeout = 15000;
            if (!String.IsNullOrEmpty(bearer)) req.Headers["Authorization"] = "Bearer " + bearer;
            if (bodyBytes != null)
            {
                req.ContentType = "application/json";
                req.ContentLength = bodyBytes.Length;
                using (var s = req.GetRequestStream()) s.Write(bodyBytes, 0, bodyBytes.Length);
            }
            try
            {
                using (var resp = (HttpWebResponse)req.GetResponse())
                using (var reader = new StreamReader(resp.GetResponseStream(), Utf8))
                {
                    var obj = Json.Deserialize<Dictionary<string, object>>(reader.ReadToEnd());
                    return obj ?? new Dictionary<string, object>();
                }
            }
            catch (WebException ex)
            {
                int code = 0;
                string message = "无法连接账号服务，请检查网络和服务器地址。";
                var errResp = ex.Response as HttpWebResponse;
                if (errResp != null)
                {
                    code = (int)errResp.StatusCode;
                    try
                    {
                        using (var reader = new StreamReader(errResp.GetResponseStream(), Utf8))
                        {
                            var obj = Json.Deserialize<Dictionary<string, object>>(reader.ReadToEnd());
                            message = ExtractError(obj, "请求失败（HTTP " + code + "）。");
                        }
                    }
                    catch { message = "请求失败（HTTP " + code + "）。"; }
                    finally { errResp.Close(); }
                }
                throw new HttpStatusException(code, message);
            }
        }

        private static string ExtractError(Dictionary<string, object> obj, string fallback)
        {
            if (obj == null) return fallback;
            var errObj = obj.ContainsKey("error") ? obj["error"] as Dictionary<string, object> : null;
            if (errObj != null && errObj.ContainsKey("message") && errObj["message"] != null) return errObj["message"].ToString();
            var detObj = obj.ContainsKey("detail") ? obj["detail"] as Dictionary<string, object> : null;
            if (detObj != null && detObj.ContainsKey("message") && detObj["message"] != null) return detObj["message"].ToString();
            if (obj.ContainsKey("message") && obj["message"] != null) return obj["message"].ToString();
            return fallback;
        }

        private static string ReadStr(Dictionary<string, object> map, string key, string fallback = "")
        {
            object v;
            return map != null && map.TryGetValue(key, out v) && v != null ? v.ToString() : fallback;
        }

        private static bool ReadBool(Dictionary<string, object> map, string key)
        {
            object v;
            if (map == null || !map.TryGetValue(key, out v) || v == null) return false;
            if (v is bool) return (bool)v;
            bool parsed;
            return Boolean.TryParse(v.ToString(), out parsed) && parsed;
        }

        private static int ReadInt(Dictionary<string, object> map, string key)
        {
            object v;
            if (map == null || !map.TryGetValue(key, out v) || v == null) return 0;
            int parsed;
            return Int32.TryParse(v.ToString(), NumberStyles.Integer, CultureInfo.InvariantCulture, out parsed) ? parsed : 0;
        }

        private static long ReadLong(Dictionary<string, object> map, string key)
        {
            object v;
            if (map == null || !map.TryGetValue(key, out v) || v == null) return 0;
            long parsed;
            return Int64.TryParse(v.ToString(), NumberStyles.Integer, CultureInfo.InvariantCulture, out parsed) ? parsed : 0;
        }

        private sealed class HttpStatusException : Exception
        {
            internal readonly int StatusCode;
            internal HttpStatusException(int statusCode, string message) : base(message) { StatusCode = statusCode; }
        }
    }
}
