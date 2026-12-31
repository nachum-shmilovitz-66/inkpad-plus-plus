import UIKit

/// Text that was not saved survives the app being closed (#17). iOS ends apps in the background
/// without a word, so the modified documents' text is kept in an UnsavedStore while the user works
/// and when the app leaves the screen, and comes back as unsaved tabs at the next start.
extension EditorViewController {
    /// Brings the kept documents up to date. `ifDue`: the timer's call, which leaves some time between
    /// two writes of a large text, so typing in it stays smooth.
    func keepUnsaved(ifDue: Bool = false) {
        guard let unsavedStore, !isRestoring, pendingRestore == nil else { return }
        var list: [UnsavedDocument] = []
        var documents: [String: Document] = [:]
        for (view, pane) in panes.enumerated() {
            // A clone's original stands for both: they share the text.
            for (position, document) in pane.tabs.items.enumerated() where !document.isClone && document.isModified && !document.isTable {
                list.append(UnsavedDocument(id: document.unsavedID, path: document.fileURL?.standardizedFileURL.path,
                                            untitledNumber: document.untitledNumber, encoding: document.format.encoding.statusName,
                                            lineEnding: document.lineEnding.rawValue, language: document.language.name,
                                            caretPosition: document.caretPosition, firstVisibleLine: document.firstVisibleLine,
                                            view: view, position: position, isActive: pane.tabs.activeIndex == position,
                                            hasFocus: view == activeView, disk: document.diskSnapshot))
                documents[document.unsavedID] = document
            }
        }
        let stale = documents.filter { $0.value.isUnsavedTextStale || !unsavedStore.holdsText($0.key) }
        guard !stale.isEmpty || list != keptUnsaved else { return }
        let start = Date()
        if ifDue && start < nextKeep { return }
        let saved = unsavedStore.save(list) { stale[$0]?.view.utf8Bytes() }
        nextKeep = Date().addingTimeInterval(saved ? Date().timeIntervalSince(start) * 20 : 30)
        guard saved else { return }
        stale.values.forEach { $0.isUnsavedTextStale = false }
        keptUnsaved = list
    }

    /// Puts the kept documents back: into the tab the session reopened for their file, or as a tab of
    /// their own where they were.
    func restoreUnsaved(_ kept: [(document: UnsavedDocument, text: Data)]) {
        guard !kept.isEmpty else { return }
        isRestoring = true
        defer { isRestoring = false }
        let errorPresenter = self.errorPresenter
        self.errorPresenter = { _, _ in }
        defer { self.errorPresenter = errorPresenter }
        let untouched = allDocuments.filter(\.isPristineUntitled)
        var actives = panes.map(\.tabs.active)
        var focused = activeView
        for (entry, text) in kept.sorted(by: { ($0.document.view, $0.document.position) < ($1.document.view, $1.document.position) }) {
            let view = entry.view == 1 ? 1 : 0
            let target: Document
            if let path = entry.path {
                let url = FileBookmarks.shared.url(forPath: path)
                if let shown = openDocuments.first(where: { $0.fileURL?.standardizedFileURL.path == url.standardizedFileURL.path }) {
                    target = shown
                } else {
                    // The file is gone or can't be read now: its text is still the user's.
                    target = Document(untitledNumber: takeUntitledNumber())
                    target.adoptUnreadableFile(url)
                    place(target, view: view, position: entry.position)
                }
            } else {
                target = Document(untitledNumber: entry.untitledNumber)
                reserveUntitledNumber(entry.untitledNumber)
                place(target, view: view, position: entry.position)
            }
            target.restoreUnsaved(text, from: entry)
            target.twin?.adoptDocumentState(from: target)
            if entry.isActive {
                actives[view] = target
                if entry.hasFocus { focused = view }
            }
        }
        // The "new 1" every start begins with, now that there is something to show.
        for document in untouched where allDocuments.count > 1 && document.isPristineUntitled {
            guard let (view, index) = locate(document) else { continue }
            panes[view].tabs.remove(at: index)
            document.view.removeFromSuperview()
            document.close()
        }
        normalizeViews()
        for document in actives.compactMap({ $0 }) {
            guard let (view, index) = locate(document) else { continue }
            panes[view].tabs.select(index)
        }
        activeView = focused == 1 && !panes[1].tabs.isEmpty ? 1 : 0
        showActiveDocument()
    }

    private func place(_ document: Document, view: Int, position: Int) {
        add(document, toView: view)
        panes[view].tabs.move(from: panes[view].tabs.count - 1, to: position)
    }

    // MARK: - Starting

    /// Exists while the last files are being reopened, so a start that ended there is recognized.
    private var restoringMarker: URL? { sessionURL?.deletingLastPathComponent().appendingPathComponent("restoring") }

    /// Reopens what the last run left. When the app was closed while doing that, it asks first
    /// (askAboutRestoring), so one bad file can't keep it from starting.
    func restoreLastRun() {
        guard let sessionURL, let restoringMarker else { return }
        let state = SessionStore.load(from: sessionURL), kept = unsavedStore?.load() ?? []
        guard state?.documents.isEmpty == false || state?.subDocuments.isEmpty == false || !kept.isEmpty else { return }
        if FileManager.default.fileExists(atPath: restoringMarker.path) {
            pendingRestore = (state, kept)
        } else {
            reopen(state, kept)
        }
    }

    private func reopen(_ state: SessionState?, _ kept: [(document: UnsavedDocument, text: Data)]) {
        if let restoringMarker { try? Data().write(to: restoringMarker) }
        if let state { restore(state) }
        restoreUnsaved(kept)
    }

    /// The reopened files have been on screen for a moment, or the app leaves the screen in order.
    func finishRestoring() {
        guard pendingRestore == nil, let restoringMarker else { return }
        try? FileManager.default.removeItem(at: restoringMarker)
    }

    func askAboutRestoring() {
        guard let (state, kept) = pendingRestore, !isAskingAboutRestoring else { return }
        isAskingAboutRestoring = true
        let unsaved = kept.isEmpty ? "" : " If you don't, the text you had not saved goes into the folder \"\(Self.recoveredFolderName)\" of \(AppName.display) in Files."
        asker("Open your last files again?", "\(AppName.display) closed while it was opening them.\(unsaved)", ["Open", "Don't Open"]) { [weak self] choice in
            guard let self else { return }
            self.isAskingAboutRestoring = false
            if choice != 0 {
                do { try self.recover(kept) } catch {
                    // Still pending: nothing overwrites the kept text in this run.
                    self.errorPresenter("The unsaved text could not be copied.", error.localizedDescription)
                    return
                }
            }
            self.pendingRestore = nil
            if choice == 0 { self.reopen(state, kept) } else { self.finishRestoring() }
            self.saveSession()
        }
    }

    static let recoveredFolderName = "Recovered"

    private func recover(_ kept: [(document: UnsavedDocument, text: Data)]) throws {
        guard !kept.isEmpty else { return }
        let folder = AppEnvironment.documentsDirectory.appendingPathComponent(Self.recoveredFolderName)
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        for (document, text) in kept {
            let name = document.path.map { ($0 as NSString).lastPathComponent } ?? "new \(document.untitledNumber).txt"
            try text.write(to: Document.unusedURL(for: name, in: folder), options: .atomic)
        }
    }

    // MARK: - Files from other apps

    /// Opens a file another app or Files hands over. One that came as a copy lies in Documents/Inbox,
    /// where the app may read and delete but not write, so it moves into the app's folder first.
    func openReceived(_ url: URL, documents: URL = AppEnvironment.documentsDirectory) {
        let inbox = documents.appendingPathComponent("Inbox").standardizedFileURL.path
        guard url.deletingLastPathComponent().standardizedFileURL.path == inbox else { open(url); return }
        let target = Document.unusedURL(for: url.lastPathComponent, in: documents)
        do {
            try FileManager.default.moveItem(at: url, to: target)
            open(target)
        } catch {
            open(url)
        }
    }
}
