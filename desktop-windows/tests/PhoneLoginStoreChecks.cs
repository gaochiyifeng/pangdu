using System;
using System.IO;
using System.Linq;
using System.Security.AccessControl;
using System.Security.Principal;

namespace Pangdu.Link
{
    // Only PhoneSetupChecks' disposable profile is used. Never inspect Current() or a real SSH key.
    internal static class PhoneLoginStoreChecks
    {
        private static int count;
        private static void Check(bool ok, string reason)
        {
            if (!ok) throw new InvalidOperationException("Phone login: " + reason);
            ++count;
        }

        private static string PublicBlob(byte variant)
        {
            byte[] header = { 0,0,0,7,115,115,104,45,114,115,97, 0,0,0,3,1,0,1, 0,0,1,129,0 };
            var bytes = new byte[407];
            header.CopyTo(bytes, 0);
            bytes[23] = 193;
            bytes[28] = variant;
            bytes[406] = 1;
            return Convert.ToBase64String(bytes);
        }

        internal static void Test(string folder)
        {
            string profile = Path.GetDirectoryName(PhoneSetupChecks.Fixture(folder).Destination);
            string ssh = Path.Combine(profile, ".ssh"), path = Path.Combine(ssh, "authorized_keys");
            string id = new string('a', 64), second = new string('b', 64);
            string a = PublicBlob(1), b = PublicBlob(2);
            string host = "SHA256:" + new string('a', 43);
            bool paired = true;
            var store = PhoneLoginStore.Fixture(profile, key => paired && (key == id || key == second) ? host : null);
            int prompts = 0;
            Func<string, bool> allow = text => { ++prompts; return true; };
            string warning;
            Check(!store.ManagedIds(out warning).Any() && warning == null && !Directory.Exists(ssh),
                "missing directory is a verified empty list and inspection is read-only");
            Check(!PhoneLoginStore.Fixture(null, null).ManagedIds(out warning).Any() && !String.IsNullOrEmpty(warning),
                "unsupported account shows warning even without rows");
            Check(new PairingWindow.PhoneRow { Id = id, Paired = true, LoginUnknown = true }.ToString().Contains("SSH 待核"),
                "unverified key status is visible on a paired row");
            store.Add(id.ToUpperInvariant(), a, allow);
            store.Add(id, a + "\n", allow);
            store.Add(new string('d', 64), a, allow);
            store.Remove(id, allow);
            Check(prompts == 0 && !Directory.Exists(ssh), "reject invalid, unpaired and absent entries");
            bool informed = false;
            store.Add(id, a, text => {
                informed = text.Contains("TEST-PC") && text.Contains(path) && text.Contains(id) &&
                    text.Contains(PhoneProof.LoginFingerprint(a)) && text.Contains("会话") && !text.Contains(a);
                return false;
            });
            Check(informed && !Directory.Exists(ssh), "explicit local consent before directory creation");
            store.Add(id, a, text => { paired = false; return true; });
            Check(!Directory.Exists(ssh), "pairing withdrawn during approval");
            paired = true;
            string added = store.Add(id, a, allow);
            string managed = "ssh-rsa " + a + " pangdu-phone-" + id;
            Check(File.Exists(path) && File.ReadAllText(path) == managed + "\r\n" &&
                store.ManagedIds(out warning).SequenceEqual(new[] { id }) && warning == null,
                "create private authorized_keys: " + added);
            store.Add(id, a, allow);
            store.Add(id, b, allow);
            store.Add(second, a, allow);
            Check(prompts == 1 && File.ReadAllText(path) == managed + "\r\n", "duplicates cannot be appended");
            string original = "# 本人已有记录\n\nssh-ed25519 Zml4dHVyZQ== separate\n";
            File.WriteAllText(path, original);
            var sections = AccessControlSections.Access | AccessControlSections.Owner;
            string security = File.GetAccessControl(path).GetSecurityDescriptorSddlForm(sections);
            store.Add(id, a, allow);
            store.Add(second, b, allow);
            Check(File.ReadAllText(path) == original + managed + "\nssh-rsa " + b + " pangdu-phone-" + second + "\n",
                "preserve existing text and LF");
            paired = false;
            store.Remove(id, text => false);
            Check(store.ManagedIds(out warning).Count() == 2 && !String.IsNullOrEmpty(warning),
                "cancelled removal after unpairing, separate manual keys disclosed");
            store.Remove(id, allow);
            Check(store.ManagedIds(out warning).SequenceEqual(new[] { second }), "remove only selected phone after unpairing");
            store.Remove(second, allow);
            Check(File.ReadAllText(path) == original &&
                security == File.GetAccessControl(path).GetSecurityDescriptorSddlForm(sections), "unchanged manual rows and ACL");
            File.WriteAllText(path, "");
            Check(!store.ManagedIds(out warning).Any() && warning == null, "verified empty file");
            string edited = "ssh-rsa " + b + " pangdu-phone-" + second + " edited\n";
            File.WriteAllText(path, edited + managed + "\n");
            Check(store.ManagedIds(out warning).SequenceEqual(new[] { id }) && !String.IsNullOrEmpty(warning)
                && !warning.Contains(b), "verified key retained alongside edited entry, with no key material in warning");
            store.Remove(id, allow);
            Check(File.ReadAllText(path) == edited && !store.ManagedIds(out warning).Any() && !String.IsNullOrEmpty(warning),
                "after unpairing and removing last verified key, edited entry and warning remain");
            paired = true;
            foreach (string ambiguous in new[] {
                managed + "\r\n" + managed, managed + "\nrestrict ssh-rsa " + a + " custom\n",
                "restrict " + managed, managed + " edited", "# " + managed, "ssh-rsa " + a + " comment-replaced",
                managed + "\n# PANGDU-PHONE-" + id.ToUpperInvariant(),
                "ssh-rsa " + new string('A', 543) + "= pangdu-phone-" + id })
            {
                File.WriteAllText(path, ambiguous);
                int before = prompts;
                store.Add(id, a, allow);
                store.Remove(id, allow);
                Check(!store.ManagedIds(out warning).Any() && !String.IsNullOrEmpty(warning) &&
                    prompts == before && File.ReadAllText(path) == ambiguous,
                    "manual, annotated or ambiguous keys left untouched");
            }
            byte[] invalid = { 0xff, 0xfe, 0x41 };
            File.WriteAllBytes(path, invalid);
            int beforeInvalid = prompts;
            store.Add(id, a, allow);
            store.Remove(id, allow);
            Check(!store.ManagedIds(out warning).Any() && !String.IsNullOrEmpty(warning) &&
                beforeInvalid == prompts && File.ReadAllBytes(path).SequenceEqual(invalid), "unreadable encoding disclosed, never edited");
            File.WriteAllText(path, managed);
            store.Remove(id, text => { File.WriteAllText(path, original); return true; });
            Check(File.ReadAllText(path) == original, "changed during removal");
            store.Add(id, a, text => { File.AppendAllText(path, "# changed\n"); return true; });
            Check(File.ReadAllText(path) == original + "# changed\n", "changed during add");
            int approved = prompts;
            using (File.Open(path, FileMode.Open, FileAccess.Read, FileShare.None))
            {
                Check(!store.ManagedIds(out warning).Any() && !String.IsNullOrEmpty(warning), "locked file is unverified");
                store.Add(id, a, allow);
            }
            Check(prompts == approved && File.ReadAllText(path) == original + "# changed\n", "locked file preserved");
            var acl = File.GetAccessControl(path);
            acl.AddAccessRule(new FileSystemAccessRule(new SecurityIdentifier(WellKnownSidType.WorldSid, null),
                FileSystemRights.Write, AccessControlType.Allow));
            File.SetAccessControl(path, acl);
            store.Add(id, a, allow);
            Check(prompts == approved && !store.ManagedIds(out warning).Any() && !String.IsNullOrEmpty(warning)
                && File.ReadAllText(path) == original + "# changed\n",
                "broad write access refused");
            Console.WriteLine("SSH login file PASS: {0} checks (isolated profile, synthetic public keys only)", count);
        }
    }
}
