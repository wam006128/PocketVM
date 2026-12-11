#!/usr/bin/env bash
set -euo pipefail
cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.."
android_jar=${ANDROID_JAR:-/usr/lib/android-sdk/platforms/android-23/android.jar}
work=$(mktemp -d -t pvm-import-test.XXXXXXXX)
trap 'rm -rf -- "$work"' EXIT
mkdir "$work/classes" "$work/data"
javac --release 8 -cp "$android_jar" -d "$work/classes" \
    phase0-probe/src/dev/pocketvm/phase0/GuestBundle.java tests/GuestBundleTest.java
java -cp "$work/classes:$android_jar" dev.pocketvm.phase0.GuestBundleTest "$work/data"
