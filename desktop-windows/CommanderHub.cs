using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Net;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading.Tasks;
using System.Web.Script.Serialization;

namespace Pangdu.Link
{
    internal sealed class CommanderConfig
    {
        internal string Mode = "local_cli"; // "api" | "local_cli"
        internal string ApiModel = "";
        internal string ApiBaseUrl = "";
        internal string ApiKey = "";
        internal string LocalCliTool = "claude"; // "claude" | "codex" | "antigravity" | "gemini"
        internal bool AutoFeedback = true;
        internal bool SyncNativeCliHistory = true;

        internal string MaskedKey()
        {
            string k = (ApiKey ?? "").Trim();
            if (k.Length == 0) return "未填写（当前优先使用本机已登录 AI 账号）";
            if (k.Length <= 10) return "••••••••";
            return k.Substring(0, 5) + "••••••••" + k.Substring(k.Length - 4);
        }

        internal bool HasRealCloudApiKey()
        {
            return !String.IsNullOrWhiteSpace(ApiKey) && !String.IsNullOrWhiteSpace(ApiBaseUrl);
        }

        internal string BadgeText()
        {
            if (Mode == "api" && HasRealCloudApiKey())
                return "API · " + (String.IsNullOrWhiteSpace(ApiModel) ? "GPT-6.3 Astra" : ApiModel);
            string tool = LocalCliTool == "claude" ? "Claude Code"
                : LocalCliTool == "codex" ? "Codex CLI"
                : LocalCliTool == "antigravity" ? "Antigravity"
                : LocalCliTool == "gemini" ? "Gemini CLI" : LocalCliTool;
            if (Mode == "api") return "本机直连 · " + tool + "（未填 API Key）";
            return "本机账号 · " + tool;
        }

        internal object ToDto()
        {
            return new {
                mode = Mode,
                apiModel = ApiModel,
                apiBaseUrl = ApiBaseUrl,
                apiKeyMasked = MaskedKey(),
                hasApiKey = HasRealCloudApiKey(),
                localCliTool = LocalCliTool,
                autoFeedback = AutoFeedback,
                syncNativeCliHistory = SyncNativeCliHistory,
                badge = BadgeText()
            };
        }
    }

    internal sealed class CommanderFeedbackCard
    {
        internal string Id = "";
        internal string SessionId = "";
        internal string Label = "";
        internal string State = "done"; // "wait" | "done" | "error" | "resolved"
        internal string Title = "";
        internal string Detail = "";
        internal string NativeResumeCmd = "";
        internal DateTime At = DateTime.Now;

        internal object ToDto()
        {
            return new {
                id = Id,
                sessionId = SessionId,
                label = Label,
                state = State,
                title = Title,
                detail = Detail,
                nativeResumeCmd = NativeResumeCmd,
                time = At.ToString("HH:mm:ss")
            };
        }
    }

    internal sealed class CommanderMessage
    {
        internal string Id = "";
        internal string Role = "ai"; // "user" | "ai"
        internal string Text = "";
        internal string Source = "desktop"; // "desktop" | "phone" | "system"
        internal DateTime At = DateTime.Now;
        internal List<CommanderFeedbackCard> FeedbackCards = new List<CommanderFeedbackCard>();

        internal object ToDto()
        {
            return new {
                id = Id,
                role = Role,
                text = Text,
                source = Source,
                time = At.ToString("HH:mm:ss"),
                feedbackCards = FeedbackCards.Select(c => c.ToDto()).ToArray()
            };
        }
    }

    /// <summary>
    /// Real AI Commander orchestrator:
    /// - When Cloud API Key is configured and Mode=="api": calls the real OpenAI-compatible `/chat/completions` API,
    ///   converses intelligently, and executes any explicit `[DISPATCH:agent] prompt` or `[SHELL] cmd` actions.
    /// - When using Local CLI account (or when no API Key is set): NEVER fakes an API response and NEVER dumps
    ///   Chinese prose into PowerShell! Only dispatches to ACTUALLY installed AI CLIs (e.g., Claude Code) passing the
    ///   task cleanly via CLI `-p` + `--session-id` (saved natively in `~/.claude`), and honestly reports uninstalled tools.
    /// </summary>
    internal sealed class CommanderHub
    {
        private static readonly Regex ConfirmPromptRx = new Regex(
            @"(?i)(\(y/n\)|\[y/n\]|\[Y/n\]|\[y/N\]|confirm\b.*\?|proceed\?|allow\s+.*\?|continue\?|overwrite\s+.*\?|press\s+y\b)",
            RegexOptions.Compiled);

        private static readonly Regex DispatchTagRx = new Regex(
            @"^\s*\[DISPATCH:([a-zA-Z0-9_-]+)\]\s*(.+)$",
            RegexOptions.Multiline | RegexOptions.Compiled);

        private static readonly Regex ShellTagRx = new Regex(
            @"^\s*\[SHELL\]\s*(.+)$",
            RegexOptions.Multiline | RegexOptions.Compiled);

        private static readonly Regex SecretBearerRx = new Regex(@"(?i)\bBearer\s+[A-Za-z0-9._\-+/=]{8,}", RegexOptions.Compiled);
        private static readonly Regex SecretSkRx = new Regex(@"\b(?:sk|pk|rk)-[A-Za-z0-9_\-]{12,}", RegexOptions.Compiled);
        private static readonly Regex SecretKvRx = new Regex(@"(?i)\b(password|passwd|pwd|api_?key|secret|token)\s*[:=]\s*[^\s,;""']{4,}", RegexOptions.Compiled);
        private static readonly Regex SecretPemRx = new Regex(@"-----BEGIN [A-Z ]*PRIVATE KEY-----[\s\S]*?-----END [A-Z ]*PRIVATE KEY-----", RegexOptions.Compiled);

        // Hard guardrail: NEVER forward API keys, VPS passwords, bearer tokens, or private keys to cloud LLMs.
        internal static string SanitizeSecretsForLlm(string input)
        {
            if (String.IsNullOrEmpty(input)) return "";
            string s = SecretPemRx.Replace(input, "<REDACTED_PRIVATE_KEY>");
            s = SecretBearerRx.Replace(s, "Bearer <REDACTED_TOKEN>");
            s = SecretSkRx.Replace(s, "<REDACTED_API_KEY>");
            s = SecretKvRx.Replace(s, "$1=<REDACTED>");
            return s;
        }

        // Prevent natural-language Chinese prose from ever being accidentally piped into raw PowerShell.
        internal static bool IsLikelyNaturalLanguageProse(string cmd)
        {
            string s = (cmd ?? "").Trim();
            if (s.Length == 0) return true;
            char first = s[0];
            if (first >= 0x4E00 && first <= 0x9FFF) return true;
            int cjkCount = 0;
            foreach (char c in s) if (c >= 0x4E00 && c <= 0x9FFF) cjkCount++;
            bool hasQuotes = s.Contains("\"") || s.Contains("'");
            return !hasQuotes && cjkCount >= 4;
        }

        // Read-only local onboarding snapshot for AI Setup Assistant (zero secrets included).
        internal object BuildOnboardingDiagnostics()
        {
            var installedAi = DiscoverInstalledAiClis();
            string lanIp = LanNetwork.BestLanAddress();
            string meshIp = LanNetwork.BestMeshAddress();
            var primary = owner.Prefs.RelayPool.ActivePrimary();
            return new {
                lanIp = lanIp,
                meshIp = meshIp,
                hasTailscaleMesh = meshIp.Length > 0,
                hasClashTun = LanNetwork.HasProxyVirtualAdapter(),
                hasSelfHostedRelay = primary != null && !String.IsNullOrWhiteSpace(primary.IdServer),
                nativeEngineInstalled = NativeRemoteBridge.IsInstalled,
                installedAiClis = installedAi.Select(a => a.Id).ToArray(),
                workspaceCount = owner.Prefs.EffectiveWorkspaces().Count
            };
        }

        private readonly object gate = new object();
        private readonly AiControlHub owner;
        private readonly List<CommanderMessage> messages = new List<CommanderMessage>();
        private readonly Dictionary<string, DateTime> lastConfirmPromptAt = new Dictionary<string, DateTime>(StringComparer.OrdinalIgnoreCase);

        internal event Action Changed;

        internal CommanderHub(AiControlHub owner)
        {
            this.owner = owner;
            messages.Add(new CommanderMessage {
                Id = "cm-init",
                Role = "ai",
                Source = "system",
                Text = "AI 总指挥已就绪。直接发任务会自动调用本机已安装的 Claude Code 执行并在右侧实时直播输出（或点上方填写云端 API Key 开启对话式总指挥统筹）。"
            });
        }

        private void Notify()
        {
            var h = Changed;
            if (h != null) try { h(); } catch { }
        }

        internal CommanderConfig Config { get { return owner.Prefs.Commander; } }

        internal void UpdateConfig(string mode, string apiModel, string apiBaseUrl, string apiKey,
            string localCliTool, bool? autoFeedback, bool? syncNativeCliHistory)
        {
            var cfg = owner.Prefs.Commander;
            if (!String.IsNullOrWhiteSpace(mode))
                cfg.Mode = mode.Trim().ToLowerInvariant() == "local_cli" ? "local_cli" : "api";
            if (!String.IsNullOrWhiteSpace(apiModel)) cfg.ApiModel = apiModel.Trim();
            if (!String.IsNullOrWhiteSpace(apiBaseUrl)) cfg.ApiBaseUrl = apiBaseUrl.Trim();
            if (apiKey != null && !apiKey.Contains("••••")) cfg.ApiKey = apiKey.Trim();
            if (!String.IsNullOrWhiteSpace(localCliTool)) cfg.LocalCliTool = localCliTool.Trim().ToLowerInvariant();
            if (autoFeedback.HasValue) cfg.AutoFeedback = autoFeedback.Value;
            if (syncNativeCliHistory.HasValue) cfg.SyncNativeCliHistory = syncNativeCliHistory.Value;
            owner.NotifyExternalChange();
            Notify();
        }

        internal CommanderMessage[] SnapshotMessages()
        {
            lock (gate) return messages.ToArray();
        }

        internal object BuildStateDto()
        {
            return new {
                ok = true,
                config = Config.ToDto(),
                messages = SnapshotMessages().Select(m => m.ToDto()).ToArray(),
                sessions = owner.LiveAgents.Snapshot().Select(s => s.ToSummaryObject()).ToArray()
            };
        }

        internal void OnWorkerChunk(LiveAgentSession sess, string chunk)
        {
            if (sess == null || String.IsNullOrEmpty(chunk) || !Config.AutoFeedback) return;
            if (!ConfirmPromptRx.IsMatch(chunk)) return;
            lock (gate)
            {
                DateTime last;
                if (lastConfirmPromptAt.TryGetValue(sess.Id, out last) && (DateTime.Now - last).TotalSeconds < 5)
                    return;
                lastConfirmPromptAt[sess.Id] = DateTime.Now;
                string tail = sess.TailPreview(2);
                messages.Add(new CommanderMessage {
                    Id = "cm-fb-" + Guid.NewGuid().ToString("N").Substring(0, 6),
                    Role = "ai",
                    Source = "system",
                    Text = sess.Label + " 正在等待确认：",
                    FeedbackCards = new List<CommanderFeedbackCard> {
                        new CommanderFeedbackCard {
                            Id = "fc-" + Guid.NewGuid().ToString("N").Substring(0, 6),
                            SessionId = sess.Id,
                            Label = sess.Label,
                            State = "wait",
                            Title = "待确认 · " + sess.Label + "：" + (tail.Length > 0 ? tail.Replace("\n", " ") : "需要输入 y/n"),
                            Detail = tail,
                            NativeResumeCmd = sess.ResumeCommand
                        }
                    }
                });
                TrimMessagesLocked();
            }
            Notify();
        }

        internal void OnWorkerCompleted(LiveAgentSession sess, string finalState, int exitCode)
        {
            if (sess == null || !Config.AutoFeedback) return;
            lock (gate)
            {
                string tail = sess.TailPreview(3);
                bool ok = finalState == "done" && exitCode == 0;
                string icon = ok ? "✓" : finalState == "killed" ? "■" : "✕";
                string statusText = ok ? "已完成" : finalState == "killed" ? "已手动急停" : ("异常退出 (code=" + exitCode + ")");
                string previewLine = tail.Length > 0 ? tail.Replace("\n", " / ") : "";
                if (previewLine.Length > 120) previewLine = previewLine.Substring(0, 120) + "…";
                messages.Add(new CommanderMessage {
                    Id = "cm-done-" + Guid.NewGuid().ToString("N").Substring(0, 6),
                    Role = "ai",
                    Source = "system",
                    Text = sess.Label + " 执行结果回报：",
                    FeedbackCards = new List<CommanderFeedbackCard> {
                        new CommanderFeedbackCard {
                            Id = "fc-" + Guid.NewGuid().ToString("N").Substring(0, 6),
                            SessionId = sess.Id,
                            Label = sess.Label,
                            State = ok ? "done" : "error",
                            Title = icon + " " + sess.Label + " " + statusText + (previewLine.Length > 0 ? " · " + previewLine : ""),
                            Detail = tail,
                            NativeResumeCmd = sess.ResumeCommand
                        }
                    }
                });
                TrimMessagesLocked();
            }
            Notify();
        }

        internal bool ReplyFeedback(string sessionId, bool approve)
        {
            var sess = owner.LiveAgents.Find(sessionId);
            bool sent = sess != null && sess.WriteInput(approve ? "y\r" : "n\r");
            lock (gate)
            {
                foreach (var m in messages)
                {
                    foreach (var c in m.FeedbackCards)
                    {
                        if (String.Equals(c.SessionId, sessionId, StringComparison.OrdinalIgnoreCase) && c.State == "wait")
                        {
                            c.State = "resolved";
                            c.Title = (approve ? "✓ 已同意并下发 y → " : "✕ 已拒绝并下发 n → ") + c.Label;
                        }
                    }
                }
            }
            Notify();
            return sent;
        }

        private List<AgentProgram.DiscoveredAgent> DiscoverInstalledAiClis()
        {
            return AgentProgram.DiscoverAllAgents(Environment.GetEnvironmentVariable("PATH"), owner.Prefs.CustomAgents)
                .Where(a => a.Installed && a.Kind == "agent")
                .ToList();
        }

        /// <summary>
        /// Real AI Commander dispatch:
        /// 1. If Cloud API Key is configured and Mode == "api", calls the real LLM endpoint asynchronously to plan & dispatch.
        /// 2. Otherwise dispatches cleanly to ACTUALLY installed local AI CLIs (NEVER faking an uninstalled CLI with PowerShell!).
        /// </summary>
        internal CommanderMessage Dispatch(string text, string cwd, string source)
        {
            string clean = (text ?? "").Trim();
            if (clean.Length == 0) return null;

            lock (gate)
            {
                messages.Add(new CommanderMessage {
                    Id = "cm-u-" + Guid.NewGuid().ToString("N").Substring(0, 6),
                    Role = "user",
                    Source = source ?? "desktop",
                    Text = clean
                });
                TrimMessagesLocked();
            }
            Notify();

            // Real Cloud API mode when user actually supplied an API Key
            if (Config.Mode == "api" && Config.HasRealCloudApiKey())
            {
                var thinking = new CommanderMessage {
                    Id = "cm-api-" + Guid.NewGuid().ToString("N").Substring(0, 6),
                    Role = "ai",
                    Source = "system",
                    Text = "正在向 " + Config.ApiModel + " 请求统筹分析…"
                };
                lock (gate) { messages.Add(thinking); TrimMessagesLocked(); }
                Notify();

                Task.Run(() => RunCloudApiTurnAsync(thinking, clean, cwd, source ?? "desktop"));
                return thinking;
            }

            // Local CLI Account mode: ONLY run actually installed AI CLIs — NEVER dump Chinese into bare PowerShell!
            var installedAi = DiscoverInstalledAiClis();
            var installedIds = new HashSet<string>(installedAi.Select(a => a.Id.ToLowerInvariant()), StringComparer.OrdinalIgnoreCase);

            string lower = clean.ToLowerInvariant();
            var requested = new List<string>();
            if (lower.Contains("claude")) requested.Add("claude");
            if (lower.Contains("codex")) requested.Add("codex");
            if (lower.Contains("gemini")) requested.Add("gemini");

            var missingNames = new List<string>();
            var targets = new List<string>();
            foreach (string reqId in requested)
            {
                if (installedIds.Contains(reqId)) targets.Add(reqId);
                else missingNames.Add(reqId == "codex" ? "Codex CLI" : reqId == "claude" ? "Claude Code" : reqId == "gemini" ? "Gemini CLI" : reqId);
            }

            if (targets.Count == 0)
            {
                string preferred = (Config.LocalCliTool ?? "claude").ToLowerInvariant();
                if (installedIds.Contains(preferred)) targets.Add(preferred);
                else if (installedIds.Contains("claude")) targets.Add("claude");
                else if (installedIds.Contains("codex")) targets.Add("codex");
                else if (installedIds.Contains("gemini")) targets.Add("gemini");
                else if (installedAi.Count > 0) targets.Add(installedAi[0].Id.ToLowerInvariant());
            }

            if (targets.Count == 0)
            {
                var noToolReply = new CommanderMessage {
                    Id = "cm-no-" + Guid.NewGuid().ToString("N").Substring(0, 6),
                    Role = "ai",
                    Source = "system",
                    Text = "本机尚未检测到已安装的 AI 编程 CLI（Claude Code / Codex / Gemini），且未填写云端 API Key。\n请点上方「总指挥」填入 API Key，或先在电脑安装 Claude Code / Codex 后重试（普通命令行可直接点右侧「＋ 多开 → PowerShell」）。"
                };
                lock (gate) { messages.Add(noToolReply); TrimMessagesLocked(); }
                Notify();
                return noToolReply;
            }

            // Spawn fresh clean AI CLI worker(s) passing prompt directly via CLI args (NEVER dumping into PS>)
            var dispatched = new List<LiveAgentSession>();
            foreach (string agentId in targets.Distinct(StringComparer.OrdinalIgnoreCase))
            {
                var created = owner.LiveAgents.StartInteractive(agentId, cwd, owner.Prefs.AgentPermissionMode, source ?? "commander", clean);
                dispatched.Add(created);
            }

            var cards = dispatched.Select(s => new CommanderFeedbackCard {
                Id = "fc-" + Guid.NewGuid().ToString("N").Substring(0, 6),
                SessionId = s.Id,
                Label = s.Label,
                State = "done",
                Title = "● 已派发给 " + s.Label + "（" + Path.GetFileName(s.Cwd.TrimEnd('\\')) + "）",
                Detail = s.NativeHistoryNote,
                NativeResumeCmd = s.ResumeCommand
            }).ToList();

            string noteMissing = missingNames.Count > 0
                ? ("（提示：本机未安装 " + String.Join(" / ", missingNames) + "，已自动跳过，仅派发给已安装工具）\n")
                : "";

            var reply = new CommanderMessage {
                Id = "cm-a-" + Guid.NewGuid().ToString("N").Substring(0, 6),
                Role = "ai",
                Source = "system",
                Text = noteMissing + "已通过 " + Config.BadgeText() + " 启动 " + dispatched.Count + " 个真实 AI 终端执行任务，右侧实时查看输出，完成后自动在此汇报：",
                FeedbackCards = cards
            };

            lock (gate)
            {
                messages.Add(reply);
                TrimMessagesLocked();
            }
            Notify();
            return reply;
        }

        private void RunCloudApiTurnAsync(CommanderMessage targetMsg, string userText, string cwd, string source)
        {
            try
            {
                var installedAi = DiscoverInstalledAiClis();
                string toolsDesc = installedAi.Count > 0
                    ? String.Join(", ", installedAi.Select(a => a.Id + " (" + a.Name + ")"))
                    : "none";
                string sysPrompt =
                    "你是胖嘟桌面版的 AI 总指挥。你运行在用户的 Windows 电脑上，当前目录：" + (cwd ?? "") +
                    "；本机已安装的 AI CLI：" + toolsDesc + "。\n" +
                    "规则：\n" +
                    "1. 用简洁中文直接回答用户问题或给出清晰执行计划。\n" +
                    "2. 如果需要派发给本机已安装的 AI CLI 执行编码/分析任务，另起一行写：[DISPATCH:<agentId>] <清晰任务提示词>（只能用本机已安装的 agentId）。\n" +
                    "3. 如果只需执行一条 PowerShell 命令，另起一行写：[SHELL] <合法 PowerShell 命令>。\n" +
                    "4. 不要编造未安装的工具。";

                var chatMsgs = new List<object> { new { role = "system", content = sysPrompt } };
                lock (gate)
                {
                    foreach (var m in messages.Where(x => x.Id != "cm-init" && x.Id != targetMsg.Id).Reverse().Take(8).Reverse())
                    {
                        if (!String.IsNullOrWhiteSpace(m.Text))
                            chatMsgs.Add(new { role = m.Role == "user" ? "user" : "assistant", content = SanitizeSecretsForLlm(m.Text) });
                    }
                }

                string url = Config.ApiBaseUrl.TrimEnd('/') + "/chat/completions";
                var payload = new JavaScriptSerializer().Serialize(new {
                    model = Config.ApiModel,
                    messages = chatMsgs,
                    temperature = 0.3
                });

                var req = (HttpWebRequest)WebRequest.Create(url);
                req.Method = "POST";
                req.ContentType = "application/json; charset=utf-8";
                req.Headers["Authorization"] = "Bearer " + Config.ApiKey.Trim();
                req.Timeout = 45000;
                req.ReadWriteTimeout = 45000;
                byte[] bodyBytes = Encoding.UTF8.GetBytes(payload);
                using (var s = req.GetRequestStream()) s.Write(bodyBytes, 0, bodyBytes.Length);

                string rawResp;
                using (var resp = (HttpWebResponse)req.GetResponse())
                using (var sr = new StreamReader(resp.GetResponseStream(), Encoding.UTF8))
                    rawResp = sr.ReadToEnd();

                var parsed = new JavaScriptSerializer().DeserializeObject(rawResp) as Dictionary<string, object>;
                string aiText = "";
                if (parsed != null && parsed.ContainsKey("choices"))
                {
                    var choices = parsed["choices"] as object[];
                    if (choices != null && choices.Length > 0)
                    {
                        var c0 = choices[0] as Dictionary<string, object>;
                        var msg = c0 != null && c0.ContainsKey("message") ? c0["message"] as Dictionary<string, object> : null;
                        if (msg != null && msg.ContainsKey("content")) aiText = Convert.ToString(msg["content"]) ?? "";
                    }
                }
                if (String.IsNullOrWhiteSpace(aiText)) aiText = "总指挥接口返回为空，请检查模型名与 API Base URL。";

                var installedIds = new HashSet<string>(installedAi.Select(a => a.Id.ToLowerInvariant()), StringComparer.OrdinalIgnoreCase);
                var cards = new List<CommanderFeedbackCard>();

                foreach (Match dm in DispatchTagRx.Matches(aiText))
                {
                    string ag = dm.Groups[1].Value.Trim().ToLowerInvariant();
                    string prompt = dm.Groups[2].Value.Trim();
                    if (prompt.Length == 0 || !installedIds.Contains(ag)) continue;
                    var sess = owner.LiveAgents.StartInteractive(ag, cwd, owner.Prefs.AgentPermissionMode, source, prompt);
                    cards.Add(new CommanderFeedbackCard {
                        Id = "fc-" + Guid.NewGuid().ToString("N").Substring(0, 6),
                        SessionId = sess.Id,
                        Label = sess.Label,
                        State = "done",
                        Title = "● 已派发给 " + sess.Label + "（" + Path.GetFileName(sess.Cwd.TrimEnd('\\')) + "）",
                        Detail = sess.NativeHistoryNote,
                        NativeResumeCmd = sess.ResumeCommand
                    });
                }

                foreach (Match sm in ShellTagRx.Matches(aiText))
                {
                    string cmd = sm.Groups[1].Value.Trim();
                    if (cmd.Length == 0 || AiControlHub.IsHardBlockedCommand(cmd) || IsLikelyNaturalLanguageProse(cmd)) continue;
                    var sess = owner.LiveAgents.StartInteractive("powershell", cwd, owner.Prefs.AgentPermissionMode, source, cmd);
                    cards.Add(new CommanderFeedbackCard {
                        Id = "fc-" + Guid.NewGuid().ToString("N").Substring(0, 6),
                        SessionId = sess.Id,
                        Label = sess.Label,
                        State = "done",
                        Title = "● 已在 " + sess.Label + " 执行命令：" + (cmd.Length > 42 ? cmd.Substring(0, 42) + "…" : cmd),
                        Detail = sess.Cwd,
                        NativeResumeCmd = sess.ResumeCommand
                    });
                }

                string cleanDisplay = ShellTagRx.Replace(DispatchTagRx.Replace(aiText, ""), "").Trim();
                if (cleanDisplay.Length == 0 && cards.Count > 0)
                    cleanDisplay = "已为你调度以下本机终端执行：";

                lock (gate)
                {
                    targetMsg.Text = cleanDisplay;
                    targetMsg.FeedbackCards = cards;
                }
                Notify();
            }
            catch (Exception ex)
            {
                string err = ex.Message;
                var wex = ex as WebException;
                if (wex != null && wex.Response != null)
                {
                    try
                    {
                        using (var sr = new StreamReader(wex.Response.GetResponseStream(), Encoding.UTF8))
                        {
                            string body = sr.ReadToEnd();
                            if (body.Length > 0) err = body.Length > 180 ? body.Substring(0, 180) + "…" : body;
                        }
                    }
                    catch { }
                }
                lock (gate)
                {
                    targetMsg.Text = "云端 API 调用失败：" + err + "\n（可点上方「总指挥」切换为本机已登录 Claude Code 账号免 Key 直接执行）";
                }
                Notify();
            }
        }

        private void TrimMessagesLocked()
        {
            if (messages.Count > 80) messages.RemoveRange(0, messages.Count - 80);
        }
    }
}
