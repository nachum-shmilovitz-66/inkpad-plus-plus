#!/usr/bin/env bash
# Tests, builds, signs and checks the Android release on this Mac: scripts/release-android.sh -> dist/Inkpad++-<version>.apk
# Nothing is published. The key is ~/.config/inkpad/inkpad-release.jks, its password is in the Keychain (service
# inkpad-release-key, account inkpad). Lose either and no update installs over an earlier release: keep a backup of both.
#   INKPAD_VERSION=1.1.10 scripts/release-android.sh <folder>   another version and place, for trying an update
#   BUILD_JOBS=2 scripts/release-android.sh          at most 2 Gradle workers, when the Mac is busy
set -euo pipefail
cd "$(dirname "$0")/.."
stop() { echo "error: $1" >&2; exit 1; }
# Public: the installed apps accept an update only with the certificate they were signed with.
SIGNER=0ac2aac245e59459f85cf926aff875f2e903647e53a2c35326cd70a964fc4009

export JAVA_HOME="${JAVA_HOME:-/Applications/Android Studio.app/Contents/jbr/Contents/Home}"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
tools=$(ls -d "$ANDROID_HOME"/build-tools/* | sort -V | tail -1)
version=${INKPAD_VERSION:-$(sed -n 's/.*MARKETING_VERSION: "\(.*\)"/\1/p' project.yml | head -1)}
out=${1:-dist}
apk="$out/Inkpad++-$version.apk"
built=Android/app/build/outputs/apk/release/app-release.apk
# An engine from before a patch or a new upstream version must not ship.
inputs=$(scripts/build-deps-android.sh --inputs)
for abi in arm64-v8a x86_64; do
  [ "$(cat "build/android-deps/$abi/inputs.sha256" 2>/dev/null)" = "$inputs" ] ||
    stop "The engine for $abi is missing or older than its sources: run scripts/build-deps-android.sh"
done
scripts/gen-android-sources.py --check

cd Android
rm -rf app/build/test-results/testDebugUnitTest
./gradlew --no-daemon --max-workers="${BUILD_JOBS:-4}" -q testDebugUnitTest lintRelease
python3 -I - <<'P' || stop "No unit test ran"
import glob, sys, xml.etree.ElementTree as ET
r = [ET.parse(p).getroot() for p in glob.glob("app/build/test-results/testDebugUnitTest/*.xml")]
counts = {k: sum(int(x.get(k, 0)) for x in r) for k in ("tests", "failures", "errors", "skipped")}
print(", ".join(f"{n} {k}" for k, n in counts.items()))
sys.exit(counts["tests"] <= counts["skipped"])
P
password=$(security find-generic-password -s inkpad-release-key -a inkpad -w 2>/dev/null) && [ -n "$password" ] ||
  stop "The key's password can't be read from the Keychain (service inkpad-release-key, account inkpad)"
# Only the build that signs sees the password; no process stays behind with it, so no Kotlin compile daemon is started either.
INKPAD_VERSION=$version INKPAD_KEYSTORE="$HOME/.config/inkpad/inkpad-release.jks" \
INKPAD_KEY_PASSWORD=$password \
  ./gradlew --no-daemon --max-workers="${BUILD_JOBS:-4}" -q -Pkotlin.compiler.execution.strategy=in-process assembleRelease
unset password
cd ..

# The APK gets its name in the output folder only after it passed the checks.
# Each output is captured first, so that a tool that fails stops the script instead of passing the check.
certs=$("$tools/apksigner" verify --print-certs "$built" 2>/dev/null) || stop "The signature is not valid"
badging=$("$tools/aapt2" dump badging "$built")
[ "$(sed -n 's/^.*certificate SHA-256 digest: //p' <<<"$certs" | sort -u)" = "$SIGNER" ] || stop "Wrong signer"
grep -q "package: name='app.inkpad.inkpad' .*versionName='$version'" <<<"$badging" || stop "Wrong package or version"
if grep -q application-debuggable <<<"$badging"; then stop "The release is debuggable"; fi
grep -q "native-code: 'arm64-v8a' 'x86_64'" <<<"$badging" || stop "The engine is missing for a processor"
[ "$(sed -n "s/^uses-permission: name='\(.*\)'/\1/p" <<<"$badging" | grep -v DYNAMIC_RECEIVER | sort | tr '\n' ' ')" = \
  "android.permission.ACCESS_NETWORK_STATE android.permission.INTERNET android.permission.REQUEST_INSTALL_PACKAGES " ] || stop "Unexpected permissions"
"$tools/zipalign" -c -P 16 4 "$built" >/dev/null || stop "Not aligned for 16 KB pages"

mkdir -p "$out"
cp "$built" "$out/.unfinished.apk"
mv "$out/.unfinished.apk" "$apk"
echo "$apk  $(stat -f %z "$apk") bytes  sha256 $(shasum -a 256 "$apk" | cut -d' ' -f1)"
