import UIKit

/// upstream's incremental search on iOS (MAC-102), a bar over the status bar: the shared
/// IncrementalSearch, as the Mac's bar uses it. Typing searches from the current match; Return /
/// > go on, Shift+Return / < go back; Match case, Highlight all and Count; Escape or ✕ closes.
final class IncrementalSearchBar: UIView, UITextFieldDelegate {
    var editorProvider: () -> ScintillaView? = { nil }
    var onClose: (() -> Void)?

    let field = UITextField()
    let matchCaseButton = IncrementalSearchBar.toggle("Aa", label: "Match case")
    let highlightAllButton = IncrementalSearchBar.toggle("highlighter", label: "Highlight all", symbol: true)
    let countButton = IncrementalSearchBar.toggle("number", label: "Count", symbol: true)
    let statusLabel = UILabel()
    private(set) var lastStatus: IncrementalSearch.Status = .found
    /// Count's cache: every match of the current text, dropped when the text, the case option or
    /// the document changes.
    private var cachedMatches: [Range<Int>]?

    init() {
        super.init(frame: .zero)
        build()
        isHidden = true
    }

    required init?(coder: NSCoder) { fatalError("not used") }

    private var search: IncrementalSearch? { editorProvider().map(IncrementalSearch.init) }

    /// Search › Incremental Search: the selection (if any) becomes the text and is searched,
    /// then the field takes focus with its text selected.
    func open() {
        if let editor = editorProvider() {
            let start = editor.send(SCI_GETSELECTIONSTART), end = editor.send(SCI_GETSELECTIONEND)
            if end > start {
                field.text = String(decoding: editor.utf8Bytes()[start..<end], as: UTF8.self)
                textChanged()
            }
        }
        isHidden = false
        field.becomeFirstResponder()
        field.selectAll(nil)
    }

    /// Escape / ✕: clears the highlights and gives the editor back its focus.
    func close() {
        if let editor = editorProvider() {
            editor.send(SCI_SETINDICATORCURRENT, MarkIndicator.incremental)
            editor.send(SCI_INDICATORCLEARRANGE, 0, editor.send(SCI_GETLENGTH))
            if field.isFirstResponder { editor.focus() }
        }
        isHidden = true
        cachedMatches = nil
        onClose?()
    }

    /// The document changed (or another tab came forward): the count is stale.
    func resetCount() {
        guard cachedMatches != nil else { return }
        cachedMatches = nil
        if !isHidden { statusLabel.text = "" }
    }

    func textChanged() {
        cachedMatches = nil
        run(.first)
    }

    func next() { run(.next) }
    func previous() { run(.previous) }

    private func run(_ kind: IncrementalSearch.Kind) {
        guard let search else { return }
        let text = field.text ?? ""
        let matchCase = matchCaseButton.isSelected
        let status = search.search(text, matchCase: matchCase, kind: kind)
        show(status, text: text, editor: search.editor)
        search.highlightAll(enabled: highlightAllButton.isSelected, fieldText: text, matchCase: matchCase)
    }

    private func show(_ status: IncrementalSearch.Status, text: String, editor: ScintillaView) {
        lastStatus = status
        let failed = status == .notFound && !text.isEmpty
        field.backgroundColor = failed ? UIColor(red: 1, green: 0.4, blue: 0.4, alpha: 1) : .systemBackground
        field.textColor = failed ? .white : .label
        guard !text.isEmpty else { statusLabel.text = ""; return }
        var nth: Int?, total: Int?
        if countButton.isSelected && status != .notFound {
            if cachedMatches == nil { cachedMatches = search?.matches(text, matchCase: matchCaseButton.isSelected) }
            let selection = editor.send(SCI_GETSELECTIONSTART)..<editor.send(SCI_GETSELECTIONEND)
            total = cachedMatches?.count
            nth = cachedMatches?.firstIndex(of: selection).map { $0 + 1 }
        }
        statusLabel.text = IncrementalSearch.statusText(status, nth: nth, total: total)
    }

    // MARK: - Controls

    func textFieldShouldReturn(_ textField: UITextField) -> Bool {
        next()
        return false
    }

    override var keyCommands: [UIKeyCommand]? {
        [
            UIKeyCommand(title: "Find Previous", action: #selector(previousCommand), input: "\r", modifierFlags: .shift),
            UIKeyCommand(title: "Close", action: #selector(closeCommand), input: UIKeyCommand.inputEscape, modifierFlags: []),
        ]
    }

    @objc private func previousCommand() { previous() }
    @objc private func closeCommand() { close() }

    private static func toggle(_ title: String, label: String, symbol: Bool = false) -> UIButton {
        var configuration = UIButton.Configuration.plain()
        if symbol { configuration.image = UIImage(systemName: title) } else { configuration.title = title }
        configuration.buttonSize = .small
        let button = UIButton(configuration: configuration)
        button.changesSelectionAsPrimaryAction = true
        button.accessibilityLabel = label
        button.configurationUpdateHandler = { button in
            button.configuration?.background.backgroundColor = button.isSelected ? .tintColor.withAlphaComponent(0.2) : .clear
        }
        return button
    }

    private func build() {
        backgroundColor = .secondarySystemBackground
        field.placeholder = "Find"
        field.borderStyle = .roundedRect
        field.autocorrectionType = .no
        field.autocapitalizationType = .none
        field.spellCheckingType = .no
        field.returnKeyType = .next
        field.delegate = self
        field.addAction(UIAction { [weak self] _ in self?.textChanged() }, for: .editingChanged)
        matchCaseButton.addAction(UIAction { [weak self] _ in self?.textChanged() }, for: .primaryActionTriggered)
        highlightAllButton.addAction(UIAction { [weak self] _ in self?.run(.first) }, for: .primaryActionTriggered)
        countButton.addAction(UIAction { [weak self] _ in self?.run(.first) }, for: .primaryActionTriggered)
        func button(_ symbol: String, _ label: String, _ action: @escaping (IncrementalSearchBar) -> Void) -> UIButton {
            let button = UIButton(type: .system, primaryAction: UIAction(image: UIImage(systemName: symbol)) { [weak self] _ in
                if let self { action(self) }
            })
            button.accessibilityLabel = label
            return button
        }
        statusLabel.font = .preferredFont(forTextStyle: .caption1)
        statusLabel.textColor = .secondaryLabel
        statusLabel.numberOfLines = 2
        statusLabel.setContentCompressionResistancePriority(.defaultLow, for: .horizontal)
        field.setContentHuggingPriority(.defaultLow, for: .horizontal)
        let row = UIStackView(arrangedSubviews: [
            button("xmark", "Close") { $0.close() }, field,
            button("chevron.left", "Previous") { $0.previous() }, button("chevron.right", "Next") { $0.next() },
            matchCaseButton, highlightAllButton, countButton,
        ])
        row.spacing = 4
        row.alignment = .center
        let stack = UIStackView(arrangedSubviews: [row, statusLabel])
        stack.axis = .vertical
        stack.spacing = 2
        stack.isLayoutMarginsRelativeArrangement = true
        stack.directionalLayoutMargins = NSDirectionalEdgeInsets(top: 6, leading: 8, bottom: 6, trailing: 8)
        stack.translatesAutoresizingMaskIntoConstraints = false
        addSubview(stack)
        NSLayoutConstraint.activate([
            field.widthAnchor.constraint(greaterThanOrEqualToConstant: 120),
            stack.topAnchor.constraint(equalTo: topAnchor),
            stack.bottomAnchor.constraint(equalTo: bottomAnchor),
            stack.leadingAnchor.constraint(equalTo: leadingAnchor),
            stack.trailingAnchor.constraint(equalTo: trailingAnchor),
        ])
    }
}
