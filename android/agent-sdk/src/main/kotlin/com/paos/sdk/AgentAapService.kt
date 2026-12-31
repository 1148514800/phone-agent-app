package com.paos.sdk

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.util.Log
import java.util.UUID
import com.paos.protocol.AapCodec
import com.paos.protocol.AapDispatcher
import com.paos.protocol.AapErrorType
import com.paos.protocol.AapResponseEnvelope
import com.paos.protocol.CallerContext
import com.paos.transport.binder.BinderConstants
import com.paos.transport.binder.IAapService
import com.paos.transport.binder.IdentityVerificationResult
import com.paos.transport.binder.PackageIdentityVerifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull

/**
 * Unified Bound Service base class provided by the PAOS Android Agent SDK.
 *
 * Security guarantees enforced on EVERY IPC invocation:
 * 1. Manifest service permission (`com.paos.permission.BIND_AGENT_APP`, signature level).
 * 2. Runtime verification of `Binder.getCallingUid()`, resolved package name, and signing
 *    certificate SHA-256 against the explicit trusted Gateway package (`com.paos.phoneagent`).
 *    Arbitrary same-signed apps CANNOT bypass the trusted Gateway boundary.
 * 3. Request JSON self-asserted identity fields are never trusted.
 * 4. Full request/response payloads (which may include private user note content) are never logged.
 */
abstract class AgentAapService : Service() {

    private val instanceGenLock = Any()

    /**
     * Optional hook allowing an APP to supply a database-lifecycle epoch so independent DB resets
     * are reflected in the reported instance generation (Phase 3.8.1 P1-01 Section 3.4).
     */
    protected open fun databaseInstanceEpoch(): String? = null

    /**
     * Stable UUID persisted in this APP's private SharedPreferences.
     * Automatically regenerated if the APP's private data is cleared (`pm clear`) or uninstalled/reinstalled,
     * allowing Phone Gateway, SecureToolExecutor, and AapDispatcher to reject cross-instance replays.
     *
     * Fail-closed: if synchronous disk commit fails, returns `null` rather than claiming reliable continuity.
     */
    protected fun readOrCreateAppInstanceGeneration(): String? = synchronized(instanceGenLock) {
        val prefs = applicationContext.getSharedPreferences(PREFS_INSTANCE_LIFECYCLE, Context.MODE_PRIVATE)
        val existing = prefs.getString(KEY_INSTANCE_GENERATION, null)
        val baseGen = if (!existing.isNullOrBlank()) {
            existing
        } else {
            val fresh = "inst-${UUID.randomUUID()}"
            val committed = prefs.edit().putString(KEY_INSTANCE_GENERATION, fresh).commit()
            if (!committed) {
                Log.e(TAG, "Failed to durably persist app instance generation; failing closed (null)")
                return null
            }
            fresh
        }
        val dbEpoch = databaseInstanceEpoch()?.takeIf { it.isNotBlank() }
        if (dbEpoch != null) "$baseGen:$dbEpoch" else baseGen
    }

    private fun AapDispatcher.withIdentity() =
        withInstanceGenerationProvider { readOrCreateAppInstanceGeneration() }

    private val dispatcher: AapDispatcher by lazy { createDispatcher().withIdentity() }

    protected abstract fun createDispatcher(): AapDispatcher

    /** Optional per-request snapshot for user-switchable tools. Handlers must recheck before writes. */
    protected open suspend fun dynamicDispatcher(): AapDispatcher? = null

    protected open fun trustedGatewayPackage(): String = BinderConstants.TRUSTED_GATEWAY_PACKAGE

    protected open fun pinnedCertSha256(): String? = null

    private val binder = object : IAapService.Stub() {
        override fun execute(requestJson: String?, grantedPermissions: Array<out String>?): String {
            val callingUid = Binder.getCallingUid()
            val safeRequest = requestJson.orEmpty()
            val requestId = AapCodec.parseRequest(safeRequest).getOrNull()?.id ?: JsonNull

            val verification = PackageIdentityVerifier.verifyCallingGateway(
                context = applicationContext,
                callingUid = callingUid,
                trustedGatewayPackage = trustedGatewayPackage(),
                pinnedCertSha256 = pinnedCertSha256()
            )

            val verifiedIdentity = when (verification) {
                is IdentityVerificationResult.Verified -> verification.identity
                is IdentityVerificationResult.Rejected -> {
                    Log.w(TAG, "Rejected untrusted IPC caller uid=$callingUid reason=${verification.reason}")
                    return AapCodec.encodeResponse(
                        AapResponseEnvelope.error(
                            id = requestId,
                            errorType = AapErrorType.PERMISSION_DENIED,
                            message = "Untrusted IPC caller rejected"
                        )
                    )
                }
            }

            val callerContext = CallerContext(
                callerId = verifiedIdentity.canonicalCallerId,
                grantedPermissions = grantedPermissions?.filterNotNull()?.toSet() ?: emptySet()
            )

            val token = Binder.clearCallingIdentity()
            return try {
                runBlocking(Dispatchers.IO) {
                    (dynamicDispatcher()?.withIdentity() ?: dispatcher).handleRaw(safeRequest, callerContext)
                }
            } finally {
                Binder.restoreCallingIdentity(token)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? {
        if (intent?.action != BinderConstants.ACTION_AAP_SERVICE) {
            Log.w(TAG, "Ignoring bind with unexpected action=${intent?.action}")
            return null
        }
        return binder
    }

    companion object {
        private const val TAG = "PaosAgentService"
        private const val PREFS_INSTANCE_LIFECYCLE = "paos_app_instance_lifecycle_v1"
        private const val KEY_INSTANCE_GENERATION = "instance_generation_v1"
    }
}
