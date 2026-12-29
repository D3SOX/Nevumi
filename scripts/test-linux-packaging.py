#!/usr/bin/env python3
"""Verify the portable archive and real pacman installation without host changes."""
import os
import contextlib
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parent.parent
IMAGE = ROOT / "desktopApp/build/compose/binaries/main/app/nevumi"


class LinuxPackagingTest(unittest.TestCase):
    def test_arch_repository_signatures_are_verified_when_installing_from_the_repository(self):
        with tempfile.TemporaryDirectory(prefix="nevumi-signed-repository-") as temporary, contextlib.ExitStack() as cleanup:
            directory = Path(temporary)
            release = directory / "release"
            result = subprocess.run(
                ["python", str(ROOT / "scripts/package-linux.py"), "--image", str(IMAGE),
                 "--output", str(release), "--version", "0.1.0"], capture_output=True, text=True, timeout=180,
            )
            self.assertEqual(0, result.returncode, result.stdout + result.stderr)
            keys = directory / "keys"
            keys.mkdir(mode=0o700)
            environment = dict(os.environ, GNUPGHOME=str(keys), NEVUMI_ARCH_SIGNING_PASSPHRASE="test-repository-passphrase")
            cleanup.callback(subprocess.run, ["gpgconf", "--kill", "gpg-agent"], env=environment, capture_output=True)
            subprocess.run(["gpg", "--batch", "--pinentry-mode", "loopback", "--passphrase", "test-repository-passphrase",
                            "--quick-generate-key", "Nevumi package test <packages@example.test>", "ed25519", "sign", "1d"],
                           env=environment, check=True, capture_output=True, timeout=30)
            subprocess.run(["gpgconf", "--kill", "gpg-agent"], env=environment, check=True, capture_output=True)
            listing = subprocess.run(["gpg", "--batch", "--with-colons", "--list-secret-keys"],
                                     env=environment, check=True, capture_output=True, text=True)
            fingerprint = next(line.split(":")[9] for line in listing.stdout.splitlines() if line.startswith("fpr:"))
            site = directory / "site"
            result = subprocess.run(
                ["python", str(ROOT / "scripts/package-repository.py"), "--release", str(release),
                 "--output", str(site), "--signing-key", fingerprint],
                env=environment, capture_output=True, text=True, timeout=60,
            )
            self.assertEqual(0, result.returncode, result.stdout + result.stderr)
            repository = site / "arch/x86_64"
            self.assertFalse(any(path.is_symlink() for path in site.rglob("*")), "Pages artifacts must contain regular files")
            package = next(repository.glob("*.pkg.tar.zst"))
            for path in [package, repository / "nevumi.db"]:
                verified = subprocess.run(["gpg", "--batch", "--verify", str(path) + ".sig", str(path)],
                                          env=environment, capture_output=True, text=True)
                self.assertEqual(0, verified.returncode, verified.stderr)
            installed = directory / "installed"
            database = installed / "var/lib/pacman"
            database.mkdir(parents=True)
            (directory / "cache").mkdir()
            configuration = directory / "pacman.conf"
            configuration.write_text("[options]\nArchitecture = x86_64\nSigLevel = Required DatabaseRequired\n"
                                     "[nevumi]\nServer = file://" + str(repository) + "\n")
            result = subprocess.run(
                ["fakeroot", "pacman", "--root", str(installed), "--dbpath", str(database),
                 "--config", str(configuration), "--logfile", str(directory / "pacman.log"),
                 "--cachedir", str(directory / "cache"), "--gpgdir", str(keys),
                 "-Sy", "--nodeps", "--nodeps", "--noscriptlet", "--noconfirm", "nevumi"],
                env=environment, capture_output=True, text=True, timeout=60,
            )
            self.assertEqual(0, result.returncode, result.stdout + result.stderr)
            self.assertTrue((installed / "opt/nevumi/bin/nevumi").is_file())

    def test_release_archive_and_arch_package_install_and_launch(self):
        with tempfile.TemporaryDirectory(prefix="nevumi-package-") as temporary:
            directory = Path(temporary)
            output = directory / "release"
            result = subprocess.run(
                ["python", str(ROOT / "scripts/package-linux.py"), "--image", str(IMAGE),
                 "--output", str(output), "--version", "0.1.0"], capture_output=True, text=True, timeout=180,
            )
            self.assertEqual(0, result.returncode, result.stdout + result.stderr)
            archive = output / "nevumi-0.1.0-linux-x86_64.tar.gz"
            portable = directory / "portable"
            portable.mkdir()
            subprocess.run(["bsdtar", "-xf", str(archive), "-C", str(portable)], check=True, capture_output=True)
            self.assertTrue((portable / "nevumi/bin/nevumi").is_file())
            self.assertEqual((ROOT / "LICENSE").read_text(), (portable / "nevumi/LICENSE").read_text())
            package = next(output.glob("nevumi-0.1.0-1-x86_64.pkg.tar.zst"))
            installed = directory / "installed"
            database = installed / "var/lib/pacman"
            database.mkdir(parents=True)
            (directory / "cache").mkdir()
            (directory / "keyring").mkdir(mode=0o700)
            configuration = directory / "pacman.conf"
            configuration.write_text("[options]\nArchitecture = x86_64\nSigLevel = Never\n")
            result = subprocess.run(
                ["fakeroot", "pacman", "--root", str(installed), "--dbpath", str(database),
                 "--config", str(configuration), "--logfile", str(directory / "pacman.log"),
                 "--cachedir", str(directory / "cache"), "--gpgdir", str(directory / "keyring"),
                 "-U", "--nodeps", "--nodeps", "--noscriptlet", "--noconfirm", str(package)],
                capture_output=True, text=True, timeout=60,
            )
            self.assertEqual(0, result.returncode, result.stdout + result.stderr)
            self.assertTrue((installed / "usr/share/applications/me.d3sox.nevumi.desktop").is_file())
            self.assertTrue((installed / "usr/share/icons/hicolor/scalable/apps/me.d3sox.nevumi.svg").is_file())
            self.assertEqual((ROOT / "LICENSE").read_text(),
                             (installed / "usr/share/licenses/nevumi/LICENSE").read_text())
            result = subprocess.run(
                ["python", str(ROOT / "scripts/test-linux-player.py"),
                 "LinuxPlayerTest.test_packaged_player_registers_desktop_media_controls"],
                env=dict(os.environ, NEVUMI_TEST_APP=str(installed / "opt/nevumi/bin/nevumi")),
                capture_output=True, text=True, timeout=45,
            )
            self.assertEqual(0, result.returncode, result.stdout + result.stderr)


if __name__ == "__main__":
    unittest.main()
