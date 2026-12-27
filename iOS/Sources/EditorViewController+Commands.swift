import SwiftUI
import UIKit

/// Every command on iOS registered once (MAC-104) under the Mac's action names, with the Mac's
/// keys (a hardware keyboard on iOS works as on a Mac): the File, Edit, Search, View, Macro and
/// Settings commands. Menus and key commands are built from the registry, so a Shortcut Mapper
/// change and macro recording reach all of them.
extension EditorViewController {
    // MARK: - Registration

    func registerCommands() {
        let c = commands
        let up = "\u{F700}", down = "\u{F701}", f2 = "\u{F705}", f4 = "\u{F707}", f7 = "\u{F70A}"

        // File
        c.register("newDocument:", "New", category: "File", key: "n") { [weak self] in self?.newDocumentCommand() }
        c.register("openDocument:", "Open…", category: "File", key: "o") { [weak self] in self?.showOpenPicker() }
        c.register("openFolderAsWorkspace:", "Open Folder as Workspace…", category: "File") { [weak self] in self?.showWorkspaceFolderPicker() }
        // Help (MAC-106)
        c.register("sendFeedback:", FeedbackText.menu, category: "Help") { [weak self] in self?.showFeedback() }
        c.register("orderFrontStandardAboutPanel:", "About \(AppName.display)", category: "Help") { [weak self] in self?.showAbout() }
        c.register("saveDocument:", "Save", category: "File", key: "s") { [weak self] in self?.save() }
        c.register("saveDocumentAs:", "Save As…", category: "File", key: "s", [.command, .shift]) { [weak self] in self?.showSaveAsPicker() }
        c.register("saveAllDocuments:", "Save All", category: "File", key: "s", [.command, .alternate]) { [weak self] in self?.saveAll() }
        c.register("closeTab:", "Close", category: "File", key: "w") { [weak self] in self.map { $0.close($0.document) } }
        c.register("closeAllTabs:", "Close All", category: "File", key: "w", [.command, .shift]) { [weak self] in self?.closeAll() }
        c.register("selectNextTab:", "Show Next Tab", category: "Window", key: "\t", .control) { [weak self] in self?.nextTabCommand() }
        c.register("selectPreviousTab:", "Show Previous Tab", category: "Window", key: "\t", [.control, .shift]) { [weak self] in
            self?.previousTabCommand()
        }

        // Edit
        let edit = "Edit"
        c.register("undo:", "Undo", category: edit) { [weak self] in self?.document.view.send(SCI_UNDO) }
        c.register("redo:", "Redo", category: edit) { [weak self] in self?.document.view.send(SCI_REDO) }
        c.register("cut:", "Cut", category: edit) { [weak self] in self?.document.view.send(SCI_CUT) }
        c.register("copy:", "Copy", category: edit) { [weak self] in self?.document.view.send(SCI_COPY) }
        c.register("paste:", "Paste", category: edit) { [weak self] in self?.document.view.send(SCI_PASTE) }
        c.register("clear:", "Delete", category: edit) { [weak self] in self?.document.view.send(SCI_CLEAR) }
        c.register("selectAll:", "Select All", category: edit) { [weak self] in self?.document.view.send(SCI_SELECTALL) }
        c.register("beginEndSelect:", "Begin/End Select", category: edit, key: "b", [.command, .shift]) { [weak self] in
            self?.beginEndSelect(column: false)
        }
        c.register("beginEndSelectColumn:", "Begin/End Select in Column Mode", category: edit, key: "b", [.command, .alternate, .shift]) {
            [weak self] in self?.beginEndSelect(column: true)
        }
        c.register("showColumnEditor:", "Column Editor…", category: edit, key: "c", [.command, .alternate]) { [weak self] in
            self?.showColumnEditor()
        }
        for entry in EditDispatch.copyToClipboard.compactMap({ $0 }) {
            c.register("copyPathToClipboard:", tag: entry.tag, entry.title, category: "Copy to Clipboard") { [weak self] in
                self?.copyPathToClipboard(entry.tag)
            }
        }
        c.register("changeIndent:", tag: 1, "Increase Line Indent", category: "Indent", key: "]") { [weak self] in
            self?.editable { EditCommands(editor: $0).indent(increase: true) }
        }
        c.register("changeIndent:", tag: 0, "Decrease Line Indent", category: "Indent", key: "[") { [weak self] in
            self?.editable { EditCommands(editor: $0).indent(increase: false) }
        }
        let caseKeys: [UIKeyModifierFlags?] = [[.command, .shift], .command, [.command, .control], [.command, .control, .shift],
                                               [.command, .control, .alternate], [.command, .control, .alternate, .shift], nil, nil]
        for conversion in CaseConversion.allCases {
            let mods = caseKeys[conversion.rawValue]
            c.register("convertCase:", tag: conversion.rawValue, conversion.title, category: "Convert Case to",
                       key: mods == nil ? "" : "u", mods ?? .command) { [weak self] in
                self?.editable { EditCommands(editor: $0).convertCase(conversion) }
            }
        }
        let lineKeys: [Int: (String, UIKeyModifierFlags)] = [
            4: ("i", .command), 5: ("j", .command), 6: (up, [.command, .alternate]), 7: (down, [.command, .alternate]),
            10: ("\r", [.command, .alternate]), 11: ("\r", [.command, .alternate, .shift]),
        ]
        for entry in EditDispatch.lineOperations.compactMap({ $0 }) {
            let key = lineKeys[entry.tag]
            c.register("lineOperation:", tag: entry.tag, entry.title, category: "Line Operations", key: key?.0 ?? "", key?.1 ?? .command) {
                [weak self] in self?.lineOperation(entry.tag)
            }
        }
        let commentKeys: [Int: (String, UIKeyModifierFlags)] = [0: ("/", .command), 1: ("k", .command), 2: ("k", [.command, .shift]),
                                                                3: ("/", [.command, .alternate])]
        for entry in EditDispatch.comments {
            let key = commentKeys[entry.tag]
            c.register("commentCommand:", tag: entry.tag, entry.title, category: "Comment/Uncomment", key: key?.0 ?? "", key?.1 ?? .command) {
                [weak self] in self?.comment(entry.tag)
            }
        }
        for entry in EditDispatch.blankOperations {
            c.register("blankOperation:", tag: entry.tag, entry.title, category: "Blank Operations") { [weak self] in
                self?.blankOperation(entry.tag)
            }
        }
        for entry in EditDispatch.readOnly {
            c.register("readOnlyCommand:", tag: entry.tag, entry.title, category: "Read-Only in \(AppName.display)") { [weak self] in
                self?.readOnlyCommand(entry.tag)
            }
        }

        // Search
        let search = "Search"
        c.register("showFindPanel:", "Find…", category: search, key: "f") { [weak self] in self?.showFind(.find) }
        c.register("findNextMatch:", "Find Next", category: search, key: "g") { [weak self] in self?.findPanel.findNext() }
        c.register("findPreviousMatch:", "Find Previous", category: search, key: "g", [.command, .shift]) { [weak self] in
            self?.findPanel.findNext(reversed: true)
        }
        c.register("selectAndFindNext:", "Select and Find Next", category: search, key: "g", [.command, .alternate]) { [weak self] in
            self?.findPanel.selectAndFindNext(reversed: false)
        }
        c.register("selectAndFindPrevious:", "Select and Find Previous", category: search, key: "g", [.command, .alternate, .shift]) {
            [weak self] in self?.findPanel.selectAndFindNext(reversed: true)
        }
        c.register("useSelectionForFind:", "Use Selection for Find", category: search, key: "e") { [weak self] in
            self?.findPanel.useSelectionForFind()
        }
        c.register("showIncrementalSearch:", "Incremental Search", category: search, key: "i", [.command, .alternate]) { [weak self] in
            self?.incrementalBar.open()
        }
        c.register("showGoTo:", "Go To…", category: search, key: "l") { [weak self] in self?.showGoTo() }
        c.register("showReplacePanel:", "Replace…", category: search, key: "f", [.command, .alternate]) { [weak self] in self?.showFind(.replace) }
        c.register("showFindInFilesPanel:", "Find in Files…", category: search, key: "f", [.command, .shift]) { [weak self] in
            self?.showFind(.findInFiles)
        }
        c.register("showMarkPanel:", "Mark…", category: search, key: "m", [.command, .shift]) { [weak self] in self?.showFind(.mark) }
        c.register("toggleSearchResultsWindow:", "Search Results Window", category: search, key: f7, []) { [weak self] in
            self?.searchResultsCommand()
        }
        c.register("nextSearchResult:", "Next Search Result", category: search, key: f4, []) { [weak self] in
            self?.searchResults.step(forward: true)
        }
        c.register("previousSearchResult:", "Previous Search Result", category: search, key: f4, .shift) { [weak self] in
            self?.searchResults.step(forward: false)
        }
        let styles = ["Using 1st Style", "Using 2nd Style", "Using 3rd Style", "Using 4th Style", "Using 5th Style"]
        for (tag, title) in styles.enumerated() {
            c.register("styleAllOccurrences:", tag: tag, title, category: "Style All Occurrences of Token") { [weak self] in
                self?.marker.styleAllOccurrences(style: tag)
            }
            c.register("styleOneToken:", tag: tag, title, category: "Style One Token") { [weak self] in
                self?.marker.styleOneToken(style: tag)
            }
        }
        for (tag, title) in (styles + ["Clear all Styles"]).enumerated() {
            c.register("clearStyle:", tag: tag, title, category: "Clear Style") { [weak self] in
                guard let marker = self?.marker else { return }
                tag < 5 ? marker.clearStyle(MarkIndicator.styles[tag]) : marker.clearAllStyles()
            }
        }
        for (tag, title) in (styles + ["Find Mark Style"]).enumerated() {
            let key = tag < 5 ? String(tag + 1) : "0"
            c.register("jumpUp:", tag: tag, title, category: "Jump Up", key: key, [.command, .alternate]) { [weak self] in
                self?.jump(tag, down: false)
            }
            c.register("jumpDown:", tag: tag, title, category: "Jump Down", key: key) { [weak self] in self?.jump(tag, down: true) }
        }
        for (tag, title) in (styles + ["All Styles", "Find Mark Style"]).enumerated() {
            c.register("copyStyledText:", tag: tag, title, category: "Copy Styled Text") { [weak self] in
                guard let marker = self?.marker else { return }
                let indicators = tag < 5 ? [MarkIndicator.styles[tag]] : (tag == 5 ? MarkIndicator.styles : [MarkIndicator.findMark])
                if let text = marker.markedText(indicators) { AppEnvironment.pasteboard.string = text }
            }
        }
        let bookmark = "Bookmark"
        c.register("toggleBookmark:", "Toggle Bookmark", category: bookmark, key: f2) { [weak self] in self?.marker.toggleBookmark() }
        c.register("nextBookmark:", "Next Bookmark", category: bookmark, key: f2, []) { [weak self] in
            _ = self?.marker.gotoBookmark(next: true)
        }
        c.register("previousBookmark:", "Previous Bookmark", category: bookmark, key: f2, .shift) { [weak self] in
            _ = self?.marker.gotoBookmark(next: false)
        }
        c.register("clearAllBookmarks:", "Clear All Bookmarks", category: bookmark) { [weak self] in self?.marker.clearAllBookmarks() }
        c.register("cutBookmarkedLines:", "Cut Bookmarked Lines", category: bookmark) { [weak self] in
            guard let self else { return }
            AppEnvironment.pasteboard.string = self.marker.cutBookmarkedLines()
        }
        c.register("copyBookmarkedLines:", "Copy Bookmarked Lines", category: bookmark) { [weak self] in
            guard let self else { return }
            AppEnvironment.pasteboard.string = self.marker.bookmarkedLinesText()
        }
        c.register("pasteToBookmarkedLines:", "Paste to (Replace) Bookmarked Lines", category: bookmark) { [weak self] in
            guard let self, let text = AppEnvironment.pasteboard.string else { return }
            self.marker.replaceBookmarkedLines(with: text)
        }
        c.register("removeBookmarkedLines:", "Remove Bookmarked Lines", category: bookmark) { [weak self] in
            self?.marker.removeBookmarkedLines()
        }
        c.register("removeUnbookmarkedLines:", "Remove Non-Bookmarked Lines", category: bookmark) { [weak self] in
            self?.marker.removeUnbookmarkedLines()
        }
        c.register("inverseBookmarks:", "Inverse Bookmark", category: bookmark) { [weak self] in self?.marker.inverseBookmarks() }

        // View
        let view = "View"
        c.register("toggleShowAllCharacters:", "Show All Characters", category: view) { [weak self] in self?.toggleShowAllCharacters() }
        c.register("toggleWordWrap:", "Word Wrap", category: view) { [weak self] in self?.toggleWordWrap() }
        c.register("zoomInText:", "Zoom In", category: view, key: "+") { [weak self] in self?.zoomInCommand() }
        c.register("zoomInText:", tag: 1, "Zoom In (=)", category: view, key: "=") { [weak self] in self?.zoomInCommand() }
        c.register("zoomOutText:", "Zoom Out", category: view, key: "-") { [weak self] in self?.zoomOutCommand() }
        c.register("restoreTextZoom:", "Restore Default Zoom", category: view, key: "0") { [weak self] in self?.restoreZoomCommand() }
        c.register("toggleWorkspace:", "Folder as Workspace", category: view) { [weak self] in self?.panels.toggle(.workspace) }
        c.register("toggleDocumentMap:", "Document Map", category: view) { [weak self] in self?.panels.toggle(.documentMap) }
        c.register("toggleFunctionList:", "Function List", category: view) { [weak self] in self?.panels.toggle(.functionList) }
        c.register("moveToOtherView:", "Move to Other View", category: view) { [weak self] in self?.moveToOtherView() }
        c.register("cloneToOtherView:", "Clone to Other View", category: view) { [weak self] in self?.cloneToOtherView() }
        c.register("switchToOtherView:", "Switch to Other View", category: view) { [weak self] in self?.switchToOtherView() }
        c.register("toggleSyncVerticalScrolling:", "Synchronize Vertical Scrolling", category: view) { [weak self] in
            self?.toggleSyncVerticalScrolling()
        }
        c.register("toggleSyncHorizontalScrolling:", "Synchronize Horizontal Scrolling", category: view) { [weak self] in
            self?.toggleSyncHorizontalScrolling()
        }

        // Macro
        let macro = "Macro"
        c.register("startRecording:", "Start Recording", category: macro, key: "r", [.command, .shift]) { [weak self] in
            self?.toggleRecording()
        }
        c.register("stopRecording:", "Stop Recording", category: macro) { [weak self] in self?.stopRecording() }
        c.register("playbackMacro:", "Playback", category: macro, key: "p", [.command, .shift]) { [weak self] in
            guard let self else { return }
            self.playMacro(self.commands.recorder.steps, times: 1)
        }
        c.register("saveCurrentMacro:", "Save Current Recorded Macro…", category: macro) { [weak self] in self?.saveCurrentMacro() }
        c.register("showRunMacroDialog:", "Run a Macro Multiple Times…", category: macro) { [weak self] in self?.showRunMacro() }
        c.register("showShortcutMapperMacros:", "Modify Shortcut/Delete Macro…", category: macro) { [weak self] in
            self?.showShortcutMapper(.macros)
        }

        // Settings
        c.register("showStyleConfigurator:", "Style Configurator…", category: "Settings") { [weak self] in self?.showStyleConfigurator() }
        c.register("showShortcutMapper:", "Shortcut Mapper…", category: "Settings") { [weak self] in self?.showShortcutMapper(.mainMenu) }
        c.register("showPreferences:", "Settings…", category: "Settings", key: ",") { [weak self] in self?.showSettings() }

        commands.recorder.runCommand = { [weak self] action, tag in self?.commands.perform(action: action, tag: tag) }
    }

    // MARK: - Keys

    /// Every registered shortcut, then each saved macro's own.
    var registeredKeyCommands: [UIKeyCommand] {
        let macros = MacroStore.shared.macros.enumerated().compactMap { index, macro -> (id: String, title: String, shortcut: ShortcutStore.Shortcut)? in
            macro.key.isEmpty ? nil : (AppCommand.id("runSavedMacro:", index), macro.name, ShortcutStore.Shortcut(key: macro.key, modifiers: macro.modifiers))
        }
        return commands.keyCommands(action: #selector(runKeyCommand(_:)), extra: macros)
    }

    @objc func runKeyCommand(_ sender: UIKeyCommand) {
        guard let id = sender.propertyList as? String else { return }
        run(id)
    }

    /// A command by its id, a saved macro ("runSavedMacro:#2") included.
    func run(_ id: String) {
        if id.hasPrefix("runSavedMacro:#"), let index = Int(id.dropFirst("runSavedMacro:#".count)) {
            runSavedMacro(index)
        } else {
            commands.perform(id)
        }
    }

    // MARK: - Menus

    /// A menu item for a registered command: its title, and the command's shortcut as subtitle.
    func menuAction(_ id: String, title: String? = nil, image: String? = nil, on: Bool? = nil, enabled: Bool = true) -> UIAction {
        let command = commands.commands[id]
        let action = UIAction(title: title ?? command?.title ?? id, image: image.flatMap { UIImage(systemName: $0) },
                              attributes: enabled ? [] : .disabled, state: on == true ? .on : .off) { [weak self] _ in self?.run(id) }
        let shortcut = KeyInput.describe(commands.shortcut(for: id))
        if !shortcut.isEmpty { action.discoverabilityTitle = shortcut }
        return action
    }

    func menu(_ title: String, image: String? = nil, _ action: String, _ entries: [EditDispatch.Entry?]) -> UIMenu {
        var groups: [[UIMenuElement]] = [[]]
        for entry in entries {
            if let entry {
                groups[groups.count - 1].append(menuAction(AppCommand.id(action, entry.tag)))
            } else {
                groups.append([])
            }
        }
        let children: [UIMenuElement] = groups.count == 1 ? groups[0] : groups.map { UIMenu(options: .displayInline, children: $0) }
        return UIMenu(title: title, image: image.flatMap { UIImage(systemName: $0) }, children: children)
    }

    func makeEditMenu() -> UIMenu {
        let readOnly = document.view.send(SCI_GETREADONLY) != 0
        let clipboard = UIMenu(options: .displayInline, children: ["undo:", "redo:", "cut:", "copy:", "paste:", "clear:", "selectAll:"].map {
            menuAction(AppCommand.id($0))
        })
        let select = UIMenu(options: .displayInline, children: [
            menuAction(AppCommand.id("beginEndSelect:"), on: beginSelectPosition != nil && !beginSelectColumnMode),
            menuAction(AppCommand.id("beginEndSelectColumn:"), on: beginSelectPosition != nil && beginSelectColumnMode),
            menuAction(AppCommand.id("showColumnEditor:"), image: "tablecells", enabled: !readOnly),
        ])
        let cases = CaseConversion.allCases.map { EditDispatch.Entry(title: $0.title, tag: $0.rawValue) }
        let operations = UIMenu(options: .displayInline, children: [
            menu("Copy to Clipboard", image: "doc.on.clipboard", "copyPathToClipboard:", EditDispatch.copyToClipboard),
            menu("Indent", image: "increase.indent", "changeIndent:", [EditDispatch.Entry(title: "Increase Line Indent", tag: 1),
                                                                       EditDispatch.Entry(title: "Decrease Line Indent", tag: 0)]),
            menu("Convert Case to", image: "textformat", "convertCase:", cases),
            menu("Line Operations", image: "list.bullet", "lineOperation:", EditDispatch.lineOperations),
            menu("Comment/Uncomment", image: "text.bubble", "commentCommand:", EditDispatch.comments),
            menu("Blank Operations", image: "space", "blankOperation:", EditDispatch.blankOperations),
        ])
        let readOnlyMenu = menu("Read-Only in \(AppName.display)", image: "lock", "readOnlyCommand:", EditDispatch.readOnly)
        return UIMenu(title: "Edit", image: UIImage(systemName: "pencil"), children: [clipboard, select, operations, readOnlyMenu])
    }

    func makeMacroMenu() -> UIMenu {
        let recorder = commands.recorder
        let hasRecording = !recorder.steps.isEmpty && !recorder.isRecording
        var children: [UIMenuElement] = [UIMenu(options: .displayInline, children: [
            menuAction(AppCommand.id("startRecording:"), image: "record.circle", enabled: !recorder.isRecording),
            menuAction(AppCommand.id("stopRecording:"), image: "stop.circle", enabled: recorder.isRecording),
            menuAction(AppCommand.id("playbackMacro:"), image: "play", enabled: hasRecording),
            menuAction(AppCommand.id("saveCurrentMacro:"), enabled: hasRecording && !recorder.recordingSaved),
            menuAction(AppCommand.id("showRunMacroDialog:"), enabled: hasRecording || !MacroStore.shared.macros.isEmpty),
        ])]
        let macros = MacroStore.shared.macros
        if !macros.isEmpty {
            children.append(UIMenu(options: .displayInline, children: macros.enumerated().map { index, macro in
                let action = UIAction(title: macro.name) { [weak self] _ in self?.runSavedMacro(index) }
                let shortcut = KeyInput.describe(macro.key.isEmpty ? nil : ShortcutStore.Shortcut(key: macro.key, modifiers: macro.modifiers))
                if !shortcut.isEmpty { action.discoverabilityTitle = shortcut }
                return action
            }))
            children.append(menuAction(AppCommand.id("showShortcutMapperMacros:")))
        }
        return UIMenu(title: "Macro", image: UIImage(systemName: "record.circle"), children: children)
    }

    // MARK: - Edit commands

    private func editable(_ body: (ScintillaView) -> Void) {
        guard document.view.send(SCI_GETREADONLY) == 0 else { findPanel.beep(); return }
        body(document.view)
    }

    func lineOperation(_ tag: Int) {
        editable { editor in
            do {
                try EditDispatch.lineOperation(tag, editor: editor)
            } catch let error as LineOperations.SortError {
                errorPresenter("Sort Error", error.message)
            } catch {
                sayGivenUp()
            }
        }
    }

    func blankOperation(_ tag: Int) {
        editable { editor in
            do { try EditDispatch.blankOperation(tag, editor: editor) } catch { sayGivenUp() }
        }
    }

    /// A trim or a removal of empty lines that takes too long changes nothing (#21).
    private func sayGivenUp() {
        commands.recorder.searchGaveUp()
        errorPresenter(SearchGivenUp.title, SearchGivenUp.message)
    }

    func comment(_ tag: Int) {
        let document = document
        editable { EditDispatch.comment(tag, editor: $0, language: document.language) }
    }

    func copyPathToClipboard(_ tag: Int) {
        func named(_ d: Document) -> EditDispatch.Named { EditDispatch.Named(url: d.fileURL, displayName: d.displayName) }
        if let text = EditDispatch.clipboardText(tag, active: named(document), all: tabs.items.map(named)) {
            AppEnvironment.pasteboard.string = text
        }
    }

    func readOnlyCommand(_ tag: Int) {
        switch tag {
        case 0: document.isReadOnlyByUser.toggle()
        case 1: tabs.items.forEach { $0.isReadOnlyByUser = true }
        default: tabs.items.forEach { $0.isReadOnlyByUser = false }
        }
        refresh()
    }

    func beginEndSelect(column: Bool) {
        if beginSelectPosition != nil && beginSelectColumnMode != column { return }  // the other one is running
        beginSelectColumnMode = column
        EditCommands.beginOrEndSelect(document.view, begin: &beginSelectPosition, columnMode: column)
    }

    private func jump(_ tag: Int, down: Bool) {
        let indicator = tag < 5 ? MarkIndicator.styles[tag] : MarkIndicator.findMark
        if !marker.jump(to: indicator, down: down) { findPanel.beep() }
    }

    func showColumnEditor() {
        let model = ColumnEditorModel { [weak self] in self?.document.view }
        let host = UIHostingController(rootView: ColumnEditorView(model: model) { [weak self] in self?.dismiss(animated: true) })
        if let sheet = host.sheetPresentationController {
            sheet.detents = [.medium(), .large()]
            sheet.prefersGrabberVisible = true
        }
        present(host, animated: true)
    }
}
