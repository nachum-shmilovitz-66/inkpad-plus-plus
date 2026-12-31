import XCTest
@testable import Inkpad

/// #22: the tests run while somebody works on this Mac, so their windows are never seen and never in front.
final class TestHostWindowsTests: XCTestCase {
    private func assertHidden(_ window: NSWindow, _ what: String, line: UInt = #line) {
        XCTAssertEqual(window.alphaValue, 0, "\(what) is transparent", line: line)
        XCTAssertTrue(window.ignoresMouseEvents, "\(what) lets clicks through", line: line)
        XCTAssertEqual(window.animationBehavior, .none, "\(what) appears without an animation", line: line)
    }

    private func window() -> NSWindow {
        let window = NSWindow(contentRect: NSRect(x: 0, y: 0, width: 200, height: 100), styleMask: [.titled], backing: .buffered, defer: true)
        window.isReleasedWhenClosed = false
        addTeardownBlock { window.orderOut(nil) }
        return window
    }

    func testTheHostHasNoDockIconAndIsNotInFront() {
        XCTAssertTrue(AppEnvironment.isUnitTestHost)
        XCTAssertEqual(NSApp.activationPolicy(), .accessory)
        XCTAssertFalse(NSApp.isActive)
    }

    func testTheMainWindowIsHiddenOnTheLeftmostScreen() throws {
        let main = try XCTUnwrap(AppDelegate.shared.mainWindow.window)
        assertHidden(main, "the main window")
        XCTAssertEqual(main.screen?.frame.minX, NSScreen.screens.map(\.frame.minX).min())
    }

    func testEveryWayToShowAWindowHidesItFirst() {
        let ways: [(String, (NSWindow) -> Void)] = [
            ("makeKeyAndOrderFront", { $0.makeKeyAndOrderFront(nil) }), ("orderFront", { $0.orderFront(nil) }),
            ("orderFrontRegardless", { $0.orderFrontRegardless() }), ("order", { $0.order(.above, relativeTo: 0) }),
        ]
        for (name, show) in ways {
            let window = window()
            show(window)
            XCTAssertTrue(window.isVisible, "\(name): on screen all the same")
            assertHidden(window, name)
        }
    }

    func testSheetsAreHiddenToo() {
        let parent = window(), sheet = window()
        parent.orderFront(nil)
        parent.beginSheet(sheet)
        RunLoop.main.run(until: Date().addingTimeInterval(0.1))
        XCTAssertEqual(parent.attachedSheet, sheet)
        assertHidden(sheet, "a sheet")
        parent.endSheet(sheet)
    }

    func testTheLeftmostScreenMayHaveNegativeCoordinates() {
        let main = NSRect(x: 0, y: 0, width: 1512, height: 944), left = NSRect(x: -1920, y: 100, width: 1920, height: 1055)
        XCTAssertEqual(TestHostWindows.leftmost([main, left]), left)
        XCTAssertNil(TestHostWindows.leftmost([]))
    }
}
