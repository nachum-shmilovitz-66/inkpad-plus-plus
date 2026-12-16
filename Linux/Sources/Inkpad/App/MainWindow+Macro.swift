/// The Macro menu on Linux (MAC-95): upstream's recording and playback rules from the shared
/// MacroRecorder, saved macros from the shared MacroStore (the same macros.json as the Mac), each
/// with its shortcut; Settings › Shortcut Mapper edits menu and macro shortcuts.
extension MainWindow {
    private var recorder: MacroRecorder { .shared }

    func buildMacroMenu(_ bar: Widget) {
        let menu = addMenu("_Macro", to: bar)
        macroMenu = menu
        MacroRecorder.shared.runCommand = { [weak self] action, tag in self?.perform(action, tag: tag) }
        observers.append(NotificationCenter.default.addObserver(forName: MacroStore.didChange, object: nil, queue: nil) { [weak self] _ in
            self?.fillMacroMenu()
        })
        observers.append(NotificationCenter.default.addObserver(forName: ShortcutStore.didChange, object: nil, queue: nil) { [weak self] _ in
            self?.reapplyShortcuts()
        })
        // upstream's checkMacroState, whenever the menu opens.
        onSignal(raw(gtk_menu_get_attach_widget(gcast(raw(menu)))!), "activate") { [weak self] in self?.updateMacroMenu() }
        fillMacroMenu()
    }

    /// The fixed commands, then one item per saved macro (rebuilt when the macros change).
    func fillMacroMenu() {
        guard let menu = macroMenu else { return }
        for id in commands.keys where id.hasPrefix("runSavedMacro:#") || macroCommandIDs.contains(id) {
            if let entry = commands[id] { apply(shortcut: nil, to: entry) }
            commands[id] = nil
        }
        var child = gtk_container_get_children(gcast(raw(menu)))
        let list = child
        while let node = child {
            gtk_widget_destroy(gcast(node.pointee.data))
            child = node.pointee.next
        }
        g_list_free(list)
        let before = Set(commands.keys)
        // Ctrl+Shift+R starts and stops, as upstream's one key does for both.
        addItem("Start _Recording", to: menu, key: GDK_KEY_r, shift: true, command: "startRecording:") { [weak self] in
            guard let self else { return }
            self.recorder.isRecording ? self.stopRecording() : self.startRecording()
        }
        addItem("S_top Recording", to: menu, command: "stopRecording:") { [weak self] in self?.stopRecording() }
        addItem("_Playback", to: menu, key: GDK_KEY_p, shift: true, command: "playbackMacro:") { [weak self] in
            guard let self else { return }
            self.playMacro(self.recorder.steps, times: 1)
        }
        addItem("Save Current Recorded Macro…", to: menu, command: "saveCurrentMacro:") { [weak self] in self?.saveCurrentMacro() }
        addItem("Run a Macro Multiple Times…", to: menu, command: "showRunMacroDialog:") { [weak self] in self?.runMacroMultipleTimes() }
        let macros = MacroStore.shared.macros
        if !macros.isEmpty {
            addSeparator(to: menu)
            for (index, macro) in macros.enumerated() {
                let item = addItem(macro.name, to: menu, command: "runSavedMacro:", tag: index) { [weak self] in
                    guard MacroStore.shared.macros.indices.contains(index) else { return }
                    self?.playMacro(MacroStore.shared.macros[index].steps, times: 1)
                }
                gtk_menu_item_set_use_underline(gcast(raw(item)), 0)
                // A saved macro's shortcut is its own, not a Shortcut Mapper override.
                if let entry = commands[MenuCommand.id("runSavedMacro:", index)] {
                    entry.defaultShortcut = ShortcutKeys.keyShortcut(key: macro.key, modifiers: macro.modifiers)
                    apply(shortcut: entry.defaultShortcut, to: entry)
                }
            }
            addSeparator(to: menu)
            addItem("Modify Shortcut/Delete Macro…", to: menu, command: "showShortcutMapperMacros:") { [weak self] in
                self?.shortcutMapper.show(.macros)
            }
        }
        macroCommandIDs = Set(commands.keys).subtracting(before)
        gtk_widget_show_all(menu)
        updateMacroMenu()
    }

    /// upstream's checkMacroState: what the menu allows while recording or not.
    func updateMacroMenu() {
        let hasRecording = !recorder.steps.isEmpty && !recorder.isRecording
        func enable(_ id: String, _ on: Bool) { if let item = commands[id]?.item { setEnabled(item, on) } }
        enable("startRecording:#0", !recorder.isRecording)
        enable("stopRecording:#0", recorder.isRecording)
        enable("playbackMacro:#0", hasRecording)
        enable("saveCurrentMacro:#0", hasRecording && !recorder.recordingSaved)
        enable("showRunMacroDialog:#0", hasRecording || !MacroStore.shared.macros.isEmpty)
    }

    func startRecording() {
        recorder.start(editors: documents.items.map(\.view))
        updateMacroMenu()
    }

    func stopRecording() {
        recorder.stop(editors: documents.items.map(\.view))
        updateMacroMenu()
    }

    /// Plays `steps` `times` times (nil: until the end of the file); each document touched is one
    /// undo step for the whole run, as in upstream.
    func playMacro(_ steps: [MacroStep], times: Int?) {
        guard !recorder.isRecording, !steps.isEmpty else { beep(); return }
        var touched: [ScintillaView] = []
        let playOnce = {
            self.recorder.play(steps, editor: { [weak self] in self?.activeDocument?.view },
                               search: { [weak self] in self?.findDialog.perform($0) }, touched: &touched)
        }
        if let times {
            for _ in 0..<max(times, 1) { playOnce() }
        } else {
            let editor = { [weak self] in self?.activeDocument?.view }
            MacroRecorder.runUntilEndOfFile(
                lineCount: { editor()?.send(SCI_GETLINECOUNT) ?? 0 },
                caretLine: { editor().map { $0.send(SCI_LINEFROMPOSITION, $0.send(SCI_GETCURRENTPOS)) } ?? 0 },
                play: playOnce)
        }
        MacroRecorder.endUndoGroups(touched)
    }

    /// Save Current Recorded Macro…: a name and an optional shortcut; it joins the Macro menu.
    func saveCurrentMacro() {
        let steps = recorder.steps
        guard !steps.isEmpty, let (name, shortcut) = askShortcut("", true, nil) else { return }
        let stored = ShortcutKeys.stored(shortcut)
        MacroStore.shared.add(Macro(name: name, steps: steps, key: stored.key, modifiers: stored.modifiers))
        recorder.markSaved()
    }

    func runMacroMultipleTimes() {
        let hasRecording = !recorder.steps.isEmpty && !recorder.isRecording
        guard let (index, times) = askRunMacro(hasRecording, MacroStore.shared.macros.map(\.name)) else { return }
        let steps = index.flatMap { MacroStore.shared.macros.indices.contains($0) ? MacroStore.shared.macros[$0].steps : nil } ?? recorder.steps
        playMacro(steps, times: times)
    }

    func showShortcutMapper() { shortcutMapper.show(.mainMenu) }
}

// MARK: - Dialogs

/// upstream's Shortcut dialog: a name (for a macro) and a key with Ctrl / Alt / Shift. Returns nil
/// when cancelled; the key is nil for "no shortcut".
func runShortcutDialog(parent: Widget?, name: String, nameEditable: Bool, shortcut: KeyShortcut?,
                       conflict: @escaping (KeyShortcut?) -> String?) -> (String, KeyShortcut?)? {
    let dialog = gtk_dialog_new()!
    gtk_window_set_title(gcast(raw(dialog)), "Shortcut")
    gtk_window_set_modal(gcast(raw(dialog)), 1)
    if let parent { gtk_window_set_transient_for(gcast(raw(dialog)), gcast(raw(parent))) }
    gtk_dialog_add_button(gcast(raw(dialog)), "_Cancel", Int32(GTK_RESPONSE_CANCEL.rawValue))
    let ok = gtk_dialog_add_button(gcast(raw(dialog)), "_OK", Int32(GTK_RESPONSE_OK.rawValue))!
    gtk_dialog_set_default_response(gcast(raw(dialog)), Int32(GTK_RESPONSE_OK.rawValue))
    let box = gtkBox(true, spacing: 8)
    gtk_container_set_border_width(gcast(raw(box)), 12)
    let nameField = gtk_entry_new()!
    setEntryText(nameField, name)
    gtk_editable_set_editable(OpaquePointer(raw(nameField)), nameEditable ? 1 : 0)
    let nameRow = gtkBox(false, spacing: 8)
    pack(nameRow, gtkLabel("Name:"))
    pack(nameRow, nameField, expand: true)
    pack(box, nameRow)
    let mods = gtkBox(false, spacing: 8)
    let ctrl = gtkCheck("Ctrl") {}, alt = gtkCheck("Alt") {}, shift = gtkCheck("Shift") {}
    for check in [ctrl, alt, shift] { pack(mods, check) }
    let keyChoice = gtkChoice(ShortcutKeys.choices.map(\.0), selected: 0) {}
    pack(mods, keyChoice)
    pack(box, mods)
    let warning = gtkLabel("")
    pack(box, warning)
    gtk_box_pack_start(gcast(raw(gtk_dialog_get_content_area(gcast(raw(dialog))))), box, 1, 1, 0)
    if let shortcut {
        setOn(ctrl, shortcut.control)
        setOn(alt, shortcut.alt)
        setOn(shift, shortcut.shift)
        setChoiceIndex(keyChoice, ShortcutKeys.choices.firstIndex { $0.1 == shortcut.key } ?? 0)
    } else {
        setOn(ctrl, true)
    }
    func current() -> KeyShortcut? {
        let key = ShortcutKeys.choices[max(choiceIndex(keyChoice), 0)].1
        return key == 0 ? nil : KeyShortcut(key: key, control: isOn(ctrl), shift: isOn(shift), alt: isOn(alt))
    }
    let validate = {
        let shortcut = current()
        let valid = ShortcutKeys.isValid(shortcut)
        setEnabled(ok, valid && !entryText(nameField).trimmingCharacters(in: .whitespaces).isEmpty)
        let text = shortcut == nil ? "No shortcut" : conflict(shortcut).map { "CONFLICT FOUND! (\($0))" }
            ?? (valid ? "" : "Add Ctrl or Alt to a letter, digit or space")
        gtk_label_set_text(gcast(raw(warning)), text)
    }
    for widget in [ctrl, alt, shift] { onSignal(raw(widget), "toggled", validate) }
    onSignal(raw(keyChoice), "changed", validate)
    onSignal(raw(nameField), "changed", validate)
    validate()
    gtk_widget_show_all(dialog)
    let response = gtk_dialog_run(gcast(raw(dialog)))
    let result = (entryText(nameField).trimmingCharacters(in: .whitespaces), current())
    gtk_widget_destroy(dialog)
    return response == Int32(GTK_RESPONSE_OK.rawValue) ? result : nil
}

/// upstream's Run a Macro Multiple Times: which macro, and N times or until the end of the file.
func runRunMacroDialog(parent: Widget?, hasRecording: Bool, saved: [String]) -> (Int?, Int?)? {
    let dialog = gtk_dialog_new()!
    gtk_window_set_title(gcast(raw(dialog)), "Run a Macro Multiple Times")
    gtk_window_set_modal(gcast(raw(dialog)), 1)
    if let parent { gtk_window_set_transient_for(gcast(raw(dialog)), gcast(raw(parent))) }
    gtk_dialog_add_button(gcast(raw(dialog)), "_Cancel", Int32(GTK_RESPONSE_CANCEL.rawValue))
    gtk_dialog_add_button(gcast(raw(dialog)), "_Run", Int32(GTK_RESPONSE_OK.rawValue))
    let box = gtkBox(true, spacing: 8)
    gtk_container_set_border_width(gcast(raw(box)), 12)
    let titles = (hasRecording ? ["Current recorded macro"] : []) + saved
    let choice = gtkChoice(titles, selected: 0) {}
    pack(box, choice)
    let timesRadio = gtk_radio_button_new_with_label(nil, "Run")!
    let times = gtkSpin(min: 1, max: 9999, value: 1) {}
    let untilEnd = gtk_radio_button_new_with_label_from_widget(gcast(raw(timesRadio)), "Run until the end of file")!
    let row = gtkBox(false, spacing: 6)
    pack(row, timesRadio)
    pack(row, times)
    pack(row, gtkLabel("times"))
    pack(box, row)
    pack(box, untilEnd)
    gtk_box_pack_start(gcast(raw(gtk_dialog_get_content_area(gcast(raw(dialog))))), box, 1, 1, 0)
    gtk_widget_show_all(dialog)
    let response = gtk_dialog_run(gcast(raw(dialog)))
    var index: Int? = choiceIndex(choice)
    if hasRecording { index = index == 0 ? nil : index! - 1 }
    let count: Int? = isOn(untilEnd) ? nil : spinValue(times)
    gtk_widget_destroy(dialog)
    return response == Int32(GTK_RESPONSE_OK.rawValue) && !titles.isEmpty ? (index, count) : nil
}

// MARK: - Shortcut Mapper

/// Settings › Shortcut Mapper (MAC-95): every menu command and every macro with its shortcut, a
/// filter, and Modify / Clear / Reset / Delete, with upstream's conflict warning. Overrides go to
/// the shared ShortcutStore (the Mac's file format), macros to the shared MacroStore.
final class ShortcutMapperWindow {
    enum Page: Int { case mainMenu, macros }

    struct Row: Equatable {
        var name: String
        var category: String
        var id: String?
        var macroIndex: Int?
        var shortcut: KeyShortcut?
        var shortcutText: String { shortcut?.label ?? "" }
    }

    let window: Widget
    private unowned let main: MainWindow
    private let store: ShortcutStore
    private let macros: MacroStore
    let mainMenuButton = gtk_radio_button_new_with_label(nil, "Main menu")!
    private(set) var macrosButton: Widget!
    let filterField = gtk_search_entry_new()!
    let list = gtk_list_box_new()!
    let conflictLabel = gtkLabel("")
    private(set) var resetButton: Widget!
    private(set) var deleteButton: Widget!
    private(set) var rows: [Row] = []
    private(set) var page = Page.mainMenu
    private var isLoading = false
    /// Asked for the new shortcut (and, for a macro, its name); nil = cancelled. Tests replace it.
    var askShortcut: (_ name: String, _ nameEditable: Bool, _ shortcut: KeyShortcut?) -> (String, KeyShortcut?)?

    init(main: MainWindow, store: ShortcutStore = .shared, macros: MacroStore = .shared) {
        self.main = main
        self.store = store
        self.macros = macros
        window = gtkToolWindow("Shortcut Mapper", parent: main.window)
        gtk_window_set_resizable(gcast(raw(window)), 1)
        gtk_window_set_default_size(gcast(raw(window)), 720, 520)
        let parent = main.window
        askShortcut = { [unowned main] name, editable, shortcut in
            runShortcutDialog(parent: parent, name: name, nameEditable: editable, shortcut: shortcut) { main.conflict(for: $0)?.title }
        }
        build()
    }

    var isShown: Bool { isVisible(window) }

    func show(_ page: Page) {
        gtk_widget_show_all(window)
        select(page)
        gtk_window_present(gcast(raw(window)))
    }

    func select(_ newPage: Page) {
        page = newPage
        isLoading = true
        setOn(newPage == .mainMenu ? mainMenuButton : macrosButton, true)
        isLoading = false
        setVisible(deleteButton, newPage == .macros)
        setVisible(resetButton, newPage == .mainMenu)
        reload()
    }

    /// The rows of the page, matching the filter in name, shortcut or category.
    func reload() {
        var all: [Row]
        switch page {
        case .mainMenu:
            all = main.commands.values
                .filter { !$0.id.hasPrefix("runSavedMacro:#") && !$0.id.hasPrefix("selectLanguage:#") && $0.category != "Macro" }
                .sorted { ($0.category, $0.title) < ($1.category, $1.title) }
                .map { Row(name: $0.title, category: $0.category, id: $0.id, macroIndex: nil, shortcut: $0.installed) }
        case .macros:
            all = macros.macros.enumerated().map {
                Row(name: $0.element.name, category: "Macro", id: nil, macroIndex: $0.offset,
                    shortcut: ShortcutKeys.keyShortcut(key: $0.element.key, modifiers: $0.element.modifiers))
            }
        }
        let filter = entryText(filterField).lowercased()
        rows = filter.isEmpty ? all : all.filter {
            $0.name.lowercased().contains(filter) || $0.category.lowercased().contains(filter) || $0.shortcutText.lowercased().contains(filter)
        }
        var child = gtk_container_get_children(gcast(raw(list)))
        let children = child
        while let node = child {
            gtk_widget_destroy(gcast(node.pointee.data))
            child = node.pointee.next
        }
        g_list_free(children)
        for row in rows {
            let line = gtkBox(false, spacing: 12)
            for (text, width) in [(row.name, 320), (row.shortcutText, 160), (row.category, 180)] {
                let label = gtkLabel(text)
                gtk_widget_set_size_request(label, Int32(width), -1)
                gtk_label_set_ellipsize(gcast(raw(label)), PANGO_ELLIPSIZE_END)
                pack(line, label)
            }
            gtk_list_box_insert(gcast(raw(list)), line, -1)
        }
        gtk_widget_show_all(list)
        updateConflict()
    }

    var selectedIndex: Int? {
        guard let row = gtk_list_box_get_selected_row(gcast(raw(list))) else { return nil }
        let index = Int(gtk_list_box_row_get_index(row))
        return rows.indices.contains(index) ? index : nil
    }

    func selectRow(_ index: Int) {
        gtk_list_box_select_row(gcast(raw(list)), gtk_list_box_get_row_at_index(gcast(raw(list)), Int32(index)))
        updateConflict()
    }

    var selectedRow: Row? { selectedIndex.map { rows[$0] } }

    func updateConflict() {
        guard let row = selectedRow, let shortcut = row.shortcut else {
            gtk_label_set_text(gcast(raw(conflictLabel)), "")
            return
        }
        let other = main.conflict(for: shortcut, ignoring: row.id ?? row.macroIndex.map { MenuCommand.id("runSavedMacro:", $0) })
        gtk_label_set_text(gcast(raw(conflictLabel)), other.map { "CONFLICT FOUND! \(row.shortcutText) is also \($0.title)" }
            ?? "No shortcut conflicts for this item.")
    }

    func modify() {
        guard let row = selectedRow, let (name, shortcut) = askShortcut(row.name, row.macroIndex != nil, row.shortcut) else { return }
        apply(row, name: name, shortcut: shortcut)
    }

    func apply(_ row: Row, name: String, shortcut: KeyShortcut?) {
        let index = selectedIndex
        if let id = row.id {
            store.set(ShortcutKeys.stored(shortcut), for: id)
        } else if let macroIndex = row.macroIndex {
            var macro = macros.macros[macroIndex]
            macro.name = name.isEmpty ? macro.name : name
            let stored = ShortcutKeys.stored(shortcut)
            (macro.key, macro.modifiers) = (stored.key, stored.modifiers)
            macros.replace(at: macroIndex, with: macro)
        }
        reload()
        if let index, rows.indices.contains(index) { selectRow(index) }
    }

    func clear() {
        guard let row = selectedRow else { return }
        apply(row, name: row.name, shortcut: nil)
    }

    func resetToDefault() {
        guard let id = selectedRow?.id else { return }
        let index = selectedIndex
        store.reset(id)
        reload()
        if let index, rows.indices.contains(index) { selectRow(index) }
    }

    func deleteMacro() {
        guard let index = selectedRow?.macroIndex else { return }
        macros.remove(at: index)
        reload()
    }

    private func build() {
        macrosButton = gtk_radio_button_new_with_label_from_widget(gcast(raw(mainMenuButton)), "Macros")
        let box = gtkBox(true, spacing: 8)
        gtk_container_set_border_width(gcast(raw(box)), 10)
        let top = gtkBox(false, spacing: 8)
        pack(top, mainMenuButton)
        pack(top, macrosButton)
        pack(top, filterField, expand: true)
        pack(box, top)
        onSignal(raw(mainMenuButton), "toggled") { [weak self] in
            guard let self, !self.isLoading, isOn(self.mainMenuButton) else { return }
            self.select(.mainMenu)
        }
        onSignal(raw(macrosButton), "toggled") { [weak self] in
            guard let self, !self.isLoading, isOn(self.macrosButton) else { return }
            self.select(.macros)
        }
        onSignal(raw(filterField), "search-changed") { [weak self] in self?.reload() }
        let scroller = gtk_scrolled_window_new(nil, nil)!
        gtk_container_add(gcast(raw(scroller)), list)
        pack(box, scroller, expand: true)
        onSignal(raw(list), "selected-rows-changed") { [weak self] in self?.updateConflict() }
        onSignal(raw(list), "row-activated") { [weak self] in self?.modify() }
        pack(box, conflictLabel)
        let buttons = gtkBox(false, spacing: 6)
        pack(buttons, gtkButton("_Modify") { [weak self] in self?.modify() })
        pack(buttons, gtkButton("C_lear") { [weak self] in self?.clear() })
        resetButton = gtkButton("_Reset to Default") { [weak self] in self?.resetToDefault() }
        pack(buttons, resetButton)
        deleteButton = gtkButton("_Delete") { [weak self] in self?.deleteMacro() }
        pack(buttons, deleteButton)
        pack(buttons, gtkButton("_Close") { [weak self] in self.map { gtk_widget_hide($0.window) } })
        pack(box, buttons)
        gtk_container_add(gcast(raw(window)), box)
    }
}
