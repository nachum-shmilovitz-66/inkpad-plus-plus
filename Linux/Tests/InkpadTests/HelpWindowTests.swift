@testable import Inkpad
import XCTest

/// Linux L7 (MAC-97): the zip writer, the Window and Help menus, Send Feedback, Check for Updates
/// and About, on real GTK widgets; nothing reaches the network.
final class ZipArchiveTests: XCTestCase {
    private var dir: URL!

    override func setUpWithError() throws {
        dir = FileManager.default.temporaryDirectory.appendingPathComponent("zip-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    }

    override func tearDownWithError() throws { try? FileManager.default.removeItem(at: dir) }

    /// The format counts Gregorian years 1980 to 2107 (#17): any other date must not stop the app.
    func testDatesOutsideTheFormatAreClamped() throws {
        func year(_ y: Int) throws -> Int {
            let date = try XCTUnwrap(Calendar(identifier: .gregorian).date(from: DateComponents(year: y, month: 6, day: 15, hour: 12)))
            let packed = ZipArchive.dosDateTime(date).date
            XCTAssertEqual(packed & 0x1F, 15)
            XCTAssertEqual((packed >> 5) & 0xF, 6)
            return Int(packed >> 9) + 1980
        }
        XCTAssertEqual(try year(2026), 2026)
        XCTAssertEqual(try year(1970), 1980)
        XCTAssertEqual(try year(2569), 2107, "the Buddhist calendar's 2026")
        XCTAssertEqual(try year(5787), 2107, "the Hebrew calendar's")
    }

    func testCRC32KnownAnswer() {
        XCTAssertEqual(ZipArchive.crc32(Data("123456789".utf8)), 0xCBF4_3926)
        XCTAssertEqual(ZipArchive.crc32(Data()), 0)
    }

    func testAFolderZipsAndUnzipsTheSame() throws {
        let stage = dir.appendingPathComponent("stage")
        try FileManager.default.createDirectory(at: stage.appendingPathComponent("logs"), withIntermediateDirectories: true)
        let log = String(repeating: "a line of the log that repeats\n", count: 2000)
        try Data(log.utf8).write(to: stage.appendingPathComponent("logs/inkpad-app.log"))
        try Data("héllo ✓".utf8).write(to: stage.appendingPathComponent("message.txt"))
        let random = Data((0..<4096).map { _ in UInt8.random(in: 0...255) })
        try random.write(to: stage.appendingPathComponent("screenshot.png"))
        // A link to a file outside the folder never goes in.
        try FileManager.default.createSymbolicLink(atPath: stage.appendingPathComponent("outside").path, withDestinationPath: "/etc/hostname")

        let zip = dir.appendingPathComponent("out.zip")
        try ZipArchive.write(folder: stage, to: zip)
        let size = try XCTUnwrap(FileManager.default.attributesOfItem(atPath: zip.path)[.size] as? Int)
        XCTAssertLessThan(size, log.utf8.count / 4, "the log is deflated")

        let out = dir.appendingPathComponent("out")
        let unzip = Process()
        unzip.executableURL = URL(fileURLWithPath: "/usr/bin/unzip")
        unzip.arguments = ["-q", zip.path, "-d", out.path]
        try unzip.run()
        unzip.waitUntilExit()
        XCTAssertEqual(unzip.terminationStatus, 0)
        XCTAssertEqual(try String(contentsOf: out.appendingPathComponent("logs/inkpad-app.log"), encoding: .utf8), log)
        XCTAssertEqual(try String(contentsOf: out.appendingPathComponent("message.txt"), encoding: .utf8), "héllo ✓")
        XCTAssertEqual(try Data(contentsOf: out.appendingPathComponent("screenshot.png")), random)
        XCTAssertFalse(FileManager.default.fileExists(atPath: out.appendingPathComponent("outside").path))
    }

    func testFeedbackFoldersArePrivate() throws {
        let zip = try Feedback.writeZip(folder: dir.appendingPathComponent("feedback"), now: Date(), message: "hi", info: "info",
                                        logDirectory: nil, screenshot: nil)
        let mode = try XCTUnwrap(FileManager.default.attributesOfItem(atPath: zip.deletingLastPathComponent().path)[.posixPermissions] as? Int)
        XCTAssertEqual(mode & 0o077, 0, "nobody else may read the feedback folder")
        XCTAssertFalse(Feedback.folder.path.hasPrefix("/tmp"), "not the shared temporary folder")
    }
}

final class HelpMenuWindowTests: WindowTestCase {
    func testTheHelpMenuHasItsCommands() {
        for id in ["sendFeedback:#0", "checkForUpdates:#0", "orderFrontStandardAboutPanel:#0"] {
            XCTAssertNotNil(window.commands[id], id)
        }
    }

    func testTheWindowMenuListsEveryTab() throws {
        let a = try XCTUnwrap(window.open(try file("a.txt", "a")))
        try XCTUnwrap(window.open(try file("b.txt", "b")))
        window.cloneToOtherView()
        XCTAssertEqual(window.windowMenuTitles, ["1: a.txt", "2: b.txt", "3: b.txt (clone)"])
        window.fillWindowMenu()
        let menu = try XCTUnwrap(window.windowMenu)
        let items = gtk_container_get_children(gcast(raw(menu)))
        XCTAssertEqual(Int(g_list_length(items)), 3)
        // Choosing an entry focuses that tab.
        let first = try XCTUnwrap(items?.pointee.data)
        g_list_free(items)
        gtk_menu_item_activate(gcast(first))
        XCTAssertTrue(window.activeDocument === a)
        XCTAssertEqual(window.activeView, 0)
    }

    func testAboutNamesTheAppAndVersion() {
        let dialog = window.makeAboutDialog()
        defer { gtk_widget_destroy(dialog) }
        let about: UnsafeMutablePointer<GtkAboutDialog> = gcast(raw(dialog))
        XCTAssertEqual(String(cString: gtk_about_dialog_get_program_name(about)), AppName.display)
        XCTAssertEqual(String(cString: gtk_about_dialog_get_version(about)), AppVersion.current)
        XCTAssertEqual(gtk_about_dialog_get_license_type(about), GTK_LICENSE_GPL_3_0)
        XCTAssertTrue(String(cString: gtk_about_dialog_get_comments(about)).hasPrefix("By Shmilovitz"))
    }

    func testTheVersionComesFromTheBuild() throws {
        XCTAssertNotNil(SemanticVersion(AppVersion.current))
        XCTAssertNotEqual(AppVersion.current, "0.0.0", "build-linux.sh writes version.txt from project.yml")
        let file = dir.appendingPathComponent("version.txt")
        try Data("2.3.4\n".utf8).write(to: file)
        XCTAssertEqual(AppVersion.read(file), "2.3.4")
        try Data("not a version".utf8).write(to: file)
        XCTAssertEqual(AppVersion.read(file), "0.0.0")
        XCTAssertEqual(AppVersion.read(nil), "0.0.0")
    }
}

final class FeedbackDialogTests: WindowTestCase {
    private var dialog: FeedbackDialog { window.feedbackDialog }

    override func tearDownWithError() throws {
        if let window { gtk_widget_destroy(window.feedbackDialog.window) }
        try super.tearDownWithError()
    }

    private func waitUntil(_ condition: () -> Bool, seconds: Double = 5) {
        let deadline = Date().addingTimeInterval(seconds)
        while !condition() && Date() < deadline {
            drainMainLoop()
            usleep(10_000)
        }
    }

    func testTheMenuOpensAFreshForm() {
        dialog.message = "left over"
        window.perform("sendFeedback:")
        XCTAssertTrue(isVisible(dialog.window))
        XCTAssertEqual(dialog.message, "")
        XCTAssertNotEqual(gtk_toggle_button_get_active(gcast(raw(dialog.logsCheck))), 0)
        XCTAssertNotEqual(gtk_toggle_button_get_active(gcast(raw(dialog.screenshotCheck))), 0)
        dialog.close()
        XCTAssertFalse(isVisible(dialog.window))
    }

    func testAttachmentsFollowTheSharedRules() throws {
        window.showFeedback()
        let log = try file("app.log", "log")
        let program = try file("tool.sh", "#!/bin/sh")
        dialog.chooseFiles = { [log, program] }
        gtk_button_clicked(gcast(raw(dialog.addButton)))
        XCTAssertEqual(dialog.attachmentNames, ["app.log"])
        XCTAssertTrue(dialog.noteText.contains("tool.sh"), dialog.noteText)
        XCTAssertTrue(dialog.addPastedImage(Data([0x89, 0x50, 0x4E, 0x47])))
        XCTAssertEqual(dialog.attachmentNames, ["app.log", "pasted-1.png"])
        dialog.removeAttachment(try XCTUnwrap(dialog.attachments.items.first?.id))
        XCTAssertEqual(dialog.attachmentNames, ["pasted-1.png"])
    }

    func testSendNeedsAMessageAndHandsOverWhatWasChosen() throws {
        window.showFeedback()
        var received: FeedbackDialog.Request?
        dialog.deliver = { request, _ in
            received = request
            return Feedback.Outcome(zip: nil, message: "failed", sentDirectly: false)
        }
        dialog.send()
        XCTAssertNil(received, "nothing goes without a message")
        dialog.message = "It crashed"
        gtk_toggle_button_set_active(gcast(raw(dialog.logsCheck)), 0)
        dialog.screenshot = { Data([1, 2, 3]) }
        dialog.addFiles([try file("note.txt", "x")])
        dialog.send()
        waitUntil { !dialog.isSending }
        XCTAssertEqual(received?.message, "It crashed")
        XCTAssertEqual(received?.includeLogs, false)
        XCTAssertEqual(received?.screenshot, Data([1, 2, 3]))
        XCTAssertEqual(received?.attachments.map(\.name), ["note.txt"])
    }

    /// #1: the contact field starts with the one sent last time; Send hands it over and remembers
    /// it, and an empty field forgets it.
    func testTheContactIsHandedOverAndRemembered() throws {
        let suite = "app.inkpad.Inkpad.tests.feedback-\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        Feedback.saveContact("old@example.com", in: defaults)
        window.showFeedback()
        dialog.defaults = defaults
        XCTAssertEqual(dialog.contact, "old@example.com")
        var received: FeedbackDialog.Request?
        dialog.deliver = { request, _ in
            received = request
            return Feedback.Outcome(zip: nil, message: "failed", sentDirectly: false)
        }
        dialog.message = "Hi"
        dialog.contact = " new@example.com "
        dialog.send()
        waitUntil { !dialog.isSending }
        XCTAssertEqual(received?.contact, " new@example.com ")
        XCTAssertEqual(Feedback.savedContact(in: defaults), "new@example.com")
        dialog.contact = "typed, not sent"
        dialog.reset()
        XCTAssertEqual(dialog.contact, "new@example.com", "a fresh form starts with the remembered one")
        dialog.message = "Again"  // the fresh form has no message
        dialog.contact = ""
        dialog.send()
        waitUntil { !dialog.isSending }
        XCTAssertEqual(Feedback.savedContact(in: defaults), "")
    }

    /// MAC-116: "How bad is it?" starts empty, a second click clears it, a click on another
    /// answer moves it, the choice is handed over, and a fresh form forgets it.
    func testHowBadIsItIsOptionalTogglesAndIsNotRemembered() throws {
        window.showFeedback()
        XCTAssertNil(dialog.impact)
        XCTAssertEqual(dialog.impactButtons.count, 3)
        let active = { self.dialog.impactButtons.map { gtk_toggle_button_get_active(gcast(raw($0))) != 0 } }
        XCTAssertEqual(active(), [false, false, false])
        gtk_button_clicked(gcast(raw(dialog.impactButtons[1])))
        XCTAssertEqual(dialog.impact, .annoying)
        XCTAssertEqual(active(), [false, true, false])
        gtk_button_clicked(gcast(raw(dialog.impactButtons[1])))
        XCTAssertNil(dialog.impact)
        XCTAssertEqual(active(), [false, false, false])
        gtk_button_clicked(gcast(raw(dialog.impactButtons[0])))
        gtk_button_clicked(gcast(raw(dialog.impactButtons[2])))
        XCTAssertEqual(dialog.impact, .idea)
        XCTAssertEqual(active(), [false, false, true])
        var received: FeedbackDialog.Request?
        dialog.deliver = { request, _ in
            received = request
            return Feedback.Outcome(zip: nil, message: "failed", sentDirectly: false)
        }
        dialog.message = "Hi"
        dialog.send()
        waitUntil { !dialog.isSending }
        XCTAssertEqual(received?.impact, .idea)
        dialog.reset()
        XCTAssertNil(dialog.impact)
        XCTAssertEqual(active(), [false, false, false])
    }

    func testSendingShowsItsStepsAndClosesWhenSent() throws {
        window.showFeedback()
        dialog.message = "Thanks"
        dialog.closeDelayMilliseconds = 50
        var proceed = false
        dialog.deliver = { _, progress in
            progress(.packing)
            progress(.uploading(bytes: 2 * 1024 * 1024))
            while !proceed { try? await Task.sleep(nanoseconds: 5_000_000) }
            return Feedback.Outcome(zip: nil, message: FeedbackText.sentDirect, sentDirectly: true)
        }
        dialog.send()
        XCTAssertTrue(dialog.isSending)
        XCTAssertEqual(gtk_widget_get_sensitive(dialog.sendButton), 0, "the form is locked while sending")
        XCTAssertEqual(gtk_widget_get_sensitive(dialog.messageView), 0)
        waitUntil { dialog.statusText.contains("Step 2 of 2") }
        XCTAssertTrue(dialog.statusText.contains("Uploading 2.0 MB"), dialog.statusText)
        proceed = true
        waitUntil { !dialog.isSending }
        XCTAssertTrue(dialog.statusText.hasPrefix(FeedbackText.sent), dialog.statusText)
        waitUntil { !isVisible(dialog.window) }
        XCTAssertFalse(isVisible(dialog.window), "it closes by itself after Sent")
    }

    func testAFailedSendShowsWhyAndUnlocksTheForm() {
        window.showFeedback()
        dialog.message = "Hello"
        dialog.deliver = { _, _ in Feedback.Outcome(zip: URL(fileURLWithPath: "/x.zip"), message: FeedbackText.sentByEmail("x.zip"), sentDirectly: false) }
        dialog.send()
        waitUntil { !dialog.isSending }
        XCTAssertEqual(dialog.statusText, FeedbackText.sentByEmail("x.zip"))
        XCTAssertNotEqual(gtk_widget_get_sensitive(dialog.sendButton), 0)
        XCTAssertTrue(isVisible(dialog.window), "it stays open")
        XCTAssertFalse(isVisible(dialog.emailButton))
    }

    // MARK: MAC-117: sending later

    /// Sends through the shared `Feedback.deliver` with no connection, into a throwaway outbox.
    private func keepAReport() -> FeedbackOutbox {
        let outbox = FeedbackOutbox(folder: dir.appendingPathComponent("outbox"))
        window.showFeedback()
        dialog.outbox = outbox
        let folder = dir.appendingPathComponent("feedback"), logs = dir.appendingPathComponent("logs")
        dialog.deliver = { request, _ in
            await Feedback.deliver(message: request.message, includeLogs: false, screenshot: nil, version: "1.0.0",
                                   openTabs: 1, folder: folder, logDirectory: logs,
                                   opener: Feedback.Opener(openInChrome: { _ in }, reveal: { _ in }),
                                   upload: { _ in .later(offline: true) }, outbox: outbox)
        }
        dialog.message = "No network here"
        dialog.send()
        waitUntil { !dialog.isSending }
        return outbox
    }

    func testAKeptReportOffersEmailAndIsListed() throws {
        XCTAssertNil(dialog.retrier, "tests never send by themselves")
        let outbox = keepAReport()
        XCTAssertEqual(dialog.statusText, FeedbackText.savedForLater)
        XCTAssertTrue(isVisible(dialog.emailButton))
        XCTAssertTrue(isVisible(dialog.waitingSection))
        XCTAssertEqual(dialog.waitingRows.map(\.id), outbox.items().map(\.id))
        let row = try XCTUnwrap(dialog.waitingRows.first)
        XCTAssertTrue(labelText(row.label).hasPrefix("No network here"), labelText(row.label))
        dialog.reset()
        XCTAssertFalse(isVisible(dialog.emailButton), "a fresh form offers no email")
        XCTAssertEqual(dialog.waitingRows.count, 1, "the report still waits")
    }

    func testDeleteRemovesAKeptReportAndHidesTheList() throws {
        let outbox = keepAReport()
        let row = try XCTUnwrap(dialog.waitingRows.first)
        click(row.delete)
        XCTAssertEqual(outbox.items(), [])
        XCTAssertEqual(dialog.waitingRows.count, 0)
        XCTAssertFalse(isVisible(dialog.waitingSection))
        dialog.show()
        XCTAssertFalse(isVisible(dialog.waitingSection), "show_all leaves it hidden")
    }

    func testSendByEmailInsteadOpensTheEmail() {
        _ = keepAReport()
        var opened: [Feedback.Outcome] = []
        dialog.openEmail = { opened.append($0) }
        click(dialog.emailButton)
        XCTAssertEqual(opened.map(\.kind), [.kept])
        XCTAssertNotNil(opened.first?.email)
    }

    func testTheRetryTimerFiresOnceAndCanBeCancelled() {
        var fired = 0, cancelled = 0
        let cancelFired = FeedbackRetrier.loopTimer(0.02) { fired += 1 }
        let cancel = FeedbackRetrier.loopTimer(0.02) { cancelled += 1 }
        cancel()
        waitUntil { fired > 0 }
        waitUntil({ false }, seconds: 0.1)
        XCTAssertEqual(fired, 1)
        XCTAssertEqual(cancelled, 0)
        cancelFired()  // after it fired: nothing to remove
        cancel()
    }
}

final class UpdateWindowTests: WindowTestCase {
    final class StubNetwork: UpdateNetworking {
        var response: (Data, Int)
        init(_ response: (Data, Int)) { self.response = response }
        func data(from url: URL) async throws -> (Data, Int) { response }
        func download(from url: URL, to destination: URL) async throws -> Int { 500 }
    }

    private var suite = "app.inkpad.Inkpad.tests.updates.\(UUID().uuidString)"

    override func tearDownWithError() throws {
        UserDefaults().removePersistentDomain(forName: suite)
        try super.tearDownWithError()
    }

    /// The release's files; by default both packages for this computer.
    private func controller(tag: String, notes: String = "- MAC-97", version: String = "1.1.2",
                            files: [String]? = nil) -> UpdateController {
        let names = files ?? LinuxPackage.allCases.map { $0.fileName(version: SemanticVersion(tag)!, processor: .current) }
        let base = "https://github.com/\(UpdateSource.owner)/\(UpdateSource.repository)/releases/download/\(tag)"
        let assets = names.map { #"{"name": "\#($0)", "size": 5, "browser_download_url": "\#(base)/\#($0)"}"# }.joined(separator: ", ")
        let json = """
        {"tag_name": "\(tag)", "name": "\(tag)", "body": "\(notes)", "draft": false, "prerelease": false,
         "html_url": "https://github.com/\(UpdateSource.owner)/\(UpdateSource.repository)/releases/tag/\(tag)", "assets": [\(assets)]}
        """
        let updater = Updater(network: StubNetwork((Data(json.utf8), 200)), defaults: UserDefaults(suiteName: suite)!,
                              currentVersion: version)
        return UpdateController(main: window, updater: updater)
    }

    private func run(_ controller: UpdateController, userInitiated: Bool) {
        controller.check(userInitiated: userInitiated)
        let deadline = Date().addingTimeInterval(5)
        while controller.isChecking && Date() < deadline {
            drainMainLoop()
            usleep(10_000)
        }
        XCTAssertFalse(controller.isChecking)
    }

    func testANewerReleaseIsOfferedAndItsPageOpened() {
        let updates = controller(tag: "v1.2.0")
        var opened: URL?
        updates.openPage = { opened = $0 }
        answer = { _ in UpdateController.pageResponse }
        run(updates, userInitiated: false)
        XCTAssertEqual(questions, ["A new version of Inkpad++ is available"])
        XCTAssertEqual(opened?.lastPathComponent, "v1.2.0")
    }

    func testSkippingHidesItFromAutomaticChecksOnly() {
        let updates = controller(tag: "v1.2.0")
        answer = { _ in UpdateController.skipResponse }
        run(updates, userInitiated: false)
        XCTAssertEqual(updates.updater.skippedVersion, "1.2.0")
        questions = []
        run(updates, userInitiated: false)
        XCTAssertEqual(questions, [], "a skipped version is not offered again by itself")
        answer = { _ in UpdateController.laterResponse }
        run(updates, userInitiated: true)
        XCTAssertEqual(questions, ["A new version of Inkpad++ is available"], "but Check for Updates… shows it")
    }

    func testUpToDateSpeaksOnlyWhenAsked() {
        let updates = controller(tag: "v1.1.2")
        run(updates, userInitiated: false)
        XCTAssertEqual(questions, [])
        run(updates, userInitiated: true)
        XCTAssertEqual(questions, ["You’re up to date!"])
    }

    /// MAC-118: 1.1.10 had only the Mac's installer, yet Linux offered it.
    func testAReleaseWithoutALinuxPackageIsNotOffered() {
        let updates = controller(tag: "v1.2.0", files: ["Inkpad++-1.2.0.pkg"])
        updates.openPage = { _ in XCTFail("nothing to open") }
        run(updates, userInitiated: false)
        XCTAssertEqual(questions, [], "an automatic check stays silent")
        run(updates, userInitiated: true)
        XCTAssertEqual(questions, ["No update for Linux yet"])
        updates.updater.skippedVersion = "1.2.0"
        run(updates, userInitiated: true)
        XCTAssertEqual(questions, ["No update for Linux yet", "No update for Linux yet"], "a skipped version is no different")
    }

    func testTheOfferNamesOnlyThePackagesTheReleaseHas() {
        var update = AvailableUpdate(version: SemanticVersion(9, 0, 0), notes: "", pageURL: UpdateSource.releasesPage, asset: nil)
        update.linuxPackages = [.deb, .appImage]
        XCTAssertTrue(UpdateController.offerText(update).detail.contains("has the .deb and the AppImage for this computer."))
        update.linuxPackages = [.appImage]
        XCTAssertTrue(UpdateController.offerText(update).detail.contains("has the AppImage for this computer."))
        XCTAssertFalse(UpdateController.offerText(update).detail.contains(".deb"))
    }

    func testTheOfferNamesBothVersionsAndTheNotes() {
        let update = AvailableUpdate(version: SemanticVersion(9, 0, 0), notes: "- a fix", pageURL: UpdateSource.releasesPage, asset: nil,
                                     linuxPackages: [.deb])
        let text = UpdateController.offerText(update)
        XCTAssertTrue(text.detail.hasPrefix("Inkpad++ 9.0.0 is available — you have \(AppVersion.current)."), text.detail)
        XCTAssertTrue(text.detail.contains(".deb"))
        XCTAssertTrue(text.detail.hasSuffix("- a fix"))
    }

    func testAutomaticChecksNeverRunInTests() {
        XCTAssertFalse(UpdateController.automaticChecksAllowed)
    }
}
