using System;
using System.ComponentModel;
using System.IO;
using System.Linq;
using System.Security.AccessControl;
using System.Security.Principal;
using System.ServiceProcess;
using System.Windows.Forms;

namespace Pangdu.Link
{
    internal static class PhoneSetupChecks
    {
        private static int checks;
        private static void Check(bool result, string reason)
        {
            if (!result) throw new InvalidOperationException("Phone setup: " + reason);
            ++checks;
        }

        internal static PhoneSetup Fixture(string folder)
        {
            string root = Path.Combine(Path.GetFullPath(folder), "setup-" + Guid.NewGuid().ToString("N"));
            // Shared build volumes often grant Modify to Authenticated Users. Model a private
            // Windows profile without changing the build directory or the real user profile.
            var privateAcl = new DirectorySecurity();
            privateAcl.SetAccessRuleProtection(true, false);
            using (var current = WindowsIdentity.GetCurrent())
                privateAcl.AddAccessRule(new FileSystemAccessRule(current.User, FileSystemRights.FullControl,
                    InheritanceFlags.ContainerInherit | InheritanceFlags.ObjectInherit,
                    PropagationFlags.None, AccessControlType.Allow));
            Directory.CreateDirectory(root, privateAcl);
            string package = Directory.CreateDirectory(Path.Combine(root, "解压 目录")).FullName;
            string profile = Directory.CreateDirectory(Path.Combine(root, "用户 目录")).FullName;
            string executable = Path.Combine(package, "pangdu-link.exe");
            File.Copy(Application.ExecutablePath, executable);
            return new PhoneSetup(executable, profile);
        }

        internal static void Test(string folder)
        {
            Check(LocalInfo.ServiceError(new Win32Exception(1060)) == "未检测到 OpenSSH 服务" &&
                LocalInfo.ServiceError(new Win32Exception(5)) == "无法读取 OpenSSH 状态" &&
                LocalInfo.ServiceError(null) == "无法读取 OpenSSH 状态", "service error classification");
            foreach (var status in new[] { ServiceControllerStatus.StartPending, ServiceControllerStatus.StopPending,
                ServiceControllerStatus.ContinuePending, ServiceControllerStatus.PausePending })
            {
                var pending = new LocalInfo { Service = LocalInfo.ServiceStatus(status) };
                Check(pending.SshChanging && !pending.SshRunning, "No pending state is ready or stopped");
            }
            Check(LocalInfo.ServiceStatus(ServiceControllerStatus.Paused) == "OpenSSH 已暂停" &&
                LocalInfo.ServiceStatus(ServiceControllerStatus.Stopped) == "OpenSSH 未运行" &&
                LocalInfo.ServiceStatus(ServiceControllerStatus.Running) == "OpenSSH 正在运行" &&
                LocalInfo.ServiceStatus((ServiceControllerStatus)1234) == "无法读取 OpenSSH 状态",
                "Distinct paused, stopped, running and unknown service states");
            var setup = Fixture(folder);
            string target = setup.Destination;
            string profile = Path.GetDirectoryName(target);
            string package = Path.Combine(Path.GetDirectoryName(profile), "解压 目录");
            string source = Path.Combine(package, "pangdu-link.exe");
            string keys = Path.Combine(Directory.CreateDirectory(Path.Combine(profile, ".ssh")).FullName, "authorized_keys");
            File.WriteAllText(keys, "fixture only");
            Check(setup.Check() == HelperState.Missing && !File.Exists(target), "read-only inspection");
            Check(setup.Check(message => {
                Check(message.Contains(source) && message.Contains(target) && message.Contains("不覆盖"), "copy notice");
                return false;
            }) == HelperState.Missing && !File.Exists(target), "cancelled preparation");
            int prompts = 0;
            Func<string, bool> approve = message => { prompts++; return true; };
            Check(setup.Check(approve) == HelperState.Match && prompts == 1 &&
                File.ReadAllBytes(target).SequenceEqual(File.ReadAllBytes(source)), "copied bytes");
            Check(setup.Check(approve) == HelperState.Match && prompts == 1, "already installed");
            Check(new PhoneSetup(target, profile).Check(approve) == HelperState.Match && prompts == 1, "running in profile");
            string moved = package + " 移动";
            Directory.Move(package, moved);
            Check(setup.Check(approve) == HelperState.Unsafe && prompts == 1, "stale source");
            source = Path.Combine(moved, "pangdu-link.exe");
            setup = new PhoneSetup(source, profile);
            Check(setup.Check(approve) == HelperState.Match && prompts == 1, "relocated same build");
            using (var locked = File.Open(target, FileMode.Open, FileAccess.Read, FileShare.None))
                Check(setup.Check(approve) == HelperState.Unavailable && prompts == 1, "locked target");
            Check(setup.Check() == HelperState.Match, "retry after releasing lock");
            var different = File.ReadAllBytes(target);
            different[different.Length - 1] ^= 1;
            File.WriteAllBytes(target, different);
            Check(setup.Check(approve) == HelperState.Conflict && prompts == 1 &&
                File.ReadAllBytes(target).SequenceEqual(different), "same size, same metadata, different bytes");
            File.Delete(target);
            Check(setup.Check(message => { File.WriteAllText(target, "changed while confirming"); return true; }) ==
                HelperState.Conflict && File.ReadAllText(target) == "changed while confirming", "stale confirmation");
            File.Delete(target);
            Directory.CreateDirectory(target);
            Check(setup.Check(approve) == HelperState.Unsafe && Directory.Exists(target) && prompts == 1, "directory collision");
            Directory.Delete(target, false);
            Check(setup.Check(approve) == HelperState.Match && prompts == 2, "retry after resolving conflict");
            Check(Directory.GetFiles(profile).Single() == target && File.ReadAllText(keys) == "fixture only",
                "no staging remnants or key changes");
            Check(new PhoneSetup(source, "").Check(approve) == HelperState.Unsafe &&
                new PhoneSetup(source, "relative").Check(approve) == HelperState.Unsafe &&
                new PhoneSetup(source, @"\\example.invalid\share").Check(approve) == HelperState.Unsafe &&
                new PhoneSetup(null, profile).Check(approve) == HelperState.Unsupported && prompts == 2,
                "reject non-local destination or unsupported host");
            File.Delete(target);
            File.WriteAllText(target, "fixture only");
            var acl = File.GetAccessControl(target);
            acl.AddAccessRule(new FileSystemAccessRule(new SecurityIdentifier(WellKnownSidType.WorldSid, null),
                FileSystemRights.Write, AccessControlType.Allow));
            File.SetAccessControl(target, acl);
            try { Check(setup.Check(approve) == HelperState.Unsafe && prompts == 2, "shared write ACL"); }
            finally { File.Delete(target); }
            Console.WriteLine("Windows phone setup PASS: {0} isolated checks", checks);
        }
    }
}
