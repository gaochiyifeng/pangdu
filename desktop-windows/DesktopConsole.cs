using System;
using System.Collections.Concurrent;
using System.ComponentModel;
using System.IO;
using System.Runtime.InteropServices;
using System.Text;
using System.Threading;
using Microsoft.Win32.SafeHandles;

namespace Pangdu.Link
{
    // ConPTY belongs to the visible Windows form. Its lifetime does not depend on the SSH peer.
    // https://learn.microsoft.com/windows/console/creating-a-pseudoconsole-session
    internal sealed class DesktopConsole : IDisposable
    {
        [StructLayout(LayoutKind.Sequential)]
        private struct Size { public short Width, Height; }
        [StructLayout(LayoutKind.Sequential)]
        private struct StartInfo
        {
            public int cb;
            public IntPtr reserved, desktop, title;
            public int x, y, width, height, columns, rows, attribute, flags;
            public short show, reservedSize;
            public IntPtr reserved2, stdin, stdout, stderr, attributes;
        }
        [StructLayout(LayoutKind.Sequential)]
        private struct ProcessInfo { public IntPtr process, thread; public int processId, threadId; }

        [DllImport("kernel32.dll", SetLastError = true)]
        private static extern bool CreatePipe(out SafeFileHandle read, out SafeFileHandle write, IntPtr security, int size);
        [DllImport("kernel32.dll")]
        private static extern int CreatePseudoConsole(Size size, SafeFileHandle input, SafeFileHandle output, int flags, out IntPtr console);
        [DllImport("kernel32.dll")]
        private static extern int ResizePseudoConsole(IntPtr console, Size size);
        [DllImport("kernel32.dll")]
        private static extern void ClosePseudoConsole(IntPtr console);
        [DllImport("kernel32.dll", SetLastError = true)]
        private static extern bool InitializeProcThreadAttributeList(IntPtr list, int count, int flags, ref IntPtr size);
        [DllImport("kernel32.dll", SetLastError = true)]
        private static extern bool UpdateProcThreadAttribute(IntPtr list, int flags, IntPtr attribute, IntPtr value,
            IntPtr length, IntPtr previous, IntPtr result);
        [DllImport("kernel32.dll")]
        private static extern void DeleteProcThreadAttributeList(IntPtr list);
        [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
        private static extern bool CreateProcess(string application, StringBuilder arguments, IntPtr security,
            IntPtr threadSecurity, bool inherit, int flags, IntPtr env, string dir, ref StartInfo info, out ProcessInfo process);
        [DllImport("kernel32.dll")]
        private static extern bool CloseHandle(IntPtr handle);
        [DllImport("kernel32.dll")]
        private static extern int WaitForSingleObject(IntPtr handle, int millis);

        private IntPtr console;
        private readonly BlockingCollection<Action<TextWriter>> keyboard = new BlockingCollection<Action<TextWriter>>(16);
        private readonly object gate = new object();
        private FileStream input;
        private FileStream output;
        private volatile bool closed;
        internal bool Closed { get { return closed; } }

        internal static DesktopConsole StartPowerShell(Action<string> display)
        {
            return new DesktopConsole(Path.Combine(Environment.SystemDirectory, @"WindowsPowerShell\v1.0\powershell.exe"),
                " -NoLogo -NoProfile", display);
        }

#if TERMINAL_TESTS
        internal static DesktopConsole Fixture(string program, Action<string> display)
        {
            if (Path.GetFileName(program) != "terminal-fixture.exe") throw new InvalidDataException();
            return new DesktopConsole(program, "", display);
        }
#endif

        private static void Background(Action action)
        {
            new Thread(delegate() { try { action(); } catch (IOException) { } catch (ObjectDisposedException) { } })
                { IsBackground = true }.Start();
        }

        private DesktopConsole(string program, string flags, Action<string> display)
        {
            SafeFileHandle inServer = null, inLocal = null, outServer = null, outLocal = null;
            try
            {
                if (!CreatePipe(out inServer, out inLocal, IntPtr.Zero, 0) ||
                    !CreatePipe(out outLocal, out outServer, IntPtr.Zero, 0))
                    throw new Win32Exception();
                Marshal.ThrowExceptionForHR(CreatePseudoConsole(new Size { Width = 92, Height = 18 },
                    inServer, outServer, 0, out console));
                input = new FileStream(inLocal, FileAccess.Write, 4096, false);
                output = new FileStream(outLocal, FileAccess.Read, 4096, false);
                inLocal = outLocal = null;
                var child = Launch(program, flags);
                Background(delegate {
                    var filter = new ConsoleText();
                    try
                    {
                        using (var reader = new StreamReader(output, new UTF8Encoding(false, false), false))
                        {
                            var block = new char[2048];
                            int count;
                            while ((count = reader.Read(block, 0, block.Length)) > 0)
                            {
                                string visible = filter.Feed(new String(block, 0, count));
                                if (!closed && visible.Length > 0) display(visible);
                            }
                        }
                    }
                    finally { Dispose(); }
                });
                Background(delegate {
                    try
                    {
                        using (var writer = new StreamWriter(input, new UTF8Encoding(false)) { AutoFlush = true })
                            foreach (var stroke in keyboard.GetConsumingEnumerable())
                                if (!closed) stroke(writer);
                    }
                    finally { Dispose(); }
                });
                Background(delegate {
                    try { WaitForSingleObject(child, -1); }
                    finally { CloseHandle(child); Dispose(); }
                });
            }
            catch { Dispose(); throw; }
            finally
            {
                if (inServer != null) inServer.Dispose();
                if (outServer != null) outServer.Dispose();
                if (inLocal != null) inLocal.Dispose();
                if (outLocal != null) outLocal.Dispose();
            }
        }

        private IntPtr Launch(string path, string flags)
        {
            IntPtr bytes = IntPtr.Zero;
            InitializeProcThreadAttributeList(IntPtr.Zero, 1, 0, ref bytes);
            // Explicit null standard handles keep redirected helper streams out of the new local terminal.
            var info = new StartInfo { cb = Marshal.SizeOf(typeof(StartInfo)), attributes = Marshal.AllocHGlobal(bytes), flags = 0x100 };
            bool initialized = false;
            try
            {
                if (!InitializeProcThreadAttributeList(info.attributes, 1, 0, ref bytes))
                    throw new Win32Exception();
                initialized = true;
                if (!UpdateProcThreadAttribute(info.attributes, 0, new IntPtr(0x00020016), console,
                    new IntPtr(IntPtr.Size), IntPtr.Zero, IntPtr.Zero)) throw new Win32Exception();
                ProcessInfo result;
                if (!CreateProcess(path, new StringBuilder("\"" + path + "\"" + flags),
                    IntPtr.Zero, IntPtr.Zero, false, 0x00080000, IntPtr.Zero,
                    Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), ref info, out result))
                    throw new Win32Exception();
                CloseHandle(result.thread);
                return result.process;
            }
            finally
            {
                if (initialized) DeleteProcThreadAttributeList(info.attributes);
                Marshal.FreeHGlobal(info.attributes);
            }
        }

        internal bool Resize(int columns, int rows)
        {
            lock (gate)
                return !closed && ResizePseudoConsole(console, new Size {
                    Width = (short)Math.Min(240, Math.Max(32, columns)),
                    Height = (short)Math.Min(100, Math.Max(6, rows))
                }) == 0;
        }

        internal bool EnterLocal(string text)
        {
            lock (gate)
                return !closed && text.Length <= 4097 && keyboard.TryAdd(writer => writer.Write(text));
        }

        // Never replay an unconsumed line after the owner withdrew permission or replaced the peer.
        internal bool EnterApprovedLine(string text, Func<bool> approved, Action written)
        {
            lock (gate)
                return !closed && text.Length <= 4096 && keyboard.TryAdd(writer => {
                    if (closed || !approved()) return;
                    writer.Write(text + "\r");
                    written();
                });
        }

        public void Dispose()
        {
            lock (gate)
            {
                if (closed) return;
                closed = true;
                keyboard.CompleteAdding();
                if (console != IntPtr.Zero)
                {
                    var handle = console;
                    console = IntPtr.Zero;
                    // The output thread continues to consume the pipe while the console closes.
                    var close = new Thread(delegate() { ClosePseudoConsole(handle); });
                    close.Start();
                }
            }
        }
    }

    // Plain text only. Discard incomplete sequences across chunks, OSC window titles, links and clipboard controls.
    internal sealed class ConsoleText
    {
        private int state;
        private bool carriage;
        internal string Feed(string chunk)
        {
            var result = new StringBuilder();
            foreach (char ch in chunk)
            {
                if (state == 1)
                {
                    state = ch == '[' ? 2 : ch == ']' || ch == 'P' || ch == '_' || ch == '^' ? 3 : 0;
                    continue;
                }
                if (state == 2) { if (ch >= '@' && ch <= '~') state = 0; continue; }
                if (state == 3) { if (ch == '\a') state = 0; else if (ch == '\u001b') state = 4; continue; }
                if (state == 4) { state = ch == '\\' ? 0 : 3; continue; }
                if (ch == '\u001b') { state = 1; continue; }
                if (ch == '\r') { carriage = true; continue; }
                if (carriage && ch != '\n') result.Append('\n');
                carriage = false;
                if (ch == '\n' || ch == '\t' || (!Char.IsControl(ch) && !(ch >= '\u202a' && ch <= '\u202e') &&
                    !(ch >= '\u2066' && ch <= '\u2069'))) result.Append(ch);
            }
            return result.ToString();
        }
    }
}
