#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
MOBI_REPO="${MOBIINFER_REPO:-https://github.com/xiaogou114514/Mobiinfer-Android.git}"
MOBI_COMMIT="${MOBIINFER_COMMIT:-96137656151f2cf0cfd5306f5bafc95077b85a3d}"
MOBI_DIR="${ROOT}/third_party/mobiinfer-android"
OUT="${ROOT}/prebuilt-mobiinfer/arm64-v8a"

: "${ANDROID_HOME:?`ANDROID_HOME` must point to the Android SDK}"
: "${ANDROID_NDK_ROOT:?`ANDROID_NDK_ROOT` must point to the Android NDK}"
: "${HEXAGON_SDK_ROOT:?`HEXAGON_SDK_ROOT` must point to the Qualcomm Hexagon SDK}"
test -f "${HEXAGON_SDK_ROOT}/build/cmake/hexagon_fun.cmake" || {
  echo "Hexagon SDK is incomplete: missing build/cmake/hexagon_fun.cmake" >&2
  exit 1
}

if [[ ! -d "${MOBI_DIR}/.git" ]]; then
  mkdir -p "$(dirname "${MOBI_DIR}")"
  git clone --filter=blob:none "${MOBI_REPO}" "${MOBI_DIR}"
fi
git -C "${MOBI_DIR}" fetch --depth 1 origin "${MOBI_COMMIT}"
git -C "${MOBI_DIR}" checkout --detach "${MOBI_COMMIT}"
actual="$(git -C "${MOBI_DIR}" rev-parse HEAD)"
[[ "${actual}" == "${MOBI_COMMIT}" ]] || {
  echo "MobiInfer source pin mismatch: expected ${MOBI_COMMIT}, got ${actual}" >&2
  exit 1
}

APP="${MOBI_DIR}/Android-App/MobiInfer-Android"
test -f "${APP}/gradlew" || { echo "MobiInfer Android Gradle project not found" >&2; exit 1; }
printf 'sdk.dir=%s\n' "${ANDROID_HOME}" > "${APP}/local.properties"

(
  cd "${APP}"
  ./gradlew --no-daemon --stacktrace :app:assembleRelease \
    -PskipImageGen=1 -PnativeBuildJobs="${NATIVE_BUILD_JOBS:-2}" -PenableVulkan=false
)

MERGED="${APP}/app/build/intermediates/merged_native_libs"
LIB="$(find "${MERGED}" -type f -name libmobiinfer.so -print -quit)"
[[ -n "${LIB}" ]] || { echo "MobiInfer build produced no libmobiinfer.so" >&2; exit 1; }
LIBDIR="$(dirname "${LIB}")"

for required in libmobiinfer.so libggml-hexagon.so libggml-htp-v79.so; do
  [[ -f "${LIBDIR}/${required}" ]] || {
    echo "MobiInfer runtime is missing required library: ${required}" >&2
    exit 1
  }
done

rm -rf "${OUT}"
mkdir -p "${OUT}"
find "${LIBDIR}" -maxdepth 1 -type f -name '*.so' -exec cp -f {} "${OUT}/" \;
printf 'mobiinfer_commit=%s\n' "${MOBI_COMMIT}" > "${ROOT}/prebuilt-mobiinfer/VERSION"
printf 'hexagon_sdk=%s\n' "$(basename "${HEXAGON_SDK_ROOT}")" >> "${ROOT}/prebuilt-mobiinfer/VERSION"
printf 'abi=arm64-v8a\n' >> "${ROOT}/prebuilt-mobiinfer/VERSION"

echo "MobiInfer runtime bundle ready: ${OUT}"
find "${OUT}" -maxdepth 1 -type f -name '*.so' -printf '%f %s bytes\n' | sort
