// Inkpad++ for Linux (MAC-90): `inkpad [file]`.
setlocale(LC_ALL, "")
gtk_init(nil, nil)
g_set_application_name(AppName.display)

let mainWindow = MainWindow()
if let path = CommandLine.arguments.dropFirst().first(where: { !$0.hasPrefix("-") }) {
    mainWindow.openReportingErrors(URL(fileURLWithPath: path))
}
gtk_main()
