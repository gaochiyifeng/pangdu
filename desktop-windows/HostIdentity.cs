using System;
using System.IO;
using System.Security.Cryptography;
using System.Text;

namespace Pangdu.Link
{
    // Persistent per-user ECDSA P-256 computer identity protected by Windows DPAPI (CurrentUser).
    // Uses standard RFC 5656 ecdsa-sha2-nistp256 wire blob hashing so fingerprints, 9-digit device
    // codes, PhoneTrust records and LanDiscovery labels remain 100% compatible with existing checks.
    internal sealed class HostIdentity
    {
        private static readonly byte[] Entropy = Encoding.ASCII.GetBytes("pangdu-host-identity-v1");
        private static readonly byte[] SshPrefix = BuildSshPrefix();
        private readonly byte[] privateBlob;
        internal readonly byte[] PublicPoint;   // 65 bytes: 0x04 || X(32) || Y(32)
        internal readonly string Fingerprint;   // "SHA256:<43-char base64>"
        internal readonly string HostId;        // 64 lowercase hex = SHA256(UTF8(Fingerprint))

        private static byte[] BuildSshPrefix()
        {
            using (var ms = new MemoryStream())
            {
                WriteString(ms, "ecdsa-sha2-nistp256");
                WriteString(ms, "nistp256");
                WriteUInt32(ms, 65);
                return ms.ToArray();
            }
        }

        private static void WriteUInt32(Stream s, int value)
        {
            s.WriteByte((byte)(value >> 24));
            s.WriteByte((byte)(value >> 16));
            s.WriteByte((byte)(value >> 8));
            s.WriteByte((byte)value);
        }

        private static void WriteString(Stream s, string ascii)
        {
            byte[] b = Encoding.ASCII.GetBytes(ascii);
            WriteUInt32(s, b.Length);
            s.Write(b, 0, b.Length);
        }

        private HostIdentity(byte[] eccPrivateBlob)
        {
            if (eccPrivateBlob == null || eccPrivateBlob.Length != 104 ||
                eccPrivateBlob[0] != 0x45 || eccPrivateBlob[1] != 0x43 ||
                eccPrivateBlob[2] != 0x53 || eccPrivateBlob[3] != 0x32 ||
                eccPrivateBlob[4] != 32 || eccPrivateBlob[5] != 0 ||
                eccPrivateBlob[6] != 0 || eccPrivateBlob[7] != 0)
                throw new InvalidDataException("Invalid ECDSA P-256 private blob");
            privateBlob = (byte[])eccPrivateBlob.Clone();
            PublicPoint = new byte[65];
            PublicPoint[0] = 0x04;
            Buffer.BlockCopy(privateBlob, 8, PublicPoint, 1, 64);
            Fingerprint = FingerprintFromPoint(PublicPoint);
            HostId = PhoneProof.Hash(Frames.Utf8.GetBytes(Fingerprint));
        }

        internal static string DefaultPath
        {
            get
            {
                string home = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
                if (String.IsNullOrWhiteSpace(home)) throw new IOException();
                return Path.Combine(home, "Pangdu", "link", "host-identity.dpapi");
            }
        }

        internal static HostIdentity CreateEphemeral()
        {
            var creation = new CngKeyCreationParameters {
                ExportPolicy = CngExportPolicies.AllowPlaintextExport,
                KeyUsage = CngKeyUsages.Signing
            };
            using (var key = CngKey.Create(CngAlgorithm.ECDsaP256, null, creation))
                return new HostIdentity(key.Export(CngKeyBlobFormat.EccPrivateBlob));
        }

        internal static HostIdentity LoadOrCreate(string path = null)
        {
            string target = path ?? DefaultPath;
            string dir = Path.GetDirectoryName(target);
            if (!String.IsNullOrEmpty(dir) && Directory.Exists(dir) &&
                (File.GetAttributes(dir) & FileAttributes.ReparsePoint) != 0)
                throw new IOException("Unsafe identity directory");

            if (File.Exists(target))
            {
                if ((File.GetAttributes(target) & FileAttributes.ReparsePoint) != 0)
                    throw new IOException("Unsafe identity file");
                byte[] encrypted = File.ReadAllBytes(target);
                byte[] plain = ProtectedData.Unprotect(encrypted, Entropy, DataProtectionScope.CurrentUser);
                try { return new HostIdentity(plain); }
                finally { Array.Clear(plain, 0, plain.Length); }
            }

            if (!String.IsNullOrEmpty(dir)) Directory.CreateDirectory(dir);
            var created = CreateEphemeral();
            byte[] cipher = ProtectedData.Protect(created.privateBlob, Entropy, DataProtectionScope.CurrentUser);
            string temp = target + "." + Guid.NewGuid().ToString("N") + ".tmp";
            File.WriteAllBytes(temp, cipher);
            try
            {
                if (File.Exists(target))
                {
                    File.Delete(temp);
                    return LoadOrCreate(target);
                }
                File.Move(temp, target);
            }
            catch
            {
                try { if (File.Exists(temp)) File.Delete(temp); } catch { }
                throw;
            }
            return created;
        }

        internal static string FingerprintFromPoint(byte[] point65)
        {
            if (point65 == null || point65.Length != 65 || point65[0] != 0x04)
                throw new InvalidDataException("Invalid P-256 public point");
            byte[] blob = new byte[SshPrefix.Length + 65];
            Buffer.BlockCopy(SshPrefix, 0, blob, 0, SshPrefix.Length);
            Buffer.BlockCopy(point65, 0, blob, SshPrefix.Length, 65);
            using (var sha = SHA256.Create())
                return "SHA256:" + Convert.ToBase64String(sha.ComputeHash(blob)).TrimEnd('=');
        }

        internal byte[] Sign(byte[] data)
        {
            using (var key = CngKey.Import(privateBlob, CngKeyBlobFormat.EccPrivateBlob))
            using (var dsa = new ECDsaCng(key) { HashAlgorithm = CngAlgorithm.Sha256 })
            {
                byte[] sig = dsa.SignData(data);
                if (sig.Length != 64) throw new CryptographicException("Unexpected ECDSA signature size");
                return sig;
            }
        }

        internal static bool Verify(byte[] point65, byte[] data, byte[] sig64)
        {
            if (point65 == null || point65.Length != 65 || point65[0] != 0x04 ||
                sig64 == null || sig64.Length != 64 || data == null) return false;
            try
            {
                byte[] pubBlob = new byte[72];
                pubBlob[0] = 0x45; pubBlob[1] = 0x43; pubBlob[2] = 0x53; pubBlob[3] = 0x31; // "ECS1"
                pubBlob[4] = 32;
                Buffer.BlockCopy(point65, 1, pubBlob, 8, 64);
                using (var key = CngKey.Import(pubBlob, CngKeyBlobFormat.EccPublicBlob))
                using (var dsa = new ECDsaCng(key) { HashAlgorithm = CngAlgorithm.Sha256 })
                    return dsa.VerifyData(data, sig64);
            }
            catch (CryptographicException) { return false; }
        }
    }
}
