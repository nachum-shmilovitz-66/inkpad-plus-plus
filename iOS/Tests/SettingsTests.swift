import SwiftUI
import XCTest
@testable import Inkpad

/// Settings, themes and the Style Configurator on iOS (MAC-103): the shared StyleConfiguratorCore
/// behind the SwiftUI screen, the Preferences model, the View and Settings menus and their keys.
@MainActor
final class StyleConfiguratorModelTests: XCTestCase {
    private var root: URL!
    private var themes: ThemeManager!
    private var defaults: UserDefaults!
    private var model: StyleConfiguratorModel!
    private var shown = 0
    private var dismissed = 0
    private var changes = 0

    override func setUpWithError() throws {
        root = FileManager.default.temporaryDirectory.appendingPathComponent("StyleTests-\(UUID().uuidString)")
        defaults = UserDefaults(suiteName: "app.inkpad.Inkpad.tests.style.\(UUID().uuidString)")
        themes = ThemeManager(defaults: defaults, supportDirectory: root, preferredDefault: ThemeManager.defaultName)
        model = StyleConfiguratorModel(themes: themes, defaults: defaults)
        model.onPresent = { [unowned self] in shown += 1 }
        model.onDismiss = { [unowned self] in dismissed += 1 }
    }

    override func tearDownWithError() throws {
        try? FileManager.default.removeItem(at: root)
    }

    func testOpeningLoadsTheSelectedThemeAndItsGlobalStyles() throws {
        let cancellable = model.objectWillChange.sink { [unowned self] _ in changes += 1 }
        model.open()
        XCTAssertEqual(shown, 1)
        XCTAssertEqual(model.themeName, themes.selectedName)
        XCTAssertTrue(model.themeNames.contains(ThemeManager.defaultName))
        XCTAssertNil(model.language)
        XCTAssertFalse(model.languages.isEmpty)
        XCTAssertEqual(model.styleName, model.styles.first)
        XCTAssertEqual(model.controls.description, "Global Styles: \(model.styles.first!)")
        XCTAssertFalse(model.controls.showsExtensions, "Global Styles have no extensions")
        XCTAssertGreaterThan(changes, 0, "the SwiftUI view is told to redraw")
        cancellable.cancel()
    }

    func testControlsFollowTheStyleAttributes() throws {
        model.open()
        model.selectLanguage("cpp")
        XCTAssertEqual(model.language, "cpp")
        XCTAssertTrue(model.controls.showsExtensions)
        XCTAssertTrue(model.controls.defaultExtensions.contains("cpp"))
        model.selectStyle("INSTRUCTION WORD")
        XCTAssertTrue(model.controls.showsKeywords, "a keyword style shows its keywords")
        XCTAssertTrue(model.controls.defaultKeywords.contains("int"))
        XCTAssertTrue(model.controls.fontEnabled)
        XCTAssertNotNil(model.controls.foreground)
        XCTAssertTrue(model.controls.description.hasSuffix(": INSTRUCTION WORD"))
    }

    func testEditsPreviewThenCancelRestores() {
        model.open()
        model.selectStyle("Default Style")
        model.setForeground(0x0000FF)
        XCTAssertEqual(themes.current.global("Default Style")?.foreground, 0x0000FF, "previews at once")
        model.setFontStyle(bit: 1, on: true)
        XCTAssertEqual((model.editing?.fontStyle(StyleDocument.Ref(language: nil, name: "Default Style")) ?? 0) & 1, 1)
        model.cancel()
        XCTAssertEqual(dismissed, 1)
        XCTAssertNil(model.editing)
        XCTAssertNotEqual(themes.current.global("Default Style")?.foreground, 0x0000FF, "Cancel restores")
    }

    func testSaveAndCloseWritesTheUserStylers() {
        model.open()
        model.selectStyle("Default Style")
        model.setForeground(0x00AA00)
        model.setFontSize("14")
        model.saveAndClose()
        XCTAssertEqual(dismissed, 1)
        XCTAssertTrue(FileManager.default.fileExists(atPath: root.appendingPathComponent("stylers.xml").path))
        XCTAssertEqual(themes.current.global("Default Style")?.foreground, 0x00AA00)
    }

    func testUserKeywordsAndExtensionsAreEdited() {
        model.open()
        model.selectLanguage("cpp")
        model.selectStyle("INSTRUCTION WORD")
        model.setUserKeywords("alpha beta")
        model.setUserExtensions("cxx2")
        XCTAssertEqual(model.editing?.userKeywords(StyleDocument.Ref(language: "cpp", name: "INSTRUCTION WORD")), "alpha beta")
        XCTAssertEqual(model.editing?.userExtensions("cpp"), "cxx2")
        model.cancel()
    }

    func testGlobalOverrideAndCancel() {
        model.open()
        model.selectStyle("Global override")
        XCTAssertTrue(model.controls.showsOverride)
        model.setOverride(4, true)
        XCTAssertTrue(GlobalOverride.load(defaults).bold)
        XCTAssertTrue(model.controls.override.bold, "the toggle follows")
        model.cancel()
        XCTAssertFalse(GlobalOverride.load(defaults).bold, "Cancel puts the override back")
    }

    func testSwitchingWithUnsavedEditsAsks() throws {
        model.open()
        var asked: [String] = []
        model.askToSaveBeforeSwitching = { asked.append($0); return false }
        model.selectStyle("Default Style")
        model.setForeground(0x0000AA)
        let other = try XCTUnwrap(model.themeNames.first { $0 != ThemeManager.defaultName })
        model.switchTheme(to: other)
        XCTAssertEqual(asked, [ThemeManager.defaultName])
        XCTAssertEqual(model.themeName, other)
        XCTAssertNil(model.language, "a new theme starts at Global Styles")
        model.cancel()
    }

    func testColourConversions() {
        XCTAssertEqual(StyleConfiguratorModel.bgr(StyleConfiguratorModel.color(0x123456)), 0x123456)
        let c = StyleConfiguratorCore.components(0x0000FF)
        XCTAssertEqual(c.red, 1)
        XCTAssertEqual(c.blue, 0)
        XCTAssertEqual(StyleConfiguratorCore.bgr(red: 0, green: 0, blue: 1), 0xFF0000)
    }

    func testTheScreenBuilds() {
        model.open()
        let host = UIHostingController(rootView: StyleConfiguratorView(model: model))
        host.view.frame = CGRect(x: 0, y: 0, width: 390, height: 844)
        host.view.layoutIfNeeded()
        XCTAssertNotNil(host.view)
    }
}

@MainActor
final class PreferencesModelTests: XCTestCase {
    private var saved: Preferences!

    override func setUp() {
        saved = Preferences.current
    }

    override func tearDown() {
        let saved = saved!
        Preferences.update { $0 = saved }
    }

    func testBindingsWriteTheSharedPreferencesAndPostTheChange() {
        let model = PreferencesModel()
        let posted = expectation(forNotification: Preferences.didChange, object: nil)
        model.binding(\.showLineNumbers).wrappedValue = false
        wait(for: [posted], timeout: 1)
        XCTAssertFalse(Preferences.current.showLineNumbers)
        XCTAssertFalse(model.prefs.showLineNumbers)
        model.binding(\.caretWidth).wrappedValue = 3
        XCTAssertEqual(Preferences.current.caretWidth, 3)
    }

    func testIndentationPerLanguage() {
        let model = PreferencesModel()
        model.indentLanguage = "python"
        XCTAssertTrue(model.indentUsesDefault)
        model.setIndentUsesDefault(false)
        model.setIndent { $0.useSpaces = true; $0.size = 2 }
        XCTAssertEqual(Preferences.current.languageTabs["python"]?.useSpaces, true)
        XCTAssertEqual(Preferences.current.languageTabs["python"]?.size, 2)
        XCTAssertFalse(model.indentUsesDefault)
        model.setIndentUsesDefault(true)
        XCTAssertNil(Preferences.current.languageTabs["python"])
        model.indentLanguage = nil
        model.setIndent { $0.size = 6 }
        XCTAssertEqual(Preferences.current.defaultTabs.size, 6)
    }

    func testEdgeColumnParsing() {
        XCTAssertEqual(PreferencesModel.parseColumns("80 120"), [80, 120])
        XCTAssertEqual(PreferencesModel.parseColumns("0, 8193 ,5"), [5])
        XCTAssertEqual(PreferencesModel.parseColumns(""), [])
    }

    func testTheLanguageListStartsWithNormalTextThenSorts() {
        let titles = PreferencesModel.languages.map(\.title)
        XCTAssertEqual(PreferencesModel.languages.first?.name, "normal")
        XCTAssertEqual(Array(titles.dropFirst()), titles.dropFirst().sorted { $0.localizedCaseInsensitiveCompare($1) == .orderedAscending })
    }

    func testFileStatusSettingsAreWritable() {
        let enabled = FileStatusPreferences.isEnabled, silent = FileStatusPreferences.updateSilently
        defer { FileStatusPreferences.isEnabled = enabled; FileStatusPreferences.updateSilently = silent }
        FileStatusPreferences.isEnabled = false
        FileStatusPreferences.updateSilently = true
        XCTAssertFalse(FileStatusPreferences.isEnabled)
        XCTAssertTrue(FileStatusPreferences.updateSilently)
    }

    func testTheSettingsScreenBuilds() {
        let host = UIHostingController(rootView: SettingsView(model: PreferencesModel()))
        host.view.frame = CGRect(x: 0, y: 0, width: 390, height: 844)
        host.view.layoutIfNeeded()
        XCTAssertNotNil(host.view)
    }
}

@MainActor
final class ViewAndSettingsMenuTests: XCTestCase {
    private var editor: EditorViewController!

    override func setUp() {
        editor = EditorViewController()
        editor.loadViewIfNeeded()
        editor.view.frame = CGRect(x: 0, y: 0, width: 390, height: 844)
        editor.view.layoutIfNeeded()
    }

    private func titles(_ menu: UIMenu) -> [String] {
        menu.children.flatMap { element -> [String] in
            if let sub = element as? UIMenu, sub.options.contains(.displayInline) { return titles(sub) }
            return [element.title]
        }
    }

    func testTheViewMenuTogglesFollowTheEditor() {
        XCTAssertEqual(titles(editor.makeViewMenu()), ["Show All Characters", "Word Wrap", "Zoom In", "Zoom Out", "Restore Default Zoom",
                                                       "Folder as Workspace", "Document Map", "Function List",
                                                       "Move to Other View", "Clone to Other View", "Switch to Other View",
                                                       "Synchronize Vertical Scrolling", "Synchronize Horizontal Scrolling"])
        XCTAssertFalse(editor.showsAllCharacters)
        editor.toggleShowAllCharacters()
        XCTAssertTrue(editor.showsAllCharacters)
        XCTAssertEqual(editor.document.view.send(SCI_GETVIEWEOL), 1)
        XCTAssertEqual((editor.makeViewMenu().children[0] as? UIAction)?.state, .on)
        editor.toggleShowAllCharacters()
        XCTAssertFalse(editor.showsAllCharacters)
        let wrapped = editor.wrapsWords
        editor.toggleWordWrap()
        XCTAssertNotEqual(editor.wrapsWords, wrapped)
        editor.toggleWordWrap()
    }

    func testZoomCommands() {
        editor.zoomInCommand()
        XCTAssertEqual(editor.document.view.send(SCI_GETZOOM), 1)
        editor.zoomOutCommand()
        editor.zoomOutCommand()
        XCTAssertEqual(editor.document.view.send(SCI_GETZOOM), -1)
        editor.restoreZoomCommand()
        XCTAssertEqual(editor.document.view.send(SCI_GETZOOM), 0)
    }

    func testTheSettingsMenuListsThemesAndOpensTheScreens() throws {
        let menu = editor.makeSettingsMenu()
        XCTAssertEqual(menu.children.map(\.title), ["Theme", "Style Configurator…", "Shortcut Mapper…", "Settings…"])
        let themes = try XCTUnwrap(menu.children.first as? UIMenu)
        XCTAssertEqual(themes.children.map(\.title), ThemeManager.shared.available.map(\.name))
        let checked = themes.children.compactMap { $0 as? UIAction }.filter { $0.state == .on }.map(\.title)
        XCTAssertEqual(checked, [ThemeManager.shared.selectedName])
    }

    func testTheStyleConfiguratorPresentsAndCancels() {
        var presented = false
        editor.styleConfigurator.onPresent = { presented = true }
        editor.showStyleConfigurator()
        XCTAssertTrue(presented)
        XCTAssertNotNil(editor.styleConfigurator.editing)
        editor.styleConfigurator.cancel()
        XCTAssertNil(editor.styleConfigurator.editing)
    }

    func testAThemeChangeRestylesEveryDocument() throws {
        editor.toggleShowAllCharacters()  // unrelated state survives
        let before = editor.document.view.send(SCI_STYLEGETFORE, Int(STYLE_DEFAULT))
        let doc = try XCTUnwrap(ThemeManager.shared.url(of: ThemeManager.shared.selectedName).flatMap { try? StyleDocument(url: $0) })
        doc.setForeground(StyleDocument.Ref(language: nil, name: "Default Style"), 0x0000FF)
        ThemeManager.shared.preview(doc.theme)
        defer { ThemeManager.shared.preview(nil) }
        let deadline = Date().addingTimeInterval(1)
        while editor.document.view.send(SCI_STYLEGETFORE, Int(STYLE_DEFAULT)) == before, Date() < deadline {
            RunLoop.main.run(until: Date().addingTimeInterval(0.02))
        }
        XCTAssertEqual(editor.document.view.send(SCI_STYLEGETFORE, Int(STYLE_DEFAULT)), 0x0000FF)
    }

    func testFontsIOSLacksBecomeMenlo() {
        XCTAssertEqual(ScintillaView.availableFontFamily("DejaVu Sans Mono"), "Menlo")
        XCTAssertEqual(ScintillaView.availableFontFamily("Courier New"), "Courier New")
        XCTAssertEqual(ScintillaView.availableFontFamily("Menlo"), "Menlo")
        let view = editor.document.view
        view.send(SCI_STYLESETFONT, 40, string: "Consolas")
        var buffer = [CChar](repeating: 0, count: 64)
        buffer.withUnsafeMutableBufferPointer { _ = view.message(UInt32(SCI_STYLEGETFONT), wParam: 40, lParam: Int(bitPattern: $0.baseAddress)) }
        XCTAssertEqual(String(cString: buffer), "Menlo")
    }

    func testKeyCommands() {
        let commands = editor.keyCommands ?? []
        for (input, modifiers) in [("+", UIKeyModifierFlags.command), ("-", .command), ("0", .command), (",", .command)] {
            XCTAssertTrue(commands.contains { $0.input == input && $0.modifierFlags == modifiers }, "⌘\(input)")
        }
    }
}
