import UIKit

/// Receives a ScintillaView's notifications for an object that cannot be its delegate itself
/// (the delegate protocol is Objective-C, the shared panes are plain Swift classes).
final class NotificationRelay: NSObject, ScintillaNotificationProtocol {
    var handler: (UnsafeMutablePointer<SCNotification>) -> Void = { _ in }
    func notification(_ notification: UnsafeMutablePointer<SCNotification>) { handler(notification) }
}

/// upstream's Search results window on iOS (MAC-102), docked under the editor: the shared
/// SearchResultsPane with a title bar, a ⋯ menu and a close button. Double-tap opens a hit (or
/// folds a header); with a hardware keyboard Return opens, Delete removes a line, Escape closes.
final class SearchResultsPanel: SearchResultsPane {
    let view = SearchResultsContainer()
    private let titleLabel = UILabel()
    private let relay = NotificationRelay()
    var onClose: (() -> Void)?
    /// Copy Selected Line(s) / Pathname(s); tests replace it.
    var copy: (String) -> Void = { AppEnvironment.pasteboard.string = $0 }

    override init(defaults: UserDefaults = AppEnvironment.defaults) {
        super.init(defaults: defaults)
        pane.showsKeyboard = false
        build()
        onTitleChange = { [weak self] in self?.titleLabel.text = $0 }
        onNothingToStep = { UINotificationFeedbackGenerator().notificationOccurred(.warning) }
        relay.handler = { [weak self] note in
            guard let self, Int32(note.pointee.nmhdr.code) == SCN_DOUBLECLICK else { return }
            self.activate(line: Int(note.pointee.line), position: Int(note.pointee.position))
        }
        pane.delegate = relay
        view.keyHandler = { [weak self] key in self?.handle(key) ?? false }
    }


    /// The ⋯ menu: upstream's context menu.
    func makeMenu() -> UIMenu {
        var sections: [[UIMenuElement]] = [[]]
        for item in menuItems(copy: { [weak self] in self?.copy($0) }) {
            if item.title == "-" { sections.append([]); continue }
            let action = item.action
            sections[sections.count - 1].append(UIAction(title: item.title, state: item.isOn == true ? .on : .off) { _ in action() })
        }
        return UIMenu(children: sections.map { UIMenu(options: .displayInline, children: $0) })
    }

    /// Return, Delete and Escape from a hardware keyboard.
    func handle(_ key: UIKeyboardHIDUsage) -> Bool {
        switch key {
        case .keyboardReturnOrEnter, .keypadEnter:
            let position = pane.send(SCI_GETCURRENTPOS)
            activate(line: pane.send(SCI_LINEFROMPOSITION, position), position: position)
        case .keyboardDeleteOrBackspace, .keyboardDeleteForward: removeCurrent()
        case .keyboardEscape: onClose?()
        default: return false
        }
        return true
    }

    private func build() {
        titleLabel.text = title
        titleLabel.font = .preferredFont(forTextStyle: .footnote)
        titleLabel.adjustsFontForContentSizeCategory = true
        let menuButton = UIButton(type: .system)
        menuButton.setImage(UIImage(systemName: "ellipsis.circle"), for: .normal)
        menuButton.accessibilityLabel = "Search results menu"
        menuButton.showsMenuAsPrimaryAction = true
        menuButton.menu = UIMenu(children: [UIDeferredMenuElement.uncached { [weak self] completion in
            completion(self.map { [$0.makeMenu()] } ?? [])
        }])
        let closeButton = UIButton(type: .system, primaryAction: UIAction(image: UIImage(systemName: "xmark")) { [weak self] _ in
            self?.onClose?()
        })
        closeButton.accessibilityLabel = "Close"
        let header = UIStackView(arrangedSubviews: [titleLabel, menuButton, closeButton])
        header.spacing = 12
        header.isLayoutMarginsRelativeArrangement = true
        header.directionalLayoutMargins = NSDirectionalEdgeInsets(top: 4, leading: 10, bottom: 4, trailing: 10)
        header.backgroundColor = .secondarySystemBackground
        titleLabel.setContentHuggingPriority(.defaultLow, for: .horizontal)
        let separator = UIView()
        separator.backgroundColor = .separator
        let stack = UIStackView(arrangedSubviews: [separator, header, pane])
        stack.axis = .vertical
        stack.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(stack)
        NSLayoutConstraint.activate([
            separator.heightAnchor.constraint(equalToConstant: 1 / UIScreen.main.scale),
            stack.topAnchor.constraint(equalTo: view.topAnchor),
            stack.bottomAnchor.constraint(equalTo: view.bottomAnchor),
            stack.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            stack.trailingAnchor.constraint(equalTo: view.trailingAnchor),
        ])
    }
}

/// The panel's view: Return, Delete and Escape from a hardware keyboard reach the panel while its
/// pane has focus (key commands are looked up from the first responder outwards).
final class SearchResultsContainer: UIView {
    var keyHandler: (UIKeyboardHIDUsage) -> Bool = { _ in false }

    override var keyCommands: [UIKeyCommand]? {
        [("\r", "Open Search Result"), (UIKeyCommand.inputDelete, "Remove Line"), (UIKeyCommand.inputEscape, "Close Search Results")].map {
            let command = UIKeyCommand(title: $0.1, action: #selector(keyCommand(_:)), input: $0.0, modifierFlags: [])
            command.wantsPriorityOverSystemBehavior = true
            return command
        }
    }

    @objc private func keyCommand(_ command: UIKeyCommand) {
        switch command.input {
        case "\r": _ = keyHandler(.keyboardReturnOrEnter)
        case UIKeyCommand.inputDelete: _ = keyHandler(.keyboardDeleteOrBackspace)
        default: _ = keyHandler(.keyboardEscape)
        }
    }
}
