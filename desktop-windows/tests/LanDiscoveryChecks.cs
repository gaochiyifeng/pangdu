using System;
using System.Net;

namespace Pangdu.Link
{
    internal static class LanDiscoveryChecks
    {
        // No call to Register or network adapter enumeration is allowed in tests.
        internal static void Test()
        {
            if (LanDiscovery.Type != "_pangdu-link._tcp" ||
                LanDiscovery.Label("SHA256:GIU4ybieeLjdOEuH/yYndvEe5hnX23ys7LuuE//Wdr0") != "pd-ea5f0af4895e96f9f294a441")
                throw new Exception("Discovery label differs from Android");
            using (var entry = new LanDiscovery(delegate { throw new Exception("Unexpected publishing"); }))
            {
                if (entry.State != LanDiscovery.Phase.Off) throw new Exception("Discovery not opt-in");
                try { entry.Start("", "192.168.1.1", 22); throw new Exception("Missing fingerprint accepted"); }
                catch (FormatException) { }
            }
            foreach (var ip in new[] { "10.0.1.9", "172.31.0.1", "192.168.0.10", "fd22:4321::5", "2001:db8::5" })
                if (!LanDiscovery.LocalAddress(IPAddress.Parse(ip))) throw new Exception("Missing LAN family");
            foreach (var ip in new[] { "127.0.0.1", "::1", "::", "fe80::1", "ff02::1", "169.254.0.1", "192.0.2.10" })
                if (LanDiscovery.LocalAddress(IPAddress.Parse(ip))) throw new Exception("Invalid LAN family");
            Console.WriteLine("Discovery identification, addresses and default-off checks passed.");
        }
    }
}
