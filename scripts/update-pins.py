#!/usr/bin/env python3
"""Updates a version pin that Dependabot cannot track and prints a summary when it changed."""
import argparse
import hashlib
import json
import re
import subprocess
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
CMAKE = ROOT / "native/CMakeLists.txt"
MPV = ROOT / "scripts/build_mpv.py"
APPIMAGE = ROOT / "scripts/package-appimage.py"
PRESETS = ROOT / "scripts/package-milkdrop-presets.py"
SDK_PACKAGES = ROOT / "scripts/android-sdk-packages"
GO_MOD = ROOT / "native/tailscale/go.mod"
VERSIONS = ROOT / "gradle/libs.versions.toml"
VERIFICATION = ROOT / "gradle/verification-metadata.xml"


def github(path: str, query: str) -> str:
    return subprocess.check_output(["gh", "api", path, "--jq", query], text=True).strip()


def download(url: str) -> bytes:
    with urllib.request.urlopen(url, timeout=120) as response:
        return response.read()


def sha256(url: str) -> str:
    with urllib.request.urlopen(url, timeout=120) as response:
        return hashlib.file_digest(response, "sha256").hexdigest()


def edit(path: Path, pattern: str, replacement: str, count: int = 1):
    text, found = re.subn(pattern, replacement, path.read_text(), flags=re.MULTILINE)
    if found != count:
        raise RuntimeError(f"Expected {count} match(es) of {pattern!r} in {path.relative_to(ROOT)}, found {found}")
    path.write_text(text)


def replace_everywhere(old: str, new: str, contexts: list[str]):
    """Replaces [old] in every tracked file where it follows one of [contexts], such as `ndk;`."""
    files = subprocess.check_output(["git", "grep", "-l", "-F", old], cwd=ROOT, text=True).split()
    changed = False
    for name in files:
        path = ROOT / name
        text = path.read_text()
        for context in contexts:
            text = text.replace(context + old, context + new)
        if text != path.read_text():
            path.write_text(text)
            changed = True
    if not changed:
        raise RuntimeError(f"Found no pinned use of {old}")


def version_key(version: str):
    return tuple(int(part) for part in version.split("."))


def projectm():
    current = re.search(r"set\(CMAKE_PROJECT_VERSION (\S+)\)", CMAKE.read_text())[1]
    tag = github("repos/projectM-visualizer/projectm/releases/latest", ".tag_name")
    version = tag.removeprefix("v")
    if version_key(version) <= version_key(current):
        return None
    commit = github(f"repos/projectM-visualizer/projectm/commits/{tag}", ".sha")
    # The release vendors the evaluator as a submodule, so its exact revision comes from the tag.
    evaluator = github(f"repos/projectM-visualizer/projectm/contents/vendor/projectm-eval?ref={tag}", ".sha")
    for repository, revision in [("projectm-eval", evaluator), ("projectm", commit)]:
        url = f"https://codeload.github.com/projectM-visualizer/{repository}/tar.gz/{revision}"
        edit(CMAKE, rf"(codeload\.github\.com/projectM-visualizer/{repository}/tar\.gz/)\w+(\n\s+URL_HASH SHA256=)\w+",
             rf"\g<1>{revision}\g<2>{sha256(url)}")
    major, minor, patch = version.split(".")
    for suffix, value in [("", version), ("_MAJOR", major), ("_MINOR", minor), ("_PATCH", patch)]:
        edit(CMAKE, rf"set\(CMAKE_PROJECT_VERSION{suffix} \S+\)", f"set(CMAKE_PROJECT_VERSION{suffix} {value})")
    replace_everywhere(current, version, ["projectM "])
    return f"projectM {current} to {version}"


def mpv():
    current = re.search(r'^VERSION = "(\S+)"', MPV.read_text(), re.MULTILINE)[1]
    tag = github("repos/mpv-player/mpv/releases/latest", ".tag_name")
    version = tag.removeprefix("v")
    if version_key(version) <= version_key(current):
        return None
    commit = github(f"repos/mpv-player/mpv/commits/{tag}", ".sha")
    url = f"https://codeload.github.com/mpv-player/mpv/tar.gz/{commit}"
    edit(MPV, r'^VERSION = "\S+"', f'VERSION = "{version}"')
    edit(MPV, r'^SOURCE_URL = "\S+"', f'SOURCE_URL = "{url}"')
    edit(MPV, r'^SOURCE_SHA256 = "\w+"', f'SOURCE_SHA256 = "{sha256(url)}"')
    return f"mpv {current} to {version}"


def mpv_library(name: str):
    """A library that Windows and macOS builds link into mpv and FFmpeg."""
    repository, current = re.search(rf'\("{name}", "(\S+)", "(\S+)", "\w+", "\w+"\)', MPV.read_text()).groups()
    # The projects name release tags differently, as in v1.0.18, n9.1 and VER-2-15-0, and mark other tags with a suffix.
    tags = github(f"repos/{repository}/tags?per_page=100", ".[].name").splitlines()
    numbers = lambda tag: tuple(map(int, re.findall(r"\d+", tag)))
    prefix = re.match(r"\D*", current)[0]
    latest = max((tag for tag in tags if re.fullmatch(rf"{re.escape(prefix)}\d+(?:[.-]\d+)+", tag)), key=numbers)
    if numbers(latest) <= numbers(current):
        return None
    revision = github(f"repos/{repository}/commits/{latest}", ".sha")
    archive = sha256(f"https://codeload.github.com/{repository}/tar.gz/{revision}")
    edit(MPV, rf'^(    \("{name}", "\S+", )"\S+", "\w+", "\w+"', rf'\g<1>"{latest}", "{revision}", "{archive}"')
    if name == "libplacebo":
        for submodule, owner in re.findall(r'^    \("([\w-]+)", "(\S+)", "\w{40}", "\w{64}"\)', MPV.read_text(), re.MULTILINE):
            revision = github(f"repos/{repository}/contents/3rdparty/{submodule}?ref={latest}", ".sha")
            archive = sha256(f"https://codeload.github.com/{owner}/tar.gz/{revision}")
            edit(MPV, rf'^(    \("{submodule}", "\S+", )"\w+", "\w+"', rf'\g<1>"{revision}", "{archive}"')
    return f"{name} {current} to {latest}"


def sdl2():
    current = re.search(r"/release-(\S+?)/SDL2-", CMAKE.read_text())[1]
    # Version 3 uses the same repository.
    tags = github("repos/libsdl-org/SDL/releases?per_page=100", '.[].tag_name | select(startswith("release-2."))').splitlines()
    version = max((tag.removeprefix("release-") for tag in tags), key=version_key, default=current)
    if version_key(version) <= version_key(current):
        return None
    url = f"https://github.com/libsdl-org/SDL/releases/download/release-{version}/SDL2-{version}.tar.gz"
    edit(CMAKE, r"https://github\.com/libsdl-org/SDL/\S+(\n\s+URL_HASH SHA256=)\w+", rf"{url}\g<1>{sha256(url)}")
    return f"SDL {current} to {version}"


def appimagetool():
    text = APPIMAGE.read_text()
    current = re.search(r'"release", "download", "(\S+)", "--repo", "AppImage/appimagetool"', text)[1]
    releases = json.loads(github("repos/AppImage/appimagetool/releases", "[.[] | select(.prerelease | not)]"))
    # The project also publishes a moving `continuous` release, which cannot be pinned.
    numbered = [release for release in releases if re.fullmatch(r"\d+(\.\d+)+", release["tag_name"])]
    latest = max(numbered, key=lambda release: version_key(release["tag_name"]))
    version = latest["tag_name"]
    if version_key(version) <= version_key(current):
        return None
    asset = next(asset for asset in latest["assets"] if asset["name"] == "appimagetool-x86_64.AppImage")
    edit(APPIMAGE, r'("release", "download", )"\S+"', rf'\g<1>"{version}"')
    edit(APPIMAGE, r'^TOOL_SHA256 = "\w+"', f'TOOL_SHA256 = "{sha256(asset["browser_download_url"])}"')
    return f"appimagetool {current} to {version}"


def milkdrop_presets():
    updated = []
    for repository, current in re.findall(r'\("(presets-[\w-]+)", "(\w+)"', PRESETS.read_text()):
        revision = github(f"repos/projectM-visualizer/{repository}/commits/HEAD", ".sha")
        if revision == current:
            continue
        url = f"https://codeload.github.com/projectM-visualizer/{repository}/legacy.tar.gz/{revision}"
        edit(PRESETS, rf'(\("{repository}", )"\w+",(\s+)"\w+"', rf'\g<1>"{revision}",\g<2>"{sha256(url)}"')
        updated.append(repository)
    # The packager checks the preset count, so a changed pack fails CI until that number is updated too.
    return f"MilkDrop presets ({', '.join(updated)})" if updated else None


def go():
    current = re.search(r"^go (\S+)$", GO_MOD.read_text(), re.MULTILINE)[1]
    releases = json.loads(download("https://go.dev/dl/?mode=json"))
    version = next(release["version"] for release in releases if release["stable"]).removeprefix("go")
    if version_key(version) <= version_key(current):
        return None
    # setup-go installs this version, so the standard library gets Go's security fixes.
    edit(GO_MOD, r"^go \S+$", f"go {version}")
    return f"Go {current} to {version}"


def newpipe_extractor():
    current = re.search(r'^newpipeExtractor = "(\S+)"', VERSIONS.read_text(), re.MULTILINE)[1]
    version = github("repos/TeamNewPipe/NewPipeExtractor/releases/latest", ".tag_name")
    if version_key(version.removeprefix("v")) <= version_key(current.removeprefix("v")):
        return None
    # JitPack builds these artifacts on request, so Gradle verifies their checksums. Dependabot cannot update them.
    jitpack = "https://jitpack.io/com/github/TeamNewPipe"
    base = f"{jitpack}/NewPipeExtractor/{version}/NewPipeExtractor-{version}"
    module = download(base + ".module")
    components = [("NewPipeExtractor", version, {".jar": sha256(base + ".jar"), ".module": hashlib.sha256(module).hexdigest()})]
    dependencies = {(dependency["module"], dependency["version"]["requires"])
                    for variant in json.loads(module)["variants"] for dependency in variant.get("dependencies", [])
                    if dependency["group"] == "com.github.TeamNewPipe"}
    for name, revision in sorted(dependencies):
        base = f"{jitpack}/{name}/{revision}/{name}-{revision}"
        components.append((name, revision, {extension: sha256(base + extension) for extension in [".jar", ".pom"]}))
    entries = "".join(
        f'      <component group="com.github.TeamNewPipe" name="{name}" version="{revision}">\n' + "".join(
            f'         <artifact name="{name}-{revision}{extension}">\n'
            f'            <sha256 value="{checksum}" origin="Generated by scripts/update-pins.py"/>\n'
            "         </artifact>\n" for extension, checksum in artifacts.items()) + "      </component>\n"
        for name, revision, artifacts in components)
    edit(VERIFICATION, r"(?s)(   <components>\n).*(   </components>)", rf"\g<1>{entries}\g<2>")
    edit(VERSIONS, r'^newpipeExtractor = "\S+"', f'newpipeExtractor = "{version}"')
    return f"NewPipe Extractor {current} to {version}"


def android_packages() -> dict[str, list[str]]:
    listing = subprocess.check_output(["sdkmanager", "--list"], text=True)
    available = listing.split("Available Packages:", 1)[1]
    packages: dict[str, list[str]] = {}
    for name, version in re.findall(r"^\s*(build-tools|ndk|cmake);(\S+)\s*\|", available, re.MULTILINE):
        if re.fullmatch(r"\d+(\.\d+)+", version):
            packages.setdefault(name, []).append(version)
    return packages


def android(package: str):
    # Workflows read these versions from SDK_PACKAGES, because the workflow token cannot push changes to workflow files.
    current = re.search(rf"^{package};(\S+)$", SDK_PACKAGES.read_text(), re.MULTILINE)[1]
    contexts = {"build-tools": ["build-tools;", "build-tools/", "build-tools "], "ndk": ["ndk;", 'ndkVersion = "'],
                "cmake": ["cmake;", 'version = "']}[package]
    latest = max(android_packages()[package], key=version_key)
    if version_key(latest) <= version_key(current):
        return None
    replace_everywhere(current, latest, contexts)
    return f"Android {package} {current} to {latest}"


PINS = {
    "projectm": projectm,
    "mpv": mpv,
    **{name: lambda name=name: mpv_library(name) for name in ["freetype", "fribidi", "harfbuzz", "libass", "libplacebo", "ffmpeg"]},
    "sdl2": sdl2,
    "appimagetool": appimagetool,
    "milkdrop-presets": milkdrop_presets,
    "go": go,
    "newpipe-extractor": newpipe_extractor,
    "android-build-tools": lambda: android("build-tools"),
    "android-ndk": lambda: android("ndk"),
    "android-cmake": lambda: android("cmake"),
}

if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("pin", choices=PINS)
    summary = PINS[parser.parse_args().pin]()
    if summary:
        print(summary)
