package com.paos.phoneagent

import android.app.AlarmManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.paos.agent.core.ApprovalGate
import com.paos.agent.core.ApprovalRequest
import com.paos.agent.core.SecureToolExecutionRequest
import com.paos.agent.core.SecureToolExecutor
import com.paos.agent.core.TrustedCallerPrincipal
import com.paos.gateway.AndroidPackageEndpointDiscovery
import com.paos.gateway.AppConnectionStatus
import com.paos.gateway.GatewayAgentToolExecutor
import com.paos.gateway.InMemoryAppIdentityRegistryStore
import com.paos.gateway.InMemoryCallHistoryStore
import com.paos.gateway.InMemoryPermissionStore
import com.paos.gateway.PhoneGateway
import java.time.OffsetDateTime
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in stages for scripts/verify_alarm_recovery.py, with a fresh Binder gateway per stage. */
@RunWith(AndroidJUnit4::class)
class AlarmRecoveryFixture {
    private val args = InstrumentationRegistry.getArguments()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val run by lazy { UUID.fromString(args.getString("nonce")).toString() }
    private val label get() = "recovery-$run"
    private val gateway by lazy {
        PhoneGateway(
            discovery = AndroidPackageEndpointDiscovery(context, BuildConfig.PAOS_CERT_SHA256),
            permissionStore = InMemoryPermissionStore(),
            historyStore = InMemoryCallHistoryStore(),
            identityRegistryStore = InMemoryAppIdentityRegistryStore(),
            gatewayCallerId = "android:pkg=${context.packageName}"
        )
    }
    private val adapter by lazy { GatewayAgentToolExecutor(gateway) }

    private suspend fun call(name: String, input: JsonObject): JsonObject {
        val tool = adapter.listAuthorizedTools().single { it.aapToolName == name && it.trustRef.appId == "paos.alarm" }
        val executor = SecureToolExecutor(adapter, object : ApprovalGate {
            override suspend fun requestApproval(request: ApprovalRequest) =
                if (request.aapToolName == name && request.arguments == input) request.approve() else request.reject()
        })
        val result = executor.execute(
            SecureToolExecutionRequest(
                caller = TrustedCallerPrincipal.localAgent(), runId = run,
                trustRef = tool.trustRef, aapToolName = name, arguments = input,
                allowDestructive = name == "alarm.delete", timeoutMs = 60_000
            )
        )
        check(result.isSuccess) { "$name failed: ${result.blockedStatus}" }
        return checkNotNull(result.toolResult.output)
    }

    private fun JsonObject.value(name: String) = getValue(name).jsonPrimitive.content

    private suspend fun findFixture(): JsonObject? {
        val matches = call("alarm.list", buildJsonObject { put("label", label) })
        if (matches.value("totalCount") == "0") return null
        check(matches.value("totalCount") == "1")
        val row = matches.getValue("items").jsonArray.single().jsonObject
        check(row.value("label") == label && row.value("revision") == "1")
        val expected = args.getString("alarmId")
        check(expected == null || expected == row.value("alarmId"))
        return row
    }

    private suspend fun prepare(): JsonObject {
        check(findFixture() == null)
        // A later instrumentation process may restart Alarm. Do not disturb any active plans.
        check(call("alarm.next", buildJsonObject {}).getValue("alarm") == JsonNull) { "Alarm already has plans" }
        val manager = checkNotNull(context.getSystemService(AlarmManager::class.java))
        val lead = checkNotNull(args.getString("minutes")).toInt().also { require(it in 1..15) }
        val horizon = System.currentTimeMillis() + (lead + 2) * 60_000L
        check((manager.nextAlarmClock?.triggerTime ?: Long.MAX_VALUE) > horizon) { "Another alarm is due" }
        val receipt = call("alarm.create", buildJsonObject {
            put("label", label)
            put("inMinutes", lead)
            put("ringtone", "fallback")
            put("vibrate", false)
        })
        val row = checkNotNull(findFixture())
        check(receipt.value("alarmId") == row.value("alarmId"))
        check(row.value("state") == "SCHEDULED" && row.value("registered") == "true") {
            "Registration failed: ${row.value("issue")}"
        }
        val due = OffsetDateTime.parse(row.value("nextAt")).toInstant().toEpochMilli()
        val clock = checkNotNull(manager.nextAlarmClock)
        check(clock.triggerTime == due && clock.showIntent?.creatorPackage == "com.paos.alarm")
        return buildJsonObject {
            put("alarmId", row.value("alarmId"))
            put("scheduledMs", due)
        }
    }

    private fun AccessibilityNodeInfo.search(predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (predicate(this)) return this
        for (i in 0 until childCount) getChild(i)?.search(predicate)?.let { return it }
        return null
    }

    /** The public UI, never a private service or fabricated action. Locked / other alarms fail closed. */
    private fun dismissVisibleFixture(): Boolean {
        val root = InstrumentationRegistry.getInstrumentation().uiAutomation.rootInActiveWindow ?: return false
        if (root.packageName != "com.paos.alarm" || root.search { it.text?.toString() == label } == null) return false
        var action = root.search { it.text?.toString() in setOf("Dismiss this alarm", "关闭本次") } ?: return false
        while (!action.isClickable) action = action.parent ?: return false
        return action.isEnabled && action.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private suspend fun observeAndDismiss(): JsonObject {
        val row = checkNotNull(findFixture())
        check(row.value("state") == "RINGING") { "Expected RINGING, got ${row.value("state")}" }
        val started = row.value("playbackStarted") == "true"
        val tapped = withTimeout(30_000) {
            while (!dismissVisibleFixture()) delay(350L)
            System.currentTimeMillis()
        }
        val observed = withTimeout(45_000) {
            while (checkNotNull(findFixture()).value("state") != "COMPLETED") delay(250L)
            System.currentTimeMillis()
        }
        return buildJsonObject {
            put("playbackStarted", started)
            put("dismissRequestedMs", tapped)
            put("completionObservedMs", observed)
        }
    }

    private suspend fun cleanup(): JsonObject {
        val row = findFixture()
        if (row != null) {
            check(row.value("state") != "RINGING") { "Not deleting an active alarm" }
            call("alarm.delete", buildJsonObject {
                put("alarmId", row.getValue("alarmId"))
                put("expectedRevision", row.getValue("revision"))
            })
            check(findFixture() == null)
        }
        return buildJsonObject { put("clean", true) }
    }

    @Test fun stage(): Unit = runBlocking {
        assumeTrue(args.getString("alarmRecovery") == "emulator-5576" && Build.HARDWARE == "ranchu")
        check(BuildConfig.PAOS_CERT_SHA256.isNotBlank())
        val phase = args.getString("phase")
        try {
            gateway.rescanApps(timeoutMs = 120_000L)
            val app = gateway.apps.value.single {
                it.appId == "paos.alarm" && it.packageName == "com.paos.alarm" &&
                    it.status == AppConnectionStatus.CONNECTED
            }
            val grants = when (phase) {
                "prepare" -> listOf("alarm.read", "alarm.write")
                "observe" -> listOf("alarm.read")
                "cleanup" -> listOf("alarm.read", "alarm.delete")
                else -> error("Unknown fixture phase")
            }
            grants.forEach { gateway.permissionStore.grant(app.identity, it) }
            val report = when (phase) {
                "prepare" -> prepare()
                "observe" -> observeAndDismiss()
                else -> cleanup()
            }
            InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
                putString("paosRecovery", report.toString())
            })
        } finally {
            gateway.shutdown()
        }
    }
}
