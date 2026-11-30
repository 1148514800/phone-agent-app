package com.paos.protocol

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

data class ConformanceCaseResult(
    val caseId: String,
    val passed: Boolean,
    val failureReason: String? = null
)

/**
 * Transport-agnostic runner for tests/conformance/aap-v0.1-vectors.json.
 * Used identically by pure-JVM tests (InMemoryAapTransport) and Android tests (BinderAapTransport).
 */
object AapConformanceRunner {

    suspend fun runSuite(
        vectorsJson: String,
        transport: AapTransport,
        callerId: String = "conformance-caller"
    ): List<ConformanceCaseResult> {
        val root = AapCodec.json.parseToJsonElement(vectorsJson).jsonObject
        val cases = root["cases"]?.jsonArray ?: error("Conformance suite missing 'cases' array")

        return cases.map { caseElem ->
            val obj = caseElem.jsonObject
            val caseId = obj.getValue("id").jsonPrimitive.content
            val grantedPermissions = obj["grantedPermissions"]?.jsonArray
                ?.map { it.jsonPrimitive.content }
                ?.toSet()
                ?: emptySet()
            val rawRequest = obj.getValue("rawRequest").jsonPrimitive.content
            val expect = obj.getValue("expect").jsonObject

            try {
                val rawResponse = transport.sendRaw(
                    requestJson = rawRequest,
                    caller = CallerContext(callerId = callerId, grantedPermissions = grantedPermissions)
                )
                val envelope = AapCodec.parseResponse(rawResponse)
                verifyExpectation(caseId, expect, envelope)
                ConformanceCaseResult(caseId = caseId, passed = true)
            } catch (e: AssertionError) {
                ConformanceCaseResult(caseId = caseId, passed = false, failureReason = e.message)
            } catch (e: Exception) {
                ConformanceCaseResult(caseId = caseId, passed = false, failureReason = "${e::class.simpleName}: ${e.message}")
            }
        }
    }

    private fun verifyExpectation(caseId: String, expect: JsonObject, envelope: AapResponseEnvelope) {
        val expectedId: JsonElement = expect["id"] ?: JsonNull
        if (envelope.id != expectedId) {
            throw AssertionError("[$caseId] expected id=$expectedId, got ${envelope.id}")
        }

        val expectError = expect.getValue("isError").jsonPrimitive.boolean
        if (expectError != envelope.isError) {
            throw AssertionError("[$caseId] expected isError=$expectError, got isError=${envelope.isError} (error=${envelope.error}, result=${envelope.result})")
        }

        if (expectError) {
            val err = envelope.error ?: throw AssertionError("[$caseId] missing error object")
            expect["errorCode"]?.jsonPrimitive?.int?.let { expectedCode ->
                if (err.code != expectedCode) {
                    throw AssertionError("[$caseId] expected errorCode=$expectedCode, got ${err.code}")
                }
            }
            expect["errorType"]?.jsonPrimitive?.content?.let { expectedType ->
                if (err.data.errorType != expectedType) {
                    throw AssertionError("[$caseId] expected errorType=$expectedType, got ${err.data.errorType}")
                }
            }
        } else {
            val result = envelope.result ?: throw AssertionError("[$caseId] missing result object")
            expect["resultFields"]?.jsonObject?.forEach { (k, v) ->
                if (result[k] != v) {
                    throw AssertionError("[$caseId] result['$k'] expected=$v, got=${result[k]}")
                }
            }
            expect["resultHasKeys"]?.jsonArray?.forEach { keyElem ->
                val key = keyElem.jsonPrimitive.content
                if (!result.containsKey(key)) {
                    throw AssertionError("[$caseId] result missing key '$key'")
                }
            }
            expect["expectedToolNames"]?.jsonArray?.let { expectedTools ->
                val actualTools = result["tools"]?.jsonArray
                    ?.map { it.jsonObject.getValue("name").jsonPrimitive.content }
                    ?.toSet()
                    ?: emptySet()
                expectedTools.forEach { toolElem ->
                    val name = toolElem.jsonPrimitive.content
                    if (name !in actualTools) {
                        throw AssertionError("[$caseId] expected tool '$name' not in $actualTools")
                    }
                }
            }
            val output = result["output"] as? JsonObject
            expect["outputHasKeys"]?.jsonArray?.forEach { keyElem ->
                val key = keyElem.jsonPrimitive.content
                if (output == null || !output.containsKey(key)) {
                    throw AssertionError("[$caseId] output missing key '$key'")
                }
            }
            expect["outputFields"]?.jsonObject?.forEach { (k, v) ->
                if (output == null || output[k] != v) {
                    throw AssertionError("[$caseId] output['$k'] expected=$v, got=${output?.get(k)}")
                }
            }
        }
    }
}
