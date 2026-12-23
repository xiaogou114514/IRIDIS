# MobiInfer Qwen4 GSQ-RCO runtime port

This integration keeps IRIDIS' existing engines and adds a dedicated provider for the MobiInfer Qualcomm Hexagon Qwen4 package. It does not route the package through IRIDIS' existing llama.cpp HTP backend.

## Recognized model package

Import the complete package folder with the system folder picker. Its relevant layout is:

```text
Qwen4-MobiInfer/
  models/
    qwen4-les-hexagon.gguf
    Qwen4-35B-A3B-Dflash2-Q4_0.gguf        # optional drafter
    mmproj-Qwen4-35B-A3B-Q8_0-pad4320.gguf # optional vision projector
  experts-htp-tiled/
    manifest.json
    ...
  SHA256SUMS
```

IRIDIS recognizes this directory as one GGUF model and copies the complete tree. The adapter checks the known SHA-256 of the tiled-expert manifest before native loading. The native MobiInfer runtime remains responsible for validating and opening its expert shards and the DFlash2 assets.

## Build the native runtime on Windows

The Hexagon SDK is required. Set `HEXAGON_SDK_ROOT` to the SDK directory containing `build/cmake/hexagon_fun.cmake`. The script fetches the pinned MobiInfer commit, builds its ARM64 Android runtime with MobiInfer's upstream shared-library layout, and stages the complete set of required runtime libraries and v79 DSP skel into `prebuilt-mobiinfer`.

From the IRIDIS repository root, run:

```powershell
.\scripts\build-mobiinfer-runtime.ps1
```

Then build IRIDIS with the staged runtime:

```powershell
.\gradlew.bat :app:assembleLiteRelease -Piris.mobiInferNative=prebuilt-mobiinfer
```

Use `:app:assembleFullRelease` instead if you want the full IRIDIS flavor.

## Current integration boundary

- Text generation, conversation-history restore, cancellation, context reset and unload are routed through the MobiInfer JNI surface.
- Optional mmproj loading and image payload prefill are connected.
- Expert manifest identity is checked before load; native code performs the deeper shard checks and HTP memory planning.
- Sampling currently forwards temperature; other IRIDIS sampling fields are not yet mapped to MobiInfer's native sampler.
- The runtime build and APK have not been executed in this editing environment. A successful script run and on-device SM8750 test are still required before this can be called a working APK.