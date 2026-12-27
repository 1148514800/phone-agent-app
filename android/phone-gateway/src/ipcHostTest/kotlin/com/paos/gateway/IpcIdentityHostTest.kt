package com.paos.gateway

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.*
import com.paos.protocol.*
import com.paos.transport.binder.BinderConstants
import com.paos.transport.binder.BoundedIpcExecutor
import com.paos.transport.binder.IAapService
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowApplicationPackageManager
import org.robolectric.shadows.ShadowSigningInfo
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private const val SELF = "com.paos.probe"
private const val PKG = "com.paos.notes"
private const val ID = "paos.notes"

/** Counts PackageManager API calls. The transport, discovery and gateway are production code.
 * The Android package inventory, service lifecycle and local AIDL implementation are synthetic. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, shadows = [IpcIdentityHostTest.Inventory::class])
class IpcIdentityHostTest {
    @Implements(className = "android.app.ApplicationPackageManager", isInAndroidSdk = false)
    class Inventory : ShadowApplicationPackageManager() {
        var unsigned = 0
        var signed = 0
        var lists = 0
        var version = 1L
        var uid = 1001
        var sameCert = true
        var extraService = false
        var duringLookup: (() -> Unit)? = null
        var onSignerRead: (() -> Unit)? = null

        @Implementation
        override fun getPackageInfo(pkg: String, flags: Int): PackageInfo {
            if (pkg != PKG && pkg != SELF) return super.getPackageInfo(pkg, flags)
            val queryCert = flags and PackageManager.GET_SIGNING_CERTIFICATES != 0
            if (queryCert) signed++ else unsigned++
            if (queryCert && pkg == PKG) onSignerRead?.invoke()
            return PackageInfo().apply {
                packageName = pkg
                applicationInfo = ApplicationInfo().also {
                    it.packageName = pkg
                    it.uid = if (pkg == PKG) this@Inventory.uid else 1000
                }
                lastUpdateTime = version
                if (queryCert) signingInfo = SigningInfo().also {
                    val cert = if (pkg == SELF || sameCert) 1 else 2
                    Shadow.extract<ShadowSigningInfo>(it).setSignatures(arrayOf(Signature(byteArrayOf(cert.toByte()))))
                }
            }
        }

        @Implementation(minSdk = 33)
        fun queryIntentServices(intent: Intent, flags: PackageManager.ResolveInfoFlags): List<ResolveInfo> {
            if (intent.action != BinderConstants.ACTION_AAP_SERVICE)
                return super.queryIntentServices(intent, flags.value.toInt())
            lists++
            val services = if (extraService) listOf("NotesAgentService", "ExtraService") else listOf("NotesAgentService")
            return services.map { service ->
                ResolveInfo().apply {
                    serviceInfo = ServiceInfo().apply {
                        packageName = PKG
                        name = "$PKG.agent.$service"
                        applicationInfo = ApplicationInfo().also { it.uid = uid }
                    }
                }
            }.also { duringLookup?.invoke() }
        }
    }

    private val pm = Shadow.extract<Inventory>(RuntimeEnvironment.getApplication().packageManager)
    private var calls = 0
    private var received = 0
    private var denyBinding = false
    private var duringRpc: (() -> Unit)? = null
    private var throwAfterDispatch: Throwable? = null
    private var binds = 0
    private val provider = InMemoryAapTransport(AapDispatcher(
        appInfo = AppDescribeResult(appId = ID, appName = "Probe", appVersion = "0.1.4", instanceGeneration = "g1"),
        handlers = listOf(object : AapToolHandler {
            private val schema = buildJsonObject { put("type", "object") }
            override val descriptor = ToolDescriptor(
                name = "notes.list", description = "Read", inputSchema = schema, outputSchema = schema,
                requiredPermissions = listOf("notes.read"), sideEffect = SideEffect.READ_ONLY,
                idempotency = IdempotencySpec(required = false)
            )
            override suspend fun execute(context: ToolExecutionContext): ToolExecutionOutcome {
                calls++
                return ToolExecutionOutcome(buildJsonObject {})
            }
        })
    ))
    private val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
        override fun getPackageName() = SELF
        override fun getApplicationContext(): Context = this
        override fun bindService(intent: Intent, conn: ServiceConnection, flags: Int): Boolean {
            if (denyBinding) return false
            binds++
            conn.onServiceConnected(intent.component, object : IAapService.Stub() {
                override fun execute(requestJson: String, grantedPermissions: Array<out String>): String = runBlocking {
                    received++
                    duringRpc?.invoke()
                    throwAfterDispatch?.let { throw it }
                    provider.sendRaw(requestJson, CallerContext("test", grantedPermissions.toSet()), 5000)
                }
            })
            return true
        }
        override fun unbindService(conn: ServiceConnection) { binds-- }
    }
    private val gateway = PhoneGateway(
        AndroidPackageEndpointDiscovery(context), InMemoryPermissionStore(), InMemoryCallHistoryStore()
    )

    private suspend fun connect() {
        val app = gateway.ensureApps(setOf(ID)).single()
        assertEquals(AppConnectionStatus.CONNECTED, app.status)
        gateway.permissionStore.grant(app.identity, "notes.read")
    }
    private suspend fun read() = gateway.callTool(ID, "notes.list", buildJsonObject {}, verifyToolDefinition = true).envelope

    @Test fun countOnTheSameRoute() = runBlocking {
        try {
            connect()
            pm.signed = 0
            pm.unsigned = 0
            pm.lists = 0
            val trace = TaskTrace()
            withContext(trace) { repeat(20) { assertTrue(read().isSuccess) } }
            val samples = trace.snapshot()
            val ipc = samples.filter { it.stage == TraceStage.IPC }
            assertEquals(0, trace.dropped)
            assertEquals(40, ipc.size)
            assertEquals(40, samples.count { it.stage == TraceStage.PACKAGE_VERIFY })
            assertEquals(40, samples.count { it.stage == TraceStage.IPC_QUEUE })
            samples.filter { it.stage in setOf(TraceStage.PACKAGE_VERIFY, TraceStage.IPC_QUEUE, TraceStage.IPC) }
                .groupBy { it.stage }.forEach { (stage, group) ->
                    val times = group.map { it.elapsedNs / 1000L }.sorted()
                    println("PAOS_HOST $stage us n=${times.size} p50=${times[19]} p95=${times[37]} max=${times.last()} " +
                        "request=${group.sumOf { it.requestBytes }} response=${group.sumOf { it.responseBytes }}")
                }
            assertTrue(ipc.all { it.requestBytes > 0 && it.responseBytes > 0 && it.result == TraceResult.OK })
            println("PAOS_PM calls=$calls signed=${pm.signed} version=${pm.unsigned} services=${pm.lists} active=$binds")
            assertEquals(20, calls)
            assertEquals(1, binds)
            assertEquals(20, pm.lists)
            assertEquals(80, pm.signed)
            assertEquals(0, pm.unsigned)
        } finally {
            gateway.shutdown()
            assertEquals(0, binds)
        }
    }

    @Test fun timeoutDuringPackageLookupNeverDispatches() = stall(dispatched = false)
    @Test fun timeoutDuringRemoteExecutionStaysUnknown() = stall(dispatched = true)

    private fun stall(dispatched: Boolean) = runBlocking {
        val endpoint = AndroidPackageEndpointDiscovery(context).discover().trustedEndpoints.single()
        val caller = CallerContext("test", emptySet())
        val waiting = CountDownLatch(1)
        val release = CountDownLatch(1)
        val gate = {
            waiting.countDown()
            release.await(5, TimeUnit.SECONDS)
            Unit
        }
        try {
            assertTrue(AapClient(endpoint.transport).describe(caller).isSuccess)
            if (dispatched) duringRpc = gate else pm.onSignerRead = gate
            val request = AapCodec.buildRequestJson("task", AapConstants.METHOD_APP_DESCRIBE)
            val trace = TaskTrace()
            val response = withContext(trace) { endpoint.connectedTransport().sendRaw(request, caller, 350) }
            assertEquals(0L, waiting.count)
            val failure = AapCodec.parseResponse(response, JsonPrimitive("task")).error?.data
            assertEquals("EXECUTION_TIMEOUT", failure?.errorType)
            assertEquals(JsonPrimitive(dispatched), failure?.details?.get("dispatched"))
            assertEquals(JsonPrimitive(dispatched), failure?.details?.get("outcomeUnknown"))
            release.countDown()
            val pool = BoundedIpcExecutor.shared
            withTimeout(2000) { while (pool.availablePermits() < pool.maxConcurrentCalls) delay(5) }
            assertEquals(if (dispatched) 2 else 1, received)
            val replies = trace.snapshot().filter { it.stage == TraceStage.IPC }
            if (dispatched) assertEquals(TraceResult.STALE, replies.single().result) else assertTrue(replies.isEmpty())
        } finally {
            release.countDown()
            endpoint.disconnect()
        }
    }

    @Test fun unavailableBindIsNotReportedAsSuccess() = runBlocking {
        denyBinding = true
        val endpoint = AndroidPackageEndpointDiscovery(context).discover().trustedEndpoints.single()
        val trace = TaskTrace()
        val caller = CallerContext("test", emptySet())
        val reply = withContext(trace) { AapClient(endpoint.transport).describe(caller) }
        assertEquals("APP_UNAVAILABLE", reply.error?.data?.errorType)
        assertEquals(TraceResult.UNAVAILABLE, trace.snapshot().single { it.stage == TraceStage.BIND }.result)
        assertEquals(0, received)
    }

    @Test fun generationRetiredDuringPackageVerificationCannotDispatchOrRebind() = runBlocking {
        val endpoint = AndroidPackageEndpointDiscovery(context).discover().trustedEndpoints.single()
        val caller = CallerContext("test", emptySet())
        try {
            assertTrue(AapClient(endpoint.transport).describe(caller).isSuccess)
            val pinned = AapClient(endpoint.connectedTransport())
            pm.onSignerRead = endpoint.disconnect
            val failure = pinned.describe(caller).error?.data
            assertEquals("APP_UNAVAILABLE", failure?.errorType)
            assertEquals(JsonPrimitive(false), failure?.details?.get("dispatched"))
            pm.onSignerRead = null
            assertEquals(0, binds)
            assertEquals(1, received)
            assertTrue(AapClient(endpoint.transport).describe(caller).isSuccess)
            assertTrue(pinned.describe(caller).isError)
            assertEquals(2, received)
            assertEquals(1, binds)
        } finally {
            endpoint.disconnect()
        }
    }

    @Test fun remoteDeathAfterDispatchIsUnknownAndNeverReplayed() = runBlocking {
        val endpoint = AndroidPackageEndpointDiscovery(context).discover().trustedEndpoints.single()
        val caller = CallerContext("test", emptySet())
        try {
            assertTrue(AapClient(endpoint.transport).describe(caller).isSuccess)
            throwAfterDispatch = android.os.DeadObjectException()
            val failure = AapClient(endpoint.connectedTransport()).describe(caller).error?.data
            assertEquals("APP_UNAVAILABLE", failure?.errorType)
            assertEquals(JsonPrimitive(true), failure?.details?.get("dispatched"))
            assertEquals(JsonPrimitive(true), failure?.details?.get("outcomeUnknown"))
            assertEquals(0, binds)
            assertEquals(2, received)
        } finally {
            endpoint.disconnect()
        }
    }

    @Test fun packageChangesAfterQueryingServices() = rejectChange { pm.duringLookup = { pm.version++ } }
    @Test fun uidChangesAfterQueryingServices() = rejectChange { pm.duringLookup = { pm.uid++ } }
    @Test fun serviceSetChanges() = rejectChange { pm.extraService = true }
    @Test fun signatureChanges() = rejectChange { pm.sameCert = false }

    private fun rejectChange(change: () -> Unit) = runBlocking {
        try {
            connect()
            gateway.onBeforeToolCallDispatchForTests = { _, _ -> change() }
            assertEquals("APP_UNAVAILABLE", read().error?.data?.errorType)
            assertEquals(0, calls)
        } finally {
            gateway.shutdown()
            assertEquals(0, binds)
        }
    }
}
