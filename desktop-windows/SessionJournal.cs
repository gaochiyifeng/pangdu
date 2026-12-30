using System;
using System.Collections.Generic;
using System.Linq;

namespace Pangdu.Link
{
    internal enum SessionEvent
    {
        Started, Connected, Resumed, Disconnected, Requested, Permission, Resolved, CancelRequested,
        Finished, Cancelled, Unsuccessful, Stopped, TerminalStarted, ReadOnly, Refused, ReadingEnded, TerminalStopped,
        InputAllowed, InputRevoked
    }

    // No payload, identifier, executable, directory, reply, authentication data or raw tool error enters this log.
    internal sealed class SessionJournal
    {
        private static readonly string[] Labels = {
            "已在电脑开启托管", "手机已连接", "手机已回到同一会话", "手机已断开，电脑保留会话",
            "收到新任务", "等待手机确认权限", "手机已处理权限请求", "已请求中止任务", "本轮已结束",
            "本轮已取消", "本轮未完成", "本机托管已停止", "本机终端已启动", "允许手机只读查看",
            "已拒绝查看", "终端分享已结束", "本机终端已停止", "已允许手机输入", "已撤销手机输入"
        };
        private readonly Queue<string> entries = new Queue<string>();
        private readonly object gate = new object();
        private bool ended, detached, connected, requested, permission;
        private int revision;

        internal void Mark(SessionEvent kind)
        {
            lock (gate)
            {
                if (ended) return;
                if (entries.Count == 40) entries.Dequeue();
                entries.Enqueue(DateTime.Now.ToString("HH:mm:ss") + "    " + Labels[(int)kind]);
                ++revision;
                switch (kind)
                {
                    case SessionEvent.Connected:
                    case SessionEvent.Resumed: connected = true; detached = false; break;
                    case SessionEvent.Disconnected: connected = false; detached = true; break;
                    case SessionEvent.Requested: requested = true; break;
                    case SessionEvent.Permission: permission = true; break;
                    case SessionEvent.Resolved: permission = false; break;
                    case SessionEvent.Finished:
                    case SessionEvent.Cancelled:
                    case SessionEvent.Unsuccessful: requested = permission = false; break;
                    case SessionEvent.Stopped:
                    case SessionEvent.TerminalStopped: ended = true; break;
                }
            }
        }
        internal string Status
        {
            get
            {
                lock (gate)
                {
                    if (ended) return "会话已停止";
                    string link = connected ? "手机已连接" : detached ? "手机已断开，可恢复" : "等待手机连接";
                    return link + (permission ? " · 等待手机确认" : requested ? " · 正在处理" : " · 空闲");
                }
            }
        }
        internal int Revision { get { lock (gate) return revision; } }
        internal string[] Recent() { lock (gate) return entries.Reverse().ToArray(); }
        internal void Clear() { lock (gate) { entries.Clear(); ++revision; } }
    }
}
