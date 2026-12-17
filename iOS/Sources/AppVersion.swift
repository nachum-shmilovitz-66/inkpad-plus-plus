import Foundation

/// The app's version. iOS has no updater (TestFlight and the App Store deliver updates); the
/// shared code and tests know the version by the Mac's and Linux's name for it.
enum UpdateController {
    static var currentVersion: String {
        Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "0"
    }
}
