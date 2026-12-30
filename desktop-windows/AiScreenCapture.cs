using System;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Drawing.Imaging;
using System.IO;
using System.Linq;
using System.Runtime.InteropServices;
using System.Windows.Forms;

namespace Pangdu.Link
{
    /// <summary>
    /// Single-frame monitor capture strictly for Chat AI vision (`pc_screenshot` tool).
    /// All remote desktop streaming uses the native 60FPS + Audio P2P engine (`PangduRemote.exe`).
    /// </summary>
    internal static class AiScreenCapture
    {
        [StructLayout(LayoutKind.Sequential)]
        private struct POINT { public int X, Y; }
        [StructLayout(LayoutKind.Sequential)]
        private struct CURSORINFO
        {
            public int cbSize;
            public int flags;
            public IntPtr hCursor;
            public POINT ptScreenPos;
        }
        [DllImport("user32.dll")]
        private static extern bool GetCursorInfo(ref CURSORINFO pci);
        [DllImport("user32.dll")]
        private static extern bool DrawIconEx(IntPtr hdc, int xLeft, int yTop, IntPtr hIcon,
            int cxWidth, int cyHeight, int istepIfAniCur, IntPtr hbrFlickerFreeDraw, int diFlags);

        private static readonly ImageCodecInfo JpegCodec =
            ImageCodecInfo.GetImageEncoders().FirstOrDefault(c => c.MimeType == "image/jpeg");

        internal static Screen PickMonitor(int monitorIndex, out int actualIndex)
        {
            var all = Screen.AllScreens;
            if (all == null || all.Length == 0)
            {
                actualIndex = 0;
                return Screen.PrimaryScreen;
            }
            if (monitorIndex < 0 || monitorIndex >= all.Length)
            {
                int pri = Array.IndexOf(all, Screen.PrimaryScreen);
                actualIndex = pri >= 0 ? pri : 0;
                return all[actualIndex];
            }
            actualIndex = monitorIndex;
            return all[monitorIndex];
        }

        internal static byte[] CaptureSingleFrameForAi(int monitorIndex, int maxWidth, long quality,
            out int outW, out int outH, out int actualIndex)
        {
            outW = 0;
            outH = 0;
            var scr = PickMonitor(monitorIndex, out actualIndex);
            var b = scr.Bounds;
            if (b.Width <= 0 || b.Height <= 0) return null;

            using (var raw = new Bitmap(b.Width, b.Height, PixelFormat.Format24bppRgb))
            {
                using (var g = Graphics.FromImage(raw))
                {
                    g.CopyFromScreen(b.Left, b.Top, 0, 0, b.Size, CopyPixelOperation.SourceCopy);
                    try
                    {
                        var ci = new CURSORINFO { cbSize = Marshal.SizeOf(typeof(CURSORINFO)) };
                        if (GetCursorInfo(ref ci) && (ci.flags & 0x00000001) != 0 && ci.hCursor != IntPtr.Zero)
                        {
                            int cx = ci.ptScreenPos.X - b.Left;
                            int cy = ci.ptScreenPos.Y - b.Top;
                            if (cx >= -32 && cy >= -32 && cx <= b.Width + 32 && cy <= b.Height + 32)
                            {
                                IntPtr hdc = g.GetHdc();
                                try { DrawIconEx(hdc, cx, cy, ci.hCursor, 0, 0, 0, IntPtr.Zero, 0x0003); }
                                finally { g.ReleaseHdc(hdc); }
                            }
                        }
                    }
                    catch { }
                }

                int tw = b.Width;
                int th = b.Height;
                if (maxWidth > 0 && tw > maxWidth)
                {
                    double ratio = (double)maxWidth / tw;
                    tw = maxWidth;
                    th = Math.Max(1, (int)Math.Round(th * ratio));
                }
                outW = tw;
                outH = th;

                Bitmap toEncode = raw;
                Bitmap resized = null;
                try
                {
                    if (tw != b.Width || th != b.Height)
                    {
                        resized = new Bitmap(tw, th, PixelFormat.Format24bppRgb);
                        using (var rg = Graphics.FromImage(resized))
                        {
                            rg.InterpolationMode = InterpolationMode.Bilinear;
                            rg.CompositingQuality = CompositingQuality.HighSpeed;
                            rg.DrawImage(raw, 0, 0, tw, th);
                        }
                        toEncode = resized;
                    }
                    using (var ms = new MemoryStream(65536))
                    {
                        if (JpegCodec != null)
                        {
                            using (var ep = new EncoderParameters(1))
                            {
                                ep.Param[0] = new EncoderParameter(Encoder.Quality, Math.Max(30L, Math.Min(92L, quality)));
                                toEncode.Save(ms, JpegCodec, ep);
                            }
                        }
                        else
                        {
                            toEncode.Save(ms, ImageFormat.Jpeg);
                        }
                        return ms.ToArray();
                    }
                }
                finally
                {
                    if (resized != null) resized.Dispose();
                }
            }
        }
    }
}
