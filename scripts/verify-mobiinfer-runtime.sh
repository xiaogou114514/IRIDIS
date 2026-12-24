#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
BUNDLE="$ROOT/prebuilt-mobiinfer"
LIBDIR="$BUNDLE/arm64-v8a"
test -s "$BUNDLE/VERSION"
test -s "$BUNDLE/SHA256SUMS"
test -s "$LIBDIR/libmobiinfer.so"
test -s "$LIBDIR/libggml-hexagon.so"
test -s "$LIBDIR/libggml-htp-v79.so"
grep -Fxq 'release=v0.5.11' "$BUNDLE/VERSION"
grep -Fxq 'abi=arm64-v8a' "$BUNDLE/VERSION"
(cd "$LIBDIR" && sha256sum --check ../SHA256SUMS)
for lib in "$LIBDIR"/*.so; do
  header="$(readelf -h "$lib")"
  printf '%s\n' "$header" | grep -F 'AArch64' >/dev/null || {
    echo "Unexpected ABI in $lib" >&2
    exit 1
  }
done
NM="$(command -v llvm-nm || command -v nm)"
EXPORTED_SYMBOLS="$("$NM" -D --defined-only "$LIBDIR/libmobiinfer.so")"
while IFS= read -r symbol; do
  grep -F "$symbol" <<< "$EXPORTED_SYMBOLS" >/dev/null || {
    echo "libmobiinfer.so is missing required JNI export: $symbol" >&2
    exit 1
  }
done <<'SYMBOLS'
Java_com_mobiinfer_demo_LlamaEngine_init
Java_com_mobiinfer_demo_LlamaEngine_load
Java_com_mobiinfer_demo_LlamaEngine_prepare
Java_com_mobiinfer_demo_LlamaEngine_setElasticResizeEnabledNative
Java_com_mobiinfer_demo_LlamaEngine_nativePressureStep
Java_com_mobiinfer_demo_LlamaEngine_nativeConfigureKvSnapshots
Java_com_mobiinfer_demo_LlamaEngine_nativeIsLowVmem
Java_com_mobiinfer_demo_LlamaEngine_localApiInternalTokenNative
Java_com_mobiinfer_demo_LlamaEngine_rebindLocalApiNative
Java_com_mobiinfer_demo_LlamaEngine_stopLocalApiNative
SYMBOLS
echo "Verified official MobiInfer v0.5.11 ARM64 runtime, hashes, ABI and JNI exports."
