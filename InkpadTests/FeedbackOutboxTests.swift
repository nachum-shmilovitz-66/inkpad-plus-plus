@testable import Inkpad
import XCTest

/// MAC-117: reports that couldn't be sent are kept and go by themselves later (Beacon's
/// docs/cloud.md, "Sending later"). Never on the live service: every upload here is a closure.
final class FeedbackOutboxTests: XCTestCase {
    private var dir: URL!
    private var clock = Date(timeIntervalSince1970: 1_800_000_000)
    private let idA = String(repeating: "a", count: 32)
    private let idB = String(repeating: "b", count: 32)

    override func setUpWithError() throws {
        dir = FileManager.default.temporaryDirectory.appendingPathComponent("outbox-tests-\(UUID().uuidString)")
    }

    override func tearDownWithError() throws {
        try? FileManager.default.removeItem(at: dir)
    }

    private func outbox() -> FeedbackOutbox {
        let box = FeedbackOutbox(folder: dir.appendingPathComponent("Outbox"))
        box.now = { [unowned self] in self.clock }
        box.spread = { 1 }
        return box
    }

    private func request(body: String = "Hi\n\nInkpad++ 1.1.9", id: String) -> Data {
        FeedbackService.request(app: "Inkpad++", subject: "Inkpad++ feedback (1.1.9, macOS)", body: body,
                                zipName: "Inkpad++-feedback.zip", zip: Data([1, 2, 3]), id: id)
    }

    private func fields(_ data: Data?) throws -> [String: String] {
        try XCTUnwrap(JSONSerialization.jsonObject(with: XCTUnwrap(data)) as? [String: String])
    }

    // MARK: - The outbox

    func testAKeptReportIsPrivateAndSurvivesARestart() throws {
        let box = outbox()
        let item = try box.keep(request: request(id: idA), id: idA, message: "The tab bar\nflickers when I scroll",
                                after: .later(offline: true))
        XCTAssertEqual(item.preview, "The tab bar flickers when I scroll")
        XCTAssertEqual(item.tries, 0, "no server was reached")
        XCTAssertTrue(item.lastOffline)
        XCTAssertEqual(item.nextTry, clock.addingTimeInterval(60))
        let fm = FileManager.default
        let folderMode = try XCTUnwrap(fm.attributesOfItem(atPath: box.folder.path)[.posixPermissions] as? NSNumber)
        XCTAssertEqual(folderMode.intValue & 0o777, 0o700)
        for name in ["\(idA).request", "\(idA).json"] {
            let mode = try XCTUnwrap(fm.attributesOfItem(atPath: box.folder.appendingPathComponent(name).path)[.posixPermissions] as? NSNumber)
            XCTAssertEqual(mode.intValue & 0o777, 0o600, name)
        }
        XCTAssertFalse(try fm.contentsOfDirectory(atPath: box.folder.path).contains { $0.hasSuffix(".tmp") })
        #if !os(Linux)
        XCTAssertEqual(try box.folder.resourceValues(forKeys: [.isExcludedFromBackupKey]).isExcludedFromBackup, true)
        #endif

        let again = outbox()  // the app was restarted
        XCTAssertEqual(again.items(), [item])
        XCTAssertEqual(again.nextTry, item.nextTry)
    }

    func testTheSameIdGoesOnEveryTryWithTheWrittenLineOnce() throws {
        let box = outbox()
        try box.keep(request: request(id: idA), id: idA, message: "Hi", after: .later(offline: true))
        let first = try fields(box.requestForSending(idA))
        XCTAssertEqual(first["id"], idA)
        XCTAssertTrue(try XCTUnwrap(first["body"]).hasSuffix("\nWritten: " + FeedbackOutbox.writtenText(clock)))
        box.record(.later(offline: false), for: idA)
        let second = try fields(box.requestForSending(idA))
        XCTAssertEqual(second["id"], idA)
        XCTAssertEqual(second["body"], first["body"], "the Written line is added once")
        XCTAssertEqual(second["zipBase64"], Data([1, 2, 3]).base64EncodedString())
    }

    func testWrittenLooksLikeTheSpec() {
        let text = FeedbackOutbox.writtenText(clock)
        XCTAssertNotNil(text.range(of: #"^\d{4}-\d{2}-\d{2} \d{2}:\d{2} [+-]\d{2}:\d{2}$"#, options: .regularExpression), text)
    }

    func testTheStepsWaitLongerAndStopAfterTenServerTries() throws {
        let box = outbox()
        try box.keep(request: request(id: idA), id: idA, message: "Hi", after: .later(offline: false))
        var expected: [TimeInterval] = [300, 1800, 10_800, 21_600, 21_600]
        for wait in expected {
            let item = try XCTUnwrap(box.record(.later(offline: false), for: idA))
            XCTAssertEqual(item.nextTry, clock.addingTimeInterval(wait))
        }
        // Offline tries don't count toward the ten.
        let offline = try XCTUnwrap(box.record(.later(offline: true), for: idA))
        XCTAssertEqual(offline.tries, 6)
        XCTAssertTrue(offline.lastOffline)
        expected = []
        var item = offline
        while item.isWaiting { item = try XCTUnwrap(box.record(.later(offline: false), for: idA)) }
        XCTAssertEqual(item.tries, 10)
        XCTAssertEqual(item.problem, FeedbackText.tooManyTries)
        XCTAssertEqual(box.waiting, [])
        XCTAssertNil(box.nextTry)
        XCTAssertEqual(box.items().count, 1, "kept and shown, not dropped")
    }

    func testTheSpreadIsTwentyPercent() {
        let box = FeedbackOutbox(folder: dir)
        for _ in 0..<50 { XCTAssertTrue((0.8...1.2).contains(box.spread())) }
    }

    func testSentIsDeletedAndRefusedStopsWithTheReason() throws {
        let box = outbox()
        try box.keep(request: request(id: idA), id: idA, message: "A", after: .later(offline: true))
        try box.keep(request: request(id: idB), id: idB, message: "B", after: .later(offline: true))
        XCTAssertNil(box.record(.sent, for: idA))
        XCTAssertFalse(FileManager.default.fileExists(atPath: box.folder.appendingPathComponent("\(idA).request").path))
        let refused = try XCTUnwrap(box.record(.refused("unknown app"), for: idB))
        XCTAssertEqual(refused.problem, "unknown app")
        XCTAssertEqual(box.waiting, [])
        XCTAssertEqual(box.items().map(\.id), [idB])
        box.remove(idB)
        XCTAssertEqual(box.items(), [])
    }

    func testAtMostFiveReportsAndThirtyMegabytes() throws {
        let box = outbox()
        XCTAssertTrue(box.canKeep(bytes: FeedbackOutbox.maxBytes))
        XCTAssertFalse(box.canKeep(bytes: FeedbackOutbox.maxBytes + 1))
        for n in 0..<5 {
            let id = String(repeating: "\(n)", count: 32)
            XCTAssertTrue(box.canKeep(bytes: 10))
            try box.keep(request: request(id: id), id: id, message: "\(n)", after: .later(offline: true))
        }
        XCTAssertFalse(box.canKeep(bytes: 1))
    }

    func testAReportPastFourteenDaysStopsAndIsForgottenOnceShown() throws {
        let box = outbox()
        try box.keep(request: request(id: idA), id: idA, message: "Old", after: .later(offline: true))
        clock += FeedbackOutbox.maxAge + 1
        XCTAssertEqual(box.items().first?.problem, FeedbackText.expired)
        XCTAssertEqual(box.waiting, [])
        box.forgetExpired()
        XCTAssertEqual(box.items(), [])
    }

    func testStrangeFilesInTheFolderAreIgnored() throws {
        let box = outbox()
        try box.keep(request: request(id: idA), id: idA, message: "Hi", after: .later(offline: true))
        try Data("{}".utf8).write(to: box.folder.appendingPathComponent("../../evil.json"))
        try Data("{}".utf8).write(to: box.folder.appendingPathComponent("notes.json"))
        XCTAssertEqual(box.items().map(\.id), [idA])
        box.remove("../evil")
        XCTAssertNil(box.requestForSending("../evil"))
    }

    func testEmailPartsComeFromTheKeptRequest() throws {
        let box = outbox()
        try box.keep(request: request(id: idA), id: idA, message: "Hi", after: .later(offline: true))
        let parts = try XCTUnwrap(box.emailParts(idA))
        XCTAssertEqual(parts.subject, "Inkpad++ feedback (1.1.9, macOS)")
        XCTAssertEqual(parts.zipName, "Inkpad++-feedback.zip")
        XCTAssertEqual(parts.zip, Data([1, 2, 3]))
        XCTAssertTrue(parts.body.hasPrefix("Hi"))

        var chrome: [URL] = [], revealed: [URL] = []
        let opener = Feedback.Opener(openInChrome: { chrome.append($0) }, reveal: { revealed.append($0) })
        XCTAssertTrue(Feedback.emailKept(idA, outbox: box, folder: dir.appendingPathComponent("zips"), opener: opener))
        XCTAssertEqual(try Data(contentsOf: XCTUnwrap(revealed.first)), Data([1, 2, 3]))
        XCTAssertTrue(try XCTUnwrap(chrome.first).absoluteString.hasPrefix("https://mail.google.com/"))
        XCTAssertEqual(box.items().count, 1, "opening an email isn't sending it")
    }

    /// Writes a kept report's index file with `values` changed.
    private func damage(_ box: FeedbackOutbox, _ id: String, _ values: [String: Any]) throws {
        let url = box.folder.appendingPathComponent("\(id).json")
        var index = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(contentsOf: url)) as? [String: Any])
        for (key, value) in values { index[key] = value }
        try JSONSerialization.data(withJSONObject: index).write(to: url)
    }

    /// Regression: a step of -7 and sizes or tries of Int.max stopped the app at every start.
    func testDamagedIndexValuesAreBroughtBackIntoRange() throws {
        let box = outbox()
        for id in [idA, idB] {
            try box.keep(request: request(id: id), id: id, message: "Hi", after: .later(offline: false))
            try damage(box, id, ["step": -7, "bytes": Int.max, "tries": Int.min, "written": 1e15, "nextTry": 1e15])
        }
        XCTAssertFalse(box.canKeep(bytes: 1), "added up without an overflow")
        let item = try XCTUnwrap(box.items().first)
        XCTAssertEqual(item.step, 0)
        XCTAssertEqual(item.bytes, FeedbackOutbox.maxBytes)
        XCTAssertEqual(item.tries, 0)
        XCTAssertEqual(item.written, clock, "never in the future, or it would never get too old")
        XCTAssertLessThanOrEqual(item.nextTry, clock.addingTimeInterval(8 * 3600))
        XCTAssertNotNil(box.record(.later(offline: false), for: idA))

        try damage(box, idA, ["step": Int.max, "tries": Int.max, "bytes": -5])
        XCTAssertEqual(box.items().first { $0.id == idA }?.bytes, 0)
        XCTAssertEqual(box.record(.later(offline: false), for: idA)?.problem, FeedbackText.tooManyTries)
        try damage(box, idB, ["step": Int.max])
        XCTAssertEqual(box.record(.later(offline: true), for: idB)?.nextTry, clock.addingTimeInterval(6 * 3600))
        XCTAssertEqual(FeedbackOutbox.delay(step: -7), 60)
    }

    /// Regression: a request replaced by a link sent the file it pointed to.
    func testOnlyARealRequestIsSent() throws {
        let box = outbox()
        try box.keep(request: request(id: idA), id: idA, message: "Hi", after: .later(offline: true))
        let url = box.folder.appendingPathComponent("\(idA).request")
        let elsewhere = dir.appendingPathComponent("elsewhere")
        let fm = FileManager.default
        try request(id: idA).write(to: elsewhere)
        try fm.removeItem(at: url)
        try fm.createSymbolicLink(at: url, withDestinationURL: elsewhere)
        XCTAssertNil(box.requestForSending(idA), "a link, even to a real request")
        XCTAssertNil(box.emailParts(idA))
        try fm.removeItem(at: url)
        try fm.createDirectory(at: url, withIntermediateDirectories: true)
        XCTAssertNil(box.requestForSending(idA), "a folder")
        try fm.removeItem(at: url)
        XCTAssertNil(box.requestForSending(idA), "missing")
        for text in ["secret notes", "[1]", #"{"body":"no key"}"#, #"{"key":"shmilovitz-feedback-v1"}"#, ""] {
            try Data(text.utf8).write(to: url)
            XCTAssertNil(box.requestForSending(idA), text)
        }
        try Data(count: FeedbackOutbox.maxBytes + 1).write(to: url)
        XCTAssertNil(box.requestForSending(idA), "too large")
        try request(id: idA).write(to: url)
        XCTAssertNotNil(box.requestForSending(idA))

        // The index file too.
        let index = box.folder.appendingPathComponent("\(idA).json")
        try fm.moveItem(at: index, to: dir.appendingPathComponent("index"))
        try fm.createSymbolicLink(at: index, withDestinationURL: dir.appendingPathComponent("index"))
        XCTAssertEqual(box.items(), [])
    }

    // MARK: - The zips

    /// Regression: zips were never deleted, so logs and screenshots stayed behind.
    func testAReportsZipGoesWithIt() async throws {
        let zips = dir.appendingPathComponent("zips")
        let box = FeedbackOutbox(folder: dir.appendingPathComponent("Outbox"), zipFolder: zips)
        box.now = { [unowned self] in self.clock }
        let quiet = Feedback.Opener(openInChrome: { _ in }, reveal: { _ in })
        func keep(_ id: String) async throws -> Feedback.Outcome {
            let outcome = await Feedback.deliver(message: "Offline", includeLogs: false, screenshot: nil, version: "1.1.9",
                                                 openTabs: 0, folder: zips, logDirectory: dir, opener: quiet,
                                                 upload: { _ in .later(offline: true) }, outbox: box, id: id)
            XCTAssertEqual(outcome.kind, .kept)
            XCTAssertTrue(FileManager.default.fileExists(atPath: try XCTUnwrap(outcome.zip).path), "still there for an email")
            return outcome
        }
        func exists(_ outcome: Feedback.Outcome) -> Bool { FileManager.default.fileExists(atPath: outcome.zip!.path) }

        let sent = try await keep(idA)
        box.record(.sent, for: idA)
        XCTAssertFalse(exists(sent), "sent by itself later")
        let deleted = try await keep(idA)
        box.remove(idA)
        XCTAssertFalse(exists(deleted), "deleted by the user")

        // The user is dragging it into an email while the report goes out by itself.
        let emailed = try await keep(idA)
        Feedback.openEmail(emailed, opener: quiet)
        box.record(.sent, for: idA)
        XCTAssertTrue(exists(emailed))
        let kept = try await keep(idB)
        Feedback.openEmail(kept, opener: quiet)
        box.remove(idB)
        XCTAssertFalse(exists(kept), "the user's own Delete takes it along")
    }

    func testADamagedZipNameDeletesNothingElse() throws {
        let zips = dir.appendingPathComponent("zips")
        let box = FeedbackOutbox(folder: dir.appendingPathComponent("Outbox"), zipFolder: zips)
        try FileManager.default.createDirectory(at: zips, withIntermediateDirectories: true)
        let other = dir.appendingPathComponent("Inkpad++-feedback-1.zip")
        try Data([1]).write(to: other)
        try box.keep(request: request(id: idA), id: idA, message: "Hi", zipName: "../Inkpad++-feedback-1.zip", after: .later(offline: true))
        box.remove(idA)
        XCTAssertTrue(FileManager.default.fileExists(atPath: other.path))
    }

    // MARK: - Sending through deliver

    func testAnUnsentReportIsKeptWithItsId() async throws {
        let box = outbox()
        var posted: Data?
        let outcome = await Feedback.deliver(message: "Offline", includeLogs: false, screenshot: nil, version: "1.1.9",
                                             openTabs: 0, folder: dir.appendingPathComponent("zips"), logDirectory: dir,
                                             opener: Feedback.Opener(openInChrome: { _ in XCTFail("opened by itself") }, reveal: { _ in }),
                                             upload: { posted = $0; return .later(offline: true) }, outbox: box)
        XCTAssertEqual(outcome.kind, .kept)
        XCTAssertEqual(outcome.message, FeedbackText.savedForLater)
        XCTAssertTrue(outcome.offersEmail)
        let id = try XCTUnwrap(try fields(posted)["id"])
        XCTAssertEqual(box.items().map(\.id), [id])
        XCTAssertEqual(try fields(box.requestForSending(id))["id"], id)
    }

    func testAFullOutboxSaysSoAndOffersEmail() async throws {
        let box = outbox()
        for n in 0..<5 {
            let id = String(repeating: "\(n)", count: 32)
            try box.keep(request: request(id: id), id: id, message: "\(n)", after: .later(offline: true))
        }
        let outcome = await Feedback.deliver(message: "One more", includeLogs: false, screenshot: nil, version: "1.1.9",
                                             openTabs: 0, folder: dir.appendingPathComponent("zips"), logDirectory: dir,
                                             opener: Feedback.Opener(openInChrome: { _ in }, reveal: { _ in }),
                                             upload: { _ in .later(offline: true) }, outbox: box)
        XCTAssertEqual(outcome.kind, .notKept)
        XCTAssertEqual(outcome.message, FeedbackText.notKept(full: true))
        XCTAssertTrue(outcome.offersEmail)
        XCTAssertEqual(box.items().count, 5, "nothing older is dropped")
    }

    func testARefusedReportIsNotKept() async throws {
        let box = outbox()
        let outcome = await Feedback.deliver(message: "Hi", includeLogs: false, screenshot: nil, version: "1.1.9",
                                             openTabs: 0, folder: dir.appendingPathComponent("zips"), logDirectory: dir,
                                             opener: Feedback.Opener(openInChrome: { _ in }, reveal: { _ in }),
                                             upload: { _ in .refused("too large") }, outbox: box)
        XCTAssertEqual(outcome.kind, .refused)
        XCTAssertEqual(box.items(), [])
    }

    // MARK: - The retrier

    /// A fake clock and network: timers and the network watch are recorded, not real.
    private final class Fake {
        var timers: [(seconds: TimeInterval, action: () -> Void, cancelled: Bool)] = []
        var watching = 0
        var networkCallback: ((Bool) -> Void)?
        var live: [Int] { timers.indices.filter { !timers[$0].cancelled } }
    }

    private func retrier(_ box: FeedbackOutbox, _ fake: Fake, upload: @escaping (Data) async -> FeedbackAnswer) -> FeedbackRetrier {
        let r = FeedbackRetrier(outbox: box, upload: upload,
                                after: { seconds, action in
                                    let index = fake.timers.count
                                    // A timer that fired is no longer live.
                                    fake.timers.append((seconds, { fake.timers[index].cancelled = true; action() }, false))
                                    return { fake.timers[index].cancelled = true }
                                },
                                onMain: { action in action() },  // Linux XCTest doesn't drain the main queue
                                watchNetwork: { callback in
                                    fake.watching += 1
                                    fake.networkCallback = callback
                                    return { fake.watching -= 1; fake.networkCallback = nil }
                                })
        r.now = { [unowned self] in self.clock }
        r.random = { $0.lowerBound }
        return r
    }

    /// Runs `action` and waits for the retrier's next change.
    private func waitForChange(_ r: FeedbackRetrier, _ action: () -> Void) async {
        let changed = expectation(description: "changed")
        r.onChange = { changed.fulfill() }
        action()
        await fulfillment(of: [changed], timeout: 5)
        r.onChange = {}
    }

    @MainActor func testNothingIsScheduledWhileNothingWaits() async throws {
        let fake = Fake()
        let r = retrier(outbox(), fake) { _ in XCTFail("nothing to send"); return .sent }
        r.start()
        XCTAssertEqual(fake.timers.count, 0)
        XCTAssertEqual(fake.watching, 0)
        XCTAssertFalse(r.hasTimer)
        XCTAssertFalse(r.isWatching)
    }

    @MainActor func testOfflineThenOnlineSendsOnceWithTheSameId() async throws {
        let box = outbox()
        try box.keep(request: request(id: idA), id: idA, message: "Hi", after: .later(offline: true))
        let fake = Fake()
        var online = false
        var ids: [String] = []
        let r = retrier(box, fake) { data in
            ids.append((try? self.fields(data)["id"]) ?? "?")
            return online ? .sent : .later(offline: true)
        }
        await waitForChange(r) { r.start() }  // app start: tried, no connection
        XCTAssertEqual(ids, [idA])
        XCTAssertEqual(fake.watching, 1, "watches the network while something waits")
        XCTAssertEqual(fake.live.count, 1)
        XCTAssertEqual(fake.timers.last?.seconds, 300, "the next step")

        online = true
        fake.networkCallback?(true)  // the network is back: a try after a random 5 to 60 s
        XCTAssertEqual(fake.timers.last?.seconds, 5)
        await waitForChange(r) { fake.timers.last?.action() }
        XCTAssertEqual(ids, [idA, idA])
        XCTAssertEqual(box.items(), [])
        XCTAssertEqual(fake.watching, 0, "nothing waits: the watch stops")
        XCTAssertEqual(fake.live.count, 0, "and no timer is left")
    }

    @MainActor func testTheNetworkTriesAtMostOnceInTenMinutesAndOnlyAfterNoConnection() async throws {
        let box = outbox()
        try box.keep(request: request(id: idA), id: idA, message: "Hi", after: .later(offline: false))
        let fake = Fake()
        let r = retrier(box, fake) { _ in .later(offline: true) }
        r.reschedule()
        let before = fake.timers.count
        r.networkChanged(online: true)
        XCTAssertEqual(fake.timers.count, before, "the last try reached a server: wait for the next step")

        box.record(.later(offline: true), for: idA)
        r.networkChanged(online: true)
        XCTAssertEqual(fake.timers.count, before + 1)
        clock += 60
        r.networkChanged(online: true)
        XCTAssertEqual(fake.timers.count, before + 1, "at most once in 10 minutes")
        clock += FeedbackRetrier.networkQuiet
        r.networkChanged(online: true)
        XCTAssertEqual(fake.timers.count, before + 2)
    }

    @MainActor func testNothingIsTriedWhileTheSystemSaysOffline() async throws {
        let box = outbox()
        try box.keep(request: request(id: idA), id: idA, message: "Hi", after: .later(offline: true))
        let fake = Fake()
        let r = retrier(box, fake) { _ in XCTFail("tried while offline"); return .sent }
        r.networkChanged(online: false)
        clock += 3600
        r.start()
        XCTAssertFalse(r.isRunning)
        XCTAssertEqual(box.items().count, 1)
        XCTAssertTrue(r.hasTimer, "still waiting for the next step")
    }

    /// A report whose file can't be read stops with the reason: left waiting it would be due again
    /// every second.
    @MainActor func testAnUnreadableReportStops() async throws {
        let box = outbox()
        try box.keep(request: request(id: idA), id: idA, message: "Hi", after: .later(offline: true))
        try Data("damaged".utf8).write(to: box.folder.appendingPathComponent("\(idA).request"))
        let fake = Fake()
        let r = retrier(box, fake) { _ in XCTFail("nothing to send"); return .sent }
        await waitForChange(r) { r.start() }
        XCTAssertEqual(box.items().first?.problem, FeedbackText.unreadable)
        XCTAssertFalse(r.hasTimer)
    }

    @MainActor func testSendNowAndDelete() async throws {
        let box = outbox()
        try box.keep(request: request(id: idA), id: idA, message: "A", after: .later(offline: true))
        try box.keep(request: request(id: idB), id: idB, message: "B", after: .later(offline: true))
        let fake = Fake()
        var sent: [String] = []
        let r = retrier(box, fake) { data in sent.append((try? self.fields(data)["id"]) ?? "?"); return .sent }
        await waitForChange(r) { r.sendNow(idB) }
        XCTAssertEqual(sent, [idB])
        XCTAssertEqual(box.items().map(\.id), [idA])
        let changed = expectation(description: "deleted")
        r.onChange = { changed.fulfill() }
        r.delete(idA)
        await fulfillment(of: [changed], timeout: 1)
        XCTAssertEqual(box.items(), [])
        XCTAssertEqual(fake.watching, 0)
    }
}
