"""Package the verified Vetro fixture as a PocketVM Phase 0 guest archive."""

from pathlib import Path
import hashlib
import json
import os
import shutil
import subprocess
import tempfile
import zipfile


PROJECT = Path(__file__).resolve().parents[1]
PREPARED_HINT = PROJECT / ".local/aosp-160cb2d/prepared-path.txt"
OUTPUT = PROJECT / "out/phase0"
ZIP_NAME = "pocketvm-android15-guest.zip"
MANIFEST_NAME = "guest-manifest.txt"
BOOT_FILES = ("Image", "initrd", "cmdline")
PAYLOAD_FILES = (*BOOT_FILES, "base.qcow2", "data.qcow2")
BUFFER_SIZE = 4 * 1024 * 1024


def qemu_img(directory, *args):
    result = subprocess.run(
        ["qemu-img", *args], cwd=directory, check=True, stdout=subprocess.PIPE
    )
    return result.stdout


def fingerprint(stream):
    digest = hashlib.sha256()
    size = 0
    for chunk in iter(lambda: stream.read(BUFFER_SIZE), b""):
        digest.update(chunk)
        size += len(chunk)
    return digest.hexdigest(), size


def make_disks(prepared, stage):
    source = prepared / "disk.img"
    with source.open("rb") as stream:
        stream.seek(512)
        if stream.read(8) != b"EFI PART":
            raise ValueError("prepared disk has no GPT signature at LBA 1")

    subprocess.run(
        ["qemu-img", "convert", "-p", "-f", "raw", "-O", "qcow2", "-c",
         str(source), "base.qcow2"],
        cwd=stage, check=True,
    )
    qemu_img(stage, "create", "-f", "qcow2", "-F", "qcow2",
             "-b", "base.qcow2", "data.qcow2")
    base = json.loads(qemu_img(stage, "info", "--output=json", "base.qcow2"))
    overlay = json.loads(qemu_img(stage, "info", "--output=json", "data.qcow2"))
    if (base["format"] != "qcow2" or base.get("backing-filename") is not None
            or base["virtual-size"] != source.stat().st_size):
        raise ValueError("base QCOW2 differs from prepared raw disk layout")
    if (overlay["format"] != "qcow2" or overlay.get("backing-filename") != "base.qcow2"
            or overlay.get("backing-filename-format") != "qcow2"
            or overlay["virtual-size"] != base["virtual-size"]):
        raise ValueError("overlay does not reference the exact sibling base QCOW2")

    print("Checking converted disk and clean overlay", flush=True)
    qemu_img(stage, "check", "-f", "qcow2", "base.qcow2")
    qemu_img(stage, "check", "-f", "qcow2", "data.qcow2")
    qemu_img(stage, "compare", "-f", "raw", "-F", "qcow2", str(source), "data.qcow2")


def write_zip(path, payload):
    with zipfile.ZipFile(path, "w", compression=zipfile.ZIP_STORED) as archive:
        for name, source in payload.items():
            info = zipfile.ZipInfo(name)
            info.file_size = source.stat().st_size
            with source.open("rb") as data, archive.open(info, "w") as entry:
                shutil.copyfileobj(data, entry, length=BUFFER_SIZE)


def check_zip(path, expected):
    with zipfile.ZipFile(path) as archive:
        if archive.namelist() != list(PAYLOAD_FILES):
            raise ValueError("unexpected ZIP entry order or content")
        for info in archive.infolist():
            if (info.compress_type != zipfile.ZIP_STORED or info.flag_bits & 0x08
                    or info.file_size != expected[info.filename][1]):
                raise ValueError(f"unexpected ZIP entry header: {info.filename}")
        for name, fingerprint_expected in expected.items():
            with archive.open(name) as entry:
                if fingerprint(entry) != fingerprint_expected:
                    raise ValueError(f"archived payload fails validation: {name}")


def main():
    prepared = Path(PREPARED_HINT.read_text(encoding="ascii").strip())
    if not prepared.is_absolute() or not prepared.is_dir():
        raise ValueError(f"prepared fixture is unavailable at {prepared}")
    for name in (*BOOT_FILES, "disk.img"):
        source = prepared / name
        if not source.is_file() or not source.stat().st_size:
            raise ValueError(f"missing or empty fixture file: {name}")
    if not shutil.which("qemu-img"):
        raise RuntimeError("qemu-img is required to package the fixture")

    OUTPUT.mkdir(parents=True, exist_ok=True)
    # Use a Linux temporary directory for QEMU's sparse disk conversion, and
    # stage delivery files beside their destination for atomic replacement.
    with tempfile.TemporaryDirectory(prefix="pocketvm-guest-package-") as disks, \
            tempfile.TemporaryDirectory(prefix=".guest-package-", dir=OUTPUT) as incoming:
        stage = Path(disks)
        incoming = Path(incoming)
        make_disks(prepared, stage)
        payload = {name: prepared / name for name in BOOT_FILES}
        payload.update((name, stage / name) for name in ("base.qcow2", "data.qcow2"))

        expected = {}
        for name, source in payload.items():
            with source.open("rb") as stream:
                expected[name] = fingerprint(stream)
        manifest = "".join(
            f"{digest} {size} {name}\n" for name, (digest, size) in expected.items()
        ).encode("ascii")
        (incoming / MANIFEST_NAME).write_bytes(manifest)
        print("Packing and verifying the five-file import archive", flush=True)
        write_zip(incoming / ZIP_NAME, payload)
        check_zip(incoming / ZIP_NAME, expected)
        os.replace(incoming / ZIP_NAME, OUTPUT / ZIP_NAME)
        os.replace(incoming / MANIFEST_NAME, OUTPUT / MANIFEST_NAME)
    print(f"Verified {OUTPUT / ZIP_NAME}", flush=True)


if __name__ == "__main__":
    main()
