using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.IO.Pipes;
using System.Linq;
using System.Threading;
using System.Threading.Tasks;

namespace Pangdu.Link
{
    internal static class AgentChecks
    {
        private static int count;
        private static void Check(bool value, string context)
        {
            if (!value) throw new Exception(context);
            ++count;
        }

        private static string Read(StreamReader reader, string context)
        {
            var task = reader.ReadLineAsync();
            Check(task.Wait(5000) && task.Result != null, "No output for " + context);
            return task.Result;
        }

        private static string Fetch(string instance, int promptId, string body)
        {
            return Frames.Json(new { pangdu = "fetchResult", instance, promptId,
                sha256 = PhoneProof.Hash(Frames.Utf8.GetBytes(body)) });
        }

        private static void CheckResult(string line, string instance, int id, string body, bool payload)
        {
            var frame = Frames.Parse(line);
            var bytes = Frames.Utf8.GetBytes(body);
            Check(frame.Count == 5 && frame.Text("instance") == instance && frame.Number("promptId") == id &&
                frame.Text("sha256") == PhoneProof.Hash(bytes), "Result grant, prompt and digest");
            if (payload)
                Check(frame.Text("pangdu") == "resultData" && frame.Text("data") == Convert.ToBase64String(bytes),
                    "Exact original UTF-8 without BOM, tool output or receipt");
            else
                Check(frame.Text("pangdu") == "result" && frame.Number("bytes") == bytes.Length,
                    "Only metadata is announced");
        }

        private static void RejectStart(Action start, string reason)
        {
            try { start(); }
            catch (InvalidOperationException) { Check(true, reason); return; }
            Check(false, reason);
        }

        private static string Resume(AgentHost host, string grant)
        {
            return Frames.Json(new { pangdu = "resumeProject", agent = host.Program.Id,
                tag = PhoneProof.Hash(Frames.Utf8.GetBytes(grant)) });
        }

        private static string Attach(AgentHost host, int slot, StreamReader input, StreamWriter output, string grant = null)
        {
            if (grant != null)
            {
                output.WriteLine(Resume(host, grant));
                var lookup = Frames.Parse(Read(input, "resume lookup"));
                Check(lookup.Number("slot") == slot && lookup.Text("instance") == grant &&
                    lookup.Text("cwd") == host.Folder && lookup.Text("agent") == host.Program.Id,
                    "Resolve the original grant on the original slot");
            }
            var attach = Frames.Parse(Frames.Json(new { pangdu = "attach", agent = host.Program.Id,
                cwd = host.Folder, resultV1 = true }));
            if (grant != null) attach.Add("resumeInstance", grant);
            output.WriteLine(Frames.Json(attach));
            output.WriteLine(@"{""jsonrpc"":""2.0"",""id"":1,""method"":""initialize"",""params"":{""protocolVersion"":1}}");
            Check(Read(input, "dual init").Contains("protocolVersion"), "Dual initialization");
            output.WriteLine(Frames.Json(new { jsonrpc = "2.0", id = 2, method = "session/new",
                @params = new { cwd = host.Folder } }));
            Check(Read(input, "dual new").Contains("fixture"), "Dual session ID");
            var attached = Frames.Parse(Read(input, "dual attach"));
            Check(attached.Number("slot") == slot && attached.Text("pangdu") == "attached" &&
                Equals(attached.Get("resumed"), grant != null) && Equals(attached.Get("busy"), grant != null) &&
                (grant == null || attached.Text("instance") == grant), "Attached slot and resume state");
            return attached.Text("instance");
        }

        private static void Pending(StreamReader input, string marker)
        {
            var update = Frames.Parse(Read(input, "project marker")).Child("params").Child("update");
            Check(update.Child("content").Text("text") == marker, "Only the intended working directory");
            var permission = Frames.Parse(Read(input, "approval"));
            Check(permission.Text("method") == "session/request_permission" && permission.Number("id") == 19,
                "Independent pending permission with matching request number");
        }

        private static void Decide(StreamReader input, StreamWriter output, string own, string other, string marker, bool allow)
        {
            output.WriteLine(Frames.Json(new { jsonrpc = "2.0", id = 19, result = new {
                outcome = new { outcome = "selected", optionId = allow ? "once" : "deny" } } }));
            string decision = allow ? "-allowed" : "-denied";
            Check(Read(input, "decision").Contains(decision) && Read(input, "completion").Contains("end_turn"),
                "Independent one-time decision");
            string body = marker + decision;
            CheckResult(Read(input, "answer metadata"), own, 3, body, false);
            output.WriteLine(Fetch(other, 3, body));
            Check(Read(input, "other grant").Contains("resultUnavailable"), "Same prompt and hash, wrong instance");
            output.WriteLine(Fetch(own, 3, body));
            CheckResult(Read(input, "own result"), own, 3, body, true);
        }

        // Reuse the isolated ephemeral keys. Neither real user pipe, PATH nor trust store is opened.
        internal static void DualHosts(string parent, string pin, string phone, Func<string, string> sign,
            string alternatePhone, Func<string, string> alternate)
        {
            int before = count;
            Check(AgentHost.CommandSlot(new[] { "--acp" }) == 1 &&
                AgentHost.PipeFor(1) == "Pangdu.ACP.1." + System.Security.Principal.WindowsIdentity.GetCurrent().User.Value &&
                AgentHost.CommandSlot(new[] { "--acp-2" }) == 2 && AgentHost.PipeFor(1) != AgentHost.PipeFor(2),
                "Original and second command select disjoint SID pipes");
            foreach (var bad in new[] { new[] { "--acp-1" }, new[] { "--acp-3" }, new[] { "--acp", "2" },
                new[] { "--acp-2", "--acp" }, new[] { "--acp-2 " } })
                Check(AgentHost.CommandSlot(bad) == 0 && Program.Main(bad) == 2, "No implicit slot fallback");
            string id = Guid.NewGuid().ToString("N");
            string root = Directory.CreateDirectory(Path.Combine(parent, "duo-" + id)).FullName;
            string left = Directory.CreateDirectory(Path.Combine(root, "duo-A")).FullName;
            string right = Directory.CreateDirectory(Path.Combine(root, "duo-B")).FullName;
            string nested = Directory.CreateDirectory(Path.Combine(left, "child")).FullName;
            var codex = AgentProgram.Discover(parent).Single(p => p.Id == "CODEX");
            File.Copy(codex.FileName, Path.Combine(root, "claude-agent-acp.exe"));
            File.Copy(codex.FileName, Path.Combine(root, "codex.exe"));
            var claude = AgentProgram.Discover(root).Single(p => p.Id == "CLAUDE");
            var cli = AgentProgram.Discover(root).Single(p => p.Id == "CODEX_CLI");
            var trust = new PhoneTrust(Path.Combine(root, "trust"));
            trust.Approve(phone, pin);
            trust.Approve(alternatePhone, pin);
            string prefix = "Pangdu.Fixture.Dual." + id;
            string first = prefix + ".1", second = prefix + ".2";
            string prompt = Frames.Json(new { jsonrpc = "2.0", id = 3, method = "session/prompt",
                @params = new { sessionId = "fixture", prompt = new[] { new { type = "text", text = "dual" } } } });
            bool rejected = false;
            try { using (new AgentHost(claude, right, AgentHost.PipeFor(2), false, null, null, 2)) { } }
            catch (ArgumentException) { rejected = true; }
            Check(rejected, "Second production slot never permits an unauthenticated fixture");
            using (var pair = new HostedAgents(prefix))
            {
                RejectStart(() => { using (new HostedAgents(prefix)) { } }, "A second window cannot bypass workspace checks");
                var a = pair.Start(1, codex, left, false, trust, pin);
                RejectStart(() => pair.Start(1, claude, right, false, trust, pin), "Occupied slot");
                RejectStart(() => pair.Start(2, codex, right, false, trust, pin), "Same tool");
                RejectStart(() => pair.Start(2, cli, right, false, trust, pin), "Same tool via a different adapter");
                foreach (string shared in new[] { left, left.ToUpperInvariant() + "\\", nested, root })
                    RejectStart(() => pair.Start(2, claude, shared, false, trust, pin), "Same or nested project");
                var b = pair.Start(2, claude, right, false, trust, pin);
                PhonePairingChecks.Peer(second, alternate, "OK " + alternatePhone, (input, output) => {
                    output.WriteLine(@"{""pangdu"":""workspace""}");
                    var lookup = Frames.Parse(Read(input, "slot two workspace"));
                    Check(lookup.Count == 4 && lookup.Text("agent") == claude.Id && lookup.Text("cwd") == right &&
                        lookup.Number("slot") == 2, "Second workspace always echoes slot 2");
                });
                PhonePairingChecks.Peer(second, alternate, "OK " + alternatePhone, (input, output) => {
                    output.WriteLine(Frames.Json(new { pangdu = "attach", agent = claude.Id, cwd = left }));
                    Check(Read(input, "wrong project").Contains("MISMATCH"), "Wrong project cannot claim second slot");
                });
                PhonePairingChecks.Peer(first, alternate, "OK " + alternatePhone, (input, output) => {
                    output.WriteLine(Frames.Json(new { pangdu = "attach", agent = codex.Id, cwd = left, slot = 2 }));
                    Check(Read(input, "wrong slot").Contains("MISMATCH"), "A frame cannot change the fixed endpoint");
                });
                string grantA = null, grantB = null, firstProof = null;
                PhonePairingChecks.Peer(first, nonce => firstProof = sign(nonce), "OK " + phone, (inA, outA) => {
                    grantA = Attach(a, 1, inA, outA);
                    PhonePairingChecks.Peer(second, nonce => firstProof, "DENIED");
                    PhonePairingChecks.Peer(second, alternate, "OK " + alternatePhone, (inB, outB) => {
                        grantB = Attach(b, 2, inB, outB);
                        Check(grantA != grantB, "Two different local grants");
                        outA.WriteLine(prompt);
                        outB.WriteLine(prompt);
                        Pending(inA, "duo-A");
                        Pending(inB, "duo-B");
                        Check(a.Status.Contains("等待手机确认") && b.Status.Contains("等待手机确认"), "Both approvals pending");
                    });
                    PhonePairingChecks.Peer(second, sign, "DENIED");
                    PhonePairingChecks.Peer(second, alternate, "OK " + alternatePhone, (input, output) => {
                        output.WriteLine(Resume(b, grantA));
                        Check(Read(input, "wrong tag").Contains("STALE_GRANT"), "Cross-project resume tag rejected");
                    });
                    PhonePairingChecks.Peer(second, alternate, "OK " + alternatePhone, (inB, outB) => {
                        Attach(b, 2, inB, outB, grantB);
                        Pending(inB, "duo-B");
                        Decide(inA, outA, grantA, grantB, "duo-A", true);
                        Check(b.Status.Contains("等待手机确认"), "Approving A leaves B pending");
                        trust.Revoke(phone);
                        Check(a.Status.Contains("重开托管") && !b.Status.Contains("重开托管"), "Only the revoked grant closes");
                        pair.End(1);
                        Check(a.Finished && pair.Live(1) == null && pair.Live(2) == b, "No move to the vacant slot");
                        Decide(inB, outB, grantB, grantA, "duo-B", false);
                        Check(b.Journal.Recent().Count(e => e.Contains("收到新任务")) == 1, "No duplicate prompt on resume");
                    });
                });
                pair.End(2);
                trust.Approve(phone, pin);
                var freshA = pair.Start(1, codex, left, false, trust, pin);
                var freshB = pair.Start(2, claude, right, false, trust, pin);
                PhonePairingChecks.Peer(first, sign, "OK " + phone, (inA, outA) => {
                    string newA = Attach(freshA, 1, inA, outA);
                    Check(newA != grantA, "New grant A");
                    PhonePairingChecks.Peer(second, sign, "OK " + phone, (inB, outB) => {
                        string newB = Attach(freshB, 2, inB, outB);
                        Check(newB != grantB, "New grant B");
                        outA.WriteLine(prompt);
                        outB.WriteLine(prompt);
                        Pending(inA, "duo-A");
                        Pending(inB, "duo-B");
                        outB.WriteLine(@"{""pangdu"":""stop""}");
                        Check(SpinWait.SpinUntil(() => freshB.Finished, 3500) && !freshA.Finished &&
                            freshA.Status.Contains("等待手机确认"), "Same phone stops B without changing A");
                        Decide(inA, outA, newA, newB, "duo-A", false);
                    });
                    pair.End(2);
                    freshB = pair.Start(2, claude, right, false, trust, pin);
                    PhonePairingChecks.Peer(second, sign, "OK " + phone, (inB, outB) => {
                        Attach(freshB, 2, inB, outB);
                        trust.Revoke(phone);
                        Check(freshA.Status.Contains("重开托管") && freshB.Status.Contains("重开托管") &&
                            !freshA.Finished && !freshB.Finished, "Same phone revocation closes both grants but not the jobs");
                    });
                });
                trust.Approve(phone, pin);
                PhonePairingChecks.Peer(first, sign, "DENIED");
                PhonePairingChecks.Peer(second, sign, "DENIED");
            }
            Console.WriteLine("Dual hosted ACP PASS: {0} checks (included in ACP, isolated jobs, pipes, projects and phones)", count - before);
        }

        private static void ResultChecks(AgentProgram agent, string folder)
        {
            var protocol = new AgentFrames(agent, folder);
            var replies = new List<string>();
            int upstream = 0;
            protocol.ToPhone = replies.Add;
            protocol.ToTool = delegate { upstream++; };
            string instance = null;
            Action<object> connect = capability => {
                replies.Clear();
                var attach = Frames.Parse(Frames.Json(new { pangdu = "attach", agent = agent.Id, cwd = folder }));
                if (capability != null) attach.Add("resultV1", capability);
                if (instance != null) attach.Add("resumeInstance", instance);
                Check(protocol.Phone(Frames.Json(attach)) &&
                    protocol.Phone(@"{""jsonrpc"":""2.0"",""id"":1,""method"":""initialize"",""params"":{""protocolVersion"":1}}"),
                    "Result test attach");
                if (instance == null) protocol.Tool(@"{""jsonrpc"":""2.0"",""id"":1,""result"":{""protocolVersion"":1}}");
                Check(protocol.Phone(Frames.Json(new { jsonrpc = "2.0", id = 2, method = "session/new", @params = new { cwd = folder } })),
                    "Result test session");
                if (instance == null) protocol.Tool(@"{""jsonrpc"":""2.0"",""id"":2,""result"":{""sessionId"":""fixture""}}");
                var attached = Frames.Parse(replies[2]);
                if (instance == null) instance = attached.Text("instance");
                Check(attached.Text("pangdu") == "attached" && attached.Text("instance") == instance &&
                    (Equals(capability, true) ? Equals(attached.Get("resultV1"), true) : !attached.ContainsKey("resultV1")),
                    "Only explicit boolean opt-in enables result frames");
            };
            Action<int> ask = id => {
                replies.Clear();
                Check(protocol.Phone(Frames.Json(new { jsonrpc = "2.0", id, method = "session/prompt",
                    @params = new { sessionId = "fixture", prompt = new[] { new { type = "text", text = "test" } } } })),
                    "Result test prompt");
            };
            Action<string, string, string, string> chunk = (sessionId, sessionUpdate, type, text) =>
                protocol.Tool(Frames.Json(new { jsonrpc = "2.0", method = "session/update",
                    @params = new { sessionId, update = new { sessionUpdate, content = new { type, text } } } }));
            Action<string> say = text => chunk("fixture", "agent_message_chunk", "text", text);
            Action<int> finish = id => protocol.Tool(Frames.Json(new { jsonrpc = "2.0", id,
                result = new { stopReason = "end_turn" } }));
            Action<string> unavailable = request => {
                int before = upstream;
                replies.Clear();
                Check(protocol.Phone(request) && replies.Single() == @"{""pangdu"":""resultUnavailable""}" && before == upstream,
                    "Invalid fetch is local, gives no path or content and does not break the session");
            };
            const string body = "完整\r\n🧪 答复 ";
            Check(!protocol.Phone(Fetch("not-attached", 3, body)) && upstream == 0 &&
                replies.Single() == @"{""pangdu"":""resultUnavailable""}", "Fetch cannot claim a fresh grant");
            connect(null);
            ask(3);
            say("完整\r\n");
            chunk("other", "agent_message_chunk", "text", "other session");
            chunk("fixture", "tool_call_update", "text", "tool output");
            chunk("fixture", "agent_thought_chunk", "text", "internal");
            say("🧪 答复 ");
            finish(3);
            Check(replies.Count == 5 && replies.Last().Contains("end_turn"), "Legacy peer sees no metadata");
            string fetch = Fetch(instance, 3, body);
            unavailable(fetch);
            protocol.Detach();
            connect("true");
            Check(replies.Count == 5, "Non-boolean capability ignored on replay");
            unavailable(fetch);
            protocol.Detach();
            connect(true);
            Check(replies.Count == 6 && replies[3].Contains("完整") && replies[4].Contains("答复"), "History before metadata");
            CheckResult(replies.Last(), instance, 3, body, false);
            unavailable(Fetch(Guid.NewGuid().ToString("N"), 3, body));
            unavailable(Fetch(instance, 4, body));
            unavailable(Fetch(instance, 3, body + "x"));
            var extra = Frames.Parse(fetch);
            extra.Add("path", folder);
            unavailable(Frames.Json(extra));
            int beforeFetch = upstream;
            Check(protocol.Phone(fetch) && upstream == beforeFetch, "Valid fetch stays local");
            CheckResult(replies.Last(), instance, 3, body, true);
            protocol.Detach();
            connect(null);
            Check(replies.Count == 5, "Opt-in cannot survive detach");
            unavailable(fetch);
            protocol.Detach();
            connect(true);
            ask(4);
            unavailable(fetch);
            say(body);
            Check(protocol.Phone(@"{""jsonrpc"":""2.0"",""method"":""session/cancel"",""params"":{""sessionId"":""fixture""}}"),
                "Cancellation accepted");
            finish(4);
            Check(replies.Last().Contains("end_turn"), "Late completion cannot announce cancelled answer");
            unavailable(Fetch(instance, 4, body));
            unavailable(fetch);
            ask(5);
            say(body);
            protocol.Tool(@"{""jsonrpc"":""2.0"",""id"":5,""error"":{""code"":-1,""message"":""private diagnostic"",""data"":""hidden""}}");
            Check(replies.Last() == Frames.Json(new { jsonrpc = "2.0", id = 5,
                error = new { code = -32003, message = "ACP_UNAVAILABLE" } }), "Redact ACP prompt errors");
            unavailable(Fetch(instance, 5, body));
            ask(6);
            say(body);
            chunk("fixture", "agent_message_chunk", "image", "not text");
            finish(6);
            unavailable(Fetch(instance, 6, body));
            ask(7);
            finish(7);
            unavailable(Fetch(instance, 7, ""));
            string limit = new string('中', 87381) + "x";
            ask(8);
            say(limit);
            say("y");
            finish(8);
            Check(replies.Last().Contains("end_turn"), "One byte over the limit suppresses publication");
            unavailable(Fetch(instance, 8, limit));
            ask(9);
            protocol.Detach();
            say(limit);
            finish(9);
            Check(replies.Count == 0, "Offline completion emits nothing");
            connect(true);
            CheckResult(replies.Last(), instance, 9, limit, false);
            Check(protocol.Phone(Fetch(instance, 9, limit)), "Fetch complete answer beyond history size");
            CheckResult(replies.Last(), instance, 9, limit, true);
            ask(10);
            protocol.Tool(@"{""jsonrpc"":""2.0"",""id"":10,""error"":{""code"":-32000,""message"":""private diagnostic""}}");
            Check(replies.Single() == Frames.Json(new { jsonrpc = "2.0", id = 10,
                error = new { code = -32003, message = "ACP_LOGIN_REQUIRED" } }), "Fixed ACP prompt authentication hint");
            protocol.Detach();
            connect(true);
            Check(Frames.Parse(replies[2]).Text("outcome") == "failed" &&
                !replies.Any(s => s.Contains("private diagnostic") || s.Contains("ACP_LOGIN_REQUIRED")),
                "No raw error or stale auth hint on rejoin");
            Check(!protocol.Journal.Recent().Any(line => line.Contains("完整") || line.Contains(folder) || line.Contains(instance)),
                "Result data, grant and folder stay out of the journal");
        }

        private static void RejoinChecks(AgentProgram tool, string folder)
        {
            var host = new AgentFrames(tool, folder);
            var messages = new List<string>();
            int forwarded = 0;
            host.ToPhone = messages.Add;
            host.ToTool = delegate { ++forwarded; };
            string instance = null;
            Action<string, int, int> attach = (outcome, total, previous) => {
                messages.Clear();
                var intro = Frames.Parse(Frames.Json(new { pangdu = "attach", agent = tool.Id, cwd = folder, resultV1 = true }));
                if (instance != null) intro.Add("resumeInstance", instance);
                Check(host.Phone(Frames.Json(intro)), "Rejoin host grant");
                Check(host.Phone(@"{""jsonrpc"":""2.0"",""id"":1,""method"":""initialize"",""params"":{""protocolVersion"":1}}"), "Rejoin init");
                if (instance == null) host.Tool(@"{""jsonrpc"":""2.0"",""id"":1,""result"":{""protocolVersion"":1}}");
                Check(host.Phone(Frames.Json(new { jsonrpc = "2.0", id = 2, method = "session/new", @params = new { cwd = folder } })), "Rejoin create");
                if (instance == null) host.Tool(@"{""jsonrpc"":""2.0"",""id"":2,""result"":{""sessionId"":""fixture""}}");
                var meta = Frames.Parse(messages[2]);
                if (instance == null) instance = meta.Text("instance");
                else Check(meta.Text("instance") == instance && meta.Text("outcome") == outcome &&
                    meta.Number("replayCount") == total && meta.Number("previousCount") == previous &&
                    !messages.Any(m => m.Contains("do-not-replay")), "Only sanitized, bounded rejoin history");
            };
            Action<int> prompt = id => Check(host.Phone(Frames.Json(new { jsonrpc = "2.0", id, method = "session/prompt",
                @params = new { sessionId = "fixture", prompt = new[] { new { type = "text", text = "ask" } } } })), "Next request");
            Action chunk = () => host.Tool(Frames.Json(new { jsonrpc = "2.0", method = "session/update",
                @params = new { sessionId = "fixture", update = new { sessionUpdate = "agent_message_chunk",
                    content = new { type = "text", text = "reply" } } } }));
            string cancel = @"{""jsonrpc"":""2.0"",""method"":""session/cancel"",""params"":{""sessionId"":""fixture""}}";
            attach(null, 0, 0);
            host.Detach();
            attach("idle", 0, 0);
            prompt(3);
            chunk();
            host.Tool(@"{""jsonrpc"":""2.0"",""id"":3,""result"":{""stopReason"":""end_turn""}}", "reply");
            int sent = forwarded;
            Check(host.Phone(cancel) && forwarded == sent && !host.Phone(cancel.Replace("fixture", "foreign")),
                "Late cancel is local and cannot target a foreign session");
            Check(host.Phone(Fetch(instance, 3, "reply")) && messages.Last().Contains("resultData"),
                "Late cancel keeps a completed report downloadable");
            prompt(4);
            host.Detach();
            host.Tool(@"{""jsonrpc"":""2.0"",""id"":4,""error"":{""message"":""CLI_LOGIN_REQUIRED"",""data"":""do-not-replay""}}");
            attach("CLI_LOGIN_REQUIRED", 1, 1);
            Check(host.Phone(Fetch(instance, 3, "reply")) && messages.Last().Contains("resultUnavailable"),
                "Failed offline prompt has no report");
            prompt(5);
            host.Detach();
            for (int i = 0; i < 100; ++i) chunk();
            attach("busy", 100, 0);
            sent = forwarded;
            Check(host.Phone(cancel) && host.Phone(cancel) && forwarded == sent + 1, "Duplicate cancel sent only once");
            host.Detach();
            host.Tool(@"{""jsonrpc"":""2.0"",""id"":5,""result"":{""stopReason"":""cancelled""}}");
            attach("cancelled", 100, 0);
            prompt(6);
            chunk();
            host.Detach();
            host.Tool(@"{""jsonrpc"":""2.0"",""id"":6,""error"":{""message"":""do-not-replay""}}");
            attach("failed", 100, 99);
        }

        private static void AcpStartupChecks(AgentProgram agent, string folder)
        {
            foreach (string scenario in new[] { "agy-init", "agy-auth", "agy-session", "agy-string" })
            {
                string cwd = Directory.CreateDirectory(Path.Combine(folder, scenario)).FullName;
                string name = "Pangdu.Test." + Guid.NewGuid().ToString("N");
                using (var host = new AgentHost(agent, cwd, name))
                using (var pipe = new NamedPipeClientStream(".", name, PipeDirection.InOut, PipeOptions.Asynchronous))
                {
                    pipe.Connect(4500);
                    var reader = new StreamReader(pipe, Frames.Utf8);
                    var writer = new StreamWriter(pipe, Frames.Utf8) { AutoFlush = true };
                    writer.WriteLine(Frames.Json(new { pangdu = "attach", agent = agent.Id, cwd, resultV1 = true }));
                    writer.WriteLine(@"{""jsonrpc"":""2.0"",""method"":""initialize"",""id"":1,""params"":{""protocolVersion"":1}}");
                    if (scenario != "agy-init")
                    {
                        Check(Read(reader, "ACP initialize").Contains("protocolVersion"), "Startup first stage");
                        writer.WriteLine(Frames.Json(new { jsonrpc = "2.0", id = 2, method = "session/new", @params = new { cwd } }));
                    }
                    string code = scenario == "agy-init" ? "ACP_INIT_FAILED" :
                        scenario == "agy-auth" ? "ACP_LOGIN_REQUIRED" : "ACP_SESSION_FAILED";
                    Check(Read(reader, scenario) == Frames.Error(code), "Only fixed, stage-specific ACP errors reach the phone");
                    var eof = reader.ReadLineAsync();
                    Check(eof.Wait(5000) && eof.Result == null && SpinWait.SpinUntil(() => host.Finished, 3500),
                        "No attached frame or hung host after startup failure");
                    Check(!host.Journal.Recent().Any(row => row.Contains("手机已连接") || row.Contains("fixture-private")),
                        "Rejected startup is never logged as connected");
                }
            }
        }

        private static void CliChecks(string parent)
        {
            var folder = Path.Combine(parent, "fixture 电脑");
            Directory.CreateDirectory(folder);
            foreach (var exe in new[] { "codex", "claude", "agy" })
                File.Copy(Path.Combine(parent, "codex-acp.exe"), Path.Combine(folder, exe + ".exe"), true);
            var programs = AgentProgram.Discover(folder);
            Check(programs.Count == 3 && programs.Count(p => p.SingleTurn) == 2, "Local CLI discovery");
            RejoinChecks(programs.Single(p => p.Id == "CODEX_CLI"), folder);
            Check(programs.All(AgentHost.CheckSelectedProgram), "Selected executable supports required options on stdout or stderr");
            Check(!programs.Single(p => p.Id == "ANTIGRAVITY").SupportsHelp("--acp\nagent"), "ACP flag is not a subcommand");
            Check(!programs.Single(p => p.Id == "CODEX_CLI").SupportsHelp("--sandbox read-only --ephemeral --skip-git-repo-check-old"),
                "Do not assume partial flags are compatible");
            Check(!programs.Single(p => p.Id == "CLAUDE_CLI").SupportsHelp("--print --output-format text --no-session-persistence --strict-mcp-config --permission-mode --tools"),
                "Required permission mode unavailable");
            Check(!AgentHost.NeedsLogin(0, "Not logged in") && !AgentHost.NeedsLogin(1, "network timeout"),
                "Only explicit login failures are classified");
            var shimFolder = Path.Combine(folder, "shims");
            Directory.CreateDirectory(shimFolder);
            File.WriteAllText(Path.Combine(shimFolder, "codex.cmd"), "@exit /b 1");
            var shim = AgentProgram.Discover(shimFolder).Single();
            Check(shim.TerminalOnly && !AgentHost.CheckSelectedProgram(shim) &&
                AgentProgram.Inventory(shimFolder) == "{\"agents\":[]}", "Terminal-only shims are not advertised");
            Check(!AgentProgram.Discover(shimFolder + ";" + folder).Single(p => p.Id == "CODEX_CLI").TerminalOnly,
                "Native executable wins over a shim");
            Check(programs.Single(p => p.Id == "ANTIGRAVITY").LaunchParameters(folder).Arguments == "acp", "Google ACP mode");
            AcpStartupChecks(programs.Single(p => p.Id == "ANTIGRAVITY"), folder);
            foreach (var program in programs.Where(p => p.SingleTurn))
            {
                var parameters = program.LaunchParameters(folder);
                Check(!parameters.UseShellExecute && parameters.WorkingDirectory == folder &&
                    !parameters.Arguments.Contains(folder), "No path injection");
                string pipeName = "Pangdu.Test." + Guid.NewGuid().ToString("N");
                string workspace = Path.Combine(folder, Guid.NewGuid().ToString("N"));
                Directory.CreateDirectory(workspace);
                bool save = program.Id == "CODEX_CLI";
                using (var host = new AgentHost(program, workspace, pipeName, save))
                {
                    string session = null, instance = null;
                    for (int visit = 0; visit < 2; visit++)
                    using (var pipe = new NamedPipeClientStream(".", pipeName, PipeDirection.InOut, PipeOptions.Asynchronous))
                    {
                        pipe.Connect(4500);
                        var reader = new StreamReader(pipe, Frames.Utf8);
                        var writer = new StreamWriter(pipe, Frames.Utf8) { AutoFlush = true };
                        writer.WriteLine(visit == 0 ? Frames.Json(new { pangdu = "attach", agent = program.Id, cwd = workspace, resultV1 = true }) :
                            Frames.Json(new { pangdu = "attach", agent = program.Id, cwd = workspace, resumeInstance = instance, resultV1 = true }));
                        writer.WriteLine(@"{""jsonrpc"":""2.0"",""method"":""initialize"",""id"":1,""params"":{""protocolVersion"":1}}");
                        Check(Read(reader, "initialize").Contains("protocolVersion"), "CLI initialized");
                        writer.WriteLine(Frames.Json(new { jsonrpc = "2.0", method = "session/new", id = 2, @params = new { cwd = workspace } }));
                        var created = Frames.Parse(Read(reader, "new")).Child("result").Text("sessionId");
                        var attached = Frames.Parse(Read(reader, "attached"));
                        if (visit == 0) { instance = attached.Text("instance"); session = created; }
                        Check(session == created && instance == attached.Text("instance") && instance.Length == 32, "Grant identity");
                        Check(Equals(attached.Get("resultV1"), true), "CLI negotiated result retrieval");
                        Action<int,string> ask = (id, text) => writer.WriteLine(Frames.Json(new {
                            jsonrpc = "2.0", method = "session/prompt", id,
                            @params = new { sessionId = session, prompt = new[] { new { type = "text", text } } }
                        }));
                        const string input = "空 格 & | %PATH% 你好\n\"引号\"";
                        if (visit == 0)
                        {
                            ask(3, input);
                            string answer = Frames.Parse(Read(reader,"reply")).Child("params").Child("update").Child("content").Text("text");
                            string[] reports = Directory.GetFiles(workspace, "Pangdu-*.md");
                            Check(answer.StartsWith("本机答复 " + input) && reports.Length == (save ? 1 : 0), "CLI opt-in only");
                            Check(!save || (File.ReadAllText(reports[0]) == "本机答复 " + input &&
                                answer.Contains(Path.GetFileName(reports[0]))), "Unicode, literal input and receipt");
                            Check(Read(reader,"ok").Contains("end_turn"), "CLI returned");
                        }
                        else Check(Read(reader, "history").Contains("本机答复"), "Resume retained reply");
                        string original = "本机答复 " + input;
                        CheckResult(Read(reader, "CLI metadata"), instance, 3, original, false);
                        string fetch = Fetch(instance, 3, original);
                        writer.WriteLine(fetch);
                        CheckResult(Read(reader, "CLI data"), instance, 3, original, true);
                        if (visit == 0) continue;
                        ask(4, "slow");
                        writer.WriteLine(fetch);
                        Check(Read(reader, "busy").Contains("resultUnavailable"), "New turn clears prior result");
                        writer.WriteLine(Frames.Json(new { jsonrpc = "2.0", method = "session/cancel", @params = new { sessionId = session } }));
                        Check(Read(reader,"cancel").Contains("cancelled"), "CLI stopped");
                        writer.WriteLine(fetch);
                        Check(Read(reader, "cancelled").Contains("resultUnavailable"), "Cancelled turn restores no prior result");
                        ask(5, "fail");
                        var failure = Read(reader,"fail");
                        Check(failure.Contains("error") && !failure.Contains("stderr"), "Error is not a result");
                        ask(6, "large");
                        Check(Read(reader,"large").Contains("error"), "Refuse truncated oversized output");
                        Check(Directory.GetFiles(workspace, "*.md").Length == (save ? 1 : 0), "No failed or replayed artifacts");
                        ask(7, "signed-out");
                        string signedOut = Read(reader, "login required");
                        Check(signedOut.Contains("CLI_LOGIN_REQUIRED") && !signedOut.Contains("fixture-private") &&
                            host.Status.Contains("请在电脑登录"), "Only a fixed login hint may leave the CLI");
                        ask(8, "again");
                        Check(Read(reader,"retry").Contains("again") && Read(reader,"ok").Contains("end_turn"), "Next request works");
                        Check(!host.Status.Contains("请在电脑登录"), "New request clears login warning");
                        CheckResult(Read(reader, "new metadata"), instance, 8, "本机答复 again", false);
                        Check(Directory.GetFiles(workspace, "*.md").Length == (save ? 2 : 0), "Never overwrite");
                        string longInput = new string('中', 15999);
                        ask(9, "!" + longInput);
                        string early = Read(reader, "early login failure");
                        Check(early.Contains("CLI_LOGIN_REQUIRED") && !early.Contains("fixture-private"),
                            "Closing stdin early does not hide a login failure");
                        ask(10, "late-login");
                        string late = Read(reader, "login at end of stderr");
                        Check(late.Contains("CLI_LOGIN_REQUIRED") && !late.Contains("fixture-private"),
                            "Login instruction after verbose diagnostics without a final newline");
                        ask(11, "mid-line");
                        string unrelated = Read(reader, "mid-line diagnostic");
                        Check(unrelated.Contains("CLI_UNAVAILABLE") && !unrelated.Contains("fixture-private"),
                            "A buffer boundary must not turn a quote into a login instruction");
                        Check(Directory.GetFiles(workspace, "*.md").Length == (save ? 2 : 0),
                            "No report on an early exit or a diagnostic-only failure");
                        ask(12, "missing-shell");
                        string dependency = Read(reader, "Windows Claude dependency");
                        Check(dependency.Contains(program.Id == "CLAUDE_CLI" ? "CLI_SHELL_REQUIRED" : "CLI_UNAVAILABLE") &&
                            !dependency.Contains("fixture-private"), "Missing dependency is scoped and sanitized");
                        ask(13, "~" + longInput);
                        var streamed = new System.Text.StringBuilder();
                        string chunk;
                        while ((chunk = Read(reader, "output before long stdin")).Contains("session/update"))
                            streamed.Append(Frames.Parse(chunk).Child("params").Child("update").Child("content").Text("text"));
                        string full = new string('x', 32768) + "完整输入";
                        Check(chunk.Contains("end_turn") && streamed.ToString().StartsWith(full),
                            "Full duplex pipes preserve the complete input and output");
                        CheckResult(Read(reader, "full duplex metadata"), instance, 13, full, false);
                        writer.WriteLine(Fetch(instance, 13, full));
                        CheckResult(Read(reader, "full duplex result"), instance, 13, full, true);
                    }
                }
            }
        }

        internal static void Test(string folder)
        {
            var inventory = AgentProgram.Inventory(folder);
            Check(inventory.Contains("CODEX") && !inventory.Contains(folder) && !inventory.Contains("exe"), "Inventory");
            Check(AgentProgram.Inventory("") == "{\"agents\":[]}", "Empty inventory");
            var agent = AgentProgram.Discover(folder).Single();
            ResultChecks(agent, folder);
            var attach = Frames.Json(new { pangdu = "attach", agent = "CODEX", cwd = folder });
            var init = Frames.Json(new { jsonrpc = "2.0", method = "initialize", id = 1,
                @params = new { protocolVersion = 1, clientCapabilities = new { terminal = true } } });
            var create = Frames.Json(new { jsonrpc = "2.0", method = "session/new", id = 2,
                @params = new { cwd = folder, mcpServers = new[] { "ignored" } } });
            var prompt = Frames.Json(new { jsonrpc = "2.0", method = "session/prompt", id = 3,
                @params = new { sessionId = "fixture", prompt = new[] { new { type = "text", text = "本地测试" } } } });
            var rejectLongGrant = Frames.Json(new { jsonrpc = "2.0", id = 19,
                result = new { outcome = new { outcome = "selected", optionId = "always" } } });
            var validation = new AgentFrames(agent, folder);
            Check(!validation.Phone(Frames.Json(new { pangdu = "attach", agent = "CODEX", cwd = folder,
                resumeInstance = new string('a', 32) })), "A fresh grant must reject a resume");
            string response = null;
            validation.ToPhone = value => response = value;
            Check(!validation.Phone(Frames.Json(new { pangdu = "resumeProject", agent = agent.Id, tag = new string('a',64) })) &&
                Frames.Parse(response).Text("code") == "STALE_GRANT" && !response.Contains(folder), "Fresh grant is never resumable");
            string output = "";
            validation.ToTool = delegate(string frame) { output = frame; };
            Check(!validation.Phone(Frames.Json(new { pangdu = "attach", agent = "UNKNOWN", cwd = folder })), "Unknown tool");
            Check(!validation.Phone(Frames.Json(new { pangdu = "attach", agent = "CODEX", cwd = folder + "0" })), "Wrong directory");
            Check(validation.Phone(attach) && validation.Phone(init) && !output.Contains("terminal"), "Client capabilities not stripped");
            validation.Tool(@"{""jsonrpc"":""2.0"",""id"":1,""result"":{""protocolVersion"":1}}");
            Check(validation.Phone(create) && !output.Contains("ignored"), "MCP servers not stripped");
            validation.Tool(@"{""jsonrpc"":""2.0"",""id"":2,""result"":{""sessionId"":""fixture""}}");
            Check(!validation.Phone(@"{""jsonrpc"":""2.0"",""method"":""terminal/create""}"), "Unexpected method");
            Check(validation.Phone(prompt), "Prompt rejected");
            validation.Tool(@"{""jsonrpc"":""2.0"",""id"":19,""method"":""session/request_permission"",""params"":{""sessionId"":""fixture"",""options"":[{""kind"":""allow_once"",""optionId"":""once""}]}}");
            Check(validation.Phone(rejectLongGrant) && output.Contains("cancelled"), "Long-lived consent");
            validation.Detach();
            output = null;
            Check(!validation.Phone(Frames.Json(new { pangdu = "resumeProject", agent = agent.Id, tag = new string('0', 64) })) &&
                Frames.Parse(response).Text("code") == "STALE_GRANT" && !response.Contains(folder) && output == null,
                "Wrong restart tag has no side effects");
            var name = "Pangdu.Fixture." + Guid.NewGuid().ToString("N");
            using (var host = new AgentHost(agent, folder, name))
            {
                string originalInstance = null;
                for (int visit = 0; visit < 2; visit++)
                {
                    using (var pipe = new NamedPipeClientStream(".", name, PipeDirection.InOut, PipeOptions.Asynchronous))
                    {
                        pipe.Connect(3500);
                        var reader = new StreamReader(pipe, Frames.Utf8);
                        var writer = new StreamWriter(pipe, Frames.Utf8) { AutoFlush = true };
                        if (visit == 1)
                        {
                            writer.WriteLine(Frames.Json(new { pangdu = "resumeProject", agent = "CODEX",
                                tag = PhoneProof.Hash(Frames.Utf8.GetBytes(originalInstance)) }));
                            var project = Frames.Parse(Read(reader, "restore"));
                            Check(project.Count == 4 && project.Text("pangdu") == "resumeProject" &&
                                project.Text("agent") == "CODEX" && project.Text("cwd") == folder &&
                                project.Text("instance") == originalInstance, "Re-resolve the exact live project");
                        }
                        writer.WriteLine(visit == 0 ? attach : Frames.Json(new { pangdu = "attach", agent = "CODEX",
                            cwd = folder, resumeInstance = originalInstance }));
                        writer.WriteLine(init);
                        Check(Read(reader, "init").Contains("protocolVersion"), "Initialize failed");
                        writer.WriteLine(create);
                        Check(Read(reader, "session").Contains("fixture"), "Wrong session");
                        var ready = Frames.Parse(Read(reader, "ready"));
                        if (visit == 0) originalInstance = ready.Text("instance");
                        Check(originalInstance.Length == 32 && ready.Text("instance") == originalInstance, "Same grant ID");
                        Check(ready.Text("pangdu") == "attached" && ready.Number("slot") == 1 && Equals(ready.Get("resumed"), visit != 0) &&
                            Equals(ready.Get("busy"), visit != 0) && ready.Number("promptId") == 2 + visit, "Restore flags");
                        if (visit == 0) writer.WriteLine(prompt);
                        Check(Read(reader, "chunk").Contains("本地回复"), "Reply not restored");
                        Check(Read(reader, "consent").Contains("request_permission"), "Permission lost");
                        Check(host.Status.Contains("等待手机确认"), "Pending action status");
                        Check(!host.Journal.Recent().Any(line => line.Contains("本地回复") || line.Contains("本地测试") ||
                            line.Contains(folder) || line.Contains("fixture")), "Journal must not log body, IDs or paths");
                        if (visit == 1)
                        {
                            Check(host.Journal.Recent().Any(line => line.Contains("回到同一会话")), "Resume event");
                            writer.WriteLine(rejectLongGrant);
                            Check(Read(reader, "result").Contains("end_turn"), "Prompt completion");
                            Check(host.Journal.Recent().Any(line => line.Contains("本轮已结束")), "Completion event");
                            writer.WriteLine(@"{""pangdu"":""stop""}");
                            Check(SpinWait.SpinUntil(() => host.Finished, 3500), "Explicit stop failed");
                        }
                    }
                    if (visit == 0)
                        Check(SpinWait.SpinUntil(() => host.Status.Contains("断开"), 3500) && !host.Finished &&
                            host.Status.Contains("等待手机确认"), "Detach lost the pending action");
                }
                Check(host.Journal.Recent().First().Contains("本机托管已停止"), "Stopped session history");
            }
            using (var host = new AgentHost(agent, folder, name))
            {
                var transport = new ProcessStartInfo {
                    FileName = Path.Combine(Path.GetDirectoryName(folder), "LinkChecks.exe"),
                    Arguments = "test-forward " + name,
                    UseShellExecute = false, RedirectStandardInput = true, RedirectStandardOutput = true, CreateNoWindow = true
                };
                using (var relay = Process.Start(transport))
                {
                    var reader = new StreamReader(relay.StandardOutput.BaseStream, Frames.Utf8);
                    var writer = new StreamWriter(relay.StandardInput.BaseStream, Frames.Utf8) { AutoFlush = true };
                    writer.WriteLine(attach);
                    writer.WriteLine(init);
                    Check(Read(reader, "forward.init").Contains("protocolVersion"), "Forward init");
                    writer.WriteLine(create);
                    Check(Read(reader, "forward.create").Contains("fixture"), "Forward create");
                    Check(Read(reader, "forward.attached").Contains("attached"), "Forward attach");
                    writer.WriteLine(prompt);
                    Check(Read(reader, "forward.chunk").Contains("本地回复"), "Forward Unicode");
                    Check(Read(reader, "forward.permission").Contains("request_permission"), "Forward permission");
                    writer.WriteLine(Frames.Json(new { jsonrpc = "2.0", id = 19,
                        result = new { outcome = new { outcome = "selected", optionId = "once" } } }));
                    Check(Read(reader, "forward.result").Contains("end_turn"), "Forward consent");
                    relay.StandardInput.Close();
                    Check(relay.WaitForExit(4000), "Disconnect while waiting for output");
                }
                Check(!host.Finished, "Relay disconnect killed local session");
                host.Dispose();
                Check(host.Finished, "Desktop stop");
            }
            var start = new ProcessStartInfo {
                FileName = Path.Combine(Path.GetDirectoryName(folder), "pangdu-link.exe"),
                Arguments = "--inventory", UseShellExecute = false, RedirectStandardOutput = true, CreateNoWindow = true
            };
            start.EnvironmentVariables["PATH"] = folder;
            using (var inventoryProcess = Process.Start(start))
            {
                Check(inventoryProcess.WaitForExit(5000), "Inventory timed out");
                Check(inventoryProcess.StandardOutput.ReadToEnd().Trim() == inventory, "Inventory CLI");
            }
            CliChecks(folder);
            Console.WriteLine("ACP PASS: {0} checks (isolated mock agent and local pipe)", count);
        }
    }
}
