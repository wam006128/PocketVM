#!/usr/bin/env bash
set -euo pipefail

if [[ $# != 1 || $1 != *.apk ]]; then
    echo 'Usage: bash scripts/build-phase0-region-probe.sh OUTPUT.apk' >&2
    exit 2
fi

repo=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
fixture="$repo/scripts/region-fixture"
android_jar=${ANDROID_JAR:-/usr/lib/android-sdk/platforms/android-23/android.jar}
framework_apk=${AAPT_FRAMEWORK_APK:-/usr/share/android-framework-res/framework-res.apk}
d8_jar=${D8_JAR:-"$repo/.local/downloads/r8-8.10.21.jar"}
out=$(realpath -m -- "$1")
[[ -d "$(dirname -- "$out")" && ! -e "$out" ]] || {
    echo 'Provide an unused APK path in an existing output directory.' >&2
    exit 2
}
work=$(<"$repo/.local/wsl-build-dir.txt")
key_dir="$work/phase0-debug-key"
[[ "$work" = /var/tmp/pocketvm-phase0-* && -f "$key_dir/key.pk8" && -f "$key_dir/cert.pem" ]] || {
    echo 'The existing PocketVM Phase 0 debug signer is required.' >&2
    exit 2
}
for input in "$android_jar" "$framework_apk" "$d8_jar"; do
    [[ -f "$input" ]] || { echo "Missing build input: $input" >&2; exit 2; }
done
if [[ "$d8_jar" == "$repo/.local/downloads/r8-8.10.21.jar" ]]; then
    printf '%s  %s\n' 'bbdf3f6431af895d72a5f4bed6fbdde2b43241ec98b36992c554ce4a6dd7892b' "$d8_jar" |
        sha256sum --check --status
fi

stage=$(mktemp -d)
trap 'rm -rf -- "$stage"' EXIT
mkdir -- "$stage/classes"
javac --release 8 -cp "$android_jar" -d "$stage/classes" "$fixture/"*.java
jar cf "$stage/classes.jar" -C "$stage/classes" .
java -cp "$d8_jar" com.android.tools.r8.D8 --min-api 33 --lib "$android_jar" \
    --output "$stage" "$stage/classes.jar"
aapt package -M "$fixture/AndroidManifest.xml" -I "$framework_apk" -F "$stage/base.apk"
(
    cd -- "$stage"
    aapt add base.apk classes.dex
    zipalign 4 base.apk probe.unsigned.apk
)
bash "$repo/scripts/sign-phase0-probe.sh" "$stage/probe.unsigned.apk" "$out"
