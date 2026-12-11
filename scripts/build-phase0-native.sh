#!/usr/bin/env bash
set -euo pipefail

if [[ $# -lt 1 || $# -gt 3 ]]; then
    echo 'Usage: bash scripts/build-phase0-native.sh WSL_BUILD_DIRECTORY [BUILD_THREADS] [arm64-v8a|x86_64]' >&2
    exit 2
fi

repo=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
work=$(realpath -e -- "$1")
threads=${2:-8}
[[ "$threads" =~ ^[1-9][0-9]*$ ]] || { echo 'BUILD_THREADS must be positive.' >&2; exit 2; }
if [[ "$work" = / || "$work" = /mnt/* || "$work" =~ [[:space:]] ]]; then
    echo 'Use a dedicated Linux filesystem build directory with a path free of spaces.' >&2
    exit 2
fi

ndk="$work/android-ndk-r30"
toolchain="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin"
src="$repo/.local/qubevm-source"
downloads="$repo/.local/downloads"
build="$work/qubevm"
host_abi=${3:-arm64-v8a}
case "$host_abi" in
    arm64-v8a) elf_machine=AArch64; log_prefix=phase0-native ;;
    x86_64) build="$work/qubevm-x86_64"; elf_machine=X86-64; log_prefix=phase0-native-x86_64 ;;
    *) echo 'Unsupported Android host ABI.' >&2; exit 2 ;;
esac
pin=071aa74ff49c1699a91c65d527981fcc84a44a1c

[[ -x "$toolchain/aarch64-linux-android30-clang" ]] &&
    grep -Eq '^Pkg\.Revision[[:space:]]*=[[:space:]]*30\.0\.16248370[[:space:]]*$' "$ndk/source.properties" || {
    echo "Android NDK r30 (30.0.16248370) is required under $work/android-ndk-r30." >&2
    exit 1
}

for command in git make meson ninja patch tar unzip autoreconf pkg-config; do
    command -v "$command" >/dev/null || { echo "Missing host tool: $command" >&2; exit 1; }
done

git -C "$src" cat-file -e "$pin^{commit}" 2>/dev/null || {
    echo "Fetch public QubeVM commit $pin into .local/qubevm-source first." >&2
    exit 1
}

bash "$repo/scripts/fetch-phase0-sources.sh" "$downloads"

if [[ ! -f "$build/.pocketvm-phase0-prepared" ]]; then
    mkdir -- "$build" || {
        echo "Preparation did not finish in $build. Use a new build directory for a clean retry." >&2
        exit 1
    }
    git -C "$src" archive "$pin" | tar -xf - -C "$build"
    jni="$build/qube-android-lib/src/main/jni"

    unpack() {
        mkdir -- "$2"
        tar -xf "$downloads/$1" --strip-components=1 -C "$2"
    }

    unpack qemu-11.1.4.tar.xz "$jni/qemu"
    unpack glib-2.90.2.tar.xz "$jni/glib"
    unpack libffi-3.8.3.tar.gz "$jni/libffi"
    unpack pixman-0.46.4.tar.xz "$jni/pixman"
    unpack libslirp-v4.9.8.tar.gz "$jni/qemu/subprojects/libslirp"
    unpack libepoxy-1.5.10.tar.xz "$jni/libepoxy"
    unpack virglrenderer-virglrenderer-1.3.0.tar.gz "$jni/virglrenderer"

    patch --batch --forward -d "$jni/qemu" -p1 -i "$jni/patches/qemu-11.1.4.patch"
    patch --batch --forward -d "$jni/glib" -p1 -i "$jni/patches/glib-2.90.2.patch"
    patch --batch --forward -d "$jni/qemu/subprojects/libslirp" -p1 -i "$jni/patches/libslirp-4.9.8.patch"
    patch --batch --forward -d "$jni/virglrenderer" -p1 -i "$jni/patches/virglrenderer-1.3.0-android-egl.patch"
    if [[ $host_abi = x86_64 ]]; then
        arm_jni="$work/qubevm/qube-android-lib/src/main/jni"
        for project in qemu glib; do
            cached_wraps="$arm_jni/$project/subprojects/packagecache"
            if [[ -d $cached_wraps ]]; then
                cp -a -- "$cached_wraps" "$jni/$project/subprojects/"
            fi
        done
    fi
    touch "$build/.pocketvm-phase0-prepared"
fi

mkdir -p -- "$repo/.local/logs"
# QubeVM passes PATH unquoted to env. WSL's inherited Windows entries can contain spaces.
export PATH="$ndk:$toolchain:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
jni="$build/qube-android-lib/src/main/jni"
# The signed release ships generated options. The Qube patch also handles its
# custom option in configure. Keep Make from regenerating the release's script
# through unconfigured Meson, which attempts to enable the optional Rust target.
test -s "$jni/qemu/scripts/meson-buildoptions.sh"
touch "$jni/qemu/scripts/meson-buildoptions.sh"
make -C "$jni" \
    NDK_ROOT="$ndk" BUILD_THREADS="$threads" BUILD_HOST="$host_abi" \
    BUILD_GUEST=aarch64-softmmu USE_QEMU_VERSION=11.1.4 USE_KVM=false USE_VENUS=false \
    qube 2>&1 | tee "$repo/.local/logs/$log_prefix.log"

app_lib="$build/qube-android-app/src/main/jniLibs/$host_abi/libqemu-system-aarch64.so"
[[ -s "$app_lib" ]] || { echo "Expected QEMU library was not produced: $app_lib" >&2; exit 1; }
elf="$toolchain/llvm-readelf"
"$elf" --file-header "$app_lib" | grep -iF "$elf_machine"
"$elf" --program-headers --dynamic "$app_lib" > "$repo/.local/logs/$log_prefix-elf.txt"
printf 'Android %s QEMU built at %s\n' "$host_abi" "$app_lib"
