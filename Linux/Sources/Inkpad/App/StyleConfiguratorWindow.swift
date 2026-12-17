/// upstream's Style Configurator on Linux (MAC-94): theme, language and style lists; colours, font,
/// size and bold / italic / underline where the theme file has them; extensions and user keywords;
/// Global override. The logic is the shared StyleConfiguratorCore (the Mac's
/// StyleConfiguratorController's); this window shows it with GTK widgets.
final class StyleConfiguratorWindow: StyleConfiguratorCore {
    let window: Widget
    private var isSyncing = false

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
        let hook = CloseHook()
        window = gtkToolWindow("Style Configurator", parent: parent, onClose: { hook.action() })
        super.init(themes: themes, defaults: defaults)
        gtk_window_set_resizable(gcast(raw(window)), 1)
        gtk_window_set_default_size(gcast(raw(window)), 820, 520)
        build()
        // Closing the window (or Escape) is Cancel, as upstream's.
        hook.action = { [weak self] in self?.cancel() }
    }

    var isShown: Bool { isVisible(window) }

    // MARK: - Hooks

    override func present() {
        gtk_window_set_position(gcast(raw(window)), GTK_WIN_POS_CENTER_ON_PARENT)
        gtk_widget_show_all(window)
        refreshControls()
        gtk_window_present(gcast(raw(window)))
    }

    override func dismiss() { gtk_widget_hide(window) }

    override func themeDidLoad() {
        isSyncing = true
        defer { isSyncing = false }
        gtk_combo_box_text_remove_all(gcast(raw(themeChoice)))
        let names = themeNames
        for theme in names { gtk_combo_box_text_append_text(gcast(raw(themeChoice)), theme) }
        setChoiceIndex(themeChoice, names.firstIndex(of: themeName) ?? 0)
        gtk_combo_box_text_remove_all(gcast(raw(languageChoice)))
        for title in [Self.globalStylesTitle] + languages.map(\.description) {
            gtk_combo_box_text_append_text(gcast(raw(languageChoice)), title)
        }
    }

    override func stylesDidChange() {
        isSyncing = true
        defer { isSyncing = false }
        setChoiceIndex(languageChoice, language.flatMap { n in languages.firstIndex { $0.name == n } }.map { $0 + 1 } ?? 0)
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
    }

    override func controlsDidChange() {
        guard boldBox != nil, editing != nil, ref != nil else { return }
        isSyncing = true
        defer { isSyncing = false }
        let c = controls
        if let name = styleName, let row = styles.firstIndex(of: name) {
            gtk_list_box_select_row(gcast(raw(styleList)), gtk_list_box_get_row_at_index(gcast(raw(styleList)), Int32(row)))
        }
        gtk_label_set_text(gcast(raw(descriptionLabel)), c.description)
        setEnabled(foregroundButton, c.foreground != nil)
        setEnabled(backgroundButton, c.background != nil)
        var colour = Self.rgba(c.foreground ?? 0xFFFFFF)
        gtk_color_chooser_set_rgba(OpaquePointer(raw(foregroundButton)), &colour)
        colour = Self.rgba(c.background ?? 0xFFFFFF)
        gtk_color_chooser_set_rgba(OpaquePointer(raw(backgroundButton)), &colour)
        for control in [fontField, sizeField, boldBox!, italicBox!, underlineBox!] { setEnabled(control, c.fontEnabled) }
        setEntryText(fontField, c.fontName)
        setEntryText(sizeField, c.fontSize)
        setOn(boldBox, c.bold)
        setOn(italicBox, c.italic)
        setOn(underlineBox, c.underline)
        setVisible(extRow, c.showsExtensions)
        if c.showsExtensions {
            gtk_label_set_text(gcast(raw(defaultExtLabel)), c.defaultExtensions)
            setEntryText(userExtField, c.userExtensions)
        }
        setVisible(keywordsRow, c.showsKeywords)
        if c.showsKeywords {
            Self.setText(defaultKeywords, c.defaultKeywords)
            Self.setText(userKeywords, c.userKeywords)
        }
        setVisible(overrideRow, c.showsOverride)
        let o = c.override
        for (box, on) in zip(overrideBoxes, [o.foreground, o.background, o.font, o.fontSize, o.bold, o.italic, o.underline]) {
            setOn(box, on)
        }
    }

    // MARK: - Colours

    static func rgba(_ bgr: Int) -> GdkRGBA {
        let c = components(bgr)
        return GdkRGBA(red: c.red, green: c.green, blue: c.blue, alpha: 1)
    }

    static func bgr(_ colour: GdkRGBA) -> Int { bgr(red: colour.red, green: colour.green, blue: colour.blue) }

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
            self.selectStyle(self.styles[index])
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

        for (index, title) in Self.overrideTitles.enumerated() {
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
