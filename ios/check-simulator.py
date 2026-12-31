"""Boot a fresh iPhone Simulator. Never install on a phone or an existing simulator."""
import json
from pathlib import Path
import subprocess
import sys
import time
import uuid

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))
from simulator import start

BUNDLE = "dev.zlink.camera"


def simctl(*args, timeout=60):
    return subprocess.check_output(["xcrun", "simctl", *args], text=True, timeout=timeout).strip()


def check(device, app):
    simctl("boot", device)
    simctl("bootstatus", device, timeout=210)
    simctl("install", device, str(app))
    simctl("privacy", device, "grant", "photos-add", BUNDLE)
    data = Path(simctl("get_app_container", device, BUNDLE, "data"))
    status = data / "Documents" / "zlink-check.txt"
    shots = ROOT / "build" / "simulator-check"
    shots.mkdir(exist_ok=True)
    with start(15740) as camera:
        try:
            print(simctl("launch", device, BUNDLE, "--zlink-loopback"), flush=True)
            deadline = time.monotonic() + 90
            last = "launch"
            while time.monotonic() < deadline:
                if status.is_file():
                    stage = status.read_text()
                    if stage != last:
                        print("Simulator:", stage, flush=True)
                        last = stage
                    if stage == "home" and not status.with_name("zlink-next").exists():
                        time.sleep(1)
                        simctl("io", device, "screenshot", str(shots / "connection.png"))
                        status.with_name("zlink-next").touch()
                    if stage.startswith("failed"):
                        raise RuntimeError(stage)
                    if stage == "passed":
                        time.sleep(1)
                        simctl("io", device, "screenshot", str(shots / "gallery.png"))
                        break
                time.sleep(0.5)
            else:
                raise TimeoutError(f"Simulator stalled at {last}")
            if not all(op in camera.ops for op in (0x1001, 0x1007, 0x1008, 0x100a)):
                raise RuntimeError("Incomplete camera session")
            if camera.ops.count(0x1009) != 2:
                raise RuntimeError("Expected exactly one JPEG self-test and one import")
            print("ZLINK_SIM_OK: filter, launch, gallery, thumbnail, JPEG decode, PhotoKit add, duplicate skip")
        finally:
            camera.shutdown()


def main():
    app = Path(sys.argv[1]).resolve()
    if not (app / "ZLink").is_file():
        raise FileNotFoundError(app)
    runtimes = json.loads(simctl("list", "runtimes", "-j"))["runtimes"]
    candidates = [r for r in runtimes if r["isAvailable"] and ".iOS-" in r["identifier"]
                  and int(r["version"].split(".")[0]) >= 16]
    if not candidates:
        raise RuntimeError("Install an iOS 16+ Simulator runtime in Xcode")
    runtime = max(candidates, key=lambda r: tuple(map(int, r["version"].split("."))))
    print("iPhone 13 Simulator:", runtime["name"], flush=True)
    device = simctl("create", "ZLink-" + uuid.uuid4().hex, "com.apple.CoreSimulator.SimDeviceType.iPhone-13",
                    runtime["identifier"])
    uuid.UUID(device)
    try:
        check(device, app)
    finally:
        subprocess.run(["xcrun", "simctl", "shutdown", device], timeout=60, check=False)
        simctl("delete", device)


if __name__ == "__main__":
    main()
