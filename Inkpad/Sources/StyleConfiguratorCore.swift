#if os(Linux) || os(iOS)
import Foundation

/// The platform-neutral part of upstream's Style Configurator (MAC-94 on Linux, shared since MAC-103
/// for iOS): the theme being edited, its languages and styles, the selected style's attributes, and
/// the edits, which patch the theme XML in place (the shared StyleDocument) and preview live
/// everywhere. Save & Close writes it (Default → the user's stylers.xml, other themes → the user's
/// themes folder); Cancel puts everything back. Linux's window and iOS's screen subclass it and show
/// `controls`; the Mac keeps its AppKit StyleConfiguratorController, so the file is empty there.
class StyleConfiguratorCore {
    static let globalStylesTitle = "Global Styles"
    static let fontSizes = ["", "5", "6", "7", "8", "9", "10", "11", "12", "14", "16", "18", "20", "22", "24", "26", "28"]
    static let overrideTitles = ["Enable global foreground colour", "Enable global background colour", "Enable global font",
                                 "Enable global font size", "Enable global bold font style", "Enable global italic font style",
                                 "Enable global underline font style"]

    let themes: ThemeManager
    let defaults: UserDefaults
    private(set) var editing: StyleDocument?
    private(set) var themeName = ""
    private(set) var language: String?
    private(set) var languages: [(name: String, description: String)] = []
    private(set) var styles: [String] = []
    private(set) var styleName: String?
    private var overrideAtOpen = GlobalOverride()
    /// Asked before switching away from a theme with unsaved edits. Tests replace it.
    var askToSaveBeforeSwitching: (String) -> Bool = { _ in true }

    init(themes: ThemeManager = .shared, defaults: UserDefaults = AppEnvironment.defaults) {
        self.themes = themes
        self.defaults = defaults
    }

    // MARK: - Hooks for the platform's controls

    /// The theme list, the language list or both changed (a theme was loaded).
    func themeDidLoad() {}
    /// The style list changed (another language).
    func stylesDidChange() {}
    /// The selected style changed, or its attributes did: show `controls`.
    func controlsDidChange() {}
    /// Puts the configurator on screen, or takes it off.
    func present() {}
    func dismiss() {}

    // MARK: - What the controls show

    /// upstream's setVisualFromStyleList: a control is live only where the file has the attribute.
    struct Controls: Equatable {
        var description = ""
        /// nil: the style has no such colour, and the control is off.
        var foreground: Int?
        var background: Int?
        var fontEnabled = false
        var fontName = ""
        var fontSize = ""
        var bold = false
        var italic = false
        var underline = false
        /// Extensions: shown for a language's styles.
        var showsExtensions = false
        var defaultExtensions = ""
        var userExtensions = ""
        /// Keywords: shown for a style with a keyword class.
        var showsKeywords = false
        var defaultKeywords = ""
        var userKeywords = ""
        /// Global override: shown for Global Styles › Global override.
        var showsOverride = false
        var override = GlobalOverride()
    }

    private(set) var controls = Controls()

    var themeNames: [String] { themes.available.map(\.name) }

    // MARK: - Opening and selection

    func open() {
        overrideAtOpen = GlobalOverride.load(defaults)
        load(theme: themes.selectedName)
        present()
    }

    private func load(theme name: String) {
        themeName = name
        editing = themes.url(of: name).flatMap { try? StyleDocument(url: $0) }
        languages = editing?.languages ?? []
        themeDidLoad()
        selectLanguage(nil)
    }

    func selectLanguage(_ name: String?) {
        language = name
        styles = editing?.styleNames(language: name) ?? []
        stylesDidChange()
        selectStyle(styles.first)
    }

    func selectStyle(_ name: String?) {
        styleName = name
        refreshControls()
    }

    var ref: StyleDocument.Ref? { styleName.map { StyleDocument.Ref(language: language, name: $0) } }

    var languageTitle: String {
        language.flatMap { l in languages.first { $0.name == l }?.description } ?? Self.globalStylesTitle
    }

    func refreshControls() {
        guard let editing, let ref else { controls = Controls(); controlsDidChange(); return }
        var c = Controls()
        c.description = "\(languageTitle): \(ref.name)"
        c.foreground = editing.foreground(ref)
        c.background = editing.background(ref)
        c.fontEnabled = editing.has(ref, "fontName")
        c.fontName = editing.attribute(ref, "fontName") ?? ""
        c.fontSize = editing.attribute(ref, "fontSize") ?? ""
        let style = editing.fontStyle(ref)
        c.bold = style & 1 != 0
        c.italic = style & 2 != 0
        c.underline = style & 4 != 0
        c.showsExtensions = language != nil
        if let language {
            c.defaultExtensions = LanguageCatalog.shared.languages[language]?.extensions.joined(separator: " ") ?? ""
            c.userExtensions = editing.userExtensions(language)
        }
        if let keywordClass = editing.attribute(ref, "keywordClass") {
            c.showsKeywords = true
            if let index = keywordClassIndex(keywordClass) {
                c.defaultKeywords = language.flatMap { LanguageCatalog.shared.languages[$0]?.keywords[index] } ?? ""
                c.userKeywords = editing.userKeywords(ref)
            }
        }
        c.showsOverride = language == nil && ref.name == "Global override"
        c.override = GlobalOverride.load(defaults)
        controls = c
        controlsDidChange()
    }

    // MARK: - Editing (each change previews at once)

    private func changed() {
        guard let editing else { return }
        themes.preview(editing.theme)
    }

    func setForeground(_ bgr: Int) { edit { $0.setForeground($1, bgr) } }
    func setBackground(_ bgr: Int) { edit { $0.setBackground($1, bgr) } }
    func setFontName(_ name: String) { edit { $0.setFontName($1, name) } }
    func setFontSize(_ text: String) { edit { $0.setFontSize($1, Int(text)) } }
    func setFontStyle(bit: Int, on: Bool) { edit { $0.setFontStyle($1, bit: bit, on: on) } }
    func setUserKeywords(_ words: String) { edit { $0.setUserKeywords($1, words) } }
    func setUserExtensions(_ text: String) {
        guard let language else { return }
        editing?.setUserExtensions(language, text)
        changed()
    }

    private func edit(_ change: (StyleDocument, StyleDocument.Ref) -> Void) {
        guard let editing, let ref else { return }
        change(editing, ref)
        changed()
    }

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
        controls.override = o
        controlsDidChange()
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
        dismiss()
    }

    func cancel() {
        overrideAtOpen.save(defaults)
        editing = nil
        themes.preview(nil)
        dismiss()
    }

    // MARK: - Colours

    /// Scintilla's BGR colour as red, green and blue fractions.
    static func components(_ bgr: Int) -> (red: Double, green: Double, blue: Double) {
        (Double(bgr & 0xFF) / 255, Double((bgr >> 8) & 0xFF) / 255, Double((bgr >> 16) & 0xFF) / 255)
    }

    static func bgr(red: Double, green: Double, blue: Double) -> Int {
        let r = Int((red * 255).rounded()), g = Int((green * 255).rounded()), b = Int((blue * 255).rounded())
        return r | (g << 8) | (b << 16)
    }
}
#endif
