import SwiftUI
import XCTest
@testable import Inkpad

/// Help on iOS (MAC-106): Send Feedback, About, the Help and iPad menu bar menus, the app icon.
@MainActor
final class IOSHelpTests: XCTestCase {
    private var folder: URL!
    private var suite = ""
    private var defaults: UserDefaults!

    override func setUpWithError() throws {
        folder = FileManager.default.temporaryDirectory.appendingPathComponent("Help-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        suite = "app.inkpad.Inkpad.tests.help-\(UUID().uuidString)"
        defaults = UserDefaults(suiteName: suite)
    }

    override func tearDownWithError() throws {
        try? FileManager.default.removeItem(at: folder)
        defaults.removePersistentDomain(forName: suite)
    }

    private func model(upload: ((Data) async -> FeedbackAnswer)?) -> FeedbackModel {
        let model = FeedbackModel(openTabs: 2, screenshot: Data([1, 2, 3]), defaults: defaults)
        model.upload = upload
        model.outbox = FeedbackOutbox(folder: folder.appendingPathComponent("outbox"))
        model.folder = folder.appendingPathComponent("zips")
        model.logDirectory = folder.appendingPathComponent("logs")
        return model
    }

    func testSendNeedsAMessage() {
        let model = model(upload: nil)
        XCTAssertFalse(model.canSend)
        model.message = "   \n"
        XCTAssertFalse(model.canSend)
        model.message = "It works"
        XCTAssertTrue(model.canSend)
    }

    func testSentByTheServiceShowsSentAndFinishes() async throws {
        var posted: Data?
        let model = model(upload: { posted = $0; return .sent })
        var finished = false
        var opened: [URL] = []
        model.openURL = { opened.append($0) }
        model.onFinish = { finished = true }
        model.message = "Hello from the tests"
        model.includeScreenshot = true
        await model.send()
        XCTAssertEqual(model.status, .sent(FeedbackText.sentDirect))
        XCTAssertTrue(finished)
        XCTAssertFalse(FileManager.default.fileExists(atPath: try XCTUnwrap(model.outcome?.zip).path), "the zip doesn't stay behind")
        XCTAssertTrue(opened.isEmpty, "nothing opens when the service took it")
        let request = try XCTUnwrap(posted.flatMap { String(data: $0, encoding: .utf8) })
        XCTAssertTrue(request.contains("Inkpad++ feedback"), "the subject names the app")
        XCTAssertTrue(request.contains("iOS"), "and the platform")
    }

    /// #1: the contact starts as the one sent last time, goes to the service with the device's
    /// name, and is remembered; an empty field forgets it.
    func testContactAndMachineAreSentAndTheContactRemembered() async throws {
        Feedback.saveContact("old@example.com", in: defaults)
        var posted: Data?
        let first = model(upload: { posted = $0; return .sent })
        XCTAssertEqual(first.contact, "old@example.com")
        XCTAssertFalse(first.machine.isEmpty, "UIDevice's name")
        first.machine = "Dana's iPad"
        first.contact = " new@example.com "
        first.message = "Hi"
        await first.send()
        let fields = try XCTUnwrap(JSONSerialization.jsonObject(with: XCTUnwrap(posted)) as? [String: String])
        XCTAssertEqual(fields["contact"], "new@example.com")
        XCTAssertTrue(try XCTUnwrap(fields["body"]).hasSuffix("\nMachine: Dana's iPad"))
        XCTAssertEqual(Feedback.savedContact(in: defaults), "new@example.com")
        XCTAssertEqual(FeedbackModel(openTabs: 0, screenshot: nil, defaults: defaults).contact, "new@example.com")

        let again = model(upload: { _ in .sent })
        again.contact = ""
        again.message = "Again"
        await again.send()
        XCTAssertEqual(Feedback.savedContact(in: defaults), "")
    }

    /// MAC-116: "How bad is it?" starts empty, a second tap clears it, it is sent only when chosen,
    /// and a new form doesn't remember it.
    func testHowBadIsItIsOptionalAndSentOnlyWhenChosen() async throws {
        var posted: Data?
        let form = model(upload: { posted = $0; return .sent })
        XCTAssertNil(form.impact)
        form.tapImpact(.blocked)
        XCTAssertEqual(form.impact, .blocked)
        form.tapImpact(.blocked)
        XCTAssertNil(form.impact)
        form.message = "No choice"
        await form.send()
        var fields = try XCTUnwrap(JSONSerialization.jsonObject(with: XCTUnwrap(posted)) as? [String: String])
        XCTAssertNil(fields["impact"])

        let chosen = model(upload: { posted = $0; return .sent })
        XCTAssertNil(chosen.impact, "not remembered")
        chosen.tapImpact(.blocked)
        chosen.tapImpact(.annoying)
        chosen.message = "Chosen"
        await chosen.send()
        fields = try XCTUnwrap(JSONSerialization.jsonObject(with: XCTUnwrap(posted)) as? [String: String])
        XCTAssertEqual(fields["impact"], "annoying")
    }

    /// MAC-117: with no connection the report is kept, with the id it was posted with, and nothing
    /// opens by itself.
    func testAnOfflineSendKeepsTheReport() async throws {
        var posted: Data?
        let model = model(upload: { posted = $0; return .later(offline: true) })
        XCTAssertNil(model.retrier, "tests never use the app's retrier")
        var opened: [URL] = []
        model.openURL = { opened.append($0) }
        model.message = "Offline"
        await model.send()
        XCTAssertEqual(model.outcome?.kind, .kept)
        XCTAssertEqual(model.status, .kept(FeedbackText.savedForLater))
        XCTAssertEqual(model.waiting.count, 1)
        let id = try XCTUnwrap(model.waiting.first).id
        XCTAssertNotNil(id.range(of: "^[0-9a-f]{32}$", options: .regularExpression))
        let fields = try XCTUnwrap(JSONSerialization.jsonObject(with: XCTUnwrap(posted)) as? [String: String])
        XCTAssertEqual(fields["id"], id)
        try await Task.sleep(for: .milliseconds(200))
        XCTAssertTrue(opened.isEmpty)
    }

    func testSendNowSendsAKeptReportOnce() async throws {
        let model = model(upload: { _ in .later(offline: true) })
        model.message = "Later"
        await model.send()
        let id = try XCTUnwrap(model.waiting.first).id
        var posted: [Data] = []
        model.upload = { posted.append($0); return .sent }
        await model.sendNow(id)?.value
        XCTAssertEqual(posted.count, 1)
        XCTAssertTrue(model.waiting.isEmpty)
        XCTAssertNil(model.sendNow(id), "it is gone")
    }

    func testARefusedSendIsNotKeptAndOffersEmail() async throws {
        let model = model(upload: { _ in .refused("x") })
        model.message = "Refused"
        await model.send()
        XCTAssertEqual(model.outcome?.kind, .refused)
        XCTAssertEqual(model.outcome?.offersEmail, true)
        XCTAssertEqual(model.status, .failed(FeedbackText.refused("x")))
        model.reloadWaiting()
        XCTAssertTrue(model.waiting.isEmpty)
    }

    func testDeleteRemovesAKeptReport() async throws {
        let model = model(upload: { _ in .later(offline: true) })
        model.message = "Delete me"
        await model.send()
        model.deleteKept(try XCTUnwrap(model.waiting.first).id)
        XCTAssertTrue(model.waiting.isEmpty)
        XCTAssertEqual(model.outbox?.items(), [])
    }

    func testSendByEmailInsteadOpensGmailAndSharesTheZip() async throws {
        let model = model(upload: { _ in .later(offline: true) })
        var opened: [URL] = []
        var shared: [URL] = []
        model.openURL = { opened.append($0) }
        model.shareZip = { shared.append($0) }
        model.message = "By email"
        await model.send()
        XCTAssertEqual(model.outcome?.offersEmail, true)
        model.sendByEmailInstead()
        // The opener hops to the main queue.
        try await Task.sleep(for: .milliseconds(200))
        XCTAssertEqual(opened.map(\.host), ["mail.google.com"])
        XCTAssertEqual(shared.first?.pathExtension, "zip")
        XCTAssertTrue(FileManager.default.fileExists(atPath: try XCTUnwrap(shared.first).path))
        XCTAssertEqual(model.waiting.count, 1, "opening an email isn't sending it")
    }

    func testAttachmentsFollowTheSharedRules() throws {
        let model = model(upload: nil)
        let log = folder.appendingPathComponent("trace.log")
        try Data("line".utf8).write(to: log)
        model.attach(fileAt: log)
        XCTAssertEqual(model.attachments.items.map(\.name), ["trace.log"])
        XCTAssertNil(model.refusal)

        let binary = folder.appendingPathComponent("tool.exe")
        try Data([0]).write(to: binary)
        model.attach(fileAt: binary)
        XCTAssertEqual(model.attachments.items.count, 1, "an .exe is refused")
        XCTAssertEqual(model.refusal, FeedbackText.notAllowed("tool.exe"))

        model.remove(model.attachments.items[0])
        XCTAssertTrue(model.attachments.items.isEmpty)
    }

    func testHelpMenuAndCommands() {
        let editor = EditorViewController()
        editor.loadViewIfNeeded()
        XCTAssertEqual(editor.makeHelpMenu().children.map(\.title), [FeedbackText.menu, "About \(AppName.display)"])
        XCTAssertEqual(editor.commands.commands["sendFeedback:#0"]?.category, "Help")
        XCTAssertNotNil(editor.commands.commands["orderFrontStandardAboutPanel:#0"])
    }

    func testMenuBarFileMenuUsesTheRegisteredCommands() {
        let editor = EditorViewController()
        editor.loadViewIfNeeded()
        let titles = editor.makeFileMenuItems().compactMap { $0 as? UIMenu }.flatMap(\.children).map(\.title)
        XCTAssertEqual(Array(titles.prefix(3)), ["New", "Open…", "Open Folder as Workspace…"])
        XCTAssertTrue(titles.contains("Save As…"))
        XCTAssertTrue(titles.contains("Read-Only"))
        XCTAssertEqual(MenuBar.addedMenus, ["Search", "Encoding", "Language", "Settings", "Macro"])
    }

    /// "Just an idea" once broke into two lines on an iPhone: every answer stays on one line (311 pt is the row
    /// of a 375-pt iPhone), and large text puts them under each other instead.
    func testImpactAnswersStayOnOneLine() {
        func height(_ size: DynamicTypeSize, chosen: FeedbackImpact?) -> CGFloat {
            let row = FeedbackImpactRow(chosen: chosen) { _ in }.dynamicTypeSize(size)
            return UIHostingController(rootView: row).sizeThatFits(in: CGSize(width: 311, height: 2000)).height
        }
        let button = UIHostingController(rootView: Button {} label: { Text("Annoying").font(.subheadline) }.buttonStyle(.bordered).dynamicTypeSize(.large))
            .sizeThatFits(in: CGSize(width: 311, height: 2000)).height
        for chosen in [nil, FeedbackImpact.blocked, .annoying, .idea] {
            XCTAssertEqual(height(.large, chosen: chosen), button, accuracy: 1)
        }
        XCTAssertGreaterThan(height(.accessibility3, chosen: nil), button * 3)
    }

    /// The App Store refuses icons with an alpha channel; iOS rounds the corners itself.
    func testAppIconIsOpaqueAndFullSize() throws {
        let source = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
            .appendingPathComponent("Resources/Assets.xcassets/AppIcon.appiconset/icon-1024.png")
        let image = try XCTUnwrap(UIImage(contentsOfFile: source.path)?.cgImage)
        XCTAssertEqual(image.width, 1024)
        XCTAssertEqual(image.height, 1024)
        XCTAssertTrue([.none, .noneSkipLast, .noneSkipFirst].contains(image.alphaInfo), "alpha: \(image.alphaInfo.rawValue)")
    }
}
