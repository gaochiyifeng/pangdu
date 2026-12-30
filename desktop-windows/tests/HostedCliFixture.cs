using System;
using System.IO;
using System.Linq;
using System.Threading;

namespace Pangdu.Link
{
    // Compiled only by emulator_hosted_cli.py, in a fresh temporary directory.
    // The host, forwarder and mock executable all use this same test assembly.
    internal static class HostedCliFixture
    {
        private static int Mock()
        {
            var request = new StreamReader(Console.OpenStandardInput(), Frames.Utf8).ReadToEnd();
            if (request == "slow" || request == "撤销测试")
            {
                string marker = request == "slow" ? "running" : "revocation";
                using (File.Open(marker, FileMode.CreateNew, FileAccess.Write, FileShare.None))
                    Thread.Sleep(60000);
                return 9;
            }
            if (request == "离线报告")
            {
                // The controller releases this CLI only after both the SSH EOF and local detach.
                using (File.Create("offline-waiting")) { }
                if (!SpinWait.SpinUntil(() => File.Exists("offline-release"), 20000)) return 15;
                using (var output = new StreamWriter(Console.OpenStandardOutput(), Frames.Utf8))
                {
                    output.Write("# 离线报告\n\n");
                    for (int i = 0; i < 320; i++) output.Write("- 断网期间继续处理，完整保留中文报告内容。\n");
                    output.Write("\n末行校验通过 ✓\n");
                }
                return 0;
            }
            if (request != "首轮测试" && request != "停止后重试") return 10;
            using (var output = new StreamWriter(Console.OpenStandardOutput(), Frames.Utf8))
                output.Write("本机答复 " + request);
            return 0;
        }

        public static int Main(string[] args)
        {
            var folder = Path.GetDirectoryName(typeof(HostedCliFixture).Assembly.Location);
            if (!Path.GetFileName(folder).StartsWith("pangdu-cli-fixture-", StringComparison.Ordinal)) return 2;
            string nonce = Environment.GetEnvironmentVariable("PANGDU_CLI_TEST");
            Guid id;
            if (!Guid.TryParseExact(nonce, "N", out id)) return 3;
            string pipe = "Pangdu.Fixture.Cli." + id.ToString("N");
            if (args.Length == 1 && args[0] == "--acp")
                return AgentHost.Forward(pipe, Console.OpenStandardInput(), Console.OpenStandardOutput());
            if (String.Join(" ", args) == "exec --sandbox read-only --ephemeral --skip-git-repo-check -")
                return Mock();
            if (args.Length != 1 || args[0] != "--test-host") return 4;

            var tool = AgentProgram.Discover(folder).Single();
            if (tool.Id != "CODEX_CLI" || tool.FileName != Path.Combine(folder, "codex.exe") ||
                !File.ReadAllBytes(tool.FileName).SequenceEqual(File.ReadAllBytes(typeof(HostedCliFixture).Assembly.Location)))
                return 5;
            string pin = Environment.GetEnvironmentVariable("PANGDU_CLI_PIN");
            if (!PhoneProof.ValidHost(pin)) return 11;
            var trust = new PhoneTrust(Path.Combine(folder, "temporary-trust"));
            string phone;
            using (var host = new AgentHost(tool, folder, pipe, true, trust, pin))
            {
                Console.WriteLine("READY");
                // Test control stream only. Approve just the temporary public ID checked by the harness.
                phone = Console.ReadLine();
                trust.Approve(phone, pin);
                Console.WriteLine("APPROVED");
                if (Console.ReadLine() != "offline" ||
                    !SpinWait.SpinUntil(() => host.Status.Contains("断开") && host.Status.Contains("正在处理"), 5000))
                    return 16;
                if (Directory.GetFiles(folder, "Pangdu-*.md").Length != 2) return 17;
                using (File.Create(Path.Combine(folder, "offline-release"))) { }
                if (!SpinWait.SpinUntil(() => host.Journal.Recent().Count(e => e.Contains("本轮已结束")) == 3, 12000) ||
                    !host.Status.Contains("断开") || Directory.GetFiles(folder, "Pangdu-*.md").Length != 3) return 18;
                Console.WriteLine("OFFLINE");
                if (!SpinWait.SpinUntil(() => host.Finished, 115000)) return 6;
                var events = host.Journal.Recent();
                if (events.Count(e => e.Contains("收到新任务")) != 4 ||
                    events.Count(e => e.Contains("本轮已结束")) != 3 ||
                    events.Count(e => e.Contains("本轮已取消")) != 1 ||
                    events.Count(e => e.Contains("手机已断开")) < 2 ||
                    events.Count(e => e.Contains("手机已回到同一会话")) != 2 ||
                    !events.Any(e => e.Contains("本机托管已停止"))) return 7;
                // The slow fixture holds this file exclusively while it is running.
                using (File.Open(Path.Combine(folder, "running"), FileMode.Open, FileAccess.Read, FileShare.None)) { }
                Console.WriteLine("STOPPED");
            }
            using (var host = new AgentHost(tool, folder, pipe, false, trust, pin))
            {
                Console.WriteLine("SECOND");
                if (!SpinWait.SpinUntil(() => File.Exists(Path.Combine(folder, "revocation")), 30000)) return 12;
                trust.Revoke(phone);
                if (host.Finished || trust.Has(phone, pin)) return 13;
                Console.WriteLine("REVOKED");
                if (Console.ReadLine() != "finish" || host.Finished ||
                    host.Journal.Recent().Count(e => e.Contains("收到新任务")) != 1) return 14;
            }
            Console.WriteLine("CLOSED");
            return 0;
        }
    }
}
