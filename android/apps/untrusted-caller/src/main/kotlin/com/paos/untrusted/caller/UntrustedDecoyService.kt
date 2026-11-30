package com.paos.untrusted.caller

import android.app.Service
import android.content.Intent
import android.os.IBinder

class UntrustedDecoyService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null
}
