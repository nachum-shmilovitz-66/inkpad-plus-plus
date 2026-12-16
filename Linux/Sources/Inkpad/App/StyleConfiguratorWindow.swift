/// upstream's Style Configurator on Linux (MAC-94): theme, language and style lists; colours, font,
/// size and bold / italic / underline where the theme file has them; extensions and user keywords;
/// Global override. Edits patch the theme XML in place (the shared StyleDocument) and preview live
/// everywhere; Save & Close writes it (Default → the user's stylers.xml, other themes → the user's
/// themes folder), Cancel puts everything back. The logic is the Mac's StyleConfiguratorController's.
final class StyleConfiguratorWindow {
    static let globalStylesTitle = "Global Styles"
    static let fontSizes = ["", "5", "6", "7", "8", "9", "10", "11", "12", "14", "16", "18", "20", "22", "24", "26", "28"]

    let window: Widget
    private let themes: ThemeManager
    private let defaults: UserDefaults
    private(set) var editing: StyleDocument?
    private(set) var themeName = ""
    private(set) var language: String?
    private(set) var languages: [(name: String, description: String)] = []
    private(set) var styles: [String] = []
    private(set) var styleName: String?
    private var overrideAtOpen = GlobalOverride()
    private var isSyncing = false
    /// Asked before switching away from a theme with unsaved edits. Tests replace it.
    var askToSaveBeforeSwitching: (String) -> Bool = { _ in true }

    let themeChoice = gtk_combo_box_text_new()!
    let languageChoice = gtk_combo_box_text_new()!
    let styleList = gtk_list_box_new()!
    let descriptionLabel = gtkLabel("")
    let foregroundButton = gtk_color_button_new()!
    let backgroundButton = gtk_color_button_new()!
    let fontField = gtkComboEntry()
    let sizeField = gtkComboEntry()
    private(set) var boldBox: Widget!
    private(set) var italicBox: Widget!
    private(set) var underlineBox: Widget!
    let defaultExtLabel = gtkLabel("")
    let userExtField = gtk_entry_new()!
    private let extRow = gtkBox(false)
    let defaultKeywords = gtk_text_view_new()!
    let userKeywords = gtk_text_view_new()!
    let keywordsRow = gtkBox(false)
    private var overrideBoxes: [Widget] = []
    private let overrideRow = gtkBox(true, spacing: 2)

    init(parent: Widget?, themes: ThemeManager = .shared, defaults: UserDefaults = AppEnvironment.defaults) {
        self.themes = themes
        self.defaults = defaults
        let hook = CloseHook()
        window = gtkToolWindow("Style Configurator", parent: parent, onClose: { hook.action() })
        gtk_window_set_resizable(gcast(raw(window)), 1)
        gtk_window_set_default_size(gcast(raw(window)), 820, 520)
        build()
        // Closing the window (or Escape) is Cancel, as upstream's.
        hook.action = { [weak self] in self?.cancel() }
    }

    var isShown: Bool { isVisible(window) }

    // MARK: - Opening and selection

    func open() {
        overrideAtOpen = GlobalOverride.load(defaults)
        load(theme: themes.selectedName)
        gtk_window_set_position(gcast(raw(window)), GTK_WIN_POS_CENTER_ON_PARENT)
        gtk_widget_show_all(window)
        refreshControls()
        gtk_window_present(gcast(raw(window)))
    }

    private func load(theme name: String) {
        themeName = name
        editing = themes.url(of: name).flatMap { try? StyleDocument(url: $0) }
        isSyncing = true
        gtk_combo_box_text_remove_all(gcast(raw(themeChoice)))
        let names = themes.available.map(\.name)
        for theme in names { gtk_combo_box_text_append_text(gcast(raw(themeChoice)), theme) }
        setChoiceIndex(themeChoice, names.firstIndex(of: name) ?? 0)
        languages = editing?.languages ?? []
        gtk_combo_box_text_remove_all(gcast(raw(languageChoice)))
        for title in [Self.globalStylesTitle] + languages.map(\.description) {
            gtk_combo_box_text_append_text(gcast(raw(languageChoice)), title)
        }
        isSyncing = false
        selectLanguage(nil)
    }

    func selectLanguage(_ name: String?) {
        language = name
        isSyncing = true
        setChoiceIndex(languageChoice, name.flatMap { n in languages.firstIndex { $0.name == n } }.map { $0 + 1 } ?? 0)
        styles = editing?.styleNames(language: name) ?? []
        // The style list, rebuilt.
        var child = gtk_container_get_children(gcast(raw(styleList)))
        let list = child
        while let node = child {
            gtk_widget_destroy(gcast(node.pointee.data))
            child = node.pointee.next
        }
        g_list_free(list)
        for style in styles {
            let label = gtkLabel(style)
            gtk_widget_set_margin_start(label, 6)
            gtk_list_box_insert(gcast(raw(styleList)), label, -1)
        }
        gtk_widget_show_all(styleList)
        isSyncing = false
        selectStyle(styles.first)
    }

    func selectStyle(_ name: String?) {
        styleName = name
        if let name, let row = styles.firstIndex(of: name) {
            isSyncing = true
            gtk_list_box_select_row(gcast(raw(styleList)), gtk_list_box_get_row_at_index(gcast(raw(styleList)), Int32(row)))
            isSyncing = false
        }
        refreshControls()
    }

    private var ref: StyleDocument.Ref? { styleName.map { StyleDocument.Ref(language: language, name: $0) } }

    /// upstream's setVisualFromStyleList: a control is live only where the file has the attribute.
    func refreshControls() {
        guard let editing, let ref else { return }
        isSyncing = true
        defer { isSyncing = false }
        let languageTitle = language.flatMap { l in languages.first { $0.name == l }?.description } ?? Self.globalStylesTitle
        gtk_label_set_text(gcast(raw(descriptionLabel)), "\(languageTitle): \(ref.name)")
        let fg = editing.foreground(ref), bg = editing.background(ref)
        setEnabled(foregroundButton, fg != nil)
        setEnabled(backgroundButton, bg != nil)
        var colour = Self.rgba(fg ?? 0xFFFFFF)
        gtk_color_chooser_set_rgba(OpaquePointer(raw(foregroundButton)), &colour)
        colour = Self.rgba(bg ?? 0xFFFFFF)
        gtk_color_chooser_set_rgba(OpaquePointer(raw(backgroundButton)), &colour)
        let fontEnabled = editing.has(ref, "fontName")
        for control in [fontField, sizeField, boldBox!, italicBox!, underlineBox!] { setEnabled(control, fontEnabled) }
        setEntryText(fontField, editing.attribute(ref, "fontName") ?? "")
        setEntryText(sizeField, editing.attribute(ref, "fontSize") ?? "")
        let style = editing.fontStyle(ref)
        setOn(boldBox, style & 1 != 0)
        setOn(italicBox, style & 2 != 0)
        setOn(underlineBox, style & 4 != 0)
        setVisible(extRow, language != nil)
        if let language {
            gtk_label_set_text(gcast(raw(defaultExtLabel)), LanguageCatalog.shared.languages[language]?.extensions.joined(separator: " ") ?? "")
            setEntryText(userExtField, editing.userExtensions(language))
        }
        let keywordClass = editing.attribute(ref, "keywordClass")
        setVisible(keywordsRow, keywordClass != nil)
        if let keywordClass, let index = keywordClassIndex(keywordClass) {
            Self.setText(defaultKeywords, language.flatMap { LanguageCatalog.shared.languages[$0]?.keywords[index] } ?? "")
            Self.setText(userKeywords, editing.userKeywords(ref))
        }
        setVisible(overrideRow, language == nil && ref.name == "Global override")
        let o = GlobalOverride.load(defaults)
        for (box, on) in zip(overrideBoxes, [o.foreground, o.background, o.font, o.fontSize, o.bold, o.italic, o.underline]) {
            setOn(box, on)
        }
    }

    // MARK: - Editing (each change previews at once)

    private func changed() {
        guard let editing else { return }
        themes.preview(editing.theme)
    }

    func setForeground(_ bgr: Int) { guard let ref else { return }; editing?.setForeground(ref, bgr); changed() }
    func setBackground(_ bgr: Int) { guard let ref else { return }; editing?.setBackground(ref, bgr); changed() }
    func setFontName(_ name: String) { guard let ref else { return }; editing?.setFontName(ref, name); changed() }
    func setFontSize(_ text: String) { guard let ref else { return }; editing?.setFontSize(ref, Int(text)); changed() }
    func setFontStyle(bit: Int, on: Bool) { guard let ref else { return }; editing?.setFontStyle(ref, bit: bit, on: on); changed() }
    func setUserKeywords(_ words: String) { guard let ref else { return }; editing?.setUserKeywords(ref, words); changed() }
    func setUserExtensions(_ text: String) { guard let language else { return }; editing?.setUserExtensions(language, text); changed() }

    func setOverride(_ index: Int, _ on: Bool) {
        var o = GlobalOverride.load(defaults)
        switch index {
        case 0: o.foreground = on
        case 1: o.background = on
        case 2: o.font = on
        case 3: o.fontSize = on
        case 4: o.bold = on
        case 5: o.italic = on
        default: o.underline = on
        }
        o.save(defaults)
        changed()
    }

    func switchTheme(to name: String) {
        guard name != themeName else { return }
        if let editing, editing.isDirty, askToSaveBeforeSwitching(themeName) {
            try? editing.save(to: themes.savePath(for: themeName))
        }
        load(theme: name)
        changed()
    }

    func saveAndClose() {
        if let editing { try? editing.save(to: themes.savePath(for: themeName)) }
        themes.preview(nil)
        themes.select(themeName)
        themes.reload()
        overrideAtOpen = GlobalOverride.load(defaults)
        gtk_widget_hide(window)
    }

    func cancel() {
        overrideAtOpen.save(defaults)
        editing = nil
        themes.preview(nil)
        gtk_widget_hide(window)
    }

    // MARK: - Colours

    static func rgba(_ bgr: Int) -> GdkRGBA {
        GdkRGBA(red: Double(bgr & 0xFF) / 255, green: Double((bgr >> 8) & 0xFF) / 255, blue: Double((bgr >> 16) & 0xFF) / 255, alpha: 1)
    }

    static func bgr(_ colour: GdkRGBA) -> Int {
        let r = Int((colour.red * 255).rounded()), g = Int((colour.green * 255).rounded()), b = Int((colour.blue * 255).rounded())
        return r | (g << 8) | (b << 16)
    }

    static func text(_ view: Widget) -> String {
        let buffer = gtk_text_view_get_buffer(gcast(raw(view)))
        var start = GtkTextIter(), end = GtkTextIter()
        gtk_text_buffer_get_bounds(buffer, &start, &end)
        return takeString(gtk_text_buffer_get_text(buffer, &start, &end, 0)) ?? ""
    }

    static func setText(_ view: Widget, _ text: String) {
        gtk_text_buffer_set_text(gtk_text_view_get_buffer(gcast(raw(view))), text, -1)
    }

    // MARK: - Layout

    private func build() {
        let outer = gtkBox(true, spacing: 8)
        let top = gtkBox(false, spacing: 8)
        pack(top, gtkLabel("Select theme:"))
        pack(top, themeChoice)
        onSignal(raw(themeChoice), "changed") { [weak self] in
            guard let self, !self.isSyncing else { return }
            let names = self.themes.available.map(\.name)
            let index = choiceIndex(self.themeChoice)
            if names.indices.contains(index) { self.switchTheme(to: names[index]) }
        }
        pack(outer, top)

        let columns = gtkBox(false, spacing: 12)
        let left = gtkBox(true, spacing: 6)
        pack(left, gtkLabel("Language:"))
        pack(left, languageChoice)
        onSignal(raw(languageChoice), "changed") { [weak self] in
            guard let self, !self.isSyncing else { return }
            let index = choiceIndex(self.languageChoice)
            self.selectLanguage(index <= 0 ? nil : self.languages[index - 1].name)
        }
        pack(left, gtkLabel("Style:"))
        let scroller = gtk_scrolled_window_new(nil, nil)!
        gtk_widget_set_size_request(scroller, 220, 300)
        gtk_container_add(gcast(raw(scroller)), styleList)
        onSignal(raw(styleList), "selected-rows-changed") { [weak self] in
            guard let self, !self.isSyncing, let row = gtk_list_box_get_selected_row(gcast(raw(self.styleList))) else { return }
            let index = Int(gtk_list_box_row_get_index(row))
            guard self.styles.indices.contains(index), self.styles[index] != self.styleName else { return }
            self.styleName = self.styles[index]
            self.refreshControls()
        }
        pack(left, scroller, expand: true)
        pack(columns, left)

        let right = gtkBox(true, spacing: 8)
        pack(right, descriptionLabel)
        let colours = gtkBox(false, spacing: 12)
        pack(colours, gtkLabel("Foreground colour"))
        pack(colours, foregroundButton)
        pack(colours, gtkLabel("Background colour"))
        pack(colours, backgroundButton)
        for (button, isForeground) in [(foregroundButton, true), (backgroundButton, false)] {
            onSignal(raw(button), "color-set") { [weak self] in
                guard let self, !self.isSyncing else { return }
                var colour = GdkRGBA()
                gtk_color_chooser_get_rgba(OpaquePointer(raw(button)), &colour)
                isForeground ? self.setForeground(Self.bgr(colour)) : self.setBackground(Self.bgr(colour))
            }
        }
        pack(right, colours)

        let font = gtkBox(false, spacing: 8)
        pack(font, gtkLabel("Font name:"))
        for family in ["", "Monospace", "DejaVu Sans Mono", "Liberation Mono", "Noto Sans Mono", "Ubuntu Mono"] {
            gtk_combo_box_text_append_text(gcast(raw(fontField)), family)
        }
        pack(font, fontField, expand: true)
        pack(font, gtkLabel("Size:"))
        for size in Self.fontSizes { gtk_combo_box_text_append_text(gcast(raw(sizeField)), size) }
        gtk_widget_set_size_request(sizeField, 70, -1)
        gtk_widget_set_hexpand(sizeField, 0)
        pack(font, sizeField)
        onSignal(raw(entryOf(fontField)), "changed") { [weak self] in
            guard let self, !self.isSyncing else { return }
            self.setFontName(entryText(self.fontField))
        }
        onSignal(raw(entryOf(sizeField)), "changed") { [weak self] in
            guard let self, !self.isSyncing else { return }
            self.setFontSize(entryText(self.sizeField))
        }
        pack(right, font)
        let styleBoxes = gtkBox(false, spacing: 12)
        func styleCheck(_ title: String, _ bit: Int) -> Widget {
            var box: Widget!
            box = gtkCheck(title) { [weak self] in
                guard let self, !self.isSyncing else { return }
                self.setFontStyle(bit: bit, on: isOn(box))
            }
            pack(styleBoxes, box)
            return box
        }
        boldBox = styleCheck("Bold", 1)
        italicBox = styleCheck("Italic", 2)
        underlineBox = styleCheck("Underline", 4)
        pack(right, styleBoxes)

        pack(extRow, gtkLabel("Default ext.:"))
        pack(extRow, defaultExtLabel)
        pack(extRow, gtkLabel("User ext.:"))
        pack(extRow, userExtField, expand: true)
        onSignal(raw(userExtField), "changed") { [weak self] in
            guard let self, !self.isSyncing else { return }
            self.setUserExtensions(entryText(self.userExtField))
        }
        pack(right, extRow)

        gtk_text_view_set_editable(gcast(raw(defaultKeywords)), 0)
        for (view, title) in [(defaultKeywords, "Default keywords"), (userKeywords, "User-defined keywords")] {
            gtk_text_view_set_wrap_mode(gcast(raw(view)), GTK_WRAP_WORD)
            let column = gtkBox(true, spacing: 2)
            pack(column, gtkLabel(title))
            let scroll = gtk_scrolled_window_new(nil, nil)!
            gtk_widget_set_size_request(scroll, 240, 140)
            gtk_container_add(gcast(raw(scroll)), view)
            pack(column, scroll, expand: true)
            pack(keywordsRow, column, expand: true)
        }
        onSignal(raw(gtk_text_view_get_buffer(gcast(raw(userKeywords)))!), "changed") { [weak self] in
            guard let self, !self.isSyncing else { return }
            self.setUserKeywords(Self.text(self.userKeywords))
        }
        pack(right, keywordsRow, expand: true)

        let titles = ["Enable global foreground colour", "Enable global background colour", "Enable global font",
                      "Enable global font size", "Enable global bold font style", "Enable global italic font style",
                      "Enable global underline font style"]
        for (index, title) in titles.enumerated() {
            var box: Widget!
            box = gtkCheck(title) { [weak self] in
                guard let self, !self.isSyncing else { return }
                self.setOverride(index, isOn(box))
            }
            overrideBoxes.append(box)
            pack(overrideRow, box)
        }
        pack(right, overrideRow)
        pack(columns, right, expand: true)
        pack(outer, columns, expand: true)

        let buttons = gtkBox(false, spacing: 6)
        gtk_widget_set_halign(buttons, GTK_ALIGN_END)
        pack(buttons, gtkButton("_Cancel") { [weak self] in self?.cancel() })
        pack(buttons, gtkButton("_Save & Close") { [weak self] in self?.saveAndClose() })
        pack(outer, buttons)
        gtk_container_add(gcast(raw(window)), outer)
    }
}
