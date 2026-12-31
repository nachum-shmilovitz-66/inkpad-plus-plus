import AppKit

/// #22: the unit tests run inside the app, on a Mac somebody is working on. Their windows must not
/// cover anything or take the keyboard, so in the tests' host every window is fully transparent, lets
/// clicks through and never appears with an animation. The windows still count as on screen: layout,
/// scrolling, sheets and focus inside a window work as always.
///
/// A manual check started with INKPAD_ISOLATED_STORAGE=1 is not the tests' host: its windows show.
enum TestHostWindows {
    /// Called before the first window exists. Does nothing outside the tests' host.
    static func install() {
        guard AppEnvironment.isUnitTestHost else { return }
        // Smooth scrolling is drawn in step with the screen, which a transparent window isn't: scroll at once.
        UserDefaults.standard.register(defaults: ["NSScrollAnimationEnabled": false])
        // Before a window is ordered in, so that not even its first frame is seen.
        hideBefore(#selector(NSWindow.makeKeyAndOrderFront(_:)))
        hideBefore(#selector(NSWindow.orderFront(_:)))
        hideBefore(#selector(NSWindow.orderFrontRegardless))
        hideBeforeOrdering()
        // Sheets and AppKit's own panels come in another way.
        for name in [NSWindow.willBeginSheetNotification, NSWindow.didUpdateNotification, NSWindow.didBecomeKeyNotification] {
            NotificationCenter.default.addObserver(forName: name, object: nil, queue: nil) { _ in NSApp.windows.forEach(hide) }
        }
    }

    static func hide(_ window: NSWindow) {
        if window.alphaValue != 0 { window.alphaValue = 0 }
        if !window.ignoresMouseEvents { window.ignoresMouseEvents = true }
        if window.animationBehavior != .none { window.animationBehavior = .none }
    }

    /// The screen farthest to the left, where the tests' windows go.
    static func leftmost(_ screens: [NSRect]) -> NSRect? { screens.min { $0.minX < $1.minX } }

    private static func hideBefore(_ selector: Selector) {
        guard let method = class_getInstanceMethod(NSWindow.self, selector) else { return }
        typealias Original = @convention(c) (NSWindow, Selector, AnyObject?) -> Void
        let original = unsafeBitCast(method_getImplementation(method), to: Original.self)
        let replacement: @convention(block) (NSWindow, AnyObject?) -> Void = { window, sender in
            hide(window)
            original(window, selector, sender)
        }
        method_setImplementation(method, imp_implementationWithBlock(replacement))
    }

    private static func hideBeforeOrdering() {
        let selector = #selector(NSWindow.order(_:relativeTo:))
        guard let method = class_getInstanceMethod(NSWindow.self, selector) else { return }
        typealias Original = @convention(c) (NSWindow, Selector, Int, Int) -> Void
        let original = unsafeBitCast(method_getImplementation(method), to: Original.self)
        let replacement: @convention(block) (NSWindow, Int, Int) -> Void = { window, place, other in
            hide(window)
            original(window, selector, place, other)
        }
        method_setImplementation(method, imp_implementationWithBlock(replacement))
    }
}
