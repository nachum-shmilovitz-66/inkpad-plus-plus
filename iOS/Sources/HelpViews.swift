import SwiftUI
import UIKit
import UniformTypeIdentifiers

/// Help on iOS (MAC-106): About and Send Feedback, as the Mac's and Linux's. Sending is the shared
/// `Feedback.deliver` (the zip posted to the user's feedback service); when the service can't take
/// it, Gmail opens with the message filled in and the share sheet offers the zip.
@MainActor
final class FeedbackModel: ObservableObject {
    enum Status: Equatable {
        case idle
        case working(String)
        case sent(String)
        case failed(String)
    }

    @Published var message = ""
    @Published var includeLogs = true
    @Published var includeScreenshot = false
    @Published private(set) var attachments = FeedbackAttachments()
    @Published private(set) var status: Status = .idle
    @Published var refusal: String?
    /// The sender's name or email, optional (#1); starts with the one sent last time.
    @Published var contact: String
    let openTabs: Int
    /// Where the contact is remembered; tests use a throwaway store.
    let defaults: UserDefaults
    /// The Machine line (#1): the device's name, read here because only the main actor may.
    var machine = UIDevice.current.name
    let screenshot: Data?
    /// The service; tests replace it. nil sends by email only.
    var upload: ((Data) async -> Bool)? = FeedbackService.uploader()
    /// Gmail and the zip, when the service could not send.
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
    var canSend: Bool { !isSending && !message.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }

    /// A picked file: refused (with the reason shown) when its type or the total size is not allowed.
    func attach(fileAt url: URL) {
        if !attachments.add(fileAt: url) { refusal = attachments.note }
    }

    func remove(_ attachment: FeedbackAttachment) { attachments.remove(attachment.id) }

    func send() async {
        guard canSend else { return }
        // Remembered for next time (an empty field forgets it); the log says only whether there was one.
        Feedback.saveContact(contact, in: defaults)
        AppLog.write("Preparing feedback (logs: \(includeLogs ? "yes" : "no"), screenshot: \(includeScreenshot ? "yes" : "no"), attachments: \(attachments.items.count), contact: \(Feedback.rememberedContact(contact) == nil ? "no" : "yes"))")
        status = .working(FeedbackText.step(1, of: Feedback.progressSteps, FeedbackText.packing))
        let opener = Feedback.Opener(openInChrome: { [openURL] url in DispatchQueue.main.async { openURL(url) } },
                                     reveal: { [shareZip] zip in DispatchQueue.main.async { shareZip(zip) } })
        let outcome = await Feedback.deliver(message: message, includeLogs: includeLogs,
                                             screenshot: includeScreenshot ? screenshot : nil, attachments: attachments.items,
                                             version: UpdateController.currentVersion, openTabs: openTabs, folder: folder,
                                             logDirectory: logDirectory, opener: opener, upload: upload,
                                             contact: contact, machine: machine) { [weak self] progress in
            guard case .uploading(let bytes) = progress else { return }
            let text = FeedbackText.step(2, of: Feedback.progressSteps, FeedbackText.uploading(Feedback.sizeText(bytes: bytes)))
            Task { @MainActor in self?.status = .working(text) }
        }
        AppLog.write(outcome.sentDirectly ? "Feedback sent to the feedback service" : "Feedback handed to email")
        status = outcome.sentDirectly ? .sent(outcome.message) : .failed(outcome.message)
        if outcome.sentDirectly {
            try? await Task.sleep(for: .seconds(1.6))
            onFinish()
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
                    Section { statusView }
                }
            }
            .disabled(model.isSending)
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

    @ViewBuilder private var statusView: some View {
        switch model.status {
        case .idle: EmptyView()
        case .working(let text): HStack { ProgressView(); Text(text) }
        case .sent(let text): Label(text, systemImage: "checkmark.circle.fill").foregroundStyle(.green)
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
