import http.client
import zlib
import json
import subprocess
import tempfile
import threading
import unittest
from pathlib import Path

from camera import Camera, ProtocolError, photo
from simulator import start, JPEG, RAW, ORIGINAL
from transfer import Library, Handler, ThreadingHTTPServer


class Tests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.folder = Path(self.tmp.name)
        self.device = start()
        self.cam = Camera("127.0.0.1", bytes(16), self.device.server_address[1])
        self.lib = Library(self.cam, self.folder)

    def tearDown(self):
        self.cam.close()
        self.device.shutdown()
        self.device.server_close()
        self.tmp.cleanup()

    def connect(self):
        page = self.lib.action({"op":"connect"})
        self.assertEqual(page["model"], "Z50II DEMO C 1.11")
        self.assertEqual([p["handle"] for p in page["photos"]], [4, 3, 2])
        return {"session":page["session"], "handle":4}

    def test_session_negotiation(self):
        for fault, ids in (("init-ping", [0, 1]), ("legacy-tx", [0, 1, 2])):
            self.device.transactions.clear()
            self.device.fault = fault
            self.cam.connect()
            self.assertEqual([tx for _, tx in self.device.transactions], ids)
            self.cam.close()

    def test_session_rejection(self):
        for fault, hint, count in (("init-busy", "InitFail 2", 0), ("event-refused", "InitFail 1", 0),
                                   ("invalid-tx", "0x2004", 2), ("session-held", "0x201E", 1)):
            self.device.ops.clear()
            self.device.fault = fault
            attempts = self.device.attempts
            with self.assertRaisesRegex(ProtocolError, hint):
                self.cam.connect()
            self.assertEqual(self.device.attempts, attempts + 1)
            self.assertEqual(self.device.ops, [0x1002] * count)

    def test_files(self):
        req = self.connect()
        self.assertEqual(self.lib.action(dict(req, op="thumb")), JPEG)
        for h, content in [(3,RAW), (4,ORIGINAL)]:
            path, _ = self.lib.action(dict(req, op="file", handle=h))
            self.assertEqual(path.read_bytes(), content)
            self.assertTrue(self.lib.action(dict(req, op="save", handle=h))["cached"])
        self.assertEqual(self.device.ops.count(0x1009), 2)

    def test_stale(self):
        req = self.connect()
        self.connect()
        with self.assertRaises(ProtocolError):
            self.lib.action(dict(req, op="save"))

    def test_cleanup(self):
        for fault in ("drop", "sequence"):
            self.device.fault = fault
            with self.assertRaises((ConnectionError,ProtocolError)):
                self.lib.action(dict(self.connect(), op="save"))
            self.assertEqual(list(self.folder.iterdir()), [])

    def test_busy(self):
        self.device.fault = "busy"
        self.connect()
        self.assertEqual(self.device.ops.count(0x1004), 2)

    def test_bad_path(self):
        from simulator import text
        self.assertIsNone(photo(1, bytes(52) + text("../bad.jpg")))

    def test_web(self):
        with ThreadingHTTPServer(("127.0.0.1", 0), Handler) as server:
            server.auth, server.library = b"Bearer unit", self.lib
            server.demo, server.lan = True, False
            threading.Thread(target=server.serve_forever, daemon=True).start()
            try:
                web = http.client.HTTPConnection(*server.server_address, timeout=6)
                web.request("GET", "/")
                self.assertIn(b"ZLink", web.getresponse().read())
                def post(op, token="unit", **kw):
                    c = http.client.HTTPConnection(*server.server_address, timeout=6)
                    c.request("POST","/api",json.dumps(dict(kw, op=op)),{"Authorization":"Bearer "+token})
                    r = c.getresponse()
                    return r.status,r.read()
                self.assertEqual(post("connect","bad")[0],403)
                self.assertFalse(self.device.ops)
                status, data = post("connect")
                self.assertEqual(status,200)
                session = json.loads(data)["session"]
                self.assertEqual(post("file",session=session,handle=4),(200,ORIGINAL))
            finally:
                server.shutdown()

    @unittest.skipUnless(Path("build/classes/dev/zlink/Check.class").exists(), "先构建 Android")
    def test_java(self):
        for fault in ("", "drop", "sequence"):
            with self.subTest(fault=fault):
                self.device.fault = fault
                args = ["java", "-cp", "build/classes", "dev.zlink.Check",
                        str(self.device.server_address[1]), str(zlib.crc32(RAW))]
                subprocess.run(args + ([fault] if fault else []), timeout=15, check=True)


if __name__ == "__main__":
    unittest.main()
