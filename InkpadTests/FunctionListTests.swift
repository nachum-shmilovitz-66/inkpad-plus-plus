import XCTest
@testable import Inkpad

/// MAC-44: the Function List parsers, checked against upstream's own unit-test fixtures
/// (PowerEditor/Test/FunctionList/<lang>/unitTest + unitTest.expected.result).
final class FunctionListTests: XCTestCase {
    /// The repository's vendor folder, found upwards from this file (the Linux suite compiles it
    /// through a symlink one folder deeper, MAC-96).
    private static let fixtures: URL = {
        var folder = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
        while folder.path != "/" && !FileManager.default.fileExists(atPath: folder.appendingPathComponent("vendor/upstream").path) {
            folder.deleteLastPathComponent()
        }
        return folder.appendingPathComponent("vendor/upstream/PowerEditor/Test/FunctionList")
    }()

    /// Equal JSON trees (key order ignored), on Foundation and swift-corelibs alike.
    private func same(_ a: Any, _ b: Any) -> Bool {
        let options: JSONSerialization.WritingOptions = [.sortedKeys]
        return (try? JSONSerialization.data(withJSONObject: a, options: options)) == (try? JSONSerialization.data(withJSONObject: b, options: options))
    }

    private func editor(_ data: Data) -> ScintillaView {
        let v = ScintillaView(frame: NSRect(x: 0, y: 0, width: 400, height: 300))
        v.send(SCI_SETCODEPAGE, Int(SC_CP_UTF8))
        v.setUTF8Bytes(TextFile.decode(data).utf8)
        return v
    }

    /// Our tree for a fixture, in the export's shape, next to upstream's expected result.
    private func compare(_ language: String, folder: String? = nil) throws -> (Any, Any) {
        let dir = Self.fixtures.appendingPathComponent(folder ?? language)
        // upstream made the expected results from a Windows checkout, where these files have CRLF
        // line endings — except those whose results show a bare "\n" (nim). This checkout has LF.
        let expectedText = try String(contentsOf: dir.appendingPathComponent("unitTest.expected.result"), encoding: .utf8)
        let lfOnly = expectedText.contains("\\n") && !expectedText.contains("\\r\\n")
        // Four of upstream's fixtures are named "unittest": found either way on Linux too (case-sensitive).
        let names = try FileManager.default.contentsOfDirectory(atPath: dir.path)
        let sourceName = names.first { $0 == "unitTest" } ?? names.first { $0.lowercased() == "unittest" } ?? "unitTest"
        let lf = String(decoding: try Data(contentsOf: dir.appendingPathComponent(sourceName)), as: UTF8.self)
            .replacingOccurrences(of: "\r\n", with: "\n")
        let source = Data((lfOnly ? lf : lf.replacingOccurrences(of: "\n", with: "\r\n")).utf8)
        let expected = try JSONSerialization.jsonObject(with: Data(contentsOf: dir.appendingPathComponent("unitTest.expected.result")))
        let def = try XCTUnwrap(FunctionParserDefinition.forLanguage(language), "no parser for \(language)")
        let entries = FunctionListParser(editor: editor(source), definition: def).parse()
        let tree = FunctionTree(root: "unitTest", entries: entries)
        let ours = try JSONSerialization.jsonObject(with: JSONSerialization.data(withJSONObject: tree.json))
        return (ours, expected)
    }

    /// #21: over a long row of blanks the pattern for C took a minute. What was found before it is kept.
    func testALongRowOfBlanksDoesNotHoldTheEditor() throws {
        let source = "int one() {\n}\n\n" + String(repeating: " ", count: 40_000) + "x\n"
        let def = try XCTUnwrap(FunctionParserDefinition.forLanguage("c"))
        let start = ProcessInfo.processInfo.systemUptime
        let parser = FunctionListParser(editor: editor(Data(source.utf8)), definition: def)
        XCTAssertEqual(parser.parse().map(\.name), ["one()"])
        XCTAssertTrue(parser.gaveUp)
        XCTAssertLessThan(ProcessInfo.processInfo.systemUptime - start, 15)
    }

    func testAParseOfManySlowSearchesEnds() throws {
        let source = (0..<50).map { "def f\($0)():\n    pass\n" }.joined()
        let def = try XCTUnwrap(FunctionParserDefinition.forLanguage("python"))
        var now = 0.0
        let slow = FunctionListParser(editor: editor(Data(source.utf8)), definition: def, clock: { now += 1; return now })
        XCTAssertLessThan(slow.parse().count, 50)
        XCTAssertTrue(slow.gaveUp)
        let quick = FunctionListParser(editor: editor(Data(source.utf8)), definition: def, clock: { 0 })
        XCTAssertEqual(quick.parse().count, 50)
        XCTAssertFalse(quick.gaveUp)
    }

    func testEveryUpstreamFixtureMatches() throws {
        let languages = ["ada", "asm", "autoit", "bash", "batch", "c", "cpp", "cs", "css", "d", "fortran", "fortran77", "gdscript",
                         "haskell", "hollywood", "ini", "inno", "java", "latex", "lua", "makefile", "nim", "nsis", "pascal",
                         "perl", "php", "powershell", "python", "raku", "ruby", "rust", "sas", "sql", "tex", "toml",
                         "typescript", "vb", "vhdl", "xml"]
        try XCTSkipUnless(FileManager.default.fileExists(atPath: Self.fixtures.path), "upstream's fixtures are not checked out")
        var failures: [String] = []
        for language in languages {
            guard FileManager.default.fileExists(atPath: Self.fixtures.appendingPathComponent(language).path) else { continue }
            let (ours, expected) = try compare(language)
            if !same(ours, expected) { failures.append(language) }
        }
        let (js, jsExpected) = try compare("javascript.js", folder: "javascript")
        if !same(js, jsExpected) { failures.append("javascript") }
        XCTAssertEqual(failures, [], "fixtures whose tree differs from upstream's")
    }

    func testParserDefinitions() throws {
        let cpp = try XCTUnwrap(FunctionParserDefinition.forLanguage("cpp"))
        XCTAssertEqual(cpp.id, "cplusplus_syntax")
        XCTAssertNotNil(cpp.classRange, "C++ is a mixed parser")
        XCTAssertNotNil(cpp.function)
        XCTAssertNil(FunctionParserDefinition.forLanguage("json"), "no parser: an empty panel")
        XCTAssertEqual(FunctionParserDefinition.forLanguage("javascript")?.id, "javascript_function", "embedded JS uses JavaScript's")
    }

    func testTreeSortingAndSearch() {
        let entries = [FunctionEntry(name: "zeta", className: "", position: 10),
                       FunctionEntry(name: "beta", className: "K", position: 5),
                       FunctionEntry(name: "Alpha", className: "", position: 30),
                       FunctionEntry(name: "gamma", className: "K", position: 1)]
        let tree = FunctionTree(root: "f", entries: entries)
        XCTAssertEqual(tree.items.count, 3, "K holds both of its methods")
        let alpha = tree.sorted(alphabetically: true)
        XCTAssertEqual(alpha.leaves.map(\.name), ["Alpha", "beta", "gamma", "zeta"])
        let natural = tree.sorted(alphabetically: false)
        XCTAssertEqual(natural.leaves.map(\.name), ["gamma", "beta", "zeta", "Alpha"], "class K sorts by its first method's position")
        XCTAssertEqual(tree.filtered("ET").leaves.map(\.name), ["zeta", "beta"], "flat, ignoring case")
    }
}

#if canImport(AppKit)  // AppKit only; the Linux tests run the rest (MAC-90)
/// MAC-44: the panel in the window.
final class FunctionListPanelTests: XCTestCase {
    func testThePanelParsesJumpsAndFollowsTheCaret() throws {
        let window = MainWindowController()
        let tab = window.newTab()
        tab.setLanguage(LanguageCatalog.shared.language(named: "python")!)
        tab.editor.setUTF8Bytes(Data("def alpha():\n    pass\n\nclass K:\n    def beta(self):\n        pass\n\ndef gamma():\n    pass\n".utf8))
        window.setFunctionListVisible(true)
        XCTAssertTrue(window.isFunctionListVisible)
        let tree = try XCTUnwrap(window.functionList.tree)
        XCTAssertEqual(tree.leaves.map(\.name), ["beta(self)", "alpha()", "gamma()"], "class methods first, as upstream adds them")
        XCTAssertEqual(window.functionList.outline.numberOfRows, 1 + 2 + 1, "root expanded: K, alpha, gamma; K collapsed")

        tab.editor.send(SCI_GOTOLINE, 8)
        window.functionList.markEntry(caretLine: 8)
        XCTAssertEqual(window.functionList.selectedTitle, "gamma()")
        tab.editor.send(SCI_GOTOLINE, 0)
        window.functionList.markEntry(caretLine: 0)
        XCTAssertEqual(window.functionList.selectedTitle, "alpha()")

        window.functionList.sortAlphabetically = true
        let row = (0..<window.functionList.outline.numberOfRows).first {
            (window.functionList.outline.item(atRow: $0) as? FunctionListPanel.Item)?.title == "gamma()"
        }!
        window.functionList.outline.selectRowIndexes(IndexSet(integer: row), byExtendingSelection: false)
        window.functionList.activateSelection(nil)
        XCTAssertEqual(tab.editor.send(SCI_LINEFROMPOSITION, tab.editor.send(SCI_GETCURRENTPOS)), 7)
        XCTAssertEqual(tab.editor.send(SCI_GETCURRENTPOS), tab.editor.send(SCI_POSITIONFROMLINE, 7) + 4, "at the name")

        window.functionList.searchField.stringValue = "ET"
        window.functionList.controlTextDidChange(Notification(name: NSControl.textDidChangeNotification))
        XCTAssertEqual(window.functionList.outline.numberOfRows, 2, "root + beta, flat")

        tab.setLanguage(LanguageCatalog.shared.language(named: "json")!)
        window.validateMenuItem(NSMenuItem())  // any refresh path
        window.reloadFunctionList()
        XCTAssertNil(window.functionList.tree, "no parser: an empty panel")
        window.setFunctionListVisible(false)
        XCTAssertFalse(window.isFunctionListVisible)
        window.openTabs.forEach { $0.detach() }
    }
}
#endif
