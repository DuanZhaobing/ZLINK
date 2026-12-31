#!/bin/bash
# Build only after android/build-preview.sh. Use the local preview certificate.
set -euo pipefail
cd "$(dirname "$0")/../.."
umask 077
platform=${ANDROID_JAR:-"${ANDROID_HOME:?Set ANDROID_HOME}/platforms/android-34/android.jar"}
if [[ -n "${ANDROID_HOME:-}" ]]; then
    export PATH="$ANDROID_HOME/build-tools/34.0.0:$PATH"
fi
stage=$(mktemp -d)
trap 'rm -rf -- "$stage"' EXIT
javac --release 8 -encoding UTF-8 -cp "$platform" -d "$stage/classes" tests/android/Smoke.java
jar cf "$stage/tests.jar" -C "$stage/classes" .
d8 --min-api 29 --lib "$platform" --output "$stage" "$stage/tests.jar"
aapt package -f -M tests/android/AndroidManifest.xml -I "$platform" -F "$stage/raw.apk"
(cd "$stage" && aapt add raw.apk classes.dex)
zipalign -f 4 "$stage/raw.apk" "$stage/aligned.apk"
apksigner sign --ks build/local-preview.jks --ks-pass file:build/signing.local --ks-key-alias preview \
    --out build/android-smoke.apk "$stage/aligned.apk"
apksigner verify build/android-smoke.apk
