using System;
using System.Linq;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text;
using System.Text.RegularExpressions;

namespace Pangdu.Link
{
    // No listener, TXT record, user name or login grant. Only this local DNS-SD service is registered.
    internal sealed class LanDiscovery : IDisposable
    {
        internal const string Type = "_pangdu-link._tcp";
        private const uint Pending = 9506;
        private static readonly Completion Callback = Complete;

        internal static string Label(string fingerprint)
        {
            if (String.IsNullOrEmpty(fingerprint) || !Regex.IsMatch(fingerprint, @"\ASHA256:[A-Za-z0-9+/]{43}\z"))
                throw new FormatException("请先在电脑上启用 OpenSSH 并核对主机指纹。");
            using (var sha = SHA256.Create())
            {
                var bytes = sha.ComputeHash(Encoding.ASCII.GetBytes("pangdu-pc-v1|" + fingerprint));
                return "pd-" + BitConverter.ToString(bytes, 0, 12).Replace("-", "").ToLowerInvariant();
            }
        }

        internal static bool LocalAddress(IPAddress address)
        {
            if (address == null || IPAddress.IsLoopback(address)) return false;
            var bytes = address.GetAddressBytes();
            if (address.AddressFamily == AddressFamily.InterNetwork)
                return bytes[0] == 10 || (bytes[0] == 172 && bytes[1] >= 16 && bytes[1] <= 31) ||
                    (bytes[0] == 192 && bytes[1] == 168);
            return address.AddressFamily == AddressFamily.InterNetworkV6 &&
                (bytes[0] == 252 || bytes[0] == 253 || (bytes[0] >= 32 && bytes[0] < 64));
        }

        internal enum Phase { Off, Starting, Published, Stopping, StopFailed, Failed }
        private readonly object sync = new object();
        private readonly Action<Phase> changed;
        private Phase phase;
        private bool stopRequested;
        private Request request;
        private GCHandle owner;

        internal LanDiscovery(Action<Phase> update) { changed = update; }
        internal Phase State { get { lock (sync) return phase; } }

        internal void Start(string fingerprint, string host, ushort port)
        {
            string label = Label(fingerprint);
            IPAddress chosen;
            if (port == 0 || !IPAddress.TryParse(host, out chosen) || !LocalAddress(chosen))
                throw new FormatException("请选择本机局域网 IP 地址，并核对 SSH 端口。");
            foreach (var adapter in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (adapter.OperationalStatus != OperationalStatus.Up || !adapter.SupportsMulticast ||
                    (adapter.NetworkInterfaceType != NetworkInterfaceType.Wireless80211 &&
                     adapter.NetworkInterfaceType != NetworkInterfaceType.Ethernet)) continue;
                var properties = adapter.GetIPProperties();
                var ips = properties.UnicastAddresses.Select(a => a.Address).Where(LocalAddress).ToArray();
                if (!ips.Contains(chosen)) continue;
                bool v4 = chosen.AddressFamily == AddressFamily.InterNetwork;
                int index = v4 ? properties.GetIPv4Properties().Index : properties.GetIPv6Properties().Index;
                if (index < 1) continue;
                var other = ips.FirstOrDefault(ip => ip.AddressFamily != chosen.AddressFamily);
                var first = v4 ? chosen : other;
                var second = v4 ? other : chosen;
                lock (sync)
                {
                    if (phase != Phase.Off || stopRequested) throw new InvalidOperationException();
                    request = new Request {
                        Version = 1, Index = (uint)index, Callback = Marshal.GetFunctionPointerForDelegate(Callback),
                        Instance = DnsServiceConstructInstance(label + "." + Type + ".local", label + ".local",
                            first == null ? null : first.GetAddressBytes(), second == null ? null : second.GetAddressBytes(),
                            port, 0, 0, 0, IntPtr.Zero, IntPtr.Zero)
                    };
                    if (request.Instance == IntPtr.Zero) throw new InvalidOperationException();
                    owner = GCHandle.Alloc(this);
                    request.Context = GCHandle.ToIntPtr(owner);
                    phase = Phase.Starting;
                    try
                    {
                        if (DnsServiceRegister(ref request, IntPtr.Zero) != Pending) throw new InvalidOperationException();
                    }
                    catch { Release(); phase = Phase.Failed; throw; }
                }
                return;
            }
            throw new FormatException("请刷新后选择已连接的 Wi-Fi 或以太网地址。");
        }

        private void Release()
        {
            if (request.Instance != IntPtr.Zero) DnsServiceFreeInstance(request.Instance);
            request.Instance = IntPtr.Zero;
            if (owner.IsAllocated) owner.Free();
        }

        private static void Complete(uint status, IntPtr context, IntPtr copy)
        {
            var instance = (LanDiscovery)GCHandle.FromIntPtr(context).Target;
            lock (instance.sync)
            {
                if (copy != IntPtr.Zero && copy != instance.request.Instance) DnsServiceFreeInstance(copy);
                if (instance.phase == Phase.Starting)
                {
                    if (status != 0) { instance.Release(); instance.phase = Phase.Failed; }
                    else
                    {
                        instance.phase = Phase.Published;
                        if (instance.stopRequested) instance.Withdraw();
                    }
                }
                else if (instance.phase == Phase.Stopping)
                {
                    if (status == 0) { instance.Release(); instance.phase = Phase.Off; }
                    else instance.phase = Phase.StopFailed;
                }
                instance.changed(instance.phase);
            }
        }

        public void Dispose()
        {
            lock (sync)
            {
                stopRequested = true;
                if (phase == Phase.Published || phase == Phase.StopFailed)
                {
                    Withdraw();
                    changed(phase);
                }
            }
        }

        private void Withdraw()
        {
            phase = Phase.Stopping;
            try
            {
                if (DnsServiceDeRegister(ref request, IntPtr.Zero) != Pending) phase = Phase.StopFailed;
            }
            catch (EntryPointNotFoundException) { phase = Phase.StopFailed; }
        }

        [StructLayout(LayoutKind.Sequential)]
        private struct Request
        {
            public uint Version, Index;
            public IntPtr Instance, Callback, Context, Credentials;
            public int Unicast;
        }

        [UnmanagedFunctionPointer(CallingConvention.Winapi)]
        private delegate void Completion(uint status, IntPtr context, IntPtr instance);

        [DllImport("dnsapi.dll", CharSet = CharSet.Unicode, ExactSpelling = true)]
        private static extern IntPtr DnsServiceConstructInstance(string name, string host, byte[] v4, byte[] v6,
            ushort port, ushort priority, ushort weight, uint count, IntPtr keys, IntPtr values);
        [DllImport("dnsapi.dll")]
        private static extern uint DnsServiceRegister(ref Request request, IntPtr cancel);
        [DllImport("dnsapi.dll")]
        private static extern uint DnsServiceDeRegister(ref Request request, IntPtr cancel);
        [DllImport("dnsapi.dll")]
        private static extern void DnsServiceFreeInstance(IntPtr instance);
    }
}
