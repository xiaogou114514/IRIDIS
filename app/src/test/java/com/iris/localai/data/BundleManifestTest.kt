package com.iris.localai.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class BundleManifestTest {
    private val hashA = "a".repeat(64)
    private val hashB = "b".repeat(64)

    @Test fun parsesSha256SumsAndNormalizesPaths() {
        val parsed = BundleManifestParser.parse(
            "# generated\\n$hashA  ./models/main.gguf\\n$hashB *experts/layer_000.bin\\n",
            ManifestFormat.SHA256SUMS,
            ChecksumAlgorithm.SHA256,
        )
        assertEquals(setOf("models/main.gguf", "experts/layer_000.bin"), parsed.keys)
        assertEquals(hashA, parsed.getValue("models/main.gguf").checksum)
    }

    @Test fun parsesJsonFilesManifest() {
        val parsed = BundleManifestParser.parse(
            """{"files":[{"path":"./model.gguf","sha256":"$hashA","size":123},{"path":"weights/layer.bin","sha256":"$hashB"}]}""",
            ManifestFormat.JSON_FILES,
            ChecksumAlgorithm.SHA256,
        )
        assertEquals(123L, parsed.getValue("model.gguf").sizeBytes)
        assertEquals(hashB, parsed.getValue("weights/layer.bin").checksum)
    }

    @Test fun rejectsDuplicateAndUnsafeManifestPaths() {
        assertThrows(IllegalArgumentException::class.java) {
            BundleManifestParser.parse(
                "$hashA  model.gguf\\n$hashB  model.gguf",
                ManifestFormat.SHA256SUMS,
                ChecksumAlgorithm.SHA256,
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            BundleSpec("SHA256SUMS", ManifestFormat.SHA256SUMS, "../model.gguf", setOf("../model.gguf"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            BundleSpec("SHA256SUMS", ManifestFormat.SHA256SUMS, "model.gguf", setOf("model.gguf"), setOf("model.gguf"))
        }
    }

    @Test fun rejectsMalformedChecksumsAndTraversal() {
        assertThrows(java.io.IOException::class.java) {
            BundleManifestParser.parse("not-a-checksum  model.gguf", ManifestFormat.SHA256SUMS, ChecksumAlgorithm.SHA256)
        }
        assertThrows(java.io.IOException::class.java) {
            BundleManifestParser.parse("$hashA  ../escape.bin", ManifestFormat.SHA256SUMS, ChecksumAlgorithm.SHA256)
        }
    }

    @Test fun bundleRequiresPrimaryFileToBeRequired() {
        assertThrows(IllegalArgumentException::class.java) {
            BundleSpec("manifest.json", ManifestFormat.JSON_FILES, "model.gguf", setOf("weights.bin"))
        }
    }
}
