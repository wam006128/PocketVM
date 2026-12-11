#!/usr/bin/env bash
set -euo pipefail

if [[ $# -ne 2 ]]; then
    echo 'Usage: bash scripts/sign-phase0-probe.sh UNSIGNED_APK SIGNED_APK' >&2
    exit 2
fi

repo=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
work=$(<"$repo/.local/wsl-build-dir.txt")
key_dir="$work/phase0-debug-key"
[[ "$work" = /var/tmp/pocketvm-phase0-* && -d "$work" ]] || {
    echo 'Set up the WSL build directory first.' >&2
    exit 1
}

unsigned=$(realpath -e -- "$1")
signed=$(realpath -m -- "$2")
[[ "$unsigned" != "$signed" && -d "$(dirname -- "$signed")" ]] || {
    echo 'Use separate input and output paths and create the output directory first.' >&2
    exit 2
}

umask 077
(
    flock -x 9
    if [[ ! -d "$key_dir" ]]; then
        stage=$(mktemp -d "$work/.phase0-signing-XXXXXXXX")
        trap 'rm -f -- "$stage/key.pem" "$stage/key.pk8" "$stage/cert.pem"; rmdir -- "$stage" 2>/dev/null || true' EXIT
        openssl req -new -newkey rsa:2048 -x509 -noenc -sha256 -days 365 -batch \
            -subj '/CN=PocketVM Phase 0 Debug' -keyout "$stage/key.pem" -out "$stage/cert.pem" 2>/dev/null
        openssl pkcs8 -topk8 -nocrypt -in "$stage/key.pem" -outform DER -out "$stage/key.pk8"
        rm -f -- "$stage/key.pem"
        mv -T -- "$stage" "$key_dir"
    fi
) 9>"$work/.phase0-signing.lock"

staged_apk=$(mktemp "${signed}.part.XXXXXXXX")
trap 'rm -f -- "$staged_apk"' EXIT
apksigner sign --key "$key_dir/key.pk8" --cert "$key_dir/cert.pem" \
    --v4-signing-enabled false --out "$staged_apk" "$unsigned"
apksigner verify --verbose "$staged_apk"
chmod 644 "$staged_apk"
mv -f -- "$staged_apk" "$signed"
