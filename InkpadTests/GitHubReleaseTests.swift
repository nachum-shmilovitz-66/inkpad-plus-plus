import XCTest

/// MAC-68: deploy patch publishes every platform's files as GitHub release v<version> and keeps only that release.
/// Runs a copy of scripts/github-release.sh in a folder of its own, with stub `gh`, `git`, `xar`, `pkgutil`, `xcrun`,
/// `apksigner` and release-files.py — never the real ones. MAC-75: only a signed Inkpad++ installer is ever published.
final class GitHubReleaseTests: XCTestCase {
    private var repo: URL { URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent() }
    private var temp: URL!
    private var log: URL { temp.appendingPathComponent("calls.log") }
    private var notes: URL { temp.appendingPathComponent("notes.md") }
    private var dist: URL { temp.appendingPathComponent("dist") }

    override func setUpWithError() throws {
        temp = FileManager.default.temporaryDirectory.appendingPathComponent("GitHubReleaseTests-\(UUID().uuidString)")
        let bin = temp.appendingPathComponent("bin"), scripts = temp.appendingPathComponent("scripts")
        let buildTools = temp.appendingPathComponent("sdk/build-tools/1")
        for folder in [bin, scripts, dist, buildTools] {
            try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        }
        try FileManager.default.copyItem(at: repo.appendingPathComponent("scripts/github-release.sh"),
                                         to: scripts.appendingPathComponent("github-release.sh"))
        try """
            import sys, os
            if os.environ["STUB_FILES_OK"] != "1": sys.exit("bad files")
            open(os.path.join(sys.argv[2], "latest.json"), "w").write("{}")
            """.write(to: scripts.appendingPathComponent("release-files.py"), atomically: true, encoding: .utf8)
        try stub(bin.appendingPathComponent("gh"), """
            #!/bin/sh
            echo "gh $*" >> "$STUB_LOG"
            case "$1 $2" in
              "release view")
                case "$*" in
                  *assets*) echo "$STUB_ASSETS" ;;
                  *) [ "$STUB_EXISTS" = 1 ] || exit 1 ;;
                esac ;;
              "release list")
                case "$*" in
                  *"--limit 1 "*) for t in $STUB_RELEASES; do echo "$t"; break; done ;;
                  *) for t in $STUB_RELEASES; do echo "$t"; done ;;
                esac ;;
              "release create")
                while [ $# -gt 0 ]; do
                  [ "$1" = "--notes-file" ] && cat "$2" > "$STUB_NOTES"
                  shift
                done ;;
            esac
            exit 0
            """)
        try stub(bin.appendingPathComponent("xar"), """
            #!/bin/sh
            # xar -x -f <pkg> -C <dir> Distribution
            printf '<installer-gui-script><title>%s</title><pkg-ref id="app.inkpad.Inkpad" version="%s">#c.pkg</pkg-ref></installer-gui-script>' \
              "$STUB_TITLE" "$STUB_PKG_VERSION" > "$5/Distribution"
            """)
        try stub(bin.appendingPathComponent("pkgutil"), """
            #!/bin/sh
            echo "   Status: signed by a developer certificate issued by Apple for distribution"
            echo "    1. Developer ID Installer: Someone ($STUB_TEAM)"
            """)
        try stub(bin.appendingPathComponent("xcrun"), """
            #!/bin/sh
            [ "$1 $2" = "stapler validate" ] && [ "$STUB_NOTARIZED" = 1 ]
            """)
        try stub(buildTools.appendingPathComponent("apksigner"), """
            #!/bin/sh
            echo "Signer #1 certificate SHA-256 digest: $STUB_SIGNER"
            """)
        try stub(bin.appendingPathComponent("git"), """
            #!/bin/sh
            echo "git $*" >> "$STUB_LOG"
            case "$1" in
              rev-parse) if [ "$2" = "--abbrev-ref" ]; then echo main; else echo abc123; fi ;;
              merge-base) [ "$STUB_PUSHED" = 1 ] || exit 1 ;;
              log) printf -- '- MAC-2 — Second change\\n- Release 0.9.9\\n- MAC-1 — First change\\n' ;;
            esac
            exit 0
            """)
    }

    override func tearDownWithError() throws {
        try? FileManager.default.removeItem(at: temp)
    }

    private func stub(_ url: URL, _ body: String) throws {
        try (body + "\n").write(to: url, atomically: true, encoding: .utf8)
        try FileManager.default.setAttributes([.posixPermissions: 0o755], ofItemAtPath: url.path)
    }

    private func names(_ version: String) -> [String] {
        ["Inkpad++-\(version).pkg", "Inkpad++-\(version).apk", "inkpad_\(version)_amd64.deb", "inkpad_\(version)_arm64.deb",
         "Inkpad++-\(version)-x86_64.AppImage", "Inkpad++-\(version)-aarch64.AppImage"]
    }

    private struct Run {
        var status: Int32
        var calls: [String]
        var errors: String
        var hasPublished: Bool { calls.contains { $0.hasPrefix("gh release edit") } }
        func has(_ prefix: String) -> Bool { calls.contains { $0.hasPrefix(prefix) } }
    }

    /// Puts the files into dist/ (without `missing`), runs the script and returns what it did.
    private func release(_ version: String = "1.0.0", missing: String? = nil, introduction: String? = nil, pushed: Bool = true,
                         exists: Bool = false, releases: [String] = [], title: String = "Inkpad++", packageVersion: String? = nil,
                         team: String = "96Y4LX7FVB", notarized: Bool = true, filesOK: Bool = true, assets: Int = 7,
                         signer: String = "0ac2aac245e59459f85cf926aff875f2e903647e53a2c35326cd70a964fc4009") throws -> Run {
        for name in names(version) where name != missing {
            try Data("file".utf8).write(to: dist.appendingPathComponent(name))
        }
        let p = Process()
        p.executableURL = temp.appendingPathComponent("scripts/github-release.sh")
        p.arguments = [version]
        if let introduction {
            let file = temp.appendingPathComponent("introduction.md")
            try introduction.write(to: file, atomically: true, encoding: .utf8)
            p.arguments?.append(file.path)
        }
        p.environment = [
            "PATH": temp.appendingPathComponent("bin").path + ":/usr/bin:/bin",
            "ANDROID_HOME": temp.appendingPathComponent("sdk").path,
            "STUB_LOG": log.path, "STUB_PUSHED": pushed ? "1" : "0", "STUB_EXISTS": exists ? "1" : "0",
            "STUB_RELEASES": releases.joined(separator: " "), "STUB_NOTES": notes.path, "STUB_TITLE": title,
            "STUB_PKG_VERSION": packageVersion ?? version, "STUB_TEAM": team, "STUB_NOTARIZED": notarized ? "1" : "0",
            "STUB_FILES_OK": filesOK ? "1" : "0", "STUB_ASSETS": String(assets), "STUB_SIGNER": signer,
            "TMPDIR": temp.path + "/",
        ]
        let errors = temp.appendingPathComponent("errors.txt")
        FileManager.default.createFile(atPath: errors.path, contents: nil)
        p.standardOutput = FileHandle.nullDevice
        p.standardError = try FileHandle(forWritingTo: errors)
        try p.run()
        p.waitUntilExit()
        let calls = (try? String(contentsOf: log, encoding: .utf8))?.split(separator: "\n").map(String.init) ?? []
        return Run(status: p.terminationStatus, calls: calls, errors: try String(contentsOf: errors, encoding: .utf8))
    }

    /// The script stopped with this message before GitHub got anything.
    private func assertRefused(_ run: Run, _ message: String, line: UInt = #line) {
        XCTAssertNotEqual(run.status, 0, line: line)
        XCTAssertTrue(run.errors.contains(message), run.errors, line: line)
        XCTAssertFalse(run.has("gh release create"), "\(run.calls)", line: line)
        XCTAssertFalse(run.has("gh release delete"), "\(run.calls)", line: line)
    }

    func testAllFilesGoIntoADraftThatIsThenPublishedAndOlderReleasesGo() throws {
        let r = try release(releases: ["v0.1.15", "v1.0.0", "v0.1.14"])
        XCTAssertEqual(r.status, 0, r.errors)
        let create = try XCTUnwrap(r.calls.first { $0.hasPrefix("gh release create v1.0.0 ") })
        for name in names("1.0.0") + ["latest.json"] { XCTAssertTrue(create.contains("/files/\(name) "), "\(name) in \(create)") }
        XCTAssertTrue(create.contains(" --draft --target abc123 --title Inkpad++ 1.0.0 "), create)
        let edit = try XCTUnwrap(r.calls.firstIndex(of: "gh release edit v1.0.0 --draft=false --latest"))
        XCTAssertLessThan(try XCTUnwrap(r.calls.firstIndex(of: create)), edit)
        let deleted = r.calls.indices.filter { r.calls[$0].hasPrefix("gh release delete") }
        XCTAssertEqual(deleted.map { r.calls[$0] }, ["gh release delete v0.1.15 --yes", "gh release delete v0.1.14 --yes"],
                       "tags stay: no --cleanup-tag")
        XCTAssertTrue(deleted.allSatisfy { $0 > edit }, "only after the new one is out")
    }

    func testNotesListTheCommitsSinceThePreviousRelease() throws {
        let r = try release("1.0.1", releases: ["v1.0.0"])
        XCTAssertEqual(r.status, 0, r.errors)
        XCTAssertTrue(r.calls.contains("git log --no-merges --format=- %s refs/tags/v1.0.0..abc123"), "\(r.calls)")
        let text = try String(contentsOf: notes, encoding: .utf8)
        XCTAssertTrue(text.hasPrefix("Inkpad++ 1.0.1 for macOS (Apple silicon), Linux and Android."), text)
        XCTAssertTrue(text.contains("Changes since 1.0.0:\n- MAC-2 — Second change\n- MAC-1 — First change\n"), text)
        XCTAssertFalse(text.contains("Release 0.9.9"), "release commits are left out")
        XCTAssertTrue(text.contains("Commit abc123."))
    }

    func testAnIntroductionReplacesTheFirstLine() throws {
        let r = try release("1.0.1", introduction: "New: Android.\n", releases: ["v1.0.0"])
        XCTAssertEqual(r.status, 0, r.errors)
        let text = try String(contentsOf: notes, encoding: .utf8)
        XCTAssertTrue(text.hasPrefix("New: Android.\n\nChanges since 1.0.0:"), text)
    }

    func testFirstReleaseHasNotesWithoutChanges() throws {
        let r = try release()
        XCTAssertEqual(r.status, 0, r.errors)
        XCTAssertFalse(try String(contentsOf: notes, encoding: .utf8).contains("Changes since"))
    }

    /// A published release can't be changed any more, and its version is in use.
    func testAnExistingReleaseIsLeftAlone() throws {
        assertRefused(try release("1.0.1", exists: true, releases: ["v1.0.1"]), "exists already")
    }

    func testADraftWithFilesMissingIsNotPublished() throws {
        let r = try release(releases: ["v0.9.0"], assets: 6)
        XCTAssertNotEqual(r.status, 0)
        XCTAssertTrue(r.errors.contains("has 6 files instead of 7"), r.errors)
        XCTAssertFalse(r.hasPublished)
        XCTAssertFalse(r.has("gh release delete"))
    }

    func testEveryPlatformsFileMustBeThere() throws {
        for name in names("1.0.0") {
            try? FileManager.default.removeItem(at: dist.appendingPathComponent(name))
            assertRefused(try release(missing: name), "dist/\(name) is missing")
        }
    }

    func testFilesThatFailTheirCheckAreRefused() throws {
        assertRefused(try release(filesOK: false), "bad files")
    }

    /// MAC-75: the repository is public and Check for Updates installs only Inkpad++, so a personal build is never released.
    func testAPersonalBuildIsRefusedByItsTitle() throws {
        assertRefused(try release(title: "upstream"), "not titled Inkpad++")
    }

    func testAPackageOfAnotherVersionIsRefused() throws {
        assertRefused(try release("1.0.1", packageVersion: "1.0.0"), "it is not version 1.0.1")
    }

    func testAPackageSignedByAnotherTeamIsRefused() throws {
        assertRefused(try release(team: "ABCDE12345"), "not signed with the team's Developer ID Installer")
    }

    func testAPackageThatIsNotNotarizedIsRefused() throws {
        assertRefused(try release(notarized: false), "it is not notarized")
    }

    func testAnAppSignedWithAnotherKeyIsRefused() throws {
        assertRefused(try release(signer: String(repeating: "0", count: 64)), "not signed with Inkpad's release key")
    }

    func testAnUnpushedCommitIsNotReleased() throws {
        assertRefused(try release(pushed: false), "is not pushed")
    }
}
