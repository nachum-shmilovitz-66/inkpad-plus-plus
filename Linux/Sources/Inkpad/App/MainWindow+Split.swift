/// One of upstream's two views (MAC-96, as the Mac's EditorPane): a notebook over its documents.
final class DocumentPane {
    let notebook = gtk_notebook_new()!
    var documents = TabList<Document>()

    init() {
        gtk_notebook_set_scrollable(gcast(raw(notebook)), 1)
        gtk_notebook_set_show_border(gcast(raw(notebook)), 0)
    }
}

/// The split view (MAC-96): Move / Clone to Other View, Switch to Other View, the focus following
/// the clicked editor, synchronized scrolling. Behaves as the Mac's MAC-47.
extension MainWindow {
    /// Every tab of both views, the main view's first.
    var allDocuments: [Document] { panes[0].documents.items + panes[1].documents.items }

    /// One entry per document: a clone is left out (its original stands for it).
    var openDocuments: [Document] { allDocuments.filter { !$0.isClone } }

    var isOtherViewVisible: Bool { !panes[1].documents.isEmpty }

    func locate(_ document: Document) -> (view: Int, index: Int)? {
        for (view, pane) in panes.enumerated() {
            if let index = pane.documents.firstIndex(where: { $0 === document }) { return (view, index) }
        }
        return nil
    }

    /// Selects `document` in its view and gives that view the focus.
    func focus(_ document: Document) {
        guard let (view, index) = locate(document) else { return }
        activeView = view
        select(index)
    }

    /// A click in the other view's editor moves the focus there.
    func editorDidGainFocus(_ document: Document) {
        guard let (view, _) = locate(document), view != activeView, panes[view].documents.active === document else { return }
        activeView = view
        incrementalBar.resetCount()
        refresh()
    }

    /// The other view shows only while it has documents; an empty main view takes the other
    /// view's documents, so the main view is never the empty one.
    func normalizeViews() {
        if panes[0].documents.isEmpty && !panes[1].documents.isEmpty {
            for document in panes[1].documents.items { movePage(document, from: panes[1], to: panes[0]) }
            panes[0].documents = panes[1].documents
            panes[1].documents = TabList()
            gtk_notebook_set_current_page(gcast(raw(panes[0].notebook)), Int32(panes[0].documents.activeIndex ?? 0))
        }
        if panes[1].documents.isEmpty { activeView = 0 }
        let show = !panes[1].documents.isEmpty
        guard show != isVisible(panes[1].notebook) else { return }
        setVisible(panes[1].notebook, show)
        if show {
            let width = gtk_widget_get_allocated_width(editorSplit)
            gtk_paned_set_position(gcast(raw(editorSplit)), (width > 1 ? width : 800) / 2)
        }
    }

    /// Moves a document's editor between the views' notebooks (the editor itself is kept).
    private func movePage(_ document: Document, from: DocumentPane, to: DocumentPane) {
        let page = document.view.widget
        let number = gtk_notebook_page_num(gcast(raw(from.notebook)), page)
        guard number >= 0 else { return }
        g_object_ref(raw(page))
        gtk_notebook_remove_page(gcast(raw(from.notebook)), number)
        appendPage(document, to: to)
        g_object_unref(raw(page))
    }

    // MARK: - Commands

    /// View › Move/Clone Current Document › Move to Other View. A document the other view already
    /// shows (a clone) just closes here and is focused there.
    func moveToOtherView() {
        guard let document = activeDocument, let index = documents.activeIndex else { return }
        if let twin = document.twin {
            close(document, force: true)
            focus(twin)
            return
        }
        let source = panes[activeView], target = 1 - activeView
        source.documents.remove(at: index)
        movePage(document, from: source, to: panes[target])
        activeView = target
        let newIndex = documents.append(document)
        if source.documents.isEmpty == false {
            gtk_notebook_set_current_page(gcast(raw(source.notebook)), Int32(source.documents.activeIndex ?? 0))
        }
        normalizeViews()
        select(locate(document)?.index ?? newIndex)
        incrementalBar.resetCount()
        saveSession()
    }

    /// View › Move/Clone Current Document › Clone to Other View.
    func cloneToOtherView() {
        guard let document = activeDocument else { return }
        if let twin = document.twin { focus(twin); return }
        guard !document.isMonitoring else { beep(); return }  // a monitored document is not cloned
        let clone = clone(document, toView: 1 - activeView)
        clone.restoreViewport(caretPosition: document.caretPosition, firstVisibleLine: document.firstVisibleLine)
        saveSession()
    }

    @discardableResult
    func clone(_ document: Document, toView view: Int) -> Document {
        let clone = Document(cloneOf: document)
        add(clone, toView: view)
        return clone
    }

    /// upstream's "Switch to another view": the other view's document takes the focus.
    func switchToOtherView() {
        guard isOtherViewVisible else { beep(); return }
        activeView = 1 - activeView
        select(documents.activeIndex ?? 0)
        incrementalBar.resetCount()
    }

    func toggleSyncVerticalScrolling() {
        scrollSync.vertical.toggle()
        if scrollSync.vertical, let main = panes[0].documents.active?.view, let other = panes[1].documents.active?.view {
            scrollSync.lineOffset = other.send(SCI_GETFIRSTVISIBLELINE) - main.send(SCI_GETFIRSTVISIBLELINE)
        }
    }

    func toggleSyncHorizontalScrolling() {
        scrollSync.horizontal.toggle()
        if scrollSync.horizontal, let main = panes[0].documents.active?.view, let other = panes[1].documents.active?.view {
            scrollSync.xOffset = other.send(SCI_GETXOFFSET) - main.send(SCI_GETXOFFSET)
        }
    }

    /// The focused view scrolled: the other view follows, keeping the offset taken when the
    /// option was turned on.
    func syncScroll() {
        guard scrollSync.isOn, !isSyncingScroll, let from = panes[activeView].documents.active?.view,
              let to = panes[1 - activeView].documents.active?.view else { return }
        isSyncingScroll = true
        defer { isSyncingScroll = false }
        let target = scrollSync.target(fromView: activeView, line: from.send(SCI_GETFIRSTVISIBLELINE), x: from.send(SCI_GETXOFFSET))
        if scrollSync.vertical { to.send(SCI_SETFIRSTVISIBLELINE, target.line) }
        if scrollSync.horizontal { to.send(SCI_SETXOFFSET, target.x) }
    }

    func buildSplitItems(_ menu: Widget) {
        gtk_menu_shell_append(gcast(raw(menu)), gtk_separator_menu_item_new())
        addItem("_Move to Other View", to: menu, command: "moveToOtherView:") { [weak self] in self?.moveToOtherView() }
        addItem("_Clone to Other View", to: menu, command: "cloneToOtherView:") { [weak self] in self?.cloneToOtherView() }
        addItem("Switch to _Other View", to: menu, command: "switchToOtherView:") { [weak self] in self?.switchToOtherView() }
        addItem("Synchronize _Vertical Scrolling", to: menu, command: "toggleSyncVerticalScrolling:", check: true) { [weak self] in
            self?.toggleSyncVerticalScrolling()
        }
        addItem("Synchronize _Horizontal Scrolling", to: menu, command: "toggleSyncHorizontalScrolling:", check: true) { [weak self] in
            self?.toggleSyncHorizontalScrolling()
        }
    }

    func syncSplitChecks(_ set: (String, Bool) -> Void) {
        set("toggleSyncVerticalScrolling:#0", scrollSync.vertical)
        set("toggleSyncHorizontalScrolling:#0", scrollSync.horizontal)
    }

    /// The tab's context menu, as the Mac's: Close, Move / Clone to Other View, Copy path / name.
    func tabMenuTitles(for document: Document) -> [String] {
        var titles = ["Close", "-", "Move to Other View", "Clone to Other View"]
        if document.fileURL != nil { titles += ["-", "Copy Full File Path", "Copy File Name"] }
        return titles
    }

    func performTabMenu(_ title: String, on document: Document) {
        focus(document)
        switch title {
        case "Close": close(document)
        case "Move to Other View": moveToOtherView()
        case "Clone to Other View": cloneToOtherView()
        case "Copy Full File Path": document.fileURL.map { Clipboard.copy($0.path) }
        case "Copy File Name": document.fileURL.map { Clipboard.copy($0.lastPathComponent) }
        default: break
        }
    }

    func popUpTabMenu(for document: Document) {
        let menu = gtk_menu_new()!
        for title in tabMenuTitles(for: document) {
            if title == "-" {
                gtk_menu_shell_append(gcast(raw(menu)), gtk_separator_menu_item_new())
                continue
            }
            let item = gtk_menu_item_new_with_label(title)!
            onSignal(raw(item), "activate") { [weak self, weak document] in
                guard let self, let document else { return }
                self.performTabMenu(title, on: document)
            }
            gtk_menu_shell_append(gcast(raw(menu)), item)
        }
        gtk_widget_show_all(menu)
        gtk_menu_popup_at_pointer(gcast(raw(menu)), nil)
    }
}
