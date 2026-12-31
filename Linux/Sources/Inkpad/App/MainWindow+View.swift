/// The View, Language and Settings menus on Linux (MAC-94): zoom, word wrap, all characters,
/// tail -f; upstream's compact Language menu (the shared generated table); Preferences and the
/// Style Configurator. Themes and preferences apply to every open document at once.
extension MainWindow {
    // MARK: - Live theme and preferences

    /// Every document, the results panel and the status bar repainted with the current theme and
    /// preferences (a Style Configurator preview included).
    func applyThemeEverywhere() {
        for document in allDocuments { document.applyLanguage(document.language) }
        searchResults.applyCurrentTheme()
        applyPanelsTheme()
        refresh()
    }

    func observeThemeAndPreferences() {
        // queue nil: delivered at once on the posting thread, which is GTK's (Dispatch is not drained on Linux).
        let center = NotificationCenter.default
        observers.append(center.addObserver(forName: ThemeManager.didChange, object: nil, queue: nil) { [weak self] _ in
            self?.applyThemeEverywhere()
        })
        observers.append(center.addObserver(forName: Preferences.didChange, object: nil, queue: nil) { [weak self] _ in
            guard let self else { return }
            self.refreshRecentFiles()
            self.applyThemeEverywhere()
        })
    }

    // MARK: - View

    func buildViewMenu(_ bar: Widget) {
        let menu = addMenu("_View", to: bar)
        viewMenu = menu
        addItem("Show All Characters", to: menu, command: "toggleShowAllCharacters:", check: true) { [weak self] in
            guard let editor = self?.activeDocument?.view else { return }
            let on = editor.send(SCI_GETVIEWWS) == Int(SCWS_INVISIBLE)
            editor.send(SCI_SETVIEWWS, on ? Int(SCWS_VISIBLEALWAYS) : Int(SCWS_INVISIBLE))
            editor.send(SCI_SETVIEWEOL, on ? 1 : 0)
        }
        addItem("_Word Wrap", to: menu, command: "toggleWordWrap:", check: true) { [weak self] in
            guard let editor = self?.activeDocument?.view else { return }
            editor.send(SCI_SETWRAPMODE, editor.send(SCI_GETWRAPMODE) == Int(SC_WRAP_NONE) ? Int(SC_WRAP_WORD) : Int(SC_WRAP_NONE))
        }
        addSeparator(to: menu)
        addItem("Zoom _In", to: menu, key: GDK_KEY_plus, command: "zoomInText:") { [weak self] in self?.activeDocument?.view.send(SCI_ZOOMIN) }
        addItem("Zoom _Out", to: menu, key: GDK_KEY_minus, command: "zoomOutText:") { [weak self] in self?.activeDocument?.view.send(SCI_ZOOMOUT) }
        addItem("Restore Default Zoom", to: menu, key: GDK_KEY_KP_Divide, command: "restoreTextZoom:") { [weak self] in
            self?.activeDocument?.view.send(SCI_SETZOOM, 0)
        }
        addSeparator(to: menu)
        addItem("Monitoring (tail -f)", to: menu, command: "toggleMonitoring:", check: true) { [weak self] in self?.toggleMonitoring() }
        addSeparator(to: menu)
        buildPanelItems(menu)
        // The check marks follow the active document whenever the menu opens.
        onSignal(raw(gtk_menu_get_attach_widget(gcast(raw(menu)))!), "activate") { [weak self] in self?.syncViewChecks() }
    }

    func syncViewChecks() {
        guard let editor = activeDocument?.view else { return }
        isSyncingChecks = true
        defer { isSyncingChecks = false }
        func set(_ id: String, _ on: Bool) {
            if let item = commands[id]?.item { gtk_check_menu_item_set_active(gcast(raw(item)), on ? 1 : 0) }
        }
        set("toggleShowAllCharacters:#0", editor.send(SCI_GETVIEWWS) != Int(SCWS_INVISIBLE))
        set("toggleWordWrap:#0", editor.send(SCI_GETWRAPMODE) != Int(SC_WRAP_NONE))
        set("toggleMonitoring:#0", activeDocument?.isMonitoring == true)
        syncPanelChecks(set)
    }

    /// View › Monitoring (tail -f): unsaved edits are saved first (after asking).
    func toggleMonitoring() {
        guard let document = activeDocument, document.fileURL != nil else { return }
        guard document.twin == nil, !document.isTable else { beep(); return }  // a cloned document is not monitored (MAC-47)
        if document.isMonitoring {
            document.stopMonitoring()
            saveSession()
            return
        }
        if document.isModified {
            guard asker("Save \"\(document.displayName)\" before monitoring it?",
                        "Monitoring shows the file as it is on disk and makes the tab read-only.",
                        [("_Cancel", 0), ("Save and _Monitor", 1)], 1) == 1, save(document) else { return }
        }
        do {
            try document.startMonitoring()
        } catch {
            showError("Cannot monitor \(document.displayName).", detail: error.localizedDescription)
        }
        saveSession()
    }

    // MARK: - Language

    /// upstream's compact Language menu: None, then letter submenus (the shared generated table).
    func buildLanguageMenu(_ bar: Widget) {
        let menu = addMenu("_Language", to: bar)
        languageMenu = menu
        var tag = 0
        func entry(_ title: String, _ language: String, to parent: Widget) {
            addItem(title, to: parent, command: "selectLanguage:", tag: tag, check: true) { [weak self] in
                self?.selectLanguage(named: language)
            }
            languageItems[language] = commands[MenuCommand.id("selectLanguage:", tag)]?.item
            tag += 1
        }
        for item in languageMenuEntries {
            switch item {
            case .item(let title, let language): entry(title, language, to: menu)
            case .separator: addSeparator(to: menu)
            case .submenu(let title, let items):
                let sub = addSubmenu(title, to: menu)
                for (title, language) in items { entry(title, language, to: sub) }
            }
        }
        onSignal(raw(gtk_menu_get_attach_widget(gcast(raw(menu)))!), "activate") { [weak self] in self?.syncLanguageChecks() }
    }

    func selectLanguage(named name: String) {
        guard let info = LanguageCatalog.shared.language(named: name), let document = activeDocument else { return }
        document.setLanguage(info)
        refresh()
        saveSession()
    }

    func syncLanguageChecks() {
        isSyncingChecks = true
        defer { isSyncingChecks = false }
        let current = activeDocument?.language.name
        for (name, item) in languageItems { gtk_check_menu_item_set_active(gcast(raw(item)), name == current ? 1 : 0) }
    }

    // MARK: - Settings

    func buildSettingsMenu(_ bar: Widget) {
        let menu = addMenu("Se_ttings", to: bar)
        settingsMenu = menu
        addItem("_Preferences…", to: menu, command: "showPreferences:") { [weak self] in self?.preferencesWindow.show() }
        addItem("_Style Configurator…", to: menu, command: "showStyleConfigurator:") { [weak self] in self?.styleConfigurator.open() }
        addItem("Shortcut _Mapper…", to: menu, command: "showShortcutMapper:") { [weak self] in self?.showShortcutMapper() }
    }
}
