import AppKit

let app = NSApplication.shared
let delegate = AppDelegate()
app.delegate = delegate
// The tests' host stays out of the Dock and never comes to the front (#22).
app.setActivationPolicy(AppEnvironment.isUnitTestHost ? .accessory : .regular)
TestHostWindows.install()
app.run()
