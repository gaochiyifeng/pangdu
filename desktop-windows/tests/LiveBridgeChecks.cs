#if PANGDU_LIVE_UNIFIED
using System;
using System.Collections.Generic;
using System.Drawing;
using System.IO;
using System.Linq;
using System.Reflection;
using System.Web.Script.Serialization;
using System.Windows.Forms;
using Pangdu.Link;

[assembly: AssemblyVersion("0.13.5.1")]
[assembly: AssemblyProduct("Offline bridge checks")]

namespace Pangdu.Live
{
    internal static class Shell
    {
        private const BindingFlags PrivateField = BindingFlags.NonPublic | BindingFlags.Instance;
        // Shared with DeviceCodeTest.kt and LanDiscoveryChecks.cs.
        private const string HostKey = "SHA256:GIU4ybieeLjdOEuH/yYndvEe5hnX23ys7LuuE//Wdr0";
        private static int checks;

        private static void Verify(bool ok, string name)
        {
            if (!ok) throw new Exception("Bridge failure " + name);
            checks++;
        }

        private static Dictionary<string, object> Read(object value)
        {
            var serializer = new JavaScriptSerializer();
            return serializer.Deserialize<Dictionary<string, object>>(serializer.Serialize(value));
        }

        private static void TestDiscovery(LivePanel shell, PairingWindow panel, LocalInfo info)
        {
            // Never call Start() or Dispose() while simulating a published DNS-SD registration.
            var field = typeof(PairingWindow).GetField("lan", PrivateField);
            var phase = typeof(LanDiscovery).GetField("phase", PrivateField);
            var stop = typeof(LanDiscovery).GetField("stopRequested", PrivateField);
            var simulated = new LanDiscovery(delegate { throw new Exception("Unexpected publishing"); });
            field.SetValue(panel, simulated);
            try
            {
                foreach (LanDiscovery.Phase state in Enum.GetValues(typeof(LanDiscovery.Phase)))
                {
                    phase.SetValue(simulated, state);
                    bool published = state == LanDiscovery.Phase.Published;
                    bool pending = state == LanDiscovery.Phase.Starting || state == LanDiscovery.Phase.Stopping;
                    var result = Read(pending ? shell.Snapshot() : panel.LiveSnapshot(key => 0));
                    Verify((bool)result["lan"] == published, "published " + state);
                    Verify((bool)result["lanPending"] == pending, "pending " + state);
                    Verify((string)result["lanCode"] == (published ? "626590814" : ""), "Android digits " + state);
                    if (pending)
                        Verify(!(bool)stop.GetValue(simulated), "refresh during " + state);
                }
                phase.SetValue(simulated, LanDiscovery.Phase.Published);
                foreach (var key in new[] { "", "malformed" })
                {
                    info.Fingerprint = key;
                    var result = Read(panel.LiveSnapshot(id => { throw new Exception("Invalid SSH key"); }));
                    Verify((string)result["lanCode"] == "", "no code without valid key");
                }
            }
            finally
            {
                field.SetValue(panel, null);
                info.Fingerprint = HostKey;
                phase.SetValue(simulated, LanDiscovery.Phase.Off);
                simulated.Dispose();
            }
        }

        [STAThread]
        private static int Main(string[] args)
        {
            try { Run(args[0]); return 0; }
            catch (Exception error) { Console.Error.WriteLine(error); return 1; }
        }

        private static void Run(string output)
        {
            LiveBridge.Initialize();
            LiveBridge.Initialize();
            Verify(LiveBridge.Dispatch(null) == 2 && LiveBridge.Dispatch(new string[0]) == 2 &&
                LiveBridge.Dispatch(new[] { "unknown" }) == 2 &&
                LiveBridge.Dispatch(new[] { "--host-terminal", "command" }) == 2, "rejected CLI");
            Application.EnableVisualStyles();
            Application.SetCompatibleTextRenderingDefault(false);
            var fixture = new LocalInfo {
                ComputerName = "qa-synthetic", UserName = "小王", Fingerprint = HostKey, Service = "OpenSSH 正在运行"
            };
            fixture.Addresses.Add(new AddressOption("192.0.2.32", "QA"));
            using (var owner = new Form { ShowInTaskbar = false, StartPosition = FormStartPosition.Manual,
                Location = new Point(-32000, -32000), Opacity = 0 })
            using (var shell = new LivePanel(owner, () => fixture, key => key == HostKey ? 3 : 0))
            {
                shell.Open("pair");
                shell.Open("terminal");
                var result = Read(shell.Snapshot());
                Verify(result.Count == 7 && (string)result["username"] == "小王" &&
                    (string)result["ssh"] == fixture.Service && (int)result["paired"] == 3, "snapshot");
                Verify(!(bool)result["lan"] && !(bool)result["lanPending"] &&
                    (string)result["lanCode"] == "", "default discovery state");
                string qr = (string)result["qr"];
                Verify(qr.StartsWith("data:image/png;base64,"), "QR image");
                File.WriteAllBytes(Path.Combine(output, "live.png"), Convert.FromBase64String(qr.Split(',')[1]));
                File.WriteAllText(Path.Combine(output, "live.json"), fixture.Card("192.0.2.32", "", 22).ToJson());
                Verify(AppDomain.CurrentDomain.GetAssemblies().Count(x =>
                    x.GetName().Name == "QRCoder" && x.Location == "") == 1, "embedded QR library");
                var panel = (PairingWindow)typeof(LivePanel).GetField("panel", PrivateField).GetValue(shell);
                Verify(panel.Owner == owner && !panel.Visible, "hidden native panel");
                foreach (var name in new[] { "lan", "presence", "hosted", "sharing", "terminalWindow",
                    "transferWindow", "sessionDetails", "tray", "login" })
                    Verify(typeof(PairingWindow).GetField(name, PrivateField).GetValue(panel) == null, name);
                TestDiscovery(shell, panel, fixture);
                fixture.Addresses.Clear();
                fixture.Fingerprint = "";
                var empty = Read(shell.Snapshot());
                Verify((int)empty["paired"] == 0 && (string)empty["qr"] == "" &&
                    (string)empty["lanCode"] == "", "missing SSH host and address");
                fixture.Addresses.Add(new AddressOption("192.0.2.32", "QA"));
                string unpinned = (string)Read(shell.Snapshot())["qr"];
                Verify(unpinned != "" && unpinned != qr, "ordinary code");
                int opened = 0;
                owner.Show();
                panel.ShowInTaskbar = false;
                panel.Opacity = 0;
                panel.VisibleChanged += delegate {
                    if (!panel.Visible) return;
                    opened++;
                    panel.BeginInvoke((Action)delegate {
                        ((Button)typeof(PairingWindow).GetField("backHome", PrivateField).GetValue(panel)).PerformClick();
                    });
                };
                shell.Open("unknown");
                shell.Open("--host-terminal");
                shell.Open("share;");
                Verify(opened == 0, "unknown actions");
                shell.Open("advanced");
                shell.Open("advanced");
                Verify(opened == 2 && !panel.Visible && owner.Visible &&
                    panel.Owner == owner && panel.IsHandleCreated, "reusable settings window");
                owner.Hide();
                shell.Dispose();
                shell.Dispose();
                Verify(panel.IsDisposed, "release");
            }
            Console.WriteLine("Offline bridge PASS " + checks + " checks, simulated DNS-SD only");
        }
    }
}
#endif
