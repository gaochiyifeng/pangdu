using System;
using System.IO;
using System.Linq;
using System.Security.AccessControl;
using System.Security.Cryptography;
using System.Security.Principal;
using System.Windows.Forms;

namespace Pangdu.Link
{
    internal enum HelperState { Missing, Match, Conflict, Unsafe, Unavailable, Unsupported }

    // Android runs .\pangdu-link.exe in the SSH session's initial directory.
    // Neither the phone nor the UI can supply a path or file to install.
    internal sealed class PhoneSetup
    {
        private const string FileName = "pangdu-link.exe";
        private readonly string source, profile;
        internal string Destination { get { return String.IsNullOrEmpty(profile) ? "" : Path.Combine(profile, FileName); } }

        internal static PhoneSetup Current()
        {
            string profile = Environment.GetFolderPath(Environment.SpecialFolder.UserProfile);
#if PANGDU_LIVE_UNIFIED
            // The older WebView shell has side-by-side dependencies. Never install it as a standalone helper.
            return new PhoneSetup(null, profile);
#else
            return new PhoneSetup(Application.ExecutablePath, profile);
#endif
        }

        internal PhoneSetup(string executable, string userProfile)
        {
            source = executable;
            profile = userProfile;
        }

        private static bool LocalDirectory(string path)
        {
            if (String.IsNullOrWhiteSpace(path) || !Path.IsPathRooted(path) ||
                path.StartsWith(@"\\", StringComparison.Ordinal) || Path.GetPathRoot(path).Length != 3 ||
                new DriveInfo(Path.GetPathRoot(path)).DriveType != DriveType.Fixed) return false;
            for (var parent = new DirectoryInfo(path); parent != null; parent = parent.Parent)
                if (!parent.Exists || (parent.Attributes & FileAttributes.ReparsePoint) != 0) return false;
            return true;
        }

        // A shared writable entry point must not be offered to a phone as this user's helper.
        private static bool BroadWrite(FileSystemSecurity acl)
        {
            const FileSystemRights write = FileSystemRights.Write | FileSystemRights.Delete |
                FileSystemRights.DeleteSubdirectoriesAndFiles | FileSystemRights.ChangePermissions |
                FileSystemRights.TakeOwnership;
            foreach (FileSystemAccessRule rule in acl.GetAccessRules(true, true, typeof(SecurityIdentifier)))
            {
                if (rule.AccessControlType != AccessControlType.Allow || (rule.FileSystemRights & write) == 0 ||
                    (rule.PropagationFlags & PropagationFlags.InheritOnly) != 0) continue;
                var sid = (SecurityIdentifier)rule.IdentityReference;
                if (sid.IsWellKnown(WellKnownSidType.WorldSid) || sid.IsWellKnown(WellKnownSidType.BuiltinUsersSid) ||
                    sid.IsWellKnown(WellKnownSidType.AuthenticatedUserSid) || sid.IsWellKnown(WellKnownSidType.BuiltinGuestsSid))
                    return true;
            }
            return false;
        }

        private static bool RegularFile(string path)
        {
            return (File.GetAttributes(path) & (FileAttributes.Directory | FileAttributes.ReparsePoint)) == 0;
        }

        private static byte[] Digest(Stream file)
        {
            file.Position = 0;
            using (var sha = SHA256.Create()) return sha.ComputeHash(file);
        }

        private HelperState Inspect(FileStream original)
        {
            if (original.Length == 0) return HelperState.Unavailable;
            string path = Destination;
            try
            {
                if (!RegularFile(path) || BroadWrite(File.GetAccessControl(path))) return HelperState.Unsafe;
                using (var existing = File.OpenRead(path))
                    return existing.Length == original.Length && Digest(original).SequenceEqual(Digest(existing))
                        ? HelperState.Match : HelperState.Conflict;
            }
            catch (FileNotFoundException) { return HelperState.Missing; }
        }

        // No confirmation delegate means inspection only. Hold the source open without write/delete
        // sharing until the copy has been checked. The final rename never replaces an existing entry.
        internal HelperState Check(Func<string, bool> confirm = null)
        {
            if (source == null) return HelperState.Unsupported;
            try
            {
                if (!LocalDirectory(profile) || !LocalDirectory(Path.GetDirectoryName(source)) ||
                    !RegularFile(source) || BroadWrite(Directory.GetAccessControl(profile))) return HelperState.Unsafe;
                using (var original = File.OpenRead(source))
                {
                    var current = Inspect(original);
                    if (current != HelperState.Missing || confirm == null ||
                        !confirm("将当前助手 " + Application.ProductVersion + " 复制到此账户的默认登录目录？\n\n" +
                            "来源\n" + source + "\n\n目标\n" + Destination + "\n\n" +
                            "手机通过 SSH 登录后会从这里调用助手。仅复制此文件，不覆盖已有文件，不更改服务、密钥或防火墙。"))
                        return current;
                    if (!LocalDirectory(profile) || BroadWrite(Directory.GetAccessControl(profile))) return HelperState.Unsafe;
                    current = Inspect(original);
                    if (current != HelperState.Missing) return current;
                    Install(original);
                    return Inspect(original);
                }
            }
            catch (IOException) { return HelperState.Unavailable; }
            catch (UnauthorizedAccessException) { return HelperState.Unavailable; }
            catch (System.Security.SecurityException) { return HelperState.Unavailable; }
            catch (ArgumentException) { return HelperState.Unsafe; }
            catch (NotSupportedException) { return HelperState.Unsafe; }
        }

        private void Install(FileStream original)
        {
            string stage = Path.Combine(profile, ".pangdu-link-" + Guid.NewGuid().ToString("N") + ".tmp");
            bool created = false;
            try
            {
                using (var output = new FileStream(stage, FileMode.CreateNew, FileAccess.ReadWrite, FileShare.None))
                {
                    created = true;
                    original.Position = 0;
                    original.CopyTo(output);
                    output.Flush(true);
                    if (!Digest(original).SequenceEqual(Digest(output)) || BroadWrite(output.GetAccessControl()))
                        throw new IOException();
                }
                File.Move(stage, Destination);
                created = false;
            }
            finally
            {
                if (created) File.Delete(stage);
            }
        }
    }
}
