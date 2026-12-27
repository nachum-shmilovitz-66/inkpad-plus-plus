#if canImport(AppKit)
import AppKit
#else
import Foundation
#endif

/// upstream's Find/Replace operations (FindReplaceDlg::processFindNext, processReplace,
/// processAll/processRange) on one Scintilla view (MAC-30). Positions are Scintilla's byte offsets.
struct SearchEngine {
    let editor: ScintillaView
    /// The clock of the limit for operations of many searches; tests bring their own.
    var clock: () -> TimeInterval = { ProcessInfo.processInfo.systemUptime }

    struct Match: Equatable {
        var start: Int
        var end: Int
    }

    enum Outcome: Equatable {
        case found(Match, wrapped: Bool)
        case notFound
        case invalidRegex
        /// The expression takes too long for this text, or too much memory: whether there is a match is not known.
        case tooComplex
    }

    /// Which of processFindNext's three callers is searching: each allows empty regex matches
    /// differently (upstream's FINDNEXTTYPE_*).
    enum FindKind {
        case findNext, replaceNext, findForReplace

        var flags: Int {
            let skip = Int(SCFIND_REGEXP_SKIPCRLFASONE)
            switch self {
            case .findNext: return Int(SCFIND_REGEXP_EMPTYMATCH_ALL) | skip
            case .replaceNext: return Int(SCFIND_REGEXP_EMPTYMATCH_NOTAFTERMATCH) | skip
            case .findForReplace:
                return Int(SCFIND_REGEXP_EMPTYMATCH_ALL) | Int(SCFIND_REGEXP_EMPTYMATCH_ALLOWATSTART) | skip
            }
        }
    }

    // MARK: - Find Next

    /// processFindNext. `fromSelectionStart` is upstream's FirstIncremental (used by Replace):
    /// the current selection may itself be the match. A match is selected with the caret at its end.
    /// `nextIncremental` is upstream's NextIncremental (incremental search's Enter / > / <): going
    /// down it starts one past the selection start, so the current match is passed over.
    func findNext(_ text: String, options: SearchOptions, kind: FindKind = .findNext,
                  fromSelectionStart: Bool = false, nextIncremental: Bool = false) -> Outcome {
        guard !text.isEmpty else { return .notFound }
        let pattern = bytes(options.prepared(text))
        let length = editor.send(SCI_GETLENGTH)
        let selStart = editor.send(SCI_GETSELECTIONSTART), selEnd = editor.send(SCI_GETSELECTIONEND)
        let up = options.effectiveBackward

        var from: Int, to: Int
        switch (up, fromSelectionStart) {
        case (false, false): (from, to) = (selEnd, length)
        case (true, false): (from, to) = (selEnd - 1, 0)
        case (false, true): (from, to) = (selStart, length)
        case (true, true): (from, to) = (selEnd, 0)
        }
        if nextIncremental && !up { from = min(selStart + 1, length) }

        var flags = options.searchFlags | kind.flags
        if editor.send(SCI_GETCHARAT, from - 1) == 0x0D && editor.send(SCI_GETCHARAT, from) == 0x0A {
            flags &= ~Int(SCFIND_REGEXP_EMPTYMATCH_MASK)  // between CR and LF: no empty match here
        }

        var wrapped = false
        var result = search(pattern, flags: flags, from: from, to: to)
        if case .notFound = result, options.wrapAround {
            wrapped = true
            result = up ? search(pattern, flags: flags, from: length, to: 0)
                        : search(pattern, flags: flags, from: 0, to: length)
        }
        guard case .found(let match, _) = result else { return result }
        select(match)
        return .found(match, wrapped: wrapped)
    }

    // MARK: - Replace

    enum ReplaceOutcome: Equatable {
        /// The selection was the match and was replaced; then the next match was looked for.
        case replaced(next: Outcome)
        /// Replaced, and (Preferences: "Replace: Don't move to the following occurrence") no more.
        case replacedOnly
        /// The selection was not a match: Replace acted as Find Next and selected this one.
        case foundOnly(Match)
        case notFound
        case invalidRegex
        case tooComplex
        case readOnly
    }

    /// processReplace: replaces the selection if it is a match, then finds the next one.
    func replace(_ text: String, with replacement: String, options: SearchOptions, stopAfterReplacing: Bool = false) -> ReplaceOutcome {
        guard editor.send(SCI_GETREADONLY) == 0 else { return .readOnly }
        let selStart = editor.send(SCI_GETSELECTIONSTART), selEnd = editor.send(SCI_GETSELECTIONEND)
        switch findNext(text, options: options, kind: .findForReplace, fromSelectionStart: true) {
        case .invalidRegex: return .invalidRegex
        case .tooComplex: return .tooComplex
        case .notFound: return .notFound
        case .found(let match, _) where match != Match(start: selStart, end: selEnd):
            return .foundOnly(match)
        case .found(let match, _):
            // findNext left the target on the match, as processReplace's replaceTarget expects.
            editor.send(SCI_SETTARGETRANGE, match.start, match.end)
            let replacedLength = replaceTarget(with: replacement, options: options)
            let caret = match.start + replacedLength
            editor.send(SCI_SETSEL, caret, caret)
            if stopAfterReplacing { return .replacedOnly }
            return .replaced(next: findNext(text, options: options, kind: .replaceNext, fromSelectionStart: true))
        }
    }

    // MARK: - Count, Replace All

    /// Count (and Mark, which counts and paints), Replace All, and Find All (the results pane).
    enum AllOperation { case count, replaceAll, findAll }

    enum AllOutcome: Equatable {
        case done(Int, scope: SearchScope)
        case invalidRegex
        /// Given up on the way: nothing is replaced, though some matches may be painted.
        case tooComplex
        case readOnly
    }

    /// The range an "all" operation covers (processAll): the selection with In selection, the
    /// whole file with Wrap around, otherwise from the caret onwards in the search direction.
    func scope(for operation: AllOperation, options: SearchOptions) -> (range: Range<Int>, scope: SearchScope) {
        let length = editor.send(SCI_GETLENGTH)
        let selStart = editor.send(SCI_GETSELECTIONSTART), selEnd = editor.send(SCI_GETSELECTIONEND)
        if options.inSelection && hasUsableSelection {
            return (selStart..<selEnd, .selection)
        }
        // Find All always covers the whole document unless limited to the selection.
        if operation == .findAll { return (0..<length, .entireFile) }
        if options.wrapAround { return (0..<length, .entireFile) }
        return options.effectiveBackward ? (0..<selEnd, .startToCaret) : (selStart..<length, .caretToEnd)
    }

    /// upstream enables In selection only for a non-empty, non-rectangular single selection.
    var hasUsableSelection: Bool {
        editor.send(SCI_GETSELECTIONS) == 1 && editor.send(SCI_GETSELECTIONMODE) == Int(SC_SEL_STREAM)
            && editor.send(SCI_GETSELECTIONEND) > editor.send(SCI_GETSELECTIONSTART)
    }

    func count(_ text: String, options: SearchOptions) -> AllOutcome {
        processAll(.count, text, replacement: "", options: options)
    }

    /// Replace All is one undo step, or nothing at all when the search is given up; with In selection the
    /// selection then covers the edited range.
    func replaceAll(_ text: String, with replacement: String, options: SearchOptions) -> AllOutcome {
        guard editor.send(SCI_GETREADONLY) == 0 else { return .readOnly }
        return processAll(.replaceAll, text, replacement: replacement, options: options)
    }

    /// processRange. `onMatch` sees each match of a Count — Mark All and the token styles are
    /// counts that also paint what they find.
    func processAll(_ operation: AllOperation, _ text: String, replacement: String,
                    options: SearchOptions, onMatch: ((Match) -> Void)? = nil) -> AllOutcome {
        let (range, scope) = scope(for: operation, options: options)
        guard !text.isEmpty else { return .done(0, scope: scope) }
        let pattern = bytes(options.prepared(text))
        var flags = options.searchFlags | Int(SCFIND_REGEXP_SKIPCRLFASONE)
        if operation != .count { flags |= Int(SCFIND_REGEXP_EMPTYMATCH_NOTAFTERMATCH) }

        var start = range.lowerBound, end = range.upperBound
        var count = 0
        var isInvalid = false
        let time = options.mode == .regex ? RegexTime(clock: clock) : nil

        /// False when the search was given up.
        func work() -> Bool {
            while true {
                // How far the text is searched, as it was before the replacements.
                if count > 0, let time, time.isOver(bytes: start - end + range.count, matches: count) { return false }
                switch search(pattern, flags: flags, from: start, to: end) {
                case .invalidRegex:
                    isInvalid = true
                    return true
                case .tooComplex: return false
                case .notFound: return true
                case .found(let match, _):
                    guard match.end <= end else { return true }
                    var delta = 0
                    onMatch?(match)
                    if operation == .replaceAll {
                        delta = replaceTarget(with: replacement, options: options) - (match.end - match.start)
                    }
                    count += 1
                    let reachedEnd = match.end == end  // stops an endless "$" replace
                    start = match.end + delta
                    end += delta
                    if reachedEnd { return true }
                }
            }
        }
        let isDone = operation == .replaceAll ? editor.attempt(range, canFail: time != nil, work) : work()
        if !isDone { return .tooComplex }
        if isInvalid { return .invalidRegex }
        if operation == .replaceAll && scope == .selection {
            editor.send(SCI_SETSEL, range.lowerBound, end)
        }
        return .done(count, scope: scope)
    }

    // MARK: - Scintilla

    private func bytes(_ text: String) -> [UInt8] { Array(text.utf8) }

    private func search(_ pattern: [UInt8], flags: Int, from: Int, to: Int) -> Outcome {
        guard !pattern.isEmpty else { return .notFound }
        editor.send(SCI_SETSEARCHFLAGS, flags)
        editor.send(SCI_SETTARGETRANGE, from, to)
        let position = editor.searchInTarget(pattern)
        switch position {
        case 0...: break
        case -1: return .notFound
        case -2: return .invalidRegex
        default: return .tooComplex
        }
        return .found(Match(start: position, end: editor.send(SCI_GETTARGETEND)), wrapped: false)
    }

    /// Replaces the target: Boost's format string in Regex mode, the converted text in Extended
    /// mode, the literal text otherwise. Returns the inserted length.
    private func replaceTarget(with replacement: String, options: SearchOptions) -> Int {
        editor.replaceTarget(bytes(options.prepared(replacement)), regex: options.mode == .regex)
    }

    /// Searching::displaySectionCentered: unfold, scroll into view, select with the caret at the end.
    private func select(_ match: Match) {
        let firstLine = editor.send(SCI_LINEFROMPOSITION, match.start)
        let lastLine = editor.send(SCI_LINEFROMPOSITION, match.end)
        for line in firstLine...lastLine { editor.send(SCI_ENSUREVISIBLE, line) }
        editor.send(SCI_GOTOPOS, match.end)
        editor.send(SCI_SETANCHOR, match.start)
        editor.send(SCI_SCROLLRANGE, match.start, match.end)
    }
}

/// A regular expression takes too long for the text; what was changed is taken back (#21).
struct SearchGivenUp: Error, Equatable {
    static let title = "Nothing Was Changed"
    static let message = "The search takes too long for this text. Try it on a selection."
}

/// The time an operation of many regex searches has. The engine ends a single search that is too slow, but
/// a thousand that are nearly so freeze the app as well. Text got through and matches earn time, far more
/// than they need: an ordinary operation in a huge text goes on to its end. As on Android (RegexWork.kt).
struct RegexTime {
    private let clock: () -> TimeInterval
    private let start: TimeInterval

    init(clock: @escaping () -> TimeInterval = { ProcessInfo.processInfo.systemUptime }) {
        self.clock = clock
        start = clock()
    }

    /// 5 seconds, 2 more for every million bytes and 1 more for every 10,000 matches.
    func isOver(bytes: Int, matches: Int) -> Bool {
        clock() - start > 5 + Double(bytes) * 2e-6 + Double(matches) * 1e-4
    }
}

extension ScintillaView {
    /// Runs `edit`, which changes only `range`, as one undo step. When it answers false or throws, the text
    /// and the selection are as before; only what `canFail` is prepared for that inside a macro's step.
    func attempt(_ range: Range<Int>, canFail: Bool = true, _ edit: () throws -> Bool) rethrows -> Bool {
        // Within a macro's undo group, Undo would take back the steps before this one as well.
        let before = canFail && send(SCI_GETUNDOSEQUENCE) != 0 ? [UInt8](utf8Bytes()[range]) : nil
        let anchor = send(SCI_GETANCHOR), caret = send(SCI_GETCURRENTPOS)
        let length = send(SCI_GETLENGTH), undoable = send(SCI_GETUNDOCURRENT)
        // Empty matches replaced by nothing are no change: Undo would take back what the user did before.
        var isChanged: Bool { send(SCI_GETUNDOCURRENT) != undoable }
        func takeBack() {
            if let before, isChanged {
                send(SCI_SETTARGETRANGE, range.lowerBound, range.upperBound + send(SCI_GETLENGTH) - length)
                replaceTarget(before)
            }
            send(SCI_ENDUNDOACTION)
            if before == nil, isChanged { send(SCI_UNDO) }
            send(SCI_SETSEL, anchor, caret)
        }
        send(SCI_BEGINUNDOACTION)
        do {
            if try edit() {
                send(SCI_ENDUNDOACTION)
                return true
            }
        } catch {
            takeBack()
            throw error
        }
        takeBack()
        return false
    }
}
