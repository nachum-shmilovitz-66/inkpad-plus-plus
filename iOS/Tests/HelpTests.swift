import XCTest
@testable import Inkpad

/// Help on iOS (MAC-106): Send Feedback, About, the Help and iPad menu bar menus, the app icon.
@MainActor
final class IOSHelpTests: XCTestCase {
    private var folder: URL!

    override func setUpWithError() throws {
        folder = FileManager.default.temporaryDirectory.appendingPathComponent("Help-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
    }

    override func tearDownWithError() throws {
        try? FileManager.default.removeItem(at: folder)
    }

    private func model(upload: ((Data) async -> Bool)?) -> FeedbackModel {
        let model = FeedbackModel(openTabs: 2, screenshot: Data([1, 2, 3]))
        model.upload = upload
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
        let model = model(upload: { posted = $0; return true })
        var finished = false
        var opened: [URL] = []
        model.openURL = { opened.append($0) }
        model.onFinish = { finished = true }
        model.message = "Hello from the tests"
        model.includeScreenshot = true
        await model.send()
        XCTAssertEqual(model.status, .sent(FeedbackText.sentDirect))
        XCTAssertTrue(finished)
        XCTAssertTrue(opened.isEmpty, "nothing opens when the service took it")
        let request = try XCTUnwrap(posted.flatMap { String(data: $0, encoding: .utf8) })
        XCTAssertTrue(request.contains("Inkpad++ feedback"), "the subject names the app")
        XCTAssertTrue(request.contains("iOS"), "and the platform")
    }

    func testWithoutTheServiceGmailOpensAndTheZipIsShared() async throws {
        let model = model(upload: { _ in false })
        var opened: [URL] = []
        var shared: [URL] = []
        model.openURL = { opened.append($0) }
        model.shareZip = { shared.append($0) }
        model.message = "Offline"
        await model.send()
        guard case .failed(let text) = model.status else { return XCTFail("expected the email fallback") }
        XCTAssertTrue(text.contains(".zip"))
        // The opener hops to the main queue.
        try await Task.sleep(for: .milliseconds(200))
        XCTAssertEqual(opened.first?.host, "mail.google.com")
        XCTAssertEqual(shared.first?.pathExtension, "zip")
        XCTAssertTrue(FileManager.default.fileExists(atPath: try XCTUnwrap(shared.first).path))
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
