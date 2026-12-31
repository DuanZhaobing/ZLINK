"""Android reconnection over loopback, including an identity change on the same IP."""
from pathlib import Path
import subprocess
import tempfile
import unittest

from simulator import RAW, start


@unittest.skipUnless(Path("build/classes/dev/zlink/Check.class").exists(), "先编译安卓联调类")
class Recovery(unittest.TestCase):
    def exercise(self, fault, expected, attempts, serial="SIM"):
        camera = start()
        self.addCleanup(camera.server_close)
        self.addCleanup(camera.shutdown)
        camera.serial = serial
        camera.raw = RAW * 8
        camera.fault = fault
        with tempfile.TemporaryDirectory(dir="build") as folder:
            dst = Path(folder) / "input.part"
            subprocess.run(["java", "-cp", "build/classes", "dev.zlink.Check",
                            str(camera.server_address[1]), str(dst), expected],
                           check=True, timeout=20)
            self.assertEqual(camera.ops.count(0x1002), attempts)
            # Never read the card on a replacement camera, or re-scan just to resume.
            self.assertEqual(camera.ops.count(0x1004), 1)
            self.assertEqual(camera.ops.count(0x1007), 1)
            if expected == "recover":
                self.assertEqual(camera.offsets, [0, 2097152, 0, 2097152 - 65536, 2097152, 4194304])
                self.assertEqual(dst.read_bytes(), camera.raw)
            else:
                self.assertEqual(dst.read_bytes(), camera.raw[:2097152])

    def test_transient(self):
        self.exercise("once", "recover", 2)

    def test_other_camera_same_model(self):
        self.exercise("different", "recover-swap", 2)

    def test_no_serial(self):
        self.exercise("once", "recover-stop", 1, "")

    def test_unusable_serial(self):
        for serial in ("  ", "A?1"):
            self.exercise("once", "recover-stop", 1, serial)

    def test_retry_limit(self):
        self.exercise("persistent", "recover-stop", 3)
