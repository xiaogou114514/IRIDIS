#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT="${ROOT}/prebuilt-mobiinfer/arm64-v8a"
APK="${ROOT}/prebuilt-mobiinfer/MobiInfer-Android-v0.5.11.apk"
URL="https://github.com/IPADS-SAI/Mobiinfer-Android/releases/download/v0.5.11/MobiInfer-Android-v0.5.11.apk"
EXPECTED_SHA256="473265392dec2c1f1a2f9ab8b17b5f5150139cf34ba82abc64a7ff5d0d9bdd74"

mkdir -p "${ROOT}/prebuilt-mobiinfer"
curl -fL --retry 4 --retry-delay 5 -o "${APK}" "${URL}"
echo "${EXPECTED_SHA256}  ${APK}" | sha256sum --check -

rm -rf "${OUT}"
mkdir -p "${OUT}"
mapfile -t LIB_ENTRIES < <(unzip -Z1 "${APK}" | grep '^lib/arm64-v8a/[^/]*\.so$' | sort)
(("${#LIB_ENTRIES[@]}" > 0)) || {
  echo "The official MobiInfer APK contains no arm64-v8a native libraries." >&2
  exit 1
}
for entry in "${LIB_ENTRIES[@]}"; do
  unzip -p "${APK}" "${entry}" > "${OUT}/${entry##*/}"
done

for required in libmobiinfer.so libggml-hexagon.so libggml-htp-v79.so; do
  [[ -s "${OUT}/${required}" ]] || {
    echo "MobiInfer v0.5.11 APK is missing required library: ${required}" >&2
    printf 'Extracted libraries:\n'
    find "${OUT}" -maxdepth 1 -type f -printf '%f\n' | sort
    exit 1
  }
done

printf 'source=IPADS-SAI/Mobiinfer-Android\n' > "${ROOT}/prebuilt-mobiinfer/VERSION"
printf 'release=v0.5.11\n' >> "${ROOT}/prebuilt-mobiinfer/VERSION"
printf 'apk_sha256=%s\n' "${EXPECTED_SHA256}" >> "${ROOT}/prebuilt-mobiinfer/VERSION"
printf 'abi=arm64-v8a\n' >> "${ROOT}/prebuilt-mobiinfer/VERSION"
printf 'native_library_count=%s\n' "${#LIB_ENTRIES[@]}" >> "${ROOT}/prebuilt-mobiinfer/VERSION"

echo "MobiInfer v0.5.11 native runtime extracted: ${OUT}"
find "${OUT}" -maxdepth 1 -type f -name '*.so' -printf '%f %s bytes\n' | sort
