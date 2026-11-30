package com.paos.transport.binder

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.DeadObjectException
import android.os.IBinder
import android.os.RemoteException
import com.paos.protocol.AapCodec
import com.paos.protocol.AapErrorType
import com.paos.protocol.AapResponseEnvelope
import com.paos.protocol.AapTransport
import com.paos.protocol.CallerContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonNull

/**
 * Android Binder/AIDL implementation of [AapTransport].
 * - Binds explicitly via ComponentName after verifying target package signature.
 * - Executes all IPC off the UI thread on [Dispatchers.IO].
 * - Handles process death, unbind, rebind, missing packages, and timeouts safely.
 */
class BinderAapTransport(
    private val context: Context,
    private val componentName: ComponentName,
    private val pinnedCertSha256: String? = null
) : AapTransport {

    private val appContext = context.applicationContext
    private val bindMutex = Mutex()

    @Volatile
    private var service: IAapService? = null

    @Volatile
    private var activeConnection: ServiceConnection? = null

    private val _connectionState = MutableStateFlow(BinderConnectionState.DISCONNECTED)
    val connectionState: StateFlow<BinderConnectionState> = _connectionState.asStateFlow()

    override suspend fun sendRaw(
        requestJson: String,
        caller: CallerContext,
        timeoutMs: Long
    ): String = withContext(Dispatchers.IO) {
        val requestId = AapCodec.parseRequest(requestJson).getOrNull()?.id ?: JsonNull

        // Always verify target app identity before binding/calling
        when (val identityCheck = PackageIdentityVerifier.verifyTargetApp(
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
                        message = "Target app unavailable or failed identity verification: ${identityCheck.reason}"
                    )
                )
            }
            is IdentityVerificationResult.Verified -> Unit
        }

        try {
            withTimeout(timeoutMs) {
                executeWithSingleRebind(requestJson, caller, requestId)
            }
        } catch (_: TimeoutCancellationException) {
            AapCodec.encodeResponse(
                AapResponseEnvelope.error(
                    id = requestId,
                    errorType = AapErrorType.EXECUTION_TIMEOUT,
                    message = "Binder IPC timed out after ${timeoutMs}ms. Remote execution may still complete; do not retry write calls with a new idempotencyKey."
                )
            )
        }
    }

    private suspend fun executeWithSingleRebind(
        requestJson: String,
        caller: CallerContext,
        requestId: kotlinx.serialization.json.JsonElement
    ): String {
        val permissionsArray = caller.grantedPermissions.sorted().toTypedArray()

        for (attempt in 0..1) {
            val binder = ensureBound() ?: return AapCodec.encodeResponse(
                AapResponseEnvelope.error(
                    id = requestId,
                    errorType = AapErrorType.APP_UNAVAILABLE,
                    message = "Unable to bind to ${componentName.flattenToShortString()}"
                )
            )

            try {
                return binder.execute(requestJson, permissionsArray)
            } catch (_: DeadObjectException) {
                // Target process died; clear connection and retry bind once
                disconnect()
                if (attempt == 1) {
                    return AapCodec.encodeResponse(
                        AapResponseEnvelope.error(
                            id = requestId,
                            errorType = AapErrorType.APP_UNAVAILABLE,
                            message = "Target service process terminated (DeadObjectException)"
                        )
                    )
                }
            } catch (e: SecurityException) {
                disconnect()
                return AapCodec.encodeResponse(
                    AapResponseEnvelope.error(
                        id = requestId,
                        errorType = AapErrorType.PERMISSION_DENIED,
                        message = "Binder security check rejected call: ${e.message ?: "permission denied"}"
                    )
                )
            } catch (e: RemoteException) {
                disconnect()
                return AapCodec.encodeResponse(
                    AapResponseEnvelope.error(
                        id = requestId,
                        errorType = AapErrorType.APP_UNAVAILABLE,
                        message = "Binder remote failure: ${e.message ?: "remote exception"}"
                    )
                )
            }
        }

        return AapCodec.encodeResponse(
            AapResponseEnvelope.error(
                id = requestId,
                errorType = AapErrorType.APP_UNAVAILABLE,
                message = "Target app unavailable"
            )
        )
    }

    private suspend fun ensureBound(): IAapService? = bindMutex.withLock {
        val current = service
        if (current != null && current.asBinder().isBinderAlive) {
            _connectionState.value = BinderConnectionState.CONNECTED
            return@withLock current
        }

        disconnectLocked()
        _connectionState.value = BinderConnectionState.CONNECTING

        val deferred = CompletableDeferred<IAapService?>()
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                val iface = IAapService.Stub.asInterface(binder)
                service = iface
                _connectionState.value = if (iface != null) {
                    BinderConnectionState.CONNECTED
                } else {
                    BinderConnectionState.UNAVAILABLE
                }
                if (!deferred.isCompleted) {
                    deferred.complete(iface)
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                service = null
                _connectionState.value = BinderConnectionState.DISCONNECTED
            }

            override fun onBindingDied(name: ComponentName?) {
                service = null
                _connectionState.value = BinderConnectionState.UNAVAILABLE
                if (!deferred.isCompleted) {
                    deferred.complete(null)
                }
            }

            override fun onNullBinding(name: ComponentName?) {
                service = null
                _connectionState.value = BinderConnectionState.UNAVAILABLE
                if (!deferred.isCompleted) {
                    deferred.complete(null)
                }
            }
        }

        val intent = Intent(BinderConstants.ACTION_AAP_SERVICE).apply {
            component = componentName
        }

        val bound = try {
            appContext.bindService(intent, conn, Context.BIND_AUTO_CREATE)
        } catch (e: SecurityException) {
            _connectionState.value = BinderConnectionState.UNAVAILABLE
            throw e
        } catch (_: Exception) {
            _connectionState.value = BinderConnectionState.UNAVAILABLE
            return@withLock null
        }

        if (!bound) {
            runCatching { appContext.unbindService(conn) }
            _connectionState.value = BinderConnectionState.UNAVAILABLE
            return@withLock null
        }

        activeConnection = conn
        val result = try {
            withTimeout(3_000L) { deferred.await() }
        } catch (_: TimeoutCancellationException) {
            disconnectLocked()
            _connectionState.value = BinderConnectionState.UNAVAILABLE
            null
        }
        return@withLock result
    }

    fun disconnect() {
        disconnectLocked()
    }

    private fun disconnectLocked() {
        val conn = activeConnection
        activeConnection = null
        service = null
        if (conn != null) {
            runCatching { appContext.unbindService(conn) }
        }
        _connectionState.value = BinderConnectionState.DISCONNECTED
    }
}
