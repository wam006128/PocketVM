#!/usr/bin/env python3
"""Run the signed region diagnostic on an exclusive, offline desktop fixture."""

import argparse
import base64
from contextlib import contextmanager, redirect_stdout
import hashlib
import io
from pathlib import Path
import re
import runpy
import shlex
import time
import uuid
import zipfile


PACKAGE = "dev.pocketvm.regionprobe"
PROVIDER = "pocketvm_synthetic_example"
LOCATION = "12.3456,-45.6789"
TIME_ZONE = "Europe/Paris"
READINGS = {
    "android", "systemLocales", "appLocales", "formatLocale",
    "timeZone", "number", "currency", "dateTime", "syntheticLocation",
}


def private_guest(output, timeout=45):
    desktop = runpy.run_path(str(Path(__file__).with_name("phase0-pocketvm-desktop-test.py")))
    runtime = desktop["runtime_directory"](output.resolve(strict=True))

    def execute(command):
        captured = io.StringIO()
        with redirect_stdout(captured):
            status = desktop["guest_command"](runtime, command, timeout=timeout)
        if status:
            raise RuntimeError(f"Guest fixture operation failed with status {status}: {captured.getvalue().strip()}")
        return captured.getvalue().strip()

    return execute


@contextmanager
def installed_probe(execute, apk, mode):
    if not apk.is_file() or not 0 < apk.stat().st_size <= 131072:
        raise ValueError("expected a small locally built, signed region-probe APK")
    with zipfile.ZipFile(apk) as archive:
        if not {"AndroidManifest.xml", "classes.dex"} <= set(archive.namelist()):
            raise ValueError("APK is missing the Android manifest or classes")
    payload = apk.read_bytes()

    package_not_present = f"pm path {PACKAGE} >/dev/null 2>&1 || echo PVM_PACKAGE_ABSENT"
    if "PVM_PACKAGE_ABSENT" not in execute(package_not_present).splitlines():
        raise RuntimeError("probe package already exists; choose a clean test guest")

    result = execute("mktemp -d /data/local/tmp/pvm-region.XXXXXXXX")
    directories = re.findall(r"(?m)^/data/local/tmp/pvm-region\.[A-Za-z0-9]+$", result)
    if len(directories) != 1:
        raise RuntimeError("unexpected private Guest path")
    directory = directories[0]
    encoded_path = directory + "/probe.b64"
    apk_path = directory + "/probe.apk"
    try:
        encoded = base64.b64encode(payload).decode("ascii")
        for offset in range(0, len(encoded), 2048):
            execute(f"printf %s '{encoded[offset:offset + 2048]}' >> {encoded_path}")
        execute(f"base64 -d {encoded_path} > {apk_path}")
        hashes = execute(f"sha256sum {apk_path}").splitlines()
        if f"{hashlib.sha256(payload).hexdigest()}  {apk_path}" not in hashes:
            raise RuntimeError("Guest APK digest did not match the local artifact")
        install_result = execute(f"pm install -R --pkg {PACKAGE} -S {len(payload)} < {apk_path}")
        if "Success" not in install_result.splitlines():
            raise RuntimeError("Guest did not confirm diagnostic installation")
        if mode in ("mock", "all"):
            for grant in ("ACCESS_COARSE_LOCATION", "ACCESS_FINE_LOCATION", "ACCESS_BACKGROUND_LOCATION"):
                execute(f"pm grant --user 0 {PACKAGE} android.permission.{grant}")
        yield
    finally:
        try:
            if "PVM_PACKAGE_ABSENT" not in execute(package_not_present).splitlines():
                execute(f"pm uninstall {PACKAGE}")
        finally:
            execute(f"rm -f {encoded_path} {apk_path} && rmdir {directory}")


def read_region(execute):
    token = uuid.uuid4().hex
    execute(f"am force-stop {PACKAGE} && am start -W -n {PACKAGE}/.GuestRegionActivity --es reportId {token}")
    values = {}
    for _ in range(4):
        lines = execute(f"logcat -d -v raw -s PvmRegion:I | grep -F '{token} ' || true").splitlines()
        for line in lines:
            if line.startswith(f"{token} ") and "=" in line:
                key, value = line[len(token) + 1:].split("=", 1)
                if key in READINGS:
                    values[key] = value
        if READINGS <= values.keys() and values["systemLocales"] not in ("", "unavailable"):
            return values
        time.sleep(0.5)
    raise RuntimeError("diagnostic did not return its public Android API readings")


def report(label, values):
    print(label, flush=True)
    for key, value in values.items():
        print(f"  {key}={value}", flush=True)


def checked_flag(execute, command):
    flags = [line for line in execute(command).splitlines() if line in ("true", "false")]
    if len(flags) != 1:
        raise RuntimeError(f"Guest system command did not return one flag: {command}")
    return flags[0]


def test_time_zone(execute, baseline):
    original_zone = baseline["timeZone"]
    if original_zone == TIME_ZONE:
        raise RuntimeError("use a Guest with a different baseline zone")
    automatic_status = "cmd time_zone_detector is_auto_detection_enabled"
    automatic = checked_flag(execute, automatic_status)
    try:
        execute(f"cmd alarm set-timezone {TIME_ZONE}")
        changed = read_region(execute)
        expected = dict(baseline, timeZone=TIME_ZONE, dateTime=changed["dateTime"])
        if changed != expected or changed["dateTime"] == baseline["dateTime"]:
            raise RuntimeError("changed Guest zone did not affect the date sample while retaining Locale and formats")
        report("Guest Android API after time-zone change", changed)
    finally:
        execute(f"cmd alarm set-timezone {shlex.quote(original_zone)}")
    restored = read_region(execute)
    if restored != baseline or checked_flag(execute, automatic_status) != automatic:
        raise RuntimeError("Guest time-zone settings did not return to baseline")
    report("Restored Guest Android API", restored)


def location_enabled(execute):
    return checked_flag(execute, "cmd location is-location-enabled")


def mock_mode(execute):
    results = execute("cmd appops get com.android.shell android:mock_location").splitlines()
    if "No operations." in results:
        return "default"
    for line in results:
        match = re.match(r"MOCK_LOCATION:\s*(allow|ignore|deny|default|foreground)\b", line, re.IGNORECASE)
        if match:
            return match.group(1)
    raise RuntimeError("unexpected Guest mock app-op")


def test_mock(execute, baseline):
    previous_enabled = location_enabled(execute)
    previous_mode = mock_mode(execute)
    if baseline["syntheticLocation"] != "absent":
        raise RuntimeError("the dedicated test provider did not start empty")

    provider_added = False
    try:
        execute("cmd appops set com.android.shell android:mock_location allow")
        if previous_enabled == "false":
            execute("cmd location set-location-enabled true")
        execute(f"cmd location providers add-test-provider {PROVIDER}")
        provider_added = True
        execute(f"cmd location providers set-test-provider-enabled {PROVIDER} true")
        execute(f"cmd location providers set-test-provider-location {PROVIDER} --location {LOCATION}")
        changed = read_region(execute)
        expected = f"{LOCATION} mock=true provider={PROVIDER}"
        if changed["syntheticLocation"] != expected:
            raise RuntimeError("Guest app did not receive the marked synthetic coordinates")
        report("Guest Android API with test provider", changed)
    finally:
        try:
            if provider_added:
                execute(f"cmd location providers remove-test-provider {PROVIDER}")
        finally:
            try:
                if previous_enabled == "false":
                    execute("cmd location set-location-enabled false")
            finally:
                execute(f"cmd appops set com.android.shell android:mock_location {previous_mode}")
    restored = read_region(execute)
    if restored != baseline or location_enabled(execute) != previous_enabled or mock_mode(execute) != previous_mode:
        raise RuntimeError("Guest mock provider or related settings did not return to baseline")
    report("Restored Guest Android API", restored)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=("read", "timezone", "mock", "all"))
    parser.add_argument("--output", type=Path, required=True, help="running offline desktop fixture's output directory")
    parser.add_argument("--apk", type=Path, required=True, help="the locally built region diagnostic APK")
    args = parser.parse_args()
    execute = private_guest(args.output)
    with installed_probe(execute, args.apk, args.mode):
        baseline = read_region(execute)
        report("Guest baseline Android API", baseline)
        if args.mode in ("mock", "all"):
            test_mock(execute, baseline)
        if args.mode in ("timezone", "all"):
            test_time_zone(execute, baseline)


if __name__ == "__main__":
    main()
