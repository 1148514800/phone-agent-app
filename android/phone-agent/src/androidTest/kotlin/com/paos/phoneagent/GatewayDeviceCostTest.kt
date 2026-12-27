package com.paos.phoneagent

import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.paos.gateway.AndroidPackageEndpointDiscovery
import com.paos.gateway.AppConnectionStatus
import com.paos.gateway.InMemoryCallHistoryStore
import com.paos.gateway.InMemoryPermissionStore
import com.paos.gateway.PhoneGateway
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Fresh gateway per trial, real PackageManager, Binder, app/describe, tools/list and a read-only Room query.
 * No persisted permission, no model or customer data. Does not assume service processes died between trials. */
@RunWith(AndroidJUnit4::class)
class GatewayDeviceCostTest {
    @Test fun compare(): Unit = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(Build.HARDWARE == "ranchu" && args.getString("paosGatewayCost") == "isolated")
        val app = ApplicationProvider.getApplicationContext<PhoneAgentApplication>()
        val target = "paos.alarm"
        val rounds = args.getString("rounds")?.toInt()?.coerceIn(1, 20) ?: 10
        val source = AndroidPackageEndpointDiscovery(app, BuildConfig.PAOS_CERT_SHA256.ifBlank { null })
        val expected = setOf("paos.notes", "paos.todo", "paos.calendar", "paos.camera", "paos.gallery", target)
        check(source.discover().trustedEndpoints.map { it.packageName }.sorted() == expected.map { "com.$it" }.sorted())
        var failures = 0
        repeat(rounds) { index ->
            val gateway = PhoneGateway(source, InMemoryPermissionStore(), InMemoryCallHistoryStore(),
                gatewayCallerId = "android:pkg=${app.packageName}")
            val startCpu = Process.getElapsedCpuTime()
            val started = SystemClock.elapsedRealtime()
            val output = buildJsonObject {
                put("round", index + 1)
                put("version", BuildConfig.VERSION_NAME)
                try {
                    val inventory = gateway.discoverApps()
                    put("catalogMs", SystemClock.elapsedRealtime() - started)
                    put("boundAtCatalog", inventory.count { it.status == AppConnectionStatus.CONNECTED })
                    val apps = gateway.ensureApps(setOf(target))
                    put("targetMs", SystemClock.elapsedRealtime() - started)
                    val live = apps.filter { it.status == AppConnectionStatus.CONNECTED }
                    put("connected", live.size)
                    val alarm = live.singleOrNull { it.appId == target }
                    put("alarm", alarm != null)
                    put("targetStatus", apps.singleOrNull { it.appId == target }?.status?.name ?: "ABSENT")
                    if (alarm == null) {
                        failures++
                    } else {
                        gateway.permissionStore.grant(alarm.identity, "alarm.read")
                        repeat(2) { call ->
                            val t = SystemClock.elapsedRealtime()
                            val result = gateway.callTool(target, "alarm.list", buildJsonObject {}).envelope
                            val complete = result.isSuccess && result.result?.get("output") != null
                            put("read${call}Ms", SystemClock.elapsedRealtime() - t)
                            put("read${call}", complete)
                            if (!complete) failures++
                        }
                    }
                    put("singleMs", SystemClock.elapsedRealtime() - started)
                    val all = gateway.ensureAllApps()
                    put("all", all.count { it.status == AppConnectionStatus.CONNECTED })
                    put("totalMs", SystemClock.elapsedRealtime() - started)
                    put("cpuMs", Process.getElapsedCpuTime() - startCpu)
                    put("heapBytes", Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() })
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    put("error", when (e.message) {
                        "Application inventory timed out" -> "inventory_timeout"
                        "Inventory queue timed out" -> "queue_timeout"
                        else -> "exception"
                    })
                    failures++
                } finally {
                    gateway.shutdown()
                }
            }
            instrumentation.sendStatus(2, Bundle().apply { putString("stream", "PAOS_GATEWAY_COST $output\n") })
        }
        check(failures == 0) { "$failures target failures (see per-attempt records)" }
    }
}

/** An old, fully validated client must not silently jump to the next live Binder. */
@RunWith(AndroidJUnit4::class)
class BinderGenerationTest {
    @Test fun checkIsolatedFixtureBeforeNewRun(): Unit = runBlocking {
        assumeTrue(Build.HARDWARE == "ranchu" &&
            InstrumentationRegistry.getArguments().getString("paosGatewayCost") == "isolated")
        val app = ApplicationProvider.getApplicationContext<PhoneAgentApplication>()
        val gateway = PhoneGateway(AndroidPackageEndpointDiscovery(app, BuildConfig.PAOS_CERT_SHA256),
            InMemoryPermissionStore(), InMemoryCallHistoryStore(), gatewayCallerId = "android:pkg=${app.packageName}")
        try {
            val alarm = gateway.ensureApps(setOf("paos.alarm"), 60_000).single {
                it.appId == "paos.alarm" && it.status == AppConnectionStatus.CONNECTED
            }
            gateway.permissionStore.grant(alarm.identity, "alarm.read")
            val reply = gateway.callTool(alarm.appId, "alarm.list", buildJsonObject {}, timeoutMs = 60_000)
            val output = reply.envelope.result?.get("output") as? kotlinx.serialization.json.JsonObject
            check(reply.envelope.isSuccess && output != null)
            check(output["items"] == kotlinx.serialization.json.JsonArray(emptyList()) &&
                output["hasMore"] == kotlinx.serialization.json.JsonPrimitive(false)) { "Fixture not empty" }
            check(app.getSystemService(android.app.AlarmManager::class.java)?.nextAlarmClock == null)
        } finally {
            gateway.shutdown()
        }
    }

    @Test fun oldClientCannotUseNewConnection(): Unit = runBlocking {
        assumeTrue(Build.HARDWARE == "ranchu" &&
            InstrumentationRegistry.getArguments().getString("paosGatewayCost") == "isolated")
        val app = ApplicationProvider.getApplicationContext<PhoneAgentApplication>()
        val endpoint = AndroidPackageEndpointDiscovery(app, BuildConfig.PAOS_CERT_SHA256)
            .discover().trustedEndpoints.single { it.expectedAppId == "paos.alarm" }
        val transport = endpoint.transport as com.paos.transport.binder.BinderAapTransport
        val caller = com.paos.protocol.CallerContext("android:pkg=${app.packageName}", emptySet())
        val client = com.paos.protocol.AapClient(transport)
        try {
            check(client.describe(caller, timeoutMs = 30_000).isSuccess)
            val old = com.paos.protocol.AapClient(transport.connectedTransport())
            endpoint.disconnect()
            check(client.describe(caller, timeoutMs = 30_000).isSuccess)
            val stale = old.describe(caller)
            check(stale.isError && stale.error?.data?.details?.get("dispatched") ==
                kotlinx.serialization.json.JsonPrimitive(false))
            check(transport.isConnected())
            check(client.describe(caller, timeoutMs = 30_000).isSuccess)
        } finally {
            endpoint.disconnect()
        }
        check(!transport.isConnected())
    }
}
