/// Small helpers for calling GTK's C API from Swift (MAC-91): pointer casts between GObject types,
/// and signal handlers as Swift closures (C variadics and macros such as g_signal_connect do not
/// import, so these wrap the functions behind them).

typealias Widget = UnsafeMutablePointer<GtkWidget>

/// A GObject pointer seen as another GObject type (GTK's GTK_WINDOW(), GTK_BOX() … casts).
@inline(__always)
func gcast<T>(_ pointer: UnsafeMutableRawPointer?) -> UnsafeMutablePointer<T> {
    pointer!.assumingMemoryBound(to: T.self)
}

@inline(__always)
func raw<T>(_ pointer: UnsafeMutablePointer<T>) -> UnsafeMutableRawPointer { UnsafeMutableRawPointer(pointer) }

/// A Swift closure kept alive for as long as the signal connection lasts.
private final class SignalAction {
    let action: () -> Bool
    init(_ action: @escaping () -> Bool) { self.action = action }
}

private let releaseAction: @convention(c) (gpointer?, UnsafeMutablePointer<GClosure>?) -> Void = { data, _ in
    if let data { Unmanaged<SignalAction>.fromOpaque(data).release() }
}

/// Connects a signal whose handler takes (instance, user data) and returns nothing:
/// "activate", "clicked", "destroy", "changed".
func onSignal(_ instance: UnsafeMutableRawPointer, _ signal: String, _ action: @escaping () -> Void) {
    let handler: @convention(c) (gpointer?, gpointer?) -> Void = { _, data in
        guard let data else { return }
        _ = Unmanaged<SignalAction>.fromOpaque(data).takeUnretainedValue().action()
    }
    let box = Unmanaged.passRetained(SignalAction { action(); return false }).toOpaque()
    g_signal_connect_data(instance, signal, unsafeBitCast(handler, to: GCallback.self), box, releaseAction, GConnectFlags(rawValue: 0))
}

/// Connects an event signal whose handler takes (widget, event, user data) and returns a gboolean:
/// "delete-event". Returning true stops the event (the window stays open).
func onEvent(_ instance: UnsafeMutableRawPointer, _ signal: String, _ action: @escaping () -> Bool) {
    let handler: @convention(c) (gpointer?, gpointer?, gpointer?) -> gboolean = { _, _, data in
        guard let data else { return 0 }
        return Unmanaged<SignalAction>.fromOpaque(data).takeUnretainedValue().action() ? 1 : 0
    }
    let box = Unmanaged.passRetained(SignalAction(action)).toOpaque()
    g_signal_connect_data(instance, signal, unsafeBitCast(handler, to: GCallback.self), box, releaseAction, GConnectFlags(rawValue: 0))
}

/// Runs `action` on the GTK main loop once it is idle (from any thread).
func onMainLoop(_ action: @escaping () -> Void) {
    let box = Unmanaged.passRetained(SignalAction { action(); return false }).toOpaque()
    let run: @convention(c) (gpointer?) -> gboolean = { data in
        guard let data else { return 0 }
        let action = Unmanaged<SignalAction>.fromOpaque(data)
        _ = action.takeUnretainedValue().action()
        action.release()
        return 0  // G_SOURCE_REMOVE
    }
    g_idle_add(run, box)
}

/// A GLib-allocated C string as a Swift String, freed.
func takeString(_ pointer: UnsafeMutablePointer<gchar>?) -> String? {
    guard let pointer else { return nil }
    defer { g_free(pointer) }
    return String(cString: pointer)
}
