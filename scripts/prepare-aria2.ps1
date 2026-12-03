param([string]$StripExe)
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
$pin = Get-Content (Join-Path $PSScriptRoot 'aria2.lock.json') -Raw | ConvertFrom-Json
$output = Join-Path $root 'lightning-browser/download-engine/jniLibs/arm64-v8a/libaria2c.so'
New-Item -ItemType Directory -Force (Split-Path $output -Parent) | Out-Null
if (!(Test-Path $output) -or (Get-FileHash $output -Algorithm SHA256).Hash.ToLowerInvariant() -ne $pin.sha256) {
    if (!$StripExe) { throw 'Pass -StripExe pointing to Android NDK 30 llvm-strip.exe' }
    $original = Join-Path $root 'port/.run/aria2/aria2c-arm64-original'
    New-Item -ItemType Directory -Force (Split-Path $original -Parent) | Out-Null
    if (!(Test-Path $original) -or (Get-FileHash $original -Algorithm SHA256).Hash.ToLowerInvariant() -ne $pin.originalSha256) {
        Invoke-WebRequest $pin.releaseAsset -Headers @{Accept='application/octet-stream'} -OutFile $original
    }
    if ((Get-FileHash $original -Algorithm SHA256).Hash.ToLowerInvariant() -ne $pin.originalSha256) {
        throw 'Upstream release SHA-256 mismatch'
    }
    & $StripExe --strip-all -o $output $original
    if ($LASTEXITCODE) { throw 'Cannot strip debug symbols' }
    if ((Get-FileHash $output -Algorithm SHA256).Hash.ToLowerInvariant() -ne $pin.sha256) {
        throw 'Stripped SHA-256 mismatch; use the documented NDK version'
    }
}
$provider = Join-Path (Split-Path $output -Parent) 'libcrypto_legacy.so'
if (!(Test-Path -LiteralPath $provider) -or
    (Get-FileHash -LiteralPath $provider -Algorithm SHA256).Hash.ToLowerInvariant() -ne $pin.opensslProvider.sha256) {
    throw 'Run scripts/build-aria2-openssl.sh with NDK 30.0.16248370 to prepare the matching OpenSSL legacy provider'
}
Write-Output "Verified pinned arm64 aria2: $($pin.sha256)"
Write-Output "Verified OpenSSL legacy provider: $($pin.opensslProvider.sha256)"
