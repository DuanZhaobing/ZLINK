from pathlib import Path
import subprocess
import tempfile
import unittest
from simulator import ORIGINAL, RAW, start


@unittest.skipUnless(Path("build/classes/dev/zlink/Check.class").exists(), "先构建 Java 检查程序")
class AndroidTests(unittest.TestCase):
    def setUp(self):
        self.dev = start()
        self.dev.raw = RAW * 8
        self.tmp = tempfile.TemporaryDirectory(dir="build")
        self.file = Path(self.tmp.name) / "cache"

    def tearDown(self):
        self.dev.shutdown()
        self.dev.server_close()
        self.tmp.cleanup()

    def run_client(self, fault):
        self.dev.fault = fault
        self.dev.offsets.clear()
        subprocess.run(["java", "-cp", "build/classes", "dev.zlink.Check",
                        str(self.dev.server_address[1]), str(self.file),
                        "cache-drop" if fault == "partial" else "cache"], check=True, timeout=15)

    def test_auto_and_resume(self):
        self.run_client("partial")
        self.assertEqual(self.file.stat().st_size, 2097152)
        self.run_client("")
        self.assertEqual(self.dev.offsets, [0, 2097152 - 65536, 2097152, 4194304])
        self.assertEqual(self.file.read_bytes(), self.dev.raw)

    def test_wrong_response_never_committed(self):
        self.dev.raw = RAW
        self.dev.fault = "sequence"
        subprocess.run(["java", "-cp", "build/classes", "dev.zlink.Check",
                        str(self.dev.server_address[1]), str(self.file), "cache-drop"],
                       check=True, timeout=15)
        self.assertEqual(list(self.file.parent.iterdir()), [])

    def test_full_fallback(self):
        self.run_client("unsupported")
        self.assertIn(0x1009, self.dev.ops)
        self.assertEqual(self.file.read_bytes(), self.dev.raw)

    def test_partial_cache_damaged_tail(self):
        size = 2 << 20
        cache = bytearray(self.dev.raw[:size])
        cache[-1] ^= 1
        self.file.write_bytes(cache)
        self.run_client("")
        self.assertEqual(self.dev.offsets, [0, size - 65536, 0, size, size * 2])
        self.assertEqual(self.file.read_bytes(), self.dev.raw)

    def test_wrong_partial_file(self):
        self.file.write_bytes(b"another photo")
        self.run_client("")
        self.assertEqual(self.dev.offsets, [0, 0, 2097152, 4194304])
        self.assertEqual(self.file.read_bytes(), self.dev.raw)

    def test_cached_thumbnail_and_resume_progress(self):
        self.file.write_bytes(self.dev.raw[:2097152])
        subprocess.run(["java", "-cp", "build/classes", "dev.zlink.Check",
                        str(self.dev.server_address[1]), str(self.file), "progress"],
                       check=True, timeout=15)
        self.assertEqual(self.dev.ops.count(0x100a), 1)
        self.assertEqual(self.file.read_bytes(), self.dev.raw)

    def check_mode(self, mode):
        subprocess.run(["java", "-cp", "build/classes", "dev.zlink.Check",
                        str(self.dev.server_address[1]), str(self.file), mode],
                       check=True, timeout=20)

    def test_photo_formats(self):
        self.check_mode("filter")
        self.assertNotIn(0x1009, self.dev.ops)

    def test_batch_byte_progress(self):
        self.check_mode("meter")
        self.assertNotIn(0x1009, self.dev.ops)
        self.assertNotIn(0x101b, self.dev.ops)

    def test_preview_save_downloads_once(self):
        self.check_mode("preview-save")
        self.assertEqual(self.dev.ops.count(0x1009), 1)
        self.assertEqual(self.file.read_bytes(), ORIGINAL)
        self.assertEqual(list(self.file.parent.iterdir()), [self.file])

    def test_preview_raw_reconnect(self):
        self.dev.fault = "once"
        self.check_mode("preview-raw")
        self.assertEqual(self.dev.ops.count(0x1002), 2)
        self.assertEqual(self.dev.offsets.count(4194304), 1)
        self.assertEqual(self.file.read_bytes(), self.dev.raw)
        self.assertEqual(list(self.file.parent.iterdir()), [self.file])

    def test_preview_does_not_touch_existing_partial(self):
        self.file.write_bytes(b"pending")
        for mode in ("preview-cancel", "preview-short"):
            self.check_mode(mode)
            self.assertEqual(list(self.file.parent.iterdir()), [self.file])
            self.assertEqual(self.file.read_bytes(), b"pending")

    def test_preview_failed_response_cleanup(self):
        for fault in ("sequence", "deny"):
            self.dev.fault = fault
            self.check_mode("preview-failed")
            self.assertEqual(list(self.file.parent.iterdir()), [])

    def test_pending_capture(self):
        self.dev.fault = "pending"
        self.check_mode("pending")

    def test_session_negotiation(self):
        for fault, ids in (("init-ping", [0, 1]), ("legacy-tx", [0, 1, 2])):
            with self.subTest(fault=fault):
                self.dev.transactions.clear()
                self.dev.fault = fault
                self.check_mode("session-ok")
                self.assertEqual([tx for op, tx in self.dev.transactions if op in (0x1001, 0x1002)], ids)

    def test_session_rejection(self):
        for fault, hint, count in (("init-busy", "InitFail 2", 0), ("event-refused", "InitFail 1", 0),
                                   ("invalid-tx", "0x2004", 2), ("session-held", "0x201E", 1)):
            with self.subTest(fault=fault):
                self.dev.ops.clear()
                self.dev.fault = fault
                attempts = self.dev.attempts
                self.check_mode("session-" + hint)
                self.assertEqual(self.dev.attempts, attempts + 1)
                self.assertEqual(self.dev.ops, [0x1002] * count)

    def test_hotspot_waits_for_route(self):
        self.dev.vendor = "Nikon Corporation "
        self.check_mode("hotspot-ok")
        self.assertEqual(self.dev.ops.count(0x1007), 1)

    def test_hotspot_rejects_other_vendor_before_listing(self):
        self.dev.vendor = "Other"
        self.check_mode("hotspot-reject")
        self.assertNotIn(0x1004, self.dev.ops)
        self.assertNotIn(0x1007, self.dev.ops)

    def test_startup_drop(self):
        self.run_client("startup")
        self.assertEqual(self.dev.ops.count(0x1002), 2)
        self.assertEqual(self.file.read_bytes(), self.dev.raw)

    def test_bulk_with_intermittent_drops(self):
        self.dev.ids = list(range(5, 261))
        self.dev.drop_handles = {5, 133, 260}
        self.check_mode("batch-recover")
        self.assertEqual(self.dev.ops.count(0x1002), 4)
        self.assertEqual(self.dev.ops.count(0x1009), 259)
        self.assertFalse(self.dev.drop_handles)
        self.assertEqual(list(self.file.parent.iterdir()), [self.file])

    def test_bulk(self):
        self.dev.ids = list(range(5, 133)) + [132]
        self.dev.fault = "busy-file"
        self.check_mode("batch")
        self.assertEqual(self.dev.ops.count(0x1009), 129)

    def test_truncated_info(self):
        self.dev.fault = "truncated"
        self.check_mode("truncated")
        self.assertFalse(self.file.exists())

    def start_queue(self):
        self.check_mode("queue-start")
        text = self.file.read_text()
        self.assertEqual(len(text.splitlines()), 3)
        for private in ("SIM", "Z50", "DSC_", "NEF", "20260102"):
            self.assertNotIn(private, text)
        self.dev.ops.clear()

    def test_resume_remaining_without_first(self):
        self.start_queue()
        self.check_mode("queue-ok")
        self.assertEqual(self.dev.ops.count(0x1009), 2)

    def test_reject_other_or_missing_serial(self):
        self.start_queue()
        for serial in ("other", ""):
            self.dev.serial = serial
            self.check_mode("queue-reject")
            self.assertNotIn(0x1009, self.dev.ops)

    def test_no_journal_without_serial(self):
        for serial in ("", "  ", "A?1"):
            self.dev.serial = serial
            self.check_mode("queue-start")
            self.assertFalse(self.file.read_bytes())

    def test_reject_changed_or_removed(self):
        self.start_queue()
        self.dev.fault = "changed"
        self.check_mode("queue-reject")
        self.dev.fault = ""
        self.dev.ids.remove(2)
        self.check_mode("queue-reject")
        self.assertNotIn(0x1009, self.dev.ops)

    def test_corrupt_journal(self):
        self.file.write_text("line1\nbad")
        self.check_mode("queue-reject")
        self.assertNotIn(0x1009, self.dev.ops)

    def test_pause_while_validating(self):
        self.start_queue()
        self.check_mode("queue-pause")
        self.assertEqual(self.dev.ops.count(0x1008), 1)
        self.assertNotIn(0x1009, self.dev.ops)
        self.check_mode("queue-ok")
        self.assertEqual(self.dev.ops.count(0x1009), 2)
