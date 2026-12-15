import AppKit
import XCTest
@testable import Inkpad

/// MAC-84: Send Feedback — the zip, the shared feedback service with Gmail as the fallback, the attachment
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
        let out = dir.appendingPathComponent("unzipped-\(UUID().uuidString)")
        let p = Process()
        p.executableURL = URL(fileURLWithPath: "/usr/bin/ditto")
        p.arguments = ["-x", "-k", zip.path, out.path]
        try p.run()
        p.waitUntilExit()
        let e = FileManager.default.enumerator(at: out, includingPropertiesForKeys: [.isRegularFileKey])!
        return e.compactMap { ($0 as? URL).flatMap { (try? $0.resourceValues(forKeys: [.isRegularFileKey]))?.isRegularFile == true ? $0 : nil } }
            .map { String($0.standardizedFileURL.path.dropFirst(out.standardizedFileURL.path.count + 1)) }
            .sorted()
    }

    private var noOpener: Feedback.Opener { Feedback.Opener(openInChrome: { _ in }, reveal: { _ in }) }

    // MARK: - Email

    func testSubjectAndInfoNameTheApplication() {
        XCTAssertEqual(Feedback.address, "shmilovitz.feedback@gmail.com")
        XCTAssertEqual(Feedback.appName, "Inkpad++")  // the name the service's APPS list holds
        XCTAssertEqual(Feedback.subject(version: "1.1.9"), "Inkpad++ feedback (1.1.9, macOS)")
        let info = Feedback.info(version: "1.1.9", openTabs: 4, system: "Version 26.6")
        XCTAssertTrue(info.hasPrefix("Application: Inkpad++ 1.1.9 (macOS, Mac app)\nmacOS Version 26.6 ("), info)
        XCTAssertTrue(info.hasSuffix("Open tabs: 4"))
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

    /// The naming rule (MAC-78): what the inbox gets never names the upstream editor.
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
        var posted: [Data] = []
        let sent = await Feedback.deliver(message: "Hello", includeLogs: false, screenshot: Data([9]), version: "1.1.9",
                                          openTabs: 2, folder: dir.appendingPathComponent("fb"), logDirectory: dir,
                                          now: noon, opener: opener, upload: { posted.append($0); return true })
        let zip = try XCTUnwrap(sent.zip)
        XCTAssertEqual(sent, Feedback.Outcome(zip: zip, message: FeedbackText.sentDirect, sentDirectly: true))
        XCTAssertEqual(opened, [])  // no browser, no Finder
        let request = try XCTUnwrap(JSONSerialization.jsonObject(with: XCTUnwrap(posted.first)) as? [String: String])
        XCTAssertEqual(Set(request.keys), ["key", "app", "subject", "body", "zipName", "zipBase64"])
        XCTAssertEqual(request["key"], "shmilovitz-feedback-v1")
        XCTAssertEqual(request["app"], "Inkpad++")
        XCTAssertEqual(request["subject"], "Inkpad++ feedback (1.1.9, macOS)")
        XCTAssertTrue(request["body"]!.hasPrefix("Hello\n\nAttached: \(zip.lastPathComponent)\n\n—\nApplication: Inkpad++ 1.1.9"))
        XCTAssertTrue(request["body"]!.hasSuffix("Open tabs: 2"))
        XCTAssertEqual(request["zipName"], zip.lastPathComponent)
        XCTAssertEqual(Data(base64Encoded: request["zipBase64"]!), try Data(contentsOf: zip))
        XCTAssertEqual(try entries(zip), ["info.txt", "message.txt", "screenshot.png"])
    }

    func testFallsBackToGmailWhenTheServiceCantSend() async throws {
        var chrome: [URL] = []
        var revealed: [URL] = []
        let opener = Feedback.Opener(openInChrome: { chrome.append($0) }, reveal: { revealed.append($0) })
        let fallback = await Feedback.deliver(message: "Hi", includeLogs: false, screenshot: nil, version: "1.1.9",
                                              openTabs: 0, folder: dir.appendingPathComponent("fb"), logDirectory: dir,
                                              now: noon, opener: opener, upload: { _ in false })
        let zip = try XCTUnwrap(fallback.zip)
        XCTAssertFalse(fallback.sentDirectly)
        XCTAssertEqual(fallback.message, FeedbackText.sentByEmail(zip.lastPathComponent))
        XCTAssertEqual(revealed, [zip])
        let link = try XCTUnwrap(chrome.first).absoluteString
        XCTAssertTrue(link.hasPrefix("https://mail.google.com/mail/?view=cm&fs=1&to=shmilovitz.feedback%40gmail.com&su=Inkpad%2B%2B%20feedback%20%281.1.9%2C%20macOS%29"), link)
        XCTAssertTrue(link.removingPercentEncoding!.contains("Hi"))

        // No service configured: straight to Gmail.
        let none = await Feedback.deliver(message: "Hi", includeLogs: false, screenshot: nil, version: "1.1.9",
                                          openTabs: 0, folder: dir.appendingPathComponent("fb2"), logDirectory: dir,
                                          now: noon, opener: opener, upload: nil)
        XCTAssertFalse(none.sentDirectly)
        XCTAssertEqual(chrome.count, 2)
        XCTAssertEqual(revealed.count, 2)
    }

    func testAZipThatCantBeWrittenOpensNothing() async throws {
        var opened = 0
        let opener = Feedback.Opener(openInChrome: { _ in opened += 1 }, reveal: { _ in opened += 1 })
        let blocked = dir.appendingPathComponent("blocked")
        try Data().write(to: blocked)  // a file where the folder should be
        let failed = await Feedback.deliver(message: "x", includeLogs: false, screenshot: nil, version: "1.1.9", openTabs: 0,
                                            folder: blocked, logDirectory: dir, opener: opener,
                                            upload: { _ in XCTFail("nothing to upload"); return true })
        XCTAssertNil(failed.zip)
        XCTAssertFalse(failed.sentDirectly)
        XCTAssertTrue(failed.message.hasPrefix("Feedback could not be prepared ("), failed.message)
        XCTAssertEqual(opened, 0)
    }

    func testTheNoteSaysWhetherTheUserHasAnythingToDo() {
        XCTAssertFalse(FeedbackText.how(sendsDirectly: true).contains("@"))
        XCTAssertTrue(FeedbackText.how(sendsDirectly: false).contains(Feedback.address))
        XCTAssertEqual(FeedbackService.url,
                       "https://script.google.com/macros/s/AKfycbzwa921ah2KDFvdBzhQYT87iOHxBTOag78MmsEsSZISlR6ZHw11bbXC8QJNmLArL_TegQ/exec")
        XCTAssertEqual(FeedbackService.timeout, 60)
        XCTAssertNotNil(FeedbackService.uploader())  // deployed: Send goes straight to the inbox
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

    func testPostsTheRequestOverHttp() async throws {
        let config = URLSessionConfiguration.ephemeral
        config.protocolClasses = [FeedbackServiceStub.self]
        let session = URLSession(configuration: config)
        let url = URL(string: "https://script.example/exec")!
        FeedbackServiceStub.answer = (200, #"{"ok":true}"#)
        let r1 = await FeedbackService.post(Data(#"{"a":1}"#.utf8), to: url, session: session)
        XCTAssertTrue(r1)
        XCTAssertEqual(FeedbackServiceStub.last?.httpMethod, "POST")
        XCTAssertEqual(FeedbackServiceStub.last?.value(forHTTPHeaderField: "Content-Type"), "application/json")
        XCTAssertEqual(FeedbackServiceStub.last?.timeoutInterval, 60)
        XCTAssertEqual(FeedbackServiceStub.lastBody, Data(#"{"a":1}"#.utf8))
        FeedbackServiceStub.answer = (200, #"{"ok":false,"message":"unknown app"}"#)
        let r2 = await FeedbackService.post(Data(), to: url, session: session)
        XCTAssertFalse(r2)
        FeedbackServiceStub.answer = (500, #"{"ok":true}"#)
        let r3 = await FeedbackService.post(Data(), to: url, session: session)
        XCTAssertFalse(r3)
        FeedbackServiceStub.answer = nil  // offline
        let r4 = await FeedbackService.post(Data(), to: url, session: session)
        XCTAssertFalse(r4)
        let upload = try XCTUnwrap(FeedbackService.uploader(url: url.absoluteString, session: session))
        FeedbackServiceStub.answer = (200, #"{"ok":true}"#)
        let r5 = await upload(Data())
        XCTAssertTrue(r5)
    }

    /// Sends one real feedback email through the deployed service. Opt-in only, since it mails the
    /// feedback inbox: `TEST_RUNNER_INKPAD_FEEDBACK_REAL_SEND=1 xcodebuild test … -only-testing:Inkpad++Tests/FeedbackTests/testRealSend`.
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
        XCTAssertEqual(FeedbackAttachments.maxBytes, 20 * 1024 * 1024)
        XCTAssertFalse(a.add(name: "huge.png", data: Data(count: FeedbackAttachments.maxBytes)))
        XCTAssertEqual(a.note, "huge.png isn't attached: attachments are limited to 20 MB in all.")
        XCTAssertTrue(a.add(name: "ok.txt", data: Data([1])))
        XCTAssertNil(a.note)
        a.remove(a.items[0].id)
        XCTAssertEqual(a.items.count, 5)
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
        let outcome = await Feedback.deliver(message: "See the screenshot", includeLogs: false, screenshot: nil,
                                             attachments: a.items, version: "1.1.9", openTabs: 0,
                                             folder: dir.appendingPathComponent("fb"), logDirectory: dir, now: noon,
                                             opener: noOpener, upload: { _ in true })
        XCTAssertEqual(try entries(try XCTUnwrap(outcome.zip)),
                       ["attachments/pasted-1.png", "attachments/settings.xml", "info.txt", "message.txt"])
    }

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

    // MARK: - The sheet

    func testSendWaitsForAMessageAndHandsOverWhatWasChosen() throws {
        var sent: [FeedbackRequest] = []
        let sheet = FeedbackWindowController(screenshot: Data([7]), sendsDirectly: true) { sent.append($0) }
        XCTAssertFalse(sheet.sendButton.isEnabled)
        XCTAssertFalse(sheet.placeholder.isHidden)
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
        sheet.send(nil)
        let request = try XCTUnwrap(sent.first)
        XCTAssertEqual(request.message, "Search is slow")
        XCTAssertFalse(request.includeLogs)
        XCTAssertEqual(request.screenshot, Data([7]))

        let unticked = FeedbackWindowController(screenshot: Data([7]), sendsDirectly: true) { sent.append($0) }
        unticked.messageView.string = "x"
        unticked.update()
        unticked.includeScreenshotBox.state = .off
        unticked.send(nil)
        XCTAssertNil(sent.last?.screenshot)
    }

    func testCancelSendsNothing() {
        var sent = 0
        let sheet = FeedbackWindowController(screenshot: nil, sendsDirectly: false) { _ in sent += 1 }
        XCTAssertFalse(sheet.includeScreenshotBox.isEnabled)  // no screenshot could be taken
        XCTAssertEqual(sheet.includeScreenshotBox.state, .off)
        sheet.messageView.string = "x"
        sheet.update()
        sheet.cancel(nil)
        XCTAssertEqual(sent, 0)
    }

    func testPastedAndDroppedAttachmentsShowAsThumbnails() throws {
        let sheet = FeedbackWindowController(screenshot: nil, sendsDirectly: true) { _ in }
        XCTAssertTrue(sheet.stripScroll.isHidden)
        let board = NSPasteboard(name: NSPasteboard.Name("app.inkpad.Inkpad.tests.feedback-\(UUID().uuidString)"))
        defer { board.releaseGlobally() }
        board.clearContents()
        board.writeObjects([Self.redImage()])
        XCTAssertTrue(sheet.paste(from: board))
        XCTAssertFalse(sheet.stripScroll.isHidden)
        XCTAssertEqual(sheet.strip.arrangedSubviews.count, 1)
        XCTAssertNotNil(FeedbackWindowController.thumbnailImage(sheet.attachments.items[0]))

        // A "png" that isn't an image: a document icon, no crash.
        let broken = dir.appendingPathComponent("broken.png")
        try Data("not an image".utf8).write(to: broken)
        let program = dir.appendingPathComponent("tool.exe")
        try Data([0x4D, 0x5A]).write(to: program)
        sheet.addFiles([broken, program])
        XCTAssertEqual(sheet.attachments.items.map(\.name), ["pasted-1.png", "broken.png"])
        XCTAssertNil(FeedbackWindowController.thumbnailImage(sheet.attachments.items[1]))
        XCTAssertEqual(sheet.strip.arrangedSubviews.count, 2)
        XCTAssertFalse(sheet.noteLabel.isHidden)
        XCTAssertEqual(sheet.noteLabel.stringValue, FeedbackText.notAllowed("tool.exe"))

        // ✕ removes it.
        let first = sheet.attachments.items[0]
        let remove = NSButton()
        remove.identifier = NSUserInterfaceItemIdentifier(first.id.uuidString)
        sheet.removeAttachment(remove)
        XCTAssertEqual(sheet.attachments.items.map(\.name), ["broken.png"])
        XCTAssertEqual(sheet.strip.arrangedSubviews.count, 1)

        board.clearContents()
        board.setString("text", forType: .string)
        XCTAssertFalse(sheet.paste(from: board))  // text goes in the message
    }

    func testTheSheetOpensOnAWindowAndCloses() {
        let parent = NSWindow(contentRect: NSRect(x: 0, y: 0, width: 400, height: 300), styleMask: [.titled],
                              backing: .buffered, defer: false)
        parent.isReleasedWhenClosed = false
        let shot = FeedbackWindowController.screenshot(of: parent)
        XCTAssertEqual(shot.map { Array($0.prefix(4)) }, [0x89, 0x50, 0x4E, 0x47])
        let sheet = FeedbackWindowController(screenshot: shot, sendsDirectly: true) { _ in }
        sheet.present(on: parent)
        RunLoop.main.run(until: Date().addingTimeInterval(0.3))
        XCTAssertTrue(parent.attachedSheet === sheet.window)
        sheet.close()
        RunLoop.main.run(until: Date().addingTimeInterval(0.3))
        XCTAssertNil(parent.attachedSheet)
    }

    func testHelpMenuHasSendFeedback() throws {
        let help = try XCTUnwrap(MainMenu.build().items.last?.submenu)
        XCTAssertEqual(help.title, "Help")
        let item = try XCTUnwrap(help.items.first { $0.title == "Send Feedback…" })
        XCTAssertEqual(item.action, #selector(AppDelegate.sendFeedback(_:)))
    }

    func testDeliveringFromTheAppReportsTheOutcome() async throws {
        final class Record { var outcome: Feedback.Outcome?; var posted: Data? }
        let record = Record()
        let done = expectation(description: "delivered")
        let request = FeedbackRequest(message: "From the app", includeLogs: true, screenshot: nil, attachments: [])
        let opener = noOpener
        await MainActor.run {
            AppDelegate.shared.deliverFeedback(request, upload: { record.posted = $0; return true }, opener: opener) {
                record.outcome = $0
                done.fulfill()
            }
        }
        await fulfillment(of: [done], timeout: 30)
        XCTAssertEqual(record.outcome?.sentDirectly, true)
        let fields = try XCTUnwrap(JSONSerialization.jsonObject(with: XCTUnwrap(record.posted)) as? [String: String])
        XCTAssertEqual(fields["app"], "Inkpad++")
        if let zip = record.outcome?.zip { try? FileManager.default.removeItem(at: zip) }
    }

    private static func redImage() -> NSImage {
        let image = NSImage(size: NSSize(width: 4, height: 4))
        image.lockFocus()
        NSColor.red.setFill()
        NSRect(x: 0, y: 0, width: 4, height: 4).fill()
        image.unlockFocus()
        return image
    }
}

/// Answers the feedback service's requests in tests; `answer` nil fails like a dropped connection.
final class FeedbackServiceStub: URLProtocol {
    static var answer: (status: Int, body: String)?
    static var last: URLRequest?
    static var lastBody: Data?

    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
    override func startLoading() {
        Self.last = request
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
