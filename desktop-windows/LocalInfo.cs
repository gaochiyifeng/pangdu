using System;
using System.Collections.Generic;
using System.ComponentModel;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using System.ServiceProcess;

namespace Pangdu.Link
{
    internal sealed class AddressOption
    {
        internal readonly string Value;
        internal readonly string Label;
        internal readonly int Rank;

        internal AddressOption(string value, string label, int rank = 0)
        {
            Value = value;
            Label = label;
            Rank = rank;
        }

        public override string ToString() { return Value.Length == 0 ? Label : Value + "  ·  " + Label; }
    }

    // Only inspect local OS state. There is no connection attempt or hostname lookup.
    internal static class TcpListeners
    {
        [DllImport("iphlpapi.dll")]
        private static extern int GetExtendedTcpTable([Out] byte[] table, ref int bytes,
            bool sorted, int family, int tableClass, int reserved);

        internal static IPEndPoint[] ForProcess(int pid)
        {
            if (pid <= 0) throw new ArgumentOutOfRangeException("pid");
            var result = new List<IPEndPoint>();
            if (Socket.OSSupportsIPv4) Read(pid, false, result);
            if (Socket.OSSupportsIPv6) Read(pid, true, result);
            return result.ToArray();
        }

        private static void Read(int pid, bool ipv6, List<IPEndPoint> result)
        {
            const int ownerPidListener = 3, insufficientBuffer = 122;
            int size = 0;
            byte[] data = null;
            for (int attempt = 0; attempt < 4; ++attempt)
            {
                int error = GetExtendedTcpTable(data, ref size, false,
                    (int)(ipv6 ? AddressFamily.InterNetworkV6 : AddressFamily.InterNetwork), ownerPidListener, 0);
                if (error == insufficientBuffer && size > 0 && size <= 16 * 1024 * 1024)
                {
                    data = new byte[size];
                    continue; // The listener table can grow between calls.
                }
                if (error != 0) throw new Win32Exception(error);
                if (data == null || data.Length < 4) throw new InvalidDataException();
                // MIB_TCP[6]ROW_OWNER_PID has fixed 32-bit fields even on Win64.
                int count = BitConverter.ToInt32(data, 0), stride = ipv6 ? 56 : 24;
                if (count < 0 || count > (data.Length - 4) / stride) throw new InvalidDataException();
                for (int i = 0, row = 4; i < count; ++i, row += stride)
                {
                    if (BitConverter.ToInt32(data, row + stride - 4) != pid) continue;
                    var address = new byte[ipv6 ? 16 : 4];
                    Buffer.BlockCopy(data, row + (ipv6 ? 0 : 4), address, 0, address.Length);
                    int port = row + (ipv6 ? 20 : 8); // Port is in network byte order.
                    var ip = ipv6 ? new IPAddress(address, BitConverter.ToUInt32(data, row + 16)) : new IPAddress(address);
                    result.Add(new IPEndPoint(ip, data[port] * 256 + data[port + 1]));
                }
                return;
            }
            throw new Win32Exception(insufficientBuffer);
        }
    }

    internal sealed class ListenerCheck
    {
        internal readonly string Label, Detail, Advice;
        internal bool Confirmed { get { return Advice == null; } }

        internal ListenerCheck(string label, string detail, string advice)
        {
            Label = label;
            Detail = detail;
            Advice = advice;
        }
    }

    // Read-only, local sources. No service control, credential access, DNS queries or network probes.
    internal sealed class LocalInfo
    {
        internal string ComputerName, UserName, Fingerprint, Service;
        internal List<AddressOption> Addresses = new List<AddressOption>();
        // null means we could not inspect the listener table. Empty means we did inspect it.
        internal IPEndPoint[] SshListeners;
        internal bool ListenerDenied;
        internal bool WaitingForListener { get { return SshRunning && SshListeners != null && SshListeners.Length == 0; } }

        internal ListenerCheck CheckListeners(string host, string alternate, int port)
        {
            if (!SshRunning || ListenerDenied || SshListeners == null)
                return new ListenerCheck(ListenerDenied ? "读取权限不足" : "监听待核对",
                    ListenerDenied ? "权限不足，无法读取 SSH 监听信息。" : "无法读取 OpenSSH 监听信息。",
                    "请在本机核对 SSH 端口和监听地址，必要时联系管理员。");
            if (WaitingForListener)
                return new ListenerCheck("尚未监听", "服务运行中，未发现 SSH 监听端口。",
                    "请稍候刷新。若仍未监听，请核对 OpenSSH 配置。");
            var matches = SshListeners.Where(ep => ep.Port == port).ToArray();
            if (matches.Length == 0)
            {
                int first = SshListeners.Min(ep => ep.Port);
                string more = SshListeners.Any(ep => ep.Port != first) ? " 等" : "";
                return new ListenerCheck("端口待核对", "连接码端口 " + port + "，本机监听 " + first + more + "。",
                    "在「高级设置」核对 SSH 端口。使用端口映射时请核对映射规则。");
            }
            if (String.IsNullOrEmpty(host))
                return new ListenerCheck("缺少首选地址", "无法核对本机地址。", "请在「高级设置」选择首选地址。");
            string unresolved = null;
            foreach (string value in new[] { host, alternate })
            {
                if (String.IsNullOrEmpty(value)) continue;
                string choice = value == host ? "首选" : "备用";
                IPAddress address;
                if (!IPAddress.TryParse(value, out address)) { unresolved = choice; continue; }
                var any = address.AddressFamily == AddressFamily.InterNetwork ? IPAddress.Any : IPAddress.IPv6Any;
                if (!Addresses.Any(a => a.Value == value) ||
                    !matches.Any(ep => ep.Address.Equals(address) || ep.Address.Equals(any)))
                    return new ListenerCheck(choice + "地址待核对", "未确认 SSH 端口 " + port + " 监听" + choice + "地址。",
                        "在「高级设置」核对" + choice + "地址和网卡。使用映射时请核对映射规则。");
            }
            if (unresolved != null)
                return new ListenerCheck("主机名待核对", "端口 " + port + " 正在监听，" + unresolved + "地址为主机名。",
                    "请确认手机能解析主机名，也可在「高级设置」选择本机 IP 地址。");
            return new ListenerCheck("已监听 " + port, "本机地址已核对。登录权限尚未验证。", null);
        }

        // The Windows account identifies the login. A host name is only a network address.
        internal bool SshRunning { get { return Service == "OpenSSH 正在运行"; } }
        internal bool SshChanging
        {
            get { return Service == "OpenSSH 正在启动" || Service == "OpenSSH 正在恢复" ||
                Service == "OpenSSH 正在停止" || Service == "OpenSSH 正在暂停"; }
        }
        internal ConnectionCard Card(string host, string alternate, int port)
        {
            var account = (UserName ?? "").Trim();
            if (account.Length == 0) throw new FormatException("无法读取当前 Windows 用户名，请刷新。");
            int length = Math.Min(60, account.Length);
            if (Char.IsHighSurrogate(account[length - 1])) --length;
            return new ConnectionCard {
                Name = account.Substring(0, length), User = account, Host = host, Alternate = alternate,
                Port = port, Fingerprint = Fingerprint
            };
        }

        internal static LocalInfo Read()
        {
            var info = new LocalInfo {
                ComputerName = Environment.MachineName, UserName = Environment.UserName,
                Fingerprint = ReadFingerprint()
            };
            info.ReadSshStatus();
            try
            {
                foreach (var adapter in NetworkInterface.GetAllNetworkInterfaces())
                {
                    if (adapter.OperationalStatus != OperationalStatus.Up ||
                        adapter.NetworkInterfaceType == NetworkInterfaceType.Loopback) continue;
                    try
                    {
                        foreach (var item in adapter.GetIPProperties().UnicastAddresses)
                        {
                            var address = item.Address;
                            bool v6 = address.AddressFamily == AddressFamily.InterNetworkV6;
                            if (v6 && address.IsIPv6LinkLocal) continue;
                            string host = address.ToString().Split('%')[0];
                            if (!ConnectionCard.IsAddress(host)) continue;
                            int rank = v6 ? 4 : 0;
                            if (adapter.NetworkInterfaceType != NetworkInterfaceType.Wireless80211) rank++;
                            if (adapter.NetworkInterfaceType != NetworkInterfaceType.Ethernet) rank++;
                            if (adapter.Name.StartsWith("vEthernet", StringComparison.OrdinalIgnoreCase)) rank += 2;
                            info.Addresses.Add(new AddressOption(host, adapter.Name, rank));
                        }
                    }
                    catch (NetworkInformationException) { /* Adapter was removed while reading. */ }
                }
            }
            catch (NetworkInformationException) { /* Still allow a local machine name. */ }
            if (ConnectionCard.IsAddress(info.ComputerName))
                info.Addresses.Add(new AddressOption(info.ComputerName, "主机名", 10));
            info.Addresses = info.Addresses.OrderBy(a => a.Rank).GroupBy(a => a.Value).Select(g => g.First()).ToList();
            return info;
        }

        private static string ReadFingerprint()
        {
            string path = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.CommonApplicationData),
                "ssh", "ssh_host_ecdsa_key.pub");
            try
            {
                var file = new FileInfo(path);
                if (!file.Exists || file.Length > 8192 || (file.Attributes & FileAttributes.ReparsePoint) != 0) return "";
                using (var input = file.OpenText())
                    return ConnectionCard.PublicFingerprint(input.ReadLine());
            }
            catch (IOException) { return ""; }
            catch (UnauthorizedAccessException) { return ""; }
        }

        [DllImport("advapi32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
        private static extern IntPtr OpenSCManager(string machine, string database, int access);
        [DllImport("advapi32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
        private static extern IntPtr OpenService(IntPtr manager, string name, int access);
        [DllImport("advapi32.dll", SetLastError = true)]
        private static extern bool QueryServiceStatusEx(IntPtr service, int level, [Out] int[] status, int size, out int needed);
        [DllImport("advapi32.dll")]
        private static extern bool CloseServiceHandle(IntPtr handle);

        private void ReadSshStatus()
        {
            IntPtr manager = IntPtr.Zero, service = IntPtr.Zero;
            try
            {
                manager = OpenSCManager(null, null, 1); // SC_MANAGER_CONNECT
                if (manager == IntPtr.Zero) throw new Win32Exception();
                service = OpenService(manager, "sshd", 4); // SERVICE_QUERY_STATUS only
                if (service == IntPtr.Zero) throw new Win32Exception();
                int needed;
                var status = new int[9]; // SERVICE_STATUS_PROCESS, 9 DWORDs
                if (!QueryServiceStatusEx(service, 0, status, status.Length * 4, out needed)) throw new Win32Exception();
                Service = ServiceStatus((ServiceControllerStatus)status[1]);
                int pid = status[7];
                if (!SshRunning || pid <= 0) return;
                var listeners = TcpListeners.ForProcess(pid);
                if (!QueryServiceStatusEx(service, 0, status, status.Length * 4, out needed)) throw new Win32Exception();
                Service = ServiceStatus((ServiceControllerStatus)status[1]);
                if (SshRunning && status[7] == pid) SshListeners = listeners;
            }
            catch (Win32Exception error)
            {
                if (Service == null) Service = ServiceError(error);
                ListenerDenied = error.NativeErrorCode == 5;
            }
            catch (InvalidDataException) { /* Unreadable listener snapshot. */ }
            catch (System.Security.SecurityException)
            {
                if (Service == null) Service = ServiceError(null);
                ListenerDenied = true;
            }
            finally
            {
                if (service != IntPtr.Zero) CloseServiceHandle(service);
                if (manager != IntPtr.Zero) CloseServiceHandle(manager);
            }
        }

        internal static string ServiceStatus(ServiceControllerStatus status)
        {
            switch (status)
            {
                case ServiceControllerStatus.Running: return "OpenSSH 正在运行";
                case ServiceControllerStatus.Stopped: return "OpenSSH 未运行";
                case ServiceControllerStatus.StartPending: return "OpenSSH 正在启动";
                case ServiceControllerStatus.StopPending: return "OpenSSH 正在停止";
                case ServiceControllerStatus.PausePending: return "OpenSSH 正在暂停";
                case ServiceControllerStatus.ContinuePending: return "OpenSSH 正在恢复";
                case ServiceControllerStatus.Paused: return "OpenSSH 已暂停";
                default: return "无法读取 OpenSSH 状态";
            }
        }

        internal static string ServiceError(Exception error)
        {
            // ERROR_SERVICE_DOES_NOT_EXIST. Denied access does not imply an absent server.
            var native = error as System.ComponentModel.Win32Exception;
            return native != null && native.NativeErrorCode == 1060 ? "未检测到 OpenSSH 服务" : "无法读取 OpenSSH 状态";
        }

    }
}
