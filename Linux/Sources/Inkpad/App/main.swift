// Inkpad++ for Linux (MAC-90): `inkpad [-nosession] [file …]`.
setlocale(LC_ALL, "")
gtk_init(nil, nil)
g_set_application_name(AppName.display)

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
gtk_main()
