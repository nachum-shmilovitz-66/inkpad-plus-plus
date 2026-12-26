#!/bin/bash
# Archive, export and upload Inkpad++ for iPhone and iPad to TestFlight (MAC-106).
#
#   scripts/release-ios.sh            tests, archive, export, upload, wait for processing
#   NO_UPLOAD=1 scripts/release-ios.sh   stops after the export (dist/Inkpad++-<v>.ipa)
#
# The version is project.yml's MARKETING_VERSION (the Mac's); the build number is one more than
# the highest in App Store Connect. Needs, once: the App Store Connect app record (made by hand)
# and `python3 iOS/Release/asc.py setup` (bundle id + App Store profile). The API key stays in
# ~/.appstoreconnect/private_keys (see iOS/Release/asc.py).
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
rm -rf "${TMPDIR:-/tmp}"/inkpad-ios-release*  # earlier runs' archives
OUT=$(mktemp -d "${TMPDIR:-/tmp}/inkpad-ios-release.XXXXXX")
mkdir -p dist
export ASC_KEY_ID="${ASC_KEY_ID:-PY49685HK7}"
ISSUER=fd8eb9b6-258a-4fd7-9586-c43b37aa1e7c
if [ -z "${SSL_CERT_FILE:-}" ]; then
    SSL_CERT_FILE=$(python3 -c "import certifi;print(certifi.where())" 2>/dev/null) && export SSL_CERT_FILE || unset SSL_CERT_FILE
fi
VERSION=$(sed -n 's/^ *MARKETING_VERSION: *"\{0,1\}\([0-9.]*\)"\{0,1\}/\1/p' project.yml | head -1)

if [ -z "${NO_UPLOAD:-}" ]; then
    python3 iOS/Release/asc.py check
    BUILD=$(python3 iOS/Release/asc.py next-build)
    python3 iOS/Release/asc.py install-profile
else
    BUILD="${BUILD:-1}"
fi
echo "Inkpad++ iOS $VERSION build $BUILD"

scripts/build-deps-ios.sh iphoneos > "$OUT/deps.log" 2>&1 || { tail -5 "$OUT/deps.log"; exit 1; }
(cd iOS && xcodegen -q)

if [ -z "${SKIP_TESTS:-}" ]; then
    echo "testing…"
    SIM=$(xcrun simctl list devices available | sed -n 's/.*iPhone[^(]*(\([0-9A-F-]\{36\}\)).*/\1/p' | head -1)
    xcodebuild test -project iOS/InkpadIOS.xcodeproj -scheme "Inkpad++ iOS" -destination "id=$SIM" \
        -parallel-testing-enabled NO -derivedDataPath build/dd-ios > "$OUT/test.log" 2>&1 \
        || { grep -E "error:|failed \(" "$OUT/test.log" | head -10; exit 1; }
    grep -E "Executed [0-9]+ tests" "$OUT/test.log" | tail -1
fi

echo "archiving…"
xcodebuild -project iOS/InkpadIOS.xcodeproj -scheme "Inkpad++ iOS" -configuration Release \
    -archivePath "$OUT/Inkpad.xcarchive" -destination 'generic/platform=iOS' \
    MARKETING_VERSION="$VERSION" CURRENT_PROJECT_VERSION="$BUILD" ${ARCHIVE_FLAGS:-} \
    archive > "$OUT/archive.log" 2>&1
grep -q "ARCHIVE SUCCEEDED" "$OUT/archive.log" || { grep -E "error:" "$OUT/archive.log" | head -5; tail -3 "$OUT/archive.log"; exit 1; }
[ -n "${ARCHIVE_ONLY:-}" ] && { echo "archived: $OUT/Inkpad.xcarchive"; exit 0; }

echo "exporting…"
xcodebuild -exportArchive -archivePath "$OUT/Inkpad.xcarchive" \
    -exportOptionsPlist iOS/Release/ExportOptions.plist -exportPath "$OUT/export" > "$OUT/export.log" 2>&1
grep -q "EXPORT SUCCEEDED" "$OUT/export.log" || { tail -5 "$OUT/export.log"; exit 1; }
IPA=$(ls "$OUT"/export/*.ipa | head -1)
rm -f dist/Inkpad++-*.ipa
cp "$IPA" "dist/Inkpad++-$VERSION.ipa"
echo "exported dist/Inkpad++-$VERSION.ipa"
[ -n "${NO_UPLOAD:-}" ] && exit 0

echo "uploading…"
APP_ID=$(python3 -c "import sys; sys.path.insert(0,'iOS/Release'); import asc; print(asc.app_id())")
xcrun altool --upload-app -f "dist/Inkpad++-$VERSION.ipa" -t ios --apple-id "$APP_ID" \
    --apiKey "$ASC_KEY_ID" --apiIssuer "$ISSUER" > "$OUT/upload.log" 2>&1 || true  # judged below
grep -q "UPLOAD SUCCEEDED" "$OUT/upload.log" || { echo "UPLOAD FAILED:" >&2; grep "ERROR" "$OUT/upload.log" | tail -5 >&2; exit 1; }
echo "uploaded $VERSION build $BUILD; waiting for Apple to process it…"
python3 iOS/Release/asc.py wait "$BUILD"
echo "TestFlight: Inkpad++ $VERSION build $BUILD is ready for internal testers"
