#!/usr/bin/env python3
"""Check the signed offline APK, embedded diagnostic and pinned Android 15 ZIP locally."""
import argparse
import hashlib
from pathlib import Path
import re
import subprocess
import tempfile
import zipfile


def require(condition, failure):
    if not condition:
        raise ValueError(failure)


def digest(stream):
    sha = hashlib.sha256()
    for block in iter(lambda: stream.read(4 * 1024 * 1024), b""):
        sha.update(block)
    return sha.hexdigest()


def check_package(path, package, permissions):
    verification = subprocess.check_output(["apksigner", "verify", "--verbose", str(path)], text=True)
    require(re.search(r"Verified using v3 scheme .*: true", verification), "missing APK v3 signature")
    listing = subprocess.check_output(["aapt", "dump", "permissions", str(path)], text=True)
    require(listing.splitlines()[0] == "package: " + package, "unexpected package")
    found = set(re.findall(r"uses-permission[^:]*: name='([^']+)'", listing))
    require(found == {"android.permission." + p for p in permissions}, "permission set changed")
    require(listing.count("uses-permission") == len(found), "ambiguous permission declaration")
    print("PASS", package, "v3 signature and", len(found), "permissions")


def verify(apk, guest, diagnostic):
    check_package(apk, "dev.pocketvm.phase0", set())
    with zipfile.ZipFile(apk) as archive:
        entries = archive.namelist()
        require(len(entries) == len(set(entries)), "duplicate APK entry")
        for abi in ("arm64-v8a", "x86_64"):
            for library in ("libqube.so", "libqemu-system-aarch64.so"):
                require("lib/" + abi + "/" + library in entries, "missing native engine")
        for script in ("guest-region.sh", "guest-ui-language.sh"):
            require(archive.read("assets/" + script) == (Path("phase0-probe/assets") / script).read_bytes(),
                    "APK contains outdated " + script)
        helper = archive.read("assets/guest-region-helper.apk")
        require(helper == diagnostic.read_bytes(), "embedded diagnostic differs from tested file")
        with tempfile.TemporaryDirectory(prefix="pvm-verify-") as staging:
            staged = Path(staging) / "helper.apk"
            staged.write_bytes(helper)
            check_package(staged, "dev.pocketvm.regionprobe", {
                "ACCESS_COARSE_LOCATION", "ACCESS_FINE_LOCATION", "ACCESS_BACKGROUND_LOCATION",
                "CHANGE_CONFIGURATION", "WRITE_SETTINGS",
            })
        manifest = archive.read("assets/guest-manifest.txt").decode("ascii").splitlines()
    with guest.open("rb") as stream:
        require(digest(stream) == "49f290ccbd6daf8f9a0bc052daf2267f4d4238eeb5da25cc8c31f9da3f5980cb",
                "guest ZIP digest changed")
    expected = ["Image", "initrd", "cmdline", "base.qcow2", "data.qcow2"]
    with zipfile.ZipFile(guest) as archive:
        require(len(manifest) == len(expected) and sorted(archive.namelist()) == sorted(expected),
                "unexpected Guest ZIP entries")
        for name, row in zip(expected, manifest):
            checksum, size, key = row.split()
            require(key == name and archive.getinfo(key).file_size == int(size), "guest size mismatch")
            with archive.open(name) as stream:
                require(digest(stream) == checksum, "guest manifest digest mismatch")
    print("PASS native engines, guest scripts, pinned ZIP and all five manifest entries")
    with apk.open("rb") as stream:
        print("APK SHA-256", digest(stream))


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("apk", type=Path)
    cli.add_argument("--guest", type=Path, default=Path("out/phase0/pocketvm-android15-guest.zip"))
    cli.add_argument("--helper", type=Path, default=Path("out/phase0/guest-region-helper-v5.apk"))
    args = cli.parse_args()
    verify(args.apk, args.guest, args.helper)
