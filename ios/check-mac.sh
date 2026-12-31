#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/.."
mkdir -p build
python3 -B ios/install_device.py --check
plutil -lint ios/Info.plist ios/PrivacyInfo.xcprivacy ios/ZLinkHotspot.entitlements ios/ZLink.xcodeproj/project.pbxproj
xcrun clang++ -std=c++17 -Wall -Wextra -dynamiclib ios/ZLinkCore.cpp -o build/libZLinkCore.dylib
swiftc -import-objc-header ios/ZLinkCore.h ios/Transfer.swift tests/SwiftCheck.swift build/libZLinkCore.dylib -o build/SwiftCheck
python3 -B -m unittest -v test_install test_native test_swift test_probe.SwiftProbe
for config in Debug Release Hotspot; do
    flags=(CODE_SIGNING_ALLOWED=NO)
    if [[ "$config" == Debug && "${ZLINK_RUN_SIMULATOR:-${GITHUB_ACTIONS:-false}}" == true ]]; then
        flags+=('SWIFT_ACTIVE_COMPILATION_CONDITIONS=$(inherited) ZLINK_SIM_CHECK')
    fi
    xcodebuild -project ios/ZLink.xcodeproj -target ZLink -configuration "$config" -sdk iphonesimulator \
        SYMROOT="$PWD/build/simulator" "${flags[@]}" build
done
# Compile for the physical device SDK without signing or installing.
xcodebuild -project ios/ZLink.xcodeproj -target ZLink -configuration Release -sdk iphoneos \
    CODE_SIGNING_ALLOWED=NO SYMROOT="$PWD/build/device" build

# Launch only on a newly-created simulator. No Apple account or development certificate.
if [[ "${ZLINK_RUN_SIMULATOR:-${GITHUB_ACTIONS:-false}}" == true ]]; then
    python3 -B ios/check-simulator.py build/simulator/Debug-iphonesimulator/ZLink.app
fi
