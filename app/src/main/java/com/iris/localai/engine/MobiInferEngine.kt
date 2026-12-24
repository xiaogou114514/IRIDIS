package com.iris.localai.engine

import android.app.ActivityManager
import android.os.Build
import android.content.Context
import android.util.Log
import com.iris.localai.data.LocalModel
import com.mobiinfer.demo.LlamaEngine as MobiInferRuntime
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext

/**
 * IRIDIS adapter for MobiInfer's Qwen4 Q3_K Compact tiled-expert runtime.
 *
 * This is intentionally selected only for the official Qwen4 Hexagon package layout.
 * It never falls back to IRIDIS' unrelated llama.cpp HTP implementation.
 */
class MobiInferEngine(context: Context) : InferenceEngine {
    private val appContext = context.applicationContext
    private val appManager = appContext.getSystemService(ActivityManager::class.java)
    // The adapter and upstream pressure controller must serialize every JNI call on one dispatcher.
    private val nativeDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val runtime = MobiInferRuntime(appContext, nativeDispatcher)
    @Volatile private var loaded = false
    @Volatile private var visionProjectorLoaded = false

    override suspend fun load(
        model: LocalModel,
        config: LoadConfig,
        onProgress: (Float) -> Unit,
    ): ModelDetails = withContext(nativeDispatcher) {
        val modelFile = File(model.path)
        require(modelFile.isFile) { "Qwen4 模型文件不存在：${modelFile.name}" }
        val packageRoot = modelFile.parentFile?.let { parent ->
            if (parent.name.equals("models", ignoreCase = true)) parent.parentFile ?: parent else parent
        } ?: error("无法定位 MobiInfer 模型包目录")
        val experts = File(packageRoot, "experts-htp-tiled")
        require(experts.isDirectory) {
            "缺少 experts-htp-tiled 专家权重目录。该 Qwen4 NPU 包不能作为普通 GGUF 加载。"
        }
        verifyExpertsManifest(experts)

        onProgress(0.03f)
        runtime.initialize(allowHtp = true).getOrElse {
            throw EngineException("MobiInfer 原生运行时初始化失败：${it.message}", it)
        }
        val (backendCode, backendDescription) = runtime.backend()
        if (!backendCode.contains("hexagon", ignoreCase = true) &&
            !backendCode.contains("htp", ignoreCase = true) &&
            !backendDescription.contains("hexagon", ignoreCase = true) &&
            !backendDescription.contains("htp", ignoreCase = true)
        ) {
            throw EngineException("此模型包要求 Qualcomm Hexagon HTP；当前运行时为 $backendDescription")
        }

        onProgress(0.08f)
        // MobiInfer v0.5.11 enables elastic expert allocation by default on non-Xiaomi
        // devices. Set this BEFORE load(): it changes the HTP allocation path itself.
        val elasticResizeEnabled = isElasticResizeEnabledByUpstreamDefault()
        runtime.configureElasticResize(elasticResizeEnabled).getOrElse {
            throw EngineException("MobiInfer 弹性专家内存管理初始化失败：${it.message}", it)
        }
        Log.i(TAG, "Upstream elastic expert resize enabled=$elasticResizeEnabled")
        // Match MobiInfer's default 10.2 GiB budget while reserving OS headroom from total RAM.
        // The native runtime still performs its own physical-memory and HTP-VMEM planning.
        // Mirror MobiInfer's native low-VMEM safety gate before passing n_ctx to load().
        // Qwen4 is capped at 32K on low-VMEM HTP devices; otherwise the 16 GB tier
        // can use the model's 128K context, while 9-12 GB tiers are capped at 64K.
        val lowVmem = runtime.isLowVmemDevice()
        val totalRamMb = appManager?.let { manager ->
            val memoryInfo = ActivityManager.MemoryInfo()
            manager.getMemoryInfo(memoryInfo)
            memoryInfo.totalMem / 1_000_000L
        } ?: 0L
        val ramContextCap = when {
            totalRamMb >= 11_000L -> 131_072
            totalRamMb >= 9_000L -> 65_536
            else -> 32_768
        }
        val contextCap = minOf(131_072, if (lowVmem) 32_768 else ramContextCap)
        val contextLength = config.contextLength.coerceIn(1024, contextCap)
        Log.i(TAG, "Qwen4 context safety: requested=${config.contextLength}, effective=$contextLength, lowVmem=$lowVmem, totalRamMb=$totalRamMb")
        runtime.loadModel(modelFile, experts, memoryBudgetMb = effectiveMemoryBudgetMb(), contextSize = contextLength)
            .getOrElse { throw EngineException("Qwen4 NPU 模型加载失败：${it.message}", it) }
        onProgress(0.88f)

        visionProjectorLoaded = false
        val modelDirectory = modelFile.parentFile ?: error("模型文件没有父目录")
        val projector = config.mmprojPath?.let(::File)
            ?: File(modelDirectory, "mmproj-Qwen4-35B-A3B-Q8_0-pad4320.gguf").takeIf { it.isFile }
        if (projector != null && projector.isFile) {
            runtime.loadVisionProjector(projector).onSuccess {
                visionProjectorLoaded = true
            }.onFailure {
                Log.w(TAG, "Optional Qwen4 mmproj not loaded: ${it.message}")
            }
        }
        runtime.prepareRuntime().getOrElse {
            throw EngineException("Qwen4 NPU 运行时准备失败：${it.message}", it)
        }
        loaded = true
        onProgress(1f)
        ModelDetails(
            description = "Qwen4-35B-A3B · Q3_K Compact · MobiInfer",
            parameterCount = 35_000_000_000L,
            contextLength = contextLength,
            trainContextLength = contextLength,
            supportsThinking = true,
            supportsVision = visionProjectorLoaded,
            supportsAudio = false,
            hasChatTemplate = true,
            backend = backendDescription,
            activeBackend = Backend.NPU,
        )
    }

    override fun generate(history: List<PromptMessage>, params: SamplingConfig): Flow<GenEvent> = flow {
        try {
            check(loaded) { "Qwen4 NPU 模型尚未加载" }
            val system = history.lastOrNull { it.role == PromptMessage.SYSTEM }?.content.orEmpty()
            val turns = history.filter { it.role != PromptMessage.SYSTEM }
            val current = turns.lastOrNull { it.role == PromptMessage.USER }
                ?: throw EngineException("对话中没有用户消息")
            val prior = turns.takeWhile { it !== current }
                .filter { it.role == PromptMessage.USER || it.role == PromptMessage.ASSISTANT }
            if ((prior.any { it.images.isNotEmpty() } || current.images.isNotEmpty()) && !visionProjectorLoaded) {
                emit(GenEvent.Done(StopReason.ERROR, null, "此 Qwen4 模型包没有可用的 mmproj 视觉权重。"))
                return@flow
            }
            val historyImages = ArrayList<ByteArray>()
            val imageCounts = IntArray(prior.size)
            prior.forEachIndexed { index, message ->
                imageCounts[index] = message.images.size
                message.images.forEach { historyImages += readImage(it) }
            }
            val currentImages = current.images.map(::readImage).toTypedArray()
            val stream = runtime.generateConversation(
                systemPrompt = system,
                roles = prior.map { it.role }.toTypedArray(),
                texts = prior.map { it.content }.toTypedArray(),
                historyImageCounts = imageCounts,
                historyImages = historyImages.toTypedArray(),
                userPrompt = current.content,
                currentImages = currentImages,
                maxTokens = params.maxNewTokens.coerceAtLeast(1),
                temperature = params.temperature,
                enableThinking = !params.disableThinking,
            )
            var generated = 0
            for (piece in stream) {
                if (piece.isNotEmpty()) {
                    generated++
                    emit(GenEvent.Piece(piece))
                }
            }
            val stop = if (generated >= params.maxNewTokens.coerceAtLeast(1)) StopReason.MAX_TOKENS else StopReason.END
            emit(GenEvent.Done(stop, null))
        } catch (cancelled: CancellationException) {
            runtime.cancel()
            throw cancelled
        } catch (t: Throwable) {
            emit(GenEvent.Done(StopReason.ERROR, null, t.message ?: t.javaClass.simpleName))
        }
    }.flowOn(nativeDispatcher)

    private fun readImage(path: String): ByteArray {
        val file = File(path)
        require(file.isFile && file.canRead()) { "图片文件无法读取：$path" }
        require(file.length() in 1..MAX_IMAGE_BYTES.toLong()) { "图片文件过大或为空：${file.name}" }
        return file.readBytes()
    }

    private fun verifyExpertsManifest(experts: File) {
        val manifest = File(experts, "manifest.json")
        require(manifest.isFile && manifest.length() in 1..(8L * 1024 * 1024)) {
            "Qwen4 tiled-expert manifest 缺失或大小异常"
        }
        val digest = MessageDigest.getInstance("SHA-256")
        manifest.inputStream().buffered().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
        require(actual.equals(EXPERT_MANIFEST_SHA256, ignoreCase = true)) {
            "Qwen4 tiled-expert manifest 校验失败；当前文件不是受支持的 MobiInfer Q3_K 包"
        }
    }

    private fun effectiveMemoryBudgetMb(): Int {
        val manager = appManager ?: return 10_200
        val info = ActivityManager.MemoryInfo()
        manager.getMemoryInfo(info)
        if (info.totalMem <= 0L) return 10_200
        val totalMb = (info.totalMem / 1_000_000L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val reserveMb = maxOf(3_072, totalMb / 5)
        val maxBudget = (((totalMb - reserveMb).coerceAtLeast(0) / 100) * 100)
            .coerceAtLeast(3_800)
        // Upstream uses the full hardware-safe ceiling when Elastic Expert Resize is enabled;
        // native chunk paging and MemoryPressureController then bound physical RAM dynamically.
        return if (isElasticResizeEnabledByUpstreamDefault()) maxBudget else minOf(10_200, maxBudget)
    }

    override fun cancel() {
        runtime.cancel()
    }

    override suspend fun resetContext() = withContext(nativeDispatcher) {
        if (loaded) runtime.resetContext()
    }

    override suspend fun unload() = withContext(nativeDispatcher) {
        if (loaded) runtime.unloadModel()
        runtime.close()
        loaded = false
        visionProjectorLoaded = false
    }

    companion object {
        const val ENGINE_ID = "mobiinfer-qwen4-htp"
        private const val EXPERT_MANIFEST_SHA256 = "2e1c1fdb8d4669b89460f1fede0e4452d573143ac3cad8787d589a41f522dffc"
        private const val MAX_IMAGE_BYTES = 32 * 1024 * 1024
        private const val TAG = "IrisMobiInfer"

        /**
         * Mirrors ModelPrefsStore.defaultElasticResizeEnabled() in MobiInfer v0.5.11:
         * enabled by default except Xiaomi/Redmi/POCO/Black Shark devices.
         */
        private fun isElasticResizeEnabledByUpstreamDefault(): Boolean {
            val manufacturer = Build.MANUFACTURER.orEmpty().trim().lowercase()
            val brand = Build.BRAND.orEmpty().trim().lowercase()
            val xiaomiFamily = manufacturer in setOf("xiaomi", "blackshark") ||
                brand in setOf("xiaomi", "redmi", "poco", "blackshark")
            return !xiaomiFamily
        }

        fun matches(model: LocalModel): Boolean {
            if (!model.fileName.equals("qwen4-les-hexagon.gguf", ignoreCase = true)) return false
            val file = File(model.path)
            val parent = file.parentFile ?: return false
            val root = if (parent.name.equals("models", ignoreCase = true)) parent.parentFile else parent
            return root?.let { File(it, "experts-htp-tiled").isDirectory } == true
        }
    }
}
