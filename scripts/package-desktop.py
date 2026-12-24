#!/usr/bin/env python3
"""Package the verified Compose distribution as a Windows installer and archive or a macOS disk image."""
import argparse
from pathlib import Path
import platform
import re
import shutil
import subprocess
import sys
import tempfile
import time

ROOT = Path(__file__).resolve().parent.parent
BINARIES = ROOT / "desktopApp/build/compose/binaries/main"


def package_windows(output: Path, version: str):
    installer, = (BINARIES / "msi").glob("*.msi")
    shutil.copyfile(installer, output / f"nevumi-{version}-windows-x86_64.msi")
    shutil.copyfile(ROOT / "LICENSE", BINARIES / "app/Nevumi/LICENSE")
    shutil.make_archive(str(output / f"nevumi-{version}-windows-x86_64"), "zip", BINARIES / "app", "Nevumi")


def package_macos(output: Path, version: str):
    with tempfile.TemporaryDirectory(prefix="nevumi-dmg-") as temporary:
        volume = Path(temporary) / "Nevumi"
        app = volume / "Nevumi.app"
        subprocess.run(["ditto", str(BINARIES / "app/Nevumi.app"), str(app)], check=True)
        shutil.copyfile(ROOT / "LICENSE", app / "Contents/Resources/LICENSE")
        number = version.split("-")[0]
        for key in ["CFBundleShortVersionString", "CFBundleVersion"]:
            subprocess.run(["plutil", "-replace", key, "-string", number, str(app / "Contents/Info.plist")], check=True)
        # Apple Silicon only runs signed code. Without a developer certificate, this signature only proves the files are complete.
        subprocess.run(["codesign", "--force", "--deep", "--sign", "-", str(app)], check=True)
        subprocess.run(["codesign", "--verify", "--deep", "--strict", str(app)], check=True)
        (volume / "Applications").symlink_to("/Applications")
        image = output / f"nevumi-{version}-macos-{platform.machine()}.dmg"
        command = ["hdiutil", "create", "-volname", "Nevumi", "-srcfolder", str(volume), "-format", "ULFO", "-ov", str(image)]
        # Other processes on the runner can hold the new image for a moment, which fails with "Resource busy".
        for _ in range(4):
            if subprocess.run(command).returncode == 0:
                return
            time.sleep(10)
        subprocess.run(command, check=True)


def package(output: Path, version: str):
    if not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+(?:-dev-[a-f0-9]+)?", version):
        raise ValueError("Invalid package version")
    output.mkdir(parents=True, exist_ok=True)
    if sys.platform == "win32":
        package_windows(output, version)
    elif sys.platform == "darwin":
        package_macos(output, version)
    else:
        raise RuntimeError("Linux has its own packaging scripts")
    print("Created " + ", ".join(sorted(file.name for file in output.iterdir())))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--version", required=True)
    arguments = parser.parse_args()
    package(arguments.output.resolve(), arguments.version)
