#!/bin/bash
# Builds, tests and packages the Linux version of Inkpad++ on the Mac, in Docker, for both
# architectures (MAC-97). This is what .github/workflows/linux.yml did on GitHub until 2026-12-20,
# step for step: GitHub Actions is only for Windows builds now (~/claude/wisdom/ci-on-the-mac.md).
#
# Per architecture, one container at a time:
#   1. build the build image (Linux/Dockerfile) for that platform
#   2. get appimagetool and the AppImage runtime for that architecture (build/tools): fixed releases,
#      used only when their SHA-256 is the one written here
#   3. scripts/package-linux.sh in the image: the full Linux test suite, then the release build,
#      dist/inkpad_<v>_<amd64|arm64>.deb and dist/Inkpad++-<v>-<x86_64|aarch64>.AppImage
#   4. smoke test: install the .deb into a clean ubuntu:24.04, run `inkpad --version`, check the
#      desktop entry
#
# Usage: scripts/build-linux-packages.sh [all|arm64|x64]      (default: all)
#        scripts/build-linux-packages.sh tools                (only step 2, for both; no Docker)
# The release script (see "deploy patch" in CLAUDE.md) publishes the four packages with the other files.
#
# Apple silicon runs the arm64 container natively; x86_64 runs under Rosetta and takes longer.
# Docker Desktop is started if it is not running and quit again at the end (only if this script
# started it). The containers use LINUX_BUILD_CPUS cores (default 4) so the Mac stays usable.
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/.." && pwd)
WHICH=${1:-all}
CPUS=${LINUX_BUILD_CPUS:-4}
case $WHICH in
  all|tools) ARCHES="arm64 x64" ;;
  arm64|x64) ARCHES=$WHICH ;;
  *) echo "usage: $0 [all|arm64|x64|tools]" >&2; exit 2 ;;
esac
cd "$ROOT"

# --- The AppImage tools ---
# To move to a newer release, take the digests GitHub publishes for its files:
#   gh api repos/AppImage/appimagetool/releases/tags/<tag> --jq '.assets[] | "\(.name) \(.digest)"'
# The runtime (AppImage/type2-runtime) is the part of the AppImage that runs on the user's computer;
# without --runtime-file appimagetool downloads whatever is newest, unchecked.
APPIMAGETOOL_VERSION=1.9.1
RUNTIME_VERSION=20251108
tool_sha256() {
  case $1 in
    appimagetool-aarch64) echo f0837e7448a0c1e4e650a93bb3e85802546e60654ef287576f46c71c126a9158 ;;
    appimagetool-x86_64)  echo ed4ce84f0d9caff66f50bcca6ff6f35aae54ce8135408b3fa33abfc3cb384eb0 ;;
    runtime-aarch64)      echo 00cbdfcf917cc6c0ff6d3347d59e0ca1f7f45a6df1a428a0d6d8a78664d87444 ;;
    runtime-x86_64)       echo 2fca8b443c92510f1483a883f60061ad09b46b978b2631c807cd873a47ec260d ;;
  esac
}
has_sha256() { [[ -n $2 && -f $1 && $(shasum -a 256 "$1" | cut -d' ' -f1) == "$2" ]]; }

# fetch_checked <url> <file> <sha256>: downloads the file unless the right one is there already.
fetch_checked() {
  if ! has_sha256 "$2" "$3"; then
    rm -f "$2" "$2.download"
    curl -fsSL --proto '=https' --proto-redir '=https' -o "$2.download" "$1"
    if ! has_sha256 "$2.download" "$3"; then
      echo "$1: SHA-256 is $(shasum -a 256 "$2.download" | cut -d' ' -f1), expected ${3:-(none given)}; not used" >&2
      rm -f "$2.download"
      return 1
    fi
    mv "$2.download" "$2"
  fi
  echo "   $(basename "$2") sha256 $3"
}

fetch_tools() {
  local machine=$1
  mkdir -p build/tools
  TOOL=build/tools/appimagetool-$APPIMAGETOOL_VERSION-$machine
  RUNTIME=build/tools/runtime-$RUNTIME_VERSION-$machine
  fetch_checked "https://github.com/AppImage/appimagetool/releases/download/$APPIMAGETOOL_VERSION/appimagetool-$machine.AppImage" \
    "$TOOL" "$(tool_sha256 "appimagetool-$machine")" || return 1
  fetch_checked "https://github.com/AppImage/type2-runtime/releases/download/$RUNTIME_VERSION/runtime-$machine" \
    "$RUNTIME" "$(tool_sha256 "runtime-$machine")" || return 1
  chmod +x "$TOOL"
}

if [[ $WHICH == tools ]]; then
  for M in aarch64 x86_64; do fetch_tools $M; done
  exit 0
fi

# --- Docker Desktop: only while this runs ---
STARTED_DOCKER=0
quit_docker() {
  if [[ $STARTED_DOCKER == 1 ]]; then
    echo "== quitting Docker Desktop (this script started it)"
    osascript -e 'quit app "Docker Desktop"' >/dev/null 2>&1 || true
  fi
}
trap quit_docker EXIT
if ! docker info >/dev/null 2>&1; then
  echo "== starting Docker Desktop"
  open -g -a Docker
  STARTED_DOCKER=1
  for _ in $(seq 1 90); do docker info >/dev/null 2>&1 && break; sleep 2; done
  docker info >/dev/null 2>&1 || { echo "Docker Desktop did not start" >&2; exit 1; }
fi
# Cap the containers' cores: build-deps-linux.sh and swift build size their jobs from nproc.
VM_CPUS=$(docker info --format '{{.NCPU}}')
(( CPUS > VM_CPUS )) && CPUS=$VM_CPUS
CPUSET=0-$((CPUS - 1))

# --- The upstream source (pinned commit) ---
zsh scripts/fetch-vendor.sh

for A in $ARCHES; do
  case $A in
    arm64) PLATFORM=linux/arm64; MACHINE=aarch64; DEB_ARCH=arm64 ;;
    x64)   PLATFORM=linux/amd64; MACHINE=x86_64;  DEB_ARCH=amd64 ;;
  esac
  IMAGE=inkpad-linux:$DEB_ARCH
  echo "== $MACHINE: build image $IMAGE"
  # Ubuntu's mirrors answer 404 / size mismatches while they sync: try again after a pause.
  ok=0
  for attempt in 1 2 3 4; do
    if docker build --platform "$PLATFORM" -t "$IMAGE" Linux; then ok=1; break; fi
    echo "warning: docker build failed (attempt $attempt); retrying in 90 s" >&2
    sleep 90
  done
  [[ $ok == 1 ]] || { echo "docker build failed for $MACHINE" >&2; exit 1; }

  echo "== $MACHINE: appimagetool and the AppImage runtime"
  fetch_tools "$MACHINE"
  RUN_TOOL=$TOOL
  if [[ $MACHINE == x86_64 && $(uname -m) == arm64 ]]; then
    # Under Rosetta an AppImage fails with "Exec format error": it writes AI\x02 into its ELF header
    # at byte 8. A copy with those 3 bytes zeroed runs (extracted, as it does anyway).
    RUN_TOOL=$TOOL.rosetta
    cp "$TOOL" "$RUN_TOOL"
    printf '\0\0\0' | dd of="$RUN_TOOL" bs=1 seek=8 count=3 conv=notrunc status=none
  fi

  echo "== $MACHINE: build, test and package"
  # No FUSE in the container: appimagetool runs extracted.
  docker run --rm --platform "$PLATFORM" --cpuset-cpus "$CPUSET" -v "$ROOT":/src \
    -e APPIMAGETOOL="/src/$RUN_TOOL" -e APPIMAGE_RUNTIME="/src/$RUNTIME" -e APPIMAGE_EXTRACT_AND_RUN=1 \
    "$IMAGE" scripts/package-linux.sh

  echo "== $MACHINE: check the .deb installs and runs"
  # apt is retried while Ubuntu's mirrors sync; a broken package fails all four attempts.
  ok=0
  for attempt in 1 2 3 4; do
    if docker run --rm --platform "$PLATFORM" --cpuset-cpus "$CPUSET" -v "$ROOT/dist":/dist ubuntu:24.04 sh -c "
        apt-get update -qq && apt-get install -y -qq /dist/inkpad_*_$DEB_ARCH.deb >/dev/null &&
        inkpad --version && test -f /usr/share/applications/app.inkpad.Inkpad.desktop"; then
      ok=1; break
    fi
    echo "warning: install check failed (attempt $attempt); retrying in 90 s" >&2
    sleep 90
  done
  [[ $ok == 1 ]] || { echo "install check failed for $MACHINE" >&2; exit 1; }
done

echo "== done:"
ls -l dist/inkpad_*.deb dist/Inkpad++-*.AppImage 2>/dev/null || true
echo "scripts/github-release.sh <version> publishes them together with the other files."
