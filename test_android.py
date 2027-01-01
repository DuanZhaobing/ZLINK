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

    def idle(self, mode):
        self.dev.fault = "idle-drop" if mode in ("anonymous", "missing") else "idle-" + mode
        self.dev.serial = "" if mode == "anonymous" else "PRIVATE_CAMERA"
        report = subprocess.check_output(
            ["java", "-Dfile.encoding=UTF-8", "-cp", "build/classes", "dev.zlink.Check",
             str(self.dev.server_address[1]), str(self.file), "idle-" + mode],
            encoding="utf-8", timeout=15)
        self.assertEqual(self.dev.ops.count(0x1007), 1)
        self.assertFalse(self.dev.downloads)
        self.assertNotIn(0x100a, self.dev.ops)
        for private in ("PRIVATE_CAMERA", "DSC_", "127.0.0.1"):
            self.assertNotIn(private, report)
        return report

    def test_idle_only_reads_storage_ids(self):
        self.assertIn("连接检查 2", self.idle("ok"))
        self.assertEqual(self.dev.ops[-4:], [0x1008, 0x1004, 0x1004, 0x1008])

    def test_idle_three_minutes_simulated_clock(self):
        self.idle("schedule")
        self.assertEqual(self.dev.ops[4:], [0x1004] * 9)
        self.assertEqual(self.dev.attempts, 1)

    def test_idle_return_one_check_even_if_periodic_disabled(self):
        self.idle("wake")
        self.assertEqual(self.dev.ops[4:], [0x1004])

    def test_idle_auto_transfer_disconnect_background_and_disable(self):
        self.idle("cancel")
        self.assertEqual(self.dev.ops[4:], [])

    def test_idle_busy_without_retry_storm(self):
        self.assertIn("相机忙 1", self.idle("busy"))
        self.assertEqual(self.dev.ops.count(0x1004), 3)

    def test_idle_transport_loss_and_explicit_restore(self):
        self.assertIn("连接中断 1", self.idle("drop"))
        self.assertEqual(self.dev.attempts, 2)

    def test_idle_timeout_is_bounded_and_recoverable(self):
        self.assertIn("连接中断 1", self.idle("timeout"))

    def test_idle_wait_for_hotspot_and_try_again(self):
        self.idle("missing")
        self.assertEqual(self.dev.attempts, 2)

    def test_idle_camera_changed(self):
        self.idle("swap")
        self.assertEqual(self.dev.ops[-1], 0x1001)
        self.assertEqual(self.dev.attempts, 2)

    def test_idle_no_serial_no_restore(self):
        self.idle("anonymous")
        self.assertEqual(self.dev.attempts, 1)

    def test_idle_invalid_response_no_restore(self):
        self.idle("wrong-tid")
        self.assertEqual(self.dev.attempts, 1)

    def test_idle_disconnect_cancels_probe(self):
        self.idle("stop")
        self.assertEqual(self.dev.ops.count(0x1004), 1)

    def run_client(self, fault):
        self.dev.fault = fault
        self.dev.offsets.clear()
        subprocess.run(["java", "-cp", "build/classes", "dev.zlink.Check",
                        str(self.dev.server_address[1]), str(self.file),
                        "cache-drop" if fault == "partial" else "cache"], check=True, timeout=15)

    def gallery(self, mode):
        return subprocess.check_output(
            ["java", "-Dfile.encoding=UTF-8", "-cp", "build/classes", "dev.zlink.Check",
             str(self.dev.server_address[1]), str(self.file), "gallery-" + mode],
            timeout=15, encoding="utf-8")

    def test_gallery_filter_priority_and_revisit(self):
        self.assertIn("命中 2", self.gallery("order"))
        self.assertEqual(self.dev.ops.count(0x100a), 2)
        self.assertNotIn(0x1009, self.dev.ops)

    def test_gallery_stale_result_and_missing_thumbnail(self):
        self.gallery("stale")

    def test_gallery_cache_limits_and_trim(self):
        self.gallery("lru")

    def test_gallery_review_selection(self):
        self.gallery("review")
        self.assertNotIn(0x100a, self.dev.ops)
        self.assertNotIn(0x1009, self.dev.ops)

    def test_gallery_diagnostics_privacy(self):
        self.dev.fault = "no-thumb"
        report = self.gallery("privacy")
        for expected in ("不可用 1", "等待写卡", "双 Wi-Fi", "0x2005"):
            self.assertIn(expected, report)
        for private in ("DSC_", "10.0.0.7", "PRIVATE", "SIM", "Z50", "127.0.0.1"):
            self.assertNotIn(private, report)

    def test_gallery_same_name_distinct_handles(self):
        self.dev.ids = [1, 2, 4, 5]
        self.dev.fault = "changed"
        self.gallery("same-name")
        self.assertEqual(self.dev.ops.count(0x100a), 2)

    def test_auto_and_resume(self):
        self.run_client("partial")
        self.assertEqual(self.file.stat().st_size, 2097152)
        self.run_client("")
        self.assertEqual(self.dev.offsets, [0, 2097152 - 65536, 2097152, 4194304])
        self.assertEqual(self.file.read_bytes(), self.dev.raw)

    def chunks(self, mode):
        self.dev.fault = mode
        self.dev.serial = "SENSITIVE_1234"
        report = subprocess.check_output(
            ["java", "-Xmx16m", "-Dfile.encoding=UTF-8", "-cp", "build/classes", "dev.zlink.Check",
             str(self.dev.server_address[1]), str(self.file), "chunk-" + mode.removeprefix("chunk-")],
            timeout=40, encoding="utf-8")
        for private in (self.dev.serial, "DSC_", "127.0.0.1", str(self.file), "Z50"):
            self.assertNotIn(private, report)
        self.assertIn("内存命中 1 · 请求 1", report)
        return report

    def test_chunk_repeat_small_heap(self):
        report = self.chunks("repeat")
        self.assertIn("已核对分块 72", report)
        self.assertEqual(self.dev.offsets, [0, 2097152, 4194304] * 24)
        self.assertEqual(self.file.read_bytes(), self.dev.raw)

    def test_chunk_busy_after_data(self):
        report = self.chunks("busy-after-data")
        self.assertIn("忙碌重试 1", report)
        self.assertEqual(self.dev.offsets, [0, 2097152, 2097152, 4194304])
        self.assertEqual(self.file.read_bytes(), self.dev.raw)

    def test_chunk_short_response(self):
        self.chunks("short-chunks")
        self.assertEqual(self.dev.offsets, list(range(0, len(self.dev.raw), 320000)))
        self.assertEqual(self.file.read_bytes(), self.dev.raw)

    def test_chunk_bad_sequence_keeps_only_verified_prefix(self):
        report = self.chunks("chunk-sequence")
        self.assertIn("已核对分块 1", report)
        self.assertEqual(self.file.read_bytes(), self.dev.raw[:2097152])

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

    def watch(self, mode, new, later=None):
        old = [1, 2]
        self.dev.snapshots = [old, old, old + new]
        if later is not None:
            self.dev.snapshots.append(old + later)
        self.check_mode("watch-" + mode)
        if mode != "limit":
            self.assertEqual(self.file.read_bytes(), ORIGINAL)
            self.assertEqual(list(self.file.parent.iterdir()), [self.file])

    def test_watch_burst_with_drops(self):
        self.dev.drop_handles = {5, 12, 29}
        self.watch("burst", list(range(5, 30)))
        self.assertEqual(self.dev.attempts, 4)
        self.assertEqual(self.dev.downloads, [n for n in range(5, 30)
                                              for _ in range(2 if n in (5, 12, 29) else 1)])
        self.assertEqual(self.dev.ops[:self.dev.ops.index(0x1009)].count(0x1008), 2)

    def test_watch_pause_resume_skips_raw_and_existing(self):
        self.watch("pause", [3, 4, 5, 6], [3, 4, 5, 6, 7, 7])
        self.assertEqual(self.dev.downloads, [4, 6, 7])
        self.assertEqual(self.dev.ops.count(0x1007), 9)

    def test_watch_busy_file_does_not_block_next(self):
        self.dev.busy_files = {4: 3}
        self.watch("busy", [4, 5])
        self.assertEqual(self.dev.downloads, [4, 4, 4, 5, 4])

    def test_watch_busy_at_start_waits_for_baseline(self):
        self.dev.busy_scans = {2, 3, 4}
        self.watch("start-busy", [4, 5])
        self.assertEqual(self.dev.attempts, 1)
        self.assertEqual(self.dev.downloads, [4, 5])

    def test_watch_busy_directory_pauses_then_catches_up(self):
        self.dev.busy_scans = set(range(3, 18))
        self.watch("card-busy", [4, 5])
        self.assertEqual(self.dev.attempts, 1)
        self.assertEqual(self.dev.downloads, [4, 5])

    def test_watch_writer_growing(self):
        self.dev.writing = {4: [0, 30, 50]}
        self.watch("growing", [4, 5])
        self.assertEqual(self.dev.downloads, [5, 4])

    def test_watch_retry_bound(self):
        self.dev.writing = {4: [0] * 10}
        self.watch("stuck", [4, 5])
        self.assertEqual(self.dev.downloads, [5])
        self.assertEqual(len(self.dev.writing[4]), 5)

    def test_watch_removed_while_waiting(self):
        self.dev.writing = {4: [0]}
        self.watch("removed", [4, 5], [5])
        self.assertEqual(self.dev.downloads, [5])

    def test_watch_confirm_only_after_save(self):
        self.watch("store", [4, 5])
        self.assertEqual(self.dev.downloads, [4, 5])

    def test_watch_oversize_protection(self):
        self.watch("limit", list(range(4, 105)))
        self.assertEqual(self.dev.downloads, [])
        self.assertNotIn(0x1008, self.dev.ops)

    def test_watch_reload_directory(self):
        self.dev.snapshots = [[1, 2, 3, 4], [1, 2, 3, 4, 5]]
        self.check_mode("watch-reload")
        self.assertEqual(self.dev.attempts, 1)
        self.assertEqual(self.dev.ops.count(0x100a), 2)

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

    def test_late_wifi_route_opens_only_one_session(self):
        self.check_mode("route-late")
        self.assertEqual(self.dev.attempts, 1)

    def test_missing_or_ambiguous_route_is_bounded(self):
        for case in ("route-ambiguous", "route-missing", "route-cancel"):
            self.check_mode(case)
            self.assertEqual(self.dev.attempts, 0)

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
