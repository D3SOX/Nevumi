#!/usr/bin/env python3
"""Run every Android test class and retain separate, verified results."""
import argparse
import json
import os
from pathlib import Path
import re
import shutil
import signal
import subprocess
import time
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parent.parent
# One unit per test plus one per class for Gradle/device setup. Keep shards small as the suite grows.
SHARD_BUDGET = 28
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("--classes", nargs="*")
parser.add_argument("--shard", default="1/1", help="Run one balanced shard, as INDEX/COUNT")
parser.add_argument("--matrix", action="store_true", help="Print the dynamic CI shard matrix without running tests")
parser.add_argument("--class-timeout", type=int, default=300, help="Maximum seconds for one class, including Gradle setup")
parser.add_argument("--resume", action="store_true",
                    help="Run the classes a stopped emulator left behind, keeping the results from before it stopped")
arguments = parser.parse_args()
if arguments.class_timeout <= 0:
    parser.error("--class-timeout must be positive")
selected = arguments.classes
shard = re.fullmatch(r"([1-9][0-9]*)/([1-9][0-9]*)", arguments.shard)
if shard is None or int(shard[1]) > int(shard[2]):
    raise SystemExit("Use a shard such as 2/4")
sources = ROOT / "androidApp/src/androidTest/kotlin/me/d3sox/nevumi"
classes = [path.stem for path in sorted(sources.glob("Android*Test.kt"))
           if "@ColdStartupCheck" not in path.read_text()]
if selected:
    if not set(selected) <= set(classes):
        raise SystemExit("Unknown test class")
    classes = selected
SUPPRESS = re.compile(r"@SdkSuppress\(minSdkVersion = (\d+)\)")


def expected_cases(name, api=float("inf")):
    """Find the test names that must report a result on this API, including runtime skips."""
    header, _, body = (sources / f"{name}.kt").read_text().partition("class " + name)
    if max(map(int, SUPPRESS.findall(header)), default=0) > api:
        return set()
    annotated = re.findall(r"((?:@\w+(?:\([^)]*\))?\s+)+)fun (\w+)\(", body)
    return {method for annotations, method in annotated if "@Test" in annotations
            and max(map(int, SUPPRESS.findall(annotations)), default=0) <= api}


weights = {name: 1 + len(expected_cases(name)) for name in classes}


def distribute(count):
    """Place the largest classes first, breaking ties consistently on every runner."""
    groups = [[] for _ in range(count)]
    loads = [0] * count
    for name in sorted(classes, key=lambda name: (-weights[name], name)):
        index = min(range(count), key=lambda index: loads[index])
        groups[index].append(name)
        loads[index] += weights[name]
    return groups, loads


if not classes:
    raise SystemExit("No Android test classes found")
if arguments.matrix:
    count = min(len(classes), (sum(weights.values()) + SHARD_BUDGET - 1) // SHARD_BUDGET)
    # A class cannot be split, but it can occupy a shard on its own.
    while count < len(classes) and any(
            load > SHARD_BUDGET and len(group) > 1 for group, load in zip(*distribute(count))):
        count += 1
    if count > 128:
        raise SystemExit("Android suite exceeds GitHub's 256-job matrix limit across two API levels")
    # Only the shard with the pairing test starts the desktop app it pairs with.
    print(json.dumps([{"index": index, "total": count, "pairing": "AndroidPairingUiTest" in group}
                      for index, group in enumerate(distribute(count)[0], start=1)]))
    raise SystemExit(0)

# Classes that had not passed when the emulator stopped, for a new emulator to run, and how many emulators ran before.
unfinished = ROOT / ".test-environment/android-unfinished-classes"
emulators = ROOT / ".test-environment/android-emulators"
if arguments.resume:
    classes = unfinished.read_text().split()
    unfinished.unlink()
    emulator = int(emulators.read_text()) + 1
else:
    classes = distribute(int(shard[2]))[0][int(shard[1]) - 1]
    emulator = 1
serial = os.environ["ANDROID_SERIAL"]
if not re.fullmatch(r"emulator-[0-9]{4}", serial):
    raise SystemExit("Run this suite on an owned emulator")
reports = ROOT / "androidApp/build/outputs/androidTest-results/connected/debug"
output = ROOT / ".test-environment/android-class-results"
if emulator > 1:
    output /= f"emulator-{emulator}"
shutil.rmtree(output, ignore_errors=True)
output.mkdir(parents=True)
api = int(subprocess.run(["adb", "-s", serial, "shell", "getprop", "ro.build.version.sdk"],
                         capture_output=True, text=True, check=True, timeout=30).stdout.strip())
classes = [name for name in classes if expected_cases(name, api)]


failed = []
flaky = []
executed = 0


def adb_output(*command):
    return subprocess.run(["adb", "-s", serial, *command], capture_output=True, text=True, check=True,
                          timeout=30).stdout


def answer_not_responding_dialog():
    """Slow emulators sometimes report System UI as not responding. Its dialog keeps input focus until someone
    answers it, so keys, the keyboard and rotation never reach the app in any later class. Choose Wait, like the
    tests do. Nevumi's own dialog stays for the running test to report."""
    try:
        for attempt in range(4):
            focus = re.search(r"mCurrentFocus=.*", adb_output("shell", "dumpsys", "window", "displays"))
            focus = focus[0] if focus else ""
            if "Application Not Responding" not in focus or "nevumi" in focus:
                return
            if attempt == 3:
                break
            button = re.search(r'resource-id="android:id/aerr_wait"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"',
                               adb_output("exec-out", "uiautomator", "dump", "/dev/tty"))
            if button is None:
                break
            left, top, right, bottom = map(int, button.groups())
            adb_output("shell", "input", "tap", str((left + right) // 2), str((top + bottom) // 2))
            print(f"::warning title=System dialog answered::{focus}", flush=True)
            time.sleep(1)
        print(f"::warning::Could not answer {focus}", flush=True)
    except (subprocess.TimeoutExpired, subprocess.CalledProcessError, OSError) as error:
        print(f"::warning::Could not check for a not-responding dialog: {error}", flush=True)


def run(name, attempt):
    """Run one class and keep its reports; return the executed cases, or None when it failed."""
    answer_not_responding_dialog()
    print(f"::group::{name} (attempt {attempt})", flush=True)
    shutil.rmtree(reports, ignore_errors=True)
    started = time.monotonic()
    timed_out = False
    with subprocess.Popen([str(ROOT / "gradlew"), ":androidApp:connectedDebugAndroidTest",
                             "-Dorg.gradle.jvmargs=-Xmx1g", "--max-workers=2",
                             "-Pkotlin.compiler.execution.strategy=in-process",
                             "-Pandroid.injected.device.serial=" + serial,
                             "-Pandroid.testInstrumentationRunnerArguments.class=me.d3sox.nevumi." + name,
                             "--console=plain"], cwd=ROOT, start_new_session=True) as process:
        try:
            process.wait(timeout=arguments.class_timeout)
        except subprocess.TimeoutExpired:
            # Stop the client and its children. Do not reuse a stuck Gradle/device session for retries.
            os.killpg(process.pid, signal.SIGKILL)
            process.wait()
            timed_out = True
    diagnostics = output / (name if attempt == 1 else f"{name}-attempt{attempt}")
    if reports.exists():
        shutil.copytree(reports, diagnostics)
    print(f"{name}: {time.monotonic() - started:.1f}s", flush=True)
    print("::endgroup::", flush=True)
    if timed_out:
        print(f"::warning title=Hung Android test::{name} timed out after {arguments.class_timeout} seconds", flush=True)
        # Instrumentation reports can stop before the device hangs. Retain its final log as well.
        capture(diagnostics, "device-logcat.txt", "logcat", "-d", "-v", "threadtime")
        capture_focus(diagnostics)
        if device_lost():
            return None
        # The killed run can leave its instrumentation on the device, so stop both packages before the next class
        # or the retry starts its own Gradle run.
        for package in ["me.d3sox.nevumi", "me.d3sox.nevumi.test"]:
            try:
                subprocess.run(["adb", "-s", serial, "shell", "am", "force-stop", package],
                               capture_output=True, check=True, timeout=30)
            except (subprocess.TimeoutExpired, subprocess.CalledProcessError, OSError) as error:
                raise SystemExit(f"Android suite failed: {serial} is unresponsive after {name} timed out; "
                                 f"cannot stop {package}. Diagnostics: {diagnostics}. {error}")
        return None
    cases = [case for report in reports.glob("TEST-*.xml")
             for case in ET.parse(report).getroot().findall(".//testcase")]
    completed = [case for case in cases if case.find("skipped") is None]
    expected = expected_cases(name, api)
    # Runtime assumptions still produce a result. Only API-suppressed skips are optional.
    reported = [case.get("name") for case in cases
                if case.get("name") in expected or case.find("skipped") is None]
    complete = len(reported) == len(expected) and set(reported) == expected
    if not complete:
        print(f"{name}: expected {sorted(expected)}, received {reported}", flush=True)
    ok = (process.returncode == 0 and complete
          and all(case.get("classname") == "me.d3sox.nevumi." + name
                  and case.find("failure") is None and case.find("error") is None for case in cases))
    if not ok:
        capture_focus(diagnostics)
    return completed if ok else None


def capture(diagnostics, filename, *command):
    """Save the output of an adb command next to a class's reports."""
    diagnostics.mkdir(parents=True, exist_ok=True)
    with (diagnostics / filename).open("w") as log:
        try:
            subprocess.run(["adb", "-s", serial, *command], stdout=log, stderr=subprocess.STDOUT, check=True, timeout=10)
        except (subprocess.TimeoutExpired, subprocess.CalledProcessError, OSError) as error:
            print(f"::warning::Could not capture {filename} in {diagnostics.name}: {error}", flush=True)


def capture_focus(diagnostics):
    # Some fresh API 36 emulators route neither keys nor the keyboard to the app for their whole life,
    # so record which window holds focus.
    capture(diagnostics, "device-focus.txt", "shell", "dumpsys window; dumpsys input; dumpsys input_method")


def device_lost():
    """Wait out a soft restart, but report an emulator that stays gone for a minute."""
    try:
        subprocess.run(["adb", "-s", serial, "wait-for-device"], capture_output=True, check=True, timeout=60)
        return False
    except (subprocess.TimeoutExpired, subprocess.CalledProcessError):
        return True


def hand_over(remaining, message, stopped):
    """Leave classes for a new emulator: hosted emulators sometimes freeze and exit mid-suite, occasionally the
    replacement too, and some fresh API 36 emulators never give the app input focus, so their keyboard and Back tests
    fail on every attempt. Only a stopped emulator gets a third one; classes that fail twice again fail the shard."""
    if emulator == 3 or (emulator == 2 and not stopped):
        raise SystemExit(f"Android suite failed on a {['second', 'third'][emulator - 2]} emulator: {message}; "
                         f"failed: {failed}; not run: {remaining}")
    unfinished.write_text("\n".join(remaining) + "\n")
    emulators.write_text(f"{emulator}\n")
    print(f"::warning title=Android emulator replaced::{message}; {len(remaining)} classes will run on a new emulator",
          flush=True)
    raise SystemExit(f"Android suite stopped: {message}; unfinished classes: {remaining}")


lost = f"{serial} stopped responding"
retry = []
for index, name in enumerate(classes):
    cases = run(name, 1)
    if cases is None:
        if device_lost():
            hand_over(retry + classes[index:], lost, True)
        retry.append(name)
    else:
        executed += len(cases)
# Hosted emulators share two slow cores with Gradle and keep settling for minutes after boot, so retry failures
# once after the other classes have run. A class that fails again runs on a new emulator, where failing twice more
# is a real failure.
for index, name in enumerate(retry):
    cases = run(name, 2)
    if cases is None:
        if device_lost():
            hand_over(failed + retry[index:], lost, True)
        failed.append(name)
        continue
    flaky.append(name)
    print(f"::warning title=Flaky Android test::{name} failed once and passed on retry", flush=True)
    executed += len(cases)
if failed:
    hand_over(failed, f"{failed} failed twice on {serial}; passed on retry: {flaky}", False)
print(f"Passed {executed} Android checks across {len(classes)} classes; passed on retry: {flaky or 'none'}")
