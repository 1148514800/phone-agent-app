package com.paos.phoneagent

import com.paos.agent.core.ChatRole
import com.paos.agent.core.ModelMessage
import com.paos.agent.core.ModelRequest
import com.paos.agent.core.ModelRoutingMode
import com.paos.agent.core.ModelToolDefinition
import com.paos.phoneagent.localmodel.LocalModelConfig
import com.paos.phoneagent.localmodel.LocalModelManager
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests for Phase 3.7 LocalModelManager format/header/corrupt-file validation
 * and LocalModelConfig default/bounds enforcement.
 */
class Phase37LocalModelAndRoutingUnitTest {

    @Test
    fun defaultConfigPreservesCloudModeAndSafeTokenBounds() {
        val cfg = LocalModelConfig()
        assertEquals(ModelRoutingMode.CLOUD, cfg.routingMode)
        assertEquals(false, cfg.allowCloudFallbackInLocalFirst)
        assertTrue(cfg.maxOutputTokens in LocalModelConfig.MIN_OUTPUT_TOKENS..LocalModelConfig.MAX_OUTPUT_TOKENS)
        assertTrue(cfg.maxContextTokens in LocalModelConfig.MIN_CONTEXT_TOKENS..LocalModelConfig.MAX_CONTEXT_TOKENS)
    }

    @Test
    fun localModelHeaderAndExtensionValidationRejectsCorruptOrTextFiles() {
        assertEquals("litertlm", LocalModelManager.extractSupportedExtension("Qwen2.5-1.5B-Instruct.litertlm"))
        assertEquals("task", LocalModelManager.extractSupportedExtension("model.TASK"))
        assertNull(LocalModelManager.extractSupportedExtension("model.gguf"))
        assertNull(LocalModelManager.extractSupportedExtension("script.sh"))

        // Valid LITERTLM magic passes
        val validLiteRtHeader = "LITERTLM\u0001\u0000\u0000\u0000\u0000\u0000\u0000\u0000".toByteArray(Charsets.US_ASCII)
        assertNull(LocalModelManager.validateModelHeader(validLiteRtHeader, validLiteRtHeader.size, "litertlm"))

        // HTML / JSON / random bytes masquerading as .litertlm are rejected
        val htmlBytes = "<!DOCTYPE html><html>404</html>".toByteArray(Charsets.UTF_8)
        assertNotNull(LocalModelManager.validateModelHeader(htmlBytes, htmlBytes.size, "litertlm"))

        val fakeBinary = "NOT_A_MODEL_HEADER_123456".toByteArray(Charsets.US_ASCII)
        assertNotNull(LocalModelManager.validateModelHeader(fakeBinary, fakeBinary.size, "litertlm"))

        // Valid ZIP magic passes .task; non-ZIP rejected
        val validZip = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x14, 0x00, 0x00, 0x00)
        assertNull(LocalModelManager.validateModelHeader(validZip, validZip.size, "task"))
        assertNotNull(LocalModelManager.validateModelHeader(fakeBinary, fakeBinary.size, "task"))
    }

    @Test
    fun displayNameAndSafeFileNameSanitizationWorks() {
        assertEquals(
            "Qwen2.5-1.5B-Instruct",
            LocalModelManager.deriveDisplayName("Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm")
        )
        assertEquals(
            "Gemma-3-1B-IT",
            LocalModelManager.deriveDisplayName("gemma-3-1b-it-int4.litertlm")
        )
        val sanitized = LocalModelManager.sanitizeFileName("../../evil name;rm.litertlm", "litertlm")
        assertTrue(!sanitized.contains("/"))
        assertTrue(!sanitized.contains(";"))
        assertTrue(sanitized.endsWith(".litertlm"))
    }

    @Test
    fun localToolResultDigestUnwrapsCloudEgressDataEnvelopeWhenSmallModelOmitsTitles() {
        val wrapped = com.paos.agent.core.CloudEgressClassifier.wrapUntrustedToolOutput(
            appId = "paos.notes",
            aapToolName = "notes.list",
            output = kotlinx.serialization.json.buildJsonObject {
                put(
                    "items",
                    kotlinx.serialization.json.JsonArray(
                        listOf(
                            kotlinx.serialization.json.buildJsonObject {
                                put("noteId", "n-1")
                                put("title", "AlphaNote381_Summary")
                            }
                        )
                    )
                )
                put("totalCount", 1)
                put("hasMore", false)
            },
            replayed = false,
            classification = com.paos.protocol.DataClassification.PRIVATE_CONTENT
        )
        val tmpDir = java.nio.file.Files.createTempDirectory("paos-digest-test").toFile()
        try {
            val mgr = com.paos.phoneagent.localmodel.LocalModelManager(
                context = null,
                settingsStore = com.paos.phoneagent.localmodel.LocalModelSettingsStore(null),
                modelsDirOverride = tmpDir,
                cacheDirOverride = tmpDir
            )
            val provider = com.paos.phoneagent.localmodel.LiteRtLocalModelProvider(mgr)
            val msgs = listOf(
                com.paos.agent.core.ModelMessage(com.paos.agent.core.ChatRole.USER, "请列出我的笔记"),
                com.paos.agent.core.ModelMessage(com.paos.agent.core.ChatRole.TOOL, wrapped, toolCallId = "tc-1", toolName = "notes__list")
            )
            val digest = provider.buildSupplementalToolResultDigest(msgs, "您有一条笔记。", "请列出我的笔记")
            assertTrue("Digest must unwrap 'data' envelope and include actual title: $digest", digest.contains("AlphaNote381_Summary"))
            val alreadyMentioned = provider.buildSupplementalToolResultDigest(msgs, "您的笔记：AlphaNote381_Summary", "请列出我的笔记")
            assertEquals("Digest must stay empty if model already cited all titles", "", alreadyMentioned)
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
