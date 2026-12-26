package com.paos.alarm.agent

import com.paos.alarm.AlarmApplication
import com.paos.alarm.BuildConfig
import com.paos.protocol.AapDispatcher
import com.paos.sdk.AgentAapService

class AlarmAgentService : AgentAapService() {
    private val store get() = (application as AlarmApplication).repository

    override fun databaseInstanceEpoch(): String = store.instanceGeneration

    override fun createDispatcher(): AapDispatcher =
        AlarmToolsFactory.createDispatcher(store)

    override fun pinnedCertSha256(): String? =
        BuildConfig.PAOS_CERT_SHA256.takeIf { it.isNotBlank() }
}
