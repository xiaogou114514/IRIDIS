package com.iris.localai.engine

internal object MobiInferQwen4Spec {
    const val MODEL_ID = "qwen4-35b-a3b"
    const val GGUF_FILE_NAME = "qwen4-les-hexagon.gguf"
    const val EXPERTS_DIRECTORY = "experts-htp-tiled"
    const val EXPERTS_LAYER_COUNT = 40
    const val EXPERT_MANIFEST_SHA256 = "2e1c1fdb8d4669b89460f1fede0e4452d573143ac3cad8787d589a41f522dffc"
    const val DRAFT_FILE_NAME = "Qwen4-35B-A3B-Dflash2-Q4_0.gguf"
    const val DRAFT_SHA256 = "ba43e1c6c960162b23119a2f2d05908bac73a9893eaf15af233469685d2a7fe3"
    const val MMPROJ_FILE_NAME = "mmproj-Qwen4-35B-A3B-Q8_0-pad4320.gguf"
    const val MMPROJ_SHA256 = "9fefdcf7665ecb98cb390596b375f3f4ecd32a2da25eabaa3aad08a261ecc50e"
    const val MODEL_MAX_CONTEXT_SIZE = 1_048_576
    const val DEFAULT_CONTEXT_SIZE = 16_384
}

internal object MobiInferQwen4Policy {
    const val MIN_MEMORY_BUDGET_MB = 3_800
    const val DEFAULT_MEMORY_BUDGET_MB = 10_200
    const val MEMORY_BUDGET_STEP_MB = 100
    const val MIN_CONTEXT_SIZE = 1_024
    const val CONTEXT_SIZE_STEP = 1_024
    const val MAX_LOW_VMEM_CONTEXT_SIZE = 32_768

    fun maxContextSize(totalMemBytes: Long, lowVmem: Boolean): Int {
        val totalRamMb = if (totalMemBytes > 0L) totalMemBytes / 1_000_000L else 0L
        val ramCap = when {
            totalRamMb >= 14_000L -> 1_048_576
            totalRamMb >= 11_000L -> 262_144
            totalRamMb >= 9_000L -> 65_536
            else -> 32_768
        }
        val bounded = minOf(MobiInferQwen4Spec.MODEL_MAX_CONTEXT_SIZE, ramCap)
        return if (lowVmem) minOf(bounded, MAX_LOW_VMEM_CONTEXT_SIZE) else bounded
    }

    fun alignContextSize(requested: Int, maxContextSize: Int): Int {
        val safeMax = maxContextSize.coerceAtLeast(MIN_CONTEXT_SIZE)
        val alignedMax = MIN_CONTEXT_SIZE + ((safeMax - MIN_CONTEXT_SIZE) / CONTEXT_SIZE_STEP) * CONTEXT_SIZE_STEP
        val clamped = requested.coerceIn(MIN_CONTEXT_SIZE, alignedMax)
        val offset = clamped - MIN_CONTEXT_SIZE
        val snapped = MIN_CONTEXT_SIZE + ((offset + CONTEXT_SIZE_STEP / 2) / CONTEXT_SIZE_STEP) * CONTEXT_SIZE_STEP
        return snapped.coerceIn(MIN_CONTEXT_SIZE, alignedMax)
    }

    fun computeMaxMemoryBudgetMb(totalMemBytes: Long): Int {
        if (totalMemBytes <= 0L) return MIN_MEMORY_BUDGET_MB
        val totalMb = (totalMemBytes / 1_000_000L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val reserveMb = maxOf(3_072, totalMb / 5)
        val usableMb = ((totalMb - reserveMb) / MEMORY_BUDGET_STEP_MB) * MEMORY_BUDGET_STEP_MB
        return usableMb.coerceAtLeast(MIN_MEMORY_BUDGET_MB)
    }

    private fun alignMaxBudget(maxMb: Int): Int {
        if (maxMb <= MIN_MEMORY_BUDGET_MB) return MIN_MEMORY_BUDGET_MB
        return MIN_MEMORY_BUDGET_MB +
            ((maxMb - MIN_MEMORY_BUDGET_MB) / MEMORY_BUDGET_STEP_MB) * MEMORY_BUDGET_STEP_MB
    }

    private fun alignBudget(rawMb: Int, maxMb: Int): Int {
        val ceiling = alignMaxBudget(maxMb)
        val clamped = rawMb.coerceIn(MIN_MEMORY_BUDGET_MB, ceiling)
        val offset = clamped - MIN_MEMORY_BUDGET_MB
        val rounded = ((offset + MEMORY_BUDGET_STEP_MB / 2) / MEMORY_BUDGET_STEP_MB) * MEMORY_BUDGET_STEP_MB
        return (MIN_MEMORY_BUDGET_MB + rounded).coerceIn(MIN_MEMORY_BUDGET_MB, ceiling)
    }

    fun effectiveMemoryBudgetMb(totalMemBytes: Long, elasticResizeEnabled: Boolean): Int {
        val maxMb = alignMaxBudget(computeMaxMemoryBudgetMb(totalMemBytes))
        return if (elasticResizeEnabled) maxMb else alignBudget(DEFAULT_MEMORY_BUDGET_MB, maxMb)
    }
}
