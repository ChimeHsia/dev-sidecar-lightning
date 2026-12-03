"""Check the packaged Android aria2 provider, RPC, and verified HTTPS on a device."""
import argparse
from datetime import datetime, timedelta, timezone
import hashlib
import http.server
import json
from pathlib import Path
import secrets
import shlex
import ssl
import subprocess
import tempfile
import threading
import time
import urllib.request
import zipfile

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import rsa
from cryptography.x509.oid import NameOID


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk", type=Path, required=True)
    parser.add_argument("--adb", default="adb")
    args = parser.parse_args()

    def adb(*arguments, check=True):
        return subprocess.run([args.adb, *arguments], check=check, capture_output=True,
                              text=True, timeout=45)

    def shell(*arguments, check=True):
        return adb("shell", shlex.join(arguments), check=check)

    def certificate(name):
        key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
        subject = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, name)])
        now = datetime.now(timezone.utc)
        cert = (x509.CertificateBuilder().subject_name(subject).issuer_name(subject)
                .public_key(key.public_key()).serial_number(x509.random_serial_number())
                .not_valid_before(now - timedelta(days=1)).not_valid_after(now + timedelta(days=1))
                .add_extension(x509.BasicConstraints(ca=True, path_length=None), critical=True)
                .add_extension(x509.SubjectAlternativeName([x509.DNSName("localhost")]), critical=False)
                .sign(key, hashes.SHA256()))
        return key, cert.public_bytes(serialization.Encoding.PEM)

    payload = b"Android aria2 OpenSSL provider HTTPS regression\n" * 4096

    class Handler(http.server.BaseHTTPRequestHandler):
        def log_message(self, *arguments):
            pass

        def do_GET(self):
            self.send_response(200)
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)

    remote = "/data/local/tmp/aria2-openssl-" + secrets.token_hex(6)
    process = None
    local_rpc = None
    server = None
    created = []
    with tempfile.TemporaryDirectory(prefix="aria2-openssl-") as directory:
        root = Path(directory)
        with zipfile.ZipFile(args.apk) as apk:
            for name, entry in [("aria2c", "libaria2c.so"), ("libcrypto_legacy.so", "libcrypto_legacy.so")]:
                (root / name).write_bytes(apk.read("lib/arm64-v8a/" + entry))
        key, cert = certificate("localhost")
        (root / "ca.pem").write_bytes(cert)
        (root / "wrong.pem").write_bytes(certificate("unrelated")[1])
        key_path = root / "key.pem"
        key_path.write_bytes(key.private_bytes(serialization.Encoding.PEM,
                             serialization.PrivateFormat.PKCS8, serialization.NoEncryption()))
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        context.load_cert_chain(root / "ca.pem", key_path)
        server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        server.socket = context.wrap_socket(server.socket, server_side=True)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        https_port = server.server_port
        try:
            shell("mkdir", remote)
            for name in ("aria2c", "libcrypto_legacy.so", "ca.pem", "wrong.pem"):
                adb("push", str(root / name), remote + "/" + name)
                created.append(remote + "/" + name)
            shell("ln", "-s", remote + "/libcrypto_legacy.so", remote + "/legacy.so")
            created.append(remote + "/legacy.so")
            shell("chmod", "755", remote + "/aria2c")
            command = ["env", "OPENSSL_MODULES=" + remote, remote + "/aria2c", "--no-conf=true"]
            version = shell(*command, "--version").stdout
            assert "OpenSSL/3.0.0" in version, version
            adb("reverse", f"tcp:{https_port}", f"tcp:{https_port}")
            common = command + ["--enable-color=false", "--console-log-level=warn", "--summary-interval=0",
                                "--all-proxy=", "--no-proxy=*", "--check-certificate=true",
                                "--dir=" + remote, "--file-allocation=none", "--max-tries=1"]
            created.extend([remote + "/verified.bin", remote + "/verified.bin.aria2",
                            remote + "/rejected.bin", remote + "/rejected.bin.aria2"])
            shell(*common, "--ca-certificate=" + remote + "/ca.pem", "--out=verified.bin",
                  f"https://localhost:{https_port}/payload")
            digest = hashlib.sha256(payload).hexdigest()
            assert shell("sha256sum", remote + "/verified.bin").stdout.split()[0] == digest
            rejected = shell(*common, "--ca-certificate=" + remote + "/wrong.pem", "--out=rejected.bin",
                             f"https://localhost:{https_port}/payload", check=False)
            assert rejected.returncode != 0 and "certificate" in rejected.stdout.lower(), rejected
            rpc_port = 16873
            secret = secrets.token_hex(16)
            local_rpc = adb("forward", "tcp:0", f"tcp:{rpc_port}").stdout.strip()
            process = subprocess.Popen([args.adb, "shell", shlex.join(command + ["--enable-rpc=true",
                "--rpc-listen-all=false", f"--rpc-listen-port={rpc_port}", "--rpc-secret=" + secret,
                "--enable-dht=false", "--enable-dht6=false", "--disable-ipv6=true", "--summary-interval=0"])],
                stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))

            def rpc(method):
                body = json.dumps({"jsonrpc": "2.0", "id": "check", "method": "aria2." + method,
                                   "params": ["token:" + secret]}).encode()
                request = urllib.request.Request(f"http://127.0.0.1:{local_rpc}/jsonrpc", body,
                                                 {"Content-Type": "application/json"})
                with opener.open(request, timeout=2) as response:
                    return json.load(response)["result"]

            deadline = time.monotonic() + 10
            while True:
                try:
                    result = rpc("getVersion")
                    break
                except OSError:
                    if time.monotonic() >= deadline:
                        raise
                    time.sleep(0.1)
            rpc("shutdown")
            process.wait(timeout=10)
            print(json.dumps({"version": result, "verifiedHttpsSha256": digest,
                              "untrustedCertificateRejected": True, "rpcStartup": True}))
        finally:
            if process is not None and process.poll() is None:
                process.terminate()
                process.wait(timeout=5)
            if local_rpc:
                adb("forward", "--remove", "tcp:" + local_rpc, check=False)
            adb("reverse", "--remove", f"tcp:{https_port}", check=False)
            if created:
                shell("rm", "-f", *created, check=False)
            shell("rmdir", remote, check=False)
            server.shutdown()
            server.server_close()


if __name__ == "__main__":
    main()
