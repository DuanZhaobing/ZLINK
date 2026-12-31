"""Read photos via PTP/IP. One caller at a time, one camera per session."""
import io
import logging
import re
import socket
import struct
import threading
import time
from contextlib import suppress
from dataclasses import dataclass

log = logging.getLogger("ptp")
MAX_IMAGE = 512 * 1024 * 1024


class ProtocolError(Exception):
    pass


class Rejected(ProtocolError):
    def __init__(self, op, code):
        self.code = code
        hint = {0x2019: "相机忙，请稍后再试", 0x2005: "相机不支持该操作",
                0x200f: "访问被拒，请检查配对或相机模式",
                0x2009: "文件已变化，请刷新", 0x201e: "会话已打开，请断开其他客户端"}
        super().__init__(f"PTP 0x{op:04X} → 0x{code:04X}  " + hint.get(code, "相机拒绝操作"))


def pack(*values):
    return struct.pack("<" + "I" * len(values), *values)


def exact(sock, count):
    data = bytearray()
    while len(data) < count:
        chunk = sock.recv(min(count - len(data), 131072))
        if not chunk:
            raise ConnectionError("相机断开了连接，请重新连接")
        data.extend(chunk)
    return bytes(data)


def send(sock, kind, data=b""):
    sock.sendall(pack(len(data) + 8, kind) + data)


def header(sock):
    while True:
        size, kind = struct.unpack("<II", exact(sock, 8))
        if size < 8 or size > MAX_IMAGE + 12:
            raise ProtocolError("无效的 PTP/IP 包长度")
        if kind != 13 or size != 8:
            return kind, size - 8
        send(sock, 14)


def ack(sock, expected):
    kind, count = header(sock)
    if kind == 5 and count == 4:
        reason, = struct.unpack("<I", exact(sock, 4))
        hint = {1: "连接被拒，请在机身确认配对或连接模式", 2: "相机正忙，请退出其他传图应用后重试"}
        raise ProtocolError(f"InitFail {reason} · " + hint.get(reason, "握手失败，请检查机身提示"))
    if kind != expected or not (4 if expected == 2 else 0) <= count <= 65536:
        raise ProtocolError(f"握手被拒绝（类型 {kind}），请退出其他传图软件并重开相机 Wi-Fi")
    return exact(sock, count)


def events(sock):
    try:
        while True:
            kind, n = header(sock)
            if kind not in (8, 14) or n > 65536:
                break
            exact(sock, n)
    except OSError as e:
        if isinstance(e, TimeoutError):
            log.debug("event channel timed out")
    except ProtocolError:
        log.warning("事件包格式错误")


def numbers(data):
    if len(data) < 4:
        raise ProtocolError("列表为空或损坏")
    count, = struct.unpack_from("<I", data)
    if count > 500000 or len(data) != 4 + count * 4:
        raise ProtocolError("列表长度异常")
    return list(struct.unpack_from(f"<{count}I", data, 4))


def string(data, pos):
    if pos >= len(data):
        raise ProtocolError("缺少 PTP 字符串")
    end = pos + 1 + data[pos] * 2
    if end > len(data):
        raise ProtocolError("PTP 字符串不完整")
    return data[pos + 1:end].decode("utf-16le", "replace").rstrip("\0"), end


def device(data):
    _, p = string(data, 8)
    p += 2
    for _ in range(5):
        if p + 4 > len(data):
            raise ProtocolError("设备信息不完整")
        p += 4 + 2 * struct.unpack_from("<I", data, p)[0]
    _, p = string(data, p)
    model, p = string(data, p)
    fw, _ = string(data, p)
    return (model + " " + fw).strip()


@dataclass(frozen=True)
class Photo:
    handle: int
    name: str
    size: int
    date: str
    storage: int
    parent: int


def photo(handle, data):
    name, p = string(data, 52)
    if not re.fullmatch(r"[a-zA-Z0-9_-]{1,100}\.(?i:jpe?g|nef)", name):
        return None
    date, _ = string(data, p) if p < len(data) else ("", p)
    storage, fmt, _, size = struct.unpack_from("<IHHI", data)
    parent, = struct.unpack_from("<I", data, 38)
    if fmt == 0x3001 or not 0 < size <= MAX_IMAGE:
        return None
    return Photo(handle, name, size, date, storage, parent)


class Camera:
    def __init__(self, ip, guid, port=15740):
        self.ip, self.guid, self.port = ip, guid, port
        self.cmd = self.evt = None
        self.tx = 0
        self.model = ""

    def close(self, graceful=True):
        if graceful and self.cmd:
            with suppress(OSError, ProtocolError):
                self.cmd.settimeout(1)
                self.op(0x1003)
        for sock in (self.cmd, self.evt):
            if sock:
                with suppress(OSError):
                    sock.shutdown(socket.SHUT_RDWR)
                sock.close()
        self.cmd = self.evt = None

    def connect(self):
        self.close()
        try:
            addr = (self.ip, self.port)
            self.cmd = socket.create_connection(addr, 6)
            self.cmd.settimeout(20)
            send(self.cmd, 1, self.guid + "ZLink PC\0".encode("utf-16le") + pack(0x10000))
            reply = ack(self.cmd, 2)
            self.evt = socket.create_connection(addr, 6)
            send(self.evt, 3, reply[:4])
            ack(self.evt, 4)
            self.evt.settimeout(None)
            threading.Thread(target=events, args=(self.evt,), daemon=True).start()
            self.tx = 0
            try:
                self.op(0x1002, 1)
            except Rejected as error:
                if error.code != 0x2004:
                    raise
                self.tx = 1
                self.op(0x1002, 1)
            self.model = device(self.op(0x1001))
            return self.model
        except Exception:
            self.close(False)
            raise

    def op(self, op, *args, target=None, limit=8*1024*1024):
        if not self.cmd:
            raise ProtocolError("请先连接相机")
        try:
            for attempt in range(3):
                try:
                    return self._transfer(op, args, target, limit)
                except Rejected as e:
                    if e.code != 0x2019 or attempt == 2 or target is not None:
                        raise
                    time.sleep(0.35)
        except Rejected:
            raise
        except Exception:
            self.close(False)
            raise

    def _transfer(self, op, args, target, limit):
        if op != 0x1002:
            self.tx += 1
        tx = self.tx
        log.debug("tx=%d op=%04X", tx, op)
        send(self.cmd, 6, struct.pack("<IHI", 1, op, tx) + pack(*args))
        buf = target if target is not None else io.BytesIO()
        expected, received, ended = None, 0, False
        while True:
            kind, n = header(self.cmd)
            if kind == 7 and 6 <= n <= 26:
                code, tid = struct.unpack_from("<HI", exact(self.cmd, n))
                if tid != tx:
                    raise ProtocolError("相机响应序号不匹配")
                if code != 0x2001:
                    raise Rejected(op, code)
                if expected is not None and (not ended or expected != received):
                    raise ProtocolError("数据长度异常，未保存")
                return received if target is not None else buf.getvalue()
            if kind == 9 and n == 12 and expected is None:
                tid, expected = struct.unpack("<IQ", exact(self.cmd, n))
                if tid != tx or expected > limit:
                    raise ProtocolError("数据起始包异常")
            elif kind in (10, 12) and n >= 4 and expected is not None and not ended:
                if exact(self.cmd, 4) != pack(tx) or received + n - 4 > expected:
                    raise ProtocolError("数据包序号或长度错误")
                left = n - 4
                while left:
                    chunk = exact(self.cmd, min(left, 131072))
                    buf.write(chunk)
                    received += len(chunk)
                    left -= len(chunk)
                ended = kind == 12
            else:
                raise ProtocolError(f"意外的 PTP/IP 数据包 {kind}")

    def handles(self):
        ids = numbers(self.op(0x1004))
        result = []
        for storage in ids:
            if storage & 65535:
                result.extend(numbers(self.op(0x1007, storage, 0, 0)))
        return list(dict.fromkeys(reversed(result)))

    def info(self, handle):
        return photo(handle, self.op(0x1008, handle))

    def save(self, item, out):
        if item != self.info(item.handle):
            raise ProtocolError("文件发生变化，请刷新列表")
        n = self.op(0x1009, item.handle, target=out, limit=item.size)
        if n != item.size:
            raise ProtocolError("文件长度与相机记录不符")
