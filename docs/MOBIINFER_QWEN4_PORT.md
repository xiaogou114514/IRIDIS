# MobiInfer Qwen4 Q3_K Compact Hexagon runtime integration

This branch integrates the official MobiInfer v0.5.11 ARM64 runtime into IRIDIS without replacing IRIDIS' UI, model manager or other inference engines. The dedicated adapter is selected only for the Qwen4 Q3_K Compact tiled-expert package; it never sends that package to the unrelated llama.cpp HTP backend.

## Supported package

Import the complete model repository folder. It contains models/qwen4-les-hexagon.gguf, an optional DFlash2 draft, an optional padded Q8_0 vision projector, and experts-htp-tiled/manifest.json with 40 expert shard files.

Before native loading, IRIDIS checks the dense GGUF, the known expert-manifest SHA-256 and a complete readable set of 40 expert shards. The optional draft and vision projector do not block text-only inference.

## Runtime behavior

- Native libraries are extracted from the official MobiInfer v0.5.11 APK after checking its pinned APK SHA-256. The full ARM64 library set includes the Hexagon backend and v79 HTP library required by SM8750.
- The JNI host retains the exact com.mobiinfer.demo.LlamaEngine class path expected by the upstream JNI exports.
- HTP initialization uses a persistent probe marker. If a process is interrupted during the first DSP probe, the next launch avoids repeating that probe.
- Elastic expert resize, memory budget and context ceilings follow the Qwen4-specific MobiInfer v0.5.11 policy. Native MoeRuntime remains authoritative for its additional physical-memory, HTP-VMEM, expert-window and KV-paging decisions.
- Android low-memory and trim callbacks are forwarded to the upstream pressure controller. Process foreground transitions are also forwarded so background KV-offload state is cleared on return.
- When available, generation uses the native private loopback OpenAI SSE endpoint. The adapter maps IRIDIS sampling parameters and image data URIs, and falls back to direct JNI generation if the listener fails before producing output.
- During native model load, IRIDIS samples process PSS/RSS, native heap and system available RAM to logcat. These samples help distinguish context-related allocation from process-memory pressure if Android terminates the app.

## Build and tests

The workflow downloads and verifies the official runtime, checks its SHA manifest, ARM64 ABI and required JNI exports, fetches pinned IRIDIS dependencies, runs both Lite and Full unit-test suites without a skip condition, then builds both Debug APK variants. A failed test prevents APK packaging.

The Windows PowerShell and Bash preparation scripts use the same pinned official APK; neither requires a local Hexagon SDK because the native libraries are extracted from the verified release APK.

A successful Actions run proves the tests passed, the APKs compiled and the expected native libraries were packaged. It does not prove that the device successfully opens HTP or completes model inference. Final acceptance still requires installing the artifact on the target PJZ110, loading the same model package, confirming the active backend is Hexagon HTP, and exercising multiple turns under memory pressure.
