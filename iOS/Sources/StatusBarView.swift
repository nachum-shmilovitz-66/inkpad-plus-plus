import UIKit

/// upstream's status bar (MAC-100), under the editor: language, length and lines, caret position,
/// line ending and encoding (both are buttons with the conversion menus, as on the desktop), and
/// INS/OVR. On a narrow iPhone it scrolls sideways rather than truncating.
final class StatusBarView: UIView {
    enum Field: CaseIterable { case language, length, position, lineEnding, encoding, typing }

    private let scroller = UIScrollView()
    private let stack = UIStackView()
    private var labels: [Field: UILabel] = [:]
    let lineEndingButton = UIButton(type: .system)
    let encodingButton = UIButton(type: .system)

    override init(frame: CGRect) {
        super.init(frame: frame)
        backgroundColor = .secondarySystemBackground
        let border = UIView()
        border.backgroundColor = .separator
        border.translatesAutoresizingMaskIntoConstraints = false
        addSubview(border)

        scroller.showsHorizontalScrollIndicator = false
        scroller.translatesAutoresizingMaskIntoConstraints = false
        addSubview(scroller)
        stack.axis = .horizontal
        stack.spacing = 14
        stack.alignment = .center
        stack.translatesAutoresizingMaskIntoConstraints = false
        scroller.addSubview(stack)

        for field in Field.allCases {
            switch field {
            case .lineEnding: stack.addArrangedSubview(styled(lineEndingButton, field))
            case .encoding: stack.addArrangedSubview(styled(encodingButton, field))
            default:
                let label = UILabel()
                label.font = .monospacedDigitSystemFont(ofSize: 12, weight: .regular)
                label.textColor = .secondaryLabel
                label.accessibilityIdentifier = "status.\(field)"
                labels[field] = label
                stack.addArrangedSubview(label)
            }
        }
        NSLayoutConstraint.activate([
            border.topAnchor.constraint(equalTo: topAnchor),
            border.leadingAnchor.constraint(equalTo: leadingAnchor),
            border.trailingAnchor.constraint(equalTo: trailingAnchor),
            border.heightAnchor.constraint(equalToConstant: 1 / UIScreen.main.scale),
            scroller.topAnchor.constraint(equalTo: topAnchor),
            scroller.bottomAnchor.constraint(equalTo: bottomAnchor),
            scroller.leadingAnchor.constraint(equalTo: safeAreaLayoutGuide.leadingAnchor, constant: 10),
            scroller.trailingAnchor.constraint(equalTo: safeAreaLayoutGuide.trailingAnchor, constant: -10),
            stack.topAnchor.constraint(equalTo: scroller.contentLayoutGuide.topAnchor),
            stack.bottomAnchor.constraint(equalTo: scroller.contentLayoutGuide.bottomAnchor),
            stack.leadingAnchor.constraint(equalTo: scroller.contentLayoutGuide.leadingAnchor),
            stack.trailingAnchor.constraint(equalTo: scroller.contentLayoutGuide.trailingAnchor),
            stack.heightAnchor.constraint(equalTo: scroller.frameLayoutGuide.heightAnchor),
            heightAnchor.constraint(equalToConstant: 28),
        ])
    }

    required init?(coder: NSCoder) { fatalError("not used") }

    private func styled(_ button: UIButton, _ field: Field) -> UIButton {
        button.titleLabel?.font = .systemFont(ofSize: 12)
        button.showsMenuAsPrimaryAction = true
        button.accessibilityIdentifier = "status.\(field)"
        return button
    }

    /// The text a field shows (tests read it).
    func text(_ field: Field) -> String {
        switch field {
        case .lineEnding: lineEndingButton.title(for: .normal) ?? ""
        case .encoding: encodingButton.title(for: .normal) ?? ""
        default: labels[field]?.text ?? ""
        }
    }

    func set(_ field: Field, _ text: String) {
        switch field {
        case .lineEnding: lineEndingButton.setTitle(text, for: .normal)
        case .encoding: encodingButton.setTitle(text, for: .normal)
        default: labels[field]?.text = text
        }
    }

    /// The desktop's status text for a document, field by field.
    static func texts(for document: Document) -> [Field: String] {
        let view = document.view
        let pos = view.send(SCI_GETCURRENTPOS)
        let line = view.send(SCI_LINEFROMPOSITION, pos)
        let column = view.send(SCI_GETCOLUMN, pos)
        return [
            .language: document.language.longName,
            .length: "length : \(view.send(SCI_GETLENGTH))    lines : \(view.send(SCI_GETLINECOUNT))",
            .position: "Ln : \(line + 1)    Col : \(column + 1)    Pos : \(pos + 1)",
            .lineEnding: document.lineEnding.statusName,
            .encoding: document.format.encoding.statusName,
            .typing: view.send(SCI_GETOVERTYPE) != 0 ? "OVR" : "INS",
        ]
    }

    func show(_ document: Document) {
        for (field, text) in Self.texts(for: document) { set(field, text) }
    }
}
