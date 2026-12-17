import UIKit

/// One of upstream's two views on iOS (MAC-105, as the Mac's EditorPane and Linux's
/// DocumentPane): a tab strip over its own documents, the active one's editor under it.
final class DocumentPane {
    var tabs = TabList<Document>()
    let tabStrip = TabStripView()
    let container = UIView()
    let editorHost = UIView()

    init() {
        for part in [tabStrip, editorHost] {
            part.translatesAutoresizingMaskIntoConstraints = false
            container.addSubview(part)
        }
        editorHost.clipsToBounds = true
        NSLayoutConstraint.activate([
            tabStrip.topAnchor.constraint(equalTo: container.topAnchor),
            tabStrip.leadingAnchor.constraint(equalTo: container.leadingAnchor),
            tabStrip.trailingAnchor.constraint(equalTo: container.trailingAnchor),
            editorHost.topAnchor.constraint(equalTo: tabStrip.bottomAnchor),
            editorHost.leadingAnchor.constraint(equalTo: container.leadingAnchor),
            editorHost.trailingAnchor.constraint(equalTo: container.trailingAnchor),
            editorHost.bottomAnchor.constraint(equalTo: container.bottomAnchor),
        ])
    }

    /// The active tab's editor in the host, in place of the one shown.
    func showActive() {
        for case let editor as ScintillaView in editorHost.subviews where editor !== tabs.active?.view { editor.removeFromSuperview() }
        guard let editor = tabs.active?.view, editor.superview !== editorHost else { return }
        editor.translatesAutoresizingMaskIntoConstraints = false
        editorHost.addSubview(editor)
        NSLayoutConstraint.activate([
            editor.topAnchor.constraint(equalTo: editorHost.topAnchor),
            editor.leadingAnchor.constraint(equalTo: editorHost.leadingAnchor),
            editor.trailingAnchor.constraint(equalTo: editorHost.trailingAnchor),
            editor.bottomAnchor.constraint(equalTo: editorHost.bottomAnchor),
        ])
    }
}

/// The split view on iOS (MAC-105): Move / Clone to Other View, Switch to Other View, the focus
/// following the tapped editor, synchronized scrolling. Side by side when the window is wide (an
/// iPad), one above the other when it is narrow (an iPhone). Behaves as the Mac's MAC-47.
extension EditorViewController {
    /// Every tab of both views, the main view's first.
    var allDocuments: [Document] { panes[0].tabs.items + panes[1].tabs.items }

    /// One entry per document: a clone is left out (its original stands for it).
    var openDocuments: [Document] { allDocuments.filter { !$0.isClone } }

    var isOtherViewVisible: Bool { !panes[1].tabs.isEmpty }

    func setUpViews() {
        editorArea.axis = .horizontal
        panesStack.distribution = .fillEqually
        panesStack.spacing = 1
        panesStack.backgroundColor = .separator  // the line between the two views
        rightDock.distribution = .fillEqually  // Document Map over Function List
        for dock in [leftDock, rightDock] {
            dock.axis = .vertical
            dock.spacing = 1
            dock.backgroundColor = .separator
            dock.isHidden = true
        }
        editorArea.addArrangedSubview(leftDock)
        editorArea.addArrangedSubview(panesStack)
        editorArea.addArrangedSubview(rightDock)
        editorArea.spacing = 1
        editorArea.backgroundColor = .separator
        for (index, pane) in panes.enumerated() {
            pane.container.backgroundColor = .systemBackground
            panesStack.addArrangedSubview(pane.container)
            pane.tabStrip.onSelect = { [weak self] tab in
                self?.activate(view: index)
                self?.select(tab)
            }
            pane.tabStrip.onClose = { [weak self, weak pane] tab in
                guard let self, let pane, pane.tabs.items.indices.contains(tab) else { return }
                self.close(pane.tabs[tab])
            }
            pane.tabStrip.onMove = { [weak self] from, to in
                self?.activate(view: index)
                self?.moveTab(from: from, to: to)
            }
            pane.tabStrip.menuForTab = { [weak self, weak pane] tab in self?.makeTabMenu(tab, in: pane) }
        }
        registerForTraitChanges([UITraitHorizontalSizeClass.self]) { (self: Self, _: UITraitCollection) in
            self.updateViewsLayout()
            self.panels.sizeClassDidChange()
        }
    }

    /// The other view shows while it has documents: beside the main one in a wide window, under
    /// it in a narrow one.
    func updateViewsLayout() {
        panesStack.axis = traitCollection.horizontalSizeClass == .regular ? .horizontal : .vertical
        panes[1].container.isHidden = panes[1].tabs.isEmpty
    }

    func locate(_ document: Document) -> (view: Int, index: Int)? {
        for (view, pane) in panes.enumerated() {
            if let index = pane.tabs.firstIndex(where: { $0 === document }) { return (view, index) }
        }
        return nil
    }

    /// Gives `view` the focus (its active document becomes the active one).
    func activate(view: Int) {
        guard view != activeView, !panes[view].tabs.isEmpty else { return }
        activeView = view
        incrementalBar.resetCount()
        refresh()
    }

    /// Selects `document` in its view and gives that view the focus.
    func focus(_ document: Document) {
        guard let (view, index) = locate(document) else { return }
        activate(view: view)
        select(index)
    }

    /// A tap in the other view's editor moves the focus there.
    func editorDidGainFocus(_ document: Document) {
        guard let (view, _) = locate(document), view != activeView, panes[view].tabs.active === document else { return }
        activate(view: view)
    }

    /// An empty main view takes the other view's documents, so the main view is never the empty
    /// one; with no other view the main view has the focus.
    func normalizeViews() {
        if panes[0].tabs.isEmpty && !panes[1].tabs.isEmpty {
            panes[0].tabs = panes[1].tabs
            panes[1].tabs = TabList()
        }
        if panes[1].tabs.isEmpty { activeView = 0 }
    }

    // MARK: - Commands

    /// View › Move to Other View. A document the other view already shows (a clone) just closes
    /// here and is focused there.
    func moveToOtherView() {
        let document = self.document
        if let twin = document.twin {
            close(document, force: true)
            focus(twin)
            return
        }
        guard let index = tabs.activeIndex else { return }
        // The last tab of the only view: there is no other view to leave it alone in.
        if tabs.count == 1 && activeView == 0 && panes[1].tabs.isEmpty { return }
        let target = 1 - activeView
        tabs.remove(at: index)
        document.view.removeFromSuperview()
        activeView = target
        tabs.append(document)
        normalizeViews()
        showActiveDocument()
        saveSession()
    }

    /// View › Clone to Other View: the document in the other view too, on the same text.
    func cloneToOtherView() {
        let document = self.document
        if let twin = document.twin { focus(twin); return }
        let clone = clone(document, toView: 1 - activeView)
        clone.restoreViewport(caretPosition: document.caretPosition, firstVisibleLine: document.firstVisibleLine)
        showActiveDocument()
        saveSession()
    }

    @discardableResult
    func clone(_ document: Document, toView view: Int) -> Document {
        let clone = Document(cloneOf: document, frame: document.view.bounds)
        add(clone, toView: view)
        return clone
    }

    /// upstream's "Switch to another view": the other view's document takes the focus.
    func switchToOtherView() {
        guard isOtherViewVisible else { findPanel.beep(); return }
        let wasEditing = document.view.isFirstResponder
        activate(view: 1 - activeView)
        if wasEditing { document.view.focus() }
    }

    func toggleSyncVerticalScrolling() {
        scrollSync.vertical.toggle()
        if scrollSync.vertical, let main = panes[0].tabs.active?.view, let other = panes[1].tabs.active?.view {
            scrollSync.lineOffset = other.send(SCI_GETFIRSTVISIBLELINE) - main.send(SCI_GETFIRSTVISIBLELINE)
        }
    }

    func toggleSyncHorizontalScrolling() {
        scrollSync.horizontal.toggle()
        if scrollSync.horizontal, let main = panes[0].tabs.active?.view, let other = panes[1].tabs.active?.view {
            scrollSync.xOffset = other.send(SCI_GETXOFFSET) - main.send(SCI_GETXOFFSET)
        }
    }

    /// The focused view scrolled: the other view follows, keeping the offset taken when the
    /// option was turned on.
    func syncScroll() {
        guard scrollSync.isOn, !isSyncingScroll, let from = panes[activeView].tabs.active?.view,
              let to = panes[1 - activeView].tabs.active?.view else { return }
        isSyncingScroll = true
        defer { isSyncingScroll = false }
        let target = scrollSync.target(fromView: activeView, line: from.send(SCI_GETFIRSTVISIBLELINE), x: from.send(SCI_GETXOFFSET))
        if scrollSync.vertical { to.send(SCI_SETFIRSTVISIBLELINE, target.line) }
        if scrollSync.horizontal { to.send(SCI_SETXOFFSET, target.x) }
    }
}
