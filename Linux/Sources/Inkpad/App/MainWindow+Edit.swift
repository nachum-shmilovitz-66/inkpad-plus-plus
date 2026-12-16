/// The Edit menu on Linux (MAC-95): undo / clipboard, Begin/End Select, Column Editor, Copy to
/// Clipboard, Indent, Convert Case, Line and Blank Operations, Comment, Read-Only. The commands
/// are the shared LineOperations / EditCommands / ColumnEditor; the keys are upstream's.
extension MainWindow {
    /// The focused text field when it is not an editor (the incremental search bar), which gets
    /// Cut / Copy / Paste / Select All instead of the document: GTK accelerators fire before it.
    private var focusedEntry: Widget? {
        guard let focus = gtk_window_get_focus(gcast(raw(window))) else { return nil }
        return g_type_check_instance_is_a(gcast(raw(focus)), gtk_entry_get_type()) != 0 ? focus : nil
    }

    private func editable(_ body: (ScintillaView) -> Void) {
        guard let document = activeDocument, !document.isReadOnly else { beep(); return }
        body(document.view)
    }

    func buildEditMenu(_ bar: Widget) {
        let menu = addMenu("_Edit", to: bar)
        addItem("_Undo", to: menu, key: GDK_KEY_z, command: "undo:") { [weak self] in self?.activeDocument?.view.send(SCI_UNDO) }
        addItem("_Redo", to: menu, key: GDK_KEY_y, command: "redo:") { [weak self] in self?.activeDocument?.view.send(SCI_REDO) }
        addSeparator(to: menu)
        addItem("Cu_t", to: menu, key: GDK_KEY_x, command: "cut:") { [weak self] in
            if let entry = self?.focusedEntry { gtk_editable_cut_clipboard(OpaquePointer(raw(entry))) } else { self?.activeDocument?.view.send(SCI_CUT) }
        }
        addItem("_Copy", to: menu, key: GDK_KEY_c, command: "copy:") { [weak self] in
            if let entry = self?.focusedEntry { gtk_editable_copy_clipboard(OpaquePointer(raw(entry))) } else { self?.activeDocument?.view.send(SCI_COPY) }
        }
        addItem("_Paste", to: menu, key: GDK_KEY_v, command: "paste:") { [weak self] in
            if let entry = self?.focusedEntry { gtk_editable_paste_clipboard(OpaquePointer(raw(entry))) } else { self?.activeDocument?.view.send(SCI_PASTE) }
        }
        addItem("_Delete", to: menu, command: "clear:") { [weak self] in self?.activeDocument?.view.send(SCI_CLEAR) }
        addItem("Select A_ll", to: menu, key: GDK_KEY_a, command: "selectAll:") { [weak self] in
            if let entry = self?.focusedEntry { gtk_editable_select_region(OpaquePointer(raw(entry)), 0, -1) } else { self?.activeDocument?.view.send(SCI_SELECTALL) }
        }
        addItem("Begin/End Select", to: menu, command: "beginEndSelect:") { [weak self] in self?.beginEndSelect(column: false) }
        addItem("Begin/End Select in Column Mode", to: menu, command: "beginEndSelectColumn:") { [weak self] in self?.beginEndSelect(column: true) }
        addItem("Column _Editor…", to: menu, key: GDK_KEY_c, alt: true, plain: true, command: "showColumnEditor:") { [weak self] in
            self?.columnEditor.show()
        }
        addSeparator(to: menu)

        let copy = addSubmenu("Cop_y to Clipboard", to: menu)
        let copies: [(String, Int)?] = [("Copy Current Full File path", 0), ("Copy Current Filename", 1), ("Copy Current Dir. Path", 2), nil,
                                         ("Copy All Filenames", 3), ("Copy All File Paths", 4)]
        for entry in copies {
            guard let (title, tag) = entry else { addSeparator(to: copy); continue }
            addItem(title, to: copy, command: "copyPathToClipboard:", tag: tag) { [weak self] in
                self?.clipboardText(for: tag).map(Clipboard.copy)
            }
        }

        let indent = addSubmenu("_Indent", to: menu)
        addItem("Increase Line Indent", to: indent, command: "changeIndent:", tag: 1) { [weak self] in
            self?.editable { EditCommands(editor: $0).indent(increase: true) }
        }
        addItem("Decrease Line Indent", to: indent, command: "changeIndent:", tag: 0) { [weak self] in
            self?.editable { EditCommands(editor: $0).indent(increase: false) }
        }

        // upstream: Ctrl+Shift+U, Ctrl+U, Alt+U, Alt+Shift+U, Ctrl+Alt+U, Ctrl+Alt+Shift+U.
        let caseMenu = addSubmenu("Con_vert Case to", to: menu)
        let caseKeys: [(control: Bool, shift: Bool, alt: Bool)?] = [
            (true, true, false), (true, false, false), (false, false, true), (false, true, true), (true, false, true), (true, true, true), nil, nil,
        ]
        for conversion in CaseConversion.allCases {
            let keys = caseKeys[conversion.rawValue]
            addItem(conversion.title, to: caseMenu, key: keys == nil ? nil : GDK_KEY_u, shift: keys?.shift ?? false, alt: keys?.alt ?? false,
                    plain: keys.map { !$0.control } ?? false, command: "convertCase:", tag: conversion.rawValue) { [weak self] in
                self?.editable { EditCommands(editor: $0).convertCase(conversion) }
            }
        }

        buildLineOperationsMenu(addSubmenu("Line _Operations", to: menu))

        let comment = addSubmenu("Co_mment/Uncomment", to: menu)
        let comments: [(String, Int32?, Bool)] = [("Toggle Single Line Comment", GDK_KEY_q, false), ("Single Line Comment", GDK_KEY_k, false),
                                                  ("Single Line Uncomment", GDK_KEY_k, true), ("Block Comment", GDK_KEY_q, true),
                                                  ("Block Uncomment", nil, false)]
        for (tag, (title, key, shift)) in comments.enumerated() {
            addItem(title, to: comment, key: key, shift: shift, command: "commentCommand:", tag: tag) { [weak self] in self?.comment(tag) }
        }

        let blank = addSubmenu("Bla_nk Operations", to: menu)
        let blanks = ["Trim Trailing Space", "Trim Leading Space", "Trim Leading and Trailing Space", "EOL to Space",
                      "Trim both and EOL to Space", "TAB to Space", "Space to TAB (All)", "Space to TAB (Leading)"]
        for (index, title) in blanks.enumerated() {
            addItem(title, to: blank, command: "blankOperation:", tag: index + 1) { [weak self] in self?.blankOperation(index + 1) }
        }
        addSeparator(to: menu)

        let readOnly = addSubmenu("Read-Only in \(AppName.display)", to: menu)
        for (tag, title) in ["Read-Only on Current Document", "Read-Only for All Documents", "Clear Read-Only for All Documents"].enumerated() {
            addItem(title, to: readOnly, command: "readOnlyCommand:", tag: tag) { [weak self] in self?.readOnlyCommand(tag) }
        }
        addItem("Read-Only Attribute (File Permissions)", to: menu, command: "toggleFileLocked:") { [weak self] in self?.toggleFileLocked() }
    }

    private func buildLineOperationsMenu(_ menu: Widget) {
        func op(_ title: String, _ tag: Int, _ key: Int32? = nil, shift: Bool = false, alt: Bool = false) {
            addItem(title, to: menu, key: key, shift: shift, alt: alt, command: "lineOperation:", tag: tag) { [weak self] in
                self?.lineOperation(tag)
            }
        }
        op("Duplicate Current Line", 1, GDK_KEY_d)
        op("Remove Duplicate Lines", 2)
        op("Remove Consecutive Duplicate Lines", 3)
        op("Split Lines", 4, GDK_KEY_i)
        op("Join Lines", 5, GDK_KEY_j)
        op("Move Up Current Line", 6, GDK_KEY_Up, shift: true)
        op("Move Down Current Line", 7, GDK_KEY_Down, shift: true)
        op("Remove Empty Lines", 8)
        op("Remove Empty Lines (Containing Blank characters)", 9)
        op("Insert Blank Line Above Current", 10, GDK_KEY_Return, alt: true)
        op("Insert Blank Line Below Current", 11, GDK_KEY_Return, shift: true, alt: true)
        addSeparator(to: menu)
        op("Reverse Line Order", 20)
        op("Randomize Line Order", 21)
        addSeparator(to: menu)
        let sorts: [(String, Int)] = [
            ("Sort Lines Lexicographically Ascending", 30), ("Sort Lines Lex. Ascending Ignoring Case", 31),
            ("Sort Lines In Locale Order Ascending", 32), ("Sort Lines As Integers Ascending", 33),
            ("Sort Lines As Decimals (Comma) Ascending", 34), ("Sort Lines As Decimals (Dot) Ascending", 35),
            ("Sort Lines By Length Ascending", 36),
        ]
        for (title, tag) in sorts { op(title, tag) }
        addSeparator(to: menu)
        for (title, tag) in sorts { op(title.replacingOccurrences(of: "Ascending", with: "Descending"), tag + 10) }
    }

    // MARK: - Commands

    func lineOperation(_ tag: Int) {
        guard let document = activeDocument, !document.isReadOnly else { beep(); return }
        let ops = LineOperations(editor: document.view)
        func sort(_ kind: LineOperations.SortKind, descending: Bool = false) {
            do {
                try ops.sortLines(kind, descending: descending)
            } catch let error as LineOperations.SortError {
                showError("Sort Error", detail: error.message)
            } catch {}
        }
        switch tag {
        case 1: ops.duplicateLine()
        case 2: ops.removeDuplicateLines()
        case 3: ops.removeConsecutiveDuplicateLines()
        case 4: ops.splitLines()
        case 5: ops.joinLines()
        case 6: ops.moveLines(up: true)
        case 7: ops.moveLines(up: false)
        case 8: ops.removeEmptyLines(includingBlank: false)
        case 9: ops.removeEmptyLines(includingBlank: true)
        case 10: ops.insertBlankLine(above: true)
        case 11: ops.insertBlankLine(above: false)
        case 20: sort(.reverse)
        case 21: sort(.randomize)
        case 30...46:
            let kinds: [LineOperations.SortKind] = [.lexicographic, .ignoringCase, .locale, .integers, .decimalsComma, .decimalsDot, .length]
            sort(kinds[(tag - 30) % 10], descending: tag >= 40)
        default: break
        }
    }

    func blankOperation(_ tag: Int) {
        editable { editor in
            let ops = LineOperations(editor: editor)
            switch tag {
            case 1: ops.trim(.trailing)
            case 2: ops.trim(.leading)
            case 3: ops.trim(.both)
            case 4: ops.eolToSpace()
            case 5: ops.trimAndEolToSpace()
            case 6: ops.convertTabs(.tabToSpace)
            case 7: ops.convertTabs(.spaceToTabAll)
            case 8: ops.convertTabs(.spaceToTabLeading)
            default: break
            }
        }
    }

    func comment(_ tag: Int) {
        guard let document = activeDocument, !document.isReadOnly else { beep(); return }
        let commands = EditCommands(editor: document.view)
        let tokens = EditCommands.tokens(for: document.language)
        let name = document.language.name
        switch tag {
        case 0: _ = commands.lineComment(.toggle, tokens: tokens, language: name)
        case 1: _ = commands.lineComment(.comment, tokens: tokens, language: name)
        case 2: _ = commands.lineComment(.uncomment, tokens: tokens, language: name)
        case 3: commands.blockComment(tokens: tokens, language: name)
        default: _ = commands.blockUncomment(tokens: tokens, language: name)
        }
    }

    /// Copy Current Full File path / Filename / Dir. Path, Copy All Filenames / File Paths.
    func clipboardText(for tag: Int) -> String? {
        func path(_ d: Document) -> String { d.fileURL?.path ?? d.displayName }
        func name(_ d: Document) -> String { d.fileURL?.lastPathComponent ?? d.displayName }
        switch tag {
        case 0: return activeDocument.map(path)
        case 1: return activeDocument.map(name)
        case 2: return activeDocument.map { $0.fileURL?.deletingLastPathComponent().path ?? "" }
        case 3: return documents.items.map { name($0) + "\n" }.joined()
        case 4: return documents.items.map { path($0) + "\n" }.joined()
        default: return nil
        }
    }

    func readOnlyCommand(_ tag: Int) {
        switch tag {
        case 0: activeDocument.map { $0.isReadOnlyByUser.toggle() }
        case 1: documents.items.forEach { $0.isReadOnlyByUser = true }
        default: documents.items.forEach { $0.isReadOnlyByUser = false }
        }
        refresh()
    }

    func toggleFileLocked() {
        guard let document = activeDocument, document.fileURL != nil else { return }
        do {
            try document.setFileLocked(!document.isFileLocked)
        } catch {
            showError("Cannot change the permissions of \(document.displayName).", detail: error.localizedDescription)
        }
        refresh()
    }

    func beginEndSelect(column: Bool) {
        guard let editor = activeDocument?.view else { return }
        if beginSelectPosition != nil && beginSelectColumnMode != column { return }  // the other one is running
        beginSelectColumnMode = column
        EditCommands.beginOrEndSelect(editor, begin: &beginSelectPosition, columnMode: column)
    }
}

/// Edit › Column Editor (MAC-95): upstream's dialog over the shared ColumnEditor logic.
final class ColumnEditorDialog {
    let window: Widget
    var editorProvider: () -> ScintillaView?
    private let defaults: UserDefaults
    private(set) var settings: ColumnEditorSettings
    private var isLoading = false

    let textRadio = gtk_radio_button_new_with_label(nil, "Text to Insert")!
    private(set) var numberRadio: Widget!
    let textField = gtk_entry_new()!
    let initialField = gtk_entry_new()!
    let increaseField = gtk_entry_new()!
    let repeatField = gtk_entry_new()!
    let leadingChoice = gtkChoice(["None", "Zeros", "Spaces"], selected: 0) {}
    private(set) var formatRadios: [Widget] = []
    let hexCaseChoice = gtkChoice(["a-f", "A-F"], selected: 0) {}
    let errorLabel = gtkLabel("")
    private(set) var okButton: Widget!

    init(parent: Widget?, defaults: UserDefaults = AppEnvironment.defaults, editorProvider: @escaping () -> ScintillaView?) {
        self.defaults = defaults
        self.editorProvider = editorProvider
        settings = ColumnEditorSettings.load(defaults)
        window = gtkToolWindow("Column Editor", parent: parent)
        build()
        load()
    }

    var isShown: Bool { isVisible(window) }

    func show() {
        settings = ColumnEditorSettings.load(defaults)
        gtk_widget_show_all(window)
        load()
        gtk_widget_grab_focus(settings.mode == .text ? textField : initialField)
        gtk_window_present(gcast(raw(window)))
    }

    private func load() {
        isLoading = true
        defer { isLoading = false }
        setOn(settings.mode == .text ? textRadio : numberRadio, true)
        setEntryText(textField, settings.text)
        let base = settings.base, upper = settings.format == .hexUppercase
        setEntryText(initialField, String(settings.initial, radix: base, uppercase: upper))
        setEntryText(increaseField, String(settings.increase, radix: base, uppercase: upper))
        setEntryText(repeatField, String(settings.repeatCount, radix: base, uppercase: upper))
        setChoiceIndex(leadingChoice, ColumnEditorSettings.Leading.allCases.firstIndex(of: settings.leading) ?? 0)
        let index: Int
        switch settings.format {
        case .dec: index = 0
        case .hex, .hexUppercase: index = 1
        case .oct: index = 2
        case .bin: index = 3
        }
        setOn(formatRadios[index], true)
        setChoiceIndex(hexCaseChoice, upper ? 1 : 0)
        updateEnabling()
    }

    private func updateEnabling() {
        let number = isOn(numberRadio)
        setEnabled(textField, !number)
        for control in [initialField, increaseField, repeatField, leadingChoice] + formatRadios { setEnabled(control, number) }
        setEnabled(hexCaseChoice, number && isOn(formatRadios[1]))
        setEnabled(okButton, number || !entryText(textField).isEmpty)
    }

    /// Reads the controls; false (with upstream's message) when a number field is not valid.
    @discardableResult
    func readControls() -> Bool {
        guard !isLoading else { return true }
        settings.mode = isOn(textRadio) ? .text : .number
        settings.text = entryText(textField)
        settings.leading = ColumnEditorSettings.Leading.allCases[max(choiceIndex(leadingChoice), 0)]
        let base = settings.base
        var values: [Int] = []
        for field in [initialField, increaseField, repeatField] {
            guard let value = ColumnEditor.parse(entryText(field), base: base) else {
                gtk_label_set_text(gcast(raw(errorLabel)), ColumnEditor.invalidMessage(entryText(field), base: base))
                setVisible(errorLabel, true)
                updateEnabling()
                return false
            }
            values.append(value)
        }
        (settings.initial, settings.increase, settings.repeatCount) = (values[0], values[1], values[2])
        setVisible(errorLabel, false)
        settings.save(defaults)
        updateEnabling()
        return true
    }

    /// A new format rewrites the three numbers in the new base.
    func formatChanged() {
        guard !isLoading, readControls() else { return }
        let index = formatRadios.firstIndex(where: isOn) ?? 0
        let formats: [ColumnEditorSettings.Format] = [.dec, choiceIndex(hexCaseChoice) == 1 ? .hexUppercase : .hex, .oct, .bin]
        settings.format = formats[index]
        settings.save(defaults)
        load()
    }

    /// OK: the editor is applied to the current document, the dialog goes away.
    func confirm() {
        guard readControls(), let editor = editorProvider() else { return }
        if settings.mode == .text && settings.text.isEmpty { return }
        gtk_widget_hide(window)
        ColumnEditor.apply(settings, to: editor)
        gtk_widget_grab_focus(editor.widget)
    }

    private func build() {
        numberRadio = gtk_radio_button_new_with_label_from_widget(gcast(raw(textRadio)), "Number to Insert")
        let box = gtkBox(true, spacing: 6)
        gtk_container_set_border_width(gcast(raw(box)), 12)
        pack(box, textRadio)
        pack(box, textField)
        pack(box, numberRadio)
        for (title, field) in [("Initial number:", initialField), ("Increase by:", increaseField), ("Repeat:", repeatField)] {
            let row = gtkBox(false, spacing: 8)
            pack(row, gtkLabel(title))
            pack(row, field, expand: true)
            pack(box, row)
            onSignal(raw(field), "changed") { [weak self] in self?.readControls() }
        }
        let leading = gtkBox(false, spacing: 8)
        pack(leading, gtkLabel("Leading:"))
        pack(leading, leadingChoice)
        pack(box, leading)
        let formats = gtkBox(false, spacing: 6)
        var group: Widget?
        for title in ["Dec", "Hex", "Oct", "Bin"] {
            let radio = group.map { gtk_radio_button_new_with_label_from_widget(gcast(raw($0)), title)! }
                ?? gtk_radio_button_new_with_label(nil, title)!
            group = group ?? radio
            formatRadios.append(radio)
            pack(formats, radio)
            onSignal(raw(radio), "toggled") { [weak self] in if isOn(radio) { self?.formatChanged() } }
        }
        pack(formats, hexCaseChoice)
        onSignal(raw(hexCaseChoice), "changed") { [weak self] in self?.formatChanged() }
        onSignal(raw(leadingChoice), "changed") { [weak self] in self?.readControls() }
        pack(box, formats)
        for radio in [textRadio, numberRadio!] {
            onSignal(raw(radio), "toggled") { [weak self] in if isOn(radio) { self?.readControls() } }
        }
        onSignal(raw(textField), "changed") { [weak self] in self?.readControls() }
        pack(box, errorLabel)
        let buttons = gtkBox(false, spacing: 6)
        gtk_widget_set_halign(buttons, GTK_ALIGN_END)
        pack(buttons, gtkButton("_Cancel") { [weak self] in self.map { gtk_widget_hide($0.window) } })
        okButton = gtkButton("_OK") { [weak self] in self?.confirm() }
        pack(buttons, okButton)
        pack(box, buttons)
        gtk_container_add(gcast(raw(window)), box)
    }
}
