using System;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Runtime.InteropServices;
using System.Text;

namespace Pangdu.Link
{
    internal static class FileTransferChecks
    {
        private static int count;
        private static void Check(bool success)
        {
            if (!success) throw new Exception("File transfer check " + (count + 1));
            count++;
        }
        private static void Check(bool success, string name)
        {
            if (!success) throw new Exception("File transfer check failed: " + name);
            count++;
        }
        private static void Reject(Action action)
        {
            try { action(); }
            catch (IOException) { count++; return; }
            catch (InvalidDataException) { count++; return; }
            catch (OperationCanceledException) { count++; return; }
            throw new Exception("Unexpected file acceptance");
        }
        private sealed class Duplex : MemoryStream
        {
            internal readonly MemoryStream Sent = new MemoryStream();
            internal Action<int> OnRead, OnWrite;
            private int reads, writes;
            internal Duplex(byte[] input) : base(input) {}
            public override int Read(byte[] data, int offset, int length)
            {
                int result = base.Read(data, offset, length);
                if (OnRead != null) OnRead(++reads);
                return result;
            }
            public override void Write(byte[] data, int offset, int length)
            {
                Sent.Write(data, offset, length);
                if (OnWrite != null) OnWrite(++writes);
            }
        }
        [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
        private static extern bool CreateHardLink(string link, string original, IntPtr attributes);

        private const int Split = 5 * 1024 * 1024 + 17;
        private static byte[] LargeFixture()
        {
            var large = new byte[17 * 1024 * 1024 + 123];
            for (int i = 0; i < large.Length; i++) large[i] = (byte)((i * 31 + (i >> 8)) & 255);
            return large;
        }
        internal static void InterruptChild()
        {
            var dir = new DirectoryInfo(Environment.CurrentDirectory);
            Guid token;
            if (dir.Name != "resume" || dir.Parent == null || !dir.Parent.Name.StartsWith("transfer-", StringComparison.Ordinal) ||
                !Guid.TryParseExact(dir.Parent.Name.Substring(9), "N", out token) || dir.GetFileSystemInfos().Length != 0)
                throw new IOException("Expected a fresh generated test directory");
            var large = LargeFixture();
            var offer = new TransferV2Offer("large.bin", large.Length, PhoneProof.Hash(large));
            var channel = new Duplex(Frames.Utf8.GetBytes("DATA\n").Concat(large.Take(Split)).ToArray());
            try { TransferV2.Receive(channel, offer, dir.FullName, new string('d', 64), delegate {}, () => true); }
            catch (EndOfStreamException) { return; }
            throw new Exception("Expected an interrupted stream");
        }

        private static void CheckpointChecks(string root, byte[] bytes)
        {
            string phone = new string('1', 64);
            var offer = new TransferV2Offer("资料.txt", bytes.Length, PhoneProof.Hash(bytes));
            var prefix = bytes.Take(19007).ToArray();
            Func<string, byte[], Duplex> input = (line, payload) =>
                new Duplex(Frames.Utf8.GetBytes(line + "\n").Concat(payload).ToArray());
            Func<string, string> start = label => {
                var folder = Directory.CreateDirectory(Path.Combine(root, label)).FullName;
                Reject(() => TransferV2.Receive(input("DATA", prefix), offer, folder, phone, delegate {}, () => true));
                return folder;
            };
            Action<string> blocked = folder => {
                var stream = input("RESET", bytes);
                Reject(() => TransferV2.Receive(stream, offer, folder, phone, delegate {}, () => true));
                Check(stream.Sent.Length == 0 && !File.Exists(Path.Combine(folder, offer.Name)),
                    "Unknown checkpoint refused before OFFSET");
            };
            Func<string, string> part = folder => Directory.GetFiles(folder, "*.part").Single();
            Func<string, string> record = folder => Directory.GetFiles(folder, "*.resume").Single();
            Func<string, bool> intact = file => File.ReadAllBytes(file).SequenceEqual(prefix);
            string old = Directory.CreateDirectory(Path.Combine(root, "legacy")).FullName;
            string oldFile = Path.Combine(old, ".pangdu-transfer-" + Guid.NewGuid().ToString("N") + ".part");
            File.WriteAllBytes(oldFile, prefix);
            var oldRetry = input("DATA", bytes);
            TransferV2.Receive(oldRetry, offer, old, phone, delegate {}, () => true);
            Check(Frames.Utf8.GetString(oldRetry.Sent.ToArray()).StartsWith("OFFSET 0 ") && intact(oldFile) &&
                Directory.GetFiles(old).Length == 2 && File.ReadAllBytes(Path.Combine(old, offer.Name)).SequenceEqual(bytes),
                "Never claim or remove a pre-upgrade .part with no authenticated record");

            string oversize = start("oversize");
            using (var stream = File.Open(part(oversize), FileMode.Open, FileAccess.Write)) stream.SetLength(bytes.Length + 1);
            blocked(oversize);
            Check(new FileInfo(part(oversize)).Length == bytes.Length + 1, "A longer partial is never truncated");
            string bad = start("bad-record");
            string marker = record(bad);
            Check(!Encoding.ASCII.GetString(File.ReadAllBytes(marker)).Contains(phone),
                "Marker does not carry phone ID in clear text");
            using (var stream = File.Open(marker, FileMode.Open, FileAccess.ReadWrite))
            {
                int first = stream.ReadByte(); stream.Position = 0;
                stream.WriteByte((byte)(first ^ 1));
            }
            byte[] damaged = File.ReadAllBytes(marker);
            blocked(bad);
            Check(intact(part(bad)) && damaged.SequenceEqual(File.ReadAllBytes(marker)), "Preserve invalid marker and part");

            string copied = start("copied-index");
            string index = record(copied);
            File.Move(index, index + ".old");
            File.Copy(index + ".old", index);
            blocked(copied);
            Check(intact(part(copied)) && File.Exists(index), "Same protected bytes on a different record are not trusted");

            string changed = start("replaced-part");
            string replaced = part(changed);
            File.Move(replaced, replaced + ".old");
            File.WriteAllBytes(replaced, prefix);
            blocked(changed);
            Check(intact(replaced) && intact(replaced + ".old"), "A different file with matching bytes is never reset");

            string linked = start("hard-link");
            string link = Path.Combine(linked, "other.txt");
            Check(CreateHardLink(link, part(linked), IntPtr.Zero), "Create a test hard link");
            blocked(linked);
            Check(intact(link) && intact(part(linked)), "Refuse multiply linked partial");
            File.Delete(link);
            Check(CreateHardLink(link, record(linked), IntPtr.Zero), "Create a test marker hard link");
            blocked(linked);
            Check(intact(part(linked)) && File.Exists(link), "Refuse multiply linked marker");

            string inUse = start("exclusive");
            using (var held = File.OpenRead(record(inUse))) blocked(inUse);
            using (var held = File.OpenRead(part(inUse))) blocked(inUse);
            Check(intact(part(inUse)), "Other process cannot displace an active checkpoint");

            string missing = start("missing");
            string orphan = Path.Combine(missing, ".pangdu-transfer-" + Guid.NewGuid().ToString("N") + ".part");
            File.Move(part(missing), orphan);
            var fresh = input("DATA", bytes);
            TransferV2.Receive(fresh, offer, missing, phone, delegate {}, () => true);
            Check(Frames.Utf8.GetString(fresh.Sent.ToArray()).StartsWith("OFFSET 0 ") && intact(orphan) &&
                !Directory.GetFiles(missing, "*.resume").Any(), "Stale authenticated index retired, no search for orphan parts");

            string cancel = start("cancel");
            bool active = true;
            var reset = input("RESET", bytes);
            reset.OnWrite = n => active = false;
            Reject(() => TransferV2.Receive(reset, offer, cancel, phone, delegate {}, () => active));
            Check(intact(part(cancel)), "Cancelled RESET must not truncate saved bytes");
            var retry = input("DATA", bytes.Skip(prefix.Length).ToArray());
            TransferV2.Receive(retry, offer, cancel, phone, delegate {}, () => true);
            Check(Frames.Utf8.GetString(retry.Sent.ToArray()).StartsWith("OFFSET " + prefix.Length + " "),
                "Authorized retry retains unmodified checkpoint");

            string late = start("late-cancel");
            bool approved = true;
            var completing = input("DATA", bytes.Skip(prefix.Length).ToArray());
            Reject(() => TransferV2.Receive(completing, offer, late, phone,
                n => { if (n == 99) approved = false; }, () => approved));
            Check(!File.Exists(Path.Combine(late, offer.Name)) && new FileInfo(part(late)).Length == bytes.Length &&
                !Frames.Utf8.GetString(completing.Sent.ToArray()).Contains("SAVED"), "No commit after late cancellation");
            var verified = input("DATA", new byte[0]);
            TransferV2.Receive(verified, offer, late, phone, delegate {}, () => true);
            Check(Frames.Utf8.GetString(verified.Sent.ToArray()).StartsWith("OFFSET " + bytes.Length + " " + offer.Sha256 + "\n") &&
                File.ReadAllBytes(Path.Combine(late, offer.Name)).SequenceEqual(bytes),
                "Finish a full checkpoint only after new approval and digest check");

            string race = start("race");
            string target = Path.Combine(race, offer.Name);
            var competing = input("RESET", bytes);
            competing.OnWrite = n => { if (n == 1) File.WriteAllBytes(target, prefix); };
            Reject(() => TransferV2.Receive(competing, offer, race, phone, delegate {}, () => true));
            Check(intact(target) && !Frames.Utf8.GetString(competing.Sent.ToArray()).Contains("SAVED"),
                "No overwrite when another process creates the target after approval");

            string corrupt = start("corrupt");
            byte[] altered = (byte[])bytes.Clone(); altered[0] ^= 1;
            File.WriteAllBytes(Path.Combine(corrupt, "unrelated.part"), prefix);
            Reject(() => TransferV2.Receive(input("RESET", altered), offer, corrupt, phone, delegate {}, () => true));
            Check(Directory.GetFiles(corrupt).Length == 1 && intact(Path.Combine(corrupt, "unrelated.part")),
                "Digest failure discards only authenticated files");
        }

        internal static void Test(string folder)
        {
            string root = Path.Combine(folder, "transfer-" + Guid.NewGuid().ToString("N"));
            Directory.CreateDirectory(root);
            var data = new byte[70044];
            new Random(421).NextBytes(data);
            string hash = PhoneProof.Hash(data);
            string name = "回显.bin";
            string path = Path.Combine(root, name);
            var offer = new TransferOffer(name, data.Length);
            int percent = -1;
            Func<bool> active = () => true;
            Action<int> progress = n => percent = n;
            foreach (var invalid in new[] { "a:b", "..", "a\\b", "a/b", "CON.txt", "nul.", "\u202eax", "a\nb" })
                Reject(() => new TransferOffer(invalid, 15));
            Reject(() => new TransferOffer(name, -1));
            Reject(() => new TransferOffer(name, TransferOffer.Limit + 1));
            Reject(() => TransferOffer.Parse("{\"name\":\"safe\",\"size\":1,\"dir\":\"hidden\"}"));
            var bad = new Duplex(data.Concat(Frames.Utf8.GetBytes("bad\n")).ToArray());
            Reject(() => offer.Receive(bad, root, progress, active));
            Check(!File.Exists(path));
            Reject(() => offer.Receive(new Duplex(data), root, progress, () => false));
            Check(!File.Exists(path));
            var ok = new Duplex(data.Concat(Frames.Utf8.GetBytes(hash + "\n")).ToArray());
            offer.Receive(ok, root, progress, active);
            Check(percent == 100 && File.ReadAllBytes(path).SequenceEqual(data));
            Check(Frames.Utf8.GetString(ok.Sent.ToArray()) == "ACCEPT\nSAVED " + hash + "\n");
            Reject(() => offer.Receive(ok, root, progress, active));
            Check(File.ReadAllBytes(path).SequenceEqual(data));
            var no = new Duplex(Frames.Utf8.GetBytes("NO\n"));
            Reject(() => offer.Send(no, path, progress, active));
            Check(no.Sent.Length < 128);
            var accept = new Duplex(Frames.Utf8.GetBytes("ACCEPT\nSAVED " + hash + "\n"));
            offer.Send(accept, path, progress, active);
            accept.Sent.Position = 0;
            Check(TransferOffer.Parse(PhoneProof.Read(accept.Sent, 1024)).Size == data.Length);
            var result = new byte[data.Length];
            Check(accept.Sent.Read(result, 0, data.Length) == data.Length && result.SequenceEqual(data));
            Check(PhoneProof.Read(accept.Sent, 64) == hash);
            string trustDirectory = Path.Combine(folder, "transfer-trust-" + Guid.NewGuid().ToString("N"));
            var trust = new PhoneTrust(trustDirectory);
            string phone = new string('a', 64);
            const string host = "SHA256:GIU4ybieeLjdOEuH/yYndvEe5hnX23ys7LuuE//Wdr0";
            trust.Approve(phone, host);
            string revokedDestination = Path.Combine(root, "revoked");
            Directory.CreateDirectory(revokedDestination);
            var interruptedReceive = new Duplex(data.Concat(Frames.Utf8.GetBytes(hash + "\n")).ToArray());
            interruptedReceive.OnRead = n => { if (n == 1) trust.Revoke(phone); };
            Reject(() => offer.Receive(interruptedReceive, revokedDestination, progress, () => trust.Has(phone, host)));
            Check(!File.Exists(Path.Combine(revokedDestination, name)));
            trust.Approve(phone, host);
            var interruptedSend = new Duplex(Frames.Utf8.GetBytes("ACCEPT\nSAVED " + hash + "\n"));
            interruptedSend.OnWrite = n => { if (n == 2) trust.Revoke(phone); };
            Reject(() => offer.Send(interruptedSend, path, progress, () => trust.Has(phone, host)));
            Check(interruptedSend.Sent.Length < data.Length + 256);

            // Exercise bounded streaming and resume with a file larger than the legacy 16 MiB cap.
            byte[] large = LargeFixture();
            string largePath = Path.Combine(root, "large.bin");
            File.WriteAllBytes(largePath, large);
            string largeHash = PhoneProof.Hash(large);
            var parsed = TransferV2Offer.Parse(Frames.Json(new { v = 2, name = "large.bin", size = (long)large.Length, sha256 = largeHash }));
            Check(parsed.Size > TransferOffer.Limit && parsed.Size == large.Length && parsed.Sha256 == largeHash,
                "v2 long size accepts files beyond legacy limit");
            Reject(() => TransferV2Offer.Parse(Frames.Json(new { v = 2, name = "large.bin", size = TransferV2Offer.Limit + 1, sha256 = largeHash })));
            Reject(() => TransferV2Offer.Parse(Frames.Json(new { v = 2, name = "large.bin", size = 1L, sha256 = largeHash.ToUpperInvariant() })));
            Reject(() => TransferV2Offer.Parse(Frames.Json(new { v = 2, name = "large.bin", size = 1L, sha256 = largeHash, extra = true })));
            Check(TransferV2Offer.Parse(Frames.Json(new { v = 2, name = "large.bin", size = 5L * 1024 * 1024 * 1024, sha256 = largeHash })).Size ==
                5L * 1024 * 1024 * 1024, "v2 parses JSON 64-bit byte lengths");
            Reject(() => TransferV2Offer.Parse("{\"v\":2,\"name\":\"large.bin\",\"size\":1.5,\"sha256\":\"" + largeHash + "\"}"));
            string resumeDir = Path.Combine(root, "resume"); Directory.CreateDirectory(resumeDir);
            string resumePhone = new string('d', 64);
            int split = Split;
            var child = new ProcessStartInfo(typeof(FileTransferChecks).Assembly.Location, "test-transfer-interrupt") {
                WorkingDirectory = resumeDir, UseShellExecute = false, CreateNoWindow = true
            };
            using (var process = Process.Start(child))
                Check(process.WaitForExit(15000) && process.ExitCode == 0, "Interrupted receiver process exited");
            Check(Directory.GetFiles(resumeDir).Length == 2 &&
                Directory.GetFiles(resumeDir).All(f => (File.GetAttributes(f) & FileAttributes.Hidden) != 0),
                "Only hidden part and protected marker survive process exit");
            Check(!File.Exists(Path.Combine(resumeDir, "large.bin")), "interrupted v2 leaves no final file");
            string prefixHash = PhoneProof.Hash(large.Take(split).ToArray());
            var isolatedPhoneInput = new Duplex(Frames.Utf8.GetBytes("DATA\n"));
            Reject(() => TransferV2.Receive(isolatedPhoneInput, parsed, resumeDir, new string('f', 64), progress, active));
            Check(Frames.Utf8.GetString(isolatedPhoneInput.Sent.ToArray()).StartsWith("OFFSET 0 ", StringComparison.Ordinal),
                "partial is isolated by paired phone identity");
            var resumeInput = Frames.Utf8.GetBytes("DATA\n").Concat(large.Skip(split)).ToArray();
            var resumed = new Duplex(resumeInput);
            var v2Progress = new System.Collections.Generic.List<int>();
            TransferV2.Receive(resumed, parsed, resumeDir, resumePhone, n => v2Progress.Add(n), active);
            Check(File.ReadAllBytes(Path.Combine(resumeDir, "large.bin")).SequenceEqual(large), "v2 resume saves exact large file");
            Check((File.GetAttributes(Path.Combine(resumeDir, "large.bin")) & FileAttributes.Hidden) == 0,
                "Completed destination is visible");
            string resumeWire = Frames.Utf8.GetString(resumed.Sent.ToArray());
            Check(resumeWire.StartsWith("OFFSET " + split + " " + prefixHash + "\n", StringComparison.Ordinal) &&
                resumeWire.EndsWith("SAVED " + largeHash + "\n", StringComparison.Ordinal), "resume prefix hash and saved response");
            Check(v2Progress.Count > 0 && v2Progress[v2Progress.Count - 1] == 100 && v2Progress.Take(v2Progress.Count - 1).All(n => n <= 99),
                "v2 progress stays below 100 until saved");
            Reject(() => TransferV2.Receive(new Duplex(new byte[0]), parsed, resumeDir, resumePhone, progress, active));
            Check(File.ReadAllBytes(Path.Combine(resumeDir, "large.bin")).SequenceEqual(large), "v2 never overwrites existing destination");

            var wrongPrefixInput = Frames.Utf8.GetBytes("OFFSET " + split + " " + new string('0', 64) + "\nSAVED " + largeHash + "\n");
            var resetSender = new Duplex(wrongPrefixInput);
            resetSender.OnWrite = n => {
                if (n == 1) Reject(() => {
                    using (File.Open(largePath, FileMode.Open, FileAccess.Write, FileShare.Read)) { }
                });
            };
            var sendProgress = new System.Collections.Generic.List<int>();
            TransferV2.Send(resetSender, largePath, n => sendProgress.Add(n), active);
            byte[] sendWire = resetSender.Sent.ToArray();
            int firstNewline = Array.IndexOf(sendWire, (byte)'\n');
            int resetStart = firstNewline + 1;
            int resetEnd = Array.IndexOf(sendWire, (byte)'\n', resetStart);
            Check(TransferV2Offer.Parse(Frames.Utf8.GetString(sendWire, 0, firstNewline)).Sha256 == largeHash &&
                Frames.Utf8.GetString(sendWire, resetStart, resetEnd - resetStart) == "RESET", "sender resets mismatched prefix");
            Check(sendWire.Skip(resetEnd + 1).SequenceEqual(large), "sender streams full file after reset");
            Check(sendProgress.Count > 0 && sendProgress[sendProgress.Count - 1] == 100 && sendProgress.Take(sendProgress.Count - 1).All(n => n <= 99),
                "sender progress waits for saved");

            string resetDir = Path.Combine(root, "reset-resume"); Directory.CreateDirectory(resetDir);
            var resetInterrupted = new Duplex(Frames.Utf8.GetBytes("DATA\n").Concat(large.Take(split)).ToArray());
            Reject(() => TransferV2.Receive(resetInterrupted, parsed, resetDir, resumePhone, progress, active));
            string partialPath = Directory.GetFiles(resetDir, ".pangdu-transfer-*.part").Single();
            using (var partial = new FileStream(partialPath, FileMode.Open, FileAccess.Write, FileShare.None))
                partial.WriteByte((byte)(large[0] ^ 0xff));
            var resetInput = Frames.Utf8.GetBytes("RESET\n").Concat(large).ToArray();
            var resetReceiver = new Duplex(resetInput);
            TransferV2.Receive(resetReceiver, parsed, resetDir, resumePhone, progress, active);
            Check(File.ReadAllBytes(Path.Combine(resetDir, "large.bin")).SequenceEqual(large) &&
                Frames.Utf8.GetString(resetReceiver.Sent.ToArray()).StartsWith("OFFSET " + split + " ", StringComparison.Ordinal),
                "receiver resets corrupt saved prefix and saves complete file");

            string revokeDir = Path.Combine(root, "revoke-resume"); Directory.CreateDirectory(revokeDir);
            string revokeId = new string('e', 64);
            trust.Approve(revokeId, host);
            var revokeInput = new Duplex(Frames.Utf8.GetBytes("DATA\n").Concat(large).ToArray());
            revokeInput.OnRead = n => { if (n == 1) trust.Revoke(revokeId); };
            Reject(() => TransferV2.Receive(revokeInput, parsed, revokeDir, revokeId, progress, () => trust.Has(revokeId, host)));
            Check(!File.Exists(Path.Combine(revokeDir, "large.bin")), "revoked v2 transfer cannot commit destination");
            trust.Approve(revokeId, host);
            var afterReapprove = new Duplex(Frames.Utf8.GetBytes("DATA\n").Concat(large).ToArray());
            TransferV2.Receive(afterReapprove, parsed, revokeDir, revokeId, progress, () => trust.Has(revokeId, host));
            Check(File.ReadAllBytes(Path.Combine(revokeDir, "large.bin")).SequenceEqual(large), "authorized retry resumes own partial");

            CheckpointChecks(root, data);
            File.Delete(path);
            File.Delete(largePath);
            Directory.Delete(root, true);
            Directory.Delete(trustDirectory, true);
            Console.WriteLine("File transfer PASS: {0} checks (isolated generated file)", count);
        }
    }
}
