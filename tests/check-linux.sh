#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/.."
mkdir -p build/classes
javac --release 8 -encoding UTF-8 -d build/classes android/Camera.java android/Gallery.java android/LinkGuard.java tests/Check.java
if [[ -n "${ANDROID_JAR:-}" ]]; then
    mkdir -p build/app
    javac --release 8 -encoding UTF-8 -cp "$ANDROID_JAR" -d build/app android/*.java
fi
g++ -std=c++17 -pthread -Wall -Wextra -O2 -fPIC -shared ios/ZLinkCore.cpp -o build/libZLinkCore.dylib
swiftc -parse ios/*.swift
swiftc -parse -D ZLINK_HOTSPOT ios/*.swift
swiftc -parse -D ZLINK_SIM_CHECK -target arm64-apple-ios16.0-simulator ios/*.swift
bash -n ios/check-mac.sh
swiftc -module-cache-path build/swift-cache -import-objc-header ios/ZLinkCore.h \
    ios/Transfer.swift tests/SwiftCheck.swift build/libZLinkCore.dylib -o build/SwiftCheck
python3 -B -m unittest -v
