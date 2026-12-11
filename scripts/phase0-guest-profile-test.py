"""Verify the released offline region script using a disposable Android 15 guest."""
import argparse
from pathlib import Path
import base64
import gzip
import hashlib
import re
import runpy

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("--output", type=Path, required=True)
parser.add_argument("--helper", type=Path, required=True)
parser.add_argument("--previous", type=Path, help="exercise upgrade from the pinned 0.3.x probe")
args = parser.parse_args()
fixture = runpy.run_path(str(Path(__file__).with_name("phase0-guest-region-test.py")))
output = args.output
execute = fixture["private_guest"](output, timeout=140)
package = "dev.pocketvm.regionprobe"


def stage(path, payload):
    encoded = base64.b64encode(gzip.compress(payload)).decode("ascii")
    for offset in range(0, len(encoded), 2800):
        execute(f"printf %s '{encoded[offset:offset + 2800]}' >> {path}.b64")
    execute(f"base64 -d {path}.b64 | gzip -d > {path} && chmod 400 {path} && rm {path}.b64")
    if f"{hashlib.sha256(payload).hexdigest()}  {path}" not in execute(f"sha256sum {path}").splitlines():
        raise RuntimeError("staged payload corrupted")


def check(path, check_id, action, result, expected_values):
    output = execute(f"/system/bin/sh {path} {check_id} {action} || true")
    lines = [line for line in output.splitlines() if line.startswith("PVM_REGION_")]
    for line in lines:
        print(line, flush=True)
    expected_result = f"PVM_REGION_RESULT:{check_id}:{result}"
    if lines[-1:] != [expected_result]:
        raise RuntimeError(f"expected {expected_result}")
    prefix = f"PVM_REGION_VALUE:{check_id}:"
    values = dict(line[len(prefix):].split("=", 1) for line in lines[:-1] if line.startswith(prefix))
    if expected_values.items() - values.items():
        raise RuntimeError(f"missing expected values for {check_id}")
    samples = [base64.b64decode(values[key], validate=True).decode("utf-8") for key in ("number", "currency", "dateTime")]
    print("Samples", check_id, *samples, sep=" | ", flush=True)
    if values["formatsMatch"] != "true" or values["appLocale"] != values["locale"] or values["formatLocale"] != values["locale"]:
        raise RuntimeError("system, app and format defaults differ")
    for tag, number, currency, date in (("fr-FR", "12\u202f345,67", "€", "janvier"),
                                        ("ja-JP", "12,345.67", "￥", "2024年1月1日"),
                                        ("en-US", "12,345.67", "$", "December 31, 2023" if values["timeZone"] == "America/New_York" else "January 1, 2024")):
        if values["locale"] == tag and (number != samples[0] or currency not in samples[1] or date not in samples[2]):
            raise RuntimeError(f"unexpected format samples for {tag}")
    permission = execute(f"cmd appops get --user 0 {package} android:write_settings; "
                         f"dumpsys package {package} | grep CHANGE_CONFIGURATION")
    if "granted=true" in permission or not re.search(r"(Default mode|WRITE_SETTINGS): default", permission):
        raise RuntimeError("temporary configuration access was not released")
    return values


script = Path("phase0-probe/assets/guest-region.sh").read_text(encoding="utf-8")
where = execute("mktemp -d /data/local/tmp/pvm-region-live.XXXXXXXX")
matches = re.findall(r"(?m)^/data/local/tmp/pvm-region-live\.[A-Za-z0-9]+$", where)
if len(matches) != 1:
    raise RuntimeError("unexpected Guest fixture staging directory")
folder = matches[0]
normal = folder + "/profile.sh"
failure = folder + "/failure.sh"
helper = folder + "/guest-region-helper.apk"
old = folder + "/old.apk"
package_check = f"pm path --user 0 {package} >/dev/null 2>&1 || echo PVM_PACKAGE_ABSENT"
if "PVM_PACKAGE_ABSENT" not in execute(package_check).splitlines():
    raise RuntimeError("refusing to touch a preexisting probe package")
try:
    stage(normal, script.encode())
    stage(failure, script.replace("35.6762,139.6503", "35.6000,139.6000").encode())
    stage(helper, args.helper.read_bytes())
    if args.previous:
        payload = args.previous.read_bytes()
        if hashlib.sha256(payload).hexdigest() != "76328a0493e704e145f529c8f1d9bb83e2df348551e7626e97e450cf0f9712f2":
            raise ValueError("unexpected 0.3.x helper")
        stage(old, payload)
        if "Success" not in execute(f"pm install -R -g --user 0 --pkg {package} -S {len(payload)} < {old}").splitlines():
            raise RuntimeError("old package was not installed")
    before = check(normal, "before", "read", "OK", {"profile": "none", "mockLocation": "false"})
    starting = {"profile": "none", "mockLocation": "false", "timeZone": before["timeZone"],
                "locale": before["locale"]}
    try:
        new_york = {"profile": "new_york", "timeZone": "America/New_York", "locale": "en-US",
                    "mockLocation": "true", "latitude": "40.7128", "longitude": "-74.0060"}
        check(normal, "new_york", "new_york", "OK", new_york)
        check(normal, "repeat_new_york", "new_york", "OK", dict(new_york, detail="alreadyApplied"))
        check(failure, "forced_failure", "tokyo", "FAIL",
              dict(new_york, detail="previousProfileRestored"))
        check(normal, "verified_rollback", "read", "OK", new_york)
        check(normal, "paris", "paris", "OK",
              {"profile": "paris", "timeZone": "Europe/Paris", "locale": "fr-FR",
               "mockLocation": "true", "latitude": "48.8566", "longitude": "2.3522"})
        check(normal, "tokyo", "tokyo", "OK",
              {"profile": "tokyo", "timeZone": "Asia/Tokyo", "locale": "ja-JP",
               "mockLocation": "true", "latitude": "35.6762", "longitude": "139.6503"})
    finally:
        check(normal, "restored", "restore", "OK", starting)
        check(normal, "repeat_restore", "restore", "OK", starting)
finally:
    try:
        if "PVM_PACKAGE_ABSENT" not in execute(package_check).splitlines():
            execute(f'path=$(pm path --user 0 {package} | sed -n "s/^package://p"); '
                    f'(cmp -s -- {helper} "$path" || cmp -s -- {old} "$path") && pm uninstall {package}')
    finally:
        execute(f"rm -f {normal} {failure} {helper} {old} {normal}.b64 {failure}.b64 {helper}.b64 {old}.b64 && rmdir {folder}")
