package com.paos.phoneagent.localmodel

import android.content.Context
import kotlinx.serialization.json.Json

/**
 * Persists user-selected hybrid routing mode, local model runtime parameters,
 * and imported local model metadata in private SharedPreferences.
 *
 * Uses synchronous `commit()` for metadata persistence so transactional model import/replacement
 * only cleans up backup/old files after durable metadata commit succeeds.
 * Never stores API keys, user chat messages, or private memories.
 */
open class LocalModelSettingsStore(context: Context?) {

    private val prefs = context?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    open fun loadConfig(): LocalModelConfig {
        val raw = prefs?.getString(KEY_CONFIG, null) ?: return LocalModelConfig()
        // Gracefully migrate legacy persisted AUTO / LOCAL_FIRST routingMode values to CLOUD
        val migrated = raw
            .replace("\"routingMode\":\"AUTO\"", "\"routingMode\":\"CLOUD\"")
            .replace("\"routingMode\":\"LOCAL_FIRST\"", "\"routingMode\":\"CLOUD\"")
            .replace("\"routingMode\": \"AUTO\"", "\"routingMode\": \"CLOUD\"")
            .replace("\"routingMode\": \"LOCAL_FIRST\"", "\"routingMode\": \"CLOUD\"")
        return runCatching {
            json.decodeFromString(LocalModelConfig.serializer(), migrated)
        }.getOrDefault(LocalModelConfig())
    }

    open fun saveConfig(config: LocalModelConfig): Boolean {
        val sanitized = config.copy(
            maxOutputTokens = config.maxOutputTokens.coerceIn(
                LocalModelConfig.MIN_OUTPUT_TOKENS,
                LocalModelConfig.MAX_OUTPUT_TOKENS
            ),
            maxContextTokens = config.maxContextTokens.coerceIn(
                LocalModelConfig.MIN_CONTEXT_TOKENS,
                LocalModelConfig.MAX_CONTEXT_TOKENS
            )
        )
        return prefs?.edit()
            ?.putString(KEY_CONFIG, json.encodeToString(LocalModelConfig.serializer(), sanitized))
            ?.commit() ?: true
    }

    open fun loadMetadata(): LocalModelMetadata? {
        val raw = prefs?.getString(KEY_METADATA, null) ?: return null
        return runCatching {
            json.decodeFromString(LocalModelMetadata.serializer(), raw)
        }.getOrNull()
    }

    open fun saveMetadata(metadata: LocalModelMetadata?): Boolean {
        val editor = prefs?.edit() ?: return true
        if (metadata == null) {
            editor.remove(KEY_METADATA)
        } else {
            editor.putString(KEY_METADATA, json.encodeToString(LocalModelMetadata.serializer(), metadata))
        }
        return editor.commit()
    }

    companion object {
        private const val PREFS_NAME = "paos_local_model_settings"
        private const val KEY_CONFIG = "local_model_config_v1"
        private const val KEY_METADATA = "local_model_metadata_v1"
    }
}
