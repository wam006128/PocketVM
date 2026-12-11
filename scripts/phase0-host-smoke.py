#!/usr/bin/env python3
"""Boot a generated, offline AArch64 guest and exercise QEMU over local IPC."""

import argparse
import json
import math
import os
from pathlib import Path
import shutil
import socket
import struct
import subprocess
import sys
import tempfile
import time


BOOT_OK = b"POCKETVM_ARM64_VIRTIO_BLOCK\n"
BOOT_NO_DISK = b"POCKETVM_ARM64_NO_VIRTIO_BLOCK\n"


def guest_binary():
    # Fixed board map from QEMU virt-7.2. The first PL011 is at 0x09000000 and
    # 32 VirtIO MMIO transports start at 0x0a000000 with 0x200-byte spacing.
    # The guest walks the transport DeviceID registers, writes to PL011 UARTDR,
    # and issues PSCI SYSTEM_OFF through HVC after receiving the byte 'q'.
    # Source for the board map: QEMU v7.2.0, hw/arm/virt.c (base_memmap).
    words = [
        0xD2A12018,  # 00: movz x24, #0x0900, lsl #16  ; PL011 base
        0x52806020,  # 04: movz w0, #0x301             ; RXEN | TXEN | UARTEN
        0xB9003300,  # 08: str w0, [x24, #0x30]        ; UARTCR
        0xD2A14003,  # 0c: movz x3, #0x0a00, lsl #16  ; first VirtIO transport
        0x52800404,  # 10: movz w4, #32                ; number of transports
        0xB9400862,  # 14: ldr w2, [x3, #0x08]         ; scan: DeviceID register
        0x7100085F,  # 18: cmp w2, #2                  ; block device ID
        0x540000E0,  # 1c: b.eq 0x38                   ; block device detected
        0x91080063,  # 20: add x3, x3, #0x200
        0x71000484,  # 24: subs w4, w4, #1
        0x54FFFF61,  # 28: b.ne 0x14                   ; next transport
        0,           # 2c: adr x1, no-disk marker      ; filled below
        0x14000003,  # 30: b 0x3c                      ; print selected marker
        0xD503201F,  # 34: nop
        0,           # 38: adr x1, success marker      ; filled below
        0x38401422,  # 3c: ldrb w2, [x1], #1          ; print: next byte
        0x34000062,  # 40: cbz w2, 0x4c               ; read serial input
        0xB9000302,  # 44: str w2, [x24]              ; UARTDR
        0x17FFFFFD,  # 48: b 0x3c
        0xB9401B02,  # 4c: ldr w2, [x24, #0x18]       ; input: UARTFR
        0x3727FFE2,  # 50: tbnz w2, #4, 0x4c          ; RXFE, no byte pending
        0xB9400302,  # 54: ldr w2, [x24]              ; UARTDR
        0x7101C45F,  # 58: cmp w2, #0x71              ; 'q'
        0x54FFFF81,  # 5c: b.ne 0x4c
        0x52800100,  # 60: movz w0, #8
        0x72B08000,  # 64: movk w0, #0x8400, lsl #16  ; PSCI SYSTEM_OFF 0x84000008
        0xD4000002,  # 68: hvc #0
        0x14000000,  # 6c: b 0x6c                      ; SYSTEM_OFF cannot return
    ]
    success_offset = 4 * len(words)
    failure_offset = success_offset + len(BOOT_OK) + 1
    for pc, target in ((0x2C, failure_offset), (0x38, success_offset)):
        delta = target - pc
        # ADR x1 encodes a signed 21-bit byte offset split into immlo/immhi.
        words[pc // 4] = 0x10000001 | ((delta & 3) << 29) | ((delta >> 2) << 5)
    return struct.pack(f"<{len(words)}I", *words) + BOOT_OK + b"\0" + BOOT_NO_DISK + b"\0"


def time_left(deadline):
    remaining = deadline - time.monotonic()
    if remaining <= 0:
        raise TimeoutError("QEMU smoke test reached its time limit")
    return remaining


def connect_private_socket(path, process, deadline):
    with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as connection:
        while process.poll() is None:
            connection.settimeout(time_left(deadline))
            try:
                connection.connect(str(path))
            except (FileNotFoundError, ConnectionRefusedError):
                time.sleep(0.05)
                continue
            if path.parent.stat().st_mode & 0o077 or not path.is_socket():
                raise RuntimeError(f"unsafe local socket location for {path.name}")
            return connection.dup()
    raise RuntimeError(f"QEMU exited with code {process.returncode} before opening {path.name}")


class Qmp:
    def __init__(self, connection, stream, deadline):
        self.connection = connection
        self.stream = stream
        self.deadline = deadline
        self.next_id = 0
        greeting = self.read()
        if "QMP" not in greeting:
            raise RuntimeError("QMP did not send its greeting")
        self.version = greeting["QMP"]["version"]["qemu"]
        self.command("qmp_capabilities")

    def read(self):
        self.connection.settimeout(time_left(self.deadline))
        line = self.stream.readline(65536)
        if not line.endswith(b"\n"):
            raise RuntimeError("QMP closed or sent an incomplete message")
        return json.loads(line)

    def command(self, name):
        self.next_id += 1
        message = json.dumps({"execute": name, "id": self.next_id}).encode("ascii")
        self.connection.settimeout(time_left(self.deadline))
        self.connection.sendall(message + b"\n")
        while True:
            response = self.read()
            if response.get("id") == self.next_id:
                if "error" in response:
                    raise RuntimeError(f"QMP {name}: {response['error']}")
                return response["return"]

    def expect_status(self, expected):
        status = self.command("query-status")
        if status.get("status") != expected or status.get("running") != (expected == "running"):
            raise RuntimeError(f"QMP expected state {expected}, observed {status}")

    def expect_guest_shutdown(self):
        while True:
            message = self.read()
            if message.get("event") == "SHUTDOWN":
                data = message.get("data", {})
                if data.get("guest") is not True or data.get("reason") != "guest-shutdown":
                    raise RuntimeError(f"unexpected QEMU shutdown event: {data}")
                return


def verify_guest(process, working_dir, deadline):
    with connect_private_socket(working_dir / "qmp.sock", process, deadline) as control:
        with connect_private_socket(working_dir / "uart.sock", process, deadline) as serial:
            with control.makefile("rb") as control_stream, serial.makefile("rb") as uart_stream:
                qmp = Qmp(control, control_stream, deadline)
                version = ".".join(str(qmp.version[key]) for key in ("major", "minor", "micro"))
                qmp.expect_status("prelaunch")
                print(f"PASS QEMU {version} QMP and PL011 use private filesystem sockets", flush=True)

                blocks = qmp.command("query-block")
                disks = [block.get("inserted", {}) for block in blocks]
                if not any(disk.get("node-name") == "probe-disk" and disk.get("ro") for disk in disks):
                    raise RuntimeError("QMP did not report the attached read-only block backend")

                qmp.command("cont")
                qmp.expect_status("running")
                serial.settimeout(time_left(deadline))
                marker = uart_stream.readline(128)
                if marker != BOOT_OK:
                    raise RuntimeError(f"expected ARM64 guest VirtIO marker via PL011, observed {marker!r}")
                print("PASS ARM64 guest code executed in TCG and saw the attached VirtIO block device", flush=True)

                qmp.command("stop")
                qmp.expect_status("paused")
                qmp.command("cont")
                qmp.expect_status("running")
                print("PASS QMP pause and resume", flush=True)

                serial.settimeout(time_left(deadline))
                serial.sendall(b"q")
                qmp.expect_guest_shutdown()
                if process.wait(timeout=time_left(deadline)) != 0:
                    raise RuntimeError(f"QEMU exited with code {process.returncode} after guest shutdown")
                print("PASS Guest received a serial byte and requested PSCI shutdown", flush=True)


def run_probe(executable, timeout):
    with tempfile.TemporaryDirectory(prefix="pvm-", dir="/tmp") as directory:
        working_dir = Path(directory)
        (working_dir / "guest.bin").write_bytes(guest_binary())
        (working_dir / "disk.raw").write_bytes(bytes(512))
        args = [
            executable,
            "-machine", "virt-7.2,secure=off,virtualization=off",
            "-accel", "tcg",
            "-cpu", "cortex-a57",
            "-m", "128M",
            "-S",
            "-nodefaults",
            "-no-user-config",
            "-display", "none",
            "-monitor", "none",
            "-nic", "none",
            "-qmp", "unix:qmp.sock,server=on,wait=off",
            "-chardev", "socket,id=probe-uart,path=uart.sock,server=on,wait=off",
            "-serial", "chardev:probe-uart",
            "-device", "loader,file=guest.bin,addr=0x40100000,cpu-num=0,force-raw=on",
            "-blockdev", "driver=file,node-name=probe-file,filename=disk.raw,read-only=on",
            "-blockdev", "driver=raw,node-name=probe-disk,file=probe-file,read-only=on",
            "-device", "virtio-blk-device,drive=probe-disk,id=probe-blk",
        ]
        with (working_dir / "qemu.log").open("w+b") as log:
            with subprocess.Popen(
                args, cwd=working_dir, stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=log
            ) as process:
                try:
                    verify_guest(process, working_dir, time.monotonic() + timeout)
                finally:
                    if process.poll() is None:
                        process.kill()
                        process.wait()
                    if process.returncode:
                        log.seek(max(0, log.seek(0, os.SEEK_END) - 4096))
                        diagnostics = log.read().decode("utf-8", errors="replace").strip()
                        if diagnostics:
                            print(diagnostics, file=sys.stderr)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--qemu", default="qemu-system-aarch64", help="QEMU executable or PATH entry")
    parser.add_argument("--timeout", type=float, default=30, help="maximum probe duration in seconds")
    args = parser.parse_args()
    if not sys.platform.startswith("linux"):
        parser.error("run this host probe in Linux or WSL2 with Linux QEMU")
    if not math.isfinite(args.timeout) or args.timeout <= 0:
        parser.error("--timeout must be finite and greater than zero")
    executable = shutil.which(args.qemu)
    if executable is None:
        parser.error("QEMU not found. Provide a Linux executable with --qemu or install qemu-system-arm.")
    try:
        run_probe(os.path.abspath(executable), args.timeout)
    except (OSError, RuntimeError, ValueError, subprocess.TimeoutExpired) as error:
        print(f"FAIL Phase 0 host smoke: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
