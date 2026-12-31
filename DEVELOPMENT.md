# Developing Nevumi

## Build and test

Install JDK 21, Python 3.11 or newer for the scripts (3.12 or newer for the F-Droid tooling in `scripts/requirements.txt`), the Go version in `native/tailscale/go.mod`, the Android SDK packages in `scripts/android-sdk-packages`. Linux also needs CMake, Ninja, SDL2 and OpenGL development files, mpv and its development library, FFmpeg, libsecret and PulseAudio client tools. Running or packaging the desktop app also needs JDK 25, which distributions bundle as their runtime. Android builds don't.

On Windows, build in an [MSYS2](https://www.msys2.org) UCRT64 shell with the packages listed in `.github/workflows/packages.yml` and `MSYS2_PATH_TYPE=inherit`, so that it finds the JDKs and Go. On macOS, install the Xcode command line tools, CMake, `pkg-config`, and Meson, Ninja and Jinja2 for the Python that runs the scripts. Intel Macs are not supported, because AndroidX no longer bundles SQLite for them.

Set `JAVA_HOME` to JDK 21 and `ANDROID_HOME` to your Android SDK. Gradle detects installed toolchains or reads `JAVA_HOME_21_X64` and `JAVA_HOME_25_X64`.

```sh
./gradlew :androidApp:assembleDebug
./gradlew :androidApp:assembleDevelopment
./gradlew :desktopApp:createDistributable
```

The first native build downloads checksum-verified projectM 4.1.8 and its evaluator. Subsequent builds reuse those sources. On Linux, native dependencies remain shared libraries, and the app uses the system's mpv and FFmpeg. On Windows and macOS, the first build also compiles FFmpeg, mpv and their dependencies from pinned sources, which takes several minutes, and links them into the libraries it bundles. The AppImage gets the same pinned mpv and FFmpeg. CI builds them, the AppImage's visualizer and the AppImage itself in the Ubuntu 22.04 image from `scripts/appimage`, because an AppImage only runs with a glibc at least as new as the one it was built with. The Tailscale client in `native/tailscale` builds with Go modules pinned in its `go.sum`.

The acceptance suite uses disposable Navidrome, gonic, SFTP and internet radio fixtures. The gonic fixture also serves a podcast feed to itself. CI runs desktop tests and Android instrumentation on API 31 and API 36 with 16 KB memory pages. Release checks also install the optimized APK and open MilkDrop. Development and release builds test the Arch package and its signed repository in an Arch container. The fixture helpers under `scripts/` can start the same services locally. Use an emulator for instrumentation tests, which clear the app's test data.

`AndroidLocalNetworkUiTest` needs Android 17, so CI never runs it. Before a release, run it by hand on an API 37 emulator. Start the servers with `python3 scripts/test-navidrome.py start`, `python3 scripts/test-navidrome.py start --sftp` and `python3 scripts/test-sftp.py`, which keeps running, then:

```sh
adb reverse tcp:14536 tcp:14536
adb push .test-environment/sftp-fixture/client /data/local/tmp/nevumi-sftp-client
adb push .test-environment/sftp-fixture/android-fixture.properties /data/local/tmp/nevumi-sftp-fixture.properties
./gradlew :androidApp:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=me.d3sox.nevumi.AndroidLocalNetworkUiTest
```

Pull requests run the Linux desktop tests, Android lint and detekt when app, build, fixture or desktop-packaging inputs change, including edits to the test workflow itself. The Android instrumentation tests and the Windows and macOS packages run after each push to `master`, where one run can cover several merges. To run everything on a branch before merging, use `gh workflow run tests.yml --ref <branch>`. Only nightly and release builds check the scripts for the Arch package, the AppImage, F-Droid and signing. Website-only PRs check JavaScript syntax and site packaging instead. CodeQL scans the languages affected by a change; scheduled and manual security scans cover every language. Nightly, release and manual runs always run every suite.

```sh
./gradlew :shared:desktopTest
./gradlew :androidApp:connectedDebugAndroidTest
```

On Windows and macOS, add `-PportableTests` to run the desktop tests that cover system differences and need neither Linux services nor the server fixtures. `packages.yml` does that, checks the packaged app with `scripts/test-desktop-player.py` and packages it with `scripts/package-desktop.py`.

`native/system` holds the services that Windows and macOS only offer to native code, such as media controls, file dialogs and notifications. Linux reaches the same services over D-Bus.

Desktop UI tests need a display, such as `xvfb-run`, and the audio-monitor test needs a PulseAudio-compatible service. `scripts/ci-tests.sh` starts and stops the complete fixture set on an isolated CI runner.

`./gradlew detekt` checks the Kotlin sources of every module with the rules in `config/detekt/detekt.yml`. Pull requests that touch app code run it too. Findings in existing code are listed in `config/detekt/baseline.xml`, so only new ones fail the check. After fixing a listed finding, or when a refactor moves listed code, regenerate the baseline with `./gradlew detektBaseline`.

### Baseline profile

The APK carries a baseline profile, so Android compiles the code for starting the app and browsing the library ahead of time instead of interpreting it first. The profile is committed in `androidApp/src/main/generated/baselineProfiles`, so every build uses it without a device. Regenerate it after larger changes to startup or the library screens, on a phone-sized emulator with API 33 or newer, English as its language and no other music:

```sh
ANDROID_SERIAL=emulator-5554 ./gradlew :androidApp:generateBaselineProfile
```

The `:baselineprofile` module installs a non-minified release build. It adds 600 tagged songs to `Music/NevumiBaselineProfile` on the device, grants the audio permission and scans them from the Local music settings. Then it records a cold start, and browsing the library tabs, an album, the player, search and settings. The songs stay on the device, so later runs skip adding them. It stops if that folder holds files it didn't create, or if the scan finds other songs. Use an emulator for this rather than a phone.

To compare cold starts with and without the profile:

```sh
ANDROID_SERIAL=emulator-5554 ./gradlew :baselineprofile:connectedBenchmarkReleaseAndroidTest \
    -Pandroid.testInstrumentationRunnerArguments.androidx.benchmark.suppressErrors=EMULATOR \
    -Pandroid.testInstrumentationRunnerArguments.androidx.benchmark.skipOnEmulator=false
```

It seeds the same songs. Emulator timings vary with the host's load, so compare runs from one session.

### Development builds

The APK from `:androidApp:assembleDevelopment` installs next to a release as **Nevumi dev** and is signed with the public key in `packaging/development.keystore`. Desktop development packages replace Nevumi and use the same local data directory.

### Third-party sources

Download the exact sources of projectM, its evaluator, SDL2, mpv, FFmpeg and the other libraries built into the Windows and macOS packages and the AppImage, together with Nevumi's projectM patch:

```sh
python3 scripts/package-native-sources.py --output .test-environment/release-sources
```

The URLs and checksums are pinned in [native/CMakeLists.txt](native/CMakeLists.txt) and [scripts/build_mpv.py](scripts/build_mpv.py). `python3 scripts/package-milkdrop-presets.py` rebuilds the bundled preset library from archives with pinned checksums.

## Release setup

`development.yml` builds a development prerelease from `master` every night when app or build inputs changed since the current development prerelease, or on a manual workflow run. Each development run uses its own `development-<run ID>` tag and removes older development prereleases. Assets upload to a draft before publication, so development releases work with GitHub release immutability. Dependency submission runs when Gradle manifests or configuration change. `release.yml` publishes tagged releases, including alphas, as regular GitHub releases after acceptance tests pass. It attaches the signed Arch and F-Droid repositories as `nevumi-repositories.tar.gz` and then runs `website.yml`. `website.yml` also runs on pushes to `master` that change the landing page. It deploys the page together with the repositories from the newest release, so a website change doesn't need a new release. A release tag such as `v0.1.0` must match both platform versions, and Android's `versionCode` must be higher than in the previous release tag. It also needs release notes in `.github/release-notes/0.1.0.md`. The workflow adds a link to all changes since the previous release, and the F-Droid repository shows the notes as the version's changelog. `python3 scripts/check-release-version.py --version-code v0.1.0` checks all of this before you tag.

Configure these repository secrets and variables for signed releases:

| Name | Kind | Purpose |
| --- | --- | --- |
| `MANIDA_ANDROID_KEYSTORE_BASE64` | Secret | Base64-encoded release keystore |
| `MANIDA_ANDROID_KEYSTORE_PASSWORD` | Secret | Keystore password |
| `MANIDA_ANDROID_KEY_PASSWORD` | Secret | Signing-key password |
| `MANIDA_ANDROID_KEY_ALIAS` | Variable | Signing-key alias |
| `MANIDA_ARCH_SIGNING_KEY` | Secret | Armored private key for Arch packages |
| `MANIDA_ARCH_SIGNING_PASSPHRASE` | Secret | Arch signing-key passphrase |
| `MANIDA_ARCH_SIGNING_FINGERPRINT` | Variable | Full Arch signing-key fingerprint |
| `MANIDA_FDROID_KEYSTORE_BASE64` | Secret | Base64-encoded F-Droid repository keystore, alias `manida-fdroid` |
| `MANIDA_FDROID_KEYSTORE_PASSWORD` | Secret | F-Droid repository keystore and key password |

GitHub Pages uses GitHub Actions as its source, with `nevumi.app` as the custom domain. Configure its apex DNS records using GitHub Pages' custom-domain settings. Each deployment replaces the whole site, so the website workflow always includes the repositories from the newest release. F-Droid's landing page is `/fdroid`; its signed index and APKs are under `/fdroid/repo`. The `github-pages` environment must allow the `master` branch for website changes and release tags matching `v*`. Development builds do not require release signing secrets.

### Dependency updates

Dependabot updates Gradle dependencies, GitHub Actions, Go modules, the container images in `scripts/compose.yaml` and `scripts/appimage`, and the F-Droid tooling. That tooling's direct pins are in `scripts/requirements.in`. `scripts/requirements.txt` locks every transitive dependency with its hashes. Regenerate it with the `pip-compile` command in its header.

`pins.yml` runs `scripts/update-pins.py` weekly for the pins Dependabot can't update: projectM, mpv, FFmpeg and the other libraries built into mpv, SDL2, appimagetool, the MilkDrop presets, the Go version, NewPipe Extractor with its checksums in `gradle/verification-metadata.xml`, and the Android SDK packages. It opens a pull request for each update. GitHub starts no checks on these pull requests until you approve their workflows, or close and reopen them. To update a pin locally, run `python3 scripts/update-pins.py <pin>` with an authenticated `gh`. The Android pins also need `sdkmanager`.

### README badges

The SVGs in `website/badges` are published with the website at `nevumi.app/badges`, so a change goes live with the next website deployment. The README selects the light or dark variant to match the reader's theme.
