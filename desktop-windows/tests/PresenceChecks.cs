using System;
using System.Collections.Concurrent;
using System.IO;
using System.Linq;
using System.Threading;

namespace Pangdu.Link
{
    internal static class PresenceChecks
    {
        private static int count;
        private const string Host = "SHA256:GIU4ybieeLjdOEuH/yYndvEe5hnX23ys7LuuE//Wdr0";
        private const long Timestamp = 1800000000000L;
        private const string Origin = "https://directory.example:8443";

        private static void Check(bool ok, string why)
        {
            if (!ok) throw new Exception("Presence: " + why);
            count++;
        }

        private static void Refuse(Action action, string why)
        {
            try { action(); }
            catch (FormatException) { Check(true, why); return; }
            catch (InvalidDataException) { Check(true, why); return; }
            Check(false, why);
        }

        private static bool Ack(string response)
        {
            using (var stream = new MemoryStream(Frames.Utf8.GetBytes(response))) return Presence.Acknowledged(stream);
        }

        internal static void Test(string folder)
        {
            Check(Presence.ParseOrigin(Origin).Port == 8443, "explicit port");
            Check(Presence.ParseOrigin("https://directory.example").Port == 443, "default port");
            foreach (var origin in new[] { "", "http://x.example", "https://x.example/", "https://x.example/path",
                "https://x.example/..", "https://x.example?x", "https://x.example#x", "https://a@x.example",
                "https://127.0.0.1", "https://[::1]", "https://localhost", "https://x.localhost", "https://x..example",
                "https://x.example:65536", "https://x.example:0", "https://x.example:00022", "https://x.example\n" })
                Refuse(() => Presence.ParseOrigin(origin), "bad URL");
            Check(Ack(" { \"ok\": true }\n") && !Ack("{\"ok\":\"true\"}") && !Ack("{\"ok\":false,\"ok\":true}") &&
                !Ack("{\"ok\":true}" + new string(' ', 512)), "bounded response");
            string[] skipped = { null, "0.0.0.0", "WORK-PC", "192.168.3.9", "10.0.0.2", "172.31.255.255",
                "100.64.0.1", "127.0.0.1", "169.254.1.1", "192.0.2.12", "198.51.100.1", "203.0.113.2", "198.18.2.2",
                "224.0.0.1", "255.255.255.255", "8.8", "::", "::1", "fc00::c", "fe80::e", "ff02::1", "::ffff:8.8.8.8",
                "2001:db8::1", "2001::1", "2002::1", "3fff::1", "2606:4700:4700::1111%3" };
            Check(Presence.Addresses(skipped).Length == 0, "private and non-literal addresses");
            var addresses = Presence.Addresses(skipped.Concat(new[] { "1.1.1.1", "8.8.8.8", "2606:4700:4700::1111",
                "2606:4700:4700::1001" }));
            Check(addresses.SequenceEqual(new[] { "2606:4700:4700::1111", "1.1.1.1" }), "IPv6 first, one per family");
            string id = new string('a', 64), nonce = new string('b', 32), second = new string('c', 64);
            var key = new byte[32];
            var empty = new string[0];
            var sample = Presence.Build(Host, Timestamp, nonce, 22, new[] { id }, addresses, key);
            var fields = Frames.Parse(sample);
            Check(fields.Count == 7 && fields.Text("host") == "fbf0d1a26739a2167cfa17720990eb46980d8b361d43820c46bba1ca0addc532" &&
                fields.Text("mac") == "c17fa00c7634ff6004a34c13249eaf9d2fe1bea1540fa2f4901c78534619a2f2", "Python HMAC vector");
            File.WriteAllText(Path.Combine(folder, "presence.json"), sample, Frames.Utf8);
            Check(Frames.Parse(Presence.Build(Host, Timestamp, nonce, 22, new[] { id }, empty, key)).Text("mac") ==
                "9465a96757912f0cb05378bfc3241a2562251443b366c46436bccaf237da2517", "heartbeat only");
            Check(Frames.Parse(Presence.Build(Host, Timestamp, nonce, 22, empty, empty, key)).Text("mac") ==
                "281522ff00d5474435f5ebaf83d4555c01e16e6ed82ab5d712c4fa915c4781b9", "clear");
            Refuse(() => Presence.Build(Host, Timestamp, nonce, 22, new[] { id, id }, empty, key), "duplicate phone");
            Refuse(() => Presence.Build(Host, Timestamp, nonce, 22, empty, addresses, key), "clear carries IP");
            Refuse(() => Presence.Build(Host, Timestamp, nonce, 22, new[] { id }, new[] { "10.0.0.1" }, key), "private IP");
            Refuse(() => Presence.Build(Host, Timestamp, "wrong", 22, empty, empty, key), "bad nonce");
            Refuse(() => Presence.Build(Host, Timestamp, nonce, 0, empty, empty, key), "bad port");
            Refuse(() => Presence.Build(Host, Timestamp, nonce, 22, new string[101], empty, key), "oversize list");

            var trust = new PhoneTrust(Path.Combine(folder, "presence-test-" + Guid.NewGuid().ToString("N")));
            var local = new LocalInfo { ComputerName = "WORK-PC", UserName = "PRIVATE-ACCOUNT",
                Fingerprint = Host, Service = "OpenSSH 正在运行" };
            local.Addresses.Add(new AddressOption("192.168.1.1", "LAN"));
            var posts = new ConcurrentQueue<string>();
            Func<Uri, string, bool> fake = (uri, body) => { posts.Enqueue(body); return true; };
            string textKey = new string('0', 64);
            trust.Approve(id, Host);
            Refuse(() => new Presence(Origin, textKey, Host, 22, trust, new[] { second }, () => local, fake), "unpaired phone");
            Refuse(() => new Presence(Origin, "invalid", Host, 22, trust, new[] { id }, () => local, fake), "bad key");
            Check(posts.Count == 0 && Presence.IntervalMs == 30000, "consent required");
            trust.Approve(second, Host);
            using (var publisher = new Presence(Origin, textKey, Host, 22, trust, new[] { id, second }, () => local, fake))
            {
                Check(SpinWait.SpinUntil(() => posts.Count == 1, 2500), "initial heartbeat");
                string first = posts.First();
                Check(!first.Contains("WORK-PC") && !first.Contains("PRIVATE-ACCOUNT") && !first.Contains(Host) &&
                    !first.Contains(textKey) && first.Contains("\"addresses\":[]") && first.Contains(id) && first.Contains(second), "minimal data");
                trust.Revoke(id);
                publisher.Revoke(id);
                Check(SpinWait.SpinUntil(() => posts.Count == 2, 2500), "immediate revocation");
                Check(!posts.Last().Contains(id) && posts.Last().Contains(second), "remaining phone only");
                trust.Revoke(second);
                publisher.Revoke(second);
                Check(SpinWait.SpinUntil(() => !publisher.Active, 2500) && posts.Count == 3, "last revoked stops worker");
                Check(posts.Last().Contains("\"phones\":[]") && posts.Last().Contains("\"addresses\":[]"), "withdraw");
                var times = posts.Select(p => Convert.ToInt64(Frames.Parse(p).Get("ts"))).ToArray();
                Check(times[0] < times[1] && times[1] < times[2] &&
                    posts.Select(p => Frames.Parse(p).Text("nonce")).Distinct().Count() == 3, "fresh nonce and timestamp");
            }
            trust.Approve(id, Host);
            using (var publisher = new Presence(Origin, textKey, Host, 22, trust, new[] { id }, () => local,
                (uri, body) => { posts.Enqueue(body); return false; }))
            {
                Check(SpinWait.SpinUntil(() => publisher.Retrying, 2500), "offline status");
                publisher.Stop();
                Check(SpinWait.SpinUntil(() => !publisher.Active, 2500) && posts.Count == 5 && publisher.Status.Contains("90"),
                    "manual stop and expiry fallback");
            }
            trust.Revoke(id);
            TestPreferences(folder, local, trust, id, second);
            Console.WriteLine("Presence PASS: {0} checks (synthetic adapters, pairings and in-memory transport)", count);
        }

        private static void TestPreferences(string folder, LocalInfo local, PhoneTrust trust, string id, string second)
        {
            string root = Path.Combine(Path.GetFullPath(folder), "presence-opt-in-" + Guid.NewGuid().ToString("N"));
            var config = new PresencePreferences(root);
            var posts = new ConcurrentQueue<string>();
            Func<Uri, string, bool> fake = (uri, body) => { posts.Enqueue(body); return true; };
            Func<LocalInfo> read = () => local;
            string key = new string('0', 64);
            trust.Approve(id, Host);
            trust.Approve(second, Host);
            Check(config.Restore(local, trust, read, fake) == null && !Directory.Exists(root), "startup default is off");
            using (var publisher = new Presence(Origin, key, Host, 2222, trust, new[] { id, second }, read, fake))
            {
                Check(SpinWait.SpinUntil(() => posts.Count > 0, 2500) && !Directory.Exists(root), "session mode creates no files");
                publisher.SetRemembered(config);
                Check(publisher.Remembered && File.Exists(config.PathName), "explicit grant");
                string saved = System.Text.Encoding.ASCII.GetString(File.ReadAllBytes(config.PathName));
                Check(!saved.Contains(Origin) && !saved.Contains(id) && !saved.Contains(Host) &&
                    !saved.Contains(key) && !saved.Contains(new string('\0', 32)), "no plaintext configuration");
                publisher.SetRemembered(null);
                Check(publisher.Active && !publisher.Remembered && !File.Exists(config.PathName), "opt out while running");
                publisher.SetRemembered(config);
            }
            Check(File.Exists(config.PathName) && posts.Last().Contains("\"phones\":[]"), "exit preserves local consent only");
            int prior = posts.Count;
            using (var restored = config.Restore(local, trust, read, fake))
            {
                Check(restored != null && restored.Remembered && restored.Port == 2222 &&
                    restored.Origin == new Uri(Origin) && restored.Includes(id) && restored.Includes(second), "restore grant");
                Check(SpinWait.SpinUntil(() => posts.Count > prior, 2500) &&
                    Frames.Parse(posts.Last()).Number("port") == 2222, "restored heartbeat");
                trust.Revoke(id);
                restored.Revoke(id);
                Check(!restored.Includes(id) && restored.Includes(second) && restored.Remembered, "revoke only one");
            }
            trust.Approve(id, Host);
            using (var restored = config.Restore(local, trust, read, fake))
            {
                Check(!restored.Includes(id) && restored.Includes(second), "re-pair does not renew old consent");
                restored.Stop();
                Check(!File.Exists(config.PathName) && !restored.Remembered, "manual stop deletes saved grant");
            }
            using (var user = new Presence(Origin, key, Host, 2222, trust, new[] { id, second }, read, fake, config))
                Check(user.Remembered, "opt in before start");
            trust.Revoke(id);
            local.Service = "OpenSSH 未运行";
            prior = posts.Count;
            using (var restored = config.Restore(local, trust, read, fake))
            {
                Check(SpinWait.SpinUntil(() => restored.Retrying, 2500) && posts.Count == prior &&
                    !restored.Includes(id) && restored.Includes(second), "offline SSH waits, revoked device pruned");
            }
            local.Service = "OpenSSH 正在运行";
            trust.Approve(id, Host);
            using (var restored = config.Restore(local, trust, read, fake))
            {
                Check(!restored.Includes(id), "pruning persists");
                trust.Revoke(second);
                restored.Revoke(second);
                Check(!File.Exists(config.PathName), "last device removed");
            }
            using (var user = new Presence(Origin, key, Host, 2222, trust, new[] { id }, read, fake, config))
                Check(user.Remembered, "start saved grant");
            prior = posts.Count;
            local.Fingerprint = Host.Replace("GIU", "BBB");
            Refuse(() => config.Restore(local, trust, read, fake), "host changed");
            Check(!File.Exists(config.PathName) && posts.Count == prior, "changed fingerprint clears without network");
            local.Fingerprint = Host;
            File.WriteAllBytes(config.PathName, new byte[] { 1, 2, 3 });
            Refuse(() => config.Restore(local, trust, read, fake), "corrupted DPAPI");
            Check(!File.Exists(config.PathName) && posts.Count == prior, "corrupt record never publishes");
            trust.Revoke(id);
        }
    }
}
