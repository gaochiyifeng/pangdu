using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Text.RegularExpressions;

namespace Pangdu.Link
{
    internal sealed class AgentProgram
    {
        private sealed class Known
        {
            internal readonly string Id, Label, File, Arguments;
            internal Known(string id, string label, string file, string arguments = "")
            {
                Id = id; Label = label; File = file; Arguments = arguments;
            }
        }

        private static readonly Known[] Allowlist = {
            new Known("CODEX", "Codex", "codex-acp"), new Known("CLAUDE", "Claude", "claude-agent-acp"),
            new Known("GEMINI", "Gemini", "gemini", "--acp"), new Known("OPENCODE", "OpenCode", "opencode", "acp"),
            new Known("QWEN", "Qwen Code", "qwen", "--acp"), new Known("KIMI", "Kimi", "kimi", "acp"),
            new Known("QODER", "Qoder", "qodercli", "--acp"),
            new Known("ANTIGRAVITY", "Google Antigravity", "agy", "acp"),
            // The desktop owner must start a grant for these one-shot commands. Prompts go to stdin.
            new Known("CODEX_CLI", "Codex · 本机命令行", "codex",
                "exec --sandbox read-only --ephemeral --skip-git-repo-check -"),
            new Known("CLAUDE_CLI", "Claude Code · 本机命令行", "claude",
                "--print --output-format text --no-session-persistence --strict-mcp-config --permission-mode dontAsk --tools Read Glob Grep")
        };

        private readonly Known definition;
        internal readonly string FileName, Version;
        internal string Id { get { return definition.Id; } }
        internal bool SingleTurn { get { return Id == "CODEX_CLI" || Id == "CLAUDE_CLI"; } }
        internal bool TerminalOnly { get { return SingleTurn && FileName.EndsWith(".cmd", StringComparison.OrdinalIgnoreCase); } }
        internal bool CheckHelp { get { return SingleTurn || Id == "ANTIGRAVITY" || Id == "GEMINI"; } }
        internal string ProductId { get { return SingleTurn ? Id.Substring(0, Id.Length - 4) : Id; } }
        public override string ToString() { return definition.Label + (Version.Length > 0 ? "  ·  " + Version : "") + (TerminalOnly ? " · 仅终端" : ""); }

        private AgentProgram(Known entry, string file)
        {
            definition = entry;
            FileName = file;
            var version = FileVersionInfo.GetVersionInfo(file).FileVersion ?? "";
            Version = Regex.IsMatch(version, @"\A\d{1,8}(\.\d{1,8}){1,3}\z") ? version : "";
        }

        // Do not trust a directory from the phone. Inspect only known, fixed filenames in local PATH.
        internal static List<AgentProgram> Discover(string localPath)
        {
            var result = new List<AgentProgram>();
            var terminal = new List<AgentProgram>();
            foreach (string item in (localPath ?? "").Split(';'))
            {
                string dir = item.Trim().Trim('"');
                if (dir.Length < 3 || !Char.IsLetter(dir[0]) || dir[1] != ':' || dir[2] != '\\') continue;
                try
                {
                    if (new DriveInfo(dir.Substring(0, 3)).DriveType != DriveType.Fixed ||
                        !Directory.Exists(dir) || (File.GetAttributes(dir) & FileAttributes.ReparsePoint) != 0)
                        continue;
                    foreach (var known in Allowlist)
                    {
                        if (result.Any(p => p.Id == known.Id)) continue;
                        foreach (string ext in new[] { ".exe", ".cmd" })
                        {
                            string file = Path.GetFullPath(Path.Combine(dir, known.File + ext));
                            if (!File.Exists(file) || (File.GetAttributes(file) & FileAttributes.ReparsePoint) != 0) continue;
                            if (ext == ".cmd" && !Regex.IsMatch(file, @"\A[A-Za-z]:\\[\p{L}\p{N}_ .\\()\-]+\z")) continue;
                            var program = new AgentProgram(known, file);
                            // A later native executable still takes precedence over a terminal-only npm shim.
                            if (program.TerminalOnly)
                            {
                                if (!terminal.Any(p => p.Id == known.Id)) terminal.Add(program);
                            }
                            else result.Add(program);
                            break;
                        }
                    }
                }
                catch (ArgumentException) { }
                catch (IOException) { }
                catch (UnauthorizedAccessException) { }
                catch (System.ComponentModel.Win32Exception) { }
                catch (NotSupportedException) { }
            }
            result.AddRange(terminal.Where(candidate => !result.Any(p => p.Id == candidate.Id)));
            return result;
        }

        internal static string Inventory(string localPath)
        {
            // SSH discovery is passive. Do not run programs, inspect credentials or advertise shims as grants.
            return Frames.Json(new { agents = Discover(localPath).Where(p => !p.TerminalOnly)
                .Select(p => new { id = p.Id, version = p.Version }).ToArray() });
        }

        internal bool SupportsHelp(string help)
        {
            if (TerminalOnly || String.IsNullOrWhiteSpace(help)) return false;
            string[] required;
            switch (Id)
            {
                case "CODEX_CLI":
                    required = new[] { "--sandbox", "read-only", "--ephemeral", "--skip-git-repo-check" };
                    break;
                case "CLAUDE_CLI":
                    required = new[] { "--print", "--output-format", "text", "--no-session-persistence",
                        "--strict-mcp-config", "--permission-mode", "dontAsk", "--tools" };
                    break;
                case "ANTIGRAVITY":
                    return Regex.IsMatch(help, @"(?m)^[ \t]*acp(?:[ \t]+|$)");
                case "GEMINI": required = new[] { "--acp" }; break;
                default: return false;
            }
            return required.All(option => Regex.IsMatch(help, @"(?<![\w-])" + Regex.Escape(option) + @"(?![\w-])"));
        }

        internal ProcessStartInfo HelpParameters()
        {
            if (!CheckHelp) throw new InvalidOperationException();
            return Parameters(Path.GetDirectoryName(FileName), Id == "CODEX_CLI" ? "exec --help" : "--help");
        }

        internal ProcessStartInfo LaunchParameters(string desktopFolder)
        {
            return Parameters(desktopFolder, definition.Arguments);
        }

        private ProcessStartInfo Parameters(string desktopFolder, string arguments)
        {
            if (TerminalOnly) throw new InvalidOperationException("这个命令行入口仅支持本机终端。");
            // The *desktop* user selected both the installed program and the folder. No network text
            // is ever used to construct a command line. The .cmd case supports fixed npm shims.
            bool shim = FileName.EndsWith(".cmd", StringComparison.OrdinalIgnoreCase);
            return new ProcessStartInfo {
                FileName = shim ? Path.Combine(Environment.SystemDirectory, "cmd.exe") : FileName,
                Arguments = shim ? "/d /s /c \"\"" + FileName + "\" " + arguments + "\"" : arguments,
                UseShellExecute = false, WorkingDirectory = desktopFolder, CreateNoWindow = true,
                RedirectStandardInput = true, RedirectStandardOutput = true, RedirectStandardError = true
            };
        }

        // Unified multi-agent discovery for direct phone AI dispatch & interactive mapped terminal.
        // Scans PATH plus common Windows CLI install folders (~/.local/bin, %APPDATA%\npm, cargo, bun, etc.)
        // and any user-configured custom CLI executables.
        internal sealed class DiscoveredAgent
        {
            internal string Id;
            internal string Name;
            internal string Path;
            internal string Kind; // "agent" | "shell"
            internal bool Installed;
            internal bool SupportsPermissions;
            internal string Version;
        }

        private sealed class UnifiedSpec
        {
            internal readonly string Id, Name, Kind;
            internal readonly string[] Binaries;
            internal readonly bool SupportsPermissions;
            internal UnifiedSpec(string id, string name, string kind, bool supportsPermissions, params string[] binaries)
            {
                Id = id; Name = name; Kind = kind; SupportsPermissions = supportsPermissions; Binaries = binaries;
            }
        }

        private static readonly UnifiedSpec[] UnifiedCatalog = {
            new UnifiedSpec("claude", "Claude Code", "agent", true, "claude"),
            new UnifiedSpec("codex", "OpenAI Codex", "agent", true, "codex"),
            new UnifiedSpec("gemini", "Gemini CLI", "agent", true, "gemini"),
            new UnifiedSpec("qoder", "Qoder CLI", "agent", true, "qodercli", "qoder"),
            new UnifiedSpec("opencode", "OpenCode", "agent", true, "opencode"),
            new UnifiedSpec("qwen", "Qwen Code", "agent", true, "qwen"),
            new UnifiedSpec("kimi", "Kimi CLI", "agent", true, "kimi"),
            new UnifiedSpec("aider", "Aider", "agent", true, "aider"),
            new UnifiedSpec("antigravity", "Antigravity CLI", "agent", true, "agy"),
            new UnifiedSpec("cursor", "Cursor Agent", "agent", true, "cursor-agent"),
            new UnifiedSpec("pwsh", "PowerShell 7", "shell", false, "pwsh"),
            new UnifiedSpec("powershell", "Windows PowerShell", "shell", false, "powershell"),
            new UnifiedSpec("cmd", "CMD 命令行", "shell", false, "cmd"),
            new UnifiedSpec("gitbash", "Git Bash", "shell", false, "bash")
        };

        private static IEnumerable<string> CandidateSearchDirs(string localPath)
        {
            var seen = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
            Action<string, List<string>> push = delegate(string dir, List<string> target) {
                if (String.IsNullOrWhiteSpace(dir)) return;
                string cleaned = dir.Trim().Trim('"');
                if (cleaned.Length < 3 || !Char.IsLetter(cleaned[0]) || cleaned[1] != ':' || cleaned[2] != '\\') return;
                try
                {
                    if (Directory.Exists(cleaned) && seen.Add(cleaned)) target.Add(cleaned);
                }
                catch { }
            };
            var dirs = new List<string>();
            foreach (string item in (localPath ?? "").Split(';')) push(item, dirs);

            string profile = Environment.GetFolderPath(Environment.SpecialFolder.UserProfile);
            string appData = Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData);
            string localApp = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
            string progFiles = Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles);
            string sysDir = Environment.SystemDirectory;

            if (!String.IsNullOrEmpty(profile))
            {
                push(Path.Combine(profile, @".local\bin"), dirs);
                push(Path.Combine(profile, @".cargo\bin"), dirs);
                push(Path.Combine(profile, @".bun\bin"), dirs);
                push(Path.Combine(profile, @".npm-global\bin"), dirs);
                push(Path.Combine(profile, @"scoop\shims"), dirs);
                push(Path.Combine(profile, @".opencode\bin"), dirs);
                push(Path.Combine(profile, @".claude\local"), dirs);
            }
            if (!String.IsNullOrEmpty(appData)) push(Path.Combine(appData, "npm"), dirs);
            if (!String.IsNullOrEmpty(localApp))
            {
                push(Path.Combine(localApp, @"Programs\Antigravity\bin"), dirs);
                push(Path.Combine(localApp, @"Programs\cursor\resources\app\bin"), dirs);
                push(Path.Combine(localApp, @"Programs\qoder\bin"), dirs);
                push(Path.Combine(localApp, @"Microsoft\WinGet\Links"), dirs);
            }
            if (!String.IsNullOrEmpty(progFiles))
            {
                push(Path.Combine(progFiles, @"Git\bin"), dirs);
                push(Path.Combine(progFiles, @"PowerShell\7"), dirs);
            }
            if (!String.IsNullOrEmpty(sysDir))
            {
                push(Path.Combine(sysDir, @"WindowsPowerShell\v1.0"), dirs);
                push(sysDir, dirs);
            }
            return dirs;
        }

        internal static List<DiscoveredAgent> DiscoverAllAgents(string localPath, IEnumerable<string> customPaths = null)
        {
            var searchDirs = CandidateSearchDirs(localPath).ToList();
            var found = new List<DiscoveredAgent>();
            var customList = (customPaths ?? Enumerable.Empty<string>())
                .Where(p => !String.IsNullOrWhiteSpace(p))
                .Select(p => p.Trim())
                .Where(File.Exists)
                .ToList();

            foreach (var spec in UnifiedCatalog)
            {
                string hit = null;
                // Check custom paths first if user explicitly added this executable
                foreach (string cp in customList)
                {
                    string stem = Path.GetFileNameWithoutExtension(cp).ToLowerInvariant();
                    if (spec.Binaries.Any(b => String.Equals(b, stem, StringComparison.OrdinalIgnoreCase)))
                    {
                        hit = cp;
                        break;
                    }
                }
                if (hit == null)
                {
                    foreach (string dir in searchDirs)
                    {
                        foreach (string bin in spec.Binaries)
                        {
                            foreach (string ext in new[] { ".exe", ".cmd", ".bat" })
                            {
                                string candidate = Path.Combine(dir, bin + ext);
                                try
                                {
                                    if (!File.Exists(candidate)) continue;
                                    // Skip WSL bash.exe in System32 when looking for gitbash
                                    if (spec.Id == "gitbash" &&
                                        candidate.StartsWith(Environment.SystemDirectory, StringComparison.OrdinalIgnoreCase))
                                        continue;
                                    hit = Path.GetFullPath(candidate);
                                    break;
                                }
                                catch { }
                            }
                            if (hit != null) break;
                        }
                        if (hit != null) break;
                    }
                }
                string ver = "";
                if (hit != null)
                {
                    try
                    {
                        string v = FileVersionInfo.GetVersionInfo(hit).FileVersion ?? "";
                        if (Regex.IsMatch(v, @"\A\d{1,8}(\.\d{1,8}){1,3}\z")) ver = v;
                    }
                    catch { }
                }
                found.Add(new DiscoveredAgent {
                    Id = spec.Id,
                    Name = spec.Name,
                    Path = hit ?? "",
                    Kind = spec.Kind,
                    Installed = hit != null,
                    SupportsPermissions = spec.SupportsPermissions,
                    Version = ver
                });
            }

            // Include any additional user-configured custom CLI tools not already in UnifiedCatalog
            foreach (string cp in customList)
            {
                if (found.Any(a => String.Equals(a.Path, cp, StringComparison.OrdinalIgnoreCase))) continue;
                string stem = Regex.Replace(Path.GetFileNameWithoutExtension(cp).ToLowerInvariant(), @"[^a-z0-9_-]", "");
                if (stem.Length == 0) continue;
                found.Add(new DiscoveredAgent {
                    Id = "custom_" + stem,
                    Name = Path.GetFileNameWithoutExtension(cp) + "（自定义）",
                    Path = cp,
                    Kind = "agent",
                    Installed = true,
                    SupportsPermissions = false,
                    Version = ""
                });
            }
            return found;
        }
    }
}
