using System;
using System.Collections.Generic;
using System.IO;
using System.IO.Pipes;
using System.Security.AccessControl;
using System.Security.Cryptography;
using System.Security.Principal;
using System.Text.RegularExpressions;
using System.Threading;

namespace Pangdu.Link
{
    // Only a public-key identifier and this computer's public fingerprint are retained.
    internal sealed class PhoneTrust
    {
        internal static event Action<string> Revoked;
        // The UI, presence worker and active transfers can use distinct stores for the same account.
        private static readonly object records = new object();
        private readonly string directory;
        internal PhoneTrust(string path) { directory = path; }
        internal static PhoneTrust Current()
        {
            string home = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
            if (String.IsNullOrWhiteSpace(home)) throw new IOException();
            return new PhoneTrust(Path.Combine(home, "Pangdu", "link", "phones"));
        }
        private string FileFor(string id)
        {
            if (!Regex.IsMatch(id, @"\A[a-f0-9]{64}\z")) throw new InvalidDataException();
            if (Directory.Exists(directory) && (File.GetAttributes(directory) & FileAttributes.ReparsePoint) != 0)
                throw new IOException();
            var path = Path.Combine(directory, id + ".phone");
            if (File.Exists(path) && (File.GetAttributes(path) & FileAttributes.ReparsePoint) != 0)
                throw new IOException();
            return path;
        }
        internal bool Has(string id, string host)
        {
            lock (records)
            {
                try
                {
                    var path = FileFor(id);
                    if (!PhoneProof.ValidHost(host) || !File.Exists(path)) return false;
                    // A separate SSH helper process must not prevent the owner from revoking.
                    // Check length on the open file and recheck the name after closing it.
                    using (var stream = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read | FileShare.Delete))
                    using (var reader = new BinaryReader(stream, Frames.Utf8))
                        if (stream.Length != 50 || Frames.Utf8.GetString(reader.ReadBytes(50)) != host) return false;
                    return File.Exists(path);
                }
                catch (FileNotFoundException) { return false; }
                catch (DirectoryNotFoundException) { return false; }
            }
        }
        internal void Approve(string id, string host)
        {
            if (!PhoneProof.ValidHost(host)) throw new InvalidDataException();
            lock (records)
            {
                Directory.CreateDirectory(directory);
                var path = FileFor(id);
                if (Has(id, host)) return;
                using (var file = new FileStream(path, FileMode.CreateNew, FileAccess.Write, FileShare.None))
                {
                    var data = Frames.Utf8.GetBytes(host);
                    file.Write(data, 0, data.Length);
                }
            }
        }
        internal void Revoke(string id)
        {
            lock (records) File.Delete(FileFor(id));
            // Notify only after successful deletion and outside the store lock.
            var handlers = Revoked;
            if (handlers == null) return;
            foreach (Action<string> handler in handlers.GetInvocationList())
                try { handler(id); } catch (Exception) { }
        }
        internal IEnumerable<string> Devices()
        {
            if (!Directory.Exists(directory) || (File.GetAttributes(directory) & FileAttributes.ReparsePoint) != 0)
                yield break;
            foreach (var path in Directory.EnumerateFiles(directory, "*.phone"))
            {
                var id = Path.GetFileNameWithoutExtension(path);
                if (Regex.IsMatch(id, @"\A[a-f0-9]{64}\z")) yield return id;
            }
        }
    }

    internal static class PhoneProof
    {
        internal static string RandomCode()
        {
            byte[] raw = new byte[16];
            using (var rng = RandomNumberGenerator.Create()) rng.GetBytes(raw);
            return BitConverter.ToString(raw).Replace("-", "").ToLowerInvariant();
        }

        internal static bool ValidHost(string host)
        {
            return host != null && Regex.IsMatch(host, @"\ASHA256:[a-zA-Z0-9+/]{43}\z");
        }

        internal static string Hash(byte[] data)
        {
            using (var sha = SHA256.Create())
                return BitConverter.ToString(sha.ComputeHash(data)).Replace("-", "").ToLowerInvariant();
        }

        private static byte[] Decode(string value)
        {
            if (value.Length != 512) throw new InvalidDataException();
            var data = Convert.FromBase64String(value);
            if (data.Length != 384 || Convert.ToBase64String(data) != value) throw new InvalidDataException();
            return data;
        }

        // RFC 4253 ssh-rsa blob from Android Keystore: type, exponent 65537, positive 3072-bit mpint.
        internal static string LoginFingerprint(string blob)
        {
            byte[] prefix = { 0,0,0,7,115,115,104,45,114,115,97, 0,0,0,3,1,0,1, 0,0,1,129,0 };
            if (blob == null || blob.Length != 544) throw new InvalidDataException();
            byte[] key = Convert.FromBase64String(blob);
            if (key.Length != 407 || Convert.ToBase64String(key) != blob ||
                key[23] < 128 || (key[406] & 1) == 0) throw new InvalidDataException();
            for (int i = 0; i < prefix.Length; ++i)
                if (key[i] != prefix[i]) throw new InvalidDataException();
            using (var hash = SHA256.Create())
                return "SHA256:" + Convert.ToBase64String(hash.ComputeHash(key)).TrimEnd('=');
        }

        internal static string Validate(string line, string challenge, string code, string host)
        {
            string login;
            return Validate(line, challenge, code, host, out login);
        }

        internal static string Validate(string line, string challenge, string code, string host, out string login)
        {
            login = null;
            if (!ValidHost(host) || !Regex.IsMatch(challenge, @"\A[a-f0-9]{32}\z") ||
                (code.Length != 0 && !Regex.IsMatch(code, @"\A[a-f0-9]{32}\z")) ||
                String.IsNullOrEmpty(line) || Frames.Utf8.GetByteCount(line) > 2048) throw new InvalidDataException();
            const string field = @"""(?:code|host|modulus|signature|login)""[ \t]*:[ \t]*""[A-Za-z0-9+/=:]*""";
            line = line.Replace("\\/", "/");
            bool request = code.Length > 0 && line.Contains("\"login\"");
            if (!Regex.IsMatch(line, @"\A[ \t]*\{[ \t]*" + field + @"(?:[ \t]*,[ \t]*" + field +
                (request ? "){4}" : "){3}") + @"[ \t]*\}[ \t]*\z")) throw new InvalidDataException();
            var data = Frames.Parse(line);
            if (data.Count != (request ? 5 : 4) || data.Text("code") != code || data.Text("host") != host)
                throw new InvalidDataException();
            byte[] modulus = Decode(data.Text("modulus")), signature = Decode(data.Text("signature"));
            if ((modulus[0] & 128) == 0 || (modulus[383] & 1) == 0) throw new InvalidDataException();
            string text = challenge + "\n" + code + "\n" + host;
            string offered = null;
            if (request)
            {
                offered = data.Text("login");
                LoginFingerprint(offered);
                byte[] ssh = Convert.FromBase64String(offered);
                if (Convert.ToBase64String(ssh, 23, 384) == data.Text("modulus")) throw new InvalidDataException();
                text = "pangdu-login-v1\n" + text + "\n" + offered;
            }
            else text = "pangdu-phone-v1\n" + text;
            byte[] message = Frames.Utf8.GetBytes(text);
            using (var rsa = new RSACryptoServiceProvider(new CspParameters(24) { Flags = CspProviderFlags.CreateEphemeralKey }))
            {
                rsa.PersistKeyInCsp = false;
                rsa.ImportParameters(new RSAParameters { Modulus = modulus, Exponent = new byte[] { 1, 0, 1 } });
                if (!rsa.VerifyData(message, "SHA256", signature)) throw new InvalidDataException();
            }
            login = offered;
            return Hash(modulus);
        }

        internal static string Read(Stream input, int max)
        {
            byte[] data = new byte[max];
            for (int i = 0; i <= max; i++)
            {
                int b = input.ReadByte();
                if (b < 0) throw new EndOfStreamException();
                if (b == 10) return Frames.Utf8.GetString(data, 0, i);
                if (i == max) break;
                data[i] = (byte)b;
            }
            throw new InvalidDataException();
        }
        internal static void Write(Stream output, string line)
        {
            var bytes = Frames.Utf8.GetBytes(line + "\n");
            output.Write(bytes, 0, bytes.Length);
            output.Flush();
        }
        internal static string Pipe(string code)
        {
            using (var identity = WindowsIdentity.GetCurrent())
                return "Pangdu.Phone." + Hash(Frames.Utf8.GetBytes(identity.User.Value + "/" + code));
        }

        internal static string Respond(bool pairing, string challenge, string line, string host, PhoneTrust trust)
        {
            try
            {
                if (line == null || Frames.Utf8.GetByteCount(line) > 2048) return "DENIED";
                string code = pairing ? Frames.Parse(line).Text("code") : "";
                if (pairing && code.Length != 32) return "DENIED";
                string id = Validate(line, challenge, code, host);
                if (pairing)
                {
                    using (var pipe = new NamedPipeClientStream(".", Pipe(code), PipeDirection.InOut,
                        PipeOptions.Asynchronous, TokenImpersonationLevel.Identification))
                    {
                        pipe.Connect(1500);
                        Write(pipe, challenge);
                        Write(pipe, line);
                        if (Read(pipe, 68) != "OK " + id) return "DENIED";
                    }
                }
                if (trust.Has(id, host)) return "OK " + id;
            }
            catch (Exception) { }
            return "DENIED";
        }

        internal static bool RunStream(bool pairing, Stream input, Stream output, string host, PhoneTrust trust, out string acceptedId)
        {
            acceptedId = null;
            string challenge = RandomCode(), answer = "DENIED";
            try
            {
                Write(output, challenge);
                var worker = new Thread(delegate() {
                    try
                    {
                        string line = Read(input, 2048);
                        answer = Respond(pairing, challenge, line, host, trust);
                    }
                    catch (Exception) { }
                }) { IsBackground = true };
                worker.Start();
                bool finished = worker.Join(pairing ? 90000 : 30000);
                Write(output, finished ? answer : "DENIED");
                if (finished && answer.StartsWith("OK ", StringComparison.Ordinal))
                {
                    acceptedId = answer.Substring(3);
                    return true;
                }
                return false;
            }
            catch (Exception) { return false; }
        }

        internal static int Run(bool pairing)
        {
            string challenge = RandomCode(), answer = "DENIED";
            using (var output = Console.OpenStandardOutput())
            {
                try
                {
                    Write(output, challenge);
                    var worker = new Thread(delegate() {
                        try
                        {
                            string line = Read(Console.OpenStandardInput(), 2048);
                            answer = Respond(pairing, challenge, line, LocalInfo.Read().Fingerprint, PhoneTrust.Current());
                        }
                        catch (Exception) { }
                    }) { IsBackground = true };
                    worker.Start();
                    bool finished = worker.Join(pairing ? 90000 : 30000);
                    Write(output, finished ? answer : "DENIED");
                    return finished && answer != "DENIED" ? 0 : 1;
                }
                catch (Exception) { return 1; }
            }
        }
    }

    // One local dialog, one single-use code, at most one client. The pipe exists
    // only while the user keeps the pairing dialog open.
    internal sealed class PhoneInvitation : IDisposable
    {
        internal readonly string Code = PhoneProof.RandomCode();
        private readonly string host;
        private readonly PhoneTrust trust;
        private readonly Func<long> clock;
        private readonly long deadline;
        private long consentDeadline;
        private readonly NamedPipeServerStream pipe;
        private readonly object gate = new object();
        private string pending, offeredLogin;
        internal string LoginBlob { get { lock (gate) return accepted ? offeredLogin : null; } }
        internal string LoginPrint { get { lock (gate) return offeredLogin == null ? null : PhoneProof.LoginFingerprint(offeredLogin); } }
        private volatile bool closed, accepted;
        private bool decided, allowRequested;
        internal bool Closed { get { return closed; } }
        internal bool Accepted { get { return accepted; } }
        internal string Pending { get { lock (gate) return pending; } }
        internal long Remaining { get { lock (gate) return Math.Max(0L, consentDeadline - clock()); } }
        internal PhoneInvitation(string fingerprint, PhoneTrust store, Func<long> time)
        {
            if (!PhoneProof.ValidHost(fingerprint)) throw new InvalidDataException();
            host = fingerprint;
            trust = store;
            clock = time;
            deadline = consentDeadline = clock() + 300000;
            var security = new PipeSecurity();
            security.SetAccessRuleProtection(true, false);
            security.AddAccessRule(new PipeAccessRule(new SecurityIdentifier(WellKnownSidType.NetworkSid, null),
                PipeAccessRights.FullControl, AccessControlType.Deny));
            using (var identity = WindowsIdentity.GetCurrent())
                security.AddAccessRule(new PipeAccessRule(identity.User, PipeAccessRights.FullControl, AccessControlType.Allow));
            pipe = new NamedPipeServerStream(PhoneProof.Pipe(Code), PipeDirection.InOut, 1, PipeTransmissionMode.Byte,
                PipeOptions.Asynchronous, 4096, 4096, security);
            new Thread(Serve) { IsBackground = true }.Start();
        }

        internal void Decide(string id, bool allow)
        {
            lock (gate)
            {
                if (closed || decided || pending == null || pending != id) return;
                allowRequested = allow && Remaining > 0;
                decided = true;
                Monitor.PulseAll(gate);
            }
        }

        private void Serve()
        {
            try
            {
                pipe.WaitForConnection();
                string challenge = PhoneProof.Read(pipe, 32);
                string login;
                string id = PhoneProof.Validate(PhoneProof.Read(pipe, 2048), challenge, Code, host, out login);
                lock (gate)
                {
                    if (!closed && Remaining > 0)
                    {
                        offeredLogin = login;
                        pending = id;
                        consentDeadline = Math.Min(deadline, clock() + 60000);
                        while (!closed && !decided && Remaining > 0) Monitor.Wait(gate, 200);
                    }
                    if (!closed && allowRequested && Remaining > 0 && pipe.IsConnected)
                    {
                        trust.Approve(id, host);
                        accepted = true;
                    }
                    closed = true;
                    PhoneProof.Write(pipe, accepted ? "OK " + id : "DENIED");
                }
            }
            catch (Exception) { /* The dialog reports whether the local record was committed. */ }
            finally { closed = true; pipe.Dispose(); }
        }
        public void Dispose()
        {
            lock (gate)
            {
                if (closed) return;
                closed = true;
                Monitor.PulseAll(gate);
            }
            pipe.Dispose();
        }
    }
}
