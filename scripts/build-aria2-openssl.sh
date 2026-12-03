#!/usr/bin/env bash
set -euo pipefail

root=$(cd "$(dirname "$0")/.." && pwd)
ndk=${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}
if [[ -z "$ndk" ]]; then
    echo 'Set ANDROID_NDK_HOME to Android NDK 30.0.16248370.' >&2
    exit 1
fi
case "$(uname -s)" in
    MINGW*|MSYS*) host=windows-x86_64; ndk=$(cygpath -u "$ndk") ;;
    Linux*) host=linux-x86_64 ;;
    Darwin*) host=darwin-x86_64 ;;
    *) echo 'Unsupported build host.' >&2; exit 1 ;;
esac
toolchain="$ndk/toolchains/llvm/prebuilt/$host/bin"
if ! grep -q 'Pkg.Revision = 30.0.16248370' "$ndk/source.properties"; then
    echo 'Use the pinned Android NDK 30.0.16248370.' >&2
    exit 1
fi
export PATH="$toolchain:$PATH"
export ANDROID_NDK_ROOT="$ndk"
export SOURCE_DATE_EPOCH=1631015192
workspace="$root/port/.run/aria2/openssl-provider"
mkdir -p "$workspace"
archive="$workspace/source.tar.gz"
revision=89cd17a031e022211684eb7eb41190cf1910f9fa
if [[ ! -f "$archive" ]]; then
    curl --fail --location --retry 2 --output "$archive.part" \
        "https://api.github.com/repos/openssl/openssl/tarball/$revision"
    mv "$archive.part" "$archive"
fi
echo '38a784fdc6a2b53b87ab6717fd2df35f3fa11bbfa11b09add0ba9c6c5e86fcd9  source.tar.gz' \
    | (cd "$workspace" && sha256sum -c -)
source="$workspace/source"
if [[ ! -f "$source/Configure" ]]; then
    mkdir -p "$source"
    tar -xzf "$archive" --strip-components=1 -C "$source"
fi
cd "$source"
perl Configure android-arm64 no-shared no-tests -D__ANDROID_API__=21 \
    --prefix=/aria2-openssl -fPIC "-ffile-prefix-map=$source=/openssl" \
    -Wl,-z,max-page-size=16384
"${MAKE:-make}" -j"${JOBS:-4}" build_generated
"${MAKE:-make}" -j"${JOBS:-4}" providers/legacy.so
output="$root/lightning-browser/download-engine/jniLibs/arm64-v8a/libcrypto_legacy.so"
mkdir -p "$(dirname "$output")"
llvm-strip --strip-all -o "$output" providers/legacy.so
cp LICENSE.txt "$root/lightning-browser/app/src/main/assets/licenses/aria2/OPENSSL-LICENSE.txt"
echo "256d34586472bcbcf712fef9cd6bd7f500d681fb2042c386f51dad59a4b3807b  $output" | sha256sum -c -
