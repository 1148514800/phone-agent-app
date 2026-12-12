package com.paos.phoneagent.localmodel

import android.content.Context
import android.content.SharedPreferences
import com.paos.agent.core.ModelRoutingMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * Persists user-selected model routing mode, local model runtime parameters,
 * and imported local model metadata in private SharedPreferences.
 *
 * Phase 3.8.2 Section 5 — Reliable fail-closed JSON migration:
 * - Parses stored config using structured JSON AST (never fragile string `.replace()`).
 * - Legacy `CLOUD` -> `CLOUD`, `LOCAL` -> `LOCAL`, `LOCAL_FIRST` -> `LOCAL`, `AUTO` -> `LOCAL`
 *   with a one-time upgrade notice allowing the user to actively switch to Cloud if desired.
 * - Unknown mode values, corrupted JSON, or migration persistence failure ALWAYS fail-closed
 *   to strict `ModelRoutingMode.LOCAL` (never silently expanding cloud access).
 * - Preserves all other runtime parameters (`backend`, `maxOutputTokens`, `maxContextTokens`,
 *   `temperature`, `autoLoadOnUse`).
 * - Never stores API keys, user chat messages, or private memories.
 */
open class LocalModelSettingsStore(
    context: Context?,
    prefsOverride: SharedPreferences? = null
) {

    private val prefs: SharedPreferences? =
        prefsOverride ?: context?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val _pendingAutoModeMigrationNotice = MutableStateFlow(
        prefs?.getBoolean(KEY_AUTO_MIGRATION_NOTICE_PENDING, false) ?: false
    )
    val pendingAutoModeMigrationNotice: StateFlow<Boolean> = _pendingAutoModeMigrationNotice.asStateFlow()

    open fun loadConfig(): LocalModelConfig {
        val raw = prefs?.getString(KEY_CONFIG, null) ?: return LocalModelConfig()
        val parsedObj = runCatching {
            json.parseToJsonElement(raw) as? JsonObject
        }.getOrNull() ?: return LocalModelConfig(
            routingMode = ModelRoutingMode.LOCAL,
            allowCloudFallbackInLocalFirst = false
        )

        val rawMode = (parsedObj["routingMode"] as? JsonPrimitive)
            ?.takeIf { it.isString }
            ?.contentOrNull
            ?.trim()

        val (resolvedMode, needsMigrationPersist, migratedFromAuto) = when (rawMode) {
            "CLOUD" -> Triple(ModelRoutingMode.CLOUD, false, false)
            "LOCAL" -> Triple(ModelRoutingMode.LOCAL, false, false)
            "LOCAL_FIRST" -> Triple(ModelRoutingMode.LOCAL, true, false)
            "AUTO" -> Triple(ModelRoutingMode.LOCAL, true, true)
            else -> Triple(ModelRoutingMode.LOCAL, true, false) // Unknown / missing mode -> fail-closed LOCAL
        }

        val backendRaw = (parsedObj["backend"] as? JsonPrimitive)
            ?.takeIf { it.isString }
            ?.contentOrNull
            ?.trim()
        val backend = LocalInferenceBackend.entries.firstOrNull { it.name == backendRaw }
            ?: LocalInferenceBackend.CPU

        val maxOutputTokens = (parsedObj["maxOutputTokens"] as? JsonPrimitive)
            ?.intOrNull
            ?.coerceIn(LocalModelConfig.MIN_OUTPUT_TOKENS, LocalModelConfig.MAX_OUTPUT_TOKENS)
            ?: LocalModelConfig.DEFAULT_MAX_OUTPUT_TOKENS

        val maxContextTokens = (parsedObj["maxContextTokens"] as? JsonPrimitive)
            ?.intOrNull
            ?.coerceIn(LocalModelConfig.MIN_CONTEXT_TOKENS, LocalModelConfig.MAX_CONTEXT_TOKENS)
            ?: LocalModelConfig.DEFAULT_MAX_CONTEXT_TOKENS

        val migratedConfig = LocalModelConfig(
            routingMode = resolvedMode,
            allowCloudFallbackInLocalFirst = false,
            backend = backend,
            maxOutputTokens = maxOutputTokens,
            maxContextTokens = maxContextTokens
        )

        if (needsMigrationPersist) {
            val alreadyShownAutoNotice = prefs?.getBoolean(KEY_AUTO_MIGRATION_DONE, false) ?: false
            val shouldShowNotice = migratedFromAuto && !alreadyShownAutoNotice
            val encoded = json.encodeToString(LocalModelConfig.serializer(), migratedConfig)
            val committed = runCatching {
                prefs?.edit()?.apply {
                    putString(KEY_CONFIG, encoded)
                    if (shouldShowNotice) {
                        putBoolean(KEY_AUTO_MIGRATION_NOTICE_PENDING, true)
                        putBoolean(KEY_AUTO_MIGRATION_DONE, true)
                    }
                }?.commit() ?: true
            }.getOrDefault(false)
            if (shouldShowNotice) {
                _pendingAutoModeMigrationNotice.value = true
            }
            if (!committed) {
                // Fail-closed: NEVER fall back to CLOUD when migration persistence fails
                return migratedConfig.copy(
                    routingMode = ModelRoutingMode.LOCAL,
                    allowCloudFallbackInLocalFirst = false
                )
            }
        }

        return migratedConfig
    }

    open fun dismissAutoModeMigrationNotice(): Boolean {
        _pendingAutoModeMigrationNotice.value = false
        return runCatching {
            prefs?.edit()
                ?.putBoolean(KEY_AUTO_MIGRATION_NOTICE_PENDING, false)
                ?.putBoolean(KEY_AUTO_MIGRATION_DONE, true)
                ?.commit() ?: true
        }.getOrDefault(false)
    }

    open fun saveConfig(config: LocalModelConfig): Boolean {
        val sanitized = config.copy(
            allowCloudFallbackInLocalFirst = false,
            maxOutputTokens = config.maxOutputTokens.coerceIn(
                LocalModelConfig.MIN_OUTPUT_TOKENS,
                LocalModelConfig.MAX_OUTPUT_TOKENS
            ),
            maxContextTokens = config.maxContextTokens.coerceIn(
                LocalModelConfig.MIN_CONTEXT_TOKENS,
                LocalModelConfig.MAX_CONTEXT_TOKENS
            )
        )
        return runCatching {
            prefs?.edit()
                ?.putString(KEY_CONFIG, json.encodeToString(LocalModelConfig.serializer(), sanitized))
                ?.commit() ?: true
        }.getOrDefault(false)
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
        return runCatching { editor.commit() }.getOrDefault(false)
    }

    companion object {
        const val PREFS_NAME = "paos_local_model_settings"
        const val KEY_CONFIG = "local_model_config_v1"
        const val KEY_METADATA = "local_model_metadata_v1"
        const val KEY_AUTO_MIGRATION_NOTICE_PENDING = "auto_mode_migration_notice_pending_v1"
        const val KEY_AUTO_MIGRATION_DONE = "auto_mode_migration_done_v1"
    }
}
