package com.paos.sdk

import android.app.Activity
import android.os.Build
import android.os.Bundle

/**
 * Zero-UI, signature-permission-protected trampoline Activity included in every PAOS Agent SDK APP.
 *
 * When a PAOS APP is in Android/OEM `stopped=true` state (e.g. after install or swipe-close on HyperOS/MIUI)
 * and background `bindService()` is blocked by OEM WakePath policies, Phone Agent (in foreground) invokes
 * `com.paos.action.WAKE_AAP_APP` to clear the stopped state and initialize the APP process, then this
 * Activity finishes immediately with zero animation and zero exposed data.
 */
class PaosAppWakeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
        finish()
    }
}
