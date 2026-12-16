/// upstream's Preferences on Linux (MAC-94): the shared `Preferences`, page by page (New Document,
/// Editing, Margins, Indentation, Searching, Misc.), each control bound to one setting and applied
/// to every open document at once, as upstream's are.
final class PreferencesWindow {
    let window: Widget
    private let notebook = gtk_notebook_new()!
    /// Puts each control back from the saved settings.
    private var loaders: [() -> Void] = []
    /// Controls by setting name, for the tests.
    private(set) var controls: [String: Widget] = [:]
    private var isLoading = false

    static let lineEndings: [(String, LineEnding)] = [("Windows (CR LF)", .crlf), ("Unix (LF)", .lf), ("Macintosh (CR)", .cr)]
    static let encodings: [(String, Preferences.NewDocEncoding)] = [
        ("ANSI", .ansi), ("UTF-8", .utf8), ("UTF-8 with BOM", .utf8BOM), ("UTF-16 Big Endian with BOM", .utf16BE),
        ("UTF-16 Little Endian with BOM", .utf16LE),
    ]
    /// The Language menu's languages: Normal Text first, then by title (as the Mac's Settings).
    static let languages: [(title: String, name: String)] = {
        var list: [(title: String, name: String)] = []
        for entry in languageMenuEntries {
            switch entry {
            case .item(let title, let language): list.append((title, language))
            case .submenu(_, let items): list.append(contentsOf: items.map { ($0.title, $0.language) })
            case .separator: break
            }
        }
        return [list[0]] + list.dropFirst().sorted { $0.title.localizedCaseInsensitiveCompare($1.title) == .orderedAscending }
    }()
    private var languages: [(title: String, name: String)] { Self.languages }
    private var indentLanguages: [(title: String, name: String)] { Array(Self.languages.dropFirst()) }

    init(parent: Widget?) {
        window = gtkToolWindow("Preferences", parent: parent)
        build()
    }

    var isShown: Bool { isVisible(window) }
    var pageTitles: [String] {
        (0..<gtk_notebook_get_n_pages(gcast(raw(notebook)))).map { index in
            let page = gtk_notebook_get_nth_page(gcast(raw(notebook)), index)
            return gtk_notebook_get_tab_label_text(gcast(raw(notebook)), page).map { String(cString: $0) } ?? ""
        }
    }

    func show() {
        load()
        gtk_window_set_position(gcast(raw(window)), GTK_WIN_POS_CENTER_ON_PARENT)
        gtk_widget_show_all(window)
        load()  // show_all reveals the rows a setting hides
        gtk_window_present(gcast(raw(window)))
    }

    func load() {
        isLoading = true
        loaders.forEach { $0() }
        isLoading = false
    }

    private func update(_ change: (inout Preferences) -> Void) {
        guard !isLoading else { return }
        Preferences.update(change)
        load()
    }

    // MARK: - Bound controls

    private func check(_ title: String, _ key: WritableKeyPath<Preferences, Bool>, name: String, enabled: ((Preferences) -> Bool)? = nil) -> Widget {
        var box: Widget!
        box = gtkCheck(title) { [weak self] in self?.update { $0[keyPath: key] = isOn(box) } }
        loaders.append {
            let p = Preferences.current
            setOn(box, p[keyPath: key])
            if let enabled { setEnabled(box, enabled(p)) }
        }
        controls[name] = box
        return box
    }

    private func number(_ key: WritableKeyPath<Preferences, Int>, name: String, range: ClosedRange<Int>, enabled: ((Preferences) -> Bool)? = nil) -> Widget {
        var spin: Widget!
        spin = gtkSpin(min: Double(range.lowerBound), max: Double(range.upperBound), value: Double(Preferences.current[keyPath: key])) { [weak self] in
            self?.update { $0[keyPath: key] = min(max(spinValue(spin), range.lowerBound), range.upperBound) }
        }
        loaders.append {
            let p = Preferences.current
            setSpinValue(spin, p[keyPath: key])
            if let enabled { setEnabled(spin, enabled(p)) }
        }
        controls[name] = spin
        return spin
    }

    private func choice<T: Equatable>(_ items: [(String, T)], _ key: WritableKeyPath<Preferences, T>, name: String) -> Widget {
        var combo: Widget!
        combo = gtkChoice(items.map(\.0), selected: 0) { [weak self] in
            let index = choiceIndex(combo)
            guard items.indices.contains(index) else { return }
            self?.update { $0[keyPath: key] = items[index].1 }
        }
        loaders.append { setChoiceIndex(combo, items.firstIndex { $0.1 == Preferences.current[keyPath: key] } ?? 0) }
        controls[name] = combo
        return combo
    }

    private func page(_ title: String, _ rows: [Widget]) {
        let box = gtkBox(true, spacing: 8)
        gtk_container_set_border_width(gcast(raw(box)), 12)
        for row in rows { pack(box, row) }
        gtk_notebook_append_page(gcast(raw(notebook)), box, gtkLabel(title))
    }

    private func row(_ title: String, _ control: Widget) -> Widget {
        let box = gtkBox(false, spacing: 8)
        pack(box, gtkLabel(title))
        pack(box, control)
        return box
    }

    // MARK: - Pages

    private func build() {
        typealias P = Preferences
        page("New Document", [
            row("Format (Line ending):", choice(Self.lineEndings, \P.newDocLineEnding, name: "newDocLineEnding")),
            row("Encoding:", choice(Self.encodings, \P.newDocEncoding, name: "newDocEncoding")),
            row("Default language:", choice(languages.map { ($0.title, $0.name) }, \P.newDocLanguage, name: "newDocLanguage")),
        ])
        page("Editing", [
            row("Current line indicator:", choice([("None", P.CurrentLineIndicator.none), ("Highlight background", .highlight), ("Frame", .frame)],
                                                  \P.currentLineIndicator, name: "currentLineIndicator")),
            row("Frame width:", number(\P.currentLineFrameWidth, name: "currentLineFrameWidth", range: 1...6,
                                       enabled: { $0.currentLineIndicator == .frame })),
            row("Caret width:", choice([("0", 0), ("1", 1), ("2", 2), ("3", 3), ("Block", 4), ("Block After", 5)], \P.caretWidth, name: "caretWidth")),
            row("Caret blink rate (ms, 0 = none):", number(\P.caretBlinkRate, name: "caretBlinkRate", range: 0...2500)),
            row("Line wrap:", choice([("Default", P.LineWrap.default), ("Aligned", .aligned), ("Indent", .indent)], \P.lineWrap, name: "lineWrap")),
            row("Line spacing (pixels):", choice(P.lineSpacingChoices.map { (String($0), $0) }, \P.lineSpacing, name: "lineSpacing")),
            check("Enable virtual space", \P.virtualSpace, name: "virtualSpace"),
            check("Enable scrolling beyond last line", \P.scrollBeyondLastLine, name: "scrollBeyondLastLine"),
            check("Enable drag && drop", \P.dragAndDrop, name: "dragAndDrop"),
            check("Enable Multi-Editing (Ctrl+Mouse click/selection)", \P.multiEditing, name: "multiEditing"),
            check("Display EOL as rounded boxes", \P.eolRounded, name: "eolRounded"),
        ])
        let edges = gtk_entry_new()!
        onSignal(raw(edges), "changed") { [weak self] in
            self?.update { $0.edgeColumns = Self.parseColumns(entryText(edges)) }
        }
        loaders.append {
            let text = Preferences.current.edgeColumns.map(String.init).joined(separator: " ")
            if Self.parseColumns(entryText(edges)) != Preferences.current.edgeColumns { setEntryText(edges, text) }
        }
        controls["edgeColumns"] = edges
        page("Margins/Border/Edge", [
            row("Folder margin style:", choice([("Simple", P.FoldMarkStyle.simple), ("Arrow", .arrow), ("Circle tree", .circle),
                                                ("Box tree", .box), ("None", .none)], \P.foldMarkStyle, name: "foldMarkStyle")),
            check("Display line number", \P.showLineNumbers, name: "showLineNumbers"),
            check("Dynamic width", \P.lineNumberDynamicWidth, name: "lineNumberDynamicWidth", enabled: { $0.showLineNumbers }),
            check("Display bookmark", \P.showBookmarkMargin, name: "showBookmarkMargin"),
            row("Vertical edge columns:", edges),
            check("Background mode", \P.edgeBackgroundMode, name: "edgeBackgroundMode", enabled: { $0.edgeColumns.count == 1 }),
            row("Padding left:", number(\P.paddingLeft, name: "paddingLeft", range: 0...30)),
            row("Padding right:", number(\P.paddingRight, name: "paddingRight", range: 0...30)),
        ])
        page("Indentation", buildIndentation())
        page("Searching", [
            row("Auto-check In selection from (characters, 0 = never):", number(\P.inSelectionThreshold, name: "inSelectionThreshold", range: 0...1024)),
            check("Fill Find Field with Selected Text", \P.fillFindWithSelection, name: "fillFindWithSelection"),
            row("Max characters:", number(\P.fillFindMaxCharacters, name: "fillFindMaxCharacters", range: 1...16383,
                                          enabled: { $0.fillFindWithSelection })),
            check("Select Word Under Caret when Nothing Selected", \P.selectWordUnderCaret, name: "selectWordUnderCaret",
                  enabled: { $0.fillFindWithSelection }),
            check("Find dialog remains open after search that outputs to results window", \P.findDialogStaysOpen, name: "findDialogStaysOpen"),
            check("Confirm Replace All in All Opened Documents", \P.confirmReplaceInAllOpened, name: "confirmReplaceInAllOpened"),
            check("Replace: Don't move to the following occurrence", \P.replaceStopsWithoutFindingNext, name: "replaceStopsWithoutFindingNext"),
        ])
        page("Misc.", [
            row("Max. number of recent files:", number(\P.maxRecentFiles, name: "maxRecentFiles", range: 0...30)),
            check("Show the document's full path in the title bar", \P.showFullPathInTitle, name: "showFullPathInTitle"),
            check("SQL: treat backslash as escape character", \P.sqlBackslashEscapes, name: "sqlBackslashEscapes"),
            check("Check for updates automatically", \P.checkForUpdatesAutomatically, name: "checkForUpdatesAutomatically"),
        ])
        let box = gtkBox(true, spacing: 8)
        pack(box, notebook, expand: true)
        let close = gtkButton("_Close") { [weak self] in self.map { gtk_widget_hide($0.window) } }
        gtk_widget_set_halign(close, GTK_ALIGN_END)
        pack(box, close)
        gtk_container_add(gcast(raw(window)), box)
    }

    // MARK: - Indentation (per language, or the default)

    private(set) var indentLanguageChoice: Widget!
    private(set) var useDefaultBox: Widget!
    private(set) var indentSize: Widget!
    private(set) var spacesBox: Widget!
    private(set) var backspaceUnindentBox: Widget!

    /// The language chosen on the Indentation page (nil = [Default]).
    var indentLanguage: String? {
        let index = choiceIndex(indentLanguageChoice)
        return index <= 0 ? nil : indentLanguages[index - 1].name
    }

    private func buildIndentation() -> [Widget] {
        indentLanguageChoice = gtkChoice(["[Default]"] + indentLanguages.map(\.title), selected: 0) { [weak self] in self?.load() }
        useDefaultBox = gtkCheck("Use default value") { [weak self] in self?.indentationChanged() }
        indentSize = gtkSpin(min: 1, max: 127, value: 4) { [weak self] in self?.indentationChanged() }
        spacesBox = gtkCheck("Replace tabs by spaces") { [weak self] in self?.indentationChanged() }
        backspaceUnindentBox = gtkCheck("Backspace key unindents instead of removing single space") { [weak self] in self?.indentationChanged() }
        loaders.append { [weak self] in
            guard let self else { return }
            let p = Preferences.current
            let language = self.indentLanguage
            let setting = language.map { p.tabs(for: $0) } ?? p.defaultTabs
            let usesDefault = language.map { p.languageTabs[$0] == nil } ?? false
            setVisible(self.useDefaultBox, language != nil)
            setOn(self.useDefaultBox, usesDefault)
            setSpinValue(self.indentSize, setting.size)
            setOn(self.spacesBox, setting.useSpaces)
            setOn(self.backspaceUnindentBox, setting.backspaceUnindent)
            for control in [self.indentSize!, self.spacesBox!, self.backspaceUnindentBox!] { setEnabled(control, !usesDefault) }
        }
        return [row("Language:", indentLanguageChoice), useDefaultBox, row("Indent size:", indentSize), spacesBox, backspaceUnindentBox]
    }

    private func indentationChanged() {
        guard !isLoading else { return }
        let language = indentLanguage
        let setting = Preferences.TabSetting(size: spinValue(indentSize), useSpaces: isOn(spacesBox), backspaceUnindent: isOn(backspaceUnindentBox))
        let useDefault = isOn(useDefaultBox)
        update { p in
            if let language {
                p.languageTabs[language] = useDefault ? nil : setting
            } else {
                p.defaultTabs = setting
            }
        }
    }

    /// Column markers: the decimal numbers typed, 1…8192.
    static func parseColumns(_ text: String) -> [Int] {
        text.split(whereSeparator: { !$0.isNumber }).compactMap { Int($0) }.filter { (1...8192).contains($0) }
    }
}
