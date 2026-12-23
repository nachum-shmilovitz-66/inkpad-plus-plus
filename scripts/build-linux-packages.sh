#!/bin/bash
# Builds, tests and packages the Linux version of Inkpad++ on the Mac, in Docker, for both
# architectures (MAC-97). This is what .github/workflows/linux.yml did on GitHub until 2026-12-20,
# step for step: GitHub Actions is only for Windows builds now (~/claude/wisdom/ci-on-the-mac.md).
#
# Per architecture, one container at a time:
#   1. build the build image (Linux/Dockerfile) for that platform
#   2. get appimagetool for that architecture (build/tools/appimagetool-<arch>)
#   3. scripts/package-linux.sh in the image: the full Linux test suite, then the release build,
#      dist/inkpad_<v>_<amd64|arm64>.deb and dist/Inkpad++-<v>-<x86_64|aarch64>.AppImage
#   4. smoke test: install the .deb into a clean ubuntu:24.04, run `inkpad --version`, check the
#      desktop entry
#
# Usage: scripts/build-linux-packages.sh [all|arm64|x64]      (default: all)
# Then attach the four packages to the release by hand:
#   gh release upload v<version> dist/inkpad_<v>_*.deb dist/Inkpad++-<v>-*.AppImage --clobber
#
# Apple silicon runs the arm64 container natively; x86_64 runs under Rosetta and takes longer.
# Docker Desktop is started if it is not running and quit again at the end (only if this script
# started it). The containers use LINUX_BUILD_CPUS cores (default 4) so the Mac stays usable.
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/.." && pwd)
WHICH=${1:-all}
CPUS=${LINUX_BUILD_CPUS:-4}
case $WHICH in
  all) ARCHES="arm64 x64" ;;
  arm64|x64) ARCHES=$WHICH ;;
  *) echo "usage: $0 [all|arm64|x64]" >&2; exit 2 ;;
esac
cd "$ROOT"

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

  echo "== $MACHINE: appimagetool"
  mkdir -p build/tools
  TOOL=build/tools/appimagetool-$MACHINE
  if [[ ! -x $TOOL ]]; then
    curl -fsSL -o "$TOOL.download" \
      "https://github.com/AppImage/appimagetool/releases/download/continuous/appimagetool-$MACHINE.AppImage"
    chmod +x "$TOOL.download"
    mv "$TOOL.download" "$TOOL"
  fi
  echo "   sha256 $(shasum -a 256 "$TOOL" | cut -d' ' -f1)"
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
    -e APPIMAGETOOL="/src/$RUN_TOOL" -e APPIMAGE_EXTRACT_AND_RUN=1 \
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
echo "Attach them to the release: gh release upload v<version> <the files above> --clobber"
