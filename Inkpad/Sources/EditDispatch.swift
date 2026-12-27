#if os(Linux) || os(iOS)
import Foundation

/// The Edit menu's command tables and what each tag does (MAC-95 on Linux, shared since MAC-104 for
/// iOS): Line Operations, Blank Operations, Comment/Uncomment, Copy to Clipboard and Read-Only, by
/// the tags the Mac's menu items carry, so recorded macros ("lineOperation:" tag 33) play the same
/// everywhere. The commands themselves are the shared LineOperations / EditCommands. The Mac keeps
/// its AppKit MainWindowController actions, so the file is empty there.
enum EditDispatch {
    struct Entry {
        let title: String
        let tag: Int
    }

    /// Line Operations, with nil for a separator.
    static let lineOperations: [Entry?] = {
        let sorts: [Entry] = [
            Entry(title: "Sort Lines Lexicographically Ascending", tag: 30), Entry(title: "Sort Lines Lex. Ascending Ignoring Case", tag: 31),
            Entry(title: "Sort Lines In Locale Order Ascending", tag: 32), Entry(title: "Sort Lines As Integers Ascending", tag: 33),
            Entry(title: "Sort Lines As Decimals (Comma) Ascending", tag: 34), Entry(title: "Sort Lines As Decimals (Dot) Ascending", tag: 35),
            Entry(title: "Sort Lines By Length Ascending", tag: 36),
        ]
        let descending = sorts.map { Entry(title: $0.title.replacingOccurrences(of: "Ascending", with: "Descending"), tag: $0.tag + 10) }
        let head: [Entry?] = [
            Entry(title: "Duplicate Current Line", tag: 1), Entry(title: "Remove Duplicate Lines", tag: 2),
            Entry(title: "Remove Consecutive Duplicate Lines", tag: 3), Entry(title: "Split Lines", tag: 4),
            Entry(title: "Join Lines", tag: 5), Entry(title: "Move Up Current Line", tag: 6), Entry(title: "Move Down Current Line", tag: 7),
            Entry(title: "Remove Empty Lines", tag: 8), Entry(title: "Remove Empty Lines (Containing Blank characters)", tag: 9),
            Entry(title: "Insert Blank Line Above Current", tag: 10), Entry(title: "Insert Blank Line Below Current", tag: 11), nil,
            Entry(title: "Reverse Line Order", tag: 20), Entry(title: "Randomize Line Order", tag: 21), nil,
        ]
        return head + sorts.map { $0 } + [nil] + descending.map { $0 }
    }()

    static let blankOperations: [Entry] = [
        Entry(title: "Trim Trailing Space", tag: 1), Entry(title: "Trim Leading Space", tag: 2),
        Entry(title: "Trim Leading and Trailing Space", tag: 3), Entry(title: "EOL to Space", tag: 4),
        Entry(title: "Trim both and EOL to Space", tag: 5), Entry(title: "TAB to Space", tag: 6),
        Entry(title: "Space to TAB (All)", tag: 7), Entry(title: "Space to TAB (Leading)", tag: 8),
    ]

    static let comments: [Entry] = [
        Entry(title: "Toggle Single Line Comment", tag: 0), Entry(title: "Single Line Comment", tag: 1),
        Entry(title: "Single Line Uncomment", tag: 2), Entry(title: "Block Comment", tag: 3), Entry(title: "Block Uncomment", tag: 4),
    ]

    /// Copy to Clipboard, with nil for a separator.
    static let copyToClipboard: [Entry?] = [
        Entry(title: "Copy Current Full File path", tag: 0), Entry(title: "Copy Current Filename", tag: 1),
        Entry(title: "Copy Current Dir. Path", tag: 2), nil, Entry(title: "Copy All Filenames", tag: 3),
        Entry(title: "Copy All File Paths", tag: 4),
    ]

    static let readOnly: [Entry] = [
        Entry(title: "Read-Only on Current Document", tag: 0), Entry(title: "Read-Only for All Documents", tag: 1),
        Entry(title: "Clear Read-Only for All Documents", tag: 2),
    ]

    /// Line Operations by tag. A sort that cannot read its lines (as integers, decimals) throws
    /// LineOperations.SortError with upstream's message, changing nothing; SearchGivenUp says that
    /// it takes too long.
    static func lineOperation(_ tag: Int, editor: ScintillaView) throws {
        let ops = LineOperations(editor: editor)
        switch tag {
        case 1: ops.duplicateLine()
        case 2: ops.removeDuplicateLines()
        case 3: ops.removeConsecutiveDuplicateLines()
        case 4: ops.splitLines()
        case 5: ops.joinLines()
        case 6: ops.moveLines(up: true)
        case 7: ops.moveLines(up: false)
        case 8: try ops.removeEmptyLines(includingBlank: false)
        case 9: try ops.removeEmptyLines(includingBlank: true)
        case 10: ops.insertBlankLine(above: true)
        case 11: ops.insertBlankLine(above: false)
        case 20: try ops.sortLines(.reverse)
        case 21: try ops.sortLines(.randomize)
        case 30...36, 40...46:
            let kinds: [LineOperations.SortKind] = [.lexicographic, .ignoringCase, .locale, .integers, .decimalsComma, .decimalsDot, .length]
            try ops.sortLines(kinds[(tag - 30) % 10], descending: tag >= 40)
        default: break
        }
    }

    /// Trimming throws SearchGivenUp, changing nothing, when it takes too long.
    static func blankOperation(_ tag: Int, editor: ScintillaView) throws {
        let ops = LineOperations(editor: editor)
        switch tag {
        case 1: try ops.trim(.trailing)
        case 2: try ops.trim(.leading)
        case 3: try ops.trim(.both)
        case 4: ops.eolToSpace()
        case 5: try ops.trimAndEolToSpace()
        case 6: ops.convertTabs(.tabToSpace)
        case 7: ops.convertTabs(.spaceToTabAll)
        case 8: ops.convertTabs(.spaceToTabLeading)
        default: break
        }
    }

    static func comment(_ tag: Int, editor: ScintillaView, language: LanguageInfo) {
        let commands = EditCommands(editor: editor)
        let tokens = EditCommands.tokens(for: language)
        switch tag {
        case 0: _ = commands.lineComment(.toggle, tokens: tokens, language: language.name)
        case 1: _ = commands.lineComment(.comment, tokens: tokens, language: language.name)
        case 2: _ = commands.lineComment(.uncomment, tokens: tokens, language: language.name)
        case 3: commands.blockComment(tokens: tokens, language: language.name)
        default: _ = commands.blockUncomment(tokens: tokens, language: language.name)
        }
    }

    /// A document as Copy to Clipboard sees it: its path (or its tab name while unsaved).
    struct Named {
        var url: URL?
        var displayName: String
        var path: String { url?.path ?? displayName }
        var name: String { url?.lastPathComponent ?? displayName }
        var directory: String { url?.deletingLastPathComponent().path ?? "" }
    }

    /// Copy Current Full File path / Filename / Dir. Path, Copy All Filenames / File Paths.
    static func clipboardText(_ tag: Int, active: Named?, all: [Named]) -> String? {
        switch tag {
        case 0: return active?.path
        case 1: return active?.name
        case 2: return active?.directory
        case 3: return all.map { $0.name + "\n" }.joined()
        case 4: return all.map { $0.path + "\n" }.joined()
        default: return nil
        }
    }
}
#endif
