package com.paos.phoneagent.ui

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Persists first-launch onboarding completion state (Phase 3.8 Section 10).
 *
 * Upgrade safety:
 * - If existing user state is detected on launch (e.g., upgrading from v0.4.7.2 -> v0.4.8 where
 *   model config, local model, app grants, call history, paired devices, tasks, memories, or
 *   conversations already exist), onboarding is automatically marked completed without wiping data
 *   or interrupting the upgraded user.
 */
class OnboardingStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val _completed = MutableStateFlow(prefs.getBoolean(KEY_COMPLETED, false))
    val completed: StateFlow<Boolean> = _completed.asStateFlow()

    fun isCompleted(): Boolean = _completed.value

    fun markCompleted() {
        prefs.edit().putBoolean(KEY_COMPLETED, true).commit()
        _completed.value = true
    }

    /**
     * Automatically skips first-launch onboarding if pre-existing user state from an earlier PAOS
     * version or prior usage is detected.
     */
    fun autoCompleteIfUpgradedUser(hasExistingUserState: Boolean) {
        if (!_completed.value && hasExistingUserState) {
            markCompleted()
        }
    }

    /**
     * Explicitly resets onboarding state (used by "Setup Guide" replay or dedicated onboarding E2E tests).
     */
    fun resetForReplay() {
        prefs.edit().putBoolean(KEY_COMPLETED, false).commit()
        _completed.value = false
    }

    companion object {
        private const val PREFS_NAME = "paos_ui_preferences_v1"
        private const val KEY_COMPLETED = "onboarding_completed_v1"
    }
}
