package com.iris.localai.engine

import android.app.ActivityManager
import android.os.Build
import android.os.Debug
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.iris.localai.data.LocalModel
import com.mobiinfer.demo.InternalLoopbackEndpoint
import com.mobiinfer.demo.LlamaEngine as MobiInferRuntime
import com.mobiinfer.demo.MobiInferLoopbackClient
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext

class MobiInferEngine(context: android.content.Context) : InferenceEngine {
    private val appContext = context.applicationContext
    private val appManager = appContext.getSystemService(ActivityManager::class.java)
    private val nativeDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val runtime = MobiInferRuntime(appContext, nativeDispatcher)

    @Volatile private var loaded = false
    @Volatile private var generating = false
    @Volatile private var visionProjectorLoaded = false
    @Volatile private var lifecycleRegistered = false

    private val processObserver = object : DefaultLifecycleObserver {
        override fun onStart(owner: LifecycleOwner) {
            if (loaded) runtime.onForeground()
        }
    }

    override val reusesCommonPrefix: Boolean
        get() = loaded && runtime.hasInternalLoopbackServer
    override val busyNative: Boolean
        get() = generating

    override suspend fun load(model: LocalModel, config: LoadConfig, onProgress: (Float) -> Unit): ModelDetails =
        withContext(nativeDispatcher) {
            val modelFile = File(model.path)
            require(modelFile.isFile && modelFile.canRead() && modelFile.length() > 0L) {
                "Qwen4 模型文件不存在、不可读或为空：" + modelFile.name
            }
            val modelDirectory = modelFile.parentFile ?: error("模型文件没有父目录")
            val packageRoot = if (modelDirectory.name.equals("models", ignoreCase = true)) {
                modelDirectory.parentFile ?: error("无法定位 Qwen4 模型包根目录")
            } else modelDirectory
            val experts = File(packageRoot, MobiInferQwen4Spec.EXPERTS_DIRECTORY)
            verifyExpertsPackage(experts)

            val draft = File(modelDirectory, MobiInferQwen4Spec.DRAFT_FILE_NAME)
            if (draft.exists()) require(draft.isFile && draft.canRead() && draft.length() > 0L) {
                "Qwen4 DFlash2 draft 文件存在但不可读或为空"
            }

            onProgress(0.03f)
            runtime.initialize(allowHtp = true).getOrElse {
                throw EngineException("MobiInfer 原生运行时初始化失败：" + it.message, it)
            }
            val backend = runtime.backend()
            if (!isHexagonBackend(backend.first, backend.second)) {
                throw EngineException("此模型包要求 Qualcomm Hexagon HTP；当前运行时为 " + backend.second)
            }

            onProgress(0.08f)
            val elastic = isElasticResizeEnabledByUpstreamDefault()
            runtime.configureElasticResize(elastic).getOrElse {
                throw EngineException("MobiInfer 弹性专家内存管理初始化失败：" + it.message, it)
            }
            val memoryInfo = ActivityManager.MemoryInfo()
            appManager?.getMemoryInfo(memoryInfo)
            val totalMemBytes = memoryInfo.totalMem
            val lowVmem = runtime.isLowVmemDevice()
            val maxContext = MobiInferQwen4Policy.maxContextSize(totalMemBytes, lowVmem)
            val requestedContext = config.contextLength.takeIf { it > 0 } ?: MobiInferQwen4Spec.DEFAULT_CONTEXT_SIZE
            val contextLength = MobiInferQwen4Policy.alignContextSize(requestedContext, maxContext)
            val memoryBudget = MobiInferQwen4Policy.effectiveMemoryBudgetMb(totalMemBytes, elastic)
            Log.i(TAG, "Qwen4 load plan: requestedCtx=" + requestedContext + " effectiveCtx=" + contextLength +
                " maxCtx=" + maxContext + " lowVmem=" + lowVmem + " budgetMb=" + memoryBudget + " elastic=" + elastic)

            val loadStarted = SystemClock.elapsedRealtime()
            logLoadMemorySnapshot("before-native-load", 0L)
            val samplerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val sampler = samplerScope.launch {
                while (isActive) {
                    delay(500)
                    logLoadMemorySnapshot("during-native-load", SystemClock.elapsedRealtime() - loadStarted)
                }
            }
            try {
                runtime.loadModel(modelFile, experts, memoryBudget, contextLength).getOrElse {
                    throw EngineException("Qwen4 NPU 模型加载失败：" + it.message, it)
                }
            } finally {
                sampler.cancel()
                samplerScope.cancel()
            }
            logLoadMemorySnapshot("after-native-load", SystemClock.elapsedRealtime() - loadStarted)
            onProgress(0.88f)

            visionProjectorLoaded = false
            val requestedProjector = config.mmprojPath?.let(::File)
            val bundledProjector = File(modelDirectory, MobiInferQwen4Spec.MMPROJ_FILE_NAME)
            val projector = requestedProjector ?: bundledProjector.takeIf {
                it.isFile && it.canRead() && it.length() > 0L
            }
            if (projector != null && projector.isFile && projector.canRead()) {
                runtime.loadVisionProjector(projector, imageMaxSliceNums = -1)
                    .onSuccess { visionProjectorLoaded = true }
                    .onFailure { Log.w(TAG, "Optional Qwen4 vision projector was not loaded: " + it.message) }
            }

            runtime.prepareRuntime().getOrElse {
                throw EngineException("Qwen4 NPU 运行时准备失败：" + it.message, it)
            }
            runtime.startInternalLoopbackServer().onSuccess {
                Log.i(TAG, "MobiInfer private loopback ready at 127.0.0.1:" + it.port)
            }.onFailure {
                Log.w(TAG, "MobiInfer loopback unavailable; direct JNI generation will be used", it)
            }

            loaded = true
            registerProcessLifecycle()
            val loadedBackend = runtime.backend()
            if (!isHexagonBackend(loadedBackend.first, loadedBackend.second)) {
                throw EngineException("Qwen4 模型没有保持在 Hexagon HTP 上：" + loadedBackend.second)
            }
            val effectiveContext = runtime.effectiveContextSize().takeIf { it > 0 } ?: contextLength
            Log.i(TAG, "Qwen4 model prepared: effectiveContext=" + effectiveContext + ", lowVmem=" + lowVmem)
            onProgress(1f)
            ModelDetails(
                description = "Qwen4-35B-A3B · Q3_K Compact · MobiInfer",
                parameterCount = 35_000_000_000L,
                contextLength = effectiveContext,
                trainContextLength = MobiInferQwen4Spec.MODEL_MAX_CONTEXT_SIZE,
                supportsThinking = true,
                supportsVision = visionProjectorLoaded,
                supportsAudio = false,
                hasChatTemplate = true,
                backend = loadedBackend.second,
                activeBackend = Backend.NPU,
            )
        }

    override fun generate(history: List<PromptMessage>, params: SamplingConfig): Flow<GenEvent> {
        val endpoint = runtime.internalLoopbackEndpoint()
        return if (endpoint != null) generateViaLoopback(history, params, endpoint)
        else generateViaNative(history, params)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun generateViaLoopback(
        history: List<PromptMessage>,
        params: SamplingConfig,
        endpoint: InternalLoopbackEndpoint,
    ): Flow<GenEvent> = channelFlow {
        generating = true
        var pressureStarted = false
        var emittedText = false
        var reasoningStarted = false
        var reasoningClosed = false
        try {
            check(loaded) { "Qwen4 NPU 模型尚未加载" }
            if (history.any { it.images.isNotEmpty() } && !visionProjectorLoaded) {
                send(GenEvent.Done(StopReason.ERROR, null, "此 Qwen4 模型包没有可用的 mmproj 视觉权重。"))
                return@channelFlow
            }
            val messages = history.mapNotNull { message ->
                when (message.role) {
                    PromptMessage.SYSTEM -> MobiInferLoopbackClient.Message("system", message.content)
                    PromptMessage.USER -> MobiInferLoopbackClient.Message(
                        "user", message.content, message.images.map(::imageDataUri)
                    )
                    PromptMessage.ASSISTANT -> MobiInferLoopbackClient.Message(
                        "assistant", stripThinkingBlock(message.content)
                    )
                    else -> null
                }
            }
            if (messages.none { it.role == "user" }) {
                send(GenEvent.Done(StopReason.ERROR, null, "对话中没有用户消息"))
                return@channelFlow
            }
            val request = MobiInferLoopbackClient.Request(
                model = MobiInferQwen4Spec.MODEL_ID,
                messages = messages,
                maxTokens = params.maxNewTokens.coerceAtLeast(1),
                enableThinking = !params.disableThinking,
                sampling = MobiInferLoopbackClient.Sampling(
                    params.temperature, params.topK, params.topP, params.minP,
                    params.repeatPenalty, params.repeatLastN, params.presencePenalty,
                    params.frequencyPenalty, params.seed,
                ),
            )
            runtime.onInferenceStarted()
            pressureStarted = true
            val completion = MobiInferLoopbackClient.stream(endpoint.port, endpoint.token, request) { event ->
                when (event) {
                    is MobiInferLoopbackClient.Event.PrefillProgress -> Unit
                    is MobiInferLoopbackClient.Event.ReasoningDelta -> {
                        if (event.text.isNotEmpty()) {
                            if (!reasoningStarted) {
                                send(GenEvent.Piece("<think>\n"))
                                reasoningStarted = true
                                emittedText = true
                            }
                            send(GenEvent.Piece(event.text))
                            emittedText = true
                        }
                    }
                    is MobiInferLoopbackClient.Event.ContentDelta -> {
                        if (event.text.isNotEmpty()) {
                            if (reasoningStarted && !reasoningClosed) {
                                send(GenEvent.Piece("\n</think>\n"))
                                reasoningClosed = true
                            }
                            send(GenEvent.Piece(event.text))
                            emittedText = true
                        }
                    }
                    is MobiInferLoopbackClient.Event.ToolCallDelta,
                    is MobiInferLoopbackClient.Event.Completed -> Unit
                }
            }
            if (reasoningStarted && !reasoningClosed) send(GenEvent.Piece("\n</think>\n"))
            completion.toolCalls.forEach { call ->
                val nameJson = com.google.gson.Gson().toJson(call.name)
                val argsJson = call.arguments.ifBlank { "{}" }
                send(GenEvent.Piece("<tool_call>\n{\"name\":" + nameJson + ",\"arguments\":" + argsJson + "}\n</tool_call>"))
                emittedText = true
            }
            val reason = when (completion.finishReason?.lowercase(Locale.ROOT)) {
                "length" -> StopReason.MAX_TOKENS
                "context_limit", "context_length" -> StopReason.CONTEXT_FULL
                else -> StopReason.END
            }
            send(GenEvent.Done(reason, null))
        } catch (cancelled: CancellationException) {
            runtime.cancel()
            throw cancelled
        } catch (t: Throwable) {
            if (t is MobiInferLoopbackClient.LocalServerException && t.isContextOverflow) {
                send(GenEvent.Done(StopReason.CONTEXT_FULL, null, t.message))
            } else if (!emittedText) {
                if (pressureStarted) {
                    try { runtime.onInferenceFinished() } catch (_: Throwable) { }
                    pressureStarted = false
                }
                Log.w(TAG, "MobiInfer loopback failed before output; falling back to JNI generation", t)
                generateViaNative(history, params).collect { send(it) }
            } else {
                send(GenEvent.Done(StopReason.ERROR, null, t.message ?: t.javaClass.simpleName))
            }
        } finally {
            if (pressureStarted) {
                try { runtime.onInferenceFinished() }
                catch (t: Throwable) { Log.w(TAG, "MobiInfer pressure completion hook failed", t) }
            }
            generating = false
        }
    }.flowOn(nativeDispatcher)

    private fun generateViaNative(history: List<PromptMessage>, params: SamplingConfig): Flow<GenEvent> = flow {
        generating = true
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
            val reason = if (generated >= params.maxNewTokens.coerceAtLeast(1)) StopReason.MAX_TOKENS else StopReason.END
            emit(GenEvent.Done(reason, null))
        } catch (cancelled: CancellationException) {
            runtime.cancel()
            throw cancelled
        } catch (t: Throwable) {
            emit(GenEvent.Done(StopReason.ERROR, null, t.message ?: t.javaClass.simpleName))
        } finally {
            generating = false
        }
    }.flowOn(nativeDispatcher)

    private fun imageDataUri(path: String): String {
        val file = File(path)
        val mime = when (file.extension.lowercase(Locale.ROOT)) {
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            else -> "image/jpeg"
        }
        return "data:" + mime + ";base64," + Base64.getEncoder().encodeToString(readImage(path))
    }

    private fun stripThinkingBlock(text: String): String {
        val start = text.indexOf("<think>")
        if (start < 0) return text
        val end = text.indexOf("</think>", start)
        if (end < 0) return text
        return (text.substring(0, start) + text.substring(end + "</think>".length)).trim()
    }

    private fun readImage(path: String): ByteArray {
        val file = File(path)
        require(file.isFile && file.canRead()) { "图片文件无法读取：" + path }
        require(file.length() in 1..MAX_IMAGE_BYTES.toLong()) { "图片文件过大或为空：" + file.name }
        return file.readBytes()
    }

    private fun verifyExpertsPackage(experts: File) {
        require(experts.isDirectory && experts.canRead()) {
            "缺少 experts-htp-tiled 专家权重目录。该 Qwen4 NPU 包不能作为普通 GGUF 加载。"
        }
        val manifest = File(experts, "manifest.json")
        require(manifest.isFile && manifest.canRead() && manifest.length() in 1..(8L * 1024 * 1024)) {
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
        require(actual.equals(MobiInferQwen4Spec.EXPERT_MANIFEST_SHA256, ignoreCase = true)) {
            "Qwen4 tiled-expert manifest 校验失败；当前文件不是受支持的 MobiInfer Q3_K 包"
        }
        fun completeShardSet(start: Int): Boolean =
            (start until start + MobiInferQwen4Spec.EXPERTS_LAYER_COUNT).all { index ->
                val shard = File(experts, "layer_%03d.bin".format(Locale.ROOT, index))
                shard.isFile && shard.canRead() && shard.length() > 0L
            }
        val zeroBased = completeShardSet(0)
        val oneBased = completeShardSet(1)
        require(zeroBased || oneBased) {
            val missing = (0 until MobiInferQwen4Spec.EXPERTS_LAYER_COUNT)
                .map { File(experts, "layer_%03d.bin".format(Locale.ROOT, it)) }
                .firstOrNull { !it.isFile || !it.canRead() || it.length() == 0L }
            "Qwen4 专家权重分片不完整：" + (missing?.name ?: "未知分片")
        }
    }

    private fun logLoadMemorySnapshot(stage: String, elapsedMs: Long) {
        runCatching {
            val info = ActivityManager.MemoryInfo()
            appManager?.getMemoryInfo(info)
            val pssMb = Debug.getPss() / 1024L
            val rssMb = procStatusKb("VmRSS") / 1024L
            val hwmMb = procStatusKb("VmHWM") / 1024L
            val nativeHeapMb = Debug.getNativeHeapAllocatedSize() / (1024L * 1024L)
            Log.i(TAG, "load-memory stage=" + stage + " elapsedMs=" + elapsedMs +
                " pssMb=" + pssMb + " rssMb=" + rssMb + " hwmMb=" + hwmMb +
                " nativeHeapMb=" + nativeHeapMb + " availMb=" + info.availMem / 1_000_000L +
                " totalMb=" + info.totalMem / 1_000_000L + " lowMemory=" + info.lowMemory)
        }.onFailure { Log.w(TAG, "Unable to collect load memory sample", it) }
    }

    private fun procStatusKb(key: String): Long = runCatching {
        File("/proc/self/status").useLines { lines ->
            lines.firstOrNull { it.startsWith(key + ":") }
                ?.substringAfter(':')?.trim()?.substringBefore(' ')?.toLongOrNull() ?: -1L
        }
    }.getOrDefault(-1L)

    private fun isHexagonBackend(code: String, description: String): Boolean =
        code.contains("hexagon", ignoreCase = true) || code.contains("htp", ignoreCase = true) ||
            description.contains("hexagon", ignoreCase = true) || description.contains("htp", ignoreCase = true)

    private fun registerProcessLifecycle() {
        if (lifecycleRegistered) return
        runCatching {
            ProcessLifecycleOwner.get().lifecycle.addObserver(processObserver)
            lifecycleRegistered = true
        }.onFailure { Log.w(TAG, "Unable to register process foreground observer", it) }
    }

    private fun unregisterProcessLifecycle() {
        if (!lifecycleRegistered) return
        runCatching { ProcessLifecycleOwner.get().lifecycle.removeObserver(processObserver) }
        lifecycleRegistered = false
    }

    private fun isElasticResizeEnabledByUpstreamDefault(): Boolean {
        val manufacturer = Build.MANUFACTURER.orEmpty().trim().lowercase(Locale.ROOT)
        val brand = Build.BRAND.orEmpty().trim().lowercase(Locale.ROOT)
        val xiaomiFamily = manufacturer in setOf("xiaomi", "blackshark") ||
            brand in setOf("xiaomi", "redmi", "poco", "blackshark")
        return !xiaomiFamily
    }

    override fun cancel() { runtime.cancel() }

    override suspend fun resetContext() = withContext(nativeDispatcher) {
        if (loaded) runtime.resetContext()
    }

    override suspend fun unload() = withContext(nativeDispatcher) {
        unregisterProcessLifecycle()
        runtime.unloadModel()
        runtime.close()
        loaded = false
        generating = false
        visionProjectorLoaded = false
    }

    companion object {
        const val ENGINE_ID = "mobiinfer-qwen4-htp"
        private const val MAX_IMAGE_BYTES = 32 * 1024 * 1024
        private const val TAG = "IrisMobiInfer"

        fun matches(model: LocalModel): Boolean {
            if (!model.fileName.equals(MobiInferQwen4Spec.GGUF_FILE_NAME, ignoreCase = true)) return false
            val file = File(model.path)
            val parent = file.parentFile ?: return false
            val root = if (parent.name.equals("models", ignoreCase = true)) parent.parentFile else parent
            return root?.let { File(it, MobiInferQwen4Spec.EXPERTS_DIRECTORY).isDirectory } == true
        }
    }
}
