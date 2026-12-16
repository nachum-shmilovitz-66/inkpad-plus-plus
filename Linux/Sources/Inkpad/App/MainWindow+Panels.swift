/// The docked panels on Linux (MAC-96): Function List and Document Map in the right dock, Folder
/// as Workspace in the left one, as on the Mac. The logic underneath is shared (FunctionListParser,
/// FunctionTree, WorkspaceNode); the views are GTK.
final class Panels {
    let leftDock = gtkBox(true, spacing: 4)
    let rightDock = gtkBox(true, spacing: 4)
    let functionList = FunctionListView()
    let documentMap = DocumentMapView()
    let workspace = WorkspaceView()
    private(set) lazy var functionListDock = DockPanelBox(title: "Function List", content: functionList.widget)
    private(set) lazy var documentMapDock = DockPanelBox(title: "Document Map", content: documentMap.widget)
    private(set) lazy var workspaceDock = DockPanelBox(title: "Folder as Workspace", content: workspace.widget)
}

extension MainWindow {
    static let workspaceVisibleKey = "WorkspaceVisible"

    func setUpPanels() {
        gtk_paned_pack1(gcast(raw(dockSplit)), panels.leftDock, 0, 1)
        gtk_paned_pack2(gcast(raw(rightSplit)), panels.rightDock, 0, 1)
        gtk_widget_set_no_show_all(panels.leftDock, 1)
        gtk_widget_set_no_show_all(panels.rightDock, 1)
        panels.functionListDock.addTool(icon: "view-refresh-symbolic", tip: "Reload") { [weak self] in self?.reloadFunctionList() }
        panels.functionListDock.addTool(icon: "view-sort-ascending-symbolic", tip: "Sort") { [weak self] in
            self?.panels.functionList.sortAlphabetically.toggle()
        }
        panels.functionListDock.onClose = { [weak self] in self?.setFunctionListVisible(false) }
        panels.functionList.onJump = { [weak self] position in self?.jumpToFunction(position) }
        panels.documentMapDock.onClose = { [weak self] in self?.setDocumentMapVisible(false) }
        panels.workspaceDock.addTool(icon: "go-up-symbolic", tip: "Collapse all") { [weak self] in self?.panels.workspace.tree.collapseAll() }
        panels.workspaceDock.addTool(icon: "go-down-symbolic", tip: "Expand all") { [weak self] in self?.panels.workspace.expandAll() }
        panels.workspaceDock.addTool(icon: "find-location-symbolic", tip: "Locate current file") { [weak self] in
            _ = self?.panels.workspace.locateCurrentFile()
        }
        panels.workspaceDock.onClose = { [weak self] in self?.setWorkspaceVisible(false) }
        panels.workspace.onOpenFile = { [weak self] url in self?.open(url) }
        panels.workspace.onFindInFiles = { [weak self] folder in
            guard let self else { return }
            self.findDialog.show(.findInFiles)
            self.findDialog.directory = folder.path
        }
        panels.workspace.currentFile = { [weak self] in self?.activeDocument?.fileURL }
        if AppEnvironment.defaults.bool(forKey: Self.workspaceVisibleKey) && !panels.workspace.roots.isEmpty {
            setWorkspaceVisible(true)
        }
    }

    func buildPanelItems(_ menu: Widget) {
        addItem("Function _List", to: menu, command: "toggleFunctionList:", check: true) { [weak self] in
            guard let self else { return }
            self.setFunctionListVisible(!self.isFunctionListVisible)
        }
        addItem("Document _Map", to: menu, command: "toggleDocumentMap:", check: true) { [weak self] in
            guard let self else { return }
            self.setDocumentMapVisible(!self.isDocumentMapVisible)
        }
        addItem("Folder as _Workspace", to: menu, command: "toggleWorkspace:", check: true) { [weak self] in
            guard let self else { return }
            self.setWorkspaceVisible(!self.isWorkspaceVisible)
        }
        buildSplitItems(menu)
    }

    func syncPanelChecks(_ set: (String, Bool) -> Void) {
        set("toggleFunctionList:#0", isFunctionListVisible)
        set("toggleDocumentMap:#0", isDocumentMapVisible)
        set("toggleWorkspace:#0", isWorkspaceVisible)
        syncSplitChecks(set)
    }

    // MARK: - Docks

    private func setPanel(_ panel: DockPanelBox, visible: Bool, in dock: Widget, width: Int32 = 260) {
        if visible && gtk_widget_get_parent(panel.widget) == nil { pack(dock, panel.widget, expand: true) }
        visible ? gtk_widget_show_all(panel.widget) : gtk_widget_hide(panel.widget)
        let wasShown = isVisible(dock)
        var anyShown = false
        var child = gtk_container_get_children(gcast(raw(dock)))
        let list = child
        while let node = child {
            if gtk_widget_get_visible(gcast(node.pointee.data)) != 0 { anyShown = true }
            child = node.pointee.next
        }
        g_list_free(list)
        setVisible(dock, anyShown)
        if anyShown && !wasShown {
            if dock == panels.leftDock {
                gtk_paned_set_position(gcast(raw(dockSplit)), width)
            } else {
                let total = gtk_widget_get_allocated_width(rightSplit)
                gtk_paned_set_position(gcast(raw(rightSplit)), max((total > 1 ? total : 900) - width, 200))
            }
        }
    }

    private func isPanelVisible(_ panel: DockPanelBox) -> Bool {
        gtk_widget_get_parent(panel.widget) != nil && isVisible(panel.widget)
    }

    // MARK: - Function List

    var isFunctionListVisible: Bool { isPanelVisible(panels.functionListDock) }

    func setFunctionListVisible(_ visible: Bool) {
        setPanel(panels.functionListDock, visible: visible, in: panels.rightDock)
        if visible { reloadFunctionList() }
    }

    func reloadFunctionList() {
        guard isFunctionListVisible, let document = activeDocument else { return }
        panels.functionList.reload(editor: document.view, language: document.language.name, fileName: document.displayName)
        markFunction()
    }

    private func markFunction() {
        guard let editor = activeDocument?.view else { return }
        panels.functionList.markEntry(caretLine: editor.send(SCI_LINEFROMPOSITION, editor.send(SCI_GETCURRENTPOS)))
    }

    /// The caret at the function's name, its line centred, the editor focused (scrollPosToCenter).
    func jumpToFunction(_ position: Int) {
        guard let editor = activeDocument?.view else { return }
        let line = editor.send(SCI_LINEFROMPOSITION, position)
        editor.send(SCI_ENSUREVISIBLE, line)
        editor.send(SCI_GOTOPOS, position)
        editor.send(SCI_SETFIRSTVISIBLELINE, max(editor.send(SCI_VISIBLEFROMDOCLINE, line) - editor.send(SCI_LINESONSCREEN) / 2, 0))
        gtk_widget_grab_focus(editor.widget)
    }

    // MARK: - Document Map

    var isDocumentMapVisible: Bool { isPanelVisible(panels.documentMapDock) }

    func setDocumentMapVisible(_ visible: Bool) {
        setPanel(panels.documentMapDock, visible: visible, in: panels.rightDock)
        if visible {
            panels.documentMap.attach(to: activeDocument?.view, language: activeDocument?.language)
        } else {
            panels.documentMap.attach(to: nil, language: nil)
        }
    }

    // MARK: - Folder as Workspace

    var isWorkspaceVisible: Bool { isPanelVisible(panels.workspaceDock) }

    func setWorkspaceVisible(_ visible: Bool) {
        setPanel(panels.workspaceDock, visible: visible, in: panels.leftDock)
        AppEnvironment.defaults.set(visible, forKey: Self.workspaceVisibleKey)
    }

    /// File › Open Folder as Workspace…
    func openFolderAsWorkspace() {
        guard let folder = chooseFolder(activeDocument?.fileURL?.deletingLastPathComponent().path ?? "") else { return }
        addWorkspaceFolders([URL(fileURLWithPath: folder, isDirectory: true)])
    }

    func addWorkspaceFolders(_ folders: [URL]) {
        panels.workspace.add(folders)
        setWorkspaceVisible(true)
    }

    // MARK: - Following the active document

    /// After a tab switch or an edit: the panels show the active document.
    func refreshPanels() {
        if isFunctionListVisible, let document = activeDocument {
            if panels.functionList.parsedEditor !== document.view || panels.functionList.parsedLanguage != document.language.name {
                reloadFunctionList()
            } else {
                markFunction()
            }
        }
        if isDocumentMapVisible {
            if panels.documentMap.editor !== activeDocument?.view {
                panels.documentMap.attach(to: activeDocument?.view, language: activeDocument?.language)
            } else {
                panels.documentMap.sync()
            }
        }
    }

    func applyPanelsTheme() {
        if isDocumentMapVisible { panels.documentMap.attach(to: activeDocument?.view, language: activeDocument?.language) }
    }
}

// MARK: - Function List

/// upstream's Function List: the document's functions (and classes) from the shared parser, a
/// search box that filters, sorting, the caret's function selected.
final class FunctionListView {
    let widget = gtkBox(true, spacing: 2)
    let searchField = gtk_search_entry_new()!
    let tree = TreeList()
    private(set) var shown: FunctionTree?
    private(set) var tree_: FunctionTree?
    private(set) weak var parsedEditor: ScintillaView?
    private(set) var parsedLanguage: String?
    /// id → document position (-1 for the root and classes).
    private var positions: [Int: (position: Int, isLeaf: Bool)] = [:]
    var sortAlphabetically = false { didSet { rebuild() } }
    var onJump: ((Int) -> Void)?

    init() {
        pack(widget, searchField)
        pack(widget, tree.scroller, expand: true)
        onSignal(raw(searchField), "changed") { [weak self] in self?.rebuild() }
        tree.onActivate = { [weak self] id in
            guard let self, let entry = self.positions[id] else { return }
            if entry.isLeaf, entry.position >= 0 {
                self.onJump?(entry.position)
            } else if self.tree.isExpanded(id) {
                self.tree.collapse(id)
            } else {
                self.tree.expand(id)
            }
        }
    }

    func reload(editor: ScintillaView?, language: String, fileName: String) {
        parsedEditor = editor
        parsedLanguage = language
        guard let editor, let definition = FunctionParserDefinition.forLanguage(language) else {
            tree_ = nil
            rebuild()
            return
        }
        let targetStart = editor.send(SCI_GETTARGETSTART), targetEnd = editor.send(SCI_GETTARGETEND)
        let flags = editor.send(SCI_GETSEARCHFLAGS)
        let entries = FunctionListParser(editor: editor, definition: definition).parse()
        editor.send(SCI_SETTARGETRANGE, targetStart, targetEnd)
        editor.send(SCI_SETSEARCHFLAGS, flags)
        tree_ = FunctionTree(root: fileName, entries: entries)
        rebuild()
    }

    private func rebuild() {
        tree.clear()
        positions = [:]
        guard var shown = tree_ else {
            self.shown = nil
            gtk_style_context_remove_class(gtk_widget_get_style_context(searchField), "error")
            return
        }
        let filter = entryText(searchField)
        if !filter.isEmpty { shown = shown.filtered(filter) }
        shown = shown.sorted(alphabetically: sortAlphabetically)
        self.shown = shown
        var next = 1
        tree.append(shown.root, id: 0)
        positions[0] = (-1, false)
        for item in shown.items {
            switch item {
            case .leaf(let e):
                tree.append(e.name, id: next, parent: 0)
                positions[next] = (e.position, true)
                next += 1
            case .node(let n):
                let classID = next
                tree.append(n.name, id: classID, parent: 0)
                positions[classID] = (n.position, false)
                next += 1
                for leaf in n.leaves {
                    tree.append(leaf.name, id: next, parent: classID)
                    positions[next] = (leaf.position, true)
                    next += 1
                }
            }
        }
        filter.isEmpty ? tree.expand(0) : tree.expandAll()
        // No match turns the search box red, as upstream's does.
        let context = gtk_widget_get_style_context(searchField)
        if !filter.isEmpty && shown.items.isEmpty {
            gtk_style_context_add_class(context, "error")
        } else {
            gtk_style_context_remove_class(context, "error")
        }
    }

    /// Selects the last function starting at or above the caret's line (upstream's markEntry).
    func markEntry(caretLine: Int) {
        guard let editor = parsedEditor, tree_ != nil else { return }
        var best: (line: Int, id: Int)?
        for (id, entry) in positions where entry.isLeaf && entry.position >= 0 {
            let line = editor.send(SCI_LINEFROMPOSITION, entry.position)
            if line <= caretLine, best == nil || line > best!.line || (line == best!.line && id < best!.id) { best = (line, id) }
        }
        tree.select(best?.id ?? 0)
    }

    var selectedTitle: String? {
        guard let id = tree.selectedID else { return nil }
        return tree.outline.isEmpty ? nil : title(of: id)
    }

    private func title(of id: Int) -> String? {
        guard let shown else { return nil }
        if id == 0 { return shown.root }
        var next = 1
        for item in shown.items {
            switch item {
            case .leaf(let e):
                if next == id { return e.name }
                next += 1
            case .node(let n):
                if next == id { return n.name }
                next += 1
                for leaf in n.leaves {
                    if next == id { return leaf.name }
                    next += 1
                }
            }
        }
        return nil
    }
}

// MARK: - Document Map

/// upstream's Document Map: the document in a second, tiny editor sharing its text, with the
/// visible part outlined; a click or drag scrolls the editor there.
final class DocumentMapView {
    let widget = gtk_overlay_new()!
    let map = ScintillaView()
    let zone = gtk_drawing_area_new()!
    private(set) weak var editor: ScintillaView?
    private var attachedDocument = 0
    private(set) var band: (top: Double, height: Double) = (0, 0)
    private var colour: Int = 0x0080FF  // BGR: orange

    init() {
        gtk_container_add(gcast(raw(widget)), map.widget)
        gtk_overlay_add_overlay(gcast(raw(widget)), zone)
        gtk_widget_set_size_request(map.widget, 160, 200)
        configureMap()
        map.send(SCI_SETHSCROLLBAR, 0)
        map.send(SCI_SETVSCROLLBAR, 0)
        gtk_widget_add_events(zone, Int32(GDK_BUTTON_PRESS_MASK.rawValue | GDK_BUTTON_MOTION_MASK.rawValue | GDK_SCROLL_MASK.rawValue))
        onEventPointer(raw(zone), "draw") { [weak self] cr in
            guard let self, let cr, self.band.height > 0 else { return false }
            let context = OpaquePointer(cr)
            let width = Double(gtk_widget_get_allocated_width(self.zone))
            let (r, g, b) = (Double(self.colour & 0xFF) / 255, Double((self.colour >> 8) & 0xFF) / 255, Double((self.colour >> 16) & 0xFF) / 255)
            cairo_rectangle(context, 0, self.band.top, width, self.band.height)
            cairo_set_source_rgba(context, r, g, b, 0.25)
            cairo_fill_preserve(context)
            cairo_set_source_rgba(context, r, g, b, 0.6)
            cairo_set_line_width(context, 1)
            cairo_stroke(context)
            return false
        }
        onEventPointer(raw(zone), "button-press-event") { [weak self] event in
            guard let event else { return false }
            self?.moveEditor(toMapY: event.assumingMemoryBound(to: GdkEventButton.self).pointee.y)
            return true
        }
        onEventPointer(raw(zone), "motion-notify-event") { [weak self] event in
            guard let event else { return false }
            self?.moveEditor(toMapY: event.assumingMemoryBound(to: GdkEventMotion.self).pointee.y)
            return true
        }
        onEventPointer(raw(zone), "scroll-event") { [weak self] event in
            guard let event else { return false }
            let scroll = event.assumingMemoryBound(to: GdkEventScroll.self).pointee
            let delta: Double = scroll.direction == GDK_SCROLL_UP ? 1 : scroll.direction == GDK_SCROLL_DOWN ? -1 : -scroll.delta_y
            self?.scrollEditor(by: delta)
            return true
        }
    }

    private func configureMap() {
        map.send(SCI_SETZOOM, -10)  // upstream's map zoom
        for margin in 0..<5 { map.send(SCI_SETMARGINWIDTHN, margin, 0) }
        map.send(SCI_SETCARETSTYLE, Int(CARETSTYLE_INVISIBLE))
        map.send(SCI_SETCARETLINEVISIBLE, 0)
    }

    func attach(to editor: ScintillaView?, language: LanguageInfo?) {
        self.editor = editor
        guard let editor, let language else {
            detachDocument()
            band = (0, 0)
            gtk_widget_queue_draw(zone)
            return
        }
        let document = editor.send(SCI_GETDOCPOINTER)
        if document != attachedDocument {
            map.send(SCI_SETDOCPOINTER, 0, document)
            attachedDocument = document
        }
        EditorStyler.apply(language: language, theme: ThemeManager.shared.current, to: map)
        configureMap()
        colour = ThemeManager.shared.current.global("Document map").flatMap { $0.foreground } ?? 0x0080FF
        sync()
    }

    private func detachDocument() {
        guard attachedDocument != 0 else { return }
        map.send(SCI_SETDOCPOINTER, 0, 0)
        attachedDocument = 0
    }

    /// The outlined band follows the editor's visible lines.
    func sync() {
        guard let editor else { return }
        map.send(SCI_SETWRAPMODE, editor.send(SCI_GETWRAPMODE))
        let width = Int(gtk_widget_get_allocated_width(editor.widget)), height = Int(gtk_widget_get_allocated_height(editor.widget))
        let higher = editor.send(SCI_POSITIONFROMLINE, editor.send(SCI_DOCLINEFROMVISIBLE, editor.send(SCI_GETFIRSTVISIBLELINE)))
        let lower = editor.send(SCI_POSITIONFROMPOINT, max(width, 1), max(height, 1))
        map.send(SCI_GOTOPOS, higher)
        map.send(SCI_GOTOPOS, lower)
        let mapLineHeight = Double(max(map.send(SCI_TEXTHEIGHT, 0), 1))
        let top = Double(map.send(SCI_POINTYFROMPOSITION, 0, higher))
        let editorLines = Double(max(editor.send(SCI_LINESONSCREEN), 1))
        band = (top, max(mapLineHeight * editorLines, 2))
        gtk_widget_queue_draw(zone)
    }

    func moveEditor(toMapY y: Double) {
        guard let editor else { return }
        let position = map.send(SCI_POSITIONFROMPOINT, 0, Int(y))
        let line = map.send(SCI_VISIBLEFROMDOCLINE, map.send(SCI_LINEFROMPOSITION, position))
        editor.send(SCI_SETFIRSTVISIBLELINE, max(line - editor.send(SCI_LINESONSCREEN) / 2, 0))
        sync()
    }

    func scrollEditor(by delta: Double) {
        guard let editor, delta != 0 else { return }
        editor.send(SCI_LINESCROLL, 0, delta > 0 ? -3 : 3)
        sync()
    }
}

// MARK: - Folder as Workspace

/// upstream's Folder as Workspace: root folders as a lazy tree (the shared WorkspaceNode), a
/// double-click opens a file, and the context menus of a root, a folder and a file.
final class WorkspaceView {
    let widget = gtkBox(true, spacing: 0)
    let tree = TreeList()
    private(set) var roots: [WorkspaceNode] = []
    private var nodes: [Int: WorkspaceNode] = [:]
    private var nextID = 1
    private let defaults: UserDefaults
    static let rootsKey = "WorkspaceFolders"  // the Mac's key: the same setting
    var onOpenFile: ((URL) -> Void)?
    var onFindInFiles: ((URL) -> Void)?
    var currentFile: () -> URL? = { nil }
    /// Runs a program (xdg-open, a terminal); tests replace it.
    var launch: (_ program: String, _ arguments: [String], _ directory: URL?) -> Bool = WorkspaceView.run

    init(defaults: UserDefaults = AppEnvironment.defaults) {
        self.defaults = defaults
        pack(widget, tree.scroller, expand: true)
        for path in defaults.stringArray(forKey: Self.rootsKey) ?? [] {
            var isDirectory: ObjCBool = false
            if FileManager.default.fileExists(atPath: path, isDirectory: &isDirectory), isDirectory.boolValue {
                roots.append(WorkspaceNode(url: URL(fileURLWithPath: path, isDirectory: true), isDirectory: true, parent: nil))
            }
        }
        tree.onExpand = { [weak self] id in self?.fill(id) }
        tree.onActivate = { [weak self] id in self?.activate(id) }
        onEventPointer(raw(tree.view), "button-press-event") { [weak self] event in
            guard let self, let event else { return false }
            let button = event.assumingMemoryBound(to: GdkEventButton.self).pointee
            guard button.button == 3 else { return false }
            var path: OpaquePointer?
            if gtk_tree_view_get_path_at_pos(gcast(raw(self.tree.view)), Int32(button.x), Int32(button.y), &path, nil, nil, nil) != 0,
               let path {
                gtk_tree_selection_select_path(gtk_tree_view_get_selection(gcast(raw(self.tree.view))), path)
                gtk_tree_path_free(path)
            }
            self.popUpMenu()
            return true
        }
        reloadTree()
    }

    // MARK: Roots

    func add(_ folders: [URL]) {
        for folder in folders where !roots.contains(where: { $0.url.standardizedFileURL == folder.standardizedFileURL }) {
            roots.append(WorkspaceNode(url: folder.standardizedFileURL, isDirectory: true, parent: nil))
        }
        save()
        reloadTree()
    }

    func remove(_ root: WorkspaceNode) {
        roots.removeAll { $0 === root }
        save()
        reloadTree()
    }

    func removeAll() {
        roots.removeAll()
        save()
        reloadTree()
    }

    private func save() { defaults.set(roots.map(\.url.path), forKey: Self.rootsKey) }

    private func reloadTree() {
        tree.clear()
        nodes = [:]
        for root in roots { insert(root, parent: nil) }
        for (id, node) in nodes where node.isRoot { tree.expand(id) }
    }

    @discardableResult
    private func insert(_ node: WorkspaceNode, parent: Int?) -> Int {
        let id = nextID
        nextID += 1
        nodes[id] = node
        tree.append(node.name, id: id, parent: parent)
        if node.isDirectory { tree.append("…", id: -id, parent: id) }  // placeholder until opened
        return id
    }

    /// A folder opening: its entries replace the placeholder.
    private func fill(_ id: Int) {
        guard let node = nodes[id], node.isDirectory, tree.paths[-id] != nil else { return }
        tree.removeChildren(of: id)
        for child in node.children { insert(child, parent: id) }
        if node.children.isEmpty { return }
        // GTK collapses a row whose children were replaced; open it again.
        tree.expand(id)
    }

    func id(of node: WorkspaceNode) -> Int? { nodes.first { $0.value === node }?.key }

    var selectedNode: WorkspaceNode? { tree.selectedID.flatMap { nodes[$0] } }

    func select(_ node: WorkspaceNode) { id(of: node).map(tree.select) }

    func expandAll() {
        func open(_ node: WorkspaceNode) {
            guard node.isDirectory, let id = id(of: node) else { return }
            fill(id)
            tree.expand(id)
            node.children.forEach(open)
        }
        roots.forEach(open)
    }

    /// Locate current file: opens the folders down to the current document and selects it.
    @discardableResult
    func locateCurrentFile() -> Bool {
        guard let file = currentFile()?.standardizedFileURL else { return false }
        for root in roots where file.path.hasPrefix(root.url.path + "/") {
            let parts = file.path.dropFirst(root.url.path.count + 1).split(separator: "/").map(String.init)
            var node = root
            guard var id = id(of: root) else { return false }
            for part in parts {
                fill(id)
                tree.expand(id)
                guard let next = node.children.first(where: { $0.name == part }), let nextID = self.id(of: next) else { return false }
                node = next
                id = nextID
            }
            tree.select(id)
            return true
        }
        return false
    }

    private func activate(_ id: Int) {
        guard let node = nodes[id] else { return }
        if node.isDirectory {
            tree.isExpanded(id) ? tree.collapse(id) : tree.expand(id)
        } else {
            onOpenFile?(node.url)
        }
    }

    // MARK: Context menu

    func menuTitles(for node: WorkspaceNode) -> [String] {
        var titles: [String] = []
        if node.isRoot {
            titles += ["Remove", "Remove All", "-"]
        } else if !node.isDirectory {
            titles += ["Open", "Open with Default App", "-"]
        }
        titles += ["Copy Path", "Copy File Name"]
        if node.isDirectory { titles.append("Find in Files…") }
        titles += ["-", "Open Containing Folder", "Open in Terminal"]
        return titles
    }

    func perform(_ title: String, on node: WorkspaceNode) {
        switch title {
        case "Remove": remove(node)
        case "Remove All": removeAll()
        case "Open": onOpenFile?(node.url)
        case "Open with Default App": _ = launch("xdg-open", [node.url.path], nil)
        case "Copy Path": Clipboard.copy(node.url.path)
        case "Copy File Name": Clipboard.copy(node.name)
        case "Find in Files…": onFindInFiles?(node.url)
        case "Open Containing Folder": _ = launch("xdg-open", [node.url.deletingLastPathComponent().path], nil)
        case "Open in Terminal":
            let folder = node.isDirectory ? node.url : node.url.deletingLastPathComponent()
            let terminals = [ProcessInfo.processInfo.environment["TERMINAL"]].compactMap { $0 } + ["x-terminal-emulator", "gnome-terminal", "konsole", "xterm"]
            for terminal in terminals where launch(terminal, [], folder) { break }
        default: break
        }
    }

    private func popUpMenu() {
        guard let node = selectedNode else { return }
        let menu = gtk_menu_new()!
        for title in menuTitles(for: node) {
            if title == "-" {
                gtk_menu_shell_append(gcast(raw(menu)), gtk_separator_menu_item_new())
                continue
            }
            let item = gtk_menu_item_new_with_label(title)!
            onSignal(raw(item), "activate") { [weak self, weak node] in
                guard let self, let node else { return }
                self.perform(title, on: node)
            }
            gtk_menu_shell_append(gcast(raw(menu)), item)
        }
        gtk_widget_show_all(menu)
        gtk_menu_popup_at_pointer(gcast(raw(menu)), nil)
    }

    /// Starts `program` (found on PATH) with fixed arguments, no shell; false when it is not there.
    static func run(_ program: String, _ arguments: [String], _ directory: URL?) -> Bool {
        let paths = (ProcessInfo.processInfo.environment["PATH"] ?? "/usr/bin:/bin").split(separator: ":")
        guard let executable = program.hasPrefix("/") ? program
                : paths.map({ "\($0)/\(program)" }).first(where: { FileManager.default.isExecutableFile(atPath: $0) }) else { return false }
        let process = Process()
        process.executableURL = URL(fileURLWithPath: executable)
        process.arguments = arguments
        if let directory { process.currentDirectoryURL = directory }
        do {
            try process.run()
            return true
        } catch {
            return false
        }
    }
}
