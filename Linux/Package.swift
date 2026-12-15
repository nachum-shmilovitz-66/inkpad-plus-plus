// swift-tools-version:5.9
// The Linux version of Inkpad++ (MAC-90): Swift + GTK3, with Scintilla's GTK backend and Lexilla.
//
// The executable's module is `Inkpad`, as the Mac app's: `Sources/Inkpad/Shared` holds symbolic links
// to the Mac app's Foundation-only sources in `Inkpad/Sources`, compiled here unchanged, so the logic
// (encodings, languages, lexer recipes, themes, search, preferences) is one codebase.
// `Sources/Inkpad/App` is the GTK side. Build with scripts/build-linux.sh, which first builds the engine
// (scripts/build-deps-linux.sh) and passes its include and library folders here.
import PackageDescription

let package = Package(
    name: "Inkpad",
    products: [
        .executable(name: "inkpad", targets: ["Inkpad"]),
    ],
    targets: [
        .systemLibrary(name: "CGtk", path: "Sources/CGtk", pkgConfig: "gtk+-3.0",
                       providers: [.apt(["libgtk-3-dev"])]),
        .systemLibrary(name: "CScintilla", path: "Sources/CScintilla"),
        .executableTarget(
            name: "Inkpad",
            dependencies: ["CGtk", "CScintilla"],
            path: "Sources/Inkpad",
            swiftSettings: [.define("INKPAD_LINUX")]
        ),
        .testTarget(
            name: "InkpadTests",
            dependencies: ["Inkpad"],
            path: "Tests/InkpadTests"
        ),
    ]
)
