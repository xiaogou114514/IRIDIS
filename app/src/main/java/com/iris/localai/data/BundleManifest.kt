package com.iris.localai.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.io.IOException

/**
 * Declarative description of a downloadable multi-file model package.
 *
 * The package downloader consumes this specification; model-specific filenames and directory
 * layouts belong in catalog entries, not in downloader implementation.
 */
data class BundleSpec(
    val manifestPath: String,
    val manifestFormat: ManifestFormat,
    val primaryFile: String,
    val requiredFiles: Set<String>,
    val optionalFiles: Set<String> = emptySet(),
    val checksumAlgorithm: ChecksumAlgorithm = ChecksumAlgorithm.SHA256,
) {
    init {
        require(manifestPath.isSafeBundlePath()) { "Unsafe manifest path: $manifestPath" }
        require(primaryFile.isSafeBundlePath()) { "Unsafe primary file path: $primaryFile" }
        require(requiredFiles.isNotEmpty()) { "A bundle must declare required files" }
        require(primaryFile in requiredFiles) { "Primary file must be required" }
        (requiredFiles + optionalFiles).forEach {
            require(it.isSafeBundlePath()) { "Unsafe bundle file path: $it" }
        }
        require(requiredFiles.intersect(optionalFiles).isEmpty()) { "A file cannot be both required and optional" }
        require(manifestPath !in requiredFiles && manifestPath !in optionalFiles) {
            "Manifest cannot also be a payload file"
        }
    }
}

enum class ManifestFormat { SHA256SUMS, JSON_FILES }
enum class ChecksumAlgorithm { SHA256 }

/** Parsed manifest entry. Size is optional because some checksum formats do not carry it. */
data class BundleManifestEntry(val path: String, val checksum: String, val sizeBytes: Long? = null)

object BundleManifestParser {
    private val sha256Line = Regex("^([0-9a-fA-F]{64})\\s+[* ]?(.+?)\\s*$")
    private val sha256 = Regex("^[0-9a-fA-F]{64}$")

    @Throws(IOException::class)
    fun parse(text: String, format: ManifestFormat, algorithm: ChecksumAlgorithm): Map<String, BundleManifestEntry> {
        if (algorithm != ChecksumAlgorithm.SHA256) throw IOException("Unsupported checksum algorithm: $algorithm")
        val entries = when (format) {
            ManifestFormat.SHA256SUMS -> parseSha256Sums(text)
            ManifestFormat.JSON_FILES -> parseJsonFiles(text)
        }
        if (entries.isEmpty()) throw IOException("Bundle manifest is empty")
        val result = linkedMapOf<String, BundleManifestEntry>()
        for (entry in entries) {
            if (!entry.path.isSafeBundlePath()) throw IOException("Unsafe path in bundle manifest: ${entry.path}")
            if (!sha256.matches(entry.checksum)) throw IOException("Invalid SHA-256 for ${entry.path}")
            if (entry.sizeBytes != null && entry.sizeBytes < 0L) throw IOException("Invalid size for ${entry.path}")
            if (result.put(entry.path, entry.copy(checksum = entry.checksum.lowercase())) != null) {
                throw IOException("Duplicate bundle manifest path: ${entry.path}")
            }
        }
        return result
    }

    private fun parseSha256Sums(text: String): List<BundleManifestEntry> = text.lineSequence().mapIndexedNotNull { index, raw ->
        val line = raw.trim()
        if (line.isEmpty() || line.startsWith("#")) return@mapIndexedNotNull null
        val match = sha256Line.matchEntire(line) ?: throw IOException("SHA256SUMS line ${index + 1} has invalid format")
        BundleManifestEntry(match.groupValues[2].removePrefix("./"), match.groupValues[1])
    }.toList()

    private fun parseJsonFiles(text: String): List<BundleManifestEntry> = try {
        val files = Json.parseToJsonElement(text).jsonObject["files"]?.jsonArray
            ?: throw IOException("JSON manifest must contain a files array")
        files.map { value ->
            val obj = value.jsonObject
            val path = obj["path"]?.jsonPrimitive?.content
                ?: throw IOException("JSON manifest file entry has no path")
            val checksum = obj["sha256"]?.jsonPrimitive?.content
                ?: throw IOException("JSON manifest file entry has no sha256")
            val size = obj["size"]?.jsonPrimitive?.content?.let { it.toLongOrNull() ?: throw IOException("Invalid file size for $path") }
            BundleManifestEntry(path.removePrefix("./"), checksum, size)
        }
    } catch (e: IOException) {
        throw e
    } catch (e: Exception) {
        throw IOException("Invalid JSON bundle manifest", e)
    }
}

/** Reject absolute paths, traversal, empty segments, and platform-specific separators. */
internal fun String.isSafeBundlePath(): Boolean =
    isNotBlank() && !startsWith('/') && '\\' !in this &&
        split('/').none { it.isEmpty() || it == "." || it == ".." }

/** Resolve a manifest-relative path and create its parent directories before download. */
fun bundleTarget(root: File, relativePath: String): File {
    if (!relativePath.isSafeBundlePath()) throw IOException("Unsafe bundle path: $relativePath")
    val target = File(root, relativePath)
    val parent = target.parentFile
    if (parent != null && !parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
        throw IOException("Cannot create bundle directory: ${parent.path}")
    }
    return target
}
