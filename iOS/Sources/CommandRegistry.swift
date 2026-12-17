import UIKit

/// Every command on iOS (MAC-104), named like the Mac's menu action plus its tag ("lineOperation:#33"),
/// so recorded macros (macros.json) and Shortcut Mapper overrides (ShortcutOverrides) read the same
/// as on the Mac and Linux. Menus, hardware-keyboard key commands, macro recording and playback and
/// the Shortcut Mapper all go through it.
final class AppCommand {
    let id: String
    let title: String
    /// The menu it sits in ("Line Operations"), for the Shortcut Mapper.
    let category: String
    /// The Mac's key equivalent and modifiers; nil: none.
    let defaultShortcut: ShortcutStore.Shortcut?
    let run: () -> Void

    init(id: String, title: String, category: String, defaultShortcut: ShortcutStore.Shortcut?, run: @escaping () -> Void) {
        self.id = id
        self.title = title
        self.category = category
        self.defaultShortcut = defaultShortcut
        self.run = run
    }

    static func id(_ action: String, _ tag: Int = 0) -> String { "\(action)#\(tag)" }

    var actionAndTag: (action: String, tag: Int) {
        guard let hash = id.lastIndex(of: "#") else { return (id, 0) }
        return (String(id[..<hash]), Int(id[id.index(after: hash)...]) ?? 0)
    }
}

final class CommandRegistry {
    private(set) var commands: [String: AppCommand] = [:]
    /// Registration order: the Shortcut Mapper and key commands keep the menus' order.
    private(set) var order: [String] = []
    let store: ShortcutStore
    let recorder: MacroRecorder

    init(store: ShortcutStore = .shared, recorder: MacroRecorder = .shared) {
        self.store = store
        self.recorder = recorder
    }

    @discardableResult
    func register(_ action: String, tag: Int = 0, _ title: String, category: String,
                  key: String = "", _ modifiers: UIKeyModifierFlags = .command, run: @escaping () -> Void) -> AppCommand {
        let id = AppCommand.id(action, tag)
        let shortcut = key.isEmpty ? nil : ShortcutStore.Shortcut(key: key, modifiers: UInt(modifiers.rawValue))
        let command = AppCommand(id: id, title: title, category: category, defaultShortcut: shortcut, run: run)
        if commands[id] == nil { order.append(id) }
        commands[id] = command
        return command
    }

    func unregister(where match: (String) -> Bool) {
        for id in order where match(id) { commands[id] = nil }
        order.removeAll(where: match)
    }

    /// The shortcut in force: the user's override (an empty one clears it) or the default.
    func shortcut(for id: String) -> ShortcutStore.Shortcut? {
        let shortcut = store.overrides[id] ?? commands[id]?.defaultShortcut
        guard let shortcut, !shortcut.key.isEmpty else { return nil }
        return shortcut
    }

    /// Runs a command; a recordable one is recorded as itself, not as the messages it sends.
    func perform(_ id: String) {
        guard let command = commands[id] else { return }
        let (action, tag) = command.actionAndTag
        recorder.commandWillRun(action)
        command.run()
        recorder.commandDidRun(action, tag: tag)
    }

    /// A recorded menu command played back.
    func perform(action: String, tag: Int) { commands[AppCommand.id(action, tag)]?.run() }

    /// Another command with this shortcut, for the Shortcut Mapper's conflict line.
    func conflict(for shortcut: ShortcutStore.Shortcut, ignoring id: String?) -> AppCommand? {
        let wanted = KeyInput.normalized(shortcut)
        return order.lazy.filter { $0 != id }.compactMap { other -> AppCommand? in
            guard let mine = self.shortcut(for: other), KeyInput.normalized(mine) == wanted else { return nil }
            return self.commands[other]
        }.first
    }

    /// Hardware-keyboard commands for every command with a shortcut, plus `extra` (saved macros).
    func keyCommands(action: Selector, extra: [(id: String, title: String, shortcut: ShortcutStore.Shortcut)] = []) -> [UIKeyCommand] {
        var seen = Set<String>()
        var result: [UIKeyCommand] = []
        let all = order.compactMap { id in shortcut(for: id).map { (id, commands[id]!.title, $0) } } + extra.map { ($0.id, $0.title, $0.shortcut) }
        for (id, title, shortcut) in all {
            guard let (input, flags) = KeyInput.keyCommand(shortcut) else { continue }
            let key = "\(flags.rawValue)-\(input)"
            guard seen.insert(key).inserted else { continue }  // the first one wins, as in a menu
            let command = UIKeyCommand(title: title, action: action, input: input, modifierFlags: flags, propertyList: id)
            command.wantsPriorityOverSystemBehavior = true
            result.append(command)
        }
        return result
    }
}

/// Shortcuts are stored the Mac's way (a key equivalent, function keys as NSEvent code points such
/// as F2's U+F705, and NSEvent modifier bits, which UIKeyModifierFlags shares), so a hardware
/// keyboard on iOS takes the Mac's keys. These convert to and from UIKeyCommand inputs.
enum KeyInput {
    private static let f1: UInt32 = 0xF704
    private static let functionKeys = [UIKeyCommand.f1, UIKeyCommand.f2, UIKeyCommand.f3, UIKeyCommand.f4, UIKeyCommand.f5, UIKeyCommand.f6,
                                       UIKeyCommand.f7, UIKeyCommand.f8, UIKeyCommand.f9, UIKeyCommand.f10, UIKeyCommand.f11, UIKeyCommand.f12]
    private static let named: [(UInt32, String, String)] = [
        (0xF700, UIKeyCommand.inputUpArrow, "↑"), (0xF701, UIKeyCommand.inputDownArrow, "↓"),
        (0xF702, UIKeyCommand.inputLeftArrow, "←"), (0xF703, UIKeyCommand.inputRightArrow, "→"),
        (0xF729, UIKeyCommand.inputHome, "↖"), (0xF72B, UIKeyCommand.inputEnd, "↘"),
        (0xF72C, UIKeyCommand.inputPageUp, "⇞"), (0xF72D, UIKeyCommand.inputPageDown, "⇟"),
        (0x1B, UIKeyCommand.inputEscape, "⎋"), (0x7F, UIKeyCommand.inputDelete, "⌫"), (0x08, UIKeyCommand.inputDelete, "⌫"),
        (0x0D, "\r", "↩"), (0x09, "\t", "⇥"), (0x20, " ", "Space"),
    ]

    /// A stored shortcut as a UIKeyCommand input and modifiers; nil when it has no key.
    static func keyCommand(_ shortcut: ShortcutStore.Shortcut) -> (input: String, flags: UIKeyModifierFlags)? {
        guard let scalar = shortcut.key.unicodeScalars.first else { return nil }
        var flags = UIKeyModifierFlags(rawValue: Int(shortcut.modifiers)).intersection([.command, .alternate, .control, .shift])
        if let pair = named.first(where: { $0.0 == scalar.value }) { return (pair.1, flags) }
        if (f1..<f1 + 12).contains(scalar.value) { return (functionKeys[Int(scalar.value - f1)], flags) }
        let character = Character(scalar)
        if character.isUppercase { flags.insert(.shift) }  // AppKit: an upper-case key equivalent implies Shift
        return (character.lowercased(), flags)
    }

    /// A pressed key in the stored form; nil for a key the stored form cannot hold.
    static func stored(input: String, flags: UIKeyModifierFlags) -> ShortcutStore.Shortcut? {
        let mods = UInt(flags.intersection([.command, .alternate, .control, .shift]).rawValue)
        if let pair = named.first(where: { $0.1 == input }) {
            return ShortcutStore.Shortcut(key: String(Character(Unicode.Scalar(pair.0)!)), modifiers: mods)
        }
        if let index = functionKeys.firstIndex(of: input) {
            return ShortcutStore.Shortcut(key: String(Character(Unicode.Scalar(f1 + UInt32(index))!)), modifiers: mods)
        }
        guard input.count == 1 else { return nil }
        return ShortcutStore.Shortcut(key: input.lowercased(), modifiers: mods)
    }

    /// The same shortcut whichever way it was written (an upper-case key or Shift).
    static func normalized(_ shortcut: ShortcutStore.Shortcut) -> String? {
        keyCommand(shortcut).map { "\($0.flags.rawValue)-\($0.input)" }
    }

    /// "⌥⇧⌘↑", as menus show a shortcut.
    static func describe(_ shortcut: ShortcutStore.Shortcut?) -> String {
        guard let shortcut, let (input, flags) = keyCommand(shortcut) else { return "" }
        var text = ""
        if flags.contains(.control) { text += "⌃" }
        if flags.contains(.alternate) { text += "⌥" }
        if flags.contains(.shift) { text += "⇧" }
        if flags.contains(.command) { text += "⌘" }
        if let pair = named.first(where: { $0.1 == input }) { return text + pair.2 }
        if let index = functionKeys.firstIndex(of: input) { return text + "F\(index + 1)" }
        return text + input.uppercased()
    }
}
