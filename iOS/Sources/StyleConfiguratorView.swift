import SwiftUI

/// upstream's Style Configurator on iOS (MAC-103): the shared StyleConfiguratorCore as a SwiftUI
/// screen. Theme, language and style; colours, font, size and bold / italic / underline where the
/// theme file has them; extensions and user keywords; Global override. Edits preview at once in
/// every document; Save & Close writes the theme, Cancel puts everything back.
final class StyleConfiguratorModel: StyleConfiguratorCore, ObservableObject {
    var onPresent: () -> Void = {}
    var onDismiss: () -> Void = {}

    override func themeDidLoad() { objectWillChange.send() }
    override func stylesDidChange() { objectWillChange.send() }
    override func controlsDidChange() { objectWillChange.send() }
    override func present() { onPresent() }
    override func dismiss() { onDismiss() }

    static func color(_ bgr: Int?) -> Color {
        guard let bgr else { return .clear }
        let c = components(bgr)
        return Color(red: c.red, green: c.green, blue: c.blue)
    }

    static func bgr(_ color: Color) -> Int {
        var r: CGFloat = 0, g: CGFloat = 0, b: CGFloat = 0, a: CGFloat = 0
        UIColor(color).getRed(&r, green: &g, blue: &b, alpha: &a)
        return bgr(red: Double(r), green: Double(g), blue: Double(b))
    }

    /// The fonts offered: iOS's monospaced families (a theme may name any font).
    static let fontNames = ["", "Menlo", "Courier New", "Courier", "SF Mono", "American Typewriter"]
}

struct StyleConfiguratorView: View {
    @ObservedObject var model: StyleConfiguratorModel

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    Picker("Theme", selection: Binding(get: { model.themeName }, set: { model.switchTheme(to: $0) })) {
                        ForEach(model.themeNames, id: \.self) { Text($0).tag($0) }
                    }
                    Picker("Language", selection: Binding(get: { model.language ?? "" }, set: { model.selectLanguage($0.isEmpty ? nil : $0) })) {
                        Text(StyleConfiguratorCore.globalStylesTitle).tag("")
                        ForEach(model.languages, id: \.name) { Text($0.description).tag($0.name) }
                    }
                    Picker("Style", selection: Binding(get: { model.styleName ?? "" }, set: { model.selectStyle($0) })) {
                        ForEach(model.styles, id: \.self) { Text($0).tag($0) }
                    }
                }
                let c = model.controls
                Section(c.description) {
                    ColorPicker("Foreground colour", selection: Binding(get: { StyleConfiguratorModel.color(c.foreground ?? 0) },
                                                                        set: { model.setForeground(StyleConfiguratorModel.bgr($0)) }),
                                supportsOpacity: false)
                        .disabled(c.foreground == nil)
                    ColorPicker("Background colour", selection: Binding(get: { StyleConfiguratorModel.color(c.background ?? 0xFFFFFF) },
                                                                        set: { model.setBackground(StyleConfiguratorModel.bgr($0)) }),
                                supportsOpacity: false)
                        .disabled(c.background == nil)
                    Group {
                        Picker("Font name", selection: Binding(get: { c.fontName }, set: { model.setFontName($0) })) {
                            ForEach(Array(Set(StyleConfiguratorModel.fontNames + [c.fontName])).sorted(), id: \.self) { Text($0.isEmpty ? "(none)" : $0).tag($0) }
                        }
                        Picker("Size", selection: Binding(get: { c.fontSize }, set: { model.setFontSize($0) })) {
                            ForEach(Array(Set(StyleConfiguratorCore.fontSizes + [c.fontSize])).sorted { (Int($0) ?? 0) < (Int($1) ?? 0) }, id: \.self) {
                                Text($0.isEmpty ? "(none)" : $0).tag($0)
                            }
                        }
                        Toggle("Bold", isOn: Binding(get: { c.bold }, set: { model.setFontStyle(bit: 1, on: $0) }))
                        Toggle("Italic", isOn: Binding(get: { c.italic }, set: { model.setFontStyle(bit: 2, on: $0) }))
                        Toggle("Underline", isOn: Binding(get: { c.underline }, set: { model.setFontStyle(bit: 4, on: $0) }))
                    }
                    .disabled(!c.fontEnabled)
                }
                if c.showsExtensions {
                    Section("Extensions") {
                        LabeledContent("Default ext.", value: c.defaultExtensions)
                        TextField("User ext.", text: Binding(get: { c.userExtensions }, set: { model.setUserExtensions($0) }))
                            .textInputAutocapitalization(.never).autocorrectionDisabled()
                    }
                }
                if c.showsKeywords {
                    Section("Default keywords") { Text(c.defaultKeywords).font(.caption.monospaced()).textSelection(.enabled) }
                    Section("User-defined keywords") {
                        TextEditor(text: Binding(get: { c.userKeywords }, set: { model.setUserKeywords($0) }))
                            .font(.body.monospaced()).frame(minHeight: 100)
                            .textInputAutocapitalization(.never).autocorrectionDisabled()
                    }
                }
                if c.showsOverride {
                    Section("Global override") {
                        let o = c.override
                        let flags = [o.foreground, o.background, o.font, o.fontSize, o.bold, o.italic, o.underline]
                        ForEach(Array(StyleConfiguratorCore.overrideTitles.enumerated()), id: \.offset) { index, title in
                            Toggle(title, isOn: Binding(get: { flags[index] }, set: { model.setOverride(index, $0) }))
                        }
                    }
                }
            }
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .principal) {
                    Text("Style Configurator").font(.headline).lineLimit(1).minimumScaleFactor(0.6)
                }
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { model.cancel() } }
                ToolbarItem(placement: .confirmationAction) { Button("Save & Close") { model.saveAndClose() } }
            }
        }
    }
}
