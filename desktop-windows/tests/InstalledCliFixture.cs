using System;
using System.IO;
using System.Linq;
using System.Threading;

namespace Pangdu.Link
{
    // Test assembly only. No production pipes, user profiles, SSH credentials or real phone trust.
    internal static class InstalledCliFixture
    {
        // Preserve raw bytes between the proof, the V2 control lines and the file body.
        private sealed class UploadChannel : Stream
        {
            private readonly Stream input = Console.OpenStandardInput();
            private readonly Stream output = Console.OpenStandardOutput();
            public override bool CanRead { get { return true; } }
            public override bool CanWrite { get { return true; } }
            public override bool CanSeek { get { return false; } }
            public override long Length { get { throw new NotSupportedException(); } }
            public override long Position
            {
                get { throw new NotSupportedException(); }
                set { throw new NotSupportedException(); }
            }
            public override int ReadByte() { return input.ReadByte(); }
            public override int Read(byte[] buffer, int offset, int count) { return input.Read(buffer, offset, count); }
            public override void Write(byte[] buffer, int offset, int count) { output.Write(buffer, offset, count); }
            public override void Flush() { output.Flush(); }
            public override long Seek(long offset, SeekOrigin origin) { throw new NotSupportedException(); }
            public override void SetLength(long value) { throw new NotSupportedException(); }
            protected override void Dispose(bool disposing)
            {
                if (disposing) { input.Dispose(); output.Dispose(); }
                base.Dispose(disposing);
            }
        }

        private static int Upload(string folder, string pin, bool verifyOnly)
        {
            if (!Console.IsInputRedirected || !Console.IsOutputRedirected || !PhoneProof.ValidHost(pin)) return 10;
            try
            {
                using (var project = new TransferFolder(Path.Combine(folder, "project")))
                using (var channel = new UploadChannel())
                {
                    string nonce = PhoneProof.RandomCode();
                    PhoneProof.Write(channel, nonce);
                    string response = PhoneProof.Read(channel, 2048);
                    // The fixture controller may approve its temporary phone after receiving the nonce.
                    var trust = new PhoneTrust(Path.Combine(folder, "temporary-trust"));
                    string proof = PhoneProof.Respond(false, nonce, response, pin, trust);
                    PhoneProof.Write(channel, proof);
                    if (!proof.StartsWith("OK ", StringComparison.Ordinal)) return 11;
                    if (verifyOnly) return 0;
                    string phone = proof.Substring(3);
                    var offer = TransferV2Offer.Parse(PhoneProof.Read(channel, 1024));
                    var body = Frames.Utf8.GetBytes("PANGDU LOG\nOK 2\nERROR 1\n");
                    if (offer.Name != "qa-log.txt" || offer.Size != body.Length ||
                        offer.Sha256 != PhoneProof.Hash(body)) return 12;
                    // Receive pins the path, refuses replacement, verifies all bytes and emits SAVED after commit.
                    TransferV2.Receive(channel, offer, project.DirectoryPath, phone, delegate {}, () => trust.Has(phone, pin));
                    return 0;
                }
            }
            catch (Exception) { return 13; }
        }

        public static int Main(string[] args)
        {
            string folder = Path.GetDirectoryName(typeof(InstalledCliFixture).Assembly.Location);
            if (!Path.GetFileName(folder).StartsWith("pangdu-local-cli-", StringComparison.Ordinal)) return 2;
            Guid id;
            if (!Guid.TryParseExact(Environment.GetEnvironmentVariable("PANGDU_CLI_TEST"), "N", out id)) return 3;
            var pin = Environment.GetEnvironmentVariable("PANGDU_CLI_PIN");
            if (args.Length == 1 && args[0] == "--test-upload") return Upload(folder, pin, false);
            if (args.Length == 1 && args[0] == "--test-verify") return Upload(folder, pin, true);
            string pipe = "Pangdu.Fixture.Local." + id.ToString("N");
            if (args.Length == 1 && args[0] == "--acp")
                return AgentHost.Forward(pipe, Console.OpenStandardInput(), Console.OpenStandardOutput());
            if (args.Length != 1 || args[0] != "--test-host") return 4;
            var agent = Environment.GetEnvironmentVariable("PANGDU_LOCAL_AGENT");
            if (agent != "CODEX_CLI" && agent != "CLAUDE_CLI") return 5;
            string target = Environment.GetEnvironmentVariable("PANGDU_LOCAL_EXE");
            var tool = AgentProgram.Discover(Path.GetDirectoryName(target)).Single(p => p.Id == agent);
            if (!String.Equals(tool.FileName, target, StringComparison.OrdinalIgnoreCase) ||
                tool.TerminalOnly || !AgentHost.CheckSelectedProgram(tool)) return 6;
            var trust = new PhoneTrust(Path.Combine(folder, "temporary-trust"));
            using (var host = new AgentHost(tool, Path.Combine(folder, "project"), pipe, true, trust, pin))
            {
                Console.WriteLine("READY");
                trust.Approve(Console.ReadLine(), pin);
                Console.WriteLine("APPROVED");
                string cmd;
                while ((cmd = Console.ReadLine()) != null)
                {
                    if (cmd == "finish") { Console.WriteLine("CLOSED"); return 0; }
                    if (cmd != "detached" && cmd != "idle") return 7;
                    if (!SpinWait.SpinUntil(() => host.Status.Contains("断开") &&
                        (cmd == "detached" || !host.Status.Contains("正在处理")), 12000)) return 8;
                    Console.WriteLine("OK");
                }
                return 9;
            }
        }
    }
}
