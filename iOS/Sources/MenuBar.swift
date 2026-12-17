import UIKit

/// The iPad menu bar (MAC-106): the same menus as the ⋯ button, laid out as the Mac's menu bar
/// (File, Edit, Search, View, Encoding, Language, Settings, Macro, Window, Help). Each menu is built
/// when it opens, from the editor's own builders, so check marks and enabled states are current,
/// and its items run through the command registry (shortcuts, macro recording). The hardware keys
/// stay the editor's key commands, so the bar adds no second set of shortcuts.
enum MenuBar {
    /// The menus added to the system's, in order, after View.
    static let addedMenus = ["Search", "Encoding", "Language", "Settings", "Macro"]

    static func build(_ builder: UIMenuBuilder, editor: @escaping () -> EditorViewController?) {
        guard builder.system == .main else { return }
        builder.remove(menu: .format)

        func deferred(_ make: @escaping (EditorViewController) -> [UIMenuElement]) -> UIMenuElement {
            UIDeferredMenuElement.uncached { completion in completion(editor().map(make) ?? []) }
        }
        func menu(_ title: String, _ id: String, _ make: @escaping (EditorViewController) -> [UIMenuElement]) -> UIMenu {
            UIMenu(title: title, identifier: UIMenu.Identifier("app.inkpad.menu.\(id)"), children: [deferred(make)])
        }

        builder.insertChild(UIMenu(options: .displayInline, children: [deferred { $0.makeFileMenuItems() }]), atStartOfMenu: .file)
        builder.insertChild(UIMenu(options: .displayInline, children: [deferred { $0.makeEditMenu().children }]), atEndOfMenu: .edit)
        builder.insertChild(UIMenu(options: .displayInline, children: [deferred { $0.makeViewMenu().children }]), atStartOfMenu: .view)

        let added = [
            menu("Search", "search") { $0.makeSearchMenu().children },
            menu("Encoding", "encoding") { [$0.makeEncodingMenu(), $0.makeLineEndingMenu()] },
            menu("Language", "language") { $0.makeLanguageMenu().children },
            menu("Settings", "settings") { $0.makeSettingsMenu().children },
            menu("Macro", "macro") { $0.makeMacroMenu().children },
        ]
        for item in added.reversed() { builder.insertSibling(item, afterMenu: .view) }

        builder.insertChild(UIMenu(options: .displayInline, children: [deferred { $0.makeHelpMenu().children }]), atStartOfMenu: .help)
        builder.replaceChildren(ofMenu: .about) { _ in [deferred { [$0.menuAction(AppCommand.id("orderFrontStandardAboutPanel:"))] }] }
        builder.replaceChildren(ofMenu: .preferences) { _ in [deferred { [$0.menuAction(AppCommand.id("showPreferences:"))] }] }
    }
}

extension EditorViewController {
    /// The File menu's items: the ⋯ menu's file commands.
    func makeFileMenuItems() -> [UIMenuElement] {
        [
            UIMenu(options: .displayInline, children: [
                menuAction(AppCommand.id("newDocument:"), image: "doc.badge.plus"),
                menuAction(AppCommand.id("openDocument:"), image: "folder"),
                menuAction(AppCommand.id("openFolderAsWorkspace:"), image: "folder.badge.plus"),
                makeRecentFilesMenu(),
            ]),
            UIMenu(options: .displayInline, children: [
                menuAction(AppCommand.id("saveDocument:"), image: "square.and.arrow.down"),
                menuAction(AppCommand.id("saveDocumentAs:"), image: "square.and.arrow.down.on.square"),
                UIAction(title: "Save All", image: UIImage(systemName: "square.and.arrow.down.on.square.fill")) { [weak self] _ in self?.saveAll() },
                UIAction(title: "Share…", image: UIImage(systemName: "square.and.arrow.up")) { [weak self] _ in self?.share() },
            ]),
            UIMenu(options: .displayInline, children: [makeReadOnlyAction()]),
        ]
    }
}
