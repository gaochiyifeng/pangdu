using System;
using System.Collections.Generic;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text.RegularExpressions;
using System.Threading;

namespace Pangdu.Link
{
    // Only the GUI can grant publication or resume a previously saved grant.
    // No listener, IP discovery service, portal configuration or OS setting is used.
    internal sealed class Presence : IDisposable
    {
        internal const int IntervalMs = 30000;
        private static readonly string[] Empty = new string[0];
        private readonly object gate = new object();
        private readonly Thread worker;
        private readonly PhoneTrust trust;
        private readonly Func<LocalInfo> read;
        private readonly Func<Uri, string, bool> send;
        private readonly string fingerprint;
        private readonly int port;
        private readonly byte[] secret;
        private PresencePreferences saved;
        private volatile bool cleanupFailed;
        private string[] selected;
        private long lastTimestamp;
        private int revision;
        private volatile bool stopping, finished, retrying;
        private volatile string status = "正在发布…";
        internal readonly Uri Origin;

        internal bool Active { get { return !finished; } }
        internal bool Stopping { get { return stopping; } }
        internal bool Retrying { get { return retrying; } }
        internal bool Remembered { get { lock (gate) return saved != null; } }
        internal int Port { get { return port; } }
        internal bool CleanupFailed { get { return cleanupFailed; } }
        internal string Status { get { return status; } }
        internal bool Includes(string id) { lock (gate) return selected.Contains(id); }

        internal static Uri ParseOrigin(string input)
        {
            Uri uri;
            if (String.IsNullOrEmpty(input) || input.Length > 267 ||
                !Regex.IsMatch(input, @"\Ahttps://[A-Za-z0-9.-]+(?::[1-9][0-9]{0,4})?\z") ||
                !Uri.TryCreate(input, UriKind.Absolute, out uri) || uri.Scheme != Uri.UriSchemeHttps ||
                uri.HostNameType != UriHostNameType.Dns || uri.IsLoopback || !uri.Host.Contains(".") ||
                uri.Host.EndsWith(".localhost", StringComparison.OrdinalIgnoreCase) ||
                !ConnectionCard.IsAddress(uri.Host) || !Regex.IsMatch(uri.Host, @"\.[A-Za-z][A-Za-z0-9-]*\z"))
                throw new FormatException("请输入 https://域名 或 https://域名:端口，不含路径。");
            return uri;
        }

        private static byte[] ParseKey(string text)
        {
            if (text == null || !Regex.IsMatch(text, @"\A[0-9a-fA-F]{64}\z"))
                throw new FormatException("发布密钥应为 64 位十六进制字符。");
            var bytes = new byte[32];
            for (int i = 0; i < bytes.Length; i++)
                bytes[i] = Convert.ToByte(text.Substring(i * 2, 2), 16);
            return bytes;
        }

        // Only literal, canonical public unicast addresses read from local adapters.
        // Exclude non-forwardable, transition, benchmark and documentation ranges.
        private static IPAddress PublicAddress(string raw)
        {
            IPAddress ip;
            if (String.IsNullOrEmpty(raw) || raw.Length > 39 || raw.Contains("%") ||
                !IPAddress.TryParse(raw, out ip) || !String.Equals(ip.ToString(), raw, StringComparison.OrdinalIgnoreCase))
                return null;
            var b = ip.GetAddressBytes();
            if (ip.AddressFamily == AddressFamily.InterNetworkV6)
            {
                if ((b[0] & 0xe0) != 0x20 ||
                    (b[0] == 0x20 && b[1] == 0x01 && (b[2] < 2 || (b[2] == 0x0d && b[3] == 0xb8))) ||
                    (b[0] == 0x20 && b[1] == 0x02) ||
                    (b[0] == 0x3f && b[1] == 0xff && b[2] < 0x10)) return null;
            }
            else if (b[0] == 0 || b[0] == 10 || b[0] == 127 || b[0] >= 224 ||
                (b[0] == 100 && b[1] >= 64 && b[1] <= 127) ||
                (b[0] == 169 && b[1] == 254) || (b[0] == 172 && b[1] >= 16 && b[1] <= 31) ||
                (b[0] == 192 && (b[1] == 168 || (b[1] == 0 && (b[2] == 0 || b[2] == 2)) ||
                    (b[1] == 88 && b[2] == 99))) ||
                (b[0] == 198 && (b[1] == 18 || b[1] == 19 || (b[1] == 51 && b[2] == 100))) ||
                (b[0] == 203 && b[1] == 0 && b[2] == 113)) return null;
            return ip;
        }

        internal static string[] Addresses(IEnumerable<string> options)
        {
            var candidates = options.Select(PublicAddress).Where(ip => ip != null).ToList();
            return new[] { AddressFamily.InterNetworkV6, AddressFamily.InterNetwork }
                .Select(f => candidates.FirstOrDefault(a => a.AddressFamily == f))
                .Where(ip => ip != null).Select(ip => ip.ToString()).ToArray();
        }

        internal static string HostId(string fingerprint)
        {
            if (!PhoneProof.ValidHost(fingerprint)) throw new FormatException("无法核对本机 SSH 指纹，请刷新后重试。");
            return PhoneProof.Hash(Frames.Utf8.GetBytes(fingerprint));
        }

        internal static bool ValidPhones(string[] phones)
        {
            return phones != null && phones.Length <= 100 && phones.Distinct().Count() == phones.Length &&
                phones.All(id => id != null && Regex.IsMatch(id, @"\A[a-f0-9]{64}\z"));
        }

        internal static string Build(string fingerprint, long ts, string nonce, int port,
            string[] phones, string[] addresses, byte[] key)
        {
            if (ts <= 0 || nonce == null || !Regex.IsMatch(nonce, @"\A[a-f0-9]{32}\z") ||
                port < 1 || port > 65535 || !ValidPhones(phones) || addresses == null ||
                (phones.Length == 0 && addresses.Length != 0) || addresses.Length > 2 ||
                !Addresses(addresses).SequenceEqual(addresses) || key == null || key.Length != 32)
                throw new InvalidDataException();
            string host = HostId(fingerprint);
            string message = String.Join("\n", "pangdu-presence-v1", host,
                ts.ToString(CultureInfo.InvariantCulture), nonce, port.ToString(CultureInfo.InvariantCulture),
                String.Join(",", phones), String.Join(",", addresses));
            string mac;
            using (var hmac = new HMACSHA256(key))
                mac = BitConverter.ToString(hmac.ComputeHash(Frames.Utf8.GetBytes(message))).Replace("-", "").ToLowerInvariant();
            return Frames.Json(new { host, ts, nonce, phones, addresses, port, mac });
        }

        internal static bool Acknowledged(Stream body)
        {
            byte[] buffer = new byte[513];
            int count = 0;
            while (count < buffer.Length)
            {
                int n = body.Read(buffer, count, buffer.Length - count);
                if (n == 0) break;
                count += n;
            }
            return count < buffer.Length && Regex.IsMatch(Frames.Utf8.GetString(buffer, 0, count),
                @"\A[ \n\r\t]*\{[ \n\r\t]*""ok""[ \n\r\t]*:[ \n\r\t]*true[ \n\r\t]*\}[ \n\r\t]*\z");
        }

        private static bool Post(Uri origin, string json)
        {
            var uri = new Uri(origin, "/v1/presence/publish");
            var request = (HttpWebRequest)WebRequest.Create(uri);
            request.Method = "POST";
            request.ContentType = "application/json";
            request.AllowAutoRedirect = false;
            request.Proxy = null;
            request.UseDefaultCredentials = false;
            request.Timeout = request.ReadWriteTimeout = 4000;
            request.AutomaticDecompression = DecompressionMethods.None;
            request.MaximumResponseHeadersLength = 8;
            byte[] data = Frames.Utf8.GetBytes(json);
            request.ContentLength = data.Length;
            using (var deadline = new System.Threading.Timer(delegate { request.Abort(); }, null, 6000, Timeout.Infinite))
            try
            {
                using (var output = request.GetRequestStream()) output.Write(data, 0, data.Length);
                using (var reply = (HttpWebResponse)request.GetResponse())
                {
                    if (reply.StatusCode != HttpStatusCode.OK || reply.ResponseUri != uri || reply.ContentLength > 512)
                        return false;
                    using (var input = reply.GetResponseStream()) return Acknowledged(input);
                }
            }
            catch (WebException error)
            {
                if (error.Response != null) error.Response.Close();
                return false;
            }
        }

        internal Presence(string origin, string key, string host, int sshPort, PhoneTrust store, string[] devices,
            Func<LocalInfo> source = null, Func<Uri, string, bool> transport = null,
            PresencePreferences remember = null)
            : this(origin, ParseKey(key), host, sshPort, store, devices, source, transport, remember, false) { }

        internal Presence(string origin, byte[] key, string host, int sshPort, PhoneTrust store, string[] devices,
            Func<LocalInfo> source, Func<Uri, string, bool> transport, PresencePreferences remember, bool restored = true)
        {
            try
            {
                Origin = ParseOrigin(origin);
                HostId(host);
                if (key == null || key.Length != 32) throw new InvalidDataException();
                if (sshPort < 1 || sshPort > 65535) throw new FormatException("请检查 SSH 端口。");
                if (!ValidPhones(devices) || devices.Length == 0 || devices.Any(id => !store.Has(id, host)))
                    throw new FormatException("请勾选 1 到 100 台已配对的本人手机。");
                fingerprint = host;
                port = sshPort;
                selected = devices.ToArray();
                trust = store;
                read = source ?? LocalInfo.Read;
                send = transport ?? Post;
                worker = new Thread(Run) { IsBackground = true };
                secret = key.ToArray();
                if (remember != null && !restored) remember.Save(Origin, fingerprint, port, selected, secret);
                saved = remember;
                worker.Start();
            }
            catch
            {
                if (secret != null) Array.Clear(secret, 0, secret.Length);
                if (saved != null && !restored) saved.Clear();
                throw;
            }
            finally { if (key != null) Array.Clear(key, 0, key.Length); }
        }

        internal void SetRemembered(PresencePreferences store)
        {
            lock (gate)
            {
                if (store == null)
                {
                    if (saved != null) saved.Clear();
                }
                else
                {
                    if (stopping || finished || selected.Any(id => !trust.Has(id, fingerprint)))
                        throw new InvalidOperationException();
                    store.Save(Origin, fingerprint, port, selected, secret);
                }
                saved = store;
                cleanupFailed = false;
            }
        }

        // All mutations run under gate. A failed revocation rewrite discards the
        // entire grant, so a removed ID cannot regain access on a later pairing.
        private void UpdatePhones(string[] phones)
        {
            if (selected.SequenceEqual(phones)) return;
            selected = phones;
            if (saved == null) return;
            if (phones.Length != 0)
            {
                try { saved.Save(Origin, fingerprint, port, phones, secret); return; }
                catch (Exception) { }
            }
            Forget();
        }

        private void Forget()
        {
            try { SetRemembered(null); }
            catch (Exception) { cleanupFailed = true; }
        }

        internal void Revoke(string id)
        {
            lock (gate)
            {
                if (finished || stopping || !selected.Contains(id)) return;
                UpdatePhones(selected.Where(p => p != id).ToArray());
                if (selected.Length == 0) stopping = true;
                revision++;
                Monitor.PulseAll(gate);
            }
        }

        internal void Stop()
        {
            End(true);
        }

        private void End(bool forget)
        {
            lock (gate)
            {
                if (forget) Forget();
                if (finished || stopping) return;
                stopping = true;
                revision++;
                Monitor.PulseAll(gate);
            }
        }

        private bool Publish(string[] phones, string[] addresses)
        {
            try
            {
                long now = (DateTime.UtcNow.Ticks - 621355968000000000L) / TimeSpan.TicksPerMillisecond;
                lastTimestamp = Math.Max(now, lastTimestamp + 1);
                return send(Origin, Build(fingerprint, lastTimestamp, PhoneProof.RandomCode(), port, phones, addresses, secret));
            }
            catch (Exception) { return false; }
        }

        private void Run()
        {
            string reason = "已停止";
            bool attempted = false;
            try
            {
                while (!stopping)
                {
                    int version;
                    string[] phones;
                    lock (gate) { version = revision; phones = selected; }
                    var info = read();
                    if (info.Fingerprint != fingerprint)
                    {
                        reason = "SSH 指纹已变更，已停止";
                        Stop();
                        break;
                    }
                    phones = phones.Where(id => trust.Has(id, fingerprint)).ToArray();
                    if (phones.Length == 0) { reason = "已无授权手机"; Stop(); break; }
                    var addresses = Addresses(info.Addresses.Where(a => a.Value != info.ComputerName).Select(a => a.Value));
                    lock (gate)
                    {
                        if (stopping || version != revision) continue;
                        UpdatePhones(phones);
                    }
                    if (!info.SshRunning)
                    {
                        if (attempted) { Publish(Empty, Empty); attempted = false; }
                        lock (gate)
                        {
                            if (stopping || version != revision) continue;
                            if (saved == null) { reason = "SSH 已停止"; break; }
                            retrying = true;
                            status = "正在等待本机 OpenSSH 服务启动，暂不发布地址。";
                            Monitor.Wait(gate, IntervalMs);
                        }
                        continue;
                    }
                    attempted = true;
                    bool ok = Publish(phones, addresses);
                    lock (gate)
                    {
                        if (stopping || version != revision) continue;
                        retrying = !ok;
                        status = !ok ? "发布失败。请检查地址、密钥和系统时间，30 秒后重试。" :
                            addresses.Length == 0 ? "已发送在线状态。未找到公网地址。" :
                            "已发布至 " + phones.Length + " 台手机，最近更新 " + DateTime.Now.ToString("HH:mm:ss") + "。";
                        Monitor.Wait(gate, IntervalMs);
                    }
                }
            }
            catch (Exception) { reason = "无法核对本机或手机，已停止"; Stop(); }
            finally
            {
                stopping = true;
                status = "正在清除地址簿记录…";
                status = !attempted ? reason : reason + (Publish(Empty, Empty) ? "，已清除记录。" : "，未确认清除。记录将在最后一次发布后 90 秒失效。");
                Array.Clear(secret, 0, secret.Length);
                finished = true;
            }
        }

        public void Dispose()
        {
            End(false);
            if (worker.IsAlive) worker.Join(1200);
        }
    }
}
