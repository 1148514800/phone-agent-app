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
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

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
    fun connectedTransport(): AapTransport {
        val generation = synchronized(stateLock) { currentGeneration }
        return object : AapTransport {
            override suspend fun sendRaw(requestJson: String, caller: CallerContext, timeoutMs: Long) =
                sendChecked(requestJson, caller, timeoutMs, generation)
        }
    }

    override suspend fun sendRaw(requestJson: String, caller: CallerContext, timeoutMs: Long): String =
        sendChecked(requestJson, caller, timeoutMs, null)

    private suspend fun sendChecked(
        requestJson: String,
        caller: CallerContext,
        timeoutMs: Long,
        requiredGeneration: Long?
    ): String = withContext(Dispatchers.IO) {
        val parsed = AapCodec.parseRequest(requestJson).getOrNull()
        val requestId = parsed?.id ?: JsonNull
        val deadlineNs = System.nanoTime() + (timeoutMs.coerceAtLeast(1L) * 1_000_000L)

        // Always verify target app identity before binding/calling
        val stopped = when (val identityCheck = PackageIdentityVerifier.verifyTargetApp(
            context = appContext,
            targetPackageName = componentName.packageName,
            pinnedCertSha256 = pinnedCertSha256
        )) {
            is IdentityVerificationResult.Rejected -> {
                disconnect()
                _connectionState.value = BinderConnectionState.UNAVAILABLE
                return@withContext AapCodec.encodeResponse(
                    AapResponseEnvelope.error(
                        id = requestId,
                        errorType = AapErrorType.APP_UNAVAILABLE,
                        message = "Target app unavailable or failed identity verification: ${identityCheck.reason}",
                        details = buildJsonObject {
                            put("dispatched", false)
                            put("outcomeUnknown", false)
                        }
                    )
                )
            }
            is IdentityVerificationResult.Verified -> identityCheck.stopped
        }

        // No business RPC is repeated at the transport layer. A higher layer must
        // recheck grants and credentials before any retry, including a read.
        executeWithSingleRebind(requestJson, caller, requestId, deadlineNs, timeoutMs, requiredGeneration, stopped)
    }

    private fun timeoutResponse(requestId: JsonElement, timeoutMs: Long, dispatched: Boolean = true): String =
        AapCodec.encodeResponse(
            AapResponseEnvelope.error(
                id = requestId,
                errorType = AapErrorType.EXECUTION_TIMEOUT,
                message = if (dispatched) {
                    "Binder IPC timed out after ${timeoutMs}ms. Remote execution is NOT cancelled; retry write calls only with the original idempotencyKey."
                } else {
                    "Binder bind timed out after ${timeoutMs}ms before dispatching request."
                },
                details = buildJsonObject {
                    put("timeoutMs", timeoutMs)
                    put("dispatched", dispatched)
                    put("outcomeUnknown", dispatched)
                    put("remoteCancelled", false)
                },
                retryable = true
            )
        )

    private suspend fun executeWithSingleRebind(
        requestJson: String,
        caller: CallerContext,
        requestId: JsonElement,
        deadlineNs: Long,
        totalTimeoutMs: Long,
        requiredGeneration: Long?,
        stopped: Boolean
    ): String {
        val permissionsArray = caller.grantedPermissions.sorted().toTypedArray()

        for (attempt in 0..1) {
            val remainingForBind = remainingMs(deadlineNs)
            if (remainingForBind <= 0L) return timeoutResponse(requestId, totalTimeoutMs, dispatched = false)

            val handle = try {
                if (requiredGeneration == null) ensureBound(remainingForBind, stopped)
                else synchronized(stateLock) {
                    if (currentGeneration == requiredGeneration) service?.let { BoundHandle(currentGeneration, it) }
                    else null
                }
            } catch (_: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                return timeoutResponse(requestId, totalTimeoutMs, dispatched = false)
            } catch (e: SecurityException) {
                disconnect()
                return AapCodec.encodeResponse(
                    AapResponseEnvelope.error(
                        id = requestId,
                        errorType = AapErrorType.PERMISSION_DENIED,
                        message = "Binder bind rejected by Android security policy: ${e.message ?: "permission denied"}",
                        details = buildJsonObject {
                            put("dispatched", false)
                            put("outcomeUnknown", false)
                        }
                    )
                )
            }

            if (handle == null) {
                return AapCodec.encodeResponse(
                    AapResponseEnvelope.error(
                        id = requestId,
                        errorType = AapErrorType.APP_UNAVAILABLE,
                        message = "Unable to bind to ${componentName.flattenToShortString()}",
                        details = buildJsonObject {
                            put("dispatched", false)
                            put("outcomeUnknown", false)
                        }
                    )
                )
            }

            // Pre-dispatch liveness check: if cached binder already died BEFORE sending, rebind once safely!
            if (!handle.binder.asBinder().isBinderAlive) {
                invalidateGeneration(handle.generation)
                if (requiredGeneration == null && attempt == 0) continue
                return AapCodec.encodeResponse(
                    AapResponseEnvelope.error(
                        id = requestId,
                        errorType = AapErrorType.APP_UNAVAILABLE,
                        message = "Target binder was not alive prior to dispatch",
                        details = buildJsonObject {
                            put("dispatched", false)
                            put("outcomeUnknown", false)
                        }
                    )
                )
            }

            val remainingForIpc = remainingMs(deadlineNs)
            if (remainingForIpc <= 0L) return timeoutResponse(requestId, totalTimeoutMs, dispatched = false)

            var submitted = false
            try {
                val rawResponse = ipcExecutor.executeWithTimeout(remainingForIpc, onSubmitted = { submitted = true }) {
                    handle.binder.execute(requestJson, permissionsArray)
                }
                return rawResponse ?: AapCodec.encodeResponse(
                    AapResponseEnvelope.error(
                        id = requestId,
                        errorType = AapErrorType.EXECUTION_FAILED,
                        message = "Remote Binder service returned null response",
                        details = buildJsonObject {
                            put("dispatched", true)
                            put("outcomeUnknown", true)
                            put("reason", "nullBinderResponse")
                        }
                    )
                )
            } catch (_: DeadObjectException) {
                // Target process died DURING Binder IPC!
                invalidateGeneration(handle.generation)
                return AapCodec.encodeResponse(
                    AapResponseEnvelope.error(
                        id = requestId,
                        errorType = AapErrorType.APP_UNAVAILABLE,
                        message = "Target service process terminated after Binder dispatch (DeadObjectException); remote outcome is unknown.",
                        details = buildJsonObject {
                            put("dispatched", true)
                            put("outcomeUnknown", true)
                            put("reason", "deadObjectAfterDispatch")
                        }
                    )
                )
            } catch (e: SecurityException) {
                invalidateGeneration(handle.generation)
                return AapCodec.encodeResponse(
                    AapResponseEnvelope.error(
                        id = requestId,
                        errorType = AapErrorType.PERMISSION_DENIED,
                        message = "Binder security check rejected call: ${e.message ?: "permission denied"}",
                        details = buildJsonObject {
                            put("dispatched", true)
                            put("outcomeUnknown", false)
                        }
                    )
                )
            } catch (e: RemoteException) {
                invalidateGeneration(handle.generation)
                return AapCodec.encodeResponse(
                    AapResponseEnvelope.error(
                        id = requestId,
                        errorType = AapErrorType.APP_UNAVAILABLE,
                        message = "Binder remote failure after dispatch: ${e.message ?: "remote exception"}",
                        details = buildJsonObject {
                            put("dispatched", true)
                            put("outcomeUnknown", true)
                            put("reason", "remoteExceptionAfterDispatch")
                        }
                    )
                )
            } catch (_: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                return timeoutResponse(requestId, totalTimeoutMs, dispatched = submitted)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return AapCodec.encodeResponse(
                    AapResponseEnvelope.error(
                        id = requestId,
                        errorType = AapErrorType.EXECUTION_FAILED,
                        message = "Unexpected Binder transport error (${totalTimeoutMs}ms budget): ${e.message ?: "unknown"}",
                        details = buildJsonObject {
                            put("dispatched", true)
                            put("outcomeUnknown", true)
                            put("reason", "unexpectedTransportException")
                        }
                    )
                )
            }
        }

        return AapCodec.encodeResponse(
            AapResponseEnvelope.error(
                id = requestId,
                errorType = AapErrorType.APP_UNAVAILABLE,
                message = "Target app unavailable",
                details = buildJsonObject {
                    put("dispatched", false)
                    put("outcomeUnknown", false)
                }
            )
        )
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
        } catch (e: TimeoutCancellationException) {
            invalidateGeneration(myGen)
            if (rethrowTimeout) throw e
            null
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
    fun disconnect() {
        val connToUnbind: ServiceConnection?
        synchronized(stateLock) {
            currentGeneration += 1
            connToUnbind = activeConnection
            activeConnection = null
            service = null
            pendingConnect?.complete(null)
            pendingConnect = null
            _connectionState.value = BinderConnectionState.DISCONNECTED
        }
        if (connToUnbind != null) {
            runCatching { appContext.unbindService(connToUnbind) }
        }
    }

    private fun invalidateGeneration(gen: Long) {
        val connToUnbind: ServiceConnection?
        synchronized(stateLock) {
            if (gen != currentGeneration) return
            currentGeneration += 1
            connToUnbind = activeConnection
            activeConnection = null
            service = null
            pendingConnect?.complete(null)
            pendingConnect = null
            _connectionState.value = BinderConnectionState.UNAVAILABLE
        }
        if (connToUnbind != null) {
            runCatching { appContext.unbindService(connToUnbind) }
        }
    }

    private fun remainingMs(deadlineNs: Long): Long =
        ((deadlineNs - System.nanoTime()) / 1_000_000L)
}
