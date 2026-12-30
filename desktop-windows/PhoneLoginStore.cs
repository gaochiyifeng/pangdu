using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Runtime.InteropServices;
using System.Security.AccessControl;
using System.Security.Principal;
using System.Text.RegularExpressions;
using Microsoft.Win32.SafeHandles;

namespace Pangdu.Link
{
    // This is a local desktop action. No remote path, command, password or administrator file.
    internal sealed class PhoneLoginStore
    {
        private const string Name = "authorized_keys", Marker = "pangdu-phone-";
        private const int MaxBytes = 1024 * 1024;
        private readonly string profile, account;
        private readonly SecurityIdentifier user;
        private readonly Func<string, string> paired;
        private static readonly Regex Id = new Regex(@"\A[a-f0-9]{64}\z");
        private static readonly Regex Managed = new Regex(@"\Assh-rsa ([A-Za-z0-9+/]{543}=) pangdu-phone-([a-f0-9]{64})\z");
        private static readonly object Gate = new object();

        [DllImport("advapi32.dll", SetLastError = true)]
        private static extern bool GetTokenInformation(IntPtr token, int kind, out int value, int size, out int used);

        private PhoneLoginStore(string path, string name, SecurityIdentifier sid, Func<string, string> verified)
        {
            profile = path;
            account = name;
            user = sid;
            paired = verified;
        }

        internal static PhoneLoginStore Current()
        {
            try
            {
                using (var identity = WindowsIdentity.GetCurrent())
                {
                    int type, used;
                    // TokenElevationTypeLimited is the filtered token of a split-token administrator.
                    if (identity.User != null && identity.User.IsAccountSid() && identity.IsAuthenticated &&
                        identity.Name.StartsWith(Environment.MachineName + "\\", StringComparison.OrdinalIgnoreCase) &&
                        GetTokenInformation(identity.Token, 18, out type, sizeof(int), out used) && used == 4 && type == 1 &&
                        !new WindowsPrincipal(identity).IsInRole(WindowsBuiltInRole.Administrator))
                    {
                        string home = Environment.GetFolderPath(Environment.SpecialFolder.UserProfile);
                        return new PhoneLoginStore(home, identity.Name, identity.User, id => {
                            string host = LocalInfo.Read().Fingerprint;
                            return PhoneTrust.Current().Has(id, host) ? host : null;
                        });
                    }
                }
            }
            catch (Exception) { }
            return new PhoneLoginStore(null, null, null, null);
        }

#if TERMINAL_TESTS
        internal static PhoneLoginStore Fixture(string path, Func<string, string> verified)
        {
            using (var identity = WindowsIdentity.GetCurrent())
                return new PhoneLoginStore(path, "TEST-PC\\测试用户", identity.User, verified);
        }
#endif

        private bool Trusted(SecurityIdentifier sid)
        {
            return sid.Equals(user) || sid.IsWellKnown(WellKnownSidType.LocalSystemSid) ||
                sid.IsWellKnown(WellKnownSidType.BuiltinAdministratorsSid);
        }

        private string CheckAcl(FileSystemSecurity acl)
        {
            if (!Trusted((SecurityIdentifier)acl.GetOwner(typeof(SecurityIdentifier))) ||
                !new RawSecurityDescriptor(acl.GetSecurityDescriptorBinaryForm(), 0).ControlFlags.HasFlag(
                    ControlFlags.DiscretionaryAclPresent)) throw new UnauthorizedAccessException();
            const FileSystemRights changes = FileSystemRights.Write | FileSystemRights.Delete |
                FileSystemRights.DeleteSubdirectoriesAndFiles | FileSystemRights.ChangePermissions | FileSystemRights.TakeOwnership;
            foreach (FileSystemAccessRule rule in acl.GetAccessRules(true, true, typeof(SecurityIdentifier)))
                if (rule.AccessControlType == AccessControlType.Allow && (rule.FileSystemRights & changes) != 0 &&
                    !Trusted((SecurityIdentifier)rule.IdentityReference)) throw new UnauthorizedAccessException();
            return acl.GetSecurityDescriptorSddlForm(AccessControlSections.Owner | AccessControlSections.Access);
        }

        private sealed class Snapshot
        {
            internal string Home, Folder, FileId, Text = "";
            internal bool Same(Snapshot other)
            {
                return Home == other.Home && Folder == other.Folder && FileId == other.FileId && Text == other.Text;
            }
        }

        private string Content(FileStream file, Snapshot state)
        {
            state.FileId = TransferFolder.Identity(file) + CheckAcl(file.GetAccessControl());
            if (file.Length > MaxBytes) throw new InvalidDataException();
            var data = new byte[(int)file.Length];
            int offset = 0;
            while (offset < data.Length)
            {
                int count = file.Read(data, offset, data.Length - offset);
                if (count <= 0) throw new IOException();
                offset += count;
            }
            string text = Frames.Utf8.GetString(data);
            if (text.StartsWith("\uFEFF", StringComparison.Ordinal) || text.Contains("\0") ||
                text.Replace("\r\n", "\n").Contains('\r')) throw new InvalidDataException();
            return text;
        }

        private Snapshot Read()
        {
            using (var home = new TransferFolder(profile))
            {
                var state = new Snapshot { Home = home.DirectoryId + CheckAcl(Directory.GetAccessControl(profile)) };
                string directory = home.Child(".ssh");
                if (!Directory.Exists(directory)) { home.RequireAbsent(".ssh"); return state; }
                using (var folder = new TransferFolder(directory))
                {
                    state.Folder = folder.DirectoryId + CheckAcl(Directory.GetAccessControl(directory));
                    using (var input = folder.Read(Name))
                    {
                        if (input == null) folder.RequireAbsent(Name);
                        else state.Text = Content(input, state);
                    }
                }
                return state;
            }
        }

        // File content and security are checked again on the very handle being modified.
        // A transaction keeps the old bytes, file identity and ACL intact on failure. If the
        // local volume cannot provide this guarantee, never fall back to truncating a live file.
        [DllImport("KtmW32.dll", CharSet = CharSet.Unicode, ExactSpelling = true, SetLastError = true)]
        private static extern SafeFileHandle CreateTransaction(IntPtr security, IntPtr id, uint options,
            uint isolation, uint flags, uint timeout, string description);
        [DllImport("KtmW32.dll", SetLastError = true)]
        private static extern bool CommitTransaction(SafeFileHandle transaction);
        [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
        private static extern SafeFileHandle CreateFileTransacted(string path, uint access, FileShare sharing,
            IntPtr security, uint disposition, uint flags, IntPtr template, SafeFileHandle transaction,
            IntPtr version, IntPtr extended);
        [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
        private static extern bool CreateDirectory(string path, IntPtr security);

        private bool Commit(Snapshot before, string revised, string id, string host)
        {
            byte[] bytes = Frames.Utf8.GetBytes(revised);
            if (bytes.Length > MaxBytes) throw new InvalidDataException();
            using (var home = new TransferFolder(profile))
            {
                if (!before.Same(Read())) return false;
                string dir = home.Child(".ssh");
                if (before.Folder == null && !CreateDirectory(dir, IntPtr.Zero)) return false;
                using (var folder = new TransferFolder(dir))
                {
                    var folderId = folder.DirectoryId + CheckAcl(Directory.GetAccessControl(dir));
                    if (before.Folder != null && before.Folder != folderId) return false;
                    using (var tx = CreateTransaction(IntPtr.Zero, IntPtr.Zero, 0, 0, 0, 10000, null))
                    {
                        if (tx.IsInvalid) throw new IOException();
                        const uint readWrite = 0xC0000000, openReparsePoint = 0x00200000;
                        using (var handle = CreateFileTransacted(folder.Child(Name), readWrite, FileShare.None,
                            IntPtr.Zero, before.FileId == null ? 1U : 3U, openReparsePoint, IntPtr.Zero, tx,
                            IntPtr.Zero, IntPtr.Zero))
                        {
                            if (handle.IsInvalid) throw new IOException();
                            using (var file = new FileStream(handle, FileAccess.ReadWrite))
                            {
                                var now = new Snapshot();
                                if (Content(file, now) != before.Text ||
                                    (before.FileId != null && now.FileId != before.FileId)) return false;
                                file.Position = 0;
                                file.Write(bytes, 0, bytes.Length);
                                file.SetLength(bytes.Length);
                                file.Flush();
                            }
                        }
                        if (host != null && paired(id) != host) return false;
                        if (!CommitTransaction(tx)) throw new IOException();
                        return true;
                    }
                }
            }
        }

        private static bool Unique(string text, string value, StringComparison comparison)
        {
            int index = text.IndexOf(value, comparison);
            return index >= 0 && text.IndexOf(value, index + value.Length, comparison) < 0;
        }

        private static bool UniqueEntry(string text, Match match)
        {
            return Unique(text, Marker + match.Groups[2].Value, StringComparison.OrdinalIgnoreCase) &&
                Unique(text, match.Groups[1].Value.TrimEnd('='), StringComparison.Ordinal);
        }

        private static Match Find(string text, string id)
        {
            foreach (string raw in text.Split('\n'))
            {
                var match = Managed.Match(raw.TrimEnd('\r'));
                if (match.Success && match.Groups[2].Value == id && UniqueEntry(text, match)) return match;
            }
            return null;
        }

        // A partial inventory still permits removing an independently verified key.
        // An empty inventory with a warning says nothing about other SSH access.
        internal IEnumerable<string> ManagedIds(out string warning)
        {
            var result = new List<string>();
            warning = null;
            if (profile == null)
            {
                warning = "仅能核对本机普通账户。请手动核对当前账户的 SSH 授权。";
                return result;
            }
            try
            {
                string text = Read().Text;
                bool ambiguous = false, other = false;
                foreach (string line in text.Split('\n'))
                {
                    var match = Managed.Match(line.TrimEnd('\r'));
                    if (!match.Success)
                    {
                        if (line.IndexOf(Marker, StringComparison.OrdinalIgnoreCase) >= 0) ambiguous = true;
                        else if (!String.IsNullOrWhiteSpace(line) && !line.TrimStart().StartsWith("#", StringComparison.Ordinal))
                            other = true;
                        continue;
                    }
                    if (!UniqueEntry(text, match)) { ambiguous = true; continue; }
                    try { PhoneProof.LoginFingerprint(match.Groups[1].Value); }
                    catch (Exception) { ambiguous = true; continue; }
                    result.Add(match.Groups[2].Value);
                }
                if (ambiguous) warning = "部分 SSH 条目重复、已编辑或格式异常，未列出。请手动核对。";
                else if (other) warning = "有助手无法识别的 SSH 条目，未列出。请手动核对授权。";
            }
            catch (Exception)
            {
                result.Clear();
                warning = "无法核对 SSH 授权。请检查文件权限、占用或格式后重试。";
            }
            return result;
        }

        internal string Add(string id, string blob, Func<string, bool> confirm)
        {
            if (String.IsNullOrEmpty(blob)) return "缺少手机 SSH 公钥。";
            return Change(id, blob, confirm);
        }

        internal string Remove(string id, Func<string, bool> confirm) { return Change(id, null, confirm); }

        private string Change(string id, string blob, Func<string, bool> confirm)
        {
            if (profile == null) return "仅支持本机普通账户。管理员或身份不明时请手动核对 SSH 授权。";
            if (id == null || !Id.IsMatch(id) || confirm == null) return "请选择有效的手机并在电脑确认。";
            bool adding = blob != null;
            try
            {
                string host = adding ? paired(id) : null;
                if (adding && !PhoneProof.ValidHost(host)) return "请先核对本机 SSH 指纹并配对此手机。";
                var before = Read();
                string text = before.Text;
                var entry = Find(text, id);
                if (!adding && entry == null) return "未找到唯一的受管公钥。请手动核对重复或已编辑的条目。";
                if (!adding) blob = entry.Groups[1].Value;
                string fingerprint;
                try { fingerprint = PhoneProof.LoginFingerprint(blob); }
                catch (Exception) { return "SSH 公钥无效，请重新核对。"; }
                string revised;
                if (adding)
                {
                    if (text.IndexOf(Marker + id, StringComparison.OrdinalIgnoreCase) >= 0 || text.Contains(blob.TrimEnd('=')))
                        return "此手机或公钥已有记录。已保留原授权，请核对。";
                    string newline = text.Contains("\n") && !text.Contains("\r\n") ? "\n" : "\r\n";
                    revised = text + (text.Length > 0 && !text.EndsWith("\n", StringComparison.Ordinal) ? newline : "") +
                        "ssh-rsa " + blob + " " + Marker + id + newline;
                }
                else
                {
                    int start = text.IndexOf(entry.Value, StringComparison.Ordinal);
                    int end = text.IndexOf('\n', start);
                    revised = text.Remove(start, (end < 0 ? text.Length : end + 1) - start);
                }
                if (!confirm((adding ? "允许此手机用公钥以该账户登录 SSH 并执行命令？" : "移除此手机的这一条 SSH 公钥授权？") +
                    "\n\nWindows 账户  " + account + "\n文件  " + Path.Combine(profile, ".ssh", Name) +
                    "\n手机  " + id + "\n公钥指纹  " + fingerprint +
                    "\n\n请与本人手机核对。不会断开已建立的会话，也不改变其他登录方式或应用配对。"))
                    return "已取消，授权文件未改动。";
                lock (Gate)
                {
                    if ((adding && paired(id) != host) || !Commit(before, revised, id, host))
                        return "配对、目录或文件已变化。请刷新后重新核对。";
                }
                return adding ? "已添加公钥，请在手机验证 SSH 登录。" : "已移除该公钥，已有会话未断开。";
            }
            catch (UnauthorizedAccessException) { return "目录或文件权限不符合要求，请由本人核对。"; }
            catch (Exception) { return "无法安全更新。请检查本机 NTFS、路径、锁定或文件格式，必要时手动管理。"; }
        }
    }
}
