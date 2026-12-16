/// upstream's Search results window on Linux (MAC-93), docked under the documents: a read-only
/// Scintilla showing the shared SearchResultsModel, styled and folded as LexSearchResult does.
/// Double-click or Return opens a hit, Delete removes a line, Escape closes, right-click has the menu.
final class SearchResultsPanel {
    let widget: Widget
    let pane = ScintillaView()
    private let titleLabel = gtkLabel("Search results")
    private(set) var model = SearchResultsModel()
    private(set) var lines: [SearchResultsLine] = [.end]
    private let defaults: UserDefaults

    /// Opens the document of a hit and selects that one of its ranges.
    var onOpen: ((SearchResultHit, Int) -> Void)?
    var onOpenPath: ((String) -> Void)?
    var onClose: (() -> Void)?

    private static let wrapKey = "SearchResultsWordWrap"
    private static let purgeKey = "SearchResultsPurge"

    var purgeForEverySearch: Bool {
        get { defaults.bool(forKey: Self.purgeKey) }
        set { defaults.set(newValue, forKey: Self.purgeKey) }
    }

    var wrapLongLines: Bool {
        get { defaults.bool(forKey: Self.wrapKey) }
        set {
            defaults.set(newValue, forKey: Self.wrapKey)
            applyWrap()
        }
    }

    var title: String { labelText(titleLabel) }

    init(defaults: UserDefaults = AppEnvironment.defaults) {
        self.defaults = defaults
        let box = gtkBox(true, spacing: 0)
        let header = gtkBox(false, spacing: 4)
        gtk_container_set_border_width(gcast(raw(header)), 2)
        pack(header, titleLabel, expand: true)
        let close = gtk_button_new_from_icon_name("window-close-symbolic", GTK_ICON_SIZE_MENU)!
        gtk_button_set_relief(gcast(raw(close)), GTK_RELIEF_NONE)
        gtk_widget_set_tooltip_text(close, "Close")
        pack(header, close)
        pack(box, header)
        pack(box, pane.widget, expand: true)
        widget = box
        onSignal(raw(close), "clicked") { [weak self] in self?.onClose?() }
        configurePane()
    }

    // MARK: - Results

    func show(_ block: SearchResultsBlock) {
        model.add(block, purge: purgeForEverySearch)
        reload()
        gtk_label_set_text(gcast(raw(titleLabel)),
                           "Search results - (\(SearchResultsFormat.commafy(block.hitCount)) \(block.hitCount == 1 ? "hit" : "hits"))")
        for (index, line) in lines.enumerated() {
            if case .searchHeader(let b) = line, b > 0 { pane.send(SCI_FOLDLINE, index, Int(SC_FOLDACTION_CONTRACT)) }
        }
        pane.send(SCI_GOTOPOS, 0)
    }

    func clearAll() {
        model.clear()
        reload()
        gtk_label_set_text(gcast(raw(titleLabel)), "Search results")
    }

    var text: String { String(decoding: pane.utf8Bytes(), as: UTF8.self) }

    private func reload() {
        let (text, newLines) = model.render()
        lines = newLines
        pane.send(SCI_SETREADONLY, 0)
        pane.setUTF8Bytes(Data(text.utf8))
        pane.send(SCI_SETREADONLY, 1)
        restyle()
    }

    private func restyle() {
        let bytes = Array(pane.utf8Bytes())
        for (index, kind) in lines.enumerated() {
            let start = pane.send(SCI_POSITIONFROMLINE, index)
            let length = pane.send(SCI_LINELENGTH, index)
            guard length > 0 else { continue }
            pane.send(SCI_STARTSTYLING, start)
            let level: Int
            switch kind {
            case .searchHeader:
                pane.send(SCI_SETSTYLING, length, Self.searchHeaderStyle)
                level = Int(SC_FOLDLEVELBASE) | Int(SC_FOLDLEVELHEADERFLAG)
            case .fileHeader:
                pane.send(SCI_SETSTYLING, length, Self.fileHeaderStyle)
                level = (Int(SC_FOLDLEVELBASE) + 1) | Int(SC_FOLDLEVELHEADERFLAG)
            case .hit:
                styleHit(Array(bytes[start..<start + length]), segments: model.hit(kind)?.segments ?? [])
                level = Int(SC_FOLDLEVELBASE) + 2
            case .end:
                level = Int(SC_FOLDLEVELBASE)
            }
            pane.send(SCI_SETFOLDLEVEL, index, level)
        }
    }

    private func styleHit(_ line: [UInt8], segments: [Range<Int>]) {
        var styles = [Int](repeating: Self.defaultStyle, count: line.count)
        if let digit = line.firstIndex(where: { (0x30...0x39).contains($0) }),
           let colon = line[digit...].firstIndex(of: UInt8(ascii: ":")) {
            for i in digit..<colon { styles[i] = Self.lineNumberStyle }
        }
        for segment in segments {
            for i in segment where i < styles.count { styles[i] = Self.hitStyle }
        }
        var i = 0
        while i < styles.count {
            var j = i
            while j < styles.count && styles[j] == styles[i] { j += 1 }
            pane.send(SCI_SETSTYLING, j - i, styles[i])
            i = j
        }
    }

    // MARK: - Navigation

    func activate(line index: Int, position: Int? = nil) {
        guard lines.indices.contains(index) else { return }
        switch lines[index] {
        case .searchHeader, .fileHeader:
            pane.send(SCI_TOGGLEFOLD, index)
        case .hit:
            guard let hit = model.hit(lines[index]) else { return }
            let lineStart = pane.send(SCI_POSITIONFROMLINE, index)
            let column = position.map { $0 - lineStart }
            let which = column.flatMap { c in hit.segments.firstIndex { $0.contains(c) || ($0.isEmpty && $0.lowerBound == c) } } ?? 0
            select(segment: which, of: hit, onLine: index)
        case .end:
            break
        }
    }

    /// Next / Previous Search Result (F4 / Shift+F4).
    func step(forward: Bool) {
        let caretLine = pane.send(SCI_LINEFROMPOSITION, pane.send(SCI_GETCURRENTPOS))
        let block = blockIndex(ofLine: caretLine) ?? 0
        var stops: [(line: Int, segment: Int, position: Int)] = []
        for (index, kind) in lines.enumerated() {
            guard case .hit(let b, _, _) = kind, b == block, let hit = model.hit(kind) else { continue }
            let lineStart = pane.send(SCI_POSITIONFROMLINE, index)
            for (s, segment) in hit.segments.enumerated() { stops.append((index, s, lineStart + segment.lowerBound)) }
        }
        guard !stops.isEmpty else { beep(); return }
        let current = pane.send(SCI_GETSELECTIONSTART)
        let next = forward ? (stops.first { $0.position > current } ?? stops[0])
                           : (stops.last { $0.position < current } ?? stops[stops.count - 1])
        guard let hit = model.hit(lines[next.line]) else { return }
        select(segment: next.segment, of: hit, onLine: next.line)
    }

    private func select(segment: Int, of hit: SearchResultHit, onLine index: Int) {
        let lineStart = pane.send(SCI_POSITIONFROMLINE, index)
        let piece = hit.segments.indices.contains(segment) ? hit.segments[segment] : 0..<0
        pane.send(SCI_ENSUREVISIBLE, index)
        pane.send(SCI_SETSEL, lineStart + piece.lowerBound, lineStart + piece.upperBound)
        pane.send(SCI_SCROLLRANGE, lineStart + piece.lowerBound, lineStart + piece.upperBound)
        onOpen?(hit, min(segment, hit.ranges.count - 1))
    }

    private func blockIndex(ofLine index: Int) -> Int? {
        guard lines.indices.contains(index) else { return nil }
        switch lines[index] {
        case .searchHeader(let b), .fileHeader(let b, _), .hit(let b, _, _): return b
        case .end: return nil
        }
    }

    var selectedLines: [SearchResultsLine] {
        let first = pane.send(SCI_LINEFROMPOSITION, pane.send(SCI_GETSELECTIONSTART))
        let last = pane.send(SCI_LINEFROMPOSITION, pane.send(SCI_GETSELECTIONEND))
        return (first...last).compactMap { lines.indices.contains($0) ? lines[$0] : nil }
    }

    func removeCurrent() {
        let index = pane.send(SCI_LINEFROMPOSITION, pane.send(SCI_GETCURRENTPOS))
        guard lines.indices.contains(index), lines[index] != .end else { return }
        model.remove(lines[index])
        reload()
        pane.send(SCI_GOTOLINE, min(index, max(lines.count - 1, 0)))
    }

    // MARK: - Context menu

    func contextMenuItems() -> [(String, () -> Void)] {
        [
            ("Fold all", { [weak self] in self?.pane.send(SCI_FOLDALL, Int(SC_FOLDACTION_CONTRACT)) }),
            ("Unfold all", { [weak self] in self?.pane.send(SCI_FOLDALL, Int(SC_FOLDACTION_EXPAND)) }),
            ("-", {}),
            ("Copy Selected Line(s)", { [weak self] in guard let self else { return }; Clipboard.copy(self.model.copiedLines(self.selectedLines)) }),
            ("Copy Selected Pathname(s)", { [weak self] in
                guard let self else { return }
                Clipboard.copy(self.model.paths(self.selectedLines).joined(separator: "\r\n"))
            }),
            ("Select all", { [weak self] in self?.pane.send(SCI_SELECTALL) }),
            ("Clear all", { [weak self] in self?.clearAll() }),
            ("-", {}),
            ("Open Selected Pathname(s)", { [weak self] in
                guard let self else { return }
                self.model.paths(self.selectedLines).forEach { self.onOpenPath?($0) }
            }),
            ("-", {}),
            ((wrapLongLines ? "✓ " : "") + "Word wrap long lines", { [weak self] in self?.wrapLongLines.toggle() }),
            ((purgeForEverySearch ? "✓ " : "") + "Purge for every search", { [weak self] in self?.purgeForEverySearch.toggle() }),
        ]
    }

    private func popUpMenu() {
        let menu = gtk_menu_new()!
        for (title, action) in contextMenuItems() {
            let item = title == "-" ? gtk_separator_menu_item_new()! : gtk_menu_item_new_with_label(title)!
            if title != "-" { onSignal(raw(item), "activate", action) }
            gtk_menu_shell_append(gcast(raw(menu)), item)
        }
        gtk_widget_show_all(menu)
        gtk_menu_popup_at_pointer(gcast(raw(menu)), nil)
    }

    // MARK: - Setup

    static let defaultStyle = 0, searchHeaderStyle = 1, fileHeaderStyle = 2, lineNumberStyle = 3, hitStyle = 4
    static let currentLineStyle = 6

    private func configurePane() {
        let p = pane
        p.send(SCI_SETCODEPAGE, Int(SC_CP_UTF8))
        p.send(SCI_SETEOLMODE, Int(SC_EOL_CRLF))
        p.send(SCI_SETUNDOCOLLECTION, 0)
        p.send(SCI_SETTABWIDTH, 4)
        p.send(SCI_USEPOPUP, Int(SC_POPUP_NEVER))
        p.send(SCI_SETMARGINWIDTHN, Margin.lineNumber, 0)
        p.send(SCI_SETMARGINWIDTHN, Margin.symbol, 0)
        p.send(SCI_SETMARGINTYPEN, Margin.fold, Int(SC_MARGIN_SYMBOL))
        p.send(SCI_SETMARGINMASKN, Margin.fold, Int(SC_MASK_FOLDERS))
        p.send(SCI_SETMARGINWIDTHN, Margin.fold, 14)
        p.send(SCI_SETMARGINSENSITIVEN, Margin.fold, 1)
        p.send(SCI_SETAUTOMATICFOLD, Int(SC_AUTOMATICFOLD_SHOW | SC_AUTOMATICFOLD_CLICK | SC_AUTOMATICFOLD_CHANGE))
        let markers: [(Int32, Int32)] = [
            (SC_MARKNUM_FOLDEROPEN, SC_MARK_BOXMINUS), (SC_MARKNUM_FOLDER, SC_MARK_BOXPLUS),
            (SC_MARKNUM_FOLDERSUB, SC_MARK_VLINE), (SC_MARKNUM_FOLDERTAIL, SC_MARK_LCORNER),
            (SC_MARKNUM_FOLDEREND, SC_MARK_BOXPLUSCONNECTED), (SC_MARKNUM_FOLDEROPENMID, SC_MARK_BOXMINUSCONNECTED),
            (SC_MARKNUM_FOLDERMIDTAIL, SC_MARK_TCORNER),
        ]
        for (num, symbol) in markers { p.send(SCI_MARKERDEFINE, Int(num), Int(symbol)) }
        applyCurrentTheme()
        applyWrap()
        p.onNotify = { [weak self] note in
            guard let self, Int32(note.nmhdr.code) == SCN_DOUBLECLICK else { return }
            self.activate(line: Int(note.line), position: Int(note.position))
        }
        onEventPointer(raw(p.widget), "key-press-event") { [weak self] event in
            guard let self, let event else { return false }
            switch Int32(event.assumingMemoryBound(to: GdkEventKey.self).pointee.keyval) {
            case GDK_KEY_Return, GDK_KEY_KP_Enter:
                let pos = self.pane.send(SCI_GETCURRENTPOS)
                self.activate(line: self.pane.send(SCI_LINEFROMPOSITION, pos), position: pos)
            case GDK_KEY_Delete, GDK_KEY_BackSpace: self.removeCurrent()
            case GDK_KEY_Escape: self.onClose?()
            default: return false
            }
            return true
        }
        onEventPointer(raw(p.widget), "button-press-event") { [weak self] event in
            guard let self, let event, event.assumingMemoryBound(to: GdkEventButton.self).pointee.button == 3 else { return false }
            self.popUpMenu()
            return true
        }
    }

    func applyCurrentTheme() {
        applyTheme(ThemeManager.shared.current)
        restyle()
    }

    private func applyTheme(_ theme: StyleTheme) {
        let p = pane
        if let base = theme.global("Default Style") {
            if let font = base.fontName { p.send(SCI_STYLESETFONT, Int(STYLE_DEFAULT), string: font) }
            if let size = base.fontSize { p.send(SCI_STYLESETSIZE, Int(STYLE_DEFAULT), EditorStyler.macFontSize(size)) }
            if let fg = base.foreground { p.send(SCI_STYLESETFORE, Int(STYLE_DEFAULT), fg) }
            if let bg = base.background { p.send(SCI_STYLESETBACK, Int(STYLE_DEFAULT), bg) }
        }
        p.send(SCI_STYLECLEARALL)
        for entry in theme.lexerStyles["searchResult"] ?? [] {
            if entry.styleID == Self.currentLineStyle {
                if let bg = entry.background { p.send(SCI_SETELEMENTCOLOUR, Int(SC_ELEMENT_CARET_LINE_BACK), bg | 0xFF00_0000) }
                continue
            }
            if let fg = entry.foreground { p.send(SCI_STYLESETFORE, entry.styleID, fg) }
            if let bg = entry.background { p.send(SCI_STYLESETBACK, entry.styleID, bg) }
            p.send(SCI_STYLESETBOLD, entry.styleID, entry.isBold ? 1 : 0)
        }
        p.send(SCI_STYLESETEOLFILLED, Self.searchHeaderStyle, 1)
        p.send(SCI_STYLESETEOLFILLED, Self.fileHeaderStyle, 1)
        p.send(SCI_SETCARETLINEVISIBLE, 1)
        p.send(SCI_SETCARETLINEVISIBLEALWAYS, 1)
    }

    private func applyWrap() {
        pane.send(SCI_SETWRAPMODE, Int(wrapLongLines ? SC_WRAP_WORD : SC_WRAP_NONE))
        pane.send(SCI_SETWRAPINDENTMODE, Int(SC_WRAPINDENT_INDENT))
        pane.send(SCI_SETWRAPVISUALFLAGS, Int(SC_WRAPVISUALFLAG_END))
    }
}
