#!/usr/bin/env bash
set -euo pipefail

if [[ $# != 2 || $2 != *.unsigned.apk ]]; then
    echo 'Usage: bash phase0-probe/build-apk.sh NATIVE_LIBS_DIR OUTPUT.unsigned.apk' >&2
    exit 2
fi

probe=$(cd -- "$(dirname -- "$0")" && pwd)
native=$(realpath -e -- "$1")
output=$(realpath -m -- "$2")
android_jar=${ANDROID_JAR:-/usr/lib/android-sdk/platforms/android-23/android.jar}
framework_apk=${AAPT_FRAMEWORK_APK:-$android_jar}
keymap=${PVM_QEMU_KEYMAP:-}
aapt=${AAPT:-aapt}
javac=${JAVAC:-javac}
jar=${JAR:-jar}
java=${JAVA:-java}
zipalign=${ZIPALIGN:-zipalign}

if [[ ! -d $native || ! -d $(dirname -- "$output") || -e $output ]]; then
    echo 'Provide a native library directory and an unused APK output path in an existing directory.' >&2
    exit 2
fi
if [[ ! -f $android_jar || ! -f $framework_apk ]]; then
    echo 'Provide ANDROID_JAR and, if resources are packaged separately, AAPT_FRAMEWORK_APK.' >&2
    exit 2
fi
if [[ -z $keymap || ! -s $keymap ]]; then
    echo 'Provide PVM_QEMU_KEYMAP from the QEMU build assets (roms/keymaps/en-us).' >&2
    exit 2
fi
for tool in "$aapt" "$javac" "$jar" "$java" "$zipalign" python3; do
    command -v "$tool" >/dev/null || { echo "Missing build tool: $tool" >&2; exit 2; }
done
if [[ -n ${D8_JAR:-} && -f $D8_JAR ]]; then
    dexer=("$java" -cp "$D8_JAR" com.android.tools.r8.D8)
else
    d8=${D8:-d8}
    command -v "$d8" >/dev/null || { echo 'Provide a verified D8_JAR or D8 executable.' >&2; exit 2; }
    dexer=("$d8")
fi

work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
mkdir -p -- "$work/assets/keymaps" "$work/classes" "$work/dex"
cp -- "$keymap" "$work/assets/keymaps/en-us"
manifest="$probe/AndroidManifest.xml"
if [[ -n ${PVM_GUEST_MANIFEST:-} ]]; then
    cp -- "$PVM_GUEST_MANIFEST" "$work/assets/guest-manifest.txt"
    cp -- "$probe/assets/guest-ui-language.sh" "$work/assets/"
    cp -- "$probe/assets/guest-region.sh" "$work/assets/"
    helper="$work/assets/guest-region-helper.apk"
    if [[ -n ${PVM_REGION_HELPER_APK:-} ]]; then
        cp -- "$PVM_REGION_HELPER_APK" "$helper"
        apksigner verify "$helper"
        "$aapt" dump badging "$helper" | sed -n '1p' | grep -q "^package: name='dev.pocketvm.regionprobe'"
    else
        bash "$probe/../scripts/build-phase0-region-probe.sh" "$helper"
    fi
    manifest="$probe/DesktopManifest.xml"
fi

python3 -B - "$probe/../scripts/phase0-host-smoke.py" "$work/assets/probe.bin" <<'PY'
import runpy
from pathlib import Path
import sys

guest = runpy.run_path(sys.argv[1])["guest_binary"]
Path(sys.argv[2]).write_bytes(guest())
PY

mapfile -d '' sources < <(find "$probe/src" -name '*.java' -print0 | sort -z)
"$javac" --release 8 -cp "$android_jar" -d "$work/classes" "${sources[@]}"
"$jar" cf "$work/classes.jar" -C "$work/classes" .
"${dexer[@]}" --min-api 30 --lib "$android_jar" --output "$work/dex" "$work/classes.jar"
cp -- "$manifest" "$work/AndroidManifest.xml"
"$aapt" package -M "$work/AndroidManifest.xml" -I "$framework_apk" -A "$work/assets" -F "$work/base.apk"

python3 - "$native" "$work/dex/classes.dex" "$work/base.apk" <<'PY'
import struct
from pathlib import Path
import sys
from zipfile import ZIP_DEFLATED, ZipFile

native, dex, apk = map(Path, sys.argv[1:])
names = [
    "libcompat-qube.so", "libcompat-musl.so", "libglib-2.0.so", "libpixman-1.so",
    "libqube.so", "libqemu-system-aarch64.so", "libpvm-probe-trace.so",
]
for name in ("libepoxy.so", "libvirglrenderer.so"):
    if (native / name).exists():
        names.append(name)
if ("libepoxy.so" in names) != ("libvirglrenderer.so" in names):
    sys.exit("libepoxy.so and libvirglrenderer.so must be staged together")

abis = [("arm64-v8a", native, 183)]
if (native / "x86_64").is_dir():
    abis.append(("x86_64", native / "x86_64", 62))
with ZipFile(apk, "a", ZIP_DEFLATED) as archive:
    archive.write(dex, "classes.dex")
    for abi, directory, machine in abis:
        for name in names:
            path = directory / name
            if not path.is_file():
                sys.exit(f"Missing {abi} library: {name}")
            with path.open("rb") as library:
                header = library.read(20)
            if (len(header) != 20 or header[:6] != b"\x7fELF\x02\x01"
                    or struct.unpack_from("<HH", header, 16) != (3, machine)):
                sys.exit(f"Expected a {abi} shared library: {name}")
            archive.write(path, f"lib/{abi}/{name}")
PY

"$zipalign" -f 4 "$work/base.apk" "$work/aligned.apk"
"$zipalign" -c 4 "$work/aligned.apk"
"$aapt" dump badging "$work/aligned.apk" | sed -n '/^package:/p; /^sdkVersion:/p; /^targetSdkVersion:/p; /^native-code:/p'

python3 - "$work/aligned.apk" "$output" <<'PY'
from pathlib import Path
from shutil import copyfileobj
import sys

source, target = map(Path, sys.argv[1:])
with source.open("rb") as archive:
    output = target.open("xb")
    try:
        with output:
            copyfileobj(archive, output)
    except BaseException:
        target.unlink(missing_ok=True)
        raise
PY

printf 'Wrote unsigned Phase 0 probe %s\n' "$output"
