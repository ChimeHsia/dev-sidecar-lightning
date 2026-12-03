"""Enforce the pinned aria2 binary and the user's 10 MB APK growth ceiling."""
import argparse
import hashlib
import json
from pathlib import Path
import struct
import zipfile


def verify(apk_path):
    pin = json.loads(Path(__file__).with_name("aria2.lock.json").read_text())
    size = apk_path.stat().st_size
    growth = size - pin["baselineApkBytes"]
    if growth > pin["maximumGrowthBytes"]:
        raise ValueError(f"APK grew by {growth} bytes, exceeding 10,000,000 bytes")
    with zipfile.ZipFile(apk_path) as apk:
        name = "lib/arm64-v8a/libaria2c.so"
        binary = apk.read(name)
        if hashlib.sha256(binary).hexdigest() != pin["sha256"]:
            raise ValueError("Packaged aria2 is not the pinned upstream executable")
        if binary[:4] != b"\x7fELF" or struct.unpack_from("<H", binary, 18)[0] != 183:
            raise ValueError("Expected AArch64 ELF")
        provider = apk.read("lib/arm64-v8a/libcrypto_legacy.so")
        provider_pin = pin["opensslProvider"]
        if hashlib.sha256(provider).hexdigest() != provider_pin["sha256"]:
            raise ValueError("Packaged OpenSSL legacy provider does not match its pin")
        if provider[:4] != b"\x7fELF" or struct.unpack_from("<H", provider, 18)[0] != 183:
            raise ValueError("Expected AArch64 OpenSSL provider")
        provider_offset = struct.unpack_from("<Q", provider, 32)[0]
        provider_entry_size, provider_count = struct.unpack_from("<HH", provider, 54)
        for index in range(provider_count):
            entry = provider_offset + index * provider_entry_size
            if struct.unpack_from("<I", provider, entry)[0] == 1:
                if struct.unpack_from("<Q", provider, entry + 48)[0] < 16384:
                    raise ValueError("OpenSSL provider LOAD segment is not 16 KiB aligned")
        offset = struct.unpack_from("<Q", binary, 32)[0]
        entry_size, count = struct.unpack_from("<HH", binary, 54)
        for i in range(count):
            entry = offset + i * entry_size
            if struct.unpack_from("<I", binary, entry)[0] == 1:
                align = struct.unpack_from("<Q", binary, entry + 48)[0]
                if align < 16384:
                    raise ValueError("aria2 LOAD segment is not 16 KiB aligned")
        for path in ("assets/licenses/aria2/COPYING", "assets/licenses/aria2/SOURCE.txt",
                     "assets/licenses/aria2/OPENSSL-LICENSE.txt", "lib/arm64-v8a/libgojni.so"):
            if path not in apk.namelist():
                raise ValueError(f"Missing {path}")
        return {"apkBytes": size, "baselineBytes": pin["baselineApkBytes"], "growthBytes": growth,
                "maximumGrowthBytes": pin["maximumGrowthBytes"], "aria2Bytes": len(binary),
                "aria2CompressedBytes": apk.getinfo(name).compress_size,
                "opensslProviderBytes": len(provider), "elf16KiBAligned": True}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk", type=Path, required=True)
    print(json.dumps(verify(parser.parse_args().apk)))
