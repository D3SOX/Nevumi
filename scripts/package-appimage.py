#!/usr/bin/env python3
"""Bundle the JVM and media backends in a verified AppImage. Runs in the image from scripts/appimage, whose glibc and libraries it relies on."""
import argparse
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile

from build_mpv import download

ROOT = Path(__file__).resolve().parent.parent
TOOL_VERSION = "1.9.1"
TOOL_SHA256 = "ed4ce84f0d9caff66f50bcca6ff6f35aae54ce8135408b3fa33abfc3cb384eb0"
# Leave the host's libc, C++ runtime and graphics-driver libraries together.
SYSTEM = re.compile(r"^(ld-linux|lib(c|m|dl|pthread|rt|resolv|gcc_s|stdc\+\+)\.so|lib(GL|OpenGL|EGL|GLES|drm|gbm|vulkan|nvidia))")

def elf(path):
    with path.open("rb") as file: return file.read(4) == b"\x7fELF"

def build_visualizer():
    """The distributable's copy may need the newer glibc of the system it was built on."""
    directory = ROOT / "shared/build/native/appimage"
    subprocess.run(["cmake", "-S", str(ROOT / "native"), "-B", str(directory), "-G", "Ninja",
                    f"-DCMAKE_BUILD_TYPE={os.environ.get('NEVUMI_NATIVE_BUILD_TYPE') or 'Release'}"], check=True)
    subprocess.run(["cmake", "--build", str(directory), "--parallel", str(min(os.cpu_count() or 1, 4))], check=True)
    return [directory / "libnevumi_visualizer.so", *directory.glob("_deps/projectm-build/src/libprojectM/libprojectM-4.so*")]

def package(image, output, version, prefix):
    if not (image / "bin/nevumi").is_file(): raise ValueError("Run :desktopApp:createDistributable first")
    if not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+(?:-dev-[a-f0-9]+)?", version): raise ValueError("Invalid package version")
    tool = download(f"appimagetool-{TOOL_VERSION}-x86_64.AppImage",
                    f"https://github.com/AppImage/appimagetool/releases/download/{TOOL_VERSION}/appimagetool-x86_64.AppImage", TOOL_SHA256)
    tool.chmod(0o755)
    visualizer = build_visualizer()
    output.mkdir(parents=True, exist_ok=True)
    destination = output / f"nevumi-{version}-x86_64.AppImage"
    if destination.exists(): raise FileExistsError(destination)
    with tempfile.TemporaryDirectory(prefix="nevumi-appimage-") as temporary:
        app = Path(temporary) / "Nevumi.AppDir"
        shutil.copytree(image, app / "opt/nevumi")
        binaries, libraries = app / "usr/bin", app / "usr/lib"
        binaries.mkdir(parents=True); libraries.mkdir(parents=True)
        for library in visualizer: shutil.copy(library, app / "opt/nevumi/lib/app/resources/native")
        shutil.copy(prefix / "bin/ffmpeg", binaries)
        origins = {Path("/usr/bin") / name for name in ["secret-tool", "pactl", "parec"]}
        for source in origins: shutil.copy(source, binaries)
        shutil.copy(prefix / "lib/libmpv.so.2", libraries)
        (libraries / "libmpv.so").symlink_to("libmpv.so.2")
        pending = [file for file in app.rglob("*") if file.is_file() and elf(file)]
        visited = set()
        while pending:
            binary = pending.pop()
            if binary in visited: continue
            visited.add(binary)
            runtime = app / "opt/nevumi/lib/runtime/lib"
            paths = [libraries, runtime, runtime / "server"]
            result = subprocess.run(["ldd", str(binary)], capture_output=True, text=True,
                                    env=dict(os.environ, LD_LIBRARY_PATH=":".join(map(str, paths))))
            # A library that needs a newer glibc is only reported as an error.
            if "not found" in result.stdout + result.stderr: raise RuntimeError(f"Unresolved dependency for {binary.name}: {result.stdout}{result.stderr}")
            for line in result.stdout.splitlines():
                match = re.match(r"\s*(\S+) => (/\S+) \(", line)
                if not match or SYSTEM.match(match[1]): continue
                source, target = Path(match[2]), libraries / match[1]
                if source.is_relative_to(app) or target.exists(): continue
                shutil.copyfile(source, target)
                pending.append(source); origins.add(source)
        licenses = app / "usr/share/licenses/nevumi"
        licenses.mkdir(parents=True)
        shutil.copyfile(ROOT / "LICENSE", licenses / "LICENSE")
        shutil.copytree(prefix / "share/licenses", licenses, dirs_exist_ok=True)
        for source in origins:
            # /lib is a link to /usr/lib, and packages list their files under either.
            result = subprocess.run(["dpkg-query", "-S", str(source), f"/usr{source}"], capture_output=True, text=True)
            name = result.stdout.split(":", 1)[0]
            if not name: raise RuntimeError(f"No package owns {source}")
            shutil.copyfile(Path("/usr/share/doc") / name / "copyright", licenses / f"{name}.copyright")
        shutil.copyfile(ROOT / "packaging/nevumi.desktop", app / "nevumi.desktop")
        shutil.copyfile(ROOT / "packaging/nevumi.svg", app / "me.d3sox.nevumi.svg")
        (app / ".DirIcon").symlink_to("me.d3sox.nevumi.svg")
        launcher = app / "AppRun"
        launcher.write_text('''#!/bin/sh
nevumi_appdir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
export PATH="$nevumi_appdir/usr/bin:$PATH"
export LD_LIBRARY_PATH="$nevumi_appdir/usr/lib${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"
# The bundled OpenSSL only looks for certificates where Ubuntu keeps them. These are the paths of most distributions, openSUSE and RHEL.
for nevumi_certificates in /etc/ssl/certs/ca-certificates.crt /etc/ssl/ca-bundle.pem /etc/pki/tls/certs/ca-bundle.crt; do
    if [ -z "$SSL_CERT_FILE" ] && [ -f "$nevumi_certificates" ]; then export SSL_CERT_FILE="$nevumi_certificates"; fi
done
exec "$nevumi_appdir/opt/nevumi/bin/nevumi" "$@"
''')
        launcher.chmod(0o755)
        # Reuse the verified tool's embedded runtime rather than fetching a moving nightly runtime.
        offset = int(subprocess.check_output([str(tool), "--appimage-offset"], text=True).strip())
        if not 0 < offset < tool.stat().st_size: raise RuntimeError("Invalid AppImage runtime offset")
        runtime = Path(temporary) / "runtime-x86_64"
        with tool.open("rb") as source: runtime.write_bytes(source.read(offset))
        subprocess.run([str(tool), "--appimage-extract-and-run", "--runtime-file", str(runtime), "--no-appstream", str(app), str(destination)],
                       env=dict(os.environ, ARCH="x86_64", VERSION=version), check=True)
    print("Created " + destination.name)

if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--image", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--version", required=True)
    parser.add_argument("--mpv-prefix", type=Path, required=True, help="where scripts/build_mpv.py installed mpv")
    args = parser.parse_args()
    package(args.image.resolve(), args.output.resolve(), args.version, args.mpv_prefix.resolve())
