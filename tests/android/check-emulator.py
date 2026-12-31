"""Run only on an isolated, newly created Android emulator connected to AndroidWifi."""
import os
from pathlib import Path
import re
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT))
from simulator import ORIGINAL, start


def adb(*args, timeout=180):
    return subprocess.check_output(["adb", "-s", serial, *args], timeout=timeout)


def check(apk):
    if not re.fullmatch(r"emulator-[0-9]+", serial) or adb("shell", "getprop", "ro.kernel.qemu").strip() != b"1":
        raise SystemExit("仅允许通过 ANDROID_SERIAL 指定独立的 Android 模拟器")
    if b"inet 10.0.2." not in adb("shell", "ip", "-4", "addr", "show", "wlan0"):
        raise SystemExit("请在模拟器系统设置中连接 AndroidWifi")
    if not re.fullmatch(r"ZLink-v[\d.]+-preview.apk", apk.name):
        raise SystemExit("仅测试独立预览包")
    for package in (apk, ROOT / "build/android-smoke.apk"):
        print(adb("install", "--no-incremental", "-r", str(package)).decode(), flush=True)
    with start(15740) as camera:
        try:
            out = adb("shell", "am", "instrument", "-w", "dev.zlink.smoke/.Smoke", timeout=480)
            print(out.decode(), flush=True)
            if b"ZLINK_ANDROID_OK" not in out:
                raise RuntimeError("检查未通过，使用 adb logcat -s ZLinkTest 排查")
            if camera.ops.count(0x1009) != 1 or camera.ops.count(0x100a) != 3:
                raise RuntimeError("预览、导入或重复保存请求次数异常")
            if adb("exec-out", "cat", "/sdcard/Pictures/ZLink/DSC_0002.JPG") != ORIGINAL:
                raise RuntimeError("模拟相册内容与测试原图不一致，请确认使用全新模拟器")
            shots = ROOT / "build/android-check"
            shots.mkdir(exist_ok=True)
            for name in ("connection", "gallery", "preview", "saved"):
                data = adb("exec-out", "cat", "/sdcard/Android/data/dev.zlink.preview/files/" + name + ".png")
                if not data.startswith(b"\x89PNG\r\n\x1a\n"):
                    raise RuntimeError("截图失败")
                (shots / (name + ".png")).write_bytes(data)
            print("通过模拟相机检查，下载 1 次，已核对相册原图全部字节。")
        finally:
            camera.shutdown()


if __name__ == "__main__":
    serial = os.environ.get("ANDROID_SERIAL", "")
    check(Path(sys.argv[1]))
