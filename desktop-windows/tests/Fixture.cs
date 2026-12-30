using System;
using System.IO;
using System.Text;

// Isolated ACP fixture. Never launches commands, opens files or contacts a model.
class Fixture
{
    static void Main(string[] args)
    {
        using (var input = new StreamReader(Console.OpenStandardInput(), new UTF8Encoding(false)))
        using (var output = new StreamWriter(Console.OpenStandardOutput(), new UTF8Encoding(false)) { AutoFlush = true })
        {
            if (args.Length == 2 && args[0] == "exec" && args[1] == "--help")
            {
                output.WriteLine("--sandbox read-only --ephemeral --skip-git-repo-check");
                return;
            }
            if (args.Length == 1 && args[0] == "--help")
            {
                Console.Error.WriteLine("  acp   Start ACP server");
                output.WriteLine("--print --output-format text --no-session-persistence --strict-mcp-config --permission-mode dontAsk --tools");
                return;
            }
            if (args.Length > 0 && (args[0] == "exec" || args[0] == "--print"))
            {
                // Peek consumes at most one reader buffer, leaving a long prompt blocked on the pipe.
                if (input.Peek() == '!')
                {
                    Console.Error.WriteLine("Not logged in. Please run /login. fixture-private");
                    Environment.Exit(1);
                }
                if (input.Peek() == '~')
                {
                    Console.Error.WriteLine(new string('d', 32768));
                    output.Write(new string('x', 32768));
                    if (input.ReadToEnd() != "~" + new string('中', 15999)) Environment.Exit(9);
                    output.Write("完整输入");
                    return;
                }
                var prompt = input.ReadToEnd();
                if (prompt == "slow") System.Threading.Thread.Sleep(30000);
                if (prompt == "fail") { Console.Error.WriteLine("never send stderr"); Environment.Exit(8); }
                if (prompt == "signed-out") { Console.Error.WriteLine("Not logged in. Please run /login. fixture-private"); Environment.Exit(1); }
                if (prompt == "missing-shell")
                {
                    Console.Error.WriteLine("Claude Code on Windows requires either Git for Windows (for bash) or PowerShell. fixture-private");
                    Environment.Exit(1);
                }
                if (prompt == "late-login")
                {
                    Console.Error.WriteLine(new string('d', 32768));
                    Console.Error.Write("Error: Please run 'codex login'. fixture-private");
                    Environment.Exit(1);
                }
                if (prompt == "mid-line")
                {
                    Console.Error.Write(new string('d', 16384) + "Not logged in. fixture-private");
                    Environment.Exit(1);
                }
                if (prompt == "large") { output.Write(new string('x', 70000)); return; }
                output.Write("本机答复 " + prompt);
                return;
            }
            // The two simulated programs intentionally reuse every ACP ID. Give their
            // answers a directory-specific marker so a crossed working directory is visible.
            string project = Path.GetFileName(Environment.CurrentDirectory);
            bool dual = project == "duo-A" || project == "duo-B";
            while (true)
            {
                string line = input.ReadLine();
                if (line == null) return;
                if (project == "agy-init" && line.Contains("initialize"))
                {
                    output.WriteLine(@"{""jsonrpc"":""2.0"",""id"":1,""error"":{""code"":-32603,""message"":""fixture-private""}}");
                    return;
                }
                if (project.StartsWith("agy-", StringComparison.Ordinal) && line.Contains("session/new"))
                {
                    // Mirror the empty-profile ACP failure, including immediate process exit.
                    string code = project == "agy-auth" ? "-32000" : project == "agy-string" ? "\"-32000\"" : "-32603";
                    output.WriteLine(@"{""jsonrpc"":""2.0"",""id"":2,""error"":{""code"":" + code +
                        @",""message"":""fixture-private"",""data"":{""detail"":""never forward""}}}");
                    return;
                }
                if (line.Contains("initialize"))
                    output.WriteLine(@"{""jsonrpc"":""2.0"",""id"":1,""result"":{""protocolVersion"":1}}");
                else if (line.Contains("session/new"))
                    output.WriteLine(@"{""jsonrpc"":""2.0"",""id"":2,""result"":{""sessionId"":""fixture""}}");
                else if (line.Contains("session/prompt"))
                {
                    Chunk(output, dual ? project : "本地回复");
                    output.WriteLine(@"{""jsonrpc"":""2.0"",""id"":19,""method"":""session/request_permission"",""params"":{""sessionId"":""fixture"",""options"":[{""kind"":""allow_once"",""optionId"":""once""},{""kind"":""reject_once"",""optionId"":""deny""},{""kind"":""allow_always"",""optionId"":""always""}]}}");
                }
                else if (line.Contains("cancelled") || line.Contains("once") || line.Contains("deny") || line.Contains("session/cancel"))
                {
                    if (dual) Chunk(output, line.Contains("once") ? "-allowed" : line.Contains("deny") ? "-denied" : "-cancelled");
                    output.WriteLine(@"{""jsonrpc"":""2.0"",""id"":3,""result"":{""stopReason"":""end_turn""}}");
                }
            }
        }
    }

    private static void Chunk(StreamWriter output, string marker)
    {
        output.WriteLine(@"{""jsonrpc"":""2.0"",""method"":""session/update"",""params"":{""sessionId"":""fixture"",""update"":{""sessionUpdate"":""agent_message_chunk"",""content"":{""type"":""text"",""text"":""" + marker + @"""}}}}");
    }
}
