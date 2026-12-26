import SwiftUI
import UIKit
import UniformTypeIdentifiers

/// Help on iOS (MAC-106): About and Send Feedback, as the Mac's and Linux's. Sending is the shared
/// `Feedback.deliver` (the zip posted to the user's feedback service). A report that can't be sent now is
/// kept and goes later (MAC-117); nothing opens by itself: "Send by Email Instead" opens Gmail with the
/// message filled in and the share sheet offers the zip.
@MainActor
final class FeedbackModel: ObservableObject {
    enum Status: Equatable {
        case idle
        case working(String)
        case sent(String)
        /// Saved to go later (MAC-117): not an error.
        case kept(String)
        case failed(String)
    }

    @Published var message = ""
    @Published var includeLogs = true
    @Published var includeScreenshot = false
    @Published private(set) var attachments = FeedbackAttachments()
    @Published private(set) var status: Status = .idle
    /// What the last Send did (MAC-117): "Send by Email Instead" comes from it.
    @Published private(set) var outcome: Feedback.Outcome?
    /// The kept reports, for the "Waiting to be sent" list (MAC-117).
    @Published private(set) var waiting: [FeedbackOutbox.Item] = []
    @Published var refusal: String?
    /// The sender's name or email, optional (#1); starts with the one sent last time.
    @Published var contact: String
    /// "How bad is it?", optional (MAC-116); never remembered.
    @Published private(set) var impact: FeedbackImpact?
    let openTabs: Int
    /// Where the contact is remembered; tests use a throwaway store.
    let defaults: UserDefaults
    /// The Machine line (#1): the device's name, read here because only the main actor may.
    var machine = UIDevice.current.name
    let screenshot: Data?
    /// The service; tests replace it. nil sends by email only.
    var upload: ((Data) async -> FeedbackAnswer)? = FeedbackService.uploader()
    /// Where unsent reports are kept, and what sends them later (MAC-117); tests use their own.
    var outbox: FeedbackOutbox? = FeedbackOutbox.shared
    var retrier: FeedbackRetrier? = AppEnvironment.isRunningTests ? nil : .shared
    /// Gmail and the zip, for sending by email.
    var openURL: (URL) -> Void = { UIApplication.shared.open($0) }
    var shareZip: (URL) -> Void = { _ in }
    var folder = Feedback.folder
    var logDirectory = AppLog.shared.directory
    var onFinish: () -> Void = {}

    init(openTabs: Int, screenshot: Data?, defaults: UserDefaults = AppEnvironment.defaults) {
        self.openTabs = openTabs
        self.screenshot = screenshot
        self.defaults = defaults
        contact = Feedback.savedContact(in: defaults)
    }

    var isSending: Bool { if case .working = status { return true }; return false }
    /// The message just kept for later (MAC-117): Send stays off until it changes, so the same
    /// report isn't kept twice under two ids.
    @Published private(set) var keptMessage: String?
    var canSend: Bool { !isSending && !message.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && message != keptMessage }

    /// A picked file: refused (with the reason shown) when its type or the total size is not allowed.
    func attach(fileAt url: URL) {
        if !attachments.add(fileAt: url) { refusal = attachments.note }
    }

    func remove(_ attachment: FeedbackAttachment) { attachments.remove(attachment.id) }

    /// A tap on a "How bad is it?" button: picks it, or clears it when it was already chosen.
    func tapImpact(_ answer: FeedbackImpact) {
        guard !isSending else { return }
        impact = FeedbackImpact.choice(after: answer, current: impact)
    }

    func send() async {
        guard canSend else { return }
        // Remembered for next time (an empty field forgets it); the log says only whether there was one.
        Feedback.saveContact(contact, in: defaults)
        AppLog.write("Preparing feedback (logs: \(includeLogs ? "yes" : "no"), screenshot: \(includeScreenshot ? "yes" : "no"), attachments: \(attachments.items.count), contact: \(Feedback.rememberedContact(contact) == nil ? "no" : "yes"), impact: \(impact?.rawValue ?? "none"))")
        outcome = nil
        status = .working(FeedbackText.step(1, of: Feedback.progressSteps, FeedbackText.packing))
        let outcome = await Feedback.deliver(message: message, includeLogs: includeLogs,
                                             screenshot: includeScreenshot ? screenshot : nil, attachments: attachments.items,
                                             version: UpdateController.currentVersion, openTabs: openTabs, folder: folder,
                                             logDirectory: logDirectory, opener: opener, upload: upload,
                                             outbox: outbox, contact: contact, machine: machine, impact: impact) { [weak self] progress in
            guard case .uploading(let bytes) = progress else { return }
            let text = FeedbackText.step(2, of: Feedback.progressSteps, FeedbackText.uploading(Feedback.sizeText(bytes: bytes)))
            Task { @MainActor in self?.status = .working(text) }
        }
        self.outcome = outcome
        keptMessage = outcome.kind == .kept ? message : nil
        switch outcome.kind {
        case .sent:
            AppLog.write("Feedback sent to the feedback service")
            if let zip = outcome.zip { try? FileManager.default.removeItem(at: zip) }  // logs and screenshots don't stay behind
            status = .sent(outcome.message)
            try? await Task.sleep(for: .seconds(1.6))
            onFinish()
        case .kept:
            status = .kept(outcome.message)
            retrier?.didKeep()
            reloadWaiting()
        case .emailed:
            AppLog.write("Feedback handed to email")
            status = .failed(outcome.message)
        case .refused, .notKept, .failed:
            AppLog.write("Feedback not sent")
            status = .failed(outcome.message)
        }
    }

    /// Gmail in the browser and the share sheet for the zip; both hop to the main queue.
    private var opener: Feedback.Opener {
        Feedback.Opener(openInChrome: { [openURL] url in DispatchQueue.main.async { openURL(url) } },
                        reveal: { [shareZip] zip in DispatchQueue.main.async { shareZip(zip) } })
    }

    func sendByEmailInstead() {
        guard let outcome else { return }
        Feedback.openEmail(outcome, opener: opener)
    }

    // MARK: Waiting to be sent (MAC-117)

    func reloadWaiting() { waiting = outbox?.items() ?? [] }

    /// The form is on screen: the list follows what the retrier does.
    func formOpened() {
        retrier?.onChange = { [weak self] in MainActor.assumeIsolated { self?.reloadWaiting() } }
        reloadWaiting()
    }

    /// Reports that got too old have now been shown, so they are deleted.
    func formClosed() {
        retrier?.onChange = {}
        outbox?.forgetExpired()
    }

    /// Tries a kept report now. Without a retrier (tests) it is tried once here; the task is returned
    /// so a test can wait for it.
    @discardableResult func sendNow(_ id: String) -> Task<Void, Never>? {
        if let retrier {
            retrier.sendNow(id)
            reloadWaiting()
            return nil
        }
        guard let upload, let outbox, let request = outbox.requestForSending(id) else { return nil }
        return Task {
            outbox.record(await upload(request), for: id)
            reloadWaiting()
        }
    }

    func emailKept(_ id: String) {
        guard let outbox else { return }
        Feedback.emailKept(id, outbox: outbox, folder: folder, opener: opener)
    }

    func deleteKept(_ id: String) {
        if let retrier { retrier.delete(id) } else { outbox?.remove(id) }
        reloadWaiting()
    }
}

/// "How bad is it?": the answers side by side, each on one line; under each other when large text
/// leaves no room for that.
struct FeedbackImpactRow: View {
    let chosen: FeedbackImpact?
    let tap: (FeedbackImpact) -> Void

    var body: some View {
        ViewThatFits(in: .horizontal) {
            HStack(spacing: 6) { answers }
            VStack(alignment: .leading, spacing: 8) { answers }
        }
    }

    private var answers: some View {
        ForEach(FeedbackImpact.allCases, id: \.self) { answer in
            Button { tap(answer) } label: { Text(answer.title).font(.subheadline).lineLimit(1).fixedSize() }
                .buttonStyle(.bordered)
                .tint(chosen == answer ? .accentColor : .secondary)
                .fontWeight(chosen == answer ? .semibold : .regular)
                .accessibilityAddTraits(chosen == answer ? .isSelected : [])
        }
    }
}

struct FeedbackView: View {
    @ObservedObject var model: FeedbackModel
    @State private var importing = false
    var cancel: () -> Void

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    Text(FeedbackText.intro).font(.callout).foregroundStyle(.secondary)
                    TextEditor(text: $model.message)
                        .frame(minHeight: 140)
                        .overlay(alignment: .topLeading) {
                            if model.message.isEmpty {
                                Text(FeedbackText.placeholder).foregroundStyle(.tertiary).padding(.top, 8).padding(.leading, 5)
                                    .allowsHitTesting(false)
                            }
                        }
                }
                Section(FeedbackText.impact) {
                    FeedbackImpactRow(chosen: model.impact) { model.tapImpact($0) }
                        .disabled(model.isSending)
                }
                Section {
                    TextField(FeedbackText.contact, text: $model.contact)
                        .textContentType(.emailAddress)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                } footer: {
                    Text(FeedbackText.contactHint)
                }
                Section {
                    Toggle(FeedbackText.includeLogs, isOn: $model.includeLogs)
                    if model.screenshot != nil {
                        Toggle("Include a screenshot of \(AppName.display)", isOn: $model.includeScreenshot)
                    }
                }
                Section("Attachments") {
                    ForEach(model.attachments.items) { item in
                        HStack {
                            Image(systemName: item.isImage ? "photo" : "doc.text")
                            Text(item.name).lineLimit(1)
                            Spacer()
                            Text(Feedback.sizeText(bytes: item.data.count)).foregroundStyle(.secondary).font(.footnote)
                        }
                        .swipeActions { Button(FeedbackText.remove, role: .destructive) { model.remove(item) } }
                    }
                    Button("Add Images or Text Files…") { importing = true }
                }
                if model.status != .idle {
                    Section {
                        statusView
                        if model.outcome?.offersEmail == true {
                            Button(FeedbackText.sendByEmailInstead) { model.sendByEmailInstead() }
                        }
                    }
                }
                if !model.waiting.isEmpty {
                    Section(FeedbackText.waitingTitle) {
                        ForEach(model.waiting) { item in waitingRow(item) }
                    }
                }
            }
            .disabled(model.isSending)
            .onAppear { model.formOpened() }
            .onDisappear { model.formClosed() }
            .navigationTitle(FeedbackText.title)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button(FeedbackText.cancel, action: cancel).disabled(model.isSending) }
                ToolbarItem(placement: .confirmationAction) {
                    Button(FeedbackText.send) { Task { await model.send() } }.disabled(!model.canSend)
                }
            }
            .fileImporter(isPresented: $importing, allowedContentTypes: [.image, .plainText, .json, .xml, .commaSeparatedText, .log],
                          allowsMultipleSelection: true) { result in
                guard case .success(let urls) = result else { return }
                for url in urls {
                    let scoped = url.startAccessingSecurityScopedResource()
                    defer { if scoped { url.stopAccessingSecurityScopedResource() } }
                    model.attach(fileAt: url)
                }
            }
            .alert(model.refusal ?? "", isPresented: Binding(get: { model.refusal != nil }, set: { if !$0 { model.refusal = nil } })) {
                Button("OK", role: .cancel) {}
            }
        }
    }

    /// A kept report (MAC-117). Borderless, so each button in the row takes its own taps.
    private func waitingRow(_ item: FeedbackOutbox.Item) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(FeedbackText.waitingLine(item)).font(.callout)
            HStack(spacing: 16) {
                Button(FeedbackText.sendNow) { model.sendNow(item.id) }
                Button(FeedbackText.sendByEmail) { model.emailKept(item.id) }
                Spacer()
                Button(FeedbackText.delete, role: .destructive) { model.deleteKept(item.id) }
            }
            .buttonStyle(.borderless)
            .font(.footnote)
        }
    }

    @ViewBuilder private var statusView: some View {
        switch model.status {
        case .idle: EmptyView()
        case .working(let text): HStack { ProgressView(); Text(text) }
        case .sent(let text): Label(text, systemImage: "checkmark.circle.fill").foregroundStyle(.green)
        case .kept(let text): Label(text, systemImage: "clock").foregroundStyle(.secondary)
        case .failed(let text): Label(text, systemImage: "envelope").foregroundStyle(.orange)
        }
    }
}

/// About Inkpad++: the name, version and author, the licence and where the source is.
struct AboutView: View {
    static let sourceURL = URL(string: "https://github.com/nachum-shmilovitz-66/inkpad-plus-plus")!
    var done: () -> Void

    var body: some View {
        NavigationStack {
            ScrollView { VStack(spacing: 14) {
                if let icon = UIImage(named: "AppIcon") ?? Self.bundleIcon {
                    Image(uiImage: icon).resizable().frame(width: 96, height: 96).clipShape(RoundedRectangle(cornerRadius: 22))
                }
                Text(AppName.display).font(.title.bold())
                Text("Version \(UpdateController.currentVersion)").foregroundStyle(.secondary)
                Text("By Shmilovitz").font(.headline)
                Text("A text and source code editor.").foregroundStyle(.secondary)
                Divider().padding(.horizontal, 40)
                Text("Free software under the GNU General Public License, version 3.")
                    .font(.footnote).multilineTextAlignment(.center).foregroundStyle(.secondary)
                    .fixedSize(horizontal: false, vertical: true)
                Link("Source code", destination: Self.sourceURL).font(.footnote)
            }
            .padding() }
            .toolbar { ToolbarItem(placement: .confirmationAction) { Button("Done", action: done) } }
        }
    }

    static var bundleIcon: UIImage? {
        guard let icons = Bundle.main.infoDictionary?["CFBundleIcons"] as? [String: Any],
              let primary = icons["CFBundlePrimaryIcon"] as? [String: Any],
              let name = (primary["CFBundleIconFiles"] as? [String])?.last else { return nil }
        return UIImage(named: name)
    }
}

extension EditorViewController {
    /// Help › Send Feedback…: the window's picture is taken before the sheet covers it.
    func showFeedback() {
        let model = makeFeedbackModel()
        let host = UIHostingController(rootView: FeedbackView(model: model) { [weak self] in self?.dismiss(animated: true) })
        host.isModalInPresentation = true
        model.onFinish = { [weak self] in self?.dismiss(animated: true) }
        model.shareZip = { [weak host] zip in
            let sheet = UIActivityViewController(activityItems: [zip], applicationActivities: nil)
            sheet.popoverPresentationController?.sourceView = host?.view
            host?.present(sheet, animated: true)
        }
        present(host, animated: true)
    }

    func makeFeedbackModel() -> FeedbackModel {
        var screenshot: Data?
        if let window = view.window {
            let image = UIGraphicsImageRenderer(bounds: window.bounds).image { _ in window.drawHierarchy(in: window.bounds, afterScreenUpdates: false) }
            screenshot = image.pngData()
        }
        return FeedbackModel(openTabs: openDocuments.count, screenshot: screenshot)
    }

    func showAbout() {
        let host = UIHostingController(rootView: AboutView { [weak self] in self?.dismiss(animated: true) })
        if let sheet = host.sheetPresentationController { sheet.detents = [.medium()] }
        present(host, animated: true)
    }

    func makeHelpMenu() -> UIMenu {
        UIMenu(title: "Help", image: UIImage(systemName: "questionmark.circle"), children: [
            menuAction(AppCommand.id("sendFeedback:"), image: "envelope"),
            menuAction(AppCommand.id("orderFrontStandardAboutPanel:"), image: "info.circle"),
        ])
    }
}
