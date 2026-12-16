/// The Linux desktop around the app (MAC-97): its version, starting other programs, and where
/// Send Feedback opens the browser and the file manager.

/// The version scripts/build-linux.sh writes next to the binary from project.yml's
/// MARKETING_VERSION, so the Linux and Mac builds of one commit report the same version.
enum AppVersion {
    static let current: String = read(Bundle.main.resourceURL?.appendingPathComponent("version.txt"))

    static func read(_ url: URL?) -> String {
        guard let url, let text = try? String(contentsOf: url, encoding: .utf8) else { return "0.0.0" }
        let version = text.trimmingCharacters(in: .whitespacesAndNewlines)
        return SemanticVersion(version) != nil ? version : "0.0.0"
    }
}

/// Starts a program found on PATH with fixed arguments, never through a shell.
enum Launcher {
    static func path(of program: String) -> String? {
        if program.hasPrefix("/") { return FileManager.default.isExecutableFile(atPath: program) ? program : nil }
        let paths = (ProcessInfo.processInfo.environment["PATH"] ?? "/usr/bin:/bin").split(separator: ":")
        return paths.map { "\($0)/\(program)" }.first { FileManager.default.isExecutableFile(atPath: $0) }
    }

    /// True when the program started (and, with `wait`, exited with status 0).
    @discardableResult
    static func run(_ program: String, _ arguments: [String], directory: URL? = nil, wait: Bool = false) -> Bool {
        guard let executable = path(of: program) else { return false }
        let process = Process()
        process.executableURL = URL(fileURLWithPath: executable)
        process.arguments = arguments
        process.standardOutput = FileHandle.nullDevice
        process.standardError = FileHandle.nullDevice
        if let directory { process.currentDirectoryURL = directory }
        do {
            try process.run()
        } catch {
            return false
        }
        guard wait else { return true }
        process.waitUntilExit()
        return process.terminationStatus == 0
    }

    static func openURL(_ url: URL) { run("xdg-open", [url.absoluteString]) }
}

extension Feedback {
    /// Chrome or Chromium when installed, else the default browser; the file manager for the zip
    /// (selected in it through the FileManager1 D-Bus interface, else its folder opened).
    static let systemOpener = Opener(
        openInChrome: { url in
            onMainLoop {
                for browser in ["google-chrome", "google-chrome-stable", "chromium", "chromium-browser"]
                where Launcher.run(browser, [url.absoluteString]) { return }
                Launcher.openURL(url)
            }
        },
        reveal: { zip in
            onMainLoop {
                let shown = Launcher.run("gdbus", ["call", "--session", "--dest", "org.freedesktop.FileManager1",
                                                   "--object-path", "/org/freedesktop/FileManager1",
                                                   "--method", "org.freedesktop.FileManager1.ShowItems",
                                                   "['\(zip.absoluteString)']", ""], wait: true)
                if !shown { Launcher.run("xdg-open", [zip.deletingLastPathComponent().path]) }
            }
        })
}

/// PNG bytes of a GdkPixbuf (a pasted image, the window's screenshot).
func pngData(_ pixbuf: OpaquePointer) -> Data? {
    var buffer: UnsafeMutablePointer<gchar>?
    var size: gsize = 0
    var error: UnsafeMutablePointer<GError>?
    guard gdk_pixbuf_save_to_bufferv(pixbuf, &buffer, &size, "png", nil, nil, &error) != 0, let buffer else {
        if let error { g_error_free(error) }
        return nil
    }
    defer { g_free(buffer) }
    return Data(bytes: buffer, count: Int(size))
}
