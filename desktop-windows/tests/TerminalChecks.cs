using System;
using System.IO;
using System.IO.Pipes;
using System.Threading;
using System.Threading.Tasks;
using System.Drawing;
using System.Drawing.Imaging;

namespace Pangdu.Link
{
    internal static class TerminalChecks
    {
        private static int passed;
        private static void Check(bool ok, string message)
        {
            if (!ok) throw new Exception("Terminal test failed: " + message);
            passed++;
        }

        private static string Next(StreamReader reader, string type)
        {
            var task = Task.Run(delegate {
                string line;
                while ((line = reader.ReadLine()) != null) if (line.Length > 0) return line;
                return null;
            });
            Check(task.Wait(4000) && task.Result != null && Frames.Parse(task.Result).Text("type") == type, "Expected " + type);
            return task.Result;
        }

        private static string Control(StreamReader reader, string type)
        {
            var task = Task.Run(delegate {
                string line;
                while ((line = reader.ReadLine()) != null)
                    if (line.Length != 0 && Frames.Parse(line).Text("type") != "output") return line;
                return null;
            });
            Check(task.Wait(5000) && task.Result != null && Frames.Parse(task.Result).Text("type") == type,
                "Expected control " + type);
            return task.Result;
        }

        private sealed class SilentTransport : MemoryStream
        {
            internal readonly ManualResetEventSlim Paused = new ManualResetEventSlim(false);
            internal readonly ManualResetEventSlim Done = new ManualResetEventSlim(false);
            public override int Read(byte[] buffer, int offset, int count)
            {
                if (Paused.Wait(150)) { Done.Wait(8000); return 0; }
                buffer[offset] = 10;
                return 1;
            }
        }

        private static void CheckLostNetwork(TerminalView view, DesktopConsole console, string name)
        {
            using (var output = new MemoryStream())
            using (var phone = new SilentTransport())
            {
                var relay = Task.Run(() => TerminalView.Watch(name, output, phone, 1100));
                try
                {
                    Check(SpinWait.SpinUntil(() => view.Challenge != null, 4000), "Bridge challenge");
                    Check(view.Decide(view.Challenge, true, false), "Bridge consent");
                    Check(!SpinWait.SpinUntil(() => !view.Sharing, 1400) && !view.CanInput, "Heartbeat keeps view open");
                    phone.Paused.Set();
                    Check(SpinWait.SpinUntil(() => !view.Sharing, 5000), "Silent transport released");
                    Check(relay.Wait(3000) && !console.Closed, "SSH interruption does not end console");
                }
                finally { phone.Done.Set(); }
            }
        }

        private static void CheckInput(TerminalView view, DesktopConsole console, string name)
        {
            string previousPeer = null, original = null, oldGrant = null;
            for (int step = 0; step < 7; ++step)
            {
                using (var connection = new NamedPipeClientStream(".", name, PipeDirection.InOut, PipeOptions.Asynchronous))
                {
                    connection.Connect(4000);
                    var reader = new StreamReader(connection, Frames.Utf8);
                    var writer = new StreamWriter(connection, Frames.Utf8) { AutoFlush = true, NewLine = "\n" };
                    var challenge = Frames.Parse(Next(reader, "confirm"));
                    string code = challenge.Text("code"), session = challenge.Text("session"), peer = challenge.Text("peer");
                    Check(session.Length == 32 && session.StartsWith(view.SessionLabel) &&
                        (original == null || original == session), "Same running console");
                    Check(peer.Length == 32 && peer != previousPeer, "Unique connection");
                    previousPeer = peer; original = session;
                    Check(view.Decide(code, true, step == 2), "Fresh local view consent");
                    Check(Frames.Parse(Next(reader, "attached")).Text("peer") == peer, "Confirmed peer");
                    Check(view.Sharing && !view.CanInput && !view.DecideInput(null, console), "Read-only on every attach");
                    if (step == 0)
                    {
                        writer.WriteLine(Frames.Json(new { type = "line", session, peer, grant = "not-approved", seq = 1, text = "fixture-peer" }));
                        Control(reader, "error");
                        Check(!view.Latest(4096).Contains("PEER_OK_"), "Before consent ignored");
                        continue;
                    }
                    if (step == 2)
                    {
                        string output = Frames.Parse(Next(reader, "output")).Text("text");
                        Check(output.Contains("PEER_OK_1"), "Explicit history includes previous output");
                    }
                    var ask = Frames.Json(new { type = "request-input", session, peer });
                    writer.WriteLine(ask);
                    Check(SpinWait.SpinUntil(() => view.InputRequest != null, 2500), "Phone request");
                    var request = view.InputRequest;
                    Check(!view.DecideInput("wrong", console), "Wrong desktop request");
                    if (step == 1)
                    {
                        view.RevokeInput();
                        Control(reader, "readonly");
                        Check(!view.DecideInput(request, console) && view.Sharing && !view.CanInput, "Refusal stays read-only");
                        writer.WriteLine(ask);
                        Check(SpinWait.SpinUntil(() => view.InputRequest != null, 2500), "Second request");
                        Check(request != view.InputRequest && !view.DecideInput(request, console), "Stale request");
                        request = view.InputRequest;
                    }
                    Check(view.DecideInput(request, console) && !view.DecideInput(request, console), "Separate one-time approval");
                    var granted = Frames.Parse(Control(reader, "input-granted"));
                    string grant = granted.Text("grant");
                    Check(granted.Text("peer") == peer && grant.Length == 32 && grant != oldGrant, "Grant bound to current peer");
                    string valid = Frames.Json(new { type = "line", session, peer, grant, seq = 1, text = "fixture-peer" });
                    if (step == 1 || step == 2)
                    {
                        writer.WriteLine(valid);
                        Check(Frames.Parse(Control(reader, "ack")).Number("seq") == 1, "Acknowledged after write");
                        Check(SpinWait.SpinUntil(() => view.Latest(4096).Contains("PEER_OK_" + step), 5000), "Echo on original process");
                        if (step == 1) { oldGrant = grant; continue; }
                        writer.WriteLine(valid); // Reject a duplicate sequence.
                    }
                    else if (step == 3)
                    {
                        view.RevokeInput();
                        Control(reader, "readonly");
                        Check(!view.CanInput && view.Sharing, "Revoke without stopping view");
                        writer.WriteLine(valid);
                    }
                    else if (step == 4) writer.WriteLine(valid.Replace(grant, oldGrant));
                    else if (step == 5) writer.WriteLine(valid.Replace(session, oldGrant));
                    else writer.WriteLine(Frames.Json(new { type = "line", session, peer, grant, seq = 1, text = "fixture-peer\rfixture-peer" }));
                    Control(reader, "error");
                    Check(!view.CanInput, "Invalid line closed this input grant");
                }
            }
            Check(SpinWait.SpinUntil(() => !view.Sharing, 4000) && !console.Closed, "Still running after disconnect");
            Check(!view.Latest(4096).Contains("PEER_OK_3"), "No command replay");
        }

        internal static void Test(string folder)
        {
            var parser = new ConsoleText();
            Check(parser.Feed("\u001b[32mHi\u001b[0m") == "Hi", "ANSI text");
            Check(parser.Feed("A\u001b]52;hidden") == "A" && parser.Feed("secret\aB") == "B", "OSC text");
            Check(parser.Feed("\r\n\u202eOK") == "\nOK", "Controls");
            string name = "Pangdu.Fixture.Terminal." + Guid.NewGuid().ToString("N");
            using (var view = new TerminalView(name))
            using (var console = DesktopConsole.Fixture(Path.Combine(folder, "terminal-fixture.exe"), view.Append))
            {
                Check(SpinWait.SpinUntil(() => view.Latest(3000).Contains("PANGDU_FIXTURE_READY"), 7000), "ConPTY fixture output");
                Check(console.Resize(82, 22), "ConPTY resize");
                // A real console may redraw on resize. Use a unique marker that never belongs to its screen.
                view.Append("private-before-consent");
                Check(!view.Sharing && !view.Decide(null, true, true), "No grant without pending request");
                for (int step = 0; step < 3; step++)
                {
                    using (var peer = new NamedPipeClientStream(".", name, PipeDirection.In, PipeOptions.Asynchronous))
                    {
                        peer.Connect(3000);
                        var reader = new StreamReader(peer, Frames.Utf8);
                        string code = Frames.Parse(Next(reader, "confirm")).Text("code");
                        Check(!peer.CanWrite, "Read-only viewer");
                        Check(!view.Sharing && code.Length == 6 && view.Challenge == code, "Confirmation code");
                        Check(!view.Decide("invalid", true, true), "Wrong code");
                        Check(view.Decide(code, step != 0, step == 2), "Local decision");
                        Check(!view.Decide(code, true, true), "Grant cannot replay");
                        if (step == 0)
                        {
                            Check(Frames.Parse(Next(reader, "error")).Text("code") == "DENIED", "Deny");
                            continue;
                        }
                        Next(reader, "attached");
                        if (step == 1)
                        {
                            Check(console.EnterLocal("fixture-local\r"), "Local input");
                            string combined = "";
                            for (int i = 0; i < 8 && !combined.Contains("本机回显_OK"); ++i)
                                combined += Frames.Parse(Next(reader, "output")).Text("text");
                            Check(combined.Contains("本机回显_OK") && !combined.Contains("private-before-consent"), "No default history");
                            view.Revoke();
                            Check(Frames.Parse(Next(reader, "error")).Text("code") == "REVOKED", "Revoke");
                        }
                        else
                        {
                            string restored = Frames.Parse(Next(reader, "output")).Text("text");
                            Check(restored.Contains("private-before-consent") && restored.Contains("本机回显_OK"), "Explicit replay");
                        }
                    }
                }
                Check(SpinWait.SpinUntil(() => !view.Sharing, 4000) && !console.Closed, "Disconnect preserves local process");
                CheckLostNetwork(view, console, name);
                CheckInput(view, console, name);
                view.Append(new string('x', 1048600));
                Check(view.Latest(1500000).Length == 1048576, "Bounded history");
                view.Clear();
                Check(view.Latest(512) == "" && !view.Sharing, "Clear and revoke");
                console.Dispose();
                Check(console.Closed, "Local exit");
            }
            using (var window = new TerminalWindow())
            using (var bitmap = new Bitmap(window.Width, window.Height))
            {
                Check(window.LiveConsole == null && window.Summary == "未启动", "Opening a window alone is not a live terminal");
                GC.KeepAlive(window.Handle);
                foreach (System.Windows.Forms.Control control in window.Controls) GC.KeepAlive(control.Handle);
                window.DrawToBitmap(bitmap, new Rectangle(0, 0, window.Width, window.Height));
                bitmap.Save(Path.Combine(folder, "terminal.png"), ImageFormat.Png);
            }
            Console.WriteLine("ConPTY PASS: {0} checks (local fixture only, no shell or SSH)", passed);
        }

    }
}
