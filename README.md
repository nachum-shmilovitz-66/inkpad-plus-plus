# Inkpad++

**Inkpad++ by Shmilovitz** — a native text and code editor for macOS, Linux, Android, iPhone and iPad,
over the Scintilla/Lexilla editing engine, with 93 languages, themes, Find in Files, macros and more.

Credits: Inkpad++ is a port of [Notepad++](https://notepad-plus-plus.org/) by Don Ho (v8.9.8.1),
whose language, styler and theme files it reads unchanged. It is an independent project, not
affiliated with or endorsed by Notepad++. See `NOTICE`. License: GPLv3.

Current release: **1.1.13**. The files for macOS (`.pkg`), Linux (`.deb`, `.AppImage`) and Android (`.apk`)
are on the repository's GitHub Releases page (only the newest release is kept), and the app offers a new
version by itself. The version for iPhone and iPad is in testing with TestFlight.
See `CLAUDE.md` for the roadmap and known gaps.

## Features

### Editing engine and files
- Scintilla + Lexilla, the engine upstream uses: folding, brace matching, multi-caret and column
  (rectangular) selection, word wrap, zoom, show all characters.
- Opens and saves UTF-8 (with or without BOM), UTF-16 LE/BE and ANSI / 46 legacy code pages
  byte-for-byte; encoding detection as upstream does it (uchardet); line endings kept as found.
- Encoding and line-ending pickers in the status bar convert the document.
- Finder "Open With" and double-click; untitled "new N" documents.
- Save as Administrator for protected files (e.g. `/etc/hosts`): one Touch ID prompt through a
  privileged helper the installer sets up, with the password prompt as fallback.
- Reload prompt when a file changes on disk; deleted files stay open as unsaved.
- Parquet files, compressed or not, open as a readable table: the columns with their types, and the first
  rows. Read-only: Save As writes the shown text to another file, and the Parquet file is never changed.
- Monitoring (tail -f): a read-only tab that follows a growing file, including log rotation.

### Tabs and session
- One window, documents as tabs; the session (open files, caret, scroll, bookmarks, language) is
  restored at launch; Recent Files.
- Read-only in Inkpad++ (per document or all) and the file's own Finder lock, shown with 🔒.

### Search
- Find / Replace / Mark panel: Normal, Extended (`\n \t \x41 …`) and Regular expression modes with
  upstream's Boost regex engine (lookbehind, `\R`, atomic groups, named groups, Unicode `\w`);
  match case, whole word, wrap around, backward, in selection, ". matches newline"; history.
- Count, Replace, Replace All (one undo step), Find All in the current or all open documents,
  Replace All in all open documents.
- Search results panel: upstream's layout and colours, newest search on top, double-click / F4
  to step through hits, copy lines or paths.
- Find in Files / Replace in Files: filters (`*.cpp *.h !*.log`, folder exclusions `!/tests`,
  `!+/log*`), sub-folders, hidden folders, progress with Cancel; files keep their encoding.
- Mark All, five token highlight styles with jump up/down, bookmarks (toggle, next/previous,
  cut/copy/paste/remove bookmarked lines).
- Incremental search bar (match count, highlight all) and Go To line or offset.

### Languages and appearance
- Language menu with upstream's 93 languages; syntax colouring and per-language lexer setup as in
  upstream (JavaScript, PHP and VBScript inside HTML, substyles, folding properties).
- Language from the extension, the file name (`Makefile`, `PKGBUILD` …) or the first line
  (`#!/bin/bash`, `<?xml` …).
- Themes: upstream's 22 themes, and any upstream theme file dropped into the themes folder.
- Style Configurator: colours, fonts, bold/italic/underline, user keywords and extensions, Global
  override — live preview, saved like upstream's stylers.xml.
- Settings window: new document defaults, current line, caret, wrap, virtual space, fold marker
  style, line numbers, edge columns, padding, indentation per language, search options, and more.

### Edit commands
- Line Operations: duplicate, remove (consecutive) duplicate lines, split, join, move up/down,
  remove empty lines, insert blank line above/below, reverse, randomize, and sort — lexicographic,
  ignoring case, locale, integers, decimals (comma or dot), by length — ascending or descending,
  also by the columns of a column selection.
- Blank Operations: trim leading/trailing, EOL to space, tab ↔ space conversion.
- Convert case (UPPER, lower, Proper, Sentence and their "blend" forms, iNVERT, ranDOm), indent,
  line and block comment/uncomment with each language's comment tokens.
- Column Editor: insert text or number sequences (dec / hex / oct / bin, leading zeros or spaces)
  down a column.
- Copy the current file's path, name or folder, or all open files' names or paths.
- Begin/End Select (also in column mode).

### Macros and shortcuts
- Record, play back, save (with a shortcut) and run macros N times or until the end of the file —
  typing, editing commands, menu commands and Find / Replace operations, as upstream records them;
  "Trim Trailing Space and Save" comes predefined.
- Shortcut Mapper: every menu command and macro with its shortcut, filter, modify / clear / reset,
  conflict warnings.

### Panels and views
- Function List: functions and classes of the current file from upstream's parsers, sort A to Z,
  search box, double-click to jump; the caret's function stays selected.
- Document Map: the whole document zoomed out beside the editor; click, drag or scroll it to move.
- Folder as Workspace: folders as a tree; open files, Find in Files in a folder, copy paths, reveal
  in Finder, open in Terminal; remembered across launches.
- Split view: Move or Clone a document to the other view (a clone is the same document in a second
  editor), each view with its own tabs, synchronized vertical / horizontal scrolling; both views
  kept in the session.

### Toolbar
- upstream's toolbar under the title bar: its buttons in its order and groups (New, Open, Save,
  Close | Cut, Copy, Paste | Undo, Redo | Find, Replace | Zoom | Sync scrolling | Word Wrap, Show All
  Characters | Document Map, Function List, Folder as Workspace | Monitoring | macro buttons).
- Buttons follow their commands: Save is grey until the document changes, toggles show pressed.
- Settings › Toolbar: SF Symbols (default) or upstream's Fluent UI icons, regular or filled, in
  light and dark. View › Show/Hide Toolbar (⌥⌘T) and Customize Toolbar….

### Installing and the Mac side
- Signed `.pkg` installer (Developer ID); Inkpad++ appears in Finder's Open With for every
  upstream language's extensions (244 of them), never taking a file type over by itself.
- Settings › File Association: upstream's categories — make Inkpad++ the default app for chosen
  extensions, and give them back.
- `inkpad` command-line tool (installed in `/usr/local/bin`) with upstream's options:
  `inkpad -n42 -c7 -lpython -ro file.py`, `-p<pos>`, `-monitor`, `-r`, `-openFoldersAsWorkspace`,
  `-nosession`; `inkpad --help` lists them.
- Save as Administrator: the system's administrator prompt (Touch ID or password) names the file;
  system startup and security files are refused.
- Inkpad++ › Uninstall Inkpad++… removes the app, its helper, the `inkpad` link and the receipt
  (optionally your settings). From Terminal:
  `sudo sh "/Applications/Inkpad++.app/Contents/Resources/uninstall.sh"`.
- The name shown in the menu bar, Dock, Finder and installer can be changed for a personal build:
  `APP_DISPLAY_NAME` in a gitignored `Config/Local.xcconfig` (see `Config/App.xcconfig`).
- Help › Send Feedback…: your message, Inkpad++'s log, a screenshot of the window and pasted or
  dropped images and text files go to the developer in one step (Gmail in Chrome if that can't be done).
  While it sends, the sheet shows each step (packing, then uploading with the size) and the seconds so far.
- Security review (MAC-25, 2026-10-14): `docs/security/2026-10-14-MAC-25-security-review.md`.

### Linux
Inkpad++ also runs on Linux (MAC-90): the same editor in GTK 3, with the same Scintilla engine and
the Mac app's own logic, so its settings, sessions, macros and shortcut files are the same formats.
It has the Mac version's features: tabs and sessions, Find / Replace / Find in Files / Mark,
the Language menu, themes and the Style Configurator, Preferences, the edit commands, the Column
Editor, macros and the Shortcut Mapper, Function List, Document Map, Folder as Workspace, the split
view, Send Feedback and Check for Updates. Keys follow upstream's Windows ones (Ctrl, F3, …).

Each release carries `inkpad_<version>_amd64.deb` / `_arm64.deb` (Debian, Ubuntu 24.04 and later)
and `Inkpad++-<version>-x86_64.AppImage` / `-aarch64.AppImage` (any distribution with GTK 3 and libcurl):

```bash
sudo apt install ./inkpad_<version>_amd64.deb
chmod +x Inkpad++-<version>-x86_64.AppImage && ./Inkpad++-<version>-x86_64.AppImage
```

Settings live in `~/.config/Inkpad++`, logs in `~/.local/state/Inkpad++/logs`. Check for Updates
shows a new version that has a package for this computer and opens its release page; it does not
install packages itself.

### Android
Inkpad++ for phones and tablets (Android 9 or later): the same Scintilla engine in a native Kotlin and
Jetpack Compose app. It has the desktop's features: tabs, two views and the session, unsaved text kept
between starts, Find / Replace / Find in Files / Mark, the Language menu, themes and the Style Configurator,
Settings, the edit commands, the Column Editor, macros and the Shortcut Mapper, Function List, Document Map,
Folder as Workspace, Send Feedback and Help. Files open in place from Android's file picker, from "Open with"
and from Share. It works by touch, mouse and hardware keyboard.

Download `Inkpad++-<version>.apk` from the release on the phone and open it; Android asks once to allow
installs from the browser. Later versions are offered, checked and installed inside the app. It asks only for
the network (updates and feedback) and for permission to install its own updates.

### Coming next
- Toolbar buttons still to come with their commands: Save All, Close All, Print, Show Indent Guide,
  Document List.
- Not ported yet: User Defined Languages, "Find in these search results…", printing, backups and
  auto-completion settings. upstream plugins (Windows DLLs) cannot run on macOS.

### Keyboard shortcuts that differ from upstream
macOS reserves some of upstream's keys, so these use Mac equivalents: Find Next / Previous ⌘G /
⇧⌘G (F3 / Shift+F3), Replace ⌥⌘F (Ctrl+H), Mark ⇧⌘M (Ctrl+M), Find in Files ⇧⌘F, Go To ⌘L
(Ctrl+G), Incremental Search ⌥⌘I, Toggle Comment ⌘/ (Ctrl+Q), Column Editor ⌥⌘C (Alt+C),
Move Line Up / Down ⌥⌘↑ / ⌥⌘↓, Record macro ⇧⌘R, Playback ⇧⌘P, Settings ⌘,. Any of them can be
changed in Settings › Shortcut Mapper. Bookmarks (F2), search results (F4) and the results
window (F7) keep upstream's keys.

## Build (macOS on Apple Silicon, Xcode, [XcodeGen](https://github.com/yonaskolb/XcodeGen))

```bash
scripts/fetch-vendor.sh   # shallow clone of upstream v8.9.8.1 into vendor/
scripts/build-deps.sh     # Scintilla.framework + liblexilla.a into build/deps/
xcodegen                  # generates Inkpad++.xcodeproj
open Inkpad++.xcodeproj
```

Installer: `scripts/make-pkg.sh` → `dist/Inkpad++-<version>.pkg`, which installs `Inkpad++.app`
into `/Applications`. It runs the unit tests first, then builds Release. The app is signed with a
Developer ID Application certificate and the package with a Developer ID Installer certificate when
those are in the keychain (override with `SIGN_IDENTITY` / `PKG_SIGN_IDENTITY`, or `-` for ad-hoc
and unsigned). It is notarized with the keychain profile `rdpilot-notary` (`NOTARY_PROFILE` names another
one, `-` skips it).

## Build (Android)

The Android app lives in `Android/` (Gradle, Kotlin). On a Mac with Android Studio, the Android SDK 36.1 and
NDK 27.1:

```bash
scripts/fetch-vendor.sh
scripts/build-deps-android.sh     # Scintilla, Lexilla and uchardet for arm64-v8a and x86_64
cd Android && ./gradlew :app:assembleDebug :app:testDebugUnitTest
```

`scripts/release-android.sh` tests, builds, signs and checks the release; it needs the release key.

## Build (Linux)

The Linux app lives in `Linux/` (a Swift package). It compiles the Mac app's platform-neutral
sources unchanged, through symbolic links in `Linux/Sources/Inkpad/Shared`. It builds on Linux
with Swift 6, clang and `libgtk-3-dev`, or in Docker from a Mac:

```bash
scripts/fetch-vendor.sh
docker build -t inkpad-linux Linux
docker run --rm -v "$PWD":/src inkpad-linux scripts/build-linux.sh debug --test
```

The binary and the data files next to it are in
`build/linux-swift/<arch>/out/Products/Debug-linux-<arch>/`. `scripts/package-linux.sh` builds a
tested release and packages it into `dist/` (the AppImage needs `appimagetool`; `--no-appimage`
skips it). `scripts/build-linux-packages.sh` does both architectures on the Mac in Docker (arm64
natively, x86_64 under Rosetta): it builds and tests each, packages it and checks that the `.deb`
installs and runs. The release script publishes them together with the other files.

## License

GPLv3, as a derivative of upstream — see `LICENSE`. Scintilla and Lexilla are under their own
licence.
