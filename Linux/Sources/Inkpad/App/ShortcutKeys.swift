/// Shortcuts and macro keys are stored the Mac's way on both platforms (MAC-95): a key equivalent
/// (a lower-case character, or a function-key code point such as F3's U+F706) and NSEvent modifier
/// bits, so ShortcutOverrides and macros.json mean the same on a Mac and on Linux. Here they turn
/// into GDK key values: Command and Control read as Ctrl, Option as Alt.
enum ShortcutKeys {
    // NSEvent's function-key code points.
    static let upArrow: UInt32 = 0xF700, downArrow: UInt32 = 0xF701, leftArrow: UInt32 = 0xF702, rightArrow: UInt32 = 0xF703
    static let f1: UInt32 = 0xF704
    static let home: UInt32 = 0xF729, end: UInt32 = 0xF72B, pageUp: UInt32 = 0xF72C, pageDown: UInt32 = 0xF72D

    private static let named: [(UInt32, Int32)] = [
        (upArrow, GDK_KEY_Up), (downArrow, GDK_KEY_Down), (leftArrow, GDK_KEY_Left), (rightArrow, GDK_KEY_Right),
        (home, GDK_KEY_Home), (end, GDK_KEY_End), (pageUp, GDK_KEY_Page_Up), (pageDown, GDK_KEY_Page_Down),
        (0x0D, GDK_KEY_Return), (0x09, GDK_KEY_Tab), (0x1B, GDK_KEY_Escape), (0x08, GDK_KEY_BackSpace),
        (0x7F, GDK_KEY_Delete), (0x20, GDK_KEY_space),
    ]

    /// The stored shortcut as a GTK accelerator; nil for "no shortcut" (a cleared one).
    static func keyShortcut(_ stored: ShortcutStore.Shortcut) -> KeyShortcut? {
        keyShortcut(key: stored.key, modifiers: stored.modifiers)
    }

    static func keyShortcut(key: String, modifiers: UInt) -> KeyShortcut? {
        guard let scalar = key.unicodeScalars.first else { return nil }
        var shift = modifiers & MacroKeys.shift != 0
        let keyval: Int32
        if let pair = named.first(where: { $0.0 == scalar.value }) {
            keyval = pair.1
        } else if (f1..<f1 + 35).contains(scalar.value) {
            keyval = GDK_KEY_F1 + Int32(scalar.value - f1)
        } else {
            let character = Character(scalar)
            if character.isUppercase { shift = true }  // AppKit: an upper-case key equivalent implies Shift
            keyval = Int32(gdk_keyval_to_lower(gdk_unicode_to_keyval(character.lowercased().unicodeScalars.first!.value)))
        }
        return KeyShortcut(key: keyval, control: modifiers & (MacroKeys.command | MacroKeys.control) != 0,
                           shift: shift, alt: modifiers & MacroKeys.option != 0)
    }

    /// A GTK accelerator in the stored form (Ctrl as Command).
    static func stored(_ shortcut: KeyShortcut?) -> ShortcutStore.Shortcut {
        guard let shortcut else { return .none }
        var modifiers: UInt = 0
        if shortcut.control { modifiers |= MacroKeys.command }
        if shortcut.shift { modifiers |= MacroKeys.shift }
        if shortcut.alt { modifiers |= MacroKeys.option }
        return ShortcutStore.Shortcut(key: key(for: shortcut.key), modifiers: modifiers)
    }

    static func key(for keyval: Int32) -> String {
        if let pair = named.first(where: { $0.1 == keyval }) { return String(Character(Unicode.Scalar(pair.0)!)) }
        if (GDK_KEY_F1..<GDK_KEY_F1 + 35).contains(keyval) {
            return String(Character(Unicode.Scalar(f1 + UInt32(keyval - GDK_KEY_F1))!))
        }
        let code = gdk_keyval_to_unicode(guint(gdk_keyval_to_lower(guint(keyval))))
        return code == 0 ? "" : String(Character(Unicode.Scalar(code)!))
    }

    /// upstream's isValid: a letter, digit, space or Return needs Ctrl or Alt, or typing it would
    /// run the command.
    static func isValid(_ shortcut: KeyShortcut?) -> Bool {
        guard let shortcut else { return true }
        let code = gdk_keyval_to_unicode(guint(shortcut.key))
        let character = code == 0 ? nil : Unicode.Scalar(code).map(Character.init)
        let needsModifier = shortcut.key == GDK_KEY_Return || character.map { $0.isLetter || $0.isNumber || $0 == " " } ?? false
        return !needsModifier || shortcut.control || shortcut.alt
    }

    /// The keys the shortcut dialogs offer: letters, digits, F1–F12, then named keys.
    static let choices: [(String, Int32)] = {
        var list: [(String, Int32)] = [("(none)", 0)]
        list += (UInt8(ascii: "A")...UInt8(ascii: "Z")).map { (String(UnicodeScalar($0)), GDK_KEY_a + Int32($0 - UInt8(ascii: "A"))) }
        list += (0...9).map { ("\($0)", GDK_KEY_0 + Int32($0)) }
        list += (1...12).map { ("F\($0)", GDK_KEY_F1 + Int32($0 - 1)) }
        list += [("Up", GDK_KEY_Up), ("Down", GDK_KEY_Down), ("Left", GDK_KEY_Left), ("Right", GDK_KEY_Right),
                 ("Home", GDK_KEY_Home), ("End", GDK_KEY_End), ("Page Up", GDK_KEY_Page_Up), ("Page Down", GDK_KEY_Page_Down),
                 ("Return", GDK_KEY_Return), ("Tab", GDK_KEY_Tab), ("Space", GDK_KEY_space), ("Backspace", GDK_KEY_BackSpace),
                 ("Delete", GDK_KEY_Delete), ("-", GDK_KEY_minus), ("=", GDK_KEY_equal), ("+", GDK_KEY_plus),
                 ("/", GDK_KEY_slash), ("[", GDK_KEY_bracketleft), ("]", GDK_KEY_bracketright)]
        return list
    }()
}

extension MainWindow {
    /// The user's shortcut for a command (the Shortcut Mapper's), else its default.
    func shortcut(for id: String, default shortcut: KeyShortcut?) -> KeyShortcut? {
        guard let stored = ShortcutStore.shared.overrides[id] else { return shortcut }
        return ShortcutKeys.keyShortcut(stored)
    }

    /// Every command's accelerator again, after the Shortcut Mapper changed one.
    func reapplyShortcuts() {
        for entry in commands.values {
            let wanted = shortcut(for: entry.id, default: entry.defaultShortcut)
            if wanted != entry.installed { apply(shortcut: wanted, to: entry) }
        }
    }

    /// The command already using `shortcut`, for upstream's "CONFLICT FOUND!".
    func conflict(for shortcut: KeyShortcut?, ignoring id: String? = nil) -> MenuCommand? {
        guard let shortcut else { return nil }
        return commands.values.sorted { $0.id < $1.id }.first { $0.id != id && $0.installed == shortcut }
    }
}
