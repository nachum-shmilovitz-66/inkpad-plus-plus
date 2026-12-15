# Build and test image for the Linux version of Inkpad++ (MAC-90). The repository is mounted at /src:
#   docker build -t inkpad-linux Linux
#   docker run --rm -v "$PWD":/src inkpad-linux scripts/build-linux.sh
FROM swift:latest
RUN apt-get update \
 && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
      libgtk-3-dev pkg-config make perl \
      xvfb xauth x11-apps imagemagick dbus-x11 at-spi2-core \
      fonts-dejavu-core fonts-noto-core \
 && rm -rf /var/lib/apt/lists/*
WORKDIR /src
