using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.IO.Pipes;
using System.Security.AccessControl;
using System.Security.Cryptography;
using System.Security.Principal;
using System.Text;
using System.Threading;

namespace Pangdu.Link
{
    // One local ConPTY, one attached peer. A new peer must obtain both approvals again.
    internal sealed class TerminalView : IDisposable
    {
        private const int Limit = 1024 * 1024;
        private readonly object gate = new object();
        private readonly StringBuilder recent = new StringBuilder();
        private readonly string name;
        private readonly string session = Guid.NewGuid().ToString("N");
        private readonly Queue<string> notices = new Queue<string>();
        private string peer, request, grant;
        private int nextLine;
        private bool writing;
        private Stopwatch inputTime;
        private DesktopConsole target;
        internal string InputRequest { get { lock (gate) return request; } }
        internal bool CanInput { get { lock (gate) return grant != null; } }
        internal string SessionLabel { get { return session.Substring(0, 8); } }
        private NamedPipeServerStream current;
        private bool stopped, sharing;
        private string challenge, error;
        private Stopwatch challengeTime;
        private long offset;
        internal static string Name { get { return "Pangdu.View.1." + WindowsIdentity.GetCurrent().User.Value; } }
        internal string Challenge { get { lock (gate) return challenge; } }
        internal bool Sharing { get { lock (gate) return sharing; } }
        internal bool Stopped { get { lock (gate) return stopped; } }

        internal TerminalView(string pipeName)
        {
            name = pipeName;
            current = CreatePipe();
            new Thread(Listen) { IsBackground = true }.Start();
        }

        private NamedPipeServerStream CreatePipe()
        {
            var security = new PipeSecurity();
            security.SetAccessRuleProtection(true, false);
            security.AddAccessRule(new PipeAccessRule(new SecurityIdentifier(WellKnownSidType.NetworkSid, null),
                PipeAccessRights.FullControl, AccessControlType.Deny));
            security.AddAccessRule(new PipeAccessRule(WindowsIdentity.GetCurrent().User,
                PipeAccessRights.FullControl, AccessControlType.Allow));
            return new NamedPipeServerStream(name, PipeDirection.InOut, 1, PipeTransmissionMode.Byte,
                PipeOptions.Asynchronous, 32768, 65536, security);
        }

        private static string NewCode()
        {
            byte[] bytes = new byte[4];
            using (var random = RandomNumberGenerator.Create()) random.GetBytes(bytes);
            return (100000 + (BitConverter.ToUInt32(bytes, 0) % 900000)).ToString(System.Globalization.CultureInfo.InvariantCulture);
        }

        internal void Append(string text)
        {
            lock (gate)
            {
                if (stopped) return;
                recent.Append(text);
                offset += text.Length;
                if (recent.Length > Limit)
                {
                    int discard = recent.Length - Limit;
                    if (Char.IsLowSurrogate(recent[discard])) discard++;
                    recent.Remove(0, discard);
                }
            }
        }

        internal string Latest(int limit)
        {
            lock (gate)
            {
                int first = Math.Max(0, recent.Length - limit);
                if (first < recent.Length && Char.IsLowSurrogate(recent[first])) first++;
                return recent.ToString(first, recent.Length - first);
            }
        }
        internal long Position { get { lock (gate) return offset; } }

        private long from;
        internal bool Decide(string expected, bool allow, bool history)
        {
            lock (gate)
            {
                if (String.IsNullOrEmpty(expected) || expected != challenge || stopped || error != null ||
                    challengeTime == null || challengeTime.Elapsed.TotalSeconds >= 60) return false;
                challenge = null;
                if (allow)
                {
                    sharing = true;
                    from = history ? offset - recent.Length : offset;
                }
                else error = "DENIED";
                return true;
            }
        }

        internal void Revoke()
        {
            lock (gate)
            {
                if (sharing || challenge != null) error = "REVOKED";
                sharing = false;
                challenge = null;
                DropInput();
                notices.Clear();
            }
        }

        internal void Clear()
        {
            lock (gate) { Revoke(); recent.Clear(); offset++; }
        }

        // Only the visible desktop window holds the console and can supply this second approval.
        internal bool DecideInput(string expected, DesktopConsole console)
        {
            lock (gate)
            {
                if (stopped || !sharing || error != null || expected == null || expected != request ||
                    inputTime.Elapsed.TotalSeconds >= 60 || console == null || console.Closed) return false;
                request = null;
                target = console;
                grant = Guid.NewGuid().ToString("N");
                nextLine = 1;
                inputTime.Restart();
                notices.Enqueue(Frames.Json(new { type = "input-granted", session, peer, grant }));
                return true;
            }
        }

        private void DropInput()
        {
            grant = request = null;
            target = null;
            writing = false;
            inputTime = null;
        }

        internal void RevokeInput()
        {
            lock (gate)
            {
                if (request == null && grant == null) return;
                DropInput();
                notices.Clear();
                notices.Enqueue(Frames.Json(new { type = "readonly", session, peer }));
            }
        }

        private static bool ValidLine(string text)
        {
            if (text.Length > 4096) return false;
            foreach (char c in text)
                if (Char.IsControl(c) || c == '\u2028' || c == '\u2029' ||
                    Char.GetUnicodeCategory(c) == System.Globalization.UnicodeCategory.Format) return false;
            Frames.Utf8.GetByteCount(text);
            return true;
        }

        private bool Receive(NamedPipeServerStream pipe, string line)
        {
            var frame = Frames.Parse(line);
            lock (gate)
            {
                if (stopped || current != pipe || !sharing || error != null ||
                    frame.Text("session") != session || frame.Text("peer") != peer) return false;
                if (frame.Text("type") == "request-input" && grant == null && request == null)
                {
                    request = Guid.NewGuid().ToString("N");
                    inputTime = Stopwatch.StartNew();
                    return true;
                }
                var permission = frame.Text("grant");
                var text = frame.Get("text") as string;
                var seq = frame.Number("seq");
                if (frame.Text("type") != "line" || grant == null || grant != permission || writing ||
                    seq != nextLine || inputTime.Elapsed.TotalMinutes >= 5 || text == null || !ValidLine(text)) return false;
                writing = true;
                Func<bool> valid = delegate {
                    lock (gate)
                        return !stopped && current == pipe && pipe.IsConnected && sharing && error == null &&
                            grant == permission && writing && nextLine == seq && inputTime.Elapsed.TotalMinutes < 5;
                };
                return target.EnterApprovedLine(text, valid, delegate {
                    lock (gate)
                    {
                        if (!valid()) return;
                        writing = false;
                        ++nextLine;
                        inputTime.Restart();
                        notices.Enqueue(Frames.Json(new { type = "ack", session, peer, seq }));
                    }
                });
            }
        }

        private void ReadPeer(NamedPipeServerStream pipe)
        {
            try
            {
                var reader = new StreamReader(pipe, Frames.Utf8, false);
                string line;
                while ((line = Frames.Read(reader, 32768)) != null)
                    if (!Receive(pipe, line)) break;
            }
            catch (Exception) { /* malformed input or a disconnected peer */ }
            finally
            {
                lock (gate)
                    if (pipe == current && error == null) Revoke();
            }
        }

        private void Listen()
        {
            try
            {
                while (!Stopped)
                {
                    NamedPipeServerStream pipe;
                    lock (gate)
                    {
                        if (stopped) return;
                        pipe = current ?? (current = CreatePipe());
                    }
                    try
                    {
                        pipe.WaitForConnection();
                        var writer = new StreamWriter(pipe, Frames.Utf8) { NewLine = "\n", AutoFlush = true };
                        string code = NewCode();
                        lock (gate)
                        {
                            if (stopped) return;
                            error = null;
                            peer = Guid.NewGuid().ToString("N");
                            challenge = code;
                            challengeTime = Stopwatch.StartNew();
                        }
                        writer.WriteLine(Frames.Json(new { type = "confirm", session, peer, code }));
                        new Thread(delegate() { ReadPeer(pipe); }) { IsBackground = true }.Start();
                        var heartbeat = Stopwatch.StartNew();
                        bool attached = false;
                        while (!Stopped)
                        {
                            string chunk = null;
                            string failure;
                            lock (gate)
                            {
                                if (!sharing && challengeTime.Elapsed.TotalSeconds >= 60 && error == null)
                                {
                                    challenge = null;
                                    error = "TIMEOUT";
                                }
                                failure = error;
                                if (sharing && failure == null)
                                {
                                    if (inputTime != null && inputTime.Elapsed.TotalSeconds >= (request != null ? 60 : 300))
                                        RevokeInput();
                                    if (!attached) { chunk = Frames.Json(new { type = "attached", session, peer }); attached = true; }
                                    else if (notices.Count != 0) chunk = notices.Dequeue();
                                    else if (offset > from)
                                    {
                                        int start = (int)Math.Max(0L, recent.Length - (offset - from));
                                        int length = Math.Min(8192, recent.Length - start);
                                        if (length > 0 && Char.IsHighSurrogate(recent[start+length-1])) length--;
                                        if (length > 0)
                                        {
                                            var text = recent.ToString(start, length);
                                            chunk = Frames.Json(new { type = "output", text });
                                            from = offset - recent.Length + start + length;
                                        }
                                    }
                                }
                            }
                            if (failure != null)
                            {
                                writer.WriteLine(Frames.Json(new { type = "error", code = failure }));
                                break;
                            }
                            if (chunk != null) { writer.WriteLine(chunk); heartbeat.Restart(); }
                            else
                            {
                                if (heartbeat.ElapsedMilliseconds > 900)
                                {
                                    // Blank lines let a disconnected pipe terminate without sending console data.
                                    writer.WriteLine("");
                                    heartbeat.Restart();
                                }
                                Thread.Sleep(60);
                            }
                        }
                    }
                    catch (IOException) { }
                    catch (ObjectDisposedException) { }
                    finally
                    {
                        lock (gate) { Revoke(); current = null; challengeTime = null; peer = null; }
                        pipe.Dispose();
                    }
                }
            }
            catch (Exception) { Dispose(); }
        }

        internal static int Watch(string name, Stream stdout, Stream stdin = null, int timeoutMs = 15000)
        {
            var writer = new StreamWriter(stdout, Frames.Utf8) { NewLine = "\n", AutoFlush = true };
            try
            {
                using (var connection = new NamedPipeClientStream(".", name, stdin == null ? PipeDirection.In : PipeDirection.InOut, PipeOptions.Asynchronous,
                    TokenImpersonationLevel.Identification))
                {
                    connection.Connect(2200);
                    // SSH can stay open after a mobile network disappears. Drop this attachment, not the console.
                    using (var heartbeat = stdin == null ? null : new Timer(_ => connection.Dispose(), null, timeoutMs, Timeout.Infinite))
                    {
                        if (stdin != null)
                            new Thread(delegate() {
                                try
                                {
                                    var input = new StreamReader(stdin, Frames.Utf8, false);
                                    var upstream = new StreamWriter(connection, Frames.Utf8) { NewLine = "\n", AutoFlush = true };
                                    string line;
                                    while ((line = Frames.Read(input, 32768)) != null)
                                    {
                                        heartbeat.Change(timeoutMs, Timeout.Infinite);
                                        if (line.Length != 0) upstream.WriteLine(line);
                                    }
                                }
                                catch (Exception) { }
                                finally { connection.Dispose(); }
                            }) { IsBackground = true }.Start();
                        var reader = new StreamReader(connection, Frames.Utf8);
                        string frame;
                        while ((frame = Frames.Read(reader, 65536)) != null) writer.WriteLine(frame);
                    }
                }
                return 0;
            }
            catch (TimeoutException) { writer.WriteLine(Frames.Json(new { type = "error", code = "NOT_READY" })); return 1; }
            catch (UnauthorizedAccessException) { writer.WriteLine(Frames.Json(new { type = "error", code = "NOT_READY" })); return 1; }
            catch (IOException) { return 1; }
            catch (ObjectDisposedException) { return 1; }
        }

        public void Dispose()
        {
            lock (gate)
            {
                if (stopped) return;
                stopped = true;
                Revoke();
                recent.Clear();
                if (current != null) current.Dispose();
            }
        }
    }
}
