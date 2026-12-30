// Copyright (c) 2026 KangWang42 (MIT License, adapted from KangWang42/remote-ai @ 354cfaae)
// Modified by Pangdu: filter virtual/proxy adapters (Clash, Wintun, VMware, VirtualBox, vEthernet)
// while preserving Wi-Fi, Ethernet, Windows Mobile Hotspot and Android tethering subnets.
using System;
using System.Collections.Generic;
using System.Linq;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;

namespace Pangdu.Link
{
    internal static class LanNetwork
    {
        private static readonly string[] VirtualKeywords = {
            "clash", "wintun", "tun adapter", "tap-windows", "vethernet", "virtualbox", "vmware", "hyper-v", "wsl", "docker"
        };

        internal static bool IsVirtualAdapter(string name, string description)
        {
            string combined = ((name ?? "") + " " + (description ?? "")).ToLowerInvariant();
            // Explicitly keep Windows Mobile Hotspot (Wi-Fi Direct Virtual Adapter) & USB tethering!
            if (combined.Contains("wi-fi direct") || combined.Contains("rndis") || combined.Contains("mobile hotspot"))
                return false;
            for (int i = 0; i < VirtualKeywords.Length; i++)
                if (combined.Contains(VirtualKeywords[i])) return true;
            return false;
        }

        internal static bool UsableLanIpv4(IPAddress address, string name, string description, NetworkInterfaceType type)
        {
            if (address == null || address.AddressFamily != AddressFamily.InterNetwork ||
                IPAddress.IsLoopback(address) || type == NetworkInterfaceType.Loopback ||
                type == NetworkInterfaceType.Tunnel) return false;
            byte[] b = address.GetAddressBytes();
            if (b[0] == 0 || b[0] >= 224 || (b[0] == 169 && b[1] == 254) ||
                (b[0] == 198 && (b[1] == 18 || b[1] == 19))) return false;
            return !IsVirtualAdapter(name, description);
        }

        internal static List<AddressOption> PreferredLanAddresses()
        {
            var result = new List<AddressOption>();
            try
            {
                var adapters = NetworkInterface.GetAllNetworkInterfaces()
                    .Where(n => n.OperationalStatus == OperationalStatus.Up &&
                                n.NetworkInterfaceType != NetworkInterfaceType.Loopback)
                    .Select(n => {
                        IPInterfaceProperties props = null;
                        try { props = n.GetIPProperties(); } catch (NetworkInformationException) { }
                        return new { Adapter = n, Props = props };
                    })
                    .Where(x => x.Props != null)
                    .OrderByDescending(x => x.Props.GatewayAddresses.Any(g =>
                        g.Address.AddressFamily == AddressFamily.InterNetwork && !g.Address.Equals(IPAddress.Any)))
                    .ThenBy(x => x.Adapter.NetworkInterfaceType == NetworkInterfaceType.Wireless80211 ? 0 :
                                 x.Adapter.NetworkInterfaceType == NetworkInterfaceType.Ethernet ? 1 : 2);

                foreach (var item in adapters)
                {
                    var nic = item.Adapter;
                    bool virt = IsVirtualAdapter(nic.Name, nic.Description);
                    foreach (var ua in item.Props.UnicastAddresses)
                    {
                        var ip = ua.Address;
                        if (ip.AddressFamily == AddressFamily.InterNetwork)
                        {
                            if (!UsableLanIpv4(ip, nic.Name, nic.Description, nic.NetworkInterfaceType)) continue;
                            string text = ip.ToString();
                            if (ConnectionCard.IsAddress(text))
                                result.Add(new AddressOption(text, nic.Name, virt ? 8 : 0));
                        }
                        else if (ip.AddressFamily == AddressFamily.InterNetworkV6 && !ip.IsIPv6LinkLocal && !virt)
                        {
                            string text = ip.ToString().Split('%')[0];
                            if (ConnectionCard.IsAddress(text))
                                result.Add(new AddressOption(text, nic.Name, 4));
                        }
                    }
                }
            }
            catch (NetworkInformationException) { }
            return result.OrderBy(a => a.Rank).GroupBy(a => a.Value).Select(g => g.First()).ToList();
        }

        internal static string BestLanAddress()
        {
            var list = PreferredLanAddresses();
            return list.Count > 0 ? list[0].Value : "";
        }

        internal static string AltLanAddress(string primary)
        {
            var list = PreferredLanAddresses();
            var alt = list.FirstOrDefault(a => !String.Equals(a.Value, primary, StringComparison.OrdinalIgnoreCase));
            return alt != null ? alt.Value : "";
        }

        internal static List<IPAddress> BroadcastAddresses()
        {
            var set = new HashSet<string>();
            var list = new List<IPAddress>();
            Action<IPAddress> add = addr => {
                if (addr == null) return;
                string key = addr.ToString();
                if (set.Add(key)) list.Add(addr);
            };
            add(IPAddress.Broadcast);
            try
            {
                foreach (var nic in NetworkInterface.GetAllNetworkInterfaces())
                {
                    if (nic.OperationalStatus != OperationalStatus.Up ||
                        nic.NetworkInterfaceType == NetworkInterfaceType.Loopback) continue;
                    IPInterfaceProperties props;
                    try { props = nic.GetIPProperties(); } catch { continue; }
                    foreach (var ua in props.UnicastAddresses)
                    {
                        var ip = ua.Address;
                        if (!UsableLanIpv4(ip, nic.Name, nic.Description, nic.NetworkInterfaceType)) continue;
                        var mask = ua.IPv4Mask;
                        if (mask == null) continue;
                        byte[] ipBytes = ip.GetAddressBytes();
                        byte[] maskBytes = mask.GetAddressBytes();
                        if (ipBytes.Length != 4 || maskBytes.Length != 4) continue;
                        byte[] bcast = new byte[4];
                        for (int i = 0; i < 4; i++) bcast[i] = (byte)(ipBytes[i] | ~maskBytes[i]);
                        add(new IPAddress(bcast));
                    }
                }
            }
            catch { }
            return list;
        }

        internal static bool HasProxyVirtualAdapter()
        {
            try
            {
                return NetworkInterface.GetAllNetworkInterfaces().Any(n =>
                    n.OperationalStatus == OperationalStatus.Up &&
                    ((n.Name ?? "") + " " + (n.Description ?? "")).ToLowerInvariant().Contains("clash"));
            }
            catch (NetworkInformationException) { return false; }
        }

        // RFC 6598 Carrier-Grade NAT block (100.64.0.0/10) used by Tailscale & Headscale Mesh overlays.
        internal static bool IsCgnatMeshIpv4(IPAddress address)
        {
            if (address == null || address.AddressFamily != AddressFamily.InterNetwork) return false;
            byte[] b = address.GetAddressBytes();
            return b.Length == 4 && b[0] == 100 && (b[1] & 0xC0) == 64;
        }

        internal static bool IsValidCgnatMeshIpv4(string text)
        {
            if (String.IsNullOrWhiteSpace(text)) return false;
            IPAddress ip;
            return IPAddress.TryParse(text.Trim(), out ip) && ip.ToString() == text.Trim() && IsCgnatMeshIpv4(ip);
        }

        internal static List<AddressOption> DetectMeshAddresses()
        {
            var result = new List<AddressOption>();
            try
            {
                foreach (var nic in NetworkInterface.GetAllNetworkInterfaces())
                {
                    if (nic.OperationalStatus != OperationalStatus.Up ||
                        nic.NetworkInterfaceType == NetworkInterfaceType.Loopback) continue;
                    string combined = ((nic.Name ?? "") + " " + (nic.Description ?? "")).ToLowerInvariant();
                    if (combined.Contains("clash")) continue;
                    bool isMeshAdapter = combined.Contains("tailscale") || combined.Contains("headscale") ||
                        combined.Contains("wireguard") || combined.Contains("zerotier");
                    IPInterfaceProperties props;
                    try { props = nic.GetIPProperties(); } catch { continue; }
                    foreach (var ua in props.UnicastAddresses)
                    {
                        var ip = ua.Address;
                        if (ip.AddressFamily != AddressFamily.InterNetwork) continue;
                        if (IsCgnatMeshIpv4(ip))
                        {
                            string s = ip.ToString();
                            if (ConnectionCard.IsAddress(s))
                                result.Add(new AddressOption(s, nic.Name, isMeshAdapter ? 0 : 2));
                        }
                    }
                }
            }
            catch (NetworkInformationException) { }
            return result.OrderBy(a => a.Rank).GroupBy(a => a.Value).Select(g => g.First()).ToList();
        }

        internal static string BestMeshAddress()
        {
            var list = DetectMeshAddresses();
            return list.Count > 0 ? list[0].Value : "";
        }
    }
}
