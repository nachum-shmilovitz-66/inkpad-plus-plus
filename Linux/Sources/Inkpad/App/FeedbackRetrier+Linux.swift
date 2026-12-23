/// The Linux half of "send feedback later" (MAC-117): the shared `FeedbackRetrier` with GLib's
/// timer and main loop (the GTK loop never drains DispatchQueue.main) and GIO's network monitor.
extension FeedbackRetrier {
    /// The app's retrier, sending through the feedback service.
    static let shared = FeedbackRetrier(outbox: .shared, upload: FeedbackService.uploader(),
                                        after: loopTimer, onMain: onMainLoop, watchNetwork: networkMonitor)

    /// A one-shot timer on the GTK main loop; returns what cancels it (harmless once it has fired).
    static func loopTimer(_ seconds: TimeInterval, _ action: @escaping () -> Void) -> (() -> Void) {
        var source: guint = 0
        let milliseconds = UInt32(min(max(seconds * 1000, 0).rounded(), Double(UInt32.max)))
        source = every(milliseconds: milliseconds) {
            source = 0  // GLib removes it on return; removing it again would be an error
            action()
            return false
        }
        return {
            guard source != 0 else { return }
            g_source_remove(source)
            source = 0
        }
    }

    /// The system's network watch (GNetworkMonitor). Like the Mac's path monitor, it also reports
    /// the state it starts in, but from the main loop: the retrier must have its stop first.
    static func networkMonitor(_ changed: @escaping (Bool) -> Void) -> (() -> Void) {
        guard let monitor = g_network_monitor_get_default() else { return {} }
        let instance = UnsafeMutableRawPointer(monitor)
        let watch = NetworkWatch(changed)
        // (monitor, gboolean available, user data).
        let handler: @convention(c) (gpointer?, gboolean, gpointer?) -> Void = { _, available, data in
            guard let data else { return }
            Unmanaged<NetworkWatch>.fromOpaque(data).takeUnretainedValue().changed?(available != 0)
        }
        let release: @convention(c) (gpointer?, UnsafeMutablePointer<GClosure>?) -> Void = { data, _ in
            if let data { Unmanaged<NetworkWatch>.fromOpaque(data).release() }
        }
        let connection = g_signal_connect_data(instance, "network-changed", unsafeBitCast(handler, to: GCallback.self),
                                               Unmanaged.passRetained(watch).toOpaque(), release, GConnectFlags(rawValue: 0))
        let available = g_network_monitor_get_network_available(monitor) != 0
        onMainLoop { watch.changed?(available) }
        return {
            guard watch.changed != nil else { return }
            watch.changed = nil
            g_signal_handler_disconnect(instance, connection)
        }
    }

    private final class NetworkWatch {
        /// nil once stopped.
        var changed: ((Bool) -> Void)?
        init(_ changed: @escaping (Bool) -> Void) { self.changed = changed }
    }
}
