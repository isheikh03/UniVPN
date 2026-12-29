# Builds the packages, so that the tools for it need not be installed on the computer.
FROM ubuntu:26.04
RUN apt-get update -qq && DEBIAN_FRONTEND=noninteractive apt-get install -y -qq --no-install-recommends \
      binutils rpm squashfs-tools desktop-file-utils ca-certificates curl >/dev/null
# The start of every AppImage. Pinned, because it runs on the user's computer.
RUN curl -sSfL -o /runtime https://github.com/AppImage/type2-runtime/releases/download/20251108/runtime-x86_64 \
 && echo "2fca8b443c92510f1483a883f60061ad09b46b978b2631c807cd873a47ec260d  /runtime" | sha256sum -c --quiet
