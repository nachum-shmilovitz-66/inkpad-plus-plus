#if canImport(AppKit)
import AppKit
#endif
import XCTest
@testable import Inkpad

/// MAC-84, MAC-88: Send Feedback — the zip, the shared feedback service with Gmail as the fallback, the attachment
/// rules, the sheet and the Help menu item. Same behaviour as RDPilot's, which built the reference.
final class FeedbackTests: XCTestCase {
    private let noon = ISO8601DateFormatter().date(from: "2026-12-15T10:00:00Z")!
    private var dir: URL!

    override func setUpWithError() throws {
        dir = FileManager.default.temporaryDirectory.appendingPathComponent("feedback-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    }

    override func tearDownWithError() throws {
        try? FileManager.default.removeItem(at: dir)
    }

    private func writeLog(_ url: URL, bytes: Int, modified: Date) throws {
        try Data(repeating: 120, count: bytes).write(to: url)
        try FileManager.default.setAttributes([.modificationDate: modified], ofItemAtPath: url.path)
    }

    private func entries(_ zip: URL) throws -> [String] {
        #if os(iOS)
        // No unzip tool on iOS: read the names from the zip's central directory.
        let bytes = [UInt8](try Data(contentsOf: zip))
        func u16(_ i: Int) -> Int { Int(bytes[i]) | Int(bytes[i + 1]) << 8 }
        var names: [String] = []
        var i = 0
        while i + 46 <= bytes.count {
            if bytes[i] == 0x50, bytes[i + 1] == 0x4B, bytes[i + 2] == 0x01, bytes[i + 3] == 0x02 {
                let nameLength = u16(i + 28), extra = u16(i + 30), comment = u16(i + 32)
                let name = String(decoding: bytes[(i + 46)..<(i + 46 + nameLength)], as: UTF8.self)
                if !name.hasSuffix("/") { names.append(name) }
                i += 46 + nameLength + extra + comment
            } else {
                i += 1
            }
        }
        return names.sorted()
        #else
        let out = dir.appendingPathComponent("unzipped-\(UUID().uuidString)")
        let p = Process()
        #if os(Linux)
        p.executableURL = URL(fileURLWithPath: "/usr/bin/unzip")
        p.arguments = ["-q", zip.path, "-d", out.path]
        p.standardOutput = FileHandle.nullDevice
        #else
        p.executableURL = URL(fileURLWithPath: "/usr/bin/ditto")
        p.arguments = ["-x", "-k", zip.path, out.path]
        #endif
        try p.run()
        p.waitUntilExit()
        let e = FileManager.default.enumerator(at: out, includingPropertiesForKeys: [.isRegularFileKey])!
        return e.compactMap { ($0 as? URL).flatMap { (try? $0.resourceValues(forKeys: [.isRegularFileKey]))?.isRegularFile == true ? $0 : nil } }
            .map { String($0.standardizedFileURL.path.dropFirst(out.standardizedFileURL.path.count + 1)) }
            .sorted()
        #endif
    }

    private var noOpener: Feedback.Opener { Feedback.Opener(openInChrome: { _ in }, reveal: { _ in }) }

    // MARK: - Email

    func testSubjectAndInfoNameTheApplication() {
        XCTAssertEqual(Feedback.address, "shmilovitz.feedback@gmail.com")
        XCTAssertEqual(Feedback.appName, "Inkpad++")  // the name the service's APPS list holds
        XCTAssertEqual(Feedback.subject(version: "1.1.9"), "Inkpad++ feedback (1.1.9, \(Feedback.platform))")
        let info = Feedback.info(version: "1.1.9", openTabs: 4, system: "Version 26.6", machine: "Test Mac")
        #if os(Linux)
        XCTAssertTrue(info.hasPrefix("Application: Inkpad++ 1.1.9 (Linux, GTK app)\nLinux Version 26.6 ("), info)
        #elseif os(iOS)
        XCTAssertTrue(info.hasPrefix("Application: Inkpad++ 1.1.9 (iOS, iPhone and iPad app)\niOS Version 26.6 ("), info)
        #else
        XCTAssertTrue(info.hasPrefix("Application: Inkpad++ 1.1.9 (macOS, Mac app)\nmacOS Version 26.6 ("), info)
        #endif
        XCTAssertTrue(info.hasSuffix("Open tabs: 4\nMachine: Test Mac"), info)
    }

    // MARK: - Machine and contact (#1)

    func testMachineLineIsOneShortLine() {
        let info = Feedback.info(version: "1", openTabs: 0, machine: "  Dana's\tMac\nmini  ")
        XCTAssertTrue(info.hasSuffix("\nMachine: Dana's Mac mini"), info)
        let long = Feedback.info(version: "1", openTabs: 0, machine: String(repeating: "m", count: 300))
        XCTAssertEqual(long.components(separatedBy: "\n").last, "Machine: " + String(repeating: "m", count: 100))
        XCTAssertFalse(Feedback.info(version: "1", openTabs: 0, machine: nil).contains("Machine"), "the log's startup line names no machine")
        XCTAssertFalse(Feedback.defaultMachine.isEmpty)
        XCTAssertTrue(Feedback.info(version: "1", openTabs: 0).contains("\nMachine: "), "the default names this machine")
    }

    func testOneLineAndRememberedContact() {
        XCTAssertEqual(Feedback.oneLine("  a\r\nb\u{0}c  "), "a b c", "CR LF is one character, so one space")
        XCTAssertEqual(Feedback.oneLine("a\n\tb"), "a  b")
        XCTAssertEqual(Feedback.oneLine(nil), "")
        XCTAssertEqual(Feedback.oneLine(String(repeating: "x", count: 150)).count, 100)
        XCTAssertEqual(Feedback.oneLine(String(repeating: "x", count: 99) + " y"), String(repeating: "x", count: 99), "trimmed after the cut")
        XCTAssertNil(Feedback.rememberedContact(" \n\t "))
        XCTAssertEqual(Feedback.rememberedContact("  dana@example.com\n"), "dana@example.com")
    }

    func testContactIsSavedAndAnEmptyFieldForgetsIt() throws {
        let suite = "app.inkpad.Inkpad.tests.feedback-\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        XCTAssertEqual(Feedback.savedContact(in: defaults), "")
        Feedback.saveContact("  Dana <dana@example.com> ", in: defaults)
        XCTAssertEqual(Feedback.savedContact(in: defaults), "Dana <dana@example.com>")
        Feedback.saveContact("   ", in: defaults)
        XCTAssertEqual(Feedback.savedContact(in: defaults), "")
        XCTAssertNil(defaults.object(forKey: Feedback.contactKey))
    }

    func testServiceRequestCarriesTheContactOnlyWhenTyped() throws {
        func fields(_ contact: String?) throws -> [String: String] {
            let data = FeedbackService.request(app: "Inkpad++", subject: "s", body: "b", zipName: "z.zip", zip: Data([1]), contact: contact)
            return try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: String])
        }
        XCTAssertNil(try fields(nil)["contact"])
        XCTAssertNil(try fields("  \n ")["contact"])
        XCTAssertEqual(try fields(" dana@example.com\n")["contact"], "dana@example.com")
        XCTAssertEqual(try fields(String(repeating: "c", count: 200))["contact"]?.count, 100)
    }

    /// MAC-116: "impact" goes only when an answer was chosen; a second click clears the choice.
    func testHowBadIsItIsSentOnlyWhenChosen() async throws {
        XCTAssertEqual(FeedbackImpact.allCases.map(\.rawValue), ["blocked", "annoying", "idea"])
        XCTAssertEqual(FeedbackImpact.allCases.map(\.title), ["Can't work", "Annoying", "Just an idea"])
        XCTAssertEqual(FeedbackImpact.choice(after: .annoying, current: nil), .annoying)
        XCTAssertNil(FeedbackImpact.choice(after: .annoying, current: .annoying))
        XCTAssertEqual(FeedbackImpact.choice(after: .idea, current: .blocked), .idea)
        func fields(_ impact: FeedbackImpact?) throws -> [String: String] {
            let data = FeedbackService.request(app: "Inkpad++", subject: "s", body: "b", zipName: "z.zip", zip: Data([1]), impact: impact)
            return try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: String])
        }
        XCTAssertNil(try fields(nil)["impact"])
        XCTAssertEqual(try fields(.blocked)["impact"], "blocked")
        XCTAssertEqual(try fields(.idea)["impact"], "idea")

        var posted: Data?
        _ = await Feedback.deliver(message: "Hi", includeLogs: false, screenshot: nil, version: "1.1.9", openTabs: 0,
                                   folder: dir.appendingPathComponent("impact"), logDirectory: dir, now: noon,
                                   opener: noOpener, upload: { posted = $0; return .sent }, impact: .annoying)
        let sent = try XCTUnwrap(JSONSerialization.jsonObject(with: XCTUnwrap(posted)) as? [String: String])
        XCTAssertEqual(sent["impact"], "annoying")
    }

    func testDeliverSendsTheContactAndMachineButGmailLeavesTheContactOut() async throws {
        var posted: Data?
        let sent = await Feedback.deliver(message: "Hi", includeLogs: false, screenshot: nil, version: "1.1.9", openTabs: 1,
                                          folder: dir.appendingPathComponent("fb"), logDirectory: dir, now: noon, opener: noOpener,
                                          upload: { posted = $0; return .sent }, contact: "dana@example.com", machine: "Studio")
        let request = try XCTUnwrap(JSONSerialization.jsonObject(with: XCTUnwrap(posted)) as? [String: String])
        XCTAssertEqual(request["contact"], "dana@example.com")
        XCTAssertTrue(request["body"]!.hasSuffix("Open tabs: 1\nMachine: Studio"))
        XCTAssertNotNil(sent.zip)

        var links: [URL] = []
        let opener = Feedback.Opener(openInChrome: { links.append($0) }, reveal: { _ in })
        _ = await Feedback.deliver(message: "Hi", includeLogs: false, screenshot: nil, version: "1.1.9", openTabs: 1,
                                   folder: dir.appendingPathComponent("fb2"), logDirectory: dir, now: noon, opener: opener,
                                   upload: nil, contact: "dana@example.com", machine: "Studio")
        let link = try XCTUnwrap(links.first).absoluteString
        XCTAssertFalse(link.contains("dana"), "the Gmail fallback leaves the contact out")
        XCTAssertTrue(link.contains("Machine%3A%20Studio"))
    }

    func testEmailTextAndGmailLinkMatchRDPilots() {
        XCTAssertEqual(Feedback.body(message: "  It broke  ", info: "i", zipName: "f.zip"), "It broke\n\nAttached: f.zip\n\n—\ni")
        let long = Feedback.body(message: String(repeating: "a", count: 3000), info: "i", zipName: "f.zip")
        XCTAssertTrue(long.contains(FeedbackText.bodyMore))
        XCTAssertLessThan(long.count, 1700)
        // The link RDPilot's C# and Swift tests expect for the same text.
        XCTAssertEqual(Feedback.gmailLink(to: "a@b.example", subject: "RDPilot feedback", body: "x & y\nz").absoluteString,
                       "https://mail.google.com/mail/?view=cm&fs=1&to=a%40b.example&su=RDPilot%20feedback&body=x%20%26%20y%0Az")
    }

    /// The naming rule (MAC-78): what the service gets never names the upstream editor.
    func testFeedbackTextNeverNamesTheUpstreamEditor() {
        let upstream = ["Notepad", "++"].joined()
        var texts = [FeedbackText.menu, FeedbackText.title, FeedbackText.intro, FeedbackText.hint, FeedbackText.includeLogs,
                     FeedbackText.includeScreenshot, FeedbackText.how(sendsDirectly: true), FeedbackText.how(sendsDirectly: false),
                     Feedback.subject(version: "1"), Feedback.info(version: "1", openTabs: 0)]
        texts.append(Feedback.body(message: "m", info: Feedback.info(version: "1", openTabs: 0), zipName: "z.zip"))
        for text in texts { XCTAssertFalse(text.localizedCaseInsensitiveContains(upstream), text) }
    }

    // MARK: - Zip

    func testZipHoldsMessageInfoNewestLogsAndScreenshot() throws {
        let logs = dir.appendingPathComponent("Logs")
        try FileManager.default.createDirectory(at: logs, withIntermediateDirectories: true)
        try writeLog(logs.appendingPathComponent("old.log"), bytes: 10, modified: noon.addingTimeInterval(-100))
        try writeLog(logs.appendingPathComponent("new.log"), bytes: 10, modified: noon)
        try Data("x".utf8).write(to: logs.appendingPathComponent("notes.txt"))
        let out = dir.appendingPathComponent("out")
        let zip = try Feedback.writeZip(folder: out, now: noon, message: "It broke", info: "Application: Inkpad++",
                                        logDirectory: logs, screenshot: Data([1, 2, 3]))
        XCTAssertTrue(zip.lastPathComponent.hasPrefix("Inkpad++-feedback-2026121"), zip.lastPathComponent)
        XCTAssertEqual(try entries(zip), ["info.txt", "logs/new.log", "logs/old.log", "message.txt", "screenshot.png"])

        let again = try Feedback.writeZip(folder: out, now: noon, message: "m", info: "i", logDirectory: nil, screenshot: nil)
        XCTAssertEqual(again.deletingPathExtension().lastPathComponent, zip.deletingPathExtension().lastPathComponent + "-2")
        XCTAssertEqual(try entries(again), ["info.txt", "message.txt"])
        let missing = try Feedback.writeZip(folder: out, now: noon, message: "m", info: "i",
                                            logDirectory: dir.appendingPathComponent("none"), screenshot: nil)
        XCTAssertEqual(try entries(missing), ["info.txt", "message.txt"])
    }

    func testZipTakesALogThatIsOpenForWriting() throws {
        let logs = dir.appendingPathComponent("Logs")
        let log = AppLog(directory: logs)
        log.write("first")
        let handle = try FileHandle(forWritingTo: log.file)
        defer { try? handle.close() }
        let zip = try Feedback.writeZip(folder: dir.appendingPathComponent("out"), now: noon, message: "m", info: "i",
                                        logDirectory: logs, screenshot: nil)
        XCTAssertEqual(try entries(zip), ["info.txt", "logs/inkpad-app.log", "message.txt"])
    }

    func testNewestLogsUpToTheLimit() throws {
        XCTAssertEqual(Feedback.maxLogBytes, 50 * 1024 * 1024)
        try writeLog(dir.appendingPathComponent("1.log"), bytes: 60, modified: noon.addingTimeInterval(-20))
        try writeLog(dir.appendingPathComponent("2.log"), bytes: 60, modified: noon.addingTimeInterval(-10))
        try writeLog(dir.appendingPathComponent("3.log"), bytes: 500, modified: noon)
        XCTAssertEqual(Feedback.newestLogs(in: dir, upTo: 100).map(\.lastPathComponent), ["3.log"])  // the newest always goes
        XCTAssertEqual(Feedback.newestLogs(in: dir, upTo: 600).map(\.lastPathComponent), ["3.log", "2.log"])
    }

    // MARK: - Sending

    func testSendsStraightToTheFeedbackService() async throws {
        var opened: [URL] = []
        let opener = Feedback.Opener(openInChrome: { opened.append($0) }, reveal: { opened.append($0) })
        let folder = dir.appendingPathComponent("fb")
        var posted: [Data] = []
        var packed: Data?, names: [String] = []
        let sent = await Feedback.deliver(message: "Hello", includeLogs: false, screenshot: Data([9]), version: "1.1.9",
                                          openTabs: 2, folder: folder, logDirectory: dir,
                                          now: noon, opener: opener, upload: { data in
                                              posted.append(data)
                                              if let zip = self.zips(in: folder).first {
                                                  packed = try? Data(contentsOf: zip)
                                                  names = (try? self.entries(zip)) ?? []
                                              }
                                              return .sent
                                          }, machine: "Desk")
        let zip = try XCTUnwrap(sent.zip)
        XCTAssertEqual(sent, Feedback.Outcome(zip: zip, message: FeedbackText.sentDirect, sentDirectly: true))
        XCTAssertEqual(opened, [])  // no browser, no Finder
        let request = try XCTUnwrap(JSONSerialization.jsonObject(with: XCTUnwrap(posted.first)) as? [String: String])
        XCTAssertEqual(Set(request.keys), ["key", "app", "subject", "body", "zipName", "zipBase64", "id"])  // id: MAC-117
        XCTAssertEqual(request["key"], "shmilovitz-feedback-v1")
        XCTAssertEqual(request["app"], "Inkpad++")
        XCTAssertEqual(request["subject"], "Inkpad++ feedback (1.1.9, \(Feedback.platform))")
        XCTAssertTrue(request["body"]!.hasPrefix("Hello\n\nAttached: \(zip.lastPathComponent)\n\n—\nApplication: Inkpad++ 1.1.9"))
        XCTAssertTrue(request["body"]!.hasSuffix("Open tabs: 2\nMachine: Desk"))
        XCTAssertEqual(request["zipName"], zip.lastPathComponent)
        XCTAssertEqual(Data(base64Encoded: request["zipBase64"]!), packed)
        XCTAssertEqual(names, ["info.txt", "message.txt", "screenshot.png"])
        XCTAssertEqual(zips(in: folder), [], "logs and screenshots don't stay behind once sent")
    }

    /// The feedback zips in a folder.
    private func zips(in folder: URL) -> [URL] {
        ((try? FileManager.default.contentsOfDirectory(atPath: folder.path)) ?? [])
            .filter { $0.hasSuffix(".zip") }.sorted().map { folder.appendingPathComponent($0) }
    }

    private func mode(_ url: URL) throws -> Int {
        try XCTUnwrap(FileManager.default.attributesOfItem(atPath: url.path)[.posixPermissions] as? NSNumber).intValue & 0o777
    }

    /// Regression: the folder kept the permissions it had when it was already there.
    func testTheZipsFolderIsPrivateEveryTime() throws {
        let folder = dir.appendingPathComponent("open")
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o755])
        try FileManager.default.setAttributes([.posixPermissions: 0o755], ofItemAtPath: folder.path)
        _ = try Feedback.writeZip(folder: folder, now: noon, message: "Hi", info: "i", logDirectory: nil, screenshot: nil)
        XCTAssertEqual(try mode(folder), 0o700)
    }

    /// Regression: zips were never deleted.
    func testOldZipsArePrunedButNothingElse() async throws {
        let folder = dir.appendingPathComponent("prune")
        let fm = FileManager.default
        try fm.createDirectory(at: folder, withIntermediateDirectories: true)
        func file(_ name: String, daysOld: Double) throws -> URL {
            let url = folder.appendingPathComponent(name)
            try Data([1]).write(to: url)
            try fm.setAttributes([.modificationDate: noon.addingTimeInterval(-daysOld * 24 * 3600)], ofItemAtPath: url.path)
            return url
        }
        let old = try file("Inkpad++-feedback-20261201-100000.zip", daysOld: 14.1)
        let recent = try file("Inkpad++-feedback-20261202-100000.zip", daysOld: 13.9)
        let other = try file("Holiday.zip", daysOld: 100)
        // One the user is sending by email stays, however old it is.
        let shown = try file("Inkpad++-feedback-20261130-100000.zip", daysOld: 15)
        Feedback.openEmail(Feedback.Outcome(kind: .refused, zip: shown, message: "", email: URL(string: "https://mail.example")), opener: noOpener)
        Feedback.pruneZips(in: folder, now: noon)
        XCTAssertFalse(fm.fileExists(atPath: old.path))
        for kept in [recent, other, shown] { XCTAssertTrue(fm.fileExists(atPath: kept.path), kept.lastPathComponent) }
        Feedback.pruneZips(in: dir.appendingPathComponent("missing"), now: noon)
    }

    func testOnlyItsOwnZipNamesCount() {
        XCTAssertTrue(Feedback.isZipName("Inkpad++-feedback-20261215-100000-2.zip"))
        for name in ["notes.zip", "Inkpad++-feedback-1.txt", "../Inkpad++-feedback-1.zip", "Inkpad++-feedback-/../../x.zip", ""] {
            XCTAssertFalse(Feedback.isZipName(name), name)
        }
    }

    /// MAC-117: when the service can't send, nothing opens by itself; "Send by Email Instead" opens
    /// Gmail and shows the zip. With no service configured, Gmail opens at once as before.
    func testEmailIsOfferedWhenTheServiceCantSend() async throws {
        var chrome: [URL] = []
        var revealed: [URL] = []
        let opener = Feedback.Opener(openInChrome: { chrome.append($0) }, reveal: { revealed.append($0) })
        let fallback = await Feedback.deliver(message: "Hi", includeLogs: false, screenshot: nil, version: "1.1.9",
                                              openTabs: 0, folder: dir.appendingPathComponent("fb"), logDirectory: dir,
                                              now: noon, opener: opener, upload: { _ in .later(offline: true) })
        let zip = try XCTUnwrap(fallback.zip)
        XCTAssertFalse(fallback.sentDirectly)
        XCTAssertEqual(fallback.kind, .notKept, "no outbox given")
        XCTAssertEqual(fallback.message, FeedbackText.notKept(full: false))
        XCTAssertTrue(fallback.offersEmail)
        XCTAssertEqual(chrome, [], "no browser opens by itself")
        Feedback.openEmail(fallback, opener: opener)
        XCTAssertEqual(revealed, [zip])
        let link = try XCTUnwrap(chrome.first).absoluteString
        XCTAssertTrue(link.hasPrefix("https://mail.google.com/mail/?view=cm&fs=1&to=shmilovitz.feedback%40gmail.com&su=Inkpad%2B%2B%20feedback%20%281.1.9%2C%20\(Feedback.platform)%29"), link)
        XCTAssertTrue(link.removingPercentEncoding!.contains("Hi"))

        // No service configured: straight to Gmail.
        let none = await Feedback.deliver(message: "Hi", includeLogs: false, screenshot: nil, version: "1.1.9",
                                          openTabs: 0, folder: dir.appendingPathComponent("fb2"), logDirectory: dir,
                                          now: noon, opener: opener, upload: nil)
        XCTAssertFalse(none.sentDirectly)
        XCTAssertEqual(none.kind, .emailed)
        XCTAssertFalse(none.offersEmail)
        XCTAssertEqual(none.message, FeedbackText.sentByEmail(try XCTUnwrap(none.zip).lastPathComponent))
        XCTAssertEqual(chrome.count, 2)
        XCTAssertEqual(revealed.count, 2)

        // A final refusal: the reason shows, email is offered, nothing is kept.
        let outbox = FeedbackOutbox(folder: dir.appendingPathComponent("outbox"))
        let refused = await Feedback.deliver(message: "Hi", includeLogs: false, screenshot: nil, version: "1.1.9",
                                             openTabs: 0, folder: dir.appendingPathComponent("fb3"), logDirectory: dir,
                                             now: noon, opener: opener, upload: { _ in .refused("unknown app") }, outbox: outbox)
        XCTAssertEqual(refused.kind, .refused)
        XCTAssertEqual(refused.message, FeedbackText.refused("unknown app"))
        XCTAssertTrue(refused.offersEmail)
        XCTAssertEqual(outbox.items(), [])
        XCTAssertEqual(chrome.count, 2)
    }

    func testAZipThatCantBeWrittenOpensNothing() async throws {
        var opened = 0
        let opener = Feedback.Opener(openInChrome: { _ in opened += 1 }, reveal: { _ in opened += 1 })
        let blocked = dir.appendingPathComponent("blocked")
        try Data().write(to: blocked)  // a file where the folder should be
        let failed = await Feedback.deliver(message: "x", includeLogs: false, screenshot: nil, version: "1.1.9", openTabs: 0,
                                            folder: blocked, logDirectory: dir, opener: opener,
                                            upload: { _ in XCTFail("nothing to upload"); return .sent })
        XCTAssertNil(failed.zip)
        XCTAssertFalse(failed.sentDirectly)
        XCTAssertTrue(failed.message.hasPrefix("Feedback could not be prepared ("), failed.message)
        XCTAssertEqual(opened, 0)
    }

    /// MAC-115: the service takes zips up to 12 MB; a bigger report is never uploaded or kept and
    /// offers email instead.
    func testAZipTooBigForTheServiceOffersEmail() async throws {
        XCTAssertEqual(FeedbackService.maxZipBytes, 12 * 1024 * 1024)
        var chrome = 0
        var uploads = 0
        let opener = Feedback.Opener(openInChrome: { _ in chrome += 1 }, reveal: { _ in })
        let big = await Feedback.deliver(message: "Hi", includeLogs: false, screenshot: nil, version: "1.1.9",
                                         openTabs: 0, folder: dir.appendingPathComponent("big"), logDirectory: dir,
                                         now: noon, opener: opener, upload: { _ in uploads += 1; return .sent },
                                         maxZipBytes: 10)
        XCTAssertFalse(big.sentDirectly)
        XCTAssertEqual(big.kind, .refused)
        XCTAssertEqual(big.message, FeedbackText.refused(FeedbackText.tooBigForService))
        XCTAssertTrue(big.offersEmail)
        XCTAssertNotNil(big.zip)
        XCTAssertEqual(uploads, 0)
        XCTAssertEqual(chrome, 0)
        Feedback.openEmail(big, opener: opener)
        XCTAssertEqual(chrome, 1)
        let small = await Feedback.deliver(message: "Hi", includeLogs: false, screenshot: nil, version: "1.1.9",
                                           openTabs: 0, folder: dir.appendingPathComponent("small"), logDirectory: dir,
                                           now: noon, opener: opener, upload: { _ in uploads += 1; return .sent })
        XCTAssertTrue(small.sentDirectly)
        XCTAssertEqual(uploads, 1)
        XCTAssertEqual(chrome, 1)
    }

    func testTheNoteSaysWhetherTheUserHasAnythingToDo() {
        XCTAssertTrue(FeedbackText.how(sendsDirectly: true).contains("deleted after 12 months"))
        XCTAssertFalse(FeedbackText.how(sendsDirectly: true).lowercased().contains("email"))
        XCTAssertFalse(FeedbackText.how(sendsDirectly: true).contains("@"))
        XCTAssertTrue(FeedbackText.how(sendsDirectly: false).contains(Feedback.address))
        XCTAssertEqual(FeedbackService.url,
                       "https://app-feedback.yuval-portfolio.workers.dev/feedback")
        XCTAssertEqual(FeedbackService.timeout, 60)
        XCTAssertNotNil(FeedbackService.uploader())  // deployed: Send goes straight to the service
        XCTAssertNil(FeedbackService.uploader(url: ""))
        XCTAssertNotNil(FeedbackService.uploader(url: "https://script.example/exec"))
    }

    func testTheServiceSaysWhetherItSent() {
        XCTAssertTrue(FeedbackService.isSent(Data(#"{"ok":true,"message":"sent"}"#.utf8)))
        XCTAssertFalse(FeedbackService.isSent(Data(#"{"ok":false,"message":"unknown app"}"#.utf8)))
        XCTAssertFalse(FeedbackService.isSent(Data(#"{"ok":1}"#.utf8)))
        XCTAssertFalse(FeedbackService.isSent(Data(#"{"ok":"true"}"#.utf8)))
        XCTAssertFalse(FeedbackService.isSent(Data("<html>Sign in</html>".utf8)))
        XCTAssertFalse(FeedbackService.isSent(Data()))
    }

    /// MAC-117: sent only for "ok": true; final only for "ok": false without "retry"; everything
    /// else is tried again, and "offline" only when no server was reached.
    func testTheServiceAnswerIsSentFinalOrLater() async throws {
        XCTAssertEqual(FeedbackService.answer(to: Data(#"{"ok":true,"message":"sent"}"#.utf8)), .sent)
        XCTAssertEqual(FeedbackService.answer(to: Data(#"{"ok":false,"message":"unknown app"}"#.utf8)), .refused("unknown app"))
        XCTAssertEqual(FeedbackService.answer(to: Data(#"{"ok":false}"#.utf8)), .refused("refused"))
        XCTAssertEqual(FeedbackService.answer(to: Data(#"{"ok":false,"message":"busy","retry":true}"#.utf8)), .later(offline: false))
        XCTAssertEqual(FeedbackService.answer(to: Data(#"{"ok":1}"#.utf8)), .later(offline: false))
        XCTAssertEqual(FeedbackService.answer(to: Data("<html>Hotel Wi-Fi sign-in</html>".utf8)), .later(offline: false))

        let config = URLSessionConfiguration.ephemeral
        config.protocolClasses = [FeedbackServiceStub.self]
        let url = URL(string: "https://feedback.example/feedback")!
        FeedbackServiceStub.answer = (200, #"{"ok":false,"message":"too large"}"#)
        let refused = await FeedbackService.send(Data(), to: url, configuration: config)
        XCTAssertEqual(refused, .refused("too large"))
        FeedbackServiceStub.answer = (503, "Service Unavailable")
        let busy = await FeedbackService.send(Data(), to: url, configuration: config)
        XCTAssertEqual(busy, .later(offline: false))
        FeedbackServiceStub.answer = nil  // no connection
        let offline = await FeedbackService.send(Data(), to: url, configuration: config)
        XCTAssertEqual(offline, .later(offline: true))
        FeedbackServiceStub.redirectTo = URL(string: "https://elsewhere.example/catch")!
        defer { FeedbackServiceStub.redirectTo = nil }
        let redirected = await FeedbackService.send(Data(), to: url, configuration: config)
        XCTAssertEqual(redirected, .later(offline: false))
    }

    /// MAC-117: each report gets 32 random lowercase hex characters, sent as "id".
    func testEachReportHasItsOwnId() async throws {
        let a = FeedbackService.newID(), b = FeedbackService.newID()
        XCTAssertNotEqual(a, b)
        for id in [a, b] {
            XCTAssertEqual(id.count, 32)
            XCTAssertTrue(id.allSatisfy { "0123456789abcdef".contains($0) }, id)
        }
        let data = FeedbackService.request(app: "Inkpad++", subject: "s", body: "b", zipName: "z.zip", zip: Data([1]), id: a)
        let fields = try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: String])
        XCTAssertEqual(fields["id"], a)
        let none = FeedbackService.request(app: "Inkpad++", subject: "s", body: "b", zipName: "z.zip", zip: Data([1]))
        XCTAssertNil(try XCTUnwrap(JSONSerialization.jsonObject(with: none) as? [String: String])["id"])

        var posted: Data?
        _ = await Feedback.deliver(message: "Hi", includeLogs: false, screenshot: nil, version: "1.1.9", openTabs: 0,
                                   folder: dir.appendingPathComponent("id"), logDirectory: dir, now: noon, opener: noOpener,
                                   upload: { posted = $0; return .sent }, id: a)
        let sent = try XCTUnwrap(JSONSerialization.jsonObject(with: XCTUnwrap(posted)) as? [String: String])
        XCTAssertEqual(sent["id"], a)
    }

    func testPostsTheRequestOverHttp() async throws {
        let config = URLSessionConfiguration.ephemeral
        config.protocolClasses = [FeedbackServiceStub.self]
        let url = URL(string: "https://script.example/exec")!
        FeedbackServiceStub.answer = (200, #"{"ok":true}"#)
        let r1 = await FeedbackService.post(Data(#"{"a":1}"#.utf8), to: url, configuration: config)
        XCTAssertTrue(r1)
        XCTAssertEqual(FeedbackServiceStub.last?.httpMethod, "POST")
        XCTAssertEqual(FeedbackServiceStub.last?.value(forHTTPHeaderField: "Content-Type"), "application/json")
        XCTAssertEqual(FeedbackServiceStub.last?.timeoutInterval, 60)
        XCTAssertEqual(FeedbackServiceStub.lastBody, Data(#"{"a":1}"#.utf8))
        FeedbackServiceStub.answer = (200, #"{"ok":false,"message":"unknown app"}"#)
        let r2 = await FeedbackService.post(Data(), to: url, configuration: config)
        XCTAssertFalse(r2)
        FeedbackServiceStub.answer = (500, #"{"ok":true}"#)
        let r3 = await FeedbackService.post(Data(), to: url, configuration: config)
        XCTAssertFalse(r3)
        FeedbackServiceStub.answer = nil  // offline
        let r4 = await FeedbackService.post(Data(), to: url, configuration: config)
        XCTAssertFalse(r4)
        let upload = try XCTUnwrap(FeedbackService.uploader(url: url.absoluteString, configuration: config))
        FeedbackServiceStub.answer = (200, #"{"ok":true}"#)
        let r5 = await upload(Data())
        XCTAssertEqual(r5, .sent)
    }

    /// MAC-115: the service answers directly; a redirect is a failure and is not followed, and no
    /// Origin header goes out (the service refuses web pages).
    func testARedirectIsNotFollowedAndNoOriginIsSent() async throws {
        let config = URLSessionConfiguration.ephemeral
        config.protocolClasses = [FeedbackServiceStub.self]
        let url = URL(string: "https://feedback.example/feedback")!
        FeedbackServiceStub.requested = []
        FeedbackServiceStub.answer = (200, #"{"ok":true}"#)
        let sent = await FeedbackService.post(Data("{}".utf8), to: url, configuration: config)
        XCTAssertTrue(sent)
        XCTAssertNil(FeedbackServiceStub.last?.value(forHTTPHeaderField: "Origin"))
        FeedbackServiceStub.redirectTo = URL(string: "https://elsewhere.example/catch")!
        defer { FeedbackServiceStub.redirectTo = nil }
        FeedbackServiceStub.requested = []
        let redirected = await FeedbackService.post(Data("{}".utf8), to: url, configuration: config)
        XCTAssertFalse(redirected)
        XCTAssertEqual(FeedbackServiceStub.requested, [url])
    }

    /// Regression: the answer was read whole, whatever its size.
    func testAnAnswerIsReadUpToALimit() async throws {
        let config = URLSessionConfiguration.ephemeral
        config.protocolClasses = [FeedbackServiceStub.self]
        let url = URL(string: "https://feedback.example/feedback")!
        let ok = #"{"ok":true}"#
        FeedbackServiceStub.answer = (200, ok + String(repeating: " ", count: FeedbackService.maxAnswerBytes - ok.utf8.count))
        let largest = await FeedbackService.send(Data(), to: url, configuration: config)
        XCTAssertEqual(largest, .sent)
        FeedbackServiceStub.answer = (200, ok + String(repeating: " ", count: FeedbackService.maxAnswerBytes))
        let tooLarge = await FeedbackService.send(Data(), to: url, configuration: config)
        XCTAssertEqual(tooLarge, .later(offline: false))
    }

    #if canImport(Darwin)
    /// Reading stops at the limit: an answer that never ends doesn't fill the memory.
    func testAnEndlessAnswerIsCutOff() async throws {
        let config = URLSessionConfiguration.ephemeral
        config.protocolClasses = [EndlessAnswerStub.self]
        let start = Date()
        let answer = await FeedbackService.send(Data(), to: URL(string: "https://feedback.example/feedback")!, configuration: config)
        XCTAssertEqual(answer, .later(offline: false))
        XCTAssertLessThan(Date().timeIntervalSince(start), 5)
    }
    #endif

    /// Regression: feedback went through the shared session, with the app's cookies and cache.
    func testRequestsKeepNothing() {
        let config = FeedbackService.privateConfiguration
        XCTAssertNil(config.httpCookieStorage)
        XCTAssertFalse(config.httpShouldSetCookies)
        XCTAssertEqual(config.httpCookieAcceptPolicy, .never)
        XCTAssertNil(config.urlCache)
    }

    /// Sends one real report through the deployed service. Opt-in only, since it lands in the
    /// developer's store and counts against the hourly limit: `TEST_RUNNER_INKPAD_FEEDBACK_REAL_SEND=1 xcodebuild test … -only-testing:Inkpad++Tests/FeedbackTests/testRealSend`.
    func testRealSend() async throws {
        try XCTSkipUnless(ProcessInfo.processInfo.environment["INKPAD_FEEDBACK_REAL_SEND"] == "1",
                          "set TEST_RUNNER_INKPAD_FEEDBACK_REAL_SEND=1 to send a real feedback email")
        let outcome = await Feedback.deliver(message: "Test feedback from Inkpad++'s opt-in test (please ignore).",
                                             includeLogs: false, screenshot: nil, version: UpdateController.currentVersion,
                                             openTabs: 0, folder: dir.appendingPathComponent("real"), logDirectory: dir,
                                             opener: Feedback.Opener(openInChrome: { _ in XCTFail("fell back to Gmail") },
                                                                     reveal: { _ in }),
                                             upload: FeedbackService.uploader())
        XCTAssertTrue(outcome.sentDirectly, outcome.message)
    }

    // MARK: - Attachments

    func testAttachmentsAreImagesAndTextWithinTheLimit() {
        var a = FeedbackAttachments()
        XCTAssertTrue(a.addPastedImage(Data([1, 2])))
        XCTAssertTrue(a.addPastedImage(Data([3])))
        XCTAssertTrue(a.add(name: "/Users/me/session.LOG", data: Data([4])))
        XCTAssertTrue(a.add(name: "session.log", data: Data([5])))  // same name: made unique
        XCTAssertTrue(a.add(name: "C:\\Users\\me\\notes.TXT", data: Data([6])))
        XCTAssertEqual(a.items.map(\.name), ["pasted-1.png", "pasted-2.png", "session.LOG", "session-2.log", "notes.TXT"])
        XCTAssertTrue(a.items[0].isImage)
        XCTAssertFalse(a.items[2].isImage)
        XCTAssertNil(a.note)
        for bad in ["setup.exe", "logs.zip", "script.sh", "noextension", "app.pkg", "..", "/"] {
            XCTAssertFalse(a.add(name: bad, data: Data([1])), bad)
            XCTAssertEqual(a.note, FeedbackText.notAllowed(FeedbackAttachments.fileName(bad)))
        }
        XCTAssertEqual(FeedbackAttachments.maxBytes, 12 * 1024 * 1024)
        XCTAssertFalse(a.add(name: "huge.png", data: Data(count: FeedbackAttachments.maxBytes)))
        XCTAssertEqual(a.note, "huge.png isn't attached: attachments are limited to 12 MB in all.")
        XCTAssertTrue(a.add(name: "ok.txt", data: Data([1])))
        XCTAssertNil(a.note)
        a.remove(a.items[0].id)
        XCTAssertEqual(a.items.count, 5)
    }

    /// A file name may have 255 bytes at most, also when a number is added to make it unique (#17).
    func testLongNamesStayWithinTheFileSystemsLimit() {
        var a = FeedbackAttachments()
        for stem in [String(repeating: "x", count: 251), String(repeating: "\u{5D0}", count: 125)] {
            XCTAssertTrue(a.add(name: stem + ".txt", data: Data([1])))
            XCTAssertTrue(a.add(name: stem + ".txt", data: Data([2])))
        }
        XCTAssertEqual(Set(a.items.map(\.name)).count, 4)
        for item in a.items {
            XCTAssertLessThan(item.name.utf8.count, 255)
            XCTAssertTrue(item.name.hasSuffix(".txt"))
        }
    }

    func testNamesKeepNoFolder() {
        XCTAssertEqual(FeedbackAttachments.fileName("/a/b/c.png"), "c.png")
        XCTAssertEqual(FeedbackAttachments.fileName("..\\..\\evil.txt"), "evil.txt")
        XCTAssertEqual(FeedbackAttachments.fileName("../../evil.txt"), "evil.txt")
        XCTAssertEqual(FeedbackAttachments.fileName(".."), "")
        XCTAssertEqual(FeedbackAttachments.fileName(""), "")
    }

    func testDroppedFilesAreCheckedBeforeTheyAreRead() throws {
        var a = FeedbackAttachments()
        let text = dir.appendingPathComponent("crash.log")
        try Data("trace".utf8).write(to: text)
        XCTAssertTrue(a.add(fileAt: text))
        XCTAssertEqual(a.items.last?.data, Data("trace".utf8))

        // A sparse file over the limit: refused by its size, never loaded.
        let big = dir.appendingPathComponent("big.txt")
        FileManager.default.createFile(atPath: big.path, contents: nil)
        let handle = try FileHandle(forWritingTo: big)
        try handle.truncate(atOffset: UInt64(FeedbackAttachments.maxBytes) + 1)
        try handle.close()
        XCTAssertFalse(a.add(fileAt: big))
        XCTAssertEqual(a.note, FeedbackText.tooBig("big.txt"))

        let folder = dir.appendingPathComponent("folder.txt")
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        XCTAssertFalse(a.add(fileAt: folder))
        XCTAssertFalse(a.add(fileAt: dir.appendingPathComponent("missing.txt")))
        XCTAssertEqual(a.items.count, 1)
    }

    func testAttachmentsGoInTheZip() async throws {
        var a = FeedbackAttachments()
        a.addPastedImage(Data([1, 2, 3]))
        a.add(name: "settings.xml", data: Data("<x/>".utf8))
        var names: [String] = []
        let folder = dir.appendingPathComponent("fb")
        _ = await Feedback.deliver(message: "See the screenshot", includeLogs: false, screenshot: nil,
                                             attachments: a.items, version: "1.1.9", openTabs: 0,
                                             folder: folder, logDirectory: dir, now: noon, opener: noOpener,
                                             upload: { _ in
                                                 names = self.zips(in: folder).first.flatMap { try? self.entries($0) } ?? []
                                                 return .sent
                                             })
        XCTAssertEqual(names,
                       ["attachments/pasted-1.png", "attachments/settings.xml", "info.txt", "message.txt"])
    }

#if canImport(AppKit)  // AppKit only; the Linux tests run the rest (MAC-90)
    func testPastedImagesButNotPastedText() throws {
        let board = NSPasteboard(name: NSPasteboard.Name("app.inkpad.Inkpad.tests.feedback-\(UUID().uuidString)"))
        defer { board.releaseGlobally() }
        board.clearContents()
        board.writeObjects([Self.redImage()])
        let png = try XCTUnwrap(FeedbackWindowController.pastedImage(board))
        XCTAssertEqual(Array(png.prefix(4)), [0x89, 0x50, 0x4E, 0x47])  // a PNG
        board.clearContents()
        board.setString("some text", forType: .string)
        XCTAssertNil(FeedbackWindowController.pastedImage(board))
    }
#endif

    // MARK: - The sheet

#if canImport(AppKit)  // AppKit only; the Linux tests run the rest (MAC-90)
    /// A sender that records what it was given and answers `result`.
    private final class FakeSender {
        var requests: [FeedbackRequest] = []
        var result: Feedback.Outcome
        init(_ result: Feedback.Outcome) { self.result = result }
        var send: FeedbackWindowController.Sender {
            { request, _ in
                self.requests.append(request)
                return self.result
            }
        }
    }

    /// Lets a test hold a send at a step and look at the sheet.
    private final class Gate {
        private var continuation: CheckedContinuation<Void, Never>?
        private var isOpen = false
        func wait() async {
            if isOpen { return }
            await withCheckedContinuation { continuation = $0 }
        }
        func open() {
            isOpen = true
            continuation?.resume()
            continuation = nil
        }
    }
#endif

    private var sentOutcome: Feedback.Outcome { Feedback.Outcome(zip: URL(fileURLWithPath: "/tmp/f.zip"), message: FeedbackText.sentDirect, sentDirectly: true) }

    private func spin(until done: () -> Bool, timeout: TimeInterval = 5) {
        let end = Date().addingTimeInterval(timeout)
        while !done() && Date() < end { RunLoop.main.run(until: Date().addingTimeInterval(0.02)) }
    }

#if canImport(AppKit)  // AppKit only; the Linux tests run the rest (MAC-90)
    private func sendAndWait(_ sheet: FeedbackWindowController) {
        var finished = false
        sheet.onFinish = { _ in finished = true }
        sheet.send(nil)
        spin(until: { finished })
        XCTAssertTrue(finished, "the send ended")
    }
#endif

#if canImport(AppKit)  // AppKit only; the Linux tests run the rest (MAC-90)
    func testSendWaitsForAMessageAndHandsOverWhatWasChosen() throws {
        let fake = FakeSender(sentOutcome)
        let sheet = FeedbackWindowController(screenshot: Data([7]), sendsDirectly: true, sender: fake.send)
        XCTAssertFalse(sheet.sendButton.isEnabled)
        XCTAssertFalse(sheet.placeholder.isHidden)
        XCTAssertTrue(sheet.statusArea.isHidden)  // no status until Send
        XCTAssertEqual(sheet.includeLogsBox.state, .on)
        XCTAssertEqual(sheet.includeScreenshotBox.state, .on)
        sheet.messageView.string = "   \n"
        sheet.update()
        XCTAssertFalse(sheet.sendButton.isEnabled)
        sheet.messageView.string = "Search is slow"
        sheet.update()
        XCTAssertTrue(sheet.sendButton.isEnabled)
        XCTAssertTrue(sheet.placeholder.isHidden)
        sheet.includeLogsBox.state = .off
        sendAndWait(sheet)
        let request = try XCTUnwrap(fake.requests.first)
        XCTAssertEqual(request.message, "Search is slow")
        XCTAssertFalse(request.includeLogs)
        XCTAssertEqual(request.screenshot, Data([7]))

        let unticked = FeedbackWindowController(screenshot: Data([7]), sendsDirectly: true, sender: fake.send)
        unticked.messageView.string = "x"
        unticked.update()
        unticked.includeScreenshotBox.state = .off
        sendAndWait(unticked)
        XCTAssertNil(fake.requests.last?.screenshot)
    }
#endif

#if canImport(AppKit)  // AppKit only; the Linux tests run the rest (MAC-90)
    func testCancelSendsNothing() {
        let fake = FakeSender(sentOutcome)
        let sheet = FeedbackWindowController(screenshot: nil, sendsDirectly: false, sender: fake.send)
        XCTAssertFalse(sheet.includeScreenshotBox.isEnabled)  // no screenshot could be taken
        XCTAssertEqual(sheet.includeScreenshotBox.state, .off)
        sheet.messageView.string = "x"
        sheet.update()
        sheet.cancel(nil)
        RunLoop.main.run(until: Date().addingTimeInterval(0.1))
        XCTAssertTrue(fake.requests.isEmpty)
    }
#endif

    /// MAC-88: the size in the upload line.
    func testSizeText() {
        XCTAssertEqual(Feedback.sizeText(bytes: 0), "1 KB")
        XCTAssertEqual(Feedback.sizeText(bytes: 500), "1 KB")
        XCTAssertEqual(Feedback.sizeText(bytes: 340 * 1024), "340 KB")
        XCTAssertEqual(Feedback.sizeText(bytes: 1024 * 1024 - 1), "1024 KB")
        XCTAssertEqual(Feedback.sizeText(bytes: 1024 * 1024), "1.0 MB")
        XCTAssertEqual(Feedback.sizeText(bytes: 1_258_291), "1.2 MB")
        XCTAssertEqual(Feedback.sizeText(bytes: 20 * 1024 * 1024 + 512 * 1024), "20.5 MB")
    }

#if canImport(AppKit)  // AppKit only; the Linux tests run the rest (MAC-90)
    /// MAC-88: steps, seconds, the locked form, then a green "Sent" and the sheet closes by itself.
    func testSendingShowsItsStepsAndClosesWhenSent() throws {
        let parent = NSWindow(contentRect: NSRect(x: 0, y: 0, width: 400, height: 300), styleMask: [.titled],
                              backing: .buffered, defer: false)
        parent.isReleasedWhenClosed = false
        let packed = Gate(), uploaded = Gate()
        let outcome = sentOutcome
        let sheet = FeedbackWindowController(screenshot: Data([7]), sendsDirectly: true) { _, progress in
            progress(.packing)
            await packed.wait()
            progress(.uploading(bytes: 1_258_291))
            await uploaded.wait()
            return outcome
        }
        var clock = Date(timeIntervalSince1970: 1000)
        sheet.now = { clock }
        sheet.closeDelay = 0.2
        var finished = false
        sheet.onFinish = { _ in finished = true }
        sheet.present(on: parent)
        sheet.messageView.string = "It hangs"
        sheet.update()
        sheet.send(nil)

        // Step 1: packing.
        XCTAssertFalse(sheet.statusArea.isHidden)
        XCTAssertEqual(sheet.statusTitle.stringValue, "Step 1 of 2: Packing your report…")
        XCTAssertFalse(sheet.statusBar.isIndeterminate)
        XCTAssertEqual(sheet.statusBar.doubleValue, 1)
        XCTAssertEqual(sheet.statusBar.maxValue, 2)
        XCTAssertEqual(sheet.statusDetail.stringValue, "0 s")
        XCTAssertTrue(sheet.isTimerRunning)
        XCTAssertFalse(sheet.messageView.isEditable)
        XCTAssertFalse(sheet.includeLogsBox.isEnabled)
        XCTAssertFalse(sheet.includeScreenshotBox.isEnabled)
        XCTAssertFalse(sheet.cancelButton.isEnabled)
        XCTAssertFalse(sheet.sendButton.isEnabled)
        XCTAssertEqual(sheet.sendButton.title, "Sending…")
        clock += 3
        sheet.refreshElapsed()
        XCTAssertEqual(sheet.statusDetail.stringValue, "3 s")
        sheet.cancel(nil)  // locked: nothing happens
        XCTAssertTrue(parent.attachedSheet === sheet.window)

        // Step 2: uploading, with the real size and the slow-connection note.
        packed.open()
        spin(until: { sheet.phase != .packing })
        XCTAssertEqual(sheet.phase, .uploading(bytes: 1_258_291))
        XCTAssertEqual(sheet.statusTitle.stringValue, "Step 2 of 2: Uploading 1.2 MB to the feedback service…")
        XCTAssertTrue(sheet.statusBar.isIndeterminate)
        clock += 9
        sheet.refreshElapsed()
        XCTAssertEqual(sheet.statusDetail.stringValue, "12 s so far. On a slow connection this can take up to a minute.")

        // Sent: green, full bar, then it closes by itself.
        uploaded.open()
        spin(until: { finished })
        XCTAssertEqual(sheet.statusTitle.stringValue, "✓ Sent. Thank you.")
        XCTAssertEqual(sheet.statusTitle.textColor, .systemGreen)
        XCTAssertFalse(sheet.statusBar.isIndeterminate)
        XCTAssertEqual(sheet.statusBar.doubleValue, 2)
        XCTAssertEqual(sheet.statusDetail.stringValue, "The developer has it now. This closes by itself.")
        XCTAssertFalse(sheet.isTimerRunning)
        spin(until: { parent.attachedSheet == nil })
        XCTAssertNil(parent.attachedSheet)
    }
#endif

#if canImport(AppKit)  // AppKit only; the Linux tests run the rest (MAC-90)
    /// MAC-88: a send that falls back to Gmail (amber) or fails (red) unlocks the form with the text kept.
    func testAFailedSendShowsWhyAndUnlocksTheForm() {
        for (zip, colour) in [(URL(fileURLWithPath: "/tmp/f.zip") as URL?, NSColor.systemOrange), (nil, .systemRed)] {
            let message = zip == nil ? FeedbackText.failed("disk full") : FeedbackText.sentByEmail("f.zip")
            let fake = FakeSender(Feedback.Outcome(zip: zip, message: message, sentDirectly: false))
            let sheet = FeedbackWindowController(screenshot: Data([7]), sendsDirectly: true, sender: fake.send)
            sheet.messageView.string = "Keep this text"
            sheet.update()
            sendAndWait(sheet)
            XCTAssertEqual(sheet.statusTitle.stringValue, message)
            XCTAssertEqual(sheet.statusTitle.textColor, colour)
            XCTAssertTrue(sheet.statusBar.isHidden)
            XCTAssertTrue(sheet.statusDetail.isHidden)
            XCTAssertFalse(sheet.isTimerRunning)
            XCTAssertEqual(sheet.messageView.string, "Keep this text")
            XCTAssertTrue(sheet.messageView.isEditable)
            XCTAssertTrue(sheet.includeLogsBox.isEnabled)
            XCTAssertTrue(sheet.includeScreenshotBox.isEnabled)
            XCTAssertTrue(sheet.cancelButton.isEnabled)
            XCTAssertTrue(sheet.sendButton.isEnabled)
            XCTAssertEqual(sheet.sendButton.title, "Send")
        }
    }
#endif

    /// MAC-88: deliver reports both steps, with the real request size, and packs off the main thread.
    @MainActor func testDeliverReportsItsStepsAndPacksOffTheMainThread() async throws {
        final class Record { var steps: [Feedback.Progress] = []; var packedOnMain: Bool?; var posted: Data? }
        let record = Record()
        let outcome = await Feedback.deliver(message: "Hi", includeLogs: false, screenshot: Data([1]), version: "1.1.9",
                                             openTabs: 0, folder: dir.appendingPathComponent("fb"), logDirectory: dir,
                                             now: noon, opener: noOpener, upload: { record.posted = $0; return .sent },
                                             progress: { step in
                                                 if step == .packing { record.packedOnMain = Thread.isMainThread }
                                                 record.steps.append(step)
                                             })
        XCTAssertTrue(outcome.sentDirectly)
        XCTAssertEqual(record.steps, [.packing, .uploading(bytes: try XCTUnwrap(record.posted).count)])
        XCTAssertEqual(record.packedOnMain, false)

        // No service: only the packing step.
        record.steps = []
        _ = await Feedback.deliver(message: "Hi", includeLogs: false, screenshot: nil, version: "1.1.9", openTabs: 0,
                                   folder: dir.appendingPathComponent("fb2"), logDirectory: dir, now: noon,
                                   opener: noOpener, upload: nil, progress: { record.steps.append($0) })
        XCTAssertEqual(record.steps, [.packing])
    }

#if canImport(AppKit)  // AppKit only; the Linux tests run the rest (MAC-90)
    func testTheSheetOpensOnAWindowAndCloses() {
        let parent = NSWindow(contentRect: NSRect(x: 0, y: 0, width: 400, height: 300), styleMask: [.titled],
                              backing: .buffered, defer: false)
        parent.isReleasedWhenClosed = false
        let shot = FeedbackWindowController.screenshot(of: parent)
        XCTAssertEqual(shot.map { Array($0.prefix(4)) }, [0x89, 0x50, 0x4E, 0x47])
        let sheet = FeedbackWindowController(screenshot: shot, sendsDirectly: true, sender: FakeSender(sentOutcome).send)
        sheet.present(on: parent)
        RunLoop.main.run(until: Date().addingTimeInterval(0.3))
        XCTAssertTrue(parent.attachedSheet === sheet.window)
        sheet.close()
        RunLoop.main.run(until: Date().addingTimeInterval(0.3))
        XCTAssertNil(parent.attachedSheet)
    }
#endif

#if canImport(AppKit)  // AppKit only; the Linux tests run the rest (MAC-90)
    func testHelpMenuHasSendFeedback() throws {
        let help = try XCTUnwrap(MainMenu.build().items.last?.submenu)
        XCTAssertEqual(help.title, "Help")
        let item = try XCTUnwrap(help.items.first { $0.title == "Send Feedback…" })
        XCTAssertEqual(item.action, #selector(AppDelegate.sendFeedback(_:)))
    }
#endif

#if canImport(AppKit)  // AppKit only; the Linux tests run the rest (MAC-90)
    @MainActor func testDeliveringFromTheAppReportsTheOutcome() async throws {
        final class Record { var posted: Data?; var steps: [Feedback.Progress] = [] }
        let record = Record()
        let request = FeedbackRequest(message: "From the app", includeLogs: true, screenshot: nil, attachments: [])
        let outcome = await AppDelegate.shared.deliverFeedback(request, upload: { record.posted = $0; return .sent },
                                                               opener: noOpener, progress: { record.steps.append($0) })
        XCTAssertTrue(outcome.sentDirectly)
        XCTAssertEqual(record.steps.first, .packing)
        XCTAssertEqual(record.steps.count, 2)
        XCTAssertFalse(FileManager.default.fileExists(atPath: try XCTUnwrap(outcome.zip).path), "deleted once sent")
        let fields = try XCTUnwrap(JSONSerialization.jsonObject(with: XCTUnwrap(record.posted)) as? [String: String])
        XCTAssertEqual(fields["app"], "Inkpad++")
        if let zip = outcome.zip { try? FileManager.default.removeItem(at: zip) }
    }

    /// MAC-117: a kept report says so calmly and offers email; Send stays off for the same message;
    /// the waiting list shows kept reports with Send Now, Send by Email and Delete.
    @MainActor func testTheSheetOffersEmailAndListsKeptReports() async throws {
        let box = FeedbackOutbox(folder: dir.appendingPathComponent("outbox"))
        let id = String(repeating: "c", count: 32)
        let request = FeedbackService.request(app: "Inkpad++", subject: "s", body: "b", zipName: "z.zip", zip: Data([1]), id: id)
        let kept = Feedback.Outcome(kind: .kept, zip: dir.appendingPathComponent("z.zip"), message: FeedbackText.savedForLater,
                                    email: URL(string: "https://mail.google.com/mail/?view=cm"))
        let sheet = FeedbackWindowController(screenshot: nil, sendsDirectly: true) { _, _ in
            try? box.keep(request: request, id: id, message: "Hello", after: .later(offline: true))
            return kept
        }
        var actions: [String] = []
        sheet.openEmail = { _ in actions.append("email") }
        sheet.sendNow = { actions.append("now \($0)") }
        sheet.emailKept = { kept, _ in actions.append("email \(kept)") }
        sheet.deleteKept = { actions.append("delete \($0)"); box.remove($0) }
        sheet.outbox = box
        XCTAssertTrue(sheet.waitingSection.isHidden, "nothing kept yet")
        XCTAssertTrue(sheet.emailButton.isHidden)

        sheet.messageView.string = "Hello"
        sheet.textDidChange(Notification(name: NSText.didChangeNotification))
        let done = expectation(description: "kept")
        sheet.onFinish = { _ in done.fulfill() }
        sheet.send(nil)
        await fulfillment(of: [done], timeout: 5)
        XCTAssertEqual(sheet.statusTitle.stringValue, FeedbackText.savedForLater)
        XCTAssertNotEqual(sheet.statusTitle.textColor, .systemRed)
        XCTAssertFalse(sheet.emailButton.isHidden)
        XCTAssertFalse(sheet.sendButton.isEnabled, "the same report isn't kept twice")
        sheet.messageView.string = "Hello again"
        sheet.textDidChange(Notification(name: NSText.didChangeNotification))
        XCTAssertTrue(sheet.sendButton.isEnabled)
        sheet.emailButton.performClick(nil)

        XCTAssertFalse(sheet.waitingSection.isHidden)
        let row = try XCTUnwrap(sheet.waitingRows.first)
        XCTAssertEqual(row.id, id)
        row.sendNow.performClick(nil)
        row.email.performClick(nil)
        row.delete.performClick(nil)
        XCTAssertEqual(actions, ["email", "now \(id)", "email \(id)", "delete \(id)"])
        XCTAssertTrue(sheet.waitingRows.isEmpty)
        XCTAssertTrue(sheet.waitingSection.isHidden)
    }

    /// #1: the sheet starts with the remembered contact, sends what is typed, and the app remembers it.
    @MainActor func testTheSheetSendsAndTheAppRemembersTheContact() async throws {
        let suite = "app.inkpad.Inkpad.tests.feedback-\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        var sentRequest: FeedbackRequest?
        let sheet = FeedbackWindowController(screenshot: nil, sendsDirectly: true, contact: "old@example.com") { request, _ in
            sentRequest = request
            return Feedback.Outcome(zip: nil, message: "", sentDirectly: false)
        }
        XCTAssertEqual(sheet.contactField.stringValue, "old@example.com")
        XCTAssertEqual(sheet.contactField.placeholderString, FeedbackText.contact)
        sheet.messageView.string = "Hello"
        sheet.textDidChange(Notification(name: NSText.didChangeNotification))
        sheet.contactField.stringValue = " new@example.com "
        let done = expectation(description: "sent")
        sheet.onFinish = { _ in done.fulfill() }
        sheet.send(nil)
        await fulfillment(of: [done], timeout: 5)
        XCTAssertEqual(sentRequest?.contact, " new@example.com ")
        XCTAssertNil(sentRequest?.impact, "nothing chosen at first")

        // MAC-116: "How bad is it?" toggles, and the choice goes with the request.
        XCTAssertEqual(sheet.impactButtons.map(\.title), ["Can't work", "Annoying", "Just an idea"])
        XCTAssertEqual(sheet.impactButtons.map(\.state), [.off, .off, .off])
        sheet.impactButtons[0].performClick(nil)
        XCTAssertEqual(sheet.impact, .blocked)
        XCTAssertEqual(sheet.impactButtons.map(\.state), [.on, .off, .off])
        sheet.impactButtons[0].performClick(nil)
        XCTAssertNil(sheet.impact)
        XCTAssertEqual(sheet.impactButtons.map(\.state), [.off, .off, .off])
        sheet.impactButtons[2].performClick(nil)
        let again = expectation(description: "sent again")
        sheet.onFinish = { _ in again.fulfill() }
        sheet.send(nil)
        await fulfillment(of: [again], timeout: 5)
        XCTAssertEqual(sentRequest?.impact, .idea)

        var posted: Data?
        let request = FeedbackRequest(message: "Hi", includeLogs: false, screenshot: nil, attachments: [], contact: " new@example.com ",
                                      impact: .blocked)
        let outcome = await AppDelegate.shared.deliverFeedback(request, upload: { posted = $0; return .sent }, opener: noOpener,
                                                               defaults: defaults)
        XCTAssertEqual(Feedback.savedContact(in: defaults), "new@example.com")
        let fields = try XCTUnwrap(JSONSerialization.jsonObject(with: XCTUnwrap(posted)) as? [String: String])
        XCTAssertEqual(fields["contact"], "new@example.com")
        XCTAssertEqual(fields["impact"], "blocked")
        if let zip = outcome.zip { try? FileManager.default.removeItem(at: zip) }
        _ = await AppDelegate.shared.deliverFeedback(FeedbackRequest(message: "Hi", includeLogs: false, screenshot: nil, attachments: []),
                                                     upload: { _ in .sent }, opener: noOpener, defaults: defaults)
        XCTAssertEqual(Feedback.savedContact(in: defaults), "", "an empty field forgets it")
    }
#endif

#if canImport(AppKit)  // AppKit only; the Linux tests run the rest (MAC-90)
    private static func redImage() -> NSImage {
        let image = NSImage(size: NSSize(width: 4, height: 4))
        image.lockFocus()
        NSColor.red.setFill()
        NSRect(x: 0, y: 0, width: 4, height: 4).fill()
        image.unlockFocus()
        return image
    }
#endif
}

#if canImport(Darwin)
/// Sends an answer until it is stopped.
final class EndlessAnswerStub: URLProtocol {
    private var timer: DispatchSourceTimer?
    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
    override func startLoading() {
        let response = HTTPURLResponse(url: request.url!, statusCode: 200, httpVersion: nil, headerFields: nil)!
        client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
        let timer = DispatchSource.makeTimerSource(queue: .global())
        timer.schedule(deadline: .now(), repeating: 0.01)
        timer.setEventHandler { [weak self] in
            guard let self else { return }
            self.client?.urlProtocol(self, didLoad: Data(repeating: 0x20, count: 16 * 1024))
        }
        self.timer = timer
        timer.resume()
    }
    override func stopLoading() { timer?.cancel() }
}
#endif

/// Answers the feedback service's requests in tests; `answer` nil fails like a dropped connection.
final class FeedbackServiceStub: URLProtocol {
    static var answer: (status: Int, body: String)?
    static var last: URLRequest?
    static var lastBody: Data?
    /// When set, the first request is answered with a 307 to this address (MAC-115).
    static var redirectTo: URL?
    static var requested: [URL] = []

    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
    override func startLoading() {
        Self.last = request
        if let url = request.url { Self.requested.append(url) }
        if let target = Self.redirectTo, request.url != target {
            let response = HTTPURLResponse(url: request.url!, statusCode: 307, httpVersion: nil,
                                           headerFields: ["Location": target.absoluteString])!
            #if !os(Linux)  // swift-corelibs-foundation stops on a custom protocol's redirect: there the 307 just arrives
            var next = request
            next.url = target
            client?.urlProtocol(self, wasRedirectedTo: next, redirectResponse: response)
            #endif
            client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
            client?.urlProtocolDidFinishLoading(self)
            return
        }
        Self.lastBody = request.httpBody ?? request.httpBodyStream.map { stream in
            stream.open()
            defer { stream.close() }
            var data = Data(), buffer = [UInt8](repeating: 0, count: 4096)
            while stream.hasBytesAvailable {
                let n = stream.read(&buffer, maxLength: buffer.count)
                if n <= 0 { break }
                data.append(buffer, count: n)
            }
            return data
        }
        guard let answer = Self.answer else {
            client?.urlProtocol(self, didFailWithError: URLError(.notConnectedToInternet))
            return
        }
        let response = HTTPURLResponse(url: request.url!, statusCode: answer.status, httpVersion: nil, headerFields: nil)!
        client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
        client?.urlProtocol(self, didLoad: Data(answer.body.utf8))
        client?.urlProtocolDidFinishLoading(self)
    }
    override func stopLoading() {}
}
