#!/usr/bin/env python3
"""Run the delivered APK in a private, offline ARM64 Android VM under WSL."""

import argparse
import hashlib
import os
from pathlib import Path
import runpy
import shlex
import shutil
import subprocess
import tempfile
import time
import uuid
import zipfile


HERE = Path(__file__).resolve().parent
PROJECT = HERE.parent
ARTIFACTS = PROJECT / "out/phase0"
FIXTURE = PROJECT / ".local/aosp-160cb2d"
MONITOR = runpy.run_path(str(HERE / "phase0-aosp-interaction.py"))["monitor"]


def checked_run(*command, cwd):
    subprocess.run(command, cwd=cwd, check=True, stdin=subprocess.DEVNULL)


def file_digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def prepare_assets(runtime, apk, bundle, output):
    apk = apk.resolve(strict=True)
    bundle = bundle.resolve(strict=True)
    apk_hash = file_digest(apk)
    bundle_hash = file_digest(bundle)
    (output / "assets-sha256.txt").write_text(
        f"{apk_hash}  pocketvm.apk\n{bundle_hash}  pocketvm.zip\n", encoding="ascii"
    )
    assets = runtime / "assets"
    assets.mkdir()
    shutil.copyfile(apk, assets / "pocketvm.apk")
    shutil.copyfile(bundle, assets / "pocketvm.zip")
    (assets / "sha256.txt").write_bytes((output / "assets-sha256.txt").read_bytes())
    raw_size = (apk.stat().st_size + bundle.stat().st_size) // (1 << 20) + 128
    checked_run(
        "mke2fs", "-q", "-F", "-t", "ext4", "-m", "0", "-L", "PVMTEST",
        "-d", str(assets), "transfer.raw", f"{raw_size}M", cwd=runtime,
    )
    shutil.rmtree(assets)


def stage_for_avd(args):
    output = args.output.resolve()
    output.mkdir(parents=True, exist_ok=False)
    with tempfile.TemporaryDirectory(prefix="pvm-desktop-assets-", dir="/tmp") as temp:
        runtime = Path(temp)
        prepare_assets(runtime, args.apk, args.bundle, output)
        shutil.copyfile(runtime / "transfer.raw", output / "transfer.raw")
    print("Verified input SHA-256 and staged the desktop test disk", flush=True)


def stage_offline_guest(runtime, bundle):
    # The original raw-disk preparation directory can disappear after a WSL restart.
    if file_digest(bundle) != "49f290ccbd6daf8f9a0bc052daf2267f4d4238eeb5da25cc8c31f9da3f5980cb":
        raise ValueError("Expected the verified Android 15 desktop guest bundle")
    with zipfile.ZipFile(bundle) as archive:
        for name in ("Image", "initrd", "cmdline", "base.qcow2", "data.qcow2"):
            archive.extract(name, runtime)
    (runtime / "base.qcow2").chmod(0o400)
    (runtime / "data.qcow2").rename(runtime / "outer.qcow2")


def launch(args):
    output = args.output.resolve()
    output.mkdir(parents=True, exist_ok=False)
    with tempfile.TemporaryDirectory(prefix="pvm-desktop-", dir="/tmp") as temp:
        runtime = Path(temp)
        if args.guest_only:
            stage_offline_guest(runtime, args.bundle)
        else:
            prepared_hint = FIXTURE / "prepared-path.txt"
            prepared = Path(prepared_hint.read_text(encoding="ascii").strip()).resolve(strict=True)
            print("Staging the test APK and Guest ZIP on a read-only VirtIO disk", flush=True)
            prepare_assets(runtime, args.apk, args.bundle, output)
            for name in ("Image", "initrd", "disk.img", "cmdline"):
                (runtime / name).symlink_to((prepared / name).resolve(strict=True))
            checked_run(
                "qemu-img", "create", "-q", "-f", "qcow2", "-F", "raw",
                "-b", "disk.img", "outer.qcow2", cwd=runtime,
            )
        cmdline = (runtime / "cmdline").read_text(encoding="ascii").strip()
        cmdline += " earlycon=pl011,mmio32,0x09000000"
        os.mkfifo(runtime / "uart.in", 0o600)
        fifo_handle = os.open(runtime / "uart.in", os.O_RDWR | os.O_NONBLOCK)
        qemu = [
            args.qemu, "-nodefaults", "-no-user-config", "-S",
            "-machine", "virt,gic-version=3,its=off", "-accel", "tcg,thread=multi",
            "-cpu", "cortex-a53", "-smp", str(args.cores), "-m", str(args.memory),
            "-global", "virtio-mmio.force-legacy=false",
            "-kernel", "Image", "-initrd", "initrd", "-append", cmdline,
            "-display", "none", "-monitor", "none", "-nic", "none", "-no-reboot",
            "-qmp", "unix:qmp.sock,server=on,wait=off",
            "-chardev", "file,id=uart,path=serial.log,input-path=uart.in",
            "-serial", "chardev:uart",
            "-device", "virtio-gpu-device,xres=960,yres=600",
            "-device", "virtio-keyboard-device",
            "-device", "virtio-multitouch-device",
            "-drive", "file=outer.qcow2,format=qcow2,if=none,id=outer",
            "-device", "virtio-blk-device,drive=outer",
        ]
        if not args.guest_only:
            qemu.extend(["-drive", "file=transfer.raw,format=raw,readonly=on,if=none,id=transfer",
                         "-device", "virtio-blk-device,drive=transfer"])
        if args.network_lab:
            if not args.guest_only:
                raise ValueError("--network-lab requires the isolated --guest-only fixture")
            # libslirp uses a TCP socketpair on loopback even for a purely local guestfwd.
            qemu = ["unshare", "--user", "--map-current-user", "--keep-caps", "--net",
                    "sh", "-ec", 'ip link set lo up && exec "$@"', "network-lab", *qemu]
            # The only exception to restricted forwarding is a fixed local echo service.
            # This process has no network listener and accepts no commands.
            qemu.extend([
                "-netdev", "user,id=lab,restrict=on,ipv6=off,guestfwd=tcp:10.0.2.100:8077-cmd:/bin/cat",
                "-device", "virtio-net-device,netdev=lab",
            ])
        try:
            with (output / "qemu.log").open("wb") as log:
                with subprocess.Popen(qemu, cwd=runtime, stdin=subprocess.DEVNULL,
                                      stdout=log, stderr=log) as process:
                    try:
                        deadline = time.monotonic() + 15
                        while not (runtime / "qmp.sock").is_socket():
                            if process.poll() is not None or time.monotonic() >= deadline:
                                raise RuntimeError(f"QMP unavailable; see {output / 'qemu.log'}")
                            time.sleep(0.1)
                        with MONITOR(runtime) as qmp:
                            qmp("cont")
                            print("Outer Android VM", qmp("query-status"), flush=True)
                        (output / "runtime-path.txt").write_text(str(runtime) + "\n", encoding="ascii")
                        return process.wait(timeout=args.timeout)
                    finally:
                        if process.poll() is None:
                            process.terminate()
                            try:
                                process.wait(timeout=15)
                            except subprocess.TimeoutExpired:
                                process.kill()
                                process.wait()
                        if (runtime / "serial.log").is_file():
                            shutil.copyfile(runtime / "serial.log", output / "outer-serial.log")
        finally:
            os.close(fifo_handle)


def runtime_directory(output):
    path = Path((output / "runtime-path.txt").read_text(encoding="ascii").strip())
    if path.parent != Path("/tmp") or not path.name.startswith("pvm-desktop-"):
        raise ValueError("invalid desktop test directory")
    if path.stat().st_mode & 0o077:
        raise ValueError("desktop test directory must be private")
    return path


def guest_command(runtime, command, timeout):
    marker = uuid.uuid4().hex.encode("ascii")
    begin = b"PVM_START_" + marker
    end = b"PVM_END_" + marker + b" "
    shell_line = (
        f"printf '\\nPVM_START_%s\\n' {marker.decode()}; "
        f"/system/bin/sh -c {shlex.quote(command)}; "
        f"printf '\\nPVM_END_%s %s\\n' {marker.decode()} \"$?\"\r"
    ).encode("utf-8")
    if len(shell_line) >= 4096:
        raise ValueError("guest shell command exceeds UART line limit")

    fifo = runtime / "uart.in"
    with (runtime / "serial.log").open("rb") as serial:
        serial.seek(0, os.SEEK_END)
        with fifo.open("wb", buffering=0) as writer:
            writer.write(shell_line)
        until = time.monotonic() + timeout
        data = b""
        while time.monotonic() < until:
            data += serial.read()
            start = data.find(b"\n" + begin)
            finish = data.find(b"\n" + end, start + len(begin))
            if start >= 0 and finish >= 0:
                status_start = finish + len(end) + 1
                status_end = data.find(b"\n", status_start)
                if status_end >= 0:
                    message = data[start + len(begin) + 1:finish].strip(b"\r\n")
                    print(message.decode("utf-8", errors="replace"))
                    return int(data[status_start:status_end].strip())
            time.sleep(0.2)
    raise TimeoutError("private guest UART did not finish the command")


def control(args):
    output = args.output.resolve(strict=True)
    runtime = runtime_directory(output)
    if args.action == "console":
        return guest_command(runtime, args.command, args.timeout)
    with MONITOR(runtime) as qmp:
        if args.action == "capture":
            if Path(args.name).name != args.name or not args.name.endswith(".ppm"):
                raise ValueError("image must be a plain PPM filename")
            target = output / args.name
            if target.exists():
                raise FileExistsError(target)
            qmp("screendump", filename=str(target))
        elif args.action == "status":
            booted = b"VETRO: sys.boot_completed=1" in (runtime / "serial.log").read_bytes()
            print(qmp("query-status"), "outer_android_boot_completed=", booted)
        elif args.action == "quit":
            qmp("quit")
    return 0


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    actions = parser.add_subparsers(dest="action", required=True)
    boot = actions.add_parser("launch")
    boot.add_argument("--output", type=Path, required=True)
    boot.add_argument("--guest-only", action="store_true", help="Boot the pinned ZIP directly for offline Guest diagnostics")
    boot.add_argument("--network-lab", action="store_true", help="Add a restricted QEMU network with a local-only echo endpoint")
    boot.add_argument("--apk", type=Path, default=ARTIFACTS / "pocketvm-android15-debug.apk")
    boot.add_argument("--bundle", type=Path, default=ARTIFACTS / "pocketvm-android15-guest.zip")
    boot.add_argument("--qemu", default="qemu-system-aarch64")
    boot.add_argument("--memory", type=int, default=6144)
    boot.add_argument("--cores", type=int, default=6)
    boot.add_argument("--timeout", type=int, default=4200)
    boot.set_defaults(callback=launch)
    stage = actions.add_parser("stage-avd")
    stage.add_argument("--output", type=Path, required=True)
    stage.add_argument("--apk", type=Path, default=ARTIFACTS / "pocketvm-android15-debug.apk")
    stage.add_argument("--bundle", type=Path, default=ARTIFACTS / "pocketvm-android15-guest.zip")
    stage.set_defaults(callback=stage_for_avd)
    for action in ("status", "console", "capture", "quit"):
        child = actions.add_parser(action)
        child.add_argument("--output", type=Path, required=True)
        child.set_defaults(callback=control)
        if action == "console":
            child.add_argument("command")
            child.add_argument("--timeout", type=int, default=60)
        if action == "capture":
            child.add_argument("name")
    args = parser.parse_args()
    return args.callback(args)


if __name__ == "__main__":
    raise SystemExit(main())
