#if canImport(AppKit)
import AppKit
#endif
import Foundation

/// Send Feedback (MAC-84), as RDPilot does it: the user's message, the app and system info, the
/// newest app logs, a screenshot of the main window and the files the user pasted or dropped go
/// into one zip, which is posted to the user's shared feedback service (`FeedbackService`). The
/// service emails it to the feedback inbox, so the user only presses Send. When that can't be
/// done, Gmail's new-message page opens in Chrome, addressed and filled in, and the zip is shown in
/// Finder to drag into the email (a web page can't take attachments from another program).
enum Feedback {
    static let address = "shmilovitz.feedback@gmail.com"
    /// The name the feedback service knows the app by (its APPS list) and the inbox sorts by. It is
    /// always Inkpad++, whatever name this build shows (MAC-66).
    static let appName = AppName.fallback
    /// The newest logs go along, up to this much before compression (Gmail takes up to 25 MB).
    static let maxLogBytes: Int64 = 50 * 1024 * 1024
    /// Gmail's new-message link keeps the message short; the whole message is in the zip.
    static let maxBodyInLink = 1500

    #if os(Linux)
    static let platform = "Linux"
    #elseif os(iOS)
    static let platform = "iOS"
    #else
    static let platform = "macOS"
    #endif

    static func subject(version: String) -> String { "\(appName) feedback (\(version), \(platform))" }

    /// The machine's name for the info block's Machine line (#1): the Mac's name, else the host
    /// name. iOS callers pass UIDevice.current.name, which only the main actor may read.
    static var defaultMachine: String {
        #if canImport(AppKit)
        return Host.current().localizedName ?? ProcessInfo.processInfo.hostName
        #else
        return ProcessInfo.processInfo.hostName
        #endif
    }

    /// One line of at most `max` characters: control characters become spaces, then trimmed.
    static func oneLine(_ text: String?, max: Int = 100) -> String {
        let line = String((text ?? "").map { $0.unicodeScalars.contains(where: { CharacterSet.controlCharacters.contains($0) }) ? " " : $0 })
            .trimmingCharacters(in: .whitespaces)
        return line.count <= max ? line : String(line.prefix(max)).trimmingCharacters(in: .whitespaces)
    }

    /// What is kept and sent of the contact typed in Send Feedback (#1): nil once the field is empty.
    static func rememberedContact(_ typed: String) -> String? {
        let contact = oneLine(typed)
        return contact.isEmpty ? nil : contact
    }

    /// The defaults key the contact is remembered under, filled in next time (#1).
    static let contactKey = "FeedbackContact"

    /// The contact sent last time, or "".
    static func savedContact(in defaults: UserDefaults) -> String { defaults.string(forKey: contactKey) ?? "" }

    /// Remembers the contact typed for a send; an empty field forgets it.
    static func saveContact(_ typed: String, in defaults: UserDefaults) {
        if let contact = rememberedContact(typed) {
            defaults.set(contact, forKey: contactKey)
        } else {
            defaults.removeObject(forKey: contactKey)
        }
    }

    /// The app and system, plus one line of app state; never a file name or other personal data.
    static func info(version: String, openTabs: Int,
                     system: String = ProcessInfo.processInfo.operatingSystemVersionString,
                     machine: String? = defaultMachine) -> String {
        var arch = "x86_64"
        #if arch(arm64)
        arch = "arm64"
        #endif
        #if os(Linux)
        let kind = "Linux, GTK app"
        #elseif os(iOS)
        let kind = "iOS, iPhone and iPad app"
        #else
        let kind = "macOS, Mac app"
        #endif
        // Who sent it (#1): the machine's name, so the inbox can tell reports apart. The app log's
        // startup line passes nil: the log never names the machine.
        var lines = ["Application: \(appName) \(version) (\(kind))", "\(platform) \(system) (\(arch))", "Open tabs: \(openTabs)"]
        if let machine { lines.append("Machine: \(oneLine(machine))") }
        return lines.joined(separator: "\n")
    }

    /// The email's text: the user's message, a line naming the zip, and the app info.
    static func body(message: String, info: String, zipName: String) -> String {
        var text = message.trimmingCharacters(in: .whitespacesAndNewlines)
        if text.count > maxBodyInLink { text = String(text.prefix(maxBodyInLink)) + "… " + FeedbackText.bodyMore }
        return [text, FeedbackText.attached(zipName), "—\n" + info].filter { !$0.isEmpty }.joined(separator: "\n\n")
    }

    /// Gmail's new-message page, addressed and filled in. Values are escaped as RFC 3986: only
    /// A–Z a–z 0–9 - . _ ~ stay (`.urlQueryAllowed` would leave & and = as they are).
    static func gmailLink(to: String, subject: String, body: String) -> URL {
        var allowed = CharacterSet.alphanumerics.intersection(CharacterSet(charactersIn: Unicode.Scalar(0)..<Unicode.Scalar(128)))
        allowed.insert(charactersIn: "-._~")
        func esc(_ s: String) -> String { s.addingPercentEncoding(withAllowedCharacters: allowed) ?? s }
        return URL(string: "https://mail.google.com/mail/?view=cm&fs=1&to=\(esc(to))&su=\(esc(subject))&body=\(esc(body))")!
    }

    /// The zip: message.txt, info.txt, the newest logs (when given a folder), screenshot.png (when
    /// given) and attachments/<name>. Two in the same second get -2, -3, ….
    static func writeZip(folder: URL, now: Date, message: String, info: String, logDirectory: URL?, screenshot: Data?,
                         attachments: [FeedbackAttachment] = []) throws -> URL {
        let fm = FileManager.default
        try fm.createDirectory(at: folder, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.dateFormat = "yyyyMMdd-HHmmss"
        let stamp = f.string(from: now)
        var zip = folder.appendingPathComponent("\(appName)-feedback-\(stamp).zip")
        var n = 2
        while fm.fileExists(atPath: zip.path) {
            zip = folder.appendingPathComponent("\(appName)-feedback-\(stamp)-\(n).zip")
            n += 1
        }
        let stage = fm.temporaryDirectory.appendingPathComponent("inkpad-feedback-\(UUID().uuidString)")
        // Private to the user: on Linux the temporary folder is shared by every account.
        try fm.createDirectory(at: stage, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
        defer { try? fm.removeItem(at: stage) }
        try Data(message.utf8).write(to: stage.appendingPathComponent("message.txt"))
        try Data(info.utf8).write(to: stage.appendingPathComponent("info.txt"))
        if let logDirectory {
            let logs = newestLogs(in: logDirectory, upTo: maxLogBytes)
            if !logs.isEmpty {
                let dest = stage.appendingPathComponent("logs")
                try fm.createDirectory(at: dest, withIntermediateDirectories: true)
                for log in logs { try fm.copyItem(at: log, to: dest.appendingPathComponent(log.lastPathComponent)) }
            }
        }
        if let screenshot { try screenshot.write(to: stage.appendingPathComponent("screenshot.png")) }
        if !attachments.isEmpty {
            let dest = stage.appendingPathComponent("attachments")
            try fm.createDirectory(at: dest, withIntermediateDirectories: true)
            for a in attachments {
                // The name is already a bare file name (FeedbackAttachments); never let one leave the folder.
                let name = FeedbackAttachments.fileName(a.name)
                guard !name.isEmpty else { continue }
                try a.data.write(to: dest.appendingPathComponent(name))
            }
        }
        #if os(Linux) || os(iOS)
        // No ditto on Linux, and zip(1) is not always installed; iOS runs no tools: Inkpad writes the
        // archive itself.
        try ZipArchive.write(folder: stage, to: zip)
        #else
        let ditto = Process()
        ditto.executableURL = URL(fileURLWithPath: "/usr/bin/ditto")
        ditto.arguments = ["-c", "-k", "--norsrc", stage.path, zip.path]
        try ditto.run()
        ditto.waitUntilExit()
        guard ditto.terminationStatus == 0 else { throw CocoaError(.fileWriteUnknown) }
        #endif
        return zip
    }

    /// The folder's logs, newest first, until the next would pass `limit` (the newest always goes).
    static func newestLogs(in directory: URL, upTo limit: Int64) -> [URL] {
        var taken: Int64 = 0
        var out: [URL] = []
        for log in LogFolder.logs(in: directory).reversed() {
            if !out.isEmpty && taken + log.size > limit { break }
            taken += log.size
            out.append(log.url)
        }
        return out
    }

    /// Opens a web page in Chrome (the default browser without it) and shows a file in Finder.
    struct Opener {
        var openInChrome: (URL) -> Void
        var reveal: (URL) -> Void
    }

    /// MAC-88: where a send is, for the sheet's status area.
    enum Progress: Equatable {
        /// Step 1 of 2: writing the zip.
        case packing
        /// Step 2 of 2: posting this many bytes (the request, zip included) to the service.
        case uploading(bytes: Int)
    }

    static let progressSteps = 2

    /// A size as the status line shows it: whole KB under 1 MB (at least 1 KB), one decimal in MB.
    static func sizeText(bytes: Int) -> String {
        let mb = 1024.0 * 1024.0
        if Double(bytes) < mb { return "\(max(1, Int((Double(bytes) / 1024).rounded()))) KB" }
        return String(format: "%.1f MB", locale: Locale(identifier: "en_US_POSIX"), Double(bytes) / mb)
    }

    /// What sending did: the zip, what to tell the user, and whether it went straight to the service.
    struct Outcome: Equatable {
        var zip: URL?
        var message: String
        var sentDirectly: Bool
    }

    /// Writes the zip and posts it to the feedback service. When there is no service (`upload`
    /// nil) or it can't send, opens Gmail and shows the zip instead. Nothing opens when the zip
    /// can't be written.
    @concurrent static func deliver(message: String, includeLogs: Bool, screenshot: Data?, attachments: [FeedbackAttachment] = [],
                        version: String, openTabs: Int, folder: URL, logDirectory: URL, now: Date = Date(),
                        opener: Opener, upload: ((Data) async -> Bool)?, contact: String = "",
                        machine: String = defaultMachine,
                        progress: (Progress) -> Void = { _ in }) async -> Outcome {
        let info = info(version: version, openTabs: openTabs, machine: machine)
        progress(.packing)
        let zip: URL
        do {
            zip = try writeZip(folder: folder, now: now, message: message, info: info,
                               logDirectory: includeLogs ? logDirectory : nil, screenshot: screenshot, attachments: attachments)
        } catch {
            return Outcome(zip: nil, message: FeedbackText.failed(error.localizedDescription), sentDirectly: false)
        }
        let emailBody = body(message: message, info: info, zipName: zip.lastPathComponent)
        if let upload, let data = try? Data(contentsOf: zip) {
            let request = FeedbackService.request(app: appName, subject: subject(version: version), body: emailBody,
                                                  zipName: zip.lastPathComponent, zip: data, contact: contact)
            progress(.uploading(bytes: request.count))
            if await upload(request) {
                return Outcome(zip: zip, message: FeedbackText.sentDirect, sentDirectly: true)
            }
        }
        opener.openInChrome(gmailLink(to: address, subject: subject(version: version), body: emailBody))
        opener.reveal(zip)
        return Outcome(zip: zip, message: FeedbackText.sentByEmail(zip.lastPathComponent), sentDirectly: false)
    }

    #if canImport(AppKit)
    /// Chrome when it's installed, else the default browser; Finder for the zip.
    static let systemOpener = Opener(
        openInChrome: { url in
            DispatchQueue.main.async {
                if let chrome = NSWorkspace.shared.urlForApplication(withBundleIdentifier: "com.google.Chrome") {
                    NSWorkspace.shared.open([url], withApplicationAt: chrome, configuration: NSWorkspace.OpenConfiguration())
                } else {
                    NSWorkspace.shared.open(url)
                }
            }
        },
        reveal: { zip in DispatchQueue.main.async { NSWorkspace.shared.activateFileViewerSelecting([zip]) } })
    #endif

    /// Where the zips are written: the Mac's per-user temporary folder; on Linux, where /tmp is
    /// shared, $XDG_CACHE_HOME/Inkpad++/feedback (MAC-97).
    static var folder: URL {
        #if os(Linux)
        let env = ProcessInfo.processInfo.environment
        let cache = env["XDG_CACHE_HOME"].flatMap { $0.hasPrefix("/") ? URL(fileURLWithPath: $0) : nil }
            ?? FileManager.default.homeDirectoryForCurrentUser.appendingPathComponent(".cache")
        return cache.appendingPathComponent(appName).appendingPathComponent("feedback")
        #else
        return FileManager.default.temporaryDirectory.appendingPathComponent("\(appName) Feedback")
        #endif
    }
}

/// The user's shared feedback service: a Google Apps Script web app owned by the feedback account
/// (its source is in the RDPilot repository, docs/handover/feedback-service/Code.gs). It emails what
/// apps post to it, zip attached, to the feedback inbox, so end users need no account. It accepts
/// only the apps in its APPS list and answers "unknown app" to others; Send then falls back to Gmail.
enum FeedbackService {
    /// The deployed web app (a new deployment version keeps the URL). Empty would make Send open Gmail.
    static let url = "https://script.google.com/macros/s/AKfycbzwa921ah2KDFvdBzhQYT87iOHxBTOag78MmsEsSZISlR6ZHw11bbXC8QJNmLArL_TegQ/exec"
    /// Not a secret (it ships in every app): it only turns away random posts to the public URL.
    static let key = "shmilovitz-feedback-v1"
    static let timeout: TimeInterval = 60

    /// "contact" (#1) only when one was typed: trimmed, one line, at most 100 characters. The Gmail
    /// fallback never carries it.
    static func request(app: String, subject: String, body: String, zipName: String, zip: Data, contact: String? = nil) -> Data {
        var fields = ["key": key, "app": app, "subject": subject, "body": body,
                      "zipName": zipName, "zipBase64": zip.base64EncodedString()]
        if let who = Feedback.rememberedContact(contact ?? "") { fields["contact"] = who }
        return (try? JSONSerialization.data(withJSONObject: fields, options: [.sortedKeys])) ?? Data()
    }

    /// The service's answer: { "ok": true, … } when it sent the email; anything else is a failure.
    static func isSent(_ answer: Data) -> Bool {
        guard let object = try? JSONSerialization.jsonObject(with: answer) as? [String: Any],
              let ok = object["ok"] else { return false }
        #if canImport(Darwin)
        guard let number = ok as? NSNumber, CFGetTypeID(number) == CFBooleanGetTypeID() else { return false }
        return number.boolValue
        #else
        // swift-corelibs-foundation keeps JSON true and false as NSNumber(value: Bool), whose type
        // code is "c"; a JSON number such as 1 is "q" or "d" and is no answer.
        guard let number = ok as? NSNumber else { return false }
        return String(cString: number.objCType) == "c" && number.boolValue
        #endif
    }

    /// Posts a request; true when the service says it sent the email. Google answers with a
    /// redirect to script.googleusercontent.com, which URLSession follows.
    static func post(_ request: Data, to url: URL, session: URLSession = .shared) async -> Bool {
        var r = URLRequest(url: url, timeoutInterval: timeout)
        r.httpMethod = "POST"
        r.setValue("application/json", forHTTPHeaderField: "Content-Type")
        r.httpBody = request
        guard let (data, response) = try? await session.data(for: r),
              (response as? HTTPURLResponse)?.statusCode == 200 else { return false }
        return isSent(data)
    }

    /// What Send uploads with: nil when no service is configured.
    static func uploader(url: String = url, session: URLSession = .shared) -> ((Data) async -> Bool)? {
        guard !url.isEmpty, let target = URL(string: url) else { return nil }
        return { await post($0, to: target, session: session) }
    }
}

/// A screenshot or file the user pasted or dropped on Send Feedback.
struct FeedbackAttachment: Identifiable, Equatable {
    let id = UUID()
    var name: String
    var data: Data
    var isImage: Bool { FeedbackAttachments.imageExtensions.contains((name as NSString).pathExtension.lowercased()) }
}

/// Send Feedback's attachments: images and text only (the inbox never gets programs or archives
/// from strangers), 20 MB in all, each named by its bare file name.
struct FeedbackAttachments {
    static let imageExtensions: Set<String> = ["png", "jpg", "jpeg", "gif", "bmp", "heic"]
    static let textExtensions: Set<String> = ["txt", "log", "json", "xml", "md", "csv"]
    static var allowedExtensions: Set<String> { imageExtensions.union(textExtensions) }
    static let maxBytes = 20 * 1024 * 1024

    private(set) var items: [FeedbackAttachment] = []
    /// Why the last paste or drop was left out, if it was; a file added successfully clears it.
    private(set) var note: String?
    private var pasted = 0

    /// The last part of a name, with no folder: both / and \ end a folder, and "." or ".." is no name.
    static func fileName(_ raw: String) -> String {
        let last = raw.split(whereSeparator: { $0 == "/" || $0 == "\\" }).last.map(String.init) ?? ""
        return last == "." || last == ".." ? "" : last
    }

    var totalBytes: Int { items.reduce(0) { $0 + $1.data.count } }

    /// A pasted image: "pasted-1.png", "pasted-2.png", …
    @discardableResult mutating func addPastedImage(_ png: Data) -> Bool {
        pasted += 1
        return add(name: "pasted-\(pasted).png", data: png)
    }

    /// Why a file of this name and size can't be added, or nil when it can.
    func refusal(name: String, size: Int) -> String? {
        guard Self.allowedExtensions.contains((name as NSString).pathExtension.lowercased()) else {
            return FeedbackText.notAllowed(name)
        }
        guard totalBytes + size <= Self.maxBytes else { return FeedbackText.tooBig(name) }
        return nil
    }

    /// A dropped file, by its own name (made unique), if it may be sent.
    @discardableResult mutating func add(name rawName: String, data: Data) -> Bool {
        let name = Self.fileName(rawName)
        if let why = refusal(name: name, size: data.count) {
            note = why
            return false
        }
        let ext = (name as NSString).pathExtension
        let stem = (name as NSString).deletingPathExtension
        var unique = name
        var n = 2
        while items.contains(where: { $0.name.caseInsensitiveCompare(unique) == .orderedSame }) {
            unique = "\(stem)-\(n).\(ext)"
            n += 1
        }
        items.append(FeedbackAttachment(name: unique, data: data))
        note = nil
        return true
    }

    /// A file from disk: its type and size are checked before it is read, so a huge file never loads.
    @discardableResult mutating func add(fileAt url: URL) -> Bool {
        let name = Self.fileName(url.lastPathComponent)
        let values = try? url.resourceValues(forKeys: [.isRegularFileKey, .fileSizeKey])
        if let why = refusal(name: name, size: values?.fileSize ?? 0) {
            note = why
            return false
        }
        guard values?.isRegularFile == true, let data = try? Data(contentsOf: url) else {
            note = FeedbackText.notAllowed(name)
            return false
        }
        return add(name: name, data: data)
    }

    mutating func remove(_ id: UUID) { items.removeAll { $0.id == id } }
}

/// Send Feedback's text. The feedback service and inbox know the app as Inkpad++; what the user
/// reads names this build (MAC-66).
enum FeedbackText {
    static let menu = "Send Feedback…"
    static let title = "Send Feedback"
    static var intro: String { "Tell us what happened, what you expected, or what you'd like \(AppName.display) to do." }
    static let placeholder = "Your message"
    static let hint = "Paste screenshots here, or drop images and text files (logs, .txt, .json, .xml) on this window."
    static let remove = "Remove"
    static var includeLogs: String { "Include \(AppName.display)'s logs" }
    static var includeScreenshot: String { "Include a screenshot of the \(AppName.display) window" }
    static let send = "Send"
    static let cancel = "Cancel"
    static let bodyMore = "(the whole message is in the attached zip)"
    static let sentDirect = "Feedback sent. Thank you!"
    static let sending = "Sending…"
    static let contact = "Your name or email (optional)"
    static let contactHint = "Lets the developer know who sent this and reply. Remembered for next time."

    // MAC-88: the status area while sending.
    static let packing = "Packing your report…"
    static func uploading(_ size: String) -> String { "Uploading \(size) to the feedback inbox…" }
    static func step(_ n: Int, of total: Int, _ text: String) -> String { "Step \(n) of \(total): \(text)" }
    static func elapsedShort(_ seconds: Int) -> String { "\(seconds) s" }
    static func elapsed(_ seconds: Int) -> String {
        "\(seconds) s so far. On a slow connection this can take up to a minute."
    }
    static let sent = "✓ Sent. Thank you."
    static let sentDetail = "It's in the feedback inbox. This closes by itself."

    static func attached(_ zip: String) -> String { "Attached: \(zip)" }
    static func failed(_ error: String) -> String { "Feedback could not be prepared (\(error))." }
    static func sentByEmail(_ zip: String) -> String {
        "Gmail is open with your feedback. Drag \(zip) into the email, then send it."
    }
    static func notAllowed(_ file: String) -> String {
        let types = (FeedbackAttachments.textExtensions.sorted().map { "." + $0 }).joined(separator: ", ")
        return "\(file) isn't attached: only images and text files (\(types)) can be sent."
    }
    static func tooBig(_ file: String) -> String {
        "\(file) isn't attached: attachments are limited to \(FeedbackAttachments.maxBytes / (1024 * 1024)) MB in all."
    }
    /// The note above Send: nothing to do when it goes straight to the service, otherwise how the email works.
    static func how(sendsDirectly: Bool) -> String {
        sendsDirectly
            ? "Send delivers your message, the logs and the screenshot to the \(AppName.display) developer; you don't need to do anything else. The logs never contain your files' text or passwords."
            : "Send opens a new email to \(Feedback.address) in Gmail (in Chrome) with your message, and shows a zip with the logs and screenshot: drag it into the email, then send it. The logs never contain your files' text or passwords."
    }
}
