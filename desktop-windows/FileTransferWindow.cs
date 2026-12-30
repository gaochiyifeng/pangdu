using System;
using System.Drawing;
using System.IO;
using System.IO.Pipes;
using System.Threading;
using System.Windows.Forms;
using Microsoft.Win32;

namespace Pangdu.Link
{
    internal sealed partial class PairingWindow
    {
        private FileTransferWindow transferWindow;
        private void ShowFileTransfer()
        {
            if (transferWindow != null) { transferWindow.Activate(); return; }
            try
            {
                string pin = ActiveHostFingerprint();
                using (var window = new FileTransferWindow(pin, ViewSessions))
                {
                    transferWindow = window;
                    try { window.ShowDialog(DialogOwner); }
                    finally { transferWindow = null; }
                }
            }
            catch (Exception)
            {
                MessageBox.Show(DialogOwner, "请检查 SSH 身份和配对状态，关闭其他传输窗口后重试。", "文件互传");
            }
        }
    }

    internal sealed class FileTransferWindow : Form
    {
        private readonly Label status = new Label { Bounds = new Rectangle(24, 20, 504, 86), UseMnemonic = false };
        private readonly ProgressBar bar = new ProgressBar { Bounds = new Rectangle(24, 120, 504, 14) };
        private readonly Button select = new Button { Bounds = new Rectangle(24, 160, 232, 40), Enabled = false, Text = "等待手机" };
        private readonly Button stop = new Button { Bounds = new Rectangle(374, 160, 154, 40), Text = "取消传输" };
        private readonly ManualResetEventSlim confirmed = new ManualResetEventSlim(false);
        private readonly NamedPipeServerStream pipe;
        private readonly string host;
        private volatile bool ended;
        private volatile bool pairingRevoked;
        private volatile string activePhone;
        private volatile string stage = "等待手机连接";
        internal bool Pending { get { return !ended && !IsDisposed; } }
        internal string Summary { get { return Pending ? stage : "已结束"; } }
        internal void CancelFromOverview() { if (Pending) Cancel(); }
        private string selected;
        private TransferOffer offer;
        private TransferV2Offer offerV2;
        private bool v2;
        private bool send;
        private int previous = -1;

        internal FileTransferWindow(string fingerprint, Action sessions)
        {
            if (!PhoneProof.ValidHost(fingerprint)) throw new InvalidDataException();
            host = fingerprint;
            Text = "胖嘟 · 文件互传";
            Font = new Font("Microsoft YaHei UI", 10F);
            ClientSize = new Size(552, 222);
            StartPosition = FormStartPosition.CenterParent;
            FormBorderStyle = FormBorderStyle.FixedDialog;
            MaximizeBox = MinimizeBox = false;
            status.Text = "在已配对的手机上点「我的电脑 → 选择电脑 → 文件互传」。\n旧手机单文件最多 16 MiB，新版支持 8 GiB 和断点续传。\n请在 3 分钟内确认，传输限时 2 小时。";
            var overview = new Button { Bounds = new Rectangle(262, 160, 106, 40), Text = "会话动态" };
            overview.Click += delegate { sessions(); };
            Controls.AddRange(new Control[] { status, bar, select, overview, stop });
            stop.Click += delegate { Close(); };
            select.Click += delegate { SelectFile(); };
            pipe = TransferPipe.Open();
            PhoneTrust.Revoked += PhoneRevoked;
            Shown += delegate {
                SystemEvents.SessionSwitch += Locked;
                new Thread(Run) { IsBackground = true }.Start();
            };
            FormClosing += delegate { Cancel(); };
        }

        private void Locked(object sender, SessionSwitchEventArgs args) { Cancel(); }
        private void PhoneRevoked(string id)
        {
            if (activePhone != null && String.Equals(activePhone, id, StringComparison.Ordinal))
            {
                pairingRevoked = true;
                Cancel();
            }
        }
        private void Cancel()
        {
            ended = true;
            confirmed.Set();
            pipe.Dispose();
        }

        private void SelectFile()
        {
            if (ended || !ContainsFocus || !Visible) return;
            try
            {
                if (send)
                {
                    using (var dialog = new OpenFileDialog { Multiselect = false, CheckFileExists = true,
                        DereferenceLinks = false, RestoreDirectory = true, Title = "选择要发送到手机的文件" })
                    {
                        if (dialog.ShowDialog(this) != DialogResult.OK) return;
                        selected = dialog.FileName;
                    }
                    TransferOffer.LocalOnly(selected);
                    long length = new FileInfo(selected).Length;
                    if (v2) offerV2 = new TransferV2Offer(Path.GetFileName(selected), length, new string('0', 64));
                    else offer = new TransferOffer(Path.GetFileName(selected), length);
                }
                else
                {
                    using (var dialog = new FolderBrowserDialog { Description = "选择接收目录，不会覆盖已有文件" })
                    {
                        if (dialog.ShowDialog(this) != DialogResult.OK) return;
                        selected = dialog.SelectedPath;
                    }
                    TransferOffer.LocalOnly(selected);
                }
                string displayName = v2 ? offerV2.Name : offer.Name;
                long displaySize = v2 ? offerV2.Size : offer.Size;
                string resume = v2 && !send ? "\n\n如有本账户核验通过的断点，将从断点继续。中断时保留临时文件，重开助手后仍需重新确认。" : "";
                if (ended || MessageBox.Show(this, (send ? "发送到已配对手机？" : "接收至已选目录？") +
                    "\n" + displayName + " · " + displaySize + " 字节\n" + selected + resume, "确认本次文件",
                    MessageBoxButtons.YesNo, MessageBoxIcon.Question, MessageBoxDefaultButton.Button2) != DialogResult.Yes || ended) return;
                select.Enabled = false;
                status.Text = send ? "等待手机确认接收…" : "正在接收并校验文件…";
                stage = send ? "等待手机接收" : "正在接收并校验";
                confirmed.Set();
            }
            catch (Exception) { MessageBox.Show(this, "请选择本机磁盘中的普通文件或目录。旧手机单文件上限16 MiB，新版上限8 GiB。"); }
        }

        private void Post(Action action)
        {
            try { BeginInvoke(action); } catch (InvalidOperationException) { }
        }

        private void Progress(int value)
        {
            if (previous == value) return;
            previous = value;
            stage = "正在传输 " + value + "%";
            Post(delegate { if (!ended) { bar.Value = value; status.Text = "正在传输 " + value + "% · 完成前请勿关闭"; } });
        }

        private void Run()
        {
            bool success = false;
            using (var initialDeadline = new System.Threading.Timer(_ => Cancel(), null, 180000, Timeout.Infinite))
            {
                try
                {
                    pipe.WaitForConnection();
                    stage = "正在核对手机身份";
                    string nonce = PhoneProof.RandomCode();
                    PhoneProof.Write(pipe, nonce);
                    var trust = PhoneTrust.Current();
                    string proof = PhoneProof.Respond(false, nonce, PhoneProof.Read(pipe, 2048), host, trust);
                    PhoneProof.Write(pipe, proof);
                    if (!proof.StartsWith("OK ", StringComparison.Ordinal)) return;
                    string id = proof.Substring(3);
                    activePhone = id;
                    if (!trust.Has(id, host)) return;
                    string choice = PhoneProof.Read(pipe, 1024);
                    if (choice == "REQUEST" || choice == "REQUEST2")
                    {
                        send = true;
                        v2 = choice == "REQUEST2";
                    }
                    else
                    {
                        var header = Frames.Parse(choice);
                        v2 = header.ContainsKey("v");
                        if (v2) offerV2 = TransferV2Offer.Parse(choice);
                        else offer = TransferOffer.Parse(choice);
                    }
                    stage = send ? "等待选择文件" : "等待确认保存位置";
                    Post(delegate {
                        if (ended) return;
                        status.Text = "已配对手机 " + id.Substring(0, 12) + "\n" +
                            (send ? (v2 ? "请求从电脑接收一个文件（支持断点续传）" : "请求从电脑接收一个文件") :
                                "希望发送 " + (v2 ? offerV2.Name : offer.Name) + " · " + (v2 ? offerV2.Size : offer.Size) + " 字节");
                        select.Text = send ? "选择电脑文件" : "选择保存目录";
                        select.Enabled = true;
                    });
                    confirmed.Wait();
                    if (ended || !trust.Has(id, host)) return;
                    initialDeadline.Change(7200000, Timeout.Infinite);
                    Func<bool> active = () => !ended && !pairingRevoked && pipe.IsConnected && trust.Has(id, host);
                    if (v2)
                    {
                        if (send) TransferV2.Send(pipe, selected, Progress, active);
                        else TransferV2.Receive(pipe, offerV2, selected, id, Progress, active);
                    }
                    else if (send) offer.Send(pipe, selected, Progress, active);
                    else offer.Receive(pipe, selected, Progress, active);
                    success = true;
                }
                catch (Exception) { }
                finally
                {
                    Cancel();
                    Post(delegate {
                        select.Enabled = false;
                        stop.Text = "关闭";
                        if (success) bar.Value = 100;
                        status.Text = success ? "已传输并通过 SHA-256 校验。文件不会自动打开。" : pairingRevoked ?
                            "手机配对已撤销，传输已停止。" :
                            v2 && !send ?
                            "接收未确认完成。请先检查同名文件和剩余空间。\n重开互传，选回原文件和目录，可继续已核验的断点。\n断点异常或被占用时请保留原文件，改选空目录重试。" :
                            "连接已结束或未确认完成。请核对配对状态、文件大小和同名文件后重新打开。";
                    });
                }
            }
        }

        protected override void Dispose(bool disposing)
        {
            if (disposing) { SystemEvents.SessionSwitch -= Locked; PhoneTrust.Revoked -= PhoneRevoked; if (pipe != null) Cancel(); }
            base.Dispose(disposing);
        }
    }
}
