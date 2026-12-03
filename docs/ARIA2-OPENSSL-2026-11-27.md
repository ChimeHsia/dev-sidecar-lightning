# aria2 OpenSSL provider repair

The pinned Android aria2 1.37.0 executable statically includes OpenSSL 3.0.0,
but loads its legacy provider dynamically. The upstream release omits that
module and embeds `/mnt/libs/arm64-v8a/lib/ossl-modules` as the search directory.
On the connected Android 16 device, even `aria2c --no-conf=true --version`
exited with code 1 and `OSSL_PROVIDER_load 'legacy' failed`.

The browser now packages the legacy provider built from the exact OpenSSL
revision already used by upstream. It is statically linked with its matching
libcrypto, has 16 KiB ELF segment alignment and needs only Android system
libraries. The original aria2 executable stays pinned and unmodified.

Android extracts `libcrypto_legacy.so` into `nativeLibraryDir`. The browser
creates an app-private `openssl-modules/legacy.so` symlink to this installed
library and sets `OPENSSL_MODULES` only on the aria2 child process. This keeps
executable mappings in Android's installed native-library directory.

## Build

Use Android NDK 30.0.16248370, GNU Make, and Perl with its standard modules
(including IPC::Cmd, ExtUtils::MakeMaker, Pod::Usage and Text::Template).
OpenSSL includes its own fallback copy of Text::Template. Git for Windows
ships a reduced Perl installation; use a complete MSYS Perl or supply its
missing modules through `PERL5LIB`.

```bash
export ANDROID_NDK_HOME=/path/to/android/ndk/30.0.16248370
bash scripts/build-aria2-openssl.sh
```

The source download uses the proxy environment variables. The build verifies
the source archive SHA-256; the Gradle pre-build task verifies the stripped
provider and aria2 against `scripts/aria2.lock.json`. Generated sources and
libraries remain ignored. Apache-2.0 license text ships with the APK.

## Device verification

With an ADB device and Python `cryptography` installed:

```bash
python scripts/verify-download-apk.py --apk /path/to/browser.apk
python scripts/test-aria2-openssl-device.py --apk /path/to/browser.apk
```

The device regression extracts both binaries from the APK into a unique ADB
test directory. It checks OpenSSL 3.0.0 startup, authenticated JSON-RPC startup,
HTTPS payload SHA-256, and rejection of a server whose certificate is not
trusted by the configured CA. It removes the temporary files and ADB mappings.
This tests the Android binaries rather than the unrelated Windows aria2 build.

On 2026-11-27, the connected arm64 Android 16 device passed binary startup,
authenticated RPC, verified HTTPS download and rejection of an untrusted
certificate. The browser release build, five download JVM tests, Go APK
verification and download APK verification also passed. The provider occupies
3,345,208 bytes before compression and 1,333,812 bytes in the APK. ADB disconnected
before the final APK installation, so application-level acceptance is pending.
