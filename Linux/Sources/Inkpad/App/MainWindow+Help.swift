/// The Window and Help menus (MAC-97): the open documents, Send Feedback…, Check for Updates…
/// and About, as the Mac's Help and app menus.
extension MainWindow {
    func buildWindowMenu(_ bar: Widget) {
        let menu = addMenu("_Window", to: bar)
        windowMenu = menu
        // Rebuilt each time it opens: one item per tab, the active one ticked.
        onSignal(raw(gtk_menu_get_attach_widget(gcast(raw(menu)))!), "activate") { [weak self] in self?.fillWindowMenu() }
        fillWindowMenu()
    }

    /// "1: name" for each tab of both views, as upstream's Window menu lists them.
    var windowMenuTitles: [String] {
        allDocuments.enumerated().map { "\($0.offset + 1): \($0.element.displayName)\($0.element.isClone ? " (clone)" : "")" }
    }

    func fillWindowMenu() {
        guard let menu = windowMenu else { return }
        var child = gtk_container_get_children(gcast(raw(menu)))
        let list = child
        while let node = child {
            gtk_widget_destroy(gcast(node.pointee.data))
            child = node.pointee.next
        }
        g_list_free(list)
        for (document, title) in zip(allDocuments, windowMenuTitles) {
            let item = gtk_check_menu_item_new_with_label(title)!
            gtk_check_menu_item_set_draw_as_radio(gcast(raw(item)), 1)
            gtk_check_menu_item_set_active(gcast(raw(item)), document === activeDocument ? 1 : 0)
            onSignal(raw(item), "activate") { [weak self, weak document] in
                guard let self, let document else { return }
                self.focus(document)
            }
            gtk_menu_shell_append(gcast(raw(menu)), item)
        }
        gtk_widget_show_all(menu)
    }

    func buildHelpMenu(_ bar: Widget) {
        let menu = addMenu("_Help", to: bar)
        addItem(FeedbackText.menu, to: menu, command: "sendFeedback:") { [weak self] in self?.showFeedback() }
        addItem("Check for _Updates…", to: menu, command: "checkForUpdates:") { [weak self] in
            self?.updates.check(userInitiated: true)
        }
        gtk_menu_shell_append(gcast(raw(menu)), gtk_separator_menu_item_new())
        addItem("_About \(AppName.display)", to: menu, command: "orderFrontStandardAboutPanel:") { [weak self] in self?.showAbout() }
    }

    func showFeedback() {
        feedbackDialog.reset()
        feedbackDialog.show()
    }

    /// A PNG of the main window, for Send Feedback's "Include a screenshot" (nil where the display
    /// server refuses, as Wayland may).
    func screenshot() -> Data? {
        guard let gdkWindow = gtk_widget_get_window(window) else { return nil }
        let width = gtk_widget_get_allocated_width(window), height = gtk_widget_get_allocated_height(window)
        guard width > 1, height > 1, let pixbuf = gdk_pixbuf_get_from_window(gdkWindow, 0, 0, width, height) else { return nil }
        defer { g_object_unref(UnsafeMutableRawPointer(pixbuf)) }
        return pngData(pixbuf)
    }

    // MARK: - About

    func makeAboutDialog() -> Widget {
        let dialog = gtk_about_dialog_new()!
        let about: UnsafeMutablePointer<GtkAboutDialog> = gcast(raw(dialog))
        gtk_window_set_transient_for(gcast(raw(dialog)), gcast(raw(window)))
        gtk_about_dialog_set_program_name(about, AppName.display)
        gtk_about_dialog_set_version(about, AppVersion.current)
        gtk_about_dialog_set_comments(about, "By Shmilovitz\nA text and source code editor.")
        gtk_about_dialog_set_license_type(about, GTK_LICENSE_GPL_3_0)
        gtk_about_dialog_set_website(about, UpdateSource.releasesPage.deletingLastPathComponent().absoluteString)
        gtk_about_dialog_set_website_label(about, "Source code and releases")
        gtk_about_dialog_set_logo_icon_name(about, LinuxIdentity.iconName)
        return dialog
    }

    func showAbout() {
        let dialog = makeAboutDialog()
        _ = gtk_dialog_run(gcast(raw(dialog)))
        gtk_widget_destroy(dialog)
    }
}

/// The names the desktop knows the app by: the .desktop file, its icon, the window class.
enum LinuxIdentity {
    static let applicationID = "app.inkpad.Inkpad"
    static let iconName = "app.inkpad.Inkpad"
    static let programName = "inkpad"
}

// MARK: - Check for Updates

/// Check for Updates on Linux (MAC-97): the shared `Updater` asks GitHub for the newest release;
/// a newer one is shown with its notes and opened on its release page, where the .deb and the
/// AppImage are. Nothing is downloaded or installed here: Linux packages carry no publisher
/// signature the app could check, as the Mac checks its Developer ID installer.
final class UpdateController {
    let updater: Updater
    weak var main: MainWindow?
    /// Opens the release page; tests replace it.
    var openPage: (URL) -> Void = { Launcher.openURL($0) }
    private(set) var isChecking = false
    private var timer: guint = 0

    /// The running version (the Mac reads its bundle; Linux the build's version.txt).
    static var currentVersion: String { AppVersion.current }

    init(main: MainWindow, updater: Updater? = nil) {
        self.main = main
        self.updater = updater ?? Updater(network: URLSessionUpdateNetwork(version: AppVersion.current),
                                          defaults: AppEnvironment.defaults, currentVersion: AppVersion.current)
    }

    deinit { if timer != 0 { g_source_remove(timer) } }

    /// Automatic checks run only in a release build outside the tests.
    static var automaticChecksAllowed: Bool {
        #if DEBUG
        return false
        #else
        return !AppEnvironment.isRunningTests
        #endif
    }

    /// At launch: a check when one is due, then a look every six hours while the app stays open.
    func startAutomaticChecks() {
        guard Self.automaticChecksAllowed else { return }
        checkIfDue()
        timer = every(milliseconds: 6 * 60 * 60 * 1000) { [weak self] in
            self?.checkIfDue()
            return self != nil
        }
    }

    func checkIfDue() {
        guard Preferences.current.checkForUpdatesAutomatically, updater.isAutomaticCheckDue() else { return }
        check(userInitiated: false)
    }

    /// Asks GitHub; an automatic check speaks only when there is a new, unskipped version.
    func check(userInitiated: Bool) {
        guard !isChecking else { return }
        isChecking = true
        let updater = self.updater
        Task {
            let result: Result<UpdateCheckResult, Error>
            do { result = .success(try await updater.check()) } catch { result = .failure(error) }
            onMainLoop { [weak self] in
                guard let self else { return }
                self.isChecking = false
                self.present(result, userInitiated: userInitiated)
            }
        }
    }

    func present(_ result: Result<UpdateCheckResult, Error>, userInitiated: Bool) {
        guard let main else { return }
        switch result {
        case .success(.available(let update)):
            offer(update, in: main)
        case .success(.skipped(let update)):
            if userInitiated { offer(update, in: main) }
        case .success(.upToDate(let current)):
            if userInitiated {
                _ = main.asker("You’re up to date!", "\(AppName.display) \(current) is the newest version available.", [("_OK", 0)], 0)
            }
        case .failure(let error):
            AppLog.write("Update check failed: \(error.localizedDescription)")
            if userInitiated { _ = main.asker("Could not check for updates", error.localizedDescription, [("_OK", 0)], 0) }
        }
    }

    static let laterResponse: Int32 = 0, pageResponse: Int32 = 1, skipResponse: Int32 = 2

    static func offerText(_ update: AvailableUpdate) -> (title: String, detail: String) {
        var notes = update.notes.trimmingCharacters(in: .whitespacesAndNewlines)
        if notes.count > 1200 { notes = String(notes.prefix(1200)) + "…" }
        let detail = "\(UpdateSource.publicName) \(update.versionString) is available — you have \(AppVersion.current).\n\n"
            + "Its release page has the .deb and the AppImage for this computer.\n\n"
            + (notes.isEmpty ? "No release notes." : notes)
        return ("A new version of \(UpdateSource.publicName) is available", detail)
    }

    private func offer(_ update: AvailableUpdate, in main: MainWindow) {
        let text = Self.offerText(update)
        switch main.asker(text.title, text.detail, [("_Skip This Version", Self.skipResponse), ("_Later", Self.laterResponse),
                                                    ("_View Release Page", Self.pageResponse)], Self.pageResponse) {
        case Self.pageResponse: openPage(update.pageURL)
        case Self.skipResponse: updater.skip(update)
        default: break
        }
    }
}

// MARK: - Send Feedback

/// Send Feedback on Linux (MAC-97), the Mac sheet's GTK twin over the shared `Feedback`: a
/// message, attachments (Add Files…, or an image pasted with Ctrl+V), the logs and a screenshot,
/// and a status area while it sends (MAC-88).
final class FeedbackDialog {
    struct Request {
        var message: String
        var includeLogs: Bool
        var screenshot: Data?
        var attachments: [FeedbackAttachment]
        /// The sender's name or email, optional (#1).
        var contact: String = ""
    }

    let window: Widget
    /// The sender's name or email, optional (#1); starts with the one sent last time.
    let contactEntry = gtk_entry_new()!
    /// Where the contact is remembered; tests use a throwaway store.
    var defaults: UserDefaults = AppEnvironment.defaults {
        didSet { contact = Feedback.savedContact(in: defaults) }
    }
    let messageView = gtk_text_view_new()!
    let logsCheck: Widget
    let screenshotCheck: Widget
    let attachmentsList = gtk_list_box_new()!
    let noteLabel = gtkLabel("")
    let statusLabel = gtkLabel("")
    let sendButton: Widget
    let cancelButton: Widget
    let addButton: Widget
    private(set) var attachments = FeedbackAttachments()
    private(set) var isSending = false
    private var elapsedTimer: guint = 0
    private var started = Date()
    private var stepText = ""

    /// What Send does; tests replace it. The progress callback may run on any thread.
    var deliver: (Request, @escaping (Feedback.Progress) -> Void) async -> Feedback.Outcome = { _, _ in
        Feedback.Outcome(zip: nil, message: "", sentDirectly: false)
    }
    var screenshot: () -> Data? = { nil }
    var chooseFiles: () -> [URL] = { [] }
    var openTabs: () -> Int = { 0 }
    /// How long "Sent" stays before the window closes.
    var closeDelayMilliseconds: UInt32 = 1600

    init(parent: Widget) {
        window = gtk_window_new(GTK_WINDOW_TOPLEVEL)
        gtk_window_set_title(gcast(raw(window)), FeedbackText.title)
        gtk_window_set_transient_for(gcast(raw(window)), gcast(raw(parent)))
        gtk_window_set_modal(gcast(raw(window)), 1)
        gtk_window_set_default_size(gcast(raw(window)), 520, 520)
        logsCheck = gtk_check_button_new_with_label(FeedbackText.includeLogs)!
        screenshotCheck = gtk_check_button_new_with_label(FeedbackText.includeScreenshot)!
        sendButton = gtk_button_new_with_mnemonic("_\(FeedbackText.send)")!
        cancelButton = gtk_button_new_with_mnemonic("_\(FeedbackText.cancel)")!
        addButton = gtk_button_new_with_mnemonic("_Add Files…")!
        let dialogWindow = window
        chooseFiles = { runOpenFilesChooser(parent: dialogWindow) }
        deliver = { [unowned self] request, progress in
            let tabs = self.openTabs()
            return await Feedback.deliver(message: request.message, includeLogs: request.includeLogs, screenshot: request.screenshot,
                                          attachments: request.attachments, version: AppVersion.current, openTabs: tabs,
                                          folder: Feedback.folder, logDirectory: AppLog.shared.directory,
                                          opener: Feedback.systemOpener, upload: FeedbackService.uploader(),
                                          contact: request.contact, progress: progress)
        }

        let box = gtkBox(true, spacing: 8)
        gtk_container_set_border_width(gcast(raw(box)), 12)
        let intro = gtkLabel(FeedbackText.intro)
        gtk_label_set_line_wrap(gcast(raw(intro)), 1)
        gtk_label_set_xalign(gcast(raw(intro)), 0)
        pack(box, intro)
        gtk_text_view_set_wrap_mode(gcast(raw(messageView)), GTK_WRAP_WORD_CHAR)
        let scroller = gtk_scrolled_window_new(nil, nil)!
        gtk_scrolled_window_set_shadow_type(gcast(raw(scroller)), GTK_SHADOW_IN)
        gtk_widget_set_size_request(scroller, -1, 160)
        gtk_container_add(gcast(raw(scroller)), messageView)
        pack(box, scroller, expand: true)
        let hint = gtkLabel("Paste screenshots here with Ctrl+V, or add images and text files (logs, .txt, .json, .xml).")
        gtk_label_set_line_wrap(gcast(raw(hint)), 1)
        gtk_label_set_xalign(gcast(raw(hint)), 0)
        gtk_style_context_add_class(gtk_widget_get_style_context(hint), "dim-label")
        pack(box, hint)
        let attachRow = gtkBox(false, spacing: 6)
        pack(attachRow, addButton)
        pack(box, attachRow)
        pack(box, attachmentsList)
        gtk_label_set_xalign(gcast(raw(noteLabel)), 0)
        gtk_label_set_line_wrap(gcast(raw(noteLabel)), 1)
        pack(box, noteLabel)
        gtk_entry_set_placeholder_text(gcast(raw(contactEntry)), FeedbackText.contact)
        gtk_entry_set_text(gcast(raw(contactEntry)), Feedback.savedContact(in: defaults))
        pack(box, contactEntry)
        let contactHint = gtkLabel(FeedbackText.contactHint)
        gtk_label_set_line_wrap(gcast(raw(contactHint)), 1)
        gtk_label_set_xalign(gcast(raw(contactHint)), 0)
        gtk_style_context_add_class(gtk_widget_get_style_context(contactHint), "dim-label")
        pack(box, contactHint)
        pack(box, logsCheck)
        pack(box, screenshotCheck)
        let how = gtkLabel(FeedbackText.how(sendsDirectly: FeedbackService.uploader() != nil))
        gtk_label_set_line_wrap(gcast(raw(how)), 1)
        gtk_label_set_xalign(gcast(raw(how)), 0)
        gtk_style_context_add_class(gtk_widget_get_style_context(how), "dim-label")
        pack(box, how)
        gtk_label_set_xalign(gcast(raw(statusLabel)), 0)
        gtk_label_set_line_wrap(gcast(raw(statusLabel)), 1)
        pack(box, statusLabel)
        let buttons = gtkBox(false, spacing: 6)
        gtk_box_pack_end(gcast(raw(buttons)), sendButton, 0, 0, 0)
        gtk_box_pack_end(gcast(raw(buttons)), cancelButton, 0, 0, 0)
        pack(box, buttons)
        gtk_container_add(gcast(raw(window)), box)

        onEvent(raw(window), "delete-event") { [weak self] in
            self?.close()
            return true  // hidden, kept for the next time
        }
        onSignal(raw(sendButton), "clicked") { [weak self] in self?.send() }
        onSignal(raw(cancelButton), "clicked") { [weak self] in self?.close() }
        onSignal(raw(addButton), "clicked") { [weak self] in
            guard let self else { return }
            self.addFiles(self.chooseFiles())
        }
        onEventPointer(raw(window), "key-press-event") { [weak self] event in
            guard let self, let event else { return false }
            let key = event.assumingMemoryBound(to: GdkEventKey.self).pointee
            guard key.state & GDK_CONTROL_MASK.rawValue != 0, Int32(key.keyval) == GDK_KEY_v || Int32(key.keyval) == GDK_KEY_V else { return false }
            return self.pasteImage()
        }
        reset()
    }

    func show() {
        gtk_widget_show_all(window)
        gtk_window_present(gcast(raw(window)))
        gtk_widget_grab_focus(messageView)
    }

    func close() {
        guard !isSending else { return }
        gtk_widget_hide(window)
    }

    /// A fresh form: empty message, no attachments, logs and screenshot ticked, no status.
    func reset() {
        guard !isSending else { return }
        contact = Feedback.savedContact(in: defaults)
        message = ""
        attachments = FeedbackAttachments()
        gtk_toggle_button_set_active(gcast(raw(logsCheck)), 1)
        gtk_toggle_button_set_active(gcast(raw(screenshotCheck)), 1)
        setStatus("", colour: nil)
        setLocked(false)
        refreshAttachments()
    }

    var message: String {
        get {
            let buffer = gtk_text_view_get_buffer(gcast(raw(messageView)))
            var start = GtkTextIter(), end = GtkTextIter()
            gtk_text_buffer_get_bounds(buffer, &start, &end)
            return takeString(gtk_text_buffer_get_text(buffer, &start, &end, 0)) ?? ""
        }
        set { gtk_text_buffer_set_text(gtk_text_view_get_buffer(gcast(raw(messageView))), newValue, -1) }
    }

    var statusText: String { gtk_label_get_text(gcast(raw(statusLabel))).map { String(cString: $0) } ?? "" }
    var noteText: String { gtk_label_get_text(gcast(raw(noteLabel))).map { String(cString: $0) } ?? "" }

    // MARK: Attachments

    func addFiles(_ urls: [URL]) {
        for url in urls { attachments.add(fileAt: url) }
        refreshAttachments()
    }

    @discardableResult
    func addPastedImage(_ png: Data) -> Bool {
        let added = attachments.addPastedImage(png)
        refreshAttachments()
        return added
    }

    /// Ctrl+V with an image on the clipboard attaches it; text pastes into the message as usual.
    private func pasteImage() -> Bool {
        let clipboard = gtk_clipboard_get(gdk_atom_intern("CLIPBOARD", 0))
        guard gtk_clipboard_wait_is_image_available(clipboard) != 0, let pixbuf = gtk_clipboard_wait_for_image(clipboard) else { return false }
        defer { g_object_unref(UnsafeMutableRawPointer(pixbuf)) }
        guard let png = pngData(pixbuf) else { return false }
        addPastedImage(png)
        return true
    }

    func removeAttachment(_ id: UUID) {
        attachments.remove(id)
        refreshAttachments()
    }

    private func refreshAttachments() {
        var child = gtk_container_get_children(gcast(raw(attachmentsList)))
        let list = child
        while let node = child {
            gtk_widget_destroy(gcast(node.pointee.data))
            child = node.pointee.next
        }
        g_list_free(list)
        for item in attachments.items {
            let row = gtkBox(false, spacing: 6)
            let icon = gtk_image_new_from_icon_name(item.isImage ? "image-x-generic" : "text-x-generic", GTK_ICON_SIZE_MENU)!
            pack(row, icon)
            let name = gtkLabel("\(item.name) (\(Feedback.sizeText(bytes: item.data.count)))")
            gtk_label_set_xalign(gcast(raw(name)), 0)
            pack(row, name, expand: true)
            let remove = gtk_button_new_from_icon_name("list-remove-symbolic", GTK_ICON_SIZE_MENU)!
            gtk_widget_set_tooltip_text(remove, FeedbackText.remove)
            gtk_button_set_relief(gcast(raw(remove)), GTK_RELIEF_NONE)
            let id = item.id
            onSignal(raw(remove), "clicked") { [weak self] in self?.removeAttachment(id) }
            pack(row, remove)
            gtk_list_box_insert(gcast(raw(attachmentsList)), row, -1)
        }
        gtk_widget_set_sensitive(attachmentsList, isSending ? 0 : 1)
        setVisible(attachmentsList, !attachments.items.isEmpty)
        gtk_label_set_text(gcast(raw(noteLabel)), attachments.note ?? "")
        setVisible(noteLabel, attachments.note != nil)
    }

    var attachmentNames: [String] { attachments.items.map(\.name) }

    // MARK: Sending

    /// The contact field's text (#1).
    var contact: String {
        get { String(cString: gtk_entry_get_text(gcast(raw(contactEntry)))) }
        set { gtk_entry_set_text(gcast(raw(contactEntry)), newValue) }
    }

    var canSend: Bool { !isSending && !message.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }

    func send() {
        guard canSend else { beep(); return }
        isSending = true
        setLocked(true)
        started = Date()
        show(.packing)
        let request = Request(message: message, includeLogs: gtk_toggle_button_get_active(gcast(raw(logsCheck))) != 0,
                              screenshot: gtk_toggle_button_get_active(gcast(raw(screenshotCheck))) != 0 ? screenshot() : nil,
                              attachments: attachments.items, contact: contact)
        // Remembered for next time (an empty field forgets it); the log says only whether there was one.
        Feedback.saveContact(request.contact, in: defaults)
        AppLog.write("Preparing feedback (logs: \(request.includeLogs ? "yes" : "no"), screenshot: \(request.screenshot == nil ? "no" : "yes"), attachments: \(request.attachments.count), contact: \(Feedback.rememberedContact(request.contact) == nil ? "no" : "yes"))")
        elapsedTimer = every(milliseconds: 1000) { [weak self] in
            guard let self, self.isSending else { return false }
            self.setStatus(self.stepText + "\n" + FeedbackText.elapsed(Int(Date().timeIntervalSince(self.started))), colour: nil)
            return true
        }
        let deliver = self.deliver
        Task {
            let outcome = await deliver(request) { progress in onMainLoop { [weak self] in self?.show(progress) } }
            onMainLoop { [weak self] in self?.finish(outcome) }
        }
    }

    private func show(_ progress: Feedback.Progress) {
        guard isSending else { return }
        switch progress {
        case .packing: stepText = FeedbackText.step(1, of: Feedback.progressSteps, FeedbackText.packing)
        case .uploading(let bytes):
            stepText = FeedbackText.step(2, of: Feedback.progressSteps, FeedbackText.uploading(Feedback.sizeText(bytes: bytes)))
        }
        setStatus(stepText, colour: nil)
    }

    func finish(_ outcome: Feedback.Outcome) {
        isSending = false
        if elapsedTimer != 0 { g_source_remove(elapsedTimer); elapsedTimer = 0 }
        AppLog.write(outcome.sentDirectly ? "Feedback sent to the feedback service"
                                          : outcome.zip != nil ? "Feedback handed to Gmail" : "Feedback could not be prepared")
        if outcome.sentDirectly {
            setStatus(FeedbackText.sent + "\n" + FeedbackText.sentDetail, colour: "#2e7d32")
            every(milliseconds: closeDelayMilliseconds) { [weak self] in
                self?.close()
                self?.reset()
                return false
            }
            return
        }
        setLocked(false)
        setStatus(outcome.message, colour: outcome.zip != nil ? "#b26a00" : "#c62828")
    }

    private func setLocked(_ locked: Bool) {
        for widget in [messageView, contactEntry, logsCheck, screenshotCheck, addButton, sendButton, attachmentsList] {
            gtk_widget_set_sensitive(widget, locked ? 0 : 1)
        }
        gtk_widget_set_sensitive(cancelButton, locked ? 0 : 1)
    }

    private func setStatus(_ text: String, colour: String?) {
        let escaped = takeString(g_markup_escape_text(text, -1)) ?? text
        gtk_label_set_markup(gcast(raw(statusLabel)), colour.map { "<span foreground=\"\($0)\">\(escaped)</span>" } ?? escaped)
        setVisible(statusLabel, !text.isEmpty)
    }
}

/// An Open dialog choosing several files (Send Feedback's Add Files…).
func runOpenFilesChooser(parent: Widget) -> [URL] {
    guard let chooser = gtk_file_chooser_native_new("Add Files", gcast(raw(parent)), GTK_FILE_CHOOSER_ACTION_OPEN, "_Add", "_Cancel") else { return [] }
    defer { g_object_unref(UnsafeMutableRawPointer(chooser)) }
    gtk_file_chooser_set_select_multiple(chooser, 1)
    guard gtk_native_dialog_run(gcast(UnsafeMutableRawPointer(chooser))) == GTK_RESPONSE_ACCEPT.rawValue else { return [] }
    var urls: [URL] = []
    var node = gtk_file_chooser_get_filenames(chooser)
    let list = node
    while let current = node {
        if let path = current.pointee.data?.assumingMemoryBound(to: gchar.self) {
            urls.append(URL(fileURLWithPath: String(cString: path)))
            g_free(path)
        }
        node = current.pointee.next
    }
    g_slist_free(list)
    return urls
}
