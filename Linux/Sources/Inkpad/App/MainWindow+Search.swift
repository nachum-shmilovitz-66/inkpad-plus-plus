/// The Search menu on Linux (MAC-93): Find / Replace / Find in Files / Mark, Find Next and
/// Previous, incremental search, Go To, the Search results panel, token styles and bookmarks, with
/// upstream's Windows keys (Ctrl+F, Ctrl+H, F3, Ctrl+G, F2…), which Linux shares.
extension MainWindow {
    var marker: Marker? { activeDocument.map { Marker(editor: $0.view) } }

    func makeFindDialog() -> FindReplaceDialog {
        let dialog = FindReplaceDialog(parent: window) { [weak self] in self?.activeDocument?.view }
        dialog.documentsProvider = { [weak self] in
            guard let self else { return (nil, []) }
            return (self.activeDocument.map(self.searchDocument), self.documents.items.map(self.searchDocument))
        }
        dialog.resultsSink = { [weak self] in self?.showSearchResults($0) }
        dialog.confirm = { [weak self] text, detail, yes in
            self?.asker(text, detail, [("_Cancel", 0), ("_\(yes)", 1)], 0) == 1
        }
        dialog.chooseDirectory = { [weak self] current in self?.chooseFolder(current) }
        dialog.onRecord = { MacroRecorder.shared.record($0) }
        return dialog
    }

    func setUpSearch() {
        searchResults.onOpen = { [weak self] hit, index in self?.openSearchHit(hit, rangeIndex: index) }
        searchResults.onOpenPath = { [weak self] path in
            if FileManager.default.fileExists(atPath: path) { self?.open(URL(fileURLWithPath: path)) }
        }
        searchResults.onClose = { [weak self] in self?.setSearchResultsVisible(false) }
        gtk_widget_set_no_show_all(searchResults.widget, 1)
        gtk_widget_show_all(searchResults.widget)
        gtk_widget_hide(searchResults.widget)
        incrementalBar.editorProvider = { [weak self] in self?.activeDocument?.view }
    }

    /// What Find All searches: every tab, named by its file path or, untitled, by its tab name.
    func searchDocument(_ document: Document) -> SearchDocument {
        SearchDocument(editor: document.view, path: document.fileURL?.standardizedFileURL.path ?? document.displayName,
                       save: { [weak self, weak document] in
                           guard let self, let document else { return }
                           self.save(document)
                       })
    }

    var isSearchResultsVisible: Bool { isVisible(searchResults.widget) }

    func showSearchResults(_ block: SearchResultsBlock) {
        setSearchResultsVisible(true)
        searchResults.show(block)
        if block.hitCount > 0 { gtk_widget_grab_focus(searchResults.pane.widget) }
    }

    func setSearchResultsVisible(_ visible: Bool) {
        guard visible != isSearchResultsVisible else { return }
        setVisible(searchResults.widget, visible)
        if visible {
            // The documents keep about two thirds of the height, as upstream's docked panel leaves them.
            var allocation = GtkAllocation()
            gtk_widget_get_allocation(resultsSplit, &allocation)
            if allocation.height > 1 { gtk_paned_set_position(gcast(raw(resultsSplit)), Int32(Double(allocation.height) * 0.68)) }
        } else if let view = activeDocument?.view.widget {
            gtk_widget_grab_focus(view)
        }
    }

    /// Opens the hit's document (switching tab, or opening the file again) and selects the hit.
    func openSearchHit(_ hit: SearchResultHit, rangeIndex: Int) {
        let document: Document?
        if let index = documents.firstIndex(where: { ($0.fileURL?.standardizedFileURL.path ?? $0.displayName) == hit.path }) {
            select(index)
            document = documents.items[index]
        } else if hit.path.hasPrefix("/"), FileManager.default.fileExists(atPath: hit.path) {
            document = open(URL(fileURLWithPath: hit.path))
        } else {
            document = nil
        }
        guard let document, !hit.ranges.isEmpty else { beep(); return }
        let editor = document.view
        let length = editor.send(SCI_GETLENGTH)
        let range = hit.ranges[max(0, min(rangeIndex, hit.ranges.count - 1))]
        let start = min(range.lowerBound, length), end = min(range.upperBound, length)
        editor.send(SCI_ENSUREVISIBLE, editor.send(SCI_LINEFROMPOSITION, start))
        editor.send(SCI_GOTOPOS, end)
        editor.send(SCI_SETSEL, start, end)
        editor.send(SCI_SCROLLCARET)
    }

    func chooseFolder(_ current: String) -> String? {
        guard let chooser = gtk_file_chooser_native_new("Select a folder", gcast(raw(window)),
                                                        GTK_FILE_CHOOSER_ACTION_SELECT_FOLDER, "_Select", "_Cancel") else { return nil }
        defer { g_object_unref(UnsafeMutableRawPointer(chooser)) }
        if !current.isEmpty { _ = gtk_file_chooser_set_current_folder(chooser, current) }
        guard gtk_native_dialog_run(gcast(UnsafeMutableRawPointer(chooser))) == GTK_RESPONSE_ACCEPT.rawValue else { return nil }
        return takeString(gtk_file_chooser_get_filename(chooser))
    }

    private func styleIndicator(_ tag: Int) -> Int { tag < 5 ? MarkIndicator.styles[tag] : MarkIndicator.findMark }

    func buildSearchMenu(_ bar: Widget) {
        let menu = addMenu("_Search", to: bar)
        addItem("_Find…", to: menu, key: GDK_KEY_f, command: "showFindPanel:") { [weak self] in self?.findDialog.show(.find) }
        addItem("Find in Fi_les…", to: menu, key: GDK_KEY_f, shift: true, command: "showFindInFilesPanel:") { [weak self] in
            guard let self else { return }
            if self.findDialog.directory.isEmpty { self.findDialog.fillDirectoryFromActiveDocument() }
            self.findDialog.show(.findInFiles)
        }
        addItem("Find _Next", to: menu, key: GDK_KEY_F3, plain: true, command: "findNextMatch:") { [weak self] in
            self?.findDialog.findNext()
        }
        addItem("Find _Previous", to: menu, key: GDK_KEY_F3, shift: true, plain: true, command: "findPreviousMatch:") { [weak self] in
            self?.findDialog.findNext(reversed: true)
        }
        addItem("Select and Find Next", to: menu, key: GDK_KEY_F3, command: "selectAndFindNext:") { [weak self] in
            self?.findDialog.selectAndFindNext(reversed: false)
        }
        addItem("Select and Find Previous", to: menu, key: GDK_KEY_F3, shift: true, command: "selectAndFindPrevious:") { [weak self] in
            self?.findDialog.selectAndFindNext(reversed: true)
        }
        addItem("Use Selection for Find", to: menu, command: "useSelectionForFind:") { [weak self] in self?.findDialog.useSelectionForFind() }
        addSeparator(to: menu)
        addItem("_Replace…", to: menu, key: GDK_KEY_h, command: "showReplacePanel:") { [weak self] in self?.findDialog.show(.replace) }
        addItem("_Incremental Search", to: menu, key: GDK_KEY_i, alt: true, command: "showIncrementalSearch:") { [weak self] in
            self?.incrementalBar.open()
        }
        addItem("Search Results Window", to: menu, key: GDK_KEY_F7, plain: true, command: "toggleSearchResultsWindow:") { [weak self] in
            guard let self else { return }
            if self.isSearchResultsVisible && gtk_widget_has_focus(self.searchResults.pane.widget) != 0 {
                self.setSearchResultsVisible(false)
            } else {
                self.setSearchResultsVisible(true)
                gtk_widget_grab_focus(self.searchResults.pane.widget)
            }
        }
        addItem("Next Search Result", to: menu, key: GDK_KEY_F4, plain: true, command: "nextSearchResult:") { [weak self] in
            self?.searchResults.step(forward: true)
        }
        addItem("Previous Search Result", to: menu, key: GDK_KEY_F4, shift: true, plain: true, command: "previousSearchResult:") { [weak self] in
            self?.searchResults.step(forward: false)
        }
        addItem("_Go To…", to: menu, key: GDK_KEY_g, command: "showGoTo:") { [weak self] in self?.goToDialog.show() }
        addSeparator(to: menu)
        addItem("_Mark…", to: menu, key: GDK_KEY_m, command: "showMarkPanel:") { [weak self] in self?.findDialog.show(.mark) }

        let styles = ["Using 1st Style", "Using 2nd Style", "Using 3rd Style", "Using 4th Style", "Using 5th Style"]
        func styleMenu(_ title: String, _ command: String, _ entries: [String], _ action: @escaping (MainWindow, Int) -> Void) {
            let sub = addSubmenu(title, to: menu)
            for (tag, entry) in entries.enumerated() {
                addItem(entry, to: sub, command: command, tag: tag) { [weak self] in
                    guard let self else { return }
                    action(self, tag)
                }
            }
        }
        styleMenu("Style All Occurrences of Token", "styleAllOccurrences:", styles) { $0.marker?.styleAllOccurrences(style: $1) }
        styleMenu("Style One Token", "styleOneToken:", styles) { $0.marker?.styleOneToken(style: $1) }
        styleMenu("Clear Style", "clearStyle:", styles + ["Clear all Styles"]) {
            $1 < 5 ? $0.marker?.clearStyle(MarkIndicator.styles[$1]) : $0.marker?.clearAllStyles()
        }
        styleMenu("Jump Up", "jumpUp:", styles + ["Find Mark Style"]) {
            if $0.marker?.jump(to: $0.styleIndicator($1), down: false) != true { beep() }
        }
        styleMenu("Jump Down", "jumpDown:", styles + ["Find Mark Style"]) {
            if $0.marker?.jump(to: $0.styleIndicator($1), down: true) != true { beep() }
        }
        styleMenu("Copy Styled Text", "copyStyledText:", styles + ["All Styles", "Find Mark Style"]) {
            let indicators = $1 < 5 ? [MarkIndicator.styles[$1]] : ($1 == 5 ? MarkIndicator.styles : [MarkIndicator.findMark])
            if let text = $0.marker?.markedText(indicators) { Clipboard.copy(text) }
        }
        addSeparator(to: menu)
        let bookmark = addSubmenu("_Bookmark", to: menu)
        addItem("Toggle Bookmark", to: bookmark, key: GDK_KEY_F2, command: "toggleBookmark:") { [weak self] in self?.marker?.toggleBookmark() }
        addItem("Next Bookmark", to: bookmark, key: GDK_KEY_F2, plain: true, command: "nextBookmark:") { [weak self] in
            self?.marker?.gotoBookmark(next: true)
        }
        addItem("Previous Bookmark", to: bookmark, key: GDK_KEY_F2, shift: true, plain: true, command: "previousBookmark:") { [weak self] in
            self?.marker?.gotoBookmark(next: false)
        }
        addItem("Clear All Bookmarks", to: bookmark, command: "clearAllBookmarks:") { [weak self] in self?.marker?.clearAllBookmarks() }
        addItem("Cut Bookmarked Lines", to: bookmark, command: "cutBookmarkedLines:") { [weak self] in
            if let text = self?.marker?.cutBookmarkedLines() { Clipboard.copy(text) }
        }
        addItem("Copy Bookmarked Lines", to: bookmark, command: "copyBookmarkedLines:") { [weak self] in
            if let text = self?.marker?.bookmarkedLinesText() { Clipboard.copy(text) }
        }
        addItem("Paste to (Replace) Bookmarked Lines", to: bookmark, command: "pasteToBookmarkedLines:") { [weak self] in
            guard let text = Clipboard.text else { return }
            self?.marker?.replaceBookmarkedLines(with: text)
        }
        addItem("Remove Bookmarked Lines", to: bookmark, command: "removeBookmarkedLines:") { [weak self] in self?.marker?.removeBookmarkedLines() }
        addItem("Remove Non-Bookmarked Lines", to: bookmark, command: "removeUnbookmarkedLines:") { [weak self] in
            self?.marker?.removeUnbookmarkedLines()
        }
        addItem("Inverse Bookmark", to: bookmark, command: "inverseBookmarks:") { [weak self] in self?.marker?.inverseBookmarks() }
    }
}
