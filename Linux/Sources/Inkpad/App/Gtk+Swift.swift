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
///
/// Connected swapped, so the user data comes first whatever the signal's other arguments are
/// ("row-activated" passes a path and a column before it).
func onSignal(_ instance: UnsafeMutableRawPointer, _ signal: String, _ action: @escaping () -> Void) {
    let handler: @convention(c) (gpointer?) -> Void = { data in
        guard let data else { return }
        _ = Unmanaged<SignalAction>.fromOpaque(data).takeUnretainedValue().action()
    }
    let box = Unmanaged.passRetained(SignalAction { action(); return false }).toOpaque()
    g_signal_connect_data(instance, signal, unsafeBitCast(handler, to: GCallback.self), box, releaseAction, GConnectFlags(rawValue: 2))  // G_CONNECT_SWAPPED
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

/// A Swift closure that receives a signal's event (or other) pointer argument.
private final class PointerAction {
    let action: (UnsafeMutableRawPointer?) -> Bool
    init(_ action: @escaping (UnsafeMutableRawPointer?) -> Bool) { self.action = action }
}

private let releasePointerAction: @convention(c) (gpointer?, UnsafeMutablePointer<GClosure>?) -> Void = { data, _ in
    if let data { Unmanaged<PointerAction>.fromOpaque(data).release() }
}

/// Connects a signal whose handler takes (instance, pointer, user data) and returns a gboolean:
/// "key-press-event", "button-press-event". The closure gets the event.
func onEventPointer(_ instance: UnsafeMutableRawPointer, _ signal: String, _ action: @escaping (UnsafeMutableRawPointer?) -> Bool) {
    let handler: @convention(c) (gpointer?, gpointer?, gpointer?) -> gboolean = { _, event, data in
        guard let data else { return 0 }
        return Unmanaged<PointerAction>.fromOpaque(data).takeUnretainedValue().action(event) ? 1 : 0
    }
    let box = Unmanaged.passRetained(PointerAction(action)).toOpaque()
    g_signal_connect_data(instance, signal, unsafeBitCast(handler, to: GCallback.self), box, releasePointerAction, GConnectFlags(rawValue: 0))
}

/// A GtkNotebook page signal, "switch-page" or "page-reordered": (notebook, child, page number,
/// user data). The closure gets the child widget and the number.
private final class PageAction {
    let action: (UnsafeMutableRawPointer?, Int) -> Void
    init(_ action: @escaping (UnsafeMutableRawPointer?, Int) -> Void) { self.action = action }
}

func onPageSignal(_ notebook: UnsafeMutableRawPointer, _ signal: String, _ action: @escaping (UnsafeMutableRawPointer?, Int) -> Void) {
    let handler: @convention(c) (gpointer?, gpointer?, guint, gpointer?) -> Void = { _, child, number, data in
        guard let data else { return }
        Unmanaged<PageAction>.fromOpaque(data).takeUnretainedValue().action(child, Int(number))
    }
    let release: @convention(c) (gpointer?, UnsafeMutablePointer<GClosure>?) -> Void = { data, _ in
        if let data { Unmanaged<PageAction>.fromOpaque(data).release() }
    }
    let box = Unmanaged.passRetained(PageAction(action)).toOpaque()
    g_signal_connect_data(notebook, signal, unsafeBitCast(handler, to: GCallback.self), box, release, GConnectFlags(rawValue: 0))
}

/// Runs `action` every `milliseconds` on the GTK main loop while it returns true. (On Linux the
/// GTK loop does not drain DispatchQueue.main, so GTK code schedules through GLib.)
@discardableResult
func every(milliseconds: UInt32, _ action: @escaping () -> Bool) -> guint {
    let box = Unmanaged.passRetained(SignalAction(action)).toOpaque()
    let run: @convention(c) (gpointer?) -> gboolean = { data in
        guard let data else { return 0 }
        return Unmanaged<SignalAction>.fromOpaque(data).takeUnretainedValue().action() ? 1 : 0
    }
    let destroy: @convention(c) (gpointer?) -> Void = { data in
        if let data { Unmanaged<SignalAction>.fromOpaque(data).release() }
    }
    return g_timeout_add_full(G_PRIORITY_DEFAULT, milliseconds, run, box, destroy)
}

/// Runs the GTK main loop until nothing is pending (tests, and settling after a change).
func drainMainLoop() {
    while gtk_events_pending() != 0 { gtk_main_iteration_do(0) }
}
