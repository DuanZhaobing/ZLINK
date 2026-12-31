"""Exercise the exact C API imported by Swift. A camera is not required."""
import ctypes as ct
import os
from pathlib import Path
import tempfile
import unittest

from simulator import start, JPEG, ORIGINAL, RAW

LIB = Path("build") / ("ZLinkCore.dll" if os.name == "nt" else "libZLinkCore.dylib")


@unittest.skipUnless(LIB.exists(), "先构建 iOS 核心动态测试库")
class NativeTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.lib = ct.CDLL(str(LIB.resolve()))
        ptr, num, string = ct.c_void_p, ct.c_int, ct.c_char_p
        for name, out, *args in [
            ("report", string, ptr), ("connected", num, ptr),
            ("require_nikon", None, ptr, num),
            ("set_recovery", None, ptr, num), ("reconnects", num, ptr), ("pending", num, ptr),
            ("create", ptr), ("destroy", None, ptr),
            ("connect", num, ptr, string, ct.c_uint16, string),
            ("model", string, ptr), ("error", string, ptr),
            ("refresh", num, ptr), ("handle", ct.c_uint32, ptr, num),
            ("info", num, ptr, ct.c_uint32), ("key", string, ptr), ("name", string, ptr),
            ("thumb", num, ptr, ct.c_uint32), ("bytes", ptr, ptr),
            ("download", num, ptr, ct.c_uint32, string, string)
        ]:
            fn = getattr(cls.lib, "zl_" + name)
            fn.restype, fn.argtypes = out, args

    def setUp(self):
        self.dev = start()
        self.tmp = tempfile.TemporaryDirectory(dir="build")
        self.dst = Path(self.tmp.name) / "photo"
        self.c = self.lib.zl_create()
        self.assertTrue(self.c)
        self.open()

    def open(self):
        self.assertEqual(self.lib.zl_connect(self.c, b"127.0.0.1", self.dev.server_address[1],
                                             bytes(range(16))), 0, self.lib.zl_error(self.c))

    def tearDown(self):
        self.lib.zl_destroy(self.c)
        self.dev.shutdown()
        self.dev.server_close()
        self.tmp.cleanup()

    def download(self, photo=3, key=None):
        self.assertGreater(self.lib.zl_info(self.c, photo), 0)
        return self.lib.zl_download(self.c, photo, key or self.lib.zl_key(self.c), os.fsencode(self.dst))

    def test_session_negotiation(self):
        for fault, ids in (("init-ping", [0, 1]), ("legacy-tx", [0, 1, 2])):
            with self.subTest(fault=fault):
                self.dev.transactions.clear()
                self.dev.fault = fault
                self.open()
                self.assertEqual([tx for _, tx in self.dev.transactions], ids)

    def test_session_rejection(self):
        self.lib.zl_set_recovery(self.c, 1)
        for fault, hint, count in (("init-busy", "InitFail 2", 0), ("event-refused", "InitFail 1", 0),
                                   ("invalid-tx", "0x2004", 2), ("session-held", "0x201E", 1)):
            with self.subTest(fault=fault):
                self.dev.ops.clear()
                self.dev.fault = fault
                attempts = self.dev.attempts
                self.assertEqual(self.lib.zl_connect(self.c, b"127.0.0.1", self.dev.server_address[1],
                                                    bytes(range(16))), -1)
                self.assertEqual(self.lib.zl_connected(self.c), 0)
                self.assertIn(hint, self.lib.zl_report(self.c).decode())
                self.assertEqual(self.dev.attempts, attempts + 1)
                self.assertEqual(self.dev.ops, [0x1002] * count)

    def test_hotspot_vendor(self):
        self.lib.zl_require_nikon(self.c, 1)
        self.dev.vendor = "Nikon Corporation "
        self.open()
        self.assertEqual(self.lib.zl_refresh(self.c), 4)

    def test_hotspot_wrong_vendor(self):
        self.lib.zl_require_nikon(self.c, 1)
        self.lib.zl_set_recovery(self.c, 1)
        self.dev.vendor = "Nikon-compatible"
        self.dev.ops.clear()
        self.assertEqual(self.lib.zl_connect(self.c, b"127.0.0.1", self.dev.server_address[1],
                                              bytes(range(16))), -1)
        self.assertIn("尼康", self.lib.zl_error(self.c).decode())
        self.assertEqual(self.lib.zl_connected(self.c), 0)
        self.assertEqual(self.dev.ops, [0x1002, 0x1001])
        self.lib.zl_require_nikon(self.c, 0)
        self.open()  # Manual IP remains available.

    def test_gallery_and_new_handle(self):
        self.assertEqual(self.lib.zl_model(self.c), b"Z50II DEMO C 1.11")
        self.dev.fault = "busy"
        self.assertEqual(self.lib.zl_refresh(self.c), 4)
        self.dev.ids.append(5)
        self.assertEqual(self.lib.zl_refresh(self.c), 5)
        self.assertEqual(self.lib.zl_handle(self.c, 4), 5)
        self.assertEqual(self.lib.zl_info(self.c, 1), 0)
        self.assertEqual(self.lib.zl_info(self.c, 5), len(ORIGINAL))
        self.assertEqual(self.lib.zl_name(self.c), b"DSC_0003.JPG")
        size = self.lib.zl_thumb(self.c, 5)
        self.assertEqual(size, len(JPEG))
        self.assertEqual(ct.string_at(self.lib.zl_bytes(self.c), size), JPEG)
        self.assertEqual(self.download(5), len(ORIGINAL))
        self.assertEqual(self.dst.read_bytes(), ORIGINAL)

    def test_resume_after_drop(self):
        self.dev.raw = RAW * 8
        self.dev.fault = "partial"
        self.assertEqual(self.download(), -1)
        self.assertEqual(self.dst.stat().st_size, 2097152)
        self.dev.fault = ""
        self.dev.offsets.clear()
        self.open()
        self.assertEqual(self.download(), len(self.dev.raw))
        self.assertEqual(self.dev.offsets, [0, 2097152 - 65536, 2097152, 4194304])
        self.assertEqual(self.dst.read_bytes(), self.dev.raw)

    def test_partial_cache_damaged_tail(self):
        self.dev.raw = RAW * 8
        size = 2 << 20
        cache = bytearray(self.dev.raw[:size])
        cache[-1] ^= 1
        self.dst.write_bytes(cache)
        self.assertEqual(self.download(), len(self.dev.raw))
        self.assertEqual(self.dev.offsets, [0, size - 65536, 0, size, size * 2])
        self.assertEqual(self.dst.read_bytes(), self.dev.raw)

    def test_unsupported(self):
        self.dev.raw = RAW * 5
        self.dev.fault = "unsupported"
        self.assertEqual(self.download(), len(self.dev.raw))
        self.assertIn(0x1009, self.dev.ops)
        self.assertEqual(self.dst.read_bytes(), self.dev.raw)

    def test_wrong_cache(self):
        self.dev.raw = RAW * 5
        self.dst.write_bytes(b"not this file")
        self.assertEqual(self.download(), len(self.dev.raw))
        self.assertEqual(self.dev.offsets[:2], [0, 0])
        self.assertEqual(self.dst.read_bytes(), self.dev.raw)

    def test_reject_changed_key(self):
        self.assertEqual(self.download(key=b"other"), -1)
        self.assertFalse(self.dst.exists())

    def test_bad_transaction(self):
        self.dev.fault = "sequence"
        self.assertEqual(self.download(), -1)
        self.assertIn("序号", self.lib.zl_error(self.c).decode())
        self.assertEqual(list(self.dst.parent.iterdir()), [])

    def progress(self, handle):
        callback = ct.CFUNCTYPE(None, ct.c_void_p, ct.c_uint32, ct.c_uint32)
        fn = self.lib.zl_download_progress
        fn.argtypes = self.lib.zl_download.argtypes + [callback, ct.c_void_p]
        total = self.lib.zl_info(self.c, handle)
        samples = []
        self.assertEqual(fn(self.c, handle, self.lib.zl_key(self.c), os.fsencode(self.dst),
                            callback(lambda _, n, size: samples.append((n, size))), None), total)
        self.assertEqual(samples[-1], (total, total))
        self.assertEqual(samples, sorted(set(samples)))
        self.assertTrue(all(size == total and n <= size for n, size in samples))
        return samples

    def test_resume_progress(self):
        self.dev.raw = RAW * 8
        self.dst.write_bytes(self.dev.raw[:2097152])
        samples = self.progress(3)
        self.assertEqual(samples[0][0], 2097152)
        self.assertGreater(len(samples), 2)

    def test_preview_full_progress(self):
        self.assertEqual(self.progress(4)[0][0], 0)
        self.assertEqual(self.dst.read_bytes(), ORIGINAL)

    def test_auto_recovery(self):
        self.lib.zl_set_recovery(self.c, 1)
        self.dev.raw = RAW * 8
        self.dev.fault = "once"
        self.assertEqual(self.download(), len(self.dev.raw))
        self.assertEqual(self.dev.offsets, [0, 2097152, 0, 2097152 - 65536, 2097152, 4194304])
        self.assertEqual(self.dst.read_bytes(), self.dev.raw)
        self.assertEqual(self.lib.zl_reconnects(self.c), 1)

    def test_auto_swap(self):
        self.lib.zl_set_recovery(self.c, 1)
        self.dev.raw = RAW * 8
        self.dev.fault = "different"
        self.assertEqual(self.download(), -1)
        self.assertIn("身份变化", self.lib.zl_error(self.c).decode())
        self.assertEqual(self.dst.read_bytes(), self.dev.raw[:2097152])

    def test_auto_limits(self):
        self.lib.zl_set_recovery(self.c, 1)
        self.dev.raw = RAW * 8
        self.dev.fault = "persistent"
        self.assertEqual(self.download(), -1)
        self.assertEqual(self.lib.zl_reconnects(self.c), 2)
        for serial in ("", "  ", "A?1"):
            self.dev.serial = serial
            self.open()
            self.assertEqual(self.download(), -1)
            self.assertEqual(self.lib.zl_reconnects(self.c), 0)

    def test_startup_pending_and_no_protocol_retry(self):
        self.lib.zl_set_recovery(self.c, 1)
        self.dev.fault = "startup"
        self.open()
        self.assertEqual(self.lib.zl_reconnects(self.c), 1)
        self.dev.fault = "pending"
        self.assertEqual(self.lib.zl_info(self.c, 4), 0)
        self.assertEqual(self.lib.zl_pending(self.c), 1)
        self.assertGreater(self.lib.zl_info(self.c, 4), 0)
        self.assertEqual(self.lib.zl_pending(self.c), 0)
        self.dev.fault = "sequence"
        self.assertEqual(self.download(4), -1)
        self.assertEqual(self.lib.zl_reconnects(self.c), 1)

    def test_bulk_with_intermittent_drops(self):
        self.lib.zl_set_recovery(self.c, 1)
        self.dev.ids = list(range(5, 261))
        self.dev.drop_handles = {5, 133, 260}
        self.assertEqual(self.lib.zl_refresh(self.c), 256)
        for handle in self.dev.ids:
            self.assertEqual(self.download(handle), len(ORIGINAL))
            self.assertEqual(self.dst.read_bytes(), ORIGINAL)
        self.assertEqual(self.lib.zl_reconnects(self.c), 3)
        self.assertEqual(self.dev.ops.count(0x1009), 259)
        self.assertFalse(self.dev.drop_handles)
        self.assertEqual(list(self.dst.parent.iterdir()), [self.dst])

    def test_bulk(self):
        self.dev.ids = list(range(5, 133))
        self.dev.fault = "busy-file"
        self.assertEqual(self.lib.zl_refresh(self.c), 128)
        for handle in self.dev.ids:
            self.assertEqual(self.download(handle), len(ORIGINAL))
            self.assertEqual(self.dst.read_bytes(), ORIGINAL)
        self.assertEqual(self.dev.ops.count(0x1009), 129)

    def test_redacted_diagnostics(self):
        self.lib.zl_set_recovery(self.c, 1)
        self.dev.fault = "deny"
        self.assertEqual(self.download(4), -1)
        self.assertEqual(self.lib.zl_connected(self.c), 1)
        report = self.lib.zl_report(self.c).decode()
        self.assertIn("0x1009", report)
        self.assertIn("0x200F", report)
        for private in ("127.0.0.1", "SIM", "DSC_", self.tmp.name):
            self.assertNotIn(private, report)
        self.assertEqual(self.lib.zl_reconnects(self.c), 0)
        self.assertFalse(self.dst.exists())

    def test_truncated_info(self):
        self.dev.fault = "truncated"
        self.assertEqual(self.lib.zl_info(self.c, 4), -1)
        self.assertEqual(self.lib.zl_connected(self.c), 0)
        self.assertIn(b"0x1008", self.lib.zl_report(self.c))
