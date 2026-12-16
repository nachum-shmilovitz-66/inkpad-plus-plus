/// upstream's incremental search bar on Linux (MAC-93), docked above the status bar; the search
/// itself is the shared IncrementalSearch. Typing searches, Enter / ">" go on, Shift+Enter / "<"
/// go back, Escape closes.
final class IncrementalSearchBar {
    let widget = gtkBox(false, spacing: 6)
    var editorProvider: () -> ScintillaView? = { nil }
    var onClose: (() -> Void)?
    let field = gtk_entry_new()!
    private(set) var matchCaseBox: Widget!
    private(set) var highlightAllBox: Widget!
    private(set) var countBox: Widget!
    let statusLabel = gtkLabel("")
    private(set) var lastStatus: IncrementalSearch.Status = .found
    private var cachedMatches: [Range<Int>]?
    private var isSettingText = false

    init() {
        gtk_container_set_border_width(gcast(raw(widget)), 3)
        let close = gtk_button_new_from_icon_name("window-close-symbolic", GTK_ICON_SIZE_MENU)!
        gtk_button_set_relief(gcast(raw(close)), GTK_RELIEF_NONE)
        onSignal(raw(close), "clicked") { [weak self] in self?.close() }
        pack(widget, close)
        pack(widget, gtkLabel("Find:"))
        gtk_widget_set_size_request(field, 240, -1)
        pack(widget, field)
        pack(widget, gtkButton("<") { [weak self] in self?.previous() })
        pack(widget, gtkButton(">") { [weak self] in self?.next() })
        matchCaseBox = gtkCheck("Match case") { [weak self] in self?.matchCaseToggled() }
        highlightAllBox = gtkCheck("Highlight all") { [weak self] in self?.highlight() }
        countBox = gtkCheck("Count") { [weak self] in self?.cachedMatches = nil }
        for box in [matchCaseBox!, highlightAllBox!, countBox!] { pack(widget, box) }
        pack(widget, statusLabel, expand: true)
        onSignal(raw(field), "changed") { [weak self] in
            guard let self, !self.isSettingText else { return }
            self.textChanged()
        }
        onSignal(raw(field), "activate") { [weak self] in self?.next() }
        onEventPointer(raw(field), "key-press-event") { [weak self] event in
            guard let self, let event else { return false }
            let key = event.assumingMemoryBound(to: GdkEventKey.self).pointee
            switch Int32(key.keyval) {
            case GDK_KEY_Escape: self.close(); return true
            case GDK_KEY_Return, GDK_KEY_KP_Enter where key.state & GDK_SHIFT_MASK.rawValue != 0: self.previous(); return true
            default: return false
            }
        }
        gtk_widget_show_all(widget)
        gtk_widget_set_no_show_all(widget, 1)
        gtk_widget_hide(widget)
    }

    var text: String {
        get { entryText(field) }
        set { isSettingText = true; setEntryText(field, newValue); isSettingText = false }
    }
    var isOpen: Bool { isVisible(widget) }
    var statusText: String { labelText(statusLabel) }

    private var search: IncrementalSearch? { editorProvider().map(IncrementalSearch.init) }

    /// Search › Incremental Search: the selection (if any) becomes the text and is searched.
    func open() {
        if let editor = editorProvider() {
            let start = editor.send(SCI_GETSELECTIONSTART), end = editor.send(SCI_GETSELECTIONEND)
            if end > start {
                text = String(decoding: editor.utf8Bytes()[start..<end], as: UTF8.self)
                textChanged()
            }
        }
        gtk_widget_show(widget)
        gtk_widget_grab_focus(field)
    }

    func close() {
        if let editor = editorProvider() {
            editor.send(SCI_SETINDICATORCURRENT, MarkIndicator.incremental)
            editor.send(SCI_INDICATORCLEARRANGE, 0, editor.send(SCI_GETLENGTH))
            gtk_widget_grab_focus(editor.widget)
        }
        gtk_widget_hide(widget)
        cachedMatches = nil
        onClose?()
    }

    func resetCount() {
        guard cachedMatches != nil else { return }
        cachedMatches = nil
        if isOpen { gtk_label_set_text(gcast(raw(statusLabel)), "") }
    }

    func textChanged() {
        cachedMatches = nil
        run(.first)
    }

    func next() { run(.next) }
    func previous() { run(.previous) }

    private func run(_ kind: IncrementalSearch.Kind) {
        guard let search else { return }
        let status = search.search(text, matchCase: isOn(matchCaseBox), kind: kind)
        show(status, editor: search.editor)
        highlight()
    }

    private func highlight() {
        search?.highlightAll(enabled: isOn(highlightAllBox), fieldText: text, matchCase: isOn(matchCaseBox))
    }

    private func matchCaseToggled() {
        guard let editor = editorProvider() else { return }
        let oldStart = editor.send(SCI_GETSELECTIONSTART)
        textChanged()
        if lastStatus == .notFound { editor.send(SCI_SETSEL, -1, oldStart) }
    }

    private func show(_ status: IncrementalSearch.Status, editor: ScintillaView) {
        lastStatus = status
        let failed = status == .notFound && !text.isEmpty
        // A failed search turns the field red, as upstream's.
        let context = gtk_widget_get_style_context(field)
        if failed { gtk_style_context_add_class(context, "error") } else { gtk_style_context_remove_class(context, "error") }
        guard !text.isEmpty else { gtk_label_set_text(gcast(raw(statusLabel)), ""); return }
        var nth: Int?, total: Int?
        if isOn(countBox) && status != .notFound {
            if cachedMatches == nil { cachedMatches = search?.matches(text, matchCase: isOn(matchCaseBox)) }
            let selection = editor.send(SCI_GETSELECTIONSTART)..<editor.send(SCI_GETSELECTIONEND)
            total = cachedMatches?.count
            nth = cachedMatches?.firstIndex(of: selection).map { $0 + 1 }
        }
        gtk_label_set_text(gcast(raw(statusLabel)), IncrementalSearch.statusText(status, nth: nth, total: total))
    }
}

/// upstream's Go To dialog on Linux (MAC-93): a line (1-based) or a byte offset (0-based), with
/// "You are here" and "You can't go further than"; the logic is the shared GoTo.
final class GoToDialog {
    let window: Widget
    var editorProvider: () -> ScintillaView?
    private(set) var mode: GoTo.Mode = .line
    private(set) var lineRadio: Widget!
    private(set) var offsetRadio: Widget!
    let targetField = gtk_entry_new()!
    let currentLabel = gtkLabel("")
    let maximumLabel = gtkLabel("")

    init(parent: Widget?, editorProvider: @escaping () -> ScintillaView?) {
        self.editorProvider = editorProvider
        window = gtkToolWindow("Go To...", parent: parent)
        build()
    }

    var isShown: Bool { isVisible(window) }

    func show() {
        refresh()
        gtk_window_set_position(gcast(raw(window)), GTK_WIN_POS_CENTER_ON_PARENT)
        gtk_widget_show_all(window)
        gtk_window_present(gcast(raw(window)))
        gtk_widget_grab_focus(targetField)
    }

    func setMode(_ newMode: GoTo.Mode) {
        mode = newMode
        setOn(newMode == .line ? lineRadio : offsetRadio, true)
        refresh()
    }

    func refresh() {
        guard let editor = editorProvider() else { return }
        gtk_label_set_text(gcast(raw(currentLabel)), String(GoTo.current(editor, mode: mode)))
        gtk_label_set_text(gcast(raw(maximumLabel)), String(GoTo.maximum(editor, mode: mode)))
    }

    /// Go: an empty field moves nothing; otherwise the dialog hides and the caret moves.
    func go() {
        guard let editor = editorProvider() else { return }
        guard let value = GoTo.parse(entryText(targetField)) else {
            gtk_widget_grab_focus(editor.widget)
            return
        }
        dismiss()
        GoTo.go(editor, mode: mode, to: value)
        gtk_widget_grab_focus(editor.widget)
    }

    func dismiss() {
        setEntryText(targetField, "")
        gtk_widget_hide(window)
    }

    private func build() {
        let box = gtkBox(true, spacing: 8)
        let modes = gtkBox(false, spacing: 12)
        lineRadio = gtk_radio_button_new_with_mnemonic(nil, "_Line")!
        offsetRadio = gtk_radio_button_new_with_mnemonic_from_widget(gcast(raw(lineRadio)), "_Offset")!
        onSignal(raw(lineRadio), "toggled") { [weak self] in
            guard let self, isOn(self.lineRadio), self.mode != .line else { return }
            self.setMode(.line)
        }
        onSignal(raw(offsetRadio), "toggled") { [weak self] in
            guard let self, isOn(self.offsetRadio), self.mode != .offset else { return }
            self.setMode(.offset)
        }
        pack(modes, lineRadio)
        pack(modes, offsetRadio)
        pack(box, modes)
        let grid = gtk_grid_new()!
        gtk_grid_set_row_spacing(gcast(raw(grid)), 6)
        gtk_grid_set_column_spacing(gcast(raw(grid)), 8)
        let rows: [(String, Widget)] = [("You are here:", currentLabel), ("You want to go to:", targetField),
                                        ("You can't go further than:", maximumLabel)]
        for (i, (title, widget)) in rows.enumerated() {
            gtk_grid_attach(gcast(raw(grid)), gtkLabel(title, xalign: 1), 0, Int32(i), 1, 1)
            gtk_grid_attach(gcast(raw(grid)), widget, 1, Int32(i), 1, 1)
        }
        pack(box, grid)
        let buttons = gtkBox(false, spacing: 6)
        gtk_widget_set_halign(buttons, GTK_ALIGN_END)
        pack(buttons, gtkButton("I'm going nowhere") { [weak self] in self?.dismiss() })
        let go = gtkButton("_Go") { [weak self] in self?.go() }
        pack(buttons, go)
        pack(box, buttons)
        onSignal(raw(targetField), "activate") { [weak self] in self?.go() }
        gtk_container_add(gcast(raw(window)), box)
    }
}
