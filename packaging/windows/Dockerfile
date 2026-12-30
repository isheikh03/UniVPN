# Tools for build.sh: Wine runs the packager of the Java for Windows, and wixl makes the installer.
FROM ubuntu:26.04
RUN apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends wine wine64 msitools wixl nsis xvfb openbox xdotool imagemagick fonts-dejavu-core && rm -rf /var/lib/apt/lists/*
RUN useradd -m u
USER u
ENV WINEDEBUG=-all XDG_RUNTIME_DIR=/tmp
