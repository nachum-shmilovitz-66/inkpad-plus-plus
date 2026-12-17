import UIKit

/// upstream's Find / Replace dialog on iOS (MAC-102): the shared FindReplaceCore in a sheet that
/// leaves the editor usable above it, with Find, Replace, Find in Files and Mark tabs, the same
/// options, search modes, status messages and histories as on the desktop. The controls exist
/// from the start, so Find Next (⌘G) and the tests work while the sheet is not on screen.
final class FindReplacePanel: FindReplaceCore {
    let controller = FindReplaceSheetController()
    /// Puts the sheet on screen; the editor sets it.
    var presenter: (UIViewController) -> Void = { _ in }
    /// Picks Find in Files' folder; the editor sets it (a folder picker).
    var chooseDirectory: () -> Void = {}
    /// Asks before Replace All in All Opened Documents and Replace in Files (an alert answers
    /// later, so the shared core's yes/no question is answered by asking first); tests replace it.
    var ask: (_ title: String, _ detail: String, _ yes: String, _ answer: @escaping (Bool) -> Void) -> Void = { _, _, _, answer in answer(false) }
    private var preconfirmed = false
    /// A short vibration where the desktop beeps.
    var onBeep: () -> Void = { UINotificationFeedbackGenerator().notificationOccurred(.warning) }

    let tabControl = UISegmentedControl(items: FindReplaceCore.tabTitles)
    let modeControl = UISegmentedControl(items: ["Normal", "Extended", "Regex"])
    private var fields: [Field: UITextField] = [:]
    private var optionButtons: [WritableKeyPath<SearchOptions, Bool>: UIButton] = [:]
    private(set) var commandButtons: [String: UIButton] = [:]
    let statusLabel = UILabel()
    let hintLabel = UILabel()
    private let commandRow = UIStackView()
    private let cancelButton = UIButton(configuration: .bordered())
    private var rows: [Field: UIView] = [:]
    private var scopedFolder: URL?
    private var isSyncing = false

    override init(defaults: UserDefaults = AppEnvironment.defaults, editorProvider: @escaping () -> ScintillaView?) {
        super.init(defaults: defaults, editorProvider: editorProvider)
        copyToClipboard = { AppEnvironment.pasteboard.string = $0 }
        confirm = { [weak self] _, _, _ in self?.preconfirmed ?? false }
        build()
        historiesDidChange()
        optionsDidChange()
        setTab(.find)
    }

    func field(_ field: Field) -> UITextField { fields[field]! }
    func optionButton(_ key: WritableKeyPath<SearchOptions, Bool>) -> UIButton? { optionButtons[key] }
    var statusText: String { statusLabel.text ?? "" }

    // MARK: - Hooks

    override func text(of field: Field) -> String { fields[field]?.text ?? "" }
    override func setText(_ text: String, of field: Field) { fields[field]?.text = text }

    override var isShown: Bool { controller.viewIfLoaded?.window != nil }

    override func present() {
        if !isShown { presenter(controller) }
        fields[.find]?.becomeFirstResponder()
    }

    override func close() {
        guard isShown else { return }
        controller.dismiss(animated: true)
    }

    override func beep() { onBeep() }

    override func directoryIsMissing() {
        beep()
        report(SearchStatus(kind: .warning, text: "Find in Files: choose a folder."))
    }

    override func statusDidChange() {
        statusLabel.text = status?.text
        statusLabel.textColor = status.map { Self.color($0.kind) } ?? .label
        hintLabel.text = statusHint
        hintLabel.isHidden = statusHint == nil
    }

    static func color(_ kind: SearchStatusKind) -> UIColor {
        switch kind {
        case .notFound: return .systemRed
        case .message: return .systemBlue
        case .wrapped: return .systemGreen
        case .warning: return .systemOrange
        }
    }

    override func historiesDidChange() {
        for (field, history) in [(Field.find, findHistory), (.replace, replaceHistory), (.filters, filterHistory), (.directory, directoryHistory)] {
            guard let textField = fields[field], let button = textField.rightView as? UIButton else { continue }
            button.isHidden = history.items.isEmpty
            button.menu = UIMenu(title: "Recent", children: history.items.map { item in
                UIAction(title: item) { [weak textField] _ in textField?.text = item }
            })
        }
    }

    override func tabDidChange() {
        tabControl.selectedSegmentIndex = tab.rawValue
        controller.title = Self.tabTitles[tab.rawValue]
        let replacing = tab == .replace, marking = tab == .mark, inFiles = tab == .findInFiles
        rows[.replace]?.isHidden = !(replacing || inFiles)
        rows[.filters]?.isHidden = !inFiles
        rows[.directory]?.isHidden = !inFiles
        let visible: [WritableKeyPath<SearchOptions, Bool>: Bool] = [
            \.bookmarkLine: marking, \.purge: marking, \.backward: !inFiles && !marking, \.wrapAround: !inFiles,
            \.inSelection: !inFiles, \.inAllSubfolders: inFiles, \.inHiddenFolders: inFiles,
        ]
        for (key, shown) in visible { optionButtons[key]?.isHidden = !shown }
        let titles = Self.commands[tab]!.map(\.title)
        for view in commandRow.arrangedSubviews where view !== cancelButton { commandRow.removeArrangedSubview(view); view.removeFromSuperview() }
        for title in titles { if let button = commandButtons[title] { commandRow.insertArrangedSubview(button, at: commandRow.arrangedSubviews.count - 1) } }
        if inFiles && directory.isEmpty { directory = AppEnvironment.documentsDirectory.path }
    }

    override func inSelectionUsabilityDidChange() { optionButtons[\.inSelection]?.isEnabled = isInSelectionUsable }

    override func optionsDidChange() {
        guard !optionButtons.isEmpty else { return }
        isSyncing = true
        defer { isSyncing = false }
        let shown: [WritableKeyPath<SearchOptions, Bool>: Bool] = [
            \.inSelection: options.inSelection, \.backward: options.effectiveBackward, \.wholeWord: options.effectiveWholeWord,
            \.matchCase: options.matchCase, \.wrapAround: options.wrapAround, \.dotMatchesNewline: options.effectiveDotMatchesNewline,
            \.inAllSubfolders: options.inAllSubfolders, \.inHiddenFolders: options.inHiddenFolders,
            \.bookmarkLine: options.bookmarkLine, \.purge: options.purge,
        ]
        for (key, on) in shown { optionButtons[key]?.isSelected = on }
        optionButtons[\.backward]?.isEnabled = options.mode != .regex
        optionButtons[\.wholeWord]?.isEnabled = options.mode != .regex
        optionButtons[\.dotMatchesNewline]?.isEnabled = options.mode == .regex
        modeControl.selectedSegmentIndex = SearchMode.allCases.firstIndex(of: options.mode) ?? 0
    }

    // MARK: - Find in Files

    /// A folder chosen in Files: kept open (security-scoped) while it is Find in Files' directory,
    /// and remembered so it can be searched again after a relaunch.
    func useDirectory(_ url: URL) {
        scopedFolder?.stopAccessingSecurityScopedResource()
        scopedFolder = url.startAccessingSecurityScopedResource() ? url : nil
        FileBookmarks.shared.remember(url)
        directory = url.standardizedFileURL.path
    }

    override func replaceAllInOpenedDocuments() {
        guard !preconfirmed, Preferences.current.confirmReplaceInAllOpened, !findText.isEmpty else {
            super.replaceAllInOpenedDocuments()
            return
        }
        ask("Are you sure?", "Are you sure you want to replace all occurrences in all open documents?", "Replace All") { [weak self] yes in
            self?.confirmed(yes) { $0.replaceAllInOpenedDocuments() }
        }
    }

    private func confirmed(_ yes: Bool, _ action: (FindReplacePanel) -> Void) {
        guard yes else { return }
        preconfirmed = true
        action(self)
        preconfirmed = false
    }

    override func findInFiles(replacing: Bool) {
        if replacing && !preconfirmed && runningJob == nil {
            let message = "Are you sure you want to replace all occurrences in:\n\n\(directory)\n\nFor file type:\n\n\(FileFilter(filters).text)"
            ask("Are you sure?", message, "Replace") { [weak self] yes in
                self?.confirmed(yes) { $0.findInFiles(replacing: true) }
            }
            return
        }
        let path = (directory as NSString).standardizingPath
        if scopedFolder?.standardizedFileURL.path != path {
            let url = FileBookmarks.shared.url(forPath: path)
            if url.startAccessingSecurityScopedResource() {
                scopedFolder?.stopAccessingSecurityScopedResource()
                scopedFolder = url
            }
        }
        super.findInFiles(replacing: replacing)
    }

    /// Reads the folder off the main thread, then searches a slice of files per run-loop turn, with
    /// the progress in the status line and Cancel beside the commands.
    override func runFindInFiles(root: URL, filter: FileFilter, options opts: SearchOptions, replacing: Bool,
                                 makeJob: @escaping ([URL]) -> FindInFilesJob) {
        let cancelled = CancelFlag()
        cancelButton.isHidden = false
        cancelButton.configuration?.title = "Cancel"
        cancelButton.removeTarget(nil, action: nil, for: .allEvents)
        cancelButton.addAction(UIAction { [weak self] _ in
            cancelled.set()
            self?.runningJob?.cancel()
        }, for: .primaryActionTriggered)
        report(SearchStatus(kind: .message, text: "Reading \(root.lastPathComponent)…"))
        DispatchQueue.global(qos: .userInitiated).async {
            let files = FileCollector.files(in: root, filter: filter, recursive: opts.inAllSubfolders,
                                            includeHiddenFolders: opts.inHiddenFolders, isCancelled: { cancelled.isSet })
            DispatchQueue.main.async { [weak self] in
                guard let self else { return }
                guard let files, !cancelled.isSet else { self.endProgress(); self.report(nil); return }
                let job = makeJob(files)
                self.runningJob = job
                self.step(job)
            }
        }
    }

    private func step(_ job: FindInFilesJob) {
        let more = job.step()
        if more {
            report(SearchStatus(kind: .message, text: "\(replacingTitle(job)) \(job.index) of \(job.files.count) files, \(job.hits) hits"))
            DispatchQueue.main.async { [weak self] in self?.step(job) }
        } else {
            runningJob = nil
            endProgress()
            finish(job.outcome)
        }
    }

    private func replacingTitle(_ job: FindInFilesJob) -> String {
        if case .replace = job.kind { return "Replacing:" }
        return "Searching:"
    }

    private func endProgress() { cancelButton.isHidden = true }

    // MARK: - Layout

    private func build() {
        tabControl.addAction(UIAction { [weak self] _ in
            guard let self, let tab = Tab(rawValue: self.tabControl.selectedSegmentIndex) else { return }
            self.setTab(tab)
        }, for: .valueChanged)
        modeControl.addAction(UIAction { [weak self] _ in
            guard let self, !self.isSyncing else { return }
            self.options.mode = SearchMode.allCases[self.modeControl.selectedSegmentIndex]
        }, for: .valueChanged)

        let stack = UIStackView()
        stack.axis = .vertical
        stack.spacing = 10
        let close = UIButton(type: .close, primaryAction: UIAction { [weak self] _ in self?.close() })
        close.accessibilityLabel = "Close"
        close.setContentHuggingPriority(.required, for: .horizontal)
        close.setContentCompressionResistancePriority(.required, for: .horizontal)
        close.widthAnchor.constraint(equalToConstant: 30).isActive = true
        let header = UIStackView(arrangedSubviews: [tabControl, close])
        header.spacing = 10
        header.alignment = .center
        stack.addArrangedSubview(header)
        for (field, placeholder) in [(Field.find, "Find what"), (.replace, "Replace with"), (.filters, "Filters (*.*, !*.log …)"),
                                     (.directory, "Directory")] {
            let textField = makeField(placeholder)
            fields[field] = textField
            var row: UIView = textField
            if field == .directory {
                let fill = UIButton(type: .system, primaryAction: UIAction(title: "<<") { [weak self] _ in self?.fillDirectoryFromActiveDocument() })
                fill.accessibilityLabel = "Fill with the current document's folder"
                let browse = UIButton(type: .system, primaryAction: UIAction(image: UIImage(systemName: "folder")) { [weak self] _ in
                    self?.chooseDirectory()
                })
                browse.accessibilityLabel = "Choose folder"
                let line = UIStackView(arrangedSubviews: [textField, fill, browse])
                line.spacing = 8
                row = line
            }
            rows[field] = row
            stack.addArrangedSubview(row)
        }

        let options: [(String, WritableKeyPath<SearchOptions, Bool>)] = [
            ("Match case", \.matchCase), ("Whole word", \.wholeWord), ("Wrap around", \.wrapAround),
            ("In selection", \.inSelection), ("Backward", \.backward), ("Bookmark line", \.bookmarkLine),
            ("Purge for each search", \.purge), ("In all sub-folders", \.inAllSubfolders),
            ("In hidden folders", \.inHiddenFolders), (". matches newline", \.dotMatchesNewline),
        ]
        let optionRow = UIStackView()
        optionRow.spacing = 6
        for (title, key) in options {
            var configuration = UIButton.Configuration.gray()
            configuration.title = title
            configuration.buttonSize = .small
            configuration.cornerStyle = .capsule
            let button = UIButton(configuration: configuration)
            button.changesSelectionAsPrimaryAction = true
            button.configurationUpdateHandler = { button in
                // Ticked: filled with the tint and a checkmark; greyed when the option does not apply.
                var updated = button.isSelected ? UIButton.Configuration.filled() : UIButton.Configuration.gray()
                updated.title = title
                updated.buttonSize = .small
                updated.cornerStyle = .capsule
                updated.image = button.isSelected ? UIImage(systemName: "checkmark") : nil
                updated.imagePadding = 4
                button.configuration = updated
            }
            button.addAction(UIAction { [weak self, weak button] _ in
                guard let self, let button, !self.isSyncing else { return }
                self.options[keyPath: key] = button.isSelected
            }, for: .primaryActionTriggered)
            optionButtons[key] = button
            optionRow.addArrangedSubview(button)
        }
        stack.addArrangedSubview(horizontalScroller(optionRow))
        stack.addArrangedSubview(modeControl)

        commandRow.spacing = 8
        var seen = Set<String>()
        for (title, operation) in Self.commands.values.joined() where seen.insert(title).inserted {
            var configuration = UIButton.Configuration.bordered()
            configuration.title = title
            configuration.buttonSize = .small
            let button = UIButton(configuration: configuration, primaryAction: UIAction { [weak self] _ in
                guard let self else { return }
                if let operation { self.run(operation) } else { self.copyMarkedText() }
            })
            commandButtons[title] = button
        }
        commandButtons["Find Next"]?.configuration = {
            var configuration = UIButton.Configuration.borderedProminent()
            configuration.title = "Find Next"
            configuration.buttonSize = .small
            return configuration
        }()
        cancelButton.configuration?.buttonSize = .small
        cancelButton.isHidden = true
        commandRow.addArrangedSubview(cancelButton)
        stack.addArrangedSubview(horizontalScroller(commandRow))

        statusLabel.numberOfLines = 0
        statusLabel.font = .preferredFont(forTextStyle: .footnote)
        hintLabel.numberOfLines = 0
        hintLabel.font = .preferredFont(forTextStyle: .caption1)
        hintLabel.textColor = .secondaryLabel
        hintLabel.isHidden = true
        stack.addArrangedSubview(statusLabel)
        stack.addArrangedSubview(hintLabel)
        controller.content = stack
        controller.onClose = { [weak self] in self?.close() }
    }

    private func makeField(_ placeholder: String) -> UITextField {
        let field = UITextField()
        field.placeholder = placeholder
        field.borderStyle = .roundedRect
        field.autocorrectionType = .no
        field.autocapitalizationType = .none
        field.spellCheckingType = .no
        field.smartQuotesType = .no
        field.smartDashesType = .no
        field.clearButtonMode = .whileEditing
        field.returnKeyType = .search
        field.addAction(UIAction { [weak self] _ in self?.enterPressed(reversed: false) }, for: .editingDidEndOnExit)
        let history = UIButton(type: .system)
        history.setImage(UIImage(systemName: "clock.arrow.circlepath"), for: .normal)
        history.showsMenuAsPrimaryAction = true
        history.accessibilityLabel = "Recent"
        field.rightView = history
        field.rightViewMode = .unlessEditing
        return field
    }

    private func horizontalScroller(_ content: UIStackView) -> UIScrollView {
        let scroller = UIScrollView()
        scroller.showsHorizontalScrollIndicator = false
        content.translatesAutoresizingMaskIntoConstraints = false
        scroller.addSubview(content)
        NSLayoutConstraint.activate([
            content.topAnchor.constraint(equalTo: scroller.contentLayoutGuide.topAnchor),
            content.bottomAnchor.constraint(equalTo: scroller.contentLayoutGuide.bottomAnchor),
            content.leadingAnchor.constraint(equalTo: scroller.contentLayoutGuide.leadingAnchor),
            content.trailingAnchor.constraint(equalTo: scroller.contentLayoutGuide.trailingAnchor),
            content.heightAnchor.constraint(equalTo: scroller.frameLayoutGuide.heightAnchor),
        ])
        scroller.heightAnchor.constraint(equalToConstant: 34).isActive = true
        return scroller
    }
}

/// The sheet: the panel's controls in a scroll view, with a close button. It stops at a short
/// height first and leaves the editor above it usable, as upstream's modeless dialog does.
final class FindReplaceSheetController: UIViewController {
    var content: UIView?
    var onClose: () -> Void = {}
    static let compact = UISheetPresentationController.Detent.Identifier("compact")

    init() {
        super.init(nibName: nil, bundle: nil)
        modalPresentationStyle = .pageSheet
        if let sheet = sheetPresentationController {
            // Only the short height: with .large() as well, the keyboard coming up for Find what
            // takes the sheet to the top of the screen and hides the editor.
            sheet.detents = [.custom(identifier: Self.compact) { context in min(context.maximumDetentValue, 290) }]
            sheet.largestUndimmedDetentIdentifier = Self.compact
            sheet.prefersGrabberVisible = true
            sheet.prefersScrollingExpandsWhenScrolledToEdge = false
        }
    }

    required init?(coder: NSCoder) { fatalError("not used") }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .systemBackground
        let scroller = UIScrollView()
        scroller.keyboardDismissMode = .interactive
        scroller.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(scroller)
        NSLayoutConstraint.activate([
            scroller.topAnchor.constraint(equalTo: view.topAnchor, constant: 14),
            scroller.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            scroller.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            scroller.bottomAnchor.constraint(equalTo: view.bottomAnchor),
        ])
        guard let content else { return }
        content.translatesAutoresizingMaskIntoConstraints = false
        scroller.addSubview(content)
        NSLayoutConstraint.activate([
            content.topAnchor.constraint(equalTo: scroller.contentLayoutGuide.topAnchor),
            content.bottomAnchor.constraint(equalTo: scroller.contentLayoutGuide.bottomAnchor, constant: -20),
            content.leadingAnchor.constraint(equalTo: scroller.frameLayoutGuide.leadingAnchor, constant: 16),
            content.trailingAnchor.constraint(equalTo: scroller.frameLayoutGuide.trailingAnchor, constant: -16),
        ])
    }

    // Return / Shift+Return and Escape with a hardware keyboard.
    override var keyCommands: [UIKeyCommand]? {
        [UIKeyCommand(title: "Close", action: #selector(closeCommand), input: UIKeyCommand.inputEscape, modifierFlags: [])]
    }

    @objc private func closeCommand() { onClose() }
}
