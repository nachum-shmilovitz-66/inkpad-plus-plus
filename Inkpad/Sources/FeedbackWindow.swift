import AppKit

/// What the user chose to send.
struct FeedbackRequest {
    var message: String
    var includeLogs: Bool
    var screenshot: Data?
    var attachments: [FeedbackAttachment]
    /// The sender's name or email, optional (#1): sent as "contact" and remembered for next time.
    var contact: String = ""
    /// "How bad is it?", optional (MAC-116); never remembered.
    var impact: FeedbackImpact?
}

/// The Send Feedback sheet: the message, pasted and dropped attachments (as thumbnails, each with
/// a remove button), and whether to include the logs and the screenshot taken before it opened.
/// MAC-88: Send keeps the sheet open with a status area (step, bar, seconds so far) and the form
/// locked; it closes by itself after a successful send, and shows what happened otherwise.
/// MAC-117: a report that wasn't sent offers "Send by Email Instead", and the reports waiting to be
/// sent are listed with Send Now, Send by Email and Delete.
final class FeedbackWindowController: NSWindowController, NSTextViewDelegate {
    /// Sends a request, reporting its steps; returns what happened.
    typealias Sender = (FeedbackRequest, @escaping (Feedback.Progress) -> Void) async -> Feedback.Outcome

    let messageView = NSTextView()
    let placeholder = NSTextField(labelWithString: FeedbackText.placeholder)
    let strip = NSStackView()
    let stripScroll = NSScrollView()
    let noteLabel = NSTextField(wrappingLabelWithString: "")
    let includeLogsBox = NSButton(checkboxWithTitle: FeedbackText.includeLogs, target: nil, action: nil)
    /// The sender's name or email, optional (#1); starts with the one sent last time.
    let contactField = NSTextField()
    /// "How bad is it?" (MAC-116): one toggle per answer, in FeedbackImpact.allCases order.
    let impactButtons: [NSButton] = FeedbackImpact.allCases.map { NSButton(title: $0.title, target: nil, action: nil) }
    private(set) var impact: FeedbackImpact?
    let includeScreenshotBox = NSButton(checkboxWithTitle: FeedbackText.includeScreenshot, target: nil, action: nil)
    let sendButton = NSButton(title: FeedbackText.send, target: nil, action: nil)
    let cancelButton = NSButton(title: FeedbackText.cancel, target: nil, action: nil)
    let statusArea = NSStackView()
    let statusTitle = NSTextField(wrappingLabelWithString: "")
    let statusBar = NSProgressIndicator()
    let statusDetail = NSTextField(wrappingLabelWithString: "")
    /// "Send by Email Instead" (MAC-117), shown after a send whose outcome offers it.
    let emailButton = NSButton(title: FeedbackText.sendByEmailInstead, target: nil, action: nil)
    var openEmail: (Feedback.Outcome) -> Void = { Feedback.openEmail($0, opener: Feedback.systemOpener) }

    /// The "Waiting to be sent" section (MAC-117): its title and the list; hidden when nothing is kept.
    let waitingSection = NSStackView()
    /// One row per kept report, oldest first.
    let waitingStack = NSStackView()
    private(set) var waitingRows: [(id: String, sendNow: NSButton, email: NSButton, delete: NSButton)] = []
    /// The kept reports the list shows; nil hides the section.
    var outbox: FeedbackOutbox? { didSet { reloadWaiting() } }
    var sendNow: (String) -> Void = { FeedbackRetrier.shared.sendNow($0) }
    var emailKept: (String, FeedbackOutbox) -> Void = {
        Feedback.emailKept($0, outbox: $1, folder: Feedback.folder, opener: Feedback.systemOpener)
    }
    var deleteKept: (String) -> Void = { FeedbackRetrier.shared.delete($0) }
    /// The list was on the sheet, so closing may forget the reports that got too old.
    private var showedWaiting = false

    let screenshot: Data?
    private(set) var attachments = FeedbackAttachments()
    private let sender: Sender
    private var pasteMonitor: Any?

    /// True from Send until the send ends.
    private(set) var isSending = false
    /// The message just kept for later (MAC-117): Send stays off until it changes, so the same
    /// report isn't kept twice under two ids.
    private(set) var keptMessage: String?
    private(set) var phase: Feedback.Progress?
    private(set) var outcome: Feedback.Outcome?
    private var timer: Timer?
    private var started = Date()
    /// How long the success state shows before the sheet closes itself.
    var closeDelay: TimeInterval = 1.6
    /// The clock the seconds line reads (tests set it).
    var now: () -> Date = Date.init
    /// Called once a send ends (tests wait on it).
    var onFinish: ((Feedback.Outcome) -> Void)?

    init(screenshot: Data?, sendsDirectly: Bool, contact: String = "", sender: @escaping Sender) {
        self.screenshot = screenshot
        contactField.stringValue = contact
        self.sender = sender
        let window = NSWindow(contentRect: NSRect(x: 0, y: 0, width: 500, height: 420),
                              styleMask: [.titled], backing: .buffered, defer: true)
        window.title = FeedbackText.title
        window.isReleasedWhenClosed = false
        super.init(window: window)
        build(sendsDirectly: sendsDirectly)
        update()
    }

    required init?(coder: NSCoder) { fatalError("not used") }

    deinit {
        stopPasteMonitor()
        timer?.invalidate()
    }

    // MARK: - Layout

    private func build(sendsDirectly: Bool) {
        let content = FeedbackDropView()
        content.onDrop = { [weak self] urls in self?.addFiles(urls) }
        window?.contentView = content

        let title = NSTextField(labelWithString: FeedbackText.title)
        title.font = .boldSystemFont(ofSize: 15)
        let intro = NSTextField(wrappingLabelWithString: FeedbackText.intro)

        messageView.isRichText = false
        messageView.allowsUndo = true
        messageView.font = .systemFont(ofSize: NSFont.systemFontSize)
        messageView.isAutomaticQuoteSubstitutionEnabled = false
        messageView.delegate = self
        messageView.isVerticallyResizable = true
        messageView.autoresizingMask = [.width]
        messageView.textContainer?.widthTracksTextView = true
        let messageScroll = NSScrollView()
        messageScroll.documentView = messageView
        messageScroll.hasVerticalScroller = true
        messageScroll.borderType = .bezelBorder
        messageScroll.heightAnchor.constraint(equalToConstant: 150).isActive = true
        placeholder.textColor = .placeholderTextColor
        placeholder.translatesAutoresizingMaskIntoConstraints = false
        messageScroll.addSubview(placeholder)
        NSLayoutConstraint.activate([
            placeholder.leadingAnchor.constraint(equalTo: messageScroll.leadingAnchor, constant: 8),
            placeholder.topAnchor.constraint(equalTo: messageScroll.topAnchor, constant: 4),
        ])

        let hint = NSTextField(wrappingLabelWithString: FeedbackText.hint)
        hint.textColor = .secondaryLabelColor
        hint.font = .systemFont(ofSize: NSFont.smallSystemFontSize)

        strip.orientation = .horizontal
        strip.spacing = 8
        strip.alignment = .top
        let stripHolder = FlippedView()
        strip.translatesAutoresizingMaskIntoConstraints = false
        stripHolder.addSubview(strip)
        NSLayoutConstraint.activate([
            strip.leadingAnchor.constraint(equalTo: stripHolder.leadingAnchor),
            strip.topAnchor.constraint(equalTo: stripHolder.topAnchor),
            strip.bottomAnchor.constraint(equalTo: stripHolder.bottomAnchor),
            strip.trailingAnchor.constraint(equalTo: stripHolder.trailingAnchor),
        ])
        stripHolder.translatesAutoresizingMaskIntoConstraints = false
        stripScroll.documentView = stripHolder
        stripScroll.hasHorizontalScroller = true
        stripScroll.drawsBackground = false
        stripScroll.heightAnchor.constraint(equalToConstant: 104).isActive = true
        stripHolder.topAnchor.constraint(equalTo: stripScroll.contentView.topAnchor).isActive = true
        stripHolder.leadingAnchor.constraint(equalTo: stripScroll.contentView.leadingAnchor).isActive = true

        noteLabel.textColor = .systemRed
        noteLabel.font = .systemFont(ofSize: NSFont.smallSystemFontSize)

        contactField.placeholderString = FeedbackText.contact
        contactField.setAccessibilityLabel(FeedbackText.contact)
        let contactHint = NSTextField(wrappingLabelWithString: FeedbackText.contactHint)
        contactHint.textColor = .secondaryLabelColor
        contactHint.font = .systemFont(ofSize: NSFont.smallSystemFontSize)

        let impactLabel = NSTextField(labelWithString: FeedbackText.impact)
        for button in impactButtons {
            button.setButtonType(.pushOnPushOff)
            button.bezelStyle = .push
            button.state = .off
            button.target = self
            button.action = #selector(impactClicked(_:))
        }
        let impactRow = NSStackView(views: impactButtons)
        impactRow.orientation = .horizontal
        impactRow.spacing = 8
        impactRow.setAccessibilityLabel(FeedbackText.impact)

        includeLogsBox.state = .on
        includeScreenshotBox.state = screenshot == nil ? .off : .on
        includeScreenshotBox.isEnabled = screenshot != nil

        let how = NSTextField(wrappingLabelWithString: FeedbackText.how(sendsDirectly: sendsDirectly))
        how.textColor = .secondaryLabelColor
        how.font = .systemFont(ofSize: NSFont.smallSystemFontSize)

        cancelButton.target = self
        cancelButton.action = #selector(cancel(_:))
        cancelButton.keyEquivalent = "\u{1b}"
        sendButton.target = self
        sendButton.action = #selector(send(_:))
        sendButton.keyEquivalent = "\r"
        let buttons = NSStackView(views: [NSView(), cancelButton, sendButton])
        buttons.orientation = .horizontal
        buttons.setHuggingPriority(.defaultLow, for: .horizontal)

        statusTitle.font = .boldSystemFont(ofSize: NSFont.systemFontSize)
        statusBar.style = .bar
        statusBar.minValue = 0
        statusBar.maxValue = Double(Feedback.progressSteps)
        statusBar.isIndeterminate = false
        statusDetail.textColor = .secondaryLabelColor
        statusDetail.font = .systemFont(ofSize: NSFont.smallSystemFontSize)
        statusArea.orientation = .vertical
        statusArea.alignment = .leading
        statusArea.spacing = 6
        for view in [statusTitle, statusBar, statusDetail] { statusArea.addArrangedSubview(view) }
        for view in [statusTitle, statusBar, statusDetail] {
            view.widthAnchor.constraint(equalTo: statusArea.widthAnchor).isActive = true
        }
        statusArea.isHidden = true

        emailButton.target = self
        emailButton.action = #selector(sendByEmailInstead(_:))
        emailButton.isHidden = true
        buildWaitingSection()

        let stack = NSStackView(views: [title, intro, messageScroll, impactLabel, impactRow, hint, stripScroll, noteLabel,
                                        contactField, contactHint, includeLogsBox, includeScreenshotBox, how,
                                        waitingSection, statusArea, emailButton, buttons])
        stack.orientation = .vertical
        stack.alignment = .leading
        stack.spacing = 10
        stack.edgeInsets = NSEdgeInsets(top: 20, left: 20, bottom: 20, right: 20)
        stack.translatesAutoresizingMaskIntoConstraints = false
        content.addSubview(stack)
        NSLayoutConstraint.activate([
            stack.leadingAnchor.constraint(equalTo: content.leadingAnchor),
            stack.trailingAnchor.constraint(equalTo: content.trailingAnchor),
            stack.topAnchor.constraint(equalTo: content.topAnchor),
            stack.bottomAnchor.constraint(equalTo: content.bottomAnchor),
            content.widthAnchor.constraint(equalToConstant: 500),
        ])
        for view in [intro, messageScroll, hint, stripScroll, noteLabel, contactField, contactHint, how, waitingSection,
                     statusArea, buttons] {
            view.widthAnchor.constraint(equalTo: stack.widthAnchor, constant: -40).isActive = true
        }
    }

    /// The title over the rows, which scroll once they pass 160 points (the sheet must fit the screen).
    private func buildWaitingSection() {
        let title = NSTextField(labelWithString: FeedbackText.waitingTitle)
        title.font = .boldSystemFont(ofSize: NSFont.systemFontSize)
        waitingStack.orientation = .vertical
        waitingStack.alignment = .leading
        waitingStack.spacing = 8
        let holder = FlippedView()
        waitingStack.translatesAutoresizingMaskIntoConstraints = false
        holder.addSubview(waitingStack)
        holder.translatesAutoresizingMaskIntoConstraints = false
        let scroll = NSScrollView()
        scroll.documentView = holder
        scroll.hasVerticalScroller = true
        scroll.autohidesScrollers = true
        scroll.drawsBackground = false
        // Above the window's "stay put" priority (500), so the sheet grows; below the labels' own (750).
        let fits = scroll.heightAnchor.constraint(equalTo: holder.heightAnchor)
        fits.priority = NSLayoutConstraint.Priority(600)
        NSLayoutConstraint.activate([
            waitingStack.leadingAnchor.constraint(equalTo: holder.leadingAnchor),
            waitingStack.trailingAnchor.constraint(equalTo: holder.trailingAnchor),
            waitingStack.topAnchor.constraint(equalTo: holder.topAnchor),
            waitingStack.bottomAnchor.constraint(equalTo: holder.bottomAnchor),
            holder.topAnchor.constraint(equalTo: scroll.contentView.topAnchor),
            holder.leadingAnchor.constraint(equalTo: scroll.contentView.leadingAnchor),
            holder.widthAnchor.constraint(equalTo: scroll.contentView.widthAnchor),
            scroll.heightAnchor.constraint(lessThanOrEqualToConstant: 160),
            fits,
        ])
        waitingSection.orientation = .vertical
        waitingSection.alignment = .leading
        waitingSection.spacing = 6
        for view in [title, scroll] { waitingSection.addArrangedSubview(view) }
        scroll.widthAnchor.constraint(equalTo: waitingSection.widthAnchor).isActive = true
        waitingSection.isHidden = true
    }

    // MARK: - Waiting to be sent (MAC-117)

    /// Lists the kept reports again.
    func reloadWaiting() {
        let items = outbox?.items() ?? []
        let changed = !items.isEmpty || !waitingSection.isHidden
        waitingStack.arrangedSubviews.forEach { $0.removeFromSuperview() }
        waitingRows = []
        for item in items { addWaitingRow(item) }
        waitingSection.isHidden = items.isEmpty
        if !items.isEmpty { showedWaiting = true }
        // The window grows by itself but never shrinks, so size it to the content.
        if changed, let window, let content = window.contentView {
            content.layoutSubtreeIfNeeded()
            window.setContentSize(NSSize(width: 500, height: content.fittingSize.height))
        }
    }

    private func addWaitingRow(_ item: FeedbackOutbox.Item) {
        let label = NSTextField(wrappingLabelWithString: FeedbackText.waitingLine(item))
        let send = rowButton(FeedbackText.sendNow, #selector(sendNowClicked(_:)), id: item.id)
        let email = rowButton(FeedbackText.sendByEmail, #selector(emailKeptClicked(_:)), id: item.id)
        let delete = rowButton(FeedbackText.delete, #selector(deleteClicked(_:)), id: item.id)
        let buttons = NSStackView(views: [send, email, delete])
        buttons.orientation = .horizontal
        buttons.spacing = 8
        let row = NSStackView(views: [label, buttons])
        row.orientation = .vertical
        row.alignment = .leading
        row.spacing = 4
        waitingStack.addArrangedSubview(row)
        row.widthAnchor.constraint(equalTo: waitingStack.widthAnchor).isActive = true
        label.widthAnchor.constraint(equalTo: row.widthAnchor).isActive = true
        waitingRows.append((item.id, send, email, delete))
    }

    private func rowButton(_ title: String, _ action: Selector, id: String) -> NSButton {
        let button = NSButton(title: title, target: self, action: action)
        button.controlSize = .small
        button.font = .systemFont(ofSize: NSFont.smallSystemFontSize)
        button.identifier = NSUserInterfaceItemIdentifier(id)
        return button
    }

    @objc private func sendNowClicked(_ sender: NSButton) {
        guard let id = sender.identifier?.rawValue else { return }
        sendNow(id)
        reloadWaiting()
    }

    @objc private func emailKeptClicked(_ sender: NSButton) {
        guard let id = sender.identifier?.rawValue, let outbox else { return }
        emailKept(id, outbox)
        reloadWaiting()
    }

    @objc private func deleteClicked(_ sender: NSButton) {
        guard let id = sender.identifier?.rawValue else { return }
        deleteKept(id)
        reloadWaiting()
    }

    @objc private func sendByEmailInstead(_ sender: Any?) {
        guard let outcome, outcome.offersEmail else { return }
        openEmail(outcome)
    }

    // MARK: - State

    /// Send waits for a message; the thumbnails and the note follow the attachments.
    func update() {
        placeholder.isHidden = !messageView.string.isEmpty
        sendButton.isEnabled = !isSending && !messageView.string.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
            && messageView.string != keptMessage
        strip.arrangedSubviews.forEach { $0.removeFromSuperview() }
        for a in attachments.items { strip.addArrangedSubview(thumbnail(a)) }
        stripScroll.isHidden = attachments.items.isEmpty
        noteLabel.stringValue = attachments.note ?? ""
        noteLabel.isHidden = attachments.note == nil
    }

    func textDidChange(_ notification: Notification) { update() }

    /// A thumbnail: the image decoded small (a document icon when it is text or not a real image),
    /// a remove button, and the name.
    private func thumbnail(_ a: FeedbackAttachment) -> NSView {
        let imageView = NSImageView()
        imageView.imageScaling = .scaleProportionallyUpOrDown
        imageView.image = Self.thumbnailImage(a) ?? NSImage(systemSymbolName: "doc.text", accessibilityDescription: a.name)
        imageView.widthAnchor.constraint(equalToConstant: 96).isActive = true
        imageView.heightAnchor.constraint(equalToConstant: 60).isActive = true
        let remove = NSButton(image: NSImage(systemSymbolName: "xmark.circle.fill", accessibilityDescription: FeedbackText.remove)!,
                              target: self, action: #selector(removeAttachment(_:)))
        remove.isBordered = false
        remove.toolTip = FeedbackText.remove
        remove.identifier = NSUserInterfaceItemIdentifier(a.id.uuidString)
        let name = NSTextField(labelWithString: a.name)
        name.font = .systemFont(ofSize: NSFont.smallSystemFontSize)
        name.lineBreakMode = .byTruncatingMiddle
        name.widthAnchor.constraint(equalToConstant: 96).isActive = true
        let top = NSStackView(views: [imageView, remove])
        top.alignment = .top
        top.spacing = 0
        let cell = NSStackView(views: [top, name])
        cell.orientation = .vertical
        cell.spacing = 4
        cell.identifier = NSUserInterfaceItemIdentifier(a.id.uuidString)
        return cell
    }

    /// The attachment's image scaled to about 200 px wide, or nil when it isn't a real image.
    static func thumbnailImage(_ a: FeedbackAttachment) -> NSImage? {
        guard a.isImage, let rep = NSBitmapImageRep(data: a.data), rep.pixelsWide > 0, rep.pixelsHigh > 0 else { return nil }
        let width = min(200, CGFloat(rep.pixelsWide))
        let size = NSSize(width: width, height: width * CGFloat(rep.pixelsHigh) / CGFloat(rep.pixelsWide))
        let image = NSImage(size: size)
        image.lockFocus()
        rep.draw(in: NSRect(origin: .zero, size: size))
        image.unlockFocus()
        return image
    }

    // MARK: - Attachments

    func addFiles(_ urls: [URL]) {
        guard !isSending else { return }
        for url in urls { attachments.add(fileAt: url) }
        update()
    }

    /// ⌘V: the pasteboard's image becomes an attachment; text is left to the message.
    @discardableResult func paste(from pasteboard: NSPasteboard) -> Bool {
        guard !isSending, let png = Self.pastedImage(pasteboard) else { return false }
        attachments.addPastedImage(png)
        update()
        return true
    }

    @objc func removeAttachment(_ sender: NSButton) {
        guard !isSending, let id = sender.identifier.flatMap({ UUID(uuidString: $0.rawValue) }) else { return }
        attachments.remove(id)
        update()
    }

    /// The pasteboard's image as PNG, unless it holds text (which goes in the message).
    static func pastedImage(_ pasteboard: NSPasteboard) -> Data? {
        guard pasteboard.string(forType: .string) == nil, let image = NSImage(pasteboard: pasteboard),
              let tiff = image.tiffRepresentation, let rep = NSBitmapImageRep(data: tiff) else { return nil }
        return rep.representation(using: .png, properties: [:])
    }

    // MARK: - Showing and closing

    /// Opens as a sheet on `parent` (a window of its own without one), with ⌘V watched for images.
    func present(on parent: NSWindow?) {
        guard let window else { return }
        reloadWaiting()
        startPasteMonitor()
        if let parent {
            parent.beginSheet(window)
        } else {
            window.center()
            showWindow(nil)
        }
        window.makeFirstResponder(messageView)
    }

    /// Ends the sheet (or hides the window) without sending.
    override func close() {
        stopPasteMonitor()
        stopTimer()
        if showedWaiting {  // too old and now seen (MAC-117)
            showedWaiting = false
            outbox?.forgetExpired()
        }
        guard let window else { return }
        if let parent = window.sheetParent { parent.endSheet(window) } else { window.orderOut(nil) }
    }

    @objc func send(_ sender: Any?) {
        guard sendButton.isEnabled, !isSending else { return }
        let request = FeedbackRequest(message: messageView.string, includeLogs: includeLogsBox.state == .on,
                                      screenshot: includeScreenshotBox.state == .on ? screenshot : nil,
                                      attachments: attachments.items, contact: contactField.stringValue, impact: impact)
        outcome = nil
        emailButton.isHidden = true
        setSending(true)
        started = now()
        show(.packing)
        startTimer()
        let send = self.sender
        Task { @MainActor [weak self] in
            // The zip is written off the main thread (Feedback.deliver is not main-actor bound),
            // so the seconds keep ticking; steps come back to the main thread.
            let outcome = await send(request) { step in DispatchQueue.main.async { self?.show(step) } }
            self?.finish(outcome)
        }
    }

    /// A click on a "How bad is it?" button: picks it, or clears it when it was already chosen.
    @objc func impactClicked(_ sender: NSButton) {
        guard !isSending, let index = impactButtons.firstIndex(of: sender) else { return }
        impact = FeedbackImpact.choice(after: FeedbackImpact.allCases[index], current: impact)
        for (button, answer) in zip(impactButtons, FeedbackImpact.allCases) { button.state = answer == impact ? .on : .off }
    }

    @objc func cancel(_ sender: Any?) {
        guard !isSending else { return }
        close()
    }

    // MARK: - Sending status (MAC-88)

    /// Locks the form while sending (nothing typed or attached is lost: it only stays read-only).
    private func setSending(_ sending: Bool) {
        isSending = sending
        messageView.isEditable = !sending
        contactField.isEnabled = !sending
        impactButtons.forEach { $0.isEnabled = !sending }
        includeLogsBox.isEnabled = !sending
        includeScreenshotBox.isEnabled = !sending && screenshot != nil
        cancelButton.isEnabled = !sending
        sendButton.title = sending ? FeedbackText.sending : FeedbackText.send
        update()
    }

    /// Shows a step: its title, the bar (one of two while packing, moving while uploading), the seconds.
    func show(_ step: Feedback.Progress) {
        guard isSending else { return }
        phase = step
        statusArea.isHidden = false
        statusBar.isHidden = false
        statusDetail.isHidden = false
        statusTitle.textColor = .labelColor
        switch step {
        case .packing:
            statusTitle.stringValue = FeedbackText.step(1, of: Feedback.progressSteps, FeedbackText.packing)
            statusBar.stopAnimation(nil)
            statusBar.isIndeterminate = false
            statusBar.doubleValue = 1
        case .uploading(let bytes):
            statusTitle.stringValue = FeedbackText.step(2, of: Feedback.progressSteps,
                                                        FeedbackText.uploading(Feedback.sizeText(bytes: bytes)))
            statusBar.isIndeterminate = true  // the POST reports no progress
            statusBar.startAnimation(nil)
        }
        refreshElapsed()
    }

    /// The seconds line: "3 s" while packing; while uploading, a note that a minute is normal.
    func refreshElapsed() {
        let seconds = max(0, Int(now().timeIntervalSince(started)))
        if case .uploading = phase {
            statusDetail.stringValue = FeedbackText.elapsed(seconds)
        } else {
            statusDetail.stringValue = FeedbackText.elapsedShort(seconds)
        }
    }

    /// Success: a green "Sent", a full bar, then the sheet closes by itself. Otherwise the bar goes,
    /// the message shows in amber (kept for later, refused, Gmail) or the error in red, the form
    /// unlocks, and email is offered when the outcome allows it (MAC-117).
    func finish(_ result: Feedback.Outcome) {
        stopTimer()
        outcome = result
        statusBar.stopAnimation(nil)
        statusArea.isHidden = false
        emailButton.isHidden = !result.offersEmail
        if result.sentDirectly {
            statusTitle.stringValue = FeedbackText.sent
            statusTitle.textColor = .systemGreen
            statusBar.isIndeterminate = false
            statusBar.doubleValue = statusBar.maxValue
            statusBar.isHidden = false
            statusDetail.stringValue = FeedbackText.sentDetail
            statusDetail.isHidden = false
            DispatchQueue.main.asyncAfter(deadline: .now() + closeDelay) { [weak self] in self?.close() }
            isSending = false
        } else {
            statusTitle.stringValue = result.message
            statusTitle.textColor = result.kind == .failed ? .systemRed : .systemOrange
            keptMessage = result.kind == .kept ? messageView.string : nil
            statusBar.isHidden = true
            statusDetail.isHidden = true
            setSending(false)
            reloadWaiting()
        }
        phase = nil
        onFinish?(result)
    }

    private func startTimer() {
        stopTimer()
        let timer = Timer(timeInterval: 1, repeats: true) { [weak self] _ in self?.refreshElapsed() }
        RunLoop.main.add(timer, forMode: .common)
        self.timer = timer
    }

    private func stopTimer() {
        timer?.invalidate()
        timer = nil
    }

    var isTimerRunning: Bool { timer?.isValid == true }

    private func startPasteMonitor() {
        guard pasteMonitor == nil else { return }
        pasteMonitor = NSEvent.addLocalMonitorForEvents(matching: .keyDown) { [weak self] event in
            guard let self, event.window === self.window,
                  event.modifierFlags.intersection(.deviceIndependentFlagsMask) == .command,
                  event.charactersIgnoringModifiers == "v" || event.keyCode == 9,  // 9: V on any layout
                  self.paste(from: .general) else { return event }
            return nil
        }
    }

    private func stopPasteMonitor() {
        if let pasteMonitor { NSEvent.removeMonitor(pasteMonitor) }
        pasteMonitor = nil
    }

    /// The window as a PNG, with its title bar, taken before the sheet covers it.
    static func screenshot(of window: NSWindow?) -> Data? {
        guard let view = window?.contentView?.superview ?? window?.contentView, view.bounds.width > 0,
              let rep = view.bitmapImageRepForCachingDisplay(in: view.bounds) else { return nil }
        view.cacheDisplay(in: view.bounds, to: rep)
        return rep.representation(using: .png, properties: [:])
    }
}

/// The sheet's content view: takes dropped files.
final class FeedbackDropView: NSView {
    var onDrop: (([URL]) -> Void)?

    override init(frame: NSRect) {
        super.init(frame: frame)
        registerForDraggedTypes([.fileURL])
    }

    required init?(coder: NSCoder) { fatalError("not used") }

    override func draggingEntered(_ sender: NSDraggingInfo) -> NSDragOperation { .copy }

    override func performDragOperation(_ sender: NSDraggingInfo) -> Bool {
        let urls = sender.draggingPasteboard.readObjects(forClasses: [NSURL.self],
                                                         options: [.urlReadingFileURLsOnly: true]) as? [URL] ?? []
        guard !urls.isEmpty else { return false }
        onDrop?(urls)
        return true
    }
}

private final class FlippedView: NSView {
    override var isFlipped: Bool { true }
}
