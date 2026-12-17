import UIKit
import UniformTypeIdentifiers

/// The iOS editor screen (MAC-100): one document's editor, the status bar under it, and the
/// File / Language / Encoding commands in the navigation bar. Tabs arrive in I2 (MAC-101).
final class EditorViewController: UIViewController, ScintillaNotificationProtocol, UIDocumentPickerDelegate {
    private(set) var document: Document
    let statusBar = StatusBarView()
    private var untitledCounter = 1

    /// Asks the user a question with buttons; tests replace it. The handler gets the chosen index.
    var asker: (_ title: String, _ message: String, _ buttons: [String], _ handler: @escaping (Int) -> Void) -> Void = { _, _, _, _ in }
    /// Shows an error; tests replace it.
    var errorPresenter: (_ title: String, _ detail: String) -> Void = { _, _ in }
    /// What the document picker would do: tests replace it to pick a URL without UI.
    var pickerPresenter: ((UIDocumentPickerViewController) -> Void)?

    private enum PickerPurpose { case open, saveAs }
    private var pickerPurpose: PickerPurpose = .open

    init() {
        document = Document(untitledNumber: 1)
        super.init(nibName: nil, bundle: nil)
        asker = { [weak self] title, message, buttons, handler in self?.presentAlert(title, message, buttons, handler) }
        errorPresenter = { [weak self] title, detail in self?.presentAlert(title, detail, ["OK"]) { _ in } }
    }

    required init?(coder: NSCoder) { fatalError("not used") }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .systemBackground
        statusBar.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(statusBar)
        NSLayoutConstraint.activate([
            statusBar.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            statusBar.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            // The keyboard pushes the status bar (and so the editor's bottom) up.
            statusBar.bottomAnchor.constraint(equalTo: view.keyboardLayoutGuide.topAnchor),
        ])
        install(document)
        navigationItem.leftBarButtonItems = [
            UIBarButtonItem(image: UIImage(systemName: "doc.badge.plus"), primaryAction: UIAction(title: "New") { [weak self] _ in self?.newDocument() }),
            UIBarButtonItem(image: UIImage(systemName: "folder"), primaryAction: UIAction(title: "Open…") { [weak self] _ in self?.showOpenPicker() }),
        ]
        navigationItem.rightBarButtonItems = [
            UIBarButtonItem(image: UIImage(systemName: "ellipsis.circle"), menu: makeMoreMenu()),
            UIBarButtonItem(image: UIImage(systemName: "square.and.arrow.down"), primaryAction: UIAction(title: "Save") { [weak self] _ in self?.save() }),
        ]
        navigationItem.leftItemsSupplementBackButton = true
        refresh()
    }

    // MARK: - Documents

    /// Puts `document`'s editor on screen, in place of the current one.
    private func install(_ newDocument: Document) {
        if document !== newDocument { document.view.removeFromSuperview() }
        document = newDocument
        let editor = newDocument.view
        editor.delegate = self
        editor.translatesAutoresizingMaskIntoConstraints = false
        view.insertSubview(editor, belowSubview: statusBar)
        NSLayoutConstraint.activate([
            editor.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor),
            editor.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            editor.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            editor.bottomAnchor.constraint(equalTo: statusBar.topAnchor),
        ])
        newDocument.onChange = { [weak self] in self?.refresh() }
        statusBar.lineEndingButton.menu = makeLineEndingMenu()
        statusBar.encodingButton.menu = makeEncodingMenu()
        refresh()
    }

    func newDocument() {
        confirmDiscard { [weak self] in
            guard let self else { return }
            self.untitledCounter += 1
            self.install(Document(untitledNumber: self.untitledCounter))
            self.document.view.focus()
        }
    }

    /// Opens `url` (from the picker or from Files' "Open in"), replacing the current document once
    /// its changes are saved or discarded.
    func open(_ url: URL) {
        confirmDiscard { [weak self] in
            guard let self else { return }
            let opened = Document(untitledNumber: self.untitledCounter)
            do {
                try opened.load(url)
                self.install(opened)
            } catch {
                self.errorPresenter("Cannot open \(url.lastPathComponent).", error.localizedDescription)
            }
        }
    }

    /// Saves to the document's file; a new document goes into the app's own folder in Files.
    func save() {
        do {
            if document.fileURL == nil {
                try FileManager.default.createDirectory(at: AppEnvironment.documentsDirectory, withIntermediateDirectories: true)
                try document.write(to: document.suggestedNewFileURL())
            } else {
                try document.save()
            }
        } catch {
            errorPresenter("Cannot save \(document.displayName).", error.localizedDescription)
        }
    }

    /// Runs `proceed` once the current document's unsaved changes are saved or discarded.
    func confirmDiscard(_ proceed: @escaping () -> Void) {
        guard document.isModified else { proceed(); return }
        asker("Save changes to \"\(document.displayName)\"?", "Your changes will be lost if you don't save them.",
              ["Save", "Don't Save", "Cancel"]) { [weak self] choice in
            guard let self else { return }
            switch choice {
            case 0:
                self.save()
                if !self.document.isModified { proceed() }
            case 1: proceed()
            default: break
            }
        }
    }

    // MARK: - Pickers

    func showOpenPicker() {
        pickerPurpose = .open
        let picker = UIDocumentPickerViewController(forOpeningContentTypes: [.item], asCopy: false)
        picker.allowsMultipleSelection = false
        presentPicker(picker)
    }

    func showSaveAsPicker() {
        do {
            pickerPurpose = .saveAs
            let picker = UIDocumentPickerViewController(forExporting: [try document.exportCopy()], asCopy: false)
            presentPicker(picker)
        } catch {
            errorPresenter("Cannot save \(document.displayName).", error.localizedDescription)
        }
    }

    private func presentPicker(_ picker: UIDocumentPickerViewController) {
        picker.delegate = self
        if let pickerPresenter { pickerPresenter(picker); return }
        present(picker, animated: true)
    }

    func documentPicker(_ controller: UIDocumentPickerViewController, didPickDocumentsAt urls: [URL]) {
        guard let url = urls.first else { return }
        switch pickerPurpose {
        case .open:
            open(url)
        case .saveAs:
            // The exported copy is now at `url`: the document follows it there.
            do { try document.write(to: url) } catch {
                errorPresenter("Cannot save \(url.lastPathComponent).", error.localizedDescription)
            }
        }
    }

    // MARK: - Menus

    private func makeMoreMenu() -> UIMenu {
        UIMenu(children: [
            UIMenu(options: .displayInline, children: [
                UIAction(title: "Save As…", image: UIImage(systemName: "square.and.arrow.down.on.square")) { [weak self] _ in self?.showSaveAsPicker() },
                UIAction(title: "Share…", image: UIImage(systemName: "square.and.arrow.up")) { [weak self] _ in self?.share() },
            ]),
            UIDeferredMenuElement.uncached { [weak self] completion in
                completion(self.map { [$0.makeLanguageMenu(), $0.makeEncodingMenu(), $0.makeLineEndingMenu(), $0.makeReadOnlyAction()] } ?? [])
            },
        ])
    }

    func makeLanguageMenu() -> UIMenu {
        let current = document.language.name
        func action(_ title: String, _ language: String) -> UIAction {
            UIAction(title: title, state: language == current ? .on : .off) { [weak self] _ in self?.setLanguage(named: language) }
        }
        var children: [UIMenuElement] = []
        var group: [UIMenuElement] = []
        for entry in languageMenuEntries {
            switch entry {
            case .item(let title, let language): group.append(action(title, language))
            case .submenu(let title, let items): group.append(UIMenu(title: title, children: items.map { action($0.title, $0.language) }))
            case .separator:
                children.append(UIMenu(options: .displayInline, children: group))
                group = []
            }
        }
        children.append(UIMenu(options: .displayInline, children: group))
        return UIMenu(title: "Language", image: UIImage(systemName: "chevron.left.forwardslash.chevron.right"), children: children)
    }

    func setLanguage(named name: String) {
        guard let info = LanguageCatalog.shared.language(named: name) else { return }
        document.setLanguage(info)
    }

    func makeEncodingMenu() -> UIMenu {
        let current = document.format.encoding
        let conversions = TextEncoding.menuOrder.map { encoding in
            UIAction(title: "Convert to \(encoding.statusName)", state: encoding == current ? .on : .off) { [weak self] _ in
                self?.convert(to: encoding)
            }
        }
        return UIMenu(title: "Encoding", image: UIImage(systemName: "textformat"), children: conversions)
    }

    func convert(to encoding: TextEncoding) {
        do { try document.convertEncoding(to: encoding) } catch {
            errorPresenter("Cannot convert to \(encoding.statusName).",
                           "The document has characters that \(encoding.statusName) cannot represent.")
        }
    }

    func makeLineEndingMenu() -> UIMenu {
        let current = document.lineEnding
        return UIMenu(title: "EOL Conversion", image: UIImage(systemName: "return"), children: LineEnding.menuOrder.map { eol in
            UIAction(title: eol.statusName, state: eol == current ? .on : .off) { [weak self] _ in self?.document.convertLineEndings(to: eol) }
        })
    }

    private func makeReadOnlyAction() -> UIAction {
        UIAction(title: "Read-Only", image: UIImage(systemName: "lock"), state: document.isReadOnlyByUser ? .on : .off) { [weak self] _ in
            guard let self else { return }
            self.document.isReadOnlyByUser.toggle()
            self.refresh()
        }
    }

    private func share() {
        do {
            let url = try document.exportCopy()
            let sheet = UIActivityViewController(activityItems: [url], applicationActivities: nil)
            sheet.popoverPresentationController?.barButtonItem = navigationItem.rightBarButtonItems?.first
            present(sheet, animated: true)
        } catch {
            errorPresenter("Cannot share \(document.displayName).", error.localizedDescription)
        }
    }

    // MARK: - Refresh

    func refresh() {
        // "*" while modified, as upstream's title.
        title = (document.isModified ? "*" : "") + document.displayName
        statusBar.show(document)
        statusBar.lineEndingButton.menu = makeLineEndingMenu()
        statusBar.encodingButton.menu = makeEncodingMenu()
    }

    func notification(_ notification: UnsafeMutablePointer<SCNotification>) {
        switch Int32(notification.pointee.nmhdr.code) {
        case SCN_UPDATEUI, SCN_SAVEPOINTREACHED, SCN_SAVEPOINTLEFT, SCN_MODIFIED:
            refresh()
        default:
            break
        }
    }

    // MARK: - Alerts

    private func presentAlert(_ title: String, _ message: String, _ buttons: [String], _ handler: @escaping (Int) -> Void) {
        let alert = UIAlertController(title: title, message: message, preferredStyle: .alert)
        for (index, button) in buttons.enumerated() {
            let style: UIAlertAction.Style = button == "Cancel" ? .cancel : button == "Don't Save" ? .destructive : .default
            alert.addAction(UIAlertAction(title: button, style: style) { _ in handler(index) })
        }
        present(alert, animated: true)
    }
}
