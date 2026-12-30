using System;
using System.IO;
using System.Linq;
using System.Security.Cryptography;

namespace Pangdu.Link
{
    // This store is injected only by the GUI entry point. CLI, QR and test window
    // construction cannot implicitly read a previously saved publication grant.
    internal sealed class PresencePreferences
    {
        private static readonly byte[] Purpose = Frames.Utf8.GetBytes("pangdu-link/presence/v1");
        private readonly string directory;
        internal readonly string PathName;

        internal PresencePreferences(string root)
        {
            if (String.IsNullOrEmpty(root) || !Path.IsPathRooted(root)) throw new IOException();
            directory = Path.Combine(root, "Pangdu", "link");
            PathName = Path.Combine(directory, "presence.dpapi");
        }

        private void CheckPath()
        {
            foreach (string item in new[] { Path.GetDirectoryName(directory), directory, PathName })
            {
                if ((Directory.Exists(item) || File.Exists(item)) &&
                    (File.GetAttributes(item) & FileAttributes.ReparsePoint) != 0) throw new IOException();
            }
        }

        internal void Clear()
        {
            CheckPath();
            if (Directory.Exists(directory)) File.Delete(PathName);
        }

        internal void Save(Uri origin, string fingerprint, int port, string[] phones, byte[] secret)
        {
            if (secret == null || secret.Length != 32 || !PhoneProof.ValidHost(fingerprint) ||
                port < 1 || port > 65535 || !Presence.ValidPhones(phones) || phones.Length == 0)
                throw new InvalidDataException();
            CheckPath();
            Directory.CreateDirectory(directory);
            CheckPath();
            string authority = origin.GetLeftPart(UriPartial.Authority);
            Presence.ParseOrigin(authority);
            byte[] encrypted;
            // Fixed capacity prevents reallocation leaving additional copies of the key.
            using (var memory = new MemoryStream(8192))
            using (var output = new BinaryWriter(memory, Frames.Utf8))
            {
                try
                {
                    output.Write(authority);
                    output.Write(fingerprint);
                    output.Write(port);
                    output.Write(phones.Length);
                    foreach (var phone in phones) output.Write(phone);
                    output.Write(secret);
                    output.Flush();
                    var raw = memory.ToArray();
                    try { encrypted = ProtectedData.Protect(raw, Purpose, DataProtectionScope.CurrentUser); }
                    finally { Array.Clear(raw, 0, raw.Length); }
                }
                finally { Array.Clear(memory.GetBuffer(), 0, memory.Capacity); }
            }
            string pending = Path.Combine(directory, "presence-" + Guid.NewGuid().ToString("N") + ".tmp");
            bool created = false;
            try
            {
                using (var file = new FileStream(pending, FileMode.CreateNew, FileAccess.Write, FileShare.None))
                {
                    created = true;
                    file.Write(encrypted, 0, encrypted.Length);
                    file.Flush(true);
                }
                if (File.Exists(PathName)) File.Replace(pending, PathName, null);
                else File.Move(pending, PathName);
                created = false;
            }
            finally { if (created) File.Delete(pending); }
        }

        internal Presence Restore(LocalInfo info, PhoneTrust trust, Func<LocalInfo> source,
            Func<Uri, string, bool> transport)
        {
            CheckPath();
            if (!File.Exists(PathName)) return null;
            byte[] raw = null, secret = null;
            try
            {
                byte[] encoded;
                using (var file = new FileStream(PathName, FileMode.Open, FileAccess.Read, FileShare.Read))
                using (var reader = new BinaryReader(file))
                {
                    if (file.Length == 0 || file.Length > 16384) throw new InvalidDataException();
                    encoded = reader.ReadBytes((int)file.Length);
                }
                raw = ProtectedData.Unprotect(encoded, Purpose, DataProtectionScope.CurrentUser);
                using (var memory = new MemoryStream(raw, false))
                using (var input = new BinaryReader(memory, Frames.Utf8))
                {
                    string origin = input.ReadString(), host = input.ReadString();
                    int port = input.ReadInt32(), count = input.ReadInt32();
                    Presence.ParseOrigin(origin);
                    if (!PhoneProof.ValidHost(host) || info.Fingerprint != host ||
                        port < 1 || port > 65535 || count < 1 || count > 100) throw new InvalidDataException();
                    var phones = new string[count];
                    for (int i = 0; i < count; ++i) phones[i] = input.ReadString();
                    if (!Presence.ValidPhones(phones) || memory.Length - memory.Position != 32)
                        throw new InvalidDataException();
                    secret = input.ReadBytes(32);
                    var valid = phones.Where(id => trust.Has(id, host)).ToArray();
                    if (valid.Length == 0) { Clear(); return null; }
                    if (valid.Length != phones.Length) Save(new Uri(origin), host, port, valid, secret);
                    return new Presence(origin, secret, host, port, trust, valid, source, transport, this);
                }
            }
            catch (Exception)
            {
                Clear();
                throw new InvalidDataException("已清除无效的自动开启配置，请重新设置。");
            }
            finally
            {
                if (raw != null) Array.Clear(raw, 0, raw.Length);
                if (secret != null) Array.Clear(secret, 0, secret.Length);
            }
        }
    }
}
