#!/usr/bin/env python3
"""Launch and interact with the offline, prepared ARM64 AOSP test fixture in Linux."""

import argparse
from contextlib import contextmanager
import json
import os
from pathlib import Path
import shutil
import socket
import subprocess
import tempfile
import time


@contextmanager
def monitor(runtime):
    with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as connection:
        connection.settimeout(20)
        connection.connect(str(runtime / "qmp.sock"))
        with connection.makefile("rb") as stream:
            if "QMP" not in json.loads(stream.readline()):
                raise RuntimeError("invalid QMP greeting")

            def command(name, **arguments):
                request = {"execute": name, "arguments": arguments, "id": name}
                connection.sendall(json.dumps(request).encode("ascii") + b"\n")
                while line := stream.readline():
                    reply = json.loads(line)
                    if reply.get("id") != name:
                        continue
                    if "error" in reply:
                        raise RuntimeError(f"QMP {name}: {reply['error']['desc']}")
                    return reply.get("return")
                raise RuntimeError(f"QMP closed during {name}")

            command("qmp_capabilities")
            yield command


def launch(args):
    prepared = args.prepared.resolve(strict=True)
    output = args.output.resolve()
    output.mkdir(parents=True, exist_ok=False)
    with tempfile.TemporaryDirectory(prefix="pvm-aosp-ui-", dir="/tmp") as temp:
        runtime = Path(temp)
        for name in ("disk.img", "Image", "initrd", "cmdline"):
            (runtime / name).symlink_to((prepared / name).resolve(strict=True))
        subprocess.run(
            ["qemu-img", "create", "-f", "qcow2", "-F", "raw", "-b", "disk.img", "data.qcow2"],
            cwd=runtime,
            check=True,
        )
        cmdline = (runtime / "cmdline").read_text().strip()
        cmdline += " earlycon=pl011,mmio32,0x09000000"
        console_input = runtime / "console.in"
        os.mkfifo(console_input, 0o600)
        qemu = [
            args.qemu, "-nodefaults", "-no-user-config", "-S",
            "-machine", "virt,gic-version=3,its=off", "-accel", "tcg,thread=multi",
            "-cpu", "cortex-a53", "-smp", "4", "-m", "3072",
            "-global", "virtio-mmio.force-legacy=false",
            "-kernel", "Image", "-initrd", "initrd", "-append", cmdline,
            "-display", "none", "-monitor", "none", "-nic", "none", "-no-reboot",
            "-qmp", "unix:qmp.sock,server=on,wait=off",
            "-chardev", "file,id=serial-console,path=serial.log,input-path=console.in",
            "-serial", "chardev:serial-console",
            "-device", "virtio-gpu-device,xres=960,yres=600",
            "-device", "virtio-keyboard-device",
            # Both pointing devices register a QEMU button handler. Use one
            # so the touch button and touch positions reach the same device.
            "-device", "virtio-tablet-device" if args.tablet else "virtio-multitouch-device",
            "-drive", "file=data.qcow2,format=qcow2,if=none,id=disk",
            "-device", "virtio-blk-device,drive=disk",
        ]
        # Keep a writer open so QEMU can open the FIFO and it never gets a
        # writer EOF between diagnostics. Guest UART output always uses a file.
        with os.fdopen(os.open(console_input, os.O_RDWR | os.O_NONBLOCK), "wb"), (output / "qemu.log").open("wb") as log:
            with subprocess.Popen(qemu, cwd=runtime, stdin=subprocess.DEVNULL, stdout=log, stderr=log) as process:
                try:
                    deadline = time.monotonic() + 15
                    while not (runtime / "qmp.sock").is_socket():
                        if process.poll() is not None or time.monotonic() >= deadline:
                            raise RuntimeError(f"QMP socket unavailable; see {output / 'qemu.log'}")
                        time.sleep(0.1)
                    with monitor(runtime) as command:
                        command("cont")
                        print("QMP guest", command("query-status"), flush=True)
                    (output / "runtime-path.txt").write_text(str(runtime) + "\n", encoding="ascii")
                    print("Control directory", output, flush=True)
                    return process.wait(timeout=args.timeout)
                finally:
                    if process.poll() is None:
                        process.terminate()
                        try:
                            process.wait(timeout=10)
                        except subprocess.TimeoutExpired:
                            process.kill()
                            process.wait()
                    if (runtime / "serial.log").is_file():
                        shutil.copyfile(runtime / "serial.log", output / "serial.log")


def scaled_coordinates(x, y):
    if not (0 <= x < 960 and 0 <= y < 600):
        raise ValueError("coordinates must be on the 960 by 600 display")
    return {"x": round(x * 32767 / 959), "y": round(y * 32767 / 599)}


def absolute(x, y):
    return [
        {"type": "abs", "data": {"axis": axis, "value": value}}
        for axis, value in scaled_coordinates(x, y).items()
    ]


def left_button(down):
    return {"type": "btn", "data": {"button": "left", "down": down}}


def touch_event(kind, tracking_id, axis="x", value=0):
    return {"type": "mtt", "data": {
        "type": kind, "slot": 0, "tracking-id": tracking_id, "axis": axis, "value": value,
    }}


def touch_position(kind, x, y):
    return [
        touch_event(kind, 0),
        touch_button(True),
        *(touch_event("data", 0, axis, value) for axis, value in scaled_coordinates(x, y).items()),
    ]


def touch_button(down):
    return {"type": "btn", "data": {"button": "touch", "down": down}}


def intermediate_points(x0, y0, x1, y1):
    for step in range(1, 13):
        yield (round(x0 + (x1 - x0) * step / 12), round(y0 + (y1 - y0) * step / 12))


def control(args):
    output = args.output.resolve(strict=True)
    runtime = Path((output / "runtime-path.txt").read_text(encoding="ascii").strip())
    if runtime.parent != Path("/tmp") or not runtime.name.startswith("pvm-aosp-ui-"):
        raise ValueError("invalid test-run socket directory")
    if runtime.stat().st_mode & 0o077:
        raise ValueError("test-run socket directory must be private")
    if args.action == "diagnose-input":
        serial = runtime / "serial.log"
        if b"console:/ $" not in serial.read_bytes():
            raise RuntimeError("Guest diagnostic shell prompt has not appeared")
        fd = os.open(runtime / "console.in", os.O_WRONLY | os.O_NONBLOCK)
        with os.fdopen(fd, "wb", buffering=0) as console:
            console.write(
                b"echo POCKETVM_INPUT_DEVICES_BEGIN; dumpsys input | grep -A 24 'QEMU Virtio MultiTouch'; "
                b"echo POCKETVM_INPUT_DEVICES_END\n"
            )
        return
    with monitor(runtime) as command:
        if args.action == "capture":
            if Path(args.name).name != args.name or not args.name.endswith(".ppm"):
                raise ValueError("capture name must be a plain .ppm filename")
            output_image = output / args.name
            if output_image.exists():
                raise FileExistsError(output_image)
            command("screendump", filename=str(output_image))
            print(output_image)
        elif args.action == "click":
            x, y = args.point
            command("input-send-event", events=absolute(x, y))
            command("input-send-event", events=[left_button(True)])
            time.sleep(0.1)
            command("input-send-event", events=[left_button(False)])
        elif args.action == "drag":
            x0, y0, x1, y1 = args.points
            start = absolute(x0, y0)
            scaled_coordinates(x1, y1)
            command("input-send-event", events=start)
            command("input-send-event", events=[left_button(True)])
            try:
                for x, y in intermediate_points(x0, y0, x1, y1):
                    command("input-send-event", events=absolute(x, y))
                    time.sleep(0.035)
            finally:
                command("input-send-event", events=[left_button(False)])
        elif args.action in ("tap", "swipe"):
            points = args.point if args.action == "tap" else args.points
            x0, y0 = points[:2]
            if args.action == "swipe":
                scaled_coordinates(*points[2:])
            command("input-send-event", events=touch_position("begin", x0, y0))
            try:
                if args.action == "swipe":
                    for x, y in intermediate_points(*points):
                        command("input-send-event", events=touch_position("update", x, y))
                        time.sleep(0.035)
                else:
                    time.sleep(0.1)
            finally:
                command("input-send-event", events=[touch_event("end", -1), touch_button(False)])
        elif args.action == "status":
            serial = runtime / "serial.log"
            booted = serial.exists() and b"VETRO: sys.boot_completed=1" in serial.read_bytes()
            print("QMP", command("query-status"), "Android boot completed", booted)
        elif args.action == "key":
            command("send-key", keys=[{"type": "qcode", "data": args.name}])
        elif args.action == "quit":
            command("quit")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    actions = parser.add_subparsers(dest="action", required=True)
    boot = actions.add_parser("launch")
    boot.add_argument("--prepared", type=Path, required=True)
    boot.add_argument("--output", type=Path, required=True)
    boot.add_argument("--qemu", default="qemu-system-aarch64")
    boot.add_argument("--timeout", type=int, default=600)
    boot.add_argument("--tablet", action="store_true", help="test a tablet pointer in place of the touch device")
    boot.set_defaults(handler=launch)
    for name in ("capture", "click", "drag", "tap", "swipe", "key", "status", "diagnose-input", "quit"):
        action = actions.add_parser(name)
        action.add_argument("--output", type=Path, required=True)
        action.set_defaults(handler=control)
        if name in ("capture", "key"):
            action.add_argument("name")
        elif name in ("click", "tap"):
            action.add_argument("point", nargs=2, type=int)
        elif name in ("drag", "swipe"):
            action.add_argument("points", nargs=4, type=int)
    args = parser.parse_args()
    return args.handler(args)


if __name__ == "__main__":
    raise SystemExit(main())
