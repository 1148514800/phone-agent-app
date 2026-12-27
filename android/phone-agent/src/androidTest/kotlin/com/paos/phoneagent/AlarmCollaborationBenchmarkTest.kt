package com.paos.phoneagent

import android.app.AlarmManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.paos.protocol.TaskTrace
import kotlinx.coroutines.withContext
import com.paos.gateway.AndroidPackageEndpointDiscovery
import com.paos.gateway.AppConnectionStatus
import com.paos.gateway.EndpointDiscovery
import com.paos.gateway.GatewayAgentToolExecutor
import com.paos.gateway.InMemoryAppIdentityRegistryStore
import com.paos.gateway.InMemoryCallHistoryStore
import com.paos.gateway.InMemoryPermissionStore
import com.paos.gateway.PhoneGateway
import com.paos.memory.MemoryCategory
import com.paos.memory.MemorySourceType
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/**
 * Disposable emulator only. Scripted provider, actual AgentRuntime, approval and Binder transports.
 * All evidence comes from fresh reads, not the scripted final answer. Never loads a model or a key.
 */
@RunWith(AndroidJUnit4::class)
class AlarmCollaborationBenchmarkTest : AlarmBenchmarkScenarios() {
    private val app = ApplicationProvider.getApplicationContext<PhoneAgentApplication>()
    private val manager = checkNotNull(app.getSystemService(AlarmManager::class.java))
    private val gateway = PhoneGateway(
        discovery = object : EndpointDiscovery {
            private val source = AndroidPackageEndpointDiscovery(app, pinnedCertSha256 = BuildConfig.PAOS_CERT_SHA256.ifBlank { null })
            override suspend fun discover() = source.discover().also { services ->
                // Fail before invoking a conflicting peer. Never silently hide it from the gateway.
                check(services.trustedEndpoints.none { it.packageName == "com.paos.test.fixtures" } &&
                    services.rejectedEndpoints.none { it.packageName == "com.paos.test.fixtures" }
                ) { "IDENTITY_TEST_FIXTURE_PRESENT: isolate the duplicate-appId tests before benchmarking" }
            }
        },
        permissionStore = InMemoryPermissionStore(),
        historyStore = InMemoryCallHistoryStore(),
        identityRegistryStore = InMemoryAppIdentityRegistryStore(),
        gatewayCallerId = "android:pkg=${app.packageName}"
    )
    override val adapter = GatewayAgentToolExecutor(gateway)
    private val args = InstrumentationRegistry.getArguments()
    private var originals = emptyMap<String, com.paos.gateway.DiscoveredApp>()
    private val fixtureTimeout = args.getString("alarmFixtureTimeoutMs")?.toLongOrNull()?.coerceIn(5_000, 120_000)
        ?: com.paos.protocol.AapConstants.DEFAULT_TIMEOUT_MS

    // In-memory test grants need the same identity continuity as fixture reads. A previous
    // scenario can invalidate a route. Only re-prepare the peer, never replay an operation.
    private suspend fun fixturePeer(id: String): com.paos.gateway.DiscoveredApp {
        val original = originals[id] ?: throw ProbeFailure("NO_INITIAL_IDENTITY:$id")
        if (gateway.apps.value.none { it == original }) {
            emit("PAOS_FIXTURE_RECHECK $id")
            val current = gateway.ensureApps(setOf(id), fixtureTimeout).singleOrNull { it == original }
            if (current == null || original.instanceGeneration.isNullOrBlank()) throw ProbeFailure("FIXTURE_DRIFT:$id")
        }
        return original
    }

    override suspend fun grant(name: String, vararg permissions: String) {
        val identity = fixturePeer("paos.$name").identity
        permissions.forEach { gateway.permissionStore.grant(identity, "$name.$it") }
    }

    /** Fixture and independent observation calls have no access to production permission grants. */
    override suspend fun call(tool: String, input: JsonObject): JsonObject {
        val key = if (tool.substringAfter('.') in setOf("create", "delete", "cancel_task"))
            UUID.randomUUID().toString() else null
        val id = "paos." + tool.substringBefore('.')
        val original = fixturePeer(id)
        val reply = gateway.callTool(id, tool, input, key, timeoutMs = fixtureTimeout, expectedApp = original).envelope
        if (!reply.isSuccess) {
            val type = reply.error?.data?.errorType?.takeIf { Regex("[A-Z_]{1,64}").matches(it) }
            throw ProbeFailure("$tool:${type ?: "UNKNOWN"}")
        }
        return checkNotNull(reply.result).getValue("output").jsonObject
    }

    override fun revokeAlarmWrite() {
        gateway.permissionStore.revoke(originals.getValue("paos.alarm").identity, "alarm.write")
    }

    override suspend fun nextAlarmTime(): Long? {
        val next = manager.nextAlarmClock ?: return null
        check(next.showIntent?.creatorPackage == "com.paos.alarm")
        return next.triggerTime
    }

    override fun elapsedMs() = SystemClock.elapsedRealtime()

    override fun memoryEnabled() = app.memorySettingsStore.memoryEnabled.value

    override suspend fun createMemory() = app.memoryLifecycleManager.createMemory(
        MemoryCategory.HABIT, "起床习惯", "平时起床时间 06:45，贪睡 10 分钟",
        listOf("起床习惯"), MemorySourceType.USER_CONFIRMED
    ).getOrThrow().memoryId

    override suspend fun loadMemory(key: String) = checkNotNull(app.memoryRepository.getById(key))

    override suspend fun removeMemory(key: String) {
        check(app.memoryLifecycleManager.deleteMemory(key))
    }

    private fun emit(line: String) {
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
            putString("stream", "\n$line\n")
        })
    }

    @Test
    fun runSelectedScenarios(): Unit = runBlocking {
        assumeTrue(args.getString("paosAlarmBenchmark") == "true")
        assumeTrue(Build.HARDWARE in setOf("ranchu", "goldfish") || Build.PRODUCT.startsWith("sdk_gphone"))
        val expected = checkNotNull(args.getString("alarmExpected"))
        require(expected in setOf("SCHEDULED", "NOTIFICATIONS_DISABLED", "CHANNEL_BLOCKED", "EXACT_DENIED"))
        val selected = args.getString("alarmScenarios")?.split(',')?.map { it.toInt() } ?: (1..24).toList()
        val cases = selected.distinct().filter { (it in 19..20) == (expected != "SCHEDULED") }
        require(cases.isNotEmpty() && cases.all { it in 1..28 })
        val failures = mutableListOf<String>()
        try {
            val suite = setOf("paos.calendar", "paos.alarm", "paos.todo", "paos.notes", "paos.camera", "paos.gallery")
            // Optional repeat of the same read-only discovery before creating any fixture.
            // Keep each attempt independent. Never combine routes or repeat a business write.
            val attempts = args.getString("alarmDiscoveryAttempts")?.toIntOrNull()?.coerceIn(1, 2) ?: 1
            for (attempt in 1..attempts) {
                val began = elapsedMs()
                val discovered = gateway.rescanApps(timeoutMs = 120_000)
                val scanMs = elapsedMs() - began
                val connected = discovered.filter { it.appId in suite && it.status == AppConnectionStatus.CONNECTED }
                    .map { it.appId }.sorted()
                val missing = suite.minus(connected.toSet()).sorted().joinToString { id ->
                    val peer = discovered.firstOrNull { it.packageName == "com.$id" }
                    "$id=${peer?.status?.name ?: "NOT_DISCOVERED"}"
                }
                emit("PAOS_CONNECTED ${connected.joinToString()}\nPAOS_SCAN $attempt $missing")
                val scan = buildJsonObject {
                    put("attempt", attempt)
                    put("device", "emulator")
                    put("expected", expected)
                    put("elapsedMs", scanMs)
                    put("connected", JsonArray(connected.map(::JsonPrimitive)))
                    put("missing", missing)
                }
                emit("PAOS_ALARM_DISCOVERY $scan")
                if (missing.isEmpty()) break
            }
            originals = gateway.apps.value.filter { it.status == AppConnectionStatus.CONNECTED }.associateBy { it.appId }
            grant("alarm", "read", "delete")
            check(call("alarm.list").items().isEmpty()) { "An empty test alarm database is required" }
            check(manager.nextAlarmClock == null) { "A dedicated emulator without other alarm clocks is required" }
            // Optional supplemental exercise. Normal benchmark rounds keep their connections.
            if (args.getString("alarmReleaseBeforeGrant") == "true") {
                gateway.releaseIdleConnections()
                check(gateway.apps.value.none { it.status == AppConnectionStatus.CONNECTED })
                emit("PAOS_FIXTURE_RELEASED")
            }
            for (number in cases) {
                val began = elapsedMs()
                emit("PAOS_ALARM_START $number $expected")
                val scenario = Scenario(number, expected)
                val trace = if (args.getString("paosTrace") == "true") TaskTrace() else null
                val error = runCatching {
                    if (trace == null) scenario.run() else withContext(trace) { scenario.run() }
                }.exceptionOrNull()
                trace?.let {
                    // Emit after the scenario, in bounded chunks, and never include fixture data.
                    it.snapshot().chunked(32).forEachIndexed { i, rows ->
                        val fields = rows.joinToString(" ") { r ->
                            "${r.stage},${r.offsetNs},${r.elapsedNs},${r.result},${r.requestBytes},${r.responseBytes}"
                        }
                        emit("PAOS_DEVICE_TRACE $number $i dropped=${it.dropped} $fields")
                    }
                }
                val cleanup = runCatching { scenario.cleanup() }.exceptionOrNull()
                val failure = error ?: cleanup
                val evidence = buildJsonObject {
                    scenario.evidence(failure).forEach { (key, value) -> put(key, value) }
                    put("device", "emulator")
                    put("suiteMs", elapsedMs() - began)
                    if (cleanup != null) put("cleanupFailure", (cleanup as? ProbeFailure)?.code ?: cleanup.javaClass.simpleName)
                }
                emit("PAOS_ALARM_BENCH $evidence")
                if (failure != null) {
                    val line = failure.stackTrace.firstOrNull { it.className.contains("AlarmBenchmark") }?.lineNumber
                    failures += "$number:${failure.javaClass.simpleName}@$line"
                }
                if (cleanup != null) break
            }
            check(failures.isEmpty()) { "Failed scenarios: " + failures.joinToString() }
        } finally {
            gateway.shutdown()
        }
    }

}
