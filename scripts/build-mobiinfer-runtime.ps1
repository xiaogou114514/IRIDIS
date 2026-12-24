[CmdletBinding()]
param(
    [string]$ReleaseUrl = "https://github.com/IPADS-SAI/Mobiinfer-Android/releases/download/v0.5.11/MobiInfer-Android-v0.5.11.apk"
)
$ErrorActionPreference = "Stop"
$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
$bundle = Join-Path $repoRoot "prebuilt-mobiinfer"
$abiDir = Join-Path $bundle "arm64-v8a"
$apk = Join-Path $bundle "MobiInfer-Android-v0.5.11.apk"
$expectedSha256 = "473265392dec2c1f1a2f9ab8b17b5f5150139cf34ba82abc64a7ff5d0d9bdd74"
New-Item -ItemType Directory -Force -Path $bundle | Out-Null
Invoke-WebRequest -Uri $ReleaseUrl -OutFile $apk
$actualSha256 = (Get-FileHash -Algorithm SHA256 -Path $apk).Hash.ToLowerInvariant()
if ($actualSha256 -ne $expectedSha256) { throw "官方 MobiInfer v0.5.11 APK SHA-256 不匹配：$actualSha256" }
Add-Type -AssemblyName System.IO.Compression.FileSystem
if (Test-Path $abiDir) { Remove-Item -Recurse -Force $abiDir }
New-Item -ItemType Directory -Force -Path $abiDir | Out-Null
$archive = [System.IO.Compression.ZipFile]::OpenRead($apk)
try {
    $entries = @($archive.Entries | Where-Object { $_.FullName -match '^lib/arm64-v8a/[^/]+\.so$' } | Sort-Object FullName)
    if ($entries.Count -eq 0) { throw "官方 APK 中没有 arm64-v8a 原生库。" }
    foreach ($entry in $entries) {
        $target = [System.IO.File]::Create((Join-Path $abiDir $entry.Name))
        $source = $entry.Open()
        try { $source.CopyTo($target) } finally { $target.Dispose(); $source.Dispose() }
    }
} finally { $archive.Dispose() }
foreach ($required in @("libmobiinfer.so", "libggml-hexagon.so", "libggml-htp-v79.so")) {
    $file = Join-Path $abiDir $required
    if (-not (Test-Path $file) -or (Get-Item $file).Length -le 0) { throw "官方运行时缺少必需库：$required" }
}
$versionLines = @(
    "source=IPADS-SAI/Mobiinfer-Android",
    "release=v0.5.11",
    "apk_sha256=$expectedSha256",
    "abi=arm64-v8a",
    "native_library_count=$($entries.Count)"
)
Set-Content -Path (Join-Path $bundle "VERSION") -Value $versionLines -Encoding ASCII
$hashLines = Get-ChildItem -Path $abiDir -Filter "*.so" -File | Sort-Object Name | ForEach-Object {
    $hash = (Get-FileHash -Algorithm SHA256 -Path $_.FullName).Hash.ToLowerInvariant()
    "$hash  $($_.Name)"
}
Set-Content -Path (Join-Path $bundle "SHA256SUMS") -Value $hashLines -Encoding ASCII
Write-Host "已验证并提取官方 MobiInfer v0.5.11 ARM64 runtime：$abiDir"
Write-Host "已生成 VERSION 和 SHA256SUMS；此流程不需要本地安装 Hexagon SDK。"
