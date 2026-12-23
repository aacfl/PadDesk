#!/usr/bin/env python3
"""PadDesk 本地项目导航页服务（只读）。

访问:
  http://<本机IP>:8770/                  导航页
  http://<本机IP>:8770/file/<相对路径>    打开 /home/cfl/pad 下的项目文件
"""
import os
import sys
import mimetypes
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import unquote, urlparse

BASE_DIR = os.environ.get("PADDESK_PORTAL_ROOT", "/home/cfl/pad")
PORTAL_DIR = os.path.dirname(os.path.abspath(__file__))
PORT = int(os.environ.get("PADDESK_PORTAL_PORT", "8770"))
HOST = os.environ.get("PADDESK_PORTAL_HOST", "0.0.0.0")
BLOCKED_PARTS = {".git", ".gradle", "build-manual", "__pycache__"}

TEXT_TYPES = {
    ".md": "text/plain; charset=utf-8",
    ".txt": "text/plain; charset=utf-8",
    ".json": "application/json; charset=utf-8",
    ".py": "text/plain; charset=utf-8",
    ".sh": "text/plain; charset=utf-8",
    ".js": "text/plain; charset=utf-8",
    ".css": "text/plain; charset=utf-8",
    ".html": "text/html; charset=utf-8",
    ".htm": "text/html; charset=utf-8",
    ".png": "image/png",
    ".jpg": "image/jpeg",
    ".jpeg": "image/jpeg",
    ".svg": "image/svg+xml",
    ".apk": "application/vnd.android.package-archive",
}


class Handler(BaseHTTPRequestHandler):
    server_version = "PadDeskPortal/1.0"

    def log_message(self, fmt, *args):
        sys.stderr.write("%s - %s\n" % (self.address_string(), fmt % args))

    def _send(self, code, body=b"", content_type="text/plain; charset=utf-8", head=False):
        self.send_response(code)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        if not head:
            self.wfile.write(body)

    def _serve_file(self, rel, head=False):
        rel = unquote(rel).lstrip("/")
        full = os.path.realpath(os.path.join(BASE_DIR, rel))
        base = os.path.realpath(BASE_DIR)
        if not (full == base or full.startswith(base + os.sep)):
            self._send(403, "禁止访问".encode("utf-8"), head=head)
            return
        parts = set(os.path.relpath(full, base).split(os.sep))
        if parts & BLOCKED_PARTS:
            self._send(403, "禁止访问".encode("utf-8"), head=head)
            return
        if not os.path.isfile(full):
            self._send(404, ("文件不存在: " + rel).encode("utf-8"), head=head)
            return
        ext = os.path.splitext(full)[1].lower()
        ctype = TEXT_TYPES.get(ext) or mimetypes.guess_type(full)[0] or "application/octet-stream"
        with open(full, "rb") as f:
            data = f.read()
        self._send(200, data, ctype, head=head)

    def do_GET(self):
        self._handle(head=False)

    def do_HEAD(self):
        self._handle(head=True)

    def _handle(self, head=False):
        path = urlparse(self.path).path
        if path in ("/", "/index.html"):
            with open(os.path.join(PORTAL_DIR, "index.html"), "rb") as f:
                self._send(200, f.read(), "text/html; charset=utf-8", head=head)
            return
        if path == "/healthz":
            self._send(200, b"ok", head=head)
            return
        if path.startswith("/file/"):
            self._serve_file(path[len("/file/"):], head=head)
            return
        self._send(404, "未找到页面".encode("utf-8"), head=head)


def main():
    server = ThreadingHTTPServer((HOST, PORT), Handler)
    print(f"PadDesk portal: http://{HOST}:{PORT}/  root={BASE_DIR}", flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
