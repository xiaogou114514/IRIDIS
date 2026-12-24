#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
BUNDLE="$ROOT/prebuilt-mobiinfer"
OUT="$BUNDLE/arm64-v8a"
APK="$BUNDLE/MobiInfer-Android-v0.5.11.apk"
URL="https://github.com/IPADS-SAI/Mobiinfer-Android/releases/download/v0.5.11/MobiInfer-Android-v0.5.11.apk"
EXPECTED_SHA256="473265392dec2c1f1a2f9ab8b17b5f5150139cf34ba82abc64a7ff5d0d9bdd74"
mkdir -p "$BUNDLE"
curl -fL --retry 4 --retry-delay 5 -o "$APK" "$URL"
echo "$EXPECTED_SHA256  $APK" | sha256sum --check -
rm -rf "$OUT"
mkdir -p "$OUT"
unzip -Z1 "$APK" | grep '^lib/arm64-v8a/[^/]*\.so$' | sort | while IFS= read -r entry; do
  unzip -p "$APK" "$entry" > "$OUT/$(basename "$entry")"
done
test -s "$OUT/libmobiinfer.so"
test -s "$OUT/libggml-hexagon.so"
test -s "$OUT/libggml-htp-v79.so"
(
  cd "$OUT"
  sha256sum ./*.so | sed 's#  \./#  #' > "$BUNDLE/SHA256SUMS"
)
LIB_COUNT="$(find "$OUT" -maxdepth 1 -type f -name '*.so' | wc -l | tr -d ' ')"
{
  printf 'source=IPADS-SAI/Mobiinfer-Android\n'
  printf 'release=v0.5.11\n'
  printf 'apk_sha256=%s\n' "$EXPECTED_SHA256"
  printf 'abi=arm64-v8a\n'
  printf 'native_library_count=%s\n' "$LIB_COUNT"
} > "$BUNDLE/VERSION"
echo "MobiInfer v0.5.11 runtime extracted: $OUT"
find "$OUT" -maxdepth 1 -type f -name '*.so' -printf '%f %s bytes\n' | sort
