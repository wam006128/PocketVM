#!/usr/bin/env bash
set -euo pipefail

sign=false
desktop=false
with_x86=false
for argument in "$@"; do
    case "$argument" in
        --sign) sign=true ;;
        --desktop) desktop=true ;;
        --with-x86_64) with_x86=true ;;
        *) echo 'Usage: bash scripts/package-phase0-probe.sh [--desktop] [--with-x86_64] [--sign]' >&2; exit 2 ;;
    esac
done

repo=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
work=$(<"$repo/.local/wsl-build-dir.txt")
[[ "$work" = /var/tmp/pocketvm-phase0-* && -d "$work" ]] || {
    echo 'Build the Android ARM64 engine first.' >&2
    exit 1
}

export AAPT_FRAMEWORK_APK=${AAPT_FRAMEWORK_APK:-/usr/share/android-framework-res/framework-res.apk}
if [[ -z ${D8_JAR:-} && -z ${D8:-} ]]; then
    export D8_JAR="$repo/.local/downloads/r8-8.10.21.jar"
    printf '%s  %s\n' bbdf3f6431af895d72a5f4bed6fbdde2b43241ec98b36992c554ce4a6dd7892b "$D8_JAR" \
        | sha256sum --check --status || { echo 'The expected Google Maven R8 artifact is missing or differs.' >&2; exit 1; }
fi

output="$repo/out/phase0"
mkdir -p -- "$output"
name=pocketvm-phase0
if "$desktop"; then
    name=pocketvm-android15
    export PVM_GUEST_MANIFEST="$output/guest-manifest.txt"
    [[ -s $PVM_GUEST_MANIFEST ]] || { echo 'Build the matching guest bundle first.' >&2; exit 1; }
fi
stage=$(mktemp -d "$work/pocketvm-package-XXXXXXXX")
cleanup() {
    rm -f -- "$stage/"*.so "$stage/probe.unsigned.apk"
    if [[ -d $stage/x86_64 ]]; then
        rm -f -- "$stage/x86_64/"*.so
        rmdir -- "$stage/x86_64"
    fi
    rmdir -- "$stage"
}
trap cleanup EXIT
root="$work/qubevm"
export PVM_QEMU_KEYMAP="$root/qube-android-app/src/main/assets/roms/keymaps/en-us"
cp -- "$root/qube-android-lib/src/main/jniLibs/arm64-v8a/"*.so \
    "$root/qube-android-app/src/main/jniLibs/arm64-v8a/libqemu-system-aarch64.so" "$stage/"
clang="$work/android-ndk-r30/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android30-clang"
"$clang" -Wall -Wextra -fPIC -shared -Wl,-soname,libpvm-probe-trace.so \
    -o "$stage/libpvm-probe-trace.so" "$repo/phase0-probe/src/native/exit-trace.c" -ldl
if "$with_x86"; then
    mkdir -- "$stage/x86_64"
    x86_root="$work/qubevm-x86_64"
    cp -- "$x86_root/qube-android-lib/src/main/jniLibs/x86_64/"*.so \
        "$x86_root/qube-android-app/src/main/jniLibs/x86_64/libqemu-system-aarch64.so" "$stage/x86_64/"
    "$work/android-ndk-r30/toolchains/llvm/prebuilt/linux-x86_64/bin/x86_64-linux-android30-clang" \
        -Wall -Wextra -fPIC -shared -Wl,-soname,libpvm-probe-trace.so \
        -o "$stage/x86_64/libpvm-probe-trace.so" "$repo/phase0-probe/src/native/exit-trace.c" -ldl
fi

bash "$repo/phase0-probe/build-apk.sh" "$stage" "$stage/probe.unsigned.apk"
if "$sign"; then
    bash "$repo/scripts/sign-phase0-probe.sh" "$stage/probe.unsigned.apk" "$output/$name-debug.apk"
    sha256sum -- "$output/$name-debug.apk"
else
    install -m 644 -- "$stage/probe.unsigned.apk" "$output/$name.unsigned.apk"
fi
