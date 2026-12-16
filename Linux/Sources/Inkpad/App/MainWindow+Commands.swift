/// Menu commands on Linux (MAC-93…95): each menu item is a `MenuCommand` named like the Mac's
/// action ("saveDocument:", "lineOperation:" with its tag), so recorded macros and the Shortcut
/// Mapper's overrides read the same on both platforms.
final class MenuCommand {
    let id: String
    let title: String
    let item: Widget
    var defaultShortcut: KeyShortcut?
    /// The accelerator in place now (the default or the user's).
    var installed: KeyShortcut?
    /// The menu it sits in ("Line Operations"), for the Shortcut Mapper.
    var category = ""
    let run: () -> Void

    init(id: String, title: String, item: Widget, defaultShortcut: KeyShortcut?, run: @escaping () -> Void) {
        self.id = id
        self.title = title
        self.item = item
        self.defaultShortcut = defaultShortcut
        self.run = run
    }

    static func id(_ action: String, _ tag: Int) -> String { "\(action)#\(tag)" }

    var actionAndTag: (String, Int) {
        guard let hash = id.lastIndex(of: "#") else { return (id, 0) }
        return (String(id[..<hash]), Int(id[id.index(after: hash)...]) ?? 0)
    }
}

/// A key with Ctrl / Shift / Alt, as GTK accelerators take it.
struct KeyShortcut: Equatable {
    var key: Int32
    var control = true
    var shift = false
    var alt = false

    var modifiers: GdkModifierType {
        var mods: UInt32 = 0
        if control { mods |= GDK_CONTROL_MASK.rawValue }
        if shift { mods |= GDK_SHIFT_MASK.rawValue }
        if alt { mods |= GDK_MOD1_MASK.rawValue }
        return GdkModifierType(rawValue: mods)
    }

    /// "Ctrl+Shift+F", as GTK labels it.
    var label: String {
        takeString(gtk_accelerator_get_label(guint(key), modifiers)) ?? ""
    }
}

extension MainWindow {
    /// The menus after File, each built in its own file.
    func buildMenus(_ bar: Widget) {
        buildEditMenu(bar)
        buildSearchMenu(bar)
        buildViewMenu(bar)
        buildLanguageMenu(bar)
        buildSettingsMenu(bar)
        buildMacroMenu(bar)
        buildWindowMenu(bar)
        buildHelpMenu(bar)
    }

    /// Scintilla notifications not handled by the window itself.
    func notified(_ note: SCNotification, in document: Document) {
        switch Int32(note.nmhdr.code) {
        case SCN_MACRORECORD:
            MacroRecorder.shared.scintillaMessage(Int(note.message), wParam: Int(note.wParam), lParam: Int(note.lParam),
                                                  eolMode: document.view.send(SCI_GETEOLMODE))
        default:
            break
        }
    }
}
