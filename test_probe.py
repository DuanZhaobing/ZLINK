"""Exercise both mobile self-checks. Inject decoder outcomes without platform UI frameworks."""
from pathlib import Path
import subprocess
import tempfile
import unittest

from simulator import start


class ProbeCases:
    def exercise(self, mode="probe", fault="", success=False):
        dev = start()
        self.addCleanup(dev.server_close)
        self.addCleanup(dev.shutdown)
        dev.fault = fault
        with tempfile.TemporaryDirectory(dir="build") as folder:
            old = Path(folder, "existing.part")
            old.write_bytes(b"preserve")
            proc = subprocess.run(self.client + [str(dev.server_address[1]), folder, mode],
                                  stdout=subprocess.PIPE, check=True, timeout=20)
            report = proc.stdout.decode("utf-8")
            self.assertIn("自检通过" if success else "自检失败", report)
            self.assertEqual(list(Path(folder).iterdir()), [old])
            self.assertEqual(old.read_bytes(), b"preserve")
            for private in ("SIM", "127.0.0.1", "DSC_", folder, "NEW.JPG"):
                self.assertNotIn(private, report)
            if success:
                self.assertIn("MB/s", report)
                self.assertEqual(dev.ops.count(0x1009), 1)
            self.assertTrue(set(dev.ops) <= {0x1001, 0x1002, 0x1003, 0x1004, 0x1007,
                                            0x1008, 0x1009, 0x100a})
            return report, dev.ops

    def test_cold_transfer_with_warm_thumbnail(self):
        _, ops = self.exercise("probe-warm", success=True)
        self.assertEqual(ops.count(0x100a), 2)

    def test_no_thumbnail(self):
        report, _ = self.exercise(fault="no-thumb", success=True)
        self.assertIn("不可用", report)

    def test_no_unselected_data(self):
        for mode, fault in [("probe-raw", ""), ("probe", "changed"), ("probe", "removed")]:
            with self.subTest(mode=mode, fault=fault):
                _, ops = self.exercise(mode, fault)
                self.assertNotIn(0x1009, ops)
                self.assertNotIn(0x100a, ops)

    def test_cleanup_on_error(self):
        for mode, fault in [("probe", "bad-jpeg"), ("probe", "sequence"), ("probe-decode", "")]:
            with self.subTest(mode=mode, fault=fault):
                _, ops = self.exercise(mode, fault)
                self.assertIn(0x1009, ops)


@unittest.skipUnless(Path("build/classes/dev/zlink/Check.class").exists(), "请先构建 Java 联调程序")
class AndroidProbe(ProbeCases, unittest.TestCase):
    client = ["java", "-Dfile.encoding=UTF-8", "-cp", "build/classes", "dev.zlink.Check"]


@unittest.skipUnless(Path("build/SwiftCheck").is_file(), "请先编译 Swift 联调程序")
class SwiftProbe(ProbeCases, unittest.TestCase):
    client = ["build/SwiftCheck"]
