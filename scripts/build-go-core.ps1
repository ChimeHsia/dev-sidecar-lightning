param(
    [string]$GoExe = "go",
    [string]$JavaHome = $env:JAVA_HOME,
    [string]$AndroidHome = $env:ANDROID_HOME,
    [string]$NdkHome = $env:ANDROID_NDK_HOME,
    [string]$SourceDirectory,
    [string]$Proxy,
    [switch]$SkipCertificateRevocationCheck,
    [switch]$SkipTests
)
$ErrorActionPreference = "Stop"
$root = Split-Path $PSScriptRoot -Parent
$pin = Get-Content (Join-Path $PSScriptRoot "go-core.lock.json") -Raw | ConvertFrom-Json
if (!$SourceDirectory) { $SourceDirectory = Join-Path $root "port/.run/go-core-upstream" }
$SourceDirectory = [IO.Path]::GetFullPath($SourceDirectory)
$gitOptions = @()
if ($Proxy) {
    $gitOptions = @("-c", "http.proxy=$Proxy")
    $env:HTTP_PROXY = $Proxy
    $env:HTTPS_PROXY = $Proxy
}
if ($SkipCertificateRevocationCheck) {
    $gitOptions += @("-c", "http.schannelCheckRevoke=false")
}
if (!(Test-Path (Join-Path $SourceDirectory ".git"))) {
    & git @gitOptions clone --filter=blob:none --no-checkout $pin.repository $SourceDirectory
    if ($LASTEXITCODE) { throw "Cannot clone upstream Go core" }
    & git -C $SourceDirectory sparse-checkout init --no-cone
    if ($LASTEXITCODE) { throw "Cannot initialize sparse checkout" }
    @('/*', '!/goproxy/') | & git -C $SourceDirectory sparse-checkout set --no-cone --stdin
    if ($LASTEXITCODE) { throw "Cannot configure sparse checkout" }
}
$dirty = & git -C $SourceDirectory status --porcelain --untracked-files=no
if ($dirty) { throw "Upstream checkout has modified tracked files" }
& git -C $SourceDirectory cat-file -e "$($pin.revision)^{commit}" 2>$null
if ($LASTEXITCODE) {
    & git @gitOptions -C $SourceDirectory fetch origin $pin.revision
    if ($LASTEXITCODE) { throw "Cannot fetch pinned upstream revision" }
}
& git @gitOptions -C $SourceDirectory checkout --detach $pin.revision
if ($LASTEXITCODE) { throw "Cannot select pinned upstream revision" }
$actual = & git -C $SourceDirectory rev-parse HEAD
if ($actual -ne $pin.revision) { throw "Upstream revision mismatch" }
if (!$JavaHome -or !$AndroidHome -or !$NdkHome) {
    throw "Set JAVA_HOME, ANDROID_HOME and ANDROID_NDK_HOME (or pass their parameters)."
}
$env:JAVA_HOME = $JavaHome
$env:ANDROID_HOME = $AndroidHome
$env:ANDROID_NDK_HOME = $NdkHome
$env:ANDROID_NDK = $NdkHome
$env:GOFLAGS = "-trimpath -buildvcs=false"
$GoExe = (Get-Command $GoExe -ErrorAction Stop).Source
$env:PATH = "$(Split-Path $GoExe);$JavaHome/bin;$env:PATH"
$env:GOBIN = Join-Path $root "port/.run/go-tools"
New-Item -ItemType Directory -Force $env:GOBIN | Out-Null
$env:PATH = "$env:GOBIN;$env:PATH"
$output = Join-Path $root "lightning-browser/go-core/libs"
New-Item -ItemType Directory -Force $output | Out-Null
Push-Location $SourceDirectory
try {
    & $GoExe mod download
    if ($LASTEXITCODE) { throw "Cannot download Go dependencies" }
    if (!$SkipTests) {
        & $GoExe test ./...
        if ($LASTEXITCODE) { throw "Upstream Go regression tests failed" }
    }
    & $GoExe install "golang.org/x/mobile/cmd/gomobile@$($pin.mobileVersion)"
    if ($LASTEXITCODE) { throw "Cannot install gomobile" }
    & $GoExe install "golang.org/x/mobile/cmd/gobind@$($pin.mobileVersion)"
    if ($LASTEXITCODE) { throw "Cannot install gobind" }
    & (Join-Path $env:GOBIN "gomobile.exe") bind '-target=android/arm64' '-androidapi=24' '-javapkg=ds.core' '-ldflags=-s -w' -o (Join-Path $output "kernel.aar") ./mobile
    if ($LASTEXITCODE) { throw "Cannot build Go Android AAR" }
    Copy-Item -LiteralPath (Join-Path $SourceDirectory "LICENSE") -Destination (Join-Path $output "LICENSE")
    # Preserve the exact upstream license in APK assets beside its source revision.
    $notices = Join-Path $output "assets/licenses/ds-core-go"
    New-Item -ItemType Directory -Force $notices | Out-Null
    Copy-Item -LiteralPath (Join-Path $SourceDirectory "LICENSE") -Destination (Join-Path $notices "LICENSE")
    Set-Content -LiteralPath (Join-Path $notices "SOURCE.txt") -Value "$($pin.repository)`n$actual"
    Set-Content -LiteralPath (Join-Path $output "revision.txt") -Value $actual
} finally { Pop-Location }
