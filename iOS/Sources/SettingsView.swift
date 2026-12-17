import SwiftUI

/// upstream's Preferences on iOS (MAC-103): the shared `Preferences`, page by page (New Document,
/// Editing, Margins/Border/Edge, Indentation, Searching, File Status, Misc.), each control bound to
/// one setting and applied to every open document at once, as on the desktop.
final class PreferencesModel: ObservableObject {
    @Published private(set) var prefs = Preferences.current

    func binding<T>(_ key: WritableKeyPath<Preferences, T>) -> Binding<T> {
        Binding(get: { self.prefs[keyPath: key] }, set: { value in self.update { $0[keyPath: key] = value } })
    }

    func update(_ change: (inout Preferences) -> Void) {
        Preferences.update(change)
        prefs = Preferences.current
    }

    /// The Language menu's languages: Normal Text first, then by title (as the desktop's Settings).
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

    static let lineEndings: [(String, LineEnding)] = [("Windows (CR LF)", .crlf), ("Unix (LF)", .lf), ("Macintosh (CR)", .cr)]
    static let encodings: [(String, Preferences.NewDocEncoding)] = [
        ("ANSI", .ansi), ("UTF-8", .utf8), ("UTF-8 with BOM", .utf8BOM), ("UTF-16 Big Endian with BOM", .utf16BE),
        ("UTF-16 Little Endian with BOM", .utf16LE),
    ]

    /// Column markers: the decimal numbers typed, 1…8192.
    static func parseColumns(_ text: String) -> [Int] {
        text.split(whereSeparator: { !$0.isNumber }).compactMap { Int($0) }.filter { (1...8192).contains($0) }
    }

    // MARK: - Indentation (per language, or the default)

    /// The language the Indentation page edits; nil is [Default].
    @Published var indentLanguage: String?

    var indentSetting: Preferences.TabSetting {
        indentLanguage.map { prefs.tabs(for: $0) } ?? prefs.defaultTabs
    }

    var indentUsesDefault: Bool { indentLanguage.map { prefs.languageTabs[$0] == nil } ?? false }

    func setIndent(_ change: (inout Preferences.TabSetting) -> Void) {
        var setting = indentSetting
        change(&setting)
        let language = indentLanguage
        update { p in
            if let language { p.languageTabs[language] = setting } else { p.defaultTabs = setting }
        }
    }

    func setIndentUsesDefault(_ on: Bool) {
        guard let language = indentLanguage else { return }
        let setting = indentSetting
        update { $0.languageTabs[language] = on ? nil : setting }
    }
}

struct SettingsView: View {
    @ObservedObject var model: PreferencesModel
    var onDone: () -> Void = {}
    @State private var edgeText = ""
    @State private var fileStatus = FileStatusPreferences.isEnabled
    @State private var updateSilently = FileStatusPreferences.updateSilently

    private typealias P = Preferences

    var body: some View {
        NavigationStack {
            Form {
                NavigationLink("New Document") { newDocument }
                NavigationLink("Editing") { editing }
                NavigationLink("Margins/Border/Edge") { margins }
                NavigationLink("Indentation") { indentation }
                NavigationLink("Searching") { searching }
                NavigationLink("File Status Auto-Detection") { fileStatusPage }
                NavigationLink("Misc.") { misc }
            }
            .navigationTitle("Settings")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .confirmationAction) { Button("Done", action: onDone) } }
        }
    }

    private func choice<T: Hashable>(_ title: String, _ items: [(String, T)], _ key: WritableKeyPath<Preferences, T>) -> some View {
        Picker(title, selection: model.binding(key)) {
            ForEach(items, id: \.1) { Text($0.0).tag($0.1) }
        }
    }

    private func number(_ title: String, _ key: WritableKeyPath<Preferences, Int>, _ range: ClosedRange<Int>, step: Int = 1) -> some View {
        Stepper("\(title) \(model.prefs[keyPath: key])", value: model.binding(key), in: range, step: step)
    }

    private var newDocument: some View {
        Form {
            choice("Format (Line ending)", PreferencesModel.lineEndings, \P.newDocLineEnding)
            choice("Encoding", PreferencesModel.encodings, \P.newDocEncoding)
            choice("Default language", PreferencesModel.languages.map { ($0.title, $0.name) }, \P.newDocLanguage)
        }
        .navigationTitle("New Document")
    }

    private var editing: some View {
        Form {
            choice("Current line indicator", [("None", P.CurrentLineIndicator.none), ("Highlight background", .highlight), ("Frame", .frame)],
                   \P.currentLineIndicator)
            if model.prefs.currentLineIndicator == .frame { number("Frame width:", \P.currentLineFrameWidth, 1...6) }
            choice("Caret width", [("0", 0), ("1", 1), ("2", 2), ("3", 3), ("Block", 4), ("Block After", 5)], \P.caretWidth)
            number("Caret blink rate (ms, 0 = none):", \P.caretBlinkRate, 0...2500, step: 50)
            choice("Line wrap", [("Default", P.LineWrap.default), ("Aligned", .aligned), ("Indent", .indent)], \P.lineWrap)
            choice("Line spacing (pixels)", P.lineSpacingChoices.map { (String($0), $0) }, \P.lineSpacing)
            Toggle("Enable virtual space", isOn: model.binding(\P.virtualSpace))
            Toggle("Enable scrolling beyond last line", isOn: model.binding(\P.scrollBeyondLastLine))
            Toggle("Enable Multi-Editing", isOn: model.binding(\P.multiEditing))
            Toggle("Display EOL as rounded boxes", isOn: model.binding(\P.eolRounded))
        }
        .navigationTitle("Editing")
    }

    private var margins: some View {
        Form {
            choice("Folder margin style", [("Simple", P.FoldMarkStyle.simple), ("Arrow", .arrow), ("Circle tree", .circle),
                                           ("Box tree", .box), ("None", .none)], \P.foldMarkStyle)
            Toggle("Display line number", isOn: model.binding(\P.showLineNumbers))
            Toggle("Dynamic width", isOn: model.binding(\P.lineNumberDynamicWidth)).disabled(!model.prefs.showLineNumbers)
            Toggle("Display bookmark", isOn: model.binding(\P.showBookmarkMargin))
            TextField("Vertical edge columns (e.g. 80 120)", text: $edgeText)
                .keyboardType(.numbersAndPunctuation)
                .onAppear { edgeText = model.prefs.edgeColumns.map(String.init).joined(separator: " ") }
                .onChange(of: edgeText) { _, text in
                    let columns = PreferencesModel.parseColumns(text)
                    if columns != model.prefs.edgeColumns { model.update { $0.edgeColumns = columns } }
                }
            Toggle("Background mode", isOn: model.binding(\P.edgeBackgroundMode)).disabled(model.prefs.edgeColumns.count != 1)
            number("Padding left:", \P.paddingLeft, 0...30)
            number("Padding right:", \P.paddingRight, 0...30)
        }
        .navigationTitle("Margins/Border/Edge")
    }

    private var indentation: some View {
        Form {
            Picker("Language", selection: $model.indentLanguage) {
                Text("[Default]").tag(String?.none)
                ForEach(PreferencesModel.languages.dropFirst(), id: \.name) { Text($0.title).tag(String?.some($0.name)) }
            }
            if model.indentLanguage != nil {
                Toggle("Use default value", isOn: Binding(get: { model.indentUsesDefault }, set: { model.setIndentUsesDefault($0) }))
            }
            Group {
                Stepper("Indent size: \(model.indentSetting.size)",
                        value: Binding(get: { model.indentSetting.size }, set: { size in model.setIndent { $0.size = size } }), in: 1...127)
                Toggle("Replace tabs by spaces",
                       isOn: Binding(get: { model.indentSetting.useSpaces }, set: { on in model.setIndent { $0.useSpaces = on } }))
                Toggle("Backspace key unindents instead of removing single space",
                       isOn: Binding(get: { model.indentSetting.backspaceUnindent }, set: { on in model.setIndent { $0.backspaceUnindent = on } }))
            }
            .disabled(model.indentUsesDefault)
        }
        .navigationTitle("Indentation")
    }

    private var searching: some View {
        Form {
            number("Auto-check In selection from (characters, 0 = never):", \P.inSelectionThreshold, 0...1024, step: 16)
            Toggle("Fill Find Field with Selected Text", isOn: model.binding(\P.fillFindWithSelection))
            Group {
                number("Max characters:", \P.fillFindMaxCharacters, 1...16383, step: 64)
                Toggle("Select Word Under Caret when Nothing Selected", isOn: model.binding(\P.selectWordUnderCaret))
            }
            .disabled(!model.prefs.fillFindWithSelection)
            Toggle("Find dialog remains open after search that outputs to results window", isOn: model.binding(\P.findDialogStaysOpen))
            Toggle("Confirm Replace All in All Opened Documents", isOn: model.binding(\P.confirmReplaceInAllOpened))
            Toggle("Replace: Don't move to the following occurrence", isOn: model.binding(\P.replaceStopsWithoutFindingNext))
        }
        .navigationTitle("Searching")
    }

    private var fileStatusPage: some View {
        Form {
            Toggle("Enable", isOn: $fileStatus).onChange(of: fileStatus) { _, on in FileStatusPreferences.isEnabled = on }
            Toggle("Update silently", isOn: $updateSilently)
                .onChange(of: updateSilently) { _, on in FileStatusPreferences.updateSilently = on }
                .disabled(!fileStatus)
        }
        .navigationTitle("File Status Auto-Detection")
    }

    private var misc: some View {
        Form {
            number("Max. number of recent files:", \P.maxRecentFiles, 0...30)
            Toggle("Show the document's full path in the title", isOn: model.binding(\P.showFullPathInTitle))
            Toggle("SQL: treat backslash as escape character", isOn: model.binding(\P.sqlBackslashEscapes))
            Toggle("Scale font sizes (Windows points to iOS points)", isOn: model.binding(\P.scaleWindowsFontSizes))
        }
        .navigationTitle("Misc.")
    }
}
