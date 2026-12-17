import UIKit
import os

/// Where the iOS app keeps its per-user state (the Mac's AppEnvironment, in the app's container),
/// and whether it is the unit tests' host: then nothing touches the user's data (MAC-23's rule).
enum AppEnvironment {
    static let isRunningTests: Bool = {
        let env = ProcessInfo.processInfo.environment
        return env["XCTestConfigurationFilePath"] != nil || env["XCTestSessionIdentifier"] != nil
            || env["INKPAD_ISOLATED_STORAGE"] == "1"
    }()

    /// Recent Files and settings: the real defaults, or a private suite (emptied at launch) under test.
    static let defaults: UserDefaults = {
        guard isRunningTests else { return .standard }
        let suite = "app.inkpad.Inkpad.tests"
        let defaults = UserDefaults(suiteName: suite) ?? .standard
        defaults.removePersistentDomain(forName: suite)
        return defaults
    }()

    /// The clipboard for Inkpad++'s own copy commands: a private one under test, so the tests never
    /// overwrite what the user copied.
    static let pasteboard: UIPasteboard = isRunningTests
        ? (UIPasteboard(name: UIPasteboard.Name("app.inkpad.Inkpad.tests.pasteboard"), create: true) ?? .general)
        : .general

    /// Application Support/Inkpad++ inside the container (session, themes, stylers), or a throwaway
    /// folder under test.
    static let supportDirectory: URL = {
        if isRunningTests {
            return FileManager.default.temporaryDirectory.appendingPathComponent("Inkpad++Tests-\(ProcessInfo.processInfo.processIdentifier)")
        }
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? URL(fileURLWithPath: NSTemporaryDirectory())
        return base.appendingPathComponent("Inkpad++")
    }()

    /// The app's own Documents folder, which Files shows as "Inkpad++" (UIFileSharingEnabled):
    /// where new documents are saved unless the user picks another place.
    static let documentsDirectory: URL = {
        if isRunningTests { return supportDirectory.appendingPathComponent("Documents") }
        return FileManager.default.urls(for: .documentDirectory, in: .userDomainMask).first ?? supportDirectory
    }()

    /// The unified log; file paths go in as private (MAC-63).
    static let log = Logger(subsystem: "app.inkpad.Inkpad", category: "app")

    /// iOS keeps no system-wide recent documents list for apps; Inkpad's own (RecentFilesStore) is it.
    static func noteRecentDocument(_ url: URL) {}
}

// The AppKit geometry names the shared code uses (on the Mac and in swift-corelibs they exist).
typealias NSRect = CGRect
typealias NSPoint = CGPoint
typealias NSSize = CGSize
