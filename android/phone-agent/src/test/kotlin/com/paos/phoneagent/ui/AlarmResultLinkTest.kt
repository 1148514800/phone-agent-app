package com.paos.phoneagent.ui

import com.paos.agent.core.ToolExecutionRecord
import com.paos.gateway.AppConnectionStatus
import com.paos.gateway.DiscoveredApp
import com.paos.gateway.TrustedAppIdentity
import com.paos.protocol.SideEffect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AlarmResultLinkTest {
    private val identity = TrustedAppIdentity(
        transportKind = TrustedAppIdentity.TRANSPORT_ANDROID_BINDER,
        principalId = "pkg=com.paos.alarm;cert=test", appId = "paos.alarm"
    )
    private val app = DiscoveredApp(
        appId = "paos.alarm", appName = "Alarm", appVersion = "0.1.1",
        packageName = "com.paos.alarm", serviceName = "AlarmAgentService",
        supportedProtocolVersions = listOf("0.1"), status = AppConnectionStatus.CONNECTED,
        statusDetail = "", tools = emptyList(), identity = identity
    )
    private val write = ToolExecutionRecord(
        toolCallId = "test", appId = app.appId, appName = app.appName, aapToolName = "alarm.create",
        modelAlias = "alarm_create", sideEffect = SideEffect.WRITE, argumentKeys = emptyList(),
        status = "SUCCESS", targetGrantScopeKey = identity.grantScopeKey
    )

    @Test fun linkRequiresSavedWriteEvenWhenCloudEgressDenied() {
        for (status in listOf("SUCCESS", "REPLAYED", "SUCCESS_EGRESS_DENIED")) {
            assertEquals(identity.grantScopeKey, write.copy(status = status).savedAlarmScope())
        }
        assertNull(write.copy(status = "ERROR").savedAlarmScope())
        assertNull(write.copy(status = "DENIED").savedAlarmScope())
        assertNull(write.copy(outcomeUncertain = true).savedAlarmScope())
        assertNull(write.copy(aapToolName = "alarm.get").savedAlarmScope())
        assertNull(write.copy(aapToolName = "alarm.delete").savedAlarmScope())
        assertNull(write.copy(appId = "paos.notes").savedAlarmScope())
    }

    @Test fun onlyTheCorrespondingLocalBinderInstanceCanOpen() {
        val scope = requireNotNull(write.savedAlarmScope())
        assertEquals(app, listOf(app).localAlarm(scope))
        assertNull(listOf(app).localAlarm("stale-scope"))
        assertNull(listOf(app, app).localAlarm(scope))
        assertNull(listOf(app.copy(packageName = "other")).localAlarm(scope))
        for (foreign in listOf(identity.copy(deviceId = "remote"), identity.copy(transportKind = "other"))) {
            assertNull(listOf(app.copy(identity = foreign)).localAlarm(foreign.grantScopeKey))
        }
    }
}
