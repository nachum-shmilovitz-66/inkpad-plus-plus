/// The editor: Scintilla's GTK widget, behind the same message API as the Cocoa `ScintillaView`
/// (`message(_:wParam:lParam:)`), so the shared code (`ScintillaView+Messages.swift`,
/// `EditorStyler`, search, marking) runs unchanged on both platforms.
final class ScintillaView {
    let widget: UnsafeMutablePointer<GtkWidget>
    private let object: UnsafeMutablePointer<ScintillaObject>
    /// Scintilla's notifications (SCN_*), from the widget's "sci-notify" signal.
    var onNotify: ((SCNotification) -> Void)?

    init() {
        widget = scintilla_new()
        object = UnsafeMutableRawPointer(widget).assumingMemoryBound(to: ScintillaObject.self)
        g_object_ref_sink(UnsafeMutableRawPointer(widget))
        let notify: @convention(c) (UnsafeMutablePointer<GtkWidget>?, Int32, UnsafeMutablePointer<SCNotification>?, gpointer?) -> Void = { _, _, note, data in
            guard let note, let data else { return }
            Unmanaged<ScintillaView>.fromOpaque(data).takeUnretainedValue().onNotify?(note.pointee)
        }
        g_signal_connect_data(UnsafeMutableRawPointer(widget), "sci-notify", unsafeBitCast(notify, to: GCallback.self),
                              Unmanaged.passUnretained(self).toOpaque(), nil, GConnectFlags(rawValue: 0))
    }

    deinit { g_object_unref(UnsafeMutableRawPointer(widget)) }

    func message(_ message: UInt32, wParam: UInt, lParam: Int) -> Int {
        // Mac theme fonts (Menlo, Monaco…) are not on Linux: use the nearest the system has.
        if message == UInt32(SCI_STYLESETFONT), let name = UnsafePointer<CChar>(bitPattern: lParam) {
            let mapped = LinuxFonts.family(for: String(cString: name))
            return mapped.withCString { Int(scintilla_send_message(object, message, wParam, Int(bitPattern: $0))) }
        }
        return Int(scintilla_send_message(object, message, wParam, lParam))
    }
}

/// Font names from upstream's and Inkpad's themes, mapped to what a Linux desktop has: fontconfig's
/// generic "Monospace" stands in for the Mac and Windows code fonts it does not know.
enum LinuxFonts {
    static let substitutes: [String: String] = [
        "menlo": "Monospace", "monaco": "Monospace", "sf mono": "Monospace", "consolas": "Monospace",
        "courier new": "Monospace", "lucida console": "Monospace", "cascadia code": "Monospace",
        "cascadia mono": "Monospace",
    ]

    static func family(for name: String) -> String {
        substitutes[name.lowercased()] ?? name
    }
}
