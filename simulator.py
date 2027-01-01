"""Local wire-format fixture. Never listens on LAN."""
import base64
import socketserver
import struct
import threading

JPEG = base64.b64decode("/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRofHh0aHBwgJC4nICIsIxwcKDcpLDAxNDQ0Hyc5PTgyPC4zNDL/2wBDAQkJCQwLDBgNDRgyIRwhMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjL/wAARCAAQABgDASIAAhEBAxEB/8QAFQABAQAAAAAAAAAAAAAAAAAAAAP/xAAUEAEAAAAAAAAAAAAAAAAAAAAA/8QAFgEBAQEAAAAAAAAAAAAAAAAAAAQF/8QAFBEBAAAAAAAAAAAAAAAAAAAAAP/aAAwDAQACEQMRAD8AqAtZ4AD/2Q==")
ORIGINAL = JPEG[:-2] + b"\xff\xfe\x00\x06test" + JPEG[-2:]
RAW = b"II*\x00" + bytes(range(256)) * 2300  # test bytes only, not a decodable NEF


def text(s):
    return bytes([len(s)+1]) + (s+"\0").encode("utf-16le")


def frame(k, data=b""):
    return struct.pack("<II", len(data)+8, k) + data


class Device(socketserver.StreamRequestHandler):
    disable_nagle_algorithm = True

    def handle(self):
        try:
            self.exchange()
        except (ConnectionError, TimeoutError):
            pass

    def exchange(self):
        u = lambda x: struct.pack("<I", x)
        while True:
            head = self.rfile.read(8)
            if not head:
                return
            n, kind = struct.unpack("<II", head)
            assert 8 <= n <= 256
            payload = self.rfile.read(n-8)
            if kind == 1:
                self.server.attempts += 1
                if self.server.fault == "init-busy":
                    self.wfile.write(frame(5, u(2)))
                    return
                if self.server.fault == "init-ping":
                    self.wfile.write(frame(13))
                    assert self.rfile.read(8) == frame(14)
                assert payload[-4:] == u(65536)
                self.wfile.write(frame(2, u(7)+bytes(16)+text("Z50II")[1:]+u(65536)))
            elif kind == 3:
                if self.server.fault == "event-refused":
                    self.wfile.write(frame(5, u(1)))
                    return
                assert payload == u(7)
                self.wfile.write(frame(4))
            elif kind == 6:
                phase, op, tid = struct.unpack_from("<IHI", payload)
                assert phase == 1
                self.server.ops.append(op)
                self.server.transactions.append((op, tid))
                args = payload[10:]
                result, code = None, 0x2001
                if op == 0x1002:
                    if self.server.fault == "session-held":
                        code = 0x201e
                    elif self.server.fault == "invalid-tx" or tid != int(self.server.fault == "legacy-tx"):
                        code = 0x2004
                elif op == 0x1001:
                    if self.server.fault == "startup":
                        self.server.fault = ""
                        return
                    result = (bytes(31)+text(self.server.vendor)+text("Z50II DEMO")+text("C 1.11")+text(self.server.serial))
                elif op == 0x1004:
                    if self.server.ops.count(op) == 2 and self.server.fault.startswith("idle-"):
                        if self.server.fault in ("idle-drop", "idle-swap"):
                            if self.server.fault == "idle-swap":
                                self.server.serial = "another"
                            return
                        if self.server.fault == "idle-busy":
                            self.wfile.write(frame(7, struct.pack("<HI", 0x2019, tid)))
                            continue
                        if self.server.fault == "idle-timeout":
                            self.rfile.read(1)  # Wait for client timeout and socket close.
                            return
                    result = u(1)+u(0x10001)
                elif op == 0x1007:
                    assert args == u(0x10001)+bytes(8)
                    if self.server.busy_scans and self.server.ops.count(op) in self.server.busy_scans:
                        self.wfile.write(frame(7, struct.pack("<HI", 0x2019, tid)))
                        continue
                    if self.server.snapshots:
                        self.server.ids = self.server.snapshots.pop(0)
                    if self.server.fault == "removed" and self.server.ops.count(op)==2:
                        self.server.ids.remove(4)
                    result = u(len(self.server.ids)) + b"".join(map(u, self.server.ids))
                elif op == 0x101b:
                    handle, offset, length = struct.unpack("<III", args)
                    self.server.offsets.append(offset)
                    if self.server.fault in ("once", "different", "persistent") and offset>=2097152:
                        if self.server.fault == "different":
                            self.server.serial = "another"
                        if self.server.fault != "persistent":
                            self.server.fault = ""
                        return
                    if self.server.fault == "unsupported":
                        code = 0x2005
                    elif self.server.fault == "partial" and offset >= 2097152:
                        return
                    elif self.server.fault == "short-chunks":
                        result = self.server.raw[offset:offset+min(length, 320000)]
                    elif self.server.fault == "busy-after-data" and offset == 2097152:
                        self.server.fault = ""
                        result, code = b"discard-me", 0x2019
                    else:
                        result = self.server.raw[offset:offset+length]
                elif op in [0x1008, 0x1009, 0x100a]:
                    handle, = struct.unpack("<I", args)
                    if op == 0x1009:
                        self.server.downloads.append(handle)
                        if self.server.busy_files.get(handle, 0):
                            self.server.busy_files[handle] -= 1
                            self.wfile.write(frame(7, struct.pack("<HI", 0x2019, tid)))
                            continue
                    name = (["DCIM", "DSC_0001.JPG", "DSC_0002.NEF", "DSC_0002.JPG"][handle-1]
                            if handle <= 4 else f"DSC_{handle-2:04}.JPG")
                    if op == 0x1008 and self.server.fault == "changed" and self.server.ops.count(op)>1:
                        name = "NEW.JPG"
                    if op == 0x1008 and handle == 4 and self.server.fault == "pending":
                        self.server.fault = ""
                        self.wfile.write(frame(7, struct.pack("<HI", 0x2009, tid)))
                        continue
                    data = self.server.raw if handle == 3 else ORIGINAL
                    if op == 0x1008:
                        sizes = self.server.writing.get(handle)
                        if sizes:
                            data = data[:sizes.pop(0)]
                        result = (struct.pack("<IHHI", 65537, 0x3001 if handle == 1 else 0x3801, 0, len(data))
                                  + bytes(40) + text(name) + text("20260102T121314") + b"\0\0")
                    elif op == 0x100a:
                        result = JPEG
                    else:
                        result = data
                elif op not in [0x1002, 0x1003]:
                    code = 0x2005
                if self.server.fault == "no-thumb" and op == 0x100a:
                    code, result = 0x2005, None
                if self.server.fault == "bad-jpeg" and op == 0x1009:
                    result = bytes(len(result))
                if self.server.fault == "truncated" and op == 0x1008:
                    result = bytes(12)
                if self.server.fault == "deny" and op == 0x1009:
                    code, result = 0x200f, None
                if (self.server.fault, op) in [("busy", 0x1004), ("busy-file", 0x1009)]:
                    self.server.fault = ""
                    code, result = 0x2019, None
                if result is not None:
                    self.wfile.write(frame(9, u(tid)+struct.pack("<Q", len(result))))
                    self.wfile.write(frame(10, u(tid)+result[:5]))
                    if op == 0x1009 and handle in self.server.drop_handles:
                        self.server.drop_handles.remove(handle)
                        return
                    if op == 0x1009 and self.server.fault == "drop":
                        return
                    self.wfile.write(frame(12, u(tid)+result[5:]))
                if self.server.fault == "sequence" and op == 0x1009:
                    tid += 1
                if self.server.fault == "idle-wrong-tid" and op == 0x1004 and self.server.ops.count(op)==2:
                    tid += 1
                if self.server.fault == "chunk-sequence" and op == 0x101b and offset > 0:
                    tid += 1
                self.wfile.write(frame(7, struct.pack("<HI", code, tid)))
            else:
                raise AssertionError(kind)


def start(port=0):
    server = socketserver.ThreadingTCPServer(("127.0.0.1", port), Device)
    server.daemon_threads = True
    server.raw, server.ids, server.offsets = RAW, [1, 2, 3, 4], []
    server.serial = "SIM"
    server.vendor = "NIKON"
    server.attempts = 0
    server.transactions = []
    server.drop_handles = set()
    server.busy_scans = set()
    server.snapshots, server.writing, server.busy_files, server.downloads = [], {}, {}, []
    server.ops, server.fault = [], ""
    threading.Thread(target=server.serve_forever, kwargs={"poll_interval": .05}, daemon=True).start()
    return server


if __name__ == "__main__":
    with start(15740) as camera:
        print("Loopback demo 127.0.0.1:15740")
        try:
            input("Enable automatic import, then press Enter to simulate a new JPEG. ")
            camera.ids.append(5)
            input("Press Enter again to stop. ")
        finally:
            camera.shutdown()
