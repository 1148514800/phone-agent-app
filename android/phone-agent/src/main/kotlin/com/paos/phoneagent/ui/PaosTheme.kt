package com.paos.phoneagent.ui

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.graphics.Color
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

enum class ThemePreference(val storageId: String) {
    SYSTEM("system"),
    LIGHT("light"),
    DARK("dark");

    companion object {
        fun fromStorageId(id: String?): ThemePreference =
            entries.firstOrNull { it.storageId == id } ?: SYSTEM
    }
}

enum class ExecutionAuthorityLevel(val storageId: String) {
    STANDARD("standard"),
    AUTO_APPROVE_WRITES("auto_writes"),
    FULL_AUTONOMOUS("full_autonomous");

    companion object {
        fun fromStorageId(id: String?): ExecutionAuthorityLevel =
            entries.firstOrNull { it.storageId == id } ?: STANDARD
    }
}

class ThemeSettingsStore(
    context: Context?,
    prefsOverride: SharedPreferences? = null
) {
    private val prefs: SharedPreferences? =
        prefsOverride ?: context?.applicationContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val authorityLock = Any()

    private val _preference = MutableStateFlow(
        ThemePreference.fromStorageId(prefs?.getString(KEY_THEME_PREF, ThemePreference.SYSTEM.storageId))
    )
    val preference: StateFlow<ThemePreference> = _preference.asStateFlow()

    private val _simpleMode = MutableStateFlow(prefs?.getBoolean(KEY_SIMPLE_MODE, false) ?: false)
    val simpleMode: StateFlow<Boolean> = _simpleMode.asStateFlow()

    /** True if the previous process left `full_autonomous` persisted; never auto-restores max authority! */
    val persistedWasFullAutonomousOnStartup: Boolean

    private val _authorityLevel: MutableStateFlow<ExecutionAuthorityLevel>
    val authorityLevel: StateFlow<ExecutionAuthorityLevel>

    private val _needsFullAutonomousReconfirmation: MutableStateFlow<Boolean>
    val needsFullAutonomousReconfirmation: StateFlow<Boolean>

    private val _authorityPersistenceError = MutableStateFlow<String?>(null)
    val authorityPersistenceError: StateFlow<String?> = _authorityPersistenceError.asStateFlow()

    init {
        val storedLevel = ExecutionAuthorityLevel.fromStorageId(
            prefs?.getString(KEY_AUTHORITY_LEVEL, ExecutionAuthorityLevel.STANDARD.storageId)
        )
        persistedWasFullAutonomousOnStartup = storedLevel == ExecutionAuthorityLevel.FULL_AUTONOMOUS
        // Phase 3.8.2 Section 4: Never auto-restore FULL_AUTONOMOUS across process restarts;
        // converge to STANDARD and require explicit in-process reconfirmation.
        val initialRuntimeLevel = if (persistedWasFullAutonomousOnStartup) {
            ExecutionAuthorityLevel.STANDARD
        } else {
            storedLevel
        }
        _authorityLevel = MutableStateFlow(initialRuntimeLevel)
        authorityLevel = _authorityLevel.asStateFlow()
        _needsFullAutonomousReconfirmation = MutableStateFlow(persistedWasFullAutonomousOnStartup)
        needsFullAutonomousReconfirmation = _needsFullAutonomousReconfirmation.asStateFlow()
    }

    fun setPreference(pref: ThemePreference) {
        prefs?.edit()?.putString(KEY_THEME_PREF, pref.storageId)?.commit()
        _preference.value = pref
    }

    fun setSimpleMode(enabled: Boolean) {
        prefs?.edit()?.putBoolean(KEY_SIMPLE_MODE, enabled)?.commit()
        _simpleMode.value = enabled
    }

    // A failed SharedPreferences commit can still update its in-process map. A fresh
    // nonce forces the next identical mode selection to perform a real disk write.
    private fun persistAuthority(level: ExecutionAuthorityLevel): Boolean = runCatching {
        prefs?.edit()
            ?.putString(KEY_AUTHORITY_LEVEL, level.storageId)
            ?.putString(KEY_AUTHORITY_NONCE, UUID.randomUUID().toString())
            ?.commit() == true
    }.getOrDefault(false)

    /**
     * Updates [ExecutionAuthorityLevel] with fail-closed persistence semantics (Phase 3.8.2 Section 4):
     * - Enabling FULL_AUTONOMOUS or AUTO_APPROVE_WRITES requires durable `commit() == true`;
     *   if commit fails, runtime stays fail-closed at STANDARD (never silently enabled).
     * - Downgrading from FULL_AUTONOMOUS converges runtime IMMEDIATELY; if commit fails,
     *   runtime converges to STANDARD (never reverting back to FULL_AUTONOMOUS) and records an error.
     */
    fun setAuthorityLevel(level: ExecutionAuthorityLevel): Result<ExecutionAuthorityLevel> = synchronized(authorityLock) {
        val previous = _authorityLevel.value
        val isDowngradeFromFull = previous == ExecutionAuthorityLevel.FULL_AUTONOMOUS &&
            level != ExecutionAuthorityLevel.FULL_AUTONOMOUS

        if (isDowngradeFromFull) {
            // Immediately stop Full Autonomous execution BEFORE disk persistence completes
            _authorityLevel.value = ExecutionAuthorityLevel.STANDARD
        }

        if (!persistAuthority(level)) {
            // Fail-closed: NEVER leave FULL_AUTONOMOUS enabled when persistence fails!
            _authorityLevel.value = ExecutionAuthorityLevel.STANDARD
            _authorityPersistenceError.value = AUTHORITY_WRITE_FAILED
            // Theme preferences share this file. Do not let their next write flush a
            // failed AUTO_APPROVE_WRITES selection from the preferences memory map.
            persistAuthority(ExecutionAuthorityLevel.STANDARD)
            return Result.failure(IllegalStateException(AUTHORITY_WRITE_FAILED))
        }

        _authorityLevel.value = level
        _needsFullAutonomousReconfirmation.value = false
        _authorityPersistenceError.value = null
        Result.success(level)
    }

    /**
     * Fail-closed runtime convergence used when ledger persistence or cleanup fails.
     */
    fun forceConvergeToStandardOnError(errorMessage: String) = synchronized(authorityLock) {
        _authorityLevel.value = ExecutionAuthorityLevel.STANDARD
        _authorityPersistenceError.value = errorMessage
        persistAuthority(ExecutionAuthorityLevel.STANDARD)
    }

    fun recordAuthorityError(errorMessage: String?) = synchronized(authorityLock) {
        _authorityPersistenceError.value = errorMessage
    }

    fun dismissFullAutonomousReconfirmation(): Boolean = synchronized(authorityLock) {
        if (!_needsFullAutonomousReconfirmation.value) return true
        if (!persistAuthority(ExecutionAuthorityLevel.STANDARD)) {
            _authorityPersistenceError.value = AUTHORITY_WRITE_FAILED
            return false
        }
        _needsFullAutonomousReconfirmation.value = false
        if (_authorityPersistenceError.value == AUTHORITY_WRITE_FAILED) _authorityPersistenceError.value = null
        true
    }

    companion object {
        const val PREFS_NAME = "paos_ui_preferences_v1"
        const val KEY_THEME_PREF = "theme_preference_v1"
        const val KEY_SIMPLE_MODE = "simple_mode_v1"
        const val KEY_AUTHORITY_LEVEL = "execution_authority_level_v1"
        private const val KEY_AUTHORITY_NONCE = "execution_authority_commit_nonce"
        private const val AUTHORITY_WRITE_FAILED = "authority_persistence_failed"
    }
}

val LocalSimpleMode = compositionLocalOf { false }

private val PaosLightColorScheme = lightColorScheme(
    primary = Color(0xFF1D4ED8),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFDBEAFE),
    onPrimaryContainer = Color(0xFF1E3A8A),
    secondary = Color(0xFF0F766E),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFCCFBF1),
    onSecondaryContainer = Color(0xFF115E59),
    tertiary = Color(0xFF6D28D9),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFEDE9FE),
    onTertiaryContainer = Color(0xFF4C1D95),
    background = Color(0xFFF6F8FC),
    onBackground = Color(0xFF0F172A),
    surface = Color(0xFFF6F8FC),
    onSurface = Color(0xFF0F172A),
    surfaceVariant = Color(0xFFE7ECF5),
    onSurfaceVariant = Color(0xFF475569),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF8FAFC),
    surfaceContainer = Color(0xFFF1F5F9),
    surfaceContainerHigh = Color(0xFFE2E8F0),
    outline = Color(0xFFCBD5E1),
    error = Color(0xFFB91C1C),
    onError = Color.White,
    errorContainer = Color(0xFFFEF2F2),
    onErrorContainer = Color(0xFF991B1B)
)

private val PaosDarkColorScheme = darkColorScheme(
    primary = Color(0xFF93C5FD),
    onPrimary = Color(0xFF0F295C),
    primaryContainer = Color(0xFF1E3A8A),
    onPrimaryContainer = Color(0xFFDBEAFE),
    secondary = Color(0xFF5EEAD4),
    onSecondary = Color(0xFF083A36),
    secondaryContainer = Color(0xFF115E59),
    onSecondaryContainer = Color(0xFFCCFBF1),
    tertiary = Color(0xFFC4B5FD),
    onTertiary = Color(0xFF2E1065),
    tertiaryContainer = Color(0xFF4C1D95),
    onTertiaryContainer = Color(0xFFEDE9FE),
    background = Color(0xFF0B1120),
    onBackground = Color(0xFFE2E8F0),
    surface = Color(0xFF0F172A),
    onSurface = Color(0xFFE2E8F0),
    surfaceVariant = Color(0xFF1E293B),
    onSurfaceVariant = Color(0xFF94A3B8),
    surfaceContainerLowest = Color(0xFF151F33),
    surfaceContainerLow = Color(0xFF18243A),
    surfaceContainer = Color(0xFF1E293B),
    surfaceContainerHigh = Color(0xFF263449),
    outline = Color(0xFF334155),
    error = Color(0xFFF87171),
    onError = Color(0xFF450A0A),
    errorContainer = Color(0xFF3F1518),
    onErrorContainer = Color(0xFFFECACA)
)

@Composable
fun PaosTheme(
    preference: ThemePreference,
    simpleMode: Boolean = false,
    content: @Composable () -> Unit
) {
    val isDark = when (preference) {
        ThemePreference.SYSTEM -> isSystemInDarkTheme()
        ThemePreference.LIGHT -> false
        ThemePreference.DARK -> true
    }
    CompositionLocalProvider(LocalSimpleMode provides simpleMode) {
        MaterialTheme(
            colorScheme = if (isDark) PaosDarkColorScheme else PaosLightColorScheme,
            content = content
        )
    }
}

@Composable
fun isPaosDarkTheme(): Boolean =
    MaterialTheme.colorScheme.surface == PaosDarkColorScheme.surface

@Composable
fun paosCardContainerColor(): Color = MaterialTheme.colorScheme.surfaceContainerLowest

@Composable
fun paosSubtleContainerColor(): Color = MaterialTheme.colorScheme.surfaceContainer

@Composable
fun paosSuccessContainerColor(): Color =
    if (isPaosDarkTheme()) Color(0xFF0E2F24) else Color(0xFFECFDF5)

@Composable
fun paosSuccessContentColor(): Color =
    if (isPaosDarkTheme()) Color(0xFF6EE7B7) else Color(0xFF065F46)

@Composable
fun paosWarningContainerColor(): Color =
    if (isPaosDarkTheme()) Color(0xFF38240E) else Color(0xFFFEF3C7)

@Composable
fun paosWarningContentColor(): Color =
    if (isPaosDarkTheme()) Color(0xFFFCD34D) else Color(0xFF92400E)

@Composable
fun paosInfoContainerColor(): Color =
    if (isPaosDarkTheme()) Color(0xFF172B4D) else Color(0xFFEFF6FF)

@Composable
fun paosInfoContentColor(): Color =
    if (isPaosDarkTheme()) Color(0xFF93C5FD) else Color(0xFF1E40AF)

@Composable
fun paosDangerContainerColor(): Color =
    if (isPaosDarkTheme()) Color(0xFF3F1518) else Color(0xFFFEF2F2)

@Composable
fun paosDangerContentColor(): Color =
    if (isPaosDarkTheme()) Color(0xFFFCA5A5) else Color(0xFF991B1B)
