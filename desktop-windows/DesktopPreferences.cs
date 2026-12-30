using System;
using System.Collections.Generic;
using System.IO;
using System.Runtime.InteropServices;
using System.Text;

namespace Pangdu.Link
{
    internal enum ShortcutState { Off, Enabled, Conflict, Unavailable }

    // A visible, current-user Startup shortcut opens only the welcome window on login.
    // Selection is opt-in. No registry, scheduled task, service, file-based settings or global startup.
    internal sealed class LoginShortcut
    {
        private const string Description = "Pangdu Link Startup Companion";
        internal const string Argument = "--welcome";
        private readonly string executable;
        private readonly string file;
        internal LoginShortcut(string folder, string path)
        {
            executable = Path.GetFullPath(path);
            if (String.IsNullOrWhiteSpace(folder) || !Path.IsPathRooted(folder)) return;
            file = Path.Combine(Path.GetFullPath(folder), "PangduLink.lnk");
        }

        private bool OwnedLink(bool create)
        {
            object shell = null, shortcut = null;
            try
            {
                shell = Activator.CreateInstance(Type.GetTypeFromProgID("WScript.Shell", true));
                shortcut = ((dynamic)shell).CreateShortcut(file);
                dynamic link = shortcut;
                if (create)
                {
                    link.TargetPath = executable;
                    link.WorkingDirectory = Path.GetDirectoryName(executable);
                    link.Arguments = Argument;
                    link.WindowStyle = 1;
                    link.Description = Description;
                    link.Save();
                }
                return String.Equals((string)link.TargetPath, executable, StringComparison.OrdinalIgnoreCase) &&
                    (string)link.Arguments == Argument && (string)link.Description == Description;
            }
            finally
            {
                if (shortcut != null) Marshal.FinalReleaseComObject(shortcut);
                if (shell != null) Marshal.FinalReleaseComObject(shell);
            }
        }

        internal ShortcutState State()
        {
            try
            {
                if (file == null || !Directory.Exists(Path.GetDirectoryName(file))) return ShortcutState.Unavailable;
                if (!File.Exists(file)) return Directory.Exists(file) ? ShortcutState.Conflict : ShortcutState.Off;
                if ((File.GetAttributes(file) & FileAttributes.ReparsePoint) != 0) return ShortcutState.Conflict;
                return OwnedLink(false) ? ShortcutState.Enabled : ShortcutState.Conflict;
            }
            catch (Exception) { return ShortcutState.Unavailable; }
        }

        // Compare expected state again after the user confirmation. Never overwrite a different file.
        internal bool Change(ShortcutState previous, bool enable)
        {
            if (previous != State() || (previous != ShortcutState.Off && previous != ShortcutState.Enabled)) return false;
            try
            {
                if (enable && previous == ShortcutState.Off)
                {
                    if (!File.Exists(executable) || !OwnedLink(true)) return false;
                }
                if (!enable && previous == ShortcutState.Enabled) File.Delete(file);
                return State() == (enable ? ShortcutState.Enabled : ShortcutState.Off);
            }
            catch (Exception) { return false; }
        }
    }

    internal enum DesktopEvent { Opened, Refreshed, Started, Ended, Failed, StartupAdded, StartupRemoved, Minimized, Restored }

    // Deliberately accepts no free-form messages, process output, paths, addresses, or error text.
    internal sealed class LocalDiagnostics
    {
        private static readonly string[] Labels = { "打开助手", "刷新电脑信息", "本机已允许智能体会话", "会话已停止",
            "未能启动智能体", "已添加登录启动快捷方式", "已移除登录启动快捷方式", "收到托盘", "恢复窗口" };
        private readonly Queue<string> entries = new Queue<string>();
        internal void Add(DesktopEvent value)
        {
            if (entries.Count >= 20) entries.Dequeue();
            entries.Enqueue(DateTime.Now.ToString("HH:mm:ss") + "  " + Labels[(int)value]);
        }
        internal void Clear() { entries.Clear(); }
        internal string Describe(LocalInfo info, bool hosted, ShortcutState login)
        {
            var text = new StringBuilder();
            text.AppendLine("本机状态 · 胖嘟连接助手 0.014");
            text.AppendLine(info.Service == "OpenSSH 正在运行" ? "OpenSSH 正在运行" : "OpenSSH 未运行或状态不可用");
            text.AppendLine(info.Fingerprint.Length > 0 ? "已读取公开指纹" : "未读取到公开指纹");
            text.AppendLine("可选地址数  " + info.Addresses.Count);
            text.AppendLine(hosted ? "智能体会话运行中" : "当前没有托管会话");
            text.AppendLine("登录启动快捷方式  " + (login == ShortcutState.Enabled ? "已添加" :
                login == ShortcutState.Off ? "未添加" : login == ShortcutState.Conflict ? "同名项目冲突" : "无法核对"));
            text.AppendLine().AppendLine("本次运行记录");
            if (entries.Count == 0) text.AppendLine("暂无记录");
            foreach (string line in entries) text.AppendLine(line);
            return text.ToString();
        }
    }
}
