"""Check the iPhone project or install a locally signed build on one explicit device."""
import argparse
import json
from pathlib import Path
import plistlib
import re
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[1]
PROJECT = ROOT / "ios" / "ZLink.xcodeproj"
DERIVED = ROOT / "build" / "iPhone"
APP = DERIVED / "Build" / "Products" / "Debug-iphoneos" / "ZLink.app"
BUILD = ["xcodebuild", "-project", str(PROJECT), "-scheme", "ZLink", "-configuration", "Debug"]


def validate(team, device, bundle):
    if not re.fullmatch(r"[A-Z0-9]{10}", team):
        raise ValueError("Team ID 应为 10 位大写字母或数字。")
    if not re.fullmatch(r"[a-fA-F0-9]{8}-[a-fA-F0-9]{16}|[a-fA-F0-9]{40}", device):
        raise ValueError("请输入 Xcode 中这台 iPhone 的设备标识符 UDID。")
    if len(bundle) > 255 or not re.fullmatch(r"[A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+){2,}", bundle):
        raise ValueError("请使用自己的反向域名格式 Bundle ID。")


def check():
    if sys.platform != "darwin":
        raise RuntimeError("请在装有完整 Xcode 的 Mac 上执行此工具。")
    subprocess.run(["xcrun", "--find", "devicectl"], check=True, stdout=subprocess.DEVNULL)
    settings = subprocess.check_output(BUILD + ["-destination", "generic/platform=iOS",
                                                 "CODE_SIGNING_ALLOWED=NO", "-showBuildSettings", "-json"])
    config = next((item["buildSettings"] for item in json.loads(settings) if item["target"] == "ZLink"), {})
    if config.get("PLATFORM_NAME") != "iphoneos" or config.get("CODE_SIGN_STYLE") != "Automatic":
        raise RuntimeError("请核对 iPhone 设备目标及自动签名设置。")
    if config.get("CODE_SIGN_ENTITLEMENTS") or "ZLINK_SIM_CHECK" in config.get("SWIFT_ACTIVE_COMPILATION_CONDITIONS", ""):
        raise RuntimeError("普通 Debug 配置不能包含热点授权或模拟器测试入口。")
    info = plistlib.loads((ROOT / "ios" / "Info.plist").read_bytes())
    if not all(info.get(key) for key in ("NSLocalNetworkUsageDescription", "NSPhotoLibraryAddUsageDescription")):
        raise RuntimeError("缺少本地网络或添加照片的权限说明。")
    print("ZLINK_DEVICE_CHECK_OK · iPhone Debug 配置和工具链检查通过。未检查账户、签名或手机。")


def install(team, device, bundle):
    validate(team, device, bundle)
    subprocess.run(BUILD + ["-destination", "platform=iOS,id=" + device,
                            "-derivedDataPath", str(DERIVED), "-allowProvisioningUpdates",
                            "CODE_SIGN_STYLE=Automatic", "DEVELOPMENT_TEAM=" + team,
                            "PRODUCT_BUNDLE_IDENTIFIER=" + bundle, "build"], check=True)
    subprocess.run(["codesign", "--verify", "--strict", str(APP)], check=True)
    info = plistlib.loads((APP / "Info.plist").read_bytes())
    signature = subprocess.check_output(["codesign", "-d", "--verbose=4", str(APP)], stderr=subprocess.STDOUT, text=True)
    if (info.get("CFBundleIdentifier") != bundle or info.get("CFBundleSupportedPlatforms") != ["iPhoneOS"]
            or "TeamIdentifier=" + team not in signature.splitlines()):
        raise RuntimeError("签名团队、应用标识或目标平台不符，已停止安装。")
    subprocess.run(["xcrun", "devicectl", "device", "install", "app", "--device", device, str(APP)], check=True)


def main():
    parser = argparse.ArgumentParser(description="ZLink iPhone 本机安装工具")
    options = parser.add_mutually_exclusive_group()
    options.add_argument("--check", action="store_true", help="只检查 Xcode 和工程，这是默认行为")
    options.add_argument("--install", action="store_true", help="在本机生成签名构建并安装到指定 iPhone")
    args = parser.parse_args()
    check()
    if args.install:
        print("签名使用本机 Xcode 账户，可向 Apple 申请或更新描述文件。请勿输入密码或私钥。")
        team = input("Team ID > ").strip()
        device = input("iPhone UDID > ").strip()
        bundle = input("唯一的 Bundle ID > ").strip()
        install(team, device, bundle)
        print("已安装到指定的 iPhone。请在手机上打开 ZLink 快传。")


if __name__ == "__main__":
    try:
        main()
    except (RuntimeError, OSError, ValueError, EOFError) as error:
        sys.exit(str(error))
    except subprocess.CalledProcessError as error:
        sys.exit(f"{error.cmd[0]} 执行失败，请检查 Xcode 账户、设备信任、开发者模式和描述文件。")
