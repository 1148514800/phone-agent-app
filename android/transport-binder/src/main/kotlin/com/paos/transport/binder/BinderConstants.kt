package com.paos.transport.binder

object BinderConstants {
    const val ACTION_AAP_SERVICE = "com.paos.action.AAP_SERVICE"
    const val PERMISSION_BIND_AGENT_APP = "com.paos.permission.BIND_AGENT_APP"
    const val TRUSTED_GATEWAY_PACKAGE = "com.paos.phoneagent"
}

enum class BinderConnectionState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    UNAVAILABLE
}
