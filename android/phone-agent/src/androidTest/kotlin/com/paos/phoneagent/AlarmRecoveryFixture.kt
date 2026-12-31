package com.paos.phoneagent

import android.app.AlarmManager
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.Process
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
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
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
        if (args.getString("phase") == "reclaim") {
            check(call("alarm.list", buildJsonObject {}).value("totalCount") == "0") { "Empty Alarm database required" }
        } else check(findFixture() == null)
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

    /** Only a public button. A private title requires the separately verified, single-record test AVD. */
    private fun dismissVisibleFixture(verifiedSoleFixture: Boolean): Boolean {
        val root = InstrumentationRegistry.getInstrumentation().uiAutomation.rootInActiveWindow ?: return false
        if (root.packageName != "com.paos.alarm") return false
        val hasLabel = root.search { it.text?.toString() == label } != null
        if (!hasLabel && !(verifiedSoleFixture &&
                root.search { it.text?.toString() in setOf("Ringing", "闹钟响铃") } != null)) return false
        var action = root.search { it.text?.toString() in setOf("Dismiss this alarm", "关闭本次") } ?: return false
        while (!action.isClickable) action = action.parent ?: return false
        return action.isEnabled && action.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private suspend fun observeAndDismiss(soleId: String? = null): JsonObject {
        // Only reclaim observes cold audio before any UI or Binder interaction.
        // The other modes must still see live audio before asking to dismiss.
        withTimeout(30_000L) { while (alarmPlayers() == 0) delay(250L) }
        val row = checkNotNull(findFixture())
        check(row.value("state") == "RINGING") { "Expected RINGING, got ${row.value("state")}" }
        val started = row.value("playbackStarted") == "true"
        check(started) { "No playback receipt for the test alarm" }
        val sole = if (soleId != null) {
            val all = call("alarm.list", buildJsonObject {})
            val entry = all.getValue("items").jsonArray.single().jsonObject
            check(all.value("totalCount") == "1" && entry.value("alarmId") == soleId &&
                entry.value("state") == "RINGING" && entry.value("revision") == "1" && entry.value("label") == label)
            true
        } else false
        val tapped = withTimeout(if (sole) 90_000L else 30_000L) {
            var audioAt: Long
            do {
                check(alarmPlayers() == 1) { "Expected one live alarm player before dismissal" }
                audioAt = System.currentTimeMillis()
                if (dismissVisibleFixture(sole)) break
                delay(350L)
            } while (true)
            buildJsonObject {
                put("playbackStarted", started)
                put("controlPlayerObservedMs", audioAt)
                put("dismissRequestedMs", System.currentTimeMillis())
            }
        }
        report(tapped)
        val observed = withTimeout(45_000) {
            while (checkNotNull(findFixture()).value("state") != "COMPLETED") delay(250L)
            System.currentTimeMillis()
        }
        // Starting Alarm instrumentation may stop its process. Observe release *before* that.
        withTimeout(60_000L) { while (alarmPlayers() != 0 || ringService() != null) delay(750L) }
        return buildJsonObject {
            tapped.forEach { (key, value) -> put(key, value) }
            put("completionObservedMs", observed)
            put("releaseObservedMs", System.currentTimeMillis())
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

    private fun report(evidence: JsonObject) {
        instrumentation.sendStatus(2, Bundle().apply { putString("paosRecovery", evidence.toString()) })
    }

    // Only fixed commands below. Never interpolate arguments or a PID into a shell command.
    private fun shell(command: String) =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
            .bufferedReader().use { it.readText().trim() }

    private fun alarmPlayers() = checkNotNull(context.getSystemService(AudioManager::class.java))
        .activePlaybackConfigurations.count { it.audioAttributes.usage == AudioAttributes.USAGE_ALARM }

    private fun controlsVisible(): Boolean {
        val root = instrumentation.uiAutomation.rootInActiveWindow ?: return false
        return root.packageName == "com.paos.alarm" &&
            root.search { it.text?.toString() in setOf("Dismiss this alarm", "关闭本次") } != null
    }

    private fun requireTestEmulator() {
        check(args.getString("reclaimAvd") == "PAOS_Alarm_Test_34")
        check(shell("getprop ro.kernel.qemu") == "1" && shell("am get-current-user") == "0")
        val avd = shell("getprop ro.boot.qemu.avd_name").ifBlank { shell("getprop ro.kernel.qemu.avd_name") }
        // The host verifies the AVD directory and name. Reject contradictions on images exposing the property.
        check(avd.isBlank() || avd == args.getString("reclaimAvd"))
        check(context.getSystemService(AlarmManager::class.java)?.nextAlarmClock == null)
        check(ringService() == null && alarmPlayers() == 0) { "An alarm is already active" }
    }

    private fun ringService(): String? {
        val dump = shell("dumpsys activity services com.paos.alarm")
        check("ACTIVITY MANAGER SERVICES" in dump) { "Cannot inspect Alarm services" }
        return dump.split(Regex("""(?m)^\s*\* ServiceRecord\{""")).drop(1).singleOrNull {
            Regex("""com\.paos\.alarm/(?:com\.paos\.alarm)?\.ring\.RingService\b""")
                .containsMatchIn(it.substringBefore('\n'))
        }
    }

    private fun alarmPid(): Int? {
        val pid = shell("pidof com.paos.alarm")
        return if (pid.isEmpty()) null else pid.toInt().also { check(it > 1) }
    }

    private fun processGone(old: Int): Boolean {
        val live = shell("ls -1 /proc").lineSequence().mapNotNull { it.toIntOrNull() }.toSet()
        check(Process.myPid() in live) { "Cannot inspect running processes" }
        return old !in live && alarmPid() == null
    }

    private fun background(): Boolean {
        val resumed = shell("dumpsys activity activities").lineSequence()
            .filter { ("ResumedActivity" in it || "mResumed" in it) && "ActivityRecord{" in it }.toList()
        return resumed.isNotEmpty() && resumed.none { "com.paos.alarm/" in it }
    }

    /** No bind, launcher or other interaction with Alarm between unbinding and foreground service evidence. */
    private suspend fun reclaim(): JsonObject {
        val plan = prepare()
        report(plan)
        val due = plan.value("scheduledMs").toLong()
        val manager = checkNotNull(context.getSystemService(AlarmManager::class.java))
        fun checkRegistered() {
            val clock = checkNotNull(manager.nextAlarmClock) { "System plan missing" }
            check(clock.triggerTime == due && clock.showIntent?.creatorPackage == "com.paos.alarm")
        }
        gateway.shutdown()
        // On a dozing emulator a HOME key event can be consumed by the lock screen.
        // Start the normal system launcher and still require an independent resumed-task observation.
        shell("am start --user 0 -a android.intent.action.MAIN -c android.intent.category.HOME")
        withTimeout(60_000) { while (!background()) delay(500) }
        val old = checkNotNull(alarmPid()) { "Missing original Alarm process" }
        checkRegistered()
        withTimeout(45_000) {
            while (true) {
                check(background() && alarmPid() == old && System.currentTimeMillis() < due - 15_000) {
                    "Alarm no longer safe to reclaim"
                }
                shell("am kill --user 0 com.paos.alarm")
                delay(1_000)
                if (processGone(old)) break
            }
        }
        val gone = System.currentTimeMillis()
        checkRegistered()
        val reclaimed = buildJsonObject {
            plan.forEach { (key, value) -> put(key, value) }
            put("oldPid", old)
            put("backgroundVerified", true)
            put("processGone", true)
            put("goneObservedMs", gone)
            put("registeredAfterExit", true)
        }
        report(reclaimed)
        check(due - gone >= 10_000) { "Insufficient pre-delivery interval" }
        delay((due - System.currentTimeMillis() - 35_000).coerceAtLeast(0))
        check(processGone(old)) { "Alarm restarted before delivery" }
        checkRegistered()
        val before = System.currentTimeMillis()
        check(before < due) { "Pre-delivery observation too late" }
        delay(due - before)
        val deliveryPid = withTimeout(120_000L) {
            var found: Int? = null
            while (found == null) {
                val pid = alarmPid()
                if (pid != null && pid != old) {
                    val service = ringService()
                    if (service != null && "isForeground=true" in service && "$pid:com.paos.alarm/" in service)
                        found = pid
                }
                if (found == null) delay(750L)
            }
            checkNotNull(found)
        }
        val delivered = buildJsonObject {
            reclaimed.forEach { (key, value) -> put(key, value) }
            put("preDeliveryCheckMs", before)
            put("deliveryPid", deliveryPid)
            put("ringServiceObserved", true)
            put("isForeground", true)
            put("foregroundObservedMs", System.currentTimeMillis())
        }
        report(delivered)
        // Promotion is deliberately earlier than playback. Do not launch the activity
        // or bind the agent service while measuring independent cold-start playback.
        withTimeout(120_000L) { while (alarmPlayers() == 0) delay(500L) }
        check(alarmPlayers() == 1 && alarmPid() == deliveryPid) { "Ambiguous audio or restarted process" }
        val played = buildJsonObject {
            delivered.forEach { (key, value) -> put(key, value) }
            put("activePlayerObservedMs", System.currentTimeMillis())
        }
        report(played)
        shell("input keyevent KEYCODE_WAKEUP")
        if (!controlsVisible()) shell("am start --user 0 -n com.paos.alarm/.ui.MainActivity")
        withTimeout(150_000L) { while (!controlsVisible()) delay(750L) }
        check(alarmPid() == deliveryPid)
        connect("observe")
        val observed = observeAndDismiss(soleId = plan.value("alarmId"))
        return JsonObject(played + observed)
    }

    private suspend fun connect(phase: String) {
        val apps = gateway.ensureApps(setOf("paos.alarm"), timeoutMs = 120_000L)
        val app = apps.single {
            it.appId == "paos.alarm" && it.packageName == "com.paos.alarm" &&
                it.status == AppConnectionStatus.CONNECTED
        }
        if (phase == "reclaim") check(app.appVersion == "0.1.2")
        val grants = when (phase) {
            "prepare", "reclaim" -> listOf("alarm.read", "alarm.write")
            "observe" -> listOf("alarm.read")
            "cleanup" -> listOf("alarm.read", "alarm.delete")
            else -> error("Unknown fixture phase")
        }
        gateway.permissionStore.revokeAll(app.identity)
        grants.forEach { gateway.permissionStore.grant(app.identity, it) }
    }

    @Test fun stage(): Unit = runBlocking {
        assumeTrue(args.getString("alarmRecovery") == "emulator-5576" && Build.HARDWARE == "ranchu")
        check(BuildConfig.PAOS_CERT_SHA256.isNotBlank())
        val phase = checkNotNull(args.getString("phase"))
        if (phase == "reclaim") requireTestEmulator()
        try {
            connect(phase)
            report(when (phase) {
                "prepare" -> prepare()
                "reclaim" -> reclaim()
                "observe" -> observeAndDismiss()
                else -> cleanup()
            })
        } finally {
            gateway.shutdown()
        }
    }
}
