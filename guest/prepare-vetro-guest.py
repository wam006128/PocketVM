"""Prepare the pinned Vetro v4 fixture, without a Rust runtime or guest networking."""

import hashlib
import json
from pathlib import Path
import struct
import sys
import tempfile
import threading


MANIFEST_SHA256 = "669ae7ad5a136093675d39f360336ebcfffdc2979dbdef4ba9671cc08137182d"
LAYOUT_SHA256 = "886259161b87cdd623dc4e75c28c6eb3e2e20e1b5fb9104fe077c76cedc653fb"


def verified(path, expected, size=None):
    if size is not None and path.stat().st_size != size:
        raise ValueError(f"size mismatch: {path.name}")
    with path.open("rb") as stream:
        if hashlib.file_digest(stream, "sha256").hexdigest() != expected:
            raise ValueError(f"SHA-256 mismatch: {path.name}")
    return path


def u32(data, offset):
    return struct.unpack_from("<I", data, offset)[0]


def round_up(length, page):
    return (length + page - 1) // page * page


def section(data, offset, length):
    if offset < 0 or offset + length > len(data):
        raise ValueError("boot image section outside its file")
    return data[offset:offset + length]


def cstr(data):
    return data.partition(b"\0")[0].decode("ascii").strip()


def assemble_boot(directory):
    # See the fixed Vetro release's crates/vetro-machine/src/android/mod.rs
    # and bootconfig.rs. The verified fixture uses Android boot v4, one vendor
    # platform ramdisk, and a raw AArch64 Image rather than a compressed kernel.
    boot = (directory / "boot.img").read_bytes()
    generic = (directory / "init_boot.img").read_bytes()
    vendor = (directory / "vendor_boot.img").read_bytes()
    if any(data[:8] != b"ANDROID!" or u32(data, 40) != 4 for data in (boot, generic)):
        raise ValueError("expected Android boot and init_boot v4")
    if vendor[:8] != b"VNDRBOOT" or u32(vendor, 8) != 4:
        raise ValueError("expected Android vendor_boot v4")
    if u32(generic, 8) != 0 or u32(boot, 12) != 0:
        raise ValueError("unexpected kernel or generic ramdisk layout")
    kernel = section(boot, 4096, u32(boot, 8))
    if kernel[56:60] != b"ARM\x64":
        raise ValueError("expected an uncompressed ARM64 Linux Image")

    page = u32(vendor, 12)
    if page not in (2048, 4096):
        raise ValueError("unexpected vendor boot page size")
    offset = round_up(2128, page)
    ramdisk_size, dtb_size = u32(vendor, 24), u32(vendor, 2100)
    vendor_ramdisk = section(vendor, offset, ramdisk_size)
    table_offset = offset + round_up(ramdisk_size, page) + round_up(dtb_size, page)
    table_size, count, entry_size, cfg_size = struct.unpack_from("<IIII", vendor, 2112)
    if (count, entry_size, table_size) != (1, 108, 108):
        raise ValueError("expected a single vendor platform ramdisk")
    if struct.unpack_from("<III", vendor, table_offset) != (ramdisk_size, 0, 1):
        raise ValueError("vendor ramdisk descriptor does not match the image")
    cfg = cstr(section(vendor, table_offset + round_up(table_size, page), cfg_size))

    overrides = {
        "androidboot.lcd_density": "160",
        "androidboot.serialno": "POCKETVMTEST",
        "androidboot.hardware.sku": "tablet",
        "androidboot.console": "ttyAMA0",
        "androidboot.serialconsole": "1",
    }
    config_lines = [line for line in cfg.splitlines() if line.partition("=")[0].strip() not in overrides]
    config_lines.extend(f'{key} = "{value}"' for key, value in overrides.items())
    cfg_bytes = ("\n".join(config_lines) + "\n").encode("ascii") + b"\0"
    generic_ramdisk = section(generic, 4096, u32(generic, 12))
    ramdisks = vendor_ramdisk + generic_ramdisk
    magic = b"#BOOTCONFIG\n"
    cfg_bytes += bytes((-len(ramdisks) - len(cfg_bytes) - 8 - len(magic)) % 4)
    if len(cfg_bytes) > 32767:
        raise ValueError("bootconfig exceeds kernel limit")
    trailer = struct.pack("<II", len(cfg_bytes), sum(cfg_bytes)) + magic
    cmdline = " ".join((cstr(boot[44:1580]), cstr(vendor[28:2076]), "bootconfig console=ttyAMA0 loglevel=7"))
    (directory / "Image").write_bytes(kernel)
    (directory / "initrd").write_bytes(ramdisks + cfg_bytes + trailer)
    (directory / "cmdline").write_text(cmdline.strip() + "\n", encoding="ascii")
    print("v4 boot images validated and assembled", len(kernel), len(ramdisks), len(cfg_bytes), flush=True)


def main():
    source = Path(sys.argv[1]).resolve()
    sys.path.insert(0, str(source / "relay" / "py"))
    from vetro_connect.machine_image import assemble_disk

    fixture = Path(__file__).resolve().parent
    inputs = fixture / "input"
    manifest = json.loads(verified(inputs / "manifest.json", MANIFEST_SHA256).read_bytes())
    layout = json.loads(verified(inputs / "disk.json", LAYOUT_SHA256).read_bytes())
    used = {"boot.img", "init_boot.img", "vendor_boot.img", "userdata.img", "super.img"}
    metadata = {info["path"]: info for info in manifest["files"] if info["path"] in used}
    metadata["disk-head.bin"] = next(info for info in layout["files"] if info["path"] == "disk-head.bin")
    if set(metadata) != used | {"disk-head.bin"}:
        raise ValueError("fixture image set incomplete")
    directory = Path(tempfile.mkdtemp(prefix="pvm-guest-", dir="/tmp"))
    print("Guest work dir", directory, flush=True)
    for name, info in metadata.items():
        verified(inputs / name, info["sha256"], info["size"])
        (directory / name).symlink_to(inputs / name)
    assemble_boot(directory)
    assemble_disk(directory, layout, threading.Event())
    disk = directory / "disk.img"
    with disk.open("rb") as stream:
        stream.seek(512)
        if stream.read(8) != b"EFI PART":
            raise ValueError("assembled disk lacks its GPT header")
    if disk.stat().st_size != layout["size"]:
        raise ValueError("assembled disk size does not match its layout")
    disk.chmod(0o400)
    (fixture / "prepared-path.txt").write_text(str(directory) + "\n", encoding="ascii")
    print("Verified GPT prepared", disk.stat().st_size, "bytes", flush=True)


if __name__ == "__main__":
    main()
