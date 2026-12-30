using System;
using System.Diagnostics;
using System.IO;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading;
using System.Threading.Tasks;

namespace Pangdu.Link
{
    // Reuse AgentFrames for login, folder matching, request ordering and same-grant reconnect.
    // A one-shot CLI has no ACP state of its own. Give every turn its own Windows job so
    // cancelling it cannot kill unrelated commands, other users, or the next turn.
    internal sealed partial class AgentHost
    {
        private sealed class CliTurn
        {
            internal readonly int Id;
            internal IntPtr Job;
            internal bool Cancelled;
            internal CliTurn(int id) { Id = id; }
            internal void Abort()
            {
                Cancelled = true;
                Release();
            }
            internal void Release()
            {
                if (Job == IntPtr.Zero) return;
                CloseHandle(Job);
                Job = IntPtr.Zero;
            }
        }

        private readonly string reportsFolder;

        // No remote filenames. The user can opt in once per grant in the desktop dialog.
        private static bool CanSaveReport(string folder)
        {
            for (var dir = new DirectoryInfo(folder); dir != null; dir = dir.Parent)
                if (!dir.Exists || (dir.Attributes & FileAttributes.ReparsePoint) != 0) return false;
            return true;
        }

        private string SaveReport(string answer)
        {
            string name = "Pangdu-" + DateTime.Now.ToString("yyyyMMdd-HHmmss",
                System.Globalization.CultureInfo.InvariantCulture) + "-" + Guid.NewGuid().ToString("N").Substring(0, 8) + ".md";
            try
            {
                if (!CanSaveReport(reportsFolder)) throw new IOException();
                using (var stream = new FileStream(Path.Combine(reportsFolder, name), FileMode.CreateNew,
                    FileAccess.Write, FileShare.None))
                using (var writer = new StreamWriter(stream, Frames.Utf8))
                    writer.Write(answer);
                return "\n\n电脑已保存 · " + name + "\n";
            }
            catch (Exception)
            {
                return "\n\n答复已收到，但文件未保存成功。请检查电脑目录与剩余空间。\n";
            }
        }

        private CliTurn cliTurn;
        private readonly string cliId = Guid.NewGuid().ToString("N");

        // Invoked only after AgentFrames has validated and reconstructed the frame, with sync held.
        private void CliFrame(AgentProgram tool, string folder, string line)
        {
            var req = Frames.Parse(line);
            int id = req.Number("id");
            switch (req.Text("method"))
            {
                case "initialize":
                    protocol.Tool(Frames.Json(new { jsonrpc = "2.0", id, result = new { protocolVersion = 1 } }));
                    return;
                case "session/new":
                    protocol.Tool(Frames.Json(new { jsonrpc = "2.0", id, result = new { sessionId = cliId } }));
                    return;
                case "session/cancel":
                    if (cliTurn != null) cliTurn.Abort();
                    return;
                case "session/prompt":
                    if (cliTurn != null || finished) throw new InvalidDataException();
                    cliNotice = "";
                    var parts = (object[])req.Child("params").Get("prompt");
                    string prompt = ((System.Collections.Generic.Dictionary<string, object>)parts[0]).Text("text");
                    var turn = cliTurn = new CliTurn(id);
                    Run(delegate { ExecuteCli(turn, tool, folder, prompt); }, false);
                    return;
                default: throw new InvalidDataException();
            }
        }

        private static readonly Regex LoginInstruction = new Regex(
            @"(?im)^[ \t]*(?:error:[ \t]*)?(?:not logged in(?:\b|$)|please (?:run ['""]?codex login\b|run /login\b|log in to (?:codex|claude)\b))");

        // Accept a specific login instruction only after a failed exit. A model can legitimately
        // discuss authentication, and a timeout or network error does not prove the user signed out.
        internal static bool NeedsLogin(int exitCode, string diagnostic)
        {
            return exitCode != 0 && !String.IsNullOrEmpty(diagnostic) && LoginInstruction.IsMatch(diagnostic);
        }

        private static string CliDiagnostic(string line)
        {
            if (LoginInstruction.IsMatch(line)) return "CLI_LOGIN_REQUIRED";
            return line.StartsWith("Claude Code on Windows requires either Git for Windows (for bash) or PowerShell.",
                StringComparison.Ordinal) ? "CLI_SHELL_REQUIRED" : null;
        }

        // Look at the start of every diagnostic line, including the last unterminated line.
        // No unbounded ReadLine, whole log, or mid-line buffer boundary treated as a line start.
        private static string DrainCliDiagnostics(Stream stream)
        {
            string found = null;
            var line = new StringBuilder();
            var block = new char[4096];
            using (var reader = new StreamReader(stream, Encoding.UTF8, true))
            {
                int count;
                while ((count = reader.Read(block, 0, block.Length)) > 0)
                {
                    for (int i = 0; found == null && i < count; i++)
                    {
                        char c = block[i];
                        if (c == '\n' || c == '\r')
                        {
                            if (line.Length > 0) found = CliDiagnostic(line.ToString());
                            line.Clear();
                        }
                        else if (line.Length < 8192) line.Append(c);
                    }
                }
            }
            return found ?? CliDiagnostic(line.ToString());
        }

        private static bool WriteCliPrompt(Stream stream, string prompt)
        {
            try
            {
                using (var input = new StreamWriter(stream, Frames.Utf8)) input.Write(prompt);
                return true;
            }
            // A tool may reject authentication and close stdin before reading the prompt.
            // Still inspect its exit code and diagnostics, but never accept a partial request.
            catch (IOException) { return false; }
            catch (ObjectDisposedException) { return false; }
            catch (EncoderFallbackException) { return false; }
        }

        private void ExecuteCli(CliTurn turn, AgentProgram tool, string folder, string prompt)
        {
            var answer = new StringBuilder();
            bool success = false;
            bool timedOut = false;
            string diagnostic = null;
            using (var proc = new Process { StartInfo = tool.LaunchParameters(folder) })
            using (var timer = new Timer(delegate {
                lock (sync)
                {
                    if (cliTurn != turn || turn.Cancelled) return;
                    timedOut = true;
                    turn.Release();
                }
            }, null, TimeSpan.FromMinutes(15), Timeout.InfiniteTimeSpan))
            {
                try
                {
                    lock (sync)
                    {
                        if (finished || turn.Cancelled || timedOut) return;
                        turn.Job = MakeJob();
                        if (!proc.Start()) throw new IOException();
                        if (!AssignProcessToJobObject(turn.Job, proc.Handle))
                        {
                            proc.Kill();
                            throw new IOException();
                        }
                    }
                    // Each pipe needs its own worker: a tool can fill stdout or stderr before it reads stdin.
                    var stderr = proc.StandardError.BaseStream;
                    var stdin = proc.StandardInput.BaseStream;
                    var errors = Task.Factory.StartNew(() => DrainCliDiagnostics(stderr), TaskCreationOptions.LongRunning);
                    var written = Task.Factory.StartNew(() => WriteCliPrompt(stdin, prompt), TaskCreationOptions.LongRunning);
                    try
                    {
                        using (var output = new StreamReader(proc.StandardOutput.BaseStream, Frames.Utf8, true))
                        {
                            var chars = new char[4096];
                            int count;
                            while ((count = output.Read(chars, 0, chars.Length)) != 0)
                            {
                                if (answer.Length + count > 64000) throw new InvalidDataException();
                                answer.Append(chars, 0, count);
                            }
                        }
                        proc.WaitForExit();
                    }
                    finally
                    {
                        // Also unblock both workers on invalid or oversized output. Do not wait under sync.
                        lock (sync) { turn.Release(); }
                        if (!Task.WaitAll(new Task[] { written, errors }, 5000)) throw new IOException();
                    }
                    if (proc.ExitCode == 0)
                        success = written.Result && !String.IsNullOrWhiteSpace(answer.ToString());
                    else
                        diagnostic = NeedsLogin(proc.ExitCode, answer.ToString()) ? "CLI_LOGIN_REQUIRED" : errors.Result;
                    if (diagnostic == "CLI_SHELL_REQUIRED" && tool.Id != "CLAUDE_CLI") diagnostic = null;
                }
                catch (Exception) { success = false; } // Never send stderr, command lines or environment to the phone.
                finally
                {
                    lock (sync)
                    {
                        turn.Release();
                        cliTurn = null;
                        if (!finished) CompleteCli(turn, success && !timedOut, answer.ToString(), timedOut ? null : diagnostic);
                    }
                }
            }
        }

        private void CompleteCli(CliTurn turn, bool success, string answer, string diagnostic)
        {
            int id = turn.Id;
            string originalAnswer = answer;
            if (!turn.Cancelled && !success)
            {
                cliNotice = diagnostic == "CLI_LOGIN_REQUIRED" ? " · 请在电脑登录" :
                    diagnostic == "CLI_SHELL_REQUIRED" ? " · 请安装 Git for Windows 或 PowerShell 7 后重启助手" :
                    " · 命令未完成";
                protocol.Tool(Frames.Json(new { jsonrpc = "2.0", id,
                    error = new { code = -32003, message = diagnostic ?? "CLI_UNAVAILABLE" } }));
                return;
            }
            if (!turn.Cancelled)
            {
                if (reportsFolder != null) answer += SaveReport(answer);
                for (int pos = 0; pos < answer.Length;)
                {
                    int end = Math.Min(answer.Length, pos + 4096);
                    if (end < answer.Length && Char.IsHighSurrogate(answer[end - 1])) end--;
                    string text = answer.Substring(pos, end - pos);
                    protocol.Tool(Frames.Json(new { jsonrpc = "2.0", method = "session/update",
                        @params = new { sessionId = cliId, update = new { sessionUpdate = "agent_message_chunk",
                            content = new { type = "text", text } } } }));
                    pos = end;
                }
            }
            protocol.Tool(Frames.Json(new { jsonrpc = "2.0", id,
                result = new { stopReason = turn.Cancelled ? "cancelled" : "end_turn" } }), originalAnswer);
        }
    }
}
