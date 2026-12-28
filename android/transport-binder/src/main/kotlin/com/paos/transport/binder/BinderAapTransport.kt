package com.paos.transport.binder

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ApplicationInfo
import android.os.DeadObjectException
import android.os.IBinder
import android.os.RemoteException
import com.paos.protocol.AapCodec
import com.paos.protocol.AapErrorType
import com.paos.protocol.AapResponseEnvelope
import com.paos.protocol.AapTransport
import com.paos.protocol.CallerContext
import com.paos.protocol.TaskTrace
import com.paos.protocol.TraceResult
import com.paos.protocol.TraceStage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.atomic.AtomicBoolean

/** Live authorization verdict evaluated strictly at the Binder dispatch commit boundary. */
sealed interface DispatchAuthorizationResult {
    data class Allowed(val grantedPermissions: Set<String>) : DispatchAuthorizationResult
    data class Denied(val message: String, val missingPermissions: List<String> = emptyList()) : DispatchAuthorizationResult
    data class Unavailable(val message: String) : DispatchAuthorizationResult
}

/** Generation-pinned Binder transport supporting live dispatch-boundary authorization. */
class PinnedBinderTransport internal constructor(
    private val transport: BinderAapTransport,
    private val generation: Long,
    private val authorizeAtDispatch: ((CallerContext) -> DispatchAuthorizationResult)? = null,
    private val onConfirmedNotDispatched: (() -> Unit)? = null
) : AapTransport {
    fun withDispatchAuthorization(
        authorize: (CallerContext) -> DispatchAuthorizationResult,
        onConfirmedNotDispatched: (() -> Unit)? = null
    ): AapTransport = PinnedBinderTransport(transport, generation, authorize, onConfirmedNotDispatched)

    override suspend fun sendRaw(requestJson: String, caller: CallerContext, timeoutMs: Long): String =
        transport.sendChecked(requestJson, caller, timeoutMs, generation, authorizeAtDispatch, onConfirmedNotDispatched)
}

/**
 * Android Binder/AIDL implementation of [AapTransport].
 *
 * Guarantees:
 * - Explicit ComponentName binding after verifying target package signature.
 * - Bounded-concurrency IPC execution via [BoundedIpcExecutor] so synchronous Binder stalls
 *   return [AapErrorType.EXECUTION_TIMEOUT] promptly within `timeoutMs`.
 * - Generation-tokenized connection lifecycle preventing races between bind, disconnect,
 *   rescan, process death, and late ServiceConnection callbacks.
 */
class BinderAapTransport(
    private val context: Context,
    private val componentName: ComponentName,
    private val pinnedCertSha256: String? = null,
    private val ipcExecutor: BoundedIpcExecutor = BoundedIpcExecutor.shared,
    private val expectedInstallation: IdentityVerificationResult.Verified? = null,
    private val wakePackageStarter: ((Intent) -> Boolean)? = null
) : AapTransport {

    private data class BoundHandle(
        val generation: Long,
        val binder: IAapService
    )

    private val appContext = context.applicationContext
    private val bindMutex = Mutex()
    private val stateLock = Any()

    private var currentGeneration: Long = 0L
    private var service: IAapService? = null
    private var activeConnection: ServiceConnection? = null
    private var pendingConnect: CompletableDeferred<IAapService?>? = null

    private val _connectionState = MutableStateFlow(BinderConnectionState.DISCONNECTED)
    val connectionState: StateFlow<BinderConnectionState> = _connectionState.asStateFlow()

    /** Local hint only. Dispatch still verifies the live package, generation and caller. */
    fun isConnected(): Boolean = synchronized(stateLock) { service?.asBinder()?.isBinderAlive == true }

    /** A verified route must never rebind between metadata verification and dispatch. */
    fun connectedTransport(): PinnedBinderTransport {
        val generation = synchronized(stateLock) { currentGeneration }
        return PinnedBinderTransport(this, generation)
    }

    override suspend fun sendRaw(requestJson: String, caller: CallerContext, timeoutMs: Long): String =
        sendChecked(requestJson, caller, timeoutMs, null, null, null)

    internal suspend fun sendChecked(
        requestJson: String,
        caller: CallerContext,
        timeoutMs: Long,
        requiredGeneration: Long?,
        authorizeAtDispatch: ((CallerContext) -> DispatchAuthorizationResult)?,
        onConfirmedNotDispatched: (() -> Unit)?
    ): String {
        val deadline = System.nanoTime() + timeoutMs.coerceAtLeast(1L) * 1_000_000L
        return withContext(Dispatchers.IO) {
            val trace = TaskTrace.current()
            var generation = requiredGeneration ?: synchronized(stateLock) { currentGeneration }
            val submitted = AtomicBoolean(false)
            // A successful Binder response includes the original id. Only parse it on local failures.
            fun failure(
                type: AapErrorType,
                message: String,
                reason: String? = null,
                missingPermissions: List<String> = emptyList()
            ) = AapCodec.encodeResponse(AapResponseEnvelope.error(
                id = AapCodec.parseRequest(requestJson).getOrNull()?.id ?: JsonNull,
                errorType = type, message = message,
                details = buildJsonObject {
                    val wasSubmitted = submitted.get()
                    put("dispatched", wasSubmitted)
                    put("outcomeUnknown", wasSubmitted)
                    if (reason != null) put("reason", reason)
                    if (missingPermissions.isNotEmpty()) {
                        put("missingPermissions", JsonArray(missingPermissions.map { JsonPrimitive(it) }))
                    }
                    if (type == AapErrorType.EXECUTION_TIMEOUT) {
                        put("timeoutMs", timeoutMs)
                        put("remoteCancelled", false)
                    }
                }
            ))
            fun timeout() = failure(AapErrorType.EXECUTION_TIMEOUT, if (submitted.get())
                "Binder IPC timed out. Remote execution may continue. Recover with the original idempotency key."
                else "Binder deadline reached before dispatch.")

            try {
                val handle = if (requiredGeneration != null) {
                    synchronized(stateLock) {
                        if (currentGeneration == requiredGeneration) service?.let { BoundHandle(currentGeneration, it) }
                        else null
                    }
                } else {
                    // Unpinned discovery verifies the package before Android binds it.
                    bindVerified(deadline, trace)
                } ?: return@withContext if (remainingMs(deadline) <= 0) timeout()
                    else failure(AapErrorType.APP_UNAVAILABLE, "Target Binder is unavailable")
                generation = handle.generation
                var livePermissions: Array<String>? = null
                val budget = remainingMs(deadline)
                if (budget <= 0) return@withContext timeout()
                ipcExecutor.executeWithTimeout(
                    budget,
                    targetPackage = componentName.packageName,
                    beforeDispatch = {
                        // Pinned routes already have a Binder. Recheck the installation after the
                        // queue wait, and never rebind or replay an RPC through a retired route.
                        if (requiredGeneration != null) verifyPackage(trace)
                    },
                    onSubmitted = {
                        // Linearization boundary: runs inside BoundedIpcExecutor's cancellation gate
                        // and stateLock AFTER queue wait and PackageManager lookup, NEVER held across Binder IPC.
                        synchronized(stateLock) {
                            if (currentGeneration != generation || service !== handle.binder ||
                                !handle.binder.asBinder().isBinderAlive) throw Unavailable()
                            if (authorizeAtDispatch != null) {
                                when (val auth = authorizeAtDispatch(caller)) {
                                    is DispatchAuthorizationResult.Allowed -> {
                                        livePermissions = auth.grantedPermissions.sorted().toTypedArray()
                                    }
                                    is DispatchAuthorizationResult.Denied -> {
                                        throw DispatchDenied(auth.message, auth.missingPermissions)
                                    }
                                    is DispatchAuthorizationResult.Unavailable -> {
                                        throw Unavailable(auth.message)
                                    }
                                }
                            } else {
                                livePermissions = caller.grantedPermissions.sorted().toTypedArray()
                            }
                            submitted.set(true)
                        }
                    }
                ) {
                    val start = if (trace != null) System.nanoTime() else 0L
                    var response: String? = null
                    try {
                        response = handle.binder.execute(requestJson, checkNotNull(livePermissions))
                        response
                    } finally {
                        trace?.record(TraceStage.IPC, System.nanoTime() - start,
                            when {
                                response == null -> TraceResult.ERROR
                                System.nanoTime() >= deadline -> TraceResult.STALE
                                else -> TraceResult.OK
                            },
                            requestJson.toByteArray().size, response?.toByteArray()?.size ?: 0)
                    }
                } ?: failure(AapErrorType.EXECUTION_FAILED, "Binder returned no response", "nullBinderResponse")
            } catch (e: DispatchDenied) {
                // Keep healthy Binder intact; only this call's live authorization failed before dispatch.
                failure(AapErrorType.PERMISSION_DENIED, e.message ?: "Permission revoked before dispatch",
                    "permissionRevokedBeforeDispatch", e.missingPermissions)
            } catch (e: Unavailable) {
                invalidateGeneration(generation)
                failure(AapErrorType.APP_UNAVAILABLE, e.message ?: "Binder or package identity changed before dispatch")
            } catch (e: RemoteException) {
                invalidateGeneration(generation)
                failure(AapErrorType.APP_UNAVAILABLE, "Binder remote failure",
                    if (e is DeadObjectException) "deadObjectAfterDispatch" else "remoteExceptionAfterDispatch")
            } catch (_: SecurityException) {
                invalidateGeneration(generation)
                failure(AapErrorType.PERMISSION_DENIED, "Android denied Binder access")
            } catch (_: TimeoutCancellationException) {
                if (!submitted.get()) onConfirmedNotDispatched?.invoke()
                currentCoroutineContext().ensureActive()
                timeout()
            } catch (cancel: CancellationException) {
                // BoundedIpcExecutor's finally synchronized on `gate` before rethrowing, so `!submitted.get()`
                // proves the worker never entered onSubmitted() or handle.binder.execute().
                if (!submitted.get()) onConfirmedNotDispatched?.invoke()
                throw cancel
            } catch (_: Exception) {
                failure(if (submitted.get()) AapErrorType.EXECUTION_FAILED else AapErrorType.APP_UNAVAILABLE,
                    "Binder transport error", "unexpectedTransportException")
            }
        }
    }

    private class Unavailable(message: String? = null) : Exception(message)
    private class DispatchDenied(message: String, val missingPermissions: List<String>) : Exception(message)

    private fun verifyPackage(trace: TaskTrace?): IdentityVerificationResult.Verified {
        val start = if (trace != null) System.nanoTime() else 0L
        var result = TraceResult.ERROR
        try {
            val current = PackageIdentityVerifier.verifyTargetApp(appContext, componentName.packageName, pinnedCertSha256)
            val expected = expectedInstallation
            if (current !is IdentityVerificationResult.Verified ||
                expected != null && (current.identity != expected.identity || expected.installVersion == null ||
                    current.installVersion != expected.installVersion)) {
                result = TraceResult.REJECTED
                throw Unavailable()
            }
            result = TraceResult.OK
            return current
        } finally {
            trace?.record(TraceStage.PACKAGE_VERIFY, System.nanoTime() - start, result)
        }
    }

    private suspend fun bindVerified(deadline: Long, trace: TaskTrace?): BoundHandle? {
        repeat(2) {
            val stopped = verifyPackage(trace).stopped
            val budget = remainingMs(deadline)
            if (budget <= 0) return null
            val handle = ensureBound(budget, stopped) ?: return null
            if (handle.binder.asBinder().isBinderAlive) return handle
            invalidateGeneration(handle.generation) // Safe pre-dispatch recovery only.
        }
        return null
    }

    private suspend fun ensureBound(timeoutMs: Long, targetStopped: Boolean): BoundHandle? {
        val bindStartNs = System.nanoTime()
        return withTimeout(timeoutMs.coerceAtLeast(1L)) {
            bindMutex.withLock {
                val spentMs = (System.nanoTime() - bindStartNs) / 1_000_000L
                val remainingBindBudgetMs = (timeoutMs - spentMs).coerceAtLeast(1L)

                synchronized(stateLock) {
                    val current = service
                    if (current != null && current.asBinder().isBinderAlive) {
                        _connectionState.value = BinderConnectionState.CONNECTED
                        return@withLock BoundHandle(currentGeneration, current)
                    }
                }

                // A running package may simply be cold. Do not unbind a legitimate pending
                // service after 2.5s and launch a second activity for an unrelated reason.
                val firstAttemptBudget = if (targetStopped) remainingBindBudgetMs.coerceAtMost(500L)
                    else remainingBindBudgetMs

                val firstHandle = attemptSingleBind(firstAttemptBudget, rethrowTimeout = false)
                if (firstHandle != null) return@withLock firstHandle

                // First bind failed or timed out (common on HyperOS/MIUI when target app is stopped=true).
                // Attempt a one-shot transparent wake Activity in the verified PAOS target package, then rebind!
                val elapsedAfterFirstMs = (System.nanoTime() - bindStartNs) / 1_000_000L
                val remainingForWakeAndRetryMs = timeoutMs - elapsedAfterFirstMs
                if (remainingForWakeAndRetryMs >= 600L && (targetStopped || isTargetPackageStopped()) && tryWakeTargetPackage()) {
                    delay(350L)
                    val elapsedAfterWakeMs = (System.nanoTime() - bindStartNs) / 1_000_000L
                    val retryBudget = (timeoutMs - elapsedAfterWakeMs).coerceAtLeast(1L)
                    val retriedHandle = attemptSingleBind(retryBudget, rethrowTimeout = true)
                    if (retriedHandle != null) return@withLock retriedHandle
                }
                null
            }
        }
    }

    private fun isTargetPackageStopped(): Boolean {
        return runCatching {
            val info = appContext.packageManager.getApplicationInfo(componentName.packageName, 0)
            (info.flags and ApplicationInfo.FLAG_STOPPED) != 0
        }.getOrDefault(false)
    }

    private fun tryWakeTargetPackage(): Boolean {
        val wakeIntent = Intent(BinderConstants.ACTION_WAKE_AAP_APP).apply {
            setPackage(componentName.packageName)
            addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        }
        val starter = wakePackageStarter
        if (starter != null) {
            if (runCatching { starter(wakeIntent) }.getOrDefault(false)) {
                return true
            }
        }
        return runCatching {
            appContext.startActivity(
                Intent(wakeIntent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            true
        }.getOrDefault(false)
    }

    private suspend fun attemptSingleBind(bindBudgetMs: Long, rethrowTimeout: Boolean): BoundHandle? {
        val trace = TaskTrace.current()
        val start = if (trace != null) System.nanoTime() else 0L
        var result = TraceResult.ERROR
        try {
            val handle = bindOnce(bindBudgetMs)
            result = if (handle == null) TraceResult.UNAVAILABLE else TraceResult.OK
            return handle
        } catch (e: TimeoutCancellationException) {
            result = TraceResult.TIMEOUT
            currentCoroutineContext().ensureActive()
            if (rethrowTimeout) throw e
            return null
        } catch (cancel: CancellationException) {
            result = TraceResult.CANCELLED
            throw cancel
        } finally {
            trace?.record(TraceStage.BIND, System.nanoTime() - start, result)
        }
    }

    private suspend fun bindOnce(bindBudgetMs: Long): BoundHandle? {
        val myGen: Long
        val deferred = CompletableDeferred<IAapService?>()
        val staleConnToUnbind: ServiceConnection?

        val conn = object : ServiceConnection {
            private var boundGen: Long = -1L

            fun attachGeneration(gen: Long): ServiceConnection {
                boundGen = gen
                return this
            }

            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                var unbindLate = false
                synchronized(stateLock) {
                    if (boundGen != currentGeneration) {
                        unbindLate = true
                    } else {
                        val iface = IAapService.Stub.asInterface(binder)
                        service = iface
                        _connectionState.value = if (iface != null) {
                            BinderConnectionState.CONNECTED
                        } else {
                            BinderConnectionState.UNAVAILABLE
                        }
                        if (!deferred.isCompleted) deferred.complete(iface)
                    }
                }
                if (unbindLate) {
                    runCatching { appContext.unbindService(this) }
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                // Never reuse a reconnect callback as the old instance's identity.
                invalidateGeneration(boundGen)
            }

            override fun onBindingDied(name: ComponentName?) {
                invalidateGeneration(boundGen)
            }

            override fun onNullBinding(name: ComponentName?) {
                invalidateGeneration(boundGen)
            }
        }

        synchronized(stateLock) {
            staleConnToUnbind = activeConnection
            pendingConnect?.complete(null)
            currentGeneration += 1
            myGen = currentGeneration
            service = null
            activeConnection = conn.attachGeneration(myGen)
            pendingConnect = deferred
            _connectionState.value = BinderConnectionState.CONNECTING
        }

        if (staleConnToUnbind != null) {
            runCatching { appContext.unbindService(staleConnToUnbind) }
        }

        val intent = Intent(BinderConstants.ACTION_AAP_SERVICE).apply {
            component = componentName
            addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
        }

        val bound = try {
            appContext.bindService(intent, conn, Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT)
        } catch (e: SecurityException) {
            invalidateGeneration(myGen)
            throw e
        } catch (_: Exception) {
            invalidateGeneration(myGen)
            return null
        }

        if (!bound) {
            invalidateGeneration(myGen)
            return null
        }

        val iface = try {
            withTimeout(bindBudgetMs.coerceAtLeast(1L)) { deferred.await() }
        } catch (e: CancellationException) {
            invalidateGeneration(myGen)
            throw e
        }

        if (iface == null) {
            invalidateGeneration(myGen)
            return null
        }

        val stillCurrent = synchronized(stateLock) { myGen == currentGeneration && service != null }
        return if (stillCurrent) BoundHandle(myGen, iface) else null
    }

    /**
     * Thread-safe disconnect; advances generation so any late ServiceConnection callback
     * from an in-flight bind self-unbinds and cannot corrupt future connections.
     */
    fun disconnect() = retire(null, BinderConnectionState.DISCONNECTED)

    private fun invalidateGeneration(gen: Long) = retire(gen, BinderConnectionState.UNAVAILABLE)

    private fun retire(gen: Long?, state: BinderConnectionState) {
        val connToUnbind: ServiceConnection?
        synchronized(stateLock) {
            if (gen != null && gen != currentGeneration) return
            currentGeneration += 1
            connToUnbind = activeConnection
            activeConnection = null
            service = null
            pendingConnect?.complete(null)
            pendingConnect = null
            _connectionState.value = state
        }
        if (connToUnbind != null) {
            runCatching { appContext.unbindService(connToUnbind) }
        }
    }

    private fun remainingMs(deadlineNs: Long): Long =
        ((deadlineNs - System.nanoTime()) / 1_000_000L)
}
