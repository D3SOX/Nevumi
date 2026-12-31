#!/usr/bin/env python3
"""Build the pinned audio backend: libmpv and the ffmpeg tool, with the libraries they need linked in."""
import argparse
import ctypes
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tarfile
import urllib.request

ROOT = Path(__file__).resolve().parent.parent
VERSION = "0.42.0"
SOURCE_URL = "https://codeload.github.com/mpv-player/mpv/tar.gz/b0841e8c4d156b8403dc1876c4cbd9011eb583f3"
SOURCE_SHA256 = "a4a79fa6ca728762ac407734b0f93dbcbba250c3bb3bf97b77a342042be802e4"
# Windows and macOS have no system packages to rely on, and those of the Ubuntu release that the AppImage is built on are too old for mpv,
# so these are linked into libmpv and the ffmpeg tool, in this order:
# name, repository, release tag, its commit and the archive's checksum.
LIBRARIES = [
    ("freetype", "freetype/freetype", "VER-2-15-0", "37515cf56ba3349656049edbed89ffc6f6466f2d", "9efee8b0508e142f38d1c7e2e192d3e5041aa4bbf6c2ab1a901518211f76a914"),
    ("fribidi", "fribidi/fribidi", "v1.0.18", "15393e4937aa95bcf865d92143735746aeb654fa", "3e8c03cf8182ff3570a3696c7efd3c456f1fcf288a509b588abe67fc2ff4f630"),
    ("harfbuzz", "harfbuzz/harfbuzz", "15.2.0", "ed51d202cfd0c29372d3ee056eb0dc715688a410", "e427eb8c7ca5f0911dc008273b59257fa1bc718f00c296daf163b5c763f38d62"),
    ("libass", "libass/libass", "0.17.5", "4a05d8127f525943ebf45fdc6497c9e665947f0d", "3546ecc8748c62e100a9dd18e52ea2d17d7facedf89cfcad97000ad60b1bce2b"),
    ("libplacebo", "haasn/libplacebo", "v7.387.0", "275f7dea27924cdd34ab2e6c20e448b6bc4fab65", "adbca47395410ada01414bc527e0103c716b9b758be857464c40e5ff0ec695be"),
    ("ffmpeg", "FFmpeg/FFmpeg", "n9.1", "74e4393595cf2b5857f0da925c4e0dd74ea306e5", "4ae3618b0d38a14bb8f86a6b90de63c4b6b55d4de8e812a4900d07d2188b54de"),
]
# libplacebo compiles against these submodules, which GitHub's archive of it lacks: name, repository, commit and checksum.
SUBMODULES = [
    ("fast_float", "fastfloat/fast_float", "97b54ca9e75f5303507699d27c6b4f4efe4641a1", "2b132274539286e41f37857cac22aa8441d21bd86d55de825a3342b149f66801"),
    ("Vulkan-Headers", "KhronosGroup/Vulkan-Headers", "74d8a6cb930c68ef617b202c3ff3c59d919e086b", "75967a8288ff16044a86d1af462b96d2e75c435937efb75f2bb4102ab0382f29"),
]
# mpv requires the subtitle and video libraries, so they are built without anything Nevumi does not use.
MESON_OPTIONS = {
    "freetype": ["-Dharfbuzz=disabled", "-Dzlib=disabled", "-Dpng=disabled", "-Dbzip2=disabled", "-Dbrotli=disabled"],
    "fribidi": ["-Ddocs=false", "-Dbin=false", "-Dtests=false"],
    "harfbuzz": ["-Dauto_features=disabled", "-Dfreetype=enabled",
                 *(f"-D{part}=disabled" for part in ["raster", "vector", "gpu", "subset", "tests", "utilities"])],
    "libass": ["-Dauto_features=disabled", "-Drequire-system-font-provider=false"],
    "libplacebo": ["-Dauto_features=disabled", "-Ddemos=false"],
}
WINDOWS, MACOS = sys.platform == "win32", sys.platform == "darwin"
# Built files are kept until this script, with its versions and options, changes.
REVISION = hashlib.sha256(Path(__file__).read_bytes()).hexdigest()
JOBS = str(min(os.cpu_count() or 1, 4))
if MACOS:
    # Go 1.27's oldest supported version. Every compiler this script or its importers start reads it.
    os.environ.setdefault("MACOSX_DEPLOYMENT_TARGET", "13.0")


def download(name, url, checksum):
    archive = ROOT / ".test-environment/native-sources" / name
    archive.parent.mkdir(parents=True, exist_ok=True)
    if not archive.exists():
        partial = archive.with_suffix(".part")
        with urllib.request.urlopen(url, timeout=60) as source, partial.open("wb") as output:
            shutil.copyfileobj(source, output)
        partial.replace(archive)
    # The AppImage's Ubuntu release has Python 3.10, which lacks hashlib.file_digest.
    if hashlib.sha256(archive.read_bytes()).hexdigest() != checksum:
        raise RuntimeError(f"{name}: checksum mismatch")
    return archive


def source_archive():
    return download(f"mpv-{VERSION}-source.tar.gz", SOURCE_URL, SOURCE_SHA256)


def library_archives():
    sources = LIBRARIES + [(name, repository, commit[:12], commit, checksum) for name, repository, commit, checksum in SUBMODULES]
    return {name: download(f"{name}-{label}-source.tar.gz", f"https://codeload.github.com/{repository}/tar.gz/{commit}", checksum)
            for name, repository, label, commit, checksum in sources}


def unpack(archive, source):
    if source.exists():
        return
    unpacked = source.with_name(source.name + "-unpacked")
    shutil.rmtree(unpacked, ignore_errors=True)
    with tarfile.open(archive) as contents:
        contents.extractall(unpacked, filter="data")
    next(unpacked.iterdir()).rename(source)
    unpacked.rmdir()


def meson(source, output, prefix, options, environment=None):
    setup = ["meson", "setup"]
    if (output / "build.ninja").exists():
        setup.append("--reconfigure")
    subprocess.run([*setup, str(output), str(source), "--prefix", str(prefix), "--libdir=lib", "--buildtype=release", *options],
                   env=environment, check=True)
    subprocess.run(["meson", "compile", "-C", str(output), "-j", JOBS], env=environment, check=True)
    subprocess.run(["meson", "install", "-C", str(output)], env=environment, check=True)


def copy_licenses(source, target):
    target.mkdir(parents=True, exist_ok=True)
    for document in source.iterdir():
        if document.is_file() and document.name.lower().startswith(("license", "copying", "copyright")):
            shutil.copyfile(document, target / document.name)


def build_ffmpeg(source, output, prefix, environment):
    """Builds every decoder, but only the encoders, devices and formats Nevumi reads from the ffmpeg tool."""
    platform = ["--enable-schannel", "--disable-pthreads", "--enable-w32threads", "--extra-ldflags=-static", "--pkg-config-flags=--static",
                "--enable-indev=dshow"] if WINDOWS \
        else ["--enable-securetransport", "--enable-avfoundation", "--enable-indev=avfoundation"] if MACOS \
        else ["--enable-version3", "--enable-openssl", "--enable-indev=v4l2"]
    if not shutil.which("nasm"):
        platform.append("--disable-x86asm")
    output.mkdir(exist_ok=True)
    # MSYS2's shell runs the configure script, which only understands forward slashes.
    subprocess.run(["sh", (source / "configure").as_posix(), f"--prefix={prefix.as_posix()}", "--disable-autodetect", "--enable-zlib", "--enable-pic",
                    "--disable-debug", "--disable-doc", "--disable-programs", "--enable-ffmpeg", "--disable-indevs", "--disable-outdevs",
                    # Generated pictures stand in for a camera in tests.
                    "--enable-indev=lavfi",
                    "--disable-encoders", "--enable-encoder=pcm_f32le,rawvideo", "--disable-muxers", "--enable-muxer=pcm_f32le,rawvideo", *platform],
                   cwd=output, env=environment, check=True)
    subprocess.run(["make", f"-j{JOBS}", "install"], cwd=output, env=environment, check=True)


def build_libraries(prefix):
    """Builds static libraries and the ffmpeg tool into [prefix], and returns the environment that finds them."""
    environment = dict(os.environ, PKG_CONFIG_PATH=str(prefix / "lib/pkgconfig"))
    directory = ROOT / "shared/build/native/mpv/libraries"
    archives = library_archives()
    for name, _, tag, *_ in LIBRARIES:
        work = directory / f"{name}-{tag}"
        done = prefix / "installed" / name
        if done.is_file() and done.read_text() == REVISION:
            continue
        work.mkdir(parents=True, exist_ok=True)
        source = work / "source"
        unpack(archives[name], source)
        if name == "ffmpeg":
            build_ffmpeg(source, work / "build", prefix, environment)
        elif name == "libplacebo":
            for submodule, *_ in SUBMODULES:
                target = source / "3rdparty" / submodule
                # The archive has an empty folder in its place.
                if target.is_dir() and not any(target.iterdir()):
                    target.rmdir()
                unpack(archives[submodule], target)
                copy_licenses(target, prefix / "share/licenses" / submodule)
        if name in MESON_OPTIONS:
            meson(source, work / "build", prefix, ["--default-library=static", *MESON_OPTIONS[name]], environment)
        if name == "libplacebo" and not MACOS:
            # mpv links with the C compiler, so libplacebo has to name the C++ runtime it uses.
            package = prefix / "lib/pkgconfig/libplacebo.pc"
            package.write_text(package.read_text().replace("-lplacebo", "-lplacebo -lstdc++"))
        copy_licenses(source, prefix / "share/licenses" / name)
        done.parent.mkdir(parents=True, exist_ok=True)
        done.write_text(REVISION)
    return environment


def build_once(prefix):
    """Builds into [prefix] unless this version of the script already did, so CI only has to cache that folder."""
    marker = prefix / "built-by"
    if marker.is_file() and marker.read_text() == REVISION:
        return
    build(prefix)
    marker.write_text(REVISION)


def build(prefix):
    directory = ROOT / "shared/build/native/mpv" / VERSION
    directory.mkdir(parents=True, exist_ok=True)
    source = directory / "source"
    unpack(source_archive(), source)
    if MACOS:
        # mpv only compiles this file for its Cocoa interface, although its Core Audio output uses it as well.
        recipe, coreaudio = source / "meson.build", "sources += files('audio/out/ao_coreaudio.c',"
        text = recipe.read_text()
        if "'osdep/utils-mac.c', 'audio/out" not in text:
            if coreaudio not in text:
                raise RuntimeError("mpv's Core Audio sources changed; update scripts/build_mpv.py")
            recipe.write_text(text.replace(coreaudio, "sources += files('osdep/utils-mac.c', 'audio/out/ao_coreaudio.c',"))
    options = ["-Dprefer_static=true", "-Dwasapi=enabled", "-Dwin32-threads=enabled", "-Dc_link_args=-static", "-Dcpp_link_args=-static"] if WINDOWS \
        else ["-Dprefer_static=true", "-Dcoreaudio=enabled"] if MACOS \
        else ["-Dpulse=enabled", "-Dalsa=enabled", "-Dc_link_args=-Wl,-Bsymbolic,--exclude-libs,ALL"]
    environment = build_libraries(prefix)
    if not (WINDOWS or MACOS):
        # The static libraries still have to name what they need, but Ubuntu's own libraries, such as OpenSSL, stay shared, so that
        # each AppImage gets their current version instead of the one that this build was cached with.
        environment["PKG_CONFIG"] = "pkg-config --static"
    meson(source, directory / "build", prefix, ["-Dauto_features=disabled", "-Dcplayer=false", "-Dlibmpv=true", "-Dgl=disabled", "-Dbuild-date=false",
                                               *options], environment)
    if not WINDOWS:
        # Java resolves symbols when they are first used, so a missing one would only crash the player later. Python resolves all of them.
        ctypes.CDLL(str(prefix / "lib" / ("libmpv.2.dylib" if MACOS else "libmpv.so.2")), mode=os.RTLD_NOW)
    licenses = prefix / "share/licenses/mpv"
    licenses.mkdir(parents=True, exist_ok=True)
    for name in ["Copyright", "LICENSE.GPL", "LICENSE.LGPL"]:
        shutil.copyfile(source / name, licenses / name)
    print(f"Built mpv {VERSION} at {prefix}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--prefix", type=Path, required=True)
    build_once(parser.parse_args().prefix.resolve())
