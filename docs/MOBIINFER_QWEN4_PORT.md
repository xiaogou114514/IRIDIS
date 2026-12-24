# MobiInfer Qwen4 Q3_K Compact Hexagon runtime port

This integration keeps IRIDIS' existing engines and adds a dedicated provider for the official MobiInfer Qualcomm Hexagon package. It does not route this package through IRIDIS' unrelated llama.cpp HTP backend.

## Supported model package

Import the complete model repository folder with the system folder picker. The Lite model page exposes this folder-import action alongside single-file import.

Expected layout:

```text
Qwen4-35B-A3B-gguf-hexagon-q3k-compact/
  models/
    qwen4-les-hexagon.gguf
    Qwen4-35B-A3B-Dflash2-Q4_0.gguf          # optional drafter
    mmproj-Qwen4-35B-A3B-Q8_0-pad4320.gguf   # optional vision projector
  experts-htp-tiled/
    manifest.json
    layer_000.bin
    ...
    layer_039.bin
  SHA256SUMS
```

The importer requires the main GGUF, the tiled-expert manifest, and all 40 numbered expert layer files before it copies the package. It preserves the directory layout. The adapter checks the known SHA-256 of the Q3_K Compact expert manifest before native loading. MobiInfer's native runtime verifies expert payload CRC32 values when reading expert data (enabled by default upstream). The optional projector uses the Q8_0 padded filename above; this is the Q3_K Compact model definition in MobiInfer v0.5.11.

## GitHub Actions build

The workflow is `.github/workflows/mobiinfer-qwen4-npu.yml`. It runs on pushes to `feature/mobiinfer-qwen4-npu-port` and can also be started manually.

The workflow does **not** compile MobiInfer from source. It downloads the official MobiInfer v0.5.11 APK, verifies its pinned SHA-256, extracts the ARM64 native libraries, and packages them into an IRIDIS Lite Debug APK. The Android SDK/NDK setup is used for the IRIDIS Gradle build; a separate Hexagon SDK is not required for this extraction-based workflow.

Successful runs publish:
- `mobiinfer-qwen4-hexagon-arm64-runtime`: extracted ARM64 runtime libraries and provenance.
- `iridis-mobiinfer-qwen4-lite-debug`: installable Lite Debug APK.

No desktop computer is needed for the cloud build. A successful Actions run verifies compilation, APK packaging, inclusion of the extracted native libraries, and APK signature. It does not prove that HTP initializes or that the model runs on a physical phone; that still requires a real Snapdragon 8 Elite device test.

## Current integration boundary

- Text generation, conversation-history restore, cancellation, context reset and unload are routed through the MobiInfer JNI surface.
- Optional mmproj loading and image payload prefill are connected.
- The expert manifest identity is checked before load; upstream native code checks expert payload CRC32 values while reading them.
- Sampling currently forwards temperature and the thinking toggle; other IRIDIS sampling fields are not yet mapped to MobiInfer's native sampler.
- The optional DFlash2 draft is included in the model package and discovered by the upstream runtime when present.
- Build success is not equivalent to a successful on-device NPU inference test.

## Upstream MoE memory management integration

The IRIDIS bridge now mirrors the MobiInfer v0.5.11 memory-management path for
the Qwen4 tiled-expert runtime:

- Apply the upstream elastic expert resize switch before the native `load()`
  call. The default follows upstream policy: enabled except Xiaomi/Redmi/POCO/
  Black Shark devices.
- Reuse the upstream `MoeMemoryPressure` bounded request queue and
  `MemoryPressureController` watcher, including Android `onTrimMemory` and
  `onLowMemory` callbacks.
- Serialize pressure-controller JNI operations on the same single-thread
  dispatcher used by the IRIDIS adapter, and attach/detach the pressure owner
  with model prepare/unload lifecycle.
- The native library remains the verified upstream v0.5.11 binary; no native
  runtime source is rebuilt by this integration.

A successful APK build validates Kotlin compilation and packaging only. Actual
HTP model-load stability still requires a device-side run on the target phone.
