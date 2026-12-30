// Copyright (c) 2026 Pangdu (胖嘟). Dual-licensed under GNU GPL-3.0-only OR Pangdu Commercial License (see LICENSE and NOTICE).
// Sleek Win11 PC -> Phone live viewer & mouse/keyboard remote control window.

using System;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.IO;
using System.Runtime.InteropServices;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace Pangdu.Link
{
    internal sealed class PhoneCanvasPanel : Panel
    {
        internal PhoneCanvasPanel()
        {
            DoubleBuffered = true;
            ResizeRedraw = true;
            SetStyle(ControlStyles.AllPaintingInWmPaint | ControlStyles.OptimizedDoubleBuffer | ControlStyles.UserPaint, true);
        }
    }

    internal sealed class PhoneRemoteWindow : Form
    {
        [DllImport("dwmapi.dll")]
        private static extern int DwmSetWindowAttribute(IntPtr hwnd, int attr, ref int attrValue, int attrSize);

        private readonly PhoneRemoteClient client = new PhoneRemoteClient();
        private readonly PhoneCanvasPanel canvas = new PhoneCanvasPanel();
        private readonly Label statusLabel = new Label();
        private readonly Label warnBanner = new Label();
        private readonly TextBox textInput = new TextBox();
        private readonly Button btnQuality = new Button();
        private readonly System.Windows.Forms.Timer fpsTimer = new System.Windows.Forms.Timer { Interval = 1000 };

        private readonly object frameLock = new object();
        private Bitmap currentFrame;
        private Rectangle renderRect = Rectangle.Empty;
        private int frameCountSec;
        private bool hdMode;
        private string routeSummary = "连接中…";
        private string phoneName = "Android 手机";

        private bool pointerDown;
        private Point downPoint;
        private DateTime downTimeUtc;

        internal PhoneRemoteWindow(string targetCodeOrIp, string password)
        {
            Text = "胖嘟 · 电脑控手机 (PC→手机)";
            StartPosition = FormStartPosition.CenterScreen;
            Size = new Size(460, 840);
            MinimumSize = new Size(380, 620);
            BackColor = Color.FromArgb(246, 245, 250);
            Font = new Font("Microsoft YaHei UI", 9.5f);
            KeyPreview = true;

            HandleCreated += (s, e) => ApplyLightWin11Chrome();
            Shown += (s, e) => ApplyLightWin11Chrome();

            // Top status bar
            var topBar = new Panel { Dock = DockStyle.Top, Height = 36, BackColor = Color.White, Padding = new Padding(12, 0, 12, 0) };
            statusLabel.Dock = DockStyle.Fill;
            statusLabel.TextAlign = ContentAlignment.MiddleLeft;
            statusLabel.ForeColor = Color.FromArgb(30, 27, 46);
            statusLabel.Font = new Font("Microsoft YaHei UI", 9.5f, FontStyle.Bold);
            statusLabel.Text = "正在连接手机…";
            topBar.Controls.Add(statusLabel);

            warnBanner.Dock = DockStyle.Top;
            warnBanner.Height = 28;
            warnBanner.Visible = false;
            warnBanner.BackColor = Color.FromArgb(255, 247, 237);
            warnBanner.ForeColor = Color.FromArgb(154, 52, 18);
            warnBanner.TextAlign = ContentAlignment.MiddleCenter;
            warnBanner.Font = new Font("Microsoft YaHei UI", 8.5f);

            // Bottom control bar (Navigation + Text Input + Quality + Screenshot)
            var bottomPanel = new Panel { Dock = DockStyle.Bottom, Height = 92, BackColor = Color.White, Padding = new Padding(10, 6, 10, 8) };
            var textRow = new Panel { Dock = DockStyle.Top, Height = 32 };
            textInput.Dock = DockStyle.Fill;
            textInput.Font = new Font("Microsoft YaHei UI", 9.5f);
            textInput.BorderStyle = BorderStyle.FixedSingle;
            var btnSendText = MakeFlatBtn("发送文字", true, 76);
            btnSendText.Dock = DockStyle.Right;
            btnSendText.Click += delegate { SendTypedText(); };
            textInput.KeyDown += (s, e) => {
                if (e.KeyCode == Keys.Enter) { e.SuppressKeyPress = true; SendTypedText(); }
            };
            var textPad = new Panel { Dock = DockStyle.Fill, Padding = new Padding(0, 2, 6, 2) };
            textPad.Controls.Add(textInput);
            textRow.Controls.Add(textPad);
            textRow.Controls.Add(btnSendText);

            var navRow = new FlowLayoutPanel {
                Dock = DockStyle.Bottom, Height = 40, FlowDirection = FlowDirection.LeftToRight,
                WrapContents = false, BackColor = Color.White, Padding = new Padding(0, 6, 0, 0)
            };
            var btnBack = MakeFlatBtn("← 返回", false, 64);
            btnBack.Click += delegate { client.SendKey("back"); };
            var btnHome = MakeFlatBtn("⌂ 主页", false, 64);
            btnHome.Click += delegate { client.SendKey("home"); };
            var btnRecents = MakeFlatBtn("▢ 多任务", false, 70);
            btnRecents.Click += delegate { client.SendKey("recents"); };
            var btnNotif = MakeFlatBtn("▾ 通知", false, 58);
            btnNotif.Click += delegate { client.SendKey("notifications"); };

            btnQuality.Text = "流畅";
            btnQuality.FlatStyle = FlatStyle.Flat;
            btnQuality.FlatAppearance.BorderColor = Color.FromArgb(228, 224, 240);
            btnQuality.BackColor = Color.FromArgb(246, 245, 250);
            btnQuality.ForeColor = Color.FromArgb(79, 70, 229);
            btnQuality.Size = new Size(52, 30);
            btnQuality.Margin = new Padding(0, 0, 6, 0);
            btnQuality.Cursor = Cursors.Hand;
            btnQuality.Click += delegate {
                hdMode = !hdMode;
                btnQuality.Text = hdMode ? "高清" : "流畅";
                client.SendQuality(hdMode);
            };

            var btnSnap = MakeFlatBtn("截屏", false, 52);
            btnSnap.Click += delegate { SaveScreenshot(); };

            navRow.Controls.AddRange(new Control[] { btnBack, btnHome, btnRecents, btnNotif, btnQuality, btnSnap });
            bottomPanel.Controls.Add(textRow);
            bottomPanel.Controls.Add(navRow);

            // Center dark phone canvas
            canvas.Dock = DockStyle.Fill;
            canvas.BackColor = Color.FromArgb(18, 18, 24);
            canvas.Cursor = Cursors.Hand;
            canvas.Paint += OnCanvasPaint;
            canvas.MouseDown += OnCanvasMouseDown;
            canvas.MouseUp += OnCanvasMouseUp;
            canvas.MouseWheel += OnCanvasMouseWheel;

            Controls.Add(canvas);
            Controls.Add(warnBanner);
            Controls.Add(topBar);
            Controls.Add(bottomPanel);

            KeyDown += (s, e) => {
                if (ActiveControl == textInput) return;
                if (e.KeyCode == Keys.Escape) { client.SendKey("back"); e.Handled = true; }
            };

            client.HelloReceived += info => {
                BeginInvoke((Action)(() => {
                    phoneName = info.DeviceName;
                    routeSummary = info.RouteLabel;
                    Text = "胖嘟 · 控制手机 · " + phoneName;
                    statusLabel.Text = "● 已连 " + phoneName + " · " + routeSummary;
                    statusLabel.ForeColor = Color.FromArgb(21, 128, 61);
                    if (!info.A11yReady)
                    {
                        warnBanner.Text = "手机尚未开启「胖嘟 · 手机控制」无障碍服务（当前仅预览画面，开启后可点击滑动）";
                        warnBanner.Visible = true;
                    }
                    else
                    {
                        warnBanner.Visible = false;
                    }
                }));
            };
            client.FrameReceived += (bmp, w, h) => {
                lock (frameLock)
                {
                    if (currentFrame != null) currentFrame.Dispose();
                    currentFrame = bmp;
                    frameCountSec++;
                }
                if (!IsDisposed && IsHandleCreated)
                {
                    try { BeginInvoke((Action)(() => canvas.Invalidate())); } catch { }
                }
            };
            client.StatusReceived += (msg, a11yReady) => {
                if (!IsDisposed && IsHandleCreated)
                {
                    BeginInvoke((Action)(() => {
                        if (!String.IsNullOrWhiteSpace(msg))
                        {
                            warnBanner.Text = msg;
                            warnBanner.Visible = true;
                        }
                        else if (a11yReady)
                        {
                            warnBanner.Visible = false;
                        }
                    }));
                }
            };
            client.Disconnected += reason => {
                if (!IsDisposed && IsHandleCreated)
                {
                    BeginInvoke((Action)(() => {
                        statusLabel.Text = "○ 已断开：" + reason;
                        statusLabel.ForeColor = Color.FromArgb(185, 28, 28);
                    }));
                }
            };

            fpsTimer.Tick += delegate {
                int fps;
                lock (frameLock) { fps = frameCountSec; frameCountSec = 0; }
                if (fps > 0)
                {
                    statusLabel.Text = "● " + phoneName + " · " + routeSummary + " · " + fps + " FPS（左键点/拖 · 右键返回）";
                }
            };
            fpsTimer.Start();

            FormClosed += delegate {
                fpsTimer.Stop();
                client.Dispose();
                lock (frameLock)
                {
                    if (currentFrame != null) { currentFrame.Dispose(); currentFrame = null; }
                }
            };

            Task.Run(() => {
                try
                {
                    client.Connect(targetCodeOrIp, password, msg => {
                        if (!IsDisposed && IsHandleCreated)
                        {
                            try { BeginInvoke((Action)(() => { statusLabel.Text = msg; })); } catch { }
                        }
                    });
                }
                catch (Exception ex)
                {
                    if (!IsDisposed && IsHandleCreated)
                    {
                        try
                        {
                            BeginInvoke((Action)(() => {
                                statusLabel.Text = "连接失败：" + ex.Message;
                                statusLabel.ForeColor = Color.FromArgb(185, 28, 28);
                            }));
                        }
                        catch { }
                    }
                }
            });
        }

        private void ApplyLightWin11Chrome()
        {
            try
            {
                if (!IsHandleCreated) return;
                int zero = 0;
                int round = 2;
                int cap = ColorTranslator.ToWin32(Color.FromArgb(246, 245, 250));
                int txt = ColorTranslator.ToWin32(Color.FromArgb(30, 27, 46));
                int brd = ColorTranslator.ToWin32(Color.FromArgb(228, 224, 240));
                DwmSetWindowAttribute(Handle, 20, ref zero, 4);
                DwmSetWindowAttribute(Handle, 33, ref round, 4);
                DwmSetWindowAttribute(Handle, 34, ref brd, 4);
                DwmSetWindowAttribute(Handle, 35, ref cap, 4);
                DwmSetWindowAttribute(Handle, 36, ref txt, 4);
            }
            catch { }
        }

        private static Button MakeFlatBtn(string text, bool primary, int width)
        {
            var b = new Button {
                Text = text,
                Size = new Size(width, 30),
                FlatStyle = FlatStyle.Flat,
                Margin = new Padding(0, 0, 6, 0),
                Cursor = Cursors.Hand,
                BackColor = primary ? Color.FromArgb(91, 69, 232) : Color.FromArgb(246, 245, 250),
                ForeColor = primary ? Color.White : Color.FromArgb(30, 27, 46)
            };
            b.FlatAppearance.BorderColor = primary ? Color.FromArgb(91, 69, 232) : Color.FromArgb(228, 224, 240);
            return b;
        }

        private void SendTypedText()
        {
            string val = textInput.Text;
            if (String.IsNullOrEmpty(val)) return;
            client.SendText(val);
            textInput.Text = "";
        }

        private void SaveScreenshot()
        {
            Bitmap copy = null;
            lock (frameLock)
            {
                if (currentFrame != null) copy = new Bitmap(currentFrame);
            }
            if (copy == null) return;
            try
            {
                string dir = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.DesktopDirectory));
                string file = Path.Combine(dir, "pangdu-phone-" + DateTime.Now.ToString("yyyyMMdd-HHmmss") + ".png");
                copy.Save(file, System.Drawing.Imaging.ImageFormat.Png);
                MessageBox.Show(this, "手机截屏已保存到桌面：\n" + file, "胖嘟 · 电脑控手机");
            }
            catch (Exception ex)
            {
                MessageBox.Show(this, "保存截屏失败：" + ex.Message, "胖嘟 · 电脑控手机");
            }
            finally { copy.Dispose(); }
        }

        private void OnCanvasPaint(object sender, PaintEventArgs e)
        {
            e.Graphics.Clear(canvas.BackColor);
            lock (frameLock)
            {
                if (currentFrame == null)
                {
                    using (var b = new SolidBrush(Color.FromArgb(180, 180, 196)))
                    using (var sf = new StringFormat { Alignment = StringAlignment.Center, LineAlignment = StringAlignment.Center })
                    {
                        e.Graphics.DrawString("等待手机画面传输…\n请在手机「设备 → 电脑控手机」点击开启", Font, b, canvas.ClientRectangle, sf);
                    }
                    renderRect = Rectangle.Empty;
                    return;
                }
                int cw = canvas.ClientSize.Width;
                int ch = canvas.ClientSize.Height;
                if (cw <= 0 || ch <= 0) return;
                float scale = Math.Min((float)cw / currentFrame.Width, (float)ch / currentFrame.Height);
                int rw = Math.Max(1, (int)(currentFrame.Width * scale));
                int rh = Math.Max(1, (int)(currentFrame.Height * scale));
                int rx = (cw - rw) / 2;
                int ry = (ch - rh) / 2;
                renderRect = new Rectangle(rx, ry, rw, rh);
                e.Graphics.InterpolationMode = InterpolationMode.Bilinear;
                e.Graphics.DrawImage(currentFrame, renderRect);
            }
        }

        private bool TryMapPoint(Point p, out double nx, out double ny)
        {
            nx = 0; ny = 0;
            if (renderRect.Width <= 0 || renderRect.Height <= 0) return false;
            if (!renderRect.Contains(p)) return false;
            nx = (double)(p.X - renderRect.X) / renderRect.Width;
            ny = (double)(p.Y - renderRect.Y) / renderRect.Height;
            return true;
        }

        private void OnCanvasMouseDown(object sender, MouseEventArgs e)
        {
            canvas.Focus();
            if (e.Button == MouseButtons.Right)
            {
                client.SendKey("back");
                return;
            }
            if (e.Button == MouseButtons.Left && renderRect.Contains(e.Location))
            {
                pointerDown = true;
                downPoint = e.Location;
                downTimeUtc = DateTime.UtcNow;
            }
        }

        private void OnCanvasMouseUp(object sender, MouseEventArgs e)
        {
            if (e.Button != MouseButtons.Left || !pointerDown) return;
            pointerDown = false;
            double x1, y1, x2, y2;
            if (!TryMapPoint(downPoint, out x1, out y1)) return;
            Point endPt = new Point(
                Math.Max(renderRect.Left, Math.Min(renderRect.Right - 1, e.Location.X)),
                Math.Max(renderRect.Top, Math.Min(renderRect.Bottom - 1, e.Location.Y))
            );
            if (!TryMapPoint(endPt, out x2, out y2)) return;

            int dx = Math.Abs(endPt.X - downPoint.X);
            int dy = Math.Abs(endPt.Y - downPoint.Y);
            int elapsedMs = (int)Math.Max(60, Math.Min(1200, (DateTime.UtcNow - downTimeUtc).TotalMilliseconds));
            if (dx < 8 && dy < 8)
            {
                if (elapsedMs >= 450) client.SendLongPress(x1, y1);
                else client.SendTap(x1, y1);
            }
            else
            {
                client.SendSwipe(x1, y1, x2, y2, Math.Max(140, Math.Min(650, elapsedMs)));
            }
        }

        private void OnCanvasMouseWheel(object sender, MouseEventArgs e)
        {
            double nx, ny;
            if (!TryMapPoint(e.Location, out nx, out ny)) { nx = 0.5; ny = 0.5; }
            if (e.Delta > 0) client.SendSwipe(nx, 0.35, nx, 0.72, 220);
            else client.SendSwipe(nx, 0.72, nx, 0.35, 220);
        }
    }
}
