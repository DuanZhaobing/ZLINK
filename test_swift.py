"""Run the iOS progress bridge against the same C++ core and loopback server."""
from pathlib import Path
import subprocess
import tempfile
import unittest

from simulator import RAW, start


@unittest.skipUnless(Path("build/SwiftCheck").is_file(), "请先编译 Swift 联调程序")
class SwiftTests(unittest.TestCase):
    def test_photo_formats(self):
        subprocess.run(["build/SwiftCheck", "filter"], check=True, timeout=10)

    def test_hotspot_address(self):
        subprocess.run(["build/SwiftCheck", "hotspot"], check=True, timeout=10)

    def test_native_bridge(self):
        dev = start()
        self.addCleanup(dev.server_close)
        self.addCleanup(dev.shutdown)
        dev.raw, dev.fault = RAW * 8, "once"
        with tempfile.TemporaryDirectory(dir="build") as folder:
            file = Path(folder) / "partial"
            subprocess.run(["build/SwiftCheck", str(dev.server_address[1]), str(file)],
                           check=True, timeout=20)
            self.assertEqual(file.read_bytes(), dev.raw)
            self.assertEqual(dev.offsets, [0, 2097152, 0, 2097152 - 65536, 2097152, 4194304])

    def test_manual_queue(self):
        for serial in ["SIM", "", "  ", "A?1"]:
            with self.subTest(serial=serial):
                dev = start()
                self.addCleanup(dev.server_close)
                self.addCleanup(dev.shutdown)
                dev.serial = serial
                mode = "queue-ok" if serial == "SIM" else "queue-reject"
                subprocess.run(["build/SwiftCheck", str(dev.server_address[1]), "-", mode],
                               check=True, timeout=15)
                self.assertNotIn(0x1009, dev.ops)
