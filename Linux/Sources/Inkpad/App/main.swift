// Inkpad++ for Linux (MAC-90): `inkpad [-nosession] [--version] [file …]`.
if CommandLine.arguments.contains("--version") {
    print("\(AppName.display) \(AppVersion.current)")
    exit(0)
}
setlocale(LC_ALL, "")
g_set_prgname(LinuxIdentity.programName)
gtk_init(nil, nil)
g_set_application_name(AppName.display)
gtk_window_set_default_icon_name(LinuxIdentity.iconName)

let mainWindow = MainWindow()
let arguments = Array(CommandLine.arguments.dropFirst())
let files = arguments.filter { !$0.hasPrefix("-") }
// As on the Mac: files on the command line open by themselves; with none, the previous session
// comes back, unless -nosession; and with nothing to reopen, an empty "new 1".
for path in files { mainWindow.open(URL(fileURLWithPath: path)) }
if files.isEmpty, !arguments.contains("-nosession"), let state = SessionStore.load() {
    mainWindow.restore(state)
}
if mainWindow.allDocuments.isEmpty { mainWindow.newDocument() }
AppLog.write("Started: " + Feedback.info(version: AppVersion.current, openTabs: mainWindow.openDocuments.count, machine: nil))
mainWindow.updates.startAutomaticChecks()
// Reports kept because they couldn't be sent (MAC-117).
if !AppEnvironment.isRunningTests {
    FeedbackRetrier.shared.start()
    Feedback.pruneZips()
}
gtk_main()
