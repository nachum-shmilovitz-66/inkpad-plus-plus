/// The Linux skeleton's window (MAC-91): a menu bar, one Scintilla editor, upstream's status bar.
/// Opening, decoding, the language, the theme and saving use the shared Mac code (TextFile,
/// LanguageCatalog, EditorStyler, ThemeManager, FileWriter); this file is only the GTK around it.
final class MainWindow {
    let window: Widget
    let view = ScintillaView()
    private let accelerators = gtk_accel_group_new()
    private var statusLabels: [StatusField: Widget] = [:]

    private(set) var fileURL: URL?
    private(set) var format = FileFormat(encoding: .utf8)
    private(set) var language: LanguageInfo = LanguageCatalog.shared.plainText

    enum StatusField: CaseIterable { case language, length, position, lineEnding, encoding, typing }

    init() {
        window = gtk_window_new(GTK_WINDOW_TOPLEVEL)
        gtk_window_set_default_size(gcast(raw(window)), 1000, 700)
        gtk_window_add_accel_group(gcast(raw(window)), accelerators)

        let box = gtk_box_new(GTK_ORIENTATION_VERTICAL, 0)!
        gtk_box_pack_start(gcast(raw(box)), buildMenuBar(), 0, 0, 0)
        gtk_box_pack_start(gcast(raw(box)), view.widget, 1, 1, 0)
        gtk_box_pack_start(gcast(raw(box)), buildStatusBar(), 0, 0, 0)
        gtk_container_add(gcast(raw(window)), box)

        onEvent(raw(window), "delete-event") { [weak self] in
            guard let self else { return false }
            if self.confirmDiscard() { gtk_main_quit(); return false }
            return true
        }
        view.onNotify = { [weak self] note in
            switch Int32(note.nmhdr.code) {
            case SCN_UPDATEUI, SCN_MODIFIED: self?.updateStatus()
            case SCN_SAVEPOINTREACHED, SCN_SAVEPOINTLEFT: self?.updateTitle()
            default: break
            }
        }

        EditorStyler.configureEditor(view)
        newDocument()
        gtk_widget_show_all(window)
        gtk_widget_grab_focus(view.widget)
    }

    var isModified: Bool { view.send(SCI_GETMODIFY) != 0 }

    // MARK: - Documents

    func newDocument() {
        let prefs = Preferences.current
        view.send(SCI_CLEARALL)
        view.send(SCI_SETEOLMODE, prefs.newDocLineEnding.rawValue)
        view.send(SCI_EMPTYUNDOBUFFER)
        view.send(SCI_SETSAVEPOINT)
        fileURL = nil
        format = FileFormat(encoding: prefs.newDocEncoding.encoding)
        applyLanguage(LanguageCatalog.shared.language(named: prefs.newDocLanguage) ?? LanguageCatalog.shared.plainText)
        updateTitle()
    }

    func open(_ url: URL) throws {
        let data = try TextFile.read(url)
        let loaded = TextFile.decode(data)
        view.setUTF8Bytes(loaded.utf8)
        if let eol = loaded.lineEnding { view.send(SCI_SETEOLMODE, eol.rawValue) }
        view.send(SCI_EMPTYUNDOBUFFER)
        view.send(SCI_SETSAVEPOINT)
        view.send(SCI_SETEMPTYSELECTION, 0)
        view.send(SCI_SETFIRSTVISIBLELINE, 0)
        fileURL = url
        format = FileFormat(encoding: loaded.encoding)
        applyLanguage(LanguageCatalog.shared.language(for: url, content: data))
        AppEnvironment.noteRecentDocument(url)
        updateTitle()
    }

    func applyLanguage(_ info: LanguageInfo) {
        language = info
        EditorStyler.apply(language: info, theme: ThemeManager.shared.current, to: view)
        updateStatus()
    }

    /// Writes the document in its encoding, through links and keeping the file's mode (FileWriter).
    func write(to url: URL) throws {
        let data = try TextFile.encode(view.utf8Bytes(), as: format.encoding)
        try FileWriter.write(data, to: url)
        format.markSaved()
        view.send(SCI_SETSAVEPOINT)
        if url != fileURL {
            fileURL = url
            applyLanguage(LanguageCatalog.shared.language(for: url, content: view.utf8Bytes()))
            AppEnvironment.noteRecentDocument(url)
        }
        updateTitle()
    }

    @discardableResult
    func save() -> Bool {
        guard let fileURL else { return saveAs() }
        do {
            try write(to: fileURL)
            return true
        } catch {
            showError("Could not save \(fileURL.lastPathComponent).", detail: error.localizedDescription)
            return false
        }
    }

    @discardableResult
    func saveAs() -> Bool {
        guard let url = chooseFile(save: true) else { return false }
        do {
            try write(to: url)
            return true
        } catch {
            showError("Could not save \(url.lastPathComponent).", detail: error.localizedDescription)
            return false
        }
    }

    func openWithDialog() {
        guard confirmDiscard(), let url = chooseFile(save: false) else { return }
        openReportingErrors(url)
    }

    func openReportingErrors(_ url: URL) {
        do {
            try open(url)
        } catch {
            showError("Could not open \(url.lastPathComponent).", detail: error.localizedDescription)
        }
    }

    /// Unsaved changes: Save, Don't Save or Cancel. True when the document may be closed.
    func confirmDiscard() -> Bool {
        guard isModified else { return true }
        let name = fileURL?.lastPathComponent ?? "new document"
        switch ask("Save changes to \(name)?", detail: "Your changes will be lost if you don't save them.",
                   buttons: [("_Don't Save", 2), ("_Cancel", 0), ("_Save", 1)], default: 1) {
        case 1: return save()
        case 2: return true
        default: return false
        }
    }

    // MARK: - Title and status bar

    /// The full path in the title, as on the Mac (MAC-81), "*" while modified, as upstream.
    func updateTitle() {
        let name = fileURL?.path ?? "new 1"
        gtk_window_set_title(gcast(raw(window)), "\(isModified ? "*" : "")\(name) - \(AppName.display)")
    }

    func updateStatus() {
        let pos = view.send(SCI_GETCURRENTPOS)
        let line = view.send(SCI_LINEFROMPOSITION, pos)
        let column = view.send(SCI_GETCOLUMN, pos)
        let eol = LineEnding(rawValue: view.send(SCI_GETEOLMODE))?.statusName ?? ""
        set(.language, language.longName)
        set(.length, "length : \(view.send(SCI_GETLENGTH))    lines : \(view.send(SCI_GETLINECOUNT))")
        set(.position, "Ln : \(line + 1)    Col : \(column + 1)    Pos : \(pos + 1)")
        set(.lineEnding, eol)
        set(.encoding, format.encoding.statusName)
        set(.typing, view.send(SCI_GETOVERTYPE) != 0 ? "OVR" : "INS")
    }

    func statusText(_ field: StatusField) -> String {
        guard let label = statusLabels[field], let text = gtk_label_get_text(gcast(raw(label))) else { return "" }
        return String(cString: text)
    }

    private func set(_ field: StatusField, _ text: String) {
        if let label = statusLabels[field] { gtk_label_set_text(gcast(raw(label)), text) }
    }

    // MARK: - Building

    private func buildMenuBar() -> Widget {
        let bar = gtk_menu_bar_new()!
        let file = addMenu("_File", to: bar)
        addItem("_New", to: file, key: GDK_KEY_n) { [weak self] in
            guard let self, self.confirmDiscard() else { return }
            self.newDocument()
        }
        addItem("_Open…", to: file, key: GDK_KEY_o) { [weak self] in self?.openWithDialog() }
        addItem("_Save", to: file, key: GDK_KEY_s) { [weak self] in self?.save() }
        addItem("Save _As…", to: file, key: GDK_KEY_s, shift: true) { [weak self] in self?.saveAs() }
        gtk_menu_shell_append(gcast(raw(file)), gtk_separator_menu_item_new())
        addItem("_Quit", to: file, key: GDK_KEY_q) { [weak self] in
            guard let self, self.confirmDiscard() else { return }
            gtk_main_quit()
        }
        return bar
    }

    private func addMenu(_ title: String, to bar: Widget) -> Widget {
        let item = gtk_menu_item_new_with_mnemonic(title)!
        let menu = gtk_menu_new()!
        gtk_menu_set_accel_group(gcast(raw(menu)), accelerators)
        gtk_menu_item_set_submenu(gcast(raw(item)), menu)
        gtk_menu_shell_append(gcast(raw(bar)), item)
        return menu
    }

    private func addItem(_ title: String, to menu: Widget, key: Int32, shift: Bool = false, _ action: @escaping () -> Void) {
        let item = gtk_menu_item_new_with_mnemonic(title)!
        var mods = GDK_CONTROL_MASK.rawValue
        if shift { mods |= GDK_SHIFT_MASK.rawValue }
        gtk_widget_add_accelerator(item, "activate", accelerators, guint(key), GdkModifierType(rawValue: mods), GTK_ACCEL_VISIBLE)
        onSignal(raw(item), "activate", action)
        gtk_menu_shell_append(gcast(raw(menu)), item)
    }

    private func buildStatusBar() -> Widget {
        let bar = gtk_box_new(GTK_ORIENTATION_HORIZONTAL, 0)!
        gtk_container_set_border_width(gcast(raw(bar)), 3)
        for (index, field) in StatusField.allCases.enumerated() {
            if index > 0 {
                gtk_box_pack_start(gcast(raw(bar)), gtk_separator_new(GTK_ORIENTATION_VERTICAL), 0, 0, 6)
            }
            let label = gtk_label_new("")!
            gtk_label_set_xalign(gcast(raw(label)), 0)
            gtk_box_pack_start(gcast(raw(bar)), label, field == .language ? 1 : 0, 1, 0)
            statusLabels[field] = label
        }
        return bar
    }

    // MARK: - Dialogs

    private func chooseFile(save: Bool) -> URL? {
        // GtkFileChooserNative is an opaque (final) GObject type; it is also a GtkFileChooser.
        guard let chooser = gtk_file_chooser_native_new(save ? "Save As" : "Open", gcast(raw(window)),
                                                        save ? GTK_FILE_CHOOSER_ACTION_SAVE : GTK_FILE_CHOOSER_ACTION_OPEN,
                                                        save ? "_Save" : "_Open", "_Cancel") else { return nil }
        defer { g_object_unref(UnsafeMutableRawPointer(chooser)) }
        let fileChooser = chooser
        if save {
            gtk_file_chooser_set_do_overwrite_confirmation(fileChooser, 1)
            if let fileURL {
                _ = gtk_file_chooser_set_filename(fileChooser, fileURL.path)
            } else {
                gtk_file_chooser_set_current_name(fileChooser, "new 1.txt")
            }
        }
        guard gtk_native_dialog_run(gcast(UnsafeMutableRawPointer(chooser))) == GTK_RESPONSE_ACCEPT.rawValue,
              let path = takeString(gtk_file_chooser_get_filename(fileChooser)) else { return nil }
        return URL(fileURLWithPath: path)
    }

    /// A modal question; returns the chosen button's response id.
    private func ask(_ text: String, detail: String, buttons: [(String, Int32)], default defaultResponse: Int32) -> Int32 {
        let dialog = gtk_dialog_new()!
        gtk_window_set_transient_for(gcast(raw(dialog)), gcast(raw(window)))
        gtk_window_set_modal(gcast(raw(dialog)), 1)
        gtk_window_set_title(gcast(raw(dialog)), AppName.display)
        for (label, id) in buttons { _ = gtk_dialog_add_button(gcast(raw(dialog)), label, id) }
        gtk_dialog_set_default_response(gcast(raw(dialog)), defaultResponse)
        let content = gtk_dialog_get_content_area(gcast(raw(dialog)))!
        gtk_container_set_border_width(gcast(raw(content)), 12)
        gtk_box_set_spacing(gcast(raw(content)), 8)
        let title = gtk_label_new(nil)!
        let escaped = takeString(g_markup_escape_text(text, -1)) ?? text
        gtk_label_set_markup(gcast(raw(title)), "<b>\(escaped)</b>")
        gtk_label_set_xalign(gcast(raw(title)), 0)
        let body = gtk_label_new(detail)!
        gtk_label_set_xalign(gcast(raw(body)), 0)
        gtk_label_set_line_wrap(gcast(raw(body)), 1)
        gtk_box_pack_start(gcast(raw(content)), title, 0, 0, 0)
        gtk_box_pack_start(gcast(raw(content)), body, 0, 0, 0)
        gtk_widget_show_all(dialog)
        let response = gtk_dialog_run(gcast(raw(dialog)))
        gtk_widget_destroy(dialog)
        return response
    }

    private func showError(_ text: String, detail: String) {
        _ = ask(text, detail: detail, buttons: [("_OK", 1)], default: 1)
    }
}
