"""Verify that the browser packages the upstream Go core and no Kotlin/Node core."""
import argparse
import json
from pathlib import Path
import zipfile


def verify(path):
    with zipfile.ZipFile(path) as apk:
        entries = apk.namelist()
        forbidden = [name for name in entries if any(token in name.lower() for token in
            ("nodejs-project", "node-libs.zip", "libnode", "libuv.so", "node_modules/", "conscrypt"))]
        if forbidden:
            raise ValueError(f"Previous runtime remains in APK: {forbidden[:10]}")
        required = ["lib/arm64-v8a/libgojni.so", "assets/native/default-config.json",
                    "assets/dsha_ca.crt", "assets/dsha_ca.key.pem",
                    "assets/licenses/ds-core-go/LICENSE", "assets/licenses/ds-core-go/SOURCE.txt"]
        for name in required:
            if name not in entries:
                raise ValueError(f"Missing Go runtime asset: {name}")
        needles = {b"Lds/core/mobile/Mobile;", b"Lacr/browser/lightning/accel/GoCoreRuntime;",
                   b"Lacr/browser/lightning/accel/NativeProxyService;"}
        found = set()
        for name in entries:
            if name.startswith("classes") and name.endswith(".dex"):
                data = apk.read(name)
                if b"Lcom/dsha/sidecar/net/runtime/NativeRuntime;" in data:
                    raise ValueError("Paused Kotlin network runtime remains in APK")
                found.update(needle for needle in needles if needle in data)
        if found != needles:
            raise ValueError("Go bridge/runtime/service missing from DEX")
        return {"apk": str(path), "bytes": path.stat().st_size, "runtime": "upstream-go",
                "abi": "arm64-v8a", "nodeEntries": 0, "kotlinNetworkCore": False}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk", type=Path, required=True)
    args = parser.parse_args()
    print(json.dumps(verify(args.apk), ensure_ascii=False))
