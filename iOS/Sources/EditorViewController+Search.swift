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

    func makeSearchMenu() -> UIMenu {
        func action(_ name: String, tag: Int = 0, _ image: String? = nil, on: Bool? = nil) -> UIAction {
            menuAction(AppCommand.id(name, tag), image: image, on: on)
        }
        func styleMenu(_ title: String, _ name: String, count: Int) -> UIMenu {
            UIMenu(title: title, children: (0..<count).map { action(name, tag: $0) })
        }
        let find = UIMenu(options: .displayInline, children: [
            action("showFindPanel:", "magnifyingglass"), action("showFindInFilesPanel:", "doc.text.magnifyingglass"),
            action("findNextMatch:", "chevron.down"), action("findPreviousMatch:", "chevron.up"), action("selectAndFindNext:"),
            action("selectAndFindPrevious:"), action("useSelectionForFind:"),
        ])
        let replace = UIMenu(options: .displayInline, children: [
            action("showReplacePanel:", "arrow.left.arrow.right"), action("showIncrementalSearch:", "text.magnifyingglass"),
            action("toggleSearchResultsWindow:", "list.bullet.rectangle", on: isSearchResultsVisible),
            action("nextSearchResult:"), action("previousSearchResult:"), action("showGoTo:", "arrow.right.to.line"),
        ])
        let mark = UIMenu(options: .displayInline, children: [
            action("showMarkPanel:", "highlighter"),
            styleMenu("Style All Occurrences of Token", "styleAllOccurrences:", count: 5),
            styleMenu("Style One Token", "styleOneToken:", count: 5),
            styleMenu("Clear Style", "clearStyle:", count: 6),
            styleMenu("Jump Up", "jumpUp:", count: 6),
            styleMenu("Jump Down", "jumpDown:", count: 6),
            styleMenu("Copy Styled Text", "copyStyledText:", count: 7),
        ])
        let bookmark = UIMenu(title: "Bookmark", image: UIImage(systemName: "bookmark"), children: [
            "toggleBookmark:", "nextBookmark:", "previousBookmark:", "clearAllBookmarks:", "cutBookmarkedLines:", "copyBookmarkedLines:",
            "pasteToBookmarkedLines:", "removeBookmarkedLines:", "removeUnbookmarkedLines:", "inverseBookmarks:",
        ].map { action($0) })
        return UIMenu(title: "Search", children: [find, replace, mark, UIMenu(options: .displayInline, children: [bookmark])])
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
