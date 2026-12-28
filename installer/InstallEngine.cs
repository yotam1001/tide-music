// Native installation engine for TideSetup.exe. Setup no longer starts a
// hidden Windows PowerShell child: it performs the same transaction as
// Install-TideCore in scripts/install-common.ps1 and writes the same ownership
// records, Start menu shortcuts, native-host keys and uninstall registration.
// The installed PowerShell uninstaller and the manual ZIP installer therefore
// keep working on installations made here, and this engine accepts theirs.
// Keep both implementations in step; scripts/test_installer_bootstrap.py checks
// the shared download pins and registration strings for drift.
using System;
using System.Collections;
using System.Collections.Generic;
using System.Diagnostics;
using System.Globalization;
using System.IO;
using System.IO.Compression;
using System.Linq;
using System.Net;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Security.Principal;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading;
using System.Web.Script.Serialization;
using Microsoft.Win32;

namespace TideSetup {
    internal sealed class SetupException : IOException {
        internal SetupException(string message) : base(message) { }
    }

    internal static class Json {
        static readonly JavaScriptSerializer serializer = new JavaScriptSerializer { MaxJsonLength = 32 * 1024 * 1024, RecursionLimit = 16 };
        internal static object Parse(string text) { return serializer.DeserializeObject(text); }
        internal static string Write(object value) { return serializer.Serialize(value); }
        internal static IDictionary<string, object> Object(object value) {
            var result = value as IDictionary<string, object>;
            if (result == null) throw new SetupException("Invalid installation record.");
            // PowerShell objects match property names case-insensitively.
            return new Dictionary<string, object>(result, StringComparer.OrdinalIgnoreCase);
        }
        internal static object Get(IDictionary<string, object> value, string name) {
            object result; return value.TryGetValue(name, out result) ? result : null;
        }
        internal static List<object> Array(object value) {
            if (value == null) return new List<object>();
            if (value is string || !(value is IEnumerable)) return new List<object> { value };
            return ((IEnumerable)value).Cast<object>().ToList();
        }
        internal static void WriteFile(string path, object value) {
            File.WriteAllText(path, Write(value), new UTF8Encoding(false));
        }
    }

    // Comparisons follow PowerShell's -eq/-ne/-match: case-insensitive text.
    internal static class Same {
        internal static string Text(object value) { return value == null ? null : Convert.ToString(value, CultureInfo.InvariantCulture); }
        internal static bool Value(object left, object right) {
            if (left == null || right == null) return left == null && right == null;
            return String.Equals(Text(left), Text(right), StringComparison.OrdinalIgnoreCase);
        }
        internal static bool Match(object value, string pattern) {
            return value != null && Regex.IsMatch(Text(value), pattern, RegexOptions.IgnoreCase);
        }
    }

    internal static class SafePath {
        const string RelativePattern = "^[A-Za-z0-9_. /-]+$";
        internal static void AssertPlain(string path) {
            for (var current = Path.GetFullPath(path); current != null; current = Path.GetDirectoryName(current)) {
                if ((File.Exists(current) || Directory.Exists(current)) && (File.GetAttributes(current) & FileAttributes.ReparsePoint) != 0)
                    throw new SetupException("Installation paths must not contain symbolic links or junctions.");
            }
        }
        internal static bool Exists(string path) { return File.Exists(path) || Directory.Exists(path); }
        internal static string Child(string root, string relative) {
            if (relative == null || !Regex.IsMatch(relative, RelativePattern) || Regex.IsMatch(relative, @"(^|/)\.\.(/|$)") || Path.IsPathRooted(relative))
                throw new SetupException("Invalid installation-relative path.");
            var result = Path.GetFullPath(Path.Combine(root, relative));
            if (!result.StartsWith(root.TrimEnd('\\') + "\\", StringComparison.OrdinalIgnoreCase)) throw new SetupException("Path escapes installation.");
            AssertPlain(result);
            return result;
        }
        internal static IDictionary<string, object> ReadJson(string path) {
            AssertPlain(path);
            if (new FileInfo(path).Length > 4194304) throw new SetupException("Installation record is too large.");
            return Json.Object(Json.Parse(File.ReadAllText(path)));
        }
        internal static void DeleteFile(string path) {
            File.SetAttributes(path, FileAttributes.Normal);
            File.Delete(path);
        }
        internal static bool IsEmptyDirectory(string path) {
            return Directory.Exists(path) && !Directory.EnumerateFileSystemEntries(path).Any();
        }
    }

    internal sealed class InstallState {
        internal string Release, Browser, ExtensionId, AppVersion;
        internal bool HasAppVersion;
    }

    // A first install that was cut off before its installation record existed.
    internal sealed class StagedInstall { internal string Release, AppVersion, Browser, ExtensionId; }

    internal sealed class Shortcut {
        internal string Target, Arguments, WorkingDirectory, Icon;
        internal bool Matches(Shortcut expected) {
            return expected != null && Same.Value(Target, expected.Target) && Same.Value(Arguments, expected.Arguments);
        }
    }

    internal static class Registration {
        internal const string Product = "org.tidemusic.windows.preview";
        internal const string UninstallKey = @"Software\Microsoft\Windows\CurrentVersion\Uninstall\TideMusic";
        static string SystemRoot { get { return Environment.GetEnvironmentVariable("SystemRoot") ?? Environment.GetFolderPath(Environment.SpecialFolder.Windows); } }

        // The removal command runs the installed release's own uninstaller.
        internal static Dictionary<string, Shortcut> Shortcuts(string release, string installRoot) {
            var player = Path.Combine(release, "tide-music.exe");
            return new Dictionary<string, Shortcut>(StringComparer.OrdinalIgnoreCase) {
                { "Tide.lnk", new Shortcut { Target = player, Arguments = "", WorkingDirectory = release, Icon = player } },
                { "Uninstall Tide.lnk", new Shortcut {
                    Target = Path.Combine(SystemRoot, "System32", "WindowsPowerShell", "v1.0", "powershell.exe"),
                    Arguments = String.Format(CultureInfo.InvariantCulture, "-NoProfile -ExecutionPolicy Bypass -File \"{0}\" -Mode Uninstall -InstallRoot \"{1}\"",
                        Path.Combine(release, "scripts", "install-windows.ps1"), installRoot),
                    WorkingDirectory = SystemRoot, Icon = player } }
            };
        }
        internal static Dictionary<string, object> Expected(string release, string installRoot, string version) {
            var uninstall = Shortcuts(release, installRoot)["Uninstall Tide.lnk"];
            return new Dictionary<string, object>(StringComparer.OrdinalIgnoreCase) {
                { "TideProduct", Product }, { "DisplayName", "Tide" }, { "DisplayVersion", version },
                { "Publisher", "Tide contributors" }, { "DisplayIcon", Path.Combine(release, "tide-music.exe") },
                { "InstallLocation", installRoot },
                { "UninstallString", String.Format(CultureInfo.InvariantCulture, "\"{0}\" {1}", uninstall.Target, uninstall.Arguments) },
                { "NoModify", 1 }, { "NoRepair", 1 }
            };
        }
        internal static Dictionary<string, object> Read() {
            using (var key = Registry.CurrentUser.OpenSubKey(UninstallKey)) {
                if (key == null) return null;
                var values = new Dictionary<string, object>(StringComparer.OrdinalIgnoreCase);
                foreach (var name in key.GetValueNames()) values[name] = key.GetValue(name);
                if (key.SubKeyCount != 0) values["UnexpectedChildKeys"] = true;
                return values;
            }
        }
        internal static bool Matches(IDictionary<string, object> actual, IDictionary<string, object> expected) {
            if (expected == null) return actual == null;
            if (actual == null || actual.Count != expected.Count) return false;
            foreach (var pair in expected) {
                object value;
                if (!actual.TryGetValue(pair.Key, out value) || !Same.Value(value, pair.Value)) return false;
            }
            return true;
        }
        // An interrupted write leaves some of the expected values and nothing else.
        internal static bool PartOf(IDictionary<string, object> actual, IDictionary<string, object> expected) {
            object value;
            return actual.All(pair => expected.TryGetValue(pair.Key, out value) && Same.Value(pair.Value, value));
        }
        // Report schema field names only, never registry values or arbitrary names.
        internal static string Conflict(IDictionary<string, object> actual, IDictionary<string, object> expected) {
            if (expected == null) return "A Windows uninstall entry exists without a matching Tide installation record; it was left unchanged.";
            var fields = expected.Keys.Where(name => {
                object value; return actual == null || !actual.TryGetValue(name, out value) || !Same.Value(value, expected[name]);
            }).OrderBy(name => name, StringComparer.InvariantCultureIgnoreCase).ToList();
            if (actual != null && actual.Keys.Any(name => !expected.ContainsKey(name))) fields.Add("AdditionalRegistryFields");
            return String.Format(CultureInfo.InvariantCulture, "The Windows uninstall entry does not match this Tide installation (fields: {0}); it was left unchanged.", String.Join(", ", fields));
        }
        static void Create() {
            // A leaf claimed by another installation is never replaced.
            using (var existing = Registry.CurrentUser.OpenSubKey(UninstallKey)) {
                if (existing != null) throw new SetupException("Windows uninstall registration changed during setup.");
            }
            using (Registry.CurrentUser.CreateSubKey(UninstallKey)) { }
        }
        static void WriteValue(string name, object value) {
            using (var key = Registry.CurrentUser.OpenSubKey(UninstallKey, true)) {
                if (key == null) throw new SetupException("Windows uninstall registration changed during setup.");
                if (name == "NoModify" || name == "NoRepair") key.SetValue(name, Convert.ToInt32(value, CultureInfo.InvariantCulture), RegistryValueKind.DWord);
                else key.SetValue(name, Same.Text(value), RegistryValueKind.String);
            }
        }
        static void RemoveValue(string name) {
            using (var key = Registry.CurrentUser.OpenSubKey(UninstallKey, true)) { if (key != null) key.DeleteValue(name); }
        }
        // Compare-and-swap: every step rechecks the exact snapshot it expects.
        internal static void Set(IDictionary<string, object> expected, IDictionary<string, object> value) {
            var actual = Read();
            if (!Matches(actual, expected)) throw new SetupException(Conflict(actual, expected));
            if (value == null) {
                if (expected != null) Registry.CurrentUser.DeleteSubKey(UninstallKey);
                return;
            }
            var working = new Dictionary<string, object>(StringComparer.OrdinalIgnoreCase);
            if (expected != null) foreach (var pair in expected) working[pair.Key] = pair.Value;
            var created = false;
            try {
                if (expected == null) { Create(); created = true; }
                foreach (var name in working.Keys.ToList()) {
                    if (!value.ContainsKey(name)) {
                        if (!Matches(Read(), working)) throw new SetupException("Windows uninstall registration changed during setup.");
                        RemoveValue(name); working.Remove(name);
                    }
                }
                foreach (var pair in value) {
                    if (!Matches(Read(), working)) throw new SetupException("Windows uninstall registration changed during setup.");
                    WriteValue(pair.Key, pair.Value);
                    working[pair.Key] = pair.Value;
                }
            } catch {
                // Restore only the exact partial snapshot written by this attempt.
                if ((created || expected != null) && Matches(Read(), working)) {
                    try {
                        if (created) Registry.CurrentUser.DeleteSubKey(UninstallKey);
                        else {
                            foreach (var name in working.Keys.ToList()) if (!expected.ContainsKey(name)) RemoveValue(name);
                            foreach (var pair in expected) WriteValue(pair.Key, pair.Value);
                        }
                    } catch (Exception) { /* The original failure is more useful; setup can be retried. */ }
                }
                throw;
            }
        }
    }

    internal static class Shortcuts {
        const BindingFlags Get = BindingFlags.GetProperty, Put = BindingFlags.SetProperty, Call = BindingFlags.InvokeMethod;
        static object Invoke(object target, string name, BindingFlags flags, params object[] args) {
            return target.GetType().InvokeMember(name, flags, null, target, args, CultureInfo.InvariantCulture);
        }
        static T WithLink<T>(string path, Func<object, T> action) {
            var type = Type.GetTypeFromProgID("WScript.Shell");
            if (type == null) throw new SetupException("Windows shortcut support is unavailable.");
            object shell = Activator.CreateInstance(type), link = null;
            try { link = Invoke(shell, "CreateShortcut", Call, path); return action(link); }
            finally {
                if (link != null) Marshal.FinalReleaseComObject(link);
                Marshal.FinalReleaseComObject(shell);
            }
        }
        internal static Shortcut Read(string path) {
            if (!SafePath.Exists(path)) return null;
            SafePath.AssertPlain(path);
            return WithLink(path, link => new Shortcut {
                Target = (string)Invoke(link, "TargetPath", Get), Arguments = (string)Invoke(link, "Arguments", Get),
                WorkingDirectory = (string)Invoke(link, "WorkingDirectory", Get), Icon = (string)Invoke(link, "IconLocation", Get)
            });
        }
        internal static void Write(string path, Shortcut value) {
            WithLink(path, link => {
                Invoke(link, "TargetPath", Put, value.Target); Invoke(link, "Arguments", Put, value.Arguments);
                Invoke(link, "WorkingDirectory", Put, value.WorkingDirectory); Invoke(link, "IconLocation", Put, value.Icon);
                Invoke(link, "Save", Call);
                return true;
            });
        }
    }

    internal static class WindowClose {
        delegate bool EnumProc(IntPtr window, IntPtr data);
        [DllImport("user32.dll")] static extern bool EnumWindows(EnumProc callback, IntPtr data);
        [DllImport("user32.dll")] static extern uint GetWindowThreadProcessId(IntPtr window, out uint process);
        [DllImport("user32.dll")] static extern IntPtr GetWindow(IntPtr window, uint command);
        [DllImport("user32.dll")] static extern bool IsWindowVisible(IntPtr window);
        [DllImport("user32.dll", CharSet = CharSet.Unicode)] static extern int GetWindowText(IntPtr window, StringBuilder title, int capacity);
        [DllImport("user32.dll", CharSet = CharSet.Unicode)] static extern bool PostMessage(IntPtr window, uint message, IntPtr wParam, IntPtr lParam);
        // CloseMainWindow ignores the hidden player when it is in the tray.
        internal static bool RequestHidden(uint process) {
            const uint owner = 4, close = 0x0010;
            var posted = false;
            EnumWindows(delegate(IntPtr window, IntPtr ignored) {
                uint candidate;
                if (GetWindowThreadProcessId(window, out candidate) == 0 || candidate != process ||
                    IsWindowVisible(window) || GetWindow(window, owner) != IntPtr.Zero)
                    return true;
                var title = new StringBuilder(6);
                if (GetWindowText(window, title, title.Capacity) == 4 && title.ToString() == "Tide" &&
                    GetWindowThreadProcessId(window, out candidate) != 0 && candidate == process)
                    posted |= PostMessage(window, close, IntPtr.Zero, IntPtr.Zero);
                return true;
            }, IntPtr.Zero);
            return posted;
        }
    }

    internal static class Downloads {
        static Downloads() { ServicePointManager.SecurityProtocol |= SecurityProtocolType.Tls12; }
        static HttpWebRequest Request(string uri, int timeout) {
            var request = (HttpWebRequest)WebRequest.Create(uri);
            request.Timeout = timeout; request.ReadWriteTimeout = timeout;
            request.UserAgent = "TideSetup/" + Payload.AppVersion;
            request.AutomaticDecompression = DecompressionMethods.GZip | DecompressionMethods.Deflate;
            return request;
        }
        internal static void File(string uri, string sha256, string output) {
            if (!uri.StartsWith("https://", StringComparison.OrdinalIgnoreCase) || !Regex.IsMatch(sha256, "^[a-fA-F0-9]{64}$"))
                throw new SetupException("A download requires HTTPS and a SHA-256 checksum.");
            SafePath.AssertPlain(output);
            if (SafePath.Exists(output)) throw new SetupException("Refusing to overwrite an existing download.");
            using (var response = Request(uri, 300000).GetResponse())
            using (var input = response.GetResponseStream())
            using (var file = new FileStream(output, FileMode.CreateNew)) input.CopyTo(file);
            string actual; using (var file = System.IO.File.OpenRead(output)) actual = Payload.Hash(file);
            if (!String.Equals(actual, sha256, StringComparison.OrdinalIgnoreCase)) throw new SetupException("Dependency download checksum failed.");
        }
        internal static object Metadata(string uri) {
            using (var response = Request(uri, 30000).GetResponse())
            using (var reader = new StreamReader(response.GetResponseStream(), Encoding.UTF8)) return Json.Parse(reader.ReadToEnd());
        }
        internal static void Expand(string archive, string destination) {
            SafePath.AssertPlain(destination);
            using (var zip = ZipFile.OpenRead(archive)) {
                var targets = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
                foreach (var entry in zip.Entries) {
                    var relative = entry.FullName.TrimEnd('/');
                    if (relative.Length == 0) continue;
                    var target = SafePath.Child(destination, relative);
                    if (!targets.Add(target) || SafePath.Exists(target)) throw new SetupException("Archive has duplicate or existing paths.");
                }
                foreach (var entry in zip.Entries) {
                    var relative = entry.FullName.TrimEnd('/');
                    if (relative.Length == 0) continue;
                    var target = SafePath.Child(destination, relative);
                    if (entry.FullName.EndsWith("/", StringComparison.Ordinal)) Directory.CreateDirectory(target);
                    else { Directory.CreateDirectory(Path.GetDirectoryName(target)); entry.ExtractToFile(target, false); }
                }
            }
        }
    }

    // Reviewed upstream pins, identical to scripts/setup-runtime.ps1 and
    // scripts/setup-provider.ps1 (the test suite compares them).
    internal static class Pins {
        internal sealed class Asset { internal string Repo, Tag, Name, Sha256; }
        internal static readonly Asset Mpv = new Asset { Repo = "mpv-player/mpv", Tag = "v0.41.0", Name = "mpv-v0.41.0-x86_64-pc-windows-msvc.zip", Sha256 = "4e197f729f5071c6772f35fffd96e0f36e3e8a044bd9479b136bb09b7c6a80ff" };
        internal static readonly Asset YtDlp = new Asset { Repo = "yt-dlp/yt-dlp", Tag = "2026.11.23", Name = "yt-dlp_win.zip", Sha256 = "824860984b96ca01de09f98f7bfd74ed7bbdce72a3340b51af8b9dc5ee037a5f" };
        internal static readonly Asset Deno = new Asset { Repo = "denoland/deno", Tag = "v2.9.7", Name = "deno-x86_64-pc-windows-msvc.zip", Sha256 = "a0c3101b4158d1dfb7d6a78a7bf0f3de80c96bb423c152beec8beb22786f2238" };
        internal const string PythonUrl = "https://www.python.org/ftp/python/3.14.0/python-3.14.0-embeddable-amd64.zip";
        internal const string PythonSha256 = "d12b48967ab48e78c5bb7d7aead048c809e5004f68c6cb50811fd3961bb0f6ed";
        internal static readonly Dictionary<string, string> Wheels = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase) {
            { "ruamel_yaml-0.19.1-py3-none-any.whl", "27592957fedf6e0b62f281e96effd28043345e0e66001f97683aa9a40c667c93" },
            { "ytmusicapi-1.12.3-py3-none-any.whl", "f65db840907a43ca23b29bd563951a1e390fbe2089d7aa4ddbe2043824b2acd9" },
            { "requests-2.34.2-py3-none-any.whl", "2a0d60c172f83ac6ab31e4554906c0f3b3588d37b5cb939b1c061f4907e278e0" },
            { "charset_normalizer-3.5.2-py3-none-any.whl", "b6b751274acb69d77b3323d6b7dbaa3c7fdfc1eb829b7eb61d262f32e1af9685" },
            { "idna-3.20-py3-none-any.whl", "ab7ae7122974553370f0bdb919e1a960b2cd1bc1ef0276416d896db81c14582c" },
            { "urllib3-2.8.0-py3-none-any.whl", "0cf3cae568d36aa9576b28dfb35f11328f1cb974ca7647d9475ebb86c75ac6e3" },
            { "certifi-2026.10.18-py3-none-any.whl", "73191c47aaa79da394e8fee2dbc2ec827432cab56311122c9e47abf79e390f62" }
        };
        internal static string Url(Asset asset) { return "https://github.com/" + asset.Repo + "/releases/download/" + asset.Tag + "/" + asset.Name; }
    }

    // Port of scripts/setup-browser-companion.ps1 Prepare/Register/Unregister.
    internal static class BrowserHost {
        const string HostName = "org.tidemusic.session";
        static IDictionary<string, object> ReadHostJson(string path) {
            var file = new FileInfo(path);
            if (file.Length > 4096 || (file.Attributes & FileAttributes.ReparsePoint) != 0) throw new SetupException("Invalid prepared manifest");
            return Json.Object(Json.Parse(File.ReadAllText(path)));
        }
        static List<string> Strings(IDictionary<string, object> value, string name) {
            return Json.Array(Json.Get(value, name)).Select(Same.Text).ToList();
        }
        internal static void Prepare(string directory, string hostExecutable, string extensionId) {
            var exe = Path.GetFullPath(hostExecutable);
            if (!File.Exists(exe) || !String.Equals(Path.GetFileName(exe), "tide-session-host.exe", StringComparison.OrdinalIgnoreCase) ||
                (File.GetAttributes(exe) & FileAttributes.ReparsePoint) != 0) throw new SetupException("Select the built tide-session-host.exe");
            if (SafePath.Exists(directory)) throw new SetupException("Destination exists; choose a new directory");
            Directory.CreateDirectory(directory);
            Json.WriteFile(Path.Combine(directory, "firefox-host.json"), new Dictionary<string, object> {
                { "name", HostName }, { "description", "Tide explicit session transfer" }, { "path", exe }, { "type", "stdio" },
                { "allowed_extensions", new[] { "tide-session@tide-music" } } });
            var origins = new string[0];
            if (!String.IsNullOrEmpty(extensionId)) {
                origins = new[] { "chrome-extension://" + extensionId + "/" };
                Json.WriteFile(Path.Combine(directory, "chromium-host.json"), new Dictionary<string, object> {
                    { "name", HostName }, { "description", "Tide explicit session transfer" }, { "path", exe }, { "type", "stdio" },
                    { "allowed_origins", origins } });
            }
            Json.WriteFile(Path.Combine(directory, "tide-session-host-policy.json"), new Dictionary<string, object> { { "allowed_origins", origins } });
        }
        sealed class Entry { internal string Key, Manifest; }
        static string Existing(string key) {
            using (var opened = Registry.CurrentUser.OpenSubKey(key)) return opened == null ? null : Same.Text(opened.GetValue(""));
        }
        static bool KeyExists(string key) { using (var opened = Registry.CurrentUser.OpenSubKey(key)) return opened != null; }
        internal static void Register(string directory, string browser, bool unregister) {
            var firefoxPath = Path.Combine(directory, "firefox-host.json");
            var chromiumPath = Path.Combine(directory, "chromium-host.json");
            var firefox = ReadHostJson(firefoxPath);
            var policy = ReadHostJson(Path.Combine(directory, "tide-session-host-policy.json"));
            var extensions = Strings(firefox, "allowed_extensions");
            var hostPath = Same.Text(Json.Get(firefox, "path"));
            if (!Same.Value(Json.Get(firefox, "name"), HostName) || !Same.Value(Json.Get(firefox, "type"), "stdio") ||
                extensions.Count != 1 || !Same.Value(extensions[0], "tide-session@tide-music") ||
                hostPath == null || !Path.IsPathRooted(hostPath) || !Same.Value(Path.GetFileName(hostPath), "tide-session-host.exe"))
                throw new SetupException("Invalid Firefox host manifest");
            var policyOrigins = Strings(policy, "allowed_origins");
            var entries = new List<Entry> { new Entry { Key = @"Software\Mozilla\NativeMessagingHosts\" + HostName, Manifest = firefoxPath } };
            if (File.Exists(chromiumPath)) {
                var chromium = ReadHostJson(chromiumPath);
                var origins = Strings(chromium, "allowed_origins");
                if (!Same.Value(Json.Get(chromium, "name"), HostName) || !Same.Value(Json.Get(chromium, "type"), "stdio") ||
                    !Same.Value(Json.Get(chromium, "path"), hostPath) || origins.Count != 1 ||
                    !Same.Match(origins[0], "^chrome-extension://[a-p]{32}/$") || policyOrigins.Count != 1 || !Same.Value(policyOrigins[0], origins[0]))
                    throw new SetupException("Invalid Chromium host manifest or policy");
                entries.Add(new Entry { Key = @"Software\Google\Chrome\NativeMessagingHosts\" + HostName, Manifest = chromiumPath });
                entries.Add(new Entry { Key = @"Software\Microsoft\Edge\NativeMessagingHosts\" + HostName, Manifest = chromiumPath });
            } else if (policyOrigins.Count != 0) throw new SetupException("Unexpected Chromium origin without its manifest");
            if ((Same.Value(browser, "Chrome") || Same.Value(browser, "Edge")) && !File.Exists(chromiumPath))
                throw new SetupException("This browser requires a prepared Chromium extension identity");
            var prefix = Same.Value(browser, "Firefox") ? @"Software\Mozilla\" : Same.Value(browser, "Chrome") ? @"Software\Google\Chrome\"
                : Same.Value(browser, "Edge") ? @"Software\Microsoft\Edge\" : null;
            if (prefix != null) entries = entries.Where(entry => entry.Key.StartsWith(prefix, StringComparison.OrdinalIgnoreCase)).ToList();
            // Preflight every key before changing any. Do not replace another registration.
            foreach (var entry in entries) {
                if (KeyExists(entry.Key) && !Same.Value(Existing(entry.Key), entry.Manifest))
                    throw new SetupException("A different Tide native-host registration exists; it was left unchanged");
            }
            if (unregister) {
                foreach (var entry in entries) {
                    if (!KeyExists(entry.Key)) continue;
                    if (!Same.Value(Existing(entry.Key), entry.Manifest)) throw new SetupException("The native-host registration changed during removal; it was left unchanged");
                    Registry.CurrentUser.DeleteSubKey(entry.Key);
                }
                return;
            }
            if (!File.Exists(hostPath)) throw new SetupException("The prepared native host is missing");
            var installedPolicy = Path.Combine(Path.GetDirectoryName(hostPath), "tide-session-host-policy.json");
            if (File.Exists(installedPolicy)) {
                var old = Strings(ReadHostJson(installedPolicy), "allowed_origins");
                if (old.Count != policyOrigins.Count || old.Where((origin, index) => !Same.Value(origin, policyOrigins[index])).Any())
                    throw new SetupException("A different native-host policy exists; it was left unchanged");
            } else Json.WriteFile(installedPolicy, new Dictionary<string, object> { { "allowed_origins", policyOrigins.ToArray() } });
            var created = new List<Entry>();
            try {
                foreach (var entry in entries) {
                    // Matching registrations need no write; never replace another one.
                    if (KeyExists(entry.Key)) {
                        if (!Same.Value(Existing(entry.Key), entry.Manifest)) throw new SetupException("The native-host registration changed during setup");
                        continue;
                    }
                    // Shared parent keys remain on rollback/removal; only Tide's leaf is owned.
                    using (var key = Registry.CurrentUser.CreateSubKey(entry.Key)) {
                        created.Add(entry);
                        key.SetValue("", entry.Manifest, RegistryValueKind.String);
                    }
                }
            } catch {
                foreach (var entry in created) {
                    try {
                        if (!KeyExists(entry.Key)) continue;
                        var value = Existing(entry.Key);
                        if (value == null || Same.Value(value, entry.Manifest)) Registry.CurrentUser.DeleteSubKey(entry.Key);
                    } catch (Exception) { /* Keep the original failure; Unregister can remove it later. */ }
                }
                throw;
            }
        }
    }

    internal sealed class InstallEngine {
        internal delegate void ProgressHandler(int percent, string message);
        const string StagingName = ".tide-install.staging.json";
        internal readonly string InstallRoot, ShortcutRoot;
        readonly ProgressHandler report;

        internal InstallEngine(ProgressHandler progress) {
            var local = Environment.GetEnvironmentVariable("LOCALAPPDATA");
            if (String.IsNullOrEmpty(local)) throw new SetupException("The Windows local application data folder is unavailable.");
            InstallRoot = Path.GetFullPath(Path.Combine(local, "Programs", "Tide")).TrimEnd('\\');
            ShortcutRoot = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.Programs), "Tide");
            report = progress ?? delegate { };
        }
        void Progress(int percent, string message) { report(percent, message); }

        internal static List<string> PayloadNames(bool browserHost, bool nativeLogin) {
            var names = new List<string> { "tide-music.exe", "LICENSE", "THIRD_PARTY_NOTICES.md", "DEPENDENCIES.md", "START_HERE.md",
                "Install Tide.cmd", "Uninstall Tide.cmd", "docs/ACCOUNT_SETUP.md", "docs/INSTALLATION.md",
                "scripts/install-windows.ps1", "scripts/install-common.ps1", "scripts/setup-runtime.ps1",
                "scripts/setup-provider.ps1", "helpers/youtube_music.py", "helpers/requirements.txt" };
            if (browserHost) names.AddRange(new[] { "tide-session-host.exe", "scripts/setup-browser-companion.ps1", "docs/BROWSER_COMPANION.md" });
            if (nativeLogin) names.Add("tide-login.exe");
            return names;
        }
        internal static List<string> VerifiedPayload(string packageRoot) {
            SafePath.AssertPlain(packageRoot);
            var manifest = SafePath.Child(packageRoot, "SHA256SUMS.txt");
            var expected = PayloadNames(SafePath.Exists(Path.Combine(packageRoot, "tide-session-host.exe")), SafePath.Exists(Path.Combine(packageRoot, "tide-login.exe")));
            var allowed = new HashSet<string>(expected, StringComparer.OrdinalIgnoreCase);
            var seen = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
            foreach (var line in File.ReadAllLines(manifest)) {
                var match = Regex.Match(line, "^([a-f0-9]{64})  (.+)$", RegexOptions.IgnoreCase);
                if (!match.Success) throw new SetupException("Invalid package checksum manifest.");
                var name = match.Groups[2].Value;
                if (!allowed.Contains(name) || seen.Contains(name)) throw new SetupException("Unexpected or duplicate package entry.");
                string actual; using (var file = File.OpenRead(SafePath.Child(packageRoot, name))) actual = Payload.Hash(file);
                if (!String.Equals(actual, match.Groups[1].Value, StringComparison.OrdinalIgnoreCase)) throw new SetupException("Package checksum failed: " + name);
                seen.Add(name);
            }
            if (seen.Count != expected.Count) throw new SetupException("The package is incomplete.");
            return expected;
        }

        internal InstallState State() {
            SafePath.AssertPlain(InstallRoot);
            if (!SafePath.Exists(InstallRoot)) return null;
            var record = Path.Combine(InstallRoot, ".tide-install.json");
            if (!SafePath.Exists(record)) {
                if (Untouched() || Staged() != null) return null;
                throw new SetupException("This directory is not an owned Tide installation; it was left unchanged.");
            }
            var state = SafePath.ReadJson(record);
            var extension = Json.Get(state, "ExtensionId");
            var browser = Json.Get(state, "Browser");
            if (!Same.Value(Json.Get(state, "Product"), Registration.Product) || !Same.Value(Json.Get(state, "Root"), InstallRoot) ||
                !Same.Match(Json.Get(state, "Release"), "^[a-f0-9]{32}$") ||
                !new[] { "None", "Firefox", "Chrome", "Edge" }.Any(name => Same.Value(browser, name)) ||
                (!String.IsNullOrEmpty(Same.Text(extension)) && !Same.Match(extension, "^[a-p]{32}$")) ||
                (state.ContainsKey("AppVersion") && !Same.Match(state["AppVersion"], "^[0-9][A-Za-z0-9.+-]{0,63}$")))
                throw new SetupException("Invalid Tide installation record.");
            return new InstallState {
                Release = Same.Text(state["Release"]), Browser = Same.Text(browser), ExtensionId = Same.Text(extension),
                HasAppVersion = state.ContainsKey("AppVersion"), AppVersion = Same.Text(Json.Get(state, "AppVersion"))
            };
        }

        // Setup stopped before it copied anything: only its own empty scaffolding exists.
        bool Untouched() {
            var releases = Path.Combine(InstallRoot, "releases");
            return Directory.EnumerateFileSystemEntries(InstallRoot).All(path =>
                Same.Value(Path.GetFileName(path), ".tide-install.lock") || Same.Value(Path.GetFileName(path), StagingName) ||
                Same.Value(path, releases) && SafePath.IsEmptyDirectory(path));
        }
        // Null unless the root holds exactly what one interrupted first install wrote.
        internal StagedInstall Staged() {
            var marker = Path.Combine(InstallRoot, StagingName);
            if (!File.Exists(marker) || SafePath.Exists(Path.Combine(InstallRoot, ".tide-install.json"))) return null;
            IDictionary<string, object> state;
            try { state = SafePath.ReadJson(marker); } catch (Exception) { return null; }
            var browser = Json.Get(state, "Browser");
            var extension = Json.Get(state, "ExtensionId");
            if (!Same.Value(Json.Get(state, "Product"), Registration.Product) || !Same.Value(Json.Get(state, "Root"), InstallRoot) ||
                !Same.Match(Json.Get(state, "Release"), "^[a-f0-9]{32}$") ||
                !Same.Match(Json.Get(state, "AppVersion"), "^[0-9][A-Za-z0-9.+-]{0,63}$") ||
                !new[] { "None", "Firefox", "Chrome", "Edge" }.Any(name => Same.Value(browser, name)) ||
                (!String.IsNullOrEmpty(Same.Text(extension)) && !Same.Match(extension, "^[a-p]{32}$"))) return null;
            var id = Same.Text(state["Release"]);
            var known = new[] { ".tide-install.lock", StagingName, ".tide-install.pending.json", "releases" };
            if (!Directory.EnumerateFileSystemEntries(InstallRoot).All(path => known.Any(name => Same.Value(Path.GetFileName(path), name)))) return null;
            var releases = Path.Combine(InstallRoot, "releases");
            if (Directory.Exists(releases) && !Directory.EnumerateFileSystemEntries(releases).All(path => Same.Value(Path.GetFileName(path), id))) return null;
            return new StagedInstall { Release = id, AppVersion = Same.Text(state["AppVersion"]), Browser = Same.Text(browser), ExtensionId = Same.Text(extension) };
        }
        internal void WriteStaging(StagedInstall staged) {
            // Flushed before any file is staged, so a power cut cannot lose it.
            var bytes = new UTF8Encoding(false).GetBytes(Json.Write(new Dictionary<string, object> {
                { "Product", Registration.Product }, { "Root", InstallRoot }, { "Release", staged.Release },
                { "AppVersion", staged.AppVersion }, { "Browser", staged.Browser }, { "ExtensionId", staged.ExtensionId } }));
            using (var output = new FileStream(Path.Combine(InstallRoot, StagingName), FileMode.Create)) {
                output.Write(bytes, 0, bytes.Length); output.Flush(true);
            }
        }
        // Check every path first; links stop the cleanup before anything is deleted.
        internal void RemoveStagedFiles(StagedInstall staged) {
            var release = Release(staged.Release);
            if (Directory.Exists(release)) {
                var pendingFolders = new Stack<string>(new[] { release });
                var folders = new List<string>(); var files = new List<string>();
                while (pendingFolders.Count != 0) {
                    var folder = pendingFolders.Pop();
                    SafePath.AssertPlain(folder); folders.Add(folder);
                    foreach (var child in Directory.GetDirectories(folder)) pendingFolders.Push(child);
                    foreach (var file in Directory.GetFiles(folder)) { SafePath.AssertPlain(file); files.Add(file); }
                }
                foreach (var file in files) SafePath.DeleteFile(file);
                foreach (var folder in folders.OrderByDescending(path => path.Length)) Directory.Delete(folder);
            }
            foreach (var name in new[] { ".tide-install.pending.json", StagingName }) {
                var path = Path.Combine(InstallRoot, name);
                if (File.Exists(path)) SafePath.DeleteFile(path);
            }
        }
        void RemoveStaged(StagedInstall staged, IDictionary<string, object> uninstall) {
            var release = Release(staged.Release);
            var links = Registration.Shortcuts(release, InstallRoot);
            if (uninstall != null) Registration.Set(uninstall, null);
            foreach (var pair in links) {
                var path = Path.Combine(ShortcutRoot, pair.Key);
                var actual = Shortcuts.Read(path);
                if (actual != null && actual.Matches(pair.Value)) SafePath.DeleteFile(path);
            }
            // Setup finishes preparing the host files before it registers them.
            if (File.Exists(Path.Combine(release, "native-host", "tide-session-host-policy.json")))
                Browser(release, "Unregister", staged.Browser, staged.ExtensionId);
            RemoveStagedFiles(staged);
        }

        string Release(string id) { return SafePath.Child(InstallRoot, "releases/" + id); }

        // Version metadata can lag the atomic installation record after an older
        // upgrade. Prove ownership of the registered release instead.
        internal bool OwnsRegistration(IDictionary<string, object> actual) {
            object version, icon;
            if (actual == null || !actual.TryGetValue("DisplayVersion", out version) || !actual.TryGetValue("DisplayIcon", out icon)) return false;
            if (!(version is string) || !Regex.IsMatch((string)version, "^[0-9][A-Za-z0-9.+-]{0,63}$", RegexOptions.IgnoreCase) || !(icon is string)) return false;
            var prefix = InstallRoot.TrimEnd('\\') + "\\releases\\";
            if (!((string)icon).StartsWith(prefix, StringComparison.OrdinalIgnoreCase)) return false;
            var match = Regex.Match(((string)icon).Substring(prefix.Length), @"^([a-f0-9]{32})\\tide-music\.exe$", RegexOptions.IgnoreCase);
            if (!match.Success) return false;
            try {
                var registered = Release(match.Groups[1].Value);
                if (!Registration.Matches(actual, Registration.Expected(registered, InstallRoot, (string)version))) return false;
                // Cleanup can already have removed the release named by stale metadata;
                // then prove the active installation. No stale command is ever run.
                var verified = registered;
                if (!SafePath.Exists(registered)) {
                    var active = State();
                    if (active == null) return false;
                    verified = Release(active.Release);
                }
                var ownershipPath = SafePath.Child(verified, ".tide-release.json");
                var ownership = SafePath.ReadJson(ownershipPath);
                var files = Json.Array(Json.Get(ownership, "Files"));
                if (!Same.Value(Json.Get(ownership, "Product"), Registration.Product) || files.Count == 0) return false;
                var owned = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
                foreach (var item in files) {
                    var relative = item as string;
                    if (relative == null || !Regex.IsMatch(relative, "^[A-Za-z0-9_. /-]+$") || Regex.IsMatch(relative, @"(^|/)\.\.(/|$)") || Path.IsPathRooted(relative)) return false;
                    var path = Path.GetFullPath(Path.Combine(verified, relative));
                    if (!path.StartsWith(verified + "\\", StringComparison.OrdinalIgnoreCase) || String.Equals(path, ownershipPath, StringComparison.OrdinalIgnoreCase) || !owned.Add(path)) return false;
                }
                foreach (var name in new[] { "tide-music.exe", "scripts/install-windows.ps1", "scripts/install-common.ps1" })
                    if (!owned.Contains(SafePath.Child(verified, name))) return false;
                VerifiedPayload(verified);
                return true;
            } catch (Exception) { return false; }
        }

        List<Process> OwnedProcesses() {
            var prefix = InstallRoot.TrimEnd('\\') + "\\";
            var owned = new List<Process>();
            foreach (var process in Process.GetProcesses()) {
                var keep = false;
                try { var path = process.MainModule.FileName; keep = path != null && path.StartsWith(prefix, StringComparison.OrdinalIgnoreCase); }
                catch (Exception) { }
                if (keep) owned.Add(process); else process.Dispose();
            }
            return owned;
        }
        bool AnyOwnedProcess() { var processes = OwnedProcesses(); foreach (var process in processes) process.Dispose(); return processes.Count != 0; }
        void AssertStopped() {
            if (AnyOwnedProcess()) throw new SetupException("Close Tide and its browser companion requests, then run setup again. Running processes were left untouched.");
        }
        // Only a committed update may ask owned player windows to close. Never
        // terminate a process, close a browser, or trust a name without ownership.
        bool Closable(Process process) {
            try {
                if (process.HasExited || process.ProcessName != "tide-music" || process.SessionId != Process.GetCurrentProcess().SessionId) return false;
                var path = Path.GetFullPath(process.MainModule.FileName);
                var prefix = InstallRoot.TrimEnd('\\') + "\\releases\\";
                if (!path.StartsWith(prefix, StringComparison.OrdinalIgnoreCase)) return false;
                var relative = path.Substring(prefix.Length);
                if (!Regex.IsMatch(relative, @"^[a-f0-9]{32}\\tide-music\.exe$", RegexOptions.IgnoreCase)) return false;
                var release = Release(relative.Substring(0, 32));
                var owner = SafePath.ReadJson(SafePath.Child(release, ".tide-release.json"));
                if (!Same.Value(Json.Get(owner, "Product"), Registration.Product) ||
                    !Json.Array(Json.Get(owner, "Files")).Any(file => Same.Value(file, "tide-music.exe"))) return false;
                VerifiedPayload(release);
                return true;
            } catch (Exception) { return false; }
        }
        bool RequestClose(Process process) {
            Process candidate = null;
            try {
                var expectedStart = process.StartTime.ToUniversalTime().Ticks;
                // Reopen and pin the target, then match its creation time and verify
                // its current path and payload before sending either close request.
                candidate = Process.GetProcessById(process.Id);
                var pinned = candidate.Handle;
                if (pinned == IntPtr.Zero || candidate.StartTime.ToUniversalTime().Ticks != expectedStart || !Closable(candidate) || candidate.HasExited) return false;
                if (candidate.CloseMainWindow()) return true;
                return !candidate.HasExited && WindowClose.RequestHidden((uint)candidate.Id);
            } catch (Exception) { return false; }
            finally { if (candidate != null) candidate.Dispose(); }
        }
        void WaitStopped() {
            var deadline = DateTime.UtcNow.AddSeconds(30);
            var requested = new HashSet<string>();
            var announced = false;
            while (true) {
                var processes = OwnedProcesses();
                try {
                    if (processes.Count == 0) return;
                    if (!announced) { Progress(5, "Closing Tide windows and waiting for browser requests to finish"); announced = true; }
                    foreach (var process in processes) {
                        try {
                            var identity = process.Id + ":" + process.StartTime.ToUniversalTime().Ticks;
                            if (!requested.Contains(identity) && RequestClose(process)) requested.Add(identity);
                        } catch (Exception) { }
                    }
                } finally { foreach (var process in processes) process.Dispose(); }
                if (!AnyOwnedProcess()) return;
                if (DateTime.UtcNow >= deadline)
                    throw new SetupException("Tide could not close every window or finish a browser request. Close Tide windows and retry. No process was force-stopped.");
                Thread.Sleep(250);
            }
        }
        void EnsureStopped(bool closeRunningPlayers) { if (closeRunningPlayers) WaitStopped(); else AssertStopped(); }

        static void Runtime(string release) {
            var destination = Path.GetFullPath(Path.Combine(release, "tools"));
            SafePath.AssertPlain(destination);
            if (SafePath.Exists(destination)) throw new SetupException("Runtime destination exists; choose a new folder rather than overwriting tools.");
            var downloads = Path.Combine(release, ".tools", "runtime-downloads-" + Guid.NewGuid().ToString("N"));
            SafePath.AssertPlain(downloads);
            Directory.CreateDirectory(downloads);
            var mpvArchive = Path.Combine(downloads, "mpv.zip");
            Downloads.File(Pins.Url(Pins.Mpv), Pins.Mpv.Sha256, mpvArchive);
            var mpvRoot = Path.Combine(downloads, "mpv");
            Downloads.Expand(mpvArchive, mpvRoot);
            var players = Directory.GetFiles(mpvRoot, "mpv.exe", SearchOption.AllDirectories)
                .Where(path => String.Equals(Path.GetFileName(path), "mpv.exe", StringComparison.OrdinalIgnoreCase)).ToList();
            if (players.Count != 1) throw new SetupException("mpv archive must contain exactly one mpv.exe.");
            Directory.CreateDirectory(destination);
            // Keep companion DLLs and upstream license files with mpv, not just the EXE.
            var mpvDirectory = Path.GetDirectoryName(players[0]);
            foreach (var file in Directory.GetFiles(mpvDirectory, "*", SearchOption.AllDirectories)) {
                var output = SafePath.Child(destination, file.Substring(mpvDirectory.Length + 1).Replace('\\', '/'));
                Directory.CreateDirectory(Path.GetDirectoryName(output));
                File.Copy(file, output, false);
            }
            // The official unpacked (onedir) build: the single-file EXE unpacks
            // itself to %TEMP% on every run, adding latency to each stream lookup.
            var ytDlpArchive = Path.Combine(downloads, "yt-dlp.zip");
            Downloads.File(Pins.Url(Pins.YtDlp), Pins.YtDlp.Sha256, ytDlpArchive);
            Downloads.Expand(ytDlpArchive, destination);
            if (!File.Exists(Path.Combine(destination, "yt-dlp.exe"))) throw new SetupException("yt-dlp archive did not contain yt-dlp.exe.");
            var denoArchive = Path.Combine(downloads, "deno.zip");
            Downloads.File(Pins.Url(Pins.Deno), Pins.Deno.Sha256, denoArchive);
            Downloads.Expand(denoArchive, destination);
        }

        // Embedded Python stays isolated: no system PATH, registry, user site
        // packages, pip bootstrap or existing environment. Pure-Python wheels only.
        static void Provider(string release) {
            var venv = Path.Combine(release, ".tools", "provider-venv");
            SafePath.AssertPlain(venv);
            if (SafePath.Exists(venv)) throw new SetupException("Managed provider destination exists; refusing to replace another environment.");
            var downloads = Path.Combine(release, ".tools", "provider-downloads-" + Guid.NewGuid().ToString("N"));
            SafePath.AssertPlain(downloads);
            Directory.CreateDirectory(downloads);
            var pythonArchive = Path.Combine(downloads, "python.zip");
            Downloads.File(Pins.PythonUrl, Pins.PythonSha256, pythonArchive);
            var interpreter = Path.Combine(venv, "Scripts");
            Downloads.Expand(pythonArchive, interpreter);
            var packages = Path.Combine(interpreter, "site-packages");
            Directory.CreateDirectory(packages);
            foreach (var requirement in File.ReadAllLines(Path.Combine(release, "helpers", "requirements.txt"))) {
                var pin = Regex.Match(requirement, "^([a-zA-Z0-9_.-]+)==([0-9.]+)$", RegexOptions.IgnoreCase);
                if (!pin.Success) throw new SetupException("Only exact pinned helper requirements are supported.");
                var name = pin.Groups[1].Value; var version = pin.Groups[2].Value;
                var metadata = Json.Object(Downloads.Metadata("https://pypi.org/pypi/" + name + "/" + version + "/json"));
                var wheels = Json.Array(Json.Get(metadata, "urls")).Select(Json.Object).Where(item =>
                    Same.Value(Json.Get(item, "packagetype"), "bdist_wheel") &&
                    Same.Match(Json.Get(item, "filename"), @"-(?:py3|py2\.py3)-none-any\.whl$") &&
                    !(Json.Get(item, "yanked") is bool && (bool)Json.Get(item, "yanked"))).ToList();
                if (wheels.Count != 1) throw new SetupException("Exactly one universal wheel is required for " + name + " " + version + ".");
                var url = Same.Text(Json.Get(wheels[0], "url"));
                var filename = Same.Text(Json.Get(wheels[0], "filename"));
                if (!Same.Match(url, "^https://files\\.pythonhosted\\.org/") || !Same.Match(filename, "^[a-zA-Z0-9_.-]+\\.whl$")) throw new SetupException("Unexpected wheel source.");
                var digests = Json.Object(Json.Get(wheels[0], "digests"));
                string pinned;
                if (!Pins.Wheels.TryGetValue(filename, out pinned) || !Same.Value(Json.Get(digests, "sha256"), pinned))
                    throw new SetupException("Helper wheel digest differs from its pinned checksum; review the dependency before updating.");
                var wheel = Path.Combine(downloads, filename);
                Downloads.File(url, pinned, wheel);
                Downloads.Expand(wheel, packages);
            }
            File.WriteAllText(Path.Combine(interpreter, "python314._pth"), "python314.zip\n.\nsite-packages\n", new UTF8Encoding(false));
            var check = new ProcessStartInfo {
                FileName = Path.Combine(interpreter, "python.exe"),
                Arguments = "-I -c \"import ytmusicapi, requests, certifi, ruamel.yaml; assert callable(ytmusicapi.YTMusic)\"",
                UseShellExecute = false, CreateNoWindow = true, WorkingDirectory = interpreter,
                RedirectStandardOutput = true, RedirectStandardError = true
            };
            VerifyPython(check, 120000);
        }
        internal static void VerifyPython(ProcessStartInfo check, int timeout) {
            using (var process = Process.Start(check)) {
                var output = process.StandardOutput.ReadToEndAsync(); var errors = process.StandardError.ReadToEndAsync();
                if (!process.WaitForExit(timeout)) {
                    // A child left running would lock the files that rollback removes.
                    try { process.Kill(); process.WaitForExit(); } catch (Exception) { }
                    throw new SetupException("Managed Python dependency verification timed out.");
                }
                output.Wait(5000); errors.Wait(5000);
                if (process.ExitCode != 0) throw new SetupException("Managed Python dependency verification failed.");
            }
        }

        static void Browser(string release, string mode, string browser, string extensionId) {
            if (Same.Value(browser, "None")) return;
            var directory = Path.GetFullPath(Path.Combine(release, "native-host"));
            if (mode == "Prepare") BrowserHost.Prepare(directory, Path.Combine(release, "tide-session-host.exe"), extensionId);
            else BrowserHost.Register(directory, browser, mode == "Unregister");
        }

        static void SaveOwnership(string release) {
            SafePath.AssertPlain(release);
            var record = Path.Combine(release, ".tide-release.json");
            var files = new List<string>();
            foreach (var file in Directory.GetFiles(release, "*", SearchOption.AllDirectories)) {
                if (String.Equals(file, record, StringComparison.OrdinalIgnoreCase)) continue;
                SafePath.AssertPlain(file);
                files.Add(file.Substring(release.Length + 1).Replace('\\', '/'));
            }
            Json.WriteFile(record, new Dictionary<string, object> { { "Product", Registration.Product }, { "Files", files } });
        }
        static List<string> OwnedReleasePaths(string release) {
            var record = SafePath.Child(release, ".tide-release.json");
            var state = SafePath.ReadJson(record);
            var files = Json.Array(Json.Get(state, "Files"));
            if (!Same.Value(Json.Get(state, "Product"), Registration.Product) || files.Count == 0) throw new SetupException("Invalid owned release.");
            var seen = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
            var paths = new List<string>();
            foreach (var file in files) {
                var path = SafePath.Child(release, Same.Text(file));
                if (String.Equals(path, record, StringComparison.OrdinalIgnoreCase) || !seen.Add(path)) throw new SetupException("Invalid or duplicate owned file.");
                paths.Add(path);
            }
            return paths;
        }
        // Preflight every path before removal; never recursively remove a tree.
        static void RemoveOwnedRelease(string release) {
            var record = SafePath.Child(release, ".tide-release.json");
            var directories = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
            var paths = OwnedReleasePaths(release);
            foreach (var path in paths) {
                for (var parent = Path.GetDirectoryName(path); !String.Equals(parent, release, StringComparison.OrdinalIgnoreCase); parent = Path.GetDirectoryName(parent))
                    directories.Add(parent);
            }
            foreach (var path in paths) if (File.Exists(path)) SafePath.DeleteFile(path);
            SafePath.DeleteFile(record);
            foreach (var directory in directories.OrderByDescending(path => path.Length)) if (SafePath.IsEmptyDirectory(directory)) Directory.Delete(directory);
            if (SafePath.IsEmptyDirectory(release)) Directory.Delete(release);
        }

        // Serialize per user before reading ANY ownership snapshot. The name is
        // shared with install-common.ps1 so both engines exclude each other.
        static T Serialized<T>(Func<T> action) {
            var name = "Global\\TideMusic.Setup." + WindowsIdentity.GetCurrent().User.Value;
            using (var mutex = new Mutex(false, name)) {
                bool acquired;
                try { acquired = mutex.WaitOne(0); } catch (AbandonedMutexException) { acquired = true; }
                if (!acquired) throw new SetupException("Another Tide setup or uninstall is running. Wait for it to finish, then retry.");
                try { return action(); } finally { mutex.ReleaseMutex(); }
            }
        }

        // Returns "TIDE_PREFLIGHT_OK" for a read-only preflight, otherwise the
        // installed player path.
        internal string Install(ZipArchive payload, string appVersion, bool preflightOnly, bool closeRunningPlayers) {
            if (preflightOnly && closeRunningPlayers) throw new ArgumentException("Read-only preflight cannot close player windows.");
            return Serialized(() => InstallCore(payload, appVersion, preflightOnly, closeRunningPlayers));
        }

        string InstallCore(ZipArchive zip, string appVersion, bool preflightOnly, bool closeRunningPlayers) {
            if (appVersion == null || !Regex.IsMatch(appVersion, "^[0-9][A-Za-z0-9.+-]{0,63}$")) throw new SetupException("Invalid application version.");
            Progress(5, "Checking the setup package");
            Payload.Validate(zip);
            var payload = PayloadNames(zip.GetEntry("tide-session-host.exe") != null, zip.GetEntry("tide-login.exe") != null);
            string browser = "None", extensionId = null;
            var old = State();
            var staged = old == null ? Staged() : null;
            SafePath.AssertPlain(ShortcutRoot);
            string oldRelease = null;
            var oldLinks = new Dictionary<string, Shortcut>(StringComparer.OrdinalIgnoreCase);
            if (old != null) {
                oldRelease = Release(old.Release);
                oldLinks = Registration.Shortcuts(oldRelease, InstallRoot);
                browser = old.Browser; extensionId = old.ExtensionId;
            } else if (staged != null) oldLinks = Registration.Shortcuts(Release(staged.Release), InstallRoot);
            var oldUninstall = Registration.Read();
            var stagedUninstall = oldUninstall != null && staged != null &&
                Registration.PartOf(oldUninstall, Registration.Expected(Release(staged.Release), InstallRoot, staged.AppVersion));
            if (oldUninstall != null && !stagedUninstall) {
                var oldVersion = old != null && old.HasAppVersion ? old.AppVersion : "0.1.0-preview";
                var expectedUninstall = old != null ? Registration.Expected(oldRelease, InstallRoot, oldVersion) : null;
                if (!Registration.Matches(oldUninstall, expectedUninstall) && (old == null || !OwnsRegistration(oldUninstall)))
                    throw new SetupException(Registration.Conflict(oldUninstall, expectedUninstall));
            }
            foreach (var name in new[] { "Tide.lnk", "Uninstall Tide.lnk" }) {
                var actual = Shortcuts.Read(Path.Combine(ShortcutRoot, name));
                if (actual != null && (!oldLinks.ContainsKey(name) || !actual.Matches(oldLinks[name]))) throw new SetupException("A different Start menu shortcut exists; it was left unchanged.");
            }
            if (preflightOnly) return "TIDE_PREFLIGHT_OK";
            EnsureStopped(closeRunningPlayers);
            var id = Guid.NewGuid().ToString("N");
            var release = Release(id);
            // Serialise install/update/removal. Root creation never replaces existing files.
            Directory.CreateDirectory(InstallRoot);
            var lockPath = Path.Combine(InstallRoot, ".tide-install.lock");
            var pending = Path.Combine(InstallRoot, ".tide-install.pending.json");
            var backup = Path.Combine(InstallRoot, ".tide-install.previous.json");
            var staging = Path.Combine(InstallRoot, StagingName);
            bool oldUnregistered = false, newRegistered = false, committed = false, pendingWritten = false, uninstallChanged = false;
            var touchedLinks = new List<string>();
            Dictionary<string, Shortcut> links = null;
            Dictionary<string, object> newUninstall = null;
            var lockFile = new FileStream(lockPath, FileMode.OpenOrCreate, FileAccess.ReadWrite, FileShare.None);
            try {
                // Recheck after locking, including the active revision.
                if (old != null) {
                    var current = State();
                    if (current == null || current.Release != old.Release) throw new SetupException("Installation changed; retry setup.");
                    // The record is valid, so an earlier update committed and only failed to delete these.
                    foreach (var leftover in new[] { backup, staging }) if (File.Exists(leftover)) SafePath.DeleteFile(leftover);
                    if (SafePath.Exists(pending)) throw new SetupException("An interrupted installation record exists; it was preserved for review.");
                } else {
                    if (staged != null) { RemoveStaged(staged, stagedUninstall ? oldUninstall : null); oldUninstall = null; }
                    if (!Untouched()) throw new SetupException("Installation changed; retry setup.");
                    WriteStaging(new StagedInstall { Release = id, AppVersion = appVersion, Browser = browser, ExtensionId = extensionId });
                }
                Progress(15, "Preparing a fresh installation");
                Directory.CreateDirectory(release);
                foreach (var name in payload.Concat(new[] { "SHA256SUMS.txt" })) {
                    var destination = SafePath.Child(release, name);
                    Directory.CreateDirectory(Path.GetDirectoryName(destination));
                    using (var input = zip.GetEntry(name).Open()) using (var output = new FileStream(destination, FileMode.CreateNew)) input.CopyTo(output);
                }
                VerifiedPayload(release);
                Progress(20, "Downloading and checking playback tools");
                Runtime(release);
                Progress(55, "Installing the private account helper");
                Provider(release);
                Progress(75, "Finishing app setup");
                Browser(release, "Prepare", browser, extensionId);
                EnsureStopped(closeRunningPlayers);
                if (old != null && !Same.Value(old.Browser, "None")) {
                    Browser(oldRelease, "Unregister", old.Browser, old.ExtensionId);
                    oldUnregistered = true;
                }
                Browser(release, "Register", browser, extensionId);
                newRegistered = !Same.Value(browser, "None");
                links = Registration.Shortcuts(release, InstallRoot);
                Directory.CreateDirectory(ShortcutRoot);
                foreach (var pair in links) {
                    var path = Path.Combine(ShortcutRoot, pair.Key);
                    var actual = Shortcuts.Read(path);
                    if (actual != null && (old == null || !actual.Matches(oldLinks[pair.Key]))) throw new SetupException("Start menu changed during setup; retry.");
                    touchedLinks.Add(pair.Key);
                    Shortcuts.Write(path, pair.Value);
                }
                Progress(90, "Adding Start menu and Windows uninstall entries");
                newUninstall = Registration.Expected(release, InstallRoot, appVersion);
                Registration.Set(oldUninstall, newUninstall);
                uninstallChanged = true;
                SaveOwnership(release);
                var next = new Dictionary<string, object> {
                    { "Product", Registration.Product }, { "Root", InstallRoot }, { "Release", id },
                    { "Browser", browser }, { "ExtensionId", extensionId }, { "AppVersion", appVersion } };
                if (SafePath.Exists(pending) || SafePath.Exists(backup)) throw new SetupException("An interrupted installation record exists; it was preserved for review.");
                Json.WriteFile(pending, next);
                pendingWritten = true;
                var record = Path.Combine(InstallRoot, ".tide-install.json");
                if (old != null) File.Replace(pending, record, backup); else File.Move(pending, record);
                committed = true;
                if (old != null) {
                    try { SafePath.DeleteFile(backup); } catch (Exception) { }
                    try { RemoveOwnedRelease(oldRelease); }
                    catch (Exception) { /* Update succeeded; previous owned files remain for a later removal. */ }
                } else {
                    try { SafePath.DeleteFile(staging); } catch (Exception) { /* The next setup or removal deletes it. */ }
                }
                Progress(100, "Tide is ready to open");
                return Path.Combine(release, "tide-music.exe");
            } catch {
                if (!committed) {
                    if (uninstallChanged) Registration.Set(newUninstall, oldUninstall);
                    if (pendingWritten && File.Exists(pending)) SafePath.DeleteFile(pending);
                    foreach (var name in touchedLinks) {
                        var path = Path.Combine(ShortcutRoot, name);
                        var actual = Shortcuts.Read(path);
                        if (actual == null || actual.Matches(links[name])) {
                            if (old != null) Shortcuts.Write(path, oldLinks[name]);
                            else if (actual != null) SafePath.DeleteFile(path);
                        }
                    }
                    if (newRegistered) Browser(release, "Unregister", browser, extensionId);
                    if (oldUnregistered) Browser(oldRelease, "Register", old.Browser, old.ExtensionId);
                    // Only files from the fresh, unexposed staging directory are owned.
                    // A locked file must not hide why setup failed; the next setup retries the cleanup.
                    try { if (Directory.Exists(release)) { SaveOwnership(release); RemoveOwnedRelease(release); } }
                    catch (Exception) { }
                }
                throw;
            } finally {
                lockFile.Dispose();
                File.Delete(lockPath);
                if (old == null && !committed) {
                    if (!Directory.Exists(release) && File.Exists(staging) && Staged() != null) SafePath.DeleteFile(staging);
                    foreach (var directory in new[] { Path.Combine(InstallRoot, "releases"), InstallRoot })
                        if (SafePath.IsEmptyDirectory(directory)) Directory.Delete(directory);
                }
            }
        }
    }
}
