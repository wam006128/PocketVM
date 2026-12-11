#!/usr/bin/env bash
set -euo pipefail

# Source archives for QubeVM commit 071aa74ff49c1699a91c65d527981fcc84a44a1c.
project_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
cache_dir=${1:-"${project_dir}/.local/downloads"}
mkdir -p -- "$cache_dir"
cache_dir=$(cd -- "$cache_dir" && pwd)

fetch() (
    local filename=$1 algorithm=$2 expected=$3
    shift 3
    local destination="$cache_dir/$filename" temporary url

    verify() {
        printf '%s  %s\n' "$expected" "$1" | "$algorithm" --check --status
    }

    if [[ -f "$destination" ]]; then
        if ! verify "$destination"; then
            printf 'Checksum mismatch for cached archive: %s\n' "$destination" >&2
            exit 1
        fi
        printf 'Verified cached %s\n' "$filename"
        exit 0
    fi

    temporary=$(mktemp "${destination}.part.XXXXXXXX")
    trap 'rm -f -- "$temporary"' EXIT
    for url in "$@"; do
        if ! curl --fail --location --silent --show-error --proto '=https' \
                --proto-redir '=https' --connect-timeout 15 --max-time 240 \
                --output "$temporary" "$url"; then
            continue
        fi
        if ! verify "$temporary"; then
            printf 'Checksum mismatch for %s from %s\n' "$filename" "$url" >&2
            exit 1
        fi
        mv -f -- "$temporary" "$destination"
        printf 'Downloaded and verified %s\n' "$filename"
        exit 0
    done

    printf 'No source URL succeeded for %s\n' "$filename" >&2
    exit 1
)

# QEMU release tarball SHA-256 from the Termux Bionic build recipe.
# https://github.com/termux/termux-packages/blob/master/packages/qemu-system-x86-64-headless/build.sh
fetch qemu-11.1.4.tar.xz sha256sum 2ec793f6eb71425797906837e05f7539df2ba580810d5bcfcbb06f2dc9b07458 \
    https://download.qemu.org/qemu-11.1.4.tar.xz &
pids=("$!")

# GNOME publishes both SHA-256 sums beside these release archives.
fetch glib-2.90.2.tar.xz sha256sum edf473b4f5ee70a31d2410622ee605dc4a2c8c46dbc0ec53c9abbaf3960232fd \
    https://download.gnome.org/sources/glib/2.90/glib-2.90.2.tar.xz &
pids+=("$!")
fetch libepoxy-1.5.10.tar.xz sha256sum 072cda4b59dd098bba8c2363a6247299db1fa89411dc221c8b81b8ee8192e623 \
    https://download.gnome.org/sources/libepoxy/1.5/libepoxy-1.5.10.tar.xz &
pids+=("$!")

# Pixman release archive as pinned by FreeBSD Ports.
# https://cgit.freebsd.org/ports/tree/x11/pixman/distinfo
fetch pixman-0.46.4.tar.xz sha256sum a098c33924754ad43f981b740f6d576c70f9ed1006e12221b1845431ebce1239 \
    https://www.cairographics.org/releases/pixman-0.46.4.tar.xz \
    https://xorg.freedesktop.org/archive/individual/lib/pixman-0.46.4.tar.xz &
pids+=("$!")

# libffi release SHA-256 from LibreOffice's matching source download list.
# https://github.com/LibreOffice/core/blob/b259d831774f454f6addadc9eceb68efcbed4242/download.lst
fetch libffi-3.8.3.tar.gz sha256sum ec4eced49619165c5a18a66b00a0a501250e74eb1b0e7b6547c8beabf95a98e2 \
    https://github.com/libffi/libffi/releases/download/v3.8.3/libffi-3.8.3.tar.gz \
    https://dev-www.libreoffice.org/src/libffi-3.8.3.tar.gz &
pids+=("$!")

# Alpine's APKBUILD records the exact SHA-512 of the upstream source tarballs.
# https://github.com/alpinelinux/aports/blob/master/community/libslirp/APKBUILD
# https://github.com/alpinelinux/aports/blob/master/community/virglrenderer/APKBUILD
fetch libslirp-v4.9.8.tar.gz sha512sum f722c89cefa08be34884bce0339f1016c3ee5d7ae49e1a14a3510441bd8515e02b3d906d6c0703a8103bd619a75132d025153c1a6ecb88cc1591ba51e334a1aa \
    https://gitlab.freedesktop.org/slirp/libslirp/-/archive/v4.9.8/libslirp-v4.9.8.tar.gz \
    https://distfiles.alpinelinux.org/distfiles/edge/libslirp-v4.9.8.tar.gz &
pids+=("$!")
fetch virglrenderer-virglrenderer-1.3.0.tar.gz sha512sum 07db533d9050158b0dbbf7453a9cb803e7bcca9ebc78d74aac78f51a158202117d8b5aff4063e1a5361461d4fbaa5ead0aa667f8341e9dcbda83c032f4e052aa \
    https://gitlab.freedesktop.org/virgl/virglrenderer/-/archive/virglrenderer-1.3.0/virglrenderer-virglrenderer-1.3.0.tar.gz \
    https://distfiles.alpinelinux.org/distfiles/edge/virglrenderer-virglrenderer-1.3.0.tar.gz &
pids+=("$!")

status=0
for pid in "${pids[@]}"; do
    wait "$pid" || status=1
done
exit "$status"
