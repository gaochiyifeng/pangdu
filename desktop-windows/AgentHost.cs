using System;
using System.Collections.Concurrent;
using System.Diagnostics;
using System.IO;
using System.IO.Pipes;
using System.Runtime.InteropServices;
using System.Security.AccessControl;
using System.Security.Principal;
using System.Text;
using System.Threading;
using System.Threading.Tasks;

namespace Pangdu.Link
{
    // A local, opt-in ACP session. No TCP endpoint, no shell transport, one authenticated OS user.
    internal sealed partial class AgentHost : IDisposable
    {
        private readonly object sync = new object();
        private readonly AgentFrames protocol;
        private readonly Process child;
        private readonly string pipeName;
        private readonly PhoneTrust phoneTrust;
        private readonly string hostKey;
        private string activePhone, grantPhone;
        private volatile bool grantRevoked;
        private readonly BlockingCollection<string> prompts = new BlockingCollection<string>(64);
        private NamedPipeServerStream current;
        private Action finishPeerOutput;
        private IntPtr job;
        private volatile bool finished;
        internal SessionJournal Journal { get { return protocol.Journal; } }
        private volatile string cliNotice = "";
        internal string Status { get { return grantRevoked && !finished ? "手机已撤权 · 需停止后重开托管" : Journal.Status + cliNotice; } }
        internal bool Finished { get { return finished; } }
        internal readonly AgentProgram Program;
        internal readonly string Folder;
        internal static string PipeName { get { return PipeFor(1); } }

        internal static string PipeFor(int slot)
        {
            if (slot != 1 && slot != 2) throw new ArgumentOutOfRangeException("slot");
            return (slot == 1 ? "Pangdu.ACP.1." : "Pangdu.ACP.2.") + WindowsIdentity.GetCurrent().User.Value;
        }

        internal static int CommandSlot(string[] args)
        {
            if (args.Length != 1) return 0;
            if (args[0] == "--acp") return 1;
            if (args[0] == "--acp-2") return 2;
            return 0;
        }

        internal static string LocalFolder(string folder)
        {
            if (String.IsNullOrEmpty(folder) || folder.Length < 3 || !Char.IsLetter(folder[0]) ||
                folder[1] != ':' || folder[2] != '\\' || new DriveInfo(folder.Substring(0,3)).DriveType != DriveType.Fixed ||
                !Directory.Exists(folder)) throw new ArgumentException("请选择本机的工作目录");
            return Path.GetFullPath(folder);
        }

        // Closing the job always tears down descendant processes, including an npm shim's Node process.
        [DllImport("kernel32.dll", CharSet = CharSet.Unicode)]
        private static extern IntPtr CreateJobObject(IntPtr attributes, string name);
        [DllImport("kernel32.dll")]
        private static extern bool SetInformationJobObject(IntPtr job, int infoClass, IntPtr data, uint size);
        [DllImport("kernel32.dll")]
        private static extern bool AssignProcessToJobObject(IntPtr job, IntPtr process);
        [DllImport("kernel32.dll")]
        private static extern bool CloseHandle(IntPtr handle);

        private static IntPtr MakeJob()
        {
            const int killOnJobClose = 0x2000;
            IntPtr result = CreateJobObject(IntPtr.Zero, null);
            if (result == IntPtr.Zero) throw new IOException();
            var buffer = new byte[IntPtr.Size == 8 ? 144 : 112];
            BitConverter.GetBytes(killOnJobClose).CopyTo(buffer, 16);
            var pinned = GCHandle.Alloc(buffer, GCHandleType.Pinned);
            try
            {
                if (SetInformationJobObject(result, 9, pinned.AddrOfPinnedObject(), (uint)buffer.Length)) return result;
                CloseHandle(result);
                throw new IOException();
            }
            finally { pinned.Free(); }
        }

        // Drain both pipes even when the process is verbose. Never log or forward diagnostic text.
        private static Task<string> Drain(Stream stream, int limit)
        {
            return Task.Run(delegate {
                try
                {
                    var bytes = new byte[limit];
                    int count = 0, read;
                    while (count < limit && (read = stream.Read(bytes, count, limit - count)) > 0) count += read;
                    if (count == limit) stream.CopyTo(Stream.Null);
                    return Encoding.UTF8.GetString(bytes, 0, count);
                }
                catch (IOException) { return ""; }
                catch (ObjectDisposedException) { return ""; }
            });
        }

        // Called only from the explicit desktop grant, never from startup or the SSH inventory.
        internal static bool CheckSelectedProgram(AgentProgram program)
        {
            if (program.TerminalOnly) return false;
            if (!program.CheckHelp) return true;
            using (var process = new Process { StartInfo = program.HelpParameters() })
            {
                IntPtr probe = MakeJob();
                try
                {
                    if (!process.Start()) return false;
                    if (!AssignProcessToJobObject(probe, process.Handle))
                    {
                        process.Kill();
                        return false;
                    }
                    process.StandardInput.Close();
                    var output = Drain(process.StandardOutput.BaseStream, 65536);
                    var errors = Drain(process.StandardError.BaseStream, 65536);
                    // Some Windows tools (including agy) print valid help to stderr.
                    return process.WaitForExit(5000) && process.ExitCode == 0 &&
                        Task.WaitAll(new Task[] { output, errors }, 1000) &&
                        program.SupportsHelp(output.Result + "\n" + errors.Result);
                }
                finally { CloseHandle(probe); }
            }
        }

        internal AgentHost(AgentProgram program, string folder, string name, bool saveAnswers = false)
            : this(program, folder, name, saveAnswers, null, null) { }

        internal AgentHost(AgentProgram program, string folder, string name, bool saveAnswers,
            PhoneTrust trust, string hostFingerprint, int slot = 1)
        {
            // Only the isolated test pipes support the old raw ACP fixtures. Never downgrade the
            // user-scoped production endpoint if the host identity or store is unavailable.
            bool fixture = name.StartsWith("Pangdu.Test.", StringComparison.Ordinal) ||
                name.StartsWith("Pangdu.Fixture.", StringComparison.Ordinal);
            if ((!fixture && name != PipeFor(slot)) ||
                (trust == null ? hostFingerprint != null || !fixture : !PhoneProof.ValidHost(hostFingerprint)))
                throw new ArgumentException("请先核对电脑指纹并配对手机。");
            phoneTrust = trust;
            if (program.TerminalOnly) throw new InvalidOperationException("此入口仅能在本机终端使用。");
            if (program.SingleTurn) cliNotice = " · 登录未核实";
            hostKey = hostFingerprint;
            folder = LocalFolder(folder);
            pipeName = name;
            Program = program;
            Folder = folder;
            protocol = new AgentFrames(program, folder, slot);
            protocol.ToTool = delegate(string text) { if (!prompts.TryAdd(text)) throw new IOException(); };
            protocol.Terminate = Dispose;
            if (program.SingleTurn)
            {
                current = OpenPipe();
                if (saveAnswers)
                {
                    if (!CanSaveReport(folder)) { current.Dispose(); throw new IOException(); }
                    reportsFolder = folder;
                }
                protocol.ToTool = line => CliFrame(program, folder, line);
                Journal.Mark(SessionEvent.Started);
                Run(AcceptPeers, true);
                return;
            }
            child = new Process { StartInfo = program.LaunchParameters(folder) };
            try
            {
                current = OpenPipe();
                job = MakeJob();
                if (!child.Start() || !AssignProcessToJobObject(job, child.Handle)) throw new IOException();
                Journal.Mark(SessionEvent.Started);
                var stdin = child.StandardInput.BaseStream;
                var stdout = child.StandardOutput.BaseStream;
                var stderr = child.StandardError.BaseStream;
                Run(delegate { stderr.CopyTo(Stream.Null); }, false);
                Run(delegate {
                    var writer = new StreamWriter(stdin, Frames.Utf8) { NewLine = "\n", AutoFlush = true };
                    foreach (var line in prompts.GetConsumingEnumerable()) writer.WriteLine(line);
                }, true);
                Run(delegate {
                    var reader = new StreamReader(stdout, Frames.Utf8, false);
                    string line;
                    while ((line = Frames.Read(reader, 1048576)) != null)
                    {
                        if (line.Length == 0) continue;
                        Action flush;
                        lock (sync)
                        {
                            protocol.Tool(line);
                            if (!protocol.StartupFailed) continue;
                            flush = finishPeerOutput;
                        }
                        // Let the writer send the fixed failure frame before this thread disposes
                        // the job and pipe. Never wait for a slow or detached peer under sync.
                        if (flush != null) flush();
                        return;
                    }
                }, true);
                Run(AcceptPeers, true);
            }
            catch { Dispose(); throw; }
        }

        private NamedPipeServerStream OpenPipe()
        {
            var security = new PipeSecurity();
            security.SetAccessRuleProtection(true, false);
            security.AddAccessRule(new PipeAccessRule(new SecurityIdentifier(WellKnownSidType.NetworkSid, null),
                PipeAccessRights.FullControl, AccessControlType.Deny));
            security.AddAccessRule(new PipeAccessRule(WindowsIdentity.GetCurrent().User, PipeAccessRights.FullControl,
                AccessControlType.Allow));
            IOException last = null;
            for (int attempt = 0; attempt < 30; attempt++)
            {
                try
                {
                    return new NamedPipeServerStream(pipeName, PipeDirection.InOut, 1, PipeTransmissionMode.Byte,
                        PipeOptions.Asynchronous, 65536, 65536, security);
                }
                catch (IOException ex)
                {
                    last = ex;
                    if (attempt == 29) throw;
                    Thread.Sleep(25);
                }
            }
            throw last;
        }

        private void Run(Action work, bool terminate)
        {
            var thread = new Thread(delegate() {
                try { work(); }
                catch (Exception) { /* End only this task or the owned session, never log prompts. */ }
                finally { if (terminate) Dispose(); }
            }) { IsBackground = true };
            thread.Start();
        }

        private void AcceptPeers()
        {
            if (phoneTrust == null) { Listen(); return; }
            PhoneTrust.Revoked += RevokePhone;
            try
            {
                // The account can have more than one local assistant process. Check the record
                // even while disconnected or idle, not just when this process raises an event.
                using (var watch = new Timer(delegate {
                    lock (sync)
                    {
                        if (!finished && !grantRevoked && grantPhone != null) StillPaired(grantPhone);
                    }
                }, null, 1000, 1000)) Listen();
            }
            finally { PhoneTrust.Revoked -= RevokePhone; }
        }

        private void RevokePhone(string id)
        {
            lock (sync)
            {
                if (id == grantPhone) grantRevoked = true;
                if (id != activePhone) return;
                activePhone = null;
                if (current != null) current.Dispose();
            }
        }

        // Called with sync held. A removed record invalidates this grant even after re-pairing.
        private bool StillPaired(string id)
        {
            if (id == null || grantRevoked || (grantPhone != null && id != grantPhone)) return false;
            try { if (phoneTrust.Has(id, hostKey)) return true; }
            catch (Exception) { /* An unreadable trust record is not authorization. */ }
            RevokePhone(id);
            return false;
        }

        private bool Authenticate(NamedPipeServerStream pipe)
        {
            using (var deadline = new Timer(delegate {
                lock (sync) if (current == pipe && activePhone == null) pipe.Dispose();
            }, null, 30000, Timeout.Infinite))
            {
                string nonce = PhoneProof.RandomCode();
                PhoneProof.Write(pipe, nonce);
                string proof = PhoneProof.Respond(false, nonce, PhoneProof.Read(pipe, 2048), hostKey, phoneTrust);
                lock (sync)
                {
                    if (!finished && proof.StartsWith("OK ", StringComparison.Ordinal) && StillPaired(proof.Substring(3)))
                        activePhone = proof.Substring(3);
                    PhoneProof.Write(pipe, activePhone == null ? "DENIED" : proof);
                    return activePhone != null;
                }
            }
        }

        private void Listen()
        {
            while (!finished)
            {
                NamedPipeServerStream pipe;
                lock (sync)
                {
                    if (finished || protocol.StartupFailed) return;
                    pipe = current ?? (current = OpenPipe());
                }
                using (pipe)
                {
                    pipe.WaitForConnection();
                    var output = new BlockingCollection<string>(200);
                    var writer = new StreamWriter(pipe, Frames.Utf8) { AutoFlush = true, NewLine = "\n" };
                    var reader = new StreamReader(pipe, Frames.Utf8, false);
                    var done = new ManualResetEventSlim();
                    Run(delegate {
                        try { foreach (var line in output.GetConsumingEnumerable()) writer.WriteLine(line); }
                        finally { done.Set(); pipe.Dispose(); }
                    }, false);
                    try
                    {
                        if (phoneTrust != null && !Authenticate(pipe)) continue;
                        lock (sync)
                        {
                            protocol.ToPhone = delegate(string message) { if (!output.TryAdd(message)) pipe.Dispose(); };
                            finishPeerOutput = delegate { output.CompleteAdding(); done.Wait(1000); };
                        }
                        string line;
                        while (!finished && (line = Frames.Read(reader, 131072)) != null)
                        {
                            lock (sync)
                            {
                                if (phoneTrust != null && !StillPaired(activePhone)) break;
                                if (!protocol.Phone(line)) break;
                                // A bad tool, directory or resume token must not claim a fresh grant.
                                if (grantPhone == null) grantPhone = activePhone;
                            }
                        }
                    }
                    catch (Exception) { /* Disconnect a malformed peer, preserving the locally owned session. */ }
                    finally
                    {
                        lock (sync)
                        {
                            protocol.ToPhone = delegate {};
                            finishPeerOutput = null;
                            protocol.Detach();
                            activePhone = null;
                            current = null;
                        }
                        output.CompleteAdding();
                        done.Wait(500);
                    }
                }
            }
        }

        internal static int Forward(string name, Stream input, Stream output)
        {
            var writer = new StreamWriter(output, Frames.Utf8) { AutoFlush = true, NewLine = "\n" };
            try
            {
                using (var client = new NamedPipeClientStream(".", name, PipeDirection.InOut, PipeOptions.Asynchronous,
                    TokenImpersonationLevel.Identification))
                {
                    client.Connect(2500);
                    var worker = new Thread(delegate() {
                        try
                        {
                            var fromPhone = new StreamReader(input, Frames.Utf8, true);
                            var toDesktop = new StreamWriter(client, Frames.Utf8) { AutoFlush = true, NewLine = "\n" };
                            string line;
                            while ((line = Frames.Read(fromPhone, 131072)) != null) toDesktop.WriteLine(line);
                        }
                        catch (Exception) { }
                        finally { client.Dispose(); }
                    }) { IsBackground = true };
                    worker.Start();
                    var toPhone = new StreamReader(client, Frames.Utf8, false);
                    string text;
                    while ((text = Frames.Read(toPhone, 1048576)) != null) writer.WriteLine(text);
                }
                return 0;
            }
            catch (TimeoutException) { writer.WriteLine(Frames.Error("NOT_READY")); return 1; }
            catch (UnauthorizedAccessException) { writer.WriteLine(Frames.Error("NOT_READY")); return 1; }
            catch (ObjectDisposedException) { return 0; }
            catch (IOException) { return 1; }
        }

        public void Dispose()
        {
            lock (sync)
            {
                if (finished) return;
                Journal.Mark(SessionEvent.Stopped);
                finished = true;
                prompts.CompleteAdding();
                if (current != null) current.Dispose();
                if (cliTurn != null) cliTurn.Abort();
                if (child == null) return;
                if (job != IntPtr.Zero) CloseHandle(job);
                try { if (!child.HasExited) child.Kill(); }
                catch (InvalidOperationException) { }
                catch (System.ComponentModel.Win32Exception) { }
                child.Dispose();
            }
        }
    }
}
