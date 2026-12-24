package com.iris.localai.engine

/**
 * What goes into MNN's `thread_num`. On CPU it is the worker count; on OpenCL MNN reads it
 * as GPU mode bits, so it must be a fixed mode rather than the tier's thread count.
 * Kept in main source so shared unit tests can verify the rule for both flavours.
 */
object MnnThreadArg {
    /** MNN_GPU_TUNING_WIDE (MNNForwardType.h); llm.cpp adds BUFFER, producing the documented 68. */
    const val OPENCL_MODE_WIDE = 4
    fun forBackend(useGpu: Boolean, threads: Int): Int = if (useGpu) OPENCL_MODE_WIDE else threads.coerceIn(1, 8)
    /** Tuning level derived from thread_num on OpenCL, or null if zero / multiple bits are set. */
    fun openClTuning(threadNum: Int): String? {
        val bits = listOf(1 to "NONE", 2 to "HEAVY", 4 to "WIDE", 8 to "NORMAL", 16 to "FAST")
            .filter { threadNum and it.first != 0 }
        return bits.singleOrNull()?.second
    }
}
