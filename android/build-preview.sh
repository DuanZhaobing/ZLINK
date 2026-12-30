#!/bin/bash
# Standalone preview variant. Keep the original application ID and signing key untouched.
set -euo pipefail
cd "$(dirname "$0")/.."
umask 077
platform=${ANDROID_JAR:-"${ANDROID_HOME:?Set ANDROID_HOME}/platforms/android-34/android.jar"}
if [[ -n "${ANDROID_HOME:-}" ]]; then
    export PATH="$ANDROID_HOME/build-tools/34.0.0:$PATH"
fi
version=$(sed -n 's/.*android:versionName="\([^"]*\)".*/\1/p' android/AndroidManifest.xml)
stage=$(mktemp -d)
trap 'rm -rf -- "$stage"' EXIT
mkdir -p build "$stage/app"
javac --release 8 -encoding UTF-8 -cp "$platform" -d "$stage/app" android/*.java
jar cf "$stage/code.jar" -C "$stage/app" .
d8 --min-api 29 --lib "$platform" --output "$stage" "$stage/code.jar"
sed -e "s/ZLink 快传/ZLink ${version%.*} 测试/" \
    -e 's/package="dev.zlink"/package="dev.zlink.preview"/' \
    -e 's/android:name="[.]Main"/android:name="dev.zlink.Main"/' \
    android/AndroidManifest.xml > "$stage/AndroidManifest.xml"
grep -Fq 'package="dev.zlink.preview"' "$stage/AndroidManifest.xml"
grep -Fq 'android:name="dev.zlink.Main"' "$stage/AndroidManifest.xml"
aapt package -f -M "$stage/AndroidManifest.xml" -S android/res -I "$platform" -F "$stage/raw.apk"
(cd "$stage" && aapt add raw.apk classes.dex)
zipalign -f 4 "$stage/raw.apk" "$stage/aligned.apk"
cd build
if [[ ! -f local-preview.jks ]]; then
    openssl rand -hex 24 > signing.local
    keytool -genkeypair -keystore local-preview.jks -storepass:file signing.local -keypass:file signing.local \
        -alias preview -keyalg RSA -keysize 2048 -validity 3650 -dname CN=ZLinkPreview
fi
apk="ZLink-v$version-preview.apk"
apksigner sign --ks local-preview.jks --ks-pass file:signing.local --ks-key-alias preview --out "$apk" "$stage/aligned.apk"
apksigner verify --verbose "$apk"
aapt dump badging "$apk" | grep -E "package:|launchable-activity|sdkVersion|targetSdkVersion|uses-permission"
sha256sum "$apk"
