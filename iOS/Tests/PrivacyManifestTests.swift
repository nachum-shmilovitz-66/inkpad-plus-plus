import XCTest

@testable import Inkpad

/// App Store Connect refuses an app that uses a "required reason" API without declaring it.
final class PrivacyManifestTests: XCTestCase {
    private func manifest() throws -> [String: Any] {
        let url = try XCTUnwrap(Bundle.main.url(forResource: "PrivacyInfo", withExtension: "xcprivacy"),
                                "the privacy manifest is missing from the app")
        let plist = try PropertyListSerialization.propertyList(from: Data(contentsOf: url), format: nil)
        return try XCTUnwrap(plist as? [String: Any])
    }

    func testDeclaresEveryRequiredReasonAPITheAppUses() throws {
        let entries = try XCTUnwrap(manifest()["NSPrivacyAccessedAPITypes"] as? [[String: Any]])
        var declared: [String: [String]] = [:]
        for entry in entries {
            let type = try XCTUnwrap(entry["NSPrivacyAccessedAPIType"] as? String)
            declared[type] = entry["NSPrivacyAccessedAPITypeReasons"] as? [String]
        }
        XCTAssertEqual(declared, [
            "NSPrivacyAccessedAPICategoryUserDefaults": ["CA92.1"],
            "NSPrivacyAccessedAPICategoryFileTimestamp": ["C617.1", "3B52.1"],
            "NSPrivacyAccessedAPICategorySystemBootTime": ["35F9.1"],
        ])
    }

    /// App Store Connect also refuses these characters in the executable's name (error 90121).
    func testTheExecutableNameIsAccepted() throws {
        let name = try XCTUnwrap(Bundle.main.object(forInfoDictionaryKey: "CFBundleExecutable") as? String)
        XCTAssertNil(name.rangeOfCharacter(from: CharacterSet(charactersIn: "\\[]{}()+*")), name)
        XCTAssertEqual(Bundle.main.object(forInfoDictionaryKey: "CFBundleDisplayName") as? String ?? AppName.display, "Inkpad++")
    }

    func testNothingIsUsedForTracking() throws {
        let manifest = try manifest()
        XCTAssertEqual(manifest["NSPrivacyTracking"] as? Bool, false)
        let collected = try XCTUnwrap(manifest["NSPrivacyCollectedDataTypes"] as? [[String: Any]])
        // What Send Feedback can carry: the message, the contact, screenshots, the app's log.
        XCTAssertEqual(collected.compactMap { $0["NSPrivacyCollectedDataType"] as? String }.map { $0.replacingOccurrences(of: "NSPrivacyCollectedDataType", with: "") },
                       ["CustomerSupport", "Name", "EmailAddress", "PhotosorVideos", "OtherDiagnosticData"])
        for entry in collected {
            XCTAssertEqual(entry["NSPrivacyCollectedDataTypeTracking"] as? Bool, false)
        }
    }
}
