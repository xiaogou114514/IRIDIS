[CmdletBinding()]
param(
    [string]$MobiInferRepo = "https://github.com/xiaogou114514/Mobiinfer-Android.git",
    [string]$MobiInferCommit = "96137656151f2cf0cfd5306f5bafc95077b85a3d",
    [string]$MobiInferDirectory = "third_party/mobiinfer-android"
)

$ErrorActionPreference = "Stop"
$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
$mobiRoot = Join-Path $repoRoot $MobiInferDirectory
$hexagonSdk = $env:HEXAGON_SDK_ROOT

if ([string]::IsNullOrWhiteSpace($hexagonSdk) -or
    -not (Test-Path (Join-Path $hexagonSdk "build/cmake/hexagon_fun.cmake"))) {
    throw "必须先安装 Qualcomm Hexagon SDK，并设置 HEXAGON_SDK_ROOT；不带 HTP 的 CPU 包不能运行这个 Qwen4 GSQ-RCO 模型。"
}
if (-not (Get-Command git -ErrorAction SilentlyContinue)) { throw "找不到 git。" }
if (-not (Get-Command java -ErrorAction SilentlyContinue)) { throw "找不到 Java；请安装项目要求的 JDK。" }

if (-not (Test-Path (Join-Path $mobiRoot ".git"))) {
    New-Item -ItemType Directory -Force -Path (Split-Path $mobiRoot -Parent) | Out-Null
    git clone --filter=blob:none $MobiInferRepo $mobiRoot
    if ($LASTEXITCODE -ne 0) { throw "克隆 MobiInfer 源码失败。" }
}
git -C $mobiRoot fetch origin $MobiInferCommit
if ($LASTEXITCODE -ne 0) { throw "获取指定 MobiInfer commit 失败。" }
git -C $mobiRoot checkout --detach $MobiInferCommit
if ($LASTEXITCODE -ne 0) { throw "切换到固定 MobiInfer commit 失败。" }

$appDir = Join-Path $mobiRoot "Android-App/MobiInfer-Android"
$gradleFile = Join-Path $appDir "app/build.gradle.kts"
if (-not (Test-Path $gradleFile)) { throw "MobiInfer Android 工程目录不完整：$appDir" }

# Keep llama.cpp/ggml core static inside libmobiinfer.so. The Hexagon backend
# and its DSP skels remain separate runtime DSOs and are packaged beside it.
$gradleText = [IO.File]::ReadAllText($gradleFile)
$gradleText = $gradleText.Replace('-DBUILD_SHARED_LIBS=ON', '-DBUILD_SHARED_LIBS=OFF')
[IO.File]::WriteAllText($gradleFile, $gradleText, [Text.UTF8Encoding]::new($false))

Push-Location $appDir
try {
    & .\gradlew.bat :app:assembleRelease -PskipImageGen=1
    if ($LASTEXITCODE -ne 0) { throw "MobiInfer ARM64/Hexagon 原生构建失败，检查 Gradle/CMake 输出。" }
} finally {
    Pop-Location
}

$mergedRoot = Join-Path $appDir "app/build/intermediates/merged_native_libs"
$native = Get-ChildItem -Path $mergedRoot -Filter "libmobiinfer.so" -File -Recurse -ErrorAction SilentlyContinue |
    Select-Object -First 1
if ($null -eq $native) {
    throw "构建结束但没有找到 libmobiinfer.so；不能生成可用的 IRIDIS runtime bundle。"
}

$abiDir = $native.Directory
$required = @("libmobiinfer.so", "libggml-hexagon.so")
foreach ($name in $required) {
    if (-not (Test-Path (Join-Path $abiDir.FullName $name))) {
        throw "原生运行时缺少必需库：$name"
    }
}

$destination = Join-Path $repoRoot "prebuilt-mobiinfer/arm64-v8a"
New-Item -ItemType Directory -Force -Path $destination | Out-Null
Get-ChildItem -Path $destination -Filter "*.so" -File | Remove-Item -Force
Get-ChildItem -Path $abiDir.FullName -Filter "*.so" -File | Copy-Item -Destination $destination -Force

$skel = Get-ChildItem -Path $destination -Filter "libggml-htp-v79.so" -File
if (-not $skel) {
    throw "没有找到 libggml-htp-v79.so；SM8750 所需的 v79 DSP skel 未被打包。"
}
if (-not (Test-Path (Join-Path $destination "libmobiinfer.so"))) {
    throw "复制后仍缺少 libmobiinfer.so。"
}

Write-Host "MobiInfer runtime 已准备好：$destination"
Write-Host "下一步在 IRIDIS 仓库根目录执行："
Write-Host ".\gradlew.bat :app:assembleLiteRelease -Piris.mobiInferNative=prebuilt-mobiinfer"
