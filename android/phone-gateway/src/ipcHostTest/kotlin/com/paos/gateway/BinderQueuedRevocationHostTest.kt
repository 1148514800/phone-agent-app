package com.paos.gateway

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import com.paos.agent.core.ApprovalGate
import com.paos.agent.core.ApprovalReceipt
import com.paos.agent.core.ApprovalRequest
import com.paos.agent.core.InMemoryPendingWriteJournal
import com.paos.agent.core.SecureToolExecutionRequest
import com.paos.agent.core.SecureToolExecutor
import com.paos.agent.core.ToolExecutionStatus
import com.paos.agent.core.TrustedCallerPrincipal
import com.paos.agent.core.autonomous.AutonomousOperationContext
import com.paos.agent.core.autonomous.AutonomousOperationState
import com.paos.agent.core.autonomous.InMemoryAutonomousOperationLedger
import com.paos.agent.core.autonomous.LedgerReadResult
import com.paos.protocol.AapDispatcher
import com.paos.protocol.AapErrorType
import com.paos.protocol.AapToolHandler
import com.paos.protocol.AppDescribeResult
import com.paos.protocol.CallerContext
import com.paos.protocol.DataClassification
import com.paos.protocol.IdempotencySpec
import com.paos.protocol.InMemoryAapTransport
import com.paos.protocol.SideEffect
import com.paos.protocol.ToolDescriptor
import com.paos.protocol.ToolExecutionContext
import com.paos.protocol.ToolExecutionOutcome
import com.paos.transport.binder.BinderConstants
import com.paos.transport.binder.BoundedIpcExecutor
import com.paos.transport.binder.IAapService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

private const val HOST_SELF = "com.paos.probe.revocation"
private const val TARGET_PKG = "com.paos.notes"
private const val TARGET_ID = "paos.notes"

/**
 * Deterministic synchronization-barrier host tests for Binder IPC queue / identity / dispatch
 * permission revocation, live policy veto, revoke-then-regrant, cancellation, post-dispatch
 * revocation, post-dispatch timeout, same-key recovery revocation, and connection generation races.
 *
 * Uses real [AndroidPackageEndpointDiscovery], [com.paos.transport.binder.BinderAapTransport],
 * [BoundedIpcExecutor], [PhoneGateway], [GatewayAgentToolExecutor], and [SecureToolExecutor]
 * (in-process synthetic AIDL & Robolectric PackageManager — NOT real cross-process Android Binder).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, shadows = [BinderQueuedRevocationHostTest.Inventory::class])
class BinderQueuedRevocationHostTest {

    @Implements(className = "android.app.ApplicationPackageManager", isInAndroidSdk = false)
    class Inventory : ShadowApplicationPackageManager() {
        @Volatile var version = 1L
        @Volatile var uid = 1001
        @Volatile var sameCert = true
        @Volatile var onSignerRead: (() -> Unit)? = null

        @Implementation
        override fun getPackageInfo(pkg: String, flags: Int): PackageInfo {
            if (pkg != TARGET_PKG && pkg != HOST_SELF) return super.getPackageInfo(pkg, flags)
            val queryCert = flags and PackageManager.GET_SIGNING_CERTIFICATES != 0
            if (queryCert && pkg == TARGET_PKG) onSignerRead?.invoke()
            return PackageInfo().apply {
                packageName = pkg
                applicationInfo = ApplicationInfo().also {
                    it.packageName = pkg
                    it.uid = if (pkg == TARGET_PKG) this@Inventory.uid else 1000
                }
                lastUpdateTime = version
                if (queryCert) signingInfo = SigningInfo().also {
                    val cert = if (pkg == HOST_SELF || sameCert) 1 else 2
                    Shadow.extract<ShadowSigningInfo>(it).setSignatures(arrayOf(Signature(byteArrayOf(cert.toByte()))))
                }
            }
        }

        @Implementation(minSdk = 33)
        fun queryIntentServices(intent: Intent, flags: PackageManager.ResolveInfoFlags): List<ResolveInfo> {
            if (intent.action != BinderConstants.ACTION_AAP_SERVICE) {
                return super.queryIntentServices(intent, flags.value.toInt())
            }
            return listOf(
                ResolveInfo().apply {
                    serviceInfo = ServiceInfo().apply {
                        packageName = TARGET_PKG
                        name = "$TARGET_PKG.agent.NotesAgentService"
                        applicationInfo = ApplicationInfo().also { it.uid = uid }
                    }
                }
            )
        }
    }

    private val pm = Shadow.extract<Inventory>(RuntimeEnvironment.getApplication().packageManager)
    private val readCalls = AtomicInteger(0)
    private val writeCalls = AtomicInteger(0)
    private val savedNotes = CopyOnWriteArrayList<String>()
    private val idempotentWrites = mutableMapOf<String, String>()
    @Volatile private var policyAllowed: Boolean = true
    @Volatile private var onExecuteHook: ((requestJson: String) -> Unit)? = null
    @Volatile private var activeConn: ServiceConnection? = null
    private val schema = buildJsonObject { put("type", "object") }

    private val dispatcher = AapDispatcher(
        appInfo = AppDescribeResult(appId = TARGET_ID, appName = "Notes", appVersion = "0.1.4", instanceGeneration = "gen-1"),
        handlers = listOf(
            object : AapToolHandler {
                override val descriptor = ToolDescriptor(
                    name = "notes.list",
                    description = "Read notes",
                    inputSchema = schema,
                    outputSchema = schema,
                    requiredPermissions = listOf("notes.read"),
                    sideEffect = SideEffect.READ_ONLY,
                    idempotency = IdempotencySpec(required = false),
                    outputDataClassification = DataClassification.PRIVATE_CONTENT
                )
                override suspend fun execute(context: ToolExecutionContext): ToolExecutionOutcome {
                    readCalls.incrementAndGet()
                    return ToolExecutionOutcome(buildJsonObject { put("count", savedNotes.size) })
                }
            },
            object : AapToolHandler {
                override val descriptor = ToolDescriptor(
                    name = "notes.create",
                    description = "Create note",
                    inputSchema = schema,
                    outputSchema = schema,
                    requiredPermissions = listOf("notes.write"),
                    sideEffect = SideEffect.WRITE,
                    idempotency = IdempotencySpec(required = true),
                    outputDataClassification = DataClassification.PRIVATE_CONTENT
                )
                override suspend fun execute(context: ToolExecutionContext): ToolExecutionOutcome {
                    val key = context.idempotencyKey ?: "no-key-${writeCalls.incrementAndGet()}"
                    val existing = synchronized(idempotentWrites) { idempotentWrites[key] }
                    if (existing != null) {
                        return ToolExecutionOutcome(buildJsonObject { put("id", existing); put("revision", 1) }, replayed = true)
                    }
                    val seq = writeCalls.incrementAndGet()
                    val noteId = "note-$seq"
                    synchronized(idempotentWrites) { idempotentWrites[key] = noteId }
                    savedNotes.add(noteId)
                    return ToolExecutionOutcome(buildJsonObject { put("id", noteId); put("revision", 1) })
                }
            }
        )
    )
    private val delegate = InMemoryAapTransport(dispatcher)

    private val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
        override fun getPackageName() = HOST_SELF
        override fun getApplicationContext(): Context = this
        override fun bindService(intent: Intent, conn: ServiceConnection, flags: Int): Boolean {
            activeConn = conn
            conn.onServiceConnected(intent.component, object : IAapService.Stub() {
                override fun execute(requestJson: String, grantedPermissions: Array<out String>): String = runBlocking {
                    onExecuteHook?.invoke(requestJson)
                    delegate.sendRaw(requestJson, CallerContext("host", grantedPermissions.toSet()), 5_000L)
                }
            })
            return true
        }
        override fun unbindService(conn: ServiceConnection) {
            if (activeConn === conn) activeConn = null
        }
    }

    private val permissionStore = InMemoryPermissionStore()
    @Volatile private var ownerOverride: String? = null
    private val identityRegistry = object : AppIdentityRegistryStore {
        private val delegate = InMemoryAppIdentityRegistryStore()
        override fun ownerPrincipalOf(deviceId: String, appId: String): String? =
            ownerOverride ?: delegate.ownerPrincipalOf(deviceId, appId)
        override fun pinOwner(deviceId: String, appId: String, principalId: String) =
            delegate.pinOwner(deviceId, appId, principalId)
        override fun clearOwner(deviceId: String, appId: String) =
            delegate.clearOwner(deviceId, appId)
    }
    private val gateway = PhoneGateway(
        discovery = AndroidPackageEndpointDiscovery(context),
        permissionStore = permissionStore,
        historyStore = InMemoryCallHistoryStore(),
        identityRegistryStore = identityRegistry,
        permissionAllowed = { _, _ -> policyAllowed }
    )

    private suspend fun setupApp(): DiscoveredApp {
        val app = gateway.ensureApps(setOf(TARGET_ID)).single()
        assertEquals(AppConnectionStatus.CONNECTED, app.status)
        permissionStore.grant(app.identity, "notes.read")
        permissionStore.grant(app.identity, "notes.write")
        return app
    }

    private fun newSecure(
        journal: InMemoryPendingWriteJournal = InMemoryPendingWriteJournal(),
        ledger: InMemoryAutonomousOperationLedger = InMemoryAutonomousOperationLedger()
    ): Triple<GatewayAgentToolExecutor, SecureToolExecutor, Pair<InMemoryPendingWriteJournal, InMemoryAutonomousOperationLedger>> {
        val adapter = GatewayAgentToolExecutor(gateway)
        val secure = SecureToolExecutor(
            toolExecutor = adapter,
            approvalGate = object : ApprovalGate {
                override suspend fun requestApproval(request: ApprovalRequest): ApprovalReceipt = request.approve()
            },
            pendingWriteJournal = journal,
            autonomousOperationLedger = ledger
        )
        return Triple(adapter, secure, journal to ledger)
    }

    private fun sharedQueuedCalls(): Int {
        val m = BoundedIpcExecutor::class.java.declaredMethods.first { it.name.startsWith("getQueuedCalls") }
        return (m.invoke(BoundedIpcExecutor.shared) as Int)
    }

    private suspend fun waitUntilQueued(minQueued: Int = 1) {
        withTimeout(2_000L) {
            while (sharedQueuedCalls() < minQueued) delay(5)
        }
    }

    private suspend fun drainSharedPool() {
        val pool = BoundedIpcExecutor.shared
        withTimeout(3_000L) {
            while (pool.availablePermits() < pool.maxConcurrentCalls || sharedQueuedCalls() > 0) {
                delay(5)
            }
        }
    }

    @Test
    fun readRevokedWhileQueuedNeverDispatchesToBinder() = runBlocking {
        val app = setupApp()
        val blockersEntered = CountDownLatch(2)
        val releaseBlockers = CountDownLatch(1)
        try {
            onExecuteHook = { req ->
                if (req.contains("\"blocker\":true")) {
                    blockersEntered.countDown()
                    releaseBlockers.await(5, TimeUnit.SECONDS)
                }
            }
            val b1 = async(Dispatchers.IO) { gateway.callTool(app.appId, "notes.list", buildJsonObject { put("blocker", true) }, timeoutMs = 4_000L) }
            val b2 = async(Dispatchers.IO) { gateway.callTool(app.appId, "notes.list", buildJsonObject { put("blocker", true) }, timeoutMs = 4_000L) }
            assertTrue(blockersEntered.await(3, TimeUnit.SECONDS))

            val queued = async(Dispatchers.IO) {
                gateway.callTool(app.appId, "notes.list", buildJsonObject { put("queued", true) }, timeoutMs = 4_000L)
            }
            waitUntilQueued(1)

            // Revoke permission while 3rd read is parked in the IPC queue.
            permissionStore.revoke(app.identity, "notes.read")
            releaseBlockers.countDown()

            val res = queued.await()
            b1.await()
            b2.await()

            assertTrue("Queued read must fail after revocation", res.envelope.isError)
            assertEquals(AapErrorType.PERMISSION_DENIED.name, res.envelope.error?.data?.errorType)
            assertEquals(JsonPrimitive(false), res.envelope.error?.data?.details?.get("dispatched"))
            assertEquals(JsonPrimitive(false), res.envelope.error?.data?.details?.get("outcomeUnknown"))
            assertEquals(2, readCalls.get())
        } finally {
            releaseBlockers.countDown()
            onExecuteHook = null
            gateway.shutdown()
            drainSharedPool()
        }
    }

    @Test
    fun writeRevokedWhileQueuedNeverWritesAndDoesNotMarkUnknown() = runBlocking {
        val app = setupApp()
        val (adapter, secure, stores) = newSecure()
        val (journal, ledger) = stores
        val writeTool = adapter.listAuthorizedTools().first { it.aapToolName == "notes.create" }
        val blockersEntered = CountDownLatch(2)
        val releaseBlockers = CountDownLatch(1)
        val readyToQueueWrite = CountDownLatch(1)
        val writeEnteringQueue = CountDownLatch(1)
        try {
            onExecuteHook = { req ->
                if (req.contains("\"blocker\":true")) {
                    blockersEntered.countDown()
                    releaseBlockers.await(5, TimeUnit.SECONDS)
                }
            }
            gateway.onBeforeToolCallDispatchForTests = { _, toolName ->
                if (toolName == "notes.create") {
                    writeEnteringQueue.countDown()
                    assertTrue(readyToQueueWrite.await(3, TimeUnit.SECONDS))
                }
            }

            val writeJob = async(Dispatchers.IO) {
                secure.execute(
                    SecureToolExecutionRequest(
                        caller = TrustedCallerPrincipal.localAgent(),
                        runId = "run-queued-write",
                        trustRef = writeTool.trustRef,
                        aapToolName = writeTool.aapToolName,
                        expectedToolDefinition = writeTool,
                        arguments = buildJsonObject { put("title", "Should Not Create") },
                        timeoutMs = 4_000L,
                        autonomousContext = AutonomousOperationContext("task-q", "step-1", "op-1", 1, ledger)
                    )
                )
            }
            assertTrue(writeEnteringQueue.await(3, TimeUnit.SECONDS))
            val b1 = async(Dispatchers.IO) { gateway.callTool(app.appId, "notes.list", buildJsonObject { put("blocker", true) }, timeoutMs = 4_000L) }
            val b2 = async(Dispatchers.IO) { gateway.callTool(app.appId, "notes.list", buildJsonObject { put("blocker", true) }, timeoutMs = 4_000L) }
            assertTrue(blockersEntered.await(3, TimeUnit.SECONDS))
            readyToQueueWrite.countDown()
            waitUntilQueued(1)

            // Revoke write permission while write tools/call is parked in BoundedIpcExecutor's queue!
            permissionStore.revoke(app.identity, "notes.write")
            releaseBlockers.countDown()

            val outcome = writeJob.await()
            b1.await()
            b2.await()

            assertEquals(ToolExecutionStatus.DENIED_PERMISSION, outcome.toolResult.status)
            assertFalse("Undispatched revocation must NOT mark outcomeUncertain", outcome.outcomeUncertain)
            assertFalse("Undispatched revocation must NOT leave unresolved write barrier", secure.hasUnresolvedWrite())
            assertNull("Journal must be cleared after confirmed non-dispatch", journal.load())
            assertEquals(0, writeCalls.get())
            assertTrue(savedNotes.isEmpty())
            val row = (ledger.listForTask("task-q") as LedgerReadResult.Success).value.single()
            assertEquals(AutonomousOperationState.DEFINITELY_FAILED, row.state)
        } finally {
            readyToQueueWrite.countDown()
            releaseBlockers.countDown()
            gateway.onBeforeToolCallDispatchForTests = null
            onExecuteHook = null
            gateway.shutdown()
            drainSharedPool()
        }
    }

    @Test
    fun policyVetoDuringQueueWaitBlocksWriteWithoutMutatingStore() = runBlocking {
        val app = setupApp()
        val (adapter, secure, stores) = newSecure()
        val (journal, ledger) = stores
        val writeTool = adapter.listAuthorizedTools().first { it.aapToolName == "notes.create" }
        val blockersEntered = CountDownLatch(2)
        val releaseBlockers = CountDownLatch(1)
        val readyToQueueWrite = CountDownLatch(1)
        val writeEnteringQueue = CountDownLatch(1)
        try {
            onExecuteHook = { req ->
                if (req.contains("\"blocker\":true")) {
                    blockersEntered.countDown()
                    releaseBlockers.await(5, TimeUnit.SECONDS)
                }
            }
            gateway.onBeforeToolCallDispatchForTests = { _, toolName ->
                if (toolName == "notes.create") {
                    writeEnteringQueue.countDown()
                    assertTrue(readyToQueueWrite.await(3, TimeUnit.SECONDS))
                }
            }

            val writeJob = async(Dispatchers.IO) {
                secure.execute(
                    SecureToolExecutionRequest(
                        caller = TrustedCallerPrincipal.localAgent(),
                        runId = "run-policy-veto",
                        trustRef = writeTool.trustRef,
                        aapToolName = writeTool.aapToolName,
                        expectedToolDefinition = writeTool,
                        arguments = buildJsonObject { put("title", "Vetoed While Queued") },
                        timeoutMs = 4_000L,
                        autonomousContext = AutonomousOperationContext("task-veto", "step-1", "op-1", 1, ledger)
                    )
                )
            }
            assertTrue(writeEnteringQueue.await(3, TimeUnit.SECONDS))
            val b1 = async(Dispatchers.IO) { gateway.callTool(app.appId, "notes.list", buildJsonObject { put("blocker", true) }, timeoutMs = 4_000L) }
            val b2 = async(Dispatchers.IO) { gateway.callTool(app.appId, "notes.list", buildJsonObject { put("blocker", true) }, timeoutMs = 4_000L) }
            assertTrue(blockersEntered.await(3, TimeUnit.SECONDS))
            readyToQueueWrite.countDown()
            waitUntilQueued(1)

            // Flip live security policy veto (e.g. authority downgrade) while queued.
            policyAllowed = false
            releaseBlockers.countDown()

            val outcome = writeJob.await()
            b1.await()
            b2.await()

            assertEquals(ToolExecutionStatus.DENIED_PERMISSION, outcome.toolResult.status)
            assertFalse(outcome.outcomeUncertain)
            assertFalse(secure.hasUnresolvedWrite())
            assertNull(journal.load())
            assertEquals(0, writeCalls.get())
            assertTrue(savedNotes.isEmpty())
            assertTrue(permissionStore.isGranted(app.identity, "notes.write"))
            val row = (ledger.listForTask("task-veto") as LedgerReadResult.Success).value.single()
            assertEquals(AutonomousOperationState.DEFINITELY_FAILED, row.state)
        } finally {
            policyAllowed = true
            readyToQueueWrite.countDown()
            releaseBlockers.countDown()
            gateway.onBeforeToolCallDispatchForTests = null
            onExecuteHook = null
            gateway.shutdown()
            drainSharedPool()
        }
    }

    @Test
    fun writeCancelledWhileQueuedNeverDispatchesAndClearsBarrier() = runBlocking {
        val app = setupApp()
        val (adapter, secure, stores) = newSecure()
        val (journal, ledger) = stores
        val writeTool = adapter.listAuthorizedTools().first { it.aapToolName == "notes.create" }
        val blockersEntered = CountDownLatch(2)
        val releaseBlockers = CountDownLatch(1)
        val readyToQueueWrite = CountDownLatch(1)
        val writeEnteringQueue = CountDownLatch(1)
        try {
            onExecuteHook = { req ->
                if (req.contains("\"blocker\":true")) {
                    blockersEntered.countDown()
                    releaseBlockers.await(5, TimeUnit.SECONDS)
                }
            }
            gateway.onBeforeToolCallDispatchForTests = { _, toolName ->
                if (toolName == "notes.create") {
                    writeEnteringQueue.countDown()
                    assertTrue(readyToQueueWrite.await(3, TimeUnit.SECONDS))
                }
            }

            val writeJob = async(Dispatchers.IO) {
                secure.execute(
                    SecureToolExecutionRequest(
                        caller = TrustedCallerPrincipal.localAgent(),
                        runId = "run-cancel-queued",
                        trustRef = writeTool.trustRef,
                        aapToolName = writeTool.aapToolName,
                        expectedToolDefinition = writeTool,
                        arguments = buildJsonObject { put("title", "Cancelled In Queue") },
                        timeoutMs = 4_000L,
                        autonomousContext = AutonomousOperationContext("task-cancel", "step-1", "op-1", 1, ledger)
                    )
                )
            }
            assertTrue(writeEnteringQueue.await(3, TimeUnit.SECONDS))
            val b1 = async(Dispatchers.IO) { gateway.callTool(app.appId, "notes.list", buildJsonObject { put("blocker", true) }, timeoutMs = 4_000L) }
            val b2 = async(Dispatchers.IO) { gateway.callTool(app.appId, "notes.list", buildJsonObject { put("blocker", true) }, timeoutMs = 4_000L) }
            assertTrue(blockersEntered.await(3, TimeUnit.SECONDS))
            readyToQueueWrite.countDown()
            waitUntilQueued(1)

            // Cancel the queued write BEFORE blockers release.
            writeJob.cancel()
            val caught = try {
                writeJob.await()
                fail("Cancelled queued write must throw CancellationException")
                null
            } catch (ce: CancellationException) {
                ce
            }
            assertNotNull(caught)
            releaseBlockers.countDown()
            b1.await()
            b2.await()
            drainSharedPool()

            // Must NEVER dispatch late, and confirmed non-dispatch must NOT leave OUTCOME_UNKNOWN!
            assertEquals(0, writeCalls.get())
            assertTrue(savedNotes.isEmpty())
            assertFalse("Undispatched cancellation must NOT leave unresolved write barrier", secure.hasUnresolvedWrite())
            assertNull("Journal must be cleared after confirmed undispatched cancellation", journal.load())
            val row = (ledger.listForTask("task-cancel") as LedgerReadResult.Success).value.single()
            assertEquals(AutonomousOperationState.DEFINITELY_FAILED, row.state)
            assertEquals("CANCELLED_BEFORE_DISPATCH", row.statusCode)
        } finally {
            readyToQueueWrite.countDown()
            releaseBlockers.countDown()
            gateway.onBeforeToolCallDispatchForTests = null
            onExecuteHook = null
            gateway.shutdown()
            drainSharedPool()
        }
    }

    @Test
    fun writeRevokedDuringPackageIdentityVerificationNeverDispatches() = runBlocking {
        val app = setupApp()
        val (adapter, secure, stores) = newSecure()
        val (journal, ledger) = stores
        val writeTool = adapter.listAuthorizedTools().first { it.aapToolName == "notes.create" }
        val inIdentityVerify = CountDownLatch(1)
        val releaseIdentityVerify = CountDownLatch(1)
        val armHook = AtomicBoolean(false)
        try {
            gateway.onBeforeToolCallDispatchForTests = { _, toolName ->
                if (toolName == "notes.create") armHook.set(true)
            }
            pm.onSignerRead = {
                if (armHook.compareAndSet(true, false)) {
                    inIdentityVerify.countDown()
                    releaseIdentityVerify.await(5, TimeUnit.SECONDS)
                }
            }

            val writeJob = async(Dispatchers.IO) {
                secure.execute(
                    SecureToolExecutionRequest(
                        caller = TrustedCallerPrincipal.localAgent(),
                        runId = "run-id-verify-revoke",
                        trustRef = writeTool.trustRef,
                        aapToolName = writeTool.aapToolName,
                        expectedToolDefinition = writeTool,
                        arguments = buildJsonObject { put("title", "Revoked During Identity Check") },
                        timeoutMs = 4_000L,
                        autonomousContext = AutonomousOperationContext("task-idv", "step-1", "op-1", 1, ledger)
                    )
                )
            }
            assertTrue("Must pause inside PackageIdentityVerifier before dispatch", inIdentityVerify.await(3, TimeUnit.SECONDS))
            permissionStore.revoke(app.identity, "notes.write")
            releaseIdentityVerify.countDown()

            val outcome = writeJob.await()
            assertEquals(ToolExecutionStatus.DENIED_PERMISSION, outcome.toolResult.status)
            assertFalse(outcome.outcomeUncertain)
            assertFalse(secure.hasUnresolvedWrite())
            assertNull(journal.load())
            assertEquals(0, writeCalls.get())
            assertTrue(savedNotes.isEmpty())
            val row = (ledger.listForTask("task-idv") as LedgerReadResult.Success).value.single()
            assertEquals(AutonomousOperationState.DEFINITELY_FAILED, row.state)
        } finally {
            releaseIdentityVerify.countDown()
            pm.onSignerRead = null
            gateway.onBeforeToolCallDispatchForTests = null
            gateway.shutdown()
            drainSharedPool()
        }
    }

    @Test
    fun revocationAfterDispatchPreservesCommittedWriteReceiptAndWithholdsRead() = runBlocking {
        val app = setupApp()
        val (adapter, secure, stores) = newSecure()
        val (journal, ledger) = stores
        val writeTool = adapter.listAuthorizedTools().first { it.aapToolName == "notes.create" }

        // Part A: WRITE already dispatched across Binder -> revoke mid-flight -> committed receipt MUST NOT be discarded!
        val writeEnteredRemote = CountDownLatch(1)
        val releaseRemoteWrite = CountDownLatch(1)
        try {
            onExecuteHook = { req ->
                if (req.contains("notes.create")) {
                    writeEnteredRemote.countDown()
                    releaseRemoteWrite.await(5, TimeUnit.SECONDS)
                }
            }
            val writeJob = async(Dispatchers.IO) {
                secure.execute(
                    SecureToolExecutionRequest(
                        caller = TrustedCallerPrincipal.localAgent(),
                        runId = "run-post-dispatch-write",
                        trustRef = writeTool.trustRef,
                        aapToolName = writeTool.aapToolName,
                        expectedToolDefinition = writeTool,
                        arguments = buildJsonObject { put("title", "Committed Before Revoke") },
                        timeoutMs = 4_000L,
                        autonomousContext = AutonomousOperationContext("task-post-w", "step-1", "op-1", 1, ledger)
                    )
                )
            }
            assertTrue(writeEnteredRemote.await(3, TimeUnit.SECONDS))
            permissionStore.revoke(app.identity, "notes.write")
            releaseRemoteWrite.countDown()

            val writeOutcome = writeJob.await()
            assertTrue("Already-dispatched write with valid receipt must preserve commit fact", writeOutcome.isSuccess)
            assertEquals(1, writeCalls.get())
            assertEquals(listOf("note-1"), savedNotes.toList())
            assertFalse(secure.hasUnresolvedWrite())
            assertNull(journal.load())
            val row = (ledger.listForTask("task-post-w") as LedgerReadResult.Success).value.single()
            assertEquals(AutonomousOperationState.CONFIRMED_SUCCESS, row.state)

            // Subsequent write attempt after revocation is blocked immediately.
            val second = gateway.callTool(app.appId, "notes.create", buildJsonObject { put("title", "Blocked") }, idempotencyKey = "idem-blocked-002")
            assertEquals(AapErrorType.PERMISSION_DENIED.name, second.envelope.error?.data?.errorType)
            assertEquals(1, writeCalls.get())

            // Part B: READ already dispatched across Binder -> revoke mid-flight -> remote ran, but response is withheld!
            val readEnteredRemote = CountDownLatch(1)
            val releaseRemoteRead = CountDownLatch(1)
            onExecuteHook = { req ->
                if (req.contains("notes.list")) {
                    readEnteredRemote.countDown()
                    releaseRemoteRead.await(5, TimeUnit.SECONDS)
                }
            }
            val readJob = async(Dispatchers.IO) {
                gateway.callTool(app.appId, "notes.list", buildJsonObject {}, timeoutMs = 4_000L)
            }
            assertTrue(readEnteredRemote.await(3, TimeUnit.SECONDS))
            permissionStore.revoke(app.identity, "notes.read")
            releaseRemoteRead.countDown()

            val readRes = readJob.await()
            assertTrue("Post-revocation read result must be withheld", readRes.envelope.isError)
            assertEquals(AapErrorType.PERMISSION_DENIED.name, readRes.envelope.error?.data?.errorType)
            assertEquals(JsonPrimitive(true), readRes.envelope.error?.data?.details?.get("dispatched"))
            assertEquals(JsonPrimitive(false), readRes.envelope.error?.data?.details?.get("outcomeUnknown"))
            assertEquals(1, readCalls.get())
        } finally {
            releaseRemoteWrite.countDown()
            onExecuteHook = null
            gateway.shutdown()
            drainSharedPool()
        }
    }

    @Test
    fun timeoutAfterDispatchAndRevocationBeforeSameKeyRecoveryPreserveBarrier() = runBlocking {
        val app = setupApp()
        val (adapter, secure, stores) = newSecure()
        val (journal, ledger) = stores
        val writeTool = adapter.listAuthorizedTools().first { it.aapToolName == "notes.create" }
        val writeEnteredRemote = CountDownLatch(1)
        val releaseRemoteWrite = CountDownLatch(1)
        try {
            onExecuteHook = { req ->
                if (req.contains("notes.create")) {
                    writeEnteredRemote.countDown()
                    releaseRemoteWrite.await(5, TimeUnit.SECONDS)
                }
            }
            val outcome = secure.execute(
                SecureToolExecutionRequest(
                    caller = TrustedCallerPrincipal.localAgent(),
                    runId = "run-timeout-after-dispatch",
                    trustRef = writeTool.trustRef,
                    aapToolName = writeTool.aapToolName,
                    expectedToolDefinition = writeTool,
                    arguments = buildJsonObject { put("title", "Timed Out After Dispatch") },
                    timeoutMs = 250L,
                    autonomousContext = AutonomousOperationContext("task-to", "step-1", "op-1", 1, ledger)
                )
            )
            assertTrue(writeEnteredRemote.await(2, TimeUnit.SECONDS))
            assertEquals(ToolExecutionStatus.TIMEOUT_OUTCOME_UNKNOWN, outcome.toolResult.status)
            assertTrue(outcome.outcomeUncertain)
            assertTrue(secure.hasUnresolvedWrite())
            val retry = checkNotNull(outcome.pendingWriteRetry)
            assertEquals(retry.idempotencyKey, journal.load()?.idempotencyKey)

            // Let the stalled remote worker finish committing note-1, then clear hook.
            releaseRemoteWrite.countDown()
            drainSharedPool()
            onExecuteHook = null
            assertEquals(1, writeCalls.get())
            assertEquals(listOf("note-1"), savedNotes.toList())

            // Revoke write permission BEFORE attempting same-key recovery -> MUST refuse and preserve barrier!
            permissionStore.revoke(app.identity, "notes.write")
            val deniedRetry = secure.retryUnresolvedWrite(retry)
            assertEquals(ToolExecutionStatus.DENIED_PERMISSION, deniedRetry.status)
            assertTrue("Barrier must stay intact after denied recovery", secure.hasUnresolvedWrite())
            assertEquals(retry.idempotencyKey, journal.load()?.idempotencyKey)
            assertEquals(1, writeCalls.get())

            // Re-grant permission and retry with the ORIGINAL key -> replays note-1 without creating note-2!
            permissionStore.grant(app.identity, "notes.write")
            val recovered = secure.retryUnresolvedWrite(retry)
            assertEquals(ToolExecutionStatus.REPLAYED, recovered.status)
            assertEquals(1, writeCalls.get())
            assertEquals(listOf("note-1"), savedNotes.toList())
            assertFalse(secure.hasUnresolvedWrite())
            assertNull(journal.load())
            val row = (ledger.listForTask("task-to") as LedgerReadResult.Success).value.single()
            assertEquals(AutonomousOperationState.CONFIRMED_SUCCESS, row.state)
            assertEquals("note-1", row.businessObjectId)
        } finally {
            releaseRemoteWrite.countDown()
            onExecuteHook = null
            gateway.shutdown()
            drainSharedPool()
        }
    }

    @Test
    fun revokeThenRegrantWhileQueuedRejectsStaleRequestAndAllowsFreshRequest() = runBlocking {
        val app = setupApp()
        val blockersEntered = CountDownLatch(2)
        val releaseBlockers = CountDownLatch(1)
        try {
            onExecuteHook = { req ->
                if (req.contains("\"blocker\":true")) {
                    blockersEntered.countDown()
                    releaseBlockers.await(5, TimeUnit.SECONDS)
                }
            }
            val b1 = async(Dispatchers.IO) { gateway.callTool(app.appId, "notes.list", buildJsonObject { put("blocker", true) }, timeoutMs = 4_000L) }
            val b2 = async(Dispatchers.IO) { gateway.callTool(app.appId, "notes.list", buildJsonObject { put("blocker", true) }, timeoutMs = 4_000L) }
            assertTrue(blockersEntered.await(3, TimeUnit.SECONDS))

            val staleQueuedWrite = async(Dispatchers.IO) {
                gateway.callTool(app.appId, "notes.create", buildJsonObject { put("title", "Pre-Revoke") }, idempotencyKey = "idem-stale-001", timeoutMs = 4_000L)
            }
            waitUntilQueued(1)

            // Revoke AND immediately re-grant while staleQueuedWrite is still parked in queue!
            permissionStore.revoke(app.identity, "notes.write")
            permissionStore.grant(app.identity, "notes.write")
            releaseBlockers.countDown()

            val staleRes = staleQueuedWrite.await()
            b1.await()
            b2.await()
            assertTrue("Stale request queued before revoke-regrant must still be denied", staleRes.envelope.isError)
            assertEquals(AapErrorType.PERMISSION_DENIED.name, staleRes.envelope.error?.data?.errorType)
            assertEquals(JsonPrimitive(false), staleRes.envelope.error?.data?.details?.get("dispatched"))
            assertEquals(0, writeCalls.get())

            // Fresh request started AFTER re-grant succeeds cleanly.
            val freshRes = gateway.callTool(app.appId, "notes.create", buildJsonObject { put("title", "Post-Regrant") }, idempotencyKey = "idem-fresh-001", timeoutMs = 4_000L)
            assertTrue("Expected freshRes success after re-grant, got ${freshRes.envelope}", freshRes.envelope.isSuccess)
            assertEquals(1, writeCalls.get())
            assertEquals(listOf("note-1"), savedNotes.toList())
        } finally {
            releaseBlockers.countDown()
            onExecuteHook = null
            gateway.shutdown()
            drainSharedPool()
        }
    }

    @Test
    fun simultaneousRevocationAndGenerationRetirementWhileQueuedNeverDispatches() = runBlocking {
        val app = setupApp()
        val blockersEntered = CountDownLatch(2)
        val releaseBlockers = CountDownLatch(1)
        try {
            onExecuteHook = { req ->
                if (req.contains("\"blocker\":true")) {
                    blockersEntered.countDown()
                    releaseBlockers.await(5, TimeUnit.SECONDS)
                }
            }
            val b1 = async(Dispatchers.IO) { gateway.callTool(app.appId, "notes.list", buildJsonObject { put("blocker", true) }, timeoutMs = 4_000L) }
            val b2 = async(Dispatchers.IO) { gateway.callTool(app.appId, "notes.list", buildJsonObject { put("blocker", true) }, timeoutMs = 4_000L) }
            assertTrue(blockersEntered.await(3, TimeUnit.SECONDS))

            val queued = async(Dispatchers.IO) {
                gateway.callTool(app.appId, "notes.create", buildJsonObject { put("title", "Race") }, idempotencyKey = "idem-race-001", timeoutMs = 4_000L)
            }
            waitUntilQueued(1)

            // Trigger BOTH permission revocation AND Binder binding death (generation retirement) simultaneously!
            permissionStore.revoke(app.identity, "notes.write")
            activeConn?.onBindingDied(null)
            releaseBlockers.countDown()

            val res = queued.await()
            b1.await()
            b2.await()
            assertTrue(res.envelope.isError)
            val errType = res.envelope.error?.data?.errorType
            assertTrue(
                "Expected PERMISSION_DENIED or APP_UNAVAILABLE, got $errType",
                errType == AapErrorType.PERMISSION_DENIED.name || errType == AapErrorType.APP_UNAVAILABLE.name
            )
            assertEquals(JsonPrimitive(false), res.envelope.error?.data?.details?.get("dispatched"))
            assertEquals(JsonPrimitive(false), res.envelope.error?.data?.details?.get("outcomeUnknown"))
            assertEquals(0, writeCalls.get())
            assertTrue(savedNotes.isEmpty())
        } finally {
            releaseBlockers.countDown()
            onExecuteHook = null
            gateway.shutdown()
            drainSharedPool()
        }
    }

    @Test
    fun normalAuthorizedQueuedRequestsSucceedCleanly() = runBlocking {
        val app = setupApp()
        val (adapter, secure, stores) = newSecure()
        val (journal, ledger) = stores
        val writeTool = adapter.listAuthorizedTools().first { it.aapToolName == "notes.create" }
        val blockersEntered = CountDownLatch(2)
        val releaseBlockers = CountDownLatch(1)
        val readyToQueueWrite = CountDownLatch(1)
        val writeEnteringQueue = CountDownLatch(1)
        try {
            onExecuteHook = { req ->
                if (req.contains("\"blocker\":true")) {
                    blockersEntered.countDown()
                    releaseBlockers.await(5, TimeUnit.SECONDS)
                }
            }
            gateway.onBeforeToolCallDispatchForTests = { _, toolName ->
                if (toolName == "notes.create") {
                    writeEnteringQueue.countDown()
                    assertTrue(readyToQueueWrite.await(3, TimeUnit.SECONDS))
                }
            }

            val writeJob = async(Dispatchers.IO) {
                secure.execute(
                    SecureToolExecutionRequest(
                        caller = TrustedCallerPrincipal.localAgent(),
                        runId = "run-normal-queued",
                        trustRef = writeTool.trustRef,
                        aapToolName = writeTool.aapToolName,
                        expectedToolDefinition = writeTool,
                        arguments = buildJsonObject { put("title", "Normal Authorized") },
                        timeoutMs = 4_000L,
                        autonomousContext = AutonomousOperationContext("task-ok", "step-1", "op-1", 1, ledger)
                    )
                )
            }
            assertTrue(writeEnteringQueue.await(3, TimeUnit.SECONDS))
            val b1 = async(Dispatchers.IO) { gateway.callTool(app.appId, "notes.list", buildJsonObject { put("blocker", true) }, timeoutMs = 4_000L) }
            val b2 = async(Dispatchers.IO) { gateway.callTool(app.appId, "notes.list", buildJsonObject { put("blocker", true) }, timeoutMs = 4_000L) }
            assertTrue(blockersEntered.await(3, TimeUnit.SECONDS))
            readyToQueueWrite.countDown()
            waitUntilQueued(1)

            // Release without revoking -> normal authorized queued write completes cleanly!
            releaseBlockers.countDown()
            val outcome = writeJob.await()
            assertTrue(b1.await().envelope.isSuccess)
            assertTrue(b2.await().envelope.isSuccess)

            assertTrue(outcome.isSuccess)
            assertEquals(ToolExecutionStatus.SUCCESS, outcome.toolResult.status)
            assertFalse(outcome.outcomeUncertain)
            assertFalse(secure.hasUnresolvedWrite())
            assertNull(journal.load())
            assertEquals(1, writeCalls.get())
            assertEquals(listOf("note-1"), savedNotes.toList())
            val row = (ledger.listForTask("task-ok") as LedgerReadResult.Success).value.single()
            assertEquals(AutonomousOperationState.CONFIRMED_SUCCESS, row.state)
            assertEquals("note-1", row.businessObjectId)
        } finally {
            readyToQueueWrite.countDown()
            releaseBlockers.countDown()
            gateway.onBeforeToolCallDispatchForTests = null
            onExecuteHook = null
            gateway.shutdown()
            drainSharedPool()
        }
    }

    @Test
    fun writeTimedOutWhileQueuedNeverDispatchesAndClearsBarrier() = runBlocking {
        val app = setupApp()
        val (adapter, secure, stores) = newSecure()
        val (journal, ledger) = stores
        val writeTool = adapter.listAuthorizedTools().first { it.aapToolName == "notes.create" }
        val blockersEntered = CountDownLatch(2)
        val releaseBlockers = CountDownLatch(1)
        val readyToQueueWrite = CountDownLatch(1)
        val writeEnteringQueue = CountDownLatch(1)
        try {
            onExecuteHook = { req ->
                if (req.contains("\"blocker\":true")) {
                    blockersEntered.countDown()
                    releaseBlockers.await(5, TimeUnit.SECONDS)
                }
            }
            gateway.onBeforeToolCallDispatchForTests = { _, toolName ->
                if (toolName == "notes.create") {
                    writeEnteringQueue.countDown()
                    assertTrue(readyToQueueWrite.await(3, TimeUnit.SECONDS))
                }
            }

            // Timeout expires while notes.create is parked in BoundedIpcExecutor's queue — BEFORE dispatch!
            val writeJob = async(Dispatchers.IO) {
                secure.execute(
                    SecureToolExecutionRequest(
                        caller = TrustedCallerPrincipal.localAgent(),
                        runId = "run-timeout-before-dispatch",
                        trustRef = writeTool.trustRef,
                        aapToolName = writeTool.aapToolName,
                        expectedToolDefinition = writeTool,
                        arguments = buildJsonObject { put("title", "Queued Timeout") },
                        timeoutMs = 250L,
                        autonomousContext = AutonomousOperationContext("task-qto", "step-1", "op-1", 1, ledger)
                    )
                )
            }
            assertTrue(writeEnteringQueue.await(3, TimeUnit.SECONDS))
            val b1 = async(Dispatchers.IO) { gateway.callTool(app.appId, "notes.list", buildJsonObject { put("blocker", true) }, timeoutMs = 4_000L) }
            val b2 = async(Dispatchers.IO) { gateway.callTool(app.appId, "notes.list", buildJsonObject { put("blocker", true) }, timeoutMs = 4_000L) }
            assertTrue(blockersEntered.await(3, TimeUnit.SECONDS))
            readyToQueueWrite.countDown()

            val outcome = writeJob.await()
            releaseBlockers.countDown()
            b1.await()
            b2.await()
            drainSharedPool()

            assertEquals(ToolExecutionStatus.DENIED_UNAVAILABLE, outcome.toolResult.status)
            assertEquals("EXECUTION_TIMEOUT", outcome.toolResult.errorType)
            assertFalse("Pre-dispatch queue timeout must NOT mark outcomeUncertain", outcome.outcomeUncertain)
            assertFalse("Pre-dispatch queue timeout must NOT leave unresolved write barrier", secure.hasUnresolvedWrite())
            assertNull("Journal must be cleared after confirmed pre-dispatch timeout", journal.load())
            assertEquals(0, writeCalls.get())
            assertTrue(savedNotes.isEmpty())
            val row = (ledger.listForTask("task-qto") as LedgerReadResult.Success).value.single()
            assertEquals(AutonomousOperationState.DEFINITELY_FAILED, row.state)
        } finally {
            readyToQueueWrite.countDown()
            releaseBlockers.countDown()
            gateway.onBeforeToolCallDispatchForTests = null
            onExecuteHook = null
            gateway.shutdown()
            drainSharedPool()
        }
    }

    @Test
    fun postReadOwnershipDriftAndConnectionLossWithholdStaleReadResults() = runBlocking {
        // Case A: Ownership drift occurs AFTER read dispatched and BEFORE PhoneGateway returns result!
        val app = setupApp()
        val readEntered = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        try {
            onExecuteHook = { req ->
                if (req.contains("notes.list")) {
                    readEntered.countDown()
                    releaseRead.await(5, TimeUnit.SECONDS)
                }
            }
            val readJob = async(Dispatchers.IO) {
                gateway.callTool(app.appId, "notes.list", buildJsonObject {}, timeoutMs = 4_000L)
            }
            assertTrue(readEntered.await(3, TimeUnit.SECONDS))
            // Simulate ownership changing mid-flight while catalog still points to the old route -> Unavailable!
            ownerOverride = "com.paos.other.impostor:deadbeef"
            releaseRead.countDown()

            val driftRes = readJob.await()
            assertTrue("Stale read after ownership drift MUST be withheld", driftRes.envelope.isError)
            assertEquals(AapErrorType.APP_UNAVAILABLE.name, driftRes.envelope.error?.data?.errorType)
            assertEquals(JsonPrimitive(true), driftRes.envelope.error?.data?.details?.get("dispatched"))
            assertEquals(JsonPrimitive(false), driftRes.envelope.error?.data?.details?.get("outcomeUnknown"))
            assertNull("Route must be invalidated after Unavailable post-read rejection", gateway.connectedApp(app.appId, app.identity.grantScopeKey))

            // Case B: Binder connection dies mid-flight AFTER read dispatched -> Unavailable, never leaks stale output!
            ownerOverride = null
            onExecuteHook = null
            val reconnected = setupApp()
            val readEntered2 = CountDownLatch(1)
            val releaseRead2 = CountDownLatch(1)
            onExecuteHook = { req ->
                if (req.contains("notes.list")) {
                    readEntered2.countDown()
                    releaseRead2.await(5, TimeUnit.SECONDS)
                }
            }
            val readJob2 = async(Dispatchers.IO) {
                gateway.callTool(reconnected.appId, "notes.list", buildJsonObject {}, timeoutMs = 4_000L)
            }
            assertTrue(readEntered2.await(3, TimeUnit.SECONDS))
            activeConn?.onBindingDied(null)
            releaseRead2.countDown()

            val deadConnRes = readJob2.await()
            assertTrue("Stale read after connection death MUST be withheld", deadConnRes.envelope.isError)
            assertEquals(AapErrorType.APP_UNAVAILABLE.name, deadConnRes.envelope.error?.data?.errorType)
            assertEquals(JsonPrimitive(true), deadConnRes.envelope.error?.data?.details?.get("dispatched"))
            assertEquals(JsonPrimitive(false), deadConnRes.envelope.error?.data?.details?.get("outcomeUnknown"))
        } finally {
            ownerOverride = null
            releaseRead.countDown()
            onExecuteHook = null
            gateway.shutdown()
            drainSharedPool()
        }
    }
}
