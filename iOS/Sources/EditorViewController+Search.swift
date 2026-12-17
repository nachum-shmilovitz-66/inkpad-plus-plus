import UIKit

/// The Search menu on iOS (MAC-102): Find / Replace / Find in Files / Mark, Find Next and
/// Previous, Select and Find, incremental search, the Search results panel, Go To, token styles
/// and bookmarks, with upstream's keys (⌘ for Ctrl, ⌘F / ⌥⌘F / ⇧⌘F / ⇧⌘M, ⌘G / ⇧⌘G, F2 / F4 / F7).
extension EditorViewController {
    func makeFindPanel() -> FindReplacePanel {
        let panel = FindReplacePanel(editorProvider: { [weak self] in self?.document.view })
        panel.documentsProvider = { [weak self] in
            guard let self else { return (nil, []) }
            return (self.searchDocument(self.document), self.tabs.items.map(self.searchDocument))
        }
        panel.resultsSink = { [weak self] in self?.showSearchResults($0) }
        panel.presenter = { [weak self] controller in
            guard let self else { return }
            (self.presentedViewController ?? self).present(controller, animated: true)
        }
        panel.chooseDirectory = { [weak self] in self?.showFolderPicker() }
        panel.ask = { [weak self] title, detail, yes, answer in
            self?.asker(title, detail, ["Cancel", yes]) { answer($0 == 1) }
        }
        return panel
    }

    func setUpSearch() {
        searchResults.onOpen = { [weak self] hit, index in self?.openSearchHit(hit, rangeIndex: index) }
        searchResults.onOpenPath = { [weak self] path in
            guard let self else { return }
            let url = FileBookmarks.shared.url(forPath: path)
            if FileManager.default.fileExists(atPath: url.path) { self.open(url) }
        }
        searchResults.onClose = { [weak self] in self?.setSearchResultsVisible(false) }
        searchResults.view.isHidden = true
        searchResults.view.heightAnchor.constraint(equalToConstant: traitCollection.userInterfaceIdiom == .pad ? 260 : 200).isActive = true
        incrementalBar.editorProvider = { [weak self] in self?.document.view }
        bottomDock.axis = .vertical
        bottomDock.addArrangedSubview(incrementalBar)
        bottomDock.addArrangedSubview(searchResults.view)
    }

    /// What Find All searches: every tab, named by its file path or, untitled, by its tab name.
    func searchDocument(_ document: Document) -> SearchDocument {
        SearchDocument(editor: document.view, path: document.fileURL?.standardizedFileURL.path ?? document.displayName,
                       save: { [weak self, weak document] in
                           guard let self, let document else { return }
                           self.save(document)
                       })
    }

    var isSearchResultsVisible: Bool { !searchResults.view.isHidden }

    func showSearchResults(_ block: SearchResultsBlock) {
        setSearchResultsVisible(true)
        searchResults.show(block)
    }

    func setSearchResultsVisible(_ visible: Bool) {
        guard visible != isSearchResultsVisible else { return }
        searchResults.view.isHidden = !visible
        if !visible && searchResults.pane.isFirstResponder { document.view.focus() }
    }

    /// Opens the hit's document (switching tab, or opening the file again) and selects the hit.
    func openSearchHit(_ hit: SearchResultHit, rangeIndex: Int) {
        let target: Document?
        if let index = tabs.firstIndex(where: { ($0.fileURL?.standardizedFileURL.path ?? $0.displayName) == hit.path }) {
            select(index)
            target = tabs[index]
        } else if hit.path.hasPrefix("/") {
            let url = FileBookmarks.shared.url(forPath: hit.path)
            target = FileManager.default.fileExists(atPath: url.path) ? open(url) : nil
        } else {
            target = nil
        }
        guard let target, !hit.ranges.isEmpty else { findPanel.beep(); return }
        let editor = target.view
        let length = editor.send(SCI_GETLENGTH)
        let range = hit.ranges[max(0, min(rangeIndex, hit.ranges.count - 1))]
        let start = min(range.lowerBound, length), end = min(range.upperBound, length)
        editor.send(SCI_ENSUREVISIBLE, editor.send(SCI_LINEFROMPOSITION, start))
        editor.send(SCI_GOTOPOS, end)
        editor.send(SCI_SETSEL, start, end)
        editor.send(SCI_SCROLLCARET)
    }

    func showFind(_ tab: FindReplaceCore.Tab) {
        if tab == .findInFiles && findPanel.directory.isEmpty { findPanel.fillDirectoryFromActiveDocument() }
        findPanel.show(tab)
    }

    // MARK: - Go To

    /// Search › Go To…: a line, or a byte offset, with where the caret is and the largest value.
    func showGoTo() {
        let editor = document.view
        let message = "You are on line \(GoTo.current(editor, mode: .line)) of \(GoTo.maximum(editor, mode: .line)), "
            + "offset \(GoTo.current(editor, mode: .offset)) of \(GoTo.maximum(editor, mode: .offset))."
        let alert = UIAlertController(title: "Go To", message: message, preferredStyle: .alert)
        alert.addTextField { field in
            field.keyboardType = .numberPad
            field.placeholder = "Line or offset"
        }
        for (title, mode) in [("Go to Line", GoTo.Mode.line), ("Go to Offset", .offset)] {
            alert.addAction(UIAlertAction(title: title, style: .default) { [weak self, weak alert] _ in
                guard let self, let value = GoTo.parse(alert?.textFields?.first?.text ?? "") else { return }
                GoTo.go(self.document.view, mode: mode, to: value)
            })
        }
        alert.addAction(UIAlertAction(title: "Cancel", style: .cancel))
        (presentedViewController ?? self).present(alert, animated: true)
    }

    // MARK: - Menu

    var marker: Marker { Marker(editor: document.view) }

    private func styleIndicator(_ tag: Int) -> Int { tag < 5 ? MarkIndicator.styles[tag] : MarkIndicator.findMark }

    func makeSearchMenu() -> UIMenu {
        let styles = ["Using 1st Style", "Using 2nd Style", "Using 3rd Style", "Using 4th Style", "Using 5th Style"]
        func styleMenu(_ title: String, _ entries: [String], _ action: @escaping (EditorViewController, Int) -> Void) -> UIMenu {
            UIMenu(title: title, children: entries.enumerated().map { tag, entry in
                UIAction(title: entry) { [weak self] _ in if let self { action(self, tag) } }
            })
        }
        func item(_ title: String, _ image: String? = nil, _ action: @escaping (EditorViewController) -> Void) -> UIAction {
            UIAction(title: title, image: image.flatMap { UIImage(systemName: $0) }) { [weak self] _ in if let self { action(self) } }
        }
        let find = UIMenu(options: .displayInline, children: [
            item("Find…", "magnifyingglass") { $0.showFind(.find) },
            item("Find in Files…", "doc.text.magnifyingglass") { $0.showFind(.findInFiles) },
            item("Find Next", "chevron.down") { $0.findPanel.findNext() },
            item("Find Previous", "chevron.up") { $0.findPanel.findNext(reversed: true) },
            item("Select and Find Next") { $0.findPanel.selectAndFindNext(reversed: false) },
            item("Select and Find Previous") { $0.findPanel.selectAndFindNext(reversed: true) },
            item("Use Selection for Find") { $0.findPanel.useSelectionForFind() },
        ])
        let replace = UIMenu(options: .displayInline, children: [
            item("Replace…", "arrow.left.arrow.right") { $0.showFind(.replace) },
            item("Incremental Search", "text.magnifyingglass") { $0.incrementalBar.open() },
            UIAction(title: "Search Results Window", image: UIImage(systemName: "list.bullet.rectangle"),
                     state: isSearchResultsVisible ? .on : .off) { [weak self] _ in
                guard let self else { return }
                self.setSearchResultsVisible(!self.isSearchResultsVisible)
            },
            item("Next Search Result") { $0.searchResults.step(forward: true) },
            item("Previous Search Result") { $0.searchResults.step(forward: false) },
            item("Go To…", "arrow.right.to.line") { $0.showGoTo() },
        ])
        let mark = UIMenu(options: .displayInline, children: [
            item("Mark…", "highlighter") { $0.showFind(.mark) },
            styleMenu("Style All Occurrences of Token", styles) { $0.marker.styleAllOccurrences(style: $1) },
            styleMenu("Style One Token", styles) { $0.marker.styleOneToken(style: $1) },
            styleMenu("Clear Style", styles + ["Clear all Styles"]) {
                $1 < 5 ? $0.marker.clearStyle(MarkIndicator.styles[$1]) : $0.marker.clearAllStyles()
            },
            styleMenu("Jump Up", styles + ["Find Mark Style"]) {
                if !$0.marker.jump(to: $0.styleIndicator($1), down: false) { $0.findPanel.beep() }
            },
            styleMenu("Jump Down", styles + ["Find Mark Style"]) {
                if !$0.marker.jump(to: $0.styleIndicator($1), down: true) { $0.findPanel.beep() }
            },
            styleMenu("Copy Styled Text", styles + ["All Styles", "Find Mark Style"]) {
                let indicators = $1 < 5 ? [MarkIndicator.styles[$1]] : ($1 == 5 ? MarkIndicator.styles : [MarkIndicator.findMark])
                if let text = $0.marker.markedText(indicators) { AppEnvironment.pasteboard.string = text }
            },
        ])
        let bookmark = UIMenu(title: "Bookmark", image: UIImage(systemName: "bookmark"), children: [
            item("Toggle Bookmark") { $0.marker.toggleBookmark() },
            item("Next Bookmark") { _ = $0.marker.gotoBookmark(next: true) },
            item("Previous Bookmark") { _ = $0.marker.gotoBookmark(next: false) },
            item("Clear All Bookmarks") { $0.marker.clearAllBookmarks() },
            item("Cut Bookmarked Lines") { AppEnvironment.pasteboard.string = $0.marker.cutBookmarkedLines() },
            item("Copy Bookmarked Lines") { AppEnvironment.pasteboard.string = $0.marker.bookmarkedLinesText() },
            item("Paste to (Replace) Bookmarked Lines") {
                guard let text = AppEnvironment.pasteboard.string else { return }
                $0.marker.replaceBookmarkedLines(with: text)
            },
            item("Remove Bookmarked Lines") { $0.marker.removeBookmarkedLines() },
            item("Remove Non-Bookmarked Lines") { $0.marker.removeUnbookmarkedLines() },
            item("Inverse Bookmark") { $0.marker.inverseBookmarks() },
        ])
        return UIMenu(title: "Search", children: [find, replace, mark, UIMenu(options: .displayInline, children: [bookmark])])
    }

    // MARK: - Keys

    var searchKeyCommands: [(title: String, input: String, modifiers: UIKeyModifierFlags, action: Selector)] {
        [
            ("Find…", "f", .command, #selector(findCommand)),
            ("Replace…", "f", [.command, .alternate], #selector(replaceCommand)),
            ("Find in Files…", "f", [.command, .shift], #selector(findInFilesCommand)),
            ("Mark…", "m", [.command, .shift], #selector(markCommand)),
            ("Find Next", "g", .command, #selector(findNextCommand)),
            ("Find Previous", "g", [.command, .shift], #selector(findPreviousCommand)),
            ("Use Selection for Find", "e", .command, #selector(useSelectionCommand)),
            ("Incremental Search", "i", [.command, .alternate], #selector(incrementalCommand)),
            ("Go To…", "l", .command, #selector(goToCommand)),
            ("Toggle Bookmark", UIKeyCommand.f2, .command, #selector(toggleBookmarkCommand)),
            ("Next Bookmark", UIKeyCommand.f2, [], #selector(nextBookmarkCommand)),
            ("Previous Bookmark", UIKeyCommand.f2, .shift, #selector(previousBookmarkCommand)),
            ("Next Search Result", UIKeyCommand.f4, [], #selector(nextResultCommand)),
            ("Previous Search Result", UIKeyCommand.f4, .shift, #selector(previousResultCommand)),
            ("Search Results Window", UIKeyCommand.f7, [], #selector(searchResultsCommand)),
        ]
    }

    @objc func findCommand() { showFind(.find) }
    @objc func replaceCommand() { showFind(.replace) }
    @objc func findInFilesCommand() { showFind(.findInFiles) }
    @objc func markCommand() { showFind(.mark) }
    @objc func findNextCommand() { findPanel.findNext() }
    @objc func findPreviousCommand() { findPanel.findNext(reversed: true) }
    @objc func useSelectionCommand() { findPanel.useSelectionForFind() }
    @objc func incrementalCommand() { incrementalBar.open() }
    @objc func goToCommand() { showGoTo() }
    @objc func toggleBookmarkCommand() { marker.toggleBookmark() }
    @objc func nextBookmarkCommand() { _ = marker.gotoBookmark(next: true) }
    @objc func previousBookmarkCommand() { _ = marker.gotoBookmark(next: false) }
    @objc func nextResultCommand() { searchResults.step(forward: true) }
    @objc func previousResultCommand() { searchResults.step(forward: false) }
    /// F7: shows the panel and gives it focus; again while it has focus, hides it.
    @objc func searchResultsCommand() {
        if isSearchResultsVisible && searchResults.pane.isFirstResponder {
            setSearchResultsVisible(false)
        } else {
            setSearchResultsVisible(true)
            searchResults.pane.focus()
        }
    }
}
