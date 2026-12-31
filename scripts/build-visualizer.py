#!/usr/bin/env python3
"""Build the desktop's native libraries and stage them with what they need at runtime."""
import argparse
import os
from pathlib import Path
import shutil
import subprocess
import sys

import build_mpv

ROOT = Path(__file__).resolve().parent.parent
WINDOWS, MACOS = sys.platform == "win32", sys.platform == "darwin"


def stage_licenses(source: Path, target: Path):
    for document in source.rglob("*"):
        if document.is_file() and document.name.lower().startswith(("license", "copying")):
            destination = target / document.relative_to(source)
            destination.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(document, destination)


def build(output: Path, build_type: str):
    directory = ROOT / "shared/build/native" / ("windows" if WINDOWS else "macos" if MACOS else "linux")
    subprocess.run(["cmake", "-S", str(ROOT / "native"), "-B", str(directory), "-G", "Ninja",
                    f"-DCMAKE_BUILD_TYPE={build_type}"], check=True)
    subprocess.run(["cmake", "--build", str(directory), "--parallel", str(min(os.cpu_count() or 1, 4))], check=True)
    output.mkdir(parents=True, exist_ok=True)
    components = ["projectm", "projectm_eval"]
    if WINDOWS or MACOS:
        # Linux packages use the system's mpv, FFmpeg and SDL. scripts/package-appimage.py adds them to the AppImage.
        prefix = ROOT / "shared/build/native/mpv/prefix"
        build_mpv.build_once(prefix)
        libraries = [directory / name for name in (["nevumi_visualizer.dll", "nevumi_system.dll"] if WINDOWS
                                                   else ["libnevumi_visualizer.dylib", "libnevumi_system.dylib"])]
        libraries += [prefix / "bin/libmpv-2.dll", prefix / "bin/ffmpeg.exe"] if WINDOWS else [prefix / "lib/libmpv.2.dylib", prefix / "bin/ffmpeg"]
        shutil.copytree(prefix / "share/licenses", output / "licenses", dirs_exist_ok=True)
        components.append("sdl2")
        if WINDOWS:
            # MSYS2's Python lives next to the libraries that are linked in.
            for package in ["cppwinrt", "glew", "zlib"]:
                shutil.copytree(Path(sys.prefix) / "share/licenses" / package, output / "licenses" / package, dirs_exist_ok=True)
    else:
        libraries = [directory / "libnevumi_visualizer.so"] + list(directory.glob("_deps/projectm-build/src/libprojectM/libprojectM-4.so*"))
        if len(libraries) < 2:
            raise RuntimeError("The visualizer's shared libraries were not built")
    for library in libraries:
        shutil.copy(library, output / library.name)
    for component in components:
        stage_licenses(directory / "_deps" / f"{component}-src", output / "licenses" / component)
    subprocess.run([sys.executable, str(ROOT / "scripts/build-tailscale.py"), "--output", str(output)], check=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--build-type", choices=["Release", "RelWithDebInfo"], default=os.environ.get("NEVUMI_NATIVE_BUILD_TYPE", "Release"))
    args = parser.parse_args()
    build(args.output.resolve(), args.build_type)
