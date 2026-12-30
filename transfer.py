"""ZLink desktop receiver and optional LAN gallery. Standard library only."""
import argparse
import hashlib
import ipaddress
import json
import logging
import os
import secrets
import shutil
import subprocess
import tempfile
import threading
import time
import webbrowser
from dataclasses import asdict
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

from camera import Camera, ProtocolError, Rejected

ROOT = Path(__file__).resolve().parent


class Library:
    def __init__(self, camera, folder):
        self.camera, self.folder = camera, folder
        self.lock = threading.Lock()
        self.clear()

    def clear(self):
        self.generation = secrets.token_hex(8)
        self.items, self.ids, self.pos = {}, [], 0

    def location(self, item):
        identity = (self.camera.model, item.storage, item.parent, item.name, item.size, item.date)
        key = hashlib.sha256(repr(identity).encode()).hexdigest()[:16]
        return self.folder / (key + "_" + item.name)

    def page(self):
        page = []
        end = min(self.pos + 80, len(self.ids))
        while self.pos < end and len(page) < 24:
            handle = self.ids[self.pos]
            try:
                item = self.camera.info(handle)
            except Rejected as e:
                if e.code != 0x2009:
                    raise
                item = None
            self.pos += 1
            if item:
                self.items[str(handle)] = item
                path = self.location(item)
                page.append(dict(asdict(item), saved=path.is_file() and path.stat().st_size == item.size))
        return {"photos": page, "more": self.pos < len(self.ids),
                "session": self.generation, "model": self.camera.model}

    def save(self, item):
        path = self.location(item)
        start = time.monotonic()
        if path.exists():
            if path.stat().st_size != item.size:
                raise ProtocolError("本地同名文件大小不同，请先移走旧文件")
            return path, {"cached": True, "speed": 0}
        self.folder.mkdir(parents=True, exist_ok=True)
        out = tempfile.NamedTemporaryFile(dir=self.folder, suffix=".part", delete=False)
        temp = Path(out.name)
        try:
            with out:
                self.camera.save(item, out)
            if temp.stat().st_size != item.size:
                raise ProtocolError("临时文件不完整")
            if os.name == "nt":
                os.rename(temp, path)  # Windows refuses to replace an existing file
            else:
                os.link(temp, path)
        finally:
            temp.unlink(missing_ok=True)
        return path, {"cached": False, "speed": round(item.size / max(time.monotonic()-start, .001) / 1e6, 2)}

    def action(self, req):
        with self.lock:
            op = req.get("op")
            if op == "connect":
                self.clear()
                self.camera.connect()
                self.ids = self.camera.handles()
                return self.page()
            if req.get("session") != self.generation:
                raise ProtocolError("连接已切换，请重新连接")
            if op == "more":
                return self.page()
            if op == "close":
                self.camera.close()
                self.clear()
                return {}
            item = self.items.get(str(req.get("handle")))
            if not item:
                raise ProtocolError("请重新选择照片")
            if op == "thumb":
                data = self.camera.op(0x100A, item.handle, limit=4*1024*1024)
                if not data.startswith(b"\xff\xd8"):
                    raise ProtocolError("无 JPEG 缩略图")
                return data
            if op in ("save", "file"):
                path, report = self.save(item)
                return report if op == "save" else (path, item.name)
            raise ProtocolError("未知操作")


class Handler(BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):
        pass

    def begin(self, code, mime, size, name=None):
        self.send_response(code)
        self.send_header("Content-Type", mime)
        self.send_header("Content-Length", str(size))
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Referrer-Policy", "no-referrer")
        self.send_header("Content-Security-Policy", "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src blob:; connect-src 'self'; frame-ancestors 'none'")
        if name:
            self.send_header("Content-Disposition", f'attachment; filename="{name}"')
        self.end_headers()

    def reply(self, data, code=200, mime="application/json"):
        if not isinstance(data, bytes):
            data = json.dumps(data).encode()
        self.begin(code, mime, len(data))
        self.wfile.write(data)

    def do_GET(self):
        if self.path != "/":
            return self.send_error(404)
        self.reply((ROOT / "gallery.html").read_bytes(), mime="text/html; charset=utf-8")

    def do_POST(self):
        token = self.headers.get("Authorization", "")
        try:
            n = int(self.headers.get("Content-Length", "0"))
            if not 0 < n < 2048:
                raise ValueError("请求长度无效")
            # Consume the bounded body before returning 403. Otherwise Windows may reset the socket.
            self.connection.settimeout(10)
            body = self.rfile.read(n)
            if self.path != "/api" or not secrets.compare_digest(token.encode(), self.server.auth):
                return self.reply({"error": "访问码已失效，请重新打开终端中的地址"}, 403)
            req = json.loads(body)
            if not isinstance(req, dict):
                raise ValueError("请求格式无效")
            if req.get("op") == "status":
                result = {"lan": self.server.lan, "demo": self.server.demo}
                if self.client_address[0] == self.server.server_address[0]:
                    result["qr"] = getattr(self.server, "qr", None)
            else:
                result = self.server.library.action(req)
        except (ValueError, OSError, ProtocolError) as e:
            logging.warning("%s", e)
            return self.reply({"error": str(e)}, 400)
        if isinstance(result, tuple):
            path, name = result
            with path.open("rb") as f:
                self.begin(200, "application/octet-stream", path.stat().st_size, name)
                shutil.copyfileobj(f, self.wfile)
        elif isinstance(result, bytes):
            self.reply(result, mime="image/jpeg")
        else:
            self.reply(result)


def private_ip(text):
    ip = ipaddress.IPv4Address(text)
    if not any(ip in ipaddress.ip_network(net) for net in
               ("192.168.0.0/16", "10.0.0.0/8", "172.16.0.0/12", "169.254.0.0/16", "127.0.0.1/32")):
        raise argparse.ArgumentTypeError("请输入局域网 IPv4 地址")
    return str(ip)


def make_qr(url):
    """Optional offline QR using the npm module bundled with some Node installs."""
    node = shutil.which("node")
    if not node:
        return None
    script = """
const path = require('path');
const QR = require(path.join(path.dirname(process.execPath),
  'node_modules/npm/node_modules/qrcode-terminal/vendor/QRCode'));
const q = new QR(-1, 1);
q.addData(require('fs').readFileSync(0,'utf8'));
q.make();
console.log(JSON.stringify(q.modules));
"""
    try:
        result = subprocess.run([node, "-e", script], input=url.encode(), capture_output=True,
                                check=True, timeout=4)
        return json.loads(result.stdout)
    except (OSError, subprocess.SubprocessError, ValueError):
        return None


def main():
    parser = argparse.ArgumentParser(description="ZLink 相机快传")
    parser.add_argument("--camera", type=private_ip, default="192.168.1.1")
    parser.add_argument("--listen", type=private_ip, default="127.0.0.1")
    parser.add_argument("--port", type=int, default=0)
    parser.add_argument("--demo", action="store_true")
    parser.add_argument("--open", action="store_true")
    parser.add_argument("--debug", action="store_true")
    parser.add_argument("--wizard", action="store_true")
    args = parser.parse_args()
    if args.wizard:
        choice = input("1  本机传图    2  手机局域网中转    3  模拟演示\n请选择 [1] ").strip()
        args.demo = choice == "3"
        if not args.demo:
            args.camera = private_ip(input("相机 IP [192.168.1.1] ").strip() or args.camera)
        if choice == "2":
            print("仅限可信家庭网络。知道完整链接的人可以读取相机照片。")
            args.listen = private_ip(input("电脑在家庭网络中的 IPv4 地址 ").strip())
    logging.basicConfig(level=logging.DEBUG if args.debug else logging.WARNING)
    mock = None
    guid_file = ROOT / ".device"
    if not guid_file.exists():
        guid_file.write_bytes(secrets.token_bytes(16))
    guid = guid_file.read_bytes()
    if len(guid) != 16:
        parser.error(".device 内容异常")
    if args.demo:
        from simulator import start
        mock = start()
        cam = Camera("127.0.0.1", guid, mock.server_address[1])
    else:
        cam = Camera(args.camera, guid)
    lib = Library(cam, ROOT / ("DemoPhotos" if args.demo else "Photos"))
    with ThreadingHTTPServer((args.listen, args.port), Handler) as srv:
        srv.library = lib
        srv.demo = args.demo
        srv.lan = args.listen != "127.0.0.1"
        token = secrets.token_urlsafe(16)
        srv.auth = ("Bearer " + token).encode()
        url = f"http://{args.listen}:{srv.server_port}/#{token}"
        print("模拟相机" if args.demo else "相机地址 " + args.camera)
        print("电脑保存目录", lib.folder)
        if srv.lan:
            srv.qr = make_qr(url)
            print("已启用局域网 HTTP 中转，仅在可信网络使用，不要转发链接。")
        print("浏览器打开", url, "\n按 Ctrl+C 结束服务", flush=True)
        if args.open:
            webbrowser.open(url)
        try:
            srv.serve_forever()
        except KeyboardInterrupt:
            pass
        finally:
            with lib.lock:
                cam.close()
            if mock:
                mock.shutdown()
                mock.server_close()


if __name__ == "__main__":
    main()
