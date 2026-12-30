#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/.."
mkdir -p build
plutil -lint ios/Info.plist ios/PrivacyInfo.xcprivacy ios/ZLinkHotspot.entitlements ios/ZLink.xcodeproj/project.pbxproj
xcrun clang++ -std=c++17 -Wall -Wextra -dynamiclib ios/ZLinkCore.cpp -o build/libZLinkCore.dylib
swiftc -import-objc-header ios/ZLinkCore.h ios/Transfer.swift tests/SwiftCheck.swift build/libZLinkCore.dylib -o build/SwiftCheck
python3 -B -m unittest -v test_native test_swift test_probe.SwiftProbe
for config in Debug Release Hotspot; do
    xcodebuild -project ios/ZLink.xcodeproj -target ZLink -configuration "$config" -sdk iphonesimulator CODE_SIGNING_ALLOWED=NO SYMROOT="$PWD/build/simulator" build
done
# Compile for the physical device SDK without signing or installing.
xcodebuild -project ios/ZLink.xcodeproj -target ZLink -configuration Release -sdk iphoneos \
    CODE_SIGNING_ALLOWED=NO SYMROOT="$PWD/build/device" build
