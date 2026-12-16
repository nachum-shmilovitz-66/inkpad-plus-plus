@testable import Inkpad
import XCTest

/// Linux L5 (MAC-95): the Edit menu, the Column Editor, macros and the Shortcut Mapper on real
/// GTK widgets, with the shared stores in a throwaway place.
class EditWindowTestCase: WindowTestCase {
    override func setUpWithError() throws {
        try super.setUpWithError()
        for key in ["ShortcutOverrides", "ColumnEditor", "Preferences"] { AppEnvironment.defaults.removeObject(forKey: key) }
        Preferences.resetCache()
        ShortcutStore.shared.resetAll()
        if MacroRecorder.shared.isRecording { MacroRecorder.shared.stop(editors: []) }
        MacroRecorder.shared.start(editors: [])  // forgets the last recording
        MacroRecorder.shared.stop(editors: [])
    }

    override func tearDownWithError() throws {
        if MacroRecorder.shared.isRecording { MacroRecorder.shared.stop(editors: []) }
        if let window {
            gtk_widget_destroy(window.columnEditor.window)
            gtk_widget_destroy(window.shortcutMapper.window)
        }
        ShortcutStore.shared.resetAll()
        for key in ["ShortcutOverrides", "ColumnEditor"] { AppEnvironment.defaults.removeObject(forKey: key) }
        try super.tearDownWithError()
    }
}

final class EditMenuWindowTests: EditWindowTestCase {
    func testUpstreamKeys() {
        let expected: [(String, Int32, Bool, Bool, Bool)] = [  // id, key, control, shift, alt
            ("undo:#0", GDK_KEY_z, true, false, false), ("redo:#0", GDK_KEY_y, true, false, false),
            ("showColumnEditor:#0", GDK_KEY_c, false, false, true), ("convertCase:#0", GDK_KEY_u, true, true, false),
            ("convertCase:#1", GDK_KEY_u, true, false, false), ("convertCase:#2", GDK_KEY_u, false, false, true),
            ("commentCommand:#0", GDK_KEY_q, true, false, false), ("commentCommand:#3", GDK_KEY_q, true, true, false),
            ("lineOperation:#1", GDK_KEY_d, true, false, false), ("lineOperation:#6", GDK_KEY_Up, true, true, false),
            ("lineOperation:#11", GDK_KEY_Return, true, true, true),
        ]
        for (id, key, control, shift, alt) in expected {
            let installed = window.commands[id]?.installed
            XCTAssertEqual(installed, KeyShortcut(key: key, control: control, shift: shift, alt: alt), id)
        }
        XCTAssertEqual(window.commands["lineOperation:#46"]?.category, "Line Operations")
    }

    func testLineAndBlankOperationsAndCase() {
        let doc = document("b\na\nb  ")
        window.perform("lineOperation:", tag: 30)
        XCTAssertEqual(text(doc), "a\nb\nb  ")
        window.perform("blankOperation:", tag: 1)
        XCTAssertEqual(text(doc), "a\nb\nb")
        window.perform("lineOperation:", tag: 2)
        XCTAssertEqual(text(doc), "a\nb")
        doc.view.send(SCI_SELECTALL)
        window.perform("convertCase:", tag: 0)
        XCTAssertEqual(text(doc), "A\nB")
        doc.view.send(SCI_GOTOPOS, 0)
        window.perform("lineOperation:", tag: 1)
        XCTAssertEqual(text(doc), "A\nA\nB")
    }

    func testNumericSortErrorsAreShown() {
        let doc = document("1\n-\n2")
        window.perform("lineOperation:", tag: 35)
        XCTAssertEqual(text(doc), "1\n-\n2", "left alone")
        XCTAssertEqual(questions.first, "Sort Error")
    }

    func testCommentsFollowTheLanguage() {
        let doc = document("x = 1")
        window.selectLanguage(named: "python")
        window.perform("commentCommand:", tag: 0)
        XCTAssertEqual(text(doc), "# x = 1")
        window.perform("commentCommand:", tag: 0)
        XCTAssertEqual(text(doc), "x = 1")
    }

    func testReadOnlyBlocksEditsAndFilePermissions() throws {
        let url = try file("r.txt", "abc")
        let doc = try XCTUnwrap(window.open(url))
        window.perform("readOnlyCommand:", tag: 0)
        XCTAssertTrue(doc.isReadOnly)
        window.perform("lineOperation:", tag: 1)
        XCTAssertEqual(text(doc), "abc", "read-only: nothing changes")
        window.perform("readOnlyCommand:", tag: 2)
        XCTAssertFalse(doc.isReadOnly)
        window.perform("toggleFileLocked:")
        XCTAssertTrue(doc.isFileLocked)
        let mode = try XCTUnwrap(FileManager.default.attributesOfItem(atPath: url.path)[.posixPermissions] as? NSNumber).intValue
        XCTAssertEqual(mode & 0o222, 0)
        XCTAssertEqual(doc.view.send(SCI_GETREADONLY), 1)
        window.perform("toggleFileLocked:")
        XCTAssertFalse(doc.isFileLocked)
        XCTAssertEqual(doc.view.send(SCI_GETREADONLY), 0)
    }

    func testCopyToClipboardTexts() throws {
        let url = try file("dir/name.txt", "")
        window.open(url)
        XCTAssertEqual(window.clipboardText(for: 0), url.path)
        XCTAssertEqual(window.clipboardText(for: 1), "name.txt")
        XCTAssertEqual(window.clipboardText(for: 2), url.deletingLastPathComponent().path)
        window.newDocument()
        XCTAssertEqual(window.clipboardText(for: 3), "name.txt\nnew 2\n")
        window.perform("copyPathToClipboard:", tag: 1)
        XCTAssertEqual(Clipboard.text, "new 2")
    }

    func testClipboardCommandsUseTheFocusedField() {
        let doc = document("hello")
        doc.view.send(SCI_SETSEL, 0, 5)
        window.perform("copy:")
        XCTAssertEqual(Clipboard.text, "hello")
        doc.view.send(SCI_GOTOPOS, 5)
        window.perform("paste:")
        XCTAssertEqual(text(doc), "hellohello")
        window.perform("undo:")
        XCTAssertEqual(text(doc), "hello")
        window.perform("redo:")
        XCTAssertEqual(text(doc), "hellohello")
    }

    func testBeginEndSelect() {
        let doc = document("abcdef")
        doc.view.send(SCI_GOTOPOS, 1)
        window.perform("beginEndSelect:")
        doc.view.send(SCI_GOTOPOS, 4)
        window.perform("beginEndSelect:")
        XCTAssertEqual(selectedText(doc), "bcd")
    }
}

final class ColumnEditorWindowTests: EditWindowTestCase {
    func testNumbersGoDownTheColumn() {
        let doc = document("a\nb\nc")
        let editor = window.columnEditor
        window.perform("showColumnEditor:")
        XCTAssertTrue(editor.isShown)
        setOn(editor.numberRadio, true)
        setEntryText(editor.initialField, "1")
        setEntryText(editor.increaseField, "1")
        setEntryText(editor.repeatField, "1")
        editor.confirm()
        XCTAssertFalse(editor.isShown)
        XCTAssertEqual(text(doc), "1a\n2b\n3c")
        XCTAssertEqual(ColumnEditorSettings.load().initial, 1, "remembered")
    }

    func testFormatsRewriteTheNumbersAndInvalidInputIsRefused() {
        let editor = window.columnEditor
        editor.show()
        setOn(editor.numberRadio, true)
        setEntryText(editor.initialField, "10")
        setOn(editor.formatRadios[1], true)  // Hex
        XCTAssertEqual(entryText(editor.initialField), "a")
        XCTAssertTrue(isEnabled(editor.hexCaseChoice))
        setEntryText(editor.initialField, "xyz")
        XCTAssertFalse(editor.readControls())
        XCTAssertTrue(isVisible(editor.errorLabel))
        setOn(editor.textRadio, true)
        setEntryText(editor.textField, "")
        XCTAssertFalse(isEnabled(editor.okButton), "text mode needs text")
    }

    func testTextGoesIntoEveryLine() {
        let doc = document("a\nb")
        let editor = window.columnEditor
        editor.show()
        setOn(editor.textRadio, true)
        setEntryText(editor.textField, "> ")
        editor.confirm()
        XCTAssertEqual(text(doc), "> a\n> b")
    }
}

final class MacroWindowTests: EditWindowTestCase {
    var macrosURL: URL { MacroStore.shared.url }
    private var savedMacros: Data?

    override func setUpWithError() throws {
        try super.setUpWithError()
        savedMacros = try? Data(contentsOf: macrosURL)
    }

    override func tearDownWithError() throws {
        // The shared store lives in the throwaway support folder; leave it as it was.
        while !MacroStore.shared.macros.isEmpty { MacroStore.shared.remove(at: 0) }
        for macro in MacroStore.defaultMacros { MacroStore.shared.add(macro) }
        if let savedMacros { try? savedMacros.write(to: macrosURL) }
        try super.tearDownWithError()
    }

    func testRecordPlaybackAndMenuStates() {
        let doc = document("")
        window.updateMacroMenu()
        XCTAssertFalse(isEnabled(window.commands["stopRecording:#0"]!.item))
        XCTAssertFalse(isEnabled(window.commands["playbackMacro:#0"]!.item))
        window.perform("startRecording:")
        XCTAssertTrue(MacroRecorder.shared.isRecording)
        XCTAssertTrue(isEnabled(window.commands["stopRecording:#0"]!.item))
        doc.view.send(SCI_REPLACESEL, 0, string: "ab")
        window.perform("lineOperation:", tag: 1)  // a recordable menu command
        window.perform("startRecording:")  // the same key stops it
        XCTAssertFalse(MacroRecorder.shared.isRecording)
        XCTAssertEqual(MacroRecorder.shared.steps, [.text(SCI_REPLACESEL, "ab"), .command(named: "lineOperation:", tag: 1)])
        XCTAssertTrue(isEnabled(window.commands["playbackMacro:#0"]!.item))
        let other = window.newDocument()
        window.perform("playbackMacro:")
        XCTAssertEqual(text(other), "ab\nab")
        other.view.send(SCI_UNDO)
        XCTAssertEqual(text(other), "", "one undo step")
    }

    func testDocumentsOpenedWhileRecordingAreRecorded() {
        window.perform("startRecording:")
        let doc = window.newDocument()
        doc.view.send(SCI_REPLACESEL, 0, string: "z")
        window.perform("stopRecording:")
        XCTAssertEqual(MacroRecorder.shared.steps, [.text(SCI_REPLACESEL, "z")])
    }

    func testSaveRunMultipleTimesAndTheMenuItem() throws {
        let doc = document("")
        window.perform("startRecording:")
        doc.view.send(SCI_REPLACESEL, 0, string: "x")
        window.perform("stopRecording:")
        window.askShortcut = { _, editable, _ in
            XCTAssertTrue(editable)
            return ("Type x", KeyShortcut(key: GDK_KEY_7, control: true, shift: true))
        }
        window.perform("saveCurrentMacro:")
        let saved = try XCTUnwrap(MacroStore.shared.macros.last)
        XCTAssertEqual(saved.name, "Type x")
        XCTAssertEqual(saved.key, "7")
        XCTAssertEqual(saved.modifiers, MacroKeys.command | MacroKeys.shift, "stored the Mac's way")
        let index = MacroStore.shared.macros.count - 1
        let entry = try XCTUnwrap(window.commands[MenuCommand.id("runSavedMacro:", index)])
        XCTAssertEqual(entry.installed, KeyShortcut(key: GDK_KEY_7, control: true, shift: true))
        window.updateMacroMenu()
        XCTAssertFalse(isEnabled(window.commands["saveCurrentMacro:#0"]!.item), "already saved")

        let other = window.newDocument()
        window.askRunMacro = { hasRecording, names in
            XCTAssertTrue(hasRecording)
            XCTAssertEqual(names.last, "Type x")
            return (index, 3)
        }
        window.perform("showRunMacroDialog:")
        XCTAssertEqual(text(other), "xxx")
        window.perform("runSavedMacro:", tag: index)
        XCTAssertEqual(text(other), "xxxx")
    }

    func testRunUntilTheEndOfTheFile() {
        let doc = document("a\nb\nc\n")
        window.perform("startRecording:")
        doc.view.send(SCI_REPLACESEL, 0, string: "-")
        doc.view.send(SCI_LINEDOWN)
        doc.view.send(SCI_HOME)
        window.perform("stopRecording:")
        doc.view.send(SCI_GOTOPOS, doc.view.send(SCI_POSITIONFROMLINE, 1))
        window.askRunMacro = { _, _ in (nil, nil) }
        window.perform("showRunMacroDialog:")
        XCTAssertTrue(text(doc).hasPrefix("-a\n-b\n-c\n"), text(doc))
    }

    func testTheDefaultMacroTrimsAndSaves() throws {
        let url = try file("t.txt", "x  \n")
        let doc = try XCTUnwrap(window.open(url))
        doc.view.send(SCI_APPENDTEXT, 1, string: " ")
        XCTAssertEqual(window.commands["runSavedMacro:#0"]?.installed,
                       KeyShortcut(key: GDK_KEY_s, control: true, shift: true, alt: true), "Ctrl+Alt+Shift+S")
        window.perform("runSavedMacro:", tag: 0)
        XCTAssertEqual(try String(contentsOf: url, encoding: .utf8), "x\n")
        XCTAssertFalse(doc.isModified)
    }
}

final class ShortcutMapperWindowTests: EditWindowTestCase {
    func testKeysConvertBothWays() {
        let cases: [(KeyShortcut, String, UInt)] = [
            (KeyShortcut(key: GDK_KEY_f, control: true), "f", MacroKeys.command),
            (KeyShortcut(key: GDK_KEY_F3, control: false, shift: true), "\u{F706}", MacroKeys.shift),
            (KeyShortcut(key: GDK_KEY_Up, control: true, alt: true), "\u{F700}", MacroKeys.command | MacroKeys.option),
            (KeyShortcut(key: GDK_KEY_Return, control: true), "\r", MacroKeys.command),
        ]
        for (shortcut, key, modifiers) in cases {
            XCTAssertEqual(ShortcutKeys.stored(shortcut), ShortcutStore.Shortcut(key: key, modifiers: modifiers))
            XCTAssertEqual(ShortcutKeys.keyShortcut(key: key, modifiers: modifiers), shortcut)
        }
        XCTAssertEqual(ShortcutKeys.keyShortcut(key: "S", modifiers: MacroKeys.command), KeyShortcut(key: GDK_KEY_s, control: true, shift: true),
                       "an upper-case Mac key equivalent means Shift")
        XCTAssertNil(ShortcutKeys.keyShortcut(.none))
        XCTAssertFalse(ShortcutKeys.isValid(KeyShortcut(key: GDK_KEY_a, control: false, shift: true)))
        XCTAssertTrue(ShortcutKeys.isValid(KeyShortcut(key: GDK_KEY_F5, control: false)))
        XCTAssertTrue(ShortcutKeys.isValid(KeyShortcut(key: GDK_KEY_a, control: false, alt: true)))
    }

    func testModifyClearResetAndConflicts() throws {
        let mapper = window.shortcutMapper
        window.perform("showShortcutMapper:")
        XCTAssertTrue(mapper.isShown)
        setEntryText(mapper.filterField, "Join Lines")
        mapper.reload()
        XCTAssertEqual(mapper.rows.map(\.name), ["Join Lines"])
        mapper.selectRow(0)
        XCTAssertEqual(labelText(mapper.conflictLabel), "No shortcut conflicts for this item.")
        mapper.askShortcut = { _, editable, _ in
            XCTAssertFalse(editable)
            return ("", KeyShortcut(key: GDK_KEY_F9, control: false))
        }
        mapper.modify()
        let join = try XCTUnwrap(window.commands["lineOperation:#5"])
        XCTAssertEqual(join.installed, KeyShortcut(key: GDK_KEY_F9, control: false), "applied at once")
        XCTAssertEqual(ShortcutStore.shared.overrides["lineOperation:#5"], ShortcutStore.Shortcut(key: "\u{F70C}", modifiers: 0))
        XCTAssertEqual(mapper.rows.first?.shortcutText, "F9")

        mapper.askShortcut = { _, _, _ in ("", KeyShortcut(key: GDK_KEY_d, control: true)) }  // Duplicate Current Line's
        mapper.modify()
        XCTAssertTrue(labelText(mapper.conflictLabel).hasPrefix("CONFLICT FOUND!"))
        mapper.clear()
        XCTAssertNil(join.installed)
        mapper.resetToDefault()
        XCTAssertEqual(join.installed, KeyShortcut(key: GDK_KEY_j, control: true))
        XCTAssertNil(ShortcutStore.shared.overrides["lineOperation:#5"])
    }

    func testANewWindowReadsTheOverrides() {
        ShortcutStore.shared.set(ShortcutStore.Shortcut(key: "k", modifiers: MacroKeys.command | MacroKeys.option), for: "lineOperation:#5")
        let other = MainWindow()
        defer { gtk_widget_destroy(other.window) }
        XCTAssertEqual(other.commands["lineOperation:#5"]?.installed, KeyShortcut(key: GDK_KEY_k, control: true, alt: true))
    }

    func testTheMacrosPage() throws {
        let mapper = window.shortcutMapper
        let before = MacroStore.shared.macros
        defer {
            while !MacroStore.shared.macros.isEmpty { MacroStore.shared.remove(at: 0) }
            before.forEach(MacroStore.shared.add)
        }
        mapper.show(.macros)
        XCTAssertFalse(isVisible(mapper.resetButton))
        XCTAssertTrue(isVisible(mapper.deleteButton))
        XCTAssertEqual(mapper.rows.first?.name, "Trim Trailing Space and Save")
        mapper.selectRow(0)
        mapper.askShortcut = { _, editable, _ in
            XCTAssertTrue(editable)
            return ("Trim", KeyShortcut(key: GDK_KEY_t, control: true, alt: true))
        }
        mapper.modify()
        XCTAssertEqual(MacroStore.shared.macros.first?.name, "Trim")
        XCTAssertEqual(MacroStore.shared.macros.first?.key, "t")
        XCTAssertEqual(window.commands["runSavedMacro:#0"]?.installed, KeyShortcut(key: GDK_KEY_t, control: true, alt: true))
        mapper.selectRow(0)
        mapper.deleteMacro()
        XCTAssertTrue(mapper.rows.isEmpty)
        XCTAssertNil(window.commands["runSavedMacro:#0"])
    }
}
