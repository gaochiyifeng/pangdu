using System;
using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Threading;

namespace Pangdu.Link
{
    // Zero-secret UDP discovery beacon for Wi-Fi, Ethernet, Windows Mobile Hotspot, and Android Personal Hotspot.
    // Phones send "pangdu-probe-v1" to UDP 21121 or listen for periodic announcements and receive the
    // computer's non-secret tunnel metadata (name, IP, port, fingerprint, optional relay URL).
    internal sealed class LanBeacon : IDisposable
    {
        internal const int DiscoveryPort = 21121;
        internal const string ProbePayload = "pangdu-probe-v1";
        private readonly Func<string> payloadProvider;
        private readonly int port;
        private readonly IPAddress bindAddress;
        private volatile bool running;
        private UdpClient listener;
        private Thread recvThread;
        private Thread announceThread;

        internal LanBeacon(Func<string> payloadProvider, int port = DiscoveryPort, IPAddress bindAddress = null)
        {
            this.payloadProvider = payloadProvider;
            this.port = port;
            this.bindAddress = bindAddress ?? IPAddress.Any;
        }

        internal int BoundPort { get; private set; }

        internal void Start()
        {
            if (running) return;
            var sock = new UdpClient();
            sock.Client.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
            sock.EnableBroadcast = true;
            sock.Client.Bind(new IPEndPoint(bindAddress, port));
            listener = sock;
            BoundPort = ((IPEndPoint)sock.Client.LocalEndPoint).Port;
            running = true;

            recvThread = new Thread(ReceiveLoop) { IsBackground = true, Name = "PangduBeaconRecv" };
            recvThread.Start();

            if (bindAddress.Equals(IPAddress.Any))
            {
                announceThread = new Thread(AnnounceLoop) { IsBackground = true, Name = "PangduBeaconSend" };
                announceThread.Start();
            }
        }

        private void ReceiveLoop()
        {
            var udp = listener;
            while (running && udp != null)
            {
                try
                {
                    var remote = new IPEndPoint(IPAddress.Any, 0);
                    byte[] data = udp.Receive(ref remote);
                    if (data == null || data.Length == 0 || data.Length > 256) continue;
                    string text = Encoding.UTF8.GetString(data).Trim();
                    if (!String.Equals(text, ProbePayload, StringComparison.Ordinal)) continue;
                    string json = payloadProvider();
                    if (String.IsNullOrEmpty(json)) continue;
                    byte[] reply = Encoding.UTF8.GetBytes(json);
                    if (reply.Length <= 1400) udp.Send(reply, reply.Length, remote);
                }
                catch { if (!running) break; }
            }
        }

        private void AnnounceLoop()
        {
            while (running)
            {
                try
                {
                    var udp = listener;
                    if (udp == null) break;
                    string json = payloadProvider();
                    if (!String.IsNullOrEmpty(json))
                    {
                        byte[] bytes = Encoding.UTF8.GetBytes(json);
                        if (bytes.Length <= 1400)
                        {
                            foreach (var bcast in LanNetwork.BroadcastAddresses())
                            {
                                try { udp.Send(bytes, bytes.Length, new IPEndPoint(bcast, port)); }
                                catch { }
                            }
                        }
                    }
                }
                catch { }
                for (int i = 0; i < 20 && running; i++) Thread.Sleep(100);
            }
        }

        public void Dispose()
        {
            running = false;
            var udp = listener;
            listener = null;
            if (udp != null) { try { udp.Close(); } catch { } }
        }
    }
}
