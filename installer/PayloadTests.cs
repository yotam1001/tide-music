using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.IO.Compression;
using System.Diagnostics;
using System.Text;
using System.Windows.Forms;
using TideSetup;

internal static class PayloadTests {
    // Tide has no console. A copy of this console program would open a visible
    // one, and closing that window ends the fixture with the wrong exit code.
    static void CopyAsWindowedPlayer(string path) {
        var image = File.ReadAllBytes(System.Reflection.Assembly.GetExecutingAssembly().Location);
        var subsystem = BitConverter.ToInt32(image, 0x3c) + 0x5c;
        if (image[subsystem] != 3) throw new Exception("Unexpected fixture program type.");
        image[subsystem] = 2;
        File.WriteAllBytes(path, image);
    }
    static MemoryStream Fixture(string mutation) {
        var bytes = new MemoryStream();
        using (var zip = new ZipArchive(bytes, ZipArchiveMode.Create, true)) {
            var manifest = new StringBuilder();
            foreach (var name in Payload.Files) {
                if (mutation == "missing" && name == "LICENSE") continue;
                var data = Encoding.UTF8.GetBytes("public fixture, never executed");
                using (var stream = zip.CreateEntry(name).Open()) stream.Write(data, 0, data.Length);
                string hash; using (var stream = new MemoryStream(data)) hash = Payload.Hash(stream);
                if (mutation == "checksum" && name == "LICENSE") hash = new String('0', 64);
                manifest.Append(hash).Append("  ").Append(name).Append('\n');
            }
            if (mutation == "traversal") zip.CreateEntry("../outside");
            if (mutation == "duplicate") zip.CreateEntry("LICENSE");
            if (mutation == "case") zip.CreateEntry("license");
            if (mutation == "partial") manifest.Clear();
            if (mutation == "host" || mutation == "host-native") {
                foreach (var name in new string[] { "tide-session-host.exe", "scripts/setup-browser-companion.ps1", "docs/BROWSER_COMPANION.md" }) {
                    var data = Encoding.UTF8.GetBytes("public fixture");
                    using (var stream = zip.CreateEntry(name).Open()) stream.Write(data, 0, data.Length);
                    using (var stream = new MemoryStream(data)) manifest.Append(Payload.Hash(stream)).Append("  ").Append(name).Append('\n');
                }
            }
            if (mutation == "native" || mutation == "host-native") {
                var data = Encoding.UTF8.GetBytes("public fixture, never executed");
                using (var stream = zip.CreateEntry("tide-login.exe").Open()) stream.Write(data, 0, data.Length);
                using (var stream = new MemoryStream(data)) manifest.Append(Payload.Hash(stream)).Append("  tide-login.exe\n");
            }
            using (var writer = new StreamWriter(zip.CreateEntry("SHA256SUMS.txt").Open())) writer.Write(manifest);
        }
        bytes.Position = 0; return bytes;
    }
    [STAThread] public static int Main(string[] args) {
        var fixtureName = Path.GetFileName(System.Reflection.Assembly.GetExecutingAssembly().Location);
        if (args.Length == 4 && args[0] == "--print-registration") {
            // Compared with install-common.ps1 by scripts/test_installer_bootstrap.py.
            var links = Registration.Shortcuts(args[1], args[2]).ToDictionary(pair => pair.Key, pair => (object)new Dictionary<string, object> {
                { "Target", pair.Value.Target }, { "Arguments", pair.Value.Arguments }, { "WorkingDirectory", pair.Value.WorkingDirectory }, { "Icon", pair.Value.Icon } });
            Console.WriteLine(Json.Write(new Dictionary<string, object> {
                { "registration", Registration.Expected(args[1], args[2], args[3]) }, { "links", links },
                { "payload", InstallEngine.PayloadNames(true, true) } }));
            return 0;
        }
        if (fixtureName == "startup-failure.exe") return 37;
        if (fixtureName == "startup-success.exe") { System.Threading.Thread.Sleep(30000); return 0; }
        if (args.Length == 2 && args[0] == "--reopen-child") {
            using (var player = SetupWindow.StartPlayer(args[1], false)) Console.WriteLine("REOPENED|" + player.Id);
            return 0;
        }
        if (args.Length == 1 && args[0] == "--handoff-child") { System.Threading.Thread.Sleep(1200); return 0; }
        if (args.Length == 1 && args[0].StartsWith("--readiness-child", StringComparison.Ordinal)) {
            if (args[0] == "--readiness-child-utf16") {
                Console.InputEncoding = Encoding.Unicode; Console.OutputEncoding = Encoding.Unicode;
            }
            try {
                UpdateOptions.Parse(new[] { "--update-from", Int32.MaxValue.ToString(), "--confirm-ready" }).ConfirmPrepared();
                return 0;
            } catch (OperationCanceledException) { return 23; }
        }
        if (args.Length == 1 && args[0] == "--preflight-failure-child") {
            return UpdateOptions.Parse(new[] { "--update-from", Int32.MaxValue.ToString(), "--confirm-ready" })
                .ReportPreflightFailure(new IOException("Windows uninstall entry mismatch; private-path-and-value")) ? 0 : 1;
        }
        using (var form = new SetupWindow(true)) {
            if (form.Controls["chromeConnection"] != null || form.Controls["chromeExtensionId"] != null)
                throw new Exception("The standard installer must not offer browser registration.");
            foreach (Control control in form.Controls) {
                if (control.Left < 0 || control.Top < 0 || control.Right > form.ClientSize.Width || control.Bottom > form.ClientSize.Height)
                    throw new Exception("Installer control is outside its client area: " + control.GetType().Name);
            }
        }
        if (Payload.AppVersion != "0.1.0-preview.1") throw new Exception("Embedded installer version was lost.");
        foreach (var invalid in new string[][] { new[] { "--update-from", "0" }, new[] { "--update-from", "-1" }, new[] { "--update-from", "1", "extra" }, new[] { "--unknown" }, new[] { "--update-from", Process.GetCurrentProcess().Id.ToString() } }) {
            try { UpdateOptions.Parse(invalid); throw new Exception("Invalid update handoff accepted."); }
            catch (ArgumentException) { }
        }
        if (UpdateOptions.Parse(new string[0]) != null || UpdateOptions.Parse(new[] { "--preview" }) != null)
            throw new Exception("Normal setup unexpectedly enabled automatic installation.");
        var deadParent = UpdateOptions.Parse(new[] { "--update-from", Int32.MaxValue.ToString() });
        deadParent.WaitForPlayer();
        deadParent.WaitForPlayer(); // Retrying setup must not re-identify a reused PID.
        using (var rejected = Process.Start(new ProcessStartInfo {
            FileName = System.Reflection.Assembly.GetExecutingAssembly().Location,
            Arguments = "--preflight-failure-child", UseShellExecute = false, CreateNoWindow = true,
            RedirectStandardOutput = true, RedirectStandardError = true
        })) {
            var result = rejected.StandardOutput.ReadToEndAsync();
            if (!rejected.WaitForExit(10000) || rejected.ExitCode != 0 || result.Result.Trim() != "TIDE_UPDATE_FAILED|ownership")
                throw new Exception("Preflight error must identify its category without private values.");
        }
        foreach (var encoding in new[] { "", "-utf16" }) foreach (var preamble in new[] { false, true }) foreach (var response in new[] { "COMMIT", "CANCEL" }) {
            using (var prepared = Process.Start(new ProcessStartInfo {
                FileName = System.Reflection.Assembly.GetExecutingAssembly().Location,
                Arguments = "--readiness-child" + encoding, UseShellExecute = false, CreateNoWindow = true,
                RedirectStandardOutput = true, RedirectStandardInput = true, RedirectStandardError = true
            })) {
                var ready = prepared.StandardOutput.ReadLineAsync();
                if (!ready.Wait(10000) || ready.Result != "TIDE_UPDATE_READY|" + Int32.MaxValue + "|" + Payload.AppVersion)
                    throw new Exception("Setup readiness receipt was missing or incorrect.");
                if (prepared.HasExited) throw new Exception("Setup proceeded before explicit commit.");
                var input = prepared.StandardInput;
                if (preamble && input.Encoding.GetPreamble().Length == 0) {
                    var marker = new byte[] { 0xef, 0xbb, 0xbf };
                    input.BaseStream.Write(marker, 0, marker.Length);
                }
                var bytes = Encoding.ASCII.GetBytes(response + "\n");
                input.BaseStream.Write(bytes, 0, bytes.Length); input.BaseStream.Flush();
                if (!prepared.WaitForExit(10000)) {
                    prepared.Kill(); prepared.WaitForExit();
                    throw new Exception("Setup " + response + encoding + " timed out.");
                }
                if (prepared.ExitCode != (response == "COMMIT" ? 0 : 23))
                    throw new Exception("Setup " + response + encoding + " returned " + prepared.ExitCode + ": " + prepared.StandardError.ReadToEnd());
            }
        }
        using (var updateForm = new SetupWindow(true, deadParent)) {
            if (updateForm.ShowInTaskbar) throw new Exception("Automatic updates must not show a setup taskbar window.");
        }
        var handoffRoot = Path.Combine(Path.GetTempPath(), "tide-handoff-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(handoffRoot);
        var childPath = Path.Combine(handoffRoot, "tide-music.exe");
        try {
            File.Copy(System.Reflection.Assembly.GetExecutingAssembly().Location, childPath);
            using (var child = Process.Start(new ProcessStartInfo { FileName = childPath, Arguments = "--handoff-child", UseShellExecute = false, CreateNoWindow = true })) {
                UpdateOptions.Parse(new[] { "--update-from", child.Id.ToString() }).WaitForPlayer();
                if (!child.HasExited || child.ExitCode != 0) throw new Exception("Setup did not wait for normal Tide shutdown.");
            }
        } finally { File.Delete(childPath); Directory.Delete(handoffRoot); }
        var scratch = Path.Combine(Path.GetTempPath(), "tide setup process " + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(scratch);
        var failedPlayer = Path.Combine(scratch, "startup-failure.exe");
        var goodPlayer = Path.Combine(scratch, "startup-success.exe");
        CopyAsWindowedPlayer(failedPlayer);
        CopyAsWindowedPlayer(goodPlayer);
        try {
            for (var attempt = 0; attempt < 2; attempt++) {
                // A busy PC can need seconds to scan and start this fresh copy.
                try { SetupWindow.StartPlayer(failedPlayer, false, 20000); throw new Exception("Early startup exit was treated as a restart success."); }
                catch (IOException error) { if (!error.Message.Contains("exit 37")) throw; }
            }
            using (var running = SetupWindow.StartPlayer(goodPlayer, false)) {
                if (running.HasExited) throw new Exception("Started player was not alive.");
                running.Kill(); running.WaitForExit();
            }
            using (var launcher = Process.Start(new ProcessStartInfo {
                FileName = System.Reflection.Assembly.GetExecutingAssembly().Location,
                Arguments = "--reopen-child \"" + goodPlayer + "\"", UseShellExecute = false,
                CreateNoWindow = true, RedirectStandardOutput = true, RedirectStandardError = true
            })) {
                var receipt = launcher.StandardOutput.ReadLineAsync();
                if (!receipt.Wait(10000) || receipt.Result == null || !receipt.Result.StartsWith("REOPENED|", StringComparison.Ordinal))
                    throw new Exception("Reopen fixture did not identify its child.");
                using (var player = Process.GetProcessById(Int32.Parse(receipt.Result.Substring(9)))) {
                    try {
                        if (player.MainModule.FileName != goodPlayer || player.HasExited)
                            throw new Exception("Reopened fixture is not the expected live child.");
                        var remaining = launcher.StandardOutput.ReadToEndAsync();
                        var errors = launcher.StandardError.ReadToEndAsync();
                        if (!launcher.WaitForExit(10000) || launcher.ExitCode != 0 || !remaining.Wait(2000) || !errors.Wait(2000))
                            throw new Exception("Reopened player retained the setup output pipes.");
                    } finally { if (!player.HasExited) { player.Kill(); player.WaitForExit(); } }
                }
            }
            // A timed-out check must stop its child, or rollback cannot delete the locked file.
            Expect<SetupException>(delegate { InstallEngine.VerifyPython(new ProcessStartInfo {
                FileName = goodPlayer, UseShellExecute = false, CreateNoWindow = true,
                RedirectStandardOutput = true, RedirectStandardError = true }, 200); }, "Timed-out check was accepted.");
            File.Delete(goodPlayer);
        } finally { File.Delete(failedPlayer); File.Delete(goodPlayer); }
        Directory.Delete(scratch);
        foreach (var mutation in new string[] { "good", "host", "native", "host-native", "missing", "traversal", "duplicate", "case", "checksum", "partial" }) {
            bool valid = true;
            using (var stream = Fixture(mutation)) using (var zip = new ZipArchive(stream, ZipArchiveMode.Read)) {
                try { Payload.Validate(zip); } catch (InvalidDataException) { valid = false; }
            }
            if (valid != (mutation == "good" || mutation == "host" || mutation == "native" || mutation == "host-native")) throw new Exception("Payload gate regression: " + mutation);
        }
        Console.WriteLine("PASS: payload checksums, exact file set, traversal, duplicates and case");
        EngineTests();
        Console.WriteLine("PASS: native install engine paths, archives, downloads and registration matching");
        if (Program.Mode(new string[0]) != "gui" || Program.Mode(new[] { "--silent" }) != "silent" ||
            Program.Mode(new[] { "--preview" }) != "preview" || Program.Mode(new[] { "--help" }) != "help" ||
            Program.Mode(new[] { "--verify-payload" }) != "verify" ||
            Program.Mode(new[] { "--unknown" }) != "invalid" || Program.Mode(new[] { "--silent", "--preview" }) != "invalid" ||
            Program.Mode(new[] { "--update-from", "-1" }) != "invalid" || Program.Mode(new[] { "--update-from", "12345", "--confirm-ready" }) != "update")
            throw new Exception("Command-line routing regression");
        if (Program.SetupVersion() != "0.1.0-preview.1") throw new Exception("Embedded setup version was not read");
        Console.WriteLine("PASS: silent setup routing and embedded version"); return 0;
    }

    static void Expect<T>(Action action, string message) where T : Exception {
        try { action(); } catch (T) { return; }
        throw new Exception(message);
    }
    // Only the file recovery runs here: it never reads the registry or Start menu.
    static void InterruptedInstallTests(string scratch) {
        var saved = Environment.GetEnvironmentVariable("LOCALAPPDATA");
        InstallEngine engine;
        // This process only: point the engine at the fixture, never the real installation.
        Environment.SetEnvironmentVariable("LOCALAPPDATA", Path.Combine(scratch, "local"));
        try { engine = new InstallEngine(null); } finally { Environment.SetEnvironmentVariable("LOCALAPPDATA", saved); }
        var root = engine.InstallRoot;
        if (!root.StartsWith(scratch, StringComparison.OrdinalIgnoreCase)) throw new Exception("Fixture install root escaped.");
        var id = new String('d', 32);
        var player = Path.Combine(root, "releases", id, "tools", "tide-music.exe");
        Directory.CreateDirectory(Path.Combine(root, "releases"));
        File.WriteAllText(Path.Combine(root, ".tide-install.lock"), "");
        if (engine.State() != null) throw new Exception("Empty scaffolding was treated as an installation.");
        Directory.CreateDirectory(Path.GetDirectoryName(player));
        File.WriteAllText(player, "partial copy");
        Expect<SetupException>(delegate { engine.State(); }, "Unmarked files were treated as Tide's.");
        engine.WriteStaging(new StagedInstall { Release = id, AppVersion = "1.2.3", Browser = "None" });
        if (engine.State() != null || engine.Staged() == null || engine.Staged().Release != id) throw new Exception("Interrupted install was not recognized.");
        var unrelated = Path.Combine(root, "unrelated.txt");
        File.WriteAllText(unrelated, "keep");
        Expect<SetupException>(delegate { engine.State(); }, "Unrelated files were treated as Tide's.");
        File.Delete(unrelated);
        engine.RemoveStagedFiles(engine.Staged());
        if (File.Exists(player) || Directory.EnumerateFileSystemEntries(Path.Combine(root, "releases")).Any() || engine.Staged() != null || engine.State() != null)
            throw new Exception("Interrupted install was not cleaned up.");
    }
    static void EngineTests() {
        var root = Path.Combine(Path.GetTempPath(), "tide-engine-test-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(root);
        try {
            foreach (var invalid in new[] { "../outside", "a/../../b", "a\\b", "C:/x", "", "name*" })
                Expect<IOException>(delegate { SafePath.Child(root, invalid); }, "Unsafe relative path accepted: " + invalid);
            if (SafePath.Child(root, "scripts/install-windows.ps1") != Path.Combine(root, "scripts", "install-windows.ps1"))
                throw new Exception("Installation child path was not normalized.");
            Expect<IOException>(delegate { Downloads.File("http://example.invalid/a", new String('a', 64), Path.Combine(root, "a")); }, "Plain HTTP download accepted.");
            Expect<IOException>(delegate { Downloads.File("https://example.invalid/a", "not-a-hash", Path.Combine(root, "a")); }, "Unpinned download accepted.");

            // Packages are verified against their own checksum list before use.
            var package = Path.Combine(root, "package");
            var names = InstallEngine.PayloadNames(false, false);
            var sums = new StringBuilder();
            foreach (var name in names) {
                var path = Path.Combine(package, name.Replace('/', '\\'));
                Directory.CreateDirectory(Path.GetDirectoryName(path));
                File.WriteAllText(path, "fixture " + name);
                using (var stream = File.OpenRead(path)) sums.Append(Payload.Hash(stream)).Append("  ").Append(name).Append('\n');
            }
            File.WriteAllText(Path.Combine(package, "SHA256SUMS.txt"), sums.ToString());
            if (InstallEngine.VerifiedPayload(package).Count != names.Count) throw new Exception("Verified package names differ.");
            File.AppendAllText(Path.Combine(package, "LICENSE"), "tampered");
            Expect<IOException>(delegate { InstallEngine.VerifiedPayload(package); }, "Tampered package accepted.");

            // Archives never overwrite, duplicate or escape their destination.
            var archive = Path.Combine(root, "fixture.zip");
            using (var zip = ZipFile.Open(archive, ZipArchiveMode.Create)) {
                zip.CreateEntry("tools/");
                using (var writer = new StreamWriter(zip.CreateEntry("tools/a.txt").Open())) writer.Write("a");
            }
            var expanded = Path.Combine(root, "expanded");
            Downloads.Expand(archive, expanded);
            if (File.ReadAllText(Path.Combine(expanded, "tools", "a.txt")) != "a") throw new Exception("Archive was not expanded.");
            Expect<IOException>(delegate { Downloads.Expand(archive, expanded); }, "Archive overwrote existing files.");
            var hostile = Path.Combine(root, "hostile.zip");
            using (var zip = ZipFile.Open(hostile, ZipArchiveMode.Create)) zip.CreateEntry("../escape.txt");
            Expect<IOException>(delegate { Downloads.Expand(hostile, Path.Combine(root, "hostile")); }, "Archive traversal accepted.");

            // Registry snapshots compare like PowerShell and never leak values.
            var expected = Registration.Expected(Path.Combine(root, "releases", new String('a', 32)), root, "1.2.3");
            var actual = new Dictionary<string, object>(expected, StringComparer.OrdinalIgnoreCase);
            actual["DisplayIcon"] = ((string)actual["DisplayIcon"]).ToUpperInvariant();
            actual["NoModify"] = "1";
            if (!Registration.Matches(actual, expected)) throw new Exception("Equivalent uninstall registration did not match.");
            actual["DisplayVersion"] = "private-value"; actual["Extra"] = "x";
            var conflict = Registration.Conflict(actual, expected);
            if (Registration.Matches(actual, expected) || !conflict.Contains("DisplayVersion, AdditionalRegistryFields") || conflict.Contains("private-value"))
                throw new Exception("Uninstall conflict report regressed: " + conflict);
            if (!Registration.Matches(null, null) || Registration.Matches(actual, null)) throw new Exception("Missing registration comparison regressed.");
            var partial = new Dictionary<string, object>(expected, StringComparer.OrdinalIgnoreCase);
            partial.Remove("NoRepair");
            if (!Registration.PartOf(partial, expected) || Registration.PartOf(actual, expected)) throw new Exception("Partial registration comparison regressed.");
            if (SetupWindow.OpenFailure(false).Contains("Update") || !SetupWindow.OpenFailure(true).Contains("Update")) throw new Exception("A first install was described as an update.");
            InterruptedInstallTests(root);
            Expect<ArgumentException>(delegate { new InstallEngine(null).Install(null, "1.0.0", true, true); }, "Preflight accepted player shutdown.");
        } finally { Directory.Delete(root, true); }
    }
}
