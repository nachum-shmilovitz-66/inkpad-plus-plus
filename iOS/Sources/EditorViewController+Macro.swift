import SwiftUI
import UIKit

/// The Macro menu on iOS (MAC-104): upstream's recording and playback rules from the shared
/// MacroRecorder, saved macros from the shared MacroStore (macros.json, as on the Mac and Linux).
extension EditorViewController {
    func toggleRecording() {
        commands.recorder.isRecording ? stopRecording() : startRecording()
    }

    func startRecording() {
        guard !commands.recorder.isRecording else { return }
        commands.recorder.start(editors: tabs.items.map(\.view))
        refresh()
    }

    func stopRecording() {
        guard commands.recorder.isRecording else { return }
        commands.recorder.stop(editors: tabs.items.map(\.view))
        refresh()
    }

    /// Plays `steps` `times` times (nil: until the end of the file); each document touched is one
    /// undo step for the whole run, as in upstream.
    func playMacro(_ steps: [MacroStep], times: Int?) {
        let recorder = commands.recorder
        guard !recorder.isRecording, !steps.isEmpty else { findPanel.beep(); return }
        var touched: [ScintillaView] = []
        let playOnce = {
            recorder.play(steps, editor: { [weak self] in self?.document.view },
                          search: { [weak self] in self?.findPanel.perform($0) }, touched: &touched)
        }
        if let times {
            for _ in 0..<max(times, 1) { playOnce() }
        } else {
            let editor = { [weak self] in self?.document.view }
            MacroRecorder.runUntilEndOfFile(
                lineCount: { editor()?.send(SCI_GETLINECOUNT) ?? 0 },
                caretLine: { editor().map { $0.send(SCI_LINEFROMPOSITION, $0.send(SCI_GETCURRENTPOS)) } ?? 0 },
                play: playOnce)
        }
        MacroRecorder.endUndoGroups(touched)
    }

    func runSavedMacro(_ index: Int) {
        guard MacroStore.shared.macros.indices.contains(index) else { return }
        playMacro(MacroStore.shared.macros[index].steps, times: 1)
    }

    /// Save Current Recorded Macro…: a name; the shortcut is set in the Shortcut Mapper (a
    /// hardware keyboard is needed to type one).
    func saveCurrentMacro() {
        let steps = commands.recorder.steps
        guard !steps.isEmpty else { return }
        namer("Save Current Recorded Macro", "Name:") { [weak self] name in
            guard let self, let name, !name.trimmingCharacters(in: .whitespaces).isEmpty else { return }
            MacroStore.shared.add(Macro(name: name, steps: steps))
            self.commands.recorder.markSaved()
        }
    }

    func showRunMacro() {
        let recorder = commands.recorder
        let hasRecording = !recorder.steps.isEmpty && !recorder.isRecording
        let model = RunMacroModel(hasRecording: hasRecording, saved: MacroStore.shared.macros.map(\.name))
        let host = UIHostingController(rootView: RunMacroView(model: model, onCancel: { [weak self] in self?.dismiss(animated: true) }) {
            [weak self] choice, times in
            guard let self else { return }
            self.dismiss(animated: true)
            let steps = choice.flatMap { MacroStore.shared.macros.indices.contains($0) ? MacroStore.shared.macros[$0].steps : nil }
                ?? self.commands.recorder.steps
            self.playMacro(steps, times: times)
        })
        if let sheet = host.sheetPresentationController { sheet.detents = [.medium()] }
        present(host, animated: true)
    }

    func showShortcutMapper(_ page: ShortcutMapperModel.Page) {
        let model = ShortcutMapperModel(registry: commands, page: page)
        let host = UIHostingController(rootView: ShortcutMapperView(model: model) { [weak self] in self?.dismiss(animated: true) })
        present(host, animated: true)
    }

    /// A text prompt (an alert with one field); tests replace `namer`.
    func presentNamePrompt(_ title: String, _ label: String, _ done: @escaping (String?) -> Void) {
        let alert = UIAlertController(title: title, message: nil, preferredStyle: .alert)
        alert.addTextField { $0.placeholder = label }
        alert.addAction(UIAlertAction(title: "Cancel", style: .cancel) { _ in done(nil) })
        alert.addAction(UIAlertAction(title: "OK", style: .default) { [weak alert] _ in done(alert?.textFields?.first?.text) })
        (presentedViewController ?? self).present(alert, animated: true)
    }
}

// MARK: - Run a Macro Multiple Times

final class RunMacroModel: ObservableObject {
    let hasRecording: Bool
    let saved: [String]
    /// nil: the current recording.
    @Published var choice: Int?
    @Published var untilEnd = false
    @Published var times = 1

    init(hasRecording: Bool, saved: [String]) {
        self.hasRecording = hasRecording
        self.saved = saved
        choice = hasRecording ? nil : (saved.isEmpty ? nil : 0)
    }
}

struct RunMacroView: View {
    @ObservedObject var model: RunMacroModel
    var onCancel: () -> Void
    var onRun: (_ choice: Int?, _ times: Int?) -> Void

    var body: some View {
        NavigationStack {
            Form {
                Picker("Macro to run", selection: $model.choice) {
                    if model.hasRecording { Text("Current recorded macro").tag(Int?.none) }
                    ForEach(Array(model.saved.enumerated()), id: \.offset) { Text($0.element).tag(Int?.some($0.offset)) }
                }
                Picker("Run", selection: $model.untilEnd) {
                    Text("Run").tag(false)
                    Text("Run until the end of file").tag(true)
                }
                .pickerStyle(.inline)
                if !model.untilEnd { Stepper("\(model.times) times", value: $model.times, in: 1...10_000) }
            }
            .navigationTitle("Run a Macro Multiple Times")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel", action: onCancel) }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Run") { onRun(model.choice, model.untilEnd ? nil : model.times) }
                }
            }
        }
    }
}

// MARK: - Column Editor

/// Edit › Column Editor (MAC-104): upstream's dialog over the shared ColumnEditor logic.
final class ColumnEditorModel: ObservableObject {
    let editorProvider: () -> ScintillaView?
    private let defaults: UserDefaults
    @Published var settings: ColumnEditorSettings
    @Published var initial = ""
    @Published var increase = ""
    @Published var repeatCount = ""
    @Published private(set) var isValid = true

    init(defaults: UserDefaults = AppEnvironment.defaults, editorProvider: @escaping () -> ScintillaView?) {
        self.defaults = defaults
        self.editorProvider = editorProvider
        settings = ColumnEditorSettings.load(defaults)
        loadNumbers()
    }

    /// The three numbers in the format's base.
    private func loadNumbers() {
        let base = settings.base, upper = settings.format == .hexUppercase
        initial = String(settings.initial, radix: base, uppercase: upper)
        increase = String(settings.increase, radix: base, uppercase: upper)
        repeatCount = String(settings.repeatCount, radix: base, uppercase: upper)
    }

    /// Reads the fields; false (upstream's message shows) when a number is not valid in the base.
    @discardableResult
    func readNumbers() -> Bool {
        let values = [initial, increase, repeatCount].map { ColumnEditor.parse($0, base: settings.base) }
        guard values.allSatisfy({ $0 != nil }) else { isValid = false; return false }
        (settings.initial, settings.increase, settings.repeatCount) = (values[0]!, values[1]!, values[2]!)
        isValid = true
        settings.save(defaults)
        return true
    }

    var errorMessage: String { ColumnEditor.invalidMessage("", base: settings.base) }

    /// A new format rewrites the three numbers in the new base.
    func setFormat(_ format: ColumnEditorSettings.Format) {
        guard readNumbers() else { return }
        settings.format = format
        settings.save(defaults)
        loadNumbers()
    }

    var canApply: Bool { settings.mode == .number || !settings.text.isEmpty }

    /// OK: applies to the current document; false when nothing was done.
    @discardableResult
    func apply() -> Bool {
        if settings.mode == .number { guard readNumbers() else { return false } }
        settings.save(defaults)
        guard canApply, let editor = editorProvider(), editor.send(SCI_GETREADONLY) == 0 else { return false }
        ColumnEditor.apply(settings, to: editor)
        return true
    }
}

struct ColumnEditorView: View {
    @ObservedObject var model: ColumnEditorModel
    var onDone: () -> Void

    private var formatChoice: Binding<ColumnEditorSettings.Format> {
        Binding(get: { model.settings.format == .hexUppercase ? .hex : model.settings.format },
                set: { model.setFormat($0 == .hex && model.settings.format == .hexUppercase ? .hexUppercase : $0) })
    }

    var body: some View {
        NavigationStack {
            Form {
                Picker("Mode", selection: $model.settings.mode) {
                    Text("Text to Insert").tag(ColumnEditorSettings.Mode.text)
                    Text("Number to Insert").tag(ColumnEditorSettings.Mode.number)
                }
                .pickerStyle(.segmented)
                if model.settings.mode == .text {
                    TextField("Text to Insert", text: $model.settings.text)
                        .textInputAutocapitalization(.never).autocorrectionDisabled()
                } else {
                    Section {
                        LabeledContent("Initial number:") { TextField("0", text: $model.initial).multilineTextAlignment(.trailing) }
                        LabeledContent("Increase by:") { TextField("0", text: $model.increase).multilineTextAlignment(.trailing) }
                        LabeledContent("Repeat:") { TextField("0", text: $model.repeatCount).multilineTextAlignment(.trailing) }
                        Picker("Leading", selection: $model.settings.leading) {
                            Text("None").tag(ColumnEditorSettings.Leading.none)
                            Text("Zeros").tag(ColumnEditorSettings.Leading.zeros)
                            Text("Spaces").tag(ColumnEditorSettings.Leading.spaces)
                        }
                        if !model.isValid { Text(model.errorMessage).foregroundStyle(.red).font(.footnote) }
                    }
                    .textInputAutocapitalization(.never).autocorrectionDisabled()
                    Section("Format") {
                        Picker("Format", selection: formatChoice) {
                            Text("Dec").tag(ColumnEditorSettings.Format.dec)
                            Text("Hex").tag(ColumnEditorSettings.Format.hex)
                            Text("Oct").tag(ColumnEditorSettings.Format.oct)
                            Text("Bin").tag(ColumnEditorSettings.Format.bin)
                        }
                        .pickerStyle(.segmented)
                        if formatChoice.wrappedValue == .hex {
                            Picker("Hex letters", selection: Binding(get: { model.settings.format == .hexUppercase },
                                                                     set: { model.setFormat($0 ? .hexUppercase : .hex) })) {
                                Text("a-f").tag(false)
                                Text("A-F").tag(true)
                            }
                            .pickerStyle(.segmented)
                        }
                    }
                }
            }
            .navigationTitle("Column Editor")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel", action: onDone) }
                ToolbarItem(placement: .confirmationAction) {
                    Button("OK") { if model.apply() { onDone() } }.disabled(!model.canApply)
                }
            }
        }
    }
}
