import XCTest
@testable import Inkpad

/// Edit commands, macros, the Column Editor and the Shortcut Mapper on iOS (MAC-104): the command
/// registry, the Mac's keys on a hardware keyboard, and the shared EditDispatch / MacroRecorder /
/// MacroStore / ShortcutStore / ColumnEditor underneath.
@MainActor
final class CommandRegistryTests: XCTestCase {
    private var defaults: UserDefaults!
    private var store: ShortcutStore!
    private var registry: CommandRegistry!
    private var ran: [String] = []

    override func setUp() {
        defaults = UserDefaults(suiteName: "app.inkpad.Inkpad.tests.registry.\(UUID().uuidString)")
        store = ShortcutStore(defaults: defaults)
        registry = CommandRegistry(store: store, recorder: MacroRecorder())
        registry.register("lineOperation:", tag: 4, "Split Lines", category: "Line Operations", key: "i") { [unowned self] in ran.append("split") }
        registry.register("lineOperation:", tag: 5, "Join Lines", category: "Line Operations", key: "j") { [unowned self] in ran.append("join") }
        registry.register("showGoTo:", "Go To…", category: "Search", key: "l") { [unowned self] in ran.append("goto") }
        registry.register("clearAllBookmarks:", "Clear All Bookmarks", category: "Bookmark") { [unowned self] in ran.append("clear") }
    }

    func testIdsCarryTheMacActionAndTag() throws {
        let command = try XCTUnwrap(registry.commands["lineOperation:#4"])
        XCTAssertEqual(command.actionAndTag.action, "lineOperation:")
        XCTAssertEqual(command.actionAndTag.tag, 4)
        XCTAssertEqual(registry.order, ["lineOperation:#4", "lineOperation:#5", "showGoTo:#0", "clearAllBookmarks:#0"])
        registry.perform("lineOperation:#5")
        registry.perform(action: "lineOperation:", tag: 4)
        XCTAssertEqual(ran, ["join", "split"])
        registry.unregister { $0.hasPrefix("lineOperation:") }
        XCTAssertEqual(registry.order, ["showGoTo:#0", "clearAllBookmarks:#0"])
    }

    func testOverridesReplaceAndClearTheDefault() {
        XCTAssertEqual(registry.shortcut(for: "showGoTo:#0")?.key, "l")
        XCTAssertNil(registry.shortcut(for: "clearAllBookmarks:#0"))
        store.set(ShortcutStore.Shortcut(key: "b", modifiers: UInt(UIKeyModifierFlags([.command, .alternate]).rawValue)), for: "clearAllBookmarks:#0")
        XCTAssertEqual(registry.shortcut(for: "clearAllBookmarks:#0")?.key, "b")
        store.set(.none, for: "showGoTo:#0")
        XCTAssertNil(registry.shortcut(for: "showGoTo:#0"), "an empty override clears the default")
        store.reset("showGoTo:#0")
        XCTAssertEqual(registry.shortcut(for: "showGoTo:#0")?.key, "l")
    }

    func testKeyCommandsCarryTheIdAndTheFirstOneWins() {
        registry.register("other:", "Other", category: "X", key: "l") {}
        let keys = registry.keyCommands(action: #selector(EditorViewController.runKeyCommand(_:)),
                                        extra: [("runSavedMacro:#0", "Mine", ShortcutStore.Shortcut(key: "s", modifiers: MacroKeys.commandOptionShift))])
        XCTAssertEqual(keys.map { $0.propertyList as? String }, ["lineOperation:#4", "lineOperation:#5", "showGoTo:#0", "runSavedMacro:#0"])
        XCTAssertEqual(keys.last?.modifierFlags, [.command, .alternate, .shift])
        XCTAssertTrue(keys.allSatisfy(\.wantsPriorityOverSystemBehavior))
    }

    func testConflicts() {
        let shortcut = ShortcutStore.Shortcut(key: "J", modifiers: UInt(UIKeyModifierFlags.command.rawValue))
        XCTAssertNil(registry.conflict(for: shortcut, ignoring: nil), "⇧⌘J is not ⌘J")
        let join = ShortcutStore.Shortcut(key: "j", modifiers: UInt(UIKeyModifierFlags.command.rawValue))
        XCTAssertEqual(registry.conflict(for: join, ignoring: nil)?.title, "Join Lines")
        XCTAssertNil(registry.conflict(for: join, ignoring: "lineOperation:#5"))
    }

    func testRecordableCommandsAreRecordedAsThemselves() {
        let recorder = registry.recorder
        recorder.start(editors: [])
        registry.perform("lineOperation:#4")
        registry.perform("showGoTo:#0")  // not recordable upstream
        recorder.stop(editors: [])
        XCTAssertEqual(recorder.steps, [.command(named: "lineOperation:", tag: 4)])
    }
}

final class KeyInputTests: XCTestCase {
    private func mods(_ flags: UIKeyModifierFlags) -> UInt { UInt(flags.rawValue) }

    func testTheMacFormBecomesUIKeyCommandInputs() {
        let up = KeyInput.keyCommand(ShortcutStore.Shortcut(key: "\u{F700}", modifiers: mods([.command, .alternate])))
        XCTAssertEqual(up?.input, UIKeyCommand.inputUpArrow)
        XCTAssertEqual(up?.flags, [.command, .alternate])
        XCTAssertEqual(KeyInput.keyCommand(ShortcutStore.Shortcut(key: "\u{F705}", modifiers: 0))?.input, UIKeyCommand.f2)
        let upper = KeyInput.keyCommand(ShortcutStore.Shortcut(key: "K", modifiers: mods(.command)))
        XCTAssertEqual(upper?.input, "k")
        XCTAssertEqual(upper?.flags, [.command, .shift], "an upper-case key implies Shift, as in AppKit")
        XCTAssertNil(KeyInput.keyCommand(.none))
        XCTAssertEqual(KeyInput.keyCommand(ShortcutStore.Shortcut(key: "\r", modifiers: mods(.command)))?.input, "\r")
    }

    func testPressedKeysBecomeTheMacForm() {
        XCTAssertEqual(KeyInput.stored(input: UIKeyCommand.inputDownArrow, flags: [.command, .alternate]),
                       ShortcutStore.Shortcut(key: "\u{F701}", modifiers: mods([.command, .alternate])))
        XCTAssertEqual(KeyInput.stored(input: UIKeyCommand.f4, flags: .shift), ShortcutStore.Shortcut(key: "\u{F707}", modifiers: mods(.shift)))
        XCTAssertEqual(KeyInput.stored(input: "Q", flags: [.command, .numericPad]), ShortcutStore.Shortcut(key: "q", modifiers: mods(.command)))
        XCTAssertNil(KeyInput.stored(input: "ab", flags: .command))
        for key in ["\u{F700}", "\u{F704}", "\u{F70F}", "a", "\r", "\t", "\u{1B}"] {
            let shortcut = ShortcutStore.Shortcut(key: key, modifiers: mods(.command))
            let (input, flags) = KeyInput.keyCommand(shortcut)!
            XCTAssertEqual(KeyInput.stored(input: input, flags: flags), shortcut, "round trip of U+\(String(key.unicodeScalars.first!.value, radix: 16))")
        }
    }

    func testDescriptions() {
        XCTAssertEqual(KeyInput.describe(ShortcutStore.Shortcut(key: "\u{F700}", modifiers: mods([.command, .alternate, .shift]))), "⌥⇧⌘↑")
        XCTAssertEqual(KeyInput.describe(ShortcutStore.Shortcut(key: "\u{F705}", modifiers: 0)), "F2")
        XCTAssertEqual(KeyInput.describe(ShortcutStore.Shortcut(key: "u", modifiers: mods([.command, .control]))), "⌃⌘U")
        XCTAssertEqual(KeyInput.describe(nil), "")
    }
}

@MainActor
final class EditCommandTests: XCTestCase {
    private var editor: EditorViewController!
    private var errors: [String] = []
    private var names: [String?] = []

    override func setUpWithError() throws {
        editor = EditorViewController()
        editor.errorPresenter = { [unowned self] title, detail in errors.append("\(title): \(detail)") }
        editor.namer = { [unowned self] _, _, done in done(names.isEmpty ? nil : names.removeFirst()) }
        editor.loadViewIfNeeded()
        editor.view.frame = CGRect(x: 0, y: 0, width: 390, height: 844)
        editor.view.layoutIfNeeded()
        MacroStore.shared.macros.indices.reversed().forEach { MacroStore.shared.remove(at: $0) }
        ShortcutStore.shared.resetAll()
    }

    override func tearDown() {
        if MacroRecorder.shared.isRecording { editor.stopRecording() }
        MacroStore.shared.macros.indices.reversed().forEach { MacroStore.shared.remove(at: $0) }
        ShortcutStore.shared.resetAll()
    }

    private var view: ScintillaView { editor.document.view }
    private var text: String { editor.document.text }

    private func setText(_ text: String, caret: Int = 0) {
        view.send(SCI_CLEARALL)
        view.send(SCI_ADDTEXT, text.utf8.count, string: text)
        view.send(SCI_GOTOPOS, caret)
    }

    private func titles(_ menu: UIMenu) -> [String] {
        menu.children.flatMap { element -> [String] in
            if let sub = element as? UIMenu, sub.options.contains(.displayInline) { return titles(sub) }
            return [element.title]
        }
    }

    private func find(_ title: String, in menu: UIMenu) -> UIMenuElement? {
        for element in menu.children {
            if element.title == title { return element }
            if let sub = element as? UIMenu, let found = find(title, in: sub) { return found }
        }
        return nil
    }

    // MARK: - Edit

    func testTheEditMenuFollowsUpstream() throws {
        let menu = editor.makeEditMenu()
        XCTAssertEqual(titles(menu), ["Undo", "Redo", "Cut", "Copy", "Paste", "Delete", "Select All", "Begin/End Select",
                                      "Begin/End Select in Column Mode", "Column Editor…", "Copy to Clipboard", "Indent",
                                      "Convert Case to", "Line Operations", "Comment/Uncomment", "Blank Operations",
                                      "Read-Only in \(AppName.display)"])
        let lines = try XCTUnwrap(find("Line Operations", in: menu) as? UIMenu)
        XCTAssertEqual(titles(lines).count, EditDispatch.lineOperations.compactMap { $0 }.count)
        let join = try XCTUnwrap(find("Join Lines", in: menu) as? UIAction)
        XCTAssertEqual(join.discoverabilityTitle, "⌘J", "the shortcut shows")
    }

    func testLineOperationsRunThroughTheRegistry() {
        setText("b\na\nb")
        editor.run("lineOperation:#30")
        XCTAssertEqual(text, "a\nb\nb")
        editor.run("lineOperation:#2")
        XCTAssertEqual(text, "a\nb")
        view.send(SCI_GOTOPOS, 0)
        editor.run("lineOperation:#1")
        XCTAssertEqual(text, "a\na\nb")
        setText("1\n-\n2")
        editor.run("lineOperation:#35")
        XCTAssertEqual(errors, ["Sort Error: Unable to perform numeric sorting due to line 2."], "a sort that cannot read its lines says so")
        XCTAssertEqual(text, "1\n-\n2")
    }

    func testCaseCommentIndentAndBlankOperations() {
        editor.document.setLanguage(LanguageCatalog.shared.language(named: "cpp")!)
        setText("int a;  \n")
        view.send(SCI_SETSEL, 0, 3)
        editor.run("convertCase:#0")
        XCTAssertEqual(text, "INT a;  \n")
        editor.run("blankOperation:#1")
        XCTAssertEqual(text, "INT a;\n")
        editor.run("commentCommand:#0")
        XCTAssertTrue(text.hasPrefix("//"), text)
        editor.run("commentCommand:#0")
        XCTAssertEqual(text, "INT a;\n")
        editor.run("changeIndent:#1")
        XCTAssertTrue(text.hasPrefix("\t") || text.hasPrefix(" "), text)
    }

    func testReadOnlyDocumentsAreLeftAlone() {
        setText("b\na")
        editor.run("readOnlyCommand:#0")
        XCTAssertTrue(editor.document.isReadOnlyByUser)
        editor.run("lineOperation:#30")
        XCTAssertEqual(text, "b\na")
        editor.run("readOnlyCommand:#2")
        XCTAssertFalse(editor.document.isReadOnlyByUser)
        editor.run("readOnlyCommand:#1")
        XCTAssertTrue(editor.document.isReadOnlyByUser)
        editor.run("readOnlyCommand:#2")
    }

    func testCopyToClipboard() {
        editor.run("copyPathToClipboard:#1")
        XCTAssertEqual(AppEnvironment.pasteboard.string, editor.document.displayName, "an unsaved tab copies its name")
        editor.run("copyPathToClipboard:#3")
        XCTAssertEqual(AppEnvironment.pasteboard.string, editor.document.displayName + "\n")
    }

    func testBeginEndSelect() {
        setText("hello world\n")
        editor.run("beginEndSelect:#0")
        XCTAssertNotNil(editor.beginSelectPosition)
        view.send(SCI_GOTOPOS, 5)
        editor.run("beginEndSelectColumn:#0")
        XCTAssertNotNil(editor.beginSelectPosition, "the other mode waits")
        editor.run("beginEndSelect:#0")
        XCTAssertNil(editor.beginSelectPosition)
        XCTAssertEqual(view.send(SCI_GETSELECTIONEND) - view.send(SCI_GETSELECTIONSTART), 5)
    }

    func testTheMacKeysAreKeyCommands() {
        let keys = Set((editor.keyCommands ?? []).map { "\($0.modifierFlags.rawValue)-\($0.input ?? "")" })
        let expected: [(String, UIKeyModifierFlags)] = [
            ("j", .command), ("i", .command), ("/", .command), ("k", [.command, .shift]), ("u", .command), ("]", .command),
            (UIKeyCommand.inputUpArrow, [.command, .alternate]), ("c", [.command, .alternate]), ("b", [.command, .shift]),
            ("r", [.command, .shift]), ("p", [.command, .shift]), ("n", .command), ("s", .command), ("w", .command), ("\t", .control),
        ]
        for (input, flags) in expected { XCTAssertTrue(keys.contains("\(flags.rawValue)-\(input)"), "\(flags) \(input)") }
    }

    func testAShortcutOverrideReachesTheKeyCommands() {
        ShortcutStore.shared.set(ShortcutStore.Shortcut(key: "y", modifiers: UInt(UIKeyModifierFlags([.command, .control]).rawValue)),
                                 for: "lineOperation:#5")
        let commands = editor.keyCommands ?? []
        XCTAssertTrue(commands.contains { $0.input == "y" && $0.propertyList as? String == "lineOperation:#5" })
        XCTAssertFalse(commands.contains { $0.input == "j" && $0.modifierFlags == .command })
    }

    // MARK: - Macros

    func testRecordingPlaybackAndSaving() throws {
        setText("one\ntwo\n")
        editor.run("startRecording:#0")
        XCTAssertTrue(MacroRecorder.shared.isRecording)
        view.send(SCI_REPLACESEL, 0, string: "> ")
        editor.run("lineOperation:#1")  // duplicate line, recorded as the command
        view.send(SCI_LINEDOWN)
        view.send(SCI_HOME)
        editor.run("startRecording:#0")  // ⇧⌘R again stops
        XCTAssertFalse(MacroRecorder.shared.isRecording)
        let steps = MacroRecorder.shared.steps
        XCTAssertTrue(steps.contains(.command(named: "lineOperation:", tag: 1)))
        XCTAssertTrue(steps.contains { $0.kind == .scintillaString && $0.string == "> " })
        XCTAssertEqual(text, "> one\n> one\ntwo\n")

        let menu = editor.makeMacroMenu()
        XCTAssertEqual((find("Playback", in: menu) as? UIAction)?.attributes.contains(.disabled), false)
        editor.run("playbackMacro:#0")
        XCTAssertEqual(text, "> one\n> > one\n> > one\ntwo\n")
        view.send(SCI_UNDO)
        XCTAssertEqual(text, "> one\n> one\ntwo\n", "a playback is one undo step")

        names = ["Quote"]
        editor.run("saveCurrentMacro:#0")
        XCTAssertEqual(MacroStore.shared.macros.map(\.name), ["Quote"])
        XCTAssertTrue(MacroRecorder.shared.recordingSaved)
        XCTAssertEqual((find("Save Current Recorded Macro…", in: editor.makeMacroMenu()) as? UIAction)?.attributes.contains(.disabled), true)
        XCTAssertNotNil(find("Quote", in: editor.makeMacroMenu()))
        editor.runSavedMacro(0)  // at the caret's line, as Playback
        XCTAssertEqual(text, "> one\n> > one\n> > one\ntwo\n")
    }

    func testRunUntilTheEndOfFile() {
        setText("a\nb\nc\n")
        editor.run("startRecording:#0")
        view.send(SCI_REPLACESEL, 0, string: "-")
        view.send(SCI_LINEDOWN)
        view.send(SCI_HOME)
        editor.run("stopRecording:#0")
        editor.playMacro(MacroRecorder.shared.steps, times: nil)
        XCTAssertEqual(text, "-a\n-b\n-c\n-")
    }

    func testPlaybackWhileRecordingBeeps() {
        var beeps = 0
        editor.findPanel.onBeep = { beeps += 1 }
        editor.run("startRecording:#0")
        editor.playMacro([.command(named: "lineOperation:", tag: 1)], times: 1)
        XCTAssertEqual(beeps, 1)
        editor.run("stopRecording:#0")
    }

    func testASavedMacroKeyRunsIt() {
        MacroStore.shared.add(Macro(name: "Dup", steps: [.command(named: "lineOperation:", tag: 1)], key: "d",
                                    modifiers: UInt(UIKeyModifierFlags([.command, .control]).rawValue)))
        let key = (editor.keyCommands ?? []).first { $0.propertyList as? String == "runSavedMacro:#0" }
        XCTAssertEqual(key?.input, "d")
        setText("x\n")
        editor.run("runSavedMacro:#0")
        XCTAssertEqual(text, "x\nx\n")
    }

    func testRunMacroModel() {
        let model = RunMacroModel(hasRecording: false, saved: ["A", "B"])
        XCTAssertEqual(model.choice, 0, "no recording: the first saved macro")
        XCTAssertEqual(RunMacroModel(hasRecording: true, saved: ["A"]).choice, nil)
    }
}

@MainActor
final class ColumnEditorModelTests: XCTestCase {
    private var defaults: UserDefaults!
    private var view: ScintillaView!

    override func setUp() {
        defaults = UserDefaults(suiteName: "app.inkpad.Inkpad.tests.column.\(UUID().uuidString)")
        view = ScintillaView(frame: CGRect(x: 0, y: 0, width: 300, height: 300))
        let text = "a\nb\nc\n"
        view.send(SCI_ADDTEXT, text.utf8.count, string: text)
        // A three-line column selection at the start of each line.
        view.send(SCI_SETSELECTIONMODE, Int(SC_SEL_RECTANGLE))
        view.send(SCI_SETRECTANGULARSELECTIONANCHOR, 0)
        view.send(SCI_SETRECTANGULARSELECTIONCARET, view.send(SCI_POSITIONFROMLINE, 2))
    }

    private var text: String { String(decoding: view.utf8Bytes(), as: UTF8.self) }

    func testNumbersInsertDownTheColumn() {
        let model = ColumnEditorModel(defaults: defaults) { [unowned self] in view }
        model.settings.mode = .number
        (model.initial, model.increase, model.repeatCount) = ("1", "1", "0")
        XCTAssertTrue(model.apply())
        XCTAssertEqual(text, "1a\n2b\n3c\n")
        XCTAssertEqual(ColumnEditorSettings.load(defaults).initial, 1, "the settings are kept")
    }

    func testTextAndInvalidNumbers() {
        let model = ColumnEditorModel(defaults: defaults) { [unowned self] in view }
        model.settings.mode = .text
        XCTAssertFalse(model.canApply)
        model.settings.text = "#"
        XCTAssertTrue(model.apply())
        XCTAssertEqual(text, "#a\n#b\n#c\n")
        model.settings.mode = .number
        model.initial = "x"
        XCTAssertFalse(model.apply())
        XCTAssertFalse(model.isValid)
        XCTAssertEqual(model.errorMessage, ColumnEditor.invalidMessage("", base: 10))
    }

    func testAnotherFormatRewritesTheNumbers() {
        let model = ColumnEditorModel(defaults: defaults) { [unowned self] in view }
        model.settings.mode = .number
        (model.initial, model.increase, model.repeatCount) = ("10", "2", "0")
        model.setFormat(.hexUppercase)
        XCTAssertEqual(model.initial, "A")
        model.setFormat(.bin)
        XCTAssertEqual(model.initial, "1010")
        XCTAssertEqual(model.increase, "10")
    }
}

@MainActor
final class ShortcutMapperModelTests: XCTestCase {
    private var defaults: UserDefaults!
    private var registry: CommandRegistry!
    private var macros: MacroStore!
    private var folder: URL!

    override func setUpWithError() throws {
        defaults = UserDefaults(suiteName: "app.inkpad.Inkpad.tests.mapper.\(UUID().uuidString)")
        registry = CommandRegistry(store: ShortcutStore(defaults: defaults), recorder: MacroRecorder())
        registry.register("lineOperation:", tag: 5, "Join Lines", category: "Line Operations", key: "j") {}
        registry.register("showGoTo:", "Go To…", category: "Search", key: "l") {}
        registry.register("clearAllBookmarks:", "Clear All Bookmarks", category: "Bookmark") {}
        folder = FileManager.default.temporaryDirectory.appendingPathComponent("Mapper-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        macros = MacroStore(url: folder.appendingPathComponent("macros.json"))
        macros.macros.indices.reversed().forEach { macros.remove(at: $0) }
        macros.add(Macro(name: "Mine", steps: [], key: "j", modifiers: UInt(UIKeyModifierFlags.command.rawValue)))
    }

    override func tearDownWithError() throws {
        try? FileManager.default.removeItem(at: folder)
    }

    func testRowsFilterAndConflicts() throws {
        let model = ShortcutMapperModel(registry: registry, macros: macros)
        XCTAssertEqual(model.rows.map(\.name), ["Join Lines", "Go To…", "Clear All Bookmarks"])
        XCTAssertEqual(model.rows.map(\.shortcutText), ["⌘J", "⌘L", ""])
        model.filter = "search"
        XCTAssertEqual(model.rows.map(\.name), ["Go To…"])
        model.filter = ""
        XCTAssertEqual(model.conflictText(for: model.rows[0]), "CONFLICT FOUND! ⌘J is also Mine", "a macro's key conflicts too")
        XCTAssertEqual(model.conflictText(for: model.rows[1]), "No shortcut conflicts for this item.")
        XCTAssertEqual(model.conflictText(for: model.rows[2]), "")
    }

    func testModifyClearAndReset() throws {
        let model = ShortcutMapperModel(registry: registry, macros: macros)
        let goTo = model.rows[1]
        model.apply(goTo, shortcut: ShortcutStore.Shortcut(key: "j", modifiers: UInt(UIKeyModifierFlags.command.rawValue)))
        XCTAssertEqual(registry.shortcut(for: "showGoTo:#0")?.key, "j")
        XCTAssertEqual(model.conflictText(for: model.rows[1]), "CONFLICT FOUND! ⌘J is also Join Lines")
        model.apply(model.rows[1], shortcut: nil)
        XCTAssertNil(registry.shortcut(for: "showGoTo:#0"))
        model.resetToDefault(model.rows[1])
        XCTAssertEqual(registry.shortcut(for: "showGoTo:#0")?.key, "l")
    }

    func testMacrosPage() throws {
        let model = ShortcutMapperModel(registry: registry, macros: macros, page: .macros)
        XCTAssertEqual(model.rows.map(\.name), ["Mine"])
        model.apply(model.rows[0], shortcut: ShortcutStore.Shortcut(key: "m", modifiers: MacroKeys.commandOptionShift), name: "Renamed")
        XCTAssertEqual(macros.macros[0].name, "Renamed")
        XCTAssertEqual(macros.macros[0].key, "m")
        model.deleteMacro(model.rows[0])
        XCTAssertTrue(macros.macros.isEmpty)
        model.page = .mainMenu
        XCTAssertEqual(model.rows.count, 3)
    }
}
