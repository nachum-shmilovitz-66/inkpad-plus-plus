/// Where the Linux app keeps its per-user state (the Mac's AppEnvironment, on XDG paths), and
/// whether it runs under test (then nothing touches the user's files: MAC-23's rule).
enum AppEnvironment {
    static let isRunningTests: Bool = {
        let env = ProcessInfo.processInfo.environment
        return env["INKPAD_ISOLATED_STORAGE"] == "1" || NSClassFromString("XCTestCase") != nil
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
        let env = ProcessInfo.processInfo.environment
        let base = env["XDG_CONFIG_HOME"].flatMap { $0.isEmpty ? nil : URL(fileURLWithPath: $0) }
            ?? FileManager.default.homeDirectoryForCurrentUser.appendingPathComponent(".config")
        return base.appendingPathComponent("Inkpad++")
    }()

    /// Adds a file to the desktop's recent files (GtkRecentManager), never from the tests.
    static func noteRecentDocument(_ url: URL) {
        guard !isRunningTests, let manager = gtk_recent_manager_get_default() else { return }
        _ = gtk_recent_manager_add_item(manager, url.absoluteString)
    }
}
