import SwiftUI
import UIKit

/// Settings › Shortcut Mapper… on iOS (MAC-104): every command and every saved macro with its
/// hardware-keyboard shortcut, a filter, and Modify / Clear / Reset / Delete with upstream's
/// conflict warning. Overrides are the shared ShortcutStore's ("action#tag", as on the Mac and
/// Linux); a macro's shortcut is its own, in macros.json.
final class ShortcutMapperModel: ObservableObject {
    enum Page: Int, CaseIterable { case mainMenu, macros }

    struct Row: Identifiable, Equatable {
        var name: String
        var category: String
        var commandID: String?
        var macroIndex: Int?
        var shortcut: ShortcutStore.Shortcut?
        var id: String { commandID ?? "macro#\(macroIndex ?? -1)" }
        var shortcutText: String { KeyInput.describe(shortcut) }
    }

    let registry: CommandRegistry
    let macros: MacroStore
    @Published var page: Page { didSet { reload() } }
    @Published var filter = "" { didSet { reload() } }
    @Published private(set) var rows: [Row] = []

    init(registry: CommandRegistry, macros: MacroStore = .shared, page: Page = .mainMenu) {
        self.registry = registry
        self.macros = macros
        self.page = page
        reload()
    }

    func reload() {
        var all: [Row]
        switch page {
        case .mainMenu:
            all = registry.order.compactMap { id in
                registry.commands[id].map { Row(name: $0.title, category: $0.category, commandID: id, shortcut: registry.shortcut(for: id)) }
            }
        case .macros:
            all = macros.macros.enumerated().map {
                Row(name: $0.element.name, category: "Macro", macroIndex: $0.offset,
                    shortcut: $0.element.key.isEmpty ? nil : ShortcutStore.Shortcut(key: $0.element.key, modifiers: $0.element.modifiers))
            }
        }
        let filter = filter.lowercased()
        rows = filter.isEmpty ? all : all.filter {
            $0.name.lowercased().contains(filter) || $0.category.lowercased().contains(filter) || $0.shortcutText.lowercased().contains(filter)
        }
    }

    /// upstream's line under the list for the chosen row.
    func conflictText(for row: Row) -> String {
        guard let shortcut = row.shortcut else { return "" }
        let ignoring = row.commandID ?? row.macroIndex.map { AppCommand.id("runSavedMacro:", $0) }
        if let other = registry.conflict(for: shortcut, ignoring: ignoring) {
            return "CONFLICT FOUND! \(row.shortcutText) is also \(other.title)"
        }
        let key = KeyInput.normalized(shortcut)
        if let macro = macros.macros.enumerated().first(where: { index, macro in
            AppCommand.id("runSavedMacro:", index) != ignoring && !macro.key.isEmpty
                && KeyInput.normalized(ShortcutStore.Shortcut(key: macro.key, modifiers: macro.modifiers)) == key
        }) {
            return "CONFLICT FOUND! \(row.shortcutText) is also \(macro.element.name)"
        }
        return "No shortcut conflicts for this item."
    }

    /// A new shortcut (nil clears it) and, for a macro, a new name.
    func apply(_ row: Row, shortcut: ShortcutStore.Shortcut?, name: String? = nil) {
        if let id = row.commandID {
            registry.store.set(shortcut ?? .none, for: id)
        } else if let index = row.macroIndex, macros.macros.indices.contains(index) {
            var macro = macros.macros[index]
            if let name, !name.isEmpty { macro.name = name }
            (macro.key, macro.modifiers) = (shortcut?.key ?? "", shortcut?.modifiers ?? 0)
            macros.replace(at: index, with: macro)
        }
        reload()
    }

    func resetToDefault(_ row: Row) {
        guard let id = row.commandID else { return }
        registry.store.reset(id)
        reload()
    }

    func deleteMacro(_ row: Row) {
        guard let index = row.macroIndex else { return }
        macros.remove(at: index)
        reload()
    }
}

struct ShortcutMapperView: View {
    @ObservedObject var model: ShortcutMapperModel
    var onDone: () -> Void
    @State private var editing: ShortcutMapperModel.Row?

    var body: some View {
        NavigationStack {
            List {
                Picker("Page", selection: $model.page) {
                    Text("Main menu").tag(ShortcutMapperModel.Page.mainMenu)
                    Text("Macros").tag(ShortcutMapperModel.Page.macros)
                }
                .pickerStyle(.segmented)
                ForEach(model.rows) { row in
                    Button { editing = row } label: {
                        HStack {
                            VStack(alignment: .leading) {
                                Text(row.name).foregroundStyle(.primary)
                                Text(row.category).font(.caption).foregroundStyle(.secondary)
                            }
                            Spacer()
                            Text(row.shortcutText).font(.body.monospaced()).foregroundStyle(.secondary)
                        }
                    }
                    .swipeActions {
                        if row.macroIndex != nil {
                            Button("Delete", role: .destructive) { model.deleteMacro(row) }
                        } else {
                            Button("Reset") { model.resetToDefault(row) }
                        }
                        Button("Clear") { model.apply(row, shortcut: nil) }.tint(.orange)
                    }
                }
            }
            .searchable(text: $model.filter, prompt: "Filter")
            .navigationTitle("Shortcut Mapper")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .confirmationAction) { Button("Done", action: onDone) } }
            .sheet(item: $editing) { row in
                ShortcutEditView(model: model, row: row) { editing = nil }
                    .presentationDetents([.medium])
            }
        }
    }
}

/// Modify: press the new keys on a hardware keyboard (the Mac's ⌘ ⌥ ⌃ ⇧ with a key).
struct ShortcutEditView: View {
    @ObservedObject var model: ShortcutMapperModel
    let row: ShortcutMapperModel.Row
    var onDone: () -> Void
    @State private var shortcut: ShortcutStore.Shortcut?
    @State private var name = ""

    var body: some View {
        NavigationStack {
            Form {
                if row.macroIndex != nil {
                    TextField("Name", text: $name)
                } else {
                    LabeledContent("Command", value: row.name)
                }
                Section {
                    KeyCaptureField(shortcut: $shortcut).frame(height: 44)
                    let text = model.conflictText(for: ShortcutMapperModel.Row(name: row.name, category: row.category, commandID: row.commandID,
                                                                               macroIndex: row.macroIndex, shortcut: shortcut))
                    if !text.isEmpty {
                        Text(text).font(.footnote).foregroundStyle(text.hasPrefix("CONFLICT") ? .red : .secondary)
                    }
                } header: {
                    Text("Shortcut")
                } footer: {
                    Text("Tap the field, then press the keys on a hardware keyboard.")
                }
                Button("Clear", role: .destructive) { shortcut = nil }
            }
            .navigationTitle(row.macroIndex == nil ? "Modify Shortcut" : "Modify Macro")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel", action: onDone) }
                ToolbarItem(placement: .confirmationAction) {
                    Button("OK") {
                        model.apply(row, shortcut: shortcut, name: row.macroIndex == nil ? nil : name)
                        onDone()
                    }
                }
            }
            .onAppear {
                shortcut = row.shortcut
                name = row.name
            }
        }
    }
}

/// A field that takes the next key pressed on a hardware keyboard as a shortcut.
struct KeyCaptureField: UIViewRepresentable {
    @Binding var shortcut: ShortcutStore.Shortcut?

    func makeUIView(context: Context) -> KeyCaptureView {
        let view = KeyCaptureView()
        view.onCapture = { shortcut = $0 }
        return view
    }

    func updateUIView(_ view: KeyCaptureView, context: Context) {
        view.onCapture = { shortcut = $0 }
        view.show(shortcut)
    }
}

final class KeyCaptureView: UILabel {
    var onCapture: (ShortcutStore.Shortcut) -> Void = { _ in }

    override init(frame: CGRect) {
        super.init(frame: frame)
        isUserInteractionEnabled = true
        textAlignment = .center
        font = .monospacedSystemFont(ofSize: 17, weight: .regular)
        addGestureRecognizer(UITapGestureRecognizer(target: self, action: #selector(tapped)))
        show(nil)
    }

    required init?(coder: NSCoder) { fatalError("not used") }

    override var canBecomeFirstResponder: Bool { true }

    @objc private func tapped() { becomeFirstResponder() }

    func show(_ shortcut: ShortcutStore.Shortcut?) {
        let text = KeyInput.describe(shortcut)
        self.text = text.isEmpty ? "None" : text
        textColor = text.isEmpty ? .secondaryLabel : .label
    }

    override func pressesBegan(_ presses: Set<UIPress>, with event: UIPressesEvent?) {
        guard let key = presses.first?.key, let shortcut = Self.shortcut(for: key) else {
            super.pressesBegan(presses, with: event)
            return
        }
        onCapture(shortcut)
        show(shortcut)
    }

    /// A pressed key as a shortcut: a modifier alone is not one.
    static func shortcut(for key: UIKey) -> ShortcutStore.Shortcut? {
        let modifierOnly: Set<UIKeyboardHIDUsage> = [.keyboardLeftShift, .keyboardRightShift, .keyboardLeftControl, .keyboardRightControl,
                                                      .keyboardLeftAlt, .keyboardRightAlt, .keyboardLeftGUI, .keyboardRightGUI, .keyboardCapsLock]
        guard !modifierOnly.contains(key.keyCode) else { return nil }
        let input: String
        switch key.keyCode {
        case .keyboardUpArrow: input = UIKeyCommand.inputUpArrow
        case .keyboardDownArrow: input = UIKeyCommand.inputDownArrow
        case .keyboardLeftArrow: input = UIKeyCommand.inputLeftArrow
        case .keyboardRightArrow: input = UIKeyCommand.inputRightArrow
        case .keyboardEscape: input = UIKeyCommand.inputEscape
        case .keyboardDeleteOrBackspace: input = UIKeyCommand.inputDelete
        case .keyboardReturnOrEnter: input = "\r"
        case .keyboardTab: input = "\t"
        case .keyboardHome: input = UIKeyCommand.inputHome
        case .keyboardEnd: input = UIKeyCommand.inputEnd
        case .keyboardPageUp: input = UIKeyCommand.inputPageUp
        case .keyboardPageDown: input = UIKeyCommand.inputPageDown
        case .keyboardF1: input = UIKeyCommand.f1
        case .keyboardF2: input = UIKeyCommand.f2
        case .keyboardF3: input = UIKeyCommand.f3
        case .keyboardF4: input = UIKeyCommand.f4
        case .keyboardF5: input = UIKeyCommand.f5
        case .keyboardF6: input = UIKeyCommand.f6
        case .keyboardF7: input = UIKeyCommand.f7
        case .keyboardF8: input = UIKeyCommand.f8
        case .keyboardF9: input = UIKeyCommand.f9
        case .keyboardF10: input = UIKeyCommand.f10
        case .keyboardF11: input = UIKeyCommand.f11
        case .keyboardF12: input = UIKeyCommand.f12
        default: input = key.charactersIgnoringModifiers
        }
        return KeyInput.stored(input: input, flags: key.modifierFlags)
    }
}
