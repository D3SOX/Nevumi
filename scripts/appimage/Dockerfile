# The AppImage runs on systems whose glibc is at least as new as this one, so it is built on the oldest Ubuntu LTS release with standard support.
FROM ubuntu:22.04@sha256:f8094bc50f643efc04935a4bc01e4050c7e117cfaefc6653c8215aa876f7762f
# FFmpeg, mpv and the visualizer are compiled, secret-tool, pactl and parec go into the AppImage, and the last line starts it for a test.
RUN apt-get update \
    && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
        ca-certificates cmake file g++ make nasm ninja-build pkg-config python3-venv \
        default-jdk libasound2-dev libgl1-mesa-dev libpulse-dev libsdl2-dev libssl-dev zlib1g-dev \
        libsecret-tools pulseaudio-utils \
        dbus fonts-dejavu-core libglib2.0-bin x11-utils xvfb \
    && rm -rf /var/lib/apt/lists/* \
    && python3 -m venv /opt/build-tools \
    && /opt/build-tools/bin/pip install --no-cache-dir meson jinja2
ENV PATH="/opt/build-tools/bin:$PATH" HOME=/tmp
WORKDIR /workspace
