package com.mobiinfer.demo

import java.io.File

internal data class HtpInitDecision(
    val allowHtp: Boolean,
    val probePath: String,
    val interruptedProbeFallback: Boolean,
)

/** Persistent first-probe marker to avoid repeating a DSP initialization crash loop. */
internal class HtpProbeLog(private val directory: File) {
    val pending = File(directory, "htp-probe.pending")
    private val completed = File(directory, "htp-probe.pending.done")

    fun resolve(mediaTek: Boolean): HtpInitDecision {
        if (mediaTek) return HtpInitDecision(false, "", false)
        if (pending.isFile) return HtpInitDecision(false, "", true)
        return HtpInitDecision(true, pending.absolutePath, false)
    }

    fun clearInterruptedProbe(): Boolean =
        runCatching { pending.isFile && pending.delete() }.getOrDefault(false)

    fun diagnosticText(): String {
        val source = if (pending.isFile) pending else completed
        if (!source.isFile) return ""
        return runCatching {
            source.inputStream().use { input ->
                val bytes = ByteArray(8 * 1024)
                val count = input.read(bytes).coerceAtLeast(0)
                val state = if (source == pending) "interrupted" else "completed"
                "HTP probe " + state + " (" + source.lastModified() + "):\n" +
                    String(bytes, 0, count, Charsets.UTF_8)
            }
        }.getOrDefault("")
    }
}
