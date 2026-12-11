#!/usr/bin/env bash
set -euo pipefail

repo=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
archive="$repo/.local/toolchains/android-ndk-r30-linux.zip"
build_pointer="$repo/.local/wsl-build-dir.txt"
ndk_sha256=753611f410d002cfcd3f3dc2ef49aad532089d3180b436c060a90bf0fcb64df2

if [[ -f "$build_pointer" ]]; then
    work=$(<"$build_pointer")
    if [[ "$work" = /var/tmp/pocketvm-phase0-* && -f "$work/android-ndk-r30/source.properties" ]]; then
        printf 'Existing Phase 0 WSL build directory ready.\n'
        exit 0
    fi
fi

if [[ ! -f "$archive" ]]; then
    printf 'Place the Google Linux x86_64 NDK r30 ZIP at .local/toolchains/android-ndk-r30-linux.zip.\n' >&2
    exit 1
fi
printf '%s  %s\n' "$ndk_sha256" "$archive" | sha256sum --check --status || {
    echo 'NDK archive failed SHA-256 verification.' >&2
    exit 1
}

umask 077
work=$(mktemp -d /var/tmp/pocketvm-phase0-XXXXXXXX)
unzip -q "$archive" -d "$work"
grep -E '^Pkg.Revision[[:space:]]*=[[:space:]]*30\.0\.16248370[[:space:]]*$' "$work/android-ndk-r30/source.properties"
printf '%s\n' "$work" > "$build_pointer"
