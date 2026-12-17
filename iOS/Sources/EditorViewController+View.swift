import SwiftUI
import UIKit

/// The View and Settings commands on iOS (MAC-103): Show All Characters, Word Wrap and zoom;
/// themes, the Style Configurator and Settings. Themes and settings apply to every open document
/// at once, a Style Configurator preview included.
extension EditorViewController {
    // MARK: - Live theme and preferences

    /// Every document, the results panel and the status bar repainted with the current theme and
    /// preferences.
    func applyThemeEverywhere() {
        for document in tabs.items { document.applyLanguage(document.language) }
        searchResults.applyCurrentTheme()
        refresh()
    }

    func observeThemeAndPreferences() {
        let center = NotificationCenter.default
        for name in [ThemeManager.didChange, Preferences.didChange] {
            observers.append(center.addObserver(forName: name, object: nil, queue: .main) { [weak self] _ in
                MainActor.assumeIsolated { self?.applyThemeEverywhere() }
            })
        }
    }

    // MARK: - View

    var showsAllCharacters: Bool { document.view.send(SCI_GETVIEWWS) != Int(SCWS_INVISIBLE) }
    var wrapsWords: Bool { document.view.send(SCI_GETWRAPMODE) != Int(SC_WRAP_NONE) }

    func toggleShowAllCharacters() {
        let editor = document.view
        let on = !showsAllCharacters
        editor.send(SCI_SETVIEWWS, on ? Int(SCWS_VISIBLEALWAYS) : Int(SCWS_INVISIBLE))
        editor.send(SCI_SETVIEWEOL, on ? 1 : 0)
    }

    func toggleWordWrap() {
        document.view.send(SCI_SETWRAPMODE, wrapsWords ? Int(SC_WRAP_NONE) : Int(SC_WRAP_WORD))
    }

    func makeViewMenu() -> UIMenu {
        UIMenu(title: "View", image: UIImage(systemName: "eye"), children: [
            UIAction(title: "Show All Characters", image: UIImage(systemName: "paragraphsign"), state: showsAllCharacters ? .on : .off) { [weak self] _ in
                self?.toggleShowAllCharacters()
            },
            UIAction(title: "Word Wrap", image: UIImage(systemName: "text.word.spacing"), state: wrapsWords ? .on : .off) { [weak self] _ in
                self?.toggleWordWrap()
            },
            UIMenu(options: .displayInline, children: [
                UIAction(title: "Zoom In", image: UIImage(systemName: "plus.magnifyingglass")) { [weak self] _ in self?.zoomInCommand() },
                UIAction(title: "Zoom Out", image: UIImage(systemName: "minus.magnifyingglass")) { [weak self] _ in self?.zoomOutCommand() },
                UIAction(title: "Restore Default Zoom") { [weak self] _ in self?.restoreZoomCommand() },
            ]),
        ])
    }

    // MARK: - Settings

    func makeSettingsMenu() -> UIMenu {
        let selected = ThemeManager.shared.selectedName
        let themes = ThemeManager.shared.available.map { entry in
            UIAction(title: entry.name, state: entry.name == selected ? .on : .off) { _ in ThemeManager.shared.select(entry.name) }
        }
        return UIMenu(title: "Settings", image: UIImage(systemName: "gearshape"), children: [
            UIMenu(title: "Theme", image: UIImage(systemName: "paintpalette"), children: themes),
            UIAction(title: "Style Configurator…", image: UIImage(systemName: "paintbrush")) { [weak self] _ in self?.showStyleConfigurator() },
            UIAction(title: "Settings…", image: UIImage(systemName: "gearshape")) { [weak self] _ in self?.showSettings() },
        ])
    }

    func makeStyleConfigurator() -> StyleConfiguratorModel {
        let model = StyleConfiguratorModel()
        model.onPresent = { [weak self, weak model] in
            guard let self, let model else { return }
            let host = UIHostingController(rootView: StyleConfiguratorView(model: model))
            host.isModalInPresentation = true  // Cancel or Save & Close, as upstream's dialog
            if let sheet = host.sheetPresentationController {
                // The documents stay in view above, so the preview shows.
                sheet.detents = [.medium(), .large()]
                sheet.largestUndimmedDetentIdentifier = .medium
                sheet.prefersGrabberVisible = true
            }
            self.present(host, animated: true)
        }
        model.onDismiss = { [weak self] in
            if self?.presentedViewController is UIHostingController<StyleConfiguratorView> { self?.dismiss(animated: true) }
        }
        model.askToSaveBeforeSwitching = { _ in true }
        return model
    }

    func showStyleConfigurator() { styleConfigurator.open() }

    func showSettings() {
        let host = UIHostingController(rootView: SettingsView(model: preferencesModel) { [weak self] in self?.dismiss(animated: true) })
        present(host, animated: true)
    }

    // MARK: - Keys

    var viewKeyCommands: [(title: String, input: String, modifiers: UIKeyModifierFlags, action: Selector)] {
        [
            ("Zoom In", "+", .command, #selector(zoomInCommand)),
            ("Zoom In", "=", .command, #selector(zoomInCommand)),
            ("Zoom Out", "-", .command, #selector(zoomOutCommand)),
            ("Restore Default Zoom", "0", .command, #selector(restoreZoomCommand)),
            ("Settings…", ",", .command, #selector(settingsCommand)),
        ]
    }

    @objc func zoomInCommand() { document.view.send(SCI_ZOOMIN) }
    @objc func zoomOutCommand() { document.view.send(SCI_ZOOMOUT) }
    @objc func restoreZoomCommand() { document.view.send(SCI_SETZOOM, 0) }
    @objc func settingsCommand() { showSettings() }
}
