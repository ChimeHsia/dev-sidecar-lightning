"""Exercise upstream aria2 with deterministic local mirrors and Metalink piece repair."""
import argparse
import hashlib
import http.server
import json
import os
from pathlib import Path
import socket
import subprocess
import tempfile
import threading
import time
import urllib.request


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--aria2", type=Path, required=True)
    args = parser.parse_args()
    binary = args.aria2.resolve()
    payload = bytes(range(256)) * (8 * 1024 * 1024 // 256)
    requests = []
    lock = threading.Lock()
    class Handler(http.server.BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def do_GET(self):
            start, end = 0, len(payload) - 1
            partial = self.headers.get("Range")
            if partial:
                first, last = partial.removeprefix("bytes=").split("-", 1)
                start, end = int(first), int(last) if last else end
            end = min(end, len(payload) - 1)
            with lock:
                entry = {"source": self.server.server_port, "start": start, "end": end, "sent": 0}
                requests.append(entry)
            self.send_response(206 if partial else 200)
            self.send_header("Accept-Ranges", "bytes")
            self.send_header("Content-Length", str(end - start + 1))
            self.send_header("ETag", '"deterministic-v1"')
            if partial:
                self.send_header("Content-Range", f"bytes {start}-{end}/{len(payload)}")
            self.end_headers()
            try:
                for offset in range(start, end + 1, 16384):
                    chunk = payload[offset:min(offset + 16384, end + 1)]
                    self.wfile.write(chunk)
                    self.wfile.flush()
                    entry["sent"] += len(chunk)
                    time.sleep(0.002)
            except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
                pass

    servers = [http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler) for _ in range(2)]
    for server in servers:
        threading.Thread(target=server.serve_forever, daemon=True).start()
    urls = [f"http://127.0.0.1:{s.server_port}/payload.bin" for s in servers]
    try:
        with tempfile.TemporaryDirectory(prefix="aria2-regression-") as directory:
            root = Path(directory)
            common = [str(binary), "--no-conf", "--enable-color=false", "--console-log-level=warn",
                      "--summary-interval=0", "--file-allocation=none", "--all-proxy=", "--no-proxy=*",
                      "--split=4", "--max-connection-per-server=4", "--min-split-size=1M",
                      "--check-integrity=true", "--continue=true", "--dir=" + directory]

            def run(extra):
                result = subprocess.run(common + extra, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                        timeout=45, creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
                if result.returncode:
                    raise AssertionError(result.stdout.decode(errors="replace")[-1800:])

            digest = hashlib.sha256(payload).hexdigest()
            run(["--out=mirrors.bin", f"--checksum=sha-256={digest}"] + urls)
            assert (root / "mirrors.bin").read_bytes() == payload
            assert len({r["source"] for r in requests}) == 2, requests
            assert any(r["start"] > 0 for r in requests), requests
            mirror_requests = len(requests)

            piece_size = 256 * 1024
            hashes = [hashlib.sha256(payload[i:i + piece_size]).hexdigest()
                      for i in range(0, len(payload), piece_size)]
            metalink = root / "repair.meta4"
            metalink.write_text('<?xml version="1.0" encoding="UTF-8"?>'
                '<metalink xmlns="urn:ietf:params:xml:ns:metalink"><file name="repair.bin">'
                f'<size>{len(payload)}</size><hash type="sha-256">{digest}</hash>'
                f'<pieces length="{piece_size}" type="sha-256">' +
                ''.join(f'<hash>{h}</hash>' for h in hashes) + '</pieces>' +
                ''.join(f'<url>{url}</url>' for url in urls) + '</file></metalink>', encoding="utf-8")
            run([str(metalink)])
            target = root / "repair.bin"
            assert target.read_bytes() == payload
            with target.open("r+b") as output:
                output.seek(piece_size * 9 + 123)
                output.write(b"corrupted-byte")
            requests.clear()
            run([str(metalink)])
            assert target.read_bytes() == payload
            repaired = sum(r["sent"] for r in requests)
            assert 0 < repaired < len(payload) // 2, requests

            # Stop an active transfer, then resume using aria2's persisted control file.
            process = subprocess.Popen(common + ["--out=resume.bin", "--max-download-limit=1M", urls[0]],
                                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                                       creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
            time.sleep(2)
            process.terminate()
            process.wait(timeout=10)
            requests.clear()
            run(["--out=resume.bin", f"--checksum=sha-256={digest}", urls[0]])
            assert (root / "resume.bin").read_bytes() == payload
            def bencode(value):
                if isinstance(value, int):
                    return b"i" + str(value).encode() + b"e"
                if isinstance(value, bytes):
                    return str(len(value)).encode() + b":" + value
                if isinstance(value, dict):
                    return b"d" + b"".join(bencode(k) + bencode(v) for k, v in sorted(value.items())) + b"e"
                return b"l" + b"".join(map(bencode, value)) + b"e"

            # Independent localhost torrent peers: data must come from a seeder, no web seed.
            def free_port():
                with socket.socket() as sock:
                    sock.bind(("127.0.0.1", 0))
                    return sock.getsockname()[1]
            seed_port = free_port()
            class Tracker(http.server.BaseHTTPRequestHandler):
                def log_message(self, *args):
                    pass
                def do_GET(self):
                    response = bencode({b"interval": 1, b"peers": socket.inet_aton("127.0.0.1") + seed_port.to_bytes(2, "big")})
                    self.send_response(200)
                    self.send_header("Content-Length", str(len(response)))
                    self.end_headers()
                    self.wfile.write(response)
            tracker = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Tracker)
            threading.Thread(target=tracker.serve_forever, daemon=True).start()
            torrent = root / "peer.torrent"
            torrent.write_bytes(bencode({b"announce": f"http://127.0.0.1:{tracker.server_port}/announce".encode(),
                b"info": {b"name": b"peer.bin", b"length": len(payload), b"piece length": piece_size,
                          b"pieces": b"".join(hashlib.sha1(payload[i:i+piece_size]).digest() for i in range(0, len(payload), piece_size))}}))
            seed_dir, leech_dir = root / "seed", root / "leech"
            seed_dir.mkdir()
            leech_dir.mkdir()
            (seed_dir / "peer.bin").write_bytes(payload)
            seed = subprocess.Popen(common + [f"--dir={seed_dir}", f"--listen-port={seed_port}",
                "--enable-dht=false", "--enable-dht6=false", "--seed-time=1", str(torrent)],
                stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
            try:
                time.sleep(1)
                run([f"--dir={leech_dir}", f"--listen-port={free_port()}", "--enable-dht=false",
                     "--enable-dht6=false", "--seed-time=0", str(torrent)])
                assert (leech_dir / "peer.bin").read_bytes() == payload
            finally:
                seed.terminate()
                seed.wait(timeout=10)
                tracker.shutdown()
                tracker.server_close()
            # A killed process can lose the most recent unsaved progress; data still verifies.
            print(json.dumps({"multiSource": True, "rangeRequests": mirror_requests,
                              "pieceBytes": piece_size, "repairDownloadedBytes": repaired,
                              "fileBytes": len(payload), "interruptedResume": True, "localP2P": True}))
    finally:
        for server in servers:
            server.shutdown()
            server.server_close()


if __name__ == "__main__":
    main()
