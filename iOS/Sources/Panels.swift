import UIKit

/// The docked panels on iOS (MAC-105): Folder as Workspace, Document Map and Function List, as
/// upstream's. In a wide window (an iPad) the workspace docks on the left and the other two on
/// the right, as on the Mac; in a narrow one (an iPhone) the workspace and the Function List dock
/// under the editor, like the Search results, and the Document Map stays a slim column on the
/// right. The logic underneath is shared (FunctionListParser, FunctionTree, WorkspaceNode).
final class Panels {
    enum Kind: String, CaseIterable { case workspace, documentMap, functionList }

    unowned let controller: EditorViewController
    let functionList = FunctionListPanel()
    let documentMap = DocumentMapPanel()
    let workspace: WorkspacePanel
    private(set) var visible: [Kind] = []
    static let workspaceVisibleKey = "WorkspaceVisible"  // the Mac's and Linux's key
    private let defaults: UserDefaults

    init(controller: EditorViewController, defaults: UserDefaults = AppEnvironment.defaults) {
        self.controller = controller
        self.defaults = defaults
        workspace = WorkspacePanel(model: WorkspaceModel(defaults: defaults))
        functionList.dock.onClose = { [weak self] in self?.setVisible(.functionList, false) }
        documentMap.dock.onClose = { [weak self] in self?.setVisible(.documentMap, false) }
        workspace.dock.onClose = { [weak self] in self?.setVisible(.workspace, false) }
        functionList.onJump = { [weak self] in self?.jumpToFunction($0) }
        functionList.onReload = { [weak self] in self?.reloadFunctionList() }
        workspace.onOpenFile = { [weak controller] url in controller?.open(url) }
        workspace.onFindInFiles = { [weak controller] folder in
            guard let controller else { return }
            controller.findPanel.useDirectory(folder)
            controller.showFind(.findInFiles)
        }
        workspace.onAddFolder = { [weak controller] in controller?.showWorkspaceFolderPicker() }
        workspace.currentFile = { [weak controller] in controller?.document.fileURL }
    }

    func isVisible(_ kind: Kind) -> Bool { visible.contains(kind) }

    func toggle(_ kind: Kind) { setVisible(kind, !isVisible(kind)) }

    func setVisible(_ kind: Kind, _ show: Bool) {
        if show && !isVisible(kind) {
            visible.append(kind)
        } else if !show {
            visible.removeAll { $0 == kind }
        }
        if kind == .workspace { defaults.set(show, forKey: Self.workspaceVisibleKey) }
        place()
        if show {
            if kind == .functionList { reloadFunctionList() }
            if kind == .documentMap { documentMap.attach(to: controller.document.view, language: controller.document.language) }
            if kind == .workspace { workspace.reload() }
        } else if kind == .documentMap {
            documentMap.attach(to: nil, language: nil)
        }
    }

    /// The workspace comes back at launch when it was open, as upstream.
    func restoreVisibility() {
        if defaults.bool(forKey: Self.workspaceVisibleKey) && !workspace.model.roots.isEmpty { setVisible(.workspace, true) }
    }

    var isWide: Bool { controller.traitCollection.horizontalSizeClass == .regular }

    func panel(_ kind: Kind) -> DockPanelView {
        switch kind {
        case .workspace: return workspace.dock
        case .documentMap: return documentMap.dock
        case .functionList: return functionList.dock
        }
    }

    /// Where each panel docks, for the window's width.
    func dock(for kind: Kind) -> UIStackView {
        switch kind {
        case .workspace: return isWide ? controller.leftDock : controller.bottomDock
        case .functionList: return isWide ? controller.rightDock : controller.bottomDock
        case .documentMap: return controller.rightDock
        }
    }

    /// Puts the visible panels in their docks (in upstream's order) and hides empty side docks.
    func place() {
        guard controller.isViewLoaded else { return }
        for kind in Kind.allCases {
            let view = panel(kind)
            guard isVisible(kind) else { view.removeFromSuperview(); continue }
            let dock = dock(for: kind)
            view.placement = dock === controller.bottomDock ? .bottom : kind == .documentMap ? (isWide ? .side : .slim) : .side
            if view.superview !== dock {
                view.removeFromSuperview()
                // Under the editor, panels go above the Search results; on the right, the map is first.
                if dock === controller.bottomDock {
                    dock.insertArrangedSubview(view, at: 0)
                } else if kind == .functionList, dock.arrangedSubviews.contains(documentMap.dock) {
                    dock.addArrangedSubview(view)
                } else {
                    dock.insertArrangedSubview(view, at: kind == .documentMap ? 0 : dock.arrangedSubviews.count)
                }
            }
        }
        for side in [controller.leftDock, controller.rightDock] { side.isHidden = side.arrangedSubviews.isEmpty }
        // The map's band follows the editor once the layout has settled.
        if isVisible(.documentMap) { DispatchQueue.main.async { [weak self] in self?.documentMap.sync() } }
    }

    func sizeClassDidChange() { place() }

    // MARK: - Following the active document

    /// After a tab switch, an edit or a caret move: the panels show the active document.
    func refresh() {
        guard !visible.isEmpty, let document = controller.tabs.active else { return }
        if isVisible(.functionList) {
            if functionList.model.parsedEditor !== document.view || functionList.model.parsedLanguage != document.language.name {
                reloadFunctionList()
            } else {
                markFunction()
            }
        }
        if isVisible(.documentMap) {
            if documentMap.editor !== document.view {
                documentMap.attach(to: document.view, language: document.language)
            } else {
                documentMap.sync()
            }
        }
    }

    func applyTheme() {
        if isVisible(.documentMap) { documentMap.attach(to: controller.document.view, language: controller.document.language) }
    }

    // MARK: - Function List

    func reloadFunctionList() {
        let document = controller.document
        functionList.model.reload(editor: document.view, language: document.language.name, fileName: document.displayName)
        functionList.reloadTable()
        markFunction()
    }

    private func markFunction() {
        let editor = controller.document.view
        functionList.mark(caretLine: editor.send(SCI_LINEFROMPOSITION, editor.send(SCI_GETCURRENTPOS)))
    }

    /// The caret at the function's name, its line centred (upstream's scrollPosToCenter).
    func jumpToFunction(_ position: Int) {
        let editor = controller.document.view
        let line = editor.send(SCI_LINEFROMPOSITION, position)
        editor.send(SCI_ENSUREVISIBLE, line)
        editor.send(SCI_GOTOPOS, position)
        editor.send(SCI_SETFIRSTVISIBLELINE, max(editor.send(SCI_VISIBLEFROMDOCLINE, line) - editor.send(SCI_LINESONSCREEN) / 2, 0))
    }
}

// MARK: - Dock panel

/// A docked panel: a title bar (title, the panel's tools, a close button) over its content.
final class DockPanelView: UIView {
    enum Placement { case side, slim, bottom }

    let titleLabel = UILabel()
    private let tools = UIStackView()
    let content = UIView()
    var onClose: (() -> Void)?
    private lazy var width = widthAnchor.constraint(equalToConstant: 260)
    private lazy var height = heightAnchor.constraint(equalToConstant: 220)
    var placement: Placement = .side {
        didSet { applyPlacement() }
    }

    init(title: String) {
        super.init(frame: .zero)
        backgroundColor = .systemBackground
        titleLabel.text = title
        titleLabel.font = .preferredFont(forTextStyle: .footnote)
        titleLabel.adjustsFontForContentSizeCategory = true
        titleLabel.setContentHuggingPriority(.defaultLow, for: .horizontal)
        titleLabel.setContentCompressionResistancePriority(.defaultLow, for: .horizontal)
        let close = UIButton(type: .system, primaryAction: UIAction(image: UIImage(systemName: "xmark")) { [weak self] _ in self?.onClose?() })
        close.accessibilityLabel = "Close \(title)"
        tools.spacing = 10
        let header = UIStackView(arrangedSubviews: [titleLabel, tools, close])
        header.spacing = 10
        header.isLayoutMarginsRelativeArrangement = true
        header.directionalLayoutMargins = NSDirectionalEdgeInsets(top: 4, leading: 8, bottom: 4, trailing: 8)
        header.backgroundColor = .secondarySystemBackground
        let stack = UIStackView(arrangedSubviews: [header, content])
        stack.axis = .vertical
        stack.translatesAutoresizingMaskIntoConstraints = false
        addSubview(stack)
        NSLayoutConstraint.activate([
            stack.topAnchor.constraint(equalTo: topAnchor),
            stack.bottomAnchor.constraint(equalTo: bottomAnchor),
            stack.leadingAnchor.constraint(equalTo: leadingAnchor),
            stack.trailingAnchor.constraint(equalTo: trailingAnchor),
        ])
        applyPlacement()
    }

    required init?(coder: NSCoder) { fatalError("not used") }

    func addTool(_ symbol: String, _ label: String, menu: UIMenu? = nil, action: (() -> Void)? = nil) {
        let button = UIButton(type: .system)
        button.setImage(UIImage(systemName: symbol), for: .normal)
        button.accessibilityLabel = label
        if let menu {
            button.menu = menu
            button.showsMenuAsPrimaryAction = true
        } else if let action {
            button.addAction(UIAction { _ in action() }, for: .primaryActionTriggered)
        }
        tools.addArrangedSubview(button)
    }

    /// A side panel is 260 points wide; the slim map 72; a bottom panel 220 points high.
    private func applyPlacement() {
        width.constant = placement == .slim ? 72 : 260
        width.isActive = placement != .bottom
        height.isActive = placement == .bottom
        tools.isHidden = placement == .slim
        titleLabel.isHidden = placement == .slim
    }
}

// MARK: - Function List

/// upstream's Function List, its logic headless: the document's functions (and classes) from the
/// shared parser as rows, a filter, sorting, classes folding, the caret's function marked.
final class FunctionListModel {
    struct Row: Equatable {
        var title: String
        var level: Int
        /// The name's position in the document; -1 for the root and a class without one.
        var position: Int
        var isLeaf: Bool
        /// The root or a class: tapping it folds its functions.
        var isGroup: Bool { !isLeaf }
    }

    private(set) var tree: FunctionTree?
    private(set) weak var parsedEditor: ScintillaView?
    private(set) var parsedLanguage: String?
    var filter = "" { didSet { rebuild() } }
    var sortAlphabetically = false { didSet { rebuild() } }
    /// What is shown, after filtering and sorting.
    private(set) var shown: FunctionTree?
    private(set) var rows: [Row] = []
    /// Folded groups, by title ("" for the root).
    private var folded: Set<String> = []

    /// No function matches the filter: the search box turns red, as upstream's does.
    var hasNoMatch: Bool { !filter.isEmpty && shown?.items.isEmpty == true }

    func reload(editor: ScintillaView?, language: String, fileName: String) {
        parsedEditor = editor
        parsedLanguage = language
        guard let editor, let definition = FunctionParserDefinition.forLanguage(language) else {
            tree = nil
            rebuild()
            return
        }
        let targetStart = editor.send(SCI_GETTARGETSTART), targetEnd = editor.send(SCI_GETTARGETEND)
        let flags = editor.send(SCI_GETSEARCHFLAGS)
        let entries = FunctionListParser(editor: editor, definition: definition).parse()
        editor.send(SCI_SETTARGETRANGE, targetStart, targetEnd)
        editor.send(SCI_SETSEARCHFLAGS, flags)
        tree = FunctionTree(root: fileName, entries: entries)
        rebuild()
    }

    func toggleFold(_ row: Row) {
        guard row.isGroup else { return }
        let key = row.level == 0 ? "" : row.title
        if folded.contains(key) { folded.remove(key) } else { folded.insert(key) }
        rebuild()
    }

    func isFolded(_ row: Row) -> Bool { row.isGroup && folded.contains(row.level == 0 ? "" : row.title) }

    private func rebuild() {
        rows = []
        guard var shown = tree else { self.shown = nil; return }
        if !filter.isEmpty { shown = shown.filtered(filter) }
        shown = shown.sorted(alphabetically: sortAlphabetically)
        self.shown = shown
        rows.append(Row(title: shown.root, level: 0, position: -1, isLeaf: false))
        guard !folded.contains("") else { return }
        for item in shown.items {
            switch item {
            case .leaf(let e):
                rows.append(Row(title: e.name, level: 1, position: e.position, isLeaf: true))
            case .node(let n):
                rows.append(Row(title: n.name, level: 1, position: n.position, isLeaf: false))
                // While filtering the list is flat, so nothing folds then.
                if filter.isEmpty && folded.contains(n.name) { continue }
                for leaf in n.leaves { rows.append(Row(title: leaf.name, level: 2, position: leaf.position, isLeaf: true)) }
            }
        }
    }

    /// The row to select for the caret's line: the last function starting at or above it
    /// (upstream's markEntry), its class when that is folded, else the root.
    func markedRow(caretLine: Int) -> Int? {
        guard let editor = parsedEditor, let shown else { return nil }
        var best: (line: Int, entry: FunctionEntry)?
        for entry in shown.leaves where entry.position >= 0 {
            let line = editor.send(SCI_LINEFROMPOSITION, entry.position)
            if line <= caretLine, best == nil || line > best!.line { best = (line, entry) }
        }
        guard let best else { return rows.isEmpty ? nil : 0 }
        if let index = rows.firstIndex(where: { $0.isLeaf && $0.position == best.entry.position && $0.title == best.entry.name }) { return index }
        if let index = rows.firstIndex(where: { $0.isGroup && $0.level == 1 && $0.title == best.entry.className }) { return index }
        return 0
    }
}

final class FunctionListPanel: NSObject, UITableViewDataSource, UITableViewDelegate, UISearchBarDelegate {
    let dock = DockPanelView(title: "Function List")
    let model = FunctionListModel()
    let table = UITableView(frame: .zero, style: .plain)
    let searchBar = UISearchBar()
    var onJump: ((Int) -> Void)?

    override init() {
        super.init()
        searchBar.searchBarStyle = .minimal
        searchBar.placeholder = "Search"
        searchBar.autocapitalizationType = .none
        searchBar.autocorrectionType = .no
        searchBar.delegate = self
        table.dataSource = self
        table.delegate = self
        table.estimatedRowHeight = 32
        table.rowHeight = UITableView.automaticDimension
        table.register(UITableViewCell.self, forCellReuseIdentifier: "row")
        let stack = UIStackView(arrangedSubviews: [searchBar, table])
        stack.axis = .vertical
        stack.translatesAutoresizingMaskIntoConstraints = false
        dock.content.addSubview(stack)
        NSLayoutConstraint.activate([
            stack.topAnchor.constraint(equalTo: dock.content.topAnchor),
            stack.bottomAnchor.constraint(equalTo: dock.content.bottomAnchor),
            stack.leadingAnchor.constraint(equalTo: dock.content.leadingAnchor),
            stack.trailingAnchor.constraint(equalTo: dock.content.trailingAnchor),
        ])
        dock.addTool("arrow.up.arrow.down", "Sort") { [weak self] in self?.toggleSort() }
        dock.addTool("arrow.clockwise", "Reload") { [weak self] in self?.onReload?() }
    }

    /// The Reload button; the coordinator sets it.
    var onReload: (() -> Void)?

    func toggleSort() {
        model.sortAlphabetically.toggle()
        reloadTable()
    }

    func reloadTable() {
        table.reloadData()
        searchBar.searchTextField.textColor = model.hasNoMatch ? .systemRed : .label
    }

    func mark(caretLine: Int) {
        guard let row = model.markedRow(caretLine: caretLine), row < table.numberOfRows(inSection: 0) else { return }
        let path = IndexPath(row: row, section: 0)
        if table.indexPathForSelectedRow != path { table.selectRow(at: path, animated: false, scrollPosition: .none) }
    }

    func searchBar(_ searchBar: UISearchBar, textDidChange searchText: String) {
        model.filter = searchText
        reloadTable()
    }

    func searchBarSearchButtonClicked(_ searchBar: UISearchBar) { searchBar.resignFirstResponder() }

    func tableView(_ tableView: UITableView, numberOfRowsInSection section: Int) -> Int { model.rows.count }

    func tableView(_ tableView: UITableView, cellForRowAt indexPath: IndexPath) -> UITableViewCell {
        let cell = tableView.dequeueReusableCell(withIdentifier: "row", for: indexPath)
        let row = model.rows[indexPath.row]
        var content = cell.defaultContentConfiguration()
        content.text = row.title
        content.textProperties.font = .preferredFont(forTextStyle: row.isLeaf ? .subheadline : .headline)
        content.textProperties.numberOfLines = 1
        content.directionalLayoutMargins = NSDirectionalEdgeInsets(top: 5, leading: 4, bottom: 5, trailing: 4)
        let symbol = row.level == 0 ? "doc.text" : row.isLeaf ? "function" : (model.isFolded(row) ? "chevron.right" : "chevron.down")
        content.image = UIImage(systemName: symbol)
        content.imageProperties.maximumSize = CGSize(width: 14, height: 14)
        cell.indentationLevel = row.level
        cell.indentationWidth = 12
        cell.contentConfiguration = content
        return cell
    }

    func tableView(_ tableView: UITableView, didSelectRowAt indexPath: IndexPath) {
        activate(model.rows[indexPath.row])
    }

    /// A function jumps the editor to it; the root or a class folds.
    func activate(_ row: FunctionListModel.Row) {
        if row.isLeaf, row.position >= 0 {
            onJump?(row.position)
        } else {
            model.toggleFold(row)
            reloadTable()
        }
    }
}

// MARK: - Document Map

/// upstream's Document Map: the document in a second, tiny editor sharing its text, with the
/// visible part outlined; a tap or a drag scrolls the editor there.
final class DocumentMapPanel: NSObject {
    let dock = DockPanelView(title: "Document Map")
    let map = ScintillaView(frame: CGRect(x: 0, y: 0, width: 160, height: 400))
    let band = UIView()
    private(set) weak var editor: ScintillaView?
    private var attachedDocument = 0
    private(set) var bandFrame: (top: CGFloat, height: CGFloat) = (0, 0)

    override init() {
        super.init()
        map.showsKeyboard = false
        map.isUserInteractionEnabled = false
        map.translatesAutoresizingMaskIntoConstraints = false
        band.isUserInteractionEnabled = false
        band.layer.borderWidth = 1
        let surface = UIView()
        surface.translatesAutoresizingMaskIntoConstraints = false
        for part in [map, surface] { dock.content.addSubview(part) }
        surface.addSubview(band)
        for part in [map, surface] {
            NSLayoutConstraint.activate([
                part.topAnchor.constraint(equalTo: dock.content.topAnchor),
                part.bottomAnchor.constraint(equalTo: dock.content.bottomAnchor),
                part.leadingAnchor.constraint(equalTo: dock.content.leadingAnchor),
                part.trailingAnchor.constraint(equalTo: dock.content.trailingAnchor),
            ])
        }
        surface.addGestureRecognizer(UITapGestureRecognizer(target: self, action: #selector(moved(_:))))
        surface.addGestureRecognizer(UIPanGestureRecognizer(target: self, action: #selector(moved(_:))))
        configureMap()
        setColour(0x0080FF)
    }

    private func configureMap() {
        map.send(SCI_SETZOOM, -10)  // upstream's map zoom
        for margin in 0..<5 { map.send(SCI_SETMARGINWIDTHN, margin, 0) }
        map.send(SCI_SETCARETSTYLE, Int(CARETSTYLE_INVISIBLE))
        map.send(SCI_SETCARETLINEVISIBLE, 0)
        map.send(SCI_SETHSCROLLBAR, 0)
        map.send(SCI_SETVSCROLLBAR, 0)
    }

    /// The band's colour: the theme's "Document map" style (BGR), orange by default.
    private func setColour(_ bgr: Int) {
        let colour = UIColor(red: CGFloat(bgr & 0xFF) / 255, green: CGFloat((bgr >> 8) & 0xFF) / 255, blue: CGFloat((bgr >> 16) & 0xFF) / 255, alpha: 1)
        band.backgroundColor = colour.withAlphaComponent(0.25)
        band.layer.borderColor = colour.withAlphaComponent(0.6).cgColor
    }

    func attach(to editor: ScintillaView?, language: LanguageInfo?) {
        self.editor = editor
        guard let editor, let language else {
            if attachedDocument != 0 { map.send(SCI_SETDOCPOINTER, 0, 0) }
            attachedDocument = 0
            bandFrame = (0, 0)
            band.isHidden = true
            return
        }
        let document = editor.send(SCI_GETDOCPOINTER)
        if document != attachedDocument {
            map.send(SCI_SETDOCPOINTER, 0, document)
            attachedDocument = document
        }
        EditorStyler.apply(language: language, theme: ThemeManager.shared.current, to: map)
        configureMap()
        setColour(ThemeManager.shared.current.global("Document map").flatMap { $0.foreground } ?? 0x0080FF)
        sync()
    }

    /// The outlined band follows the editor's visible lines.
    func sync() {
        guard let editor else { return }
        map.send(SCI_SETWRAPMODE, editor.send(SCI_GETWRAPMODE))
        let size = editor.bounds.size
        let higher = editor.send(SCI_POSITIONFROMLINE, editor.send(SCI_DOCLINEFROMVISIBLE, editor.send(SCI_GETFIRSTVISIBLELINE)))
        let lower = editor.send(SCI_POSITIONFROMPOINT, max(Int(size.width), 1), max(Int(size.height), 1))
        map.send(SCI_GOTOPOS, higher)
        map.send(SCI_GOTOPOS, lower)
        let mapLineHeight = CGFloat(max(map.send(SCI_TEXTHEIGHT, 0), 1))
        let top = CGFloat(map.send(SCI_POINTYFROMPOSITION, 0, higher))
        let editorLines = CGFloat(max(editor.send(SCI_LINESONSCREEN), 1))
        bandFrame = (top, max(mapLineHeight * editorLines, 2))
        band.isHidden = false
        band.frame = CGRect(x: 0, y: bandFrame.top, width: dock.content.bounds.width, height: bandFrame.height)
    }

    @objc private func moved(_ gesture: UIGestureRecognizer) {
        moveEditor(toMapY: gesture.location(in: gesture.view).y)
    }

    /// The editor scrolls so the tapped line is in its middle.
    func moveEditor(toMapY y: CGFloat) {
        guard let editor else { return }
        let position = map.send(SCI_POSITIONFROMPOINT, 0, Int(y))
        let line = map.send(SCI_VISIBLEFROMDOCLINE, map.send(SCI_LINEFROMPOSITION, position))
        editor.send(SCI_SETFIRSTVISIBLELINE, max(line - editor.send(SCI_LINESONSCREEN) / 2, 0))
        sync()
    }
}

// MARK: - Folder as Workspace

/// upstream's Folder as Workspace, its logic headless: root folders chosen in Files (kept
/// security-scoped and bookmarked, so they come back after a relaunch) as a lazy tree of the
/// shared WorkspaceNode, flattened into rows as folders open.
final class WorkspaceModel {
    struct Row {
        let node: WorkspaceNode
        let level: Int
    }

    static let rootsKey = "WorkspaceFolders"  // the Mac's and Linux's key: the same setting
    private(set) var roots: [WorkspaceNode] = []
    private(set) var rows: [Row] = []
    private var expanded: Set<String> = []
    private var scoped: [URL] = []
    private let defaults: UserDefaults
    private let bookmarks: FileBookmarks
    /// Copy Path / Copy File Name; tests replace it.
    var copy: (String) -> Void = { AppEnvironment.pasteboard.string = $0 }

    init(defaults: UserDefaults = AppEnvironment.defaults, bookmarks: FileBookmarks = .shared) {
        self.defaults = defaults
        self.bookmarks = bookmarks
        let stored = defaults.stringArray(forKey: Self.rootsKey) ?? []
        var paths = stored
        for (index, path) in stored.enumerated() {
            let url = bookmarks.url(forPath: path)
            if url.startAccessingSecurityScopedResource() { scoped.append(url) }
            var isDirectory: ObjCBool = false
            if FileManager.default.fileExists(atPath: url.path, isDirectory: &isDirectory), isDirectory.boolValue {
                let root = WorkspaceNode(url: url.standardizedFileURL, isDirectory: true, parent: nil)
                roots.append(root)
                expanded.insert(root.url.path)
                if root.url.path != path {  // the folder has a new place
                    bookmarks.remember(url)
                    paths[index] = root.url.path
                }
            }
        }
        if paths != stored { defaults.set(paths, forKey: Self.rootsKey) }
        rebuild()
    }

    deinit { scoped.forEach { $0.stopAccessingSecurityScopedResource() } }

    func add(_ folders: [URL]) {
        for folder in folders where !roots.contains(where: { $0.url.standardizedFileURL == folder.standardizedFileURL }) {
            if folder.startAccessingSecurityScopedResource() { scoped.append(folder) }
            bookmarks.remember(folder)
            let root = WorkspaceNode(url: folder.standardizedFileURL, isDirectory: true, parent: nil)
            roots.append(root)
            expanded.insert(root.url.path)
        }
        save()
        rebuild()
    }

    func remove(_ root: WorkspaceNode) {
        roots.removeAll { $0 === root }
        save()
        rebuild()
    }

    func removeAll() {
        roots.removeAll()
        save()
        rebuild()
    }

    private func save() { defaults.set(roots.map(\.url.path), forKey: Self.rootsKey) }

    func isExpanded(_ node: WorkspaceNode) -> Bool { node.isDirectory && expanded.contains(node.url.path) }

    func toggle(_ node: WorkspaceNode) {
        guard node.isDirectory else { return }
        if expanded.contains(node.url.path) { expanded.remove(node.url.path) } else { expanded.insert(node.url.path) }
        rebuild()
    }

    func collapseAll() {
        expanded = []
        rebuild()
    }

    /// Reads every folder again (the tree's Refresh).
    func refresh() {
        func reload(_ node: WorkspaceNode) {
            guard node.isDirectory else { return }
            node.reload()
            if expanded.contains(node.url.path) { node.children.forEach(reload) }
        }
        roots.forEach(reload)
        rebuild()
    }

    private func rebuild() {
        rows = []
        func add(_ node: WorkspaceNode, level: Int) {
            rows.append(Row(node: node, level: level))
            if isExpanded(node) { node.children.forEach { add($0, level: level + 1) } }
        }
        roots.forEach { add($0, level: 0) }
    }

    /// Locate current file: opens the folders down to `file` and gives its row.
    func locate(_ file: URL?) -> Int? {
        guard let file = file?.standardizedFileURL else { return nil }
        for root in roots where file.path.hasPrefix(root.url.path + "/") {
            var node = root
            for part in file.path.dropFirst(root.url.path.count + 1).split(separator: "/").map(String.init) {
                expanded.insert(node.url.path)
                guard let next = node.children.first(where: { $0.name == part }) else { rebuild(); return nil }
                node = next
            }
            rebuild()
            return rows.firstIndex { $0.node === node }
        }
        return nil
    }

    /// upstream's context menus of a root, a folder and a file (the ones iOS can do).
    func menuTitles(for node: WorkspaceNode) -> [String] {
        var titles: [String] = []
        if node.isRoot {
            titles += ["Remove", "Remove All", "-"]
        } else if !node.isDirectory {
            titles += ["Open", "-"]
        }
        titles += ["Copy Path", "Copy File Name"]
        if node.isDirectory { titles.append("Find in Files…") }
        return titles
    }
}

final class WorkspacePanel: NSObject, UITableViewDataSource, UITableViewDelegate {
    let dock = DockPanelView(title: "Folder as Workspace")
    let model: WorkspaceModel
    let table = UITableView(frame: .zero, style: .plain)
    var onOpenFile: ((URL) -> Void)?
    var onFindInFiles: ((URL) -> Void)?
    var onAddFolder: (() -> Void)?
    var currentFile: () -> URL? = { nil }

    init(model: WorkspaceModel) {
        self.model = model
        super.init()
        table.dataSource = self
        table.delegate = self
        table.estimatedRowHeight = 32
        table.rowHeight = UITableView.automaticDimension
        table.register(UITableViewCell.self, forCellReuseIdentifier: "row")
        table.translatesAutoresizingMaskIntoConstraints = false
        dock.content.addSubview(table)
        NSLayoutConstraint.activate([
            table.topAnchor.constraint(equalTo: dock.content.topAnchor),
            table.bottomAnchor.constraint(equalTo: dock.content.bottomAnchor),
            table.leadingAnchor.constraint(equalTo: dock.content.leadingAnchor),
            table.trailingAnchor.constraint(equalTo: dock.content.trailingAnchor),
        ])
        dock.addTool("folder.badge.plus", "Add Folder") { [weak self] in self?.onAddFolder?() }
        dock.addTool("location", "Locate Current File") { [weak self] in self?.locateCurrentFile() }
        dock.addTool("arrow.up.left.and.arrow.down.right", "Collapse All") { [weak self] in
            self?.model.collapseAll()
            self?.table.reloadData()
        }
    }

    func reload() { table.reloadData() }

    @discardableResult
    func locateCurrentFile() -> Bool {
        guard let row = model.locate(currentFile()) else { return false }
        table.reloadData()
        table.selectRow(at: IndexPath(row: row, section: 0), animated: false, scrollPosition: .middle)
        return true
    }

    func perform(_ title: String, on node: WorkspaceNode) {
        switch title {
        case "Remove": model.remove(node)
        case "Remove All": model.removeAll()
        case "Open": onOpenFile?(node.url)
        case "Copy Path": model.copy(node.url.path)
        case "Copy File Name": model.copy(node.name)
        case "Find in Files…": onFindInFiles?(node.url)
        default: break
        }
        table.reloadData()
    }

    /// A folder opens or closes; a file opens in a tab.
    func activate(_ row: WorkspaceModel.Row) {
        if row.node.isDirectory {
            model.toggle(row.node)
            table.reloadData()
        } else {
            onOpenFile?(row.node.url)
        }
    }

    func tableView(_ tableView: UITableView, numberOfRowsInSection section: Int) -> Int { model.rows.count }

    func tableView(_ tableView: UITableView, cellForRowAt indexPath: IndexPath) -> UITableViewCell {
        let cell = tableView.dequeueReusableCell(withIdentifier: "row", for: indexPath)
        let row = model.rows[indexPath.row]
        var content = cell.defaultContentConfiguration()
        content.text = row.node.name
        content.textProperties.font = .preferredFont(forTextStyle: .subheadline)
        content.textProperties.numberOfLines = 1
        content.directionalLayoutMargins = NSDirectionalEdgeInsets(top: 5, leading: 4, bottom: 5, trailing: 4)
        content.image = UIImage(systemName: row.node.isDirectory ? (model.isExpanded(row.node) ? "folder.fill" : "folder") : "doc")
        content.imageProperties.maximumSize = CGSize(width: 16, height: 16)
        cell.indentationLevel = row.level
        cell.indentationWidth = 14
        cell.contentConfiguration = content
        return cell
    }

    func tableView(_ tableView: UITableView, didSelectRowAt indexPath: IndexPath) {
        activate(model.rows[indexPath.row])
    }

    func tableView(_ tableView: UITableView, contextMenuConfigurationForRowAt indexPath: IndexPath, point: CGPoint) -> UIContextMenuConfiguration? {
        let node = model.rows[indexPath.row].node
        return UIContextMenuConfiguration(actionProvider: { [weak self] _ in
            guard let self else { return nil }
            var sections: [[UIMenuElement]] = [[]]
            for title in self.model.menuTitles(for: node) {
                if title == "-" { sections.append([]); continue }
                sections[sections.count - 1].append(UIAction(title: title) { [weak self] _ in self?.perform(title, on: node) })
            }
            return UIMenu(children: sections.map { UIMenu(options: .displayInline, children: $0) })
        })
    }
}
