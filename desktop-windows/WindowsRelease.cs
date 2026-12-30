using System;
using System.Collections.Generic;
using System.Globalization;
using System.IO;
using System.IO.Compression;
using System.Net;
using System.Security.Cryptography;
using System.Text;
using System.Text.RegularExpressions;
using System.Web.Script.Serialization;

namespace Pangdu.Link
{
    internal sealed class WindowsRelease
    {
        internal const int CurrentCode = 14;
        internal const int CurrentBatch = 99;
        internal const string CurrentName = "0.014";
        internal const string Root = BrandDefaults.WindowsUpdateRoot;
        private const int ManifestLimit = 65536;
        private static readonly UTF8Encoding Utf8 = new UTF8Encoding(false, true);

        // Release signing keys must arrive via a reviewed build. Never import a key from the server,
        // the settings file, an environment variable or a user-selected update archive.
        private static readonly Dictionary<string, RSAParameters> TrustedKeys = new Dictionary<string, RSAParameters>(StringComparer.Ordinal);
        internal static bool Available { get { return TrustedKeys.Count != 0; } }
        internal static long Now { get { return (DateTime.UtcNow.Ticks - 621355968000000000L) / TimeSpan.TicksPerSecond; } }

        private static readonly string[] Fields = { "schemaVersion", "channel", "keyId", "issuedAt", "expiresAt", "product",
            "versionCode", "versionName", "url", "sha256", "sizeBytes", "notes" };
        private static readonly HashSet<string> Numeric = new HashSet<string> {
            "schemaVersion", "issuedAt", "expiresAt", "versionCode", "sizeBytes"
        };

        internal readonly string Version, Notes, Address, Hash;
        internal readonly int Code, Bytes;
        internal readonly long Expires;

        private WindowsRelease(Dictionary<string, string> values)
        {
            Version = values["versionName"]; Notes = values["notes"];
            Address = values["url"]; Hash = values["sha256"];
            Code = Int32.Parse(values["versionCode"], CultureInfo.InvariantCulture);
            Bytes = Int32.Parse(values["sizeBytes"], CultureInfo.InvariantCulture);
            Expires = Int64.Parse(values["expiresAt"], CultureInfo.InvariantCulture);
        }

        // Strict, flat JSON. Reject duplicate names, alternate numeric forms and unexpected fields
        // before computing the signed bytes. JSON string escaping does not change the signature.
        private static readonly Regex Value = new Regex(
            "\\G(?:\"(?:[^\"\\\\\\x00-\\x1F]|\\\\(?:[\"\\\\/bfnrt]|u[0-9a-fA-F]{4}))*\"|0|[1-9][0-9]{0,18})",
            RegexOptions.CultureInvariant, TimeSpan.FromMilliseconds(250));
        private static readonly Regex Header = new Regex(
            "\\G[ \\t\\r\\n]*\"([a-zA-Z0-9]+)\"[ \\t\\r\\n]*:[ \\t\\r\\n]*", RegexOptions.CultureInvariant);
        private static readonly Regex Whitespace = new Regex("\\G[ \\t\\r\\n]*");
        private static Dictionary<string, string> Parse(byte[] bytes)
        {
            if (bytes.Length == 0 || bytes.Length > ManifestLimit) throw new InvalidDataException();
            string text = Utf8.GetString(bytes).Trim(' ', '\n', '\t', '\r');
            if (text.Length < 2 || text[0] != '{' || text[text.Length - 1] != '}') throw new InvalidDataException();
            var values = new Dictionary<string, string>(StringComparer.Ordinal);
            var json = new JavaScriptSerializer();
            int pos = 1;
            for (int index = 0; index <= Fields.Length; index++)
            {
                if (index > 0 && (pos >= text.Length || text[pos++] != ',')) throw new InvalidDataException();
                var key = Header.Match(text, pos);
                if (!key.Success) throw new InvalidDataException();
                pos += key.Length;
                string field = key.Groups[1].Value;
                var value = Value.Match(text, pos);
                if (!value.Success || Numeric.Contains(field) == (value.Value[0] == '"') || values.ContainsKey(field) ||
                    (field != "signature" && Array.IndexOf(Fields, field) < 0)) throw new InvalidDataException();
                values.Add(field, Numeric.Contains(field) ? value.Value : json.Deserialize<string>(value.Value));
                pos += value.Length;
                pos += Whitespace.Match(text, pos).Length;
            }
            if (pos != text.Length - 1) throw new InvalidDataException();
            return values;
        }

        private static byte[] Canonical(Dictionary<string,string> values)
        {
            using (var output = new MemoryStream())
            {
                foreach (string name in Fields)
                {
                    byte[] value = Utf8.GetBytes(values[name]);
                    byte[] length = BitConverter.GetBytes(IPAddress.HostToNetworkOrder(value.Length));
                    output.Write(length, 0, length.Length);
                    output.Write(value, 0, value.Length);
                }
                return output.ToArray();
            }
        }

        internal static WindowsRelease Verify(byte[] bytes, IDictionary<string,RSAParameters> keys, long now)
        {
            var values = Parse(bytes);
            var release = new WindowsRelease(values);
            long issued = Int64.Parse(values["issuedAt"], CultureInfo.InvariantCulture);
            string id = values["keyId"];
            RSAParameters key;
            if (values["schemaVersion"] != "1" || values["product"] != "pangdu-link" || values["channel"] != "windows" ||
                issued <= 0 || issued > now + 300 || release.Expires <= now || release.Expires <= issued ||
                release.Expires - issued > 31L * 86400 || release.Code < CurrentCode || release.Code > 2100000000 ||
                release.Version.Length > 32 || !Regex.IsMatch(release.Version, @"\A[0-9]+\.[0-9]+\z") ||
                release.Bytes < 1 || release.Bytes > 104857600 || !Regex.IsMatch(release.Hash, @"\A[0-9a-f]{64}\z") ||
                release.Address != Root + "files/pangdu-link-" + release.Version + "-" + release.Hash.Substring(0,12) + ".zip" ||
                String.IsNullOrWhiteSpace(release.Notes) || release.Notes.Length > 4000 ||
                !Regex.IsMatch(id, @"\A[A-Za-z0-9_-]{1,64}\z") || !keys.TryGetValue(id, out key) ||
                key.Modulus == null || key.Modulus.Length < 384 || key.Modulus.Length > 1024)
                throw new InvalidDataException();
            byte[] signature = Convert.FromBase64String(values["signature"]);
            if (signature.Length != key.Modulus.Length || Convert.ToBase64String(signature) != values["signature"])
                throw new InvalidDataException();
            using (var verifier = new RSACryptoServiceProvider(new CspParameters(24) { Flags = CspProviderFlags.CreateEphemeralKey }))
            {
                verifier.PersistKeyInCsp = false;
                verifier.ImportParameters(key);
                if (verifier.KeySize < 3072 || !verifier.VerifyData(Canonical(values), "SHA256", signature))
                    throw new InvalidDataException();
            }
            return release;
        }

        private static HttpWebResponse Fetch(string url)
        {
            if (!Available || !url.StartsWith(Root, StringComparison.Ordinal)) throw new InvalidOperationException();
            var request = (HttpWebRequest)WebRequest.Create(url);
            request.Method = "GET";
            request.AllowAutoRedirect = false;
            request.Proxy = null;
            request.UseDefaultCredentials = false;
            request.Timeout = request.ReadWriteTimeout = 12000;
            request.AutomaticDecompression = DecompressionMethods.None;
            var reply = (HttpWebResponse)request.GetResponse();
            if (reply.StatusCode != HttpStatusCode.OK || reply.ResponseUri.AbsoluteUri != url)
            { reply.Close(); throw new InvalidDataException(); }
            return reply;
        }

        internal static WindowsRelease Check()
        {
            if (!Available) throw new InvalidOperationException();
            using (var response = Fetch(Root + "latest.json"))
            using (var input = response.GetResponseStream())
            using (var bytes = new MemoryStream())
            {
                if (response.ContentLength > ManifestLimit) throw new InvalidDataException();
                var block = new byte[8192];
                int size;
                while ((size = input.Read(block, 0, block.Length)) > 0)
                {
                    if (bytes.Length + size > ManifestLimit) throw new InvalidDataException();
                    bytes.Write(block, 0, size);
                }
                return Verify(bytes.ToArray(), TrustedKeys, Now);
            }
        }

        internal void Download(string path)
        {
            if (!Available || Code <= CurrentCode || Expires <= Now) throw new InvalidOperationException();
            using (var response = Fetch(Address))
            using (var data = response.GetResponseStream())
            {
                if (response.ContentLength >= 0 && response.ContentLength != Bytes) throw new InvalidDataException();
                SaveVerified(data, path, () => Now);
            }
        }

        // The installer is never opened, extracted, executed or substituted. Publish a new ZIP only after verification.
        internal void SaveVerified(Stream source, string target, Func<long> now)
        {
            if (Code <= CurrentCode || Expires <= now() || !String.Equals(Path.GetExtension(target), ".zip", StringComparison.OrdinalIgnoreCase))
                throw new InvalidDataException();
            string temp = Path.Combine(Path.GetDirectoryName(Path.GetFullPath(target)), ".pangdu-" + Guid.NewGuid().ToString("N") + ".part");
            bool owns = false;
            try
            {
                using (var sink = new FileStream(temp, FileMode.CreateNew, FileAccess.ReadWrite, FileShare.None))
                using (var sha = SHA256.Create())
                {
                    owns = true;
                    byte[] block = new byte[32768];
                    int size;
                    while ((size = source.Read(block, 0, block.Length)) > 0)
                    {
                        if (sink.Length + size > Bytes || now() >= Expires) throw new InvalidDataException();
                        sink.Write(block, 0, size);
                    }
                    if (sink.Length != Bytes) throw new InvalidDataException();
                    sink.Position = 0;
                    string digest = BitConverter.ToString(sha.ComputeHash(sink)).Replace("-", "").ToLowerInvariant();
                    if (digest != Hash) throw new InvalidDataException();
                    sink.Position = 0;
                    using (var archive = new ZipArchive(sink, ZipArchiveMode.Read, true))
                    {
                        var names = new HashSet<string>(StringComparer.Ordinal) {
                            "pangdu-link.exe", "INSTALL.txt", "THIRD_PARTY_NOTICES.txt", "LICENSE", "NOTICE"
                        };
                        long total = 0;
                        foreach (var entry in archive.Entries)
                        {
                            if (!names.Remove(entry.FullName) || entry.Length <= 0 || entry.Length > 209715200 - total ||
                                ((uint)entry.ExternalAttributes >> 28) == 10) throw new InvalidDataException();
                            using (var content = entry.Open())
                                if (content.ReadByte() < 0) throw new InvalidDataException();
                            total += entry.Length;
                        }
                        if (names.Count != 0) throw new InvalidDataException();
                    }
                }
                if (now() >= Expires) throw new InvalidDataException();
                File.Move(temp, target);
                owns = false;
            }
            finally { if (owns) File.Delete(temp); }
        }
    }
}
