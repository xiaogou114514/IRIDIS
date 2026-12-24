package com.mobiinfer.demo

import android.content.Context
import android.os.Build
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import android.util.Log
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * JNI host for the official MobiInfer v0.5.11 native runtime.
 *
 * IMPORTANT: the native symbols are exported for the binary class name
 * com.mobiinfer.demo.LlamaEngine. Keep this class name/package stable unless
 * the C++ JNI exports are renamed at the same time.
 *
 * This is deliberately a narrow bridge, not a replacement for IRIDIS'
 * InferenceEngine. The IRIDIS adapter owns prompt formatting, cancellation,
 * lifecycle and UI integration.
 */
internal data class InternalLoopbackEndpoint(val port: Int, val token: String)

class LlamaEngine(context: Context, private val nativeDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)) : MoeMemoryPressure.Owner {
    private val appContext = context.applicationContext
    private val closed = AtomicBoolean(false)
    @Volatile private var initialized = false
    @Volatile private var loaded = false
    @Volatile private var loadAttempted = false
    @Volatile private var internalEndpoint: InternalLoopbackEndpoint? = null
    @Volatile private var prepared = false
    @Volatile private var elasticResizeEnabled = false
    @Volatile private var loadedContextSize = 0
    @Volatile private var loadedKvPaged = false
    private val nativeScope = CoroutineScope(nativeDispatcher + SupervisorJob())



    private val pressureController: MemoryPressureController by lazy {
        MemoryPressureController(
            ownerDispatcher = nativeDispatcher,
            ownerScope = nativeScope,
            isNativeLoaded = { initialized },
            isModelReadyState = { prepared },
            isElasticResizeEnabled = { elasticResizeEnabled },
            isKvPagedActive = { loadedKvPaged },
            loadedContextSize = { loadedContextSize },
            nativePressureStep = ::nativePressureStep,
            nativePressureNotify = ::nativePressureNotify,
            nativeSetElasticCoResident = ::nativeSetElasticCoResident,
            nativePressureHandledAtMs = ::nativePressureHandledAtMs,
            nativePressureCancel = ::nativePressureCancel,
            nativeMoeStats = ::nativeMoeStats,
            pressureOwner = this,
        )
    }

    companion object {
        const val PRESSURE_LOW_MB = 1000
        const val PRESSURE_HIGH_MB = 2200
        const val PRESSURE_CO_RESIDENT_LOW_MB = 750
        const val PRESSURE_CO_RESIDENT_HIGH_MB = 1350
        const val PRESSURE_STANDALONE_LOW_MB = 350
        const val PRESSURE_STANDALONE_HIGH_MB = 480
        const val PRESSURE_NEED_MB = 400
        const val PRESSURE_STANDALONE_NEED_MB = 70
        const val PRESSURE_POST_LOAD_CHECK_MB = 1600
        const val PRESSURE_COOLDOWN_MS = 500
        const val PRESSURE_BG_IDLE_KV_OFFLOAD_LOW_MB = -1
        const val PRESSURE_BG_IDLE_KV_OFFLOAD_HIGH_MB = -1
        private const val TAG = "IrisMobiInfer"
        private const val DEFAULT_KV_SNAPSHOT_MAX_BYTES = 2560L * 1024L * 1024L
        private const val DMA_PACE_MODE_OFF = 0
        @Volatile private var libraryError: String? = null

        /** Load the MobiInfer native library once, preserving the real linker error. */
        @Synchronized
        fun loadNativeLibraries(): String? {
            libraryError?.let { return it }
            return try {
                System.loadLibrary("mobiinfer")
                null
            } catch (t: Throwable) {
                ("Unable to load libmobiinfer.so: " +
                    (t.message ?: t.javaClass.simpleName)).also { libraryError = it }
            }
        }
    }

    private external fun nativeSetCacheDir(cacheDir: String)
    private external fun setImageTokenLimitsNative(minTokens: Int, maxTokens: Int)
    // Exported by the bundled upstream v0.5.11 libmobiinfer.so. Must be set before load().
    private external fun setElasticResizeEnabledNative(enabled: Boolean)
    private external fun nativePressureStep(lowMb: Int, highMb: Int, needMb: Int, cooldownMs: Int, requestedAtMs: Long): LongArray
    private external fun nativePressureNotify(requestedAtMs: Long)
    private external fun nativeSetElasticCoResident(coResident: Boolean)
    private external fun nativePressureHandledAtMs(): Long
    private external fun nativePressureCancel()
    private external fun nativeMoeStats(): String
    private external fun localApiInternalTokenNative(): String
    private external fun rebindLocalApiNative(host: String, port: Int, key: String): Int
    private external fun stopLocalApiNative()
    private external fun init(nativeLibDir: String, allowHtp: Boolean, probePath: String)
    private external fun nativeGetActiveBackend(): String
    private external fun nativeGetBackendDescription(): String
    private external fun nativeIsLowVmem(): Boolean
    private external fun setDmaPaceModeNative(mode: Int)
    private external fun nativeConfigureKvSnapshots(snapshotDir: String, enabled: Boolean, maxBytes: Long)
    private external fun load(modelPath: String, expertsPath: String?, memoryBudgetMb: Int, contextSize: Int): Int
    private external fun loadMmproj(mmprojPath: String, imageMaxSliceNums: Int): Int
    private external fun setSamplingTemperatureNative(temp: Float)
    private external fun setEnableThinkingNative(enable: Boolean)
    private external fun prepare(): Int
    private external fun lastErrorNative(): String
    private external fun systemInfo(): String
    private external fun processSystemPrompt(systemPrompt: String): Int
    private external fun processUserPrompt(userPrompt: String, predictLength: Int): Int
    private external fun restoreHistory(roles: Array<String>, texts: Array<String>, imageCounts: IntArray, images: Array<ByteArray>): Int
    private external fun prefillImage(imageData: ByteArray, imageSize: Int): Int
    private external fun generateNextToken(): String?
    private external fun nativeCancelGeneration()
    private external fun fullReset()
    private external fun unload()
    private external fun shutdown()

    @Synchronized
    fun initialize(allowHtp: Boolean = true): Result<Unit> = runCatching {
        check(!closed.get()) { "MobiInfer bridge is closed" }
        loadNativeLibraries()?.let { error(it) }
        runCatching { nativeSetCacheDir(appContext.cacheDir.absolutePath) }
            .onFailure { Log.w(TAG, "Failed to register native cache directory", it) }
        if (initialized) return@runCatching

        val probeLog = HtpProbeLog(appContext.noBackupFilesDir)
        val decision = probeLog.resolve(isMediaTekDevice())
        val shouldProbeHtp = allowHtp && decision.allowHtp
        val probePath = if (shouldProbeHtp) decision.probePath else ""
        if (decision.interruptedProbeFallback) {
            Log.w(TAG, "Earlier HTP initialization was interrupted; this launch disables HTP. " + probeLog.diagnosticText())
        }
        init(appContext.applicationInfo.nativeLibraryDir, shouldProbeHtp, probePath)

        val snapshotDir = File(appContext.filesDir, "kv_snapshots").apply { mkdirs() }
        runCatching {
            nativeConfigureKvSnapshots(snapshotDir.absolutePath, true, DEFAULT_KV_SNAPSHOT_MAX_BYTES)
        }.onFailure { Log.w(TAG, "Failed to initialize native KV snapshot store", it) }
        runCatching { setDmaPaceModeNative(DMA_PACE_MODE_OFF) }
            .onFailure { Log.w(TAG, "Unable to apply default HTP DMA pacing mode", it) }

        initialized = true
        val lowVmem = runCatching { nativeIsLowVmem() }.getOrDefault(false)
        Log.i(TAG, "Native runtime initialized: " + nativeGetBackendDescription() +
            ", lowVmem=" + lowVmem + ", htpAllowed=" + shouldProbeHtp)
    }

    /** Match upstream MobiInfer's pre-load elastic expert allocation switch. */
    fun configureElasticResize(enabled: Boolean): Result<Unit> = runCatching {
        check(initialized) { "Initialize the MobiInfer runtime before configuring elastic resize" }
        check(!loaded) { "Elastic resize must be configured before model loading" }
        setElasticResizeEnabledNative(enabled)
        elasticResizeEnabled = enabled
        Log.i(TAG, "Elastic expert resize configured: enabled=$enabled")
    }

    @Synchronized
    fun loadModel(
        modelPath: File,
        expertsDirectory: File,
        memoryBudgetMb: Int,
        contextSize: Int,
    ): Result<Unit> = runCatching {
        check(initialized) { "MobiInfer runtime is not initialized" }
        check(modelPath.isFile && modelPath.canRead()) { "Model file is missing or unreadable: " + modelPath.name }
        check(expertsDirectory.isDirectory && expertsDirectory.canRead()) { "Tiled expert directory is missing or unreadable" }
        require(memoryBudgetMb > 0) { "Memory budget must be positive" }
        require(contextSize >= 1_024) { "Context length must be at least 1024" }
        setImageTokenLimitsNative(64, 1024)
        loadedContextSize = contextSize
        loadAttempted = true
        check(load(modelPath.absolutePath, expertsDirectory.absolutePath, memoryBudgetMb, contextSize) == 0) {
            nativeError("Model load failed")
        }
        loaded = true
        prepared = false
    }

    fun prepareRuntime(): Result<Unit> = runCatching {
        check(loaded) { "Load the model before preparing runtime resources" }
        check(prepare() == 0) { nativeError("Runtime preparation failed") }
        prepared = true
        val stats = runCatching { nativeMoeStats() }.getOrNull()
        loadedKvPaged = MemoryPressureController.parseKvPagedActiveFromStats(stats, false)
        loadedContextSize = MemoryPressureController.parseContextSizeFromStats(stats, loadedContextSize)
        pressureController.attach()
        Log.i(TAG, "MobiInfer pressure controller attached: elastic=$elasticResizeEnabled, kvPaged=$loadedKvPaged, ctx=$loadedContextSize")
    }

    fun effectiveContextSize(): Int = loadedContextSize

    val hasInternalLoopbackServer: Boolean
        get() = internalEndpoint != null

    internal fun internalLoopbackEndpoint(): InternalLoopbackEndpoint? = internalEndpoint

    @Synchronized
    internal fun startInternalLoopbackServer(): Result<InternalLoopbackEndpoint> = runCatching {
        check(prepared) { "Prepare the MobiInfer model before starting its local listener" }
        internalEndpoint?.let { return@runCatching it }
        val token = localApiInternalTokenNative().trim()
        check(token.isNotEmpty()) { "Native local API did not provide an internal token" }
        val preferred = runCatching { rebindLocalApiNative("127.0.0.1", 8080, token) }.getOrDefault(0)
        val port = if (preferred in 1024..65535) preferred else rebindLocalApiNative("127.0.0.1", 0, token)
        check(port in 1024..65535) { "Native loopback listener could not bind to a local port" }
        InternalLoopbackEndpoint(port, token).also { internalEndpoint = it }
    }

    @Synchronized
    fun stopInternalLoopbackServer() {
        if (internalEndpoint == null) return
        internalEndpoint = null
        runCatching { stopLocalApiNative() }
            .onFailure { Log.w(TAG, "Unable to stop the internal MobiInfer listener", it) }
    }

    fun onInferenceStarted() {
        if (prepared) pressureController.onInferenceStarted()
    }

    suspend fun onInferenceFinished() {
        if (prepared) pressureController.onInferenceFinished()
    }

    fun loadVisionProjector(path: File, imageMaxSliceNums: Int = -1): Result<Unit> = runCatching {
        check(loaded && !prepared) { "Load the model before its vision projector and prepare it afterwards" }
        check(path.isFile) { "Vision projector does not exist: ${path.name}" }
        check(loadMmproj(path.absolutePath, imageMaxSliceNums) == 0) {
            nativeError("Vision projector load failed")
        }
    }

    fun setTemperature(value: Float) {
        if (loaded && !closed.get()) setSamplingTemperatureNative(value.coerceIn(0f, 2f))
    }

    /** Hardware HTP VMEM tier reported by the exact upstream native runtime. */
    fun isLowVmemDevice(): Boolean {
        check(initialized) { "Initialize the MobiInfer runtime before querying HTP VMEM" }
        return runCatching { nativeIsLowVmem() }.getOrDefault(false)
    }

    fun backend(): Pair<String, String> {
        check(initialized) { "MobiInfer runtime is not initialized" }
        return nativeGetActiveBackend() to nativeGetBackendDescription()
    }

    fun deviceInfo(): String = if (initialized) systemInfo() else "MobiInfer runtime not initialized"

    /** Restore the caller's prior turns and stream one new user turn. Worker-thread only. */
    fun generateConversation(
        systemPrompt: String,
        roles: Array<String>,
        texts: Array<String>,
        historyImageCounts: IntArray,
        historyImages: Array<ByteArray>,
        userPrompt: String,
        currentImages: Array<ByteArray>,
        maxTokens: Int,
        temperature: Float,
        enableThinking: Boolean,
    ): Sequence<String> {
        check(prepared) { "MobiInfer model is not prepared" }
        require(roles.size == texts.size && roles.size == historyImageCounts.size) { "History arrays length mismatch" }
        require(historyImageCounts.sum() == historyImages.size) { "History image count mismatch" }
        require(maxTokens > 0)
        pressureController.onInferenceStarted()
        try {
            fullReset()
            check(processSystemPrompt(systemPrompt) == 0) { nativeError("System prompt processing failed") }
            if (roles.isNotEmpty()) {
                check(restoreHistory(roles, texts, historyImageCounts, historyImages) == 0) {
                    nativeError("Conversation history restore failed")
                }
            }
            for (image in currentImages) {
                check(prefillImage(image, image.size) == 0) { nativeError("Image prefill failed") }
            }
            setEnableThinkingNative(enableThinking)
            setSamplingTemperatureNative(temperature.coerceIn(0f, 2f))
            check(processUserPrompt(userPrompt, maxTokens) == 0) { nativeError("User prompt processing failed") }
            return sequence {
                try {
                    repeat(maxTokens) {
                        val piece = generateNextToken() ?: return@sequence
                        if (piece.isNotEmpty()) yield(piece)
                    }
                } finally {
                    finishInferenceAsync()
                }
            }
        } catch (t: Throwable) {
            finishInferenceAsync()
            throw t
        }
    }

    /** Synchronous native token stream. Call from a worker dispatcher, never the main thread. */
    fun generate(systemPrompt: String, userPrompt: String, maxTokens: Int): Sequence<String> {
        check(prepared) { "MobiInfer model is not prepared" }
        require(maxTokens > 0)
        check(processSystemPrompt(systemPrompt) == 0) { nativeError("System prompt processing failed") }
        check(processUserPrompt(userPrompt, maxTokens) == 0) { nativeError("User prompt processing failed") }
        return sequence {
            repeat(maxTokens) {
                val piece = generateNextToken() ?: return@sequence
                if (piece.isNotEmpty()) yield(piece)
            }
        }
    }

    fun resetContext() {
        check(prepared) { "MobiInfer model is not prepared" }
        fullReset()
    }

    fun cancel() {
        if (loaded && !closed.get()) runCatching { nativeCancelGeneration() }
    }

    @Synchronized
    fun unloadModel() {
        if (!initialized || !loadAttempted) return
        stopInternalLoopbackServer()
        pressureController.detach()
        runCatching { unload() }.onFailure { Log.w(TAG, "Native unload failed", it) }
        loaded = false
        prepared = false
        loadAttempted = false
        loadedContextSize = 0
        loadedKvPaged = false
    }

    @Synchronized
    fun close() {
        if (!closed.compareAndSet(false, true)) return
        if (initialized) {
            stopInternalLoopbackServer()
            pressureController.shutdown()
            if (loadAttempted) runCatching { unload() }
                .onFailure { Log.w(TAG, "Native unload during close failed", it) }
            runCatching { shutdown() }.onFailure { Log.w(TAG, "Native shutdown failed", it) }
        }
        nativeScope.cancel()
        loaded = false
        prepared = false
        loadAttempted = false
        initialized = false
        loadedContextSize = 0
        loadedKvPaged = false
    }

    override fun onPressureRequested(request: MoePressureRequest) =
        pressureController.onPressureRequested(request)

    fun onForeground() {
        if (prepared) pressureController.onForeground()
    }

    fun updateElasticCoResidency(coResident: Boolean) =
        pressureController.updateElasticCoResidency(coResident)

    private fun finishInferenceAsync() {
        nativeScope.launch { pressureController.onInferenceFinished() }
    }

    private fun isMediaTekDevice(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            (Build.SOC_MANUFACTURER.equals("MediaTek", ignoreCase = true) ||
                (Build.SOC_MODEL.startsWith("MT", ignoreCase = true) && Build.SOC_MODEL.getOrNull(2)?.isDigit() == true))

    private fun nativeError(fallback: String): String =
        runCatching { lastErrorNative().takeIf { it.isNotBlank() } ?: fallback }
            .getOrDefault(fallback)
}
