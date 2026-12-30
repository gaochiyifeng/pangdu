using System;
using System.IO;
using System.IO.Pipes;
using System.Linq;
using System.Security.Cryptography;
using System.Threading;

namespace Pangdu.Link
{
    internal static class PhonePairingChecks
    {
        private static int count;
        private const string Host = "SHA256:GIU4ybieeLjdOEuH/yYndvEe5hnX23ys7LuuE//Wdr0";
        private static void Check(bool ok, string why)
        {
            if (!ok) throw new Exception("Phone: " + why);
            count++;
        }
        private static string Sign(RSACryptoServiceProvider rsa, string challenge, string code)
        {
            var text = "pangdu-phone-v1\n" + challenge + "\n" + code + "\n" + Host;
            return Frames.Json(new { code = code, host = Host,
                modulus = Convert.ToBase64String(rsa.ExportParameters(false).Modulus),
                signature = Convert.ToBase64String(rsa.SignData(Frames.Utf8.GetBytes(text), "SHA256")) }).Replace("/", "\\/");
        }

        // Encode the three SSH strings independently of PhoneProof's parser. The positive
        // 3072-bit modulus needs a leading zero in the SSH mpint, unlike the phone proof.
        private static byte[] PublicBlob(RSACryptoServiceProvider key)
        {
            var parts = key.ExportParameters(false);
            using (var bytes = new MemoryStream())
            {
                foreach (var field in new[] { Frames.Utf8.GetBytes("ssh-rsa"), parts.Exponent,
                    new byte[] { 0 }.Concat(parts.Modulus).ToArray() })
                {
                    var length = BitConverter.GetBytes(System.Net.IPAddress.HostToNetworkOrder(field.Length));
                    bytes.Write(length, 0, length.Length);
                    bytes.Write(field, 0, field.Length);
                }
                return bytes.ToArray();
            }
        }

        private static string LoginRequest(RSACryptoServiceProvider phone, string nonce, string code, string login)
        {
            string text = "pangdu-login-v1\n" + nonce + "\n" + code + "\n" + Host + "\n" + login;
            return Frames.Json(new {
                modulus = Convert.ToBase64String(phone.ExportParameters(false).Modulus),
                signature = Convert.ToBase64String(phone.SignData(Frames.Utf8.GetBytes(text), "SHA256")),
                code, host = Host, login
            }).Replace("/", "\\/");
        }

        private static void RejectLogin(string line, string nonce, string code, string reason)
        {
            string offered = "unchanged";
            bool rejected = false;
            try { PhoneProof.Validate(line, nonce, code, Host, out offered); }
            catch (InvalidDataException) { rejected = true; }
            catch (FormatException) { rejected = true; }
            Check(rejected && offered == null, reason);
        }

        private static void LoginProtocol(RSACryptoServiceProvider phone, string id, byte[] key, string print)
        {
            string nonce = PhoneProof.RandomCode(), code = PhoneProof.RandomCode();
            string blob = Convert.ToBase64String(key), offered;
            Check(key.Length == 407 && blob.Length == 544 && PhoneProof.LoginFingerprint(blob) == print,
                "SSH wire size and unpadded SHA256 fingerprint");
            string request = LoginRequest(phone, nonce, code, blob);
            Check(Frames.Utf8.GetByteCount(request) <= 2048 &&
                PhoneProof.Validate(request, nonce, code, Host, out offered) == id && offered == blob,
                "independent SSH key preserves app identity");
            string classic = Sign(phone, nonce, code);
            Check(PhoneProof.Validate(classic, nonce, code, Host, out offered) == id && offered == null,
                "classic pairing has no login key");
            RejectLogin(LoginRequest(phone, nonce, "", blob), nonce, "", "verification cannot offer a login key");
            RejectLogin(LoginRequest(phone, nonce, code, Convert.ToBase64String(PublicBlob(phone))),
                nonce, code, "app key cannot double as login key");
            RejectLogin(request, PhoneProof.RandomCode(), code, "login bound to challenge");
            RejectLogin(request, nonce, PhoneProof.RandomCode(), "login bound to invitation");
            RejectLogin(request.Replace("\"login\"", "\"key\""), nonce, code, "unexpected key field");
            RejectLogin(request.Insert(1, "\"login\":\"\","), nonce, code, "duplicate key field");
            var fields = Frames.Parse(request);
            fields["signature"] = Frames.Parse(classic).Text("signature");
            RejectLogin(Frames.Json(fields), nonce, code, "classic signature cannot authorize SSH");
            var changed = (byte[])key.Clone();
            changed[75] ^= 1;
            fields = Frames.Parse(request);
            fields["login"] = Convert.ToBase64String(changed);
            RejectLogin(Frames.Json(fields), nonce, code, "login key must match signed bytes");
            foreach (int offset in new[] { 4, 17, 21, 22, 23, 406 })
            {
                var bad = (byte[])key.Clone();
                bad[offset] ^= (byte)(offset == 23 ? 128 : 1);
                bool rejected = false;
                try { PhoneProof.LoginFingerprint(Convert.ToBase64String(bad)); }
                catch (InvalidDataException) { rejected = true; }
                Check(rejected, "SSH field " + offset);
            }
            RejectLogin(LoginRequest(phone, nonce, code, blob.Substring(4)), nonce, code, "truncated login blob");
        }

        private static void LoginInvitation(string folder, RSACryptoServiceProvider phone, string id)
        {
            byte[] key;
            using (var login = new RSACryptoServiceProvider(3072, new CspParameters(24) {
                Flags = CspProviderFlags.CreateEphemeralKey }))
            {
                login.PersistKeyInCsp = false;
                key = PublicBlob(login);
            }
            string blob = Convert.ToBase64String(key), print;
            using (var sha = SHA256.Create()) print = "SHA256:" + Convert.ToBase64String(sha.ComputeHash(key)).TrimEnd('=');
            LoginProtocol(phone, id, key, print);
            var trust = new PhoneTrust(Path.Combine(folder, "login-invite-" + Guid.NewGuid().ToString("N")));
            long time = 0;
            foreach (string mode in new[] { "refuse", "timeout", "approve" })
            using (var invitation = new PhoneInvitation(Host, trust, () => Interlocked.Read(ref time)))
            {
                string nonce = PhoneProof.RandomCode(), reply = null;
                string request = LoginRequest(phone, nonce, invitation.Code, blob);
                Check(invitation.LoginPrint == null && invitation.LoginBlob == null, "empty invitation");
                var peer = new Thread(delegate() {
                    reply = PhoneProof.Respond(true, nonce, request, Host, trust);
                }) { IsBackground = true };
                peer.Start();
                Check(SpinWait.SpinUntil(() => invitation.Pending == id, 4000), mode + " login pending");
                Check(invitation.LoginPrint == print && invitation.LoginBlob == null && !trust.Has(id, Host),
                    "only the fingerprint is available before app approval");
                invitation.Decide("wrong-id", true);
                Check(!invitation.Accepted && invitation.LoginBlob == null, "wrong app identity cannot export login");
                if (mode == "timeout") Interlocked.Add(ref time, 60001);
                invitation.Decide(id, mode != "refuse");
                Check(peer.Join(5000), mode + " login reply");
                bool accepted = mode == "approve";
                Check(invitation.Accepted == accepted && reply == (accepted ? "OK " + id : "DENIED") &&
                    trust.Has(id, Host) == accepted && invitation.LoginBlob == (accepted ? blob : null),
                    mode + " app approval gates login export");
            }
            string challenge = PhoneProof.RandomCode();
            Check(PhoneProof.Respond(false, challenge, Sign(phone, challenge, ""), Host, trust) == "OK " + id,
                "regular app proof after login pairing");
            Check(PhoneProof.Respond(false, challenge, LoginRequest(phone, challenge, "", blob), Host, trust) == "DENIED",
                "paired phone still needs a new invitation to offer a login key");
        }

        private static void ConcurrentRevoke(string folder)
        {
            var directory = Path.Combine(folder, "concurrent-trust-" + Guid.NewGuid().ToString("N"));
            var owner = new PhoneTrust(directory);
            var watcher = new PhoneTrust(directory);
            string first = new string('a', 64), other = new string('b', 64);
            string path = Path.Combine(directory, first + ".phone");
            owner.Approve(first, Host);
            owner.Approve(other, Host);
            int revoked = 0, reads = 0;
            Action<string> handler = id => { if (id == first) Interlocked.Increment(ref revoked); };
            PhoneTrust.Revoked += handler;
            try
            {
                bool denied = false;
                using (var locked = File.OpenRead(path))
                {
                    try { owner.Revoke(first); }
                    catch (IOException) { denied = true; }
                }
                Check(denied && revoked == 0 && watcher.Has(first, Host), "failed deletion must not signal success");
                Exception error = null;
                using (var stop = new ManualResetEventSlim())
                {
                    var reader = new Thread(delegate() {
                        try
                        {
                            while (!stop.IsSet)
                            {
                                watcher.Has(first, Host);
                                if (!watcher.Has(other, Host)) throw new IOException("unrelated record lost");
                                Interlocked.Increment(ref reads);
                                Thread.Yield();
                            }
                        }
                        catch (Exception e) { error = e; }
                    }) { IsBackground = true };
                    reader.Start();
                    try
                    {
                        Check(SpinWait.SpinUntil(() => Volatile.Read(ref reads) >= 2, 3000), "watcher startup");
                        for (int i = 0; i < 24; i++)
                        {
                            owner.Revoke(first);
                            Check(!watcher.Has(first, Host) && watcher.Has(other, Host), "concurrent revoke");
                            owner.Approve(first, Host);
                        }
                    }
                    finally { stop.Set(); Check(reader.Join(4000), "watcher deadlock"); }
                }
                Check(error == null && revoked == 24 && reads > 1, "concurrent trust checks");
                using (var ssh = File.Open(path, FileMode.Open, FileAccess.Read, FileShare.Read | FileShare.Delete))
                    owner.Revoke(first);
                Check(revoked == 25 && !watcher.Has(first, Host) && watcher.Has(other, Host), "delete-sharing reader");
                owner.Revoke(other);
            }
            finally { PhoneTrust.Revoked -= handler; }
        }

        private static string ReadHost(StreamReader reader)
        {
            var line = reader.ReadLineAsync();
            Check(line.Wait(5000), "host reply timed out");
            return line.Result;
        }

        internal static void Peer(string name, Func<string, string> answer, string expected,
            Action<StreamReader, StreamWriter> after = null)
        {
            using (var peer = new NamedPipeClientStream(".", name, PipeDirection.InOut, PipeOptions.Asynchronous))
            {
                peer.Connect(4500);
                var input = new StreamReader(peer, Frames.Utf8);
                var output = new StreamWriter(peer, Frames.Utf8) { NewLine = "\n", AutoFlush = true };
                string challenge = ReadHost(input);
                Check(challenge != null && challenge.Length == 32, "challenge on hosted channel");
                output.WriteLine(answer(challenge));
                Check(ReadHost(input) == expected, "hosted phone identity");
                if (after != null) after(input, output);
            }
        }

        private static void HostedPhone(string folder, RSACryptoServiceProvider key, string phone)
        {
            var tool = AgentProgram.Discover(folder).Single(p => p.Id == "CODEX");
            var profile = Path.Combine(folder, "hosted-trust-" + Guid.NewGuid().ToString("N"));
            var trust = new PhoneTrust(profile);
            var name = "Pangdu.Fixture." + Guid.NewGuid().ToString("N");
            string attach = Frames.Json(new { pangdu = "attach", agent = tool.Id, cwd = folder });
            bool rejected = false;
            try { using (new AgentHost(tool, folder, AgentHost.PipeName)) { } }
            catch (ArgumentException) { rejected = true; }
            Check(rejected, "production endpoint cannot downgrade to a raw test pipe");
            using (var second = new RSACryptoServiceProvider(3072, new CspParameters(24) {
                Flags = CspProviderFlags.CreateEphemeralKey }))
            using (var host = new AgentHost(tool, folder, name, false, trust, Host))
            {
                second.PersistKeyInCsp = false;
                string other = PhoneProof.Hash(second.ExportParameters(false).Modulus);
                Func<string, string> sign = nonce => Sign(key, nonce, "");
                Func<string, string> alternate = nonce => Sign(second, nonce, "");
                AgentChecks.DualHosts(folder, Host, phone, sign, other, alternate);
                const string workspace = @"{""pangdu"":""workspace""}";
                Action<StreamReader, StreamWriter> query = (input, output) => {
                    int revision = host.Journal.Revision;
                    output.WriteLine(workspace);
                    var reply = Frames.Parse(ReadHost(input));
                    Check(reply.Count == 3 && reply.Text("pangdu") == "workspace" &&
                        reply.Text("agent") == tool.Id && reply.Text("cwd") == Path.GetFullPath(folder),
                        "Authenticated workspace is limited to current agent and folder");
                    Check(ReadHost(input) == null && host.Journal.Revision == revision,
                        "Lookup closes without history, attachment or journal entries");
                };
                Peer(name, nonce => attach, "DENIED");
                Peer(name, nonce => workspace, "DENIED");
                Peer(name, sign, "DENIED");
                trust.Approve(phone, Host);
                trust.Approve(other, Host);
                Peer(name, alternate, "OK " + other, query);
                Peer(name, alternate, "OK " + other, (input, output) => {
                    output.WriteLine(@"{""pangdu"":""workspace"",""path"":""x""}");
                    Check(ReadHost(input) == Frames.Error("MISMATCH") && ReadHost(input) == null,
                        "Workspace query cannot specify a target");
                });
                Peer(name, alternate, "OK " + other, (input, output) => {
                    output.WriteLine(Frames.Json(new { pangdu = "attach", agent = "wrong", cwd = folder }));
                    Check(ReadHost(input).Contains("MISMATCH"), "wrong tool cannot claim the grant");
                });
                string proof = "", instance = "";
                Action<StreamReader, StreamWriter> join = (input, output) => {
                    output.WriteLine(instance == "" ? attach : Frames.Json(new {
                        pangdu = "attach", agent = tool.Id, cwd = folder, resumeInstance = instance }));
                    output.WriteLine(@"{""jsonrpc"":""2.0"",""id"":1,""method"":""initialize"",""params"":{""protocolVersion"":1}}");
                    Check(ReadHost(input).Contains("protocolVersion"), "authenticated initialize");
                    output.WriteLine(Frames.Json(new { jsonrpc = "2.0", id = 2, method = "session/new", @params = new { cwd = folder } }));
                    Check(ReadHost(input).Contains("sessionId"), "authenticated session");
                    var grant = Frames.Parse(ReadHost(input));
                    Check(grant.Text("pangdu") == "attached" && (instance == "" || instance == grant.Text("instance")),
                        "same phone can reattach to the grant");
                    instance = grant.Text("instance");
                };
                Peer(name, nonce => proof = sign(nonce), "OK " + phone, (input, output) => {
                    join(input, output);
                    trust.Revoke(other);
                    output.WriteLine(Frames.Json(new { jsonrpc = "2.0", id = 3, method = "session/prompt",
                        @params = new { sessionId = "fixture", prompt = new[] { new { type = "text", text = "test" } } } }));
                    Check(ReadHost(input).Contains("本地回复") && ReadHost(input).Contains("request_permission"),
                        "unrelated revocation must not interrupt a prompt");
                });
                trust.Approve(other, Host);
                Peer(name, nonce => proof, "DENIED");
                Peer(name, alternate, "DENIED");
                Peer(name, sign, "OK " + phone, query);
                Peer(name, sign, "OK " + phone, (input, output) => {
                    join(input, output);
                    Check(ReadHost(input).Contains("本地回复") && ReadHost(input).Contains("request_permission"),
                        "history and approval only for original phone");
                    trust.Revoke(phone);
                    Check(ReadHost(input) == null, "revocation closes active phone transport");
                });
                Check(!host.Finished && host.Status.Contains("重开托管"), "computer retains control after revocation");
                Peer(name, sign, "DENIED");
                trust.Approve(phone, Host);
                Peer(name, sign, "DENIED");
                Peer(name, alternate, "DENIED");
                Check(!host.Finished, "no remote takeover, local grant survives");
            }
            using (var replacement = new AgentHost(tool, folder, name, false, trust, Host))
                Peer(name, nonce => Sign(key, nonce, ""), "OK " + phone, (input, output) => {
                    output.WriteLine(attach);
                    output.WriteLine(@"{""jsonrpc"":""2.0"",""id"":1,""method"":""initialize"",""params"":{""protocolVersion"":1}}");
                    Check(ReadHost(input).Contains("protocolVersion"), "local restart permits new grant");
                    // Simulate a second assistant process deleting the synthetic trust record
                    // without raising an in-process event. The connected phone sends no further bytes.
                    File.Delete(Path.Combine(profile, phone + ".phone"));
                    Check(ReadHost(input) == null && !replacement.Finished && replacement.Status.Contains("重开托管"),
                        "external revocation disconnects idle phone but leaves computer in control");
                });
        }

        internal static void Test(string folder)
        {
            PhoneLoginStoreChecks.Test(folder);
            ConcurrentRevoke(folder);
            var trust = new PhoneTrust(Path.Combine(folder, "phone-test-" + Guid.NewGuid().ToString("N")));
            var card = new ConnectionCard { Name = "test", User = "fixture", Host = "192.168.1.24", Fingerprint = Host };
            string pair = PhoneProof.RandomCode();
            var basic = Frames.Parse(card.ToJson());
            var paired = Frames.Parse(card.ToJson(pair));
            Check(basic.Number("v") == 1 && !basic.ContainsKey("pair"), "v1 changed");
            Check(paired.Number("v") == 2 && paired.Text("pair") == pair && paired.Count == basic.Count + 1, "v2");
            using (var bitmap = card.Render(274, pair)) Check(bitmap.Width <= 274, "pair QR");
            card.Fingerprint = "";
            bool rejected = false;
            try { card.ToJson(pair); } catch (FormatException) { rejected = true; }
            Check(rejected, "missing fingerprint");
            var opts = new CspParameters(24) { Flags = CspProviderFlags.CreateEphemeralKey };
            using (var rsa = new RSACryptoServiceProvider(3072, opts))
            {
                rsa.PersistKeyInCsp = false;
                string challenge = PhoneProof.RandomCode();
                string proof = Sign(rsa, challenge, "");
                string id = PhoneProof.Hash(rsa.ExportParameters(false).Modulus);
                LoginInvitation(folder, rsa, id);
                HostedPhone(folder, rsa, id);
                Check(PhoneProof.Validate(proof, challenge, "", Host) == id, "ID");
                Check(PhoneProof.Respond(false, challenge, proof, Host, trust) == "DENIED", "absent");
                long time = 0;
                foreach (string mode in new[] { "expired", "refused", "consent-timeout", "approve" })
                {
                    using (var invitation = new PhoneInvitation(Host, trust, () => Interlocked.Read(ref time)))
                    {
                        var code = invitation.Code;
                        var nonce = PhoneProof.RandomCode();
                        string answer = null, request = Sign(rsa, nonce, code);
                        if (mode == "expired") Interlocked.Add(ref time, 300001);
                        var thread = new Thread(delegate() {
                            answer = PhoneProof.Respond(true, nonce, request, Host, trust);
                        }) { IsBackground = true };
                        thread.Start();
                        if (mode != "expired")
                        {
                            Check(SpinWait.SpinUntil(() => invitation.Pending == id, 4000), mode + " pending");
                            Check(invitation.LoginPrint == null && invitation.LoginBlob == null, "classic invitation has no SSH offer");
                            Check(!trust.Has(id, Host), "trust before approval");
                            invitation.Decide("bad-id", true);
                            Check(!invitation.Closed && !trust.Has(id, Host), "wrong displayed id");
                            if (mode == "consent-timeout") Interlocked.Add(ref time, 60001);
                            invitation.Decide(id, mode != "refused");
                        }
                        Check(thread.Join(5000), "client stuck");
                        Check(answer == (mode == "approve" ? "OK " + id : "DENIED"), mode);
                        Check(invitation.LoginBlob == null, "classic approval never exports SSH key");
                        Check(trust.Has(id, Host) == (mode == "approve"), "record " + mode);
                        if (mode == "approve")
                            Check(PhoneProof.Respond(true, nonce, request, Host, trust) == "DENIED", "used invite");
                    }
                }
                Check(PhoneProof.Respond(false, challenge, proof, Host, trust) == "OK " + id, "verified");
                Check(PhoneProof.Respond(false, challenge, Sign(rsa, challenge, pair), Host, trust) == "DENIED", "pair as verify");
                Check(PhoneProof.Respond(true, challenge, proof, Host, trust) == "DENIED", "verify as pair");
                Check(PhoneProof.Respond(false, PhoneProof.RandomCode(), proof, Host, trust) == "DENIED", "replay");
                Check(PhoneProof.Respond(false, challenge, proof, Host.Replace("GIU","AAB"), trust) == "DENIED", "host");
                foreach (var broken in new[] { "", "{}", proof + "\n", new string('x', 2049), proof.Insert(1, "\"code\":\"\","),
                    proof.Replace("signature", "notSignature"), proof.Replace("modulus", "id") })
                    Check(PhoneProof.Respond(false, challenge, broken, Host, trust) == "DENIED", "bad input");
                string other = new string('d', 64);
                trust.Approve(other, Host);
                Check(trust.Devices().Count() == 2, "two devices");
                string revokeEventId = null;
                Action<string> revoked = revokedPhone => revokeEventId = revokedPhone;
                PhoneTrust.Revoked += revoked;
                trust.Revoke(id);
                PhoneTrust.Revoked -= revoked;
                Check(revokeEventId == id, "active local sessions receive the revoked phone identity");
                Check(trust.Devices().Single() == other, "revoke one");
                Check(PhoneProof.Respond(false, challenge, proof, Host, trust) == "DENIED", "revoked");
                trust.Revoke(other);
                using (var stream = new MemoryStream())
                {
                    PhoneProof.Write(stream, challenge);
                    Check(stream.Length == 33 && stream.ToArray()[32] == 10, "LF");
                    stream.Position = 0;
                    Check(PhoneProof.Read(stream, 32) == challenge, "challenge line");
                }
            }
            Console.WriteLine("Phone pairing PASS: {0} checks (isolated pipe, ephemeral RSA and temporary store)", count);
        }
    }
}
