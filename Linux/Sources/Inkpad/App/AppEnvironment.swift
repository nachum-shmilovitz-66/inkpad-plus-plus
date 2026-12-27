/// Where the Linux app keeps its per-user state (the Mac's AppEnvironment, on XDG paths), and
/// whether it runs under test (then nothing touches the user's files: MAC-23's rule).
enum AppEnvironment {
    static let isRunningTests: Bool = {
        let env = ProcessInfo.processInfo.environment
        // On Linux NSClassFromString("XCTestCase") finds nothing, so the test runner is also
        // recognised by its name (InkpadTests-test-runner, or an .xctest bundle).
        let runner = (ProcessInfo.processInfo.arguments.first ?? "").split(separator: "/").last.map(String.init) ?? ""
        return env["INKPAD_ISOLATED_STORAGE"] == "1" || NSClassFromString("XCTestCase") != nil
            || runner.hasSuffix("-test-runner") || runner.hasSuffix(".xctest")
    }()

    static let defaults: UserDefaults = {
        guard isRunningTests else { return .standard }
        let suite = "app.inkpad.Inkpad.tests"
        let defaults = UserDefaults(suiteName: suite) ?? .standard
        defaults.removePersistentDomain(forName: suite)
        return defaults
    }()

    /// $XDG_CONFIG_HOME/Inkpad++ (normally ~/.config/Inkpad++), or a throwaway folder under test.
    static let supportDirectory: URL = {
        if isRunningTests {
            return FileManager.default.temporaryDirectory.appendingPathComponent("Inkpad++Tests-\(ProcessInfo.processInfo.processIdentifier)")
        }
        return configFolder(ProcessInfo.processInfo.environment).appendingPathComponent("Inkpad++")
    }()

    /// $XDG_CONFIG_HOME, or ~/.config when it isn't set to an absolute path (the XDG specification
    /// says to ignore a relative one, which would depend on the folder the app was started in).
    static func configFolder(_ environment: [String: String]) -> URL {
        environment["XDG_CONFIG_HOME"].flatMap { $0.hasPrefix("/") ? URL(fileURLWithPath: $0) : nil }
            ?? FileManager.default.homeDirectoryForCurrentUser.appendingPathComponent(".config")
    }

    /// Adds a file to the desktop's recent files (GtkRecentManager), never from the tests.
    static func noteRecentDocument(_ url: URL) {
        guard !isRunningTests, let manager = gtk_recent_manager_get_default() else { return }
        _ = gtk_recent_manager_add_item(manager, url.absoluteString)
    }
}
