using System;
using System.IO;
using System.Linq;
using System.Threading;

namespace Pangdu.Link
{
    // Compiled only in the temporary loopback fixture. Mock pair by default. The opt-in installed
    // clients run in separate processes so they never share a profile, endpoint or environment.
    internal static class DualCliFixture
    {
        private static int Mock(string folder, bool primary)
        {
            string workspace = Path.Combine(folder, primary ? "alpha" : "beta");
            if (!String.Equals(Environment.CurrentDirectory, workspace, StringComparison.OrdinalIgnoreCase)) return 41;
            string prompt = new StreamReader(Console.OpenStandardInput(), Frames.Utf8).ReadToEnd();
            if (prompt != (primary ? "alpha-wait" : "beta-wait")) return 42;
            using (File.Open("in-progress", FileMode.CreateNew, FileAccess.Write, FileShare.None))
            {
                if (primary) { Thread.Sleep(60000); return 43; }
                if (!SpinWait.SpinUntil(() => File.Exists("finish-beta"), 45000)) return 44;
                using (var output = new StreamWriter(Console.OpenStandardOutput(), Frames.Utf8)) output.Write("BETA-RESULT-5931");
            }
            return 0;
        }

        private static int Installed(string folder, string pipe)
        {
            var agent = Environment.GetEnvironmentVariable("PANGDU_LOCAL_AGENT");
            if (agent != "CODEX_CLI" && agent != "CLAUDE_CLI") return 11;
            bool primary = agent == "CODEX_CLI";
            int slot = primary ? 1 : 2;
            string project = Path.Combine(folder, primary ? "alpha" : "beta");
            string profile = Path.Combine(folder, primary ? "client-a" : "client-b", "empty-profile");
            string pin = Environment.GetEnvironmentVariable("PANGDU_CLI_PIN");
            if (!Console.IsInputRedirected || !Console.IsOutputRedirected || !PhoneProof.ValidHost(pin) ||
                Environment.GetEnvironmentVariable("USERPROFILE") != profile ||
                Environment.GetEnvironmentVariable("HOME") != profile ||
                Environment.GetEnvironmentVariable("CLAUDE_CONFIG_DIR") != Path.Combine(profile, "claude") ||
                Environment.GetEnvironmentVariable("CODEX_HOME") != Path.Combine(profile, "codex")) return 12;
            string upstream = Environment.GetEnvironmentVariable("ANTHROPIC_BASE_URL");
            Uri local;
            if (!Uri.TryCreate(upstream, UriKind.Absolute, out local) || local.Port < 1 ||
                upstream != "http://127.0.0.1:" + local.Port ||
                Environment.GetEnvironmentVariable("OPENAI_BASE_URL") != upstream + "/v1" ||
                new[] { "HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY" }.Any(k => Environment.GetEnvironmentVariable(k) != upstream) ||
                new[] { "ANTHROPIC_API_KEY", "OPENAI_API_KEY", "PANGDU_DUMMY" }.Any(k =>
                    Environment.GetEnvironmentVariable(k) != "pangdu-loopback-only")) return 13;
            string target = Environment.GetEnvironmentVariable("PANGDU_LOCAL_EXE");
            var tool = AgentProgram.Discover(Path.GetDirectoryName(target)).Single(x => x.Id == agent);
            if (!String.Equals(tool.FileName, target, StringComparison.OrdinalIgnoreCase) ||
                tool.TerminalOnly || !AgentHost.CheckSelectedProgram(tool)) return 14;

            var trust = new PhoneTrust(Path.Combine(folder, "test-trust-" + slot));
            using (var host = new AgentHost(tool, project, pipe + slot, true, trust, pin, slot))
            {
                Console.WriteLine("READY");
                string phone = Console.ReadLine();
                trust.Approve(phone, pin);
                Console.WriteLine("APPROVED");
                if (!SpinWait.SpinUntil(() => host.Finished, 95000)) return 15;
                var log = host.Journal.Recent();
                if (log.Count(x => x.Contains("收到新任务")) != 1) return 16;
                var saved = Directory.GetFiles(project, "Pangdu-*.md");
                if (primary)
                {
                    if (saved.Length != 0 || !log.Any(x => x.Contains("本轮已取消")) ||
                        !log.Any(x => x.Contains("手机已回到同一会话"))) return 17;
                }
                else if (saved.Length != 1 || File.ReadAllText(saved[0]).TrimEnd('\r','\n') != "BETA-RESULT-5931" ||
                         log.Any(x => x.Contains("本轮已取消") || x.Contains("手机已回到同一会话"))) return 18;
                trust.Revoke(phone);
                Console.WriteLine("CLOSED");
            }
            return 0;
        }

        public static int Main(string[] args)
        {
            string binary = typeof(DualCliFixture).Assembly.Location, folder = Path.GetDirectoryName(binary);
            Guid id;
            if (!Path.GetFileName(folder).StartsWith("pangdu-dual-fixture-", StringComparison.Ordinal) ||
                !Guid.TryParseExact(Environment.GetEnvironmentVariable("PANGDU_CLI_TEST"), "N", out id)) return 2;
            if (Path.GetFileName(binary) == "codex.exe") return Mock(folder, true);
            if (Path.GetFileName(binary) == "claude.exe") return Mock(folder, false);
            string pipe = "Pangdu.Fixture.Dual." + id.ToString("N") + ".";
            int slot = AgentHost.CommandSlot(args);
            if (slot != 0) return AgentHost.Forward(pipe + slot, Console.OpenStandardInput(), Console.OpenStandardOutput());
            if (args.Length == 1 && args[0] == "--test-installed") return Installed(folder, pipe);
            if (args.Length != 1 || args[0] != "--test-pair") return 3;
            var found = AgentProgram.Discover(folder);
            var a = found.Single(x => x.Id == "CODEX_CLI");
            var b = found.Single(x => x.Id == "CLAUDE_CLI");
            if (!new[] { a, b }.All(x => File.ReadAllBytes(binary).SequenceEqual(File.ReadAllBytes(x.FileName)))) return 4;
            var trust = new PhoneTrust(Path.Combine(folder, "test-trust"));
            string pin = Environment.GetEnvironmentVariable("PANGDU_CLI_PIN");
            if (!PhoneProof.ValidHost(pin)) return 5;
            string alpha = Path.Combine(folder, "alpha"), beta = Path.Combine(folder, "beta");
            using (var first = new AgentHost(a, alpha, pipe + "1", true, trust, pin, 1))
            using (var second = new AgentHost(b, beta, pipe + "2", true, trust, pin, 2))
            {
                Console.WriteLine("READY");
                var phone = Console.ReadLine();
                trust.Approve(phone, pin);
                Console.WriteLine("APPROVED");
                if (!SpinWait.SpinUntil(() => first.Finished && second.Finished, 95000)) return 6;
                if (Directory.GetFiles(alpha,"Pangdu-*.md").Length != 0) return 7;
                string path = Directory.GetFiles(beta,"Pangdu-*.md").Single();
                if (File.ReadAllText(path) != "BETA-RESULT-5931") return 8;
                foreach (var host in new[]{ first, second })
                    if (host.Journal.Recent().Count(x => x.Contains("收到新任务")) != 1) return 9;
                if (!first.Journal.Recent().Any(x => x.Contains("本轮已取消")) ||
                    !first.Journal.Recent().Any(x => x.Contains("手机已回到同一会话"))) return 10;
                using (File.Open(Path.Combine(alpha, "in-progress"), FileMode.Open, FileAccess.Read, FileShare.None)) { }
                trust.Revoke(phone);
                Console.WriteLine("CLOSED");
            }
            return 0;
        }
    }
}
