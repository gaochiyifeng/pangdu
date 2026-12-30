using System;
using System.Collections.Generic;
using System.Drawing;
using System.Globalization;
using System.Net;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;
using System.Text.RegularExpressions;
using System.Web.Script.Serialization;
using QRCoder;

namespace Pangdu.Link
{
    // Keep this allowlist aligned with Android pc/Computer.kt. This is a bookmark only.
    internal sealed class ConnectionCard
    {
        internal string Name, Host, User, Alternate = "", Fingerprint = "", Mode = "", Relay = "";
        internal int Port = 22, DesktopPort = 21118;

        private static bool IsClean(string value)
        {
            for (int i = 0; i < value.Length; ++i)
            {
                char c = value[i];
                if (Char.IsControl(c) || (c >= '\u202a' && c <= '\u202e') ||
                    (c >= '\u2066' && c <= '\u2069')) return false;
                if (Char.IsSurrogate(c))
                {
                    if (!Char.IsSurrogatePair(value, i)) return false;
                    ++i;
                }
            }
            return true;
        }

        internal static bool IsAddress(string host)
        {
            if (String.IsNullOrEmpty(host) || host.Length > 253 || !IsClean(host)) return false;
            IPAddress address;
            if (IPAddress.TryParse(host, out address))
            {
                if (address.AddressFamily == AddressFamily.InterNetworkV6)
                    return Regex.IsMatch(host, @"\A[a-fA-F0-9:]{2,39}\z") &&
                        !address.IsIPv6Multicast && !address.IsIPv6LinkLocal && !address.IsIPv4MappedToIPv6 &&
                        !IPAddress.IsLoopback(address) && !address.Equals(IPAddress.IPv6Any);
                var bytes = address.GetAddressBytes();
                return address.ToString() == host && bytes[0] > 0 && bytes[0] < 224 &&
                    bytes[0] != 127 && !(bytes[0] == 169 && bytes[1] == 254);
            }
            if (host.Equals("localhost", StringComparison.OrdinalIgnoreCase) || !Regex.IsMatch(host, "[a-zA-Z]"))
                return false;
            foreach (string label in host.Split('.'))
                if (!Regex.IsMatch(label, @"\A[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?\z"))
                    return false;
            return true;
        }

        internal static int ReadPort(string text)
        {
            int port;
            if (!Int32.TryParse(text, NumberStyles.None, CultureInfo.InvariantCulture, out port) ||
                port < 1 || port > 65535)
                throw new FormatException("端口应在 1 到 65535 之间");
            return port;
        }

        internal string ToJson(string pair = null)
        {
            if (String.IsNullOrWhiteSpace(Name) || Name.Length > 60 || !IsClean(Name))
                throw new FormatException("请填写 1 至 60 个字符的电脑名称");
            if (!IsAddress(Host) || (Alternate != "" && !IsAddress(Alternate)))
                throw new FormatException("请选择有效的本机地址");
            if (String.Equals(Host, Alternate, StringComparison.OrdinalIgnoreCase))
                throw new FormatException("备用地址应与首选地址不同");
            if (String.IsNullOrWhiteSpace(User) || User.Length > 100 || !IsClean(User) || User.IndexOfAny("/:?#".ToCharArray()) >= 0)
                throw new FormatException("请检查 Windows 用户名");
            if (Port < 1 || Port > 65535 || DesktopPort < 1 || DesktopPort > 65535)
                throw new FormatException("端口应在 1 到 65535 之间");
            if (Fingerprint != "" && !Regex.IsMatch(Fingerprint, @"\ASHA256:[A-Za-z0-9+/]{43}\z"))
                throw new FormatException("无法核对本机公钥，请刷新");

            var payload = new Dictionary<string, object> {
                { "v", 1 }, { "type", "pangdu-pc" }, { "name", Name }, { "host", Host },
                { "user", User }, { "port", Port }, { "desktopPort", DesktopPort },
                { "fingerprint", Fingerprint }
            };
            if (Alternate.Length != 0) payload.Add("altHost", Alternate);
            if (Mode == "tunnel")
            {
                payload.Add("mode", "tunnel");
                if (!String.IsNullOrEmpty(Relay))
                    payload.Add("relay", TunnelPreferences.NormalizeRelayUrl(Relay, true));
            }
            if (pair != null)
            {
                if (!Regex.IsMatch(pair, @"\A[a-f0-9]{32}\z") || String.IsNullOrEmpty(Fingerprint))
                    throw new FormatException("请先核对本机 SSH 指纹");
                payload["v"] = 2;
                payload.Add("pair", pair);
            }
            return new JavaScriptSerializer().Serialize(payload);
        }

        // Parse only the public OpenSSH ECDSA line and hash its SSH wire-format key blob.
        internal static string PublicFingerprint(string line)
        {
            if (String.IsNullOrWhiteSpace(line) || line.Length > 8192) return "";
            string[] fields = line.Split(new[] { ' ', '\t' }, StringSplitOptions.RemoveEmptyEntries);
            if (fields.Length < 2 || !Regex.IsMatch(fields[0], @"\Aecdsa-sha2-nistp(256|384|521)\z"))
                return "";
            byte[] blob;
            try { blob = Convert.FromBase64String(fields[1]); }
            catch (FormatException) { return ""; }
            int index = 0;
            string curve = fields[0].Substring("ecdsa-sha2-".Length);
            if (!ReadLabel(blob, ref index, fields[0]) || !ReadLabel(blob, ref index, curve)) return "";
            int pointLength = curve == "nistp256" ? 65 : curve == "nistp384" ? 97 : 133;
            if (blob.Length != index + 4 + pointLength || blob[index] != 0 || blob[index+1] != 0 ||
                blob[index+2] != 0 || blob[index+3] != pointLength || blob[index+4] != 4) return "";
            using (var sha = SHA256.Create())
                return "SHA256:" + Convert.ToBase64String(sha.ComputeHash(blob)).TrimEnd('=');
        }

        private static bool ReadLabel(byte[] bytes, ref int offset, string label)
        {
            if (offset + 4 + label.Length > bytes.Length || bytes[offset] != 0 || bytes[offset+1] != 0 ||
                bytes[offset+2] != 0 || bytes[offset+3] != label.Length ||
                Encoding.ASCII.GetString(bytes, offset+4, label.Length) != label) return false;
            offset += 4 + label.Length;
            return true;
        }

        // An integer pixel grid with the default four-module white border avoids QR blur.
        internal Bitmap Render(int maxPixels, string pair = null)
        {
            string json = ToJson(pair);
            using (var generator = new QRCodeGenerator())
            using (var data = generator.CreateQrCode(json, QRCodeGenerator.ECCLevel.M,
                true, false, QRCodeGenerator.EciMode.Utf8, -1))
            using (var qr = new QRCode(data))
                return qr.GetGraphic(Math.Max(1, maxPixels / data.ModuleMatrix.Count));
        }
    }
}
