@testable import Inkpad
import XCTest

/// Linux L4 (MAC-94): the Language and View menus, theme and preferences applied live, the
/// Preferences window and the Style Configurator, on real GTK widgets.
class AppearanceWindowTestCase: WindowTestCase {
    override func setUpWithError() throws {
        try super.setUpWithError()
        for key in ["Preferences", "GlobalOverride", "SelectedTheme"] { AppEnvironment.defaults.removeObject(forKey: key) }
        Preferences.resetCache()
    }

    override func tearDownWithError() throws {
        if let window {
            gtk_widget_destroy(window.preferencesWindow.window)
            gtk_widget_destroy(window.styleConfigurator.window)
        }
        ThemeManager.shared.preview(nil)
        for key in ["Preferences", "GlobalOverride", "SelectedTheme"] { AppEnvironment.defaults.removeObject(forKey: key) }
        Preferences.resetCache()
        try super.tearDownWithError()
    }
}

final class LanguageMenuWindowTests: AppearanceWindowTestCase {
    func testTheLanguageMenuHasEveryEntryAndRelexes() throws {
        var languages: [String] = []
        for entry in languageMenuEntries {
            switch entry {
            case .item(_, let language): languages.append(language)
            case .submenu(_, let items): languages.append(contentsOf: items.map(\.language))
            case .separator: break
            }
        }
        XCTAssertEqual(window.languageItems.count, Set(languages).count)
        let doc = document("int main() {}")
        let tag = try XCTUnwrap(languages.firstIndex(of: "cpp"))
        XCTAssertTrue(window.perform("selectLanguage:", tag: tag))
        XCTAssertEqual(doc.language.name, "cpp")
        XCTAssertEqual(doc.view.send(SCI_GETLEXER), Int(SCLEX_CPP))
        window.syncLanguageChecks()
        let item = try XCTUnwrap(window.languageItems["cpp"])
        XCTAssertEqual(gtk_check_menu_item_get_active(gcast(raw(item))), 1)
        XCTAssertEqual(gtk_check_menu_item_get_active(gcast(raw(window.languageItems["c"]!))), 0)
    }

    func testTheChosenLanguageIsKeptInTheSession() throws {
        let url = try file("a.txt", "x")
        window.open(url)
        window.selectLanguage(named: "python")
        let saved = try XCTUnwrap(SessionStore.load(from: window.sessionURL))
        XCTAssertEqual(saved.documents.first?.language, "python")
    }
}

final class ViewMenuWindowTests: AppearanceWindowTestCase {
    func testWrapAllCharactersAndZoom() {
        let doc = document("a b")
        window.perform("toggleWordWrap:")
        XCTAssertEqual(doc.view.send(SCI_GETWRAPMODE), Int(SC_WRAP_WORD))
        window.perform("toggleShowAllCharacters:")
        XCTAssertEqual(doc.view.send(SCI_GETVIEWWS), Int(SCWS_VISIBLEALWAYS))
        XCTAssertEqual(doc.view.send(SCI_GETVIEWEOL), 1)
        window.syncViewChecks()
        XCTAssertEqual(gtk_check_menu_item_get_active(gcast(raw(window.commands["toggleWordWrap:#0"]!.item))), 1)
        window.perform("toggleShowAllCharacters:")
        XCTAssertEqual(doc.view.send(SCI_GETVIEWWS), Int(SCWS_INVISIBLE))
        window.perform("zoomInText:")
        window.perform("zoomInText:")
        XCTAssertEqual(doc.view.send(SCI_GETZOOM), 2)
        window.perform("zoomOutText:")
        XCTAssertEqual(doc.view.send(SCI_GETZOOM), 1)
        window.perform("restoreTextZoom:")
        XCTAssertEqual(doc.view.send(SCI_GETZOOM), 0)
        XCTAssertEqual(window.commands["zoomInText:#0"]?.installed?.key, GDK_KEY_plus)
    }

    func testMonitoringFollowsTheFileReadOnly() throws {
        let url = try file("log.txt", "one\n")
        window.open(url)
        let doc = try XCTUnwrap(window.activeDocument)
        window.perform("toggleMonitoring:")
        XCTAssertEqual(SessionStore.load(from: window.sessionURL)?.documents.first?.isMonitoring, true, "kept in the session")
        XCTAssertTrue(doc.isMonitoring)
        XCTAssertEqual(doc.view.send(SCI_GETREADONLY), 1)
        let handle = try FileHandle(forWritingTo: url)
        try handle.seekToEnd()
        try handle.write(contentsOf: Data("two\n".utf8))
        try handle.close()
        doc.checkMonitoredFile()
        XCTAssertEqual(text(doc), "one\ntwo\n")
        XCTAssertFalse(doc.isModified)
        XCTAssertEqual(doc.view.send(SCI_GETCURRENTPOS), doc.view.send(SCI_GETLENGTH), "follows the end")
        try Data("new\n".utf8).write(to: url)  // replaced (smaller): read again
        doc.checkMonitoredFile()
        XCTAssertEqual(text(doc), "new\n")
        XCTAssertEqual(doc.checkDisk(updateSilently: false), .none, "monitoring owns the file")
        window.perform("toggleMonitoring:")
        XCTAssertFalse(doc.isMonitoring)
        XCTAssertEqual(doc.view.send(SCI_GETREADONLY), 0)
    }

    func testMonitoringAnUnsavedDocumentAsksFirst() throws {
        let url = try file("log.txt", "one\n")
        window.open(url)
        let doc = try XCTUnwrap(window.activeDocument)
        doc.view.send(SCI_APPENDTEXT, 1, string: "x")
        answer = { _ in 0 }  // Cancel
        window.toggleMonitoring()
        XCTAssertFalse(doc.isMonitoring)
        XCTAssertEqual(questions.count, 1)
        answer = { _ in 1 }  // Save and Monitor
        window.toggleMonitoring()
        XCTAssertTrue(doc.isMonitoring)
        XCTAssertEqual(try String(contentsOf: url, encoding: .utf8), "one\nx")
        doc.stopMonitoring()
    }
}

final class LivePreferencesWindowTests: AppearanceWindowTestCase {
    func testPreferencesApplyToOpenDocumentsAtOnce() {
        let a = document("x"), b = window.newDocument()
        Preferences.update { $0.showLineNumbers = false; $0.caretWidth = 3; $0.edgeColumns = [80] }
        for doc in [a, b] {
            XCTAssertEqual(doc.view.send(SCI_GETMARGINWIDTHN, 0), 0)
            XCTAssertEqual(doc.view.send(SCI_GETCARETWIDTH), 3)
            XCTAssertEqual(doc.view.send(SCI_GETEDGEMODE), Int(EDGE_MULTILINE))
        }
    }

    func testTheTitleFollowsShowFullPath() throws {
        let url = try file("t.txt", "x")
        window.open(url)
        XCTAssertTrue(window.title.contains(url.path))
        Preferences.update { $0.showFullPathInTitle = false }
        XCTAssertEqual(window.title, "t.txt - \(AppName.display)")
    }

    func testThemeChangesRepaintEveryDocumentAndTheResultsPanel() throws {
        let doc = document("x")
        let themes = ThemeManager.shared
        let other = try XCTUnwrap(themes.available.map(\.name).first { $0 != themes.selectedName && themes.theme(named: $0).isLoaded
            && themes.theme(named: $0).global("Default Style")?.background != themes.current.global("Default Style")?.background })
        themes.select(other)
        let expected = try XCTUnwrap(themes.theme(named: other).global("Default Style")?.background)
        XCTAssertEqual(doc.view.send(SCI_STYLEGETBACK, Int(STYLE_DEFAULT)), expected)
        XCTAssertEqual(window.searchResults.pane.send(SCI_STYLEGETBACK, Int(STYLE_DEFAULT)), expected)
    }
}

final class PreferencesWindowTests: AppearanceWindowTestCase {
    func testPagesAndControlsWriteTheSettings() throws {
        let prefs = window.preferencesWindow
        window.perform("showPreferences:")
        XCTAssertTrue(prefs.isShown)
        XCTAssertEqual(prefs.pageTitles, ["New Document", "Editing", "Margins/Border/Edge", "Indentation", "Searching", "Misc."])
        setOn(try XCTUnwrap(prefs.controls["showLineNumbers"]), false)
        XCTAssertFalse(Preferences.current.showLineNumbers)
        XCTAssertFalse(isEnabled(prefs.controls["lineNumberDynamicWidth"]!), "follows Display line number")
        setChoiceIndex(try XCTUnwrap(prefs.controls["newDocLineEnding"]), 0)
        XCTAssertEqual(Preferences.current.newDocLineEnding, .crlf)
        XCTAssertEqual(window.newDocument().lineEnding, .crlf)
        setSpinValue(try XCTUnwrap(prefs.controls["maxRecentFiles"]), 5)
        XCTAssertEqual(Preferences.current.maxRecentFiles, 5)
        setEntryText(try XCTUnwrap(prefs.controls["edgeColumns"]), "80, 120 x 0 9000")
        XCTAssertEqual(Preferences.current.edgeColumns, [80, 120])
        XCTAssertFalse(isEnabled(prefs.controls["edgeBackgroundMode"]!), "background mode needs one column")
        Preferences.update { $0.findDialogStaysOpen = false }
        prefs.load()
        XCTAssertFalse(isOn(prefs.controls["findDialogStaysOpen"]!), "load puts saved values back")
    }

    func testTheIndentationPageEditsOneLanguage() {
        let prefs = window.preferencesWindow
        prefs.show()
        XCTAssertNil(prefs.indentLanguage)
        XCTAssertFalse(isVisible(prefs.useDefaultBox), "[Default] has no Use default value")
        setSpinValue(prefs.indentSize, 2)
        XCTAssertEqual(Preferences.current.defaultTabs.size, 2)
        let python = PreferencesWindow.languages.dropFirst().firstIndex { $0.name == "python" }!
        setChoiceIndex(prefs.indentLanguageChoice, python)  // [Default] + languages without Normal Text
        XCTAssertEqual(prefs.indentLanguage, "python")
        XCTAssertTrue(isVisible(prefs.useDefaultBox))
        setOn(prefs.useDefaultBox, false)
        setOn(prefs.spacesBox, true)
        XCTAssertEqual(Preferences.current.languageTabs["python"]?.useSpaces, true)
        XCTAssertFalse(Preferences.current.defaultTabs.useSpaces, "the default is untouched")
        setOn(prefs.useDefaultBox, true)
        XCTAssertNil(Preferences.current.languageTabs["python"])
    }

    func testEdgeColumnParsing() {
        XCTAssertEqual(PreferencesWindow.parseColumns("80 120"), [80, 120])
        XCTAssertEqual(PreferencesWindow.parseColumns("0, 8193 ,5"), [5])
        XCTAssertEqual(PreferencesWindow.parseColumns(""), [])
    }

    func testTheLanguageListStartsWithNormalTextThenSorts() {
        let titles = PreferencesWindow.languages.map(\.title)
        XCTAssertEqual(PreferencesWindow.languages.first?.name, "normal")
        XCTAssertEqual(Array(titles.dropFirst()), titles.dropFirst().sorted { $0.localizedCaseInsensitiveCompare($1) == .orderedAscending })
    }
}

final class StyleConfiguratorWindowTests: AppearanceWindowTestCase {
    var root: URL!
    var themes: ThemeManager!
    var defaults: UserDefaults!
    var configurator: StyleConfiguratorWindow!

    override func setUpWithError() throws {
        try super.setUpWithError()
        root = dir.appendingPathComponent("support")
        defaults = UserDefaults(suiteName: "app.inkpad.Inkpad.tests.style.\(UUID().uuidString)")
        themes = ThemeManager(defaults: defaults, supportDirectory: root, preferredDefault: ThemeManager.defaultName)
        configurator = StyleConfiguratorWindow(parent: window.window, themes: themes, defaults: defaults)
    }

    override func tearDownWithError() throws {
        if let configurator { gtk_widget_destroy(configurator.window) }
        configurator = nil
        try super.tearDownWithError()
    }

    func testControlsFollowTheStyleAttributes() throws {
        configurator.open()
        XCTAssertTrue(configurator.isShown)
        XCTAssertNil(configurator.language)
        XCTAssertEqual(configurator.styleName, configurator.styles.first)
        XCTAssertEqual(labelText(configurator.descriptionLabel), "Global Styles: \(configurator.styles.first!)")
        let cpp = try XCTUnwrap(configurator.languages.firstIndex { $0.name == "cpp" })
        setChoiceIndex(configurator.languageChoice, cpp + 1)
        XCTAssertEqual(configurator.language, "cpp")
        configurator.selectStyle("INSTRUCTION WORD")
        XCTAssertTrue(isVisible(configurator.keywordsRow), "a keyword style shows its keywords")
        XCTAssertTrue(StyleConfiguratorWindow.text(configurator.defaultKeywords).contains("int"))
        XCTAssertTrue(isEnabled(configurator.boldBox))
    }

    func testEditsPreviewSaveAndCancel() throws {
        configurator.open()
        configurator.selectStyle("Default Style")
        configurator.setForeground(0x0000FF)
        XCTAssertEqual(themes.current.global("Default Style")?.foreground, 0x0000FF, "previews at once")
        configurator.cancel()
        XCTAssertNotEqual(themes.current.global("Default Style")?.foreground, 0x0000FF, "Cancel restores")
        XCTAssertFalse(configurator.isShown)

        configurator.open()
        configurator.selectStyle("Default Style")
        configurator.setForeground(0x00AA00)
        configurator.saveAndClose()
        XCTAssertTrue(FileManager.default.fileExists(atPath: root.appendingPathComponent("stylers.xml").path))
        XCTAssertEqual(themes.current.global("Default Style")?.foreground, 0x00AA00)
    }

    func testGlobalOverrideAndTheColourConversion() {
        configurator.open()
        configurator.selectStyle("Global override")
        configurator.setOverride(4, true)
        XCTAssertTrue(GlobalOverride.load(defaults).bold)
        configurator.cancel()
        XCTAssertFalse(GlobalOverride.load(defaults).bold, "Cancel puts the override back")
        XCTAssertEqual(StyleConfiguratorWindow.bgr(StyleConfiguratorWindow.rgba(0x123456)), 0x123456)
    }

    func testSwitchingWithUnsavedEditsAsks() throws {
        configurator.open()
        var asked: [String] = []
        configurator.askToSaveBeforeSwitching = { asked.append($0); return false }
        configurator.selectStyle("Default Style")
        configurator.setForeground(0x0000AA)
        let other = try XCTUnwrap(themes.available.map(\.name).first { $0 != ThemeManager.defaultName })
        configurator.switchTheme(to: other)
        XCTAssertEqual(asked, [ThemeManager.defaultName])
        XCTAssertEqual(configurator.themeName, other)
        configurator.cancel()
    }

    func testTheSettingsMenuOpensTheWindows() {
        XCTAssertTrue(window.perform("showStyleConfigurator:"))
        XCTAssertTrue(window.styleConfigurator.isShown)
        window.styleConfigurator.cancel()
    }
}
