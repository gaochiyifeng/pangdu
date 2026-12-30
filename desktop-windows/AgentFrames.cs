using System;
using System.Collections.Generic;
using System.IO;
using System.Text;
using System.Web.Script.Serialization;
using Map = System.Collections.Generic.Dictionary<string, object>;

namespace Pangdu.Link
{
    internal static class Frames
    {
        internal static readonly Encoding Utf8 = new UTF8Encoding(false, true);
        internal static string Json(object value) { return new JavaScriptSerializer().Serialize(value); }
        internal static Map Parse(string line)
        {
            if (String.IsNullOrEmpty(line) || line.Length > 1048576) throw new InvalidDataException();
            var result = new JavaScriptSerializer { RecursionLimit = 32 }.DeserializeObject(line) as Map;
            if (result == null) throw new InvalidDataException();
            return result;
        }
        internal static string Read(TextReader stream, int limit)
        {
            var chunk = new StringBuilder();
            while (chunk.Length <= limit)
            {
                int current = stream.Read();
                if (current == -1) return null;
                if (current == 10) return chunk.ToString().TrimEnd('\r');
                chunk.Append((char)current);
            }
            throw new InvalidDataException();
        }
        internal static object Get(this Map m, string key) { object v; return m != null && m.TryGetValue(key, out v) ? v : null; }
        internal static string Text(this Map m, string key) { return m.Get(key) as string ?? ""; }
        internal static Map Child(this Map m, string key) { return m.Get(key) as Map; }
        internal static int Number(this Map m, string key) { return m.Get(key) is int ? (int)m.Get(key) : -1; }
        internal static string Error(string reason) { return Json(new { pangdu = "error", code = reason }); }
    }

    // One deliberate local grant, one immutable tool, one workspace, one active SSH peer.
    // Every phone request is rebuilt from allowlisted fields before it reaches a tool.
    internal sealed class AgentFrames
    {
        private readonly AgentProgram tool;
        private readonly int slot;
        // Identifies this particular local grant. It has no authentication privileges.
        private readonly string instance = Guid.NewGuid().ToString("N");
        private readonly string folder;
        private string initResult, sessionResult, session, permission;
        private readonly Queue<string> history = new Queue<string>();
        private readonly HashSet<string> choices = new HashSet<string>();
        private object requestId;
        private int historyLength, phase, promptId = 2;
        private bool busy, initialized, creating, ran;
        private const int ResultLimit = 256 * 1024;
        private bool resultV1, resumeChecked, cancelRequested;
        // Replay counts label the surviving display history, not the downloadable answer.
        // Persist only a fixed status. Never retain the provider's error message for replay.
        private int previousCount;
        private string outcome = "idle";
        private StringBuilder collecting;
        private int collectedBytes;
        private byte[] resultBytes;
        private string resultHash;
        internal Action<string> ToPhone = delegate {};
        internal Action<string> ToTool = delegate {};
        internal Action Terminate = delegate {};
        internal readonly SessionJournal Journal = new SessionJournal();
        internal bool StartupFailed { get; private set; }

        internal AgentFrames(AgentProgram program, string cwd, int slot = 1)
        {
            if (slot != 1 && slot != 2) throw new ArgumentOutOfRangeException("slot");
            tool = program; folder = cwd; this.slot = slot;
        }
        internal void Detach()
        {
            if (phase == 4) Journal.Mark(SessionEvent.Disconnected);
            resultV1 = false;
            resumeChecked = false;
            phase = 0;
        }

        private void ClearResult()
        {
            collecting = null;
            collectedBytes = 0;
            if (resultBytes != null) Array.Clear(resultBytes, 0, resultBytes.Length);
            resultBytes = null;
            resultHash = null;
        }

        // History is a truncated display log. Capture only original answer text, independently
        // of display chunks, permission events, tool output and local save receipts.
        private void Collect(string text)
        {
            if (collecting == null) return;
            if (text == null || text.Length > ResultLimit - collectedBytes) { ClearResult(); return; }
            try { collectedBytes += Frames.Utf8.GetByteCount(text); }
            catch (EncoderFallbackException) { ClearResult(); return; }
            if (collectedBytes > ResultLimit) { ClearResult(); return; }
            collecting.Append(text);
        }

        private void FinishResult(bool success, string cliAnswer)
        {
            if (!success) { ClearResult(); return; }
            if (tool.SingleTurn) Collect(cliAnswer);
            if (collecting == null) return;
            string body = collecting.ToString();
            collecting = null;
            if (String.IsNullOrWhiteSpace(body)) return;
            resultBytes = Frames.Utf8.GetBytes(body);
            resultHash = PhoneProof.Hash(resultBytes);
        }

        private void AnnounceResult()
        {
            if (phase == 4 && resultV1 && !busy && resultBytes != null)
                ToPhone(Frames.Json(new { pangdu = "result", instance, promptId,
                    bytes = resultBytes.Length, sha256 = resultHash }));
        }

        private bool FetchResult(Map frame)
        {
            if (phase != 4 || !resultV1 || busy || resultBytes == null || frame.Count != 4 ||
                frame.Text("instance") != instance || frame.Number("promptId") != promptId ||
                frame.Text("sha256") != resultHash)
            {
                ToPhone(Frames.Json(new { pangdu = "resultUnavailable" }));
                return phase != 0; // An unsolicited first packet must never claim the local grant.
            }
            ToPhone(Frames.Json(new { pangdu = "resultData", instance, promptId,
                sha256 = resultHash, data = Convert.ToBase64String(resultBytes) }));
            return true;
        }

        private bool SameFolder(string path)
        {
            return String.Equals(folder.TrimEnd('\\'), path.Replace('/', '\\').TrimEnd('\\'), StringComparison.OrdinalIgnoreCase);
        }
        internal bool Phone(string text)
        {
            if (StartupFailed) return false;
            Map frame = Frames.Parse(text);
            // A field supplied by a caller cannot override the command's fixed endpoint.
            if (frame.ContainsKey("slot") && frame.Number("slot") != slot)
            {
                ToPhone(Frames.Error("MISMATCH"));
                return false;
            }
            if (frame.Text("pangdu") == "fetchResult") return FetchResult(frame);
            if (phase == 0)
            {
                // AgentHost authenticates the phone on this pipe before any application frame.
                // A lookup closes after one response and does not bind or resume the session.
                if (frame.Count == 1 && frame.Text("pangdu") == "workspace")
                {
                    // Old clients require exactly three workspace fields and four resume fields.
                    ToPhone(slot == 1 ? Frames.Json(new { pangdu = "workspace", agent = tool.Id, cwd = folder })
                        : Frames.Json(new { pangdu = "workspace", agent = tool.Id, cwd = folder, slot }));
                    return false;
                }
                // A restart shortcut is only a lookup on a previously attached, still-owned grant.
                // Never turn a stale lookup into a new session, even for the same tool and folder.
                if (!resumeChecked && frame.Text("pangdu") == "resumeProject")
                {
                    if (!ran || frame.Count != 3 || frame.Text("agent") != tool.Id ||
                        frame.Text("tag") != PhoneProof.Hash(Frames.Utf8.GetBytes(instance)))
                    {
                        ToPhone(Frames.Error("STALE_GRANT"));
                        return false;
                    }
                    resumeChecked = true;
                    ToPhone(slot == 1 ? Frames.Json(new { pangdu = "resumeProject", agent = tool.Id, cwd = folder, instance })
                        : Frames.Json(new { pangdu = "resumeProject", agent = tool.Id, cwd = folder, instance, slot }));
                    return true;
                }
                if ((resumeChecked && frame.Text("resumeInstance") != instance) ||
                    frame.Text("pangdu") != "attach" || frame.Text("agent") != tool.Id || !SameFolder(frame.Text("cwd")) ||
                    (frame.ContainsKey("resumeInstance") && (!ran || frame.Text("resumeInstance") != instance)))
                {
                    ToPhone(Frames.Error("MISMATCH")); return false;
                }
                resultV1 = Object.Equals(frame.Get("resultV1"), true);
                phase = 1; return true;
            }
            if (frame.Text("pangdu") == "stop") { ClearResult(); Terminate(); return false; }
            string method = frame.Text("method");
            Map p = frame.Child("params");
            if (frame.Text("jsonrpc") != "2.0") return false;
            if (phase == 1 && method == "initialize" && p.Number("protocolVersion") == 1 && frame.Number("id") == 1)
            {
                phase = 2;
                if (initResult != null) ToPhone(initResult);
                else if (!initialized)
                {
                    initialized = true;
                    ToTool(Frames.Json(new { jsonrpc = "2.0", id = 1, method,
                        @params = new { protocolVersion = 1, clientCapabilities = new { } } }));
                }
                return true;
            }
            if (phase == 2 && initResult != null && method == "session/new" && frame.Number("id") == 2 && SameFolder(p.Text("cwd")))
            {
                phase = 3;
                if (sessionResult != null) Attached();
                else if (!creating)
                {
                    creating = true;
                    ToTool(Frames.Json(new { jsonrpc = "2.0", id = 2, method,
                        @params = new { cwd = folder, mcpServers = new object[0] } }));
                }
                return true;
            }
            if (phase != 4) return false;
            if (method == "" && permission != null && Object.Equals(requestId, frame.Get("id")))
            {
                var decision = frame.Child("result").Child("outcome");
                string option = decision.Text("optionId");
                bool selected = decision.Text("outcome") == "selected" && choices.Contains(option);
                object response = selected ? (object)new { outcome = "selected", optionId = option } : new { outcome = "cancelled" };
                ToTool(Frames.Json(new { jsonrpc = "2.0", id = requestId, result = new { outcome = response } }));
                ClearPermission();
                Journal.Mark(SessionEvent.Resolved);
                return true;
            }
            if (p.Text("sessionId") != session) return false;
            if (method == "session/cancel")
            {
                // A matching notification can arrive just after a result or while cancellation
                // is already in flight. It must neither drop the transport nor clear a result.
                if (frame.ContainsKey("id")) return false;
                if (!busy || cancelRequested) return true;
                cancelRequested = true;
                ClearResult(); // A late end_turn after cancellation cannot publish a partial answer.
                ToTool(Frames.Json(new { jsonrpc = "2.0", method, @params = new { sessionId = session } }));
                Journal.Mark(SessionEvent.CancelRequested);
                return true;
            }
            int id = frame.Number("id");
            if (method != "session/prompt" || busy || id <= promptId) return false;
            var blocks = p.Get("prompt") as object[];
            if (blocks == null || blocks.Length != 1) return false;
            var block = blocks[0] as Map;
            string message = block.Text("text");
            if (block.Text("type") != "text" || String.IsNullOrWhiteSpace(message) || message.Length > 16000) return false;
            ClearResult();
            collecting = new StringBuilder();
            promptId = id;
            previousCount = history.Count;
            outcome = "busy";
            cancelRequested = false;
            busy = true;
            Journal.Mark(SessionEvent.Requested);
            ToTool(Frames.Json(new { jsonrpc = "2.0", id, method,
                @params = new { sessionId = session, prompt = new[] { new { type = "text", text = message } } } }));
            return true;
        }

        private void Attached()
        {
            phase = 4;
            ToPhone(sessionResult);
            if (ran && resultV1)
                ToPhone(Frames.Json(new { pangdu = "attached", resumed = true, busy, promptId, instance,
                    slot, resultV1 = true, replayCount = history.Count, previousCount, outcome }));
            else
                ToPhone(resultV1
                    ? Frames.Json(new { pangdu = "attached", resumed = ran, busy, promptId, instance, slot, resultV1 = true })
                    : Frames.Json(new { pangdu = "attached", resumed = ran, busy, promptId, instance, slot }));
            Journal.Mark(ran ? SessionEvent.Resumed : SessionEvent.Connected);
            ran = true;
            foreach (var item in history) ToPhone(item);
            if (permission != null) ToPhone(permission);
            AnnounceResult();
        }

        private void ClearPermission()
        {
            choices.Clear(); permission = null; requestId = null;
        }

        private static bool AuthenticationRequired(Map error)
        {
            // ACP AuthRequired is an integer. Never infer it from provider diagnostic prose.
            return error.Number("code") == -32000 || error.Text("message") == "ACP_LOGIN_REQUIRED";
        }

        private void FailStartup(Map frame, int waitingPhase, string fallback)
        {
            StartupFailed = true;
            Journal.Mark(SessionEvent.Unsuccessful);
            if (phase == waitingPhase)
                ToPhone(Frames.Error(AuthenticationRequired(frame.Child("error")) ? "ACP_LOGIN_REQUIRED" : fallback));
        }

        internal void Tool(string text, string cliAnswer = null)
        {
            if (StartupFailed) return;
            Map frame = Frames.Parse(text);
            if (frame.Text("jsonrpc") != "2.0" || frame.ContainsKey("pangdu")) return;
            string method = frame.Text("method");
            if (method != "" && frame.ContainsKey("error")) return;
            int id = frame.Number("id");
            if (method == "")
            {
                if (id == 1 && initialized && initResult == null)
                {
                    if (frame.ContainsKey("error") || frame.Child("result").Number("protocolVersion") != 1)
                    {
                        FailStartup(frame, 2, "ACP_INIT_FAILED");
                        return;
                    }
                    initResult = text;
                    if (phase == 2) ToPhone(text);
                }
                else if (id == 2 && creating && sessionResult == null)
                {
                    string sid = frame.Child("result").Text("sessionId");
                    if (frame.ContainsKey("error") || String.IsNullOrWhiteSpace(sid) || sid.Length > 1024)
                    {
                        FailStartup(frame, 3, "ACP_SESSION_FAILED");
                        return;
                    }
                    session = sid;
                    sessionResult = text;
                    if (phase == 3) Attached();
                }
                else if (busy && id == promptId)
                {
                    busy = false;
                    ClearPermission();
                    string reason = frame.Child("result").Text("stopReason");
                    if (frame.ContainsKey("error"))
                    {
                        var error = frame.Child("error");
                        string code = error.Text("message");
                        outcome = tool.SingleTurn && (code == "CLI_LOGIN_REQUIRED" || code == "CLI_UNAVAILABLE" ||
                            (tool.Id == "CLAUDE_CLI" && code == "CLI_SHELL_REQUIRED"))
                            ? code : "failed";
                        string message = tool.SingleTurn ? (outcome == "failed" ? "CLI_UNAVAILABLE" : outcome)
                            : AuthenticationRequired(error) ? "ACP_LOGIN_REQUIRED" : "ACP_UNAVAILABLE";
                        text = Frames.Json(new { jsonrpc = "2.0", id, error = new { code = -32003, message } });
                    }
                    else outcome = reason == "cancelled" ? "cancelled" :
                        reason == "end_turn" && !cancelRequested ? "completed" : "failed";
                    FinishResult(outcome == "completed", cliAnswer);
                    Journal.Mark(outcome == "cancelled" ? SessionEvent.Cancelled :
                        outcome == "completed" ? SessionEvent.Finished : SessionEvent.Unsuccessful);
                    if (phase == 4) ToPhone(text);
                    AnnounceResult();
                }
                return;
            }
            Map p = frame.Child("params");
            bool own = session != null && p.Text("sessionId") == session;
            if (own && method == "session/update" && !frame.ContainsKey("id"))
            {
                if (phase == 4) ToPhone(text);
                var update = p.Child("update");
                if (update.Text("sessionUpdate") == "agent_message_chunk")
                {
                    if (busy && !tool.SingleTurn)
                    {
                        var content = update.Child("content");
                        Collect(content.Text("type") == "text" ? content.Get("text") as string : null);
                    }
                    if (text.Length > 65536) return;
                    history.Enqueue(text); historyLength += text.Length;
                    while (historyLength > 65536 || history.Count > 100)
                    {
                        historyLength -= history.Dequeue().Length;
                        if (previousCount > 0) previousCount--;
                    }
                }
                return;
            }
            if (!frame.ContainsKey("id")) return;
            if (own && busy && method == "session/request_permission" && permission == null)
            {
                var entries = p.Get("options") as object[] ?? new object[0];
                foreach (Map entry in entries)
                    if (entry.Text("kind") == "allow_once" || entry.Text("kind") == "reject_once")
                        choices.Add(entry.Text("optionId"));
                choices.Remove("");
                requestId = frame["id"];
                permission = text;
                Journal.Mark(SessionEvent.Permission);
                if (phase == 4) ToPhone(text);
                return;
            }
            ToTool(Frames.Json(new { jsonrpc = "2.0", id = frame["id"], error = new { code = -32601, message = "Unavailable" } }));
        }
    }
}
