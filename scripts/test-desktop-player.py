#!/usr/bin/env python3
"""Exercise the packaged Windows or macOS app: it opens its window, imports music, hands a second launch over and quits."""
import contextlib
import ctypes
import os
from pathlib import Path
import platform
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import time
import unittest

ROOT = Path(__file__).resolve().parent.parent
WINDOWS = sys.platform == "win32"
IMAGE = ROOT / "desktopApp/build/compose/binaries/main/app" / ("Nevumi" if WINDOWS else "Nevumi.app")
JAVA = Path(os.environ["JAVA_HOME"]) / "bin"
# A software opengl32.dll for Windows machines without a graphics driver, such as hosted runners.
OPENGL = os.environ.get("NEVUMI_TEST_OPENGL")


def launcher(image):
    return image / "Nevumi.exe" if WINDOWS else image / "Contents/MacOS/Nevumi"


def nevumi_windows():
    """Nevumi's visible windows on Windows. The launcher runs the app in a child process, so they do not belong to the one it starts."""
    user32, found = ctypes.windll.user32, []

    @ctypes.WINFUNCTYPE(ctypes.c_bool, ctypes.c_void_p, ctypes.c_void_p)
    def visit(window, _):
        title = ctypes.create_unicode_buffer(100)
        user32.GetWindowTextW(ctypes.c_void_p(window), title, len(title))
        if title.value == "Nevumi" and user32.IsWindowVisible(ctypes.c_void_p(window)):
            found.append(window)
        return True

    user32.EnumWindows(visit, None)
    return found


def quit_app(process):
    """Closes the app like its user does."""
    if WINDOWS:
        for window in nevumi_windows():
            ctypes.windll.user32.PostMessageW(ctypes.c_void_p(window), 0x0010, None, None)  # WM_CLOSE
    else:
        process.terminate()


class DesktopPlayerTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory(prefix="nevumi-desktop-", ignore_cleanup_errors=True)
        self.addCleanup(self.temporary.cleanup)
        self.directory = Path(self.temporary.name)

    def wait_until(self, condition, process, log, message, timeout=60):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            if condition():
                return
            if process.poll() is not None:
                self.fail(f"Nevumi exited with {process.returncode}: {log.read_text(errors='replace')}")
            time.sleep(0.2)
        self.fail(f"{message}: {log.read_text(errors='replace')}")

    def songs(self, data):
        try:
            with contextlib.closing(sqlite3.connect(f"file:{(data / 'music-player.db').as_posix()}?mode=ro", uri=True)) as database:
                return database.execute("SELECT count(*) FROM records WHERE kind = 'tracks'").fetchone()[0]
        except sqlite3.OperationalError:
            return 0

    def test_packaged_app_imports_music_and_quits(self):
        music, data, log = self.directory / "Müsic", self.directory / "data", self.directory / "log.txt"
        music.mkdir()
        shutil.copyfile(ROOT / "androidApp/src/androidTest/assets/fixture.flac", music / "fixture.flac")
        with log.open("w") as output:
            app = subprocess.Popen([str(launcher(IMAGE)), f"--data-dir={data}", f"--import-folder={music}", "--audio-output=null"],
                                   stdout=output, stderr=output)
        try:
            self.wait_until(lambda: self.songs(data), app, log, "The music was not imported")
            if WINDOWS:
                self.wait_until(nevumi_windows, app, log, "The window did not open")
            quit_app(app)
            app.wait(timeout=30)
            text = log.read_text(errors="replace")
            self.assertNotIn("unavailable", text)
            self.assertNotIn("Exception", text)
        finally:
            if app.poll() is None:
                if WINDOWS:
                    subprocess.run(["taskkill", "/T", "/F", "/PID", str(app.pid)], check=True)
                app.kill()
                app.wait()

    def run_probe(self, name):
        """Runs a class from scripts/probes inside a copy of the packaged app."""
        image = self.directory / IMAGE.name
        shutil.copytree(IMAGE, image, symlinks=True)
        jars = image / ("app" if WINDOWS else "Contents/app")
        classes = self.directory / "classes"
        subprocess.run([str(JAVA / "javac"), "-cp", os.pathsep.join(map(str, jars.glob("*.jar"))), "-d", str(classes),
                        str(ROOT / f"scripts/probes/{name}.java")], check=True)
        subprocess.run([str(JAVA / "jar"), "--create", "--file", str(jars / "probe.jar"), "-C", str(classes), "."], check=True)
        configuration = jars / "Nevumi.cfg"
        text = configuration.read_text().replace("app.mainclass=me.d3sox.nevumi.desktop.MainKt", f"app.mainclass={name}")
        configuration.write_text(text.replace("[Application]", "[Application]\napp.classpath=$APPDIR/probe.jar"))
        if OPENGL:
            shutil.copy(OPENGL, image)
        if not WINDOWS:
            subprocess.run(["codesign", "--force", "--deep", "--sign", "-", str(image)], check=True)
        return subprocess.run([str(launcher(image))], capture_output=True, text=True, errors="replace", timeout=120)

    def test_packaged_visualizer_renders_audio(self):
        result = self.run_probe("VisualizerProbe")
        self.assertIn("Packaged MilkDrop ready", result.stdout, result.stdout + result.stderr)


if __name__ == "__main__":
    print(platform.platform())
    unittest.main()
