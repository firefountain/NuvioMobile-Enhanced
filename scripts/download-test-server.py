#!/usr/bin/env python3
"""Controlled HTTP server for download tests (fork: firefountain). Standard library only.

Serves deterministic bytes so any client's result can be verified with a checksum.

  GET /file/<size>              <size> bytes; byte i == (i * 31 + 7) % 251
  GET /sha256/<size>            hex SHA-256 of /file/<size>
  GET /health                   "ok"

Query options for /file (combine freely):
  noranges=1        ignore Range, no Accept-Ranges, no validators (non-resumable server)
  etag=<v>          strong ETag "<v>" (default: derived from size); weak=1 makes it W/"<v>"
  noetag=1          no ETag (Last-Modified only, unless nolm=1)
  nolm=1            no Last-Modified
  changing=1        ETag/Last-Modified change on every request (resource replaced each time)
  rate=<bytes/s>    throttle the body
  drop_after=<n>    close the connection abruptly after n body bytes (first `drops` requests)
  drops=<k>         how many requests drop (default 1); counted per URL
  fail=<k>          first k requests for this URL answer 503 (Retry-After: 1)
  status=<code>     always answer with this status (e.g. 403, 404, 410)

Ranges: "bytes=a-" and "bytes=a-b". If-Range is honoured (strong ETag or Last-Modified); a
mismatch returns the full 200 body. A start beyond the end returns 416 with "bytes */size".
"""

import argparse
import hashlib
import threading
import time
from email.utils import formatdate
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

PATTERN = bytes((i * 31 + 7) % 251 for i in range(251 * 64))  # one period-aligned block
LOCK = threading.Lock()
COUNTERS = {}
FIXED_LAST_MODIFIED = formatdate(1_700_000_000, usegmt=True)


def body_slice(start, end):
    """Bytes [start, end] of the deterministic stream."""
    out = bytearray()
    pos = start
    while pos <= end:
        offset = pos % len(PATTERN)
        take = min(len(PATTERN) - offset, end - pos + 1)
        out += PATTERN[offset:offset + take]
        pos += take
    return bytes(out)


def sha256_of(size):
    digest = hashlib.sha256()
    pos = 0
    chunk = 4 * 1024 * 1024
    while pos < size:
        end = min(size, pos + chunk) - 1
        digest.update(body_slice(pos, end))
        pos = end + 1
    return digest.hexdigest()


def bump(key):
    with LOCK:
        COUNTERS[key] = COUNTERS.get(key, 0) + 1
        return COUNTERS[key]


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = "NuvioDownloadTestServer/1"

    def log_message(self, fmt, *args):
        if self.server.verbose:
            super().log_message(fmt, *args)

    def send_plain(self, status, text, extra=None):
        data = text.encode()
        self.send_response(status)
        self.send_header("Content-Type", "text/plain")
        self.send_header("Content-Length", str(len(data)))
        for key, value in (extra or {}).items():
            self.send_header(key, value)
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(data)

    def do_HEAD(self):
        self.do_GET()

    def do_GET(self):
        url = urlparse(self.path)
        parts = url.path.strip("/").split("/")
        query = {k: v[-1] for k, v in parse_qs(url.query).items()}
        if parts == ["health"]:
            return self.send_plain(200, "ok")
        if len(parts) == 2 and parts[0] == "sha256":
            return self.send_plain(200, sha256_of(int(parts[1])))
        if len(parts) != 2 or parts[0] != "file":
            return self.send_plain(404, "not found")
        size = int(parts[1])
        count = bump(self.path)

        if "status" in query:
            return self.send_plain(int(query["status"]), "forced status")
        if count <= int(query.get("fail", "0")):
            return self.send_plain(503, "temporarily unavailable", {"Retry-After": "1"})

        no_ranges = query.get("noranges") == "1"
        version = f"{count}" if query.get("changing") == "1" else query.get("etag", f"v1-{size}")
        etag = None
        if not no_ranges and query.get("noetag") != "1":
            etag = f'W/"{version}"' if query.get("weak") == "1" else f'"{version}"'
        last_modified = None
        if not no_ranges and query.get("nolm") != "1":
            last_modified = (
                formatdate(1_700_000_000 + count, usegmt=True) if query.get("changing") == "1" else FIXED_LAST_MODIFIED
            )

        start, end, status = 0, size - 1, 200
        range_header = self.headers.get("Range")
        if range_header and not no_ranges and range_header.startswith("bytes="):
            if_range = self.headers.get("If-Range")
            range_valid = if_range is None or if_range in (etag, last_modified)
            if if_range is not None and if_range.startswith("W/"):
                range_valid = False  # weak validators are not allowed in If-Range
            if range_valid:
                spec = range_header[len("bytes="):].split(",")[0].strip()
                first, _, last = spec.partition("-")
                req_start = int(first) if first else 0
                req_end = int(last) if last else size - 1
                if req_start >= size:
                    return self.send_plain(416, "range not satisfiable", {"Content-Range": f"bytes */{size}"})
                start, end, status = req_start, min(req_end, size - 1), 206

        length = end - start + 1
        self.send_response(status)
        self.send_header("Content-Type", "application/octet-stream")
        self.send_header("Content-Length", str(length))
        if not no_ranges:
            self.send_header("Accept-Ranges", "bytes")
        if etag:
            self.send_header("ETag", etag)
        if last_modified:
            self.send_header("Last-Modified", last_modified)
        if status == 206:
            self.send_header("Content-Range", f"bytes {start}-{end}/{size}")
        self.end_headers()
        if self.command == "HEAD":
            return

        drop_after = int(query["drop_after"]) if "drop_after" in query else None
        if drop_after is not None and count > int(query.get("drops", "1")):
            drop_after = None
        rate = float(query["rate"]) if "rate" in query else None
        sent = 0
        chunk = 256 * 1024 if rate is None else max(1024, int(rate / 20))
        began = time.monotonic()
        pos = start
        try:
            while pos <= end:
                take = min(chunk, end - pos + 1)
                if drop_after is not None and sent + take > drop_after:
                    take = drop_after - sent
                    if take > 0:
                        self.wfile.write(body_slice(pos, pos + take - 1))
                    self.wfile.flush()
                    self.close_connection = True
                    self.connection.shutdown(2)  # abrupt: client sees a lost connection
                    return
                self.wfile.write(body_slice(pos, pos + take - 1))
                pos += take
                sent += take
                if rate:
                    ahead = sent / rate - (time.monotonic() - began)
                    if ahead > 0:
                        time.sleep(ahead)
        except (BrokenPipeError, ConnectionResetError):
            pass


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=18080)
    parser.add_argument("--verbose", action="store_true")
    args = parser.parse_args()
    server = ThreadingHTTPServer((args.host, args.port), Handler)
    server.verbose = args.verbose
    server.daemon_threads = True
    print(f"download test server on http://{args.host}:{args.port}", flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
